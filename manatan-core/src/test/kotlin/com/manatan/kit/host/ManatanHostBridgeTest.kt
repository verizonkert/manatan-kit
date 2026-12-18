package com.manatan.kit.host

import com.manatan.kit.model.AssetDescriptor
import com.manatan.kit.model.ExtensionManifest
import com.manatan.kit.model.ExtensionPermissions
import com.manatan.kit.model.ManatanJson
import com.manatan.kit.model.NetworkPermissions
import com.manatan.kit.model.PublisherInfo
import com.manatan.kit.model.SourceDescriptor
import com.manatan.kit.repo.ValidatedManatanPackage
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class ManatanHostBridgeTest {

    private fun testPackage(
        storage: Boolean = false,
        assets: Boolean = false,
    ): ValidatedManatanPackage {
        val manifest = ExtensionManifest(
            schemaVersion = 2,
            id = "test-ext",
            name = "Test",
            version = "1.0.0",
            versionCode = 1,
            apiVersion = 2,
            wasm = "extension.wasm",
            contentType = "manga",
            publisher = PublisherInfo("org.test", "0".repeat(64)),
            permissions = ExtensionPermissions(
                network = NetworkPermissions(allow = listOf("https://example.com")),
                storage = storage,
                assets = assets,
            ),
            assets = if (assets) listOf(AssetDescriptor("assets/data.txt", "text/plain")) else emptyList(),
            sources = listOf(
                SourceDescriptor(
                    id = "test-src",
                    name = "Test Source",
                    lang = "en",
                    contentType = "manga",
                    contentRating = "safe",
                ),
            ),
        )
        return ValidatedManatanPackage(
            manifest = manifest,
            wasmBytes = ByteArray(0),
            iconBytes = null,
            assets = if (assets) mapOf("assets/data.txt" to "hello".toByteArray()) else emptyMap(),
            filtersJson = null,
            preferencesJson = null,
        )
    }

    @Test
    fun `html select v1 extracts matching elements`() {
        val bridge = ManatanHostBridge(testPackage())
        assertTrue("html.select.v1" in bridge.availableServices())

        val req = """{"html":"<div class='item'><a href='/m/1'>One Piece</a></div>","selector":".item a","baseUrl":"https://example.com"}"""
        val respJson = bridge.invokeService("html.select.v1", req)
        val obj = ManatanJson.parseToJsonElement(respJson).jsonObject
        val elements = obj["elements"]!!.jsonArray
        assertEquals(1, elements.size)
        val first = elements[0].jsonObject
        assertEquals("a", first["tag"]!!.jsonPrimitive.content)
        assertEquals("One Piece", first["text"]!!.jsonPrimitive.content)
        assertEquals("/m/1", first["attributes"]!!.jsonObject["href"]!!.jsonPrimitive.content)
    }

    @Test
    fun `storage and assets enforce manifest permissions`() {
        val deniedBridge = ManatanHostBridge(testPackage(storage = false, assets = false))
        assertThrows<SecurityException> { deniedBridge.storeGet("ns", "k") }
        assertThrows<SecurityException> { deniedBridge.readAsset("assets/data.txt") }

        val allowedBridge = ManatanHostBridge(testPackage(storage = true, assets = true))
        allowedBridge.storeSet("ns", "k", "\"v\"")
        assertEquals("\"v\"", allowedBridge.storeGet("ns", "k"))
        assertEquals("hello", allowedBridge.readAsset("assets/data.txt").toString(Charsets.UTF_8))
    }
}
