package dev.multisync.app.sync

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.work.*
import dev.multisync.app.R
import dev.multisync.app.SyncApplication
import dev.multisync.app.data.Settings
import dev.multisync.core.AppRule
import dev.multisync.core.SyncJson
import dev.multisync.core.isLoopbackUrl
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.sample
import kotlinx.coroutines.FlowPreview
import android.app.PendingIntent
import dev.multisync.app.MainActivity

class SyncWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    private fun resolveScope(): SyncScope =
        inputData.getString("scope")?.let { runCatching { SyncScope.valueOf(it) }.getOrNull() } ?: SyncScope.ALL

    override suspend fun getForegroundInfo(): ForegroundInfo = foregroundInfo(resolveScope())

    private suspend fun safeSetForeground(info: ForegroundInfo) {
        try {
            setForeground(info)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Concurrent foreground promotion/notification updates may be rejected on some Android/OEM builds;
            // keep running the sync task instead of aborting doWork().
        }
    }

    @OptIn(FlowPreview::class)
    override suspend fun doWork(): Result = coroutineScope {
        val scope = resolveScope()
        safeSetForeground(foregroundInfo(scope))
        val application = applicationContext as SyncApplication
        val sourceFlow = when (scope) {
            SyncScope.APPS -> application.coordinator.appsTransfer
            SyncScope.BACKUPS -> application.coordinator.backupsTransfer
            SyncScope.ALL -> application.coordinator.transfer
        }
        val observer = launch {
            sourceFlow.sample(500L).collect { state -> safeSetForeground(foregroundInfo(scope, state)) }
        }
        try {
            if (application.coordinator.run(scope)) Result.success()
            else if (runAttemptCount < 3) Result.retry() else Result.failure()
        } finally { observer.cancel() }
    }

    private fun foregroundInfo(scope: SyncScope, state: SyncTransferState? = null): ForegroundInfo {
        val manager = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26) manager.createNotificationChannel(NotificationChannel("sync", "同步任务", NotificationManager.IMPORTANCE_LOW))
        @Suppress("DEPRECATION")
        val builder = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(applicationContext, "sync") else Notification.Builder(applicationContext)
        val title = when (scope) {
            SyncScope.APPS -> "软件检查"
            SyncScope.BACKUPS -> "文件备份检查"
            SyncScope.ALL -> "多端同步"
        }
        val defaultText = when (scope) {
            SyncScope.APPS -> "正在检查软件更新"
            SyncScope.BACKUPS -> "正在检查备份文件"
            SyncScope.ALL -> "正在检查软件更新和备份文件"
        }
        val notificationId = if (scope == SyncScope.BACKUPS) 1003 else 1001
        val progress = state?.takeIf { it.active && !it.cancelling }?.let { it.round?.fraction ?: it.currentFileTransfer()?.fraction }
        val notification = builder.setSmallIcon(R.drawable.ic_notification).setContentTitle(title)
            .setContentText(state?.takeIf { it.active }?.let { task ->
                listOfNotNull(task.roundProgressLabel(), task.taskStatusLabel(), task.fileName.ifBlank { task.ruleName })
                    .filter(String::isNotBlank).joinToString(" · ")
            } ?: defaultText)
            .setProgress(100, progress?.let { (it * 100).toInt() } ?: 0, state?.cancelling != true && progress == null)
            .setContentIntent(PendingIntent.getActivity(applicationContext, notificationId, Intent(applicationContext, MainActivity::class.java), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE))
            .setOnlyAlertOnce(true).setOngoing(true).build()
        return if (Build.VERSION.SDK_INT >= 29) ForegroundInfo(notificationId, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        else ForegroundInfo(notificationId, notification)
    }
}

object SyncScheduler {
    private const val LEGACY_PERIODIC = "periodic-sync"
    private const val PERIODIC_APPS = "periodic-sync-apps"
    private const val PERIODIC_BACKUPS = "periodic-sync-backups"
    private const val WEEKLY_APPS_PREFIX = "weekly-apps-"
    private const val WEEKLY_BACKUPS_PREFIX = "weekly-backups-"
    private const val MANUAL_ALL = "manual-sync"
    internal const val MANUAL_APPS = "manual-sync-apps"
    internal const val MANUAL_BACKUPS = "manual-sync-backups"

    private fun constraints(settings: Settings): Constraints = Constraints.Builder()
        .setRequiredNetworkType(
            when {
                isLoopbackUrl(settings.baseUrl) -> NetworkType.NOT_REQUIRED
                settings.unmeteredOnly -> NetworkType.UNMETERED
                else -> NetworkType.CONNECTED
            },
        ).build()

    private fun manualWorkName(scope: SyncScope): String = when (scope) {
        SyncScope.APPS -> MANUAL_APPS
        SyncScope.BACKUPS -> MANUAL_BACKUPS
        SyncScope.ALL -> MANUAL_ALL
    }

    fun schedule(context: Context, settings: Settings) {
        val manager = WorkManager.getInstance(context)
        manager.cancelUniqueWork(LEGACY_PERIODIC)
        for (day in 1..7) {
            manager.cancelUniqueWork(WEEKLY_APPS_PREFIX + day)
            manager.cancelUniqueWork(WEEKLY_BACKUPS_PREFIX + day)
        }
        if (settings.baseUrl.isBlank()) {
            manager.cancelUniqueWork(PERIODIC_APPS)
            manager.cancelUniqueWork(PERIODIC_BACKUPS)
            return
        }
        val constraint = constraints(settings)
        val weekly = settings.scheduleMode == "weekly" && settings.weeklyDays.isNotEmpty()
        if (weekly) {
            manager.cancelUniqueWork(PERIODIC_APPS)
            manager.cancelUniqueWork(PERIODIC_BACKUPS)
            settings.weeklyDays.filter { it in 1..7 }.distinct().forEach { day ->
                listOf(WEEKLY_APPS_PREFIX to SyncScope.APPS, WEEKLY_BACKUPS_PREFIX to SyncScope.BACKUPS).forEach { (prefix, scope) ->
                    val request = PeriodicWorkRequestBuilder<SyncWorker>(7, TimeUnit.DAYS)
                        .setInputData(workDataOf("scope" to scope.name))
                        .setConstraints(constraint)
                        .setInitialDelay(delayUntilWeekly(day, settings.weeklyHour, settings.weeklyMinute), TimeUnit.MILLISECONDS)
                        .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                        .build()
                    manager.enqueueUniquePeriodicWork(prefix + day, ExistingPeriodicWorkPolicy.UPDATE, request)
                }
            }
            return
        }
        val interval = settings.intervalMinutes.coerceAtLeast(15)
        listOf(PERIODIC_APPS to SyncScope.APPS, PERIODIC_BACKUPS to SyncScope.BACKUPS).forEach { (name, scope) ->
            val request = PeriodicWorkRequestBuilder<SyncWorker>(interval, TimeUnit.MINUTES)
                .setInputData(workDataOf("scope" to scope.name))
                .setConstraints(constraint)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .build()
            manager.enqueueUniquePeriodicWork(name, ExistingPeriodicWorkPolicy.UPDATE, request)
        }
    }

    private fun delayUntilWeekly(day: Int, hour: Int, minute: Int): Long {
        val now = java.util.Calendar.getInstance()
        val target = java.util.Calendar.getInstance().apply {
            set(java.util.Calendar.HOUR_OF_DAY, hour.coerceIn(0, 23))
            set(java.util.Calendar.MINUTE, minute.coerceIn(0, 59))
            set(java.util.Calendar.SECOND, 0)
            set(java.util.Calendar.MILLISECOND, 0)
        }
        target.set(java.util.Calendar.DAY_OF_WEEK, if (day == 7) java.util.Calendar.SUNDAY else java.util.Calendar.MONDAY + (day - 1))
        if (target.timeInMillis <= now.timeInMillis) target.add(java.util.Calendar.DATE, 7)
        return target.timeInMillis - now.timeInMillis
    }

    internal fun cancelQueued(context: Context, scope: SyncScope): Operation =
        WorkManager.getInstance(context).cancelUniqueWork(manualWorkName(scope))

    fun cancelNow(context: Context, scope: SyncScope = SyncScope.ALL) {
        val manager = WorkManager.getInstance(context)
        when (scope) {
            SyncScope.APPS -> manager.cancelUniqueWork(MANUAL_APPS)
            SyncScope.BACKUPS -> manager.cancelUniqueWork(MANUAL_BACKUPS)
            SyncScope.ALL -> {
                manager.cancelUniqueWork(MANUAL_ALL)
                manager.cancelUniqueWork(MANUAL_APPS)
                manager.cancelUniqueWork(MANUAL_BACKUPS)
            }
        }
    }

    fun now(context: Context, settings: Settings, scope: SyncScope = SyncScope.ALL) {
        // Software check and file backup check run in independent expedited WorkManager queues so they execute concurrently.
        val networkType = if (isLoopbackUrl(settings.baseUrl)) NetworkType.NOT_REQUIRED else NetworkType.CONNECTED
        val request = OneTimeWorkRequestBuilder<SyncWorker>()
            .setInputData(workDataOf("scope" to scope.name))
            .setConstraints(Constraints.Builder().setRequiredNetworkType(networkType).build())
            .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(manualWorkName(scope), ExistingWorkPolicy.REPLACE, request)
    }
}

class PackageChangeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_PACKAGE_ADDED && intent.action != Intent.ACTION_PACKAGE_REPLACED) return
        if (intent.data?.scheme != "package") return
        val changed = intent.data?.schemeSpecificPart ?: return
        if (changed == context.packageName) return
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val application = context.applicationContext as SyncApplication
                val matches = application.database.dao().rules().any {
                    it.kind == "app" && runCatching { SyncJson.decodeFromString<AppRule>(it.payload) }
                        .getOrNull()?.let { rule -> rule.enabled && rule.packageName == changed } == true
                }
                if (matches) SyncScheduler.now(context, application.settings.state.value, SyncScope.APPS)
            } finally { pending.finish() }
        }
    }
}
