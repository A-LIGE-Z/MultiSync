package dev.multisync.app.sync

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import dev.multisync.app.SyncApplication
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/** Surfaces the result of a PackageInstaller multi-APK (.apks) session. */
class ApkInstallReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION) return
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            val confirmIntent = if (Build.VERSION.SDK_INT >= 33) {
                intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(Intent.EXTRA_INTENT)
            }
            if (confirmIntent != null) {
                confirmIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                runCatching { context.startActivity(confirmIntent) }
            }
            return
        }
        val message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE).orEmpty()
        val ok = status == PackageInstaller.STATUS_SUCCESS
        // Direct ACTION_VIEW on .apks only installs the base APK and fails with MISSING_SPLIT on most ROMs,
        // so the session path or root install-multiple must handle split installs.
        val pending = goAsync()
        val application = context.applicationContext as? SyncApplication
        if (application != null) CoroutineScope(Dispatchers.IO).launch {
            runCatching {
                application.coordinator.log("安装分包", if (ok) "成功" else "失败",
                    if (ok) ".apks 已安装" else "$status: ${message.ifBlank { "系统安装器返回失败" }}",
                    level = if (ok) "success" else "error")
            }
            pending.finish()
        } else pending.finish()
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26) manager.createNotificationChannel(NotificationChannel(CHANNEL, "安装结果", NotificationManager.IMPORTANCE_DEFAULT))
        @Suppress("DEPRECATION")
        val builder = if (Build.VERSION.SDK_INT >= 26) android.app.Notification.Builder(context, CHANNEL) else android.app.Notification.Builder(context)
        val notification = builder
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle(if (ok) "分包安装完成" else "分包安装失败")
            .setContentText(if (ok) ".apks 已安装" else message.ifBlank { "系统安装器返回失败" })
            .setAutoCancel(true).build()
        runCatching { manager.notify(7001, notification) }
    }

    companion object {
        const val ACTION = "dev.multisync.app.APK_INSTALL_RESULT"
        private const val CHANNEL = "apk-install"
    }
}
