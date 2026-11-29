package dev.multisync.app

import dev.multisync.app.sync.AppBackupMeta
import dev.multisync.app.sync.AppDataBackupManager
import dev.multisync.core.SyncJson
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.serialization.encodeToString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class AppDataBackupManagerTest {
    @Test fun zipSlipEntryIsRejectedWithoutWritingOutsideStage() {
        val dir = Files.createTempDirectory("backup-zipslip").toFile()
        val stage = File(dir, "stage").apply { mkdirs() }
        val escaped = File(dir, "pwned.txt")
        val zip = File(dir, "evil.zip")
        try {
            ZipOutputStream(zip.outputStream()).use { zos ->
                zos.putNextEntry(ZipEntry("../pwned.txt"))
                zos.write("malicious".toByteArray())
                zos.closeEntry()
            }
            assertThrows(IllegalStateException::class.java) {
                AppDataBackupManager.extractZipSafely(zip, stage)
            }
            assertTrue(!escaped.exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun validBackupZipExtractsMetadataAndDataInsideStage() {
        val dir = Files.createTempDirectory("backup-valid").toFile()
        val stage = File(dir, "stage").apply { mkdirs() }
        val zip = File(dir, "valid.zip")
        try {
            val meta = AppBackupMeta(packageName = "org.example.demo", label = "Demo", versionName = "1.0", versionCode = 1, uid = 10200)
            ZipOutputStream(zip.outputStream()).use { zos ->
                zos.putNextEntry(ZipEntry("meta.json"))
                zos.write(SyncJson.encodeToString(meta).toByteArray())
                zos.closeEntry()
                zos.putNextEntry(ZipEntry("data/shared_prefs/a.xml"))
                zos.write("<map/>".toByteArray())
                zos.closeEntry()
            }
            val parsed = AppDataBackupManager.extractZipSafely(zip, stage)
            assertEquals("org.example.demo", parsed?.packageName)
            assertTrue(File(stage, "data/shared_prefs/a.xml").isFile)
        } finally {
            dir.deleteRecursively()
        }
    }
}
