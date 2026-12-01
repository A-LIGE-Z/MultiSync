package dev.multisync.app.sync

import dev.multisync.core.TransferDirection
import dev.multisync.core.TransferPhase
import dev.multisync.core.TransferProgress
import org.junit.Assert.*
import org.junit.Test

class SyncTaskStatusTest {
    @Test fun queuedCheckIsNotMistakenForAnApkDownloadAlreadyRunning() {
        val transfer = SyncTransferState(active = true, manualDownload = true, direction = TransferDirection.DOWNLOAD)
        assertNull(visibleSyncTask(SyncScope.APPS, transfer, queued = false, cancelling = false))
        val queued = requireNotNull(visibleSyncTask(SyncScope.APPS, transfer, queued = true, cancelling = false))
        assertEquals("软件检查", queued.category)
        assertEquals("等待开始", queued.taskStatusLabel())
        assertTrue(queued.canCancel)
    }

    @Test fun cancellationStatusOverridesAnOlderNetworkUpdate() {
        val upload = progress(TransferDirection.UPLOAD)
        val running = SyncTransferState(active = true, category = "文件备份", network = upload, canCancel = true)
        assertEquals("正在上传", running.taskStatusLabel())
        val stopping = running.copy(canCancel = false, cancelling = true)
        assertEquals("正在取消…", stopping.taskStatusLabel())
        assertEquals(stopping, visibleSyncTask(SyncScope.BACKUPS, stopping, queued = true, cancelling = false))
        assertNull(visibleSyncTask(SyncScope.BACKUPS, stopping.copy(active = false), queued = false, cancelling = false))
    }

    @Test fun verificationAndRestoreDoNotLookLikeNewDownloads() {
        val checking = SyncTransferState(active = true, stage = "远端回读", network = progress(TransferDirection.DOWNLOAD))
        assertEquals("正在校验", checking.taskStatusLabel())
        assertEquals("等待服务器处理", checking.copy(network = checking.network?.copy(phase = TransferPhase.WAITING)).taskStatusLabel())
        val restore = checking.copy(finishingRestore = true, canCancel = false)
        assertEquals("正在写入应用数据", restore.taskStatusLabel())
        assertFalse(restore.canCancel)
    }

    private fun progress(direction: TransferDirection) = TransferProgress(direction, "demo.apk", 10, 50, 1000, TransferPhase.TRANSFERRING)
}
