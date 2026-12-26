package dev.multisync.core

import java.io.File
import java.io.IOException

fun apkFileName(applicationName: String, versionName: String, versionCode: Long): String {
    require(versionCode >= 0) { "安装包版本号无效" }
    val version = applicationFolderName(versionName.ifBlank { versionCode.toString() })
    return "${applicationFolderName(applicationName)}_$version.apk"
}

fun namedApkPath(directory: String, applicationName: String, versionName: String, versionCode: Long): String =
    remoteChildPath(directory, apkFileName(applicationName, versionName, versionCode))

fun apkBundleFileName(applicationName: String, versionName: String, versionCode: Long): String =
    apkFileName(applicationName, versionName, versionCode).removeSuffix(".apk") + ".apks"

fun namedApksPath(directory: String, applicationName: String, versionName: String, versionCode: Long): String =
    remoteChildPath(directory, apkBundleFileName(applicationName, versionName, versionCode))

fun releaseArtifactName(release: Release): String =
    if (release.apkPath.endsWith(".apks", ignoreCase = true)) apkBundleFileName(release.label, release.versionName, release.versionCode)
    else apkFileName(release.label, release.versionName, release.versionCode)

fun isApkBundlePath(path: String): Boolean = path.endsWith(".apks", ignoreCase = true)

fun legacyNamedApkPath(directory: String, sha256: String, applicationName: String): String {
    require(sha256.matches(Regex("[a-f0-9]{64}"))) { "安装包校验值无效" }
    return remoteChildPath(directory, "packages/$sha256/${applicationFolderName(applicationName)}.apk")
}

/**
 * Validates [release.apkPath] against [directory] and remaps it into [directory] when the same cloud drive
 * is mounted under a different top-level OpenList mount name (e.g. `移动云盘 136/...` vs `移动云盘/...`).
 */
fun resolveReleaseApkPath(directory: String, release: Release): String? {
    val path = runCatching { normalizeRemotePath(release.apkPath) }.getOrNull() ?: return null
    val normalizedDir = runCatching { normalizeRemoteDirectory(directory) }.getOrNull() ?: return null
    val expectedRelativePaths = listOf(
        apkFileName(release.label, release.versionName, release.versionCode),
        apkBundleFileName(release.label, release.versionName, release.versionCode),
        "packages/${release.sha256}/${applicationFolderName(release.label)}.apk",
        "packages/${release.sha256}.apk",
        "packages/${release.sha256}/${applicationFolderName(release.label)}.apks",
    )
    for (relative in expectedRelativePaths) {
        val exact = remoteChildPath(normalizedDir, relative)
        if (path == exact) return exact
    }
    val currentFolder = normalizedDir.substringAfterLast('/')
    val labelFolder = applicationFolderName(release.label)
    for (relative in expectedRelativePaths) {
        val suffix = "/$relative"
        if (!path.endsWith(suffix)) continue
        val storedDir = path.removeSuffix(suffix)
        val storedFolder = storedDir.substringAfterLast('/')
        if (storedFolder.isNotBlank() && (storedFolder == currentFolder || storedFolder == labelFolder || storedFolder == release.packageName)) {
            return remoteChildPath(normalizedDir, relative)
        }
    }
    return null
}

fun isReleaseApkPath(directory: String, release: Release): Boolean = resolveReleaseApkPath(directory, release) != null

class RemoteContentConflict(message: String) : IllegalStateException(message)

/** Copy a verified legacy artifact on the server when available; records are committed by the caller afterwards. */
fun CloudGateway.publishNamedApk(
    path: String,
    legacyPaths: List<String>,
    snapshot: File,
    expected: FileDigest,
    fastVerify: Boolean = false,
    stage: (String) -> Unit = {},
): Boolean {
    if (exists(path)) {
        stage(if (fastVerify) "已有安装包快速校验" else "已有安装包回读校验")
        try { if (fastVerify) verifyQuick(path, expected) else verify(path, expected) }
        catch (_: RemoteContentMismatch) { throw RemoteContentConflict("远端存在同名但内容不同的安装包：${path.substringAfterLast('/')}，已跳过上传，本地副本已保留") }
        return false
    }
    for (legacyPath in legacyPaths.distinct().filter { it != path }) {
        if (!exists(legacyPath)) continue
        stage("校验已有安装包")
        val reusable = try { verify(legacyPath, expected); true } catch (_: RemoteContentMismatch) { false }
        if (reusable) {
            stage("生成名称与版本安装包")
            val copied = try { copyFile(legacyPath, path) }
            catch (exception: Exception) {
                val uncertain = exception is IOException || (exception is WebDavResponseException &&
                    (exception.statusCode >= 500 || exception.statusCode in listOf(409, 412, 423)))
                if (!uncertain) throw exception
                try { verify(path, expected); true }
                catch (verification: Exception) { exception.addSuppressed(verification); throw exception }
            }
            if (copied) {
                stage(if (fastVerify) "远端快速校验" else "远端回读校验")
                if (fastVerify) verifyQuick(path, expected) else verify(path, expected)
                return false
            }
        }
    }
    stage("上传中")
    try { putFile(path, snapshot, expected) }
    catch (exception: Exception) {
        if (exception !is IOException &&
            !(exception is WebDavResponseException && (exception.statusCode >= 500 || exception.statusCode == 423)) &&
            !(exception is OpenListResponseException && (exception.statusCode >= 500 || exception.statusCode == 423))) throw exception
        stage("上传响应中断，回读校验")
        try { verify(path, expected); return true }
        catch (verification: Exception) { exception.addSuppressed(verification); throw exception }
    }
    if (fastVerify) {
        stage("远端快速校验")
        verifyQuick(path, expected)
    } else {
        stage("远端回读校验")
        verify(path, expected)
    }
    return true
}
