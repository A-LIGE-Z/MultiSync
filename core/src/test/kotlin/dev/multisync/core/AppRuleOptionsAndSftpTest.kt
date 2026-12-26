package dev.multisync.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppRuleOptionsAndSftpTest {
    @Test
    fun appRuleOptionsInheritFromDefaultRuleAndAllowPerAppOverrides() {
        val defaultRule = AppRule(
            id = "default",
            name = "",
            packageName = "",
            remotePath = "",
            verifyMode = "fast",
            maxRemoteApkVersions = 3,
            maxPrivateDataBackups = 5,
            privateDataCompression = "none",
            privateDataUserId = 999,
        )
        val inheriting = AppRule(
            id = "r1",
            name = "Demo",
            packageName = "com.demo.app",
            remotePath = "apps/Demo",
        )
        assertEquals("fast", inheriting.effectiveVerifyMode(defaultRule))
        assertEquals(3, inheriting.effectiveMaxRemoteApkVersions(defaultRule))
        assertEquals(5, inheriting.effectiveMaxPrivateDataBackups(defaultRule))
        assertEquals("none", inheriting.effectivePrivateDataCompression(defaultRule))
        assertEquals(999, inheriting.effectivePrivateDataUserId(defaultRule))

        val overridden = inheriting.copy(
            verifyMode = "strict",
            maxRemoteApkVersions = 1,
            maxPrivateDataBackups = 2,
            privateDataCompression = "gzip",
            privateDataUserId = 0,
        )
        assertEquals("strict", overridden.effectiveVerifyMode(defaultRule))
        assertEquals(1, overridden.effectiveMaxRemoteApkVersions(defaultRule))
        assertEquals(2, overridden.effectiveMaxPrivateDataBackups(defaultRule))
        assertEquals("gzip", overridden.effectivePrivateDataCompression(defaultRule))
        assertEquals(0, overridden.effectivePrivateDataUserId(defaultRule))
    }

    @Test
    fun privateDataArchiveNamingSupportsGzipAndUncompressedTarOnly() {
        val ts = "2026-04-05 12-30-45"
        for ((compressed, ext) in listOf(true to ".tar.gz", false to ".tar")) {
            val name = privateDataArchiveName("Demo", ts, compressed = compressed)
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
                userId = 999,
            )
            assertNotNull(resolvePrivateDataArchivePath("apps/Demo", record))
        }
        assertFalse(isPrivateDataArchiveName("Demo私有目录文件2026-04-05 12-30-45.tar.gz.enc"))
    }

    @Test
    fun sftpUrlNormalizationAndConfigurationBackupPreserveAppRulePolicies() {
        assertTrue(isSftpUrl("sftp://192.168.1.10/sync"))
        assertEquals("sftp://192.168.1.10:2222/sync/data/", normalizeWebDavUrl("sftp://192.168.1.10:2222/sync/data"))
        assertEquals("sftp://nas.local/", normalizeWebDavUrl("sftp://nas.local"))
        assertTrue(isLoopbackUrl("sftp://127.0.0.1:2222/backup"))

        val rule = AppRule(
            id = "app-1",
            name = "Demo",
            packageName = "com.demo.app",
            remotePath = "apps/Demo",
            verifyMode = "fast",
            maxRemoteApkVersions = 3,
            maxPrivateDataBackups = 4,
            privateDataCompression = "none",
            privateDataUserId = 999,
        )
        val backup = ConfigurationBackup(
            createdAt = 123456L,
            sourceDeviceId = "dev-1",
            settings = BackupSettings(
                baseUrl = "sftp://192.168.1.10:2222/sync/",
                username = "nasuser",
                deviceName = "Phone",
            ),
            apps = listOf(rule),
            defaultAppRule = rule.copy(id = "default", name = "", packageName = "", remotePath = ""),
        )
        ConfigurationBackupCodec.validate(backup)
        val decoded = ConfigurationBackupCodec.decode(ConfigurationBackupCodec.encode(backup))
        assertEquals("sftp://192.168.1.10:2222/sync/", decoded.settings.baseUrl)
        assertEquals("fast", decoded.apps.single().verifyMode)
        assertEquals(3, decoded.apps.single().maxRemoteApkVersions)
        assertEquals(4, decoded.apps.single().maxPrivateDataBackups)
        assertEquals("none", decoded.apps.single().privateDataCompression)
        assertEquals(999, decoded.apps.single().privateDataUserId)
        assertEquals("fast", decoded.defaultAppRule?.verifyMode)
    }
}
