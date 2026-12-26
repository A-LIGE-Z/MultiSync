package dev.multisync.core

import com.jcraft.jsch.ChannelSftp
import com.jcraft.jsch.JSch
import com.jcraft.jsch.Session
import com.jcraft.jsch.SftpException
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FilterInputStream
import java.io.InputStream
import java.net.URI
import java.util.Properties
import java.util.concurrent.ConcurrentHashMap

/**
 * Direct SFTP [CloudGateway] backend powered by the bundled JSch library.
 * Accepts `sftp://host[:port]/basePath/` URLs so users can sync directly with a LAN NAS,
 * Linux server, or Termux SSHD without requiring OpenList or WebDAV.
 */
class SftpCloudGateway(
    baseUrl: String,
    private val username: String,
    private val password: String,
    private val onTransfer: (TransferProgress) -> Unit = {},
) : CloudGateway {
    private val parsed = parseSftpBase(baseUrl)
    private val ensuredParents = ConcurrentHashMap.newKeySet<String>()
    private val lock = Any()
    private var session: Session? = null
    private var channel: ChannelSftp? = null

    private data class SftpEndpoint(val host: String, val port: Int, val basePath: String)

    private fun parseSftpBase(raw: String): SftpEndpoint {
        val normalized = normalizeWebDavUrl(raw)
        val uri = URI(normalized)
        require(uri.scheme.equals("sftp", ignoreCase = true) && !uri.host.isNullOrBlank()) { "SFTP 地址格式不正确" }
        val port = if (uri.port > 0) uri.port else 22
        val basePath = (uri.path ?: "/").trimEnd('/').ifEmpty { "/" }
        return SftpEndpoint(uri.host, port, basePath)
    }

    private fun remotePath(relative: String): String {
        val cleaned = relative.trim().trim('/')
        if (cleaned.isEmpty()) return parsed.basePath
        val safe = normalizeRemotePath(cleaned)
        return if (parsed.basePath == "/") "/$safe" else "${parsed.basePath}/$safe"
    }

    private fun ensureChannel(): ChannelSftp {
        checkCancellation()
        val currentSession = session
        val currentChannel = channel
        if (currentSession != null && currentSession.isConnected && currentChannel != null && currentChannel.isConnected) {
            return currentChannel
        }
        close()
        require(username.isNotBlank()) { "SFTP 连接需要填写用户名" }
        val jsch = JSch()
        val newSession = jsch.getSession(username, parsed.host, parsed.port).apply {
            setPassword(password)
            val cfg = Properties().apply {
                put("StrictHostKeyChecking", "no")
                put("PreferredAuthentications", "password,keyboard-interactive,publickey")
            }
            setConfig(cfg)
            connect(15_000)
        }
        val sftp = (newSession.openChannel("sftp") as ChannelSftp).apply { connect(15_000) }
        session = newSession
        channel = sftp
        return sftp
    }

    private fun <T> withSftp(block: (ChannelSftp) -> T): T = synchronized(lock) {
        block(ensureChannel())
    }

    private fun ensureParentLocked(sftp: ChannelSftp, fullPath: String) {
        val parent = fullPath.substringBeforeLast('/', "")
        if (parent.isEmpty() || parent == "/" || parent in ensuredParents) return
        val parts = parent.trim('/').split('/').filter(String::isNotEmpty)
        var current = ""
        for (part in parts) {
            checkCancellation()
            current += "/$part"
            if (current in ensuredParents) continue
            val existsNow = try {
                sftp.stat(current).isDir
            } catch (_: SftpException) {
                false
            }
            if (!existsNow) {
                try {
                    sftp.mkdir(current)
                } catch (e: SftpException) {
                    if (runCatching { sftp.stat(current).isDir }.getOrDefault(false)) {
                        // Created concurrently or already exists.
                    } else throw e
                }
            }
            ensuredParents.add(current)
        }
    }

    override fun checkConnection() {
        withSftp { sftp ->
            val root = parsed.basePath
            try {
                check(sftp.stat(root).isDir) { "SFTP 根目录不是文件夹：$root" }
            } catch (e: SftpException) {
                if (e.id == ChannelSftp.SSH_FX_NO_SUCH_FILE) {
                    ensureParentLocked(sftp, "$root/.probe")
                } else {
                    throw IllegalStateException("SFTP 连接失败：${e.message ?: "无法访问目录"}", e)
                }
            }
        }
    }

    override fun exists(path: String): Boolean = withSftp { sftp ->
        try {
            sftp.stat(remotePath(path))
            true
        } catch (e: SftpException) {
            if (e.id == ChannelSftp.SSH_FX_NO_SUCH_FILE) false else throw e
        }
    }

    override fun statSize(path: String): Long? = withSftp { sftp ->
        try {
            val attrs = sftp.stat(remotePath(path))
            if (attrs.isDir) null else attrs.size
        } catch (e: SftpException) {
            if (e.id == ChannelSftp.SSH_FX_NO_SUCH_FILE) null else throw e
        }
    }

    override fun putFile(path: String, file: File) = putFile(path, file, null)

    override fun putFile(path: String, file: File, expected: FileDigest?) {
        val target = remotePath(path)
        val tempTarget = "$target.multisync.part"
        val total = file.length()
        val tracker = TransferTracker(TransferDirection.UPLOAD, path, total, onTransfer)
        withSftp { sftp ->
            ensureParentLocked(sftp, target)
            tracker.start()
            try {
                file.inputStream().buffered(128 * 1024).use { input ->
                    sftp.put(tempTarget, ChannelSftp.OVERWRITE).use { output ->
                        val buf = ByteArray(128 * 1024)
                        while (true) {
                            checkCancellation()
                            val n = input.read(buf)
                            if (n < 0) break
                            if (n > 0) {
                                output.write(buf, 0, n)
                                tracker.add(n.toLong())
                            }
                        }
                        output.flush()
                    }
                }
                tracker.waiting()
                runCatching { sftp.rm(target) }
                sftp.rename(tempTarget, target)
                tracker.complete()
            } catch (e: Exception) {
                runCatching { sftp.rm(tempTarget) }
                tracker.failed()
                throw e
            }
        }
    }

    override fun putBytes(path: String, bytes: ByteArray) {
        val target = remotePath(path)
        withSftp { sftp ->
            ensureParentLocked(sftp, target)
            sftp.put(ByteArrayInputStream(bytes), target, ChannelSftp.OVERWRITE)
        }
    }

    override fun open(path: String): InputStream {
        val target = remotePath(path)
        val tracked = !path.endsWith(".json", ignoreCase = true)
        return withSftp { sftp ->
            val size = runCatching { sftp.stat(target).size }.getOrNull()
            val tracker = TransferTracker(TransferDirection.DOWNLOAD, path, size, if (tracked) onTransfer else ({ _ -> }))
            tracker.start()
            // Buffer small JSON reads into memory so the synchronized SFTP channel is released immediately;
            // stream large files through a dedicated SFTP channel on the same SSH session.
            if (!tracked && (size == null || size <= 4 * 1024 * 1024)) {
                val data = sftp.get(target).use { it.readBytes() }
                tracker.add(data.size.toLong())
                tracker.complete()
                return@withSftp ByteArrayInputStream(data)
            }
            val currentSession = checkNotNull(session)
            val streamChannel = (currentSession.openChannel("sftp") as ChannelSftp).apply { connect(15_000) }
            val raw = try {
                streamChannel.get(target)
            } catch (e: Exception) {
                runCatching { streamChannel.disconnect() }
                tracker.failed()
                throw e
            }
            object : FilterInputStream(raw) {
                override fun read(): Int = measured { super.read().also { if (it >= 0) tracker.add(1) else tracker.complete() } }
                override fun read(b: ByteArray, off: Int, len: Int): Int = measured {
                    super.read(b, off, len).also { if (it > 0) tracker.add(it.toLong()) else if (it < 0) tracker.complete() }
                }
                private fun measured(op: () -> Int): Int = try { checkCancellation(); op() } catch (e: Exception) { tracker.failed(); throw e }
                override fun close() {
                    try { super.close() } finally {
                        runCatching { streamChannel.disconnect() }
                        tracker.closed()
                    }
                }
            }
        }
    }

    override fun list(path: String): List<RemoteEntry> = withSftp { sftp ->
        val target = remotePath(path)
        val entries = try {
            @Suppress("UNCHECKED_CAST")
            sftp.ls(target) as java.util.Vector<ChannelSftp.LsEntry>
        } catch (e: SftpException) {
            if (e.id == ChannelSftp.SSH_FX_NO_SUCH_FILE) return@withSftp emptyList()
            throw e
        }
        ensuredParents.add(target)
        entries.mapNotNull { entry ->
            val name = entry.filename
            if (name == "." || name == "..") return@mapNotNull null
            val attrs = entry.attrs
            val etag = "\"${attrs.size}-${attrs.mTime}\""
            RemoteEntry(name = name, isDirectory = attrs.isDir, size = attrs.size, etag = etag)
        }
    }

    override fun delete(path: String): Boolean = withSftp { sftp ->
        val target = remotePath(path)
        try {
            val attrs = sftp.stat(target)
            if (attrs.isDir) sftp.rmdir(target) else sftp.rm(target)
            true
        } catch (e: SftpException) {
            if (e.id == ChannelSftp.SSH_FX_NO_SUCH_FILE) true else throw e
        }
    }

    override fun close() = synchronized(lock) {
        runCatching { channel?.disconnect() }
        runCatching { session?.disconnect() }
        channel = null
        session = null
    }
}

/**
 * Factory opening either [SftpCloudGateway] (for `sftp://` URLs) or [WebDavClient] (for HTTP/HTTPS WebDAV).
 */
fun openCloudGateway(
    baseUrl: String,
    username: String,
    password: String,
    allowHttp: Boolean = false,
    onTransfer: (TransferProgress) -> Unit = {},
    preferOpenListUpload: Boolean = false,
    onUploadEvent: (String, String) -> Unit = { _, _ -> },
    secureTunnel: Boolean = false,
    callListener: okhttp3.EventListener? = null,
): CloudGateway = if (isSftpUrl(baseUrl)) {
    SftpCloudGateway(baseUrl, username, password, onTransfer)
} else {
    WebDavClient(
        baseUrl = baseUrl,
        username = username,
        password = password,
        allowHttp = allowHttp,
        onTransfer = onTransfer,
        preferOpenListUpload = preferOpenListUpload,
        onUploadEvent = onUploadEvent,
        secureTunnel = secureTunnel,
        callListener = callListener,
    )
}
