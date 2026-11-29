package dev.multisync.app.sync

import android.content.Context
import android.os.Process
import dev.multisync.app.data.ManagedStorage
import dev.multisync.core.SyncJson
import dev.multisync.core.shellQuote
import dev.multisync.core.validatePackageName
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString

@Serializable
data class AppBackupMeta(
    val packageName: String,
    val label: String = "",
    val versionName: String = "",
    val versionCode: Long = 0,
    val uid: Int = 0,
    val createdAt: Long = 0,
    val hasApk: Boolean = false,
)

/** Root-based backup/restore of an app's private data (+ its APK) into a zip. */
object AppDataBackupManager {
    private const val MAX_RESTORE_ENTRIES = 50_000
    private const val MAX_RESTORE_BYTES = 2L * 1024 * 1024 * 1024

    fun backupDir(context: Context): File? = ManagedStorage.ensure(context)?.let { File(it, "app-backup").apply { if (!isDirectory) mkdirs() } }

    private fun staging(context: Context): File = File(context.cacheDir, "app-backup-stage").apply { if (!isDirectory) mkdirs() }

    fun list(context: Context, packageName: String): List<File> =
        backupDir(context)?.listFiles { _, n -> n.startsWith(packageName + "_") && n.endsWith(".zip") }?.sortedByDescending { it.lastModified() } ?: emptyList()

    internal fun extractZipSafely(zip: File, stage: File): AppBackupMeta? {
        val stageRoot = stage.canonicalFile
        val rootPrefix = stageRoot.path + File.separator
        var meta: AppBackupMeta? = null
        var entryCount = 0
        var totalBytes = 0L
        val buffer = ByteArray(64 * 1024)
        ZipInputStream(zip.inputStream().buffered()).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                check(++entryCount <= MAX_RESTORE_ENTRIES) { "备份文件条目过多，拒绝恢复" }
                val target = File(stageRoot, entry.name).canonicalFile
                check(target.path.startsWith(rootPrefix)) { "备份文件包含非法路径：${entry.name}" }
                if (entry.isDirectory) {
                    target.mkdirs()
                } else {
                    target.parentFile?.mkdirs()
                    target.outputStream().use { output ->
                        while (true) {
                            val count = zis.read(buffer)
                            if (count < 0) break
                            totalBytes += count
                            check(totalBytes <= MAX_RESTORE_BYTES) { "备份解压体积超过安全上限" }
                            output.write(buffer, 0, count)
                        }
                    }
                    if (entry.name == "meta.json") {
                        meta = runCatching { SyncJson.decodeFromString<AppBackupMeta>(target.readText()) }.getOrNull()
                    }
                }
                entry = zis.nextEntry
            }
        }
        return meta
    }

    suspend fun backup(context: Context, packageName: String, label: String, versionName: String, versionCode: Long, uid: Int, apkPath: String?): File = withContext(Dispatchers.IO) {
        validatePackageName(packageName)
        require(packageName != context.packageName) { "不支持备份多端同步自身数据" }
        check(RootShell.check()) { "需要 Root 权限（请在设置授予本应用 Root）" }
        val stage = staging(context)
        stage.deleteRecursively(); stage.mkdirs()
        try {
            val dataDir = File(stage, "data").apply { mkdirs() }
            val q = { p: String -> shellQuote(p) }
            val ownUid = Process.myUid()
            val apkCopy = apkPath?.let { "cp -a ${q(it)} ${q(File(stage, "app.apk").absolutePath)} 2>/dev/null; " } ?: ""
            val result = RootShell.run(
                "cp -a /data/data/${q(packageName)}/. ${q(dataDir.absolutePath)}/ 2>/dev/null; $apkCopy" +
                    "chown -R $ownUid:$ownUid ${q(stage.absolutePath)} && chmod -R u+rX ${q(stage.absolutePath)}",
                300
            )
            check(result.code == 0 && (dataDir.listFiles()?.isNotEmpty() == true)) {
                "读取应用数据失败：${result.output.ifBlank { "Root 未授权或无数据" }.take(200)}"
            }
            val dir = backupDir(context) ?: error("请先在设置中授权文件访问")
            val out = File(dir, "${packageName}_${versionName.ifBlank { versionCode.toString() }}_${System.currentTimeMillis()}.zip")
            try {
                ZipOutputStream(out.outputStream().buffered()).use { zos ->
                    val meta = AppBackupMeta(packageName, label, versionName, versionCode, uid, System.currentTimeMillis(), apkPath != null)
                    zos.putNextEntry(ZipEntry("meta.json")); zos.write(SyncJson.encodeToString(meta).toByteArray()); zos.closeEntry()
                    stage.walkTopDown().filter { it.isFile }.forEach { f ->
                        zos.putNextEntry(ZipEntry(f.relativeTo(stage).path.replace(File.separatorChar, '/')))
                        f.inputStream().use { it.copyTo(zos) }
                        zos.closeEntry()
                    }
                }
            } catch (exception: Exception) {
                out.delete()
                throw exception
            }
            out
        } finally {
            stage.deleteRecursively()
        }
    }

    suspend fun restore(context: Context, zip: File): AppBackupMeta = withContext(Dispatchers.IO) {
        check(RootShell.check()) { "需要 Root 权限（请在设置授予本应用 Root）" }
        val stage = staging(context)
        stage.deleteRecursively(); stage.mkdirs()
        try {
            val m = extractZipSafely(zip, stage) ?: error("备份文件缺少元数据")
            validatePackageName(m.packageName)
            require(m.packageName != context.packageName) { "不支持恢复多端同步自身数据" }
            val targetUid = runCatching { context.packageManager.getApplicationInfo(m.packageName, 0).uid }
                .getOrElse { error("本机未安装 ${m.packageName}，请先安装对应软件再恢复数据") }
            check(targetUid >= 10_000) { "目标应用 UID 异常，拒绝恢复数据" }
            val dataDir = File(stage, "data")
            check(dataDir.isDirectory) { "备份文件缺少数据目录" }
            val q = { p: String -> shellQuote(p) }
            val path = "/data/data/" + m.packageName
            val result = RootShell.run(
                "am force-stop ${q(m.packageName)} && mkdir -p ${q(path)} && cp -a ${q(dataDir.absolutePath)}/. ${q(path)}/ && chown -R $targetUid:$targetUid ${q(path)} && (restorecon -R ${q(path)} 2>/dev/null || true)",
                300
            )
            check(result.code == 0) { "恢复失败：${result.output.take(200).ifBlank { "Root 未授权" }}" }
            m
        } finally {
            stage.deleteRecursively()
        }
    }
}
