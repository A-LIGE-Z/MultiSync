package dev.multisync.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Stop
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.multisync.app.sync.SyncScope
import dev.multisync.app.sync.SyncTransferState
import dev.multisync.app.sync.taskStatusLabel
import dev.multisync.core.TransferDirection
import dev.multisync.core.TransferPhase
import java.util.Locale
import kotlin.math.roundToInt
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.theme.MiuixTheme

internal fun SyncTransferState.cancellationAction(action: () -> Unit): (() -> Unit)? =
    action.takeIf { canCancel || cancelling }

@Composable
internal fun ScopeTaskButton(model: SyncViewModel, scope: SyncScope, modifier: Modifier = Modifier) {
    val isSoftware = scope == SyncScope.APPS
    val task by (if (isSoftware) model.appsTask else model.backupsTask).collectAsStateWithLifecycle()
    val current = task
    val action: () -> Unit = if (current != null) {
        if (isSoftware) model::cancelAppsSync else model::cancelBackupsSync
    } else {
        if (isSoftware) model::syncNowSoftware else model::syncNowBackups
    }
    val enabled = current == null || current.canCancel && !current.cancelling
    val label = when {
        current != null && !enabled -> current.taskStatusLabel()
        current != null -> "取消当前任务"
        isSoftware -> "立即检查软件"
        else -> "立即检查文件备份"
    }
    val colors = MiuixTheme.colorScheme
    Box(modifier.size(54.dp).clip(CircleShape).background(colors.secondaryContainer)
        .clickable(enabled = enabled, onClickLabel = label, role = Role.Button, onClick = action), contentAlignment = Alignment.Center) {
        Icon(if (current == null) Icons.Outlined.PlayArrow else Icons.Outlined.Stop, label, Modifier.size(28.dp),
            tint = if (enabled) colors.primary else colors.onSurfaceVariantSummary)
    }
}

@Composable
internal fun TransferCard(
    state: SyncTransferState,
    cancel: (() -> Unit)? = null,
    cancelLabel: String = "取消当前任务",
    onClick: (() -> Unit)? = null,
) {
    val locale = LocalConfiguration.current.locales[0]
    val colors = MiuixTheme.colorScheme
    val title = state.category.ifBlank { if (state.direction == TransferDirection.DOWNLOAD) "下载" else "上传" }
    val status = state.taskStatusLabel()
    val progress = state.network?.takeIf { !state.cancelling && !state.queued && !state.finishingRestore &&
        it.phase == TransferPhase.TRANSFERRING && status in setOf("正在上传", "正在下载", "正在校验") }
    val fraction = progress?.fraction
    val cardModifier = if (onClick != null) Modifier.clickable(onClickLabel = "查看传输记录", onClick = onClick) else Modifier
    UiCard(cardModifier, PaddingValues(14.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            AppText(title, Modifier.weight(1f), size = 14.sp, weight = FontWeight.SemiBold, maxLines = 1)
            AppText(status, size = 12.sp, color = colors.primary, maxLines = 1)
        }
        val subject = listOf(state.ruleName, state.fileName).filter { it.isNotBlank() && it != title }.distinct().joinToString(" · ")
        if (subject.isNotBlank() || state.fileCount > 1) {
            Spacer(Modifier.height(4.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                AppText(subject, Modifier.weight(1f), size = 12.sp, color = colors.onSurfaceVariantSummary, maxLines = 2)
                if (state.fileCount > 1) AppText("文件 ${state.fileIndex}/${state.fileCount}", size = 11.sp, color = colors.onSurfaceVariantSummary)
            }
        }
        if (progress != null && (progress.bytes > 0 || fraction != null)) {
            Spacer(Modifier.height(8.dp))
            if (fraction != null) {
                Box(Modifier.fillMaxWidth().height(5.dp).clip(RoundedCornerShape(3.dp)).background(colors.surfaceContainerHigh)) {
                    Box(Modifier.fillMaxWidth(fraction).fillMaxHeight().background(colors.primary))
                }
                Spacer(Modifier.height(5.dp))
            }
            val size = formatBytes(progress.bytes.toDouble(), locale)
            val total = progress.totalBytes?.let { " / ${formatBytes(it.toDouble(), locale)}" }.orEmpty()
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                AppText(size + total, Modifier.weight(1f), size = 11.sp, maxLines = 1)
                if (fraction != null) AppText("${(fraction * 100).roundToInt()}%", size = 11.sp)
                if (progress.bytesPerSecond > 0) AppText("${formatBytes(progress.bytesPerSecond, locale)}/s", size = 11.sp)
            }
        }
        if (state.finishingRestore) {
            Spacer(Modifier.height(6.dp))
            AppText("请等待写入完成，此时不能取消。", size = 11.sp, color = colors.onSurfaceVariantSummary)
        }
        if (cancel != null) {
            Spacer(Modifier.height(8.dp))
            ActionButton(if (state.cancelling) "正在取消…" else cancelLabel, cancel, Modifier.fillMaxWidth(),
                primary = false, compact = true, enabled = !state.cancelling)
        }
    }
}

private fun formatBytes(bytes: Double, locale: Locale): String {
    val units = arrayOf("B", "KB", "MB", "GB")
    var amount = bytes
    var index = 0
    while (amount >= 1024 && index < units.lastIndex) { amount /= 1024; index++ }
    return if (index == 0) "${amount.toLong()} B" else "${String.format(locale, "%.1f", amount)} ${units[index]}"
}
