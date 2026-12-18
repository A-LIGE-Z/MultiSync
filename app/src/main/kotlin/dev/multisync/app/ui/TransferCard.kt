package dev.multisync.app.ui

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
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
import dev.multisync.app.sync.roundProgressLabel
import dev.multisync.app.sync.currentFileTransfer
import dev.multisync.core.TransferDirection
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
    val progress = state.currentFileTransfer()
    val fraction = progress?.fraction
    val cardModifier = if (onClick != null) Modifier.clickable(onClickLabel = "查看传输记录", onClick = onClick) else Modifier
    UiCard(cardModifier, PaddingValues(14.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            AppText(title, Modifier.weight(1f), size = 14.sp, weight = FontWeight.SemiBold, maxLines = 1)
            AppText(status, size = 12.sp, color = colors.primary, maxLines = 1)
        }
        state.roundProgressLabel()?.let { summary ->
            Spacer(Modifier.height(8.dp))
            AppText(summary, size = 12.sp, weight = FontWeight.Medium, maxLines = 2)
            state.round?.fraction?.let {
                Spacer(Modifier.height(4.dp))
                TaskProgressBar(it, accent = false)
            }
        }
        val subject = state.ruleName.takeIf { it.isNotBlank() && it != title && it != state.fileName }
        if (subject != null) {
            Spacer(Modifier.height(6.dp))
            AppText("正在处理：$subject", size = 12.sp, color = colors.onSurfaceVariantSummary, maxLines = 2)
        }
        if (state.fileName.isNotBlank()) {
            Spacer(Modifier.height(4.dp))
            val label = if (state.fileCount > 1) "文件 ${state.fileIndex}/${state.fileCount}" else "当前文件"
            AppText("$label：${state.fileName}", size = 12.sp, color = colors.onSurfaceVariantSummary, maxLines = 2)
        }
        val storagePercent = state.network?.storagePercent?.takeIf { !state.cancelling && status == "等待服务器处理" }
        if (storagePercent != null) {
            Spacer(Modifier.height(6.dp))
            AppText("网盘写入 ${storagePercent.coerceIn(0f, 100f).roundToInt()}%", size = 11.sp, color = colors.onSurfaceVariantSummary)
        } else if (status == "等待服务器处理") {
            Spacer(Modifier.height(6.dp))
            AppText("网盘尚未确认写入完成", size = 11.sp, color = colors.onSurfaceVariantSummary)
        }
        if (progress != null && (progress.bytes > 0 || fraction != null)) {
            Spacer(Modifier.height(8.dp))
            if (fraction != null) {
                TaskProgressBar(fraction, accent = true)
                Spacer(Modifier.height(5.dp))
            }
            val size = formatBytes(progress.bytes.toDouble(), locale)
            val total = progress.totalBytes?.let { " / ${formatBytes(it.toDouble(), locale)}" }.orEmpty()
            val eta = progress.totalBytes?.takeIf { it > progress.bytes && progress.bytesPerSecond > 1.0 }?.let { totalBytes ->
                formatEta((totalBytes - progress.bytes) / progress.bytesPerSecond)
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                AppText((if (status == "正在校验") "回读 " else "传输 ") + size + total, Modifier.weight(1f), size = 11.sp, maxLines = 1)
                if (fraction != null) AppText("${(fraction * 100).roundToInt()}%", size = 11.sp)
                if (progress.bytesPerSecond > 0) {
                    val speedText = "${formatBytes(progress.bytesPerSecond, locale)}/s" + if (eta != null) " · 剩 $eta" else ""
                    AppText(speedText, size = 11.sp, maxLines = 1)
                }
            }
        } else if (state.active && !state.cancelling && state.round?.fraction == null) {
            Spacer(Modifier.height(8.dp))
            IndeterminateProgressBar()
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

@Composable
private fun TaskProgressBar(fraction: Float, accent: Boolean) {
    val colors = MiuixTheme.colorScheme
    val animated by animateFloatAsState(
        targetValue = fraction.coerceIn(0f, 1f),
        animationSpec = tween(durationMillis = 180),
        label = "taskProgress",
    )
    Box(Modifier.fillMaxWidth().height(5.dp).clip(RoundedCornerShape(3.dp)).background(colors.surfaceContainerHigh)) {
        Box(Modifier.fillMaxWidth(animated).fillMaxHeight().background(colors.primary.copy(alpha = if (accent) 1f else 0.65f)))
    }
}

@Composable
private fun IndeterminateProgressBar() {
    val colors = MiuixTheme.colorScheme
    val transition = rememberInfiniteTransition(label = "indeterminate")
    val offset by transition.animateFloat(
        initialValue = -0.35f,
        targetValue = 1.0f,
        animationSpec = infiniteRepeatable(tween(1100, easing = LinearEasing), RepeatMode.Restart),
        label = "indeterminateOffset",
    )
    BoxWithConstraints(Modifier.fillMaxWidth().height(4.dp).clip(RoundedCornerShape(2.dp)).background(colors.surfaceContainerHigh)) {
        val barWidth = maxWidth * 0.35f
        Box(
            Modifier
                .offset(x = maxWidth * offset)
                .width(barWidth)
                .fillMaxHeight()
                .clip(RoundedCornerShape(2.dp))
                .background(colors.primary.copy(alpha = 0.72f)),
        )
    }
}

private fun formatEta(seconds: Double): String {
    val s = seconds.coerceAtLeast(0.0).roundToInt()
    return when {
        s < 60 -> "${s}秒"
        s < 3600 -> "${s / 60}分${s % 60}秒"
        else -> "${s / 3600}时${(s % 3600) / 60}分"
    }
}

private fun formatBytes(bytes: Double, locale: Locale): String {
    val units = arrayOf("B", "KB", "MB", "GB")
    var amount = bytes
    var index = 0
    while (amount >= 1024 && index < units.lastIndex) { amount /= 1024; index++ }
    return if (index == 0) "${amount.toLong()} B" else "${String.format(locale, "%.1f", amount)} ${units[index]}"
}
