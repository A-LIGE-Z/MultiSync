package dev.multisync.core

import java.io.File
import java.io.InputStream
import kotlinx.serialization.encodeToString
import org.junit.Assert.*
import org.junit.Test

class ArchiveCatalogTest {
    private class FakeCloud : CloudGateway {
        val objects = mutableMapOf<String, ByteArray>()
        val failOnList = mutableSetOf<String>()

        override fun exists(path: String) = objects.containsKey(path)
        override fun putFile(path: String, file: File) { objects[path] = file.readBytes() }
        override fun putBytes(path: String, bytes: ByteArray) { objects[path] = bytes }
        override fun delete(path: String): Boolean { objects.remove(path); return true }
        override fun open(path: String): InputStream = checkNotNull(objects[path]) { "Missing $path" }.inputStream()
        override fun list(path: String): List<RemoteEntry> {
            val normalized = normalizeRemoteDirectory(path)
            if (normalized in failOnList) error("HTTP 503")
            val prefix = if (normalized == "/") "" else "$normalized/"
            val out = linkedMapOf<String, RemoteEntry>()
            for ((key, value) in objects) {
                if (!key.startsWith(prefix)) continue
                val rest = key.removePrefix(prefix)
                val slash = rest.indexOf('/')
                if (slash < 0) out[rest] = RemoteEntry(rest, false, value.size.toLong())
                else out.putIfAbsent(rest.substring(0, slash), RemoteEntry(rest.substring(0, slash), true, 0))
            }
            return out.values.toList()
        }
    }

    @Test fun readsIndexedRecordsAndFallsBackToUncoveredIndividualRecords() {
        val cloud = FakeCloud()
        val root = "多端同步/backups"
        val rec1 = ArchiveRecord(
            deviceId = "dev1", ruleId = "r1", sourceIdentity = "id1", originalName = "a.zip",
            objectPath = "$root/objects/aa/${"a".repeat(64)}/blob", sha256 = "a".repeat(64), size = 10, archivedAt = 200L,
        )
        val rec2 = ArchiveRecord(
            deviceId = "dev1", ruleId = "r1", sourceIdentity = "id2", originalName = "b.zip",
            objectPath = "$root/objects/bb/${"b".repeat(64)}/blob", sha256 = "b".repeat(64), size = 20, archivedAt = 100L,
        )
        val id1 = archiveRecordId(rec1.deviceId, rec1.ruleId, rec1.sourceIdentity, rec1.originalName, rec1.sha256)
        val id2 = archiveRecordId(rec2.deviceId, rec2.ruleId, rec2.sourceIdentity, rec2.originalName, rec2.sha256)

        cloud.putBytes("$root/records/dev1/index.json", SyncJson.encodeToString(listOf(rec1)).toByteArray())
        cloud.putBytes("$root/records/dev1/$id1.json", SyncJson.encodeToString(rec1).toByteArray())
        cloud.putBytes("$root/records/dev1/$id2.json", SyncJson.encodeToString(rec2).toByteArray())

        val (files, problems) = RemoteArchiveCatalog(cloud, parallelism = 2).read(listOf(root))
        assertTrue(problems.isEmpty())
        assertEquals(listOf("a.zip", "b.zip"), files.map { it.record.originalName })
    }

    @Test fun isolatesBrokenRootWithoutDiscardingHealthyRoot() {
        val cloud = FakeCloud()
        val okRoot = "多端同步/backups-ok"
        val badRoot = "多端同步/backups-bad"
        cloud.failOnList.add("$badRoot/records")
        val rec = ArchiveRecord(
            deviceId = "dev2", ruleId = "r2", sourceIdentity = "id9", originalName = "keep.tar",
            objectPath = "$okRoot/objects/cc/${"c".repeat(64)}/blob", sha256 = "c".repeat(64), size = 42, archivedAt = 500L,
        )
        cloud.putBytes("$okRoot/records/dev2/index.json", SyncJson.encodeToString(listOf(rec)).toByteArray())

        val (files, problems) = RemoteArchiveCatalog(cloud, parallelism = 2).read(listOf(okRoot, badRoot))
        assertEquals(1, files.size)
        assertEquals("keep.tar", files.single().record.originalName)
        assertEquals(1, problems.size)
        assertEquals("$badRoot/records", problems.single().path)
    }

    @Test fun deleteArchivedFilesUpdatesIndexAndDeletesUnreferencedBlob() {
        val cloud = FakeCloud()
        val root = "多端同步/backups"
        val sha = "d".repeat(64)
        val blobPath = "$root/objects/${sha.take(2)}/$sha/blob"
        val rec = ArchiveRecord(
            deviceId = "dev1", ruleId = "r1", sourceIdentity = "id1", originalName = "solo.zip",
            objectPath = blobPath, sha256 = sha, size = 16, archivedAt = 300L,
        )
        val recId = archiveRecordId(rec.deviceId, rec.ruleId, rec.sourceIdentity, rec.originalName, rec.sha256)
        cloud.putBytes(blobPath, ByteArray(16) { 1 })
        cloud.putBytes("$root/records/dev1/$recId.json", SyncJson.encodeToString(rec).toByteArray())
        cloud.putBytes("$root/records/dev1/index.json", SyncJson.encodeToString(listOf(rec)).toByteArray())

        val removed = cloud.deleteArchivedFiles(listOf(ArchivedFile(root, rec)))
        assertEquals(1, removed)
        assertFalse(cloud.exists(blobPath))
        assertFalse(cloud.exists("$root/records/dev1/$recId.json"))
        assertFalse(cloud.exists("$root/records/dev1/index.json"))

        val (afterFiles, afterProblems) = RemoteArchiveCatalog(cloud, parallelism = 2).read(listOf(root))
        assertTrue(afterProblems.isEmpty())
        assertTrue(afterFiles.isEmpty())
    }

    @Test fun deleteArchivedFilesKeepsSharedDeduplicatedBlobWhenStillReferenced() {
        val cloud = FakeCloud()
        val root = "多端同步/backups"
        val sha = "e".repeat(64)
        val blobPath = "$root/objects/${sha.take(2)}/$sha/blob"
        val rec1 = ArchiveRecord(
            deviceId = "dev1", ruleId = "r1", sourceIdentity = "id1", originalName = "copy1.zip",
            objectPath = blobPath, sha256 = sha, size = 24, archivedAt = 400L,
        )
        val rec2 = ArchiveRecord(
            deviceId = "dev2", ruleId = "r2", sourceIdentity = "id2", originalName = "copy2.zip",
            objectPath = blobPath, sha256 = sha, size = 24, archivedAt = 500L,
        )
        val id1 = archiveRecordId(rec1.deviceId, rec1.ruleId, rec1.sourceIdentity, rec1.originalName, rec1.sha256)
        val id2 = archiveRecordId(rec2.deviceId, rec2.ruleId, rec2.sourceIdentity, rec2.originalName, rec2.sha256)
        cloud.putBytes(blobPath, ByteArray(24) { 2 })
        cloud.putBytes("$root/records/dev1/$id1.json", SyncJson.encodeToString(rec1).toByteArray())
        cloud.putBytes("$root/records/dev1/index.json", SyncJson.encodeToString(listOf(rec1)).toByteArray())
        cloud.putBytes("$root/records/dev2/$id2.json", SyncJson.encodeToString(rec2).toByteArray())
        cloud.putBytes("$root/records/dev2/index.json", SyncJson.encodeToString(listOf(rec2)).toByteArray())

        val removed = cloud.deleteArchivedFiles(listOf(ArchivedFile(root, rec1)))
        assertEquals(1, removed)
        // Shared deduplicated blob MUST remain intact for dev2!
        assertTrue(cloud.exists(blobPath))
        assertFalse(cloud.exists("$root/records/dev1/$id1.json"))

        val (afterFiles, afterProblems) = RemoteArchiveCatalog(cloud, parallelism = 2).read(listOf(root))
        assertTrue(afterProblems.isEmpty())
        assertEquals(listOf("copy2.zip"), afterFiles.map { it.record.originalName })
    }
}
