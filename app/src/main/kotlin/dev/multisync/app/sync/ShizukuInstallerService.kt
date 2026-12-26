package dev.multisync.app.sync

import android.os.ParcelFileDescriptor
import androidx.annotation.Keep
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Runs inside Shizuku's privileged shell (UID 2000) process via `Shizuku.bindUserService`.
 * Receives open APK file descriptors over Binder and streams them straight into
 * `cmd package install-create / install-write / install-commit`, requiring zero Root and zero temp files.
 */
@Keep
class ShizukuInstallerService : IShizukuInstaller.Stub() {
    override fun createSession(totalBytes: Long, userId: Int): Int {
        val result = exec(listOf("cmd", "package", "install-create", "-r", "-S", totalBytes.toString(), "--user", userId.toString()), null, 60)
        val match = Regex("""\[(\d+)]""").find(result.output)
        if (result.code != 0 || match == null) {
            throw IllegalStateException("Shizuku 创建安装会话失败：${result.output.ifBlank { "exit=${result.code}" }}")
        }
        return match.groupValues[1].toInt()
    }

    override fun writeSplit(sessionId: Int, splitName: String, sizeBytes: Long, fd: ParcelFileDescriptor?): String {
        val descriptor = fd ?: return "ERROR: 缺少 APK 文件句柄"
        val safeName = splitName.replace(Regex("[^A-Za-z0-9._-]"), "_").ifBlank { "base.apk" }
        val result = ParcelFileDescriptor.AutoCloseInputStream(descriptor).use { stream ->
            exec(
                listOf("cmd", "package", "install-write", "-S", sizeBytes.toString(), sessionId.toString(), safeName, "-"),
                stream,
                180,
            )
        }
        return if (result.code == 0 && result.output.contains("Success", ignoreCase = true)) {
            "OK"
        } else {
            "ERROR: ${result.output.ifBlank { "exit=${result.code}" }}"
        }
    }

    override fun commitSession(sessionId: Int): String {
        val result = exec(listOf("cmd", "package", "install-commit", sessionId.toString()), null, 300)
        return if (result.code == 0 && result.output.contains("Success", ignoreCase = true)) {
            "OK"
        } else {
            "ERROR: ${result.output.ifBlank { "exit=${result.code}" }}"
        }
    }

    override fun abandonSession(sessionId: Int) {
        runCatching { exec(listOf("cmd", "package", "install-abandon", sessionId.toString()), null, 30) }
    }

    override fun destroy() {
        kotlin.system.exitProcess(0)
    }

    private data class ExecResult(val code: Int, val output: String)

    private fun exec(args: List<String>, stdin: java.io.InputStream?, timeoutSec: Long): ExecResult {
        val process = ProcessBuilder(args).redirectErrorStream(true).start()
        var writerError: Throwable? = null
        val writer = if (stdin != null) {
            Thread {
                try {
                    process.outputStream.use { out ->
                        val buf = ByteArray(128 * 1024)
                        while (true) {
                            val n = stdin.read(buf)
                            if (n < 0) break
                            if (n > 0) out.write(buf, 0, n)
                        }
                        out.flush()
                    }
                } catch (e: IOException) {
                    writerError = e
                }
            }.apply { start() }
        } else {
            runCatching { process.outputStream.close() }
            null
        }
        val output = process.inputStream.bufferedReader().use { it.readText().trim() }
        writer?.join(timeoutSec * 1000L)
        val finished = process.waitFor(timeoutSec, TimeUnit.SECONDS)
        if (!finished) {
            process.destroyForcibly()
            return ExecResult(-1, "Shizuku 安装命令超时")
        }
        writerError?.let {
            if (process.exitValue() != 0) return ExecResult(process.exitValue(), "$output (${it.message})")
        }
        return ExecResult(process.exitValue(), output)
    }
}
