package com.manatan.kit.repo

import com.manatan.kit.model.ManatanJson
import com.manatan.kit.model.RepoExtensionEntry
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.net.URI

/**
 * Reads Manatan extension repository indexes (e.g. `manga.min.json`) and downloads
 * verified `.manatan2` packages.
 */
class ManatanRepoClient(
    private val httpClient: OkHttpClient = OkHttpClient(),
) {
    /**
     * Fetches and parses a repository index JSON array (e.g. `manga.min.json`).
     * By default filters to valid v2 `.manatan2` entries.
     */
    fun fetchRepository(
        indexUrl: String,
        onlyManatan2: Boolean = true,
    ): List<RepoExtensionEntry> {
        val request = Request.Builder().url(indexUrl).get().build()
        httpClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw IOException("Failed to fetch repository ($indexUrl): HTTP ${response.code}")
            }
            val body = response.body?.string()
                ?: throw IOException("Empty repository response from $indexUrl")
            val entries = ManatanJson.decodeFromString<List<RepoExtensionEntry>>(body)
            return if (onlyManatan2) entries.filter { it.isManatan2 } else entries
        }
    }

    /**
     * Resolves a relative [RepoExtensionEntry.packageUrl] or [RepoExtensionEntry.iconUrl]
     * against the repository index URL.
     */
    fun resolveUrl(indexUrl: String, relativeOrAbsoluteUrl: String): String {
        val base = URI(indexUrl)
        return base.resolve(relativeOrAbsoluteUrl).toString()
    }

    /**
     * Downloads a `.manatan2` package to [destinationFile], verifies its SHA-256 (if present
     * or required), and validates the archive + Ed25519 publisher signature.
     */
    fun downloadAndValidate(
        indexUrl: String,
        entry: RepoExtensionEntry,
        destinationFile: File,
        requireSha256: Boolean = true,
        verifySignature: Boolean = true,
    ): ValidatedManatanPackage {
        val pkgUrl = entry.packageUrl ?: entry.packagePath
            ?: throw IllegalArgumentException("Entry ${entry.pkgName} has no packageUrl")
        val resolvedUrl = resolveUrl(indexUrl, pkgUrl)

        if (requireSha256 && entry.sha256.isNullOrBlank()) {
            throw PackageValidationException("Repository entry ${entry.pkgName} is missing required sha256")
        }

        destinationFile.parentFile?.mkdirs()
        val request = Request.Builder().url(resolvedUrl).get().build()
        httpClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw IOException("Failed to download $resolvedUrl: HTTP ${response.code}")
            }
            val bytes = response.body?.bytes()
                ?: throw IOException("Empty package body from $resolvedUrl")
            destinationFile.writeBytes(bytes)
        }

        val validated = ManatanPackageValidator.validate(
            file = destinationFile,
            expectedSha256 = entry.sha256,
            verifySignature = verifySignature,
        )

        val expectedId = entry.packageId ?: entry.id
        if (expectedId != null && validated.manifest.id != expectedId) {
            throw PackageValidationException(
                "Manifest id '${validated.manifest.id}' does not match repo entry '$expectedId'",
            )
        }
        if (validated.manifest.contentType != entry.contentType) {
            throw PackageValidationException(
                "Manifest contentType '${validated.manifest.contentType}' != repo '${entry.contentType}'",
            )
        }
        return validated
    }
}
