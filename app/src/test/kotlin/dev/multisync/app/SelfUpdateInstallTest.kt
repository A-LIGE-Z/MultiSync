package dev.multisync.app

import android.content.Intent
import android.net.Uri
import dev.multisync.app.sync.AppUpdateChecker
import dev.multisync.app.sync.UpdateProbeCandidate
import dev.multisync.app.ui.SyncViewModel
import dev.multisync.app.ui.buildApkInstallIntent
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class SelfUpdateInstallTest {
    @Test
    fun buildApkInstallIntentConfiguresActivityAndBackgroundFlagsProperly() {
        val uri = Uri.parse("content://dev.multisync.app.fileprovider/cache/install-update-0.1.70.apk")

        val fromActivity = buildApkInstallIntent(uri, "多端同步_0.1.70.apk", fromActivity = true)
        assertEquals(Intent.ACTION_VIEW, fromActivity.action)
        assertEquals(uri, fromActivity.data)
        assertEquals("application/vnd.android.package-archive", fromActivity.type)
        assertTrue(fromActivity.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
        assertEquals(0, fromActivity.flags and Intent.FLAG_ACTIVITY_NEW_TASK)
        assertEquals(uri, fromActivity.clipData?.getItemAt(0)?.uri)

        val fromBackground = buildApkInstallIntent(uri, "多端同步_0.1.70.apk", fromActivity = false)
        assertTrue(fromBackground.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
        assertTrue(fromBackground.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
    }

    @Test
    fun pendingInstallQueueConsumesOnlyMatchingRequestId() {
        val app = RuntimeEnvironment.getApplication() as SyncApplication
        val vm = SyncViewModel(app)
        val firstUri = Uri.parse("content://dev.multisync.app.fileprovider/cache/install-update-1.apk")
        val secondUri = Uri.parse("content://dev.multisync.app.fileprovider/cache/install-update-2.apk")

        vm.requestInstall(firstUri, "first.apk", "Download/MultiSync/first.apk")
        val first = vm.pendingInstall.value
        assertNotNull(first)
        assertEquals(firstUri, first!!.uri)

        vm.requestInstall(secondUri, "second.apk", "Download/MultiSync/second.apk")
        val second = vm.pendingInstall.value
        assertNotNull(second)
        assertEquals(secondUri, second!!.uri)

        // Consuming an outdated request id must not clear the newer install request.
        vm.consumePendingInstall(first.id)
        assertEquals(second.id, vm.pendingInstall.value?.id)

        vm.consumePendingInstall(second.id)
        assertNull(vm.pendingInstall.value)
    }

    @Test
    fun parseReleaseResponseHandlesApiJsonWebJsonRedirectHtmlAndRejectsGarbage() {
        val repo = "A-LIGE-Z/MultiSync"
        val apiParsed = AppUpdateChecker.parseReleaseResponse(
            repo = repo,
            finalUrl = "https://api.github.com/repos/$repo/releases/latest",
            body = """{"tag_name":"v0.1.74","assets":[{"name":"custom.apk","browser_download_url":"https://github.com/$repo/releases/download/v0.1.74/custom.apk"}]}""",
            isApi = true,
        )
        assertEquals("v0.1.74", apiParsed?.tag)
        assertEquals("https://github.com/$repo/releases/download/v0.1.74/custom.apk", apiParsed?.apkUrl)

        val webJsonParsed = AppUpdateChecker.parseReleaseResponse(
            repo = repo,
            finalUrl = "https://ghproxy.net/https://github.com/$repo/releases/latest",
            body = """{"id":1,"tag_name":"v0.1.74","update_url":"/$repo/releases/tag/v0.1.74"}""",
            isApi = false,
            winningProxy = "https://ghproxy.net/",
        )
        assertEquals("v0.1.74", webJsonParsed?.tag)
        assertEquals("https://github.com/$repo/releases/download/v0.1.74/app-release.apk", webJsonParsed?.apkUrl)
        assertEquals("https://ghproxy.net/", webJsonParsed?.winningProxy)

        val htmlParsed = AppUpdateChecker.parseReleaseResponse(
            repo = repo,
            finalUrl = "https://gh-proxy.com/https://github.com/$repo/releases/tag/v0.1.74",
            body = "<html><title>Release v0.1.74</title></html>",
            isApi = false,
            winningProxy = "https://gh-proxy.com/",
        )
        assertEquals("v0.1.74", htmlParsed?.tag)
        assertEquals("https://github.com/$repo/releases/download/v0.1.74/app-release.apk", htmlParsed?.apkUrl)

        assertNull(
            AppUpdateChecker.parseReleaseResponse(
                repo = repo,
                finalUrl = "https://broken-proxy.example/",
                body = "<html><body>Proxy homepage error</body></html>",
                isApi = false,
            ),
        )
    }

    @Test
    fun fetchLatestRacesCandidatesInParallelWithoutWaitingForStalledSources() = runBlocking {
        val server = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                    "/slow" -> MockResponse()
                        .setHeadersDelay(4, TimeUnit.SECONDS)
                        .setResponseCode(504)
                    "/fast" -> MockResponse()
                        .setResponseCode(200)
                        .setBody("""{"tag_name":"v0.1.74"}""")
                    else -> MockResponse().setResponseCode(404)
                }
            }
            start()
        }
        try {
            val client = AppUpdateChecker.newCheckClient()
            val candidates = listOf(
                UpdateProbeCandidate(server.url("/slow").toString(), proxy = null, isApi = true),
                UpdateProbeCandidate(server.url("/fast").toString(), proxy = "https://ghproxy.net/", isApi = false),
            )
            val started = System.nanoTime()
            val result = AppUpdateChecker.fetchLatest(client, "A-LIGE-Z/MultiSync", candidates, timeoutMillis = 5_000L)
            val elapsedMs = (System.nanoTime() - started) / 1_000_000L

            assertNotNull(result)
            assertEquals("v0.1.74", result!!.tag)
            assertEquals("https://ghproxy.net/", result.winningProxy)
            assertTrue("Expected fast parallel win under 2000ms, got ${elapsedMs}ms", elapsedMs < 2_000L)
        } finally {
            server.shutdown()
        }
    }
}
