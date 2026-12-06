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
        val message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE).orEmpty()
        val ok = status == PackageInstaller.STATUS_SUCCESS
        if (!ok) {
            val path = context.getSharedPreferences("installer", Context.MODE_PRIVATE).getString("pending_apks", null)
            if (!path.isNullOrBlank()) {
                runCatching {
                    val uri = androidx.core.content.FileProvider.getUriForFile(context, context.packageName + ".fileprovider", java.io.File(path))
                    val intent = Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                    context.startActivity(intent)
                }
            }
        }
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
        val notification = android.app.Notification.Builder(context, CHANNEL)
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
