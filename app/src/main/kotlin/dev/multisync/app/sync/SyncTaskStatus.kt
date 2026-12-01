package dev.multisync.app.sync

import dev.multisync.core.TransferDirection
import dev.multisync.core.TransferPhase
import dev.multisync.core.TransferProgress

enum class SyncScope { ALL, APPS, BACKUPS }

data class SyncTransferState(
    val active: Boolean = false,
    val ruleName: String = "",
    val fileName: String = "",
    val fileIndex: Int = 0,
    val fileCount: Int = 0,
    val stage: String = "",
    val network: TransferProgress? = null,
    val error: String = "",
    val manualDownload: Boolean = false,
    val scope: SyncScope = SyncScope.ALL,
    val direction: TransferDirection = TransferDirection.UPLOAD,
    val category: String = "",
    val queued: Boolean = false,
    val cancelling: Boolean = false,
    val canCancel: Boolean = false,
    val finishingRestore: Boolean = false,
)

internal fun visibleSyncTask(scope: SyncScope, transfer: SyncTransferState, queued: Boolean, cancelling: Boolean): SyncTransferState? = when {
    transfer.active && !transfer.manualDownload -> transfer
    queued || cancelling -> SyncTransferState(active = true, scope = scope,
        category = if (scope == SyncScope.BACKUPS) "文件备份" else "软件检查",
        queued = true, cancelling = cancelling, canCancel = !cancelling)
    else -> null
}

internal fun SyncTransferState.taskStatusLabel(): String {
    val progress = network
    return when {
        cancelling -> "正在取消…"
        queued -> "等待开始"
        finishingRestore -> "正在写入应用数据"
        progress?.phase == TransferPhase.WAITING || stage.contains("等待网盘") -> "等待服务器处理"
        stage.contains("校验") || progress?.let { direction == TransferDirection.UPLOAD && it.direction == TransferDirection.DOWNLOAD && it.phase == TransferPhase.TRANSFERRING } == true -> "正在校验"
        stage == "下载完成" || stage == "上传完成" -> "正在收尾"
        stage.contains("安装更新") -> "正在安装更新"
        stage.contains("上传") && !stage.contains("通道") && !stage.contains("跳过") ||
            progress?.let { it.direction == TransferDirection.UPLOAD && it.phase == TransferPhase.TRANSFERRING } == true -> "正在上传"
        stage.contains("下载") && !stage.contains("通道") ||
            progress?.let { it.direction == TransferDirection.DOWNLOAD && it.phase == TransferPhase.TRANSFERRING } == true -> "正在下载"
        stage.contains("对比") || stage.contains("检查") || stage.contains("扫描") || stage.contains("读取") -> "正在检查"
        stage.contains("打包") -> "正在打包"
        stage.contains("保存") -> "正在保存"
        else -> "正在准备"
    }
}
