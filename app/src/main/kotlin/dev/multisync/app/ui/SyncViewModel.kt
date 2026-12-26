package dev.multisync.app.ui

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ContentValues
import android.os.Build
import android.os.Environment
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.content.pm.PackageInfo
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.content.Context
import android.content.Intent
import android.content.ClipData
import android.content.ClipboardManager
import androidx.work.WorkInfo
import androidx.work.WorkManager
import dev.multisync.app.data.TaskLog
import dev.multisync.app.sync.ApkDownloadWorker
import dev.multisync.app.sync.AppUpdateChecker
import dev.multisync.app.sync.ReleaseCheckResult
import dev.multisync.app.sync.SyncTransferState
import dev.multisync.app.sync.apkConnectionKey
import java.io.File
import java.util.UUID
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.multisync.app.BuildConfig
import dev.multisync.app.R
import dev.multisync.app.SyncApplication
import java.util.concurrent.TimeUnit
import dev.multisync.app.data.RuleEntity
import dev.multisync.app.data.Settings
import dev.multisync.app.data.SettingsStore
import dev.multisync.app.data.InstalledAppsRepository
import dev.multisync.app.data.BackupStorage
import dev.multisync.app.data.BackupDirectoryInfo
import dev.multisync.app.data.LocalDirectory
import dev.multisync.app.data.hasDeviceFileAccess
import dev.multisync.app.data.ManagedStorage
import dev.multisync.app.data.TransferRecord
import androidx.core.content.FileProvider
import okhttp3.OkHttpClient
import okhttp3.Request
import dev.multisync.app.data.ConfigurationBackupStore
import dev.multisync.app.data.ConfigurationImportPreview
import dev.multisync.app.data.PreparedConfiguration
import dev.multisync.app.data.hasLocalNetworkAccess
import dev.multisync.app.data.needsLocalNetwork
import dev.multisync.app.sync.RootShell
import dev.multisync.app.sync.ShizukuInstaller
import dev.multisync.app.sync.ShizukuStatus
import dev.multisync.app.sync.SilentInstallChannel
import dev.multisync.app.sync.SilentInstaller
import dev.multisync.app.sync.SyncScheduler
import dev.multisync.app.sync.SyncScope
import dev.multisync.app.sync.visibleSyncTask
import dev.multisync.core.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.isActive
import kotlinx.coroutines.Job
import kotlinx.coroutines.withContext
import kotlinx.coroutines.runInterruptible
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString

data class RemoteVersionsState(
    val sourcePaths: List<String> = listOf("多端同步/apps"),
    val loading: Boolean = false,
    val loaded: Boolean = false,
    val error: String = "",
    val comparisons: List<AppVersionComparison> = emptyList(),
    val allVersions: List<CatalogRelease> = emptyList(),
    val problems: List<CatalogProblem> = emptyList(),
    val completedDirectories: Int = 0,
    val totalDirectories: Int = 0,
    val checkedAt: Long = 0,
    val privateDataPackages: Set<String> = emptySet(),
)

data class ArchivedFilesState(
    val loading: Boolean = false,
    val loaded: Boolean = false,
    val files: List<ArchivedFile> = emptyList(),
    val error: String = "",
    val problems: Int = 0,
    val checkedAt: Long = 0,
)

data class RemoteDirectoriesState(
    val path: String = "/",
    val loading: Boolean = false,
    val loaded: Boolean = false,
    val error: String = "",
    val directories: List<RemoteEntry> = emptyList(),
)

data class LocalDirectoriesState(val path: String = "", val loading: Boolean = false, val error: String = "", val directories: List<LocalDirectory> = emptyList())

data class ConfigurationBackupState(val busy: Boolean = false, val importNeedsPassword: Boolean = false,
    val preview: ConfigurationImportPreview? = null, val error: String = "", val result: String = "")

data class ApkDownloadState(val ready: Boolean = false, val active: Boolean = false, val packageName: String = "",
    val sha256: String = "", val fileName: String = "", val status: String = "", val error: String = "", val savedUri: String = "",
    val install: String = "", val progressDone: Long = 0, val progressTotal: Long = 0)

data class AppUpdateState(val checking: Boolean = false, val latest: String = "", val url: String = "", val name: String = "",
    val upToDate: Boolean = false, val error: String = "")

data class PendingInstallRequest(
    val uri: Uri,
    val fileName: String,
    val savedLabel: String = "",
    val id: Long = System.nanoTime(),
)

internal fun buildApkInstallIntent(uri: Uri, name: String, fromActivity: Boolean): Intent = Intent(Intent.ACTION_VIEW).apply {
    setDataAndType(uri, "application/vnd.android.package-archive")
    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    if (!fromActivity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    clipData = ClipData.newRawUri(name, uri)
}

private const val UPDATE_CHANNEL_ID = "app-update"
private const val UPDATE_READY_NOTIFICATION_ID = 7002

data class BackupApk(val path: String, val packageName: String, val label: String, val versionName: String, val versionCode: Long, val size: Long, val ruleName: String)

data class FileDownloadState(
    val active: Boolean = false,
    val status: String = "",
    val error: String = "",
    val done: Long = 0,
    val total: Long = 0,
    val savedPath: String = "",
    val fileName: String = "",
    val bytesPerSecond: Double = 0.0,
)

data class PrivateDataState(
    val packageName: String = "",
    val loading: Boolean = false,
    val loaded: Boolean = false,
    val busy: Boolean = false,
    val error: String = "",
    val backups: List<RemotePrivateDataBackup> = emptyList(),
    val problems: List<CatalogProblem> = emptyList(),
    val stale: Boolean = false,
)

private const val PRIVATE_DATA_FRESH_MILLIS = 45_000L
private data class PrivateDataQuery(val connection: String, val rule: AppRule)
private data class PrivateDataSnapshot(val result: PrivateDataCatalogResult, val checkedAt: Long)

private fun sanitizeFileName(name: String): String =
    name.trim().map { if (it.isISOControl() || it in "/\\<>:\"|?*") '_' else it }.joinToString("")
        .trim().trimEnd('.', ' ').take(120).ifBlank { "文件" }

private fun compareVersion(a: String, b: String): Int {
    fun parts(s: String) = s.split('.', '-', '+', '_').mapNotNull { it.toIntOrNull() }
    val pa = parts(a); val pb = parts(b)
    val n = maxOf(pa.size, pb.size)
    for (i in 0 until n) {
        val x = pa.getOrElse(i) { 0 }; val y = pb.getOrElse(i) { 0 }
        if (x != y) return x.compareTo(y)
    }
    return 0
}

internal fun apkDownloadState(info: WorkInfo): ApkDownloadState {
    fun tag(prefix: String) = info.tags.firstOrNull { it.startsWith(prefix) }?.removePrefix(prefix).orEmpty()
    val active = !info.state.isFinished
    return ApkDownloadState(ready = true, active = active, packageName = tag(ApkDownloadWorker.PACKAGE_TAG),
        sha256 = tag(ApkDownloadWorker.SHA_TAG), fileName = info.outputData.getString(ApkDownloadWorker.FILE_NAME).orEmpty().ifBlank { tag(ApkDownloadWorker.NAME_TAG) },
        status = when (info.state) {
            WorkInfo.State.SUCCEEDED -> "下载完成，校验通过"
            WorkInfo.State.FAILED -> "下载失败"
            WorkInfo.State.CANCELLED -> "下载已取消"
            WorkInfo.State.RUNNING -> "正在下载或等待当前同步任务"
            else -> "等待网络或当前同步任务完成"
        }, error = info.outputData.getString(ApkDownloadWorker.ERROR).orEmpty(), savedUri = info.outputData.getString(ApkDownloadWorker.SAVED_URI).orEmpty(),
        install = info.outputData.getString(ApkDownloadWorker.INSTALL).orEmpty(),
        progressDone = info.progress.getLong(ApkDownloadWorker.PROGRESS_DONE, 0L),
        progressTotal = info.progress.getLong(ApkDownloadWorker.PROGRESS_TOTAL, 0L))
}

@Serializable
private data class VersionsCache(
    val key: String,
    val savedAt: Long,
    val versions: List<CatalogRelease>,
    val records: Map<String, CachedReleaseRecord> = emptyMap(),
)

@Serializable
private data class CachedArchived(val directory: String, val record: ArchiveRecord)

@Serializable
private data class ArchivedCache(val key: String, val savedAt: Long, val files: List<CachedArchived>)

class SyncViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application as SyncApplication
    private val dao = app.database.dao()
    private val applications = InstalledAppsRepository(app)
    private val backupStorage = BackupStorage(app)
    private val configurationStore = ConfigurationBackupStore(app)
    private val mutableConfigurationBackup = MutableStateFlow(ConfigurationBackupState())
    val configurationBackup = mutableConfigurationBackup.asStateFlow()
    private var pendingConfigurationExport: ByteArray? = null
    private var pendingConfigurationImport: ByteArray? = null
    private var preparedConfiguration: PreparedConfiguration? = null
    private val mutableApkDownloads = MutableStateFlow<Map<String, ApkDownloadState>>(emptyMap())
    val apkDownloads = mutableApkDownloads.asStateFlow()
    private val mutableAppUpdate = MutableStateFlow(AppUpdateState())
    val appUpdate = mutableAppUpdate.asStateFlow()
    private val mutableUpdatePrompt = MutableStateFlow<AppUpdateState?>(null)
    val updatePrompt = mutableUpdatePrompt.asStateFlow()
    private val mutablePendingInstall = MutableStateFlow<PendingInstallRequest?>(null)
    val pendingInstall = mutablePendingInstall.asStateFlow()
    @Volatile private var appInForeground: Boolean = false

    fun setAppForeground(foreground: Boolean) {
        appInForeground = foreground
    }

    fun requestInstall(uri: Uri, fileName: String, savedLabel: String = "") {
        mutablePendingInstall.value = PendingInstallRequest(uri = uri, fileName = fileName, savedLabel = savedLabel)
    }

    fun consumePendingInstall(id: Long) {
        if (mutablePendingInstall.value?.id == id) mutablePendingInstall.value = null
        val manager = app.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        runCatching { manager?.cancel(UPDATE_READY_NOTIFICATION_ID) }
    }

    private val mutableShizuku = MutableStateFlow(ShizukuStatus.NOT_RUNNING)
    val shizuku = mutableShizuku.asStateFlow()

    fun refreshShizuku() {
        mutableShizuku.value = ShizukuInstaller.status()
    }

    fun requestShizukuPermission() {
        val current = ShizukuInstaller.status()
        mutableShizuku.value = current
        when (current) {
            ShizukuStatus.AUTHORIZED -> toast("Shizuku 已授权，可免 Root 自动静默安装")
            ShizukuStatus.NEED_PERMISSION -> {
                if (!ShizukuInstaller.requestPermission()) toast("无法拉起 Shizuku 授权弹窗")
            }
            ShizukuStatus.NOT_RUNNING -> toast("未检测到运行中的 Shizuku 服务，请先启动 Shizuku")
        }
    }

    fun savePrivateDataPassword(password: String?) = action {
        withContext(Dispatchers.IO) { app.settings.savePrivateDataPassword(password?.trim()) }
        toast(if (password.isNullOrBlank()) "已关闭私有目录备份加密" else "已保存私有目录加密密码（KeyStore 保护）")
    }

    fun notifyInstallHint(text: String) {
        notify(text)
        toast(text)
    }

    /** Silent version check when the app opens; shows a prompt only for a newer, not-yet-ignored version. */
    fun checkUpdateOnLaunch() {
        viewModelScope.launch {
            val info = runCatching { fetchLatestRelease() }.getOrNull() ?: return@launch
            info.winningProxy?.let { preferredUpdateProxy = it }
            val tagVer = info.tag.removePrefix("v").removePrefix("V").trim()
            val current = runCatching { app.packageManager.getPackageInfo(app.packageName, 0).versionName }.getOrNull().orEmpty()
            if (compareVersion(tagVer, current) <= 0) return@launch
            if (tagVer == app.settings.ignoredUpdateVersion()) return@launch
            if (info.apkUrl == null) return@launch
            val state = AppUpdateState(latest = tagVer, url = info.apkUrl, name = info.apkName.orEmpty())
            mutableAppUpdate.value = state
            mutableUpdatePrompt.value = state
        }
    }

    fun ignoreUpdate(version: String) {
        app.settings.setIgnoredUpdateVersion(version)
        mutableUpdatePrompt.value = null
    }

    fun dismissUpdatePrompt() { mutableUpdatePrompt.value = null }
    private var apkObserver: Job? = null
    private var pendingApk: CatalogRelease? = null
    private var pendingApkConnection: String = ""
    val transfer = app.coordinator.transfer
    val appsTransfer = app.coordinator.appsTransfer
    val backupsTransfer = app.coordinator.backupsTransfer
    private val mutableFileAccess = MutableStateFlow(hasDeviceFileAccess(app))
    private val mutableLocalNetworkAccess = MutableStateFlow(hasLocalNetworkAccess(app))
    val localNetworkAccess = mutableLocalNetworkAccess.asStateFlow()
    fun refreshLocalNetworkAccess() {
        val before = mutableLocalNetworkAccess.value
        mutableLocalNetworkAccess.value = hasLocalNetworkAccess(app)
        if (!before && mutableLocalNetworkAccess.value && versionsRequested) loadRemoteVersions(force = true)
    }
    val fileAccess = mutableFileAccess.asStateFlow()
    private val mutableLocalDirectories = MutableStateFlow(LocalDirectoriesState())
    val localDirectories = mutableLocalDirectories.asStateFlow()
    private var localJob: Job? = null
    @Volatile private var localGeneration = 0L

    fun refreshFileAccess() {
        mutableFileAccess.value = hasDeviceFileAccess(app)
        if (mutableFileAccess.value) runCatching { ManagedStorage.ensure(app) }
    }
    fun browseLocalDirectories(path: String = "") {
        localJob?.cancel()
        val generation = ++localGeneration
        mutableLocalDirectories.value = LocalDirectoriesState(path, loading = true)
        localJob = viewModelScope.launch {
            try {
                val directories = runInterruptible(Dispatchers.IO) { backupStorage.browse(path) }
                if (generation == localGeneration) mutableLocalDirectories.value = LocalDirectoriesState(path, directories = directories)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (exception: Exception) { if (generation == localGeneration) mutableLocalDirectories.value = LocalDirectoriesState(path,
                error = exception.message?.take(250) ?: "目录读取失败，请检查权限") }
        }
    }
    fun cancelLocalBrowse() { localGeneration++; localJob?.cancel(); mutableLocalDirectories.value = LocalDirectoriesState() }
    fun localDirectoryParent(path: String): String = if (backupStorage.roots().any { it.path == path }) "" else File(path).parent.orEmpty()
    fun checkBackupDirectory(uri: String, cleanup: Boolean, selected: (BackupDirectoryInfo) -> Unit) = action {
        val info = runInterruptible(Dispatchers.IO) { backupStorage.inspect(uri, cleanup) }
        toast("目录可读取：${info.files} 个文件，${info.directories} 个子目录")
        selected(info)
    }
    private val mutableApps = MutableStateFlow<List<InstalledApp>>(emptyList())
    val installedApps = mutableApps.asStateFlow()
    private val mutableAppsLoading = MutableStateFlow(false)
    val appsLoading = mutableAppsLoading.asStateFlow()
    private val mutableAppsError = MutableStateFlow("")
    val appsError = mutableAppsError.asStateFlow()
    private var appsJob: Job? = null
    val settings = app.settings.state
    val defaultAppRule = app.settings.defaultAppRuleState
    private val mutablePrivateData = MutableStateFlow(PrivateDataState())
    val privateData = mutablePrivateData.asStateFlow()
    private var privateDataJob: Job? = null
    private var privateDataPrefetchJob: Job? = null
    private var privateDataQuery: PrivateDataQuery? = null
    private val privateDataSnapshots = LinkedHashMap<PrivateDataQuery, PrivateDataSnapshot>(16, 0.75f, true)
    @Volatile private var privateDataGeneration = 0L
    val logs = dao.observeLogs().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())
    val transfers = dao.observeTransfers().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())
    val rules = dao.observeRules().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())
    val status = app.coordinator.status
    private val mutableMessage = MutableStateFlow("")
    val message = mutableMessage.asStateFlow()
    private val mutableRoot = MutableStateFlow("尚未检查")
    val rootStatus = mutableRoot.asStateFlow()
    // Version records live under the software upload directory; scanning the backup directory as well
    // multiplied requests (and latency / rate limiting) for no added version data.
    private fun versionSources() = listOf(settings.value.softwareUploadPath).distinct()
    private fun versionsCacheFile() = File(app.filesDir, "remote_versions_cache.json")
    private fun versionsCacheKey(connection: Settings = settings.value): String =
        listOf(connection.baseUrl, connection.username, connection.softwareUploadPath).joinToString("\u0000")

    private suspend fun readVersionsCache(key: String): VersionsCache? = withContext(Dispatchers.IO) {
        try {
            val file = listOf(versionsCacheFile(), File(app.cacheDir, "remote_versions_cache.json")).firstOrNull { it.isFile }
                ?: return@withContext null
            SyncJson.decodeFromString<VersionsCache>(file.readText()).takeIf { it.key == key }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { null }
    }

    /** Builds per-app comparisons from a raw release list; shared by the network path and the disk cache. */
    private fun buildComparisons(localApps: List<InstalledApp>, versions: List<CatalogRelease>): List<AppVersionComparison> {
        val byPackage = versions.groupBy { it.release.packageName }
        return localApps.map { local ->
            var identityError = ""
            var current = local
            val signers = if (byPackage.containsKey(local.packageName)) try {
                val info = app.coordinator.packageInfo(local.packageName)
                current = local.copy(versionName = info.versionName.orEmpty(), versionCode = app.coordinator.version(info))
                app.coordinator.signers(info).toSet()
            } catch (_: Exception) { identityError = "无法读取本机软件签名，请刷新重试"; emptySet() } else emptySet()
            compareAppVersions(current, byPackage[local.packageName].orEmpty(), signers, Build.VERSION.SDK_INT,
                Build.SUPPORTED_ABIS.toSet(), identityError)
        }
    }
    private val mutableVersions = MutableStateFlow(RemoteVersionsState(sourcePaths = versionSources()))
    val remoteVersions = mutableVersions.asStateFlow()
    private val mutableArchived = MutableStateFlow(ArchivedFilesState())
    val archivedFiles = mutableArchived.asStateFlow()
    private var archivedJob: Job? = null
    private var archivedGeneration = 0L
    private val mutableFileDownloads = MutableStateFlow<Map<String, FileDownloadState>>(emptyMap())
    val fileDownloads = mutableFileDownloads.asStateFlow()
    private val fileDownloadJobs = mutableMapOf<String, Job>()
    private val mutableAppUpdateTransfer = MutableStateFlow(SyncTransferState(direction = TransferDirection.DOWNLOAD, category = "应用更新"))
    val appUpdateTransfer = mutableAppUpdateTransfer.asStateFlow()
    private var appUpdateJob: Job? = null
    @Volatile private var preferredUpdateProxy: String? = null
    private val updateHttpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .callTimeout(15, TimeUnit.MINUTES)
            .build()
    }
    private val updateCheckClient: OkHttpClient by lazy {
        AppUpdateChecker.newCheckClient(updateHttpClient)
    }

    /**
     * Compensates for Android 8+ blocking static implicit PACKAGE_ADDED/REPLACED broadcasts:
     * detects installed version increases for enabled publish rules when the app resumes.
     */
    fun checkObservedAppVersions() {
        val currentSettings = settings.value
        if (currentSettings.baseUrl.isBlank()) return
        viewModelScope.launch(Dispatchers.IO) {
            val appRules = runCatching {
                dao.rules().filter { it.kind == "app" }
                    .mapNotNull { runCatching { SyncJson.decodeFromString<AppRule>(it.payload) }.getOrNull() }
                    .filter { it.enabled && it.publish }
            }.getOrDefault(emptyList())
            var changed = false
            for (rule in appRules) {
                val installedCode = runCatching {
                    app.coordinator.version(app.coordinator.packageInfo(rule.packageName))
                }.getOrNull() ?: continue
                val previous = app.settings.observedAppVersion(rule.packageName)
                if (previous != null && installedCode > previous) {
                    changed = true
                }
                if (previous == null || installedCode != previous) {
                    app.settings.saveObservedAppVersion(rule.packageName, installedCode)
                }
            }
            if (changed && !appsTransfer.value.active) {
                SyncScheduler.now(app, currentSettings, SyncScope.APPS)
            }
        }
    }

    private val mutableRemoteDeleteMessage = MutableStateFlow("")
    val remoteDeleteMessage = mutableRemoteDeleteMessage.asStateFlow()
    private val mutableRecordsMessage = MutableStateFlow("")
    val recordsMessage = mutableRecordsMessage.asStateFlow()
    fun dismissRecordsMessage() { mutableRecordsMessage.value = "" }
    private val mutableUploadingRules = MutableStateFlow<Set<String>>(emptySet())
    val uploadingRules = mutableUploadingRules.asStateFlow()
    private val mutableBackupApks = MutableStateFlow<List<BackupApk>>(emptyList())
    val backupApks = mutableBackupApks.asStateFlow()
    private var backupApkJob: Job? = null
    private val appsQueued = MutableStateFlow(false)
    private val backupsQueued = MutableStateFlow(false)
    private val queuedCancelling = MutableStateFlow<Set<SyncScope>>(emptySet())
    val appsTask = combine(appsTransfer, appsQueued, queuedCancelling) { transfer, waiting, cancelling ->
        visibleSyncTask(SyncScope.APPS, transfer, waiting, SyncScope.APPS in cancelling)
    }.stateIn(viewModelScope, SharingStarted.Eagerly, visibleSyncTask(SyncScope.APPS, appsTransfer.value, false, false))
    val backupsTask = combine(backupsTransfer, backupsQueued, queuedCancelling) { transfer, waiting, cancelling ->
        visibleSyncTask(SyncScope.BACKUPS, transfer, waiting, SyncScope.BACKUPS in cancelling)
    }.stateIn(viewModelScope, SharingStarted.Eagerly, visibleSyncTask(SyncScope.BACKUPS, backupsTransfer.value, false, false))
    private var versionsJob: Job? = null
    private var versionRefreshPending = false
    private var lastVersionsCache: VersionsCache? = null
    private var versionsRequested = false
    @Volatile private var versionsGeneration = 0L
    private val mutableDirectories = MutableStateFlow(RemoteDirectoriesState())
    val remoteDirectories = mutableDirectories.asStateFlow()
    private var directoriesJob: Job? = null
    @Volatile private var directoriesGeneration = 0L

    init {
        viewModelScope.launch {
            fun connectionKey(value: Settings) = listOf(value.baseUrl, value.username, value.allowHttp.toString(), value.softwareUploadPath,
                value.fileUploadPath, value.sshEnabled.toString(), value.hasSshTunnel.toString())
            var connection = connectionKey(settings.value)
            settings.map(::connectionKey).distinctUntilChanged().collect {
                if (it != connection) clearRemoteVersions()
                connection = it
            }
        }
        viewModelScope.launch {
            var wasActive = appsTransfer.value.active && !appsTransfer.value.manualDownload
            appsTransfer.map { it.active && !it.manualDownload }.distinctUntilChanged().collect { active ->
                if (wasActive && !active) {
                    if (appsTransfer.value.cancelling) toast("已取消当前软件任务")
                    else if (versionsRequested) loadRemoteVersions(force = true, silent = true)
                }
                wasActive = active
            }
        }
        viewModelScope.launch {
            var wasActive = backupsTransfer.value.active
            backupsTransfer.map { it.active }.distinctUntilChanged().collect { active ->
                if (wasActive && !active) {
                    if (backupsTransfer.value.cancelling) toast("已取消当前文件备份任务")
                    else if (settings.value.baseUrl.isNotBlank()) loadArchivedFiles(force = true, silent = true)
                }
                wasActive = active
            }
        }
        observeCheckQueue(SyncScheduler.MANUAL_APPS, appsQueued)
        observeCheckQueue(SyncScheduler.MANUAL_BACKUPS, backupsQueued)
        // Keep backup-folder APK list in sync with rule changes (avoid stale entries from old folders).
        viewModelScope.launch { dao.observeRules().collect { runCatching { scanBackupApks(force = true) } } }
        // The software page loads its version cache as part of the on-demand scan.
        if (settings.value.baseUrl.isNotBlank()) showCachedArchivedFiles()
    }

    private fun observeCheckQueue(name: String, pending: MutableStateFlow<Boolean>) = viewModelScope.launch {
        try {
            WorkManager.getInstance(app).getWorkInfosForUniqueWorkFlow(name).collect { infos ->
                pending.value = infos.any { !it.state.isFinished }
            }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { pending.value = false }
    }

    private fun sameMountPrefix(path: String, referenceRoot: String): Boolean {
        val ref = runCatching { normalizeRemoteDirectory(referenceRoot) }.getOrNull() ?: return true
        if (ref == "/") return true
        val target = runCatching { normalizeRemoteDirectory(path) }.getOrNull() ?: return false
        return target.substringBefore('/') == ref.substringBefore('/')
    }

    private fun clearRemoteVersions() {
        versionsGeneration++
        versionsJob?.cancel()
        versionsJob = null
        versionRefreshPending = false
        lastVersionsCache = null
        mutableVersions.value = RemoteVersionsState(sourcePaths = versionSources())
        archivedGeneration++
        archivedJob?.cancel()
        mutableArchived.value = ArchivedFilesState()
        privateDataGeneration++
        privateDataJob?.cancel()
        privateDataQuery = null
        privateDataSnapshots.clear()
        mutablePrivateData.value = PrivateDataState()
        if (versionsRequested) loadRemoteVersions(force = true, silent = true)
        if (settings.value.baseUrl.isNotBlank()) loadArchivedFiles(force = true, silent = true)
    }

    fun showCachedVersions() {
        if (mutableVersions.value.loaded || versionsJob?.isActive == true) return
        val generation = versionsGeneration
        val key = versionsCacheKey()
        viewModelScope.launch {
            val cache = readVersionsCache(key) ?: return@launch
            val comps = try { runInterruptible(Dispatchers.IO) { buildComparisons(applications.read(), cache.versions) } }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { return@launch }
            if (generation != versionsGeneration || key != versionsCacheKey() || mutableVersions.value.loaded) return@launch
            lastVersionsCache = cache
            mutableVersions.value = mutableVersions.value.copy(loaded = true, comparisons = comps,
                allVersions = cache.versions, checkedAt = cache.savedAt)
        }
    }

    fun showCachedArchivedFiles() {
        if (mutableArchived.value.loaded) return
        viewModelScope.launch {
            runCatching {
                val connection = settings.value
                val expectedKey = listOf(connection.baseUrl, connection.username, connection.fileUploadPath).joinToString("\u0000")
                val f = listOf(File(app.filesDir, "archived_files_cache.json"), File(app.cacheDir, "archived_files_cache.json")).firstOrNull { it.isFile } ?: return@launch
                val cache = SyncJson.decodeFromString<ArchivedCache>(f.readText())
                if (cache.key != expectedKey || cache.files.isEmpty()) return@launch
                mutableArchived.value = ArchivedFilesState(loaded = true, checkedAt = cache.savedAt,
                    files = cache.files.map { ArchivedFile(it.directory, it.record) }.sortedByDescending { it.record.archivedAt })
            }
        }
    }

    fun loadRemoteVersions(force: Boolean = false, silent: Boolean = false) {
        prefetchPrivateDataBackups()
        versionsRequested = true
        val sources = versionSources()
        val connection = settings.value
        val cacheKey = versionsCacheKey(connection)
        if (versionsJob?.isActive == true) {
            // A sync/settings-triggered refresh may need to see data written during this scan.
            // Coalesce those invalidations into one following scan rather than aborting the active one.
            if (force && silent) versionRefreshPending = true
            if (force && !silent) mutableVersions.value = mutableVersions.value.copy(loading = true)
            return
        }
        val freshEnough = mutableVersions.value.checkedAt > 0 && System.currentTimeMillis() - mutableVersions.value.checkedAt < 120_000
        if (!force && mutableVersions.value.sourcePaths == sources && mutableVersions.value.loaded &&
            mutableVersions.value.error.isBlank() && freshEnough) return
        val generation = ++versionsGeneration
        mutableVersions.value = mutableVersions.value.copy(sourcePaths = sources, loading = !silent || !mutableVersions.value.loaded,
            error = "", completedDirectories = 0, totalDirectories = 0)
        versionsJob = viewModelScope.launch {
            try {
                require(connection.baseUrl.isNotBlank()) { "请先配置 OpenList 连接，再读取远端版本" }
                val roots = sources.map(::normalizeRemoteDirectory)
                val localApps = runInterruptible(Dispatchers.IO) { applications.read() }
                require(localApps.any { it.packageName != app.packageName }) { "未读取到本机应用，请允许获取已安装应用信息后刷新" }
                mutableApps.value = localApps
                // Display the last good result while checking the current directory listings.
                val cache = lastVersionsCache?.takeIf { it.key == cacheKey } ?: readVersionsCache(cacheKey)
                if (!mutableVersions.value.loaded && cache != null) {
                    val comparisons = runInterruptible(Dispatchers.IO) { buildComparisons(localApps, cache.versions) }
                    if (generation == versionsGeneration) mutableVersions.value = mutableVersions.value.copy(
                        sourcePaths = roots, loaded = true, comparisons = comparisons, allVersions = cache.versions, checkedAt = cache.savedAt)
                }
                val (rulePaths, directoryOwners) = withContext(Dispatchers.IO) {
                    val owners = linkedMapOf<String, String>()
                    dao.rules().filter { it.kind == "app" }.forEach { entity ->
                        runCatching {
                            val rule = SyncJson.decodeFromString<AppRule>(entity.payload)
                            val current = appUploadPath(rule, connection.softwareUploadPath)
                            val extras = (listOf(rule.remotePath) + rule.legacyRemotePaths)
                                .filter { p -> p.isNotBlank() && (!rule.followUploadPath || sameMountPrefix(p, connection.softwareUploadPath)) }
                            (listOf(current) + extras).filter(String::isNotBlank).forEach { path ->
                                owners[runCatching { normalizeRemoteDirectory(path) }.getOrDefault(path)] = rule.packageName
                            }
                        }
                    }
                    owners.keys.toList() to owners
                }
                val fetched = withTimeoutOrNull(70_000) { runInterruptible(Dispatchers.IO) {
                    val credentials = app.settings.connectionSnapshot()
                    check(apkConnectionKey(credentials.settings) == apkConnectionKey(connection)) { "连接已变化，请重新读取版本" }
                    check(!needsLocalNetwork(connection) || hasLocalNetworkAccess(app)) { "请在设置中允许局域网访问，再读取版本" }
                    val tunnel = if (connection.sshEnabled && !isSftpUrl(connection.baseUrl)) SshOpenListTunnel.open(checkNotNull(credentials.tunnel), connection.baseUrl) else null
                    try {
                        openCloudGateway(tunnel?.davUrl ?: connection.baseUrl, connection.username, credentials.password,
                            tunnel != null || connection.allowHttp, secureTunnel = tunnel != null).use { cloud ->
                            val catalog = RemoteVersionCatalog(cloud, parallelism = 4, verifyApkExists = true,
                                previousRecords = cache?.records.orEmpty()).readSources(roots, rulePaths) { done, total ->
                                if (generation == versionsGeneration) mutableVersions.update { it.copy(completedDirectories = done, totalDirectories = total) }
                            }
                            catalog to buildComparisons(localApps, catalog.versions)
                        }
                    } finally { tunnel?.close() }
                } }
                if (generation != versionsGeneration) return@launch
                if (fetched == null) {
                    mutableVersions.value = mutableVersions.value.copy(loading = false, error = "读取超时（网络较慢），请稍后刷新重试")
                    return@launch
                }
                val (catalog, comparisons) = fetched
                val failure = catalog.problems.firstOrNull { !it.missingApk }
                if (catalog.versions.isEmpty() && failure != null) {
                    val reason = failure.message
                    mutableVersions.value = mutableVersions.value.copy(loading = false, problems = catalog.problems,
                        error = (if (mutableVersions.value.loaded) "远端读取失败，显示上次结果：" else "远端读取失败：") + reason)
                    return@launch
                }
                val checkedAt = System.currentTimeMillis()
                val snapshot = VersionsCache(cacheKey, checkedAt, catalog.versions, catalog.recordCache)
                if (failure == null) {
                    lastVersionsCache = snapshot
                    try {
                        withContext(Dispatchers.IO) { versionsCacheFile().writeText(SyncJson.encodeToString(snapshot)) }
                    } catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) { /* A cache write failure should not hide the completed scan. */ }
                } else if (catalog.recordCache.isNotEmpty()) {
                    // Reuse validated records from reachable directories without persisting a partial display snapshot.
                    lastVersionsCache = cache?.copy(records = catalog.recordCache) ?: snapshot
                }
                val privateDataPackages = catalog.privateDataDirectories.mapNotNull { directory ->
                    directoryOwners[runCatching { normalizeRemoteDirectory(directory) }.getOrDefault(directory)]
                }.toSet()
                if (generation == versionsGeneration) mutableVersions.value = RemoteVersionsState(sourcePaths = roots,
                    loaded = true, comparisons = comparisons, allVersions = catalog.versions, problems = catalog.problems,
                    completedDirectories = catalog.directoryCount, totalDirectories = catalog.directoryCount, checkedAt = checkedAt,
                    privateDataPackages = privateDataPackages)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (exception: Exception) {
                if (generation == versionsGeneration) mutableVersions.value = mutableVersions.value.copy(loading = false,
                    error = exception.message?.take(250) ?: "版本读取失败，请刷新重试")
            } finally {
                if (generation == versionsGeneration) {
                    versionsJob = null
                    if (versionRefreshPending) {
                        versionRefreshPending = false
                        loadRemoteVersions(force = true, silent = true)
                    }
                }
            }
        }
    }

    fun loadArchivedFiles(force: Boolean = false, silent: Boolean = false) {
        prefetchPrivateDataBackups()
        if (!force && archivedJob?.isActive == true) return
        if (!force && mutableArchived.value.loaded && mutableArchived.value.error.isBlank() &&
            mutableArchived.value.checkedAt > 0 && System.currentTimeMillis() - mutableArchived.value.checkedAt < 120_000) return
        val generation = ++archivedGeneration
        archivedJob?.cancel()
        val connection = settings.value
        val cacheKey = listOf(connection.baseUrl, connection.username, connection.fileUploadPath).joinToString("\u0000")
        mutableArchived.value = mutableArchived.value.copy(loading = !silent, error = "")
        archivedJob = viewModelScope.launch {
            // Cache-first: show last result instantly, then refresh from the network in the background.
            if (!mutableArchived.value.loaded) {
                runCatching {
                    val file = listOf(File(app.filesDir, "archived_files_cache.json"), File(app.cacheDir, "archived_files_cache.json")).firstOrNull { it.isFile }
                    if (file != null) {
                        val cache = SyncJson.decodeFromString<ArchivedCache>(file.readText())
                        if (cache.key == cacheKey && cache.files.isNotEmpty()) {
                            mutableArchived.value = ArchivedFilesState(loaded = true, checkedAt = cache.savedAt,
                                files = cache.files.map { ArchivedFile(it.directory, it.record) }.sortedByDescending { it.record.archivedAt })
                        }
                    }
                }
            }
            try {
                require(connection.baseUrl.isNotBlank()) { "请先配置 OpenList 连接" }
                val rules = withContext(Dispatchers.IO) {
                    dao.rules().filter { it.kind == "backup" }.mapNotNull { runCatching { SyncJson.decodeFromString<BackupRule>(it.payload) }.getOrNull() }
                }
                val roots = (rules.map { backupUploadPath(it, connection.fileUploadPath) } + connection.fileUploadPath)
                    .filter { it.isNotBlank() }.distinct()
                val result = withTimeoutOrNull(70_000) { runInterruptible(Dispatchers.IO) {
                    val credentials = app.settings.connectionSnapshot()
                    check(apkConnectionKey(credentials.settings) == apkConnectionKey(connection)) { "连接已变化，请重新读取" }
                    check(!needsLocalNetwork(connection) || hasLocalNetworkAccess(app)) { "请在设置中允许局域网访问后重试" }
                    val tunnel = if (connection.sshEnabled && !isSftpUrl(connection.baseUrl)) SshOpenListTunnel.open(checkNotNull(credentials.tunnel), connection.baseUrl) else null
                    try {
                        openCloudGateway(tunnel?.davUrl ?: connection.baseUrl, connection.username, credentials.password,
                            tunnel != null || connection.allowHttp, secureTunnel = tunnel != null).use { cloud ->
                            RemoteArchiveCatalog(cloud, parallelism = 5).read(roots)
                        }
                    } finally { tunnel?.close() }
                } }
                if (result == null) {
                    mutableArchived.value = mutableArchived.value.copy(loading = false, error = "读取超时（网络较慢），请稍后刷新重试")
                    return@launch
                }
                val files = result.first.sortedByDescending { it.record.archivedAt }
                mutableArchived.value = ArchivedFilesState(loaded = true, files = files, problems = result.second.size, checkedAt = System.currentTimeMillis())
                runCatching {
                    withContext(Dispatchers.IO) {
                        File(app.filesDir, "archived_files_cache.json").writeText(
                            SyncJson.encodeToString(ArchivedCache(cacheKey, System.currentTimeMillis(), files.map { CachedArchived(it.directory, it.record) })))
                    }
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (exception: Exception) {
                if (generation != archivedGeneration || !isActive) return@launch
                if (exception is java.io.InterruptedIOException && exception.message == "任务已取消") return@launch
                mutableArchived.value = mutableArchived.value.copy(loading = false, error = exception.message?.take(250) ?: "读取失败")
            }
        }
    }

    fun scanBackupApks(force: Boolean = false) {
        if (backupApkJob?.isActive == true) { if (!force) return; backupApkJob?.cancel() }
        if (force) mutableBackupApks.value = emptyList()
        backupApkJob = viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                val out = mutableListOf<BackupApk>()
                val rules = dao.rules().filter { it.kind == "backup" }
                    .mapNotNull { runCatching { SyncJson.decodeFromString<BackupRule>(it.payload) }.getOrNull() }
                    .filter { it.enabled }
                val pm = app.packageManager
                for (rule in rules) {
                    val uri = rule.sourceTreeUri
                    if (!uri.startsWith("file://")) continue
                    val root = runCatching { File(java.net.URI(uri)) }.getOrNull() ?: continue
                    if (!root.isDirectory) continue
                    val stack = ArrayDeque<File>(); stack.add(root)
                    var scanned = 0
                    while (stack.isNotEmpty() && out.size < 800 && scanned < 8000) {
                        val dir = stack.removeFirst()
                        val children = runCatching { dir.listFiles() }.getOrNull() ?: continue
                        for (f in children) {
                            scanned++
                            if (f.isDirectory) { if (!f.name.startsWith(".")) stack.add(f) }
                            else if (f.name.endsWith(".apk", ignoreCase = true)) {
                                val ai = runCatching { pm.getPackageArchiveInfo(f.absolutePath, PackageManager.GET_ACTIVITIES) }.getOrNull() ?: continue
                                val appInfo = ai.applicationInfo
                                appInfo?.sourceDir = f.absolutePath
                                appInfo?.publicSourceDir = f.absolutePath
                                val label = runCatching { appInfo?.loadLabel(pm)?.toString() }.getOrNull().orEmpty().ifBlank { f.name }
                                @Suppress("DEPRECATION")
                                val vc = if (Build.VERSION.SDK_INT >= 28) ai.longVersionCode else ai.versionCode.toLong()
                                out.add(BackupApk(f.absolutePath, ai.packageName, label, ai.versionName.orEmpty(), vc, f.length(), rule.name))
                            }
                        }
                    }
                }
                out.distinctBy { it.path }
            }
            mutableBackupApks.value = result
        }
    }

    fun uploadBackupApk(apk: BackupApk) = action {
        withContext(Dispatchers.IO) { app.coordinator.publishApkFile(apk.path) }
        notify("已上传到软件目录：${apk.label}")
        loadRemoteVersions(force = true, silent = true)
    }

    fun installLocalApk(path: String) = action {
        val file = File(path)
        if (!file.isFile) { toast("安装包已删除"); return@action }
        try {
            val target = prepareInstallUri(Uri.fromFile(file), file.name)
            requestInstall(target, file.name)
            toast("正在打开系统安装器…")
        } catch (e: Exception) { toast("无法打开安装器：${e.message ?: ""}") }
    }

    fun installApksBundle(path: String) = action {
        val uri = runCatching { Uri.parse(path) }.getOrNull()
        var copiedBundle: File? = null
        val file = when {
            uri?.scheme == "content" -> File(app.cacheDir, "bundle-${System.currentTimeMillis()}.apks").also { target ->
                copiedBundle = target
                runCatching { app.contentResolver.openInputStream(uri) }.getOrNull()?.use { input -> target.outputStream().use { input.copyTo(it) } }
            }
            else -> uri?.path?.let(::File) ?: File(path)
        }
        if (!file.isFile) {
            copiedBundle?.delete()
            app.coordinator.log("安装分包", "失败", "安装包已删除或无法读取：$path", level = "error")
            toast("安装包已删除或无法读取"); return@action
        }
        app.coordinator.log("安装分包", "开始", file.name)
        app.getSharedPreferences("installer", android.content.Context.MODE_PRIVATE).edit().putString("pending_apks", file.absolutePath).apply()
        var installedByRoot = false
        var extractDir: File? = null
        try {
            withContext(Dispatchers.IO) {
                val dir = File(app.cacheDir, "apks-install-${System.currentTimeMillis()}").apply { mkdirs() }
                extractDir = dir
                java.util.zip.ZipFile(file).use { zip ->
                    zip.entries().asSequence().filter { !it.isDirectory && it.name.endsWith(".apk", true) }.forEach { entry ->
                        val target = File(dir, sanitizeFileName(entry.name.substringAfterLast('/')))
                        zip.getInputStream(entry).use { input -> target.outputStream().use { output -> input.copyTo(output) } }
                    }
                }
                val apks = dir.listFiles { f -> f.isFile && f.name.endsWith(".apk", true) }.orEmpty()
                check(apks.isNotEmpty()) { ".apks 中没有 APK 文件" }
                val sortedApks = apks.sortedBy { if (it.name.equals("base.apk", true)) 0 else 1 }
                val silentChannel = SilentInstaller.checkChannel()
                if (silentChannel != SilentInstallChannel.NONE) {
                    val channelName = if (silentChannel == SilentInstallChannel.SHIZUKU) "Shizuku" else "Root"
                    installedByRoot = runCatching {
                        SilentInstaller.installMultiple(sortedApks)
                    }.onFailure {
                        app.coordinator.log("安装分包", "$channelName 安装失败", it.message ?: "未知错误", level = "error")
                    }.isSuccess
                    if (installedByRoot) app.coordinator.log("安装分包", "成功", ".apks 已通过 $channelName 静默安装", level = "success")
                }
                if (!installedByRoot) {
                    val installer = app.packageManager.packageInstaller
                    if (Build.VERSION.SDK_INT >= 26 && !app.packageManager.canRequestPackageInstalls()) {
                        app.startActivity(android.content.Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                            android.net.Uri.parse("package:${app.packageName}")).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
                        throw IllegalStateException("请先允许「安装未知应用」，再返回重试")
                    }
                    val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
                    if (Build.VERSION.SDK_INT >= 31) {
                        params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_REQUIRED)
                        params.setInstallReason(android.content.pm.PackageManager.INSTALL_REASON_USER)
                    }
                    val sessionId = installer.createSession(params)
                    installer.openSession(sessionId).use { session ->
                        apks.forEach { apk ->
                            session.openWrite(apk.name, 0, apk.length()).use { out ->
                                apk.inputStream().use { input -> input.copyTo(out) }
                                session.fsync(out)
                            }
                        }
                        val result = android.content.Intent(app, dev.multisync.app.sync.ApkInstallReceiver::class.java)
                            .setAction(dev.multisync.app.sync.ApkInstallReceiver.ACTION)
                        val pending = android.app.PendingIntent.getBroadcast(app, sessionId, result,
                            android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_MUTABLE)
                        session.commit(pending.intentSender)
                    }
                }
            }
            if (installedByRoot) toast("已通过 Root 安装完成")
            else {
                app.coordinator.log("安装分包", "已提交", "已提交给系统安装器，等待确认")
                toast("正在打开系统安装器…")
            }
        } catch (e: Exception) {
            app.coordinator.log("安装分包", "失败", "${e.javaClass.simpleName}: ${e.message ?: ""}", level = "error")
            toast("无法打开安装器：${e.message ?: "未知错误"}")
        } finally {
            extractDir?.deleteRecursively()
            copiedBundle?.delete()
        }
    }

    fun deleteRemoteReleases(records: List<CatalogRelease>) = action {
        if (records.isEmpty()) { toast("没有选中的版本"); return@action }
        mutableRemoteDeleteMessage.value = "正在删除 ${records.size} 个远端版本…"
        try {
            val count = withContext(Dispatchers.IO) {
                app.coordinator.deleteRemoteReleases(records) { message -> mutableRemoteDeleteMessage.value = message }
            }
            // Drop the deleted releases locally first so the details page updates immediately.
            val removed = records.toSet()
            val remaining = mutableVersions.value.allVersions.filterNot { it in removed }
            val comparisons = if (mutableApps.value.isEmpty()) mutableVersions.value.comparisons
                else withContext(Dispatchers.IO) { buildComparisons(mutableApps.value, remaining) }
            mutableVersions.value = mutableVersions.value.copy(allVersions = remaining, comparisons = comparisons,
                checkedAt = System.currentTimeMillis())
            mutableRemoteDeleteMessage.value = "已删除 $count 个远端文件，正在刷新…"
            loadRemoteVersions(force = true, silent = true)
            toast("已删除远端文件 $count 个")
        } catch (e: Exception) { toast("删除失败：${e.message ?: "未知错误"}") }
        finally { mutableRemoteDeleteMessage.value = "" }
    }

    fun deletePrivateDataBackups(rule: AppRule, backups: List<RemotePrivateDataBackup>) = action {
        if (backups.isEmpty()) { toast("没有选中的备份"); return@action }
        mutableRemoteDeleteMessage.value = "正在删除 ${backups.size} 个私有目录备份…"
        try {
            val paths = backups.flatMap { backup ->
                listOf(backup.record.archivePath, dev.multisync.core.privateDataRecordPath(backup.directory, backup.record.archiveName))
            }
            val count = withContext(Dispatchers.IO) {
                app.coordinator.deleteRemoteFiles(paths) { message -> mutableRemoteDeleteMessage.value = message }
            }
            privateDataSnapshots.remove(PrivateDataQuery(apkConnectionKey(settings.value), rule))
            mutableRemoteDeleteMessage.value = "已删除 $count 个远端文件，正在刷新…"
            loadPrivateDataBackups(rule, force = true)
            toast("已删除远端备份文件 $count 个")
        } catch (e: Exception) { toast("删除失败：${e.message ?: "未知错误"}") }
        finally { mutableRemoteDeleteMessage.value = "" }
    }

    fun downloadSelectedApks(records: List<CatalogRelease>) {
        records.forEach { requestApkDownload(it) { } }
    }

    fun uploadSelectedApks(rules: List<AppRule>) {
        rules.forEach { uploadLocalApk(it) }
    }

    fun deleteArchivedFiles(files: List<ArchivedFile>) = action {
        if (files.isEmpty()) { toast("没有选中的文件"); return@action }
        mutableRemoteDeleteMessage.value = "正在删除 ${files.size} 个备份文件…"
        try {
            val count = withContext(Dispatchers.IO) {
                app.coordinator.deleteArchivedFiles(files) { message -> mutableRemoteDeleteMessage.value = message }
            }
            val removed = files.toSet()
            mutableArchived.value = mutableArchived.value.copy(files = mutableArchived.value.files.filterNot { it in removed },
                checkedAt = System.currentTimeMillis())
            mutableRemoteDeleteMessage.value = "已删除 $count 个远端文件，正在刷新…"
            loadArchivedFiles(force = true, silent = true)
            toast("已删除远端备份文件 $count 个")
        } catch (e: Exception) { toast("删除失败：${e.message ?: "未知错误"}") }
        finally { mutableRemoteDeleteMessage.value = "" }
    }

    fun downloadSelectedFiles(files: List<ArchivedFile>) {
        files.forEach { downloadArchivedFile(it) }
    }

    fun cancelFileDownload(key: String) {
        fileDownloadJobs.remove(key)?.cancel()
        val current = mutableFileDownloads.value[key] ?: return
        mutableFileDownloads.value = mutableFileDownloads.value + (key to current.copy(active = false, status = "已取消", bytesPerSecond = 0.0))
        toast("已取消文件下载")
    }

    fun downloadArchivedFile(file: ArchivedFile) {
        val rec = file.record
        val key = rec.sha256 + "|" + rec.relativePath + "|" + rec.originalName
        if (mutableFileDownloads.value[key]?.active == true) return
        val displayName = (rec.relativePath.ifBlank { rec.originalName }).substringAfterLast('/').ifBlank { rec.originalName.ifBlank { "未命名文件" } }
        fun setState(s: FileDownloadState) { mutableFileDownloads.value = mutableFileDownloads.value + (key to s) }
        setState(FileDownloadState(active = true, status = "下载中", total = rec.size, fileName = displayName))
        val job = viewModelScope.launch {
            try {
                val connection = settings.value
                require(connection.baseUrl.isNotBlank()) { "请先配置 OpenList 连接" }
                val saved = runInterruptible(Dispatchers.IO) {
                    val dir = ManagedStorage.filesDir(app) ?: error("请先在「设置 → 文件访问权限」授权")
                    val relPath = rec.relativePath.ifBlank { rec.originalName }
                    val out = File(dir, relPath.split('/').joinToString("/") { sanitizeFileName(it) }).canonicalFile
                    check(out.path.startsWith(dir.canonicalPath + File.separator)) { "目标下载路径越界" }
                    out.parentFile?.mkdirs()
                    val part = File(out.parentFile, "${out.name}.${UUID.randomUUID()}.part")
                    val credentials = app.settings.connectionSnapshot()
                    check(apkConnectionKey(credentials.settings) == apkConnectionKey(connection)) { "连接已变化，请重新读取" }
                    val tunnel = if (connection.sshEnabled && !isSftpUrl(connection.baseUrl)) SshOpenListTunnel.open(checkNotNull(credentials.tunnel), connection.baseUrl) else null
                    try {
                        openCloudGateway(tunnel?.davUrl ?: connection.baseUrl, connection.username, credentials.password,
                            tunnel != null || connection.allowHttp, secureTunnel = tunnel != null,
                            onTransfer = { p -> setState(FileDownloadState(active = true, status = "下载中", done = p.bytes, total = p.totalBytes ?: rec.size, fileName = displayName, bytesPerSecond = p.bytesPerSecond)) }).use { cloud ->
                            val rel = rec.relativePath.ifBlank { rec.originalName }
                            val candidates = listOfNotNull(
                                remoteChildPath(file.directory, "objects/${rec.sha256.take(2)}/${rec.sha256}/blob"),
                                remoteChildPath(file.directory, rel),
                                remoteChildPath(file.directory, "packages/${rec.sha256}.apk"),
                                rec.objectPath.takeIf { it.isNotBlank() },
                            ).distinct()
                            var input: java.io.InputStream? = null
                            var lastErr: Exception? = null
                            for (candidate in candidates) {
                                try { input = cloud.open(candidate); break }
                                catch (e: java.io.InterruptedIOException) { throw e }
                                catch (e: Exception) {
                                    lastErr = e
                                    val msg = e.message ?: ""
                                    if (msg.contains("HTTP 404") || msg.contains("storage not found", ignoreCase = true) || msg.contains("object not found", ignoreCase = true) || msg.contains("No such file", ignoreCase = true)) continue
                                    else throw e
                                }
                            }
                            if (input == null) throw (lastErr ?: IllegalStateException("远端文件不存在（404）"))
                            val md = java.security.MessageDigest.getInstance("SHA-256")
                            var count = 0L
                            input.use { ins ->
                                part.outputStream().use { output ->
                                    val buffer = ByteArray(128 * 1024)
                                    while (true) {
                                        checkCancellation()
                                        val n = ins.read(buffer)
                                        if (n < 0) break
                                        if (n == 0) continue
                                        md.update(buffer, 0, n); output.write(buffer, 0, n); count += n
                                    }
                                }
                            }
                            val sha = md.digest().joinToString("") { "%02x".format(it) }
                            check(count == rec.size && sha == rec.sha256) { "文件校验失败" }
                            if (out.exists()) out.delete()
                            check(part.renameTo(out)) { "无法保存已校验的文件" }
                            out.absolutePath
                        }
                    } finally {
                        part.delete()
                        tunnel?.close()
                    }
                }
                withContext(Dispatchers.IO) {
                    app.database.dao().addTransfer(TransferRecord(direction = "download", name = displayName, size = rec.size, status = "success", detail = saved))
                }
                setState(FileDownloadState(status = "已下载", done = rec.size, total = rec.size, savedPath = saved, fileName = displayName))
            } catch (cancelled: CancellationException) {
                setState(FileDownloadState(active = false, status = "已取消", fileName = displayName))
                throw cancelled
            } catch (exception: Exception) {
                val err = exception.message?.take(200) ?: "下载失败"
                runCatching {
                    withContext(Dispatchers.IO) {
                        app.database.dao().addTransfer(TransferRecord(direction = "download", name = displayName, size = rec.size, status = "failed", detail = err))
                    }
                }
                setState(FileDownloadState(status = "下载失败", error = err, fileName = displayName))
            } finally {
                fileDownloadJobs.remove(key)
            }
        }
        fileDownloadJobs[key] = job
    }

    fun browseRemoteDirectories(draft: Settings, password: String, path: String = "/") {
        directoriesJob?.cancel()
        val generation = ++directoriesGeneration
        mutableDirectories.value = RemoteDirectoriesState(path = path, loading = true)
        directoriesJob = viewModelScope.launch {
            try {
                require(draft.baseUrl.isNotBlank()) { "请先填写 WebDAV 地址，再选择目录" }
                val directory = normalizeRemoteDirectory(path)
                val entries = runInterruptible(Dispatchers.IO) {
                    openCloudGateway(draft.baseUrl, draft.username, password.ifBlank { app.settings.password() }, draft.allowHttp).use { cloud ->
                        cloud.listDirectories(directory).sortedBy { it.name.lowercase() }
                    }
                }
                if (generation == directoriesGeneration) mutableDirectories.value = RemoteDirectoriesState(path = directory, loaded = true, directories = entries)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (exception: Exception) {
                if (generation == directoriesGeneration) mutableDirectories.value = mutableDirectories.value.copy(loading = false,
                    error = exception.message?.take(250) ?: "目录读取失败，请重试")
            }
        }
    }

    fun cancelDirectoryBrowse() {
        directoriesGeneration++
        directoriesJob?.cancel()
        mutableDirectories.value = RemoteDirectoriesState()
    }

    fun notify(message: String) { mutableMessage.value = message }
    fun rootAvailable(): Boolean = runCatching { RootShell.check() }.getOrDefault(false)

    fun toast(message: String) {
        runCatching { android.widget.Toast.makeText(app, message, android.widget.Toast.LENGTH_LONG).show() }
    }
    fun dismissMessage() { mutableMessage.value = "" }

    fun observeApkDownloads() {
        if (apkObserver?.isActive == true) return
        apkObserver = viewModelScope.launch {
            try {
                WorkManager.getInstance(app).getWorkInfosByTagFlow(ApkDownloadWorker.MANUAL_TAG).collect { infos ->
                    val map = LinkedHashMap<String, ApkDownloadState>()
                    for (info in infos) {
                        val state = apkDownloadState(info)
                        val pkg = state.packageName
                        if (pkg.isBlank()) continue
                        val prev = map[pkg]
                        if (prev == null || state.active || !prev.active) map[pkg] = state
                    }
                    mutableApkDownloads.value = map
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { mutableApkDownloads.value = emptyMap() }
        }
    }

    private fun canStartDownload(record: CatalogRelease): Boolean {
        val known = record in remoteVersions.value.allVersions || record in remoteVersions.value.comparisons.flatMap { it.versions }
        if (!known) { notify("版本信息已变化，请刷新后重新选择"); return false }
        if (mutableApkDownloads.value[record.release.packageName]?.active == true) { notify("该软件正在下载中，可前往下载记录查看"); return false }
        return true
    }

    fun chooseApkDownload(record: CatalogRelease, chooseDestination: (String) -> Unit) {
        if (!canStartDownload(record)) return
        pendingApk = record
        pendingApkConnection = apkConnectionKey(settings.value)
        chooseDestination(releaseArtifactName(record.release))
    }

    /**
     * Downloads an APK. With all-files access it goes straight into Download/MultiSync/apk; otherwise it
     * falls back to the system save picker. Different apps can be queued/downloaded independently.
     */
    fun requestApkDownload(record: CatalogRelease, fallbackPicker: (String) -> Unit) {
        if (!canStartDownload(record)) return
        val dir = ManagedStorage.apkDir(app)
        if (dir == null) { chooseApkDownload(record, fallbackPicker); return }
        val name = releaseArtifactName(record.release)
        enqueueApkDownload(record, Uri.fromFile(File(dir, name)), apkConnectionKey(settings.value), name)
    }

    fun startApkDownload(uri: Uri?) {
        val record = pendingApk ?: return
        val connection = pendingApkConnection
        pendingApk = null
        pendingApkConnection = ""
        if (uri == null) return
        enqueueApkDownload(record, uri, connection, releaseArtifactName(record.release))
    }

    private fun enqueueApkDownload(record: CatalogRelease, uri: Uri, connection: String, name: String) {
        viewModelScope.launch {
            try {
                val downloadSettings = settings.value
                require(apkConnectionKey(downloadSettings) == connection) { "连接或来源目录已变化，请刷新版本后重新下载" }
                require(mutableApkDownloads.value[record.release.packageName]?.active != true) { "该软件正在下载中" }
                if (uri.scheme != "file") {
                    runCatching { app.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION) }
                        .getOrElse { error("此保存位置不支持后台写入，请选择设备的下载目录") }
                }
                mutableApkDownloads.value = mutableApkDownloads.value + (record.release.packageName to
                    ApkDownloadState(ready = true, active = true, packageName = record.release.packageName,
                        sha256 = record.release.sha256, fileName = name, status = "下载任务已加入队列"))
                withContext(Dispatchers.IO) { ApkDownloadWorker.enqueue(app, record, uri, downloadSettings) }
                observeApkDownloads()
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (exception: Exception) {
                withContext(Dispatchers.IO) { app.coordinator.discardIncompleteApk(uri) }
                notify(exception.message?.take(250) ?: "无法开始下载")
            }
        }
    }

    fun cancelApkDownload(packageName: String) { action {
        withContext(Dispatchers.IO) {
            val tag = ApkDownloadWorker.PACKAGE_TAG + packageName
            val work = WorkManager.getInstance(app)
            for (info in work.getWorkInfosByTag(ApkDownloadWorker.MANUAL_TAG).get()) {
                if (!info.state.isFinished && info.tags.contains(tag)) work.cancelWorkById(info.id).result.get()
            }
        }
    } }

    fun configurationError(message: String) { mutableConfigurationBackup.value = mutableConfigurationBackup.value.copy(error = message, result = "") }

    fun prepareConfigurationExport(includeCredentials: Boolean, password: String, onReady: () -> Unit) {
        if (mutableConfigurationBackup.value.busy) return
        mutableConfigurationBackup.value = mutableConfigurationBackup.value.copy(busy = true, error = "", result = "")
        viewModelScope.launch {
            try {
                val bytes = withContext(Dispatchers.IO) {
                    val passphrase = if (includeCredentials) password.toCharArray() else null
                    try {
                        if (includeCredentials) require(password.length in 8..1024) { "备份密码需为 8～1024 个字符" }
                        ConfigurationBackupCodec.encode(configurationStore.capture(includeCredentials), passphrase)
                    } finally { passphrase?.fill('\u0000') }
                }
                pendingConfigurationExport?.fill(0)
                pendingConfigurationExport = bytes
                mutableConfigurationBackup.value = mutableConfigurationBackup.value.copy(busy = false)
                onReady()
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (exception: Exception) {
                mutableConfigurationBackup.value = mutableConfigurationBackup.value.copy(busy = false, error = exception.message?.take(250) ?: "配置备份失败")
            }
        }
    }

    fun writeConfigurationExport(uri: Uri?) {
        val bytes = pendingConfigurationExport ?: return
        pendingConfigurationExport = null
        if (uri == null) {
            bytes.fill(0)
            mutableConfigurationBackup.value = mutableConfigurationBackup.value.copy(result = "已取消导出")
            return
        }
        mutableConfigurationBackup.value = mutableConfigurationBackup.value.copy(busy = true, error = "", result = "")
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    app.contentResolver.openOutputStream(uri, "wt").use { output ->
                        checkNotNull(output) { "无法写入配置文件，请重新选择保存位置" }
                        output.write(bytes)
                        output.flush()
                    }
                    val saved = app.contentResolver.openInputStream(uri)?.use(ConfigurationBackupCodec::read) ?: error("配置已写入，但无法回读确认，请检查保存位置")
                    try { check(saved.contentEquals(bytes)) { "配置文件写入校验失败，请重新导出" } }
                    finally { saved.fill(0) }
                }
                mutableConfigurationBackup.value = mutableConfigurationBackup.value.copy(busy = false, result = "配置备份已导出")
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (exception: Exception) {
                mutableConfigurationBackup.value = mutableConfigurationBackup.value.copy(busy = false, error = exception.message?.take(250) ?: "配置导出失败")
            } finally { bytes.fill(0) }
        }
    }

    fun selectConfigurationImport(uri: Uri) {
        if (mutableConfigurationBackup.value.busy) return
        cancelConfigurationImport()
        mutableConfigurationBackup.value = ConfigurationBackupState(busy = true)
        viewModelScope.launch {
            try {
                val bytes = withContext(Dispatchers.IO) {
                    app.contentResolver.openInputStream(uri)?.use(ConfigurationBackupCodec::read) ?: error("无法读取配置文件")
                }
                pendingConfigurationImport = bytes
                if (ConfigurationBackupCodec.isEncrypted(bytes)) {
                    mutableConfigurationBackup.value = ConfigurationBackupState(importNeedsPassword = true)
                } else {
                    val prepared = withContext(Dispatchers.IO) { configurationStore.prepare(ConfigurationBackupCodec.decode(bytes)) }
                    preparedConfiguration = prepared
                    mutableConfigurationBackup.value = ConfigurationBackupState(preview = prepared.preview)
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (exception: Exception) {
                pendingConfigurationImport?.fill(0)
                pendingConfigurationImport = null
                mutableConfigurationBackup.value = ConfigurationBackupState(error = exception.message?.take(250) ?: "配置读取失败")
            }
        }
    }

    fun decryptConfigurationImport(password: String) {
        val bytes = pendingConfigurationImport ?: return
        if (mutableConfigurationBackup.value.busy) return
        mutableConfigurationBackup.value = mutableConfigurationBackup.value.copy(busy = true, error = "")
        viewModelScope.launch {
            try {
                val prepared = withContext(Dispatchers.IO) {
                    val passphrase = password.toCharArray()
                    try { configurationStore.prepare(ConfigurationBackupCodec.decode(bytes, passphrase)) }
                    finally { passphrase.fill('\u0000') }
                }
                preparedConfiguration = prepared
                mutableConfigurationBackup.value = ConfigurationBackupState(preview = prepared.preview)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (exception: Exception) {
                mutableConfigurationBackup.value = mutableConfigurationBackup.value.copy(busy = false, error = exception.message?.take(250) ?: "配置解密失败")
            }
        }
    }

    fun applyConfigurationImport() {
        val prepared = preparedConfiguration ?: return
        if (mutableConfigurationBackup.value.busy) return
        mutableConfigurationBackup.value = mutableConfigurationBackup.value.copy(busy = true, error = "")
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) { configurationStore.apply(prepared) }
                clearRemoteVersions()
                val scheduled = runCatching { SyncScheduler.schedule(app, settings.value) }.isSuccess
                cancelConfigurationImport()
                mutableConfigurationBackup.value = ConfigurationBackupState(result = "已导入 ${prepared.preview.appCount} 条软件规则、${prepared.preview.backupCount} 条备份规则" +
                    if (scheduled) "" else "；请重新打开应用恢复定时检查")
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (exception: Exception) {
                mutableConfigurationBackup.value = mutableConfigurationBackup.value.copy(busy = false, error = exception.message?.take(250) ?: "配置导入失败")
            }
        }
    }

    fun cancelConfigurationImport() {
        pendingConfigurationImport?.fill(0)
        pendingConfigurationImport = null
        preparedConfiguration = null
        mutableConfigurationBackup.value = ConfigurationBackupState()
    }

    override fun onCleared() {
        pendingConfigurationExport?.fill(0)
        pendingConfigurationImport?.fill(0)
        preparedConfiguration = null
        super.onCleared()
    }

    fun loadInstalledApps(force: Boolean = false) {
        if (appsJob?.isActive == true || (!force && mutableApps.value.isNotEmpty())) return
        appsJob = viewModelScope.launch {
            mutableAppsLoading.value = true
            mutableAppsError.value = ""
            try {
                mutableApps.value = withContext(Dispatchers.IO) { if (force) applications.invalidateIcons(); applications.read() }
                if (mutableApps.value.none { it.packageName != app.packageName }) mutableAppsError.value = "未读取到应用，请在系统权限中允许获取已安装应用信息后刷新"
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { mutableAppsError.value = "无法读取应用列表，请点击刷新重试" }
            finally { mutableAppsLoading.value = false }
        }
    }

    suspend fun applicationIcon(packageName: String, pixels: Int) = withContext(Dispatchers.IO) { applications.icon(packageName, pixels) }
    suspend fun apkFileIcon(apkPath: String, pixels: Int) = withContext(Dispatchers.IO) { applications.apkIcon(apkPath, pixels) }

    fun setTheme(theme: String) = action {
        require(theme in setOf("system", "light", "dark"))
        withContext(Dispatchers.IO) { app.settings.save(settings.value.copy(theme = theme), null) }
    }
    private fun action(block: suspend () -> Unit) = viewModelScope.launch {
        try { block() } catch (cancelled: CancellationException) { throw cancelled }
        catch (exception: Exception) { mutableMessage.value = exception.message?.take(250) ?: "操作失败" }
    }

    fun saveSettings(settings: Settings, password: String, onSaved: () -> Unit = {}) = action {
        require(settings.baseUrl.isNotBlank()) { "请填写 OpenList WebDAV 或 SFTP 地址" }
        openCloudGateway(settings.baseUrl, settings.username, password, settings.allowHttp).close()
        withContext(Dispatchers.IO) { app.settings.save(settings, password.takeIf { it.isNotBlank() }) }
        clearRemoteVersions()
        SyncScheduler.schedule(app, app.settings.state.value)
        toast("连接与上传目录已保存")
        onSaved()
    }

    fun savePreferences(settings: Settings, onSaved: () -> Unit = {}) = action {
        require(settings.intervalMinutes >= 15) { "检查周期不能少于 15 分钟" }
        withContext(Dispatchers.IO) { app.settings.save(settings, null) }
        SyncScheduler.schedule(app, app.settings.state.value)
        toast("设备与调度设置已保存")
        onSaved()
    }

    fun testConnection(settings: Settings, password: String) = action {
        notify("正在测试连接")
        withContext(Dispatchers.IO) {
            openCloudGateway(settings.baseUrl, settings.username, password.ifBlank { app.settings.password() }, settings.allowHttp).use {
                it.checkConnection()
            }
        }
        toast(if (isSftpUrl(settings.baseUrl)) "SFTP 连接与目录读取成功" else "WebDAV 目录读取成功；上传权限会在实际任务中验证")
    }

    fun importUploadTunnel(uri: Uri, baseUrl: String, onImported: () -> Unit) = action {
        require(baseUrl.trim().trimEnd('/') == settings.value.baseUrl.trim().trimEnd('/')) { "请先保存 OpenList 地址，再导入对应的上传通道" }
        withContext(Dispatchers.IO) {
            val config = app.contentResolver.openInputStream(uri)?.use(SettingsStore::parseTunnel) ?: error("无法读取上传通道文件")
            app.settings.saveTunnel(config)
        }
        toast("上传通道已导入，私钥已加密保存")
        onImported()
    }

    fun testUploadTunnel(settings: Settings, password: String) = action {
        notify("正在核验加密上传通道")
        runInterruptible(Dispatchers.IO) {
            SshOpenListTunnel.open(app.settings.tunnel(), settings.baseUrl).use { tunnel ->
                WebDavClient(tunnel.davUrl, settings.username, password.ifBlank { app.settings.password() }, true, secureTunnel = true).checkConnection()
            }
        }
        toast("服务器主机密钥已核验，OpenList 目录读取成功")
    }

    fun checkRoot() = action {
        mutableRoot.value = "检查中"
        mutableRoot.value = try { if (withContext(Dispatchers.IO) { RootShell.check() }) "已获得 Root" else "未获得 Root" }
        catch (_: Exception) { "Root 不可用或未授权" }
    }

    /** Exports the task log to Download/MultiSync/MultiSync_logs_<time>.txt for sharing with support. */
    fun exportLogs() = action {
        val root = ManagedStorage.ensure(app) ?: run {
            notify("请先在「设置 → 文件访问权限」授权后重试，日志会导出到 Download/MultiSync")
            return@action
        }
        val logs = withContext(Dispatchers.IO) { dao.allLogs() }
        val now = Date()
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(now)
        val versionName = runCatching { app.packageManager.getPackageInfo(app.packageName, 0).versionName }.getOrNull().orEmpty()
        val text = buildString {
            appendLine("多端同步 · 任务日志导出")
            appendLine("导出时间: ${SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(now)}")
            appendLine("应用版本: $versionName (${app.packageName})")
            appendLine("设备名称: ${settings.value.deviceName}")
            appendLine("OpenList: ${if (settings.value.baseUrl.isBlank()) "未配置" else "[已配置，已脱敏]"}")
            appendLine("软件上传目录: ${settings.value.softwareUploadPath}")
            appendLine("文件上传目录: ${settings.value.fileUploadPath}")
            appendLine("日志条数: ${logs.size}")
            appendLine("------------------------------------------------------------")
            val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
            logs.forEach { log ->
                appendLine("${fmt.format(Date(log.time))} [${log.level}] ${log.ruleName} · ${log.stage}${if (log.message.isNotBlank()) " · ${log.message}" else ""}")
            }
        }
        val file = File(root, "MultiSync_logs_$stamp.txt")
        withContext(Dispatchers.IO) { file.writeText(text) }
        toast("日志已导出：${ManagedStorage.label(file)}")
    }

    fun defaultAppRule(): AppRule? = app.settings.defaultAppRule()

    fun saveDefaultAppRule(rule: AppRule) = action {
        app.settings.saveDefaultAppRule(rule)
        toast("已保存软件默认规则")
    }

    fun quickToggleApp(installed: InstalledApp, add: Boolean) = action {
        val existing = withContext(Dispatchers.IO) {
            dao.rules().filter { it.kind == "app" }
                .mapNotNull { runCatching { SyncJson.decodeFromString<AppRule>(it.payload) }.getOrNull() }
                .firstOrNull { it.packageName == installed.packageName }
        }
        if (!add) {
            if (existing != null) dao.deleteRule(existing.id)
            return@action
        }
        if (existing != null) return@action
        val t = app.settings.defaultAppRule() ?: AppRule(id = "", name = "", packageName = "", remotePath = "",
            publish = true, subscribe = false, autoInstall = false, followUploadPath = true)
        val info = app.coordinator.packageInfo(installed.packageName)
        val signers = app.coordinator.signers(info)
        val label = installed.label.ifBlank { installed.packageName }
        val base = AppRule(id = UUID.randomUUID().toString(), name = label, packageName = installed.packageName,
            remotePath = "", applicationName = label, followUploadPath = t.followUploadPath)
        val destination = appUploadPath(base, settings.value.softwareUploadPath)
        val isSelf = installed.packageName == app.packageName
        val rule = base.copy(remotePath = destination, publish = t.publish, subscribe = t.subscribe && signers.isNotEmpty(),
            autoInstall = if (isSelf) false else t.autoInstall,
            backupPrivateData = if (isSelf) false else null,
            deleteExportAfterVerify = t.deleteExportAfterVerify, enabled = t.enabled, trustedSigners = signers)
        withContext(Dispatchers.IO) { dao.putRule(RuleEntity(rule.id, "app", SyncJson.encodeToString(rule))) }
    }

    /** Refresh private-data listings together with the software/file pull so opening a page is instant. */
    private fun prefetchPrivateDataBackups() {
        val connection = settings.value
        if (connection.baseUrl.isBlank()) return
        privateDataPrefetchJob?.cancel()
        privateDataPrefetchJob = viewModelScope.launch {
            try {
                val appRules = withContext(Dispatchers.IO) {
                    dao.rules().filter { it.kind == "app" }.mapNotNull {
                        runCatching { SyncJson.decodeFromString<AppRule>(it.payload) }.getOrNull()
                    }.filter { it.enabled }
                }
                if (appRules.isEmpty()) return@launch
                val credentials = app.settings.connectionSnapshot()
                if (apkConnectionKey(credentials.settings) != apkConnectionKey(connection)) return@launch
                val tunnel = if (connection.sshEnabled && !isSftpUrl(connection.baseUrl)) runCatching {
                    SshOpenListTunnel.open(checkNotNull(credentials.tunnel), connection.baseUrl)
                }.getOrNull() else null
                try {
                    openCloudGateway(tunnel?.davUrl ?: connection.baseUrl, connection.username, credentials.password,
                        tunnel != null || connection.allowHttp, secureTunnel = tunnel != null).use { cloud ->
                        for (rule in appRules) {
                            if (apkConnectionKey(settings.value) != apkConnectionKey(connection)) return@launch
                            val query = PrivateDataQuery(apkConnectionKey(connection), rule)
                            val existing = privateDataSnapshots[query]
                            if (existing != null && existing.checkedAt != 0L &&
                                android.os.SystemClock.elapsedRealtime() - existing.checkedAt < PRIVATE_DATA_FRESH_MILLIS) continue
                            val result = withTimeoutOrNull(30_000) { runInterruptible(Dispatchers.IO) {
                                val label = runCatching { app.coordinator.packageInfo(rule.packageName).applicationInfo?.loadLabel(app.packageManager)?.toString() }
                                    .getOrNull().orEmpty().ifBlank { rule.applicationName.ifBlank { rule.name } }
                                val currentPath = appUploadPath(rule.copy(applicationName = label), connection.softwareUploadPath)
                                val extraDirs = (listOf(rule.remotePath) + rule.legacyRemotePaths)
                                    .filter { it.isNotBlank() && (!rule.followUploadPath || sameMountPrefix(it, connection.softwareUploadPath)) }
                                val dirs = (listOf(currentPath) + extraDirs).filter(String::isNotBlank).distinct()
                                RemotePrivateDataCatalog(cloud, parallelism = 2)
                                    .readIncremental(dirs, rule.packageName, existing?.result?.recordCache.orEmpty())
                            } } ?: continue
                            if (result.problems.isEmpty() && result.backups.size <= 512) {
                                privateDataSnapshots[query] = PrivateDataSnapshot(result, android.os.SystemClock.elapsedRealtime())
                                if (privateDataSnapshots.size > 16) privateDataSnapshots.remove(privateDataSnapshots.keys.first())
                            }
                        }
                    }
                } finally { tunnel?.close() }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { /* A prefetch failure must not affect the visible list. */ }
        }
    }

    fun loadPrivateDataBackups(rule: AppRule, force: Boolean = false) {
        val connection = settings.value
        val query = PrivateDataQuery(apkConnectionKey(connection), rule)
        if (privateDataQuery == query && privateDataJob?.isActive == true) return
        privateDataJob?.cancel()
        val generation = ++privateDataGeneration
        privateDataQuery = query
        val snapshot = privateDataSnapshots[query]
        val previous = mutablePrivateData.value
        val busy = previous.packageName == rule.packageName && previous.busy
        val fresh = !force && snapshot != null && snapshot.checkedAt != 0L &&
            android.os.SystemClock.elapsedRealtime() - snapshot.checkedAt < PRIVATE_DATA_FRESH_MILLIS
        mutablePrivateData.value = PrivateDataState(packageName = rule.packageName, loading = !fresh,
            loaded = snapshot != null, busy = busy, backups = snapshot?.result?.backups.orEmpty(),
            stale = snapshot != null && !fresh)
        if (fresh) { privateDataJob = null; return }
        if (snapshot != null) privateDataSnapshots[query] = snapshot.copy(checkedAt = 0L)
        privateDataJob = viewModelScope.launch {
            try {
                require(connection.baseUrl.isNotBlank()) { "请先配置 OpenList 连接，再查看远端私有目录文件" }
                val result = withTimeoutOrNull(70_000) { runInterruptible(Dispatchers.IO) {
                    val label = runCatching { app.coordinator.packageInfo(rule.packageName).applicationInfo?.loadLabel(app.packageManager)?.toString() }
                        .getOrNull().orEmpty().ifBlank { rule.applicationName.ifBlank { rule.name } }
                    val currentPath = appUploadPath(rule.copy(applicationName = label), connection.softwareUploadPath)
                    val extraDirs = (listOf(rule.remotePath) + rule.legacyRemotePaths)
                        .filter { p -> p.isNotBlank() && (!rule.followUploadPath || sameMountPrefix(p, connection.softwareUploadPath)) }
                    val dirs = (listOf(currentPath) + extraDirs).filter(String::isNotBlank).distinct()
                    val credentials = app.settings.connectionSnapshot()
                    check(apkConnectionKey(credentials.settings) == query.connection) { "连接已变化，请刷新重试" }
                    check(!needsLocalNetwork(connection) || hasLocalNetworkAccess(app)) { "请在设置中允许局域网访问后重试" }
                    val tunnel = if (connection.sshEnabled && !isSftpUrl(connection.baseUrl)) SshOpenListTunnel.open(checkNotNull(credentials.tunnel), connection.baseUrl) else null
                    try {
                        openCloudGateway(tunnel?.davUrl ?: connection.baseUrl, connection.username, credentials.password,
                            tunnel != null || connection.allowHttp, secureTunnel = tunnel != null).use { cloud ->
                            RemotePrivateDataCatalog(cloud, parallelism = 4)
                                .readIncremental(dirs, rule.packageName, snapshot?.result?.recordCache.orEmpty())
                        }
                    } finally { tunnel?.close() }
                } }
                if (generation != privateDataGeneration || apkConnectionKey(settings.value) != query.connection) return@launch
                if (result == null) {
                    mutablePrivateData.update { it.copy(loading = false, error = "读取超时，请点击刷新重试") }
                    return@launch
                }
                if (result.backups.isEmpty() && result.problems.isNotEmpty()) {
                    mutablePrivateData.update { it.copy(loading = false, problems = result.problems,
                        error = "远端备份读取失败，请点击刷新重试") }
                    return@launch
                }
                if (result.problems.isEmpty() && result.backups.size <= 512) {
                    privateDataSnapshots[query] = PrivateDataSnapshot(result, android.os.SystemClock.elapsedRealtime())
                    if (privateDataSnapshots.size > 12) privateDataSnapshots.remove(privateDataSnapshots.keys.first())
                } else if (result.problems.isEmpty()) {
                    privateDataSnapshots.remove(query)
                }
                mutablePrivateData.update { it.copy(loading = false, loaded = true, backups = result.backups,
                    problems = result.problems, stale = false) }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (exception: Exception) {
                if (generation == privateDataGeneration) mutablePrivateData.update { it.copy(loading = false,
                    error = exception.message?.take(250) ?: "读取私有目录文件失败") }
            }
        }
    }

    fun backupPrivateData(rule: AppRule) {
        if (mutablePrivateData.value.busy) return
        mutablePrivateData.value = mutablePrivateData.value.copy(busy = true, error = "")
        viewModelScope.launch {
            try {
                val record = withContext(Dispatchers.IO) { app.coordinator.backupPrivateDataNow(rule) }
                toast("已上传私有目录：${record.archiveName}")
                // A backup written while a scan was already running must be picked up by a new scan.
                privateDataSnapshots.replaceAll { key, value ->
                    if (key.rule.packageName == rule.packageName) value.copy(checkedAt = 0L) else value
                }
                if (mutablePrivateData.value.packageName == rule.packageName) {
                    mutablePrivateData.update { it.copy(busy = false) }
                    val activeRule = privateDataQuery?.rule ?: rule
                    privateDataQuery = null
                    loadPrivateDataBackups(activeRule, force = true)
                }
            } catch (cancelled: CancellationException) {
                mutablePrivateData.value = mutablePrivateData.value.copy(busy = false)
                throw cancelled
            }
            catch (exception: Exception) {
                val msg = exception.message?.take(250) ?: "备份私有目录失败"
                mutablePrivateData.value = mutablePrivateData.value.copy(busy = false, error = msg)
                notify(msg)
            }
        }
    }

    fun restorePrivateData(rule: AppRule, backup: RemotePrivateDataBackup, overridePassword: String? = null) {
        val state = mutablePrivateData.value
        if (state.busy) return
        if (state.stale || state.packageName != rule.packageName || backup !in state.backups ||
            privateDataQuery != PrivateDataQuery(apkConnectionKey(settings.value), rule)) {
            toast("备份列表已变化，请刷新后再恢复")
            return
        }
        mutablePrivateData.value = mutablePrivateData.value.copy(busy = true, error = "")
        viewModelScope.launch {
            try {
                val restored = withContext(Dispatchers.IO) {
                    app.coordinator.downloadAndRestorePrivateData(rule, backup, overridePassword)
                }
                toast("已恢复 ${rule.name} 私有目录（${restored.sections.joinToString("/")}），可重新打开应用")
                mutablePrivateData.value = mutablePrivateData.value.copy(busy = false)
            } catch (cancelled: CancellationException) {
                mutablePrivateData.value = mutablePrivateData.value.copy(busy = false)
                throw cancelled
            }
            catch (exception: Exception) {
                val msg = exception.message?.take(250) ?: "恢复私有目录失败"
                mutablePrivateData.value = mutablePrivateData.value.copy(busy = false, error = msg)
                notify(msg)
            }
        }
    }

    fun saveApp(rule: AppRule, onSaved: () -> Unit) = action {
        val pkg = rule.packageName.trim()
        validatePackageName(pkg)
        val isSelf = pkg == app.packageName
        val sanitized = if (isSelf) rule.copy(autoInstall = false, backupPrivateData = false) else rule
        require(sanitized.publish || sanitized.subscribe || sanitized.effectiveBackupPrivateData(app.settings.defaultAppRule())) {
            if (isSelf) "请至少选择「发布本机版本」或「订阅远端更新」" else "请至少选择发布、订阅或私有目录备份"
        }
        val info = withContext(Dispatchers.IO) { app.coordinator.packageInfo(pkg) }
        val signers = app.coordinator.signers(info)
        require(signers.isNotEmpty()) { "无法读取此软件签名" }
        val label = info.applicationInfo?.loadLabel(app.packageManager)?.toString().orEmpty().ifBlank { sanitized.applicationName.ifBlank { sanitized.name } }
        val named = sanitized.copy(packageName = pkg, applicationName = label)
        val path = appUploadPath(named, settings.value.softwareUploadPath)
        val previous = dao.rules().firstOrNull { it.id == sanitized.id }?.let { runCatching { SyncJson.decodeFromString<AppRule>(it.payload) }.getOrNull() }
        val legacy = (sanitized.legacyRemotePaths + previous?.legacyRemotePaths.orEmpty() + listOfNotNull(previous?.remotePath, sanitized.remotePath))
            .filter { it.isNotBlank() && it != path }.distinct().takeLast(20)
        val saved = named.copy(name = sanitized.name.ifBlank { label },
            remotePath = path, legacyRemotePaths = legacy,
            trustedSigners = sanitized.trustedSigners.ifEmpty { signers })
        require(saved.trustedSigners.toSet() == signers.toSet()) { "本机软件签名已变化，请删除旧规则后重新添加以确认新来源" }
        dao.putRule(RuleEntity(saved.id, "app", SyncJson.encodeToString(saved)))
        if (versionsRequested) loadRemoteVersions(force = true, silent = true)
        toast("软件规则已保存")
        onSaved()
    }

    fun saveBackup(rule: BackupRule, onSaved: () -> Unit) = action {
        runInterruptible(Dispatchers.IO) { backupStorage.inspect(rule.sourceTreeUri, rule.deleteAfterVerify) }
        require(rule.stableSeconds in 60..86400) { "稳定等待时间需在 60～86400 秒之间" }
        val saved = rule.copy(name = rule.name.ifBlank { "备份目录" }, remotePath = backupUploadPath(rule, settings.value.fileUploadPath))
        dao.putRule(RuleEntity(saved.id, "backup", SyncJson.encodeToString(saved)))
        toast("备份规则已保存")
        onSaved()
    }

    fun deleteRule(id: String) = action {
        dao.deleteRule(id)
        if (versionsRequested) loadRemoteVersions(force = true, silent = true)
        toast("规则已移除，远端归档保留")
    }

    fun copyText(label: String, text: String, toastMessage: String = "已复制到剪贴板") {
        runCatching {
            val clipboard = app.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText(label, text))
            toast(toastMessage)
        }.onFailure {
            toast("复制失败")
        }
    }

    fun formatLogLine(log: TaskLog): String {
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
        return "${fmt.format(Date(log.time))} [${log.level}] ${log.ruleName} · ${log.stage}${if (log.message.isNotBlank()) " · ${log.message}" else ""}"
    }

    fun formatLogsText(items: List<TaskLog>): String {
        val now = Date()
        val versionName = runCatching { app.packageManager.getPackageInfo(app.packageName, 0).versionName }.getOrNull().orEmpty()
        return buildString {
            appendLine("多端同步 · 任务日志")
            appendLine("时间: ${SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(now)}")
            appendLine("应用版本: $versionName (${app.packageName})")
            appendLine("设备名称: ${settings.value.deviceName}")
            appendLine("OpenList: ${if (settings.value.baseUrl.isBlank()) "未配置" else "[已配置，已脱敏]"}")
            appendLine("软件上传目录: ${settings.value.softwareUploadPath}")
            appendLine("文件上传目录: ${settings.value.fileUploadPath}")
            appendLine("日志条数: ${items.size}")
            appendLine("------------------------------------------------------------")
            items.forEach { appendLine(formatLogLine(it)) }
        }
    }

    fun deleteUploadRecords(records: List<TransferRecord>) = action {
        if (records.isEmpty()) return@action
        withContext(Dispatchers.IO) {
            records.map { it.id }.chunked(500).forEach { batch -> dao.deleteTransfers(batch) }
        }
        val msg = "已删除 ${records.size} 条上传记录"
        mutableRecordsMessage.value = msg
        toast(msg)
    }

    fun clearTransfers() = action {
        withContext(Dispatchers.IO) { dao.clearTransfers() }
        toast("传输记录已清空")
    }

    fun deleteDownloadRecords(records: List<TransferRecord>, deleteLocalFiles: Boolean) = action {
        if (records.isEmpty()) return@action
        val (deletedFiles, deletedPaths) = withContext(Dispatchers.IO) {
            var count = 0
            val removedPaths = mutableSetOf<String>()
            if (deleteLocalFiles) {
                for (record in records) {
                    if (record.direction != "download" || record.detail.isBlank()) continue
                    val detail = record.detail.trim()
                    val deleted = runCatching {
                        when {
                            detail.startsWith("/") -> {
                                val f = File(detail)
                                if (f.isFile && f.delete()) { removedPaths.add(f.absolutePath); true } else false
                            }
                            else -> {
                                val uri = Uri.parse(detail)
                                when (uri.scheme) {
                                    "file" -> {
                                        val f = uri.path?.let { File(it) }
                                        if (f != null && f.isFile && f.delete()) { removedPaths.add(f.absolutePath); true } else false
                                    }
                                    "content" -> {
                                        if (DocumentsContract.isDocumentUri(app, uri)) {
                                            DocumentsContract.deleteDocument(app.contentResolver, uri)
                                        } else {
                                            app.contentResolver.delete(uri, null, null) > 0
                                        }
                                    }
                                    else -> false
                                }
                            }
                        }
                    }.getOrDefault(false)
                    if (deleted) count++
                }
            }
            records.map { it.id }.chunked(500).forEach { batch -> dao.deleteTransfers(batch) }
            count to removedPaths
        }
        if (deletedPaths.isNotEmpty()) {
            mutableFileDownloads.value = mutableFileDownloads.value.filterValues { it.savedPath !in deletedPaths }
        }
        val msg = if (deleteLocalFiles) {
            "已删除 ${records.size} 条下载记录，并删除 $deletedFiles 个本地文件"
        } else {
            "已删除 ${records.size} 条下载记录（本地文件已保留）"
        }
        mutableRecordsMessage.value = msg
        toast(msg)
    }

    /** Tapping a download record: open the system installer if the local APK still exists, else say it is gone. */
    fun uploadLocalApk(rule: AppRule) = action {
        mutableUploadingRules.value = mutableUploadingRules.value + rule.packageName
        try {
            withContext(Dispatchers.IO) { app.coordinator.publishLocalApk(rule) }
            notify("已上传本地安装包：${rule.name}")
            if (versionsRequested) loadRemoteVersions(force = true, silent = true)
        } finally {
            mutableUploadingRules.value = mutableUploadingRules.value - rule.packageName
        }
    }

    private suspend fun prepareInstallUri(uri: Uri, name: String): Uri = withContext(Dispatchers.IO) {
        val cutoff = System.currentTimeMillis() - 60 * 60 * 1000L
        app.cacheDir.listFiles { _, fileName -> fileName.startsWith("install-") && fileName.endsWith(".apk") }
            ?.filter { it.lastModified() < cutoff }?.forEach { it.delete() }
        val temp = File(app.cacheDir, "install-" + System.currentTimeMillis() + ".apk")
        val stream = when (uri.scheme) {
            "content" -> runCatching { app.contentResolver.openInputStream(uri) }.getOrNull()
            "file" -> runCatching { File(requireNotNull(uri.path)).inputStream() }.getOrNull()
            else -> null
        } ?: error("无法读取安装包")
        stream.use { input -> temp.outputStream().use { output -> input.copyTo(output) } }
        FileProvider.getUriForFile(app, app.packageName + ".fileprovider", temp)
    }

    private fun postUpdateReadyNotification(target: Uri, fileName: String, version: String) {
        val manager = app.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        if (Build.VERSION.SDK_INT >= 26) {
            manager.createNotificationChannel(
                NotificationChannel(UPDATE_CHANNEL_ID, "应用更新", NotificationManager.IMPORTANCE_HIGH),
            )
        }
        val installIntent = buildApkInstallIntent(target, fileName, fromActivity = false)
        val pendingIntent = PendingIntent.getActivity(
            app,
            UPDATE_READY_NOTIFICATION_ID,
            installIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        @Suppress("DEPRECATION")
        val builder = if (Build.VERSION.SDK_INT >= 26) {
            android.app.Notification.Builder(app, UPDATE_CHANNEL_ID)
        } else {
            android.app.Notification.Builder(app)
        }
        val notification = builder
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("多端同步 $version 已下载完成")
            .setContentText("点击拉起系统安装器完成更新")
            .setContentIntent(pendingIntent)
            .setAutoCancel(true)
            .build()
        runCatching { manager.notify(UPDATE_READY_NOTIFICATION_ID, notification) }
    }

    fun installFromRecord(record: TransferRecord) = action {
        if (record.direction != "download") { mutableRecordsMessage.value = "这是上传记录，无需安装"; return@action }
        val detail = record.detail.trim()
        if (detail.isBlank()) { mutableRecordsMessage.value = "安装包已删除"; return@action }
        if (detail.startsWith("restored:")) {
            mutableRecordsMessage.value = "已恢复私有目录：${record.name}"
            return@action
        }
        if (detail.startsWith("installed:")) {
            mutableRecordsMessage.value = "已自动安装完成：${record.name}"
            return@action
        }
        val localFile = when {
            detail.startsWith("/") -> File(detail)
            else -> runCatching { Uri.parse(detail) }.getOrNull()?.takeIf { it.scheme == "file" }?.path?.let { File(it) }
        }
        val parsedUri = when {
            detail.startsWith("/") -> Uri.fromFile(File(detail))
            else -> runCatching { Uri.parse(detail) }.getOrNull()
        }
        if (record.name.endsWith(".apks", ignoreCase = true) || detail.endsWith(".apks", ignoreCase = true)) {
            installApksBundle(if (detail.startsWith("/")) detail else parsedUri?.toString() ?: detail)
            return@action
        }
        if (!record.name.endsWith(".apk", ignoreCase = true) && !detail.endsWith(".apk", ignoreCase = true)) {
            if (record.name.endsWith(".tar.gz", ignoreCase = true) && localFile == null && parsedUri?.scheme != "content") {
                mutableRecordsMessage.value = "私有目录归档已恢复：${record.name}"
                return@action
            }
            mutableRecordsMessage.value = when {
                localFile != null && localFile.isFile -> "文件已保存：${record.name}（可在文件管理器打开）"
                parsedUri?.scheme == "content" -> "文件已保存：${record.name}"
                else -> "文件已删除"
            }
            return@action
        }
        if (parsedUri == null || (parsedUri.scheme != "file" && parsedUri.scheme != "content")) {
            mutableRecordsMessage.value = "安装包已处理或仅保留远端记录"
            return@action
        }
        if (parsedUri.scheme == "file" && (localFile == null || !localFile.isFile)) {
            mutableRecordsMessage.value = "安装包已删除"; return@action
        }
        try {
            val target = prepareInstallUri(parsedUri, record.name)
            requestInstall(target, record.name)
            mutableRecordsMessage.value = "正在打开系统安装器…"
        } catch (exception: Exception) {
            mutableRecordsMessage.value = "无法拉起安装器：${exception.message ?: ""}"
        }
    }

    fun checkAppUpdate() = action {
        if (mutableAppUpdate.value.checking) return@action
        mutableAppUpdate.value = AppUpdateState(checking = true)
        try {
            val info = fetchLatestRelease()
            if (info == null) { mutableAppUpdate.value = AppUpdateState(error = "GitHub 上还没有发布版本"); return@action }
            info.winningProxy?.let { preferredUpdateProxy = it }
            val tagVer = info.tag.removePrefix("v").removePrefix("V").trim()
            val current = runCatching { app.packageManager.getPackageInfo(app.packageName, 0).versionName }.getOrNull().orEmpty()
            if (compareVersion(tagVer, current) <= 0) {
                mutableAppUpdate.value = AppUpdateState(upToDate = true, latest = tagVer)
                notify("已是最新版本 ${current.ifBlank { tagVer }}")
                return@action
            }
            if (info.apkUrl == null) { mutableAppUpdate.value = AppUpdateState(latest = tagVer, error = "新版本 $tagVer 未提供 APK 安装包"); return@action }
            mutableAppUpdate.value = AppUpdateState(latest = tagVer, url = info.apkUrl, name = info.apkName.orEmpty())
            notify("发现新版本 $tagVer")
        } catch (exception: Exception) {
            mutableAppUpdate.value = AppUpdateState(error = exception.message?.take(200) ?: "检查更新失败")
        }
    }

    fun cancelAppUpdateDownload() {
        appUpdateJob?.cancel()
        appUpdateJob = null
        mutableAppUpdateTransfer.value = SyncTransferState(direction = TransferDirection.DOWNLOAD, category = "应用更新")
        toast("已取消更新下载")
    }

    /** Downloads the discovered update APK to Download/MultiSync, verifies its package identity and signature, then opens the installer. */
    fun downloadAndInstallUpdate(target: AppUpdateState = mutableAppUpdate.value) {
        if (target.url.isBlank()) { notify("请先检查更新"); return }
        if (appUpdateJob?.isActive == true) { toast("更新包正在下载中"); return }
        if (!target.url.startsWith("https://")) { notify("更新地址必须使用 HTTPS"); return }
        val ver = sanitizeFileName(target.latest.ifBlank { "latest" })
        val fileName = "多端同步_$ver.apk"
        notify("正在下载更新 ${target.latest}…")
        mutableAppUpdateTransfer.value = SyncTransferState(
            active = true,
            ruleName = "客户端更新",
            fileName = fileName,
            stage = "正在下载",
            direction = TransferDirection.DOWNLOAD,
            category = "应用更新",
        )
        appUpdateJob = viewModelScope.launch {
            try {
                val (installUri, savedLabel) = runInterruptible(Dispatchers.IO) {
                    val configuredProxies = settings.value.updateProxies.lineSequence().map(String::trim).filter(String::isNotBlank)
                        .map { if (it.endsWith("/")) it else "$it/" }.toList()
                    val orderedProxies = (listOfNotNull(preferredUpdateProxy) + configuredProxies).distinct()
                    val candidates = (orderedProxies.map { it + target.url } + target.url).distinct()
                    val cutoff = System.currentTimeMillis() - 60 * 60 * 1000L
                    app.cacheDir.listFiles { _, n -> n.startsWith("install-update-") && n.endsWith(".apk") }
                        ?.filter { it.lastModified() < cutoff }?.forEach { it.delete() }
                    val temp = File(app.cacheDir, "install-update-$ver-${System.currentTimeMillis()}.apk")
                    try {
                        var lastError: Exception? = null
                        var downloadedOk = false
                        candidates.forEachIndexed { index, sourceUrl ->
                            if (downloadedOk) return@forEachIndexed
                            try {
                                mutableAppUpdateTransfer.value = mutableAppUpdateTransfer.value.copy(active = true,
                                    stage = "下载中（源 ${index + 1}/${candidates.size}）", network = null)
                                val request = Request.Builder().url(sourceUrl).header("User-Agent", "MultiSync").build()
                                updateHttpClient.newCall(request).execute().use { response ->
                                    check(response.isSuccessful) { "下载失败：HTTP ${response.code}" }
                                    val body = response.body ?: error("下载响应为空")
                                    val totalBytes = body.contentLength().takeIf { it > 0 }
                                    val tracker = TransferTracker(TransferDirection.DOWNLOAD, fileName, totalBytes) { progress ->
                                        mutableAppUpdateTransfer.value = mutableAppUpdateTransfer.value.copy(active = true,
                                            stage = "下载中（源 ${index + 1}/${candidates.size}）", network = progress)
                                    }
                                    tracker.start()
                                    body.byteStream().use { source ->
                                        temp.outputStream().use { sink ->
                                            val buf = ByteArray(64 * 1024)
                                            while (true) {
                                                checkCancellation()
                                                val n = source.read(buf)
                                                if (n < 0) break
                                                if (n == 0) continue
                                                sink.write(buf, 0, n)
                                                tracker.add(n.toLong())
                                            }
                                        }
                                    }
                                    tracker.complete()
                                }
                                downloadedOk = true
                            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                            catch (error: Exception) {
                                lastError = error
                                temp.delete()
                                mutableAppUpdateTransfer.value = mutableAppUpdateTransfer.value.copy(active = true,
                                    stage = "下载源 ${index + 1} 失败，尝试下一个", network = null)
                            }
                        }
                        check(downloadedOk) { "所有下载源均失败：${lastError?.message ?: "网络不可用"}" }
                        mutableAppUpdateTransfer.value = mutableAppUpdateTransfer.value.copy(stage = "校验安装包")
                        val current = app.coordinator.packageInfo(app.packageName)
                        val downloaded = app.coordinator.archiveInfo(temp) ?: error("更新安装包无效或已损坏")
                        check(downloaded.packageName == app.packageName) { "更新包包名不匹配，已拒绝安装" }
                        check(app.coordinator.version(downloaded) > app.coordinator.version(current)) { "更新包版本不高于当前版本，已取消安装" }
                        val expectedSigners = app.coordinator.signers(current)
                        val downloadedSigners = app.coordinator.signers(downloaded)
                        check(expectedSigners.isNotEmpty() && downloadedSigners == expectedSigners) { "更新包签名与当前应用不一致，已拒绝安装" }
                        val size = temp.length()
                        val managedRoot = ManagedStorage.ensure(app)
                        val (recordDetail, label) = if (managedRoot != null) {
                            val dest = File(managedRoot, fileName)
                            val part = File(managedRoot, "$fileName.part")
                            try {
                                temp.inputStream().use { input -> part.outputStream().use { output -> input.copyTo(output) } }
                                if (dest.exists()) dest.delete()
                                check(part.renameTo(dest)) { "无法保存更新包到 ${ManagedStorage.label(dest)}" }
                            } catch (e: Exception) {
                                part.delete()
                                throw e
                            }
                            Uri.fromFile(dest).toString() to ManagedStorage.label(dest)
                        } else if (Build.VERSION.SDK_INT >= 29) {
                            val values = ContentValues().apply {
                                put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                                put(MediaStore.Downloads.MIME_TYPE, "application/vnd.android.package-archive")
                                put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/${ManagedStorage.FOLDER_NAME}")
                                put(MediaStore.Downloads.IS_PENDING, 1)
                            }
                            val resolver = app.contentResolver
                            val savedUri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                                ?: error("无法创建下载文件，请在「设置 → 文件访问权限」授权后重试")
                            try {
                                val output = resolver.openOutputStream(savedUri, "wt")
                                    ?: error("无法写入 Download/${ManagedStorage.FOLDER_NAME}/$fileName")
                                output.use { sink -> temp.inputStream().use { source -> source.copyTo(sink) } }
                                values.clear()
                                values.put(MediaStore.Downloads.IS_PENDING, 0)
                                resolver.update(savedUri, values, null, null)
                            } catch (e: Exception) {
                                runCatching { resolver.delete(savedUri, null, null) }
                                throw e
                            }
                            savedUri.toString() to "Download/${ManagedStorage.FOLDER_NAME}/$fileName"
                        } else {
                            Uri.fromFile(temp).toString() to "应用缓存/$fileName"
                        }
                        runBlocking { runCatching {
                            dao.addTransfer(
                                TransferRecord(
                                    direction = "download",
                                    name = fileName,
                                    packageName = app.packageName,
                                    versionName = target.latest,
                                    size = size,
                                    status = "success",
                                    detail = recordDetail,
                                ),
                            )
                        } }
                        // Always install from the verified cache FileProvider URI so Android 10+/HyperOS PackageInstaller
                        // never fails on MediaStore or shared-storage URIs.
                        FileProvider.getUriForFile(app, app.packageName + ".fileprovider", temp) to label
                    } catch (e: Throwable) {
                        temp.delete()
                        throw e
                    }
                }
                requestInstall(installUri, fileName, savedLabel)
                if (!appInForeground) postUpdateReadyNotification(installUri, fileName, target.latest)
                val doneMsg = "已下载到 $savedLabel，正在打开系统安装器…"
                notify(doneMsg)
                toast(doneMsg)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (exception: Exception) {
                val err = exception.message?.take(250) ?: "更新下载失败"
                runCatching {
                    withContext(Dispatchers.IO) {
                        dao.addTransfer(TransferRecord(direction = "download", name = fileName, packageName = app.packageName, versionName = target.latest, status = "failed", detail = err))
                    }
                }
                notify(err)
            } finally {
                mutableAppUpdateTransfer.value = SyncTransferState(direction = TransferDirection.DOWNLOAD, category = "应用更新")
                appUpdateJob = null
            }
        }
    }

    private suspend fun fetchLatestRelease(): ReleaseCheckResult? {
        val candidates = AppUpdateChecker.buildCandidates(BuildConfig.GITHUB_REPO, app.settings.state.value.updateProxies)
        return AppUpdateChecker.fetchLatest(updateCheckClient, BuildConfig.GITHUB_REPO, candidates)
    }

    fun cancelAppsSync() = cancelScope(SyncScope.APPS, appsTransfer.value, appsQueued)
    fun cancelBackupsSync() = cancelScope(SyncScope.BACKUPS, backupsTransfer.value, backupsQueued)

    private fun cancelScope(scope: SyncScope, current: SyncTransferState, queued: MutableStateFlow<Boolean>) {
        if (current.active && !current.manualDownload) {
            if (current.canCancel) app.coordinator.cancelCurrent(scope)
            return
        }
        if (!queued.value || scope in queuedCancelling.value) return
        queuedCancelling.update { it + scope }
        viewModelScope.launch {
            try {
                val operation = SyncScheduler.cancelQueued(app, scope)
                runInterruptible(Dispatchers.IO) { operation.result.get() }
                queued.value = false
                toast("已取消排队任务")
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { toast("取消失败，请重试") }
            finally { queuedCancelling.update { it - scope } }
        }
    }

    fun syncNow() { syncNowSoftware(); syncNowBackups() }
    fun syncNowSoftware() = scheduleSync(SyncScope.APPS, appsTransfer.value, appsQueued)
    fun syncNowBackups() = scheduleSync(SyncScope.BACKUPS, backupsTransfer.value, backupsQueued)
    private fun scheduleSync(scope: SyncScope, current: SyncTransferState, queued: MutableStateFlow<Boolean>) {
        if (settings.value.baseUrl.isBlank()) {
            toast("请先在设置页保存连接")
            return
        }
        if (current.active && !current.manualDownload || queued.value || scope in queuedCancelling.value) return
        // The progress card is the single source of feedback for queued and active checks.
        try {
            SyncScheduler.now(app, settings.value, scope)
            queued.value = true
        } catch (_: Exception) { toast("未能启动任务，请重试") }
    }
}
