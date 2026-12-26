package dev.multisync.core

/**
 * Pure retention policy selectors for pruning old remote APK releases and old private-data backups.
 */
object RetentionPolicy {
    /**
     * Returns releases belonging to [packageName] that exceed the newest [keepCount] versions.
     * Versions are grouped by `versionCode` (newest first); [protectedVersionCode] is never pruned.
     */
    fun selectExpiredReleases(
        releases: List<CatalogRelease>,
        packageName: String,
        keepCount: Int,
        protectedVersionCode: Long? = null,
    ): List<CatalogRelease> {
        if (keepCount <= 0) return emptyList()
        val matching = releases.filter { it.release.packageName == packageName }
        if (matching.isEmpty()) return emptyList()
        val distinctVersions = matching
            .groupBy { it.release.versionCode }
            .entries
            .sortedWith(
                compareByDescending<Map.Entry<Long, List<CatalogRelease>>> { it.key }
                    .thenByDescending { entry -> entry.value.maxOf { it.release.publishedAt } },
            )
            .map { it.key }
        val keptVersions = distinctVersions.take(keepCount).toMutableSet()
        if (protectedVersionCode != null) keptVersions.add(protectedVersionCode)
        return matching.filter { it.release.versionCode !in keptVersions }
    }

    /**
     * Returns private-data backups belonging to [packageName] that exceed the newest [keepCount] snapshots.
     * [protectedArchivePath] (e.g. the backup just uploaded) is never pruned.
     */
    fun selectExpiredPrivateDataBackups(
        backups: List<RemotePrivateDataBackup>,
        packageName: String,
        keepCount: Int,
        protectedArchivePath: String? = null,
    ): List<RemotePrivateDataBackup> {
        if (keepCount <= 0) return emptyList()
        val sorted = backups
            .filter { it.record.packageName == packageName }
            .sortedWith(
                compareByDescending<RemotePrivateDataBackup> { it.record.createdAt }
                    .thenByDescending { it.record.archiveName },
            )
        if (sorted.size <= keepCount) return emptyList()
        val kept = sorted.take(keepCount).mapTo(HashSet()) { it.record.archivePath }
        if (!protectedArchivePath.isNullOrBlank()) kept.add(protectedArchivePath)
        return sorted.filter { it.record.archivePath !in kept }
    }
}
