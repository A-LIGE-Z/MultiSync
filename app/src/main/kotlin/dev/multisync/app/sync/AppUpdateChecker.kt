package dev.multisync.app.sync

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject

internal data class ReleaseCheckResult(
    val tag: String,
    val apkUrl: String?,
    val apkName: String?,
    val winningProxy: String? = null,
)

internal data class UpdateProbeCandidate(
    val url: String,
    val proxy: String?,
    val isApi: Boolean,
)

internal object AppUpdateChecker {
    private val RELEASE_TAG_REGEX = Regex("""/releases/tag/(v?\d+\.\d+[A-Za-z0-9._-]*)""")
    private val VERSION_TAG_REGEX = Regex("""^v?\d+\.\d+[A-Za-z0-9._-]*$""")

    fun newCheckClient(base: OkHttpClient? = null): OkHttpClient =
        (base?.newBuilder() ?: OkHttpClient.Builder())
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .callTimeout(6, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()

    fun buildCandidates(repo: String, rawProxies: String): List<UpdateProbeCandidate> {
        val apiUrl = "https://api.github.com/repos/$repo/releases/latest"
        val webUrl = "https://github.com/$repo/releases/latest"
        val proxies = rawProxies.lineSequence()
            .map(String::trim)
            .filter { it.startsWith("https://") }
            .map { if (it.endsWith("/")) it else "$it/" }
            .distinct()
            .take(6)
            .toList()
        return buildList {
            add(UpdateProbeCandidate(apiUrl, proxy = null, isApi = true))
            add(UpdateProbeCandidate(webUrl, proxy = null, isApi = false))
            for (proxy in proxies) {
                add(UpdateProbeCandidate(proxy + webUrl, proxy = proxy, isApi = false))
                add(UpdateProbeCandidate(proxy + apiUrl, proxy = proxy, isApi = true))
            }
        }
    }

    fun parseReleaseResponse(
        repo: String,
        finalUrl: String,
        body: String,
        isApi: Boolean,
        winningProxy: String? = null,
    ): ReleaseCheckResult? {
        val trimmed = body.trim()
        if (trimmed.startsWith("{")) {
            val obj = runCatching { JSONObject(trimmed) }.getOrNull() ?: return null
            val tag = obj.optString("tag_name").trim()
            if (!VERSION_TAG_REGEX.matches(tag)) return null
            var apkUrl: String? = null
            var apkName: String? = null
            val assets = obj.optJSONArray("assets")
            if (assets != null) {
                for (i in 0 until assets.length()) {
                    val asset = assets.optJSONObject(i) ?: continue
                    val n = asset.optString("name")
                    if (n.endsWith(".apk", ignoreCase = true)) {
                        apkUrl = asset.optString("browser_download_url").takeIf { it.startsWith("https://") }
                        apkName = n
                        break
                    }
                }
            }
            if (!isApi && apkUrl == null) {
                apkName = "app-release.apk"
                apkUrl = "https://github.com/$repo/releases/download/$tag/app-release.apk"
            }
            return ReleaseCheckResult(tag, apkUrl, apkName, winningProxy)
        }
        if (!isApi) {
            val tag = RELEASE_TAG_REGEX.find(finalUrl)?.groupValues?.getOrNull(1)
                ?: RELEASE_TAG_REGEX.find(trimmed)?.groupValues?.getOrNull(1)
            if (tag != null && VERSION_TAG_REGEX.matches(tag)) {
                return ReleaseCheckResult(
                    tag = tag,
                    apkUrl = "https://github.com/$repo/releases/download/$tag/app-release.apk",
                    apkName = "app-release.apk",
                    winningProxy = winningProxy,
                )
            }
        }
        return null
    }

    /**
     * Races all direct & mirror update endpoints concurrently. The first valid response wins and
     * immediately cancels every slower/stalled request, bounding worst-case latency to [timeoutMillis].
     */
    suspend fun fetchLatest(
        client: OkHttpClient,
        repo: String,
        candidates: List<UpdateProbeCandidate>,
        timeoutMillis: Long = 7_500L,
    ): ReleaseCheckResult? {
        if (candidates.isEmpty()) error("未配置更新检查源")
        val calls = ConcurrentHashMap.newKeySet<Call>()
        val resultDeferred = CompletableDeferred<Result<ReleaseCheckResult?>>()
        val remaining = AtomicInteger(candidates.size)
        var lastError: Exception? = null
        var sawApi404 = false
        val lock = Any()

        val raceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            candidates.forEach { candidate ->
                raceScope.launch {
                    try {
                        val accept = if (candidate.isApi) "application/vnd.github+json" else "application/json"
                        val request = Request.Builder()
                            .url(candidate.url)
                            .header("Accept", accept)
                            .header("User-Agent", "MultiSync")
                            .build()
                        val call = client.newCall(request)
                        calls.add(call)
                        try {
                            call.execute().use { response ->
                                if (candidate.isApi && candidate.proxy == null && response.code == 404) {
                                    synchronized(lock) { sawApi404 = true }
                                } else if (response.isSuccessful) {
                                    val text = response.body?.string().orEmpty()
                                    val parsed = parseReleaseResponse(
                                        repo = repo,
                                        finalUrl = response.request.url.toString(),
                                        body = text,
                                        isApi = candidate.isApi,
                                        winningProxy = candidate.proxy,
                                    )
                                    if (parsed != null) {
                                        if (resultDeferred.complete(Result.success(parsed))) {
                                            calls.forEach { if (it !== call) it.cancel() }
                                        }
                                        return@launch
                                    }
                                } else {
                                    synchronized(lock) {
                                        if (lastError == null) lastError = IllegalStateException("GitHub 返回 HTTP ${response.code}")
                                    }
                                }
                            }
                        } finally {
                            calls.remove(call)
                        }
                    } catch (error: Exception) {
                        synchronized(lock) {
                            if (lastError == null) lastError = error
                        }
                    }
                    if (remaining.decrementAndGet() == 0 && !resultDeferred.isCompleted) {
                        val terminal = synchronized(lock) {
                            when {
                                sawApi404 -> Result.success(null)
                                else -> Result.failure(lastError ?: IllegalStateException("GitHub 检查更新失败"))
                            }
                        }
                        resultDeferred.complete(terminal)
                    }
                }
            }
            val settled = withTimeoutOrNull(timeoutMillis) { resultDeferred.await() }
                ?: error("检查更新超时，请检查网络或代理设置")
            return settled.getOrThrow()
        } finally {
            calls.forEach { it.cancel() }
            raceScope.cancel()
        }
    }
}
