package dev.multisync.app.sync

import android.content.Context
import android.os.Process
import android.os.StatFs
import dev.multisync.core.*
import java.io.File
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString

data class PackedPrivateData(
    val file: File,
    val archiveName: String,
    val manifest: PrivateDataManifest,
    val digest: FileDigest,
)

/**
 * Root-based full private directory backup/restore engine using tar.gz.
 * Clean-room implementation covering all five Android app private directories
 * (user, user_de, Android/data, obb, media) with safe exclusions, clean restore,
 * UID/GID ownership fixup, SELinux context restore, and post-restore verification.
 */
object AppDataBackupManager {
    private const val MAX_TAR_LIST_CHARS = 4 * 1024 * 1024

    private data class SectionSpec(
        val key: String,
        val parentDirs: List<String>,
        val internal: Boolean,
        val required: Boolean,
        val excludeDirs: List<String>,
        val extraExcludes: List<String> = emptyList(),
    )

    private val sections = listOf(
        SectionSpec("user", listOf("/data/user/0", "/data/data"), true, true, listOf(".ota", "cache", "lib", "code_cache", "no_backup")),
        SectionSpec("user_de", listOf("/data/user_de/0"), true, false, listOf(".ota", "cache", "lib", "code_cache", "no_backup")),
        SectionSpec("data", listOf("/data/media/0/Android/data", "/storage/emulated/0/Android/data"), false, false, listOf("cache"), listOf("Backup_*", ".trashed-*")),
        SectionSpec("obb", listOf("/data/media/0/Android/obb", "/storage/emulated/0/Android/obb"), false, false, listOf("cache"), listOf("Backup_*", ".trashed-*")),
        SectionSpec("media", listOf("/data/media/0/Android/media", "/storage/emulated/0/Android/media"), false, false, listOf("cache"), listOf("Backup_*", ".trashed-*")),
    )

    private val allowedOuterEntries = (sections.map { "${it.key}.tar" } + "manifest.json").toSet()

    private fun q(value: String): String = shellQuote(value)

    private fun resolveParentDir(spec: SectionSpec, packageName: String, forRestore: Boolean): String? {
        for (parent in spec.parentDirs) {
            val targetPath = "$parent/$packageName"
            val exists = RootShell.run("[ -d ${q(targetPath)} ] && echo yes || echo no", 15)
            if (exists.output.trim() == "yes") return parent
        }
        if (!forRestore) return null
        for (parent in spec.parentDirs) {
            val parentExists = RootShell.run("[ -d ${q(parent)} ] && echo yes || echo no", 15)
            if (parentExists.output.trim() == "yes") return parent
        }
        return spec.parentDirs.first()
    }

    private fun excludeFlags(spec: SectionSpec, packageName: String): String = buildList {
        spec.excludeDirs.forEach { add("--exclude=${q("$packageName/$it")}") }
        spec.extraExcludes.forEach { add("--exclude=${q(it)}") }
    }.joinToString(" ")

    private fun moveExistingToRollbackCommand(spec: SectionSpec, dst: String, rollbackDir: String): String {
        val preserved = spec.excludeDirs.joinToString(" ") { "-not -name ${q(it)}" }
        return "mkdir -p ${q(dst)} ${q(rollbackDir)} && " +
            "find ${q(dst)} -mindepth 1 -maxdepth 1 $preserved -exec mv {} ${q(rollbackDir)}/ +"
    }

    private fun rollbackRestoreCommand(spec: SectionSpec, dst: String, rollbackDir: String): String {
        val preserved = spec.excludeDirs.joinToString(" ") { "-not -name ${q(it)}" }
        return "if [ -d ${q(rollbackDir)} ]; then " +
            "find ${q(dst)} -mindepth 1 -maxdepth 1 $preserved -exec rm -rf {} + 2>/dev/null || true; " +
            "find ${q(rollbackDir)} -mindepth 1 -maxdepth 1 -exec mv {} ${q(dst)}/ + 2>/dev/null || true; " +
            "rm -rf ${q(rollbackDir)} 2>/dev/null || true; fi"
    }

    private fun estimatePrivateDataBytes(packageName: String): Long {
        var totalKb = 0L
        for (spec in sections) {
            val parentDir = resolveParentDir(spec, packageName, forRestore = false) ?: continue
            val du = RootShell.run("du -sk ${q("$parentDir/$packageName")} 2>/dev/null | head -n 1", 30)
            val kb = du.output.trim().substringBefore('\t').substringBefore(' ').toLongOrNull() ?: 0L
            totalKb += kb
        }
        return totalKb * 1024L
    }

    /** Returns true if [packageName] currently owns the top resumed/focused activity window. */
    suspend fun isAppInForeground(packageName: String): Boolean = withContext(Dispatchers.IO) {
        validatePackageName(packageName)
        val marker = "$packageName/"
        val res = RootShell.run(
            "dumpsys activity activities 2>/dev/null | grep -E 'mResumedActivity|topResumedActivity' | head -n 5; " +
                "dumpsys window 2>/dev/null | grep -E 'mCurrentFocus|mFocusedApp' | head -n 5",
            15,
        )
        res.code == 0 && res.output.contains(marker)
    }

    /**
     * Computes a fast read-only SHA-256 fingerprint of non-excluded file metadata (path + size + mtime)
     * across all existing private directories of [packageName], without stopping the app.
     */
    suspend fun computeFingerprint(packageName: String): String? = withContext(Dispatchers.IO) {
        validatePackageName(packageName)
        val parts = mutableListOf<String>()
        for (spec in sections) {
            checkCancellation()
            val parentDir = resolveParentDir(spec, packageName, forRestore = false) ?: continue
            val target = "$parentDir/$packageName"
            val pruneTerms = buildList {
                spec.excludeDirs.forEach { add("-path ${q("$target/$it")}") }
                spec.extraExcludes.forEach { add("-name ${q(it)}") }
            }.joinToString(" -o ")
            val findCmd = if (pruneTerms.isNotEmpty()) {
                "find ${q(target)} \\( $pruneTerms \\) -prune -o -type f -exec stat -c '%n|%s|%Y' {} + 2>/dev/null | sort | sha256sum"
            } else {
                "find ${q(target)} -type f -exec stat -c '%n|%s|%Y' {} + 2>/dev/null | sort | sha256sum"
            }
            val out = RootShell.run(findCmd, 60)
            if (out.code != 0) return@withContext null
            val hash = out.output.lineSequence().firstOrNull()?.trim()?.substringBefore(' ')?.trim().orEmpty()
            if (!hash.matches(Regex("[a-fA-F0-9]{64}"))) return@withContext null
            parts.add("${spec.key}:${hash.lowercase()}")
        }
        if (parts.isEmpty()) null else parts.joinToString("|")
    }

    /**
     * Packs ALL existing private directories of [packageName] into a single `.tar.gz` file
     * named `<applicationName>私有目录文件<yyyy-MM-dd HH-mm-ss>.tar.gz` under `cacheDir`.
     * Caller owns and must delete [PackedPrivateData.file] when finished.
     */
    suspend fun createArchive(
        context: Context,
        packageName: String,
        label: String,
        versionName: String,
        versionCode: Long,
        deviceId: String,
        deviceName: String,
        createdAt: Long = System.currentTimeMillis(),
        onStage: (String) -> Unit = {},
    ): PackedPrivateData = withContext(Dispatchers.IO) {
        validatePackageName(packageName)
        require(packageName != context.packageName) { "不支持备份多端同步自身私有目录" }
        check(RootShell.check()) { "需要 Root 权限（请在设置授予本应用 Root）" }
        val estimatedBytes = runCatching { estimatePrivateDataBytes(packageName) }.getOrDefault(0L)
        val requiredBytes = maxOf(64L * 1024 * 1024, estimatedBytes * 2L + 64L * 1024 * 1024)
        check(StatFs(context.cacheDir.path).availableBytes >= requiredBytes) { "本地暂存空间不足，请清理存储后重试" }

        val stage = File(context.cacheDir, "private-data-pack-${UUID.randomUUID()}").apply { mkdirs() }
        val archiveName = privateDataArchiveName(label.ifBlank { packageName }, formatPrivateDataTimestamp(createdAt))
        val outFile = File(context.cacheDir, "private-data-${UUID.randomUUID()}.tar.gz")
        val ownUid = Process.myUid()
        try {
            onStage("停止目标应用以确保数据一致")
            RootShell.run("am force-stop ${q(packageName)}", 30)

            val packedSections = mutableListOf<String>()
            for (spec in sections) {
                checkCancellation()
                val parentDir = resolveParentDir(spec, packageName, forRestore = false)
                if (parentDir == null) {
                    if (spec.required) {
                        error("无法访问应用内部私有目录（/data/user/0/$packageName），请确认 Root 已授权且支持全局挂载命名空间（--mount-master）")
                    }
                    continue
                }

                onStage("打包私有目录 (${spec.key})")
                val sectionTar = File(stage, "${spec.key}.tar")
                val excludes = excludeFlags(spec, packageName)
                val packResult = RootShell.run(
                    "tar -cpf ${q(sectionTar.absolutePath)} $excludes -C ${q(parentDir)} ${q(packageName)}",
                    300
                )
                check(packResult.code == 0) {
                    "打包 ${spec.key} 失败：${packResult.output.take(200).ifBlank { "tar 执行错误" }}"
                }
                val sizeCheck = RootShell.run("[ -s ${q(sectionTar.absolutePath)} ] && echo ok || echo empty", 15)
                if (sizeCheck.output.trim() == "ok") {
                    packedSections.add(spec.key)
                }
            }
            check("user" in packedSections) { "未能打包应用内部私有目录（user），已中止备份以防数据残缺" }
            check(packedSections.isNotEmpty()) { "未找到该软件的私有目录数据" }

            val manifest = PrivateDataManifest(
                schema = 1,
                packageName = packageName,
                label = label.ifBlank { packageName },
                versionName = versionName,
                versionCode = versionCode,
                sections = packedSections,
                deviceId = deviceId,
                deviceName = deviceName,
                createdAt = createdAt,
            )
            File(stage, "manifest.json").writeText(SyncJson.encodeToString(manifest))

            onStage("压缩私有目录归档")
            val entriesArg = (listOf("manifest.json") + packedSections.map { "$it.tar" }).joinToString(" ") { q(it) }
            val compress = RootShell.run(
                "tar -czf ${q(outFile.absolutePath)} -C ${q(stage.absolutePath)} $entriesArg && " +
                    "chown $ownUid:$ownUid ${q(outFile.absolutePath)} && chmod 600 ${q(outFile.absolutePath)}",
                600
            )
            check(compress.code == 0 && outFile.isFile && outFile.length() > 0) {
                "压缩私有目录归档失败：${compress.output.take(200).ifBlank { "tar.gz 生成失败" }}"
            }

            onStage("校验归档完整性")
            val testArchive = RootShell.run("tar -tzvf ${q(outFile.absolutePath)}", 120, maxOutputChars = 64 * 1024, failOnTruncate = true)
            check(testArchive.code == 0) { "归档完整性自检失败：${testArchive.output.take(200)}" }
            validateTarVerboseEntries(testArchive.output.lineSequence().toList(), allowedOuterEntries)

            PackedPrivateData(outFile, archiveName, manifest, digest(outFile))
        } catch (exception: Exception) {
            outFile.delete()
            throw exception
        } finally {
            RootShell.run("rm -rf ${q(stage.absolutePath)}", 30)
            stage.deleteRecursively()
        }
    }

    /**
     * Restores a verified `.tar.gz` private data archive for [expectedPackageName].
     * Enforces tar path validation, target-device UID lookup, clean restore (preserving lib/cache),
     * SELinux context restoration, and post-restore ownership verification.
     */
    suspend fun restoreArchive(
        context: Context,
        archiveFile: File,
        expectedPackageName: String,
        onStage: (String) -> Unit = {},
    ): PrivateDataManifest = withContext(Dispatchers.IO) {
        validatePackageName(expectedPackageName)
        require(expectedPackageName != context.packageName) { "不支持恢复多端同步自身私有目录" }
        require(archiveFile.isFile && archiveFile.length() > 0) { "私有目录归档文件不存在或为空" }
        check(RootShell.check()) { "需要 Root 权限（请在设置授予本应用 Root）" }
        val requiredRestoreBytes = maxOf(64L * 1024 * 1024, archiveFile.length() * 3L + 64L * 1024 * 1024)
        check(StatFs(context.cacheDir.path).availableBytes >= requiredRestoreBytes) { "本地存储空间不足，无法安全恢复私有目录" }

        val targetUid = runCatching { context.packageManager.getApplicationInfo(expectedPackageName, 0).uid }
            .getOrElse { error("本机未安装 $expectedPackageName，请先安装对应软件再恢复私有目录") }
        check(targetUid >= 10_000) { "目标应用 UID 异常，拒绝恢复私有目录" }

        val ownUid = Process.myUid()
        val stage = File(context.cacheDir, "private-data-restore-${UUID.randomUUID()}").apply { mkdirs() }
        try {
            onStage("检查归档结构")
            val outerList = RootShell.run("tar -tzvf ${q(archiveFile.absolutePath)}", 120, maxOutputChars = 64 * 1024, failOnTruncate = true)
            check(outerList.code == 0) { "无法读取归档内容：${outerList.output.take(200)}" }
            validateTarVerboseEntries(outerList.output.lineSequence().toList(), allowedOuterEntries)

            onStage("解包归档元数据")
            val extractOuter = RootShell.run(
                "tar -xzf ${q(archiveFile.absolutePath)} -C ${q(stage.absolutePath)} && " +
                    "chown $ownUid:$ownUid ${q(File(stage, "manifest.json").absolutePath)}",
                300
            )
            check(extractOuter.code == 0) { "解压私有目录归档失败：${extractOuter.output.take(200)}" }

            val manifestFile = File(stage, "manifest.json")
            check(manifestFile.isFile) { "归档缺少 manifest.json 元数据" }
            val manifest = runCatching { SyncJson.decodeFromString<PrivateDataManifest>(manifestFile.readText()) }
                .getOrElse { error("归档元数据格式无效") }
            check(manifest.schema == 1 && manifest.packageName == expectedPackageName) {
                "归档包名（${manifest.packageName}）与目标应用（$expectedPackageName）不一致，已拒绝恢复"
            }
            check(manifest.sections.isNotEmpty() && manifest.sections.all { it in ALL_PRIVATE_DATA_SECTIONS }) {
                "归档包含无效的私有目录分区"
            }

            onStage("停止目标应用")
            RootShell.run("am force-stop ${q(expectedPackageName)}", 30)

            for (spec in sections.filter { it.key in manifest.sections }) {
                checkCancellation()
                val sectionTar = File(stage, "${spec.key}.tar")
                val tarExists = RootShell.run("[ -f ${q(sectionTar.absolutePath)} ] && echo yes || echo no", 15)
                if (tarExists.output.trim() != "yes") continue

                onStage("校验并恢复 ${spec.key}")
                val innerList = RootShell.run(
                    "tar -tvf ${q(sectionTar.absolutePath)}",
                    120,
                    maxOutputChars = MAX_TAR_LIST_CHARS,
                    failOnTruncate = true,
                )
                check(innerList.code == 0) { "读取 ${spec.key} 归档条目失败：${innerList.output.take(200)}" }
                validateTarVerboseEntries(innerList.output.lineSequence().toList(), setOf(expectedPackageName))

                val parentDir = checkNotNull(resolveParentDir(spec, expectedPackageName, forRestore = true)) {
                    "无法定位目标目录 ${spec.key}"
                }
                val dst = "$parentDir/$expectedPackageName"
                val existingGid = if (spec.internal) targetUid else {
                    RootShell.run("stat -c %g ${q(dst)} 2>/dev/null || stat -c %g ${q(parentDir)} 2>/dev/null", 15)
                        .output.lineSequence().firstOrNull()?.trim()?.toIntOrNull() ?: targetUid
                }
                val savedContext = if (spec.internal) {
                    val existingCtx = RootShell.run("out=\$(ls -Zd ${q(dst)} 2>/dev/null); set -- \$out; echo \"\$1\"", 15).output.trim()
                    if (existingCtx.isNotBlank() && existingCtx != "?") existingCtx
                    else RootShell.run("out=\$(ls -Zd ${q(parentDir)} 2>/dev/null); set -- \$out; echo \"\$1\"", 15)
                        .output.trim().replace("system_data_file", "app_data_file")
                } else ""

                val rollbackDir = "$parentDir/.multisync_rollback_${expectedPackageName}_${spec.key}_${UUID.randomUUID()}"
                val backupExisting = RootShell.run(moveExistingToRollbackCommand(spec, dst, rollbackDir), 120)
                check(backupExisting.code == 0) {
                    RootShell.run(rollbackRestoreCommand(spec, dst, rollbackDir), 120)
                    "暂存原目标目录 ${spec.key} 失败：${backupExisting.output.take(200)}"
                }
                try {
                    val excludes = excludeFlags(spec, expectedPackageName)
                    val extract = RootShell.run("tar -xpf ${q(sectionTar.absolutePath)} $excludes -C ${q(parentDir)}", 300)
                    check(extract.code == 0) { "恢复 ${spec.key} 失败：${extract.output.take(200)}" }

                    val gid = existingGid
                    val chown = RootShell.run("chown -hR $targetUid:$gid ${q("$dst/")}", 120)
                    check(chown.code == 0) { "修复 ${spec.key} 属主失败：${chown.output.take(200)}" }

                    if (spec.internal && savedContext.isNotBlank() && savedContext != "?") {
                        val chcon = RootShell.run("chcon -hR ${q(savedContext)} ${q("$dst/")}", 120)
                        if (chcon.code != 0) RootShell.run("restorecon -R -F ${q("$dst/")} 2>/dev/null || true", 120)
                    } else {
                        RootShell.run("restorecon -R -F ${q("$dst/")} 2>/dev/null || true", 120)
                    }

                    // Post-restore ownership verification & retry (handles FUSE / busy-file edge cases).
                    val mismatched = RootShell.run("find ${q("$dst/")} ! -user $targetUid 2>/dev/null | wc -l", 60)
                        .output.trim().toIntOrNull() ?: 0
                    if (mismatched > 0) {
                        RootShell.run("chown -hR $targetUid:$gid ${q("$dst/")}", 120)
                    }
                    RootShell.run("rm -rf ${q(rollbackDir)}", 60)
                } catch (exception: Exception) {
                    RootShell.run(rollbackRestoreCommand(spec, dst, rollbackDir), 120)
                    throw exception
                }
            }

            onStage("私有目录恢复完成")
            manifest
        } finally {
            RootShell.run("rm -rf ${q(stage.absolutePath)}", 30)
            stage.deleteRecursively()
        }
    }
}
