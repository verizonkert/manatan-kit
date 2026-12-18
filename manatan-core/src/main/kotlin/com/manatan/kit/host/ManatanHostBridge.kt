package com.manatan.kit.host

import com.manatan.kit.model.AssetDescriptor
import com.manatan.kit.model.ExtensionManifest
import com.manatan.kit.model.ManatanJson
import com.manatan.kit.repo.ValidatedManatanPackage
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.Headers.Companion.toHeaders
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.jsoup.Jsoup
import java.security.SecureRandom
import java.util.Locale
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

enum class HostLogLevel { TRACE, DEBUG, INFO, WARN, ERROR }

/**
 * Serializes `List<Pair<String, String>>` as `[["k","v"], ...]` to match Rust `Vec<(String, String)>`.
 */
object StringPairListSerializer : KSerializer<List<Pair<String, String>>> {
    private val delegate = ListSerializer(ListSerializer(String.serializer()))
    override val descriptor: SerialDescriptor = delegate.descriptor

    override fun serialize(encoder: Encoder, value: List<Pair<String, String>>) {
        delegate.serialize(encoder, value.map { listOf(it.first, it.second) })
    }

    override fun deserialize(decoder: Decoder): List<Pair<String, String>> =
        delegate.deserialize(decoder).map { list ->
            if (list.size < 2) throw SerializationException("Expected [key, value] tuple, got $list")
            list[0] to list[1]
        }
}

/**
 * Serializes `ByteArray` as unsigned `0..255` JSON integers to match Rust `Vec<u8>`.
 */
object UnsignedByteArraySerializer : KSerializer<ByteArray> {
    private val delegate = ListSerializer(Int.serializer())
    override val descriptor: SerialDescriptor = delegate.descriptor

    override fun serialize(encoder: Encoder, value: ByteArray) {
        delegate.serialize(encoder, value.map { it.toInt() and 0xFF })
    }

    override fun deserialize(decoder: Decoder): ByteArray =
        delegate.deserialize(decoder).map { it.toByte() }.toByteArray()
}

@Serializable
data class HostNetRequest(
    val method: String = "GET",
    val url: String,
    val cookieUrl: String? = null,
    @Serializable(with = StringPairListSerializer::class)
    val headers: List<Pair<String, String>> = emptyList(),
    @Serializable(with = UnsignedByteArraySerializer::class)
    val body: ByteArray? = null,
    val timeoutMs: Long? = null,
    val redirectPolicy: String? = null,
    val maxBodyBytes: Long? = null,
    val rateLimitKey: String? = null,
    val minimumIntervalMs: Long? = null,
)

@Serializable
data class HostNetResponse(
    val status: Int,
    @Serializable(with = StringPairListSerializer::class)
    val headers: List<Pair<String, String>>,
    val finalUrl: String,
    @Serializable(with = UnsignedByteArraySerializer::class)
    val body: ByteArray,
)

@Serializable
data class HostCookie(
    val name: String,
    val value: String,
    val domain: String,
    val path: String? = null,
    val secure: Boolean = false,
    val httpOnly: Boolean = false,
    val expiresAt: Long? = null,
)

@Serializable
data class HostCookieSnapshot(
    val header: String? = null,
    val cookies: List<HostCookie> = emptyList(),
)

interface KeyValueStore {
    fun get(namespace: String, key: String): String?
    fun set(namespace: String, key: String, valueJson: String)
    fun delete(namespace: String, key: String)
    fun listEntries(namespace: String): List<Pair<String, String>>
}

class InMemoryKeyValueStore : KeyValueStore {
    private val data = ConcurrentHashMap<String, ConcurrentHashMap<String, String>>()

    override fun get(namespace: String, key: String): String? = data[namespace]?.get(key)

    override fun set(namespace: String, key: String, valueJson: String) {
        data.computeIfAbsent(namespace) { ConcurrentHashMap() }[key] = valueJson
    }

    override fun delete(namespace: String, key: String) {
        data[namespace]?.remove(key)
    }

    override fun listEntries(namespace: String): List<Pair<String, String>> =
        data[namespace]?.entries?.map { it.key to it.value } ?: emptyList()
}

interface CookieStore {
    fun get(url: String): HostCookieSnapshot
    fun set(url: String, cookies: List<HostCookie>)
}

class InMemoryCookieStore : CookieStore {
    private val jar = ConcurrentHashMap<String, MutableList<HostCookie>>()

    override fun get(url: String): HostCookieSnapshot {
        val host = runCatching { java.net.URI(url).host?.lowercase() }.getOrNull()
            ?: return HostCookieSnapshot()
        val matching = jar.entries
            .filter { (domain, _) -> host == domain || host.endsWith(".$domain") }
            .flatMap { it.value }
        val header = if (matching.isEmpty()) {
            null
        } else {
            matching.joinToString("; ") { "${it.name}=${it.value}" }
        }
        return HostCookieSnapshot(header = header, cookies = matching)
    }

    override fun set(url: String, cookies: List<HostCookie>) {
        val fallbackDomain = runCatching { java.net.URI(url).host?.lowercase() }.getOrNull() ?: ""
        for (cookie in cookies) {
            val domain = cookie.domain.ifBlank { fallbackDomain }.lowercase().removePrefix(".")
            val list = jar.computeIfAbsent(domain) { mutableListOf() }
            synchronized(list) {
                list.removeAll { it.name == cookie.name && it.path == cookie.path }
                list.add(cookie)
            }
        }
    }
}

interface WebViewProvider {
    fun open(requestJson: String): String
    fun extract(requestJson: String): String
}

object UnsupportedWebViewProvider : WebViewProvider {
    override fun open(requestJson: String): String =
        throw UnsupportedOperationException("WebView provider is not configured on this host")

    override fun extract(requestJson: String): String =
        throw UnsupportedOperationException("WebView provider is not configured on this host")
}

interface JsAssetEvaluator {
    fun invoke(requestJson: String, assets: Map<String, ByteArray>): String
}

/**
 * Implements the 7 Manatan v2 WIT host interfaces (`host`, `net`, `store`, `cookies`,
 * `webview`, `assets`, `services`) with manifest permission enforcement.
 */
class ManatanHostBridge(
    private val pkg: ValidatedManatanPackage,
    private val httpClient: OkHttpClient = OkHttpClient(),
    private val store: KeyValueStore = InMemoryKeyValueStore(),
    private val cookieStore: CookieStore = InMemoryCookieStore(),
    private val webViewProvider: WebViewProvider = UnsupportedWebViewProvider,
    private val jsEvaluator: JsAssetEvaluator? = null,
    private val logger: (HostLogLevel, String) -> Unit = { level, msg ->
        println("[manatan:${pkg.manifest.id}][$level] $msg")
    },
) {
    private val manifest: ExtensionManifest = pkg.manifest
    private val random = SecureRandom()
    private val rateLimits = ConcurrentHashMap<String, Long>()

    companion object {
        private const val MAX_HTTP_BODY_BYTES = 64L * 1024 * 1024
        private const val API_VERSION = 2
    }

    // --- host interface ---
    fun log(level: HostLogLevel, message: String) = logger(level, message)
    fun nowMillis(): Long = System.currentTimeMillis()
    fun randomBytes(length: Int): ByteArray {
        require(length in 0..1_048_576) { "randomBytes length out of bounds: $length" }
        return ByteArray(length).also { random.nextBytes(it) }
    }
    fun apiVersion(): Int = API_VERSION
    fun locale(): String = Locale.getDefault().toLanguageTag()
    fun sleepMillis(milliseconds: Long) {
        Thread.sleep(milliseconds.coerceIn(0L, 60_000L))
    }

    // --- net interface ---
    fun fetch(request: HostNetRequest, enforceAllowlist: Boolean = true): HostNetResponse {
        if (enforceAllowlist) {
            NetworkPermissionChecker.requireAllowed(request.url, manifest.permissions.network)
        }
        request.cookieUrl?.let { cookieUrl ->
            if (enforceAllowlist) {
                if (!manifest.permissions.cookies) {
                    throw SecurityException("Extension does not declare cookies permission")
                }
                NetworkPermissionChecker.requireCookieUrlAllowed(
                    request.url,
                    cookieUrl,
                    manifest.permissions.network,
                )
            } else if (!NetworkPermissionChecker.isSameOrigin(request.url, cookieUrl)) {
                throw SecurityException(
                    "cookieUrl ($cookieUrl) must have the same origin as requestUrl (${request.url})",
                )
            }
        }

        applyRateLimit(request.rateLimitKey, request.minimumIntervalMs)

        val client = buildClientForRequest(request)
        val headersMap = linkedMapOf<String, String>()
        for ((k, v) in request.headers) {
            if (!k.equals("Cookie", ignoreCase = true)) {
                headersMap[k] = v
            }
        }
        val cookieTarget = request.cookieUrl ?: request.url
        if (manifest.permissions.cookies) {
            cookieStore.get(cookieTarget).header?.let { cookieHeader ->
                headersMap["Cookie"] = cookieHeader
            }
        }

        val method = request.method.uppercase()
        val reqBody = if (method == "GET" || method == "HEAD") {
            null
        } else {
            val contentType = headersMap.entries
                .firstOrNull { it.key.equals("Content-Type", ignoreCase = true) }
                ?.value
                ?.toMediaTypeOrNull()
            (request.body ?: ByteArray(0)).toRequestBody(contentType)
        }

        val okReq = Request.Builder()
            .url(request.url)
            .headers(headersMap.toHeaders())
            .method(method, reqBody)
            .build()

        client.newCall(okReq).execute().use { response ->
            val finalUrl = response.request.url.toString()
            if (enforceAllowlist) {
                NetworkPermissionChecker.requireAllowed(finalUrl, manifest.permissions.network, "redirect")
            }

            val cap = minOf(request.maxBodyBytes ?: MAX_HTTP_BODY_BYTES, MAX_HTTP_BODY_BYTES)
            val bodyBytes = response.body?.let { body ->
                val bytes = body.bytes()
                if (bytes.size > cap) {
                    throw IllegalStateException("Response body (${bytes.size} bytes) exceeds cap ($cap)")
                }
                bytes
            } ?: ByteArray(0)

            val respHeaders = response.headers.toMultimap().flatMap { (name, values) ->
                values.map { v -> name to v }
            }
            return HostNetResponse(
                status = response.code,
                headers = respHeaders,
                finalUrl = finalUrl,
                body = bodyBytes,
            )
        }
    }

    fun fetchMany(
        requests: List<HostNetRequest>,
        concurrency: Int = 4,
    ): List<Result<HostNetResponse>> {
        if (requests.isEmpty()) return emptyList()
        val workers = concurrency.coerceIn(1, 16)
        if (workers == 1 || requests.size == 1) {
            return requests.map { req -> runCatching { fetch(req) } }
        }
        val pool = Executors.newFixedThreadPool(minOf(workers, requests.size))
        return try {
            val futures = requests.map { req ->
                pool.submit(Callable { runCatching { fetch(req) } })
            }
            futures.map { it.get() }
        } finally {
            pool.shutdown()
        }
    }

    private fun buildClientForRequest(request: HostNetRequest): OkHttpClient {
        val noCustomRedirect = request.redirectPolicy != "manual" && request.redirectPolicy != "none"
        if (request.timeoutMs == null && noCustomRedirect) {
            return httpClient
        }
        val builder = httpClient.newBuilder()
        request.timeoutMs?.let { timeout ->
            builder.callTimeout(timeout, TimeUnit.MILLISECONDS)
            builder.readTimeout(timeout, TimeUnit.MILLISECONDS)
        }
        if (!noCustomRedirect) {
            builder.followRedirects(false)
            builder.followSslRedirects(false)
        }
        return builder.build()
    }

    private fun applyRateLimit(key: String?, minIntervalMs: Long?) {
        if (key.isNullOrBlank() || minIntervalMs == null || minIntervalMs <= 0) return
        val lock = key.intern()
        synchronized(lock) {
            val now = System.currentTimeMillis()
            val last = rateLimits[key] ?: 0L
            val wait = (last + minIntervalMs) - now
            if (wait > 0) {
                Thread.sleep(wait.coerceAtMost(30_000L))
            }
            rateLimits[key] = System.currentTimeMillis()
        }
    }

    // --- store interface ---
    fun storeGet(namespace: String, key: String): String? {
        requirePermission(manifest.permissions.storage, "storage")
        return store.get("${manifest.id}:$namespace", key)
    }

    fun storeSet(namespace: String, key: String, valueJson: String) {
        requirePermission(manifest.permissions.storage, "storage")
        store.set("${manifest.id}:$namespace", key, valueJson)
    }

    fun storeDelete(namespace: String, key: String) {
        requirePermission(manifest.permissions.storage, "storage")
        store.delete("${manifest.id}:$namespace", key)
    }

    fun storeListEntries(namespace: String): List<Pair<String, String>> {
        requirePermission(manifest.permissions.storage, "storage")
        return store.listEntries("${manifest.id}:$namespace")
    }

    // --- cookies interface ---
    fun cookiesGet(url: String): HostCookieSnapshot {
        requirePermission(manifest.permissions.cookies, "cookies")
        NetworkPermissionChecker.requireAllowed(url, manifest.permissions.network, "cookies.get")
        return cookieStore.get(url)
    }

    fun cookiesSet(url: String, cookies: List<HostCookie>) {
        requirePermission(manifest.permissions.cookies, "cookies")
        NetworkPermissionChecker.requireAllowed(url, manifest.permissions.network, "cookies.set")
        cookieStore.set(url, cookies)
    }

    // --- webview interface ---
    fun webviewOpen(requestJson: String): String {
        requirePermission(manifest.permissions.webview, "webview")
        return webViewProvider.open(requestJson)
    }

    fun webviewExtract(requestJson: String): String {
        requirePermission(manifest.permissions.webview, "webview")
        return webViewProvider.extract(requestJson)
    }

    // --- assets interface ---
    fun listAssets(): List<AssetDescriptor> {
        requirePermission(manifest.permissions.assets, "assets")
        return manifest.assets
    }

    fun readAsset(path: String): ByteArray {
        requirePermission(manifest.permissions.assets, "assets")
        return pkg.assets[path]
            ?: throw IllegalArgumentException("Undeclared or missing asset: $path")
    }

    // --- services interface ---
    fun availableServices(): List<String> = buildList {
        add("html.select.v1")
        if (manifest.permissions.javascript && jsEvaluator != null) {
            add("javascript.asset.v1")
        }
    }

    fun invokeService(service: String, requestJson: String): String = when (service) {
        "html.select.v1" -> handleHtmlSelect(requestJson)
        "javascript.asset.v1" -> {
            requirePermission(manifest.permissions.javascript, "javascript")
            val evaluator = jsEvaluator
                ?: throw UnsupportedOperationException("javascript.asset.v1 evaluator not configured")
            evaluator.invoke(requestJson, pkg.assets)
        }
        else -> throw UnsupportedOperationException("Unknown host service: $service")
    }

    fun invokeServiceBinary(service: String, requestJson: String, bytes: ByteArray): Pair<String, ByteArray> {
        throw UnsupportedOperationException("Binary service '$service' is not registered")
    }

    private fun handleHtmlSelect(requestJson: String): String {
        val obj = ManatanJson.parseToJsonElement(requestJson) as? JsonObject
            ?: throw IllegalArgumentException("html.select.v1 expects JSON object")
        val html = (obj["html"] as? JsonPrimitive)?.content ?: ""
        val selector = (obj["selector"] as? JsonPrimitive)?.content ?: "*"
        val baseUri = (obj["baseUrl"] as? JsonPrimitive)?.content ?: ""

        val doc = Jsoup.parse(html, baseUri)
        val elements = doc.select(selector)
        val result = buildJsonObject {
            put(
                "elements",
                buildJsonArray {
                    for (el in elements) {
                        add(
                            buildJsonObject {
                                put("tag", el.tagName())
                                put("text", el.text())
                                put("html", el.html())
                                put("outerHtml", el.outerHtml())
                                put(
                                    "attributes",
                                    JsonObject(
                                        el.attributes().associate { attr ->
                                            attr.key to JsonPrimitive(attr.value)
                                        },
                                    ),
                                )
                            },
                        )
                    }
                },
            )
        }
        return ManatanJson.encodeToString(JsonObject.serializer(), result)
    }

    private fun requirePermission(granted: Boolean, name: String) {
        if (!granted) {
            throw SecurityException("Extension '${manifest.id}' does not declare '$name' permission")
        }
    }
}
