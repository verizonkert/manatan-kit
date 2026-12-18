package com.manatan.kit.runtime

import com.manatan.kit.host.HostCookie
import com.manatan.kit.host.HostLogLevel
import com.manatan.kit.host.HostNetRequest
import com.manatan.kit.host.HostNetResponse
import com.manatan.kit.host.ManatanHostBridge
import com.manatan.kit.model.ManatanJson
import com.manatan.kit.model.ProcessedImage
import com.manatan.kit.repo.ValidatedManatanPackage
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean

/**
 * JNI bridge to the Rust Wasmtime Component Model runtime (`manatan-runtime-jni`).
 */
class WasmtimeJniRuntime(
    loadNativeLibrary: Boolean = true,
    private val cacheDir: File? = null,
) : ManatanExtensionRuntime {

    private var enginePtr: Long = 0L
    private val closed = AtomicBoolean(false)

    init {
        if (loadNativeLibrary) {
            System.loadLibrary("manatan_runtime_jni")
        }
        enginePtr = nativeCreateEngine()
        check(enginePtr != 0L) { "Failed to initialize Wasmtime engine" }
    }

    override fun load(
        pkg: ValidatedManatanPackage,
        hostBridge: ManatanHostBridge,
    ): LoadedExtensionInstance {
        check(!closed.get()) { "Runtime is closed" }
        val callback = JniHostCallback(hostBridge)
        val cachePath = cacheDir?.let { dir ->
            dir.mkdirs()
            val hashPrefix = MessageDigest.getInstance("SHA-256")
                .digest(pkg.wasmBytes)
                .take(8)
                .joinToString("") { "%02x".format(it) }
            File(dir, "${pkg.manifest.id}-$hashPrefix.cwasm").absolutePath
        }
        val instancePtr = nativeLoadComponent(enginePtr, pkg.wasmBytes, cachePath, callback)
        check(instancePtr != 0L) { "Failed to instantiate component for ${pkg.manifest.id}" }
        return JniExtensionInstance(instancePtr).apply { init() }
    }

    override fun close() {
        if (closed.compareAndSet(false, true) && enginePtr != 0L) {
            nativeDropEngine(enginePtr)
            enginePtr = 0L
        }
    }

    private inner class JniExtensionInstance(
        private var instancePtr: Long,
    ) : LoadedExtensionInstance {
        private val closed = AtomicBoolean(false)

        override fun init() {
            check(!closed.get()) { "Instance is closed" }
            nativeInit(instancePtr)
        }

        override fun callGuest(exportName: String, sourceId: String, requestJson: String): String {
            check(!closed.get()) { "Instance is closed" }
            return nativeCallGuest(instancePtr, exportName, sourceId, requestJson)
        }

        override fun dispatch(sourceId: String, operation: String, requestJson: String): String {
            check(!closed.get()) { "Instance is closed" }
            return nativeDispatch(instancePtr, sourceId, operation, requestJson)
        }

        override fun processPageBytes(
            sourceId: String,
            contextJson: String,
            bytes: ByteArray,
            mimeType: String?,
        ): ProcessedImage? {
            check(!closed.get()) { "Instance is closed" }
            val resultJson = nativeProcessPageBytes(instancePtr, sourceId, contextJson, bytes, mimeType)
                ?: return null
            return ManatanJson.decodeFromString<ProcessedImage>(resultJson)
        }

        override fun close() {
            if (closed.compareAndSet(false, true) && instancePtr != 0L) {
                nativeDropInstance(instancePtr)
                instancePtr = 0L
            }
        }
    }

    /**
     * Invoked from Rust Wasmtime host imports over JNI.
     */
    @Suppress("unused")
    internal class JniHostCallback(
        private val bridge: ManatanHostBridge,
    ) {
        fun log(level: Int, message: String) {
            val lvl = HostLogLevel.entries.getOrElse(level) { HostLogLevel.INFO }
            bridge.log(lvl, message)
        }

        fun nowMillis(): Long = bridge.nowMillis()
        fun randomBytes(length: Int): ByteArray = bridge.randomBytes(length)
        fun apiVersion(): Int = bridge.apiVersion()
        fun locale(): String = bridge.locale()
        fun sleepMillis(ms: Long) = bridge.sleepMillis(ms)

        fun netFetch(requestJson: String): String {
            val req = ManatanJson.decodeFromString<HostNetRequest>(requestJson)
            val resp = bridge.fetch(req)
            return ManatanJson.encodeToString(resp)
        }

        @Serializable
        private data class BatchFetchResult(
            val ok: HostNetResponse? = null,
            val err: String? = null,
        )

        fun netFetchMany(requestsJson: String, concurrency: Int): String {
            val reqs = ManatanJson.decodeFromString<List<HostNetRequest>>(requestsJson)
            val results = bridge.fetchMany(reqs, concurrency).map { res ->
                res.fold(
                    onSuccess = { BatchFetchResult(ok = it) },
                    onFailure = { BatchFetchResult(err = it.message ?: it.toString()) },
                )
            }
            return ManatanJson.encodeToString(results)
        }

        fun storeGet(namespace: String, key: String): String? = bridge.storeGet(namespace, key)
        fun storeSet(namespace: String, key: String, valueJson: String) =
            bridge.storeSet(namespace, key, valueJson)

        fun storeDelete(namespace: String, key: String) = bridge.storeDelete(namespace, key)
        fun storeListEntries(namespace: String): String =
            ManatanJson.encodeToString(
                com.manatan.kit.host.StringPairListSerializer,
                bridge.storeListEntries(namespace),
            )

        fun cookiesGet(url: String): String =
            ManatanJson.encodeToString(bridge.cookiesGet(url))

        fun cookiesSet(url: String, cookiesJson: String) {
            val cookies = ManatanJson.decodeFromString<List<HostCookie>>(cookiesJson)
            bridge.cookiesSet(url, cookies)
        }

        fun webviewOpen(requestJson: String): String = bridge.webviewOpen(requestJson)
        fun webviewExtract(requestJson: String): String = bridge.webviewExtract(requestJson)

        fun listAssets(): String = ManatanJson.encodeToString(bridge.listAssets())
        fun readAsset(path: String): ByteArray = bridge.readAsset(path)

        fun availableServices(): String = ManatanJson.encodeToString(bridge.availableServices())
        fun invokeService(service: String, requestJson: String): String =
            bridge.invokeService(service, requestJson)
    }

    private external fun nativeCreateEngine(): Long
    private external fun nativeDropEngine(enginePtr: Long)
    private external fun nativeLoadComponent(
        enginePtr: Long,
        wasmBytes: ByteArray,
        cachePath: String?,
        callback: JniHostCallback,
    ): Long
    private external fun nativeInit(instancePtr: Long)
    private external fun nativeCallGuest(
        instancePtr: Long,
        exportName: String,
        sourceId: String,
        requestJson: String,
    ): String
    private external fun nativeDispatch(
        instancePtr: Long,
        sourceId: String,
        operation: String,
        requestJson: String,
    ): String
    private external fun nativeProcessPageBytes(
        instancePtr: Long,
        sourceId: String,
        contextJson: String,
        bytes: ByteArray,
        mimeType: String?,
    ): String?
    private external fun nativeDropInstance(instancePtr: Long)
}
