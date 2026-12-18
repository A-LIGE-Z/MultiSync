package dev.multisync.app.sync

import dev.multisync.core.TransferDirection
import dev.multisync.core.TransferPhase
import dev.multisync.core.TransferProgress

enum class SyncScope { ALL, APPS, BACKUPS }

data class SyncRoundProgress(val total: Int, val handled: Int = 0, val issues: Int = 0) {
    val fraction: Float? get() = total.takeIf { it > 0 }?.let { handled.toFloat().div(it).coerceIn(0f, 1f) }
}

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
    val round: SyncRoundProgress? = null,
)

internal fun visibleSyncTask(scope: SyncScope, transfer: SyncTransferState, queued: Boolean, cancelling: Boolean): SyncTransferState? = when {
    transfer.active && !transfer.manualDownload -> transfer
    queued || cancelling -> SyncTransferState(active = true, scope = scope,
        category = if (scope == SyncScope.BACKUPS) "文件备份" else "软件检查",
        queued = true, cancelling = cancelling, canCancel = !cancelling)
    else -> null
}

internal fun SyncTransferState.roundProgressLabel(): String? = round?.let { batch ->
    val unit = if (scope == SyncScope.APPS) "个软件" else "条规则"
    "整轮已处理 ${batch.handled}/${batch.total} $unit" + if (batch.issues > 0) " · ${batch.issues} 项需重试" else ""
}

internal fun SyncTransferState.taskStatusLabel(): String {
    val progress = network
    return when {
        cancelling -> "正在取消…"
        queued -> "等待开始"
        finishingRestore -> "正在写入应用数据"
        progress?.phase == TransferPhase.WAITING || stage.startsWith("等待网盘") || stage == "等待服务器确认" -> "等待服务器处理"
        stage.contains("安装更新") -> "正在安装更新"
        stage.contains("压缩") -> "正在压缩"
        stage.contains("打包") -> "正在打包"
        stage.contains("检查私有目录内容") -> "正在比较备份内容"
        stage.contains("准备本地副本") -> "正在准备本地副本"
        stage.contains("提交") -> "正在保存备份记录"
        stage.contains("校验") || stage.contains("回读") ||
            (progress?.phase == TransferPhase.TRANSFERRING && direction == TransferDirection.UPLOAD && progress.direction == TransferDirection.DOWNLOAD) -> "正在校验"
        stage == "下载完成" || stage == "上传完成" -> "正在收尾"
        stage.contains("连接") && stage.contains("通道") -> "正在连接服务器"
        stage.contains("扫描") -> "正在扫描文件"
        stage.startsWith("读取远端版本 ") -> stage
        stage.contains("索引") -> "正在更新索引"
        stage.contains("远端版本") || stage == "检查更新" -> "正在对比远端版本"
        stage.contains("上传") && !stage.contains("通道") && !stage.contains("跳过") ||
             (progress?.direction == TransferDirection.UPLOAD && progress.phase == TransferPhase.TRANSFERRING) -> "正在上传"
        stage.contains("下载") && !stage.contains("通道") ||
             (progress?.direction == TransferDirection.DOWNLOAD && progress.phase == TransferPhase.TRANSFERRING) -> "正在下载"
        stage.contains("对比") || stage.contains("检查") || stage.contains("读取") -> "正在检查"
        stage.contains("保存") -> "正在保存"
        else -> "正在准备"
    }
}

/** Current-file bytes are useful only during an actual transfer, never during server-side processing. */
internal fun SyncTransferState.currentFileTransfer(): TransferProgress? = network?.takeIf {
    !cancelling && !queued && !finishingRestore && it.phase == TransferPhase.TRANSFERRING &&
        taskStatusLabel() in setOf("正在上传", "正在下载", "正在校验")
}
