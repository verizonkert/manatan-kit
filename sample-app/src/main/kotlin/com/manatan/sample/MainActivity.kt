package com.manatan.sample

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.manatan.kit.model.CatalogItem
import com.manatan.kit.model.ImageRequest
import com.manatan.kit.model.MangaChapter
import com.manatan.kit.model.MangaPage
import com.manatan.kit.model.SourceDescriptor

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val probeAll = intent?.getBooleanExtra("probeAll", false) == true
        val probeCovers = intent?.getBooleanExtra("probeCovers", false) == true
        setContent {
            MaterialTheme {
                val vm: ManatanSampleViewModel = viewModel()
                LaunchedEffect(probeAll, probeCovers) {
                    if (probeAll) vm.probeAllExtensions()
                    if (probeCovers) vm.probeCoversAcrossExtensions()
                }
                ManatanSampleApp(vm)
            }
        }
    }
}

@Composable
fun ManatanSampleApp(vm: ManatanSampleViewModel = viewModel()) {
    val state by vm.uiState.collectAsState()

    BackHandler(enabled = state.screen !is SampleScreen.Home) {
        vm.navigateBack()
    }

    when (val screen = state.screen) {
        is SampleScreen.Home -> HomeScreen(state, vm)
        is SampleScreen.SourceBrowse -> SourceBrowseScreen(screen, state, vm)
        is SampleScreen.MangaDetails -> MangaDetailsScreen(screen, state, vm)
        is SampleScreen.Reader -> ReaderScreen(screen, state, vm)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun HomeScreen(state: SampleUiState, vm: ManatanSampleViewModel) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(if (state.activeTab == MainTab.SOURCES) "Sources" else "Extensions")
                },
                actions = {
                    if (state.activeTab == MainTab.EXTENSIONS) {
                        TextButton(onClick = { vm.refreshRepository() }) {
                            Text("Refresh")
                        }
                    }
                },
            )
        },
        bottomBar = {
            NavigationBar {
                NavigationBarItem(
                    selected = state.activeTab == MainTab.SOURCES,
                    onClick = { vm.selectTab(MainTab.SOURCES) },
                    icon = { Text("📚") },
                    label = { Text("Sources") },
                )
                NavigationBarItem(
                    selected = state.activeTab == MainTab.EXTENSIONS,
                    onClick = { vm.selectTab(MainTab.EXTENSIONS) },
                    icon = { Text("🧩") },
                    label = { Text("Extensions") },
                )
            }
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
        ) {
            ErrorBanner(state.errorMessage)

            if (state.activeTab == MainTab.SOURCES) {
                SourcesTab(state, vm)
            } else {
                ExtensionsTab(state, vm)
            }
        }
    }
}

@Composable
private fun SourcesTab(state: SampleUiState, vm: ManatanSampleViewModel) {
    if (state.installedPackages.isEmpty()) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("No extensions installed yet", style = MaterialTheme.typography.titleMedium)
                Button(onClick = { vm.selectTab(MainTab.EXTENSIONS) }) {
                    Text("Browse Extensions")
                }
            }
        }
        return
    }

    LazyColumn(
        contentPadding = PaddingValues(12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        state.installedPackages.values.forEach { pkg ->
            items(pkg.manifest.sources, key = { "${pkg.manifest.id}:${it.id}" }) { source ->
                Card(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { vm.openSource(pkg, source, "popular") }
                            .padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(source.name, fontWeight = FontWeight.SemiBold)
                            Text(
                                "${source.lang.uppercase()} • ${source.contentRating}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            TextButton(onClick = { vm.openSource(pkg, source, "popular") }) {
                                Text("Popular")
                            }
                            if (source.capabilities.latest || source.listings.any { it.id == "latest" }) {
                                TextButton(onClick = { vm.openSource(pkg, source, "latest") }) {
                                    Text("Latest")
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ExtensionsTab(state: SampleUiState, vm: ManatanSampleViewModel) {
    if (state.loadingRepo && state.repoEntries.isEmpty()) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            CircularProgressIndicator()
        }
        return
    }

    LazyColumn(
        contentPadding = PaddingValues(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        items(state.repoEntries, key = { it.pkgName }) { entry ->
            val pkgId = entry.packageId ?: entry.id ?: entry.pkgName
            val installed = state.installedPackages.containsKey(pkgId)
            val installing = entry.pkgName in state.installingPkgNames

            Card(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(entry.name, fontWeight = FontWeight.SemiBold)
                        Text(
                            "v${entry.versionName} • ${entry.contentRating ?: "unknown"} • ${entry.sources.size} sources",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    when {
                        installing -> CircularProgressIndicator(modifier = Modifier.size(24.dp))
                        installed -> OutlinedButton(onClick = { vm.selectTab(MainTab.SOURCES) }) {
                            Text("Installed")
                        }
                        else -> Button(onClick = { vm.installExtension(entry) }) {
                            Text("Install")
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SourceBrowseScreen(
    screen: SampleScreen.SourceBrowse,
    state: SampleUiState,
    vm: ManatanSampleViewModel,
) {
    var searchText by remember(screen.source.id) { mutableStateOf(state.searchQuery) }
    val listings = screen.source.listings.ifEmpty {
        listOf(
            com.manatan.kit.model.ListingDescriptor("popular", "Popular"),
            com.manatan.kit.model.ListingDescriptor("latest", "Latest"),
        )
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(screen.source.name) },
                navigationIcon = {
                    TextButton(onClick = { vm.navigateBack() }) { Text("Back") }
                },
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 12.dp),
        ) {
            ErrorBanner(state.errorMessage)

            OutlinedTextField(
                value = searchText,
                onValueChange = { searchText = it },
                modifier = Modifier.fillMaxWidth(),
                placeholder = { Text("Search ${screen.source.name}...") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { vm.search(searchText) }),
                trailingIcon = {
                    TextButton(onClick = { vm.search(searchText) }) { Text("Go") }
                },
            )

            LazyRow(
                modifier = Modifier.padding(vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(listings, key = { it.id }) { listing ->
                    FilterChip(
                        selected = state.searchQuery.isBlank() && state.activeListing == listing.id,
                        onClick = {
                            searchText = ""
                            vm.switchListing(listing.id)
                        },
                        label = { Text(listing.name) },
                    )
                }
            }

            if (state.loadingCatalog && state.catalogItems.isEmpty()) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                }
            } else {
                LazyVerticalGrid(
                    columns = GridCells.Fixed(3),
                    contentPadding = PaddingValues(bottom = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    items(state.catalogItems, key = { it.key }) { item ->
                        MangaGridCard(item, vm) {
                            vm.openMangaDetails(screen.source, item)
                        }
                    }
                    if (state.hasNextPage) {
                        item {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .aspectRatio(0.7f),
                                contentAlignment = Alignment.Center,
                            ) {
                                if (state.loadingCatalog) {
                                    CircularProgressIndicator()
                                } else {
                                    Button(onClick = { vm.loadNextPage() }) {
                                        Text("More")
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun MangaGridCard(
    item: CatalogItem,
    vm: ManatanSampleViewModel,
    onClick: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(0.7f)
                .clip(RoundedCornerShape(8.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant),
            contentAlignment = Alignment.Center,
        ) {
            RemoteImage(item.cover, vm, modifier = Modifier.fillMaxSize())
        }
        Spacer(Modifier.height(4.dp))
        Text(
            item.title,
            style = MaterialTheme.typography.bodySmall,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MangaDetailsScreen(
    screen: SampleScreen.MangaDetails,
    state: SampleUiState,
    vm: ManatanSampleViewModel,
) {
    val item = state.detailedItem ?: screen.item

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(item.title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                navigationIcon = {
                    TextButton(onClick = { vm.navigateBack() }) { Text("Back") }
                },
            )
        },
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            contentPadding = PaddingValues(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            item {
                ErrorBanner(state.errorMessage)
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Box(
                        modifier = Modifier
                            .width(110.dp)
                            .aspectRatio(0.7f)
                            .clip(RoundedCornerShape(8.dp))
                            .background(MaterialTheme.colorScheme.surfaceVariant),
                    ) {
                        RemoteImage(item.cover, vm, modifier = Modifier.fillMaxSize())
                    }
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(item.title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                        if (item.authors.isNotEmpty()) {
                            Text(item.authors.joinToString(), style = MaterialTheme.typography.bodySmall)
                        }
                        if (item.tags.isNotEmpty()) {
                            Text(
                                item.tags.take(6).joinToString(" • "),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
                item.description?.takeIf { it.isNotBlank() }?.let { desc ->
                    Spacer(Modifier.height(8.dp))
                    Text(desc, style = MaterialTheme.typography.bodySmall)
                }
                Spacer(Modifier.height(8.dp))
                HorizontalDivider()
                Spacer(Modifier.height(8.dp))
                Text(
                    "Chapters (${state.chapters.size})",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
            }

            if (state.loadingDetails && state.chapters.isEmpty()) {
                item {
                    Box(modifier = Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator()
                    }
                }
            }

            items(state.chapters, key = { it.key }) { chapter ->
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { vm.openChapterReader(screen.source, item, chapter) }
                        .padding(vertical = 8.dp),
                ) {
                    Text(
                        chapter.title ?: "Chapter ${chapter.chapterNumber ?: ""}",
                        fontWeight = FontWeight.Medium,
                    )
                    if (chapter.scanlators.isNotEmpty()) {
                        Text(
                            chapter.scanlators.joinToString(),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                HorizontalDivider()
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ReaderScreen(
    screen: SampleScreen.Reader,
    state: SampleUiState,
    vm: ManatanSampleViewModel,
) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        screen.chapter.title ?: "Chapter ${screen.chapter.chapterNumber ?: ""}",
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
                navigationIcon = {
                    TextButton(onClick = { vm.navigateBack() }) { Text("Back") }
                },
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
        ) {
            ErrorBanner(state.errorMessage)
            if (state.loadingPages) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                }
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    itemsIndexed(state.pages) { idx, page ->
                        ReaderPageItem(screen.item, screen.chapter, page, idx, vm)
                    }
                }
            }
        }
    }
}

@Composable
private fun ReaderPageItem(
    item: CatalogItem,
    chapter: MangaChapter,
    page: MangaPage,
    index: Int,
    vm: ManatanSampleViewModel,
) {
    var bitmap by remember(page) { mutableStateOf<ImageBitmap?>(null) }
    LaunchedEffect(page) {
        bitmap = vm.loadPageBitmap(item, chapter, page)
    }
    val bmp = bitmap
    if (bmp != null) {
        Image(
            bitmap = bmp,
            contentDescription = "Page ${index + 1}",
            modifier = Modifier.fillMaxWidth(),
            contentScale = ContentScale.FillWidth,
        )
    } else {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(260.dp),
            contentAlignment = Alignment.Center,
        ) {
            CircularProgressIndicator()
        }
    }
}

@Composable
private fun RemoteImage(
    request: ImageRequest?,
    vm: ManatanSampleViewModel,
    modifier: Modifier = Modifier,
) {
    var bitmap by remember(request?.url) { mutableStateOf<ImageBitmap?>(null) }
    LaunchedEffect(request?.url) {
        if (request != null) {
            bitmap = vm.loadImage(request)
        }
    }
    val bmp = bitmap
    if (bmp != null) {
        Image(
            bitmap = bmp,
            contentDescription = null,
            modifier = modifier,
            contentScale = ContentScale.Crop,
        )
    }
}

@Composable
private fun ErrorBanner(message: String?) {
    if (message == null) return
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(12.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
    ) {
        Text(
            message,
            modifier = Modifier.padding(12.dp),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onErrorContainer,
        )
    }
}
