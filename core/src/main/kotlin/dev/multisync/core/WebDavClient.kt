package dev.multisync.core

import java.io.File
import java.io.InputStream
import java.io.InterruptedIOException
import java.net.URLDecoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory
import okhttp3.Credentials
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.RequestBody
import okhttp3.Protocol
import okio.BufferedSink
import okio.Buffer
import okio.ForwardingSink
import okio.buffer
import org.w3c.dom.Element
import org.xml.sax.SAXException

private const val USER_AGENT = "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/122.0 Mobile Safari/537.36 MultiSync"

class WebDavResponseException(val statusCode: Int, operation: String) : IllegalStateException("WebDAV $operation 失败（HTTP $statusCode）")

// One process-wide client/pool so that the TLS (HTTP/2) connection is reused across version scans
// instead of paying a fresh handshake on every page load. maxRequestsPerHost lets scans multiplex.
private val sharedDavDispatcher = Dispatcher().apply { maxRequests = 64; maxRequestsPerHost = 16 }
private val sharedDavPool = ConnectionPool(8, 5, TimeUnit.MINUTES)
private val sharedDavClient: OkHttpClient = OkHttpClient.Builder()
    .connectTimeout(30, TimeUnit.SECONDS).readTimeout(120, TimeUnit.SECONDS)
    .writeTimeout(120, TimeUnit.SECONDS).callTimeout(30, TimeUnit.MINUTES).followSslRedirects(false)
    .dispatcher(sharedDavDispatcher).connectionPool(sharedDavPool)
    .build()

class WebDavClient(
    baseUrl: String, username: String, password: String, allowHttp: Boolean = false,
    client: OkHttpClient = sharedDavClient,
    private val onTransfer: (TransferProgress) -> Unit = {},
    preferOpenListUpload: Boolean = false,
    onUploadEvent: (String, String) -> Unit = { _, _ -> },
    private val secureTunnel: Boolean = false,
    callListener: okhttp3.EventListener? = null,
) : CloudGateway {
    private val trackedClient = if (callListener == null) client else client.newBuilder().eventListener(callListener).build()
    private val base: HttpUrl = checkNotNull(normalizeWebDavUrl(baseUrl).toHttpUrlOrNull()) {
        "WebDAV 地址格式不正确"
    }.also {
        require(it.isHttps || allowHttp) { "请使用 HTTPS，或在设置中明确允许 HTTP" }
    }
    // The SSH loopback leg is HTTP, but signed cloud downloads may upgrade to HTTPS.
    // HTTP/2 lets a version scan multiplex many PROPFIND/GET over one TLS connection, which is the key
    // HTTP/1.1: a single reused connection is enough and avoids h2-related rate-limit quirks on some CDNs.
    private enum class LinkKind { LOOPBACK, LAN, PUBLIC }
    private val linkKind: LinkKind = run {
        val h = base.host.lowercase()
        if (h == "127.0.0.1" || h == "localhost" || h == "::1") LinkKind.LOOPBACK else {
            val o = h.split('.').mapNotNull { it.toIntOrNull() }
            val lan = h.endsWith(".local") || h.endsWith(".lan") ||
                (o.size == 4 && (o[0] == 10 || (o[0] == 192 && o[1] == 168) || (o[0] == 172 && o[1] in 16..31)))
            if (lan) LinkKind.LAN else LinkKind.PUBLIC
        }
    }
    // HTTP/2 multiplexes many PROPFIND/GET over one TLS connection (big win on high-latency public links);
    // plain HTTP (loopback tunnel) has no h2, so stay on 1.1.
    private val protocols = if (base.isHttps) listOf(Protocol.HTTP_2, Protocol.HTTP_1_1) else listOf(Protocol.HTTP_1_1)
    private val connectTimeoutSec = when (linkKind) { LinkKind.LOOPBACK -> 5L; LinkKind.LAN -> 10L; LinkKind.PUBLIC -> 20L }
    private val transport = trackedClient.newBuilder().protocols(protocols).connectTimeout(connectTimeoutSec, TimeUnit.SECONDS).apply {
        if (secureTunnel) {
            followSslRedirects(true)
            addNetworkInterceptor { chain ->
                require(safeTunnelDestination(base, chain.request().url)) { "加密通道下载不允许转向未加密的外部地址" }
                chain.proceed(chain.request())
            }
        }
    }.build()
    private val uploadTransport = transport.newBuilder().readTimeout(10, TimeUnit.MINUTES).build()
    private val metadataTransport = transport.newBuilder().followRedirects(false).followSslRedirects(false)
        .callTimeout(when (linkKind) { LinkKind.LOOPBACK -> 15L; LinkKind.LAN -> 20L; LinkKind.PUBLIC -> 45L }, TimeUnit.SECONDS).build()
    // Directory listings and small record reads walk many requests in sequence. Bound every call so a
    // stalled request surfaces as a timeout instead of the old 30-minute "读取中" freeze.
    private val readTransport = transport.newBuilder()
        .callTimeout(when (linkKind) { LinkKind.LOOPBACK -> 20L; LinkKind.LAN -> 30L; LinkKind.PUBLIC -> 50L }, TimeUnit.SECONDS).build()
    private val authorization = Credentials.basic(username, password, Charsets.UTF_8)
    private val openList = if (preferOpenListUpload) OpenListUploader(base, username, password, trackedClient, onTransfer, onEvent = onUploadEvent) else null
    // Confirmed remote directories in this session so repeated PUTs don't repeat MKCOL/HEAD/PROPFIND per ancestor.
    private val ensuredParents = ConcurrentHashMap.newKeySet<String>()
    // Only pace public requests briefly after a real 429/503 throttle instead of sleeping unconditionally on every call.
    private val throttleUntilNanos = AtomicLong(0L)

    internal fun url(path: String): HttpUrl {
        if (path.isEmpty() || path == "/") return base
        val normalized = normalizeRemotePath(path)
        return base.newBuilder().apply { normalized.split('/').forEach(::addPathSegment) }.build()
    }

    private fun authedBuilder(
        target: HttpUrl,
        includeAuth: Boolean = target.host.equals(base.host, ignoreCase = true) && target.port == base.port,
    ): Request.Builder =
        Request.Builder().url(target)
            .header("User-Agent", USER_AGENT)
            .header("Accept", "*/*")
            .apply {
                // Send credentials only to our own WebDAV origin (and only if allowed); never to a redirected CDN host.
                if (includeAuth) header("Authorization", authorization)
                if (secureTunnel) header("X-Forwarded-Proto", "https")
            }

    private fun request(path: String): Request.Builder = authedBuilder(url(path))

    // Space requests out a little and transparently retry transient rate limits/errors on non-PUT requests,
    // honouring Retry-After. PUT failures propagate to uploadVerified/commitVerified so large uploads verify
    // remote state instead of blindly re-uploading the entire payload.
    private fun execute(callClient: OkHttpClient, request: Request): okhttp3.Response {
        val retryableMethod = request.method != "PUT"
        var attempts = 0
        while (true) {
            checkCancellation()
            val response = try {
                callClient.newCall(request).execute()
            } catch (io: java.io.IOException) {
                checkCancellation()
                // Transient connection/TLS failures on high-latency or Cloudflare links: retry a couple of times.
                if (retryableMethod && attempts < 2) {
                    attempts++
                    try { Thread.sleep((600L shl (attempts - 1)) + (0L..400L).random()) } catch (e: InterruptedException) {
                        Thread.currentThread().interrupt(); throw java.io.InterruptedIOException("任务已取消")
                    }
                    continue
                }
                throw io
            }
            val code = response.code
            if (retryableMethod && (code == 429 || code == 503 || code == 408 || (code in 520..527) || code == 500 || code == 502 || code == 504)) {
                if (code == 429 || code == 503) {
                    throttleUntilNanos.set(System.nanoTime() + TimeUnit.SECONDS.toNanos(30))
                }
                val retryAfterMs = response.header("Retry-After")?.trim()?.toLongOrNull()?.let { it * 1000L }
                if (attempts < 3) {
                    response.close()
                    val baseDelay = retryAfterMs ?: (1000L shl attempts.coerceAtMost(3)) // 1,2,4,8s
                    val wait = (baseDelay.coerceIn(500L, 8000L) + (0L..700L).random())
                    try { Thread.sleep(wait) } catch (interrupted: InterruptedException) {
                        Thread.currentThread().interrupt(); throw InterruptedIOException("任务已取消")
                    }
                    attempts++
                    continue
                }
            } else if ((code in 200..299 || code == 207) && linkKind == LinkKind.PUBLIC && System.nanoTime() < throttleUntilNanos.get()) {
                // Only space out requests briefly while recovering from an observed CDN/server throttle.
                try { Thread.sleep(150) } catch (interrupted: InterruptedException) { Thread.currentThread().interrupt(); throw InterruptedIOException("任务已取消") }
            }
            return response
        }
    }

    override fun exists(path: String): Boolean {
        checkCancellation()
        execute(metadataTransport, request(path).head().build()).use {
            if (it.code == 404) return false
            if (it.isSuccessful) return true
            if (it.code !in 300..399 && it.code !in listOf(403, 405, 501)) error("WebDAV 查询失败（HTTP ${it.code}）")
        }
        // OpenList can redirect HEAD to a provider URL signed for GET only. Verify the
        // authenticated WebDAV object's metadata rather than following that signed URL.
        val body = """<?xml version="1.0" encoding="utf-8"?><d:propfind xmlns:d="DAV:"><d:prop><d:resourcetype/></d:prop></d:propfind>"""
        val bytes = execute(metadataTransport, request(path).header("Depth", "0")
            .method("PROPFIND", body.toRequestBody("application/xml; charset=utf-8".toMediaType())).build()).use {
            if (it.code == 404) return false
            check(it.code == 207 || it.isSuccessful) { "WebDAV 元数据查询失败（HTTP ${it.code}）" }
            val output = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            val input = it.body?.byteStream() ?: error("WebDAV 元数据响应为空")
            input.use { stream -> while (true) {
                checkCancellation()
                val count = stream.read(buffer)
                if (count < 0) break
                require(output.size() + count <= 1024 * 1024) { "WebDAV 元数据响应过大" }
                output.write(buffer, 0, count)
            } }
            output.toByteArray()
        }
        val expected = url(path)
        val expectedPath = URLDecoder.decode(expected.encodedPath.trimEnd('/').replace("+", "%2B"), "UTF-8")
        val responses = safeDocument(bytes).getElementsByTagNameNS("DAV:", "response")
        for (index in 0 until responses.length) {
            val element = responses.item(index) as? Element ?: continue
            val href = element.getElementsByTagNameNS("DAV:", "href").item(0)?.textContent ?: continue
            val resolved = expected.resolve(href) ?: continue
            if (resolved.scheme != expected.scheme || resolved.host != expected.host || resolved.port != expected.port) continue
            val actualPath = URLDecoder.decode(resolved.encodedPath.trimEnd('/').replace("+", "%2B"), "UTF-8")
            if (actualPath != expectedPath) continue
            val propstats = element.getElementsByTagNameNS("DAV:", "propstat")
            if (propstats.length > 0) {
                for (p in 0 until propstats.length) {
                    val propstat = propstats.item(p) as? Element ?: continue
                    val status = propstat.getElementsByTagNameNS("DAV:", "status").item(0)?.textContent ?: ""
                    if (status.contains(" 200 ")) return true
                }
            } else {
                val status = element.getElementsByTagNameNS("DAV:", "status").item(0)?.textContent ?: ""
                if (status.contains(" 200 ")) return true
            }
        }
        return false
    }

    override fun statSize(path: String): Long? {
        checkCancellation()
        execute(metadataTransport, request(path).head().build()).use {
            if (it.code == 404) return null
            if (it.isSuccessful) {
                it.header("Content-Length")?.trim()?.toLongOrNull()?.takeIf { len -> len >= 0 }?.let { len -> return len }
            }
        }
        val body = """<?xml version="1.0" encoding="utf-8"?><d:propfind xmlns:d="DAV:"><d:prop><d:resourcetype/><d:getcontentlength/></d:prop></d:propfind>"""
        val bytes = execute(metadataTransport, request(path).header("Depth", "0")
            .method("PROPFIND", body.toRequestBody("application/xml; charset=utf-8".toMediaType())).build()).use {
            if (it.code == 404) return null
            if (it.code != 207 && !it.isSuccessful) return null
            it.body?.bytes() ?: return null
        }
        val expected = url(path)
        val expectedPath = URLDecoder.decode(expected.encodedPath.trimEnd('/').replace("+", "%2B"), "UTF-8")
        val responses = runCatching { safeDocument(bytes).getElementsByTagNameNS("DAV:", "response") }.getOrNull() ?: return null
        for (index in 0 until responses.length) {
            val element = responses.item(index) as? Element ?: continue
            val href = element.getElementsByTagNameNS("DAV:", "href").item(0)?.textContent ?: continue
            val resolved = expected.resolve(href) ?: continue
            if (resolved.scheme != expected.scheme || resolved.host != expected.host || resolved.port != expected.port) continue
            val actualPath = URLDecoder.decode(resolved.encodedPath.trimEnd('/').replace("+", "%2B"), "UTF-8")
            if (actualPath != expectedPath) continue
            val propstats = element.getElementsByTagNameNS("DAV:", "propstat")
            for (p in 0 until propstats.length) {
                val propstat = propstats.item(p) as? Element ?: continue
                val status = propstat.getElementsByTagNameNS("DAV:", "status").item(0)?.textContent ?: ""
                if (!status.contains(" 200 ")) continue
                propstat.getElementsByTagNameNS("DAV:", "getcontentlength").item(0)?.textContent?.trim()?.toLongOrNull()?.let { return it }
            }
        }
        return null
    }

    override fun checkConnection() {
        list("")
    }

    private fun markDirectoryKnown(path: String) {
        val normalized = runCatching { normalizeRemotePath(path) }.getOrNull() ?: return
        if (normalized.isBlank()) return
        val segments = normalized.split('/')
        for (index in segments.indices) {
            ensuredParents.add(segments.take(index + 1).joinToString("/"))
        }
    }

    private fun ensureParent(path: String) {
        val segments = normalizeRemotePath(path).split('/').dropLast(1)
        for (index in segments.indices) {
            checkCancellation()
            val parent = segments.take(index + 1).joinToString("/")
            if (parent in ensuredParents) continue
            execute(transport, request(parent).method("MKCOL", null).build()).use {
                if (!it.isSuccessful) {
                    val code = it.code
                    // Existing directories or OpenList virtual mount roots may return 403/405/409/423/500 on MKCOL;
                    // confirm existence before failing so mount roots never abort uploads.
                    check(code in listOf(403, 405, 409, 423, 500)) { "远端目录创建失败（HTTP $code）" }
                    var existsNow = runCatching { exists(parent) }.getOrDefault(false)
                    var tries = 0
                    while (!existsNow && tries < 6) { Thread.sleep(300); existsNow = runCatching { exists(parent) }.getOrDefault(false); tries++ }
                    check(existsNow) { "远端目录创建失败（HTTP $code）" }
                }
                ensuredParents.add(parent)
            }
        }
    }

    override fun putFile(path: String, file: File) = putFile(path, file, null)

    override fun putFile(path: String, file: File, expected: FileDigest?) {
        ensureParent(path)
        openList?.inspectDestination(path)
        if (openList?.upload(path, file, expected) { digest -> verify(path, digest) } == true) return
        val delegate = file.asRequestBody("application/octet-stream".toMediaType())
        val tracker = TransferTracker(TransferDirection.UPLOAD, path, delegate.contentLength(), onTransfer)
        val body = object : RequestBody() {
            override fun contentType() = delegate.contentType()
            override fun contentLength() = delegate.contentLength()
            override fun writeTo(sink: BufferedSink) {
                tracker.start()
                val counting = object : ForwardingSink(sink) {
                    override fun write(source: Buffer, byteCount: Long) { checkCancellation(); super.write(source, byteCount); tracker.add(byteCount) }
                }.buffer()
                delegate.writeTo(counting)
                counting.flush()
                tracker.waiting()
            }
        }
        try {
            execute(uploadTransport, request(path).put(body).build()).use { if (!it.isSuccessful) throw WebDavResponseException(it.code, "上传") }
            tracker.complete()
        } catch (exception: Exception) { tracker.failed(); throw exception }
    }

    override fun putBytes(path: String, bytes: ByteArray) {
        ensureParent(path)
        execute(uploadTransport, request(path).put(bytes.toRequestBody("application/json; charset=utf-8".toMediaType())).build()).use {
            if (!it.isSuccessful) throw WebDavResponseException(it.code, "记录提交")
        }
    }

    override fun delete(path: String): Boolean {
        checkCancellation()
        execute(metadataTransport, request(path).delete().build()).use {
            if (it.code == 404) return true
            if (!it.isSuccessful) throw WebDavResponseException(it.code, "删除远端文件")
            return true
        }
    }

    override fun copyFile(source: String, destination: String): Boolean {
        ensureParent(destination)
        checkCancellation()
        execute(metadataTransport, request(source).header("Destination", url(destination).toString())
            .header("Overwrite", "F").header("Depth", "0").method("COPY", null).build()).use {
            if (it.code in listOf(405, 501)) return false
            if (!it.isSuccessful) throw WebDavResponseException(it.code, "安装包复制")
            return true
        }
    }

    override fun open(path: String): InputStream {
        checkCancellation()
        // Release records are small; read them on the bounded transport so a stuck GET fails fast.
        val callTransport = if (path.endsWith(".json", ignoreCase = true)) readTransport else transport
        var current = url(path)
        var response = execute(callTransport, authedBuilder(current).get().build())
        var hops = 0
        while (response.code in 300..399 && hops < 4) {
            val location = response.header("Location")
            response.close()
            check(!location.isNullOrBlank()) { "下载或校验读取失败（HTTP 重定向缺少地址）" }
            val target = current.resolve(location) ?: error("重定向地址无效")
            if (secureTunnel) check(safeTunnelDestination(base, target)) { "下载重定向到不允许的地址" }
            current = target
            response = try {
                execute(callTransport, authedBuilder(current).get().build())
            } catch (io: java.io.IOException) {
                // Only fall back to local loopback if OpenList redirected to its own unreachable public site_url (/d/ or /p/).
                val selfRedirect = !secureTunnel && isLoopbackHost(base.host) && !isLoopbackHost(target.host) &&
                    (target.encodedPath.startsWith("/d/") || target.encodedPath.startsWith("/p/"))
                if (!selfRedirect) throw io
                current = target.newBuilder().scheme(base.scheme).host(base.host).port(base.port).build()
                execute(callTransport, authedBuilder(current).get().build())
            }
            hops++
        }
        // Some OpenList/CDN signed endpoints reject a re-sent Basic Authorization header; retry once without it.
        if (response.code in 400..403 && current.host.equals(base.host, ignoreCase = true) && current.port == base.port) {
            response.close()
            response = execute(callTransport, authedBuilder(current, includeAuth = false).get().build())
        }
        if (!response.isSuccessful) {
            val code = response.code
            response.close()
            error("下载或校验读取失败（HTTP $code）")
        }
        val body = response.body ?: run { response.close(); error("远端返回空响应") }
        val tracked = !path.endsWith(".json", ignoreCase = true)
        val tracker = TransferTracker(TransferDirection.DOWNLOAD, path, body.contentLength().takeIf { it >= 0 }, if (tracked) onTransfer else ({ _ -> }))
        tracker.start()
        return object : java.io.FilterInputStream(body.byteStream()) {
            override fun read(): Int = measured { super.read().also { if (it >= 0) tracker.add(1) else tracker.complete() } }
            override fun read(bytes: ByteArray, offset: Int, length: Int): Int = measured {
                super.read(bytes, offset, length).also { if (it > 0) tracker.add(it.toLong()) else if (it < 0) tracker.complete() }
            }
            private fun measured(read: () -> Int): Int = try { checkCancellation(); read() } catch (exception: Exception) { tracker.failed(); throw exception }
            override fun close() { try { super.close() } finally { response.close(); tracker.closed() } }
        }
    }

    private fun isLoopbackHost(host: String): Boolean = host == "127.0.0.1" || host == "localhost" || host == "::1"

    override fun list(path: String): List<RemoteEntry> = readListing(path, missingIsEmpty = true)

    override fun listDirectories(path: String): List<RemoteEntry> = readListing(path, missingIsEmpty = false).filter { it.isDirectory }

    private fun readListing(path: String, missingIsEmpty: Boolean): List<RemoteEntry> {
        val body = """<?xml version="1.0" encoding="utf-8"?><d:propfind xmlns:d="DAV:"><d:prop><d:resourcetype/><d:getcontentlength/><d:getetag/></d:prop></d:propfind>"""
        val bytes = execute(readTransport, request(path).header("Depth", "1")
            .method("PROPFIND", body.toRequestBody("application/xml; charset=utf-8".toMediaType())).build()).use {
            if (it.code == 404 && missingIsEmpty) return emptyList()
            check(it.code != 404) { "目录不存在，请返回上级选择或手动填写路径" }
            check(it.code == 207 || it.isSuccessful) { "目录读取失败（HTTP ${it.code}）" }
            val input = it.body?.byteStream() ?: error("目录响应为空")
            input.use { stream ->
                val output = java.io.ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                while (true) {
                    checkCancellation()
                    val count = stream.read(buffer)
                    if (count < 0) break
                    require(output.size() + count <= 8 * 1024 * 1024) { "目录响应过大，请拆分目录" }
                    output.write(buffer, 0, count)
                }
                output.toByteArray()
            }
        }
        markDirectoryKnown(path)
        return parseListing(bytes, url(path))
    }

    internal fun parseListing(bytes: ByteArray, directory: HttpUrl): List<RemoteEntry> {
        val document = safeDocument(bytes)
        val responses = document.getElementsByTagNameNS("DAV:", "response")
        val directoryPath = directory.encodedPath.trimEnd('/')
        return buildList {
            for (index in 0 until responses.length) {
                val element = responses.item(index) as? Element ?: continue
                val href = element.getElementsByTagNameNS("DAV:", "href").item(0)?.textContent ?: continue
                val collectionUrl = if (directory.encodedPath.endsWith('/')) directory else directory.newBuilder().addPathSegment("").build()
                val resolved = collectionUrl.resolve(href) ?: continue
                if (resolved.scheme != directory.scheme || resolved.host != directory.host || resolved.port != directory.port) continue
                val path = resolved.encodedPath.trimEnd('/')
                if (!path.startsWith("$directoryPath/")) continue
                val child = path.removePrefix("$directoryPath/")
                if (child.isEmpty() || child.contains('/')) continue
                val name = URLDecoder.decode(child.replace("+", "%2B"), "UTF-8")
                if (name == "." || name == ".." || name.contains('/') || name.contains('\\')) continue
                val propstats = element.getElementsByTagNameNS("DAV:", "propstat")
                var found = false
                var directoryFlag = false
                var size = 0L
                var etag: String? = null
                for (p in 0 until propstats.length) {
                    val propstat = propstats.item(p) as? Element ?: continue
                    val status = propstat.getElementsByTagNameNS("DAV:", "status").item(0)?.textContent ?: ""
                    if (!status.contains(" 200 ")) continue
                    found = true
                    directoryFlag = directoryFlag || propstat.getElementsByTagNameNS("DAV:", "collection").length > 0
                    propstat.getElementsByTagNameNS("DAV:", "getcontentlength").item(0)?.textContent?.trim()?.toLongOrNull()?.let { size = it }
                    propstat.getElementsByTagNameNS("DAV:", "getetag").item(0)?.textContent?.trim()?.takeIf { it.isNotEmpty() }?.let { etag = it }
                }
                if (found) add(RemoteEntry(name, directoryFlag, size, etag))
            }
        }.distinctBy { it.name }
    }

    private fun safeDocument(bytes: ByteArray): org.w3c.dom.Document {
        require(!bytes.toString(Charsets.UTF_8).contains("<!DOCTYPE", ignoreCase = true)) { "目录 XML 包含无效声明" }
        val factory = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            isExpandEntityReferences = false
            runCatching { setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true) }
            runCatching { setFeature("http://xml.org/sax/features/external-general-entities", false) }
            runCatching { setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
        }
        val builder = factory.newDocumentBuilder().apply { setEntityResolver { _, _ -> throw SAXException("External entity disabled") } }
        return builder.parse(bytes.inputStream())
    }
}
