package dev.multisync.app.sync

import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.StatFs
import androidx.core.content.FileProvider
import androidx.documentfile.provider.DocumentFile
import dev.multisync.app.SyncApplication
import dev.multisync.app.data.Observation
import dev.multisync.app.data.Settings
import dev.multisync.app.data.TaskLog
import dev.multisync.app.data.TransferRecord
import dev.multisync.app.data.BackupStorage
import dev.multisync.app.data.BackupNode
import dev.multisync.app.data.ManagedStorage
import dev.multisync.app.data.hasLocalNetworkAccess
import dev.multisync.app.data.needsLocalNetwork
import dev.multisync.core.*
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.ZipFile
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.OkHttpClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.encodeToString

data class SavedApk(val uri: String, val name: String)

private class RunStats {
    val softwareChecked = java.util.concurrent.atomic.AtomicInteger(0)
    val softwareUpdated = java.util.concurrent.atomic.AtomicInteger(0)
    val privateDataBackedUp = java.util.concurrent.atomic.AtomicInteger(0)
    val filesFound = java.util.concurrent.atomic.AtomicInteger(0)
    val filesUploaded = java.util.concurrent.atomic.AtomicInteger(0)
    val foldersFound = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    val foldersUploaded = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
}

class SyncCoordinator(private val application: SyncApplication) {
    private val dao get() = application.database.dao()
    private val appsMutex = Mutex()
    // Only used while appsMutex is held. Kept separate by connection and directory selection.
    private val syncVersionRecords = LinkedHashMap<List<String>, Map<String, CachedReleaseRecord>>(16, 0.75f, true)
    private val backupsMutex = Mutex()
    private val taskLock = Any()
    private val activeTasks = mutableMapOf<SyncScope, RunningSyncTask>()
    private val runIdGenerator = java.util.concurrent.atomic.AtomicLong(0L)
    private val mutableStatus = MutableStateFlow("就绪")
    val status = mutableStatus.asStateFlow()
    private val mutableAppsTransfer = MutableStateFlow(SyncTransferState(scope = SyncScope.APPS))
    val appsTransfer = mutableAppsTransfer.asStateFlow()
    private val mutableBackupsTransfer = MutableStateFlow(SyncTransferState(scope = SyncScope.BACKUPS))
    val backupsTransfer = mutableBackupsTransfer.asStateFlow()
    private val mutableTransfer = MutableStateFlow(SyncTransferState())
    val transfer = mutableTransfer.asStateFlow()
    private val storage = BackupStorage(application)

    private class UserStoppedSync : CancellationException("用户取消当前任务")

    private class RunningSyncTask(val job: Job) : EventListener() {
        private val calls = ConcurrentHashMap.newKeySet<Call>()
        private val stopped = AtomicBoolean(false)
        // Only read and changed under taskLock.
        var canCancel = true

        override fun callStart(call: Call) {
            calls.add(call)
            if (stopped.get() || !job.isActive) call.cancel()
        }
        override fun callEnd(call: Call) { calls.remove(call) }
        override fun callFailed(call: Call, ioe: java.io.IOException) { calls.remove(call) }
        fun stopNetwork() {
            stopped.set(true)
            calls.forEach { it.cancel() }
        }
    }

    /** Stops only the operation that owns this scope. Future scheduled checks are untouched. */
    fun cancelCurrent(scope: SyncScope): Boolean = synchronized(taskLock) {
        val task = activeTasks[scope] ?: return@synchronized false
        if (!task.canCancel || !task.job.isActive) return@synchronized false
        task.canCancel = false
        updateTransfer(scope) { it.copy(canCancel = false, cancelling = true) }
        task.job.cancel(UserStoppedSync())
        task.stopNetwork()
        true
    }

    private suspend fun <T> withCurrentTask(scope: SyncScope, title: String, detail: String = "",
        direction: TransferDirection = TransferDirection.UPLOAD, block: suspend (RunningSyncTask) -> T): T {
        val mutex = if (scope == SyncScope.BACKUPS) backupsMutex else appsMutex
        return mutex.withLock {
            val task = RunningSyncTask(currentCoroutineContext().job)
            synchronized(taskLock) {
                activeTasks[scope] = task
                updateTransfer(scope) { SyncTransferState(active = true, ruleName = detail, category = title,
                    direction = direction, stage = "正在准备", canCancel = true) }
            }
            try {
                coroutineScope {
                    val stopCalls = launch(start = CoroutineStart.UNDISPATCHED) {
                        try { awaitCancellation() } finally { task.stopNetwork() }
                    }
                    try { block(task) } finally { stopCalls.cancel() }
                }
            } finally {
                synchronized(taskLock) {
                    activeTasks.remove(scope)
                    // Preserve the cancellation outcome in the inactive state until the next task starts.
                    updateTransfer(scope) { it.copy(active = false, canCancel = false, finishingRestore = false) }
                }
            }
        }
    }

    // Treat stopping this run as handled, not a failure that WorkManager should retry.
    private suspend fun runUntilStopped(block: suspend () -> Boolean): Boolean = supervisorScope {
        val work = async { block() }
        try { work.await() } catch (stopped: UserStoppedSync) {
            currentCoroutineContext().ensureActive()
            true
        }
    }

    private fun nextRunId(): Long {
        while (true) {
            val prev = runIdGenerator.get()
            val next = maxOf(System.currentTimeMillis(), prev + 1)
            if (runIdGenerator.compareAndSet(prev, next)) return next
        }
    }

    internal suspend fun <T> withConfigurationLock(block: suspend () -> T): T {
        check(appsMutex.tryLock()) { "同步任务正在运行，请完成后再备份或导入配置" }
        if (!backupsMutex.tryLock()) {
            appsMutex.unlock()
            error("同步任务正在运行，请完成后再备份或导入配置")
        }
        return try { block() } finally {
            backupsMutex.unlock()
            appsMutex.unlock()
        }
    }

    private fun flowFor(scope: SyncScope): MutableStateFlow<SyncTransferState> =
        if (scope == SyncScope.BACKUPS) mutableBackupsTransfer else mutableAppsTransfer

    private fun syncCombinedTransfer(preferred: SyncScope) {
        val primary = flowFor(preferred).value
        val other = if (preferred == SyncScope.BACKUPS) mutableAppsTransfer.value else mutableBackupsTransfer.value
        mutableTransfer.value = when {
            primary.active -> primary
            other.active -> other
            else -> primary
        }
    }

    private fun updateTransfer(scope: SyncScope, transform: (SyncTransferState) -> SyncTransferState) {
        flowFor(scope).update { transform(it).copy(scope = scope) }
        syncCombinedTransfer(scope)
    }

    private fun currentFile(
        scope: SyncScope,
        rule: String,
        file: String,
        index: Int = 1,
        count: Int = 1,
        manualDownload: Boolean = false,
        direction: TransferDirection = if (manualDownload) TransferDirection.DOWNLOAD else TransferDirection.UPLOAD,
        category: String = "",
        stage: String = "准备文件",
    ) {
        val resolvedCategory = category.ifBlank {
            when {
                manualDownload -> "软件安装包"
                scope == SyncScope.BACKUPS -> "文件备份"
                else -> "软件检查"
            }
        }
        updateTransfer(scope) { previous -> SyncTransferState(
            active = true,
            ruleName = rule,
            fileName = file,
            fileIndex = index,
            fileCount = count,
            stage = stage,
            manualDownload = manualDownload,
            scope = scope,
            direction = direction,
            category = previous.category.takeIf { previous.active && it != "软件安装包" } ?: resolvedCategory,
            canCancel = previous.active && previous.canCancel,
            cancelling = previous.active && previous.cancelling,
            round = previous.round.takeIf { previous.active && !manualDownload },
        ) }
    }

    private fun updateRound(scope: SyncScope, total: Int, handled: Int, issues: Int) {
        updateTransfer(scope) { if (it.cancelling) it else it.copy(round = SyncRoundProgress(total, handled, issues)) }
    }

    private fun setStage(scope: SyncScope, stage: String) {
        updateTransfer(scope) { if (it.active) it.copy(stage = stage, network = null) else it }
    }


    suspend fun downloadApk(record: CatalogRelease, destination: Uri, connection: String): SavedApk = appsMutex.withLock {
        val release = record.release
        val name = releaseArtifactName(release)
        currentFile(SyncScope.APPS, release.label, name, manualDownload = true)
        val saved = AtomicBoolean(false)
        val downloadJob = currentCoroutineContext().job
        val calls = ConcurrentHashMap.newKeySet<Call>()
        var tunnel: SshOpenListTunnel? = null
        val temporary = File.createTempFile("download-", if (isApkBundlePath(release.apkPath)) ".apks" else ".apk", application.cacheDir)
        try {
            coroutineScope {
                val cancellation = launch {
                    try { awaitCancellation() } finally { calls.forEach { it.cancel() } }
                }
                try {
                    runInterruptible(Dispatchers.IO) {
                        val credentials = application.settings.connectionSnapshot()
                        val settings = credentials.settings
                        check(apkConnectionKey(settings) == connection) { "连接或来源目录已变化，请刷新版本后重新下载" }
                        check(!needsLocalNetwork(settings) || hasLocalNetworkAccess(application)) { "请在设置中允许局域网访问，再下载" }
                        check(release.size > 0 && StatFs(application.cacheDir.path).availableBytes - 32L * 1024 * 1024 >= release.size) { "APK 暂存空间不足" }
                        if (settings.sshEnabled) {
                            runBlocking { log(release.label, "连接下载通道", scope = SyncScope.APPS) }
                            tunnel = SshOpenListTunnel.open(checkNotNull(credentials.tunnel), settings.baseUrl)
                        }
                        val client = OkHttpClient.Builder().connectTimeout(30, TimeUnit.SECONDS).readTimeout(120, TimeUnit.SECONDS)
                            .callTimeout(30, TimeUnit.MINUTES).eventListener(object : EventListener() {
                                override fun callStart(call: Call) { calls.add(call); if (Thread.currentThread().isInterrupted) call.cancel() }
                                override fun callEnd(call: Call) { calls.remove(call) }
                                override fun callFailed(call: Call, ioe: java.io.IOException) { calls.remove(call) }
                            }).build()
                        val cloud = if (isSftpUrl(settings.baseUrl)) {
                            SftpCloudGateway(settings.baseUrl, settings.username, credentials.password) { networkProgress(SyncScope.APPS, it) }
                        } else {
                            WebDavClient(tunnel?.davUrl ?: settings.baseUrl, settings.username, credentials.password,
                                tunnel != null || settings.allowHttp, client = client, secureTunnel = tunnel != null)
                        }
                        try {
                        val validate: (File, Release) -> Unit = { apk, expected ->
                            if (isApkBundlePath(expected.apkPath)) {
                                val hasBase = java.util.zip.ZipFile(apk).use { zip -> zip.getEntry("base.apk") != null }
                                check(hasBase) { ".apks 包中缺少 base.apk" }
                            } else {
                                val info = archiveInfo(apk) ?: error("下载文件不是有效的 APK")
                                val abis = ZipFile(apk).use { zip -> zip.entries().asSequence().map { it.name }
                                    .filter { it.startsWith("lib/") && it.endsWith(".so") }.map { it.split('/')[1] }.toSet() }
                                validateDownloadedApk(ApkIdentity(info.packageName, version(info), info.versionName.orEmpty(),
                                    signers(info).toSet(), info.applicationInfo?.minSdkVersion ?: 24, abis), expected)
                            }
                        }
                        var attempts = 0
                        while (true) try {
                            cloud.downloadVerifiedApk(record, temporary, progress = { networkProgress(SyncScope.APPS, it) },
                            stage = { stage -> runBlocking { log(release.label, stage, scope = SyncScope.APPS) } }, validateApk = { apk, expected ->
                                validate(apk, expected)
                            })
                            break
                        } catch (network: java.io.IOException) {
                            downloadJob.ensureActive()
                            checkCancellation()
                            if (++attempts >= 3) throw network
                            runBlocking { log(release.label, "连接中断，重试下载", "第 ${attempts + 1} 次尝试", scope = SyncScope.APPS) }
                            Thread.sleep(attempts * 1000L)
                        }
                        checkCancellation()
                        runBlocking { log(release.label, "保存安装包", scope = SyncScope.APPS) }
                        openDestinationOutput(destination).use { output ->
                            temporary.inputStream().use { input -> copyStream(input, output, release.size) }
                        }
                        runBlocking { log(release.label, "校验保存文件", scope = SyncScope.APPS) }
                        openDestinationInput(destination).use { input ->
                            check(digest(input) == FileDigest(release.sha256, release.size)) { "保存文件校验失败，请重新下载" }
                        }
                        saved.set(true)
                        val displayName = destinationDisplayName(destination, name)
                        runBlocking { log(release.label, "下载已完成", "$displayName · 安装包与保存文件均已校验", "success", scope = SyncScope.APPS) }
                        SavedApk(destination.toString(), displayName)
                        } finally { cloud.close() }
                    }
                } finally { cancellation.cancel() }
            }
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) { log(release.label, "下载已取消", "已停止手动下载", scope = SyncScope.APPS) }
            throw cancelled
        } catch (exception: Exception) {
            log(release.label, "下载失败", friendlyError(exception), "error", scope = SyncScope.APPS)
            throw exception
        } finally {
            withContext(NonCancellable) {
                calls.forEach { it.cancel() }
                tunnel?.close()
                temporary.delete()
                if (!saved.get()) withContext(Dispatchers.IO) { discardIncompleteApk(destination) }
                updateTransfer(SyncScope.APPS) { it.copy(active = false) }
            }
        }
    }

    internal fun discardIncompleteApk(uri: Uri) {
        runCatching {
            if (uri.scheme == "file") uri.path?.let { File(it).delete() }
            else if (DocumentsContract.isDocumentUri(application, uri)) DocumentsContract.deleteDocument(application.contentResolver, uri)
            else application.contentResolver.delete(uri, null, null)
        }
    }

    suspend fun deleteRemoteFiles(paths: List<String>, onProgress: (String) -> Unit = {}): Int = runInterruptible(Dispatchers.IO) {
        if (paths.isEmpty()) return@runInterruptible 0
        val credentials = application.settings.connectionSnapshot()
        val settings = credentials.settings
        check(!needsLocalNetwork(settings) || hasLocalNetworkAccess(application)) { "请在设置中允许局域网访问，再操作远端文件" }
        val tunnel = if (settings.sshEnabled) SshOpenListTunnel.open(checkNotNull(credentials.tunnel), settings.baseUrl) else null
        try {
            openCloudGateway(tunnel?.davUrl ?: settings.baseUrl, settings.username, credentials.password,
                tunnel != null || settings.allowHttp, secureTunnel = tunnel != null).use { cloud ->
                var removed = 0
                paths.distinct().forEach { path ->
                    onProgress("正在删除 ${path.substringAfterLast('/')}")
                    if (runCatching { cloud.delete(path) }.getOrDefault(false)) removed++
                }
                removed
            }
        } finally { tunnel?.close() }
    }

    suspend fun deleteArchivedFiles(files: List<ArchivedFile>, onProgress: (String) -> Unit = {}): Int = runInterruptible(Dispatchers.IO) {
        if (files.isEmpty()) return@runInterruptible 0
        val credentials = application.settings.connectionSnapshot()
        val settings = credentials.settings
        check(!needsLocalNetwork(settings) || hasLocalNetworkAccess(application)) { "请在设置中允许局域网访问，再操作远端文件" }
        val tunnel = if (settings.sshEnabled) SshOpenListTunnel.open(checkNotNull(credentials.tunnel), settings.baseUrl) else null
        try {
            openCloudGateway(tunnel?.davUrl ?: settings.baseUrl, settings.username, credentials.password,
                tunnel != null || settings.allowHttp, secureTunnel = tunnel != null).use { cloud ->
                cloud.deleteArchivedFiles(files, onProgress)
            }
        } finally { tunnel?.close() }
    }

    suspend fun deleteRemoteReleases(records: List<CatalogRelease>, onProgress: (String) -> Unit = {}): Int = runInterruptible(Dispatchers.IO) {
        if (records.isEmpty()) return@runInterruptible 0
        val paths = mutableListOf<String>()
        // Resolve matching record files first, then remove artifacts through the normal connection.
        val credentials = application.settings.connectionSnapshot()
        val settings = credentials.settings
        check(!needsLocalNetwork(settings) || hasLocalNetworkAccess(application)) { "请在设置中允许局域网访问，再操作远端文件" }
        val tunnel = if (settings.sshEnabled) SshOpenListTunnel.open(checkNotNull(credentials.tunnel), settings.baseUrl) else null
        try {
            openCloudGateway(tunnel?.davUrl ?: settings.baseUrl, settings.username, credentials.password,
                tunnel != null || settings.allowHttp, secureTunnel = tunnel != null).use { cloud ->
                records.forEach { record ->
                    val dir = normalizeRemoteDirectory(record.directory)
                    val releasesDir = "$dir/releases"
                    runCatching { cloud.list(releasesDir) }.getOrDefault(emptyList()).forEach { entry ->
                        if (!entry.isDirectory && entry.name.endsWith(".json", true)) {
                            val candidate = remoteChildPath(releasesDir, entry.name)
                            val decoded = runCatching {
                                SyncJson.decodeFromString<Release>(cloud.readBytes(candidate, 256 * 1024).toString(Charsets.UTF_8))
                            }.getOrNull()
                            if (decoded?.packageName == record.release.packageName && decoded.versionCode == record.release.versionCode &&
                                decoded.sha256 == record.release.sha256) paths.add(candidate)
                        }
                    }
                    paths.add(resolveReleaseApkPath(dir, record.release) ?: record.release.apkPath)
                }
                var removed = 0
                paths.distinct().forEach { path ->
                    onProgress("正在删除 ${path.substringAfterLast('/')}")
                    if (runCatching { cloud.delete(path) }.getOrDefault(false)) removed++
                }
                removed
            }
        } finally { tunnel?.close() }
    }

    private fun openDestinationOutput(uri: Uri): java.io.OutputStream =
        if (uri.scheme == "file") {
            val file = File(requireNotNull(uri.path) { "保存路径无效" })
            file.parentFile?.mkdirs()
            file.outputStream()
        } else checkNotNull(application.contentResolver.openOutputStream(uri, "wt")) { "保存位置无法写入，请重新选择" }

    private fun openDestinationInput(uri: Uri): java.io.InputStream =
        if (uri.scheme == "file") File(requireNotNull(uri.path) { "保存路径无效" }).inputStream()
        else checkNotNull(application.contentResolver.openInputStream(uri)) { "保存文件无法回读校验" }

    private fun destinationDisplayName(uri: Uri, fallback: String): String =
        if (uri.scheme == "file") File(requireNotNull(uri.path)).name
        else runCatching {
            application.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                if (it.moveToFirst()) it.getString(0) else null
            }
        }.getOrNull().orEmpty().ifBlank { fallback }

    private fun networkProgress(scope: SyncScope, progress: TransferProgress) = updateTransfer(scope) { current ->
        if (!current.active || current.cancelling) return@updateTransfer current
        val checking = progress.direction == TransferDirection.DOWNLOAD &&
            (current.direction == TransferDirection.UPLOAD || current.stage.contains("校验"))
        val action = if (checking) "校验" else if (progress.direction == TransferDirection.UPLOAD) "上传" else "下载"
        val stage = when (progress.phase) {
            TransferPhase.WAITING -> if (progress.storagePercent != null) "等待网盘写入完成" else "等待服务器确认"
            TransferPhase.COMPLETE -> "${action}完成"
            TransferPhase.FAILED -> "${action}失败"
            TransferPhase.CANCELLED -> "传输已停止"
            else -> action
        }
        current.copy(active = true, network = progress, stage = stage)
    }

    suspend fun log(name: String, stage: String, message: String = "", level: String = "info", runId: Long = 0L, scope: SyncScope? = null) {
        mutableStatus.value = if (name.isBlank()) stage else "$name · $stage"
        if (scope != null) {
            updateTransfer(scope) {
                val noLongerTransferring = stage.contains("提交") || stage == "检查本地文件" || stage == "清理本地文件"
                it.copy(stage = stage, network = if (noLongerTransferring) null else it.network,
                    error = if (level == "error") message.ifBlank { stage } else it.error)
            }
        }
        dao.addLog(TaskLog(ruleName = name, stage = stage, message = message, level = level, runId = runId))
        dao.trimLogs()
    }

    suspend fun run(scope: SyncScope = SyncScope.ALL): Boolean = when (scope) {
        SyncScope.APPS -> runApps()
        SyncScope.BACKUPS -> runBackups()
        SyncScope.ALL -> {
            val appsOk = runApps()
            val backupsOk = runBackups()
            appsOk && backupsOk
        }
    }

    suspend fun runApps(): Boolean = runUntilStopped {
        withCurrentTask(SyncScope.APPS, "软件检查") { task ->
            val runId = nextRunId()
            val stats = RunStats()
            val currentSettings = application.settings.state.value
            if (currentSettings.baseUrl.isBlank()) { log("软件检查", "等待配置", "请先保存 OpenList 连接", runId = runId, scope = SyncScope.APPS); return@withCurrentTask true }
            var tunnel: SshOpenListTunnel? = null
            var cloudRef: CloudGateway? = null
            try {
                val credentials = application.settings.connectionSnapshot()
                val settings = credentials.settings
                check(!needsLocalNetwork(settings) || hasLocalNetworkAccess(application)) { "请在设置中允许局域网访问，再使用 SSH 或局域网同步" }
                if (settings.sshEnabled && !isSftpUrl(settings.baseUrl)) {
                    log("连接", "连接加密上传通道", runId = runId, scope = SyncScope.APPS)
                    tunnel = runInterruptible(Dispatchers.IO) { SshOpenListTunnel.open(checkNotNull(credentials.tunnel), settings.baseUrl) }
                    log("连接", "上传通道已连接", "服务器主机密钥已核验", runId = runId, scope = SyncScope.APPS)
                }
                val cloud = openCloudGateway(tunnel?.davUrl ?: settings.baseUrl, settings.username, credentials.password, tunnel != null || settings.allowHttp,
                    onTransfer = { networkProgress(SyncScope.APPS, it) }, preferOpenListUpload = true,
                    onUploadEvent = { stage, message -> runBlocking { log(mutableAppsTransfer.value.ruleName, stage, message, runId = runId, scope = SyncScope.APPS) } },
                    secureTunnel = tunnel != null, callListener = task).also { cloudRef = it }
                var issues = 0
                val defaultRule = application.settings.defaultAppRule()
                val appRules = dao.rules().filter { it.kind == "app" }.mapNotNull { entity ->
                    try { SyncJson.decodeFromString<AppRule>(entity.payload).takeIf { it.enabled } }
                    catch (exception: Exception) {
                        issues++
                        log("软件规则", "需处理", friendlyError(exception), "error", runId = runId, scope = SyncScope.APPS)
                        null
                    }
                }
                updateRound(SyncScope.APPS, appRules.size, 0, issues)
                val resolvedRules = appRules.map { rule ->
                    val label = runCatching {
                        packageInfo(rule.packageName).applicationInfo?.loadLabel(application.packageManager)?.toString()
                    }.getOrNull().orEmpty().ifBlank { rule.applicationName.ifBlank { rule.name } }
                    val named = rule.copy(applicationName = label)
                    val path = appUploadPath(named, settings.softwareUploadPath)
                    Triple(rule, named.copy(remotePath = path), path)
                }
                val activeCatalogRules = resolvedRules.filter { (_, resolved, _) -> resolved.publish || resolved.subscribe }
                val batchCatalog: RemoteCatalog? = if (activeCatalogRules.isNotEmpty()) {
                    val allSources = activeCatalogRules.map { (_, _, path) -> path }.filter(String::isNotBlank).distinct()
                    val allLegacy = activeCatalogRules.flatMap { (orig, _, path) ->
                        (listOf(orig.remotePath, path) + orig.legacyRemotePaths).filter(String::isNotBlank)
                    }.distinct()
                    val batchKey = listOf(apkConnectionKey(settings), "batch", allSources.sorted().joinToString("\u0000"), allLegacy.sorted().joinToString("\u0000"))
                    val cached = syncVersionRecords[batchKey].orEmpty()
                    currentFile(SyncScope.APPS, "远端版本", "", stage = "批量读取远端版本")
                    val scanned = runInterruptible(Dispatchers.IO) {
                        RemoteVersionCatalog(cloud, parallelism = 6, verifyApkExists = true, previousRecords = cached)
                            .readSources(allSources, allLegacy) { done, total ->
                                if (total > 0) updateTransfer(SyncScope.APPS) { cur ->
                                    if (cur.active && !cur.cancelling) cur.copy(stage = "读取远端版本 $done/$total") else cur
                                }
                            }
                    }
                    if (scanned.recordCache.size in 1..1024) {
                        syncVersionRecords[batchKey] = scanned.recordCache
                        if (syncVersionRecords.size > 16) syncVersionRecords.remove(syncVersionRecords.keys.first())
                    } else syncVersionRecords.remove(batchKey)
                    scanned
                } else null
                for ((index, triple) in resolvedRules.withIndex()) {
                    val (rule, resolvedRule, path) = triple
                    currentCoroutineContext().ensureActive()
                    currentFile(SyncScope.APPS, rule.name, "", stage = "检查软件版本")
                    try {
                        if (rule.enabled) {
                            stats.softwareChecked.incrementAndGet()
                            if (resolvedRule.publish || resolvedRule.subscribe) {
                                syncApp(resolvedRule, cloud, settings,
                                    listOf(path),
                                    (listOf(rule.remotePath, path) + rule.legacyRemotePaths).filter(String::isNotBlank),
                                    stats, runId, preloadedCatalog = batchCatalog)
                            } else if (!resolvedRule.effectiveBackupPrivateData(defaultRule) || resolvedRule.packageName == application.packageName) {
                                log(rule.name, "跳过检查", "未开启「发布本机版本」或「订阅远端更新」", runId = runId, scope = SyncScope.APPS)
                            }
                            if (resolvedRule.packageName != application.packageName && resolvedRule.effectiveBackupPrivateData(defaultRule)) {
                                syncPrivateData(resolvedRule, cloud, settings.deviceId, settings.deviceName, stats, runId)
                            }
                        }
                    } catch (cancelled: CancellationException) { throw cancelled }
                    catch (exception: Exception) { issues++; log(rule.name, "需处理", friendlyError(exception), "error", runId = runId, scope = SyncScope.APPS) }
                    updateRound(SyncScope.APPS, appRules.size, index + 1, issues)
                }
                val failures = issues > 0
                val privateSuffix = if (stats.privateDataBackedUp.get() > 0) " · 私有目录备份 ${stats.privateDataBackedUp.get()} 个" else ""
                log("软件检查", "本轮汇总",
                    "检查软件 ${stats.softwareChecked.get()} 个 · 更新软件 ${stats.softwareUpdated.get()} 个$privateSuffix", "info", runId = runId, scope = SyncScope.APPS)
                log("软件检查", if (failures) "软件检查完成，部分任务待重试" else "软件检查完成", level = if (failures) "error" else "success", runId = runId, scope = SyncScope.APPS)
                !failures
            } catch (cancelled: CancellationException) {
                withContext(NonCancellable) { log("软件检查", "任务已取消", runId = runId, scope = SyncScope.APPS) }
                throw cancelled
            }
            catch (exception: Exception) { log("软件检查", "需处理", friendlyError(exception), "error", runId = runId, scope = SyncScope.APPS); false }
            finally { cloudRef?.close(); tunnel?.close() }
        }
    }

    suspend fun runBackups(): Boolean = runUntilStopped {
        withCurrentTask(SyncScope.BACKUPS, "文件备份") { task ->
            val runId = nextRunId()
            val stats = RunStats()
            val currentSettings = application.settings.state.value
            if (currentSettings.baseUrl.isBlank()) { log("文件备份", "等待配置", "请先保存连接配置", runId = runId, scope = SyncScope.BACKUPS); return@withCurrentTask true }
            var tunnel: SshOpenListTunnel? = null
            var cloudRef: CloudGateway? = null
            try {
                val credentials = application.settings.connectionSnapshot()
                val settings = credentials.settings
                check(!needsLocalNetwork(settings) || hasLocalNetworkAccess(application)) { "请在设置中允许局域网访问，再使用 SSH 或局域网同步" }
                if (settings.sshEnabled && !isSftpUrl(settings.baseUrl)) {
                    log("连接", "连接加密上传通道", runId = runId, scope = SyncScope.BACKUPS)
                    tunnel = runInterruptible(Dispatchers.IO) { SshOpenListTunnel.open(checkNotNull(credentials.tunnel), settings.baseUrl) }
                    log("连接", "上传通道已连接", "服务器主机密钥已核验", runId = runId, scope = SyncScope.BACKUPS)
                }
                val cloud = openCloudGateway(tunnel?.davUrl ?: settings.baseUrl, settings.username, credentials.password, tunnel != null || settings.allowHttp,
                    onTransfer = { networkProgress(SyncScope.BACKUPS, it) }, preferOpenListUpload = true,
                    onUploadEvent = { stage, message -> runBlocking { log(mutableBackupsTransfer.value.ruleName, stage, message, runId = runId, scope = SyncScope.BACKUPS) } },
                    secureTunnel = tunnel != null, callListener = task).also { cloudRef = it }
                var issues = 0
                val backupRules = dao.rules().filter { it.kind == "backup" }.mapNotNull { entity ->
                    try { SyncJson.decodeFromString<BackupRule>(entity.payload).takeIf { it.enabled } }
                    catch (exception: Exception) {
                        issues++
                        log("备份规则", "需处理", friendlyError(exception), "error", runId = runId, scope = SyncScope.BACKUPS)
                        null
                    }
                }
                updateRound(SyncScope.BACKUPS, backupRules.size, 0, issues)
                for ((index, rule) in backupRules.withIndex()) {
                    currentCoroutineContext().ensureActive()
                    currentFile(SyncScope.BACKUPS, rule.name, "", 0, 0, stage = "扫描备份目录")
                    try {
                        syncBackup(rule.copy(remotePath = backupUploadPath(rule, settings.fileUploadPath)), cloud, settings.deviceId, false, stats, runId)
                    } catch (cancelled: CancellationException) { throw cancelled }
                    catch (exception: Exception) { issues++; log(rule.name, "需处理", friendlyError(exception), "error", runId = runId, scope = SyncScope.BACKUPS) }
                    updateRound(SyncScope.BACKUPS, backupRules.size, index + 1, issues)
                }
                val failures = issues > 0
                log("文件备份", "本轮汇总",
                    "发现文件夹 ${stats.foldersFound.size} 个、文件 ${stats.filesFound.get()} 个 · 上传文件夹 ${stats.foldersUploaded.size} 个、文件 ${stats.filesUploaded.get()} 个", "info", runId = runId, scope = SyncScope.BACKUPS)
                log("文件备份", if (failures) "文件备份完成，部分任务待重试" else "文件备份检查完成", level = if (failures) "error" else "success", runId = runId, scope = SyncScope.BACKUPS)
                !failures
            } catch (cancelled: CancellationException) {
                withContext(NonCancellable) { log("文件备份", "任务已取消", runId = runId, scope = SyncScope.BACKUPS) }
                throw cancelled
            }
            catch (exception: Exception) { log("文件备份", "需处理", friendlyError(exception), "error", runId = runId, scope = SyncScope.BACKUPS); false }
            finally { cloudRef?.close(); tunnel?.close() }
        }
    }

    private suspend fun syncBackup(rule: BackupRule, cloud: CloudGateway, deviceId: String, fastVerify: Boolean, stats: RunStats, runId: Long) {
        val tree = storage.source(rule.sourceTreeUri, rule.deleteAfterVerify)
        val files = runInterruptible(Dispatchers.IO) { collectFiles(tree, rule.recursive) }
        val remoteIndex = runInterruptible(Dispatchers.IO) {
            runCatching { cloud.readDeviceArchiveIndex(rule.remotePath, deviceId) }.getOrDefault(emptyList())
        }
        val archivedKeys = remoteIndex.filter { it.ruleId == rule.id }
            .mapTo(HashSet()) { listOf(it.sourceIdentity, it.originalName, it.size, it.sha256) }
        val newlyArchived = mutableListOf<ArchiveRecord>()
        val waiting = java.util.concurrent.atomic.AtomicInteger(0)
        val completed = java.util.concurrent.atomic.AtomicInteger(0)
        val skippedUnchanged = java.util.concurrent.atomic.AtomicInteger(0)
        val failures = java.util.concurrent.atomic.AtomicInteger(0)
        files.forEachIndexed { index, pair ->
            try {
                when (processBackupFile(rule, cloud, deviceId, fastVerify, pair.first, pair.second, index, files.size,
                    waiting, stats, runId, archivedKeys, newlyArchived)) {
                    BackupFileOutcome.ARCHIVED -> completed.incrementAndGet()
                    BackupFileOutcome.SKIPPED_UNCHANGED -> {
                        completed.incrementAndGet()
                        skippedUnchanged.incrementAndGet()
                    }
                    BackupFileOutcome.WAITING -> Unit
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (exception: Exception) {
                val st = runCatching { pair.first.stat() }.getOrNull()
                val name = st?.name ?: "文件"
                failures.incrementAndGet(); log(rule.name, "文件需重试", "$name · ${friendlyError(exception)}", "error", runId = runId, scope = SyncScope.BACKUPS)
                runCatching { dao.addTransfer(TransferRecord(direction = "upload", name = name, size = st?.size ?: 0, status = "failed", detail = rule.remotePath)) }
            }
        }
        if (newlyArchived.isNotEmpty()) {
            setStage(SyncScope.BACKUPS, "更新远端索引")
            runInterruptible(Dispatchers.IO) {
                runCatching { cloud.flushDeviceArchiveIndex(rule.remotePath, deviceId, newlyArchived, preloadedExisting = remoteIndex) }
            }
        }
        val skippedDetail = if (skippedUnchanged.get() > 0) "（其中 ${skippedUnchanged.get()} 个无变化跳过）" else ""
        log(rule.name, "扫描完成", "${completed.get()} 个已归档$skippedDetail，${waiting.get()} 个等待稳定", runId = runId, scope = SyncScope.BACKUPS)
        check(failures.get() == 0) { "${failures.get()} 个文件未完成，本地已保留，稍后重试" }
    }

    private enum class BackupFileOutcome { ARCHIVED, SKIPPED_UNCHANGED, WAITING }

    private suspend fun processBackupFile(
        rule: BackupRule, cloud: CloudGateway, deviceId: String, fastVerify: Boolean, source: BackupNode, relativeDir: String,
        index: Int, total: Int, waiting: java.util.concurrent.atomic.AtomicInteger, stats: RunStats, runId: Long,
        archivedKeys: Set<List<Any>>, newlyArchived: MutableList<ArchiveRecord>,
    ): BackupFileOutcome {
        val initial = source.stat()
        val name = initial.name
        val key = "${rule.id}|${source.identity}"
        val now = System.currentTimeMillis()
        val observed = dao.observation(key)
        val size = initial.size
        val modified = initial.modified
        currentFile(SyncScope.BACKUPS, rule.name, name, index + 1, total, stage = "检查文件是否写完")
        if (size <= 0) return BackupFileOutcome.WAITING
        stats.filesFound.incrementAndGet()
        if (relativeDir.isNotBlank()) stats.foldersFound.add(rule.id + ":" + relativeDir)
        if (!rule.deleteAfterVerify) {
            val savedStamp = application.settings.backupFileStamp(key)
            val prefix = "$size|$modified|"
            if (savedStamp != null && savedStamp.startsWith(prefix)) {
                val savedSha = savedStamp.removePrefix(prefix)
                if (listOf(source.identity, name, size, savedSha) in archivedKeys) {
                    return BackupFileOutcome.SKIPPED_UNCHANGED
                }
            }
        }
        if (observed == null || observed.size != size || observed.modified != modified) {
            // A file whose own mtime is already older than the stability window is stable on first sight.
            val stableSince = if (modified > 0 && now - modified >= rule.stableSeconds * 1000L) {
                now - rule.stableSeconds * 1000L
            } else now
            dao.putObservation(Observation(key, size, modified, stableSince))
            if (now - stableSince < rule.stableSeconds * 1000L) {
                waiting.incrementAndGet()
                return BackupFileOutcome.WAITING
            }
        } else if (now - observed.stableSince < rule.stableSeconds * 1000) {
            waiting.incrementAndGet()
            return BackupFileOutcome.WAITING
        }
        setStage(SyncScope.BACKUPS, "准备本地副本")
        val snapshot = File.createTempFile("backup-", ".snapshot", application.cacheDir)
        try {
            val result = runInterruptible(Dispatchers.IO) {
                check(StatFs(application.cacheDir.path).availableBytes > size + 32L * 1024 * 1024) { "暂存空间不足，本地文件已保留" }
                val snapshotDigest = source.open().use { input -> snapshot.outputStream().use { output -> copyAndDigest(input, output) } }
                check(source.stat() == initial && snapshotDigest.size == size) { "备份文件仍在变化，稍后重试" }
                val matches: (FileDigest) -> Boolean = { expected ->
                    runCatching { source.stat() == initial && source.open().use(::digest) == expected }.getOrDefault(false)
                }
                ArchiveEngine(cloud).archive(
                    snapshot = snapshot, originalName = name, relativePath = if (relativeDir.isBlank()) name else relativeDir + name, sourceIdentity = source.identity,
                    remoteDirectory = rule.remotePath, deviceId = deviceId, deviceName = application.settings.state.value.deviceName, ruleId = rule.id,
                    deleteAfterVerify = rule.deleteAfterVerify,
                    sourceStillMatches = matches,
                    deleteSource = { expected -> matches(expected) && source.delete() },
                    snapshotDigest = snapshotDigest,
                    updateIndex = false,
                    fastVerify = fastVerify,
                    stage = { runBlocking { log(rule.name, it, name, runId = runId, scope = SyncScope.BACKUPS) } },
                )
            }
            if (result.deleted) {
                dao.deleteObservation(key)
                application.settings.clearBackupFileStamp(key)
            } else if (result.record != null) {
                application.settings.saveBackupFileStamp(key, "$size|$modified|${result.record!!.sha256}")
            }
            result.record?.let { newlyArchived.add(it) }
            runCatching { dao.clearFailedTransfer("upload", name) }
            if (result.uploaded) {
                dao.addTransfer(TransferRecord(direction = "upload", name = name, size = size, status = "success", detail = rule.remotePath))
                stats.filesUploaded.incrementAndGet()
                if (relativeDir.isNotBlank()) stats.foldersUploaded.add(rule.id + ":" + relativeDir)
            }
            log(rule.name, if (result.sourceChanged) "已归档，源文件变化已保留" else "已完成",
                "$name · ${if (result.uploaded) "新文件已上传" else "内容重复，已跳过上传"} · ${if (result.deleted) "本地已清理" else "本地保留"}", "success", runId = runId, scope = SyncScope.BACKUPS)
            return BackupFileOutcome.ARCHIVED
        } finally { snapshot.delete() }
    }

    private fun collectFiles(root: BackupNode, recursive: Boolean): List<Pair<BackupNode, String>> {
        val output = ArrayList<Pair<BackupNode, String>>()
        fun visit(directory: BackupNode, depth: Int, prefix: String) {
            check(depth <= 16) { "目录层级过深" }
            for (child in directory.children()) {
                checkCancellation()
                val stat = child.stat()
                val name = stat.name
                if (name == "multisync-apks" || name.startsWith(".multisync")) continue
                if (stat.directory) { if (recursive) visit(child, depth + 1, prefix + name + "/") }
                else if (!Regex("(?i).*(\\.tmp|\\.part|\\.download|\\.swp)$").matches(name)) {
                    output.add(child to prefix)
                    check(output.size <= 5000) { "单条规则文件过多，请拆分目录" }
                }
            }
        }
        visit(root, 0, "")
        return output
    }

    /** Publishes a local .apk file (e.g. found in a backup folder) to the remote software directory. */
    suspend fun publishApkFile(apkPath: String) = withCurrentTask(SyncScope.APPS, "软件上传", File(apkPath).name) { task ->
        val file = File(apkPath)
        require(file.isFile) { "安装包不存在" }
        val info = archiveInfo(file) ?: error("不是有效的安装包")
        val pkg = info.packageName
        val label = runCatching { info.applicationInfo?.loadLabel(application.packageManager)?.toString() }.getOrNull().orEmpty().ifBlank { pkg.substringAfterLast('.') }
        val vc = version(info)
        val vn = info.versionName.orEmpty()
        val credentials = application.settings.connectionSnapshot()
        val settings = credentials.settings
        require(settings.baseUrl.isNotBlank()) { "请先配置 OpenList 连接" }
        check(!needsLocalNetwork(settings) || hasLocalNetworkAccess(application)) { "请在设置中允许局域网访问，再上传安装包" }
        var tunnel: SshOpenListTunnel? = null
        var cloudRef: CloudGateway? = null
        try {
            if (settings.sshEnabled && !isSftpUrl(settings.baseUrl)) {
                tunnel = runInterruptible(Dispatchers.IO) { SshOpenListTunnel.open(checkNotNull(credentials.tunnel), settings.baseUrl) }
            }
            val cloud = openCloudGateway(tunnel?.davUrl ?: settings.baseUrl, settings.username, credentials.password,
                tunnel != null || settings.allowHttp, onTransfer = { networkProgress(SyncScope.APPS, it) }, preferOpenListUpload = true,
                onUploadEvent = { st, message -> runBlocking { log(label, st, message, scope = SyncScope.APPS) } },
                secureTunnel = tunnel != null, callListener = task).also { cloudRef = it }
            val root = remoteChildPath(normalizeRemoteDirectory(settings.softwareUploadPath), applicationFolderName(label))
            currentFile(SyncScope.APPS, label, file.name, direction = TransferDirection.UPLOAD, category = "软件上传")
            runInterruptible(Dispatchers.IO) {
                val hash = digest(file)
                val named = namedApkPath(root, label, vn, vc)
                val recordPath = "$root/releases/${vc}-${hash.sha256}-${settings.deviceId}.json"
                val previous = if (cloud.exists(recordPath)) runCatching { SyncJson.decodeFromString<Release>(cloud.readBytes(recordPath).toString(Charsets.UTF_8)) }.getOrNull() else null
                val defaultRule = application.settings.defaultAppRule()
                val fastVerify = defaultRule?.verifyMode == "fast"
                val maxApkVersions = (defaultRule?.maxRemoteApkVersions ?: 0).coerceIn(0, 50)
                if (previous?.let { it.schema == 1 && it.packageName == pkg && it.versionCode == vc && it.sha256 == hash.sha256 && it.size == hash.size && it.apkPath == named } != true) {
                    cloud.publishNamedApk(named, listOf("$root/packages/${hash.sha256}.apk"), file, hash, fastVerify = fastVerify) { st -> runBlocking { log(label, st, scope = SyncScope.APPS) } }
                    val release = Release(packageName = pkg, label = label, versionCode = vc, versionName = vn,
                        signerDigests = signers(info), apkPath = named, sha256 = hash.sha256, size = hash.size,
                        minSdk = info.applicationInfo?.minSdkVersion ?: 24,
                        supportedAbis = ZipFile(file).use { z -> z.entries().asSequence().map { it.name }.filter { it.startsWith("lib/") && it.endsWith(".so") }.map { it.split('/')[1] }.distinct().toList() },
                        publisherId = settings.deviceId, publisherName = settings.deviceName, publishedAt = System.currentTimeMillis())
                    cloud.commitVerified(recordPath, SyncJson.encodeToString(release).toByteArray())
                    runBlocking { dao.addTransfer(TransferRecord(direction = "upload", name = "$label $vn", packageName = pkg, versionName = vn, size = hash.size, status = "success", detail = named)) }
                    pruneRemoteReleases(cloud, root, pkg, maxApkVersions, vc, label, 0L)
                }
            }
        } catch (conflict: RemoteContentConflict) {
            log(label, "跳过上传", conflict.message ?: "远端同名不同内容，已跳过", scope = SyncScope.APPS)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (exception: Exception) {
            log(label, "上传失败", friendlyError(exception), "error", scope = SyncScope.APPS)
            runCatching { dao.addTransfer(TransferRecord(direction = "upload", name = "$label $vn".trim(), packageName = pkg, versionName = vn, size = file.length(), status = "failed", detail = friendlyError(exception))) }
            throw exception
        } finally { cloudRef?.close(); tunnel?.close() }
    }

    /** Uploads the locally installed APK for a rule to its remote software directory (one-shot publish). */
    suspend fun publishLocalApk(rule: AppRule): String = withCurrentTask(SyncScope.APPS, "软件上传", rule.name) { task ->
        val runId = nextRunId()
        val stats = RunStats()
        val credentials = application.settings.connectionSnapshot()
        val connection = credentials.settings
        require(connection.baseUrl.isNotBlank()) { "请先配置连接地址" }
        check(!needsLocalNetwork(connection) || hasLocalNetworkAccess(application)) { "请在设置中允许局域网访问，再上传安装包" }
        val label = runCatching { packageInfo(rule.packageName).applicationInfo?.loadLabel(application.packageManager)?.toString() }
            .getOrNull().orEmpty().ifBlank { rule.applicationName.ifBlank { rule.name } }
        val named = rule.copy(applicationName = label)
        val path = appUploadPath(named, connection.softwareUploadPath)
        val resolvedRule = named.copy(remotePath = path, publish = true, subscribe = false)
        var tunnel: SshOpenListTunnel? = null
        var cloudRef: CloudGateway? = null
        try {
            if (connection.sshEnabled && !isSftpUrl(connection.baseUrl)) {
                tunnel = runInterruptible(Dispatchers.IO) { SshOpenListTunnel.open(checkNotNull(credentials.tunnel), connection.baseUrl) }
            }
            val cloud = openCloudGateway(tunnel?.davUrl ?: connection.baseUrl, connection.username, credentials.password,
                tunnel != null || connection.allowHttp, onTransfer = { networkProgress(SyncScope.APPS, it) }, preferOpenListUpload = true,
                onUploadEvent = { stage, message -> runBlocking { log(resolvedRule.name, stage, message, runId = runId, scope = SyncScope.APPS) } }, secureTunnel = tunnel != null, callListener = task).also { cloudRef = it }
            syncApp(resolvedRule, cloud, connection, emptyList(), emptyList(), stats, runId)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (exception: Exception) {
            log(resolvedRule.name, "上传失败", friendlyError(exception), "error", runId = runId, scope = SyncScope.APPS)
            runCatching { dao.addTransfer(TransferRecord(direction = "upload", name = resolvedRule.name, packageName = resolvedRule.packageName, status = "failed", detail = friendlyError(exception))) }
            throw exception
        } finally { cloudRef?.close(); tunnel?.close() }
        "完成"
    }

    /** Packs all private directories of [rule] and uploads it to `<softwareDir>/private-data/`. */
    suspend fun backupPrivateDataNow(rule: AppRule): PrivateDataRecord = withCurrentTask(SyncScope.APPS, "应用数据备份", rule.name) { task ->
        val runId = nextRunId()
        val stats = RunStats()
        val credentials = application.settings.connectionSnapshot()
        val connection = credentials.settings
        require(connection.baseUrl.isNotBlank()) { "请先配置连接地址" }
        check(!needsLocalNetwork(connection) || hasLocalNetworkAccess(application)) { "请在设置中允许局域网访问，再上传私有目录" }
        val label = runCatching { packageInfo(rule.packageName).applicationInfo?.loadLabel(application.packageManager)?.toString() }
            .getOrNull().orEmpty().ifBlank { rule.applicationName.ifBlank { rule.name } }
        val named = rule.copy(applicationName = label)
        val path = appUploadPath(named, connection.softwareUploadPath)
        var tunnel: SshOpenListTunnel? = null
        var cloudRef: CloudGateway? = null
        try {
            if (connection.sshEnabled && !isSftpUrl(connection.baseUrl)) {
                tunnel = runInterruptible(Dispatchers.IO) { SshOpenListTunnel.open(checkNotNull(credentials.tunnel), connection.baseUrl) }
            }
            val cloud = openCloudGateway(tunnel?.davUrl ?: connection.baseUrl, connection.username, credentials.password,
                tunnel != null || connection.allowHttp, onTransfer = { networkProgress(SyncScope.APPS, it) }, preferOpenListUpload = true,
                onUploadEvent = { stage, message -> runBlocking { log(named.name, stage, message, runId = runId, scope = SyncScope.APPS) } },
                secureTunnel = tunnel != null, callListener = task).also { cloudRef = it }
            checkNotNull(syncPrivateData(named.copy(remotePath = path), cloud, connection.deviceId, connection.deviceName, stats, runId, force = true)) {
                "私有目录备份未完成"
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (exception: Exception) {
            log(named.name, "私有目录备份失败", friendlyError(exception), "error", runId = runId, scope = SyncScope.APPS)
            runCatching { dao.addTransfer(TransferRecord(direction = "upload", name = "${named.name}私有目录文件", packageName = named.packageName, status = "failed", detail = friendlyError(exception))) }
            throw exception
        } finally { cloudRef?.close(); tunnel?.close() }
    }

    /** Downloads a remote private data archive, verifies SHA-256, and restores it via Root. */
    suspend fun downloadAndRestorePrivateData(
        rule: AppRule,
        backup: RemotePrivateDataBackup,
    ): PrivateDataManifest = withCurrentTask(SyncScope.APPS, "应用数据恢复", rule.name, TransferDirection.DOWNLOAD) { task ->
        val runId = nextRunId()
        val record = backup.record
        require(record.packageName == rule.packageName) { "私有目录归档与目标软件不匹配" }
        val credentials = application.settings.connectionSnapshot()
        val connection = credentials.settings
        require(connection.baseUrl.isNotBlank()) { "请先配置连接地址" }
        check(!needsLocalNetwork(connection) || hasLocalNetworkAccess(application)) { "请在设置中允许局域网访问，再下载私有目录" }
        check(RootShell.check()) { "需要 Root 权限（请在设置授予本应用 Root）" }
        currentFile(SyncScope.APPS, rule.name, record.archiveName, direction = TransferDirection.DOWNLOAD, category = "应用数据恢复")
        var tunnel: SshOpenListTunnel? = null
        var cloudRef: CloudGateway? = null
        val tempArchive = File.createTempFile("restore-private-", ".archive", application.cacheDir)
        try {
            if (connection.sshEnabled && !isSftpUrl(connection.baseUrl)) {
                log(rule.name, "连接下载通道", runId = runId, scope = SyncScope.APPS)
                tunnel = runInterruptible(Dispatchers.IO) { SshOpenListTunnel.open(checkNotNull(credentials.tunnel), connection.baseUrl) }
            }
            val cloud = openCloudGateway(tunnel?.davUrl ?: connection.baseUrl, connection.username, credentials.password,
                tunnel != null || connection.allowHttp, onTransfer = { networkProgress(SyncScope.APPS, it) }, secureTunnel = tunnel != null, callListener = task).also { cloudRef = it }
            runInterruptible(Dispatchers.IO) {
                check(StatFs(application.cacheDir.path).availableBytes > record.size + 64L * 1024 * 1024) { "本地暂存空间不足，无法下载归档" }
                cloud.downloadPrivateDataBackup(record, tempArchive,
                    progress = { networkProgress(SyncScope.APPS, it) },
                    stage = { stage -> runBlocking { log(rule.name, stage, record.archiveName, runId = runId, scope = SyncScope.APPS) } })
            }
            // Do not allow a user stop once private files are being overwritten.
            synchronized(taskLock) {
                task.job.ensureActive()
                task.canCancel = false
                updateTransfer(SyncScope.APPS) { it.copy(canCancel = false, finishingRestore = true, stage = "正在恢复数据", network = null) }
            }
            val defaultRule = application.settings.defaultAppRule()
            val restored = AppDataBackupManager.restoreArchive(
                context = application,
                archiveFile = tempArchive,
                expectedPackageName = rule.packageName,
                targetUserIdOverride = record.userId.takeIf { it > 0 } ?: rule.effectivePrivateDataUserId(defaultRule),
            ) { stage ->
                runBlocking { log(rule.name, stage, record.archiveName, runId = runId, scope = SyncScope.APPS) }
            }
            log(rule.name, "私有目录恢复完成", "${record.archiveName} · 已恢复 ${restored.sections.joinToString("/")}", "success", runId = runId, scope = SyncScope.APPS)
            dao.addTransfer(TransferRecord(direction = "download", name = record.archiveName, packageName = rule.packageName,
                versionName = record.versionName, size = record.size, status = "success", detail = "restored:${record.archivePath}"))
            runCatching {
                AppDataBackupManager.computeFingerprint(rule.packageName, restored.userId)?.let { fp ->
                    application.settings.savePrivateDataFingerprint(rule.packageName, fp)
                }
            }
            restored
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) { log(rule.name, "私有目录恢复已取消", record.archiveName, runId = runId, scope = SyncScope.APPS) }
            throw cancelled
        } catch (exception: Exception) {
            log(rule.name, "私有目录恢复失败", friendlyError(exception), "error", runId = runId, scope = SyncScope.APPS)
            runCatching { dao.addTransfer(TransferRecord(direction = "download", name = record.archiveName, packageName = rule.packageName,
                versionName = record.versionName, size = record.size, status = "failed", detail = friendlyError(exception))) }
            throw exception
        } finally {
            withContext(NonCancellable) {
                cloudRef?.close()
                tunnel?.close()
                tempArchive.delete()
            }
        }
    }

    private suspend fun syncPrivateData(
        rule: AppRule,
        cloud: CloudGateway,
        deviceId: String,
        deviceName: String,
        stats: RunStats,
        runId: Long,
        force: Boolean = false,
    ): PrivateDataRecord? {
        val defaultRule = application.settings.defaultAppRule()
        val targetUserId = rule.effectivePrivateDataUserId(defaultRule)
        val compressed = rule.effectivePrivateDataCompression(defaultRule) != "none"
        val fastVerify = rule.effectiveVerifyMode(defaultRule) == "fast"
        val maxPrivateBackups = rule.effectiveMaxPrivateDataBackups(defaultRule)
        val interval = rule.privateDataIntervalMinutes
        if (!force && interval > 0) {
            val last = application.settings.privateDataLastBackup(rule.packageName)
            if (last > 0 && System.currentTimeMillis() - last < interval * 60_000L) {
                log(rule.name, "跳过私有目录备份", "未到设定的备份间隔，仅检查安装包", runId = runId, scope = SyncScope.APPS)
                return null
            }
        }
        val root = normalizeRemotePath(rule.remotePath)
        val installed = packageInfo(rule.packageName)
        val label = rule.applicationName.ifBlank { rule.name }
        if (!force) {
            if (!RootShell.check()) {
                log(rule.name, "跳过私有目录备份", "未获得 Root 权限", "error", runId = runId, scope = SyncScope.APPS)
                return null
            }
            val currentFp = runCatching { AppDataBackupManager.computeFingerprint(rule.packageName, targetUserId) }.getOrNull()
            val lastFp = application.settings.privateDataFingerprint(rule.packageName)
            if (currentFp != null && currentFp == lastFp) {
                log(rule.name, "跳过私有目录备份", "私有目录自上次备份以来无变化", runId = runId, scope = SyncScope.APPS)
                return null
            }
            if (runCatching { AppDataBackupManager.isAppInForeground(rule.packageName) }.getOrDefault(false)) {
                log(rule.name, "暂缓私有目录备份", "应用正在前台运行，稍后后台再备份", runId = runId, scope = SyncScope.APPS)
                return null
            }
        }
        currentFile(SyncScope.APPS, rule.name, "打包私有目录", direction = TransferDirection.UPLOAD, category = "私有目录")
        val packed = AppDataBackupManager.createArchive(
            context = application,
            packageName = rule.packageName,
            label = label,
            versionName = installed.versionName.orEmpty(),
            versionCode = version(installed),
            deviceId = deviceId,
            deviceName = deviceName,
            compressed = compressed,
            userId = targetUserId,
        ) { stage -> runBlocking { log(rule.name, stage, runId = runId, scope = SyncScope.APPS) } }
        try {
            currentFile(SyncScope.APPS, rule.name, packed.archiveName, direction = TransferDirection.UPLOAD, category = "私有目录")
            val archivePath = privateDataArchivePath(root, packed.archiveName)
            val record = PrivateDataRecord(
                schema = 1,
                packageName = rule.packageName,
                label = label,
                versionName = installed.versionName.orEmpty(),
                versionCode = version(installed),
                archiveName = packed.archiveName,
                archivePath = archivePath,
                sha256 = packed.digest.sha256,
                size = packed.digest.size,
                sections = packed.manifest.sections,
                deviceId = deviceId,
                deviceName = deviceName,
                createdAt = packed.manifest.createdAt,
                compressed = packed.manifest.compressed,
                userId = packed.manifest.userId,
            )
            runInterruptible(Dispatchers.IO) {
                cloud.uploadPrivateDataBackup(root, packed.file, record, fastVerify = fastVerify) { stage ->
                    runBlocking { log(rule.name, stage, packed.archiveName, runId = runId, scope = SyncScope.APPS) }
                }
                prunePrivateDataBackups(cloud, root, rule.packageName, maxPrivateBackups, archivePath, rule.name, runId)
            }
            runCatching {
                AppDataBackupManager.computeFingerprint(rule.packageName, targetUserId)?.let { fp ->
                    application.settings.savePrivateDataFingerprint(rule.packageName, fp)
                }
            }
            application.settings.savePrivateDataLastBackup(rule.packageName, System.currentTimeMillis())
            stats.privateDataBackedUp.incrementAndGet()
            dao.addTransfer(TransferRecord(direction = "upload", name = packed.archiveName, packageName = rule.packageName,
                versionName = record.versionName, size = record.size, status = "success", detail = archivePath))
            val tags = buildList {
                add(record.sections.joinToString("/"))
                if (!record.compressed) add("无压缩")
                if (record.userId > 0) add("用户 #${record.userId}")
            }.joinToString(" · ")
            log(rule.name, "私有目录已备份", "${packed.archiveName} · $tags", "success", runId = runId, scope = SyncScope.APPS)
            return record
        } finally {
            packed.file.delete()
        }
    }

    private fun pruneRemoteReleases(
        cloud: CloudGateway,
        root: String,
        packageName: String,
        keepCount: Int,
        protectedVersionCode: Long,
        ruleName: String,
        runId: Long,
    ) {
        if (keepCount <= 0) return
        runCatching {
            val catalog = RemoteVersionCatalog(cloud, parallelism = 2, verifyApkExists = false).readSources(listOf(root))
            val expired = RetentionPolicy.selectExpiredReleases(catalog.versions, packageName, keepCount, protectedVersionCode)
            if (expired.isEmpty()) return
            val releasesDir = "$root/releases"
            val entries = runCatching { cloud.list(releasesDir) }.getOrDefault(emptyList())
            val recordMap = mutableMapOf<Pair<Long, String>, MutableList<String>>()
            entries.filter { !it.isDirectory && it.name.endsWith(".json", true) }.forEach { entry ->
                val candidate = remoteChildPath(releasesDir, entry.name)
                val decoded = runCatching { SyncJson.decodeFromString<Release>(cloud.readBytes(candidate, 256 * 1024).toString(Charsets.UTF_8)) }.getOrNull()
                if (decoded != null && decoded.packageName == packageName) {
                    recordMap.getOrPut(decoded.versionCode to decoded.sha256) { mutableListOf() }.add(candidate)
                }
            }
            var pruned = 0
            expired.forEach { item ->
                recordMap[item.release.versionCode to item.release.sha256]?.forEach { path -> runCatching { cloud.delete(path) } }
                val apkPath = resolveReleaseApkPath(item.directory, item.release) ?: item.release.apkPath
                if (runCatching { cloud.delete(apkPath) }.getOrDefault(false)) pruned++
            }
            if (pruned > 0) runBlocking { log(ruleName, "清理旧版本", "按保留 $keepCount 份策略清理了 $pruned 个历史安装包", runId = runId, scope = SyncScope.APPS) }
        }
    }

    private fun prunePrivateDataBackups(
        cloud: CloudGateway,
        root: String,
        packageName: String,
        keepCount: Int,
        protectedArchivePath: String,
        ruleName: String,
        runId: Long,
    ) {
        if (keepCount <= 0) return
        runCatching {
            val (backups, _) = RemotePrivateDataCatalog(cloud, parallelism = 2).read(listOf(root), packageName)
            val expired = RetentionPolicy.selectExpiredPrivateDataBackups(backups, packageName, keepCount, protectedArchivePath)
            if (expired.isEmpty()) return
            var pruned = 0
            expired.forEach { item ->
                val recPath = runCatching { privateDataRecordPath(item.directory, item.record.archiveName) }.getOrNull()
                if (recPath != null) runCatching { cloud.delete(recPath) }
                if (runCatching { cloud.delete(item.record.archivePath) }.getOrDefault(false)) pruned++
            }
            if (pruned > 0) runBlocking { log(ruleName, "清理旧私有备份", "按保留 $keepCount 份策略清理了 $pruned 份历史数据", runId = runId, scope = SyncScope.APPS) }
        }
    }

    private suspend fun publishSplitBundle(
        rule: AppRule, cloud: CloudGateway, root: String, installed: android.content.pm.PackageInfo,
        applicationName: String, splitFiles: List<File>, deviceId: String, connection: Settings, runId: Long, stats: RunStats,
    ) {
        val versionCode = version(installed)
        val versionName = installed.versionName.orEmpty()
        val bundleName = apkBundleFileName(applicationName, versionName, versionCode)
        val bundle = File.createTempFile("bundle-", ".apks", application.cacheDir)
        try {
            currentFile(SyncScope.APPS, rule.name, bundleName, direction = TransferDirection.UPLOAD, category = "软件安装包", stage = "打包分包")
            val hash = runInterruptible(Dispatchers.IO) {
                val sha = MessageDigest.getInstance("SHA-256")
                var totalBytes = 0L
                val countingOut = object : java.io.FilterOutputStream(bundle.outputStream().buffered(128 * 1024)) {
                    override fun write(b: Int) { out.write(b); sha.update(b.toByte()); totalBytes++ }
                    override fun write(b: ByteArray, off: Int, len: Int) {
                        checkCancellation()
                        out.write(b, off, len)
                        sha.update(b, off, len)
                        totalBytes += len
                    }
                }
                // APKs are already ZIP-compressed; NO_COMPRESSION avoids 15-40s of pointless DEFLATE CPU burn.
                java.util.zip.ZipOutputStream(countingOut).use { zip ->
                    zip.setLevel(java.util.zip.Deflater.NO_COMPRESSION)
                    val buf = ByteArray(128 * 1024)
                    fun add(file: File, entryName: String) {
                        zip.putNextEntry(java.util.zip.ZipEntry(entryName))
                        file.inputStream().use { input ->
                            while (true) {
                                checkCancellation()
                                val n = input.read(buf)
                                if (n < 0) break
                                if (n > 0) zip.write(buf, 0, n)
                            }
                        }
                        zip.closeEntry()
                    }
                    add(File(checkNotNull(installed.applicationInfo?.sourceDir)), "base.apk")
                    splitFiles.forEach { add(it, it.name) }
                }
                FileDigest(sha.digest().joinToString("") { "%02x".format(it) }, totalBytes)
            }
            val apkPath = namedApksPath(root, applicationName, versionName, versionCode)
            currentFile(SyncScope.APPS, rule.name, bundleName, direction = TransferDirection.UPLOAD, category = "软件安装包", stage = "准备上传")
            val abis = splitFiles.mapNotNull { split ->
                when {
                    split.name.contains("arm64_v8a") -> "arm64-v8a"
                    split.name.contains("armeabi_v7a") -> "armeabi-v7a"
                    split.name.contains("x86_64") -> "x86_64"
                    split.name.contains("x86") -> "x86"
                    else -> null
                }
            }.distinct()
            val defaultRule = application.settings.defaultAppRule()
            val fastVerify = rule.effectiveVerifyMode(defaultRule) == "fast"
            val maxApkVersions = rule.effectiveMaxRemoteApkVersions(defaultRule)
            cloud.uploadVerified(
                apkPath,
                bundle,
                hash,
                stage = { stage -> runBlocking { log(rule.name, stage, runId = runId, scope = SyncScope.APPS) } },
                fastVerify = fastVerify,
            )
            // Replace the existing base record for this version when present so the app exposes a single .apks release.
            val releasesDir = "$root/releases"
            var recordPath = "$releasesDir/$versionCode-${hash.sha256}-$deviceId.json"
            runCatching {
                cloud.list(releasesDir).filter { !it.isDirectory && it.name.endsWith(".json") }.forEach { entry ->
                    val candidate = remoteChildPath(releasesDir, entry.name)
                    val decoded = runCatching { SyncJson.decodeFromString<Release>(cloud.readBytes(candidate, 256 * 1024).toString(Charsets.UTF_8)) }.getOrNull()
                    if (decoded?.packageName == rule.packageName && decoded.versionCode == versionCode) recordPath = candidate
                }
            }
            val release = Release(
                packageName = rule.packageName, label = rule.applicationName.ifBlank { rule.name },
                versionCode = versionCode, versionName = versionName,
                signerDigests = signers(installed), apkPath = apkPath, sha256 = hash.sha256, size = hash.size,
                minSdk = installed.applicationInfo?.minSdkVersion ?: 24, supportedAbis = abis,
                publisherId = deviceId, publisherName = application.settings.state.value.deviceName,
                publishedAt = System.currentTimeMillis(),
            )
            cloud.commitVerified(recordPath, SyncJson.encodeToString(release).toByteArray())
            pruneRemoteReleases(cloud, root, rule.packageName, maxApkVersions, versionCode, rule.name, runId)
            log(rule.name, "已发布 .apks", "${apkBundleFileName(applicationName, versionName, versionCode)} · 基础包 + ${splitFiles.size} 个分包", "success", runId = runId, scope = SyncScope.APPS)
            stats.softwareUpdated.incrementAndGet()
            dao.addTransfer(TransferRecord(direction = "upload", name = apkBundleFileName(applicationName, versionName, versionCode),
                packageName = rule.packageName, versionName = versionName, size = release.size, status = "success", detail = apkPath))
        } catch (conflict: RemoteContentConflict) {
            log(rule.name, "跳过上传", conflict.message ?: "远端同名不同内容，已跳过", runId = runId, scope = SyncScope.APPS)
        } finally { bundle.delete() }
    }

    private suspend fun syncApp(
        rule: AppRule, cloud: CloudGateway, connection: Settings, sources: List<String>, legacyPaths: List<String>,
        stats: RunStats, runId: Long, preloadedCatalog: RemoteCatalog? = null,
    ) {
        val deviceId = connection.deviceId
        validatePackageName(rule.packageName)
        val root = normalizeRemotePath(rule.remotePath)
        val installed = packageInfo(rule.packageName)
        val applicationName = rule.applicationName.ifBlank { rule.name }
        val exportName = apkFileName(applicationName, installed.versionName.orEmpty(), version(installed))
        val catalog = preloadedCatalog ?: run {
            currentFile(SyncScope.APPS, rule.name, "", stage = "读取远端版本与对比")
            val target = listOf(apkConnectionKey(connection), rule.packageName, sources.sorted().joinToString("\u0000"), legacyPaths.sorted().joinToString("\u0000"))
            val cached = syncVersionRecords[target].orEmpty()
            val scanned = runInterruptible(Dispatchers.IO) {
                RemoteVersionCatalog(cloud, parallelism = 4, verifyApkExists = true, previousRecords = cached).readSources(sources, legacyPaths)
            }
            if (scanned.recordCache.size in 1..256) {
                syncVersionRecords[target] = scanned.recordCache
                if (syncVersionRecords.size > 16) syncVersionRecords.remove(syncVersionRecords.keys.first())
            } else syncVersionRecords.remove(target)
            scanned
        }
        if (rule.publish) {
            val splitFiles = installed.applicationInfo?.splitSourceDirs.orEmpty().map(::File).filter { it.isFile }
            val matchingReleases = catalog.versions.filter { it.release.packageName == rule.packageName }
            val installedVersion = version(installed)
            if (splitFiles.isEmpty()) {
            val remoteMaxVersion = matchingReleases.maxOfOrNull { it.release.versionCode }
            if (remoteMaxVersion != null && remoteMaxVersion >= installedVersion) {
                log(rule.name, "跳过上传", "远端已有版本 $remoteMaxVersion ≥ 本地 $installedVersion，无需上传", runId = runId, scope = SyncScope.APPS)
            } else {
                val originalApk = File(checkNotNull(installed.applicationInfo?.sourceDir))
                currentFile(SyncScope.APPS, rule.name, exportName, stage = "准备本地副本")
                val (temporary, hash) = runInterruptible(Dispatchers.IO) {
                    check(StatFs(application.cacheDir.path).availableBytes > originalApk.length() + 32L * 1024 * 1024) { "APK 暂存空间不足" }
                    val temp = File.createTempFile("export-", ".apk", application.cacheDir)
                    try {
                        // Copy and compute SHA-256 in a single pass instead of reading the APK twice.
                        val computed = originalApk.inputStream().use { input ->
                            temp.outputStream().buffered(128 * 1024).use { output -> copyAndDigest(input, output) }
                        }
                        temp to computed
                    } catch (error: Throwable) { temp.delete(); throw error }
                }
                try {
                    runInterruptible(Dispatchers.IO) {
                        check(version(packageInfo(rule.packageName)) == installedVersion) { "提取期间软件发生更新，稍后重试" }
                        val copied = archiveInfo(temporary) ?: error("提取的 APK 无法解析")
                        check(copied.packageName == rule.packageName && version(copied) == installedVersion && signers(copied) == signers(installed)) { "提取的 APK 身份校验失败" }
                        val apkPath = namedApkPath(root, applicationName, installed.versionName.orEmpty(), installedVersion)
                        val recordPath = "$root/releases/${version(installed)}-${hash.sha256}-$deviceId.json"
                        val legacyExportName = "${rule.packageName}-${version(installed)}-${hash.sha256}.apk"
                        val oldNamedExport = "${applicationFolderName(applicationName)}.apk"
                        val previous = if (cloud.exists(recordPath)) {
                            val bytes = cloud.readBytes(recordPath)
                            runCatching { SyncJson.decodeFromString<Release>(bytes.toString(Charsets.UTF_8)) }.getOrNull()
                        } else null
                        val defaultRule = application.settings.defaultAppRule()
                        val fastVerify = rule.effectiveVerifyMode(defaultRule) == "fast"
                        val maxApkVersions = rule.effectiveMaxRemoteApkVersions(defaultRule)
                        if (previous?.let { it.schema == 1 && it.packageName == rule.packageName && it.versionCode == version(installed) &&
                            it.sha256 == hash.sha256 && it.size == hash.size && it.apkPath == apkPath && it.signerDigests == signers(installed) } != true ||
                            (splitFiles.isNotEmpty() && previous.splitPaths.size != splitFiles.size)) {
                            exportLocal(rule, temporary, exportName, hash)
                            runBlocking { log(rule.name, "发布安装包", runId = runId, scope = SyncScope.APPS) }
                            val reusablePaths = listOfNotNull(previous?.takeIf {
                                it.schema == 1 && it.packageName == rule.packageName && it.sha256 == hash.sha256 &&
                                    it.size == hash.size && isReleaseApkPath(root, it)
                            }?.apkPath) + listOf(legacyNamedApkPath(root, hash.sha256, applicationName), "$root/packages/${hash.sha256}.apk")
                            cloud.publishNamedApk(apkPath, reusablePaths, temporary, hash, fastVerify = fastVerify) { stage -> runBlocking { log(rule.name, stage, runId = runId, scope = SyncScope.APPS) } }
                            val release = Release(
                                packageName = rule.packageName, label = rule.applicationName.ifBlank { rule.name },
                                versionCode = version(installed), versionName = installed.versionName ?: "",
                                signerDigests = signers(installed), apkPath = apkPath, sha256 = hash.sha256, size = hash.size,
                                minSdk = installed.applicationInfo?.minSdkVersion ?: 24,
                                supportedAbis = ZipFile(temporary).use { zip -> zip.entries().asSequence()
                                    .map { it.name }.filter { it.startsWith("lib/") && it.endsWith(".so") }
                                    .map { it.split('/')[1] }.distinct().toList() },
                                publisherId = deviceId, publisherName = application.settings.state.value.deviceName, publishedAt = System.currentTimeMillis(),
                            )
                            val encoded = SyncJson.encodeToString(release).toByteArray()
                            cloud.commitVerified(recordPath, encoded)
                            pruneRemoteReleases(cloud, root, rule.packageName, maxApkVersions, installedVersion, rule.name, runId)
                            runBlocking { log(rule.name, "已发布", "版本 ${release.versionName} (${release.versionCode})", "success", runId = runId, scope = SyncScope.APPS) }
                            stats.softwareUpdated.incrementAndGet()
                            runBlocking {
                                dao.addTransfer(TransferRecord(direction = "upload", name = "${release.label}${if (release.versionName.isNotBlank()) " ${release.versionName}" else ""}",
                                    packageName = release.packageName, versionName = release.versionName, size = release.size, status = "success", detail = apkPath))
                            }
                        }
                        val exports = listOf(exportName to "", oldNamedExport to hash.sha256, legacyExportName to "")
                            .filter { (name, folder) -> localExportExists(rule, name, folder) }
                        if (rule.deleteExportAfterVerify && exports.isNotEmpty()) {
                            if (fastVerify) cloud.verifyQuick(apkPath, hash) else cloud.verify(apkPath, hash)
                            val committed = SyncJson.decodeFromString<Release>(cloud.readBytes(recordPath).toString(Charsets.UTF_8))
                            check(committed.schema == 1 && committed.publisherId == deviceId && committed.size == hash.size &&
                                committed.packageName == rule.packageName && committed.sha256 == hash.sha256 && committed.apkPath == apkPath &&
                                committed.versionCode == version(installed) && committed.signerDigests == signers(installed)) { "发布记录校验失败，导出副本已保留" }
                            check(digest(originalApk) == hash && version(packageInfo(rule.packageName)) == version(installed)) { "软件安装文件已变化，导出副本已保留" }
                            exports.forEach { (name, folder) -> check(cleanupLocalExport(rule, name, hash, folder)) { "导出副本已变化或无法清理，已保留" } }
                            runBlocking { log(rule.name, "APK 副本已清理", "远端文件及发布记录已校验", "success", runId = runId, scope = SyncScope.APPS) }
                        }
                    }
                } catch (conflict: RemoteContentConflict) {
                    log(rule.name, "跳过上传", conflict.message ?: "远端同名不同内容，已跳过", runId = runId, scope = SyncScope.APPS)
                } finally { temporary.delete() }
            }
            } else {
                val remoteHigher = matchingReleases.any { it.release.versionCode > installedVersion }
                val remoteSameBundle = matchingReleases.any {
                    it.release.versionCode == installedVersion && isApkBundlePath(it.release.apkPath)
                }
                if (remoteHigher || remoteSameBundle) {
                    log(rule.name, "跳过上传", "远端已有版本 ≥ 本地 $installedVersion，无需重新打包上传", runId = runId, scope = SyncScope.APPS)
                } else {
                    publishSplitBundle(rule, cloud, root, installed, applicationName, splitFiles, deviceId, connection, runId, stats)
                }
            }
        }
        setStage(SyncScope.APPS, "检查更新")
        if (!rule.subscribe) return
        val release = runInterruptible(Dispatchers.IO) {
            val selected = VersionPolicy.choose(catalog.versions.map { it.release }, rule.packageName, version(installed), rule.trustedSigners.toSet(),
                Build.VERSION.SDK_INT, Build.SUPPORTED_ABIS.toSet())
            if (selected == null) {
                val haveVersions = catalog.versions.any { it.release.packageName == rule.packageName }
                val relevant = catalog.problems.filter { it.path.startsWith(normalizeRemoteDirectory(rule.remotePath)) }
                check(haveVersions || relevant.isEmpty()) { "部分版本目录读取失败：${relevant.take(2).joinToString("；") { it.path + " " + it.message }}".ifBlank { "部分版本目录读取失败" } }
            }
            catalog.versions.firstOrNull { it.release == selected }
        } ?: return
        val selected = release.release
        check(isReleaseApkPath(release.directory, selected)) { "安装包路径不属于发布目录" }
        if (isApkBundlePath(selected.apkPath)) {
            log(rule.name, "发现更新", "版本 ${selected.versionName} 为 .apks 分包存档，暂不支持后台自动静默安装，请在软件页手动下载安装", runId = runId, scope = SyncScope.APPS)
            return
        }
        if (rule.packageName == application.packageName) {
            log(rule.name, "发现更新", "版本 ${selected.versionName}，客户端自身不支持后台静默安装，请在软件页手动下载或前往「设置 → 关于 → 检查更新」升级", runId = runId, scope = SyncScope.APPS)
            return
        }
        if (!rule.autoInstall) { log(rule.name, "发现更新", "版本 ${selected.versionName}，自动安装已关闭", runId = runId, scope = SyncScope.APPS); return }
        val apk = File.createTempFile("install-", ".apk", application.cacheDir)
        try {
            runInterruptible(Dispatchers.IO) {
                check(StatFs(application.cacheDir.path).availableBytes > selected.size + 32L * 1024 * 1024) { "安装暂存空间不足" }
                currentFile(SyncScope.APPS, rule.name, selected.apkPath.substringAfterLast('/'), direction = TransferDirection.DOWNLOAD, category = "软件更新")
                runBlocking { log(rule.name, "下载更新", selected.versionName, runId = runId, scope = SyncScope.APPS) }
                cloud.open(selected.apkPath).use { input -> apk.outputStream().use { output -> copyStream(input, output, selected.size) } }
                runBlocking { log(rule.name, "校验安装包", runId = runId, scope = SyncScope.APPS) }
                check(digest(apk) == FileDigest(selected.sha256, selected.size)) { "下载的 APK 校验失败" }
                val candidate = archiveInfo(apk) ?: error("下载文件不是有效 APK")
                check(candidate.packageName == rule.packageName && version(candidate) == selected.versionCode) { "APK 的包名或版本与发布记录不符" }
                check(signers(candidate).toSet() == rule.trustedSigners.toSet() && rule.trustedSigners.isNotEmpty()) { "APK 签名与受信任软件不符" }
                check((candidate.applicationInfo?.minSdkVersion ?: 24) <= Build.VERSION.SDK_INT) { "此版本不支持当前 Android 系统" }
                check(version(packageInfo(rule.packageName)) < version(candidate)) { "当前版本已变化，本轮跳过安装" }
                runBlocking { log(rule.name, "安装更新", runId = runId, scope = SyncScope.APPS) }
                val channel = SilentInstaller.install(apk)
                check(version(packageInfo(rule.packageName)) == selected.versionCode) { "安装后版本校验失败" }
                val channelLabel = if (channel == SilentInstallChannel.SHIZUKU) "Shizuku 静默安装" else "Root 静默安装"
                runBlocking { log(rule.name, "更新完成", "${selected.versionName} · $channelLabel", "success", runId = runId, scope = SyncScope.APPS) }
            }
            stats.softwareUpdated.incrementAndGet()
            dao.addTransfer(TransferRecord(direction = "download", name = selected.apkPath.substringAfterLast('/'),
                packageName = rule.packageName, versionName = selected.versionName, size = selected.size, status = "success", detail = "installed:${selected.apkPath}"))
        } finally { apk.delete() }
    }

    private fun exportLocal(rule: AppRule, apk: File, name: String, expected: FileDigest) {
        if (rule.exportTreeUri.isBlank()) {
            val target = localExportFile(rule, name)
            if (target.exists()) {
                check(target.isFile && digest(target) == expected) { "本地存在同名但内容不同的安装包，已保留，请检查导出目录" }
                return
            }
            target.parentFile?.mkdirs()
            apk.inputStream().use { input -> target.outputStream().use { output -> copyStream(input, output) } }
        } else {
            val root = DocumentFile.fromTreeUri(application, Uri.parse(rule.exportTreeUri)) ?: error("APK 导出目录授权失效")
            val parent = root.findFile("multisync-apks") ?: root.createDirectory("multisync-apks") ?: error("无法创建 APK 导出目录")
            val directory = parent
            directory.findFile(name)?.let { existing ->
                check(existing.isFile && application.contentResolver.openInputStream(existing.uri)?.use(::digest) == expected) {
                    "本地存在同名但内容不同的安装包，已保留，请检查导出目录"
                }
                return
            }
            val destination = directory.createFile("application/vnd.android.package-archive", name) ?: error("无法创建导出文件")
            try {
                application.contentResolver.openOutputStream(destination.uri, "wt").use { output ->
                    checkNotNull(output) { "无法写入导出目录" }
                    apk.inputStream().use { input -> copyStream(input, output) }
                }
            } catch (exception: Exception) { destination.delete(); throw exception }
        }
    }

    /** Extracted/exported APKs live in Download/MultiSync/apk when storage access is granted, else the app dir. */
    private fun exportBaseDir(): File {
        ManagedStorage.ensure(application)?.let { root -> return File(root, "apk").apply { if (!isDirectory) mkdirs() } }
        return checkNotNull(application.getExternalFilesDir(null)) { "应用导出目录不可用" }
    }

    private fun localExportFile(rule: AppRule, name: String, sha256: String = ""): File {
        val base = exportBaseDir()
        require(sha256.isEmpty() || sha256.matches(Regex("[a-f0-9]{64}"))) { "安装包内容目录无效" }
        val directory = File(base, "packages/${rule.packageName}${if (sha256.isBlank()) "" else "/$sha256"}").canonicalFile
        val file = File(directory, name).canonicalFile
        check(file.parentFile == directory && directory.path.startsWith(base.canonicalPath + File.separator)) { "导出路径越界" }
        return file
    }

    private fun localExportDocument(rule: AppRule, name: String, sha256: String = ""): DocumentFile? {
        val directory = DocumentFile.fromTreeUri(application, Uri.parse(rule.exportTreeUri))?.findFile("multisync-apks") ?: return null
        return (if (sha256.isEmpty()) directory else directory.findFile(sha256))?.findFile(name)
    }

    private fun localExportExists(rule: AppRule, name: String, sha256: String = ""): Boolean =
        if (rule.exportTreeUri.isBlank()) localExportFile(rule, name, sha256).isFile else localExportDocument(rule, name, sha256)?.exists() == true

    private fun cleanupLocalExport(rule: AppRule, name: String, expected: FileDigest, sha256: String = ""): Boolean =
        if (rule.exportTreeUri.isBlank()) {
            val file = localExportFile(rule, name, sha256)
            file.isFile && digest(file) == expected && file.delete()
        } else {
            val document = localExportDocument(rule, name, sha256)
            document != null && document.isFile && application.contentResolver.openInputStream(document.uri)?.use(::digest) == expected && document.delete()
        }

    @Suppress("DEPRECATION") fun packageInfo(name: String): PackageInfo = application.packageManager.getPackageInfo(name, signingFlags())
    @Suppress("DEPRECATION") internal fun archiveInfo(apk: File): PackageInfo? = application.packageManager.getPackageArchiveInfo(apk.path, signingFlags())
    @Suppress("DEPRECATION") private fun signingFlags(): Int = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES
    @Suppress("DEPRECATION") fun version(info: PackageInfo): Long = if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()
    @Suppress("DEPRECATION") fun signers(info: PackageInfo): List<String> {
        val certificates = if (Build.VERSION.SDK_INT >= 28) info.signingInfo?.apkContentsSigners else info.signatures
        return certificates.orEmpty().map { signature -> MessageDigest.getInstance("SHA-256").digest(signature.toByteArray()).joinToString("") { "%02x".format(it) } }.sorted()
    }

    private fun copyStream(input: java.io.InputStream, output: java.io.OutputStream, maxBytes: Long = Long.MAX_VALUE) {
        val buffer = ByteArray(128 * 1024)
        var size = 0L
        while (true) {
            checkCancellation()
            val count = input.read(buffer)
            if (count < 0) break
            size += count
            check(size <= maxBytes) { "远端文件超过声明大小" }
            output.write(buffer, 0, count)
        }
    }

    private fun friendlyError(exception: Exception): String = when (exception) {
        is java.net.UnknownHostException -> "无法解析服务器地址"
        is java.net.SocketTimeoutException -> "网络操作超时，稍后重试"
        is javax.net.ssl.SSLException -> "HTTPS 连接失败，请检查证书和地址"
        else -> exception.message?.take(250) ?: "操作失败，请检查目录权限和连接"
    }
}
