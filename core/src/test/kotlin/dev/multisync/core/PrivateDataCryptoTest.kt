package dev.multisync.core

import java.nio.file.Files
import java.util.Random
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class PrivateDataCryptoTest {
    @Test
    fun multiChunkEncryptDecryptRoundtripAndMagicDetection() {
        val plain = Files.createTempFile("ms-plain-", ".tar").toFile()
        val enc = Files.createTempFile("ms-enc-", ".tar.enc").toFile()
        val dec = Files.createTempFile("ms-dec-", ".tar").toFile()
        try {
            val payload = ByteArray(160 * 1024).also { Random(42).nextBytes(it) }
            plain.writeBytes(payload)

            assertFalse(PrivateDataCrypto.isEncryptedArchive(plain))
            PrivateDataCrypto.encryptFile(plain, enc, "s3cr3t-pass!".toCharArray())
            assertTrue(PrivateDataCrypto.isEncryptedArchive(enc))

            PrivateDataCrypto.decryptFile(enc, dec, "s3cr3t-pass!".toCharArray())
            assertArrayEquals(payload, dec.readBytes())
        } finally {
            plain.delete()
            enc.delete()
            dec.delete()
        }
    }

    @Test
    fun wrongPasswordAndTamperedCiphertextAreRejected() {
        val plain = Files.createTempFile("ms-plain2-", ".tar").toFile()
        val enc = Files.createTempFile("ms-enc2-", ".tar.enc").toFile()
        val dec = Files.createTempFile("ms-dec2-", ".tar").toFile()
        try {
            plain.writeText("sensitive app private data")
            PrivateDataCrypto.encryptFile(plain, enc, "correct-horse".toCharArray())

            try {
                PrivateDataCrypto.decryptFile(enc, dec, "wrong-password".toCharArray())
                fail("Expected decryption with wrong password to fail")
            } catch (e: IllegalStateException) {
                assertTrue(e.message!!.contains("密码错误"))
            }
            assertFalse(dec.exists())

            val bytes = enc.readBytes()
            bytes[bytes.lastIndex] = (bytes[bytes.lastIndex].toInt() xor 0xFF).toByte()
            enc.writeBytes(bytes)
            try {
                PrivateDataCrypto.decryptFile(enc, dec, "correct-horse".toCharArray())
                fail("Expected tampered ciphertext to fail")
            } catch (_: IllegalStateException) {
                // expected
            }
        } finally {
            plain.delete()
            enc.delete()
            dec.delete()
        }
    }

    @Test
    fun privateDataArchiveNamingSupportsUncompressedAndEncryptedVariants() {
        val ts = "2026-04-05 12-30-45"
        val variants = listOf(
            Triple(true, false, ".tar.gz"),
            Triple(false, false, ".tar"),
            Triple(true, true, ".tar.gz.enc"),
            Triple(false, true, ".tar.enc"),
        )
        for ((compressed, encrypted, ext) in variants) {
            val name = privateDataArchiveName("Demo", ts, compressed = compressed, encrypted = encrypted)
            assertTrue(name.endsWith(ext))
            assertTrue(isPrivateDataArchiveName(name))
            assertTrue(privateDataRecordPath("apps/Demo", name).endsWith(".json"))
            val record = PrivateDataRecord(
                packageName = "com.demo.app",
                label = "Demo",
                archiveName = name,
                archivePath = privateDataArchivePath("apps/Demo", name),
                sha256 = "a".repeat(64),
                size = 512,
                sections = listOf("user"),
                compressed = compressed,
                encrypted = encrypted,
                userId = 999,
            )
            assertNotNull(resolvePrivateDataArchivePath("apps/Demo", record))
        }
    }

    @Test
    fun sftpUrlNormalizationAndConfigurationBackupValidationWork() {
        assertTrue(isSftpUrl("sftp://192.168.1.10/sync"))
        assertEquals("sftp://192.168.1.10:2222/sync/data/", normalizeWebDavUrl("sftp://192.168.1.10:2222/sync/data"))
        assertEquals("sftp://nas.local/", normalizeWebDavUrl("sftp://nas.local"))
        assertTrue(isLoopbackUrl("sftp://127.0.0.1:2222/backup"))

        val backup = ConfigurationBackup(
            createdAt = 123456L,
            sourceDeviceId = "dev-1",
            settings = BackupSettings(
                baseUrl = "sftp://192.168.1.10:2222/sync/",
                username = "nasuser",
                deviceName = "Phone",
                verifyMode = "fast",
                maxRemoteApkVersions = 3,
                maxPrivateDataBackups = 5,
                privateDataCompression = "none",
                privateDataUserId = 999,
            ),
        )
        ConfigurationBackupCodec.validate(backup)
        val encoded = ConfigurationBackupCodec.encode(backup)
        val decoded = ConfigurationBackupCodec.decode(encoded)
        assertEquals("sftp://192.168.1.10:2222/sync/", decoded.settings.baseUrl)
        assertEquals("fast", decoded.settings.verifyMode)
        assertEquals(3, decoded.settings.maxRemoteApkVersions)
        assertEquals(5, decoded.settings.maxPrivateDataBackups)
        assertEquals("none", decoded.settings.privateDataCompression)
        assertEquals(999, decoded.settings.privateDataUserId)
    }
}
