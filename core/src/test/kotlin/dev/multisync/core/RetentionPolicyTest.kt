package dev.multisync.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RetentionPolicyTest {
    private fun catalogRelease(pkg: String, versionCode: Long, publishedAt: Long, suffix: String = "a") = CatalogRelease(
        directory = "apps/$pkg",
        release = Release(
            packageName = pkg,
            label = "Demo",
            versionCode = versionCode,
            versionName = "1.0.$versionCode",
            signerDigests = listOf("a".repeat(64)),
            apkPath = "apps/$pkg/Demo_1.0.$versionCode.apk",
            sha256 = suffix.repeat(64).take(64),
            size = 1024,
            minSdk = 24,
            publisherId = "dev-1",
            publishedAt = publishedAt,
        ),
    )

    private fun privateBackup(pkg: String, ts: String, createdAt: Long, encrypted: Boolean = false): RemotePrivateDataBackup {
        val name = privateDataArchiveName("Demo", ts, compressed = true, encrypted = encrypted)
        return RemotePrivateDataBackup(
            directory = "apps/Demo",
            record = PrivateDataRecord(
                packageName = pkg,
                label = "Demo",
                archiveName = name,
                archivePath = privateDataArchivePath("apps/Demo", name),
                sha256 = "b".repeat(64),
                size = 2048,
                sections = listOf("user"),
                createdAt = createdAt,
                encrypted = encrypted,
            ),
        )
    }

    @Test
    fun keepCountZeroNeverPrunesReleasesOrBackups() {
        val releases = listOf(
            catalogRelease("com.demo.app", 1, 100),
            catalogRelease("com.demo.app", 2, 200),
        )
        assertTrue(RetentionPolicy.selectExpiredReleases(releases, "com.demo.app", 0).isEmpty())

        val backups = listOf(
            privateBackup("com.demo.app", "2026-01-01 10-00-00", 100),
            privateBackup("com.demo.app", "2026-01-02 10-00-00", 200),
        )
        assertTrue(RetentionPolicy.selectExpiredPrivateDataBackups(backups, "com.demo.app", 0).isEmpty())
    }

    @Test
    fun selectExpiredReleasesGroupsByVersionCodeAndProtectsTargetVersion() {
        val releases = listOf(
            catalogRelease("com.demo.app", 1, 100, "1"),
            catalogRelease("com.demo.app", 2, 200, "2"),
            catalogRelease("com.demo.app", 3, 300, "3"),
            catalogRelease("com.demo.app", 3, 310, "4"),
            catalogRelease("com.demo.app", 4, 400, "5"),
            catalogRelease("com.other.app", 1, 100, "9"),
        )
        val expired = RetentionPolicy.selectExpiredReleases(
            releases = releases,
            packageName = "com.demo.app",
            keepCount = 2,
            protectedVersionCode = 1L,
        )
        // Keeps v4, v3 (both entries), and protected v1 -> only v2 expires; other package untouched
        assertEquals(listOf(2L), expired.map { it.release.versionCode })
    }

    @Test
    fun selectExpiredPrivateDataBackupsKeepsNewestAndProtectedArchive() {
        val b1 = privateBackup("com.demo.app", "2026-01-01 10-00-00", 100)
        val b2 = privateBackup("com.demo.app", "2026-01-02 10-00-00", 200)
        val b3 = privateBackup("com.demo.app", "2026-01-03 10-00-00", 300)
        val other = privateBackup("com.other.app", "2026-01-01 10-00-00", 50)

        val expired = RetentionPolicy.selectExpiredPrivateDataBackups(
            backups = listOf(b1, b2, b3, other),
            packageName = "com.demo.app",
            keepCount = 1,
            protectedArchivePath = b1.record.archivePath,
        )
        assertEquals(listOf(b2.record.archivePath), expired.map { it.record.archivePath })
    }
}
