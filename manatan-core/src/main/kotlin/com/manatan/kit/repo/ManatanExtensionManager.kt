package com.manatan.kit.repo

import com.manatan.kit.model.RepoExtensionEntry
import com.manatan.kit.runtime.LoadedExtensionInstance
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/**
 * Coordinates local `.manatan2` scanning, single/multi-repo update detection,
 * per-item locking, active runtime eviction, atomic replacement, and reversible
 * multi-version rollback—while preserving user preferences and cookies outside bundles.
 */
class ManatanExtensionManager(
    private val extensionsDir: File,
    private val repoClient: ManatanRepoClient = ManatanRepoClient(),
    private val backupsDir: File = File(extensionsDir, ".backups"),
    private val hostVersion: String? = null,
    private val keepPreviousVersions: Int = 2,
) {
    private val itemLocks = ConcurrentHashMap<String, Mutex>()
    private val activeInstances = ConcurrentHashMap<String, LoadedExtensionInstance>()

    init {
        extensionsDir.mkdirs()
        backupsDir.mkdirs()
    }

    fun registerActiveInstance(id: String, instance: LoadedExtensionInstance) {
        activeInstances.put(id, instance)?.let { previous ->
            if (previous !== instance) runCatching { previous.close() }
        }
    }

    fun evictInstance(id: String) {
        activeInstances.remove(id)?.let { inst ->
            runCatching { inst.close() }
        }
    }

    /**
     * Scans [extensionsDir] for installed `.manatan2` packages and reads their manifests + SHA-256.
     */
    fun scanInstalled(verifySignature: Boolean = false): List<InstalledExtension> {
        val files = extensionsDir.listFiles { f ->
            f.isFile && f.extension.equals("manatan2", ignoreCase = true)
        }.orEmpty()

        return files.mapNotNull { file ->
            runCatching {
                val validated = ManatanPackageValidator.validate(file, verifySignature = verifySignature)
                val sha = ManatanPackageValidator.sha256Hex(file.readBytes())
                InstalledExtension(
                    id = validated.manifest.id,
                    pkgName = "manatan:${validated.manifest.id}",
                    versionName = validated.manifest.version,
                    versionCode = validated.manifest.versionCode,
                    sha256 = sha,
                    manifest = validated.manifest,
                    file = file,
                )
            }.getOrNull()
        }.sortedBy { it.id }
    }

    fun checkUpdates(
        repoUrl: String,
        installed: List<InstalledExtension> = scanInstalled(),
        forceRefresh: Boolean = false,
    ): UpdateCheckResult = checkUpdates(listOf(repoUrl), installed, forceRefresh)

    /**
     * Checks one or more repositories for updates against [installed], picking the highest
     * compatible version per extension ID across all reachable repositories.
     */
    fun checkUpdates(
        repoUrls: List<String>,
        installed: List<InstalledExtension> = scanInstalled(),
        forceRefresh: Boolean = false,
    ): UpdateCheckResult {
        val repoResults = repoClient.fetchRepositories(repoUrls, onlyManatan2 = true, forceRefresh = forceRefresh)
        val errors = linkedMapOf<String, Throwable>()
        val candidatesById = linkedMapOf<String, Pair<String, RepoExtensionEntry>>()

        for ((url, result) in repoResults) {
            result.onFailure { errors[url] = it }
            result.onSuccess { entries ->
                for (entry in entries) {
                    if (!isCompatible(entry)) continue
                    val id = entry.packageId ?: entry.id ?: entry.pkgName
                    val existing = candidatesById[id]
                    if (existing == null || compareRemote(entry, existing.second) > 0) {
                        candidatesById[id] = url to entry
                    }
                }
            }
        }

        val updates = mutableListOf<ExtensionUpdate>()
        for (inst in installed) {
            val (repoUrl, remote) = candidatesById[inst.id] ?: continue
            val newerCode = remote.versionCode > inst.versionCode
            val newerSemver = remote.versionCode == inst.versionCode &&
                compareSemver(remote.versionName, inst.versionName) > 0
            val sameVersionRebuild = remote.versionCode == inst.versionCode &&
                !newerSemver &&
                !remote.sha256.isNullOrBlank() &&
                !inst.sha256.isNullOrBlank() &&
                !remote.sha256.equals(inst.sha256, ignoreCase = true)

            if (newerCode || newerSemver || sameVersionRebuild) {
                updates.add(
                    ExtensionUpdate(
                        installed = inst,
                        remote = remote,
                        repoUrl = repoUrl,
                        oldVersion = inst.versionName,
                        newVersion = remote.versionName,
                        oldVersionCode = inst.versionCode,
                        newVersionCode = remote.versionCode,
                        isRebuild = sameVersionRebuild,
                        isBreakingChange = isMajorBump(inst.versionName, remote.versionName),
                    ),
                )
            }
        }

        return UpdateCheckResult(updates = updates, repoErrors = errors)
    }

    suspend fun install(
        repoUrl: String,
        entry: RepoExtensionEntry,
        verifySignature: Boolean = true,
        onProgress: ((bytesRead: Long, totalBytes: Long) -> Unit)? = null,
    ): InstalledExtension {
        val id = entry.packageId ?: entry.id ?: entry.pkgName.replace(':', '_')
        return lockFor(id).withLock {
            val targetFile = extensionFile(id)
            val stagingFile = File(extensionsDir, "$id.staging.manatan2")
            try {
                val validated = repoClient.downloadAndValidate(
                    indexUrl = repoUrl,
                    entry = entry,
                    destinationFile = stagingFile,
                    requireSha256 = true,
                    verifySignature = verifySignature,
                    onProgress = onProgress,
                )
                if (hostVersion != null && !isMinVersionSatisfied(validated.manifest.minimumManatanVersion, hostVersion)) {
                    throw PackageValidationException(
                        "Extension requires Manatan >= ${validated.manifest.minimumManatanVersion}, host is $hostVersion",
                    )
                }

                evictInstance(id)

                // Back up existing working version before replacing
                if (targetFile.isFile) {
                    backupExisting(id, targetFile)
                }
                moveReplacing(stagingFile, targetFile)

                val sha = ManatanPackageValidator.sha256Hex(targetFile.readBytes())
                InstalledExtension(
                    id = validated.manifest.id,
                    pkgName = "manatan:${validated.manifest.id}",
                    versionName = validated.manifest.version,
                    versionCode = validated.manifest.versionCode,
                    sha256 = sha,
                    manifest = validated.manifest,
                    file = targetFile,
                )
            } finally {
                stagingFile.delete()
            }
        }
    }

    suspend fun update(
        update: ExtensionUpdate,
        verifySignature: Boolean = true,
        onProgress: ((bytesRead: Long, totalBytes: Long) -> Unit)? = null,
    ): InstalledExtension = install(update.repoUrl, update.remote, verifySignature, onProgress)

    suspend fun updateAll(
        repoUrl: String,
        includeBreaking: Boolean = false,
        forceRefresh: Boolean = false,
        verifySignature: Boolean = true,
        onProgress: ((id: String, bytesRead: Long, totalBytes: Long) -> Unit)? = null,
    ): List<BatchResult<InstalledExtension>> =
        updateAll(listOf(repoUrl), includeBreaking, forceRefresh, verifySignature, onProgress)

    suspend fun updateAll(
        repoUrls: List<String>,
        includeBreaking: Boolean = false,
        forceRefresh: Boolean = false,
        verifySignature: Boolean = true,
        onProgress: ((id: String, bytesRead: Long, totalBytes: Long) -> Unit)? = null,
    ): List<BatchResult<InstalledExtension>> {
        val check = checkUpdates(repoUrls, forceRefresh = forceRefresh)
        val eligible = check.updates.filter { includeBreaking || !it.isBreakingChange }
        return eligible.map { upd ->
            val id = upd.installed.id
            try {
                val installed = update(upd, verifySignature) { read, total ->
                    onProgress?.invoke(id, read, total)
                }
                BatchResult.Success(id, installed)
            } catch (t: Throwable) {
                BatchResult.Failure(id, t)
            }
        }
    }

    fun hasPreviousVersion(id: String): Boolean = listBackupFiles(id).isNotEmpty()

    fun canRollback(id: String): Boolean = hasPreviousVersion(id)

    fun listBackupVersions(id: String): List<Long> =
        listBackupFiles(id).mapNotNull { it.nameWithoutExtension.toLongOrNull() }.sortedDescending()

    /**
     * Rolls back [id] to [targetVersionCode] (or the newest backup if null).
     * Backs up the current active version before swapping so rollback is reversible.
     */
    suspend fun rollback(
        id: String,
        targetVersionCode: Long? = null,
        verifySignature: Boolean = true,
    ): InstalledExtension = lockFor(id).withLock {
        val backups = listBackupFiles(id)
        if (backups.isEmpty()) {
            throw IllegalStateException("No previous version backup found for $id")
        }
        val chosen = if (targetVersionCode != null) {
            backups.firstOrNull { it.nameWithoutExtension == targetVersionCode.toString() }
                ?: throw IllegalArgumentException("Backup version $targetVersionCode not found for $id")
        } else {
            backups.maxByOrNull { it.nameWithoutExtension.toLongOrNull() ?: 0L }!!
        }

        val validated = ManatanPackageValidator.validate(chosen, verifySignature = verifySignature)
        val activeFile = extensionFile(id)

        evictInstance(id)

        val tempSwap = File(extensionsDir, "$id.swap.manatan2")
        chosen.copyTo(tempSwap, overwrite = true)

        // Preserve current active version so rollback can be reversed
        if (activeFile.isFile) {
            val currentCode = runCatching {
                ManatanPackageValidator.validate(activeFile, verifySignature = false).manifest.versionCode
            }.getOrNull()
            if (currentCode != null && currentCode != validated.manifest.versionCode) {
                val backupDir = File(backupsDir, id).apply { mkdirs() }
                val reverseBackup = File(backupDir, "$currentCode.manatan2")
                activeFile.copyTo(reverseBackup, overwrite = true)
            }
        }

        chosen.delete()
        moveReplacing(tempSwap, activeFile)
        pruneBackups(id)

        val sha = ManatanPackageValidator.sha256Hex(activeFile.readBytes())
        InstalledExtension(
            id = validated.manifest.id,
            pkgName = "manatan:${validated.manifest.id}",
            versionName = validated.manifest.version,
            versionCode = validated.manifest.versionCode,
            sha256 = sha,
            manifest = validated.manifest,
            file = activeFile,
        )
    }

    /**
     * Uninstalls [id], evicting any active runtime instance and removing both the active
     * `.manatan2` bundle and any rollback backups (preferences & cookies are preserved).
     */
    suspend fun uninstall(id: String) = lockFor(id).withLock {
        evictInstance(id)
        extensionFile(id).delete()
        File(backupsDir, id).deleteRecursively()
        repoClient.removeCachedItem(id)
    }

    private fun isCompatible(entry: RepoExtensionEntry): Boolean = entry.isManatan2

    private fun backupExisting(id: String, activeFile: File) {
        val code = runCatching {
            ManatanPackageValidator.validate(activeFile, verifySignature = false).manifest.versionCode
        }.getOrNull() ?: return
        val dir = File(backupsDir, id).apply { mkdirs() }
        val backupFile = File(dir, "$code.manatan2")
        activeFile.copyTo(backupFile, overwrite = true)
        pruneBackups(id)
    }

    private fun pruneBackups(id: String) {
        val keep = keepPreviousVersions.coerceAtLeast(0)
        val sorted = listBackupFiles(id).sortedByDescending { it.nameWithoutExtension.toLongOrNull() ?: 0L }
        sorted.drop(keep).forEach { it.delete() }
    }

    private fun listBackupFiles(id: String): List<File> {
        val dir = File(backupsDir, id)
        if (!dir.isDirectory) return emptyList()
        return dir.listFiles { f -> f.isFile && f.extension.equals("manatan2", ignoreCase = true) }?.toList()
            ?: emptyList()
    }

    private fun extensionFile(id: String): File = File(extensionsDir, "$id.manatan2")

    private fun lockFor(id: String): Mutex = itemLocks.computeIfAbsent(id) { Mutex() }

    private fun compareRemote(a: RepoExtensionEntry, b: RepoExtensionEntry): Int {
        val byCode = a.versionCode.compareTo(b.versionCode)
        return if (byCode != 0) byCode else compareSemver(a.versionName, b.versionName)
    }

    private fun isMajorBump(oldVersion: String, newVersion: String): Boolean {
        val oldMajor = parseSemverParts(oldVersion).firstOrNull() ?: 0
        val newMajor = parseSemverParts(newVersion).firstOrNull() ?: 0
        return newMajor > oldMajor
    }

    private fun isMinVersionSatisfied(minVersion: String?, hostVer: String): Boolean {
        if (minVersion.isNullOrBlank()) return true
        return compareSemver(hostVer, minVersion) >= 0
    }

    private fun compareSemver(a: String, b: String): Int {
        val pa = parseSemverParts(a)
        val pb = parseSemverParts(b)
        val maxLen = maxOf(pa.size, pb.size)
        for (i in 0 until maxLen) {
            val va = pa.getOrElse(i) { 0 }
            val vb = pb.getOrElse(i) { 0 }
            if (va != vb) return va.compareTo(vb)
        }
        return 0
    }

    private fun parseSemverParts(raw: String): List<Int> =
        raw.substringBefore('-').split('.').map { it.toIntOrNull() ?: 0 }

    private fun moveReplacing(source: File, target: File) {
        if (target.exists() && !target.delete()) {
            throw IOException("Failed to replace ${target.absolutePath}")
        }
        if (!source.renameTo(target)) {
            source.copyTo(target, overwrite = true)
            source.delete()
        }
    }
}
