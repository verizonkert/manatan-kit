package com.manatan.kit.model

import kotlinx.serialization.Serializable

/**
 * Publisher identity and Ed25519 signature metadata for a `.manatan2` package.
 */
@Serializable
data class PublisherInfo(
    val id: String,
    val publicKey: String,
    val signature: String? = null,
)

/**
 * Capability flags advertised by a source inside a Manatan extension.
 */
@Serializable
data class SourceCapabilities(
    val operations: List<String> = emptyList(),
    val search: Boolean = false,
    val latest: Boolean = false,
    val filters: Boolean = false,
    val preferences: Boolean = false,
    val home: Boolean = false,
    val hosterResolution: Boolean = false,
    val seasons: Boolean = false,
    val urlResolution: Boolean = false,
    val chapterPagination: Boolean = false,
    val pageProcessing: Boolean = false,
    val mediaProcessing: Boolean = false,
    val authentication: Boolean = false,
    val unmetered: Boolean = false,
)

/**
 * Named catalog listing exposed by a source (e.g., "popular", "latest").
 */
@Serializable
data class ListingDescriptor(
    val id: String,
    val name: String,
)

/**
 * URL pattern handled by a source for deep-link / URL resolution.
 */
@Serializable
data class UrlPatternDescriptor(
    val pattern: String,
    val kind: String? = null,
)

/**
 * Descriptor for a single media source bundled in a `.manatan2` extension.
 */
@Serializable
data class SourceDescriptor(
    val id: String,
    val name: String,
    val lang: String,
    val contentType: String,
    val baseUrl: String? = null,
    val contentRating: String,
    val capabilities: SourceCapabilities = SourceCapabilities(),
    val listings: List<ListingDescriptor> = emptyList(),
    val urlPatterns: List<UrlPatternDescriptor> = emptyList(),
    val tags: List<String> = emptyList(),
)

/**
 * Entry in a Manatan repository index (such as `manga.min.json`).
 */
@Serializable
data class RepoExtensionEntry(
    val schemaVersion: Int = 2,
    val pkgName: String,
    val id: String? = null,
    val packageId: String? = null,
    val name: String,
    val versionName: String,
    val version: String? = null,
    val versionCode: Long,
    val contentType: String,
    val media: String? = null,
    val mediaKind: String? = null,
    val lang: String? = null,
    val language: String? = null,
    val contentRating: String? = null,
    val extensionType: String? = null,
    val packageUrl: String? = null,
    val packagePath: String? = null,
    val sha256: String? = null,
    val size: Long? = null,
    val sizeBytes: Long? = null,
    val iconUrl: String? = null,
    val sourceIds: List<String> = emptyList(),
    val sourceNames: List<String> = emptyList(),
    val publisher: PublisherInfo? = null,
    val sources: List<SourceDescriptor> = emptyList(),
) {
    /**
     * Returns true if this entry targets the `.manatan2` v2 WebAssembly Component runtime.
     */
    val isManatan2: Boolean
        get() = schemaVersion == 2 && (extensionType == null || extensionType == "manatan2")
}

@Serializable
data class NetworkPermissions(
    val allow: List<String> = emptyList(),
)

@Serializable
data class ExtensionPermissions(
    val network: NetworkPermissions = NetworkPermissions(),
    val webview: Boolean = false,
    val cookies: Boolean = false,
    val storage: Boolean = false,
    val assets: Boolean = false,
    val javascript: Boolean = false,
    val services: List<String> = emptyList(),
)

@Serializable
data class AssetDescriptor(
    val path: String,
    val mimeType: String? = null,
    val sha256: String? = null,
)

/**
 * `manifest.json` inside a `.manatan2` archive.
 */
@Serializable
data class ExtensionManifest(
    val schemaVersion: Int,
    val id: String,
    val name: String,
    val version: String,
    val versionCode: Long,
    val apiVersion: Int,
    val wasm: String,
    val contentType: String,
    val publisher: PublisherInfo,
    val description: String? = null,
    val author: String? = null,
    val homepage: String? = null,
    val repository: String? = null,
    val license: String? = null,
    val icon: String? = null,
    val minimumManatanVersion: String? = null,
    val permissions: ExtensionPermissions = ExtensionPermissions(),
    val assets: List<AssetDescriptor> = emptyList(),
    val sources: List<SourceDescriptor> = emptyList(),
)
