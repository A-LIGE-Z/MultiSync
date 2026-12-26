package dev.multisync.core

import java.io.File
import java.io.InputStream
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Test

class ArchiveEngineTest {
    private fun recordKeys(cloud: FakeCloud) = cloud.objects.keys.filter {
        (it.startsWith("records/") || it.contains("/records/")) && !it.endsWith("/index.json")
    }

    @Test fun rootDirectoryArchivesAreVerifiedAndDeduplicatedWithoutAnExtraPathPrefix() {
        val cloud = FakeCloud()
        val file = snapshot()
        try {
            val engine = ArchiveEngine(cloud)
            engine.archive(file, "one.zip", "1", "/", "device-a", "rule", false, { true }, { true })
            val result = engine.archive(file, "two.zip", "2", "/", "device-b", "rule", true, { true }, { true })
            assertTrue(result.objectPath.startsWith("objects/"))
            assertFalse(result.uploaded)
            assertTrue(result.deleted)
            assertEquals(1, cloud.contentUploads)
            assertEquals(2, recordKeys(cloud).size)
        } finally { file.delete() }
    }

    @Test fun sameFilenameWithDifferentContentPreservesBothBackupsWithoutOverwriting() {
        val cloud = FakeCloud()
        val first = Files.createTempFile("backup-v1", ".bin").toFile().apply { writeText("backup version 1") }
        val second = Files.createTempFile("backup-v2", ".bin").toFile().apply { writeText("backup version 2") }
        try {
            val engine = ArchiveEngine(cloud)
            val r1 = engine.archive(first, "backup.zip", "1", "backups", "device-a", "rule", true, { true }, { true })
            val r2 = engine.archive(second, "backup.zip", "2", "backups", "device-b", "rule", true, { true }, { true })
            assertNotEquals(r1.objectPath, r2.objectPath)
            assertTrue(r1.uploaded && r2.uploaded)
            assertEquals(2, cloud.contentUploads)
            assertArrayEquals("backup version 1".toByteArray(), cloud.objects[r1.objectPath])
            assertArrayEquals("backup version 2".toByteArray(), cloud.objects[r2.objectPath])
            assertEquals(2, recordKeys(cloud).size)
        } finally {
            first.delete()
            second.delete()
        }
    }

    private class FakeCloud : CloudGateway {
        val objects = mutableMapOf<String, ByteArray>()
        var contentUploads = 0
        var corruptUpload = false
        var failRecord = false
        var corruptRecord = false
        var responseLost = false
        var recordResponseLost = false
        val reads = mutableListOf<String>()
        override fun exists(path: String) = objects.containsKey(path)
        override fun statSize(path: String): Long? = objects[path]?.size?.toLong()
        override fun putFile(path: String, file: File) {
            contentUploads++
            objects[path] = if (corruptUpload) "truncated".toByteArray() else file.readBytes()
            if (responseLost) throw java.io.IOException("response lost after upload")
        }
        override fun putBytes(path: String, bytes: ByteArray) {
            if (failRecord) error("record write failed")
            objects[path] = if (corruptRecord) "{}".toByteArray() else bytes
            if (recordResponseLost) throw java.io.IOException("response lost after commit")
        }
        override fun open(path: String): InputStream {
            reads.add(path)
            return checkNotNull(objects[path]).inputStream()
        }
        override fun list(path: String) = emptyList<RemoteEntry>()
    }

    @Test fun copiedSnapshotIsHashedOnceAndCommittedRecordOnlyNeedsOneReadback() {
        val cloud = FakeCloud().apply { recordResponseLost = true }
        val data = "snapshot to hash".toByteArray()
        val file = Files.createTempFile("copy-and-hash", ".bin").toFile()
        try {
            val computed = file.outputStream().use { output -> copyAndDigest(data.inputStream(), output) }
            assertEquals(digest(data.inputStream()), computed)
            assertArrayEquals(data, file.readBytes())
            var deletionDigest: FileDigest? = null
            val result = ArchiveEngine(cloud).archive(file, "backup.bin", "source", "backups", "device", "rule", true,
                sourceStillMatches = { it == computed }, deleteSource = { deletionDigest = it; true }, snapshotDigest = computed)
            assertTrue(result.deleted)
            assertEquals(computed, deletionDigest)
            assertEquals(1, cloud.reads.count { it == recordKeys(cloud).single() })
            assertEquals(1, cloud.reads.count { it == result.objectPath })
        } finally { file.delete() }
    }

    private fun snapshot(): File = Files.createTempFile("backup", ".bin").toFile().apply { writeText("a complete backup") }

    @Test fun responseLossCanBeRecoveredOnlyAfterContentAndRecordAreActuallyVerified() {
        val cloud = FakeCloud().apply { responseLost = true; recordResponseLost = true }
        val file = snapshot()
        try {
            var deleted = false
            val result = ArchiveEngine(cloud).archive(file, "backup.zip", "1", "backups", "device", "rule", true, { true }, { deleted = true; true })
            assertTrue(result.uploaded)
            assertTrue(deleted)
            assertEquals(1, cloud.contentUploads)
        } finally { file.delete() }
    }

    @Test fun aTruncatedExistingHashObjectIsRepairedBeforeAnyLocalDeletion() {
        val cloud = FakeCloud()
        val file = snapshot()
        try {
            val hash = digest(file)
            cloud.objects["backups/objects/${hash.sha256.take(2)}/${hash.sha256}/blob"] = "partial".toByteArray()
            val result = ArchiveEngine(cloud).archive(file, "backup.zip", "1", "backups", "device", "rule", true, { true }, { true })
            assertTrue(result.uploaded)
            assertTrue(result.deleted)
            assertEquals(1, cloud.contentUploads)
        } finally { file.delete() }
    }

    @Test fun lostResponseWithCorruptRemoteContentDoesNotPermitDeletion() {
        val cloud = FakeCloud().apply { responseLost = true; corruptUpload = true }
        val file = snapshot()
        try {
            var deleted = false
            assertThrows(java.io.IOException::class.java) {
                ArchiveEngine(cloud).archive(file, "backup.zip", "1", "backups", "device", "rule", true, { true }, { deleted = true; true })
            }
            assertFalse(deleted)
        } finally { file.delete() }
    }

    @Test fun newUploadIsVerifiedAndRecordedBeforeDeletion() {
        val cloud = FakeCloud()
        val file = snapshot()
        var deleted = false
        try {
            val result = ArchiveEngine(cloud).archive(file, "backup.zip", "document:1", "backups", "device", "rule", true,
                sourceStillMatches = { it == digest(file) }, deleteSource = {
                    assertTrue(cloud.objects.keys.any { it.contains("/records/") })
                    deleted = true; true
                })
            assertTrue(deleted)
            assertTrue(result.uploaded)
            assertEquals(1, cloud.contentUploads)
        } finally { file.delete() }
    }

    @Test fun sameContentOnAnotherDeviceSkipsUploadAndKeepsBothSourceRecords() {
        val cloud = FakeCloud()
        val file = snapshot()
        try {
            val engine = ArchiveEngine(cloud)
            engine.archive(file, "one.zip", "1", "backups", "device-a", "rule", true, { true }, { true })
            val result = engine.archive(file, "renamed.zip", "2", "backups", "device-b", "rule", true, { true }, { true })
            assertFalse(result.uploaded)
            assertTrue(result.deleted)
            assertEquals(1, cloud.contentUploads)
            assertEquals(2, recordKeys(cloud).size)
        } finally { file.delete() }
    }

    @Test fun corruptedUploadNeverDeletesSourceOrPublishesRecord() {
        val cloud = FakeCloud().apply { corruptUpload = true }
        val file = snapshot()
        var deleted = false
        try {
            assertThrows(IllegalStateException::class.java) {
                ArchiveEngine(cloud).archive(file, "backup.zip", "1", "backups", "device", "rule", true, { true }, { deleted = true; true })
            }
            assertFalse(deleted)
            assertFalse(cloud.objects.keys.any { it.contains("/records/") })
        } finally { file.delete() }
    }

    @Test fun preexistingCorruptObjectIsNotTrustedWhenRepairAlsoFails() {
        val cloud = FakeCloud().apply { corruptUpload = true }
        val file = snapshot()
        var deleted = false
        try {
            val hash = digest(file).sha256
            cloud.objects["backups/objects/${hash.take(2)}/$hash/blob"] = "wrong".toByteArray()
            assertThrows(IllegalStateException::class.java) {
                ArchiveEngine(cloud).archive(file, "backup.zip", "1", "backups", "device", "rule", true, { true }, { deleted = true; true })
            }
            assertFalse(deleted)
            assertEquals(1, cloud.contentUploads)
        } finally { file.delete() }
    }

    @Test fun failedSourceRecordCommitNeverDeletesLocal() {
        val file = snapshot()
        var deleted = false
        try {
            assertThrows(IllegalStateException::class.java) {
                ArchiveEngine(FakeCloud().apply { failRecord = true }).archive(file, "backup.zip", "1", "backups", "device", "rule", true, { true }, { deleted = true; true })
            }
            assertFalse(deleted)
        } finally { file.delete() }
    }

    @Test fun unreadableSourceRecordNeverDeletesLocal() {
        val file = snapshot()
        var deleted = false
        try {
            assertThrows(Exception::class.java) {
                ArchiveEngine(FakeCloud().apply { corruptRecord = true }).archive(file, "backup.zip", "1", "backups", "device", "rule", true, { true }, { deleted = true; true })
            }
            assertFalse(deleted)
        } finally { file.delete() }
    }

    @Test fun changedSourceIsRetainedAfterSuccessfulArchive() {
        val file = snapshot()
        var deleted = false
        try {
            val result = ArchiveEngine(FakeCloud()).archive(file, "backup.zip", "1", "backups", "device", "rule", true, { false }, { deleted = true; true })
            assertTrue(result.sourceChanged)
            assertFalse(deleted)
        } finally { file.delete() }
    }

    @Test fun retryAfterCleanupFailureUsesExistingContentAndRecord() {
        val cloud = FakeCloud()
        val file = snapshot()
        try {
            val engine = ArchiveEngine(cloud)
            assertThrows(IllegalStateException::class.java) {
                engine.archive(file, "backup.zip", "1", "backups", "device", "rule", true, { true }, { false })
            }
            val result = engine.archive(file, "backup.zip", "1", "backups", "device", "rule", true, { true }, { true })
            assertTrue(result.deleted)
            assertEquals(1, cloud.contentUploads)
            assertEquals(1, recordKeys(cloud).size)
        } finally { file.delete() }
    }

    @Test fun renamedDocumentKeepsASeparateSourceRecordWithoutUploadingAgain() {
        val cloud = FakeCloud()
        val file = snapshot()
        try {
            val engine = ArchiveEngine(cloud)
            engine.archive(file, "old.zip", "stable-document-id", "backups", "device", "rule", false, { true }, { true })
            engine.archive(file, "new.zip", "stable-document-id", "backups", "device", "rule", true, { true }, { true })
            assertEquals(1, cloud.contentUploads)
            assertEquals(2, recordKeys(cloud).size)
        } finally { file.delete() }
    }

    @Test fun retryRepairsAnInterruptedSourceRecordAfterReverifyingContent() {
        val cloud = FakeCloud()
        val file = snapshot()
        try {
            val engine = ArchiveEngine(cloud)
            engine.archive(file, "backup.zip", "1", "backups", "device", "rule", false, { true }, { true })
            val path = recordKeys(cloud).single()
            cloud.objects[path] = "{incomplete".toByteArray()
            val result = engine.archive(file, "backup.zip", "1", "backups", "device", "rule", true, { true }, { true })
            assertTrue(result.deleted)
            assertEquals(1, cloud.contentUploads)
        } finally { file.delete() }
    }

    @Test fun deferredBatchIndexFlushWritesIndexOnceForMultipleArchivedFiles() {
        val cloud = FakeCloud()
        val file1 = Files.createTempFile("batch1", ".bin").toFile().apply { writeText("first payload") }
        val file2 = Files.createTempFile("batch2", ".bin").toFile().apply { writeText("second payload") }
        try {
            val engine = ArchiveEngine(cloud)
            val r1 = engine.archive(file1, "a.bin", "id-1", "backups", "dev-1", "rule-1", false, { true }, { true }, updateIndex = false)
            val r2 = engine.archive(file2, "b.bin", "id-2", "backups", "dev-1", "rule-1", false, { true }, { true }, updateIndex = false)
            assertFalse(cloud.exists("backups/records/dev-1/index.json"))
            cloud.flushDeviceArchiveIndex("backups", "dev-1", listOfNotNull(r1.record, r2.record))
            val indexed = cloud.readDeviceArchiveIndex("backups", "dev-1")
            assertEquals(setOf("a.bin", "b.bin"), indexed.map { it.originalName }.toSet())
        } finally {
            file1.delete()
            file2.delete()
        }
    }

    @Test fun fastVerifySkipsObjectReadbackWhenKeepingLocalFileButEnforcesStrictShaBeforeDeleting() {
        val cloud = FakeCloud()
        val file = snapshot()
        try {
            val engine = ArchiveEngine(cloud)
            val kept = engine.archive(file, "keep.bin", "k1", "backups", "dev-1", "rule-1", deleteAfterVerify = false,
                sourceStillMatches = { true }, deleteSource = { true }, fastVerify = true)
            assertTrue(kept.uploaded)
            assertFalse(kept.deleted)
            assertEquals(0, cloud.reads.count { it == kept.objectPath })

            val deleted = engine.archive(file, "del.bin", "d1", "backups", "dev-1", "rule-1", deleteAfterVerify = true,
                sourceStillMatches = { true }, deleteSource = { true }, fastVerify = true)
            assertTrue(deleted.deleted)
            assertTrue(cloud.reads.count { it == deleted.objectPath } >= 1)
        } finally {
            file.delete()
        }
    }
}
