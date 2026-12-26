package com.manatan.kit.runtime

import com.manatan.kit.host.HostNetRequest
import com.manatan.kit.host.ManatanHostBridge
import com.manatan.kit.model.AlternateCover
import com.manatan.kit.model.AuthenticationRequest
import com.manatan.kit.model.AuthenticationState
import com.manatan.kit.model.CatalogItem
import com.manatan.kit.model.FilterDefinition
import com.manatan.kit.model.FilterValue
import com.manatan.kit.model.HomeSection
import com.manatan.kit.model.ImageRequest
import com.manatan.kit.model.ImageRequestMethod
import com.manatan.kit.model.ListRequestPayload
import com.manatan.kit.model.ManatanJson
import com.manatan.kit.model.MangaChapter
import com.manatan.kit.model.MangaChapterPayload
import com.manatan.kit.model.MangaOnlyPayload
import com.manatan.kit.model.MangaPage
import com.manatan.kit.model.MangaPageImage
import com.manatan.kit.model.MangaPagePayload
import com.manatan.kit.model.MigratePayload
import com.manatan.kit.model.Paged
import com.manatan.kit.model.PreferenceDefinition
import com.manatan.kit.model.ProcessedImage
import com.manatan.kit.model.SearchRequestPayload
import com.manatan.kit.model.SourceDescriptor
import com.manatan.kit.model.UrlPayload
import com.manatan.kit.model.UrlResolveResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/**
 * High-level Kotlin API for a single Manatan manga source (analogous to Mihon/Usagi source kits).
 */
class ManatanMangaSource(
    val descriptor: SourceDescriptor,
    private val instance: LoadedExtensionInstance,
    private val hostBridge: ManatanHostBridge,
) {
    val id: String get() = descriptor.id
    val name: String get() = descriptor.name
    val lang: String get() = descriptor.lang

    suspend fun getPopular(page: Int = 1): Paged<CatalogItem> =
        getListing("popular", page)

    suspend fun getLatest(page: Int = 1): Paged<CatalogItem> =
        getListing("latest", page)

    suspend fun getListing(
        listing: String,
        page: Int = 1,
        filters: List<FilterValue> = emptyList(),
    ): Paged<CatalogItem> = callAndDecode(
        exportName = "manga-list",
        payload = ManatanJson.encodeToString(
            ListRequestPayload(listing = listing, page = page, filters = encodeFilters(filters)),
        ),
    )

    suspend fun search(
        query: String,
        page: Int = 1,
        filters: List<FilterValue> = emptyList(),
    ): Paged<CatalogItem> = callAndDecode(
        exportName = "manga-search",
        payload = ManatanJson.encodeToString(
            SearchRequestPayload(query = query, page = page, filters = encodeFilters(filters)),
        ),
    )

    suspend fun getDetails(manga: CatalogItem): CatalogItem = callAndDecode(
        exportName = "manga-details",
        payload = ManatanJson.encodeToString(MangaOnlyPayload(manga)),
    )

    suspend fun getChapters(manga: CatalogItem): List<MangaChapter> = callAndDecode(
        exportName = "manga-chapters",
        payload = ManatanJson.encodeToString(MangaOnlyPayload(manga)),
    )

    suspend fun getPages(manga: CatalogItem, chapter: MangaChapter): List<MangaPage> = callAndDecode(
        exportName = "manga-pages",
        payload = ManatanJson.encodeToString(MangaChapterPayload(manga, chapter)),
    )

    suspend fun resolvePageImage(
        manga: CatalogItem,
        chapter: MangaChapter,
        page: MangaPage,
    ): MangaPageImage? = callAndDecode(
        exportName = "manga-resolve-page-image",
        payload = ManatanJson.encodeToString(MangaPagePayload(manga, chapter, page)),
    )

    suspend fun resolvePageRequest(
        manga: CatalogItem,
        chapter: MangaChapter,
        page: MangaPage,
    ): ImageRequest? = withContext(Dispatchers.IO) {
        val raw = instance.dispatch(
            sourceId = id,
            operation = "manga.resolve-page-request",
            requestJson = ManatanJson.encodeToString(MangaPagePayload(manga, chapter, page)),
        )
        ManatanJson.decodeFromString<ImageRequest?>(raw)
    }

    suspend fun processPageBytes(
        manga: CatalogItem,
        chapter: MangaChapter,
        page: MangaPage,
        bytes: ByteArray,
        mimeType: String? = null,
    ): ProcessedImage? = withContext(Dispatchers.IO) {
        instance.processPageBytes(
            sourceId = id,
            contextJson = ManatanJson.encodeToString(MangaPagePayload(manga, chapter, page)),
            bytes = bytes,
            mimeType = mimeType,
        )
    }

    suspend fun getFilters(): List<FilterDefinition> = callAndDecode(
        exportName = "filters",
        payload = "{}",
    )

    suspend fun getPreferences(): List<PreferenceDefinition> = callAndDecode(
        exportName = "preferences",
        payload = "{}",
    )

    suspend fun getAuthStatus(): AuthenticationState = withContext(Dispatchers.IO) {
        val raw = instance.dispatch(sourceId = id, operation = "auth.status", requestJson = "{}")
        ManatanJson.decodeFromString<AuthenticationState>(raw)
    }

    suspend fun authenticate(request: AuthenticationRequest): AuthenticationState =
        withContext(Dispatchers.IO) {
            val raw = instance.dispatch(
                sourceId = id,
                operation = "auth.login",
                requestJson = ManatanJson.encodeToString(request),
            )
            ManatanJson.decodeFromString<AuthenticationState>(raw)
        }

    suspend fun logout(): AuthenticationState = withContext(Dispatchers.IO) {
        val raw = instance.dispatch(sourceId = id, operation = "auth.logout", requestJson = "{}")
        ManatanJson.decodeFromString<AuthenticationState>(raw)
    }

    suspend fun getHome(): List<HomeSection> = callAndDecode(
        exportName = "manga-home",
        payload = "{}",
    )

    suspend fun getItemUrl(manga: CatalogItem): String? = callAndDecode(
        exportName = "manga-item-url",
        payload = ManatanJson.encodeToString(MangaOnlyPayload(manga)),
    )

    suspend fun getChapterUrl(manga: CatalogItem, chapter: MangaChapter): String? = callAndDecode(
        exportName = "manga-chapter-url",
        payload = ManatanJson.encodeToString(MangaChapterPayload(manga, chapter)),
    )

    suspend fun prepareChapter(manga: CatalogItem, chapter: MangaChapter): MangaChapter =
        callAndDecode(
            exportName = "manga-prepare-chapter",
            payload = ManatanJson.encodeToString(MangaChapterPayload(manga, chapter)),
        )

    suspend fun handleUrl(url: String): UrlResolveResult? = callAndDecode(
        exportName = "manga-handle-url",
        payload = ManatanJson.encodeToString(UrlPayload(url)),
    )

    suspend fun getAlternateCovers(manga: CatalogItem): List<AlternateCover> = callAndDecode(
        exportName = "manga-alternate-covers",
        payload = ManatanJson.encodeToString(MangaOnlyPayload(manga)),
    )

    suspend fun getRelated(manga: CatalogItem): List<CatalogItem> = callAndDecode(
        exportName = "manga-related",
        payload = ManatanJson.encodeToString(MangaOnlyPayload(manga)),
    )

    suspend fun migrate(manga: CatalogItem, targetSourceId: String): List<CatalogItem> = callAndDecode(
        exportName = "manga-migrate",
        payload = ManatanJson.encodeToString(MigratePayload(manga, targetSourceId)),
    )

    /**
     * Fetches cover/page artwork through the extension's HTTP bridge.
     * When [enforceAllowlist] is false (default for public UI artwork without cookies),
     * rotated image CDN hosts not listed in `permissions.network.allow` can still load;
     * `cookieUrl` same-origin checks remain strictly enforced.
     */
    suspend fun fetchImage(
        request: ImageRequest,
        enforceAllowlist: Boolean = false,
    ): ByteArray = withContext(Dispatchers.IO) {
        val response = hostBridge.fetch(
            request = HostNetRequest(
                method = if (request.method == ImageRequestMethod.POST) "POST" else "GET",
                url = request.url,
                cookieUrl = request.cookieUrl,
                headers = request.headers.entries.map { it.key to it.value },
                body = request.body?.map { it.toByte() }?.toByteArray(),
            ),
            enforceAllowlist = enforceAllowlist,
        )
        if (response.status !in 200..299) {
            throw IllegalStateException("Image fetch failed (${response.status}) for ${request.url}")
        }
        response.body
    }

    private suspend inline fun <reified T> callAndDecode(
        exportName: String,
        payload: String,
    ): T = withContext(Dispatchers.IO) {
        val json = instance.callGuest(exportName, id, payload)
        ManatanJson.decodeFromString<T>(json)
    }

    private fun encodeFilters(filters: List<FilterValue>): JsonElement {
        if (filters.isEmpty()) return JsonObject(emptyMap())
        return JsonArray(filters.map { ManatanJson.encodeToJsonElement(FilterValue.serializer(), it) })
    }
}
