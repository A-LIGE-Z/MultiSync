package dev.multisync.app.sync

import dev.multisync.core.shellQuote
import dev.multisync.core.checkCancellation
import android.os.Build
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

object RootShell {
    private enum class MountMode { MOUNT_MASTER_LONG, MOUNT_MASTER_SHORT, NSENTER, DIRECT }

    private val outputExecutor = Executors.newCachedThreadPool()
    @Volatile private var cachedMode: MountMode? = null
    data class Result(val code: Int, val output: String, val truncated: Boolean = false)

    private fun buildCommand(mode: MountMode, command: String): List<String> = when (mode) {
        MountMode.MOUNT_MASTER_LONG -> listOf("su", "--mount-master", "-c", command)
        MountMode.MOUNT_MASTER_SHORT -> listOf("su", "-mm", "-c", command)
        MountMode.NSENTER -> listOf("su", "-c", "nsenter -t 1 -m -- sh -c ${shellQuote(command)}")
        MountMode.DIRECT -> listOf("su", "-c", command)
    }

    private fun executeRaw(
        args: List<String>,
        timeoutSeconds: Long,
        maxOutputChars: Int = 8192,
        failOnTruncate: Boolean = false,
    ): Result {
        val process = ProcessBuilder(args).redirectErrorStream(true).start()
        val output = outputExecutor.submit<Pair<String, Boolean>> {
            process.inputStream.bufferedReader().use { reader ->
                val result = StringBuilder()
                val buffer = CharArray(4096)
                var truncated = false
                while (true) {
                    val count = reader.read(buffer)
                    if (count < 0) break
                    if (result.length < maxOutputChars) {
                        val take = count.coerceAtMost(maxOutputChars - result.length)
                        result.append(buffer, 0, take)
                        if (take < count) truncated = true
                    } else {
                        truncated = true
                    }
                }
                result.toString() to truncated
            }
        }
        try {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds)
            while (!hasExited(process)) {
                checkCancellation()
                check(System.nanoTime() < deadline) { "Root 操作超时" }
                Thread.sleep(50)
            }
            val (text, truncated) = output.get(5, TimeUnit.SECONDS)
            if (failOnTruncate && truncated) error("Root 命令输出超出安全校验上限，已中止操作")
            return Result(process.exitValue(), text.trim(), truncated)
        } finally {
            if (!hasExited(process)) {
                if (Build.VERSION.SDK_INT >= 26) process.destroyForcibly() else process.destroy()
            }
            output.cancel(true)
        }
    }

    /**
     * Resolves a root invocation that enters PID 1's global mount namespace so Android 11+
     * app-data isolation (/data/user/0 and /data/user_de/0) does not hide other apps' directories.
     */
    private fun resolveMode(): MountMode {
        cachedMode?.let { return it }
        val candidates = listOf(MountMode.MOUNT_MASTER_LONG, MountMode.MOUNT_MASTER_SHORT, MountMode.NSENTER, MountMode.DIRECT)
        var firstRootMode: MountMode? = null
        val probeCmd = "if [ \"\$(id -u)\" = \"0\" ]; then " +
            "if [ -d /data/user/0/com.android.settings ] || [ -d /data/user/0/android ] || [ -d /data/data/com.android.settings ]; " +
            "then echo global; else echo isolated; fi; fi"
        for (candidate in candidates) {
            val probe = runCatching { executeRaw(buildCommand(candidate, probeCmd), 15) }.getOrNull() ?: continue
            if (probe.code != 0) continue
            when (probe.output.trim()) {
                "global" -> {
                    cachedMode = candidate
                    return candidate
                }
                "isolated" -> if (firstRootMode == null) firstRootMode = candidate
            }
        }
        return firstRootMode?.also { cachedMode = it } ?: MountMode.DIRECT
    }

    private fun execute(
        command: String,
        timeoutSeconds: Long,
        maxOutputChars: Int = 8192,
        failOnTruncate: Boolean = false,
    ): Result = executeRaw(buildCommand(resolveMode(), command), timeoutSeconds, maxOutputChars, failOnTruncate)

    private fun hasExited(process: Process): Boolean = try { process.exitValue(); true } catch (_: IllegalThreadStateException) { false }

    fun check(): Boolean {
        cachedMode = null
        return execute("id -u", 30).let { it.code == 0 && it.output.trim() == "0" }
    }

    fun run(
        command: String,
        timeoutSeconds: Long = 120,
        maxOutputChars: Int = 8192,
        failOnTruncate: Boolean = false,
    ): Result = execute(command, timeoutSeconds, maxOutputChars, failOnTruncate)

    fun installMultiple(apks: List<File>) {
        check(apks.isNotEmpty() && apks.all { it.isFile }) { "安装文件不存在" }
        val dir = "/data/local/tmp/multisync-install-${System.currentTimeMillis()}"
        val ordered = apks.sortedBy { if (it.name.equals("base.apk", ignoreCase = true)) 0 else 1 }
        val copies = ordered.joinToString(" && ") { "cp ${shellQuote(it.canonicalPath)} ${shellQuote("$dir/${it.name}")}" }
        val prep = "rm -rf ${shellQuote(dir)}; mkdir -p ${shellQuote(dir)}; $copies; chmod 644 ${shellQuote("$dir")}/*.apk"
        check(execute(prep, 60).code == 0) { "无法准备安装文件" }
        val cleanup = "rm -rf ${shellQuote(dir)}"
        try {
            val total = ordered.sumOf { it.length() }
            val create = execute("cmd package install-create -r -S $total --user 0", 120)
            val sessionId = Regex("\\[(\\d+)]").find(create.output)?.groupValues?.getOrNull(1)
            check(create.code == 0 && sessionId != null) { "创建安装会话失败：${create.output.ifBlank { "系统不支持" }}" }
            ordered.forEach { apk ->
                val write = execute("cmd package install-write -S ${apk.length()} $sessionId ${shellQuote(apk.name)} ${shellQuote("$dir/${apk.name}")}", 180)
                check(write.code == 0 && write.output.contains("Success", ignoreCase = true)) { "写入分包失败：${write.output.ifBlank { apk.name }}" }
            }
            val commit = execute("cmd package install-commit $sessionId", 300)
            check(commit.code == 0 && commit.output.contains("Success", ignoreCase = true)) {
                "安装失败：${commit.output.ifBlank { "系统安装器返回错误" }}"
            }
        } finally { execute(cleanup, 30) }
    }

    fun install(apk: File) {
        check(apk.isFile) { "安装文件不存在" }
        val result = execute("pm install -r --user 0 ${shellQuote(apk.canonicalPath)}", 180)
        check(result.code == 0 && result.output.lineSequence().any { it.trim() == "Success" }) {
            "安装失败：${result.output.ifBlank { "Root 未授权或安装器返回错误" }}"
        }
    }
}
