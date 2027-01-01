package com.manatan.kit.repo

import com.manatan.kit.model.ExtensionManifest
import com.manatan.kit.model.RepoExtensionEntry
import java.io.File

/**
 * Locally installed `.manatan2` extension discovered by scanning disk or provided by the host app.
 */
data class InstalledExtension(
    val id: String,
    val pkgName: String,
    val versionName: String,
    val versionCode: Long,
    val sha256: String? = null,
    val manifest: ExtensionManifest? = null,
    val file: File? = null,
)

/**
 * Available update comparing an [installed] extension against a [remote] repository entry.
 */
data class ExtensionUpdate(
    val installed: InstalledExtension,
    val remote: RepoExtensionEntry,
    val repoUrl: String,
    val oldVersion: String,
    val newVersion: String,
    val oldVersionCode: Long,
    val newVersionCode: Long,
    val isRebuild: Boolean = false,
    val isBreakingChange: Boolean = false,
)

/**
 * Result of an update check, exposing [badgeCount] for UI badges.
 */
data class UpdateCheckResult(
    val updates: List<ExtensionUpdate>,
    val repoErrors: Map<String, Throwable> = emptyMap(),
) {
    val badgeCount: Int get() = updates.size
}

/**
 * Pre-download HTTP `HEAD` metadata for a remote `.manatan2` bundle.
 */
data class RemoteBundleMetadata(
    val contentLength: Long? = null,
    val lastModified: String? = null,
    val eTag: String? = null,
)

/**
 * Partial-failure-safe result for batch operations.
 */
sealed interface BatchResult<out T> {
    val id: String

    data class Success<T>(
        override val id: String,
        val value: T,
    ) : BatchResult<T>

    data class Failure(
        override val id: String,
        val error: Throwable,
    ) : BatchResult<Nothing>
}
