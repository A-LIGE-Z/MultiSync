package dev.multisync.core

import java.io.File
import java.io.InputStream
import java.io.InterruptedIOException
import java.security.MessageDigest
import java.util.UUID
import kotlinx.serialization.encodeToString
import kotlinx.serialization.decodeFromString

interface CloudGateway : AutoCloseable {
    fun exists(path: String): Boolean
    fun statSize(path: String): Long? = null
    fun putFile(path: String, file: File)
    fun putFile(path: String, file: File, expected: FileDigest?) = putFile(path, file)
    fun putBytes(path: String, bytes: ByteArray)
    fun open(path: String): InputStream
    fun list(path: String): List<RemoteEntry>
    fun listDirectories(path: String): List<RemoteEntry> = list(path).filter { it.isDirectory }
    fun checkConnection() { list("") }
    fun copyFile(source: String, destination: String): Boolean = false
    fun delete(path: String): Boolean = false
    override fun close() {}
}

fun digest(stream: InputStream): FileDigest = copyAndDigest(stream)

/** Calculates the integrity digest while optionally writing the bytes to a private snapshot. */
fun copyAndDigest(stream: InputStream, destination: java.io.OutputStream? = null): FileDigest {
    val sha = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(128 * 1024)
    var count = 0L
    while (true) {
        checkCancellation()
        val read = stream.read(buffer)
        if (read < 0) break
        if (read == 0) continue
        destination?.write(buffer, 0, read)
        sha.update(buffer, 0, read)
        count += read
    }
    return FileDigest(sha.digest().joinToString("") { "%02x".format(it) }, count)
}

fun digest(file: File): FileDigest = file.inputStream().use(::digest)

/** Stable id of an archive record, also used as its record file name under records/<device>/. */
fun archiveRecordId(deviceId: String, ruleId: String, sourceIdentity: String, originalName: String, sha256: String): String =
    UUID.nameUUIDFromBytes("$deviceId|$ruleId|$sourceIdentity|$originalName|$sha256".toByteArray()).toString()

fun checkCancellation() {
    if (Thread.currentThread().isInterrupted) throw InterruptedIOException("任务已取消")
}

fun CloudGateway.readBytes(path: String, maxBytes: Int = 1024 * 1024): ByteArray = open(path).use { input ->
    val output = java.io.ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    while (true) {
        checkCancellation()
        val count = input.read(buffer)
        if (count < 0) break
        require(output.size() + count <= maxBytes) { "远端记录超过大小限制" }
        output.write(buffer, 0, count)
    }
    output.toByteArray()
}

class RemoteContentMismatch : IllegalStateException("远端文件校验失败，本地文件已保留")

fun CloudGateway.verify(path: String, expected: FileDigest) {
    val actual = open(path).use(::digest)
    if (actual != expected) throw RemoteContentMismatch()
}

/**
 * Fast post-upload check: confirms remote size matches [expected.size] via metadata (`HEAD`/`PROPFIND`/`stat`).
 * Falls back to full SHA-256 read-back if the server does not report content length.
 */
fun CloudGateway.verifyQuick(path: String, expected: FileDigest) {
    val remoteSize = statSize(path)
    if (remoteSize == null) {
        verify(path, expected)
        return
    }
    if (remoteSize != expected.size) throw RemoteContentMismatch()
}

fun CloudGateway.uploadVerified(
    path: String,
    snapshot: File,
    expected: FileDigest,
    stage: (String) -> Unit = {},
    fastVerify: Boolean = false,
): Boolean {
    if (exists(path)) {
        stage(if (fastVerify) "已有文件快速校验" else "已有文件回读校验")
        try {
            if (fastVerify) verifyQuick(path, expected) else verify(path, expected)
            return false
        } catch (_: RemoteContentMismatch) { stage("修复不完整的远端文件") }
    }
    stage("上传中")
    try { putFile(path, snapshot, expected) }
    catch (exception: Exception) {
        if (exception !is java.io.IOException &&
            !(exception is WebDavResponseException && (exception.statusCode >= 500 || exception.statusCode == 423)) &&
            !(exception is OpenListResponseException && (exception.statusCode >= 500 || exception.statusCode == 423))) throw exception
        // Ambiguous upload failure always requires strict full SHA-256 verification.
        stage("上传响应中断，回读校验")
        try { verify(path, expected); return true }
        catch (verification: Exception) { exception.addSuppressed(verification); throw exception }
    }
    if (fastVerify) {
        stage("远端快速校验")
        verifyQuick(path, expected)
    } else {
        stage("远端回读校验")
        verify(path, expected)
    }
    return true
}

fun CloudGateway.commitVerified(path: String, bytes: ByteArray) {
    try { putBytes(path, bytes) }
    catch (exception: Exception) {
        if (exception !is java.io.IOException && !(exception is WebDavResponseException && (exception.statusCode >= 500 || exception.statusCode == 423))) throw exception
        try { check(readBytes(path).contentEquals(bytes)) { "记录内容不完整" } }
        catch (verification: Exception) { exception.addSuppressed(verification); throw exception }
        return // The ambiguous response has already been resolved by an exact read-back.
    }
    check(readBytes(path).contentEquals(bytes)) { "记录提交校验失败，本地文件已保留" }
}

data class ArchiveResult(
    val uploaded: Boolean,
    val deleted: Boolean,
    val sourceChanged: Boolean,
    val objectPath: String,
    val record: ArchiveRecord? = null,
)

fun CloudGateway.readDeviceArchiveIndex(remoteDirectory: String, deviceId: String): List<ArchiveRecord> {
    val root = normalizeRemoteDirectory(remoteDirectory)
    val indexPath = remoteChildPath(root, "records/$deviceId/index.json")
    if (!exists(indexPath)) return emptyList()
    return runCatching {
        SyncJson.decodeFromString<List<ArchiveRecord>>(readBytes(indexPath, 4 * 1024 * 1024).toString(Charsets.UTF_8))
    }.getOrDefault(emptyList())
}

fun CloudGateway.flushDeviceArchiveIndex(
    remoteDirectory: String,
    deviceId: String,
    newRecords: List<ArchiveRecord>,
    preloadedExisting: List<ArchiveRecord>? = null,
) {
    if (newRecords.isEmpty()) return
    val root = normalizeRemoteDirectory(remoteDirectory)
    val indexPath = remoteChildPath(root, "records/$deviceId/index.json")
    val existing = preloadedExisting ?: readDeviceArchiveIndex(root, deviceId)
    val newKeys = newRecords.mapTo(HashSet(newRecords.size)) {
        listOf(it.deviceId, it.ruleId, it.sourceIdentity, it.originalName, it.sha256)
    }
    val merged = (existing.filterNot {
        listOf(it.deviceId, it.ruleId, it.sourceIdentity, it.originalName, it.sha256) in newKeys
    } + newRecords).sortedByDescending { it.archivedAt }.take(2000)
    commitVerified(indexPath, SyncJson.encodeToString(merged).toByteArray())
}

class ArchiveEngine(private val cloud: CloudGateway) {
    fun archive(
        snapshot: File, originalName: String, sourceIdentity: String,
        remoteDirectory: String, deviceId: String, ruleId: String,
        deleteAfterVerify: Boolean,
        sourceStillMatches: (FileDigest) -> Boolean,
        deleteSource: (FileDigest) -> Boolean,
        stage: (String) -> Unit = {},
        relativePath: String = "",
        deviceName: String = "",
        snapshotDigest: FileDigest? = null,
        updateIndex: Boolean = true,
        fastVerify: Boolean = false,
    ): ArchiveResult {
        val root = normalizeRemoteDirectory(remoteDirectory)
        val expected = snapshotDigest ?: run {
            stage("计算校验值")
            digest(snapshot)
        }
        check(snapshot.length() == expected.size) { "暂存文件大小已变化，本地文件已保留" }
        val objectPath = remoteChildPath(root, "objects/${expected.sha256.take(2)}/${expected.sha256}/blob")
        // Never use fastVerify when local source will be deleted after verification.
        val allowFastVerify = fastVerify && !deleteAfterVerify
        val uploaded = cloud.uploadVerified(objectPath, snapshot, expected, stage, fastVerify = allowFastVerify)
        checkCancellation()
        val recordId = archiveRecordId(deviceId, ruleId, sourceIdentity, originalName, expected.sha256)
        val recordPath = remoteChildPath(root, "records/$deviceId/$recordId.json")
        val record = ArchiveRecord(
            deviceId = deviceId, ruleId = ruleId, sourceIdentity = sourceIdentity,
            originalName = originalName, relativePath = relativePath, deviceName = deviceName, objectPath = objectPath,
            sha256 = expected.sha256, size = expected.size, archivedAt = System.currentTimeMillis(),
        )
        stage("提交来源记录")
        val previous = if (cloud.exists(recordPath)) {
            val bytes = cloud.readBytes(recordPath)
            runCatching { SyncJson.decodeFromString<ArchiveRecord>(bytes.toString(Charsets.UTF_8)) }.getOrNull()
        } else null
        if (previous?.copy(archivedAt = record.archivedAt) != record) {
            cloud.commitVerified(recordPath, SyncJson.encodeToString(record).toByteArray())
        }
        if (updateIndex) {
            // Maintain a lightweight per-device index so listing is a couple of requests instead of one per record.
            runCatching { cloud.flushDeviceArchiveIndex(root, deviceId, listOf(record)) }
        }
        checkCancellation()
        if (!deleteAfterVerify) return ArchiveResult(uploaded, false, false, objectPath, record)
        stage("检查本地文件")
        if (!sourceStillMatches(expected)) return ArchiveResult(uploaded, false, true, objectPath, record)
        checkCancellation()
        stage("清理本地文件")
        check(deleteSource(expected)) { "远端已归档，本地清理失败，稍后重试" }
        return ArchiveResult(uploaded, true, false, objectPath, record)
    }
}
