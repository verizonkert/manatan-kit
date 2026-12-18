package com.manatan.kit.runtime

import com.manatan.kit.host.ManatanHostBridge
import com.manatan.kit.model.ProcessedImage
import com.manatan.kit.repo.ValidatedManatanPackage
import java.io.Closeable

/**
 * Low-level runtime abstraction for executing a `.manatan2` WebAssembly Component
 * (`manatan:extensions@2.0.0`).
 */
interface ManatanExtensionRuntime : Closeable {
    /**
     * Loads and initializes a validated `.manatan2` package, wiring all host
     * capabilities to [hostBridge].
     */
    fun load(pkg: ValidatedManatanPackage, hostBridge: ManatanHostBridge): LoadedExtensionInstance
}

/**
 * A live instantiated `.manatan2` component ready to serve source calls.
 */
interface LoadedExtensionInstance : Closeable {
    fun init()
    fun callGuest(exportName: String, sourceId: String, requestJson: String): String
    fun dispatch(sourceId: String, operation: String, requestJson: String): String
    fun processPageBytes(
        sourceId: String,
        contextJson: String,
        bytes: ByteArray,
        mimeType: String?,
    ): ProcessedImage?
}
