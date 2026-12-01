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

    @Test fun wholeRoundCountsHandledItemsEvenWhenCurrentFileFinishes() {
        val transfer = SyncTransferState(active = true, scope = SyncScope.BACKUPS,
            round = SyncRoundProgress(total = 4, handled = 2, issues = 1), network = progress(TransferDirection.UPLOAD))
        assertEquals("整轮已处理 2/4 条规则 · 1 项需重试", transfer.roundProgressLabel())
        assertEquals(0.5f, transfer.round?.fraction)
        assertEquals(0.2f, transfer.currentFileTransfer()?.fraction)
        val waiting = transfer.copy(stage = "等待网盘写入完成", network = transfer.network?.copy(bytes = 50, phase = TransferPhase.WAITING))
        assertEquals("等待服务器处理", waiting.taskStatusLabel())
        assertEquals("等待服务器处理", waiting.copy(network = null).taskStatusLabel())
        assertNull(waiting.currentFileTransfer())
        assertEquals(0.5f, waiting.round?.fraction)
    }

    @Test fun preparationStagesDoNotClaimAnUploadIsUnderway() {
        val state = SyncTransferState(active = true, stage = "压缩私有目录归档")
        assertEquals("正在压缩", state.taskStatusLabel())
        assertEquals("正在比较备份内容", state.copy(stage = "检查私有目录内容").taskStatusLabel())
        assertEquals("正在对比远端版本", state.copy(stage = "读取远端版本与对比").taskStatusLabel())
        assertNull(state.currentFileTransfer())
    }

    private fun progress(direction: TransferDirection) = TransferProgress(direction, "demo.apk", 10, 50, 1000, TransferPhase.TRANSFERRING)
}
