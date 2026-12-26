package com.manatan.kit.model

import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.buildClassSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonEncoder
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject

/**
 * Shared JSON configuration matching `manatan-sdk` camelCase wire format.
 */
val ManatanJson: Json = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
    isLenient = true
    explicitNulls = false
}

typealias Headers = Map<String, String>
typealias Extra = Map<String, JsonElement>

@Serializable
data class Paged<T>(
    val entries: List<T> = emptyList(),
    val hasNextPage: Boolean = false,
)

@Serializable
enum class ImageRequestMethod {
    @SerialName("get")
    GET,

    @SerialName("post")
    POST,
}

@Serializable
data class ImageRequest(
    val url: String,
    val cookieUrl: String? = null,
    val method: ImageRequestMethod = ImageRequestMethod.GET,
    val headers: Headers = emptyMap(),
    val body: List<Int>? = null,
)

@Serializable
data class AlternateCover(
    val image: ImageRequest,
    val label: String? = null,
)

@Serializable
data class CatalogItem(
    val key: String,
    val title: String,
    val url: String? = null,
    val cover: ImageRequest? = null,
    val banner: ImageRequest? = null,
    val description: String? = null,
    val authors: List<String> = emptyList(),
    val artists: List<String> = emptyList(),
    val tags: List<String> = emptyList(),
    val status: JsonElement? = null,
    val initialized: Boolean = false,
    val language: String? = null,
    val rating: Float? = null,
    val contentRating: String? = null,
    val viewer: JsonElement? = null,
    val updateStrategy: JsonElement? = null,
    val fetchType: String? = null,
    val seasonNumber: Double? = null,
    val nextUpdateTime: Long? = null,
    val alternateCovers: List<AlternateCover> = emptyList(),
    val extra: Extra = emptyMap(),
)

@Serializable
data class MangaChapter(
    val key: String,
    val title: String? = null,
    val chapterNumber: Float? = null,
    val volumeNumber: Float? = null,
    val dateUploaded: Long? = null,
    val scanlators: List<String> = emptyList(),
    val language: String? = null,
    val thumbnail: ImageRequest? = null,
    val url: String? = null,
    val isLocked: Boolean = false,
    val pageCount: Int? = null,
    val summary: String? = null,
    val extra: Extra = emptyMap(),
)

/**
 * Content variants for a [MangaPage], matching `manatan_sdk::model::PageContent`
 * (externally tagged serde JSON format).
 */
@Serializable(with = PageContentSerializer::class)
sealed interface PageContent {
    @Serializable
    data class Url(
        val url: String,
        val context: Headers? = null,
    ) : PageContent

    @Serializable
    data class Text(
        val text: String,
    ) : PageContent

    @Serializable
    data class Request(
        val request: ImageRequest,
    ) : PageContent

    @Serializable
    data class Inline(
        val dataBase64: String,
        val mimeType: String? = null,
    ) : PageContent

    @Serializable
    data class Lazy(
        val key: String,
        val url: String? = null,
        val pageUrl: String? = null,
        val context: Headers? = null,
    ) : PageContent
}

object PageContentSerializer : KSerializer<PageContent> {
    override val descriptor: SerialDescriptor = buildClassSerialDescriptor("PageContent")

    override fun serialize(encoder: Encoder, value: PageContent) {
        val jsonEncoder = encoder as? JsonEncoder
            ?: throw SerializationException("PageContentSerializer only supports JSON")
        val json = jsonEncoder.json
        val obj = buildJsonObject {
            when (value) {
                is PageContent.Url -> put("url", json.encodeToJsonElement(PageContent.Url.serializer(), value))
                is PageContent.Text -> put("text", json.encodeToJsonElement(PageContent.Text.serializer(), value))
                is PageContent.Request -> put("request", json.encodeToJsonElement(ImageRequest.serializer(), value.request))
                is PageContent.Inline -> put("inline", json.encodeToJsonElement(PageContent.Inline.serializer(), value))
                is PageContent.Lazy -> put("lazy", json.encodeToJsonElement(PageContent.Lazy.serializer(), value))
            }
        }
        jsonEncoder.encodeJsonElement(obj)
    }

    override fun deserialize(decoder: Decoder): PageContent {
        val jsonDecoder = decoder as? JsonDecoder
            ?: throw SerializationException("PageContentSerializer only supports JSON")
        val json = jsonDecoder.json
        val obj = jsonDecoder.decodeJsonElement() as? JsonObject
            ?: throw SerializationException("Expected JSON object for PageContent")
        val (tag, payload) = obj.entries.singleOrNull()
            ?: throw SerializationException("Expected single variant key in PageContent, got ${obj.keys}")
        return when (tag) {
            "url" -> json.decodeFromJsonElement(PageContent.Url.serializer(), payload)
            "text" -> json.decodeFromJsonElement(PageContent.Text.serializer(), payload)
            "request" -> PageContent.Request(json.decodeFromJsonElement(ImageRequest.serializer(), payload))
            "inline" -> json.decodeFromJsonElement(PageContent.Inline.serializer(), payload)
            "lazy" -> json.decodeFromJsonElement(PageContent.Lazy.serializer(), payload)
            else -> throw SerializationException("Unknown PageContent variant: $tag")
        }
    }
}

@Serializable
data class MangaPage(
    val content: PageContent,
    val thumbnail: ImageRequest? = null,
    val description: String? = null,
    val headers: Headers = emptyMap(),
    val extra: Extra = emptyMap(),
)

@Serializable
data class MangaPageImage(
    val url: String,
    val headers: Headers = emptyMap(),
)

@Serializable
data class ProcessedImage(
    val bytes: ByteArray = ByteArray(0),
    val mimeType: String? = null,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ProcessedImage) return false
        return bytes.contentEquals(other.bytes) && mimeType == other.mimeType
    }

    override fun hashCode(): Int = 31 * bytes.contentHashCode() + (mimeType?.hashCode() ?: 0)
}

@Serializable
enum class HomeSectionStyle {
    @SerialName("grid")
    GRID,

    @SerialName("list")
    LIST,

    @SerialName("carousel")
    CAROUSEL,

    @SerialName("featured")
    FEATURED,
}

@Serializable
data class HomeSection(
    val id: String,
    val title: String,
    val entries: List<CatalogItem> = emptyList(),
    val style: HomeSectionStyle = HomeSectionStyle.GRID,
    val hasMore: Boolean = false,
)

@Serializable
data class OptionItem(
    val label: String,
    val value: String,
)

@Serializable
data class SortOption(
    val label: String,
    val value: String,
)

@Serializable
data class SortSelection(
    val index: Int,
    val ascending: Boolean = false,
)

@Serializable
sealed interface FilterDefinition {
    @Serializable
    @SerialName("header")
    data class Header(val name: String) : FilterDefinition

    @Serializable
    @SerialName("separator")
    data object Separator : FilterDefinition

    @Serializable
    @SerialName("text")
    data class Text(
        val id: String,
        val name: String,
        val default: String = "",
    ) : FilterDefinition

    @Serializable
    @SerialName("checkBox")
    data class CheckBox(
        val id: String,
        val name: String,
        val default: Boolean = false,
    ) : FilterDefinition

    @Serializable
    @SerialName("triState")
    data class TriState(
        val id: String,
        val name: String,
        val default: Int = 0,
    ) : FilterDefinition

    @Serializable
    @SerialName("select")
    data class Select(
        val id: String,
        val name: String,
        val options: List<OptionItem>,
        val defaultIndex: Int = 0,
    ) : FilterDefinition

    @Serializable
    @SerialName("multiSelect")
    data class MultiSelect(
        val id: String,
        val name: String,
        val options: List<OptionItem>,
        val default: List<String> = emptyList(),
    ) : FilterDefinition

    @Serializable
    @SerialName("sort")
    data class Sort(
        val id: String,
        val name: String,
        val options: List<SortOption>,
        val default: SortSelection? = null,
    ) : FilterDefinition

    @Serializable
    @SerialName("group")
    data class Group(
        val id: String,
        val name: String,
        val filters: List<FilterDefinition>,
    ) : FilterDefinition
}

@Serializable
data class FilterValue(
    val id: String,
    val value: JsonElement,
)

@Serializable
data class UrlResolveResult(
    val item: CatalogItem? = null,
    val chapterKey: String? = null,
    val episodeKey: String? = null,
    val mangaChapter: MangaChapter? = null,
)

@Serializable
data class AuthenticationState(
    val authenticated: Boolean = false,
    val accountName: String? = null,
    val message: String? = null,
    val expiresAt: Long? = null,
    val action: JsonObject? = null,
    val extra: Extra = emptyMap(),
)

@Serializable
data class AuthenticationRequest(
    val values: Extra = emptyMap(),
    val interactive: Boolean = false,
)

@Serializable
sealed interface PreferenceDefinition {
    @Serializable
    @SerialName("text")
    data class Text(
        val key: String,
        val title: String,
        val summary: String? = null,
        val default: String = "",
        val hint: String? = null,
        val secure: Boolean = false,
        val multiline: Boolean = false,
    ) : PreferenceDefinition

    @Serializable
    @SerialName("switch")
    data class Switch(
        val key: String,
        val title: String,
        val summary: String? = null,
        val default: Boolean = false,
    ) : PreferenceDefinition

    @Serializable
    @SerialName("select")
    data class Select(
        val key: String,
        val title: String,
        val options: List<OptionItem>,
        val default: String = "",
    ) : PreferenceDefinition

    @Serializable
    @SerialName("multiSelect")
    data class MultiSelect(
        val key: String,
        val title: String,
        val summary: String? = null,
        val options: List<OptionItem>,
        val default: List<String> = emptyList(),
    ) : PreferenceDefinition

    @Serializable
    @SerialName("number")
    data class Number(
        val key: String,
        val title: String,
        val summary: String? = null,
        val default: Long,
        val min: Long,
        val max: Long,
        val step: Long = 1L,
    ) : PreferenceDefinition

    @Serializable
    @SerialName("info")
    data class Info(
        val title: String,
        val summary: String? = null,
    ) : PreferenceDefinition

    @Serializable
    @SerialName("link")
    data class Link(
        val key: String,
        val title: String,
        val url: String,
        val summary: String? = null,
    ) : PreferenceDefinition

    @Serializable
    @SerialName("group")
    data class Group(
        val title: String,
        val preferences: List<PreferenceDefinition>,
    ) : PreferenceDefinition
}

// Internal / guest operation request wrappers
@Serializable
internal data class ListRequestPayload(
    val listing: String = "popular",
    val page: Int = 1,
    val filters: JsonElement = JsonObject(emptyMap()),
)

@Serializable
internal data class SearchRequestPayload(
    val query: String = "",
    val page: Int = 1,
    val filters: JsonElement = JsonObject(emptyMap()),
)

@Serializable
internal data class MangaOnlyPayload(
    val manga: CatalogItem,
)

@Serializable
internal data class MangaChapterPayload(
    val manga: CatalogItem,
    val chapter: MangaChapter,
)

@Serializable
internal data class MangaPagePayload(
    val manga: CatalogItem,
    val chapter: MangaChapter,
    val page: MangaPage,
)

@Serializable
internal data class UrlPayload(
    val url: String,
)

@Serializable
internal data class MigratePayload(
    val manga: CatalogItem,
    val targetSourceId: String,
)
