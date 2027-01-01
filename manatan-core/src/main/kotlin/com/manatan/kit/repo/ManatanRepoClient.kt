package com.manatan.kit.repo

import com.manatan.kit.model.ManatanJson
import com.manatan.kit.model.RepoExtensionEntry
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import okhttp3.CacheControl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.URI
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

@Serializable
private data class CachedRepoIndex(
    val eTag: String? = null,
    val lastModified: String? = null,
    val body: String,
)

/**
 * Reads Manatan extension repository indexes (e.g. `manga.min.json`) and downloads
 * verified `.manatan2` packages with conditional HTTP caching, atomic temp-file writes,
 * HTTP Range resume, 416 recovery, retry, progress callbacks, and `HEAD` metadata.
 */
class ManatanRepoClient(
    private val httpClient: OkHttpClient = OkHttpClient(),
    private val repoCacheDir: File? = null,
    private val downloadCacheDir: File? = null,
    private val maxDownloadBytes: Long = 136L * 1024 * 1024,
    private val maxRetries: Int = 2,
    private val retryDelayMs: Long = 300L,
) {
    private val repoMemoryCache = ConcurrentHashMap<String, CachedRepoIndex>()

    init {
        repoCacheDir?.mkdirs()
        downloadCacheDir?.mkdirs()
    }

    /**
     * Fetches and parses a repository index JSON array (e.g. `manga.min.json`).
     * Supports `forceRefresh = true` (bypassing cache with `CacheControl.FORCE_NETWORK`)
     * and HTTP conditional caching (`ETag` / `If-None-Match`, `Last-Modified` / `If-Modified-Since`, `304`).
     */
    fun fetchRepository(
        indexUrl: String,
        onlyManatan2: Boolean = true,
        forceRefresh: Boolean = false,
    ): List<RepoExtensionEntry> {
        val cached = if (forceRefresh) null else loadCachedRepo(indexUrl)
        val reqBuilder = Request.Builder().url(indexUrl).get()

        if (forceRefresh) {
            reqBuilder.cacheControl(CacheControl.FORCE_NETWORK)
        } else if (cached != null) {
            cached.eTag?.let { reqBuilder.header("If-None-Match", it) }
            cached.lastModified?.let { reqBuilder.header("If-Modified-Since", it) }
        }

        val body = executeWithRetry {
            httpClient.newCall(reqBuilder.build()).execute().use { response ->
                if (response.code == 304 && cached != null) {
                    return@use cached.body
                }
                if (!response.isSuccessful) {
                    throw IOException("Failed to fetch repository ($indexUrl): HTTP ${response.code}")
                }
                val text = response.body?.string()
                    ?: throw IOException("Empty repository response from $indexUrl")
                saveCachedRepo(
                    indexUrl = indexUrl,
                    entry = CachedRepoIndex(
                        eTag = response.header("ETag"),
                        lastModified = response.header("Last-Modified"),
                        body = text,
                    ),
                )
                text
            }
        }

        val entries = ManatanJson.decodeFromString<List<RepoExtensionEntry>>(body)
        return if (onlyManatan2) entries.filter { it.isManatan2 } else entries
    }

    /**
     * Fetches multiple repository indexes independently, returning partial-failure-safe results per URL.
     */
    fun fetchRepositories(
        repoUrls: List<String>,
        onlyManatan2: Boolean = true,
        forceRefresh: Boolean = false,
    ): Map<String, Result<List<RepoExtensionEntry>>> =
        repoUrls.distinct().associateWith { url ->
            runCatching { fetchRepository(url, onlyManatan2 = onlyManatan2, forceRefresh = forceRefresh) }
        }

    fun clearRepositoryCache() {
        repoMemoryCache.clear()
        repoCacheDir?.listFiles()?.forEach { it.delete() }
    }

    /**
     * Issues an HTTP `HEAD` request for [entry]'s bundle to inspect size, `Last-Modified`, and `ETag`.
     * Gracefully returns `null` when the server responds with `405` or `501`.
     */
    fun headMetadata(
        indexUrl: String,
        entry: RepoExtensionEntry,
    ): RemoteBundleMetadata? {
        val pkgUrl = entry.packageUrl ?: entry.packagePath
            ?: throw IllegalArgumentException("Entry ${entry.pkgName} has no packageUrl")
        val resolvedUrl = resolveUrl(indexUrl, pkgUrl)
        val req = Request.Builder().url(resolvedUrl).head().build()

        return httpClient.newCall(req).execute().use { response ->
            if (response.code == 405 || response.code == 501) {
                return@use null
            }
            if (!response.isSuccessful) {
                throw IOException("HEAD failed for $resolvedUrl: HTTP ${response.code}")
            }
            RemoteBundleMetadata(
                contentLength = response.header("Content-Length")?.toLongOrNull(),
                lastModified = response.header("Last-Modified"),
                eTag = response.header("ETag"),
            )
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
     * Downloads a `.manatan2` package atomically (via `.part` with `Range` resume & `416` recovery),
     * verifies SHA-256 (deleting corrupt downloads), and validates the archive + Ed25519 signature.
     */
    fun downloadAndValidate(
        indexUrl: String,
        entry: RepoExtensionEntry,
        destinationFile: File,
        requireSha256: Boolean = true,
        verifySignature: Boolean = true,
        onProgress: ((bytesRead: Long, totalBytes: Long) -> Unit)? = null,
    ): ValidatedManatanPackage {
        val pkgUrl = entry.packageUrl ?: entry.packagePath
            ?: throw IllegalArgumentException("Entry ${entry.pkgName} has no packageUrl")
        val resolvedUrl = resolveUrl(indexUrl, pkgUrl)

        if (requireSha256 && entry.sha256.isNullOrBlank()) {
            throw PackageValidationException("Repository entry ${entry.pkgName} is missing required sha256")
        }

        val itemId = entry.packageId ?: entry.id ?: entry.pkgName.replace(':', '_')
        val cachedBundle = downloadCacheDir?.let { dir ->
            val versionDir = File(dir, "$itemId/${entry.versionCode}")
            File(versionDir, "$itemId-${entry.versionCode}.manatan2")
        }

        val sourceFile = if (cachedBundle != null && cachedBundle.isFile && isCachedBundleValid(cachedBundle, entry.sha256)) {
            onProgress?.invoke(cachedBundle.length(), cachedBundle.length())
            cachedBundle
        } else {
            val target = cachedBundle ?: destinationFile
            downloadResumable(
                url = resolvedUrl,
                destinationFile = target,
                expectedSha256 = entry.sha256,
                onProgress = onProgress,
            )
            target
        }

        if (sourceFile.absolutePath != destinationFile.absolutePath) {
            destinationFile.parentFile?.mkdirs()
            val tempDest = File(destinationFile.parentFile, "${destinationFile.name}.tmp")
            sourceFile.copyTo(tempDest, overwrite = true)
            moveReplacing(tempDest, destinationFile)
        }

        val validated = try {
            ManatanPackageValidator.validate(
                file = destinationFile,
                expectedSha256 = entry.sha256,
                verifySignature = verifySignature,
            )
        } catch (t: Throwable) {
            destinationFile.delete()
            cachedBundle?.delete()
            throw t
        }

        val expectedId = entry.packageId ?: entry.id
        if (expectedId != null && validated.manifest.id != expectedId) {
            destinationFile.delete()
            throw PackageValidationException(
                "Manifest id '${validated.manifest.id}' does not match repo entry '$expectedId'",
            )
        }
        if (validated.manifest.contentType != entry.contentType) {
            destinationFile.delete()
            throw PackageValidationException(
                "Manifest contentType '${validated.manifest.contentType}' != repo '${entry.contentType}'",
            )
        }
        return validated
    }

    fun clearDownloadCache() {
        downloadCacheDir?.deleteRecursively()
        downloadCacheDir?.mkdirs()
    }

    fun removeCachedItem(id: String, keepVersion: Long? = null) {
        val dir = downloadCacheDir?.let { File(it, id) } ?: return
        if (!dir.exists()) return
        if (keepVersion == null) {
            dir.deleteRecursively()
        } else {
            dir.listFiles()?.forEach { versionDir ->
                if (versionDir.name != keepVersion.toString()) {
                    versionDir.deleteRecursively()
                }
            }
        }
    }

    internal fun downloadResumable(
        url: String,
        destinationFile: File,
        expectedSha256: String? = null,
        onProgress: ((bytesRead: Long, totalBytes: Long) -> Unit)? = null,
    ) {
        destinationFile.parentFile?.mkdirs()
        val partFile = File(destinationFile.parentFile, "${destinationFile.name}.part")
        val metaFile = File(destinationFile.parentFile, "${destinationFile.name}.meta")

        executeWithRetry {
            var existingBytes = if (partFile.isFile) partFile.length() else 0L
            val ifRangeValue = if (existingBytes > 0 && metaFile.isFile) {
                metaFile.readText().trim().ifBlank { null }
            } else null

            val reqBuilder = Request.Builder().url(url).get()
            if (existingBytes > 0) {
                reqBuilder.header("Range", "bytes=$existingBytes-")
                ifRangeValue?.let { reqBuilder.header("If-Range", it) }
            }

            httpClient.newCall(reqBuilder.build()).execute().use { response ->
                if (response.code == 416) {
                    partFile.delete()
                    metaFile.delete()
                    throw RangeNotSatisfiableRetryException()
                }
                if (!response.isSuccessful) {
                    throw IOException("Failed to download $url: HTTP ${response.code}")
                }

                val isPartial = response.code == 206
                if (!isPartial && existingBytes > 0) {
                    // Server ignored Range or returned 200 full body -> restart from 0
                    partFile.delete()
                    existingBytes = 0L
                }

                val body = response.body ?: throw IOException("Empty download body from $url")
                val contentLength = body.contentLength()
                val totalBytes = if (contentLength >= 0) existingBytes + contentLength else -1L
                if (totalBytes > maxDownloadBytes) {
                    partFile.delete()
                    throw PackageValidationException("Download size ($totalBytes) exceeds limit ($maxDownloadBytes)")
                }

                val validatorToken = response.header("ETag") ?: response.header("Last-Modified")
                if (validatorToken != null) {
                    metaFile.writeText(validatorToken)
                }

                var totalRead = existingBytes
                val buffer = ByteArray(16 * 1024)
                body.byteStream().use { input ->
                    FileOutputStream(partFile, isPartial).use { output ->
                        while (true) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            totalRead += read
                            if (totalRead > maxDownloadBytes) {
                                partFile.delete()
                                metaFile.delete()
                                throw PackageValidationException(
                                    "Download stream exceeded maxDownloadBytes ($maxDownloadBytes)",
                                )
                            }
                            output.write(buffer, 0, read)
                            onProgress?.invoke(totalRead, totalBytes)
                        }
                    }
                }
            }
        }

        if (expectedSha256 != null) {
            val actual = ManatanPackageValidator.sha256Hex(partFile.readBytes())
            if (!actual.equals(expectedSha256, ignoreCase = true)) {
                partFile.delete()
                metaFile.delete()
                throw PackageValidationException(
                    "Package SHA-256 mismatch: expected=$expectedSha256 actual=$actual",
                )
            }
        }

        metaFile.delete()
        moveReplacing(partFile, destinationFile)
    }

    private fun isCachedBundleValid(file: File, expectedSha256: String?): Boolean {
        if (expectedSha256 == null) return true
        return ManatanPackageValidator.sha256Hex(file.readBytes())
            .equals(expectedSha256, ignoreCase = true)
    }

    private fun <T> executeWithRetry(block: () -> T): T {
        var attempt = 0
        var lastError: Throwable? = null
        while (attempt <= maxRetries) {
            try {
                return block()
            } catch (_: RangeNotSatisfiableRetryException) {
                // Immediate clean retry from byte 0 after 416 cleanup
                attempt++
            } catch (e: IOException) {
                lastError = e
                attempt++
                if (attempt > maxRetries) break
                if (retryDelayMs > 0) {
                    Thread.sleep(retryDelayMs * attempt)
                }
            }
        }
        throw lastError ?: IOException("Operation failed after $maxRetries retries")
    }

    private class RangeNotSatisfiableRetryException : RuntimeException()

    private fun moveReplacing(source: File, target: File) {
        if (target.exists() && !target.delete()) {
            throw IOException("Failed to replace existing file: ${target.absolutePath}")
        }
        if (!source.renameTo(target)) {
            source.copyTo(target, overwrite = true)
            source.delete()
        }
    }

    private fun loadCachedRepo(indexUrl: String): CachedRepoIndex? {
        repoMemoryCache[indexUrl]?.let { return it }
        val file = repoCacheFile(indexUrl) ?: return null
        if (!file.isFile) return null
        return runCatching {
            ManatanJson.decodeFromString<CachedRepoIndex>(file.readText()).also {
                repoMemoryCache[indexUrl] = it
            }
        }.getOrNull()
    }

    private fun saveCachedRepo(indexUrl: String, entry: CachedRepoIndex) {
        repoMemoryCache[indexUrl] = entry
        val file = repoCacheFile(indexUrl) ?: return
        repoCacheDir?.mkdirs()
        val tmp = File(file.parentFile, "${file.name}.tmp")
        tmp.writeText(ManatanJson.encodeToString(entry))
        moveReplacing(tmp, file)
    }

    private fun repoCacheFile(indexUrl: String): File? {
        val dir = repoCacheDir ?: return null
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(indexUrl.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        return File(dir, "$digest.json")
    }
}
