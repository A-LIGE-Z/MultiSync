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
)

data class RemotePrivateDataBackup(val directory: String, val record: PrivateDataRecord)

fun formatPrivateDataTimestamp(timeMillis: Long): String =
    SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(timeMillis))

fun privateDataArchiveName(applicationName: String, timestamp: String): String {
    require(timestamp.matches(Regex("\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}"))) { "私有目录备份时间戳无效" }
    return "${applicationFolderName(applicationName)}私有目录文件$timestamp.tar.gz"
}

fun privateDataArchivePath(appRemoteDirectory: String, archiveName: String): String {
    require(archiveName.endsWith(".tar.gz") && !archiveName.contains('/') && !archiveName.contains('\\')) { "私有目录归档文件名无效" }
    return remoteChildPath(appRemoteDirectory, "$PRIVATE_DATA_DIR/$archiveName")
}

fun privateDataRecordPath(appRemoteDirectory: String, archiveName: String): String {
    require(archiveName.endsWith(".tar.gz") && !archiveName.contains('/') && !archiveName.contains('\\')) { "私有目录归档文件名无效" }
    return remoteChildPath(appRemoteDirectory, "$PRIVATE_DATA_RECORDS_DIR/${archiveName.removeSuffix(".tar.gz")}.json")
}

fun resolvePrivateDataArchivePath(appRemoteDirectory: String, record: PrivateDataRecord): String? {
    if (record.schema != 1 || record.size <= 0 || !record.sha256.matches(Regex("[a-f0-9]{64}"))) return null
    if (runCatching { validatePackageName(record.packageName) }.isFailure) return null
    if (!record.archiveName.endsWith(".tar.gz") || record.archiveName.contains('/') || record.archiveName.contains('\\')) return null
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

fun CloudGateway.uploadPrivateDataBackup(
    appRemoteDirectory: String,
    archiveFile: File,
    record: PrivateDataRecord,
    stage: (String) -> Unit = {},
) {
    val root = normalizeRemoteDirectory(appRemoteDirectory)
    require(isValidPrivateDataRecord(root, record)) { "私有目录备份元数据无效" }
    stage("计算归档校验值")
    val expected = digest(archiveFile)
    check(expected.sha256 == record.sha256 && expected.size == record.size) { "私有目录归档校验值不匹配" }
    uploadVerified(record.archivePath, archiveFile, expected, stage)
    checkCancellation()
    val recordPath = privateDataRecordPath(root, record.archiveName)
    val encoded = SyncJson.encodeToString(record).toByteArray()
    stage("提交私有目录备份记录")
    commitVerified(recordPath, encoded)
    check(readBytes(recordPath).contentEquals(encoded)) { "私有目录备份记录校验失败" }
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

class RemotePrivateDataCatalog(private val cloud: CloudGateway) {
    fun read(appRemoteDirectories: List<String>, packageName: String? = null): Pair<List<RemotePrivateDataBackup>, List<CatalogProblem>> {
        val problems = mutableListOf<CatalogProblem>()
        val results = mutableListOf<RemotePrivateDataBackup>()
        val dirs = appRemoteDirectories.filter { it.isNotBlank() }.map(::normalizeRemoteDirectory).distinct()
        for (dir in dirs) {
            checkCancellation()
            val dataDir = remoteChildPath(dir, PRIVATE_DATA_DIR)
            val recordsDir = remoteChildPath(dir, PRIVATE_DATA_RECORDS_DIR)
            val archiveNames = try {
                cloud.list(dataDir).filter { !it.isDirectory && it.name.endsWith(".tar.gz", ignoreCase = true) }.map { it.name }.toSet()
            } catch (exception: Exception) {
                checkCancellation()
                problems.add(CatalogProblem(dataDir, exception.message?.take(180) ?: "读取私有目录失败"))
                continue
            }
            val recordEntries = try {
                cloud.list(recordsDir).filter { !it.isDirectory && it.name.endsWith(".json", ignoreCase = true) }
            } catch (exception: Exception) {
                checkCancellation()
                problems.add(CatalogProblem(recordsDir, exception.message?.take(180) ?: "读取私有目录记录失败"))
                continue
            }
            for (entry in recordEntries) {
                checkCancellation()
                val recordPath = remoteChildPath(recordsDir, entry.name)
                try {
                    val record = SyncJson.decodeFromString<PrivateDataRecord>(cloud.readBytes(recordPath, 256 * 1024).toString(Charsets.UTF_8))
                    if (packageName != null && record.packageName != packageName) continue
                    val resolvedArchivePath = resolvePrivateDataArchivePath(dir, record) ?: continue
                    if (record.archiveName !in archiveNames) continue
                    val resolvedRecord = if (resolvedArchivePath == record.archivePath) record else record.copy(archivePath = resolvedArchivePath)
                    results.add(RemotePrivateDataBackup(dir, resolvedRecord))
                } catch (exception: Exception) {
                    checkCancellation()
                    problems.add(CatalogProblem(recordPath, exception.message?.take(180) ?: "解析记录失败"))
                }
            }
        }
        val sorted = results.distinctBy { it.record.archivePath + "|" + it.record.sha256 }
            .sortedByDescending { it.record.createdAt }
        return sorted to problems
    }
}
