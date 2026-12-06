package dev.multisync.app.sync

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build

/** Surfaces the result of a PackageInstaller multi-APK (.apks) session. */
class ApkInstallReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION) return
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        val message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE).orEmpty()
        val ok = status == PackageInstaller.STATUS_SUCCESS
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
