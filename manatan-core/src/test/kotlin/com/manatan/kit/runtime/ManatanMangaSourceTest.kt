package com.manatan.kit.runtime

import com.manatan.kit.host.ManatanHostBridge
import com.manatan.kit.model.AuthenticationRequest
import com.manatan.kit.model.CatalogItem
import com.manatan.kit.model.ExtensionManifest
import com.manatan.kit.model.MangaChapter
import com.manatan.kit.model.PageContent
import com.manatan.kit.model.PreferenceDefinition
import com.manatan.kit.model.ProcessedImage
import com.manatan.kit.model.PublisherInfo
import com.manatan.kit.model.SourceDescriptor
import com.manatan.kit.repo.ValidatedManatanPackage
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ManatanMangaSourceTest {

    @Test
    fun `high level manga source encodes requests and decodes responses`() = runBlocking {
        val descriptor = SourceDescriptor(
            id = "demo",
            name = "Demo",
            lang = "en",
            contentType = "manga",
            contentRating = "safe",
        )
        val pkg = ValidatedManatanPackage(
            manifest = ExtensionManifest(
                schemaVersion = 2,
                id = "demo",
                name = "Demo",
                version = "1.0.0",
                versionCode = 1,
                apiVersion = 2,
                wasm = "extension.wasm",
                contentType = "manga",
                publisher = PublisherInfo("org.demo", "0".repeat(64)),
                sources = listOf(descriptor),
            ),
            wasmBytes = ByteArray(0),
            iconBytes = null,
            assets = emptyMap(),
            filtersJson = null,
            preferencesJson = null,
        )

        val mockInstance = object : LoadedExtensionInstance {
            override fun init() {}
            override fun close() {}
            override fun dispatch(sourceId: String, operation: String, requestJson: String): String = "null"
            override fun processPageBytes(
                sourceId: String,
                contextJson: String,
                bytes: ByteArray,
                mimeType: String?,
            ): ProcessedImage? = null

            override fun callGuest(exportName: String, sourceId: String, requestJson: String): String =
                when (exportName) {
                    "manga-list" -> """{"entries":[{"key":"m1","title":"Demo Manga"}],"hasNextPage":true}"""
                    "manga-chapters" -> """[{"key":"c1","title":"Chapter 1","chapterNumber":1.0}]"""
                    "manga-pages" -> """[{"content":{"url":{"url":"https://cdn.example.com/1.jpg"}}}]"""
                    else -> "[]"
                }
        }

        val source = ManatanMangaSource(descriptor, mockInstance, ManatanHostBridge(pkg))
        val popular = source.getPopular(1)
        assertTrue(popular.hasNextPage)
        assertEquals("Demo Manga", popular.entries.single().title)

        val chapters = source.getChapters(CatalogItem(key = "m1", title = "Demo Manga"))
        assertEquals(1, chapters.size)
        assertEquals(1.0f, chapters.single().chapterNumber)

        val pages = source.getPages(CatalogItem(key = "m1", title = "Demo Manga"), MangaChapter(key = "c1"))
        val content = pages.single().content as PageContent.Url
        assertEquals("https://cdn.example.com/1.jpg", content.url)
    }

    @Test
    fun `preferences auth and url helpers encode and decode properly`() = runBlocking {
        val descriptor = SourceDescriptor(
            id = "demo",
            name = "Demo",
            lang = "en",
            contentType = "manga",
            contentRating = "safe",
        )
        val pkg = ValidatedManatanPackage(
            manifest = ExtensionManifest(
                schemaVersion = 2,
                id = "demo",
                name = "Demo",
                version = "1.0.0",
                versionCode = 1,
                apiVersion = 2,
                wasm = "extension.wasm",
                contentType = "manga",
                publisher = PublisherInfo("org.demo", "0".repeat(64)),
                sources = listOf(descriptor),
            ),
            wasmBytes = ByteArray(0),
            iconBytes = null,
            assets = emptyMap(),
            filtersJson = null,
            preferencesJson = null,
        )

        val mockInstance = object : LoadedExtensionInstance {
            override fun init() {}
            override fun close() {}
            override fun processPageBytes(
                sourceId: String,
                contextJson: String,
                bytes: ByteArray,
                mimeType: String?,
            ): ProcessedImage? = null

            override fun dispatch(sourceId: String, operation: String, requestJson: String): String =
                when (operation) {
                    "auth.status" -> """{"authenticated":false}"""
                    "auth.login" -> """{"authenticated":true,"accountName":"demoUser"}"""
                    "auth.logout" -> """{"authenticated":false}"""
                    else -> "null"
                }

            override fun callGuest(exportName: String, sourceId: String, requestJson: String): String =
                when (exportName) {
                    "preferences" -> """[{"type":"switch","key":"hq","title":"High Quality","default":true}]"""
                    "manga-item-url" -> """"https://example.com/manga/m1""""
                    "manga-chapter-url" -> """"https://example.com/manga/m1/c1""""
                    "manga-prepare-chapter" -> """{"key":"c1","title":"Prepared Ch 1"}"""
                    else -> "[]"
                }
        }

        val source = ManatanMangaSource(descriptor, mockInstance, ManatanHostBridge(pkg))
        val prefs = source.getPreferences()
        val switchPref = prefs.single() as PreferenceDefinition.Switch
        assertEquals("hq", switchPref.key)
        assertTrue(switchPref.default)

        assertEquals(false, source.getAuthStatus().authenticated)
        val loggedIn = source.authenticate(AuthenticationRequest(values = mapOf("user" to JsonPrimitive("a"))))
        assertTrue(loggedIn.authenticated)
        assertEquals("demoUser", loggedIn.accountName)
        assertEquals(false, source.logout().authenticated)

        val manga = CatalogItem(key = "m1", title = "Demo Manga")
        val chapter = MangaChapter(key = "c1")
        assertEquals("https://example.com/manga/m1", source.getItemUrl(manga))
        assertEquals("https://example.com/manga/m1/c1", source.getChapterUrl(manga, chapter))
        assertEquals("Prepared Ch 1", source.prepareChapter(manga, chapter).title)
    }
}
