package com.manatan.kit.repo

import com.manatan.kit.model.ExtensionManifest
import com.manatan.kit.model.ManatanJson
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.zip.ZipFile

/**
 * Validated, unpacked `.manatan2` package ready to be loaded into a runtime.
 */
data class ValidatedManatanPackage(
    val manifest: ExtensionManifest,
    val wasmBytes: ByteArray,
    val iconBytes: ByteArray?,
    val assets: Map<String, ByteArray>,
    val filtersJson: String?,
    val preferencesJson: String?,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ValidatedManatanPackage) return false
        return manifest == other.manifest && wasmBytes.contentEquals(other.wasmBytes)
    }

    override fun hashCode(): Int = 31 * manifest.hashCode() + wasmBytes.contentHashCode()
}

class PackageValidationException(message: String, cause: Throwable? = null) :
    RuntimeException(message, cause)

/**
 * Validates `.manatan2` ZIP archives against the Manatan v2 container, manifest,
 * permission, asset, and Ed25519 publisher signature rules.
 */
object ManatanPackageValidator {
    private const val MAX_JSON_BYTES = 1L * 1024 * 1024
    private const val MAX_WASM_BYTES = 128L * 1024 * 1024
    private const val MAX_ICON_BYTES = 8L * 1024 * 1024
    private const val MAX_ASSET_BYTES = 32L * 1024 * 1024
    private const val MAX_TOTAL_ASSETS_BYTES = 128L * 1024 * 1024
    private const val MAX_ZIP_ENTRIES = 1024

    private val ALLOWED_RATINGS = setOf("safe", "suggestive", "adult")
    private val FORBIDDEN_ASSET_EXTENSIONS = setOf("apk", "jar", "dex", "class", "so", "dll", "exe", "dylib")
    private val ID_REGEX = Regex("^[a-z][a-z0-9._-]*$")
    private val HEX_64 = Regex("^[0-9a-f]{64}$")
    private val HEX_128 = Regex("^[0-9a-f]{128}$")

    private val compactJson = Json { encodeDefaults = false }

    /**
     * Reads, validates, and verifies a `.manatan2` file.
     *
     * @param file Path to the `.manatan2` ZIP file.
     * @param expectedSha256 Optional 64-char hex SHA-256 of the entire `.manatan2` file.
     * @param verifySignature Whether to verify the Ed25519 publisher signature (default true).
     */
    fun validate(
        file: File,
        expectedSha256: String? = null,
        verifySignature: Boolean = true,
    ): ValidatedManatanPackage {
        if (!file.isFile) {
            throw PackageValidationException("Package file does not exist: ${file.absolutePath}")
        }
        if (expectedSha256 != null) {
            val actual = sha256Hex(file.readBytes())
            if (!actual.equals(expectedSha256, ignoreCase = true)) {
                throw PackageValidationException(
                    "Package SHA-256 mismatch: expected=$expectedSha256 actual=$actual",
                )
            }
        }

        ZipFile(file).use { zip ->
            val entries = zip.entries().asSequence().filter { !it.isDirectory }.toList()
            if (entries.size > MAX_ZIP_ENTRIES) {
                throw PackageValidationException(
                    "Archive entry count (${entries.size}) exceeds limit ($MAX_ZIP_ENTRIES)",
                )
            }
            val entryMap = LinkedHashMap<String, ByteArray>(entries.size)

            for (entry in entries) {
                val name = normalizeEntryName(entry.name)
                if (entryMap.containsKey(name)) {
                    throw PackageValidationException("Duplicate ZIP entry: $name")
                }
                val bytes = zip.getInputStream(entry).use { it.readBytes() }
                entryMap[name] = bytes
            }

            val manifestBytes = entryMap["manifest.json"]
                ?: throw PackageValidationException("Missing required manifest.json")
            if (manifestBytes.size > MAX_JSON_BYTES) {
                throw PackageValidationException("manifest.json exceeds 1 MiB limit")
            }

            val manifestRaw = manifestBytes.toString(Charsets.UTF_8)
            val manifest = try {
                ManatanJson.decodeFromString<ExtensionManifest>(manifestRaw)
            } catch (e: Exception) {
                throw PackageValidationException("Invalid manifest.json: ${e.message}", e)
            }

            validateManifestMetadata(manifest)

            val wasmPath = normalizeEntryName(manifest.wasm)
            val wasmBytes = entryMap[wasmPath]
                ?: throw PackageValidationException("Missing declared wasm component: $wasmPath")
            if (wasmBytes.size > MAX_WASM_BYTES) {
                throw PackageValidationException("Wasm component exceeds 128 MiB limit")
            }

            val iconPath = manifest.icon?.let(::normalizeEntryName)
            val iconBytes = iconPath?.let { path ->
                val bytes = entryMap[path]
                    ?: throw PackageValidationException("Missing declared icon: $path")
                if (bytes.size > MAX_ICON_BYTES) {
                    throw PackageValidationException("Icon exceeds 8 MiB limit")
                }
                bytes
            }

            val filtersJson = entryMap["filters.json"]?.let {
                if (it.size > MAX_JSON_BYTES) throw PackageValidationException("filters.json exceeds 1 MiB")
                it.toString(Charsets.UTF_8)
            }
            val preferencesJson = entryMap["preferences.json"]?.let {
                if (it.size > MAX_JSON_BYTES) throw PackageValidationException("preferences.json exceeds 1 MiB")
                it.toString(Charsets.UTF_8)
            }

            val declaredAssets = LinkedHashMap<String, ByteArray>()
            var totalAssetBytes = 0L
            for (asset in manifest.assets) {
                val path = normalizeEntryName(asset.path)
                val ext = path.substringAfterLast('.', "").lowercase()
                if (ext in FORBIDDEN_ASSET_EXTENSIONS) {
                    throw PackageValidationException("Forbidden executable asset: $path")
                }
                if (ext == "js" && asset.sha256 == null) {
                    throw PackageValidationException("JavaScript asset requires sha256: $path")
                }
                val bytes = entryMap[path]
                    ?: throw PackageValidationException("Missing declared asset: $path")
                if (bytes.size > MAX_ASSET_BYTES) {
                    throw PackageValidationException("Asset $path exceeds 32 MiB limit")
                }
                totalAssetBytes += bytes.size
                if (totalAssetBytes > MAX_TOTAL_ASSETS_BYTES) {
                    throw PackageValidationException("Total declared assets exceed 128 MiB limit")
                }
                if (asset.sha256 != null) {
                    val actual = sha256Hex(bytes)
                    if (!actual.equals(asset.sha256, ignoreCase = true)) {
                        throw PackageValidationException("Asset SHA-256 mismatch for $path")
                    }
                }
                declaredAssets[path] = bytes
            }

            // Closed-archive check: no undeclared files may exist in the ZIP
            val allowedNames = buildSet {
                add("manifest.json")
                add(wasmPath)
                if (iconPath != null) add(iconPath)
                if (filtersJson != null) add("filters.json")
                if (preferencesJson != null) add("preferences.json")
                addAll(declaredAssets.keys)
            }
            val undeclared = entryMap.keys - allowedNames
            if (undeclared.isNotEmpty()) {
                throw PackageValidationException("Undeclared ZIP entries rejected: $undeclared")
            }

            if (verifySignature) {
                verifyEd25519Signature(manifest, manifestRaw, entryMap)
            }

            return ValidatedManatanPackage(
                manifest = manifest,
                wasmBytes = wasmBytes,
                iconBytes = iconBytes,
                assets = declaredAssets,
                filtersJson = filtersJson,
                preferencesJson = preferencesJson,
            )
        }
    }

    private fun validateManifestMetadata(manifest: ExtensionManifest) {
        if (manifest.schemaVersion != 2) {
            throw PackageValidationException("Unsupported schemaVersion: ${manifest.schemaVersion} (expected 2)")
        }
        if (manifest.apiVersion != 2) {
            throw PackageValidationException("Unsupported apiVersion: ${manifest.apiVersion} (expected 2)")
        }
        if (!ID_REGEX.matches(manifest.id)) {
            throw PackageValidationException("Invalid package id: ${manifest.id}")
        }
        if (!ID_REGEX.matches(manifest.publisher.id)) {
            throw PackageValidationException("Invalid publisher id: ${manifest.publisher.id}")
        }
        if (manifest.sources.isEmpty()) {
            throw PackageValidationException("Manifest must declare at least one source")
        }
        for (source in manifest.sources) {
            if (!ID_REGEX.matches(source.id)) {
                throw PackageValidationException("Invalid source id: ${source.id}")
            }
            if (source.contentRating !in ALLOWED_RATINGS) {
                throw PackageValidationException(
                    "Invalid contentRating '${source.contentRating}' for source ${source.id}",
                )
            }
            if (source.contentType != manifest.contentType) {
                throw PackageValidationException(
                    "Source ${source.id} contentType '${source.contentType}' != package '${manifest.contentType}'",
                )
            }
        }
    }

    private fun verifyEd25519Signature(
        manifest: ExtensionManifest,
        manifestRaw: String,
        entryMap: Map<String, ByteArray>,
    ) {
        val pubHex = manifest.publisher.publicKey.lowercase()
        val sigHex = manifest.publisher.signature?.lowercase()
            ?: throw PackageValidationException("Missing publisher.signature")

        if (!HEX_64.matches(pubHex)) {
            throw PackageValidationException("Invalid Ed25519 publicKey hex")
        }
        if (!HEX_128.matches(sigHex)) {
            throw PackageValidationException("Invalid Ed25519 signature hex")
        }

        val payload = buildSignaturePayload(manifestRaw, entryMap)
        val verifier = Ed25519Signer().apply {
            init(false, Ed25519PublicKeyParameters(hexToBytes(pubHex), 0))
            update(payload, 0, payload.size)
        }
        if (!verifier.verifySignature(hexToBytes(sigHex))) {
            throw PackageValidationException("Ed25519 publisher signature verification failed")
        }
    }

    internal fun buildSignaturePayload(
        manifestRaw: String,
        entryMap: Map<String, ByteArray>,
    ): ByteArray {
        val root = ManatanJson.parseToJsonElement(manifestRaw)
        if (root !is JsonObject) {
            throw PackageValidationException("manifest.json root must be a JSON object")
        }

        // Remove only publisher.signature
        val strippedRoot = JsonObject(
            root.mapValues { (key, value) ->
                if (key == "publisher" && value is JsonObject) {
                    JsonObject(value.filterKeys { it != "signature" })
                } else {
                    value
                }
            },
        )
        val canonicalJson = compactJson.encodeToString(JsonElement.serializer(), sortJsonKeys(strippedRoot))

        val out = ByteArrayOutputStream()
        out.write("manatan2-package-signature-v1".toByteArray(Charsets.US_ASCII))
        out.write(0)
        out.write(canonicalJson.toByteArray(Charsets.UTF_8))

        val lenBuf = ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN)
        val sortedNames = entryMap.keys.filter { it != "manifest.json" }.sorted()
        for (name in sortedNames) {
            val nameBytes = name.toByteArray(Charsets.UTF_8)
            lenBuf.clear()
            lenBuf.putLong(nameBytes.size.toLong())
            out.write(lenBuf.array())
            out.write(nameBytes)
            out.write(sha256Bytes(entryMap.getValue(name)))
        }
        return out.toByteArray()
    }

    private fun sortJsonKeys(element: JsonElement): JsonElement = when (element) {
        is JsonObject -> JsonObject(
            element.entries
                .sortedBy { it.key }
                .associate { (k, v) -> k to sortJsonKeys(v) },
        )
        is JsonArray -> JsonArray(element.map(::sortJsonKeys))
        is JsonPrimitive -> element
    }

    private fun normalizeEntryName(raw: String): String {
        if (raw.contains('\\') || raw.startsWith('/')) {
            throw PackageValidationException("Invalid archive path: $raw")
        }
        val segments = raw.split('/')
        if (segments.any { it.isEmpty() || it == "." || it == ".." }) {
            throw PackageValidationException("Invalid archive path segment in: $raw")
        }
        return raw
    }

    internal fun sha256Bytes(bytes: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(bytes)

    internal fun sha256Hex(bytes: ByteArray): String =
        sha256Bytes(bytes).joinToString("") { "%02x".format(it) }

    private fun hexToBytes(hex: String): ByteArray =
        ByteArray(hex.length / 2) { i ->
            hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
}
