package dev.multisync.core

import java.io.File
import java.io.InterruptedIOException
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString

const val PRIVATE_DATA_DIR = "private-data"
const val PRIVATE_DATA_RECORDS_DIR = "private-data/records"

val ALL_PRIVATE_DATA_SECTIONS = listOf("user", "user_de", "data", "obb", "media")

@Serializable
data class PrivateDataManifest(
    val schema: Int = 1,
    val packageName: String,
    val label: String = "",
    val versionName: String = "",
    val versionCode: Long = 0,
    val sections: List<String> = emptyList(),
    val deviceId: String = "",
    val deviceName: String = "",
    val createdAt: Long = 0,
    val compressed: Boolean = true,
    val encrypted: Boolean = false,
    val userId: Int = 0,
)

@Serializable
data class PrivateDataRecord(
    val schema: Int = 1,
    val packageName: String,
    val label: String = "",
    val versionName: String = "",
    val versionCode: Long = 0,
    val archiveName: String,
    val archivePath: String,
    val sha256: String,
    val size: Long,
    val sections: List<String> = emptyList(),
    val deviceId: String = "",
    val deviceName: String = "",
    val createdAt: Long = 0,
    val compressed: Boolean = true,
    val encrypted: Boolean = false,
    val userId: Int = 0,
)

data class RemotePrivateDataBackup(val directory: String, val record: PrivateDataRecord)

fun formatPrivateDataTimestamp(timeMillis: Long): String =
    SimpleDateFormat("yyyy-MM-dd HH-mm-ss", Locale.US).format(Date(timeMillis))

private val PRIVATE_DATA_ARCHIVE_SUFFIXES = listOf(".tar.gz.enc", ".tar.enc", ".tar.gz", ".tar")

fun isPrivateDataArchiveName(name: String): Boolean =
    !name.contains('/') && !name.contains('\\') && PRIVATE_DATA_ARCHIVE_SUFFIXES.any { name.endsWith(it, ignoreCase = true) }

fun stripPrivateDataArchiveExtension(archiveName: String): String {
    val suffix = PRIVATE_DATA_ARCHIVE_SUFFIXES.firstOrNull { archiveName.endsWith(it, ignoreCase = true) }
        ?: throw IllegalArgumentException("私有目录归档文件名无效")
    return archiveName.dropLast(suffix.length)
}

fun privateDataArchiveName(
    applicationName: String,
    timestamp: String,
    compressed: Boolean = true,
    encrypted: Boolean = false,
): String {
    require(timestamp.matches(Regex("\\d{4}-\\d{2}-\\d{2} \\d{2}-\\d{2}-\\d{2}"))) { "私有目录备份时间戳无效" }
    val ext = buildString {
        append(if (compressed) ".tar.gz" else ".tar")
        if (encrypted) append(".enc")
    }
    return "${applicationFolderName(applicationName)}私有目录文件$timestamp$ext"
}

fun privateDataArchivePath(appRemoteDirectory: String, archiveName: String): String {
    require(isPrivateDataArchiveName(archiveName)) { "私有目录归档文件名无效" }
    return remoteChildPath(appRemoteDirectory, "$PRIVATE_DATA_DIR/$archiveName")
}

fun privateDataRecordPath(appRemoteDirectory: String, archiveName: String): String {
    require(isPrivateDataArchiveName(archiveName)) { "私有目录归档文件名无效" }
    return remoteChildPath(appRemoteDirectory, "$PRIVATE_DATA_RECORDS_DIR/${stripPrivateDataArchiveExtension(archiveName)}.json")
}

fun resolvePrivateDataArchivePath(appRemoteDirectory: String, record: PrivateDataRecord): String? {
    if (record.schema != 1 || record.size <= 0 || !record.sha256.matches(Regex("[a-f0-9]{64}"))) return null
    if (runCatching { validatePackageName(record.packageName) }.isFailure) return null
    if (!isPrivateDataArchiveName(record.archiveName)) return null
    if (record.sections.isEmpty() || record.sections.any { it !in ALL_PRIVATE_DATA_SECTIONS }) return null
    val expectedPath = runCatching { privateDataArchivePath(appRemoteDirectory, record.archiveName) }.getOrNull() ?: return null
    val actualPath = runCatching { normalizeRemotePath(record.archivePath) }.getOrNull() ?: return null
    if (actualPath == expectedPath) return expectedPath
    val suffix = "/$PRIVATE_DATA_DIR/${record.archiveName}"
    if (!actualPath.endsWith(suffix)) return null
    val storedFolder = actualPath.removeSuffix(suffix).substringAfterLast('/')
    val currentFolder = runCatching { normalizeRemoteDirectory(appRemoteDirectory) }.getOrNull()?.substringAfterLast('/').orEmpty()
    val labelFolder = record.label.takeIf { it.isNotBlank() }?.let(::applicationFolderName)
    return if (storedFolder.isNotBlank() && (storedFolder == currentFolder || storedFolder == record.packageName || storedFolder == labelFolder)) {
        expectedPath
    } else null
}

fun isValidPrivateDataRecord(appRemoteDirectory: String, record: PrivateDataRecord): Boolean =
    resolvePrivateDataArchivePath(appRemoteDirectory, record) != null

/**
 * Validates paths reported by `tar -tf` before extraction under Root.
 * Rejects absolute paths, parent traversals (`..`), backslashes, control chars, and unexpected top-level roots.
 */
fun validateTarEntryPaths(entries: List<String>, allowedRoots: Set<String>) {
    require(allowedRoots.isNotEmpty()) { "缺少允许的解压目标" }
    for (raw in entries) {
        val line = raw.trim()
        if (line.isEmpty() || line == "." || line == "./") continue
        require(!line.startsWith('/') && !line.contains('\\') && line.none { it.isISOControl() }) {
            "归档包含非法路径：$line"
        }
        val normalized = line.removePrefix("./").trimEnd('/')
        if (normalized.isEmpty()) continue
        val segments = normalized.split('/')
        require(segments.none { it.isEmpty() || it == "." || it == ".." }) {
            "归档包含越界路径：$line"
        }
        require(segments.first() in allowedRoots) {
            "归档包含未授权目录：$line"
        }
    }
}

/**
 * Validates verbose `tar -tvf` / `tar -tzvf` entries before extraction under Root.
 * Rejects special device nodes/FIFOs, path traversal, foreign top-level roots,
 * absolute symlink/hardlink targets, and relative symlinks escaping [allowedRoots].
 */
fun validateTarVerboseEntries(lines: List<String>, allowedRoots: Set<String>) {
    require(allowedRoots.isNotEmpty()) { "缺少允许的解压目标" }
    val modeRegex = Regex("^([-dlhbcps])[-rwxstST]{9}\\s+\\S+\\s+\\S+\\s+\\d{4}-\\d{2}-\\d{2}\\s+\\d{2}:\\d{2}(?::\\d{2})?\\s+(.+)$")
    val entryPaths = mutableListOf<String>()
    for (raw in lines) {
        val line = raw.trim()
        if (line.isEmpty()) continue
        val match = modeRegex.matchEntire(line)
            ?: throw IllegalArgumentException("无法识别归档条目格式：$line")
        val type = match.groupValues[1][0]
        require(type in setOf('-', 'd', 'l', 'h')) { "归档包含不允许的特殊文件类型（$type）：$line" }
        val rest = match.groupValues[2]
        when (type) {
            'l' -> {
                val sep = rest.indexOf(" -> ")
                require(sep > 0) { "归档符号链接条目格式无效：$line" }
                val entryPath = rest.substring(0, sep)
                val target = rest.substring(sep + 4)
                entryPaths.add(entryPath)
                validateSymlinkTarget(entryPath, target, allowedRoots)
            }
            'h' -> {
                val sep = rest.indexOf(" link to ")
                val (entryPath, target) = if (sep > 0) {
                    rest.substring(0, sep) to rest.substring(sep + 9)
                } else {
                    val arrow = rest.indexOf(" -> ")
                    require(arrow > 0) { "归档硬链接条目格式无效：$line" }
                    rest.substring(0, arrow) to rest.substring(arrow + 4)
                }
                entryPaths.add(entryPath)
                entryPaths.add(target)
            }
            else -> entryPaths.add(rest)
        }
    }
    validateTarEntryPaths(entryPaths, allowedRoots)
}

private fun validateSymlinkTarget(entryPath: String, target: String, allowedRoots: Set<String>) {
    require(target.isNotEmpty() && !target.startsWith('/') && !target.contains('\\') && target.none { it.isISOControl() }) {
        "归档包含不安全的符号链接目标：$entryPath -> $target"
    }
    val normalizedEntry = entryPath.trim().removePrefix("./").trimEnd('/')
    val parentParts = normalizedEntry.split('/').dropLast(1).filter { it.isNotEmpty() }.toMutableList()
    for (part in target.split('/')) {
        when (part) {
            "", "." -> continue
            ".." -> {
                require(parentParts.isNotEmpty()) { "归档符号链接越界：$entryPath -> $target" }
                parentParts.removeAt(parentParts.lastIndex)
            }
            else -> parentParts.add(part)
        }
    }
    require(parentParts.isNotEmpty() && parentParts.first() in allowedRoots) {
        "归档符号链接指向未授权目录：$entryPath -> $target"
    }
}

fun CloudGateway.uploadPrivateDataBackup(
    appRemoteDirectory: String,
    archiveFile: File,
    record: PrivateDataRecord,
    fastVerify: Boolean = false,
    stage: (String) -> Unit = {},
) {
    val root = normalizeRemoteDirectory(appRemoteDirectory)
    require(isValidPrivateDataRecord(root, record)) { "私有目录备份元数据无效" }
    stage("计算归档校验值")
    val expected = digest(archiveFile)
    check(expected.sha256 == record.sha256 && expected.size == record.size) { "私有目录归档校验值不匹配" }
    uploadVerified(record.archivePath, archiveFile, expected, stage, fastVerify = fastVerify)
    checkCancellation()
    val recordPath = privateDataRecordPath(root, record.archiveName)
    val encoded = SyncJson.encodeToString(record).toByteArray()
    stage("提交私有目录备份记录")
    commitVerified(recordPath, encoded)
}

fun CloudGateway.downloadPrivateDataBackup(
    record: PrivateDataRecord,
    destination: File,
    progress: (TransferProgress) -> Unit = {},
    stage: (String) -> Unit = {},
) {
    val tracker = TransferTracker(TransferDirection.DOWNLOAD, record.archivePath, record.size, progress)
    try {
        validatePackageName(record.packageName)
        check(record.schema == 1 && record.size > 0 && record.sha256.matches(Regex("[a-f0-9]{64}"))) { "私有目录备份记录无效" }
        stage("下载私有目录归档")
        tracker.start()
        val sha = MessageDigest.getInstance("SHA-256")
        var count = 0L
        open(record.archivePath).use { input ->
            destination.outputStream().use { output ->
                val buffer = ByteArray(128 * 1024)
                while (true) {
                    checkCancellation()
                    val read = input.read(buffer)
                    if (read < 0) break
                    if (read == 0) continue
                    check(read.toLong() <= record.size - count) { "归档文件超过记录大小" }
                    output.write(buffer, 0, read)
                    sha.update(buffer, 0, read)
                    count += read
                    tracker.add(read.toLong())
                }
            }
        }
        stage("校验私有目录归档")
        val actualSha = sha.digest().joinToString("") { "%02x".format(it) }
        check(count == record.size && actualSha == record.sha256) { "私有目录归档大小或 SHA-256 校验失败" }
        tracker.complete()
    } catch (exception: Exception) {
        if (Thread.currentThread().isInterrupted || exception is InterruptedIOException) tracker.cancelled() else tracker.failed()
        destination.delete()
        throw exception
    }
}

data class CachedPrivateDataRecord(val etag: String, val record: PrivateDataRecord)

data class PrivateDataCatalogResult(
    val backups: List<RemotePrivateDataBackup>,
    val problems: List<CatalogProblem>,
    val recordCache: Map<String, CachedPrivateDataRecord>,
)

class RemotePrivateDataCatalog(private val cloud: CloudGateway, private val parallelism: Int = 1) {
    fun read(appRemoteDirectories: List<String>, packageName: String? = null): Pair<List<RemotePrivateDataBackup>, List<CatalogProblem>> {
        val result = readIncremental(appRemoteDirectories, packageName)
        return result.backups to result.problems
    }

    fun readIncremental(
        appRemoteDirectories: List<String>, packageName: String? = null,
        previousRecords: Map<String, CachedPrivateDataRecord> = emptyMap(),
    ): PrivateDataCatalogResult {
        val problems = java.util.Collections.synchronizedList(mutableListOf<CatalogProblem>())
        val cache = java.util.concurrent.ConcurrentHashMap<String, CachedPrivateDataRecord>()
        val dirs = appRemoteDirectories.filter { it.isNotBlank() }.map(::normalizeRemoteDirectory).distinct()
        val listings = arrayOfNulls<List<RecordSource>>(dirs.size)

        fun <T> readAt(path: String, block: () -> T): T? = try {
            checkCancellation()
            block()
        } catch (exception: Exception) {
            checkCancellation()
            problems.add(CatalogProblem(path, exception.message?.take(180) ?: "读取私有目录备份失败"))
            null
        }

        forEachCatalogParallel(dirs, parallelism) { index, dir ->
            val dataDir = remoteChildPath(dir, PRIVATE_DATA_DIR)
            val archiveNames = readAt(dataDir) {
                cloud.list(dataDir).asSequence().filter { !it.isDirectory && isPrivateDataArchiveName(it.name) }
                    .map { it.name }.toSet()
            }.orEmpty()
            if (archiveNames.isNotEmpty()) {
                val recordsDir = remoteChildPath(dir, PRIVATE_DATA_RECORDS_DIR)
                listings[index] = readAt(recordsDir) {
                    cloud.list(recordsDir).filter { !it.isDirectory && it.name.endsWith(".json", ignoreCase = true) }
                        .map { RecordSource(dir, remoteChildPath(recordsDir, it.name), it.strongEtag(), archiveNames) }
                }
            }
        }

        val sources = listings.filterNotNull().flatten()
        val results = arrayOfNulls<RemotePrivateDataBackup>(sources.size)
        forEachCatalogParallel(sources, parallelism) { index, source ->
            results[index] = readAt(source.path) {
                val cached = previousRecords[source.path]?.takeIf { it.etag == source.etag }
                val record = cached?.record ?: SyncJson.decodeFromString<PrivateDataRecord>(
                    cloud.readBytes(source.path, 256 * 1024).toString(Charsets.UTF_8))
                if (packageName != null && record.packageName != packageName) return@readAt null
                val resolved = resolvePrivateDataArchivePath(source.directory, record) ?: return@readAt null
                if (record.archiveName !in source.archiveNames) return@readAt null
                if (source.etag != null) cache[source.path] = CachedPrivateDataRecord(source.etag, record)
                RemotePrivateDataBackup(source.directory, if (resolved == record.archivePath) record else record.copy(archivePath = resolved))
            }
        }
        val sorted = results.filterNotNull().distinctBy { it.record.archivePath to it.record.sha256 }
            .sortedByDescending { it.record.createdAt }
        return PrivateDataCatalogResult(sorted, problems.toList(), cache.toMap())
    }

    private data class RecordSource(val directory: String, val path: String, val etag: String?, val archiveNames: Set<String>)
}
