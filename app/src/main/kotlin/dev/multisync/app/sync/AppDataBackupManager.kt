package dev.multisync.app.sync

import android.content.Context
import dev.multisync.app.data.ManagedStorage
import dev.multisync.core.SyncJson
import dev.multisync.core.shellQuote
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
    fun backupDir(context: Context): File? = ManagedStorage.ensure(context)?.let { File(it, "app-backup").apply { if (!isDirectory) mkdirs() } }

    private fun staging(context: Context): File = File(context.cacheDir, "app-backup-stage").apply { if (!isDirectory) mkdirs() }

    fun list(context: Context, packageName: String): List<File> =
        backupDir(context)?.listFiles { _, n -> n.startsWith(packageName + "_") && n.endsWith(".zip") }?.sortedByDescending { it.lastModified() } ?: emptyList()

    suspend fun backup(context: Context, packageName: String, label: String, versionName: String, versionCode: Long, uid: Int, apkPath: String?): File = withContext(Dispatchers.IO) {
        check(RootShell.check()) { "需要 Root 权限（请在设置授予本应用 Root）" }
        val stage = staging(context)
        stage.deleteRecursively(); stage.mkdirs()
        val dataDir = File(stage, "data").apply { mkdirs() }
        val q = { p: String -> shellQuote(p) }
        val apkCopy = apkPath?.let { "cp -a ${q(it)} ${q(File(stage, "app.apk").absolutePath)} 2>/dev/null; " } ?: ""
        val result = RootShell.run("cp -a /data/data/${q(packageName)}/. ${q(dataDir.absolutePath)}/ 2>/dev/null; $apkCopy true", 300)
        check(result.code == 0 && (dataDir.listFiles()?.isNotEmpty() == true)) {
            "读取应用数据失败：${result.output.ifBlank { "Root 未授权或无数据" }.take(200)}"
        }
        val dir = backupDir(context) ?: error("请先在设置中授权文件访问")
        val out = File(dir, "${packageName}_${versionName.ifBlank { versionCode.toString() }}_${System.currentTimeMillis()}.zip")
        ZipOutputStream(out.outputStream().buffered()).use { zos ->
            val meta = AppBackupMeta(packageName, label, versionName, versionCode, uid, System.currentTimeMillis(), apkPath != null)
            zos.putNextEntry(ZipEntry("meta.json")); zos.write(SyncJson.encodeToString(meta).toByteArray()); zos.closeEntry()
            stage.walkTopDown().filter { it.isFile }.forEach { f ->
                zos.putNextEntry(ZipEntry(f.relativeTo(stage).path)); f.inputStream().use { it.copyTo(zos) }; zos.closeEntry()
            }
        }
        stage.deleteRecursively()
        out
    }

    suspend fun restore(context: Context, zip: File): AppBackupMeta = withContext(Dispatchers.IO) {
        check(RootShell.check()) { "需要 Root 权限（请在设置授予本应用 Root）" }
        val stage = staging(context)
        stage.deleteRecursively(); stage.mkdirs()
        var meta: AppBackupMeta? = null
        ZipInputStream(zip.inputStream().buffered()).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                val target = File(stage, entry.name)
                if (entry.isDirectory) target.mkdirs() else { target.parentFile?.mkdirs(); target.outputStream().use { zis.copyTo(it) } }
                if (entry.name == "meta.json") meta = runCatching { SyncJson.decodeFromString<AppBackupMeta>(target.readText()) }.getOrNull()
                entry = zis.nextEntry
            }
        }
        val m = meta ?: error("备份文件缺少元数据")
        val dataDir = File(stage, "data")
        check(dataDir.isDirectory) { "备份文件缺少数据目录" }
        val q = { p: String -> shellQuote(p) }
        val path = "/data/data/" + m.packageName
        val result = RootShell.run(
            "am force-stop ${q(m.packageName)}; mkdir -p ${q(path)}; cp -a ${q(dataDir.absolutePath)}/. ${q(path)}/; chown -R ${m.uid}:${m.uid} ${q(path)}; restorecon -R ${q(path)} 2>/dev/null || true", 300)
        check(result.code == 0) { "恢复失败：${result.output.take(200).ifBlank { "Root 未授权" }}" }
        stage.deleteRecursively()
        m
    }
}
