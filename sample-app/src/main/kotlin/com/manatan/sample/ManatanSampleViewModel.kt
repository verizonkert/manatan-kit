package com.manatan.sample

import android.app.Application
import android.graphics.BitmapFactory
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.manatan.kit.host.ManatanHostBridge
import com.manatan.kit.model.CatalogItem
import com.manatan.kit.model.ImageRequest
import com.manatan.kit.model.MangaChapter
import com.manatan.kit.model.MangaPage
import com.manatan.kit.model.PageContent
import com.manatan.kit.model.RepoExtensionEntry
import com.manatan.kit.model.SourceDescriptor
import com.manatan.kit.repo.ManatanPackageValidator
import com.manatan.kit.repo.ManatanRepoClient
import com.manatan.kit.repo.ValidatedManatanPackage
import com.manatan.kit.runtime.LoadedExtensionInstance
import com.manatan.kit.runtime.ManatanMangaSource
import com.manatan.kit.runtime.WasmtimeJniRuntime
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.ConcurrentHashMap

enum class MainTab { SOURCES, EXTENSIONS }

sealed interface SampleScreen {
    data object Home : SampleScreen
    data class SourceBrowse(
        val pkg: ValidatedManatanPackage,
        val source: SourceDescriptor,
    ) : SampleScreen
    data class MangaDetails(
        val source: SourceDescriptor,
        val item: CatalogItem,
    ) : SampleScreen
    data class Reader(
        val source: SourceDescriptor,
        val item: CatalogItem,
        val chapter: MangaChapter,
    ) : SampleScreen
}

data class SampleUiState(
    val activeTab: MainTab = MainTab.SOURCES,
    val screen: SampleScreen = SampleScreen.Home,
    val repoUrl: String = DEFAULT_REPO_URL,
    val loadingRepo: Boolean = false,
    val repoEntries: List<RepoExtensionEntry> = emptyList(),
    val installingPkgNames: Set<String> = emptySet(),
    val installedPackages: Map<String, ValidatedManatanPackage> = emptyMap(),

    // Browse state
    val activeListing: String = "popular",
    val searchQuery: String = "",
    val loadingCatalog: Boolean = false,
    val catalogItems: List<CatalogItem> = emptyList(),
    val hasNextPage: Boolean = false,
    val currentPage: Int = 1,

    // Details & Chapters state
    val loadingDetails: Boolean = false,
    val detailedItem: CatalogItem? = null,
    val chapters: List<MangaChapter> = emptyList(),

    // Reader state
    val loadingPages: Boolean = false,
    val pages: List<MangaPage> = emptyList(),

    val errorMessage: String? = null,
) {
    companion object {
        const val DEFAULT_REPO_URL =
            "https://raw.githubusercontent.com/Manatan-Community/extensions/main/manga.min.json"
    }
}

class ManatanSampleViewModel(application: Application) : AndroidViewModel(application) {
    private val repoClient = ManatanRepoClient()
    private val extensionsDir = File(application.filesDir, "extensions").apply { mkdirs() }

    private val _uiState = MutableStateFlow(SampleUiState())
    val uiState: StateFlow<SampleUiState> = _uiState.asStateFlow()

    private val cwasmCacheDir = File(application.cacheDir, "cwasm").apply { mkdirs() }
    private var wasmtimeRuntime: WasmtimeJniRuntime? = null
    private val loadedInstances = ConcurrentHashMap<String, Pair<LoadedExtensionInstance, ManatanHostBridge>>()
    private var activeSource: ManatanMangaSource? = null
    private val imageCache = ConcurrentHashMap<String, ImageBitmap>()

    init {
        loadInstalledFromDisk()
        refreshRepository()
    }

    private fun loadInstalledFromDisk() {
        viewModelScope.launch(Dispatchers.IO) {
            val files = extensionsDir.listFiles { f -> f.extension == "manatan2" }.orEmpty()
            val loaded = linkedMapOf<String, ValidatedManatanPackage>()
            for (file in files) {
                runCatching {
                    ManatanPackageValidator.validate(file, verifySignature = true)
                }.onSuccess { pkg ->
                    loaded[pkg.manifest.id] = pkg
                }
            }
            _uiState.update {
                it.copy(
                    installedPackages = loaded,
                    activeTab = if (loaded.isNotEmpty()) MainTab.SOURCES else MainTab.EXTENSIONS,
                )
            }
        }
    }

    fun selectTab(tab: MainTab) {
        _uiState.update { it.copy(activeTab = tab, errorMessage = null) }
    }

    fun refreshRepository() {
        viewModelScope.launch(Dispatchers.IO) {
            _uiState.update { it.copy(loadingRepo = true, errorMessage = null) }
            runCatching {
                repoClient.fetchRepository(_uiState.value.repoUrl)
            }.onSuccess { entries ->
                _uiState.update { it.copy(loadingRepo = false, repoEntries = entries) }
            }.onFailure { err ->
                _uiState.update { it.copy(loadingRepo = false, errorMessage = "Repo error: ${err.message}") }
            }
        }
    }

    fun installExtension(entry: RepoExtensionEntry) {
        viewModelScope.launch(Dispatchers.IO) {
            _uiState.update {
                it.copy(
                    installingPkgNames = it.installingPkgNames + entry.pkgName,
                    errorMessage = null,
                )
            }
            val pkgId = entry.packageId ?: entry.id ?: entry.pkgName.replace(':', '_')
            val destFile = File(extensionsDir, "$pkgId.manatan2")
            runCatching {
                repoClient.downloadAndValidate(
                    indexUrl = _uiState.value.repoUrl,
                    entry = entry,
                    destinationFile = destFile,
                )
            }.onSuccess { pkg ->
                _uiState.update {
                    it.copy(
                        installingPkgNames = it.installingPkgNames - entry.pkgName,
                        installedPackages = it.installedPackages + (pkg.manifest.id to pkg),
                    )
                }
            }.onFailure { err ->
                _uiState.update {
                    it.copy(
                        installingPkgNames = it.installingPkgNames - entry.pkgName,
                        errorMessage = "Install failed (${entry.name}): ${err.message}",
                    )
                }
            }
        }
    }

    fun openSource(
        pkg: ValidatedManatanPackage,
        sourceDesc: SourceDescriptor,
        initialListing: String = "popular",
    ) {
        _uiState.update {
            it.copy(
                screen = SampleScreen.SourceBrowse(pkg, sourceDesc),
                activeListing = initialListing,
                searchQuery = "",
                loadingCatalog = true,
                catalogItems = emptyList(),
                errorMessage = null,
            )
        }
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                val source = getOrCreateSource(pkg, sourceDesc)
                activeSource = source
                loadBrowsePage(source, initialListing, "", 1)
            }.onFailure { err ->
                _uiState.update { it.copy(loadingCatalog = false, errorMessage = err.message) }
            }
        }
    }

    fun switchListing(listing: String) {
        val source = activeSource ?: return
        _uiState.update {
            it.copy(activeListing = listing, searchQuery = "", catalogItems = emptyList(), errorMessage = null)
        }
        viewModelScope.launch(Dispatchers.IO) {
            loadBrowsePage(source, listing, "", 1)
        }
    }

    fun search(query: String) {
        val source = activeSource ?: return
        _uiState.update { it.copy(searchQuery = query, catalogItems = emptyList(), errorMessage = null) }
        viewModelScope.launch(Dispatchers.IO) {
            loadBrowsePage(source, _uiState.value.activeListing, query, 1)
        }
    }

    fun loadNextPage() {
        val source = activeSource ?: return
        val state = _uiState.value
        if (state.loadingCatalog || !state.hasNextPage) return
        viewModelScope.launch(Dispatchers.IO) {
            loadBrowsePage(source, state.activeListing, state.searchQuery, state.currentPage + 1)
        }
    }

    private suspend fun loadBrowsePage(
        source: ManatanMangaSource,
        listing: String,
        query: String,
        page: Int,
    ) {
        _uiState.update { it.copy(loadingCatalog = true, errorMessage = null) }
        runCatching {
            if (query.isBlank()) {
                source.getListing(listing, page)
            } else {
                source.search(query, page)
            }
        }.onSuccess { result ->
            _uiState.update { state ->
                val merged = if (page == 1) result.entries else state.catalogItems + result.entries
                state.copy(
                    loadingCatalog = false,
                    catalogItems = merged,
                    hasNextPage = result.hasNextPage,
                    currentPage = page,
                )
            }
        }.onFailure { err ->
            _uiState.update { it.copy(loadingCatalog = false, errorMessage = "Browse error: ${err.message}") }
        }
    }

    fun openMangaDetails(sourceDesc: SourceDescriptor, item: CatalogItem) {
        val source = activeSource ?: return
        _uiState.update {
            it.copy(
                screen = SampleScreen.MangaDetails(sourceDesc, item),
                detailedItem = item,
                chapters = emptyList(),
                loadingDetails = true,
                errorMessage = null,
            )
        }
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                val details = runCatching { source.getDetails(item) }.getOrDefault(item)
                val chapters = source.getChapters(details)
                details to chapters
            }.onSuccess { (details, chapters) ->
                _uiState.update {
                    it.copy(loadingDetails = false, detailedItem = details, chapters = chapters)
                }
            }.onFailure { err ->
                _uiState.update { it.copy(loadingDetails = false, errorMessage = "Details error: ${err.message}") }
            }
        }
    }

    fun openChapterReader(sourceDesc: SourceDescriptor, item: CatalogItem, chapter: MangaChapter) {
        val source = activeSource ?: return
        _uiState.update {
            it.copy(
                screen = SampleScreen.Reader(sourceDesc, item, chapter),
                pages = emptyList(),
                loadingPages = true,
                errorMessage = null,
            )
        }
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                source.getPages(item, chapter)
            }.onSuccess { pages ->
                _uiState.update { it.copy(loadingPages = false, pages = pages) }
            }.onFailure { err ->
                _uiState.update { it.copy(loadingPages = false, errorMessage = "Pages error: ${err.message}") }
            }
        }
    }

    fun navigateBack(): Boolean {
        val current = _uiState.value.screen
        return when (current) {
            is SampleScreen.Home -> false
            is SampleScreen.SourceBrowse -> {
                _uiState.update { it.copy(screen = SampleScreen.Home, errorMessage = null) }
                true
            }
            is SampleScreen.MangaDetails -> {
                val pkg = _uiState.value.installedPackages.values.firstOrNull { p ->
                    p.manifest.sources.any { it.id == current.source.id }
                }
                if (pkg != null) {
                    _uiState.update { it.copy(screen = SampleScreen.SourceBrowse(pkg, current.source), errorMessage = null) }
                } else {
                    _uiState.update { it.copy(screen = SampleScreen.Home, errorMessage = null) }
                }
                true
            }
            is SampleScreen.Reader -> {
                _uiState.update {
                    it.copy(screen = SampleScreen.MangaDetails(current.source, current.item), errorMessage = null)
                }
                true
            }
        }
    }

    suspend fun loadImage(request: ImageRequest): ImageBitmap? {
        imageCache[request.url]?.let { return it }
        val source = activeSource ?: return null
        return runCatching {
            val bytes = source.fetchImage(request)
            val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
            if (bmp == null) {
                android.util.Log.w("ManatanSample", "BitmapFactory returned null for ${request.url} (${bytes.size} bytes)")
            } else {
                imageCache[request.url] = bmp
            }
            bmp
        }.onFailure { err ->
            android.util.Log.w("ManatanSample", "loadImage failed for ${request.url}: ${err.message}", err)
        }.getOrNull()
    }

    suspend fun loadPageBitmap(item: CatalogItem, chapter: MangaChapter, page: MangaPage): ImageBitmap? {
        val source = activeSource ?: return null
        return when (val content = page.content) {
            is PageContent.Url -> loadImage(ImageRequest(url = content.url, headers = content.context ?: page.headers))
            is PageContent.Request -> loadImage(content.request)
            is PageContent.Lazy -> {
                val resolved = runCatching { source.resolvePageImage(item, chapter, page) }.getOrNull()
                if (resolved != null) {
                    loadImage(ImageRequest(url = resolved.url, headers = resolved.headers))
                } else if (content.url != null) {
                    loadImage(ImageRequest(url = content.url!!, headers = content.context ?: page.headers))
                } else null
            }
            is PageContent.Inline -> {
                val bytes = android.util.Base64.decode(content.dataBase64, android.util.Base64.DEFAULT)
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
            }
            is PageContent.Text -> null
        }
    }

    private fun getOrCreateSource(
        pkg: ValidatedManatanPackage,
        sourceDesc: SourceDescriptor,
    ): ManatanMangaSource {
        val runtime = wasmtimeRuntime ?: WasmtimeJniRuntime(cacheDir = cwasmCacheDir).also { wasmtimeRuntime = it }
        val (instance, bridge) = loadedInstances.getOrPut(pkg.manifest.id) {
            val hostBridge = ManatanHostBridge(pkg)
            val inst = runtime.load(pkg, hostBridge)
            inst to hostBridge
        }
        return ManatanMangaSource(sourceDesc, instance, bridge)
    }

    fun probeAllExtensions() {
        viewModelScope.launch(Dispatchers.IO) {
            android.util.Log.i("ManatanProbe", "=== Starting probe of all extensions ===")
            val entries = runCatching { repoClient.fetchRepository(_uiState.value.repoUrl) }
                .getOrElse {
                    android.util.Log.e("ManatanProbe", "Repo fetch failed: ${it.message}")
                    return@launch
                }
            for (entry in entries) {
                val pkgId = entry.packageId ?: entry.id ?: entry.pkgName.replace(':', '_')
                val destFile = File(extensionsDir, "$pkgId.manatan2")
                try {
                    val pkg = if (destFile.exists()) {
                        runCatching { ManatanPackageValidator.validate(destFile, entry.sha256) }.getOrNull()
                    } else null
                    val validated = pkg ?: repoClient.downloadAndValidate(_uiState.value.repoUrl, entry, destFile)
                    val srcDesc = validated.manifest.sources.firstOrNull { it.lang == "en" }
                        ?: validated.manifest.sources.first()
                    val source = getOrCreateSource(validated, srcDesc)
                    val pop = runCatching { source.getPopular(1) }
                    if (pop.isFailure) {
                        android.util.Log.w("ManatanProbe", "[FAIL popular] ${entry.name} (${srcDesc.id}): ${pop.exceptionOrNull()?.message}")
                        continue
                    }
                    val items = pop.getOrThrow().entries
                    val first = items.firstOrNull()
                    if (first == null) {
                        android.util.Log.w("ManatanProbe", "[EMPTY] ${entry.name} (${srcDesc.id})")
                        continue
                    }
                    val chaps = runCatching { source.getChapters(first) }
                    if (chaps.isFailure) {
                        android.util.Log.w("ManatanProbe", "[PARTIAL] ${entry.name} (${srcDesc.id}): popular=${items.size}, chapters FAIL: ${chaps.exceptionOrNull()?.message}")
                        continue
                    }
                    val chList = chaps.getOrThrow()
                    val firstCh = chList.firstOrNull()
                    val pagesMsg = if (firstCh != null) {
                        runCatching { source.getPages(first, firstCh).size.toString() }
                            .getOrElse { "ERR(${it.message})" }
                    } else "0"
                    android.util.Log.i(
                        "ManatanProbe",
                        "[OK] ${entry.name} (${srcDesc.id}): popular=${items.size}, chapters=${chList.size}, pages=$pagesMsg",
                    )
                } catch (t: Throwable) {
                    android.util.Log.e("ManatanProbe", "[ERROR] ${entry.name}: ${t.javaClass.simpleName}: ${t.message}")
                }
            }
            android.util.Log.i("ManatanProbe", "=== Probe complete ===")
        }
    }

    fun probeCoversAcrossExtensions() {
        viewModelScope.launch(Dispatchers.IO) {
            android.util.Log.i("ManatanCoverProbe", "=== Probing cover speed across extensions ===")
            val entries = runCatching { repoClient.fetchRepository(_uiState.value.repoUrl) }
                .getOrElse { return@launch }
            for (entry in entries) {
                val pkgId = entry.packageId ?: entry.id ?: entry.pkgName.replace(':', '_')
                val destFile = File(extensionsDir, "$pkgId.manatan2")
                if (!destFile.exists()) continue
                runCatching {
                    val pkg = ManatanPackageValidator.validate(destFile, verifySignature = false)
                    val srcDesc = pkg.manifest.sources.firstOrNull { it.lang == "en" }
                        ?: pkg.manifest.sources.first()
                    val source = getOrCreateSource(pkg, srcDesc)
                    val tPop0 = System.currentTimeMillis()
                    val items = source.getPopular(1).entries.take(5)
                    val tPopMs = System.currentTimeMillis() - tPop0
                    if (items.isEmpty()) {
                        android.util.Log.i("ManatanCoverProbe", "${entry.name}: popular=0 (${tPopMs}ms)")
                        return@runCatching
                    }
                    val times = mutableListOf<Long>()
                    val sizes = mutableListOf<Int>()
                    var okCount = 0
                    var failMsg: String? = null
                    for (item in items) {
                        val cover = item.cover ?: continue
                        val t0 = System.currentTimeMillis()
                        runCatching {
                            val bytes = source.fetchImage(cover)
                            val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                            val dt = System.currentTimeMillis() - t0
                            times.add(dt)
                            sizes.add(bytes.size)
                            if (bmp != null) okCount++ else failMsg = "decode_null"
                        }.onFailure { failMsg = it.message }
                    }
                    val avgMs = if (times.isNotEmpty()) times.average().toLong() else -1
                    val maxMs = times.maxOrNull() ?: -1
                    val avgKb = if (sizes.isNotEmpty()) (sizes.average() / 1024).toLong() else 0
                    android.util.Log.i(
                        "ManatanCoverProbe",
                        "${entry.name} (${srcDesc.id}): popular=${tPopMs}ms | covers=$okCount/${items.size} avg=${avgMs}ms max=${maxMs}ms avgSize=${avgKb}KB" +
                            (failMsg?.let { " | err=$it" } ?: ""),
                    )
                }.onFailure {
                    android.util.Log.w("ManatanCoverProbe", "${entry.name}: ${it.message}")
                }
            }
            android.util.Log.i("ManatanCoverProbe", "=== Cover probe complete ===")
        }
    }

    override fun onCleared() {
        super.onCleared()
        loadedInstances.values.forEach { (inst, _) -> runCatching { inst.close() } }
        loadedInstances.clear()
        runCatching { wasmtimeRuntime?.close() }
    }
}
