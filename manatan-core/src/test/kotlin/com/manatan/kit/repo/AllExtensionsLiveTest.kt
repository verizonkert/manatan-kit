package com.manatan.kit.repo

import com.manatan.kit.host.ManatanHostBridge
import com.manatan.kit.runtime.ManatanMangaSource
import com.manatan.kit.runtime.WasmtimeJniRuntime
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.io.File

class AllExtensionsLiveTest {

    @Test
    fun `probe all extensions in manga_min_json`() = runBlocking {
        assumeTrue(System.getProperty("manatan.test.all") == "true")

        val repoUrl = "https://raw.githubusercontent.com/Manatan-Community/extensions/main/manga.min.json"
        val client = ManatanRepoClient()
        val entries = client.fetchRepository(repoUrl)
        println("=== Found ${entries.size} extensions in manga.min.json ===")

        WasmtimeJniRuntime().use { runtime ->
            for (entry in entries) {
                val temp = File.createTempFile("manatan-probe-", ".manatan2")
                try {
                    val pkg = client.downloadAndValidate(repoUrl, entry, temp)
                    val srcDesc = pkg.manifest.sources.firstOrNull { it.lang == "en" }
                        ?: pkg.manifest.sources.first()
                    val bridge = ManatanHostBridge(pkg)
                    runtime.load(pkg, bridge).use { inst ->
                        val source = ManatanMangaSource(srcDesc, inst, bridge)
                        val pop = runCatching { source.getPopular(1) }
                        if (pop.isFailure) {
                            println("[FAIL popular] ${entry.name} (${srcDesc.id}): ${pop.exceptionOrNull()?.message}")
                        } else {
                            val items = pop.getOrThrow().entries
                            val first = items.firstOrNull()
                            if (first == null) {
                                println("[EMPTY popular] ${entry.name} (${srcDesc.id})")
                            } else {
                                val chaps = runCatching { source.getChapters(first) }
                                if (chaps.isFailure) {
                                    println(
                                        "[PARTIAL] ${entry.name} (${srcDesc.id}): popular=${items.size}, " +
                                            "chapters FAIL: ${chaps.exceptionOrNull()?.message}",
                                    )
                                } else {
                                    val chList = chaps.getOrThrow()
                                    val firstCh = chList.firstOrNull()
                                    val pages = if (firstCh != null) {
                                        runCatching { source.getPages(first, firstCh) }
                                    } else {
                                        Result.success(emptyList())
                                    }
                                    println(
                                        "[OK] ${entry.name} (${srcDesc.id}): popular=${items.size}, " +
                                            "chapters=${chList.size}, " +
                                            "pages=${pages.map { it.size }.getOrElse { "ERR: ${it.message}" }}",
                                    )
                                }
                            }
                        }
                    }
                } catch (e: Throwable) {
                    println("[ERROR] ${entry.name}: ${e.javaClass.simpleName}: ${e.message}")
                } finally {
                    temp.delete()
                }
            }
        }
    }
}
