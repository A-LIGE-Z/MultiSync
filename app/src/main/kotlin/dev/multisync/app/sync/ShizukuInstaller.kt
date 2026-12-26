package dev.multisync.app.sync

import android.content.ComponentName
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import android.os.ParcelFileDescriptor
import dev.multisync.app.BuildConfig
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import rikka.shizuku.Shizuku

enum class ShizukuStatus {
    AUTHORIZED,
    NEED_PERMISSION,
    NOT_RUNNING,
}

object ShizukuInstaller {
    const val PERMISSION_REQUEST_CODE = 9042

    fun status(): ShizukuStatus = try {
        if (!Shizuku.pingBinder()) {
            ShizukuStatus.NOT_RUNNING
        } else if (Shizuku.isPreV11()) {
            ShizukuStatus.NOT_RUNNING
        } else if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) {
            ShizukuStatus.AUTHORIZED
        } else {
            ShizukuStatus.NEED_PERMISSION
        }
    } catch (_: Throwable) {
        ShizukuStatus.NOT_RUNNING
    }

    fun isAuthorized(): Boolean = status() == ShizukuStatus.AUTHORIZED

    fun requestPermission(): Boolean = try {
        if (status() == ShizukuStatus.NEED_PERMISSION) {
            Shizuku.requestPermission(PERMISSION_REQUEST_CODE)
            true
        } else false
    } catch (_: Throwable) {
        false
    }

    fun install(apk: File, userId: Int = 0) {
        installMultiple(listOf(apk), userId)
    }

    fun installMultiple(apks: List<File>, userId: Int = 0) {
        check(apks.isNotEmpty() && apks.all { it.isFile }) { "安装文件不存在" }
        check(isAuthorized()) { "Shizuku 未运行或未授权" }
        val ordered = apks.sortedBy { if (it.name.equals("base.apk", ignoreCase = true)) 0 else 1 }
        val args = Shizuku.UserServiceArgs(
            ComponentName(BuildConfig.APPLICATION_ID, ShizukuInstallerService::class.java.name),
        )
            .daemon(false)
            .processNameSuffix("shizuku_installer")
            .debuggable(BuildConfig.DEBUG)
            .version(BuildConfig.VERSION_CODE)

        val latch = CountDownLatch(1)
        val serviceRef = AtomicReference<IShizukuInstaller?>()
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                if (binder != null && binder.pingBinder()) {
                    serviceRef.set(IShizukuInstaller.Stub.asInterface(binder))
                }
                latch.countDown()
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                serviceRef.set(null)
            }
        }
        Shizuku.bindUserService(args, connection)
        var sessionId = -1
        try {
            check(latch.await(15, TimeUnit.SECONDS)) { "连接 Shizuku 安装服务超时" }
            val service = serviceRef.get() ?: error("Shizuku 安装服务未就绪")
            val totalBytes = ordered.sumOf { it.length() }
            sessionId = service.createSession(totalBytes, userId)
            for (apk in ordered) {
                val pfd = ParcelFileDescriptor.open(apk, ParcelFileDescriptor.MODE_READ_ONLY)
                val res = pfd.use { service.writeSplit(sessionId, apk.name, apk.length(), it) }
                check(res == "OK") { "Shizuku 写入 ${apk.name} 失败：${res.removePrefix("ERROR:").trim()}" }
            }
            val commit = service.commitSession(sessionId)
            check(commit == "OK") { "Shizuku 提交安装失败：${commit.removePrefix("ERROR:").trim()}" }
            sessionId = -1
        } finally {
            if (sessionId >= 0) runCatching { serviceRef.get()?.abandonSession(sessionId) }
            runCatching { Shizuku.unbindUserService(args, connection, true) }
        }
    }
}

enum class SilentInstallChannel { ROOT, SHIZUKU, NONE }

object SilentInstaller {
    fun checkChannel(): SilentInstallChannel = when {
        runCatching { RootShell.check() }.getOrDefault(false) -> SilentInstallChannel.ROOT
        ShizukuInstaller.isAuthorized() -> SilentInstallChannel.SHIZUKU
        else -> SilentInstallChannel.NONE
    }

    fun install(apk: File, userId: Int = 0): SilentInstallChannel {
        if (runCatching { RootShell.check() }.getOrDefault(false)) {
            RootShell.install(apk)
            return SilentInstallChannel.ROOT
        }
        if (ShizukuInstaller.isAuthorized()) {
            ShizukuInstaller.install(apk, userId)
            return SilentInstallChannel.SHIZUKU
        }
        error("自动静默安装需要 Root 或 Shizuku 授权，请前往「设置」检查授权")
    }

    fun installMultiple(apks: List<File>, userId: Int = 0): SilentInstallChannel {
        if (runCatching { RootShell.check() }.getOrDefault(false)) {
            RootShell.installMultiple(apks)
            return SilentInstallChannel.ROOT
        }
        if (ShizukuInstaller.isAuthorized()) {
            ShizukuInstaller.installMultiple(apks, userId)
            return SilentInstallChannel.SHIZUKU
        }
        error("静默安装分包需要 Root 或 Shizuku 授权")
    }
}
