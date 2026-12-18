package dev.multisync.app

import android.content.Intent
import android.net.Uri
import dev.multisync.app.ui.SyncViewModel
import dev.multisync.app.ui.buildApkInstallIntent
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
}
