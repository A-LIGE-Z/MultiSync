package dev.multisync.app.ui

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.shadow
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.clickable
import androidx.compose.foundation.basicMarquee
import androidx.compose.material.icons.outlined.RadioButtonUnchecked
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.CompareArrows
import androidx.compose.material.icons.automirrored.outlined.HelpOutline
import androidx.compose.material.icons.automirrored.outlined.InsertDriveFile
import androidx.compose.material.icons.outlined.*
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.multisync.app.BuildConfig
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.multisync.app.R
import dev.multisync.app.data.RuleEntity
import dev.multisync.app.data.Settings
import dev.multisync.app.data.TaskLog
import dev.multisync.app.data.TransferRecord
import dev.multisync.app.sync.ShizukuInstaller
import dev.multisync.app.sync.ShizukuStatus
import dev.multisync.app.sync.SyncTransferState
import dev.multisync.app.sync.SyncScope
import rikka.shizuku.Shizuku
import dev.multisync.core.AppRule
import dev.multisync.core.ArchivedFile
import dev.multisync.core.BackupRule
import dev.multisync.core.CatalogRelease
import dev.multisync.core.InstalledApp
import dev.multisync.core.PRIVATE_DATA_DIR
import dev.multisync.core.RemotePrivateDataBackup
import dev.multisync.core.TransferDirection
import dev.multisync.core.TransferPhase
import dev.multisync.core.TransferProgress
import dev.multisync.core.VersionRelation
import dev.multisync.core.SyncJson
import dev.multisync.core.normalizeRemoteDirectory
import dev.multisync.core.remoteChildPath
import dev.multisync.core.applicationFolderName
import dev.multisync.core.appUploadPath
import dev.multisync.core.backupUploadPath
import dev.multisync.core.effectiveBackupPrivateData
import dev.multisync.core.effectiveMaxPrivateDataBackups
import dev.multisync.core.effectiveMaxRemoteApkVersions
import dev.multisync.core.effectivePrivateDataCompression
import dev.multisync.core.effectivePrivateDataUserId
import dev.multisync.core.effectiveVerifyMode
import dev.multisync.core.isSftpUrl
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.UUID
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import kotlinx.serialization.encodeToString
import top.yukonga.miuix.kmp.basic.*
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.theme.darkColorScheme
import top.yukonga.miuix.kmp.theme.lightColorScheme

@Composable
@OptIn(ExperimentalLayoutApi::class)
fun SyncApp(model: SyncViewModel) {
    ObserveFileAccess(model)
    ObserveLocalNetworkAccess(model)
    val settings by model.settings.collectAsStateWithLifecycle()
    val entities by model.rules.collectAsStateWithLifecycle()
    val logs by model.logs.collectAsStateWithLifecycle()
    val status by model.status.collectAsStateWithLifecycle()
    val message by model.message.collectAsStateWithLifecycle()
    val root by model.rootStatus.collectAsStateWithLifecycle()
    val apps = remember(entities) { entities.filter { it.kind == "app" }.mapNotNull { runCatching { SyncJson.decodeFromString<AppRule>(it.payload) }.getOrNull() } }
    val backups = remember(entities) { entities.filter { it.kind == "backup" }.mapNotNull { runCatching { SyncJson.decodeFromString<BackupRule>(it.payload) }.getOrNull() } }
    var tab by rememberSaveable { mutableIntStateOf(0) }
    var recordsTab by rememberSaveable { mutableStateOf("download") }
    var taskRunId by rememberSaveable { mutableStateOf(0L) }
    var detail by rememberSaveable { mutableStateOf("") }
    var appPayload by rememberSaveable { mutableStateOf("") }
    var backupPayload by rememberSaveable { mutableStateOf("") }
    var comparedPackage by rememberSaveable { mutableStateOf("") }
    var backupApkGroupKey by rememberSaveable { mutableStateOf("") }
    var privateDataRuleId by rememberSaveable { mutableStateOf("") }
    var versionFromSoftware by rememberSaveable { mutableStateOf(false) }
    var connectionFromVersions by rememberSaveable { mutableStateOf(false) }
    val appDraft = remember(appPayload) { appPayload.takeIf(String::isNotEmpty)?.let { SyncJson.decodeFromString<AppRule>(it) } }
    val backupDraft = remember(backupPayload) { backupPayload.takeIf(String::isNotEmpty)?.let { SyncJson.decodeFromString<BackupRule>(it) } }
    val pageState = rememberSaveableStateHolder()
    val activity = LocalActivity.current
    val appContext = LocalContext.current
    val dark = settings.theme == "dark" || (settings.theme == "system" && isSystemInDarkTheme())
    val labels = listOf("软件", "文件备份", "记录", "设置")
    val selectedIcons = listOf(NavIcons.SoftwareSelected, NavIcons.BackupSelected, NavIcons.TransfersSelected, NavIcons.SettingsSelected)
    val unselectedIcons = listOf(NavIcons.SoftwareOutline, NavIcons.BackupOutline, NavIcons.TransfersOutline, NavIcons.SettingsOutline)
    var hideFab by remember { mutableStateOf(false) }
    fun closeDetail() {
        detail = when {
            detail == "version" -> if (versionFromSoftware) "" else "versions"
            detail == "connection" && connectionFromVersions -> "versions"
            else -> ""
        }
        connectionFromVersions = false
    }
    fun newBackup() {
        backupPayload = SyncJson.encodeToString(BackupRule(UUID.randomUUID().toString(), "", "", settings.fileUploadPath, followUploadPath = true))
        detail = "backup"
    }
    fun selectApplication(selected: InstalledApp) {
        appPayload = SyncJson.encodeToString(apps.firstOrNull { it.packageName == selected.packageName } ?: AppRule(
            UUID.randomUUID().toString(), selected.label, selected.packageName, remoteChildPath(settings.softwareUploadPath, applicationFolderName(selected.label)),
            publish = true, subscribe = false, followUploadPath = true, applicationName = selected.label,
        ))
        detail = "app"
    }
    SideEffect { activity?.let { WindowCompat.getInsetsController(it.window, it.window.decorView).apply {
        isAppearanceLightStatusBars = !dark
        isAppearanceLightNavigationBars = !dark
    } } }
    LaunchedEffect(message) {
        if (message.isNotBlank()) {
            delay(if (message.length > 26) 6500 else 3500)
            model.dismissMessage()
        }
    }
    BackHandler(enabled = detail.isNotEmpty()) { closeDetail() }
    val updatePrompt by model.updatePrompt.collectAsStateWithLifecycle()
    val pendingInstall by model.pendingInstall.collectAsStateWithLifecycle()
    val appUpdateTransfer by model.appUpdateTransfer.collectAsStateWithLifecycle()
    var updateDialog by remember { mutableStateOf<AppUpdateState?>(null) }
    var awaitingInstallPermission by remember { mutableStateOf(false) }
    val lifecycleOwner = LocalLifecycleOwner.current
    var isResumed by remember { mutableStateOf(lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) }
    LaunchedEffect(Unit) {
        model.checkUpdateOnLaunch()
        model.checkObservedAppVersions()
        model.refreshShizuku()
    }
    DisposableEffect(Unit) {
        val shizukuListener = Shizuku.OnRequestPermissionResultListener { requestCode, _ ->
            if (requestCode == ShizukuInstaller.PERMISSION_REQUEST_CODE) model.refreshShizuku()
        }
        runCatching { Shizuku.addRequestPermissionResultListener(shizukuListener) }
        onDispose { runCatching { Shizuku.removeRequestPermissionResultListener(shizukuListener) } }
    }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> {
                    isResumed = true
                    model.setAppForeground(true)
                    model.checkObservedAppVersions()
                    model.refreshShizuku()
                }
                Lifecycle.Event.ON_PAUSE -> {
                    isResumed = false
                    model.setAppForeground(false)
                }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            model.setAppForeground(false)
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }
    LaunchedEffect(updatePrompt) { updateDialog = updatePrompt }
    LaunchedEffect(pendingInstall, isResumed) {
        val req = pendingInstall ?: return@LaunchedEffect
        if (!isResumed) return@LaunchedEffect
        val host = activity ?: appContext
        val needsUnknownSourcePermission = Build.VERSION.SDK_INT >= 26 && !appContext.packageManager.canRequestPackageInstalls()
        if (needsUnknownSourcePermission) {
            if (!awaitingInstallPermission) {
                awaitingInstallPermission = true
                runCatching {
                    val permIntent = Intent(
                        android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:${appContext.packageName}"),
                    ).apply { if (activity == null) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
                    host.startActivity(permIntent)
                    model.notifyInstallHint("请先允许「安装未知应用」，返回后将自动打开系统安装器")
                }.onFailure { err ->
                    awaitingInstallPermission = false
                    model.consumePendingInstall(req.id)
                    model.notifyInstallHint("无法打开安装权限设置：${err.message ?: ""}")
                }
            } else {
                awaitingInstallPermission = false
                model.consumePendingInstall(req.id)
                model.notifyInstallHint("未授予「安装未知应用」权限，请授权后在「记录」页点击安装包安装")
            }
            return@LaunchedEffect
        }
        awaitingInstallPermission = false
        model.consumePendingInstall(req.id)
        runCatching {
            host.startActivity(buildApkInstallIntent(req.uri, req.fileName, fromActivity = activity != null))
        }.onFailure { err ->
            model.notifyInstallHint("无法拉起系统安装器：${err.message ?: "请检查系统安装器设置"}")
        }
    }
    MiuixTheme(colors = if (dark) darkColorScheme() else lightColorScheme()) {
        BoxWithConstraints(Modifier.fillMaxSize()) {
            updateDialog?.let { prompt ->
                val current = remember(prompt.latest) { runCatching { appContext.packageManager.getPackageInfo(appContext.packageName, 0).versionName }.getOrNull().orEmpty() }
                MiuixConfirmDialog(show = true, title = "发现新版本 ${prompt.latest}",
                    message = "GitHub 上有新版本${if (current.isNotBlank()) "（当前 $current）" else ""}。是否立即更新？忽略本次后，等更高的新版本再提示。",
                    confirmText = "立即更新",
                    onConfirm = { updateDialog = null; model.dismissUpdatePrompt(); model.downloadAndInstallUpdate(prompt) },
                    onDismiss = { updateDialog = null; model.ignoreUpdate(prompt.latest) })
            }
            val wide = maxWidth >= 840.dp
            val title = when (detail) {
                "picker" -> "选择应用"
                "app" -> "软件规则"
                "backup" -> "备份规则"
                "connection" -> "OpenList 连接"
                "schedule" -> "设备与调度"
                "appearance" -> "外观"
                "file-access" -> "文件访问权限"
                "configuration-backup" -> "配置备份"
                "about" -> "关于"
                "versions" -> "版本对比"
                "files" -> "已备份文件"
                "backupRules" -> "文件备份规则"
                "taskLogs" -> "任务详情"
                "all-logs" -> "任务日志"
                "deployGuide" -> "Termux 部署 OpenList"
                "default-app-rule" -> "软件默认规则"
                "recent-tasks" -> "最近任务"
                "version" -> "版本详情"
                "backup-version" -> "版本详情"
                "private-data" -> "私有目录文件"
                else -> labels.getOrElse(tab) { "多端同步" }
            }
            val selectedPrivateDataRule = remember(apps, privateDataRuleId) { apps.firstOrNull { it.id == privateDataRuleId } }
            val headerAction: (() -> Unit)? = when {
                detail == "picker" -> ({ model.loadInstalledApps(true) })
                detail == "versions" || detail == "version" -> ({ model.loadRemoteVersions(force = true) })
                detail == "backup-version" -> ({
                    model.scanBackupApks(force = true)
                    if (settings.baseUrl.isNotBlank()) model.loadArchivedFiles(force = true)
                })
                detail == "private-data" && selectedPrivateDataRule != null -> ({ model.loadPrivateDataBackups(selectedPrivateDataRule, force = true) })
                detail == "backupRules" -> ({ newBackup() })
                else -> null
            }
            Scaffold(
                topBar = {
                    if (detail.isNotEmpty()) {
                        AppHeader(title, { closeDetail() },
                            if (detail in listOf("picker", "versions", "version", "backup-version", "private-data")) Icons.Outlined.Refresh else Icons.Outlined.Add, headerAction)
                    } else {
                        Box(Modifier.fillMaxWidth().background(MiuixTheme.colorScheme.surface).windowInsetsPadding(
                            WindowInsets.statusBars.union(WindowInsets.displayCutout).only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)))
                    }
                },
                bottomBar = { if (!wide && detail.isEmpty() && !WindowInsets.isImeVisible) NavigationBar {
                    labels.forEachIndexed { index, label ->
                        NavigationBarItem(tab == index, { tab = index; hideFab = false }, if (tab == index) selectedIcons[index] else unselectedIcons[index], label)
                    }
                } },
            ) { padding ->
                Row(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding).imePadding()) {
                    if (wide && detail.isEmpty()) NavigationRail(Modifier.fillMaxHeight(), defaultWindowInsetsPadding = false) {
                        labels.forEachIndexed { index, label ->
                            NavigationRailItem(tab == index, { tab = index; hideFab = false }, if (tab == index) selectedIcons[index] else unselectedIcons[index], label)
                        }
                    }
                    Column(Modifier.weight(1f).fillMaxHeight()) {
                        if (appUpdateTransfer.active && !(detail.isEmpty() && tab == 2)) {
                            Box(Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
                                TransferCard(appUpdateTransfer, cancel = model::cancelAppUpdateDownload, cancelLabel = "取消下载")
                            }
                        }
                        Box(Modifier.weight(1f).fillMaxWidth()) {
                            val key = when (detail) { "app" -> "app-${appDraft?.id}"; "backup" -> "backup-${backupDraft?.id}"; "version" -> "version-$comparedPackage"; "backup-version" -> "backup-version-$backupApkGroupKey"; "private-data" -> "private-data-$privateDataRuleId"; "" -> "tab-$tab"; else -> detail }
                            pageState.SaveableStateProvider(key) {
                                when (detail) {
                                    "picker" -> InstalledAppPicker(model, ::selectApplication, ::closeDetail, existingPackages = apps.map { it.packageName }.toSet(), onQuickToggle = { app, add -> model.quickToggleApp(app, add) })
                                    "app" -> appDraft?.let { AppEditor(it, model, ::closeDetail) { rule -> privateDataRuleId = rule.id; detail = "private-data" } }
                                    "backup" -> backupDraft?.let { BackupEditor(it, model, ::closeDetail) }
                                    "connection" -> ConnectionEditor(settings, model, ::closeDetail, { detail = "deployGuide" })
                                    "schedule" -> ScheduleEditor(settings, model, ::closeDetail)
                                    "appearance" -> AppearancePage(settings, model)
                                    "file-access" -> FileAccessPage(model)
                                    "configuration-backup" -> ConfigurationBackupPage(model)
                                    "about" -> AboutPage(model)
                                    "versions" -> RemoteVersionsPage(model, { comparedPackage = it; versionFromSoftware = false; detail = "version" }, { connectionFromVersions = true; detail = "connection" })
                                    "version" -> RemoteVersionDetails(model, comparedPackage, { section -> recordsTab = section; tab = 2; detail = "" })
                                    "backup-version" -> BackupApkVersionDetails(model, backupApkGroupKey)
                                    "private-data" -> selectedPrivateDataRule?.let { AppPrivateDataPage(it, model) }
                                    "files" -> ArchivedFilesPage(model, { newBackup() }, { detail = "backupRules" }, { backupPayload = SyncJson.encodeToString(it); detail = "backup" }, { id -> taskRunId = id; detail = "taskLogs" })
                                    "backupRules" -> BackupPage(backups, ::newBackup, { backupPayload = SyncJson.encodeToString(it); detail = "backup" })
                                    "taskLogs" -> TaskLogsPage(logs.filter { it.runId == taskRunId }, model)
                                    "all-logs" -> LogViewerPage(logs, model)
                                    "deployGuide" -> DeployGuidePage()
                                    "default-app-rule" -> DefaultAppRulePage(model, ::closeDetail)
                                    "recent-tasks" -> RecentTasksPage(logs) { id -> taskRunId = id; detail = "taskLogs" }
                                    else -> when (tab) {
                                        0 -> SoftwarePage(apps, model, { detail = "picker" },
                                            { comparedPackage = it; versionFromSoftware = true; detail = "version" },
                                            { section -> recordsTab = section; tab = 2; detail = "" }, { model.uploadLocalApk(it) }, { appPayload = SyncJson.encodeToString(it); detail = "app" }, { id -> taskRunId = id; detail = "taskLogs" }, { rule -> privateDataRuleId = rule.id; detail = "private-data" }, { groupKey -> backupApkGroupKey = groupKey; detail = "backup-version" }, { hideFab = it })
                                        1 -> ArchivedFilesPage(model, { newBackup() }, { detail = "backupRules" }, { backupPayload = SyncJson.encodeToString(it); detail = "backup" }, { id -> taskRunId = id; detail = "taskLogs" })
                                        2 -> TransfersPage(model, recordsTab) { recordsTab = it }
                                        3 -> SettingsHub(settings, root, model) { detail = it }
                                    }
                                }
                            }
                            if (detail.isEmpty() && !hideFab && (tab == 0 || tab == 1)) {
                                ScopeTaskButton(model, if (tab == 0) SyncScope.APPS else SyncScope.BACKUPS,
                                    Modifier.align(Alignment.BottomEnd).padding(end = 20.dp, bottom = 86.dp))
                                Box(Modifier.align(Alignment.BottomEnd).padding(end = 20.dp, bottom = 20.dp).size(54.dp)
                                    .clip(CircleShape).background(MiuixTheme.colorScheme.primary)
                                    .clickable { if (tab == 0) detail = "picker" else newBackup() }, contentAlignment = Alignment.Center) {
                                    Icon(Icons.Outlined.Add, if (tab == 0) "添加软件" else "添加文件备份规则", Modifier.size(28.dp), tint = Color.White)
                                }
                            }
                            var visibleMessage by remember { mutableStateOf("") }
                            if (message.isNotBlank()) visibleMessage = message
                            androidx.compose.animation.AnimatedVisibility(
                                visible = message.isNotBlank(),
                                enter = fadeIn() + slideInVertically { -it / 2 },
                                exit = fadeOut() + slideOutVertically { -it / 2 },
                                modifier = Modifier
                                    .align(Alignment.TopCenter)
                                    .padding(horizontal = 16.dp, vertical = 8.dp),
                            ) {
                                val shape = RoundedCornerShape(16.dp)
                                Row(
                                    modifier = Modifier
                                        .widthIn(max = 520.dp)
                                        .fillMaxWidth()
                                        .shadow(8.dp, shape)
                                        .clip(shape)
                                        .background(MiuixTheme.colorScheme.surface)
                                        .border(0.8.dp, MiuixTheme.colorScheme.outline.copy(alpha = 0.25f), shape)
                                        .padding(start = 14.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    AppText(
                                        visibleMessage,
                                        Modifier.weight(1f),
                                        size = 12.sp,
                                        color = MiuixTheme.colorScheme.primary,
                                        maxLines = 3,
                                    )
                                    IconButton(onClick = model::dismissMessage) {
                                        Icon(Icons.Outlined.Close, "关闭提示", Modifier.size(18.dp))
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun AppHeader(title: String, back: (() -> Unit)?, actionIcon: ImageVector, action: (() -> Unit)?) {
    Column(Modifier.background(MiuixTheme.colorScheme.surface).windowInsetsPadding(
        WindowInsets.statusBars.union(WindowInsets.displayCutout).only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))) {
        Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(start = if (back == null) 16.dp else 4.dp, end = 8.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            if (back != null) IconButton(onClick = back) { Icon(Icons.AutoMirrored.Outlined.ArrowBack, "返回", Modifier.size(22.dp)) }
            AppText(title, Modifier.weight(1f), size = 18.sp, weight = FontWeight.SemiBold, maxLines = 1)
            if (action != null) IconButton(onClick = action) { Icon(actionIcon, if (actionIcon == Icons.Outlined.Refresh) "刷新" else "添加规则", Modifier.size(23.dp)) }
        }
    }
}

@Composable
private fun PageColumn(content: @Composable ColumnScope.() -> Unit) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        Column(Modifier.widthIn(max = 680.dp).fillMaxWidth().verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(12.dp), content = content)
    }
}

@Composable
private fun EditorLayout(label: String, save: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxSize()) {
        Box(Modifier.weight(1f).fillMaxWidth()) { PageColumn(content) }
        FooterAction(label, save)
    }
}

@Composable
private fun EmptyCard(title: String, description: String, icon: ImageVector, action: String? = null, onClick: () -> Unit = {}) {
    UiCard {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Icon(icon, null, Modifier.size(28.dp), tint = MiuixTheme.colorScheme.primary)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                AppText(title, weight = FontWeight.SemiBold)
                AppText(description, size = 12.sp, color = MiuixTheme.colorScheme.onSurfaceVariantSummary, maxLines = 3)
            }
        }
        if (action != null) { Spacer(Modifier.height(14.dp)); ActionButton(action, onClick, Modifier.fillMaxWidth()) }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun SoftwarePage(rules: List<AppRule>, model: SyncViewModel, add: () -> Unit,
    viewVersion: (String) -> Unit, openRecords: (String) -> Unit, uploadLocal: (AppRule) -> Unit, editRule: (AppRule) -> Unit,
    openTaskDetail: (Long) -> Unit = {}, openPrivateData: (AppRule) -> Unit = {}, openBackupVersion: (String) -> Unit = {},
    onSelectionModeChange: (Boolean) -> Unit = {}) {
    val state by model.remoteVersions.collectAsStateWithLifecycle()
    val settings by model.settings.collectAsStateWithLifecycle()
    val defaultAppRule by model.defaultAppRule.collectAsStateWithLifecycle()
    val installed by model.installedApps.collectAsStateWithLifecycle()
    val downloads by model.apkDownloads.collectAsStateWithLifecycle()
    val uploading by model.uploadingRules.collectAsStateWithLifecycle()
    val backupApks by model.backupApks.collectAsStateWithLifecycle()
    val archivedState by model.archivedFiles.collectAsStateWithLifecycle()
    val fileDownloads by model.fileDownloads.collectAsStateWithLifecycle()
    val appsTask by model.appsTask.collectAsStateWithLifecycle()
    val logs by model.logs.collectAsStateWithLifecycle()
    val latestSoftwareTask = remember(logs) { logs.firstOrNull { it.stage == "本轮汇总" && it.ruleName == "软件检查" } }
    var softwareTab by rememberSaveable { mutableIntStateOf(0) }
    var statusFilter by rememberSaveable { mutableStateOf("all") }
    var selectedPkgs by remember { mutableStateOf<Set<String>>(emptySet()) }
    val selectionMode = softwareTab == 0 && selectedPkgs.isNotEmpty()
    LaunchedEffect(selectionMode) { onSelectionModeChange(selectionMode) }
    DisposableEffect(Unit) { onDispose { onSelectionModeChange(false) } }
    fun togglePkg(pkg: String) { selectedPkgs = if (pkg in selectedPkgs) selectedPkgs - pkg else selectedPkgs + pkg }
    BackHandler(enabled = selectionMode) { selectedPkgs = emptySet() }
    val orderedRules = remember(rules, state.comparisons) {
        rules.sortedBy { rule ->
            val rel = state.comparisons.firstOrNull { it.local.packageName == rule.packageName }?.relation
            when (rel) {
                VersionRelation.REMOTE_NEWER -> 0
                VersionRelation.LOCAL_NEWER -> 1
                VersionRelation.SAME -> 2
                VersionRelation.NO_REMOTE -> 3
                null -> 4
            }
        }
    }
    fun ruleCategory(rule: AppRule): String {
        val cmp = state.comparisons.firstOrNull { it.local.packageName == rule.packageName }
        val localInstalled = cmp?.local ?: installed.firstOrNull { it.packageName == rule.packageName }
        val remoteMissing = cmp?.latest == null && state.loaded && !state.loading && state.error.isBlank() && state.problems.isEmpty()
        return when {
            cmp?.relation == VersionRelation.REMOTE_NEWER -> "update"
            cmp?.relation == VersionRelation.LOCAL_NEWER || (localInstalled != null && remoteMissing) -> "upload"
            cmp?.relation == VersionRelation.SAME -> "synced"
            else -> "other"
        }
    }
    val updateCount = remember(orderedRules, state, installed) { orderedRules.count { ruleCategory(it) == "update" } }
    val uploadCount = remember(orderedRules, state, installed) { orderedRules.count { ruleCategory(it) == "upload" } }
    val syncedCount = remember(orderedRules, state, installed) { orderedRules.count { ruleCategory(it) == "synced" } }
    val filteredRules = remember(orderedRules, statusFilter, state, installed) {
        when (statusFilter) {
            "update" -> orderedRules.filter { ruleCategory(it) == "update" }
            "upload" -> orderedRules.filter { ruleCategory(it) == "upload" }
            "synced" -> orderedRules.filter { ruleCategory(it) == "synced" }
            else -> orderedRules
        }
    }
    val installedPackages = remember(installed) { installed.map { it.packageName }.toSet() }
    val remoteOnlyApps = remember(state.allVersions, installedPackages) {
        if (installedPackages.isEmpty()) emptyList()
        else state.allVersions
            .filter { it.release.packageName !in installedPackages }
            .groupBy { it.release.packageName }
            .map { (_, list) ->
                val sorted = list.sortedWith(
                    compareByDescending<CatalogRelease> { it.release.versionCode }
                        .thenByDescending { it.release.publishedAt }
                )
                sorted.first() to sorted.size
            }
            .sortedBy { it.first.release.label.lowercase() }
    }
    val remoteBackupApks = remember(archivedState.files) {
        archivedState.files.filter { f ->
            val rel = f.record.relativePath.ifBlank { f.record.originalName }
            rel.endsWith(".apk", ignoreCase = true)
        }
    }
    val backupGroups = remember(backupApks, remoteBackupApks, installed, fileDownloads) {
        buildBackupApkGroups(backupApks, remoteBackupApks, installed, fileDownloads)
    }
    val destination = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/vnd.android.package-archive"), model::startApkDownload)
    val locale = LocalConfiguration.current.locales[0]
    LaunchedEffect(settings.baseUrl, settings.softwareUploadPath) {
        model.observeApkDownloads()
        if (settings.baseUrl.isNotBlank()) model.loadRemoteVersions(silent = true)
        else model.loadInstalledApps(force = true)
        model.scanBackupApks()
    }
    LaunchedEffect(softwareTab, settings.baseUrl, settings.fileUploadPath) {
        if (softwareTab == 2) {
            model.scanBackupApks(force = false)
            model.showCachedArchivedFiles()
            if (settings.baseUrl.isNotBlank()) model.loadArchivedFiles(force = false, silent = true)
        }
    }
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
    Column(Modifier.widthIn(max = 680.dp).fillMaxSize()) {
        appsTask?.let { task ->
            Box(Modifier.fillMaxWidth().padding(start = 16.dp, top = 10.dp, end = 16.dp, bottom = 2.dp)) {
                TransferCard(task, cancel = task.cancellationAction(model::cancelAppsSync),
                    onClick = { openRecords(if (task.direction == TransferDirection.DOWNLOAD) "download" else "upload") })
            }
        }
        LazyColumn(Modifier.weight(1f).fillMaxWidth(),
            contentPadding = PaddingValues(start = 16.dp, top = 10.dp, end = 16.dp, bottom = if (selectionMode) 140.dp else 156.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            item {
                SegmentedControl(
                    items = listOf("本地" to rules.size, "远端" to remoteOnlyApps.size, "备份" to backupGroups.size),
                    selectedIndex = softwareTab,
                    onSelect = { softwareTab = it; selectedPkgs = emptySet() },
                )
            }
        if (appsTask == null && latestSoftwareTask != null && softwareTab == 0) {
            item {
                Card(Modifier.fillMaxWidth().clickable { openTaskDetail(latestSoftwareTask.runId) },
                    insideMargin = PaddingValues(12.dp), cornerRadius = 16.dp) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        AppText("最近软件检查", Modifier.weight(1f), size = 12.sp, weight = FontWeight.Medium)
                        AppText("${formatTime(latestSoftwareTask.time, locale)} · 详情 ›", size = 11.sp, color = MiuixTheme.colorScheme.primary)
                    }
                    Spacer(Modifier.height(4.dp))
                    AppText(latestSoftwareTask.message, size = 11.sp, color = MiuixTheme.colorScheme.onSurfaceVariantSummary, maxLines = 2)
                }
            }
        }
        if (softwareTab == 0) {
            item {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    AppText(if (state.loading) "正在读取远端 ${state.completedDirectories}/${state.totalDirectories}"
                        else if (state.checkedAt > 0) "${formatTime(state.checkedAt, locale)} 检查 · ${rules.size} 条规则" else "点击刷新读取远端版本",
                        Modifier.weight(1f), size = 11.sp, color = MiuixTheme.colorScheme.onSurfaceVariantSummary, maxLines = 2)
                    PillActionButton(if (state.loading) "读取中…" else "刷新", { model.loadRemoteVersions(force = true) }, primary = false, enabled = !state.loading)
                }
            }
            if (rules.isNotEmpty()) {
                item {
                    FilterChipRow(
                        chips = listOf(
                            Triple("all", "全部", rules.size),
                            Triple("update", "可更新", updateCount),
                            Triple("upload", "待上传", uploadCount),
                            Triple("synced", "已最新", syncedCount),
                        ),
                        selectedKey = statusFilter,
                        onSelect = { statusFilter = it },
                    )
                }
            }
            if (state.error.isNotBlank()) item { UiCard { AppText(state.error, size = 12.sp, maxLines = 4) } }
            if (rules.isEmpty()) {
                item { EmptyCard("添加要同步的软件", "选择已安装应用，设置发布或订阅。", Icons.Outlined.GridView, "选择软件", add) }
            } else if (filteredRules.isEmpty()) {
                item {
                    UiCard {
                        AppText("当前筛选条件下暂无软件", size = 13.sp, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
                    }
                }
            } else {
                items(filteredRules, key = { it.id }) { rule ->
                    val isSelected = selectionMode && rule.packageName in selectedPkgs
                    val ownPackage = LocalContext.current.packageName
                    val cmp = state.comparisons.firstOrNull { it.local.packageName == rule.packageName }
                    val localInstalled = cmp?.local ?: installed.firstOrNull { it.packageName == rule.packageName }
                    val latest = cmp?.latest
                    val remoteMissing = latest == null && state.loaded && !state.loading && state.error.isBlank() && state.problems.isEmpty()
                    val hasPrivateData = rule.packageName != ownPackage && (rule.effectiveBackupPrivateData(defaultAppRule) || rule.packageName in state.privateDataPackages)
                    val (badgeText, badgeColor) = when {
                        cmp?.relation == VersionRelation.REMOTE_NEWER && cmp.compatibleUpdate != null -> "可更新" to MiuixTheme.colorScheme.primary
                        cmp?.relation == VersionRelation.REMOTE_NEWER -> "有新版" to StatusRed
                        cmp?.relation == VersionRelation.LOCAL_NEWER || (localInstalled != null && remoteMissing) -> "待上传" to StatusAmber
                        cmp?.relation == VersionRelation.SAME -> "已最新" to StatusGreen
                        else -> "" to MiuixTheme.colorScheme.onSurfaceVariantSummary
                    }
                    val localVer = localInstalled?.let { it.versionName.ifBlank { it.versionCode.toString() } }
                    val remoteVer = latest?.release?.let { it.versionName.ifBlank { it.versionCode.toString() } }
                    val versionLine = when {
                        localVer != null && remoteVer != null && cmp.relation == VersionRelation.SAME -> "v$localVer"
                        localVer != null && remoteVer != null -> "v$localVer → v$remoteVer"
                        localVer != null -> "本机 v$localVer"
                        remoteVer != null -> "远端 v$remoteVer"
                        else -> "未安装"
                    }
                    val cardModifier = Modifier
                        .fillMaxWidth()
                        .then(
                            if (isSelected) Modifier.border(1.5.dp, MiuixTheme.colorScheme.primary, RoundedCornerShape(18.dp))
                            else Modifier,
                        )
                        .combinedClickable(
                            onClick = { if (selectionMode) togglePkg(rule.packageName) else viewVersion(rule.packageName) },
                            onLongClick = { selectedPkgs = selectedPkgs + rule.packageName },
                        )
                    Card(cardModifier, insideMargin = PaddingValues(12.dp), cornerRadius = 18.dp) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            if (selectionMode) {
                                Icon(
                                    if (isSelected) Icons.Outlined.CheckCircle else Icons.Outlined.RadioButtonUnchecked,
                                    null,
                                    Modifier.size(22.dp),
                                    tint = if (isSelected) MiuixTheme.colorScheme.primary else MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                )
                            }
                            Box(Modifier.clip(RoundedCornerShape(12.dp)).clickable { if (selectionMode) togglePkg(rule.packageName) else editRule(rule) }) {
                                ApplicationIcon(model, rule.packageName, rule.name, 42.dp)
                            }
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    AppText(rule.name, Modifier.weight(1f, fill = false), size = 15.sp, weight = FontWeight.SemiBold, maxLines = 1)
                                    if (badgeText.isNotBlank()) StatusPill(badgeText, badgeColor)
                                }
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    AppText(versionLine, size = 12.sp, color = MiuixTheme.colorScheme.onSurfaceVariantSummary, maxLines = 1)
                                    if (hasPrivateData) {
                                        AppText("· 私有数据", size = 11.sp, color = MiuixTheme.colorScheme.primary, maxLines = 1)
                                    }
                                }
                            }
                            if (!selectionMode) {
                                if (hasPrivateData) {
                                    IconButton(onClick = { openPrivateData(rule) }, modifier = Modifier.size(34.dp)) {
                                        Icon(Icons.Outlined.Folder, "私有目录文件", Modifier.size(20.dp), tint = MiuixTheme.colorScheme.primary)
                                    }
                                }
                                when {
                                    cmp?.relation == VersionRelation.LOCAL_NEWER || (localInstalled != null && remoteMissing) ->
                                        if (rule.packageName in uploading) PillActionButton("上传中", { openRecords("upload") }, tint = MiuixTheme.colorScheme.primary)
                                        else PillActionButton("上传", { uploadLocal(rule) }, tint = StatusAmber)
                                    cmp?.relation == VersionRelation.REMOTE_NEWER && latest != null ->
                                        if (downloads[rule.packageName]?.active == true) PillActionButton("下载中", { openRecords("download") }, tint = MiuixTheme.colorScheme.primary)
                                        else PillActionButton("更新", { model.requestApkDownload(latest) { name -> destination.launch(name) } }, primary = true)
                                    latest != null ->
                                        if (downloads[rule.packageName]?.active == true) PillActionButton("下载中", { openRecords("download") }, tint = MiuixTheme.colorScheme.primary)
                                        else PillActionButton("详情", { viewVersion(rule.packageName) }, primary = false)
                                    else -> PillActionButton("设置", { editRule(rule) }, primary = false)
                                }
                            }
                        }
                    }
                }
            }
        } else if (softwareTab == 1) {
            item {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    AppText(if (state.loading) "正在读取远端 ${state.completedDirectories}/${state.totalDirectories}"
                        else if (state.checkedAt > 0) "共 ${remoteOnlyApps.size} 个远端软件 · ${formatTime(state.checkedAt, locale)} 检查"
                        else "点击刷新读取其他设备上传的软件",
                        Modifier.weight(1f), size = 11.sp, color = MiuixTheme.colorScheme.onSurfaceVariantSummary, maxLines = 2)
                    PillActionButton(if (state.loading) "读取中…" else "刷新", { model.loadRemoteVersions(force = true) }, primary = false, enabled = !state.loading)
                }
            }
            if (state.error.isNotBlank()) item { UiCard { AppText(state.error, size = 12.sp, maxLines = 4) } }
            if (remoteOnlyApps.isEmpty() && !state.loading) {
                item {
                    UiCard {
                        AppText(
                            if (state.loaded) "暂无其他设备上传且本机未安装的软件" else "尚未读取远端版本，请点击刷新",
                            size = 13.sp, color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                    }
                }
            } else if (remoteOnlyApps.isNotEmpty()) {
                items(remoteOnlyApps, key = { it.first.release.packageName }) { (latest, versionCount) ->
                    val rel = latest.release
                    val publisher = rel.publisherName.ifBlank { if (rel.publisherId == settings.deviceId) settings.deviceName.ifBlank { "本机" } else "其他设备" }
                    Card(
                        Modifier.fillMaxWidth().clickable { viewVersion(rel.packageName) },
                        insideMargin = PaddingValues(12.dp),
                        cornerRadius = 18.dp,
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            ApplicationIcon(model, rel.packageName, rel.label.ifBlank { rel.packageName }, 42.dp)
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    AppText(rel.label.ifBlank { rel.packageName }, Modifier.weight(1f, fill = false), size = 15.sp, weight = FontWeight.SemiBold, maxLines = 1)
                                    if (versionCount > 1) StatusPill("${versionCount}版本", MiuixTheme.colorScheme.primary)
                                }
                                AppText("v${rel.versionName.ifBlank { rel.versionCode.toString() }} · ${fmtBytes(rel.size, locale)} · $publisher",
                                    size = 12.sp, color = MiuixTheme.colorScheme.onSurfaceVariantSummary, maxLines = 1)
                            }
                            if (downloads[rel.packageName]?.active == true) {
                                PillActionButton("下载中", { openRecords("download") }, tint = MiuixTheme.colorScheme.primary)
                            } else {
                                PillActionButton("下载", { model.requestApkDownload(latest) { name -> destination.launch(name) } }, primary = true)
                            }
                        }
                    }
                }
            }
        } else {
            item {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    AppText(
                        if (archivedState.loading) "正在读取文件备份中的安装包…"
                        else "共 ${backupGroups.size} 个软件 · 本地 ${backupApks.size} · 远端 ${remoteBackupApks.size}",
                        Modifier.weight(1f), size = 11.sp, color = MiuixTheme.colorScheme.onSurfaceVariantSummary, maxLines = 2,
                    )
                    PillActionButton(if (archivedState.loading) "读取中…" else "刷新", {
                        model.scanBackupApks(force = true)
                        if (settings.baseUrl.isNotBlank()) model.loadArchivedFiles(force = true)
                    }, primary = false, enabled = !archivedState.loading)
                }
            }
            if (archivedState.error.isNotBlank()) item { UiCard { AppText(archivedState.error, size = 12.sp, maxLines = 4) } }
            if (backupGroups.isNotEmpty()) {
                items(backupGroups, key = { it.groupKey }) { group ->
                    val latest = group.items.first()
                    val latestRemote = latest.remoteFile
                    val latestDl = latestRemote?.let { f ->
                        fileDownloads[f.record.sha256 + "|" + f.record.relativePath + "|" + f.record.originalName]
                    }
                    val localCount = group.items.count { it.localApk != null }
                    val remoteCount = group.items.count { it.remoteFile != null }
                    val sourceSummary = buildList {
                        if (localCount > 0) add("本地 $localCount")
                        if (remoteCount > 0) add("远端 $remoteCount")
                    }.joinToString(" · ")
                    Card(
                        Modifier.fillMaxWidth().clickable { openBackupVersion(group.groupKey) },
                        insideMargin = PaddingValues(12.dp),
                        cornerRadius = 18.dp,
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            ApplicationIcon(model, group.packageName, group.displayName, 42.dp, apkPath = group.iconApkPath)
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    AppText(group.displayName, Modifier.weight(1f, fill = false), size = 15.sp, weight = FontWeight.SemiBold, maxLines = 1)
                                    if (group.items.size > 1) StatusPill("${group.items.size}版", MiuixTheme.colorScheme.primary)
                                }
                                AppText(
                                    "${latest.versionLabel.ifBlank { latest.fileName }} · ${fmtBytes(latest.size, locale)}${if (sourceSummary.isNotBlank()) " · $sourceSummary" else ""}",
                                    size = 12.sp,
                                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                    maxLines = 1,
                                )
                                if (latestDl?.status == "下载失败" && latestDl.error.isNotBlank()) {
                                    AppText(latestDl.error, size = 11.sp, color = StatusRed, maxLines = 1)
                                }
                            }
                            if (latest.localApk != null) {
                                PillActionButton("安装", { model.installLocalApk(latest.localApk.path) }, primary = true)
                            } else if (latestRemote != null) {
                                val saved = latestDl?.savedPath.orEmpty()
                                if (saved.isNotBlank()) {
                                    PillActionButton(
                                        if (saved.endsWith(".apks", true)) "装分包" else "安装",
                                        { if (saved.endsWith(".apks", true)) model.installApksBundle(saved) else model.installLocalApk(saved) },
                                        primary = true,
                                    )
                                } else {
                                    val btnLabel = when {
                                        latestDl?.active == true -> if (latestDl.total > 0) "${(latestDl.done * 100 / latestDl.total)}%" else "下载中"
                                        latestDl?.status == "已下载" -> "重下"
                                        else -> "下载"
                                    }
                                    PillActionButton(btnLabel, { model.downloadArchivedFile(latestRemote) }, primary = latestDl?.active != true)
                                }
                            }
                        }
                    }
                }
            }
            if (!archivedState.loading && backupGroups.isEmpty()) {
                item { UiCard { AppText("文件备份中暂无 APK 安装包", size = 13.sp, color = MiuixTheme.colorScheme.onSurfaceVariantSummary) } }
            }
        }
    }
    }
    if (selectionMode) {
        val selRules = rules.filter { it.packageName in selectedPkgs }
        val allSel = filteredRules.isNotEmpty() && filteredRules.all { it.packageName in selectedPkgs }
        FloatingSelectionBar(
            selectedCount = selectedPkgs.size,
            allSelected = allSel,
            onToggleAll = {
                selectedPkgs = if (allSel) emptySet() else filteredRules.map { it.packageName }.toSet()
            },
            onCancel = { selectedPkgs = emptySet() },
            modifier = Modifier.align(Alignment.BottomCenter),
        ) {
            ActionButton("上传选中(${selectedPkgs.size})", { selectedPkgs = emptySet(); model.uploadSelectedApks(selRules) }, Modifier.weight(1f), compact = true)
            ActionButton("下载选中(${selectedPkgs.size})", {
                val lats = selRules.mapNotNull { r -> state.comparisons.firstOrNull { it.local.packageName == r.packageName }?.latest }
                selectedPkgs = emptySet(); model.downloadSelectedApks(lats)
            }, Modifier.weight(1f), compact = true, primary = false)
        }
    }
    }
}

private data class BackupApkEntry(
    val id: String,
    val displayName: String,
    val groupKey: String,
    val packageName: String,
    val versionLabel: String,
    val versionCode: Long,
    val size: Long,
    val time: Long,
    val fileName: String,
    val iconApkPath: String,
    val localApk: BackupApk? = null,
    val remoteFile: ArchivedFile? = null,
)

private data class BackupApkGroup(
    val groupKey: String,
    val displayName: String,
    val packageName: String,
    val iconApkPath: String,
    val items: List<BackupApkEntry>,
)

private val backupApkNameVersionRegex = Regex("""^(.+?)[\s_-]+([vV]?\d+(?:\.\d+)*(?:[._-][A-Za-z0-9._+-]+|\s*\(\d+\))?)$""")
private val backupApkParenVersionRegex = Regex("""^(.+?)\s*\(([vV]?\d+(?:\.\d+)*(?:[._-][A-Za-z0-9._+-]+)?)\)$""")
private val backupApkAttachedVRegex = Regex("""^(.+?)([vV]\d+\.\d+(?:\.\d+)*(?:[._-][A-Za-z0-9._+-]+)?)$""")
private val backupApkPureVersionRegex = Regex("""^[vV]?\d+(?:\.\d+)*(?:[._-][A-Za-z0-9._+-]+|\s*\(\d+\))?$""")
private val backupApkDigitsRegex = Regex("""\d+""")

private fun parseBackupApkName(fileName: String, relativePath: String = ""): Pair<String, String> {
    val cleanFile = fileName.trim()
    val stem = if (cleanFile.endsWith(".apk", ignoreCase = true)) cleanFile.dropLast(4).trim() else cleanFile
    if (stem.isEmpty()) return "未命名安装包" to ""
    for (regex in listOf(backupApkNameVersionRegex, backupApkParenVersionRegex, backupApkAttachedVRegex)) {
        val matched = regex.matchEntire(stem)
        if (matched != null) {
            val base = matched.groupValues[1].trim(' ', '_', '-', '.')
            val version = matched.groupValues[2].trim()
            if (base.isNotBlank()) return base to version
        }
    }
    if (backupApkPureVersionRegex.matches(stem)) {
        val parent = relativePath.trim().trim('/').substringBeforeLast('/', "").substringAfterLast('/').trim()
        if (parent.isNotBlank()) return parent to stem
    }
    return stem to ""
}

private fun compareBackupVersionsDesc(a: String, b: String): Int {
    val numsA = backupApkDigitsRegex.findAll(a).mapNotNull { it.value.toLongOrNull() }.toList()
    val numsB = backupApkDigitsRegex.findAll(b).mapNotNull { it.value.toLongOrNull() }.toList()
    if (numsA.isEmpty() && numsB.isEmpty()) return 0
    val count = maxOf(numsA.size, numsB.size)
    for (i in 0 until count) {
        val va = numsA.getOrElse(i) { 0L }
        val vb = numsB.getOrElse(i) { 0L }
        if (va != vb) return vb.compareTo(va)
    }
    return 0
}

private fun buildBackupApkGroups(
    backupApks: List<BackupApk>,
    remoteBackupApks: List<ArchivedFile>,
    installed: List<InstalledApp>,
    fileDownloads: Map<String, FileDownloadState>,
): List<BackupApkGroup> {
    val installedByKey = linkedMapOf<String, InstalledApp>()
    for (app in installed) {
        installedByKey.putIfAbsent(app.label.trim().lowercase(), app)
        installedByKey.putIfAbsent(applicationFolderName(app.label).trim().lowercase(), app)
        installedByKey.putIfAbsent(app.packageName.trim().lowercase(), app)
    }
    val localByFileName = linkedMapOf<String, BackupApk>()
    for (apk in backupApks) {
        localByFileName.putIfAbsent(File(apk.path).name.lowercase(), apk)
    }
    val entries = mutableListOf<BackupApkEntry>()
    for (apk in backupApks) {
        val fileName = File(apk.path).name
        val parsed = parseBackupApkName(fileName)
        val displayName = apk.label.trim().ifBlank { parsed.first }
        val groupKey = displayName.trim().lowercase()
        val modified = runCatching { File(apk.path).lastModified() }.getOrDefault(0L)
        entries.add(
            BackupApkEntry(
                id = "local:${apk.path}",
                displayName = displayName,
                groupKey = groupKey,
                packageName = apk.packageName,
                versionLabel = versionLabel(apk.versionName, apk.versionCode),
                versionCode = apk.versionCode,
                size = apk.size,
                time = modified,
                fileName = fileName,
                iconApkPath = apk.path,
                localApk = apk,
            ),
        )
    }
    for (file in remoteBackupApks) {
        val rec = file.record
        val rel = rec.relativePath.ifBlank { rec.originalName }
        val fileName = rel.substringAfterLast('/')
        val matchedLocal = localByFileName[fileName.lowercase()]
        val (parsedName, parsedVersion) = parseBackupApkName(fileName, rel)
        val displayName = matchedLocal?.label?.trim()?.takeIf { it.isNotBlank() } ?: parsedName.ifBlank { fileName.ifBlank { "未命名安装包" } }
        val groupKey = displayName.trim().lowercase()
        val matchedInstalled = installedByKey[groupKey] ?: installedByKey[applicationFolderName(displayName).trim().lowercase()]
        val dlKey = rec.sha256 + "|" + rec.relativePath + "|" + rec.originalName
        val savedPath = fileDownloads[dlKey]?.savedPath.orEmpty()
        entries.add(
            BackupApkEntry(
                id = "remote:${file.directory}|${rec.sha256}|${rec.relativePath}|${rec.archivedAt}",
                displayName = displayName,
                groupKey = groupKey,
                packageName = matchedLocal?.packageName ?: matchedInstalled?.packageName.orEmpty(),
                versionLabel = matchedLocal?.let { versionLabel(it.versionName, it.versionCode) } ?: parsedVersion,
                versionCode = matchedLocal?.versionCode ?: 0L,
                size = rec.size,
                time = rec.archivedAt,
                fileName = fileName.ifBlank { "未命名安装包" },
                iconApkPath = savedPath.ifBlank { matchedLocal?.path.orEmpty() },
                remoteFile = file,
            ),
        )
    }
    return entries.groupBy { it.groupKey }.map { (key, list) ->
        val sorted = list.sortedWith { a, b ->
            when {
                a.versionCode > 0 && b.versionCode > 0 && a.versionCode != b.versionCode -> b.versionCode.compareTo(a.versionCode)
                else -> {
                    val verCmp = compareBackupVersionsDesc(a.versionLabel, b.versionLabel)
                    if (verCmp != 0) verCmp else b.time.compareTo(a.time)
                }
            }
        }
        val bestName = sorted.firstOrNull { it.localApk != null }?.displayName ?: sorted.first().displayName
        val pkg = sorted.firstOrNull { it.packageName.isNotBlank() }?.packageName.orEmpty()
        val iconPath = sorted.firstOrNull { it.iconApkPath.isNotBlank() }?.iconApkPath.orEmpty()
        BackupApkGroup(
            groupKey = key,
            displayName = bestName,
            packageName = pkg,
            iconApkPath = iconPath,
            items = sorted,
        )
    }.sortedBy { it.displayName.lowercase() }
}

@Composable
private fun BackupApkVersionDetails(model: SyncViewModel, groupKey: String) {
    val locale = LocalConfiguration.current.locales[0]
    val backupApks by model.backupApks.collectAsStateWithLifecycle()
    val archivedState by model.archivedFiles.collectAsStateWithLifecycle()
    val installed by model.installedApps.collectAsStateWithLifecycle()
    val fileDownloads by model.fileDownloads.collectAsStateWithLifecycle()
    val settings by model.settings.collectAsStateWithLifecycle()
    val remoteBackupApks = remember(archivedState.files) {
        archivedState.files.filter { f ->
            val rel = f.record.relativePath.ifBlank { f.record.originalName }
            rel.endsWith(".apk", ignoreCase = true)
        }
    }
    val group = remember(backupApks, remoteBackupApks, installed, fileDownloads, groupKey) {
        buildBackupApkGroups(backupApks, remoteBackupApks, installed, fileDownloads).firstOrNull { it.groupKey == groupKey }
    }
    LaunchedEffect(Unit) {
        model.loadInstalledApps(force = false)
        model.scanBackupApks(force = false)
        model.showCachedArchivedFiles()
        if (settings.baseUrl.isNotBlank()) model.loadArchivedFiles(force = false, silent = true)
    }
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        LazyColumn(
            Modifier.widthIn(max = 680.dp).fillMaxSize(),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (group == null) {
                item {
                    UiCard {
                        AppText(
                            if (archivedState.loading) "正在读取备份文件中的版本…" else "未找到此备份软件，请返回列表刷新",
                            size = 13.sp,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                    }
                }
            } else {
                val localCount = group.items.count { it.localApk != null }
                val remoteCount = group.items.count { it.remoteFile != null }
                item {
                    UiCard {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            ApplicationIcon(model, group.packageName, group.displayName, 44.dp, apkPath = group.iconApkPath)
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                AppText(group.displayName, size = 16.sp, weight = FontWeight.SemiBold, maxLines = 2)
                                if (group.packageName.isNotBlank()) {
                                    AppText(group.packageName, size = 12.sp, color = MiuixTheme.colorScheme.onSurfaceVariantSummary, maxLines = 2)
                                }
                                AppText(
                                    "共 ${group.items.size} 个版本 · 本地 $localCount 个 · 远端 $remoteCount 个",
                                    size = 12.sp,
                                    color = MiuixTheme.colorScheme.primary,
                                    maxLines = 2,
                                )
                            }
                        }
                    }
                }
                item { SectionLabel("全部版本（${group.items.size}）") }
                items(group.items, key = { it.id }) { entry ->
                    val localApk = entry.localApk
                    val remoteFile = entry.remoteFile
                    val dl = remoteFile?.let { f ->
                        fileDownloads[f.record.sha256 + "|" + f.record.relativePath + "|" + f.record.originalName]
                    }
                    UiCard {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            ApplicationIcon(
                                model,
                                entry.packageName.ifBlank { group.packageName },
                                group.displayName,
                                36.dp,
                                apkPath = entry.iconApkPath.ifBlank { group.iconApkPath },
                            )
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                AppText(entry.versionLabel.ifBlank { entry.fileName }, weight = FontWeight.SemiBold, maxLines = 2)
                                AppText(
                                    if (localApk != null) "本地文件备份" else "远端文件备份",
                                    size = 11.sp,
                                    color = MiuixTheme.colorScheme.primary,
                                )
                            }
                        }
                        Spacer(Modifier.height(10.dp))
                        BackupDetailRow("安装包文件", entry.fileName)
                        BackupDetailRow("文件大小", fmtBytes(entry.size, locale))
                        if (localApk != null) {
                            BackupDetailRow("软件包名", localApk.packageName)
                            BackupDetailRow("版本信息", versionLabel(localApk.versionName, localApk.versionCode))
                            BackupDetailRow("来源规则", localApk.ruleName)
                            Spacer(Modifier.height(10.dp))
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                ActionButton("安装", { model.installLocalApk(localApk.path) }, Modifier.weight(1f), compact = true, primary = false)
                                ActionButton("上传到软件目录", { model.uploadBackupApk(localApk) }, Modifier.weight(1f), compact = true)
                            }
                        } else if (remoteFile != null) {
                            val rec = remoteFile.record
                            val deviceLabel = rec.deviceName.ifBlank { if (rec.deviceId == settings.deviceId) settings.deviceName.ifBlank { "本机" } else "其他设备" }
                            BackupDetailRow("来源设备", deviceLabel)
                            BackupDetailRow("归档时间", formatTime(rec.archivedAt, locale))
                            BackupDetailRow("备份目录", remoteFile.directory)
                            BackupDetailRow("SHA-256", rec.sha256)
                            if (dl?.status == "下载失败" && dl.error.isNotBlank()) {
                                Spacer(Modifier.height(4.dp))
                                AppText(dl.error, size = 11.sp, color = Color(0xFFD95454), maxLines = 2)
                            }
                            dl?.let { FileDownloadProgress(it, locale) }
                            Spacer(Modifier.height(10.dp))
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                val btnLabel = when {
                                    dl?.active == true -> if (dl.total > 0) "${(dl.done * 100 / dl.total)}%" else "下载中"
                                    dl?.status == "已下载" -> "重新下载"
                                    else -> "下载此版本"
                                }
                                ActionButton(btnLabel, { model.downloadArchivedFile(remoteFile) }, Modifier.weight(1f), compact = true, primary = !(dl?.active == true))
                                val saved = dl?.savedPath.orEmpty()
                                if (saved.isNotBlank()) {
                                    ActionButton(if (saved.endsWith(".apks", true)) "安装 .apks" else "安装",
                                        { if (saved.endsWith(".apks", true)) model.installApksBundle(saved) else model.installLocalApk(saved) },
                                        Modifier.weight(1f), compact = true, primary = false)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun BackupDetailRow(label: String, value: String) {
    Row(Modifier.fillMaxWidth().padding(vertical = 3.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        AppText(label, Modifier.width(80.dp), size = 12.sp, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
        AppText(value, Modifier.weight(1f), size = 12.sp, maxLines = 4)
    }
}

@Composable
private fun BackupPage(rules: List<BackupRule>, add: () -> Unit, edit: (BackupRule) -> Unit) {
    PageColumn {
        if (rules.isEmpty()) EmptyCard("添加备份目录", "选择软件的备份输出目录，自动归档与去重。", Icons.Outlined.Folder, "选择备份目录", add)
        else {
            SectionLabel("${rules.size} 个备份规则")
            rules.forEach { rule -> Card(Modifier.fillMaxWidth(), insideMargin = PaddingValues(14.dp), cornerRadius = 18.dp, onClick = { edit(rule) }) {
                AppText(rule.name, weight = FontWeight.SemiBold)
                Spacer(Modifier.height(5.dp))
                AppText(rule.remotePath, size = 12.sp, color = MiuixTheme.colorScheme.onSurfaceVariantSummary, maxLines = 2)
                Spacer(Modifier.height(8.dp))
                AppText("${if (rule.enabled) "启用" else "暂停"} · ${if (rule.deleteAfterVerify) "校验后清理" else "保留本地"}", size = 12.sp, color = MiuixTheme.colorScheme.primary)
            } }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun TransfersPage(model: SyncViewModel, recordsTab: String, onRecordsTab: (String) -> Unit) {
    val transfers by model.transfers.collectAsStateWithLifecycle()
    val appsTask by model.appsTask.collectAsStateWithLifecycle()
    val backupsTask by model.backupsTask.collectAsStateWithLifecycle()
    val apkDownloads by model.apkDownloads.collectAsStateWithLifecycle()
    val fileDownloads by model.fileDownloads.collectAsStateWithLifecycle()
    val appUpdateTransfer by model.appUpdateTransfer.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val locale = LocalConfiguration.current.locales[0]
    val ownPkg = context.packageName

    val downloadRecords = remember(transfers) { transfers.filter { it.direction == "download" } }
    val uploadRecords = remember(transfers) { transfers.filter { it.direction == "upload" } }

    // Unified active downloads across ALL 4 sources (APK worker, archived files, private data restore, client update).
    val activeApkDownloads = remember(apkDownloads) { apkDownloads.values.filter { it.active } }
    val activeFileDownloads = remember(fileDownloads) { fileDownloads.entries.filter { it.value.active } }
    val activeCoordinatorDownload = appsTask?.takeIf { it.direction == TransferDirection.DOWNLOAD }
    val activeUpdateDownload = appUpdateTransfer.takeIf { it.active }
    val activeDownloadCount = activeApkDownloads.size + activeFileDownloads.size +
        (if (activeCoordinatorDownload != null) 1 else 0) + (if (activeUpdateDownload != null) 1 else 0)

    val activeUploads = listOfNotNull(appsTask?.takeIf { it.direction == TransferDirection.UPLOAD }, backupsTask)
    val activeUploadCount = activeUploads.size

    val recordMsg by model.recordsMessage.collectAsStateWithLifecycle()
    val recordTab = recordsTab
    var showCompleted by rememberSaveable { mutableStateOf(true) }
    var selectedRecordIds by remember { mutableStateOf<Set<Long>>(emptySet()) }
    var pendingDeleteDownloads by remember { mutableStateOf<List<TransferRecord>?>(null) }
    pendingDeleteDownloads?.let { batch ->
        MiuixConfirmDialog(show = true, title = "删除下载记录和本地文件",
            message = "将删除选中的 ${batch.size} 条下载记录，并同时删除对应的本地已下载文件（若仍存在）。此操作不可撤销，确定继续？",
            confirmText = "确定删除",
            onConfirm = { model.deleteDownloadRecords(batch, deleteLocalFiles = true); selectedRecordIds = emptySet(); pendingDeleteDownloads = null },
            onDismiss = { pendingDeleteDownloads = null })
    }
    val currentRecords = if (recordTab == "download") downloadRecords else uploadRecords
    val validSelectedIds = remember(selectedRecordIds, currentRecords) {
        val available = currentRecords.map { it.id }.toSet()
        selectedRecordIds.filterTo(LinkedHashSet()) { it in available }
    }
    val selectionMode = showCompleted && validSelectedIds.isNotEmpty()
    fun toggleRecord(id: Long) {
        selectedRecordIds = if (id in validSelectedIds) validSelectedIds - id else validSelectedIds + id
    }
    BackHandler(enabled = selectionMode) { selectedRecordIds = emptySet() }

    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
    LazyColumn(
        Modifier.widthIn(max = 680.dp).fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, top = 12.dp, end = 16.dp, bottom = if (selectionMode) 140.dp else 20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (recordMsg.isNotBlank()) item {
            UiCard(padding = PaddingValues(10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    AppText(recordMsg, Modifier.weight(1f), size = 12.sp, color = MiuixTheme.colorScheme.primary, maxLines = 3)
                    IconButton(onClick = model::dismissRecordsMessage) { Icon(Icons.Outlined.Close, "关闭提示", Modifier.size(18.dp)) }
                }
            }
        }
        item {
            val dlLabel = if (activeDownloadCount > 0) "下载 · ${activeDownloadCount}进行中" else "下载"
            val ulLabel = if (activeUploadCount > 0) "上传 · ${activeUploadCount}进行中" else "上传"
            SegmentedControl(
                items = listOf(dlLabel to downloadRecords.size, ulLabel to uploadRecords.size),
                selectedIndex = if (recordTab == "download") 0 else 1,
                onSelect = { idx -> selectedRecordIds = emptySet(); onRecordsTab(if (idx == 0) "download" else "upload") },
            )
        }
        if (recordTab == "download" && activeDownloadCount > 0) {
            item { SectionLabel("进行中的下载（$activeDownloadCount）") }
            if (activeUpdateDownload != null) {
                item(key = "active-app-update") {
                    TransferCard(activeUpdateDownload, cancel = model::cancelAppUpdateDownload, cancelLabel = "取消下载")
                }
            }
            if (activeCoordinatorDownload != null) {
                item(key = "active-coord-download") {
                    TransferCard(activeCoordinatorDownload, cancel = activeCoordinatorDownload.cancellationAction(model::cancelAppsSync))
                }
            }
            items(activeApkDownloads, key = { "apk-dl:${it.packageName}" }) { d ->
                ActiveDownloadCard(d, locale) { model.cancelApkDownload(d.packageName) }
            }
            items(activeFileDownloads, key = { "file-dl:${it.key}" }) { (key, state) ->
                val progress = TransferProgress(
                    direction = TransferDirection.DOWNLOAD,
                    path = state.fileName,
                    bytes = state.done,
                    totalBytes = state.total.takeIf { it > 0 },
                    elapsedMillis = 0L,
                    phase = TransferPhase.TRANSFERRING,
                ).let { base ->
                    if (state.bytesPerSecond > 0 && state.done > 0) {
                        val elapsed = ((state.done / state.bytesPerSecond) * 1000.0).toLong().coerceAtLeast(1L)
                        base.copy(elapsedMillis = elapsed)
                    } else base
                }
                TransferCard(
                    SyncTransferState(
                        active = true,
                        ruleName = state.fileName.ifBlank { "备份文件" },
                        stage = state.status.ifBlank { "下载中" },
                        network = progress,
                        direction = TransferDirection.DOWNLOAD,
                        category = "备份文件",
                    ),
                    cancel = { model.cancelFileDownload(key) },
                    cancelLabel = "取消下载",
                )
            }
        } else if (recordTab == "upload" && activeUploadCount > 0) {
            item { SectionLabel("进行中的上传（$activeUploadCount）") }
            items(activeUploads, key = { "upload:${it.scope.name}" }) { task ->
                val isBackup = task.scope == SyncScope.BACKUPS
                TransferCard(task, cancel = task.cancellationAction(
                    if (isBackup) model::cancelBackupsSync else model::cancelAppsSync))
            }
        }
        item {
            Card(Modifier.fillMaxWidth(), insideMargin = PaddingValues(12.dp), cornerRadius = 16.dp, onClick = {
                showCompleted = !showCompleted
                if (!showCompleted) selectedRecordIds = emptySet()
            }) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    AppText(
                        if (recordTab == "download") "下载历史（${downloadRecords.size}）" else "上传历史（${uploadRecords.size}）",
                        Modifier.weight(1f),
                        weight = FontWeight.Medium,
                        maxLines = 1,
                    )
                    AppText(if (showCompleted) "收起 ▲" else "展开 ▼", size = 12.sp, color = MiuixTheme.colorScheme.primary)
                }
            }
        }
        if (showCompleted) {
            if (currentRecords.isEmpty()) {
                item {
                    UiCard {
                        AppText(
                            if (recordTab == "download") "暂无下载记录" else "暂无上传记录",
                            size = 13.sp,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                    }
                }
            } else if (recordTab == "download") {
                items(downloadRecords, key = { it.id }) { record ->
                    TransferRow(
                        model = model,
                        t = record,
                        ownPackage = ownPkg,
                        locale = locale,
                        onClick = { if (selectionMode) toggleRecord(record.id) else model.installFromRecord(record) },
                        onLongClick = { toggleRecord(record.id) },
                        selectionMode = selectionMode,
                        selected = record.id in validSelectedIds,
                    )
                }
            } else {
                items(uploadRecords, key = { it.id }) { record ->
                    TransferRow(
                        model = model,
                        t = record,
                        ownPackage = ownPkg,
                        locale = locale,
                        onClick = { if (selectionMode) toggleRecord(record.id) },
                        onRetry = {
                            if (record.packageName.isNotBlank()) model.syncNowSoftware() else model.syncNowBackups()
                        },
                        onLongClick = { toggleRecord(record.id) },
                        selectionMode = selectionMode,
                        selected = record.id in validSelectedIds,
                    )
                }
            }
            if (!selectionMode && currentRecords.isNotEmpty()) {
                item {
                    var confirmClearAll by remember { mutableStateOf(false) }
                    Spacer(Modifier.height(2.dp))
                    ActionButton("清空全部传输记录", { confirmClearAll = true }, Modifier.fillMaxWidth(), primary = false, enabled = transfers.isNotEmpty())
                    MiuixConfirmDialog(
                        show = confirmClearAll,
                        title = "清空全部传输记录",
                        message = "将清空全部上传和下载历史记录（不会删除任何本地或远端文件）。确定继续？",
                        confirmText = "确定清空",
                        onConfirm = { confirmClearAll = false; model.clearTransfers() },
                        onDismiss = { confirmClearAll = false },
                    )
                }
            }
        }
    }
    if (selectionMode) {
        val chosen = currentRecords.filter { it.id in validSelectedIds }
        val allSelected = currentRecords.isNotEmpty() && validSelectedIds.size >= currentRecords.size
        FloatingSelectionBar(
            selectedCount = chosen.size,
            allSelected = allSelected,
            onToggleAll = {
                selectedRecordIds = if (allSelected) emptySet() else currentRecords.map { it.id }.toSet()
            },
            onCancel = { selectedRecordIds = emptySet() },
            modifier = Modifier.align(Alignment.BottomCenter),
        ) {
            if (recordTab == "download") {
                ActionButton("仅删记录", {
                    model.deleteDownloadRecords(chosen, deleteLocalFiles = false)
                    selectedRecordIds = emptySet()
                }, Modifier.weight(1f), compact = true, primary = false)
                ActionButton("删记录和文件", { pendingDeleteDownloads = chosen }, Modifier.weight(1f), compact = true)
            } else {
                ActionButton("删除选中记录（保留远端）", {
                    model.deleteUploadRecords(chosen)
                    selectedRecordIds = emptySet()
                }, Modifier.fillMaxWidth(), compact = true)
            }
        }
    }
    }
}

@Composable
private fun ActiveDownloadCard(d: ApkDownloadState, locale: java.util.Locale, cancel: () -> Unit) {
    UiCard(padding = PaddingValues(14.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Box(
                Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .background(MiuixTheme.colorScheme.primary.copy(alpha = 0.14f))
                    .padding(horizontal = 7.dp, vertical = 2.dp),
            ) {
                AppText("软件安装包", size = 10.sp, weight = FontWeight.Medium, color = MiuixTheme.colorScheme.primary, maxLines = 1)
            }
            AppText(d.fileName.ifBlank { d.packageName }, Modifier.weight(1f), size = 13.sp, weight = FontWeight.Medium, maxLines = 2)
            AppText(if (d.progressTotal > 0) "下载中" else "等待中", size = 11.sp, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
        }
        if (d.status.isNotBlank()) {
            Spacer(Modifier.height(4.dp))
            AppText(d.status, size = 11.sp, color = MiuixTheme.colorScheme.onSurfaceVariantSummary, maxLines = 1)
        }
        Spacer(Modifier.height(8.dp))
        val fraction = if (d.progressTotal > 0) (d.progressDone.toFloat() / d.progressTotal).coerceIn(0f, 1f) else null
        var lastDone by remember(d.packageName) { mutableStateOf(d.progressDone) }
        var lastAt by remember(d.packageName) { mutableStateOf(System.currentTimeMillis()) }
        var speed by remember(d.packageName) { mutableStateOf(0.0) }
        LaunchedEffect(d.progressDone) {
            val now = System.currentTimeMillis()
            val delta = d.progressDone - lastDone
            val elapsed = now - lastAt
            if (delta > 0 && elapsed >= 250) speed = delta * 1000.0 / elapsed
            lastDone = d.progressDone
            lastAt = now
        }
        Box(Modifier.fillMaxWidth().height(5.dp).clip(RoundedCornerShape(3.dp)).background(MiuixTheme.colorScheme.surfaceContainerHigh)) {
            if (fraction != null) Box(Modifier.fillMaxWidth(fraction).fillMaxHeight().background(MiuixTheme.colorScheme.primary))
        }
        Spacer(Modifier.height(7.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            AppText("${fmtBytes(d.progressDone, locale)} / ${if (d.progressTotal > 0) fmtBytes(d.progressTotal, locale) else "大小未知"}",
                Modifier.weight(1f), size = 11.sp, maxLines = 2)
            AppText(fraction?.let { "${(it * 100).toInt()}%" } ?: "传输中", size = 11.sp)
            if (speed > 0) AppText("${fmtBytes(speed.toLong(), locale)}/s", size = 11.sp)
            if (speed > 0 && d.progressTotal > d.progressDone) {
                AppText("剩余 ${formatEta((d.progressTotal - d.progressDone) / speed)}", size = 11.sp)
            }
        }
        Spacer(Modifier.height(8.dp))
        ActionButton("取消下载", cancel, Modifier.fillMaxWidth(), primary = false, compact = true)
    }
}

private fun transferCategoryLabel(t: TransferRecord, ownPackage: String): String = when {
    t.packageName == ownPackage -> "应用更新"
    t.name.endsWith(".tar.gz", ignoreCase = true) || t.name.contains("私有目录") || t.detail.startsWith("restored:") -> "私有目录"
    t.packageName.isNotBlank() || t.name.endsWith(".apk", ignoreCase = true) -> "软件安装包"
    else -> "备份文件"
}

@Composable
private fun FileDownloadProgress(dl: FileDownloadState, locale: java.util.Locale) {
    if (!dl.active || dl.total <= 0) return
    val fraction = (dl.done.toFloat() / dl.total).coerceIn(0f, 1f)
    Spacer(Modifier.height(5.dp))
    Box(Modifier.fillMaxWidth().height(4.dp).clip(RoundedCornerShape(2.dp)).background(MiuixTheme.colorScheme.surfaceContainerHigh)) {
        Box(Modifier.fillMaxWidth(fraction).fillMaxHeight().background(MiuixTheme.colorScheme.primary))
    }
    Spacer(Modifier.height(4.dp))
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        AppText("${fmtBytes(dl.done, locale)} / ${fmtBytes(dl.total, locale)}", Modifier.weight(1f), size = 11.sp,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
        AppText("${(fraction * 100).toInt()}%", size = 11.sp, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
        if (dl.bytesPerSecond > 0) {
            AppText("${fmtBytes(dl.bytesPerSecond.toLong(), locale)}/s", size = 11.sp, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
            AppText("剩余 ${formatEta((dl.total - dl.done) / dl.bytesPerSecond)}", size = 11.sp, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
        }
    }
}

private fun formatEta(seconds: Double): String {
    val s = seconds.coerceAtLeast(0.0).toInt()
    return when {
        s < 60 -> "${s}秒"
        s < 3600 -> "${s / 60}分${s % 60}秒"
        else -> "${s / 3600}时${(s % 3600) / 60}分"
    }
}

private fun fmtBytes(bytes: Long, locale: java.util.Locale): String {
    val units = arrayOf("B", "KB", "MB", "GB")
    var amount = bytes.toDouble(); var index = 0
    while (amount >= 1024 && index < units.lastIndex) { amount /= 1024; index++ }
    return if (index == 0) "$bytes B" else String.format(locale, "%.1f", amount) + " " + units[index]
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun TransferRow(
    model: SyncViewModel,
    t: TransferRecord,
    ownPackage: String,
    locale: java.util.Locale,
    onClick: () -> Unit,
    onRetry: (() -> Unit)? = null,
    onLongClick: (() -> Unit)? = null,
    selectionMode: Boolean = false,
    selected: Boolean = false,
) {
    val modifier = if (onLongClick != null) {
        Modifier.fillMaxWidth().combinedClickable(onClick = onClick, onLongClick = onLongClick)
    } else {
        Modifier.fillMaxWidth().clickable(onClick = onClick)
    }
    val category = remember(t.packageName, t.name, t.detail, ownPackage) { transferCategoryLabel(t, ownPackage) }
    val failed = t.status == "failed"
    val statusColor = if (failed) Color(0xFFD95454) else MiuixTheme.colorScheme.primary
    Card(modifier, insideMargin = PaddingValues(14.dp), cornerRadius = 16.dp) {
        if (selectionMode) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(
                    if (selected) Icons.Outlined.CheckCircle else Icons.Outlined.RadioButtonUnchecked,
                    null,
                    Modifier.size(20.dp),
                    tint = MiuixTheme.colorScheme.primary,
                )
                AppText(if (selected) "已选择" else "点击选择", size = 11.sp, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
            }
            Spacer(Modifier.height(6.dp))
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            val localApkPath = remember(t.detail, t.name) {
                if (!t.name.endsWith(".apk", ignoreCase = true) || t.detail.isBlank()) ""
                else if (t.detail.startsWith("/")) t.detail
                else runCatching { Uri.parse(t.detail) }.getOrNull()?.takeIf { it.scheme == "file" }?.path.orEmpty()
            }
            if (t.packageName.isNotBlank() || localApkPath.isNotBlank()) {
                ApplicationIcon(model, t.packageName, t.name.ifBlank { t.packageName }, 32.dp, apkPath = localApkPath)
            } else {
                val icon = when {
                    t.name.endsWith(".apk", ignoreCase = true) -> Icons.AutoMirrored.Outlined.InsertDriveFile
                    t.direction == "upload" -> Icons.Outlined.CloudUpload
                    else -> Icons.Outlined.CloudDownload
                }
                Icon(icon, null, Modifier.size(26.dp), tint = statusColor)
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Box(
                        Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .background(MiuixTheme.colorScheme.surfaceContainerHigh)
                            .padding(horizontal = 6.dp, vertical = 2.dp),
                    ) {
                        AppText(category, size = 10.sp, weight = FontWeight.Medium, color = MiuixTheme.colorScheme.onSurfaceVariantSummary, maxLines = 1)
                    }
                    Box(
                        Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .background(statusColor.copy(alpha = 0.14f))
                            .padding(horizontal = 6.dp, vertical = 2.dp),
                    ) {
                        AppText(if (failed) "失败" else "成功", size = 10.sp, weight = FontWeight.Medium, color = statusColor, maxLines = 1)
                    }
                }
                AppText(t.name.ifBlank { t.packageName }, weight = FontWeight.Medium, maxLines = 2)
                val meta = listOfNotNull(
                    t.versionName.takeIf { it.isNotBlank() },
                    if (t.size > 0) fmtBytes(t.size, locale) else null,
                    SimpleDateFormat("MM-dd HH:mm", locale).format(Date(t.time)),
                ).joinToString(" · ")
                AppText(meta, size = 12.sp, color = MiuixTheme.colorScheme.onSurfaceVariantSummary, maxLines = 2)
                if (failed && t.detail.isNotBlank()) {
                    AppText(t.detail, size = 11.sp, color = Color(0xFFD95454), maxLines = 3)
                }
            }
            if (!selectionMode && failed && onRetry != null) {
                ActionButton("重试", onRetry, compact = true)
            }
        }
    }
}

@Composable
private fun DeployGuidePage() {
    val context = LocalContext.current
    val sub = MiuixTheme.colorScheme.onSurfaceVariantSummary
    PageColumn {
        UiCard(padding = PaddingValues(0.dp)) {
            MenuRow("OpenList 官方 GitHub", "OpenListTeam/OpenList", Icons.Outlined.Link) {
                runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/OpenListTeam/OpenList"))) }
            }
            GroupDivider()
            MenuRow("Termux GitHub", "termux/termux-app", Icons.Outlined.Link) {
                runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/termux/termux-app"))) }
            }
        }
        SectionLabel("Termux 无 root 部署步骤")
        UiCard {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                AppText("1) 安装 Termux：从 F-Droid 或 GitHub Releases 安装（无需 root）。", size = 12.sp, color = sub)
                AppText("2) 更新并装依赖：pkg update && pkg install -y curl tar", size = 12.sp, color = sub)
                AppText("3) 下载 OpenList（arm64）并解压：\ncurl -L -o openlist.tar.gz \"https://github.com/OpenListTeam/OpenList/releases/latest/download/openlist-linux-arm64.tar.gz\"\n&& tar -xzf openlist.tar.gz && chmod +x openlist\n（文件名以 Releases 实际为准）", size = 12.sp, color = sub)
                AppText("4) 启动：./openlist server\n默认监听 127.0.0.1:5244；网页端 http://127.0.0.1:5244 ，WebDAV 为 /dav/ 。首次运行会输出管理员账号/密码。", size = 12.sp, color = sub)
                AppText("5) 需要改密码：./openlist admin set 新密码（用户名默认 admin）。", size = 12.sp, color = sub)
                AppText("6) 回到本页：WebDAV 地址填 http://127.0.0.1:5244/dav/ ，用户名/密码用 OpenList 管理员；并开启「允许 HTTP」。", size = 12.sp, color = sub)
                AppText("7) 保活：让 Termux 在前台运行即可，无需 root；如系统清理后台，可重新打开 Termux 再启动。", size = 12.sp, color = sub)
                AppText("提示：仅监听本机最安全；若要局域网访问，再自行调整监听地址并注意账号安全。", size = 12.sp, color = sub)
            }
        }
    }
}

@Composable
private fun AppPrivateDataPage(rule: AppRule, model: SyncViewModel) {
    val settings by model.settings.collectAsStateWithLifecycle()
    var pendingRestore by remember { mutableStateOf<Pair<AppRule, RemotePrivateDataBackup>?>(null) }
    pendingRestore?.let { (targetRule, targetBackup) ->
        val rec = targetBackup.record
        MiuixConfirmDialog(
            show = true,
            title = "恢复 ${targetRule.name} 私有目录",
            message = "将下载并校验 ${rec.archiveName}，停止本机应用并先暂存当前数据（失败自动回滚），再恢复私有目录（${rec.sections.joinToString("/")}）并修正权限与 SELinux。" +
                if (rec.userId > 0) "目标用户空间：#${rec.userId}。" else "",
            confirmText = "下载并恢复",
            onConfirm = {
                model.restorePrivateData(targetRule, targetBackup)
                pendingRestore = null
            },
            onDismiss = { pendingRestore = null },
        )
    }
    var selectedPrivateKeys by remember { mutableStateOf<Set<String>>(emptySet()) }
    var pendingDeletePrivate by remember { mutableStateOf<List<RemotePrivateDataBackup>?>(null) }
    fun privateKey(backup: RemotePrivateDataBackup) = backup.record.archivePath + "|" + backup.record.sha256
    pendingDeletePrivate?.let { targets ->
        MiuixConfirmDialog(show = true, title = "删除远端私有目录备份",
            message = "将永久删除选中的 ${targets.size} 个私有目录备份文件及对应记录，此操作不可撤销。确定继续？",
            confirmText = "确定删除",
            onConfirm = { model.deletePrivateDataBackups(rule, targets); selectedPrivateKeys = emptySet(); pendingDeletePrivate = null },
            onDismiss = { pendingDeletePrivate = null })
    }
    val observedState by model.privateData.collectAsStateWithLifecycle()
    val deleteMessage by model.remoteDeleteMessage.collectAsStateWithLifecycle()
    val state = observedState.takeIf { it.packageName == rule.packageName } ?: PrivateDataState(loading = true)
    val appsTransfer by model.appsTransfer.collectAsStateWithLifecycle()
    val installed by model.installedApps.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val locale = LocalConfiguration.current.locales[0]
    val localApp = installed.firstOrNull { it.packageName == rule.packageName }
    val remotePath = remember(rule, settings.softwareUploadPath, localApp) {
        val label = localApp?.label?.ifBlank { null } ?: rule.applicationName.ifBlank { rule.name }
        remoteChildPath(appUploadPath(rule.copy(applicationName = label), settings.softwareUploadPath), PRIVATE_DATA_DIR)
    }
    LaunchedEffect(rule, settings.baseUrl, settings.username, settings.softwareUploadPath, settings.fileUploadPath,
        settings.allowHttp, settings.sshEnabled, settings.hasSshTunnel) {
        model.loadInstalledApps(force = false)
        model.loadPrivateDataBackups(rule)
    }
    LazyColumn(Modifier.widthIn(max = 680.dp).fillMaxSize(),
        contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            UiCard {
                ApplicationIdentity(model, rule.packageName, rule.name)
                Spacer(Modifier.height(10.dp))
                AppText("远端私有目录：$remotePath", size = 12.sp, color = MiuixTheme.colorScheme.onSurfaceVariantSummary, maxLines = 2)
                if (localApp != null) {
                    Spacer(Modifier.height(4.dp))
                    AppText("本机当前版本：${versionLabel(localApp.versionName, localApp.versionCode)}", size = 12.sp, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
                }
                Spacer(Modifier.height(6.dp))
                AppText("打包全部私有目录（user/user_de/Android/data/obb/media）为单一归档（.tar.gz 或无压缩 .tar）上传，需 Root 权限；恢复前会先预检空间与归档安全、暂存原目录以便失败自动回滚，再停止应用并修正属主与 SELinux。", size = 11.sp, color = MiuixTheme.colorScheme.onSurfaceVariantSummary, maxLines = 4)
                Spacer(Modifier.height(12.dp))
                ActionButton(
                    if (state.busy) "处理中…" else "立即备份并上传全部私有目录",
                    { model.backupPrivateData(rule) },
                    Modifier.fillMaxWidth(),
                    enabled = !state.busy && localApp != null,
                )
            }
        }
        if (state.busy && appsTransfer.active && appsTransfer.ruleName == rule.name &&
            appsTransfer.category in setOf("应用数据备份", "应用数据恢复")) {
            item { TransferCard(appsTransfer, cancel = appsTransfer.cancellationAction(model::cancelAppsSync)) }
        }
        if (deleteMessage.isNotBlank()) item { UiCard { AppText(deleteMessage, weight = FontWeight.Medium, color = MiuixTheme.colorScheme.primary, maxLines = 2) } }
        if (state.error.isNotBlank()) {
            item { UiCard { AppText(state.error, size = 12.sp, color = Color(0xFFD95454), maxLines = 4) } }
        }
        val listNotice = when {
            state.loading && state.backups.isNotEmpty() -> "正在刷新，先显示上次的备份列表"
            state.loading -> "正在读取远端备份列表…"
            state.stale && state.backups.isNotEmpty() -> "目前显示上次的列表，刷新成功后可恢复"
            state.problems.isNotEmpty() && state.error.isBlank() -> "部分备份未能读取，当前仅显示已确认的文件"
            else -> null
        }
        listNotice?.let { notice -> item { UiCard { AppText(notice, size = 13.sp, color = MiuixTheme.colorScheme.onSurfaceVariantSummary) } } }
        if (state.loaded && state.backups.isEmpty() && !state.loading && state.error.isBlank()) {
            item { UiCard { AppText("远端暂无此软件的私有目录备份文件。", size = 13.sp, color = MiuixTheme.colorScheme.onSurfaceVariantSummary) } }
        }
        if (state.backups.isNotEmpty()) {
            if (selectedPrivateKeys.isNotEmpty()) item {
                UiCard {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        AppText("已选 ${selectedPrivateKeys.size} 个备份", Modifier.weight(1f), weight = FontWeight.Medium)
                        ActionButton("取消", { selectedPrivateKeys = emptySet() }, compact = true, primary = false)
                        ActionButton("删除远端", {
                            pendingDeletePrivate = state.backups.filter { privateKey(it) in selectedPrivateKeys }
                        }, compact = true)
                    }
                }
            }
            item { SectionLabel("远端私有目录文件（${state.backups.size}）") }
            items(state.backups, key = { it.record.archivePath + "|" + it.record.sha256 }) { backup ->
                val rec = backup.record
                val deviceLabel = rec.deviceName.ifBlank { if (rec.deviceId == settings.deviceId) settings.deviceName.ifBlank { "本机" } else "其他设备" }
                Box(Modifier.pointerInput(backup) { detectTapGestures(onLongPress = {
                    val key = privateKey(backup); selectedPrivateKeys = if (key in selectedPrivateKeys) selectedPrivateKeys - key else selectedPrivateKeys + key
                }, onTap = {
                    if (selectedPrivateKeys.isNotEmpty()) { val key = privateKey(backup); selectedPrivateKeys = if (key in selectedPrivateKeys) selectedPrivateKeys - key else selectedPrivateKeys + key }
                }) }) {
                UiCard(modifier = if (privateKey(backup) in selectedPrivateKeys) Modifier.border(2.dp, MiuixTheme.colorScheme.primary, RoundedCornerShape(18.dp)) else Modifier, padding = PaddingValues(14.dp)) {
                    if (privateKey(backup) in selectedPrivateKeys) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Icon(Icons.Outlined.Check, "已选中", Modifier.size(16.dp), tint = MiuixTheme.colorScheme.primary)
                        AppText("已选中", size = 11.sp, color = MiuixTheme.colorScheme.primary)
                    }
                    AppText(rec.archiveName, weight = FontWeight.SemiBold, maxLines = 2)
                    if (!rec.compressed || rec.userId > 0) {
                        Spacer(Modifier.height(5.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            if (!rec.compressed) StatusPill("极速无压缩", StatusAmber)
                            if (rec.userId > 0) StatusPill("用户 #${rec.userId}", StatusGreen)
                        }
                    }
                    Spacer(Modifier.height(6.dp))
                    AppText("$deviceLabel · ${fmtBytes(rec.size, locale)}", size = 12.sp, color = MiuixTheme.colorScheme.onSurfaceVariantSummary, maxLines = 2)
                    if (rec.versionCode > 0 || rec.versionName.isNotBlank()) {
                        Spacer(Modifier.height(3.dp))
                        AppText("备份时版本：${versionLabel(rec.versionName, rec.versionCode)}", size = 12.sp, color = MiuixTheme.colorScheme.onSurfaceVariantSummary, maxLines = 1)
                    }
                    if (rec.sections.isNotEmpty()) {
                        Spacer(Modifier.height(3.dp))
                        AppText("包含分区：${rec.sections.joinToString(" / ")}", size = 11.sp, color = MiuixTheme.colorScheme.onSurfaceVariantSummary, maxLines = 1)
                    }
                    Spacer(Modifier.height(10.dp))
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        ActionButton("删除", { pendingDeletePrivate = listOf(backup) }, Modifier.weight(1f), compact = true, primary = false)
                        ActionButton(
                            if (state.busy) "处理中…" else "下载并恢复",
                            { pendingRestore = rule to backup },
                            Modifier.weight(1f), compact = true,
                            enabled = !state.busy && !state.stale && localApp != null,
                        )
                    }
                }
                }
            }
        }
    }
}

@Composable
private fun RecentTasksPage(logs: List<TaskLog>, openRun: (Long) -> Unit) {
    val locale = LocalConfiguration.current.locales[0]
    val summaries = logs.filter { it.stage == "本轮汇总" }.take(30)
    LazyColumn(Modifier.widthIn(max = 680.dp).fillMaxSize(),
        contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (summaries.isEmpty()) item {
            UiCard { AppText("暂无任务记录，执行一次「立即检查」后显示。", size = 13.sp, color = MiuixTheme.colorScheme.onSurfaceVariantSummary) }
        }
        items(summaries, key = { it.id }) { s ->
            Card(Modifier.fillMaxWidth().clickable { openRun(s.runId) }, insideMargin = PaddingValues(14.dp), cornerRadius = 18.dp) {
                if (s.ruleName.isNotBlank()) {
                    AppText(s.ruleName, size = 13.sp, weight = FontWeight.Medium)
                    Spacer(Modifier.height(4.dp))
                }
                AppText(s.message, size = 12.sp, color = MiuixTheme.colorScheme.onSurfaceVariantSummary, maxLines = 5)
                Spacer(Modifier.height(8.dp))
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    AppText(SimpleDateFormat("MM-dd HH:mm", locale).format(Date(s.time)), Modifier.weight(1f), size = 11.sp, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
                    AppText("查看详情 ›", size = 12.sp, color = MiuixTheme.colorScheme.primary)
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun TaskLogsPage(logs: List<TaskLog>, model: SyncViewModel) {
    val locale = LocalConfiguration.current.locales[0]
    LazyColumn(Modifier.widthIn(max = 680.dp).fillMaxSize(),
        contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (logs.isNotEmpty()) {
            item {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    AppText("长按任意条目可复制 · 共 ${logs.size} 条", Modifier.weight(1f), size = 11.sp, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
                    ActionButton("复制全部", {
                        model.copyText("多端同步任务详情", model.formatLogsText(logs.reversed()), "已复制 ${logs.size} 条日志")
                    }, compact = true, primary = false)
                }
            }
        }
        if (logs.isEmpty()) item { UiCard { AppText("暂无任务记录", size = 13.sp, color = MiuixTheme.colorScheme.onSurfaceVariantSummary) } }
        items(logs, key = { it.id }) { log ->
            LogEntryCard(log, locale) {
                model.copyText("日志条目", model.formatLogLine(log), "已复制该条日志")
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun LogViewerPage(logs: List<TaskLog>, model: SyncViewModel) {
    val locale = LocalConfiguration.current.locales[0]
    var levelFilter by rememberSaveable { mutableStateOf("all") }
    var query by rememberSaveable { mutableStateOf("") }
    val errorCount = remember(logs) { logs.count { it.level == "error" } }
    val successCount = remember(logs) { logs.count { it.level == "success" } }
    val filtered = remember(logs, levelFilter, query) {
        val q = query.trim()
        logs.filter { log ->
            val levelOk = when (levelFilter) {
                "error" -> log.level == "error"
                "success" -> log.level == "success"
                else -> true
            }
            levelOk && (q.isEmpty() ||
                log.ruleName.contains(q, ignoreCase = true) ||
                log.stage.contains(q, ignoreCase = true) ||
                log.message.contains(q, ignoreCase = true))
        }
    }
    LazyColumn(
        Modifier.widthIn(max = 680.dp).fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ActionButton("全部 (${logs.size})", { levelFilter = "all" }, Modifier.weight(1f).height(38.dp), primary = levelFilter == "all", compact = true)
                ActionButton("错误 ($errorCount)", { levelFilter = "error" }, Modifier.weight(1f).height(38.dp), primary = levelFilter == "error", compact = true)
                ActionButton("成功 ($successCount)", { levelFilter = "success" }, Modifier.weight(1f).height(38.dp), primary = levelFilter == "success", compact = true)
            }
        }
        item {
            UiCard(padding = PaddingValues(12.dp)) {
                EditField("筛选日志", query, { query = it }, "按软件名、阶段或错误信息搜索")
                Spacer(Modifier.height(10.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ActionButton("复制全部 (${filtered.size})", {
                        if (filtered.isEmpty()) model.toast("当前没有可复制的日志")
                        else model.copyText("多端同步任务日志", model.formatLogsText(filtered.reversed()), "已复制 ${filtered.size} 条日志")
                    }, Modifier.weight(1f).height(38.dp), compact = true, enabled = filtered.isNotEmpty())
                    ActionButton("导出文件", { model.exportLogs() }, Modifier.weight(1f).height(38.dp), compact = true, primary = false)
                }
                Spacer(Modifier.height(6.dp))
                AppText("提示：长按下方任意日志卡片可单独复制该条日志", size = 11.sp, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
            }
        }
        if (filtered.isEmpty()) {
            item {
                UiCard {
                    AppText(
                        if (logs.isEmpty()) "暂无任务日志" else "没有符合筛选条件的日志",
                        size = 13.sp,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                }
            }
        } else {
            items(filtered, key = { it.id }) { log ->
                LogEntryCard(log, locale) {
                    model.copyText("日志条目", model.formatLogLine(log), "已复制该条日志")
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun LogEntryCard(log: TaskLog, locale: java.util.Locale, onLongClick: () -> Unit) {
    val levelColor = when (log.level) {
        "error" -> Color(0xFFD95454)
        "success" -> MiuixTheme.colorScheme.primary
        else -> MiuixTheme.colorScheme.onSurfaceVariantSummary
    }
    val levelLabel = when (log.level) {
        "error" -> "错误"
        "success" -> "成功"
        else -> "信息"
    }
    Card(
        Modifier.fillMaxWidth().combinedClickable(onClick = {}, onLongClick = onLongClick),
        insideMargin = PaddingValues(12.dp),
        cornerRadius = 16.dp,
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Box(
                Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .background(levelColor.copy(alpha = 0.14f))
                    .padding(horizontal = 6.dp, vertical = 2.dp),
            ) {
                AppText(levelLabel, size = 10.sp, weight = FontWeight.Medium, color = levelColor, maxLines = 1)
            }
            AppText(
                listOf(log.ruleName, log.stage).filter(String::isNotBlank).joinToString(" · "),
                Modifier.weight(1f),
                size = 13.sp,
                weight = FontWeight.Medium,
                color = if (log.level == "error") Color(0xFFD95454) else MiuixTheme.colorScheme.onSurface,
                maxLines = 2,
            )
            AppText(
                SimpleDateFormat("MM-dd HH:mm:ss", locale).format(Date(log.time)),
                size = 11.sp,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                maxLines = 1,
            )
        }
        if (log.message.isNotBlank()) {
            Spacer(Modifier.height(6.dp))
            AppText(log.message, size = 11.sp, color = MiuixTheme.colorScheme.onSurfaceVariantSummary, maxLines = 8)
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ArchivedFilesPage(model: SyncViewModel, onAddRule: () -> Unit = {}, onManageRules: () -> Unit = {}, onEditRule: (BackupRule) -> Unit = {}, openTaskDetail: (Long) -> Unit = {}) {
    val state by model.archivedFiles.collectAsStateWithLifecycle()
    val fileDownloads by model.fileDownloads.collectAsStateWithLifecycle()
    val settings by model.settings.collectAsStateWithLifecycle()
    val backupsTask by model.backupsTask.collectAsStateWithLifecycle()
    val installed by model.installedApps.collectAsStateWithLifecycle()
    val backupApks by model.backupApks.collectAsStateWithLifecycle()
    val logs by model.logs.collectAsStateWithLifecycle()
    val latestBackupTask = remember(logs) { logs.firstOrNull { it.stage == "本轮汇总" && it.ruleName == "文件备份" } }
    val entities by model.rules.collectAsStateWithLifecycle()
    val ruleRoots = remember(entities, settings.fileUploadPath) {
        entities.filter { it.kind == "backup" }.mapNotNull { runCatching { SyncJson.decodeFromString<BackupRule>(it.payload) }.getOrNull() }
            .map { it to backupUploadPath(it, settings.fileUploadPath) }
    }
    val installedByKey = remember(installed) {
        linkedMapOf<String, InstalledApp>().apply {
            for (app in installed) {
                putIfAbsent(app.label.trim().lowercase(), app)
                putIfAbsent(applicationFolderName(app.label).trim().lowercase(), app)
                putIfAbsent(app.packageName.trim().lowercase(), app)
            }
        }
    }
    val localApkByFileName = remember(backupApks) {
        linkedMapOf<String, BackupApk>().apply {
            for (apk in backupApks) putIfAbsent(File(apk.path).name.lowercase(), apk)
        }
    }
    val localApkByGroupKey = remember(backupApks) {
        linkedMapOf<String, BackupApk>().apply {
            for (apk in backupApks) {
                val label = apk.label.trim().ifBlank { parseBackupApkName(File(apk.path).name).first }
                putIfAbsent(label.trim().lowercase(), apk)
                putIfAbsent(applicationFolderName(label).trim().lowercase(), apk)
            }
        }
    }
    var selectedRuleId by rememberSaveable { mutableStateOf("") }
    val activeRule = ruleRoots.firstOrNull { it.first.id == selectedRuleId } ?: ruleRoots.firstOrNull()
    val baseFiles = if (activeRule != null) {
        val targetDir = runCatching { normalizeRemoteDirectory(activeRule.second) }.getOrDefault(activeRule.second)
        val matched = state.files.filter { runCatching { normalizeRemoteDirectory(it.directory) }.getOrDefault(it.directory) == targetDir }
        if (matched.isNotEmpty() || selectedRuleId.isNotBlank()) matched else state.files
    } else state.files
    val locale = LocalConfiguration.current.locales[0]
    var folder by rememberSaveable { mutableStateOf("") }
    LaunchedEffect(settings.baseUrl, settings.fileUploadPath) {
        model.loadInstalledApps(force = false)
        model.scanBackupApks(force = false)
        model.showCachedArchivedFiles()
        if (settings.baseUrl.isNotBlank()) model.loadArchivedFiles(force = false, silent = true)
    }
    fun relOf(f: ArchivedFile): String = f.record.relativePath.ifBlank { f.record.originalName }
    fun dirOf(rel: String): String = rel.substringBeforeLast('/', "")
    fun nameOf(rel: String): String = rel.substringAfterLast('/')
    fun fkey(f: ArchivedFile): String = "F::" + f.directory + "|" + f.record.relativePath + "|" + f.record.sha256 + "|" + f.record.archivedAt
    fun folderKey(name: String): String = "DIR::" + name
    fun folderFull(name: String): String = if (folder.isBlank()) name else folder + "/" + name
    var selected by remember { mutableStateOf<Set<String>>(emptySet()) }
    var pendingDeleteFiles by remember { mutableStateOf<List<ArchivedFile>?>(null) }
    val deleteMessage by model.remoteDeleteMessage.collectAsStateWithLifecycle()
    val selectionMode = selected.isNotEmpty()
    pendingDeleteFiles?.let { targets ->
        MiuixConfirmDialog(show = true, title = "删除远端备份文件",
            message = "将永久删除选中的 ${targets.size} 个备份文件及对应记录，此操作不可撤销。确定继续？",
            confirmText = "确定删除",
            onConfirm = { model.deleteArchivedFiles(targets); selected = emptySet(); pendingDeleteFiles = null },
            onDismiss = { pendingDeleteFiles = null })
    }
    fun toggle(k: String) { selected = if (k in selected) selected - k else selected + k }
    BackHandler(enabled = selectionMode) { selected = emptySet() }
    val prefix = if (folder.isBlank()) "" else folder + "/"
    val filesHere = baseFiles.filter { dirOf(relOf(it)) == folder }
    val subFolders = baseFiles.mapNotNull { f ->
        val d = dirOf(relOf(f))
        when {
            d.isBlank() -> null
            folder.isBlank() -> d.substringBefore('/').ifBlank { null }
            d.startsWith(prefix) -> d.removePrefix(prefix).substringBefore('/').ifBlank { null }
            else -> null
        }
    }.distinct().sorted()
    val allKeys = subFolders.map { folderKey(it) }.toSet() + filesHere.map { fkey(it) }.toSet()
    fun selectedFileList(): List<ArchivedFile> {
        val direct = filesHere.filter { fkey(it) in selected }
        val inFolders = selected.filter { it.startsWith("DIR::") }.map { it.removePrefix("DIR::") }
            .flatMap { name -> val full = folderFull(name); baseFiles.filter { relOf(it).startsWith(full + "/") } }
        return (direct + inFolders).distinctBy { fkey(it) }
    }
    Column(Modifier.widthIn(max = 680.dp).fillMaxSize()) {
        backupsTask?.let { task ->
            Box(Modifier.fillMaxWidth().padding(start = 16.dp, top = 10.dp, end = 16.dp, bottom = 2.dp)) {
                TransferCard(task, cancel = task.cancellationAction(model::cancelBackupsSync))
            }
        }
        LazyColumn(Modifier.weight(1f).fillMaxWidth(),
            contentPadding = PaddingValues(start = 16.dp, top = 10.dp, end = 16.dp, bottom = 156.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (backupsTask == null && latestBackupTask != null) {
            item {
                Card(Modifier.fillMaxWidth().clickable { openTaskDetail(latestBackupTask.runId) },
                    insideMargin = PaddingValues(12.dp), cornerRadius = 16.dp) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        AppText("最近文件备份检查", Modifier.weight(1f), size = 12.sp, weight = FontWeight.Medium)
                        AppText("${formatTime(latestBackupTask.time, locale)} · 详情 ›", size = 11.sp, color = MiuixTheme.colorScheme.primary)
                    }
                    Spacer(Modifier.height(4.dp))
                    AppText(latestBackupTask.message, size = 11.sp, color = MiuixTheme.colorScheme.onSurfaceVariantSummary, maxLines = 2)
                }
            }
        }
        item {
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ruleRoots.forEach { (rule, _) ->
                    val on = activeRule?.first?.id == rule.id
                    Box(Modifier.clip(RoundedCornerShape(18.dp))
                        .background(if (on) MiuixTheme.colorScheme.primary else MiuixTheme.colorScheme.surfaceContainerHigh)
                        .combinedClickable(
                            onClick = { selectedRuleId = rule.id; folder = "" },
                            onLongClick = { onEditRule(rule) })
                        .padding(horizontal = 14.dp, vertical = 8.dp)) {
                        AppText(rule.name.ifBlank { "未命名规则" }, size = 12.sp,
                            color = if (on) Color.White else MiuixTheme.colorScheme.onSurface)
                    }
                }
            }
        }
        if (selectionMode) {
            item {
                UiCard(padding = PaddingValues(10.dp)) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        AppText("已选 ${selected.size}", Modifier.weight(1f), size = 12.sp, weight = FontWeight.Medium)
                        val allSel = allKeys.isNotEmpty() && selected.containsAll(allKeys)
                        ActionButton(if (allSel) "取消全选" else "全选", {
                            selected = if (allSel) emptySet() else allKeys
                        }, compact = true, primary = false)
                        ActionButton("删除选中", { pendingDeleteFiles = selectedFileList() }, compact = true, primary = false)
                        ActionButton("下载选中(${selected.size})", {
                            val sel = selectedFileList()
                            selected = emptySet(); model.downloadSelectedFiles(sel)
                        }, compact = true)
                    }
                }
            }
        }
        item {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                AppText(
                    if (state.loading) "正在读取远端备份文件…"
                    else "共 ${baseFiles.size} 个文件 · ${folder.ifBlank { "根目录" }}",
                    Modifier.weight(1f), size = 12.sp, color = MiuixTheme.colorScheme.onSurfaceVariantSummary, maxLines = 2)
                ActionButton("刷新", { model.loadArchivedFiles(force = true) }, primary = false, enabled = !state.loading)
            }
        }
        if (folder.isNotBlank()) item {
            Card(Modifier.fillMaxWidth(), insideMargin = PaddingValues(14.dp), cornerRadius = 18.dp,
                onClick = { folder = folder.substringBeforeLast('/', "") }) {
                AppText("⬆ 返回上级", weight = FontWeight.Medium, color = MiuixTheme.colorScheme.primary)
            }
        }
        if (deleteMessage.isNotBlank()) item { UiCard { AppText(deleteMessage, weight = FontWeight.Medium, color = MiuixTheme.colorScheme.primary, maxLines = 2) } }
        if (state.error.isNotBlank()) item { UiCard { AppText(state.error, size = 12.sp, maxLines = 4) } }
        items(subFolders, key = { "folder:" + folder + "/" + it }) { name ->
            val dk = folderKey(name)
            Card(Modifier.fillMaxWidth().combinedClickable(
                onClick = { if (selectionMode) toggle(dk) else folder = folderFull(name) },
                onLongClick = { selected = selected + dk }),
                insideMargin = PaddingValues(14.dp), cornerRadius = 18.dp) {
                if (selectionMode) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Icon(if (dk in selected) Icons.Outlined.CheckCircle else Icons.Outlined.RadioButtonUnchecked, null,
                            Modifier.size(20.dp), tint = MiuixTheme.colorScheme.primary)
                        AppText(if (dk in selected) "已选择文件夹" else "点击选择文件夹", size = 11.sp, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
                    }
                    Spacer(Modifier.height(6.dp))
                }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Icon(Icons.Outlined.Folder, null, Modifier.size(24.dp), tint = MiuixTheme.colorScheme.primary)
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        AppText(name, weight = FontWeight.Medium, maxLines = 2)
                        AppText("文件夹", size = 12.sp, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
                    }
                }
            }
        }
        items(filesHere, key = { it.directory + "|" + it.record.relativePath + "|" + it.record.sha256 + "|" + it.record.archivedAt }) { f ->
            val rel = relOf(f)
            val key = f.record.sha256 + "|" + f.record.relativePath + "|" + f.record.originalName
            val fk = fkey(f)
            val dl = fileDownloads[key]
            UiCard(Modifier.fillMaxWidth().combinedClickable(
                onClick = { if (selectionMode) toggle(fk) },
                onLongClick = { selected = selected + fk }), padding = PaddingValues(14.dp)) {
                if (selectionMode) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Icon(if (fk in selected) Icons.Outlined.CheckCircle else Icons.Outlined.RadioButtonUnchecked, null,
                            Modifier.size(20.dp), tint = MiuixTheme.colorScheme.primary)
                        AppText(if (fk in selected) "已选择" else "点击选择", size = 11.sp, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
                    }
                    Spacer(Modifier.height(6.dp))
                }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    val fileName = nameOf(rel)
                    if (fileName.endsWith(".apk", ignoreCase = true)) {
                        val (parsedName, _) = parseBackupApkName(fileName, rel)
                        val parsedKey = parsedName.trim().lowercase()
                        val matchedLocal = localApkByFileName[fileName.lowercase()]
                            ?: localApkByGroupKey[parsedKey]
                            ?: localApkByGroupKey[applicationFolderName(parsedName).trim().lowercase()]
                        val displayName = matchedLocal?.label?.trim()?.takeIf { it.isNotBlank() } ?: parsedName.ifBlank { fileName }
                        val keyName = displayName.trim().lowercase()
                        val matchedInstalled = installedByKey[keyName] ?: installedByKey[applicationFolderName(displayName).trim().lowercase()]
                        val pkg = matchedLocal?.packageName ?: matchedInstalled?.packageName.orEmpty()
                        val apkPath = dl?.savedPath?.takeIf { it.isNotBlank() } ?: matchedLocal?.path.orEmpty()
                        ApplicationIcon(model, pkg, displayName, 36.dp, apkPath = apkPath)
                    } else {
                        Icon(Icons.AutoMirrored.Outlined.InsertDriveFile, null, Modifier.size(24.dp), tint = MiuixTheme.colorScheme.primary)
                    }
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        AppText(nameOf(rel).ifBlank { "未命名文件" }, weight = FontWeight.Medium, maxLines = 2)
                        val deviceLabel = f.record.deviceName.ifBlank { if (f.record.deviceId == settings.deviceId) settings.deviceName.ifBlank { "本机" } else "其他设备" }
                        val line1 = listOfNotNull(
                            if (f.record.size > 0) fmtBytes(f.record.size, locale) else null,
                            deviceLabel,
                        ).joinToString(" · ")
                        AppText(line1, size = 12.sp, color = MiuixTheme.colorScheme.onSurfaceVariantSummary, maxLines = 1)
                        AppText(SimpleDateFormat("yyyy-MM-dd HH:mm", locale).format(Date(f.record.archivedAt)), size = 12.sp,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary, maxLines = 1)
                        if (dl?.status == "下载失败" && dl.error.isNotBlank()) AppText(dl.error, size = 11.sp, color = Color(0xFFD95454), maxLines = 2)
                        dl?.let { FileDownloadProgress(it, locale) }
                    }
                    val label = when {
                        dl?.active == true -> if (dl.total > 0) "${(dl.done * 100 / dl.total)}%" else "下载中"
                        dl?.status == "已下载" -> "已下载"
                        else -> "下载"
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        ActionButton("删除", { pendingDeleteFiles = listOf(f) }, compact = true, primary = false)
                        ActionButton(label, { model.downloadArchivedFile(f) }, compact = true, primary = !(dl?.active == true))
                    }
                }
            }
        }
        if (!state.loading && state.error.isBlank() && filesHere.isEmpty() && subFolders.isEmpty()) {
            item { UiCard { AppText(if (folder.isBlank()) "暂无已备份文件" else "此文件夹为空", size = 13.sp, color = MiuixTheme.colorScheme.onSurfaceVariantSummary) } }
        }
    }
    }
}

@Composable
private fun DefaultAppRulePage(model: SyncViewModel, close: () -> Unit) {
    val initial = remember { model.defaultAppRule() ?: AppRule(id = "default", name = "", packageName = "", remotePath = "",
        publish = true, subscribe = false, autoInstall = false, followUploadPath = true) }
    var publish by rememberSaveable { mutableStateOf(initial.publish) }
    var subscribe by rememberSaveable { mutableStateOf(initial.subscribe) }
    var install by rememberSaveable { mutableStateOf(initial.autoInstall) }
    var cleanup by rememberSaveable { mutableStateOf(initial.deleteExportAfterVerify) }
    var follow by rememberSaveable { mutableStateOf(initial.followUploadPath) }
    var enabled by rememberSaveable { mutableStateOf(initial.enabled) }
    var privateData by rememberSaveable { mutableStateOf(initial.backupPrivateData == true) }
    var verifyMode by rememberSaveable { mutableStateOf(initial.effectiveVerifyMode(null)) }
    var maxApkVersions by rememberSaveable { mutableStateOf(initial.effectiveMaxRemoteApkVersions(null)) }
    var maxPrivateBackups by rememberSaveable { mutableStateOf(initial.effectiveMaxPrivateDataBackups(null)) }
    var privateCompression by rememberSaveable { mutableStateOf(initial.effectivePrivateDataCompression(null)) }
    var privateUserId by rememberSaveable { mutableStateOf(initial.effectivePrivateDataUserId(null)) }
    val settings by model.settings.collectAsStateWithLifecycle()
    var softwarePath by rememberSaveable(settings.softwareUploadPath) { mutableStateOf(settings.softwareUploadPath) }
    var choosingDefaultDir by rememberSaveable { mutableStateOf(false) }
    EditorLayout("保存默认规则", {
        model.saveDefaultAppRule(initial.copy(
            publish = publish, subscribe = subscribe, autoInstall = install,
            deleteExportAfterVerify = cleanup, followUploadPath = follow, enabled = enabled,
            backupPrivateData = privateData,
            verifyMode = verifyMode,
            maxRemoteApkVersions = maxApkVersions,
            maxPrivateDataBackups = maxPrivateBackups,
            privateDataCompression = privateCompression,
            privateDataUserId = privateUserId,
        ))
        if (softwarePath != settings.softwareUploadPath) model.savePreferences(settings.copy(softwareUploadPath = softwarePath))
        close()
    }) {
        UiCard {
            AppText("说明", weight = FontWeight.Medium)
            Spacer(Modifier.height(6.dp))
            AppText("这里的选项是「添加软件」时使用的默认规则。未单独覆盖高级策略的已有软件规则也会自动继承这里的上传校验、保留份数与私有目录选项；需要个性化时可在单条软件规则页覆盖。", size = 12.sp, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
        }
        SectionLabel("默认上传目录")
        UiCard {
            UploadDirectoryField("默认软件上传目录", softwarePath, { softwarePath = it }, { choosingDefaultDir = true })
            Spacer(Modifier.height(4.dp))
            AppText("未单独设置远端目录的软件规则会使用此目录（与「连接配置 → 软件上传目录」是同一项，改动两处同步）。单条规则可在规则编辑页覆盖。", size = 11.sp, color = MiuixTheme.colorScheme.onSurfaceVariantSummary, maxLines = 4)
        }
        SectionLabel("默认同步方式")
        UiCard(padding = PaddingValues(0.dp)) {
            ToggleRow("发布本机版本", publish, { publish = it })
            GroupDivider()
            ToggleRow("订阅远端更新", subscribe, { subscribe = it })
            GroupDivider()
            ToggleRow("自动静默安装更新", install, { install = it }, "支持 Root 或 Shizuku（免 Root）自动静默安装；关闭时仍可通过系统安装器手动安装", subscribe)
            GroupDivider()
            ToggleRow("备份软件私有目录（需 Root）", privateData, { privateData = it }, "开启后，软件检查时自动打包全部私有目录上传，并在软件卡片右侧显示管理入口")
        }
        SectionLabel("上传校验与保留份数")
        UiCard {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                AppText("上传后校验策略", size = 13.sp, weight = FontWeight.Medium)
                BinaryChoiceRow(
                    left = "strict" to "完整回读 SHA-256",
                    right = "fast" to "快速校验（免全量回读）",
                    selected = verifyMode,
                    onChange = { verifyMode = it },
                )
                AppText(
                    if (verifyMode == "fast") "快速校验仅核验远端文件大小（免去大文件二次下载，公网提速明显）。"
                    else "严格模式：每次上传后全量回读远端文件校验 SHA-256，安全性最高。",
                    size = 11.sp,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    maxLines = 3,
                )
                GroupDivider()
                AppText("远端历史 APK 保留份数", size = 13.sp, weight = FontWeight.Medium)
                RetentionCountSelector(maxApkVersions) { maxApkVersions = it }
                AppText("每次发布新版本后，自动清理该软件超出份数的最旧远端安装包（不限为永久保留）。", size = 11.sp, color = MiuixTheme.colorScheme.onSurfaceVariantSummary, maxLines = 2)
                GroupDivider()
                AppText("远端私有目录备份保留份数", size = 13.sp, weight = FontWeight.Medium)
                RetentionCountSelector(maxPrivateBackups) { maxPrivateBackups = it }
                AppText("每次成功上传私有目录备份后，自动清理该软件超出份数的最旧快照。", size = 11.sp, color = MiuixTheme.colorScheme.onSurfaceVariantSummary, maxLines = 2)
            }
        }
        SectionLabel("私有目录高级选项（Root）")
        UiCard {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                AppText("归档压缩方式", size = 13.sp, weight = FontWeight.Medium)
                BinaryChoiceRow(
                    left = "gzip" to "Gzip 压缩 (.tar.gz)",
                    right = "none" to "极速无压缩 (.tar)",
                    selected = privateCompression,
                    onChange = { privateCompression = it },
                )
                AppText("大体积应用选「极速无压缩」可大幅缩短打包与恢复耗时。", size = 11.sp, color = MiuixTheme.colorScheme.onSurfaceVariantSummary, maxLines = 2)
                GroupDivider()
                AppText("目标 Android 用户空间", size = 13.sp, weight = FontWeight.Medium)
                BinaryChoiceRow(
                    left = "0" to "主用户 (0)",
                    right = "999" to "应用双开 (999)",
                    selected = if (privateUserId == 999) "999" else "0",
                    onChange = { privateUserId = it.toIntOrNull() ?: 0 },
                )
                AppText("支持小米应用双开（User 999）私有目录备份与恢复，默认主用户 0。", size = 11.sp, color = MiuixTheme.colorScheme.onSurfaceVariantSummary, maxLines = 2)
            }
        }
        UiCard(padding = PaddingValues(0.dp)) {
            ToggleRow("跟随配置上传目录", follow, { follow = it })
            GroupDivider()
            ToggleRow("启用规则", enabled, { enabled = it })
            GroupDivider()
            ToggleRow("校验后清理导出副本", cleanup, { cleanup = it }, "已安装软件不受影响")
        }
    }
    if (choosingDefaultDir) RemoteDirectoryPicker(model, settings, "",
        if (softwarePath.isBlank()) settings.softwareUploadPath else softwarePath,
        "选择默认软件上传目录",
        { path -> softwarePath = path; choosingDefaultDir = false }, { choosingDefaultDir = false })
}

private fun privateIntervalSummary(text: String, unit: String): String {
    val value = text.toLongOrNull()?.coerceAtLeast(0L) ?: 0L
    return if (value <= 0L) "每次检查都备份" else "每 $value $unit 备份一次"
}

@Composable
private fun IntervalUnitSelector(selected: String, enabled: Boolean, onSelect: (String) -> Unit) {
    val colors = MiuixTheme.colorScheme
    Row(Modifier.clip(RoundedCornerShape(10.dp)).background(colors.surfaceContainerHigh).padding(2.dp)) {
        listOf("天", "时", "分").forEach { unit ->
            val on = unit == selected
            Box(Modifier.clip(RoundedCornerShape(8.dp)).background(if (on) colors.primary else Color.Transparent)
                .clickable(enabled = enabled) { onSelect(unit) }.padding(horizontal = 10.dp, vertical = 6.dp)) {
                AppText(unit, size = 12.sp, weight = FontWeight.Medium,
                    color = if (on) Color.White else if (enabled) colors.onSurface else colors.onSurfaceVariantSummary)
            }
        }
    }
}

private fun privateIntervalDisplay(minutes: Long): Pair<String, String> = when {
    minutes <= 0 -> "0" to "分"
    minutes % 1440L == 0L -> (minutes / 1440L).toString() to "天"
    minutes % 60L == 0L -> (minutes / 60L).toString() to "时"
    else -> minutes.toString() to "分"
}

private fun privateIntervalMinutes(text: String, unit: String): Long {
    val value = text.toLongOrNull()?.coerceAtLeast(0L) ?: 0L
    return value * when (unit) { "天" -> 1440L; "时" -> 60L; else -> 1L }
}

@Composable
private fun AppEditor(initial: AppRule, model: SyncViewModel, close: () -> Unit, openPrivateData: (AppRule) -> Unit = {}) {
    val defaultAppRule by model.defaultAppRule.collectAsStateWithLifecycle()
    val defaultPrivateData = defaultAppRule?.backupPrivateData == true
    val defaultVerifyMode = defaultAppRule?.effectiveVerifyMode(null) ?: "strict"
    val defaultMaxApkVersions = defaultAppRule?.effectiveMaxRemoteApkVersions(null) ?: 0
    val defaultMaxPrivateBackups = defaultAppRule?.effectiveMaxPrivateDataBackups(null) ?: 0
    val defaultPrivateCompression = defaultAppRule?.effectivePrivateDataCompression(null) ?: "gzip"
    val defaultPrivateUserId = defaultAppRule?.effectivePrivateDataUserId(null) ?: 0
    var name by rememberSaveable { mutableStateOf(initial.name) }
    var remote by rememberSaveable { mutableStateOf(initial.remotePath) }
    var followPath by rememberSaveable { mutableStateOf(initial.followUploadPath) }
    var publish by rememberSaveable { mutableStateOf(initial.publish) }
    var subscribe by rememberSaveable { mutableStateOf(initial.subscribe) }
    var install by rememberSaveable { mutableStateOf(initial.autoInstall) }
    var enabled by rememberSaveable { mutableStateOf(initial.enabled) }
    var export by rememberSaveable { mutableStateOf(initial.exportTreeUri) }
    var cleanup by rememberSaveable { mutableStateOf(initial.deleteExportAfterVerify) }
    var privateData by rememberSaveable(initial.id, defaultPrivateData) { mutableStateOf(initial.effectiveBackupPrivateData(defaultAppRule)) }
    var privateDataTouched by rememberSaveable(initial.id) { mutableStateOf(initial.backupPrivateData != null) }
    var verifyMode by rememberSaveable(initial.id, defaultVerifyMode) { mutableStateOf(initial.effectiveVerifyMode(defaultAppRule)) }
    var verifyModeTouched by rememberSaveable(initial.id) { mutableStateOf(initial.verifyMode != null) }
    var maxApkVersions by rememberSaveable(initial.id, defaultMaxApkVersions) { mutableStateOf(initial.effectiveMaxRemoteApkVersions(defaultAppRule)) }
    var maxApkTouched by rememberSaveable(initial.id) { mutableStateOf(initial.maxRemoteApkVersions != null) }
    var maxPrivateBackups by rememberSaveable(initial.id, defaultMaxPrivateBackups) { mutableStateOf(initial.effectiveMaxPrivateDataBackups(defaultAppRule)) }
    var maxPrivateTouched by rememberSaveable(initial.id) { mutableStateOf(initial.maxPrivateDataBackups != null) }
    var privateCompression by rememberSaveable(initial.id, defaultPrivateCompression) { mutableStateOf(initial.effectivePrivateDataCompression(defaultAppRule)) }
    var privateCompressionTouched by rememberSaveable(initial.id) { mutableStateOf(initial.privateDataCompression != null) }
    var privateUserId by rememberSaveable(initial.id, defaultPrivateUserId) { mutableStateOf(initial.effectivePrivateDataUserId(defaultAppRule)) }
    var privateUserIdTouched by rememberSaveable(initial.id) { mutableStateOf(initial.privateDataUserId != null) }
    val initialInterval = privateIntervalDisplay(initial.privateDataIntervalMinutes)
    var intervalText by rememberSaveable(initial.id) { mutableStateOf(initialInterval.first) }
    var intervalUnit by rememberSaveable(initial.id) { mutableStateOf(initialInterval.second) }
    var rootOk by remember(initial.id) { mutableStateOf<Boolean?>(null) }
    var advanced by rememberSaveable { mutableStateOf(false) }
    var choosingRemote by rememberSaveable { mutableStateOf(false) }
    val apps by model.installedApps.collectAsStateWithLifecycle()
    val settings by model.settings.collectAsStateWithLifecycle()
    val saved by model.rules.collectAsStateWithLifecycle()
    val split = apps.firstOrNull { it.packageName == initial.packageName }?.isSplit == true
    val context = LocalContext.current
    val isSelf = initial.packageName == context.packageName
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) try {
            context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            export = uri.toString()
        } catch (_: Exception) { model.notify("目录授权失败，请选择可读写目录") }
    }
    val label = apps.firstOrNull { it.packageName == initial.packageName }?.label ?: initial.applicationName.ifBlank { initial.name }
    val destination = appUploadPath(initial.copy(remotePath = remote, followUploadPath = followPath, applicationName = label), settings.softwareUploadPath)
    LaunchedEffect(initial.id) { rootOk = withContext(Dispatchers.IO) { model.rootAvailable() } }
    val privateDataValue: Boolean? = if (isSelf) false else if (privateDataTouched || privateData != defaultPrivateData) privateData else null
    val verifyModeValue: String? = if (verifyModeTouched || verifyMode != defaultVerifyMode) verifyMode else null
    val maxApkValue: Int? = if (maxApkTouched || maxApkVersions != defaultMaxApkVersions) maxApkVersions else null
    val maxPrivateValue: Int? = if (maxPrivateTouched || maxPrivateBackups != defaultMaxPrivateBackups) maxPrivateBackups else null
    val compressionValue: String? = if (privateCompressionTouched || privateCompression != defaultPrivateCompression) privateCompression else null
    val userIdValue: Int? = if (privateUserIdTouched || privateUserId != defaultPrivateUserId) privateUserId else null
    EditorLayout("保存规则", { model.saveApp(initial.copy(name = name, remotePath = destination, followUploadPath = followPath, publish = publish,
        subscribe = subscribe, autoInstall = if (isSelf) false else install, enabled = enabled, exportTreeUri = export, deleteExportAfterVerify = cleanup,
        backupPrivateData = privateDataValue, privateDataIntervalMinutes = privateIntervalMinutes(intervalText, intervalUnit),
        verifyMode = verifyModeValue, maxRemoteApkVersions = maxApkValue, maxPrivateDataBackups = maxPrivateValue,
        privateDataCompression = compressionValue, privateDataUserId = userIdValue), close) }) {
        UiCard(padding = PaddingValues(14.dp)) { ApplicationIdentity(model, initial.packageName, initial.name) }
        UiCard {
            ToggleRow("跟随配置上传目录", followPath, { if (!it) remote = destination; followPath = it })
            Spacer(Modifier.height(6.dp))
            if (followPath) {
                AppText("远端目录", size = 12.sp, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
                AppText(destination, maxLines = 3)
                AppText("跟随 OpenList 软件上传目录", size = 11.sp, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
            } else {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Box(Modifier.weight(1f)) { EditField("远端目录", remote, { remote = it.replace('\n', ' ') }, multiline = true) }
                    IconButton(onClick = { choosingRemote = true }) { Icon(Icons.Outlined.Folder, "选择远端目录", Modifier.size(24.dp)) }
                }
                AppText("该规则将上传到此目录（不再跟随全局软件上传目录）。", size = 11.sp, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
            }
        }
        SectionLabel("同步方式")
        UiCard(padding = PaddingValues(0.dp)) {
            ToggleRow("发布本机版本", publish, { publish = it })
            GroupDivider()
            ToggleRow("订阅远端更新", subscribe, { subscribe = it })
            GroupDivider()
            ToggleRow("自动静默安装更新", if (isSelf) false else install, { install = it },
                if (isSelf) "客户端自身不支持后台静默覆盖安装；下载后可手动安装或通过「设置 → 关于 → 检查更新」升级"
                else "支持 Root 或 Shizuku（免 Root）自动静默安装；关闭时仍可手动通过系统安装器安装",
                enabled = !isSelf && subscribe)
            GroupDivider()
            ToggleRow("备份软件私有目录（需 Root）", if (isSelf) false else privateData, { on ->
                if (!on) { privateData = false; privateDataTouched = true } else {
                    val available = rootOk ?: model.rootAvailable().also { rootOk = it }
                    if (available) { privateData = true; privateDataTouched = true }
                    else { model.toast("该功能需要 Root 权限") }
                }
            }, if (isSelf) "客户端自身请使用「设置 → 配置备份」导出/导入规则与设置，不支持直接覆盖运行中的私有目录"
                else "打包全部私有目录为 .tar.gz 上传到远端（恢复前自动暂存原数据，失败自动回滚）；开启后可在软件卡片右侧图标查看与恢复",
                enabled = !isSelf)
            if (!isSelf && privateData) {
                GroupDivider()
                val intervalEditable = rootOk == true
                Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp).alpha(if (intervalEditable) 1f else 0.45f),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        AppText("备份间隔", size = 14.sp, weight = FontWeight.Medium)
                        AppText(if (intervalEditable) privateIntervalSummary(intervalText, intervalUnit)
                            else "需要 Root 权限后才能设置", size = 11.sp,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary, maxLines = 2)
                    }
                    TextField(intervalText, { if (intervalEditable) intervalText = it.filter(Char::isDigit).take(6) },
                        label = "", singleLine = true, insideMargin = DpSize(10.dp, 8.dp), cornerRadius = 12.dp,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        textStyle = MiuixTheme.textStyles.main.copy(fontSize = 14.sp, lineHeight = 20.sp),
                        modifier = Modifier.width(76.dp).heightIn(min = 44.dp))
                    IntervalUnitSelector(intervalUnit, intervalEditable) { intervalUnit = it }
                }
                AppText(if (intervalEditable) "只有距上次成功备份超过该间隔才随检查备份；手动「立即备份」不受限制。"
                    else "该功能需要 Root 权限。", Modifier.padding(start = 16.dp, end = 16.dp, bottom = 12.dp),
                    size = 11.sp, color = MiuixTheme.colorScheme.onSurfaceVariantSummary, maxLines = 3)
                GroupDivider()
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    AppText("私有目录归档压缩方式", size = 13.sp, weight = FontWeight.Medium)
                    BinaryChoiceRow(
                        left = "gzip" to "Gzip 压缩 (.tar.gz)",
                        right = "none" to "极速无压缩 (.tar)",
                        selected = privateCompression,
                        onChange = { privateCompression = it; privateCompressionTouched = true },
                    )
                    AppText("大体积应用选「极速无压缩」可显著缩短打包与恢复耗时。", size = 11.sp, color = MiuixTheme.colorScheme.onSurfaceVariantSummary, maxLines = 2)
                    GroupDivider()
                    AppText("目标 Android 用户空间", size = 13.sp, weight = FontWeight.Medium)
                    BinaryChoiceRow(
                        left = "0" to "主用户 (0)",
                        right = "999" to "应用双开 (999)",
                        selected = if (privateUserId == 999) "999" else "0",
                        onChange = { privateUserId = it.toIntOrNull() ?: 0; privateUserIdTouched = true },
                    )
                    AppText("支持小米应用双开（User 999）私有目录备份与恢复，默认主用户 0。", size = 11.sp, color = MiuixTheme.colorScheme.onSurfaceVariantSummary, maxLines = 2)
                    GroupDivider()
                    AppText("远端私有目录备份保留份数", size = 13.sp, weight = FontWeight.Medium)
                    RetentionCountSelector(maxPrivateBackups) { maxPrivateBackups = it; maxPrivateTouched = true }
                    AppText("每次成功上传私有目录备份后，自动清理超出份数的最旧快照（不限为永久保留）。", size = 11.sp, color = MiuixTheme.colorScheme.onSurfaceVariantSummary, maxLines = 2)
                }
            }
        }
        SectionLabel("上传校验与保留份数")
        UiCard {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                AppText("上传后校验策略", size = 13.sp, weight = FontWeight.Medium)
                BinaryChoiceRow(
                    left = "strict" to "完整回读 SHA-256",
                    right = "fast" to "快速校验（免全量回读）",
                    selected = verifyMode,
                    onChange = { verifyMode = it; verifyModeTouched = true },
                )
                AppText(
                    if (verifyMode == "fast") "快速校验仅核验远端文件大小（免去大文件二次下载，公网提速明显）。"
                    else "严格模式：每次上传后全量回读远端文件校验 SHA-256，安全性最高。",
                    size = 11.sp,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    maxLines = 3,
                )
                GroupDivider()
                AppText("远端历史 APK 保留份数", size = 13.sp, weight = FontWeight.Medium)
                RetentionCountSelector(maxApkVersions) { maxApkVersions = it; maxApkTouched = true }
                AppText("每次发布新版本后，自动清理超出份数的最旧远端安装包（不限为永久保留）。", size = 11.sp, color = MiuixTheme.colorScheme.onSurfaceVariantSummary, maxLines = 2)
            }
        }
        if (split) AppText("分包应用会打包为单个 .apks 归档上传；下载后可在记录页或备份软件中直接安装（有 Root 静默安装，无 Root 拉起系统安装器），暂不支持后台自动静默安装。", size = 12.sp, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
        UiCard(padding = PaddingValues(0.dp)) {
            MenuRow(if (advanced) "收起更多选项" else "更多选项", "名称、导出目录与本地清理", onClick = { advanced = !advanced })
            if (advanced) {
                GroupDivider()
                Column(Modifier.padding(16.dp)) { EditField("规则名称", name, { name = it }) }
                ToggleRow("启用规则", enabled, { enabled = it })
                MenuRow("APK 导出目录", if (export.isBlank()) "默认（Download/MultiSync）" else folderLabel(export), Icons.Outlined.Folder) { picker.launch(null) }
                ToggleRow("校验后清理导出副本", cleanup, { cleanup = it }, "已安装软件不受影响")
            }
        }
        val savedRule = saved.firstOrNull { it.id == initial.id }?.let { runCatching { SyncJson.decodeFromString<AppRule>(it.payload) }.getOrNull() }
        if (!isSelf && privateData && savedRule != null) {
            UiCard(padding = PaddingValues(0.dp)) {
                MenuRow("远端私有目录文件", "查看、上传、下载并恢复此软件的私有目录备份", Icons.Outlined.Folder) { openPrivateData(savedRule) }
            }
        }
        if (saved.any { it.id == initial.id }) ActionButton("移除此规则", { model.deleteRule(initial.id); close() }, Modifier.fillMaxWidth(), primary = false)
    }
    if (choosingRemote) RemoteDirectoryPicker(model, settings, "",
        if (remote.isBlank()) settings.softwareUploadPath else remote,
        "选择软件远端目录",
        { path -> remote = path; choosingRemote = false }, { choosingRemote = false })
}

@Composable
private fun BackupEditor(initial: BackupRule, model: SyncViewModel, close: () -> Unit) {
    var name by rememberSaveable { mutableStateOf(initial.name) }
    var source by rememberSaveable { mutableStateOf(initial.sourceTreeUri) }
    var remote by rememberSaveable { mutableStateOf(initial.remotePath) }
    var followPath by rememberSaveable { mutableStateOf(initial.followUploadPath) }
    var stable by rememberSaveable { mutableStateOf(initial.stableSeconds.toString()) }
    var cleanup by rememberSaveable { mutableStateOf(initial.deleteAfterVerify) }
    var enabled by rememberSaveable { mutableStateOf(initial.enabled) }
    var recursive by rememberSaveable { mutableStateOf(initial.recursive) }
    var advanced by rememberSaveable { mutableStateOf(false) }
    var chooseDevice by rememberSaveable { mutableStateOf(false) }
    var choosingRemote by rememberSaveable { mutableStateOf(false) }
    val saved by model.rules.collectAsStateWithLifecycle()
    val settings by model.settings.collectAsStateWithLifecycle()
    val context = LocalContext.current
    fun selected(uri: String) { model.checkBackupDirectory(uri, cleanup) { info -> source = uri; if (name.isBlank()) name = info.name } }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        result.data?.data?.let { uri -> try {
            val granted = result.data!!.flags and (Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            require(granted and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0) { "未获得目录读取权限，请重新授权" }
            val persistentFlags = if (granted and Intent.FLAG_GRANT_WRITE_URI_PERMISSION != 0)
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION else Intent.FLAG_GRANT_READ_URI_PERMISSION
            context.contentResolver.takePersistableUriPermission(uri, persistentFlags)
            selected(uri.toString())
        } catch (exception: Exception) { model.notify(exception.message ?: "长期目录授权失败，请选择设备目录或系统文件管理器") } }
    }
    fun systemPicker() = picker.launch(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or
        Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or Intent.FLAG_GRANT_PREFIX_URI_PERMISSION))
    val destination = if (followPath) settings.fileUploadPath else remote
    EditorLayout("保存规则", { model.saveBackup(initial.copy(name = name, sourceTreeUri = source, remotePath = destination, followUploadPath = followPath,
        stableSeconds = stable.toLongOrNull() ?: 0, deleteAfterVerify = cleanup, enabled = enabled, recursive = recursive), close) }) {
        UiCard { Column(verticalArrangement = Arrangement.spacedBy(6.dp)) { EditField("规则名称", name, { name = it }, "给这条文件备份规则起个名字，便于在文件备份页切换") } }
        UiCard(padding = PaddingValues(0.dp)) {
            MenuRow("本地备份目录", if (source.isBlank()) "选择设备目录或系统授权目录" else folderLabel(source), Icons.Outlined.Folder) { chooseDevice = true }
            if (source.isNotBlank()) { GroupDivider(); MenuRow("检查目录读取权限", "验证目录与文件是否可读", Icons.Outlined.Security) { selected(source) } }
        }
        UiCard {
            ToggleRow("跟随配置上传目录", followPath, { if (!it) remote = destination; followPath = it })
            Spacer(Modifier.height(6.dp))
            if (followPath) {
                AppText("远端目录", size = 12.sp, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
                AppText(destination, maxLines = 3)
                AppText("跟随 OpenList 文件上传目录", size = 11.sp, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
            } else {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Box(Modifier.weight(1f)) { EditField("远端目录", remote, { remote = it.replace('\n', ' ') }, multiline = true) }
                    IconButton(onClick = { choosingRemote = true }) { Icon(Icons.Outlined.Folder, "选择远端目录", Modifier.size(24.dp)) }
                }
            }
        }
        UiCard(padding = PaddingValues(0.dp)) { ToggleRow("校验后清理本地", cleanup, { cleanup = it }, "新文件和重复文件均先校验远端；本地清理不会删除远端归档") }
        UiCard(padding = PaddingValues(0.dp)) {
            MenuRow(if (advanced) "收起扫描选项" else "扫描选项", "名称、子目录与稳定等待", onClick = { advanced = !advanced })
            if (advanced) {
                GroupDivider()
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    EditField("稳定等待（秒）", stable, { stable = it }, "至少 60 秒；首次扫描发现已超过该时长的历史文件会直接归档", KeyboardType.Number)
                }
                ToggleRow("启用规则", enabled, { enabled = it })
                ToggleRow("包含子目录", recursive, { recursive = it })
            }
        }
        if (saved.any { it.id == initial.id }) ActionButton("移除此规则", { model.deleteRule(initial.id); close() }, Modifier.fillMaxWidth(), primary = false)
    }
    if (choosingRemote) RemoteDirectoryPicker(model, settings, "",
        if (remote.isBlank()) settings.fileUploadPath else remote,
        "选择文件远端目录",
        { path -> remote = path; choosingRemote = false }, { choosingRemote = false })
    if (chooseDevice) LocalDirectoryPicker(model, source, { uri -> chooseDevice = false; selected(uri) }, ::systemPicker, { chooseDevice = false })
}

@Composable
private fun SettingsHub(settings: Settings, root: String, model: SyncViewModel, open: (String) -> Unit) {
    val context = LocalContext.current
    val appVersion = remember(context) { runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName }.getOrNull().orEmpty().ifBlank { "?" } }
    val fileAccess by model.fileAccess.collectAsStateWithLifecycle()
    val localNetwork by model.localNetworkAccess.collectAsStateWithLifecycle()
    val shizukuStatus by model.shizuku.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) { model.refreshShizuku() }
    val localPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { model.refreshLocalNetworkAccess() }
    val notifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted -> model.notify(if (granted) "通知已启用" else "可在应用内查看任务状态") }
    PageColumn {
        SectionLabel("同步服务")
        UiCard(padding = PaddingValues(0.dp)) {
            MenuRow(
                "同步服务器连接",
                when {
                    settings.baseUrl.isBlank() -> "尚未配置（支持 OpenList WebDAV / SFTP 直连）"
                    isSftpUrl(settings.baseUrl) -> "SFTP 直连 · 已配置"
                    else -> "OpenList / WebDAV · 已配置"
                },
                Icons.Outlined.Cloud,
            ) { open("connection") }
            GroupDivider()
            MenuRow("设备与调度", "${settings.deviceName} · ${scheduleSummary(settings)}", Icons.Outlined.Schedule) { open("schedule") }
            GroupDivider()
            MenuRow("配置备份", "导出备份、导入恢复", Icons.Outlined.SettingsBackupRestore) { open("configuration-backup") }
            GroupDivider()
            MenuRow("软件默认规则", "添加软件时快捷开关默认套用此规则", Icons.Outlined.GridView) { open("default-app-rule") }
            GroupDivider()
            MenuRow("最近任务", "查看最近 30 条同步任务汇总", Icons.Outlined.Schedule) { open("recent-tasks") }
        }
        SectionLabel("权限")
        UiCard(padding = PaddingValues(0.dp)) {
            MenuRow("文件访问权限", if (fileAccess) "设备存储已授权（Download/MultiSync）" else "未授权全部文件，可使用系统目录选择器", Icons.Outlined.Folder) { open("file-access") }
            if (Build.VERSION.SDK_INT >= 37) {
                GroupDivider()
                MenuRow("局域网访问", if (localNetwork) "已授权，可使用局域网与 SSH 通道" else "局域网或 SSH 通道需要此权限", Icons.Outlined.Wifi) {
                    localPermission.launch(dev.multisync.app.data.LOCAL_NETWORK_PERMISSION)
                }
            }
            GroupDivider()
            MenuRow(
                "Shizuku 授权（免 Root 静默安装）",
                when (shizukuStatus) {
                    ShizukuStatus.AUTHORIZED -> "已授权，支持免 Root 自动静默安装单包与 .apks 分包"
                    ShizukuStatus.NEED_PERMISSION -> "检测到 Shizuku 正在运行，点击授予安装权限"
                    ShizukuStatus.NOT_RUNNING -> "未运行或未安装（可选，用于免 Root 自动安装）"
                },
                Icons.Outlined.SystemUpdate,
            ) { model.requestShizukuPermission() }
            GroupDivider()
            MenuRow("Root 授权", if (root == "未检查" || root == "尚未检查") "用于私有目录备份/恢复与静默安装（点击检查）" else root, Icons.Outlined.Security) { model.checkRoot() }
            if (Build.VERSION.SDK_INT >= 33) { GroupDivider(); MenuRow("任务通知", "后台同步与下载进度通知", Icons.Outlined.Notifications) { notifications.launch(Manifest.permission.POST_NOTIFICATIONS) } }
        }
        SectionLabel("诊断")
        UiCard(padding = PaddingValues(0.dp)) {
            MenuRow("查看日志", "按级别筛选与搜索任务日志，支持长按复制", Icons.Outlined.Description) { open("all-logs") }
            GroupDivider()
            MenuRow("导出日志", "导出任务日志文本到 Download/MultiSync", Icons.Outlined.Download) { model.exportLogs() }
        }
        SectionLabel("应用")
        UiCard(padding = PaddingValues(0.dp)) {
            MenuRow("外观", when (settings.theme) { "light" -> "浅色"; "dark" -> "深色"; else -> "跟随系统" }, Icons.Outlined.Palette) { open("appearance") }
            GroupDivider()
            MenuRow("关于", "多端同步 $appVersion", Icons.Outlined.Info) { open("about") }
        }
    }
}

@Composable
private fun ConnectionEditor(initial: Settings, model: SyncViewModel, close: () -> Unit, openGuide: () -> Unit) {
    var url by rememberSaveable(initial.baseUrl) { mutableStateOf(initial.baseUrl) }
    var username by rememberSaveable(initial.username) { mutableStateOf(initial.username) }
    var password by remember { mutableStateOf("") }
    var http by rememberSaveable(initial.allowHttp) { mutableStateOf(initial.allowHttp) }
    var softwarePath by rememberSaveable(initial.softwareUploadPath) { mutableStateOf(initial.softwareUploadPath) }
    var filePath by rememberSaveable(initial.fileUploadPath) { mutableStateOf(initial.fileUploadPath) }
    var choosing by rememberSaveable { mutableStateOf("") }
    var ssh by rememberSaveable(initial.sshEnabled) { mutableStateOf(initial.sshEnabled) }
    var tunnelHelp by rememberSaveable { mutableStateOf(false) }
    val context = LocalContext.current
    val tunnelPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) model.importUploadTunnel(uri, url) { ssh = true }
    }
    fun draft() = initial.copy(baseUrl = url, username = username, allowHttp = http, softwareUploadPath = softwarePath, fileUploadPath = filePath, sshEnabled = ssh)
    EditorLayout("保存连接", { model.saveSettings(draft(), password) { password = ""; close() } }) {
        UiCard {
            Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                EditField("服务器地址（WebDAV / SFTP）", url, { url = it }, "例如 https://example.com/dav/ 或 sftp://192.168.1.10/sync/", KeyboardType.Uri)
                EditField("用户名", username, { username = it })
                EditField("密码", password, { password = it }, if (initial.hasPassword) "已保存密码，留空保持" else "", KeyboardType.Password, password = true)
            }
        }
        UiCard(padding = PaddingValues(0.dp)) {
            ToggleRow("允许 HTTP", http, { http = it }, "默认使用 HTTPS")
            AppText("若本地部署 OpenList，则需开启本选项", Modifier.padding(start = 16.dp, end = 16.dp, bottom = 12.dp), size = 11.sp,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary, maxLines = 2)
        }
        SectionLabel("上传通道")
        UiCard {
            ToggleRow("使用加密上传通道", ssh, { ssh = it }, if (initial.hasSshTunnel) "已导入，可用于上传与校验" else "导入受限 SSH 上传通道（仅端口转发）")
            Spacer(Modifier.height(10.dp))
            ActionButton("导入上传通道", { tunnelPicker.launch(arrayOf("application/json", "text/*", "application/octet-stream")) }, Modifier.fillMaxWidth(), primary = false)
            if (initial.hasSshTunnel) {
                Spacer(Modifier.height(8.dp))
                ActionButton("测试上传通道", { model.testUploadTunnel(draft(), password) }, Modifier.fillMaxWidth(), primary = false)
            }
            GroupDivider()
            MenuRow(if (tunnelHelp) "收起加密通道说明" else "加密通道：用途与获取方式", "为什么用、怎么获取 SSH 通道", Icons.AutoMirrored.Outlined.HelpOutline) { tunnelHelp = !tunnelHelp }
            if (tunnelHelp) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    AppText("用途", weight = FontWeight.Medium, size = 13.sp)
                    AppText("开启后，上传、下载和版本对比都会通过 SSH 只转发到本机 OpenList 的 127.0.0.1:5244，绕过 Cloudflare 或反向代理的请求限流（避免 HTTP 429），并降低公网延迟。该私钥仅用于端口转发，不能登录或执行命令；App 使用 Android Keystore 加密保存，并固定校验服务器主机密钥。通道绑定 OpenList 地址，换站点需重新导入。", size = 12.sp, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
                    Spacer(Modifier.height(4.dp))
                    AppText("获取 SSH 通道（通用，自行创建）", weight = FontWeight.Medium, size = 13.sp)
                    AppText("它就是一个“受限 SSH 端口转发通道”，可在任何运行 OpenList 的 Linux 服务器上自行创建，不依赖其他服务。所需字段：host、port、username、host_key、private_key、openlist_urls。", size = 12.sp, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
                    AppText("前提：SSH 登录的就是运行 OpenList 的那台机器；OpenList 监听 127.0.0.1:5244 并提供 /dav；服务器允许 TCP 转发（sshd 默认开启）。", size = 12.sp, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
                    AppText("1) 建只做转发的账号：sudo useradd -m -s /usr/sbin/nologin multisync", size = 12.sp, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
                    AppText("2) 生成专用密钥：ssh-keygen -t ed25519 -f multisync_tunnel -N \"\"", size = 12.sp, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
                    AppText("3) 把 multisync_tunnel.pub 写入 /home/multisync/.ssh/authorized_keys，并在行首加限制：no-pty,no-X11-forwarding,no-agent-forwarding,no-user-rc,permitopen=\"127.0.0.1:5244\"", size = 12.sp, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
                    AppText("4) 取 host_key：cat /etc/ssh/ssh_host_ed25519_key.pub，取 ssh-ed25519 之后那段 AAAA…", size = 12.sp, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
                    AppText("5) 组装 JSON 并存成 .json：{ \"host\":\"服务器地址\", \"port\":22, \"username\":\"multisync\", \"host_key\":\"AAAA…\", \"private_key\":\"第2步生成的私钥内容\", \"openlist_urls\":[\"https://你的 OpenList 域名\"] }", size = 12.sp, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
                    AppText("6) 在此页「导入上传通道」选择该 .json → 打开「使用加密上传通道」→「测试上传通道」核验。openlist_urls 需与 WebDAV 地址的源站一致。", size = 12.sp, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
                }
            }
        }
        SectionLabel("上传与版本对比来源")
        UiCard {
            Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                UploadDirectoryField("软件上传目录", softwarePath, { softwarePath = it }, { choosing = "software" })
                AppText("软件按应用名称创建子目录。文件备份的远端目录在每条文件备份规则里单独选择。", size = 11.sp,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary, maxLines = 3)
            }
        }
        ActionButton("测试连接", { model.testConnection(draft(), password) }, Modifier.fillMaxWidth(), primary = false)
        SectionLabel("OpenList 与 Termux")
        UiCard(padding = PaddingValues(0.dp)) {
            MenuRow("OpenList 官方 GitHub", "OpenListTeam/OpenList", Icons.Outlined.Link) {
                runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/OpenListTeam/OpenList"))) }
            }
            GroupDivider()
            MenuRow("Termux GitHub", "termux/termux-app（无需 root 的终端）", Icons.Outlined.Link) {
                runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/termux/termux-app"))) }
            }
            GroupDivider()
            MenuRow("Termux 无 root 部署 OpenList", "查看部署步骤（本机 127.0.0.1，无需 root）", Icons.AutoMirrored.Outlined.HelpOutline, openGuide)
        }
    }
    if (choosing.isNotEmpty()) RemoteDirectoryPicker(model, draft(), password,
        if (choosing == "software") softwarePath else filePath,
        if (choosing == "software") "选择软件目录" else "选择文件目录",
        { path -> if (choosing == "software") softwarePath = path else filePath = path; choosing = "" }, { choosing = "" })
}

@Composable
private fun UploadDirectoryField(label: String, value: String, change: (String) -> Unit, pick: () -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Box(Modifier.weight(1f)) { EditField(label, value, { change(it.replace('\n', ' ')) }) }
        IconButton(onClick = pick) { Icon(Icons.Outlined.Folder, "选择$label", Modifier.size(24.dp)) }
    }
}

@Composable
private fun ScheduleEditor(initial: Settings, model: SyncViewModel, close: () -> Unit) {
    val deviceContext = LocalContext.current
    val modelName = remember(deviceContext) { dev.multisync.app.data.DeviceName.display(deviceContext) }
    val intervalParts = privateIntervalDisplay(initial.intervalMinutes)
    var intervalText by rememberSaveable(initial.intervalMinutes) { mutableStateOf(intervalParts.first) }
    var intervalUnit by rememberSaveable(initial.intervalMinutes) { mutableStateOf(intervalParts.second) }
    var mode by rememberSaveable(initial.scheduleMode) { mutableStateOf(if (initial.scheduleMode == "weekly") "weekly" else "interval") }
    var days by remember(initial.weeklyDays) { mutableStateOf(initial.weeklyDays.toSet()) }
    var hour by rememberSaveable(initial.weeklyHour) { mutableStateOf(initial.weeklyHour.toString().padStart(2, '0')) }
    var minute by rememberSaveable(initial.weeklyMinute) { mutableStateOf(initial.weeklyMinute.toString().padStart(2, '0')) }
    var unmetered by rememberSaveable(initial.unmeteredOnly) { mutableStateOf(initial.unmeteredOnly) }
    EditorLayout("保存设置", {
        val h = hour.toIntOrNull(); val m = minute.toIntOrNull()
        if (mode == "weekly" && days.isEmpty()) { model.toast("请选择至少一个星期"); return@EditorLayout }
        if (mode == "weekly" && (h == null || h !in 0..23 || m == null || m !in 0..59)) {
            model.toast("时间格式不正确，小时 0-23，分钟 0-59"); return@EditorLayout
        }
        model.savePreferences(initial.copy(deviceName = modelName,
            intervalMinutes = privateIntervalMinutes(intervalText, intervalUnit).coerceAtLeast(15),
            scheduleMode = mode, weeklyDays = days.sorted(), weeklyHour = h ?: 8, weeklyMinute = m ?: 0,
            unmeteredOnly = unmetered))
        close()
    }) {
        UiCard {
            AppText("本机名称", size = 12.sp, weight = FontWeight.Medium, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
            Spacer(Modifier.height(4.dp))
            AppText(modelName, size = 15.sp, weight = FontWeight.Medium)
            AppText("自动读取手机型号，无需手动填写", size = 11.sp, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
        }
        SectionLabel("检查周期")
        UiCard(padding = PaddingValues(0.dp)) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                ScheduleModeSelector(mode) { mode = it }
                if (mode == "interval") {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            AppText("间隔", Modifier.weight(1f), size = 14.sp, weight = FontWeight.Medium)
                            ScheduleNumberField(intervalText, { intervalText = it.filter(Char::isDigit).take(6) })
                            IntervalUnitSelector(intervalUnit, true) { intervalUnit = it }
                        }
                        AppText(privateIntervalSummary(intervalText, intervalUnit), size = 12.sp, color = MiuixTheme.colorScheme.primary)
                        AppText("至少 15 分钟；系统休眠时可能延迟。", size = 11.sp, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
                    }
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        AppText("星期（可多选）", size = 12.sp, weight = FontWeight.Medium, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
                        WeekdaySelector(days) { days = it }
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            AppText("时间", Modifier.weight(1f), size = 14.sp, weight = FontWeight.Medium)
                            ScheduleNumberField(hour, { hour = it.filter(Char::isDigit).take(2) })
                            AppText(":", size = 16.sp, weight = FontWeight.Medium)
                            ScheduleNumberField(minute, { minute = it.filter(Char::isDigit).take(2) })
                        }
                        AppText(weeklyScheduleSummary(days, hour, minute), size = 12.sp, color = MiuixTheme.colorScheme.primary, maxLines = 2)
                        AppText("到点后自动执行一次检查；设备休眠时可能延迟。", size = 11.sp, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
                    }
                }
            }
        }
        UiCard(padding = PaddingValues(0.dp)) { ToggleRow("只在 Wi‑Fi 下自动同步", unmetered, { unmetered = it }, "开启后定时自动检查与非本机手动下载仅在 Wi‑Fi 等不计流量网络运行；手动检查及本机 127.0.0.1 OpenList 不受此限制。") }
    }
}

@Composable
private fun BinaryChoiceRow(left: Pair<String, String>, right: Pair<String, String>, selected: String, onChange: (String) -> Unit) {
    val colors = MiuixTheme.colorScheme
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(colors.surfaceContainerHigh).padding(3.dp)) {
        listOf(left, right).forEach { (value, label) ->
            val on = selected == value
            Box(Modifier.weight(1f).clip(RoundedCornerShape(9.dp)).background(if (on) colors.primary else Color.Transparent)
                .clickable { onChange(value) }.padding(vertical = 8.dp, horizontal = 6.dp), contentAlignment = Alignment.Center) {
                AppText(label, size = 12.sp, weight = FontWeight.Medium, color = if (on) Color.White else colors.onSurface, maxLines = 1)
            }
        }
    }
}

@Composable
private fun RetentionCountSelector(selected: Int, onChange: (Int) -> Unit) {
    val colors = MiuixTheme.colorScheme
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        listOf(0 to "不限", 1 to "1", 2 to "2", 3 to "3", 5 to "5", 10 to "10").forEach { (count, label) ->
            val on = selected == count
            Box(Modifier.weight(1f).height(34.dp).clip(RoundedCornerShape(10.dp))
                .background(if (on) colors.primary else colors.surfaceContainerHigh)
                .clickable { onChange(count) }, contentAlignment = Alignment.Center) {
                AppText(label, size = 12.sp, weight = if (on) FontWeight.SemiBold else FontWeight.Normal,
                    color = if (on) Color.White else colors.onSurface, maxLines = 1)
            }
        }
    }
}

@Composable
private fun ScheduleModeSelector(selected: String, onChange: (String) -> Unit) {
    val colors = MiuixTheme.colorScheme
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(colors.surfaceContainerHigh).padding(3.dp)) {
        listOf("interval" to "按间隔", "weekly" to "每周").forEach { (value, label) ->
            val on = selected == value
            Box(Modifier.weight(1f).clip(RoundedCornerShape(9.dp)).background(if (on) colors.primary else Color.Transparent)
                .clickable { onChange(value) }.padding(vertical = 9.dp), contentAlignment = Alignment.Center) {
                AppText(label, size = 13.sp, weight = FontWeight.Medium, color = if (on) Color.White else colors.onSurface)
            }
        }
    }
}

@Composable
private fun WeekdaySelector(selected: Set<Int>, onChange: (Set<Int>) -> Unit) {
    val colors = MiuixTheme.colorScheme
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        listOf(1 to "一", 2 to "二", 3 to "三", 4 to "四", 5 to "五", 6 to "六", 7 to "日").forEach { (day, label) ->
            val on = day in selected
            Box(Modifier.weight(1f).height(38.dp).clip(RoundedCornerShape(10.dp))
                .background(if (on) colors.primary else colors.surfaceContainerHigh)
                .clickable { onChange(if (on) selected - day else selected + day) }, contentAlignment = Alignment.Center) {
                AppText(label, size = 12.sp, weight = if (on) FontWeight.Medium else FontWeight.Normal,
                    color = if (on) Color.White else colors.onSurface)
            }
        }
    }
}

@Composable
private fun ScheduleNumberField(value: String, onChange: (String) -> Unit) {
    TextField(value, onChange, label = "", singleLine = true, insideMargin = DpSize(8.dp, 6.dp), cornerRadius = 12.dp,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        textStyle = MiuixTheme.textStyles.main.copy(fontSize = 15.sp, lineHeight = 21.sp),
        modifier = Modifier.width(64.dp).heightIn(min = 40.dp))
}

private fun scheduleSummary(settings: Settings): String {
    if (settings.scheduleMode == "weekly" && settings.weeklyDays.isNotEmpty()) {
        return weeklyScheduleSummary(settings.weeklyDays.toSet(), settings.weeklyHour.toString(), settings.weeklyMinute.toString())
    }
    val (value, unit) = privateIntervalDisplay(settings.intervalMinutes)
    return if (value == "0") "每次检查" else "每 $value $unit"
}

private fun weeklyScheduleSummary(days: Set<Int>, hour: String, minute: String): String {
    if (days.isEmpty()) return "尚未选择星期"
    val names = mapOf(1 to "一", 2 to "二", 3 to "三", 4 to "四", 5 to "五", 6 to "六", 7 to "日")
    val sorted = days.sorted()
    val label = when {
        sorted.size == 7 -> "每天"
        sorted.size >= 3 && sorted == (sorted.first()..sorted.last()).toList() ->
            "每周${names[sorted.first()]}至周${names[sorted.last()]}"
        else -> sorted.joinToString("、") { "每周${names[it]}" }
    }
    val h = hour.toIntOrNull(); val m = minute.toIntOrNull()
    val time = if (h != null && m != null) String.format(java.util.Locale.US, "%02d:%02d", h, m) else "--:--"
    return "$label $time"
}

@Composable
private fun AppearancePage(settings: Settings, model: SyncViewModel) {
    PageColumn {
        SectionLabel("主题")
        UiCard(padding = PaddingValues(0.dp)) {
            listOf("system" to "跟随系统", "light" to "浅色", "dark" to "深色").forEachIndexed { index, (value, label) ->
                if (index > 0) GroupDivider()
                Row(Modifier.fillMaxWidth().selectable(settings.theme == value, role = Role.RadioButton,
                    onClick = { model.setTheme(value) }).heightIn(min = 60.dp).padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    AppText(label, Modifier.weight(1f), weight = FontWeight.Medium)
                    if (settings.theme == value) Icon(Icons.Outlined.Check, "已选择", Modifier.size(20.dp), tint = MiuixTheme.colorScheme.primary)
                }
            }
        }
        AppText("字体大小跟随系统设置。", size = 12.sp, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
    }
}

@Composable
private fun AboutPage(model: SyncViewModel) {
    var licenses by rememberSaveable { mutableStateOf(false) }
    val resources = LocalResources.current
    val context = LocalContext.current
    val appVersion = remember(context) { runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName }.getOrNull().orEmpty().ifBlank { "?" } }
    val update by model.appUpdate.collectAsStateWithLifecycle()
    PageColumn {
        UiCard {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                Image(painterResource(R.drawable.ic_sync), null, Modifier.size(48.dp).clip(RoundedCornerShape(12.dp)))
                Column { AppText("多端同步", weight = FontWeight.SemiBold); AppText("$appVersion · Kotlin / Miuix", size = 12.sp) }
            }
            Spacer(Modifier.height(14.dp))
            AppText("支持单 APK 与分包（.apks）发布与安装、OpenList WebDAV 与 SFTP 直连 NAS、共享目录去重归档、软件级历史版本自动保留清理与快速校验。后台静默安装支持 Root 或免 Root 的 Shizuku 授权，仅应用私有目录备份/恢复（支持双开与无压缩）需要 Root。", size = 12.sp, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
        }
        UiCard(padding = PaddingValues(0.dp)) {
            MenuRow("检查更新", when {
                update.checking -> "正在检查…"
                update.error.isNotBlank() -> update.error
                update.upToDate -> "已是最新版本 ${update.latest}"
                update.latest.isNotBlank() -> "发现新版本 ${update.latest}"
                else -> "通过 GitHub 检查新版本"
            }, Icons.Outlined.SystemUpdate) { model.checkAppUpdate() }
            if (update.url.isNotBlank()) {
                GroupDivider()
                Column(Modifier.padding(16.dp)) {
                    ActionButton("下载并安装 ${update.latest}", { model.downloadAndInstallUpdate(update) }, Modifier.fillMaxWidth())
                }
            }
        }
        UiCard(padding = PaddingValues(0.dp)) {
            val repoUrl = "https://github.com/${BuildConfig.GITHUB_REPO}"
            MenuRow("项目主页", repoUrl, Icons.Outlined.Link) {
                runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(repoUrl))) }
            }
        }
        UiCard(padding = PaddingValues(0.dp)) { MenuRow("开源许可", "Miuix、Kotlin、AndroidX、OkHttp", onClick = { licenses = !licenses }) }
        if (licenses) UiCard { AppText(remember(resources) { resources.openRawResource(R.raw.open_source_licenses).bufferedReader().use { it.readText() } }, size = 11.sp) }
    }
}

@Composable
internal fun MiuixConfirmDialog(show: Boolean, title: String, message: String, confirmText: String,
                               onConfirm: () -> Unit, onDismiss: () -> Unit) {
    if (!show) return
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Column(Modifier.fillMaxWidth(0.92f).clip(RoundedCornerShape(22.dp)).background(MiuixTheme.colorScheme.surface)
            .padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            AppText(title, size = 17.sp, weight = FontWeight.SemiBold, maxLines = 2)
            AppText(message, size = 13.sp, color = MiuixTheme.colorScheme.onSurfaceVariantSummary, maxLines = 10)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                ActionButton("取消", onDismiss, Modifier.weight(1f), compact = true, primary = false)
                ActionButton(confirmText, onConfirm, Modifier.weight(1f), compact = true)
            }
        }
    }
}

private fun folderLabel(uri: String): String = Uri.parse(uri).lastPathSegment.orEmpty().substringAfter(':').ifBlank { "已选择目录" }
