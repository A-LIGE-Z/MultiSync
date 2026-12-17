package dev.multisync.core

import java.io.File
import java.io.InputStream
import java.nio.file.Files
import kotlinx.serialization.encodeToString
import org.junit.Assert.*
import org.junit.Test

class PrivateDataBackupTest {
    private class FakeCloud : CloudGateway {
        val objects = mutableMapOf<String, ByteArray>()
        val etags = mutableMapOf<String, String>()
        val lists = java.util.Collections.synchronizedList(mutableListOf<String>())
        val opens = java.util.Collections.synchronizedList(mutableListOf<String>())
        var onOpen: (String) -> Unit = {}
        override fun exists(path: String) = objects.containsKey(path)
        override fun putFile(path: String, file: File) { objects[path] = file.readBytes() }
        override fun putBytes(path: String, bytes: ByteArray) { objects[path] = bytes }
        override fun open(path: String): InputStream {
            opens.add(path)
            onOpen(path)
            return checkNotNull(objects[path]).inputStream()
        }
        override fun list(path: String): List<RemoteEntry> {
            lists.add(path)
            val prefix = if (path == "/" || path.isEmpty()) "" else normalizeRemotePath(path) + "/"
            val names = linkedMapOf<String, RemoteEntry>()
            for ((key, value) in objects) {
                if (!key.startsWith(prefix)) continue
                val rest = key.removePrefix(prefix)
                val slash = rest.indexOf('/')
                if (slash < 0) {
                    names[rest] = RemoteEntry(rest, false, value.size.toLong(), etags[key])
                } else {
                    val dir = rest.substring(0, slash)
                    names.putIfAbsent(dir, RemoteEntry(dir, true, 0))
                }
            }
            return names.values.toList()
        }
    }

    @Test fun archiveNamingAndPathsMatchSpecificationAndKeepApkSeparate() {
        val name = privateDataArchiveName("一墨工具", "2026-11-29 14-58-25")
        assertEquals("一墨工具私有目录文件2026-11-29 14-58-25.tar.gz", name)
        assertEquals("多端同步/apps/一墨工具/private-data/一墨工具私有目录文件2026-11-29 14-58-25.tar.gz",
            privateDataArchivePath("多端同步/apps/一墨工具", name))
        assertEquals("多端同步/apps/一墨工具/private-data/records/一墨工具私有目录文件2026-11-29 14-58-25.json",
            privateDataRecordPath("多端同步/apps/一墨工具", name))
        assertThrows(IllegalArgumentException::class.java) { privateDataArchiveName("一墨工具", "2026-11-29 14:58:25") }
    }

    @Test fun effectiveBackupPrivateDataFollowsDefaultUnlessExplicitlyOverridden() {
        val rule = AppRule("1", "一墨工具", "com.example.yimo", "apps/一墨工具")
        val defaultOff = AppRule("default", "", "", "", backupPrivateData = false)
        val defaultOn = AppRule("default", "", "", "", backupPrivateData = true)
        assertFalse(rule.effectiveBackupPrivateData(null))
        assertFalse(rule.effectiveBackupPrivateData(defaultOff))
        assertTrue(rule.effectiveBackupPrivateData(defaultOn))
        assertTrue(rule.copy(backupPrivateData = true).effectiveBackupPrivateData(defaultOff))
        assertFalse(rule.copy(backupPrivateData = false).effectiveBackupPrivateData(defaultOn))
    }

    @Test fun tarEntryValidatorRejectsTraversalAbsoluteAndForeignRoots() {
        validateTarEntryPaths(listOf("manifest.json", "user.tar", "./data.tar"), setOf("manifest.json", "user.tar", "data.tar"))
        validateTarEntryPaths(listOf("com.example.app/", "com.example.app/shared_prefs/a.xml"), setOf("com.example.app"))
        assertThrows(IllegalArgumentException::class.java) { validateTarEntryPaths(listOf("../pwned"), setOf("com.example.app")) }
        assertThrows(IllegalArgumentException::class.java) { validateTarEntryPaths(listOf("/data/data/other/a"), setOf("com.example.app")) }
        assertThrows(IllegalArgumentException::class.java) { validateTarEntryPaths(listOf("com.example.app/../../etc/hosts"), setOf("com.example.app")) }
        assertThrows(IllegalArgumentException::class.java) { validateTarEntryPaths(listOf("com.other.app/files/a"), setOf("com.example.app")) }
    }

    @Test fun verboseTarValidatorAllowsSafeLinksAndRejectsEscapingSymlinksAndDevices() {
        validateTarVerboseEntries(
            listOf(
                "drwxr-x--- root/root 0 2026-11-29 12:00 com.example.app/",
                "-rw-r--r-- root/root 120 2026-11-29 12:00 com.example.app/shared_prefs/a.xml",
                "lrwxrwxrwx root/root 0 2026-11-29 12:00 com.example.app/files/cur -> ../shared_prefs/a.xml",
                "hrw-r--r-- root/root 0 2026-11-29 12:00 com.example.app/files/h link to com.example.app/shared_prefs/a.xml",
            ),
            setOf("com.example.app"),
        )
        assertThrows(IllegalArgumentException::class.java) {
            validateTarVerboseEntries(
                listOf("lrwxrwxrwx root/root 0 2026-11-29 12:00 com.example.app/files/evil -> /data/system/users"),
                setOf("com.example.app"),
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            validateTarVerboseEntries(
                listOf("lrwxrwxrwx root/root 0 2026-11-29 12:00 com.example.app/files/evil -> ../../com.other.app/a"),
                setOf("com.example.app"),
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            validateTarVerboseEntries(
                listOf("hrw-r--r-- root/root 0 2026-11-29 12:00 com.example.app/files/h link to com.other.app/secret"),
                setOf("com.example.app"),
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            validateTarVerboseEntries(
                listOf("crw-rw-rw- root/root 1,3 2026-11-29 12:00 com.example.app/files/null"),
                setOf("com.example.app"),
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            validateTarVerboseEntries(listOf("unexpected line"), setOf("com.example.app"))
        }
    }

    @Test fun uploadListAndVerifiedDownloadRoundTripAndSkipPrivateDataInVersionCatalog() {
        val cloud = FakeCloud()
        val archive = Files.createTempFile("private-data", ".tar.gz").toFile().apply { writeBytes("fake-tar-gz-bytes".toByteArray()) }
        val downloaded = Files.createTempFile("private-data-dl", ".tar.gz").toFile()
        try {
            val hash = digest(archive)
            val appDir = "多端同步/apps/一墨工具"
            val name = privateDataArchiveName("一墨工具", "2026-11-29 14-58-25")
            val record = PrivateDataRecord(
                packageName = "com.example.yimo",
                label = "一墨工具",
                versionName = "2.1.0",
                versionCode = 21,
                archiveName = name,
                archivePath = privateDataArchivePath(appDir, name),
                sha256 = hash.sha256,
                size = hash.size,
                sections = listOf("user", "user_de", "data"),
                deviceId = "phone-1",
                deviceName = "Pixel",
                createdAt = 1_700_000_000_000L,
            )
            cloud.uploadPrivateDataBackup(appDir, archive, record)

            val (backups, problems) = RemotePrivateDataCatalog(cloud).read(listOf(appDir), "com.example.yimo")
            assertTrue(problems.isEmpty())
            assertEquals(1, backups.size)
            assertEquals(record, backups.single().record)

            // Version catalog must ignore private-data/ completely.
            val catalog = RemoteVersionCatalog(cloud).read(appDir)
            assertTrue(catalog.versions.isEmpty())
            assertTrue(catalog.problems.isEmpty())

            // Verified download succeeds and matches bytes.
            cloud.downloadPrivateDataBackup(record, downloaded)
            assertArrayEquals(archive.readBytes(), downloaded.readBytes())

            // Tampered remote archive fails SHA verification and removes destination file.
            cloud.objects[record.archivePath] = "corrupted-content".toByteArray()
            assertThrows(IllegalStateException::class.java) { cloud.downloadPrivateDataBackup(record, downloaded) }
            assertFalse(downloaded.exists())
        } finally {
            archive.delete()
            downloaded.delete()
        }
    }

    @Test fun privateDataBackupsPublishedUnderAnotherOpenListMountPrefixAreReadableAndRemapped() {
        val cloud = FakeCloud()
        val serverDir = "移动云盘 136/备份/多端备份软件/一墨工具"
        val phoneDir = "移动云盘/备份/多端备份软件/一墨工具"
        val name = privateDataArchiveName("一墨工具", "2026-11-29 14-58-25")
        val payload = "cross-mount-tar-gz".toByteArray()
        val hash = digest(payload.inputStream())
        val serverRecord = PrivateDataRecord(
            packageName = "com.example.yimo",
            label = "一墨工具",
            versionName = "2.1.0",
            versionCode = 21,
            archiveName = name,
            archivePath = privateDataArchivePath(serverDir, name),
            sha256 = hash.sha256,
            size = hash.size,
            sections = listOf("user", "data"),
            deviceId = "server-1",
            deviceName = "Server",
            createdAt = 1_700_000_000_000L,
        )
        // Stored on the shared drive, accessed under the phone OpenList mount name.
        cloud.objects[privateDataArchivePath(phoneDir, name)] = payload
        cloud.objects[privateDataRecordPath(phoneDir, name)] = SyncJson.encodeToString(serverRecord).toByteArray()

        val (backups, problems) = RemotePrivateDataCatalog(cloud).read(listOf(phoneDir), "com.example.yimo")
        assertTrue(problems.isEmpty())
        assertEquals(1, backups.size)
        assertEquals(privateDataArchivePath(phoneDir, name), backups.single().record.archivePath)
    }

    @Test fun refreshReadsOnlyChangedRecordsAndDoesNotResurrectDeletedArchives() {
        val cloud = FakeCloud()
        val dir = "apps/demo"
        val first = addRemoteBackup(cloud, dir, 10)
        val second = addRemoteBackup(cloud, dir, 20)
        val firstPath = privateDataRecordPath(dir, first.archiveName)
        val secondPath = privateDataRecordPath(dir, second.archiveName)
        val catalog = RemotePrivateDataCatalog(cloud, parallelism = 4)
        val initial = catalog.readIncremental(listOf(dir, "old/demo"), "com.example.app")
        assertEquals(listOf(second, first), initial.backups.map { it.record })
        assertEquals(setOf(firstPath, secondPath), cloud.opens.toSet())
        assertFalse(cloud.lists.contains("old/demo/private-data/records"))
        cloud.opens.clear()

        val changed = first.copy(deviceName = "new device name")
        cloud.objects[firstPath] = SyncJson.encodeToString(changed).toByteArray()
        cloud.etags[firstPath] = "\"new\""
        cloud.objects.remove(second.archivePath)
        val refreshed = catalog.readIncremental(listOf(dir), "com.example.app", initial.recordCache)
        assertEquals(listOf(firstPath), cloud.opens)
        assertEquals(listOf(changed), refreshed.backups.map { it.record })
        assertEquals(setOf(firstPath), refreshed.recordCache.keys)

        cloud.opens.clear()
        cloud.etags[firstPath] = "W/\"new\""
        val weak = catalog.readIncremental(listOf(dir), "com.example.app", refreshed.recordCache)
        assertEquals(listOf(changed), weak.backups.map { it.record })
        assertEquals(setOf(firstPath, secondPath), cloud.opens.toSet())
        assertTrue(weak.recordCache.isEmpty())
    }

    @Test fun coldReadDownloadsMultipleRecordsConcurrently() {
        val cloud = FakeCloud()
        val dir = "apps/demo"
        addRemoteBackup(cloud, dir, 10)
        addRemoteBackup(cloud, dir, 20)
        val bothStarted = java.util.concurrent.CountDownLatch(2)
        cloud.onOpen = {
            bothStarted.countDown()
            check(bothStarted.await(3, java.util.concurrent.TimeUnit.SECONDS)) { "Reads did not overlap" }
        }
        val result = RemotePrivateDataCatalog(cloud, parallelism = 2).readIncremental(listOf(dir))
        assertTrue(result.problems.toString(), result.problems.isEmpty())
        assertEquals(2, result.backups.size)
    }

    private fun addRemoteBackup(cloud: FakeCloud, directory: String, time: Int): PrivateDataRecord {
        val name = privateDataArchiveName("Demo", "2026-11-29 14-58-$time")
        val archive = byteArrayOf(1)
        val record = PrivateDataRecord(packageName = "com.example.app", archiveName = name,
            archivePath = privateDataArchivePath(directory, name), sha256 = digest(archive.inputStream()).sha256,
            size = archive.size.toLong(), sections = listOf("user"), createdAt = time.toLong())
        val path = privateDataRecordPath(directory, name)
        cloud.objects[record.archivePath] = archive
        cloud.objects[path] = SyncJson.encodeToString(record).toByteArray()
        cloud.etags[path] = "\"v$time\""
        return record
    }

}
