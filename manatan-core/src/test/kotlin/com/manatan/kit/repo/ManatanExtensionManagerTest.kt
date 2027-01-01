package com.manatan.kit.repo

import com.manatan.kit.model.RepoExtensionEntry
import com.manatan.kit.runtime.LoadedExtensionInstance
import com.manatan.kit.model.ProcessedImage
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.InputStreamReader
import java.net.ServerSocket
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

private class LocalTestHttpServer(
    private val handler: (method: String, path: String, headers: Map<String, String>) -> HttpResp,
) : Closeable {
    data class HttpResp(
        val status: Int,
        val headers: Map<String, String> = emptyMap(),
        val body: ByteArray = ByteArray(0),
    )

    private val server = ServerSocket(0)
    private val pool = Executors.newCachedThreadPool()
    val baseUrl: String = "http://127.0.0.1:${server.localPort}"

    init {
        pool.submit {
            while (!server.isClosed) {
                val sock = runCatching { server.accept() }.getOrNull() ?: break
                pool.submit {
                    sock.use { s ->
                        val reader = BufferedReader(InputStreamReader(s.getInputStream()))
                        val requestLine = reader.readLine() ?: return@use
                        val parts = requestLine.split(" ")
                        val method = parts.getOrElse(0) { "GET" }
                        val path = parts.getOrElse(1) { "/" }
                        val reqHeaders = linkedMapOf<String, String>()
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (line.isEmpty()) break
                            val idx = line.indexOf(':')
                            if (idx > 0) {
                                reqHeaders[line.substring(0, idx).trim().lowercase()] =
                                    line.substring(idx + 1).trim()
                            }
                        }
                        val resp = handler(method, path, reqHeaders)
                        val out = s.getOutputStream()
                        val sb = StringBuilder()
                        sb.append("HTTP/1.1 ${resp.status} OK\r\n")
                        sb.append("Connection: close\r\n")
                        if (!resp.headers.keys.any { it.equals("Content-Length", ignoreCase = true) }) {
                            sb.append("Content-Length: ${resp.body.size}\r\n")
                        }
                        resp.headers.forEach { (k, v) -> sb.append("$k: $v\r\n") }
                        sb.append("\r\n")
                        out.write(sb.toString().toByteArray(Charsets.US_ASCII))
                        if (method != "HEAD" && resp.body.isNotEmpty()) {
                            out.write(resp.body)
                        }
                        out.flush()
                    }
                }
            }
        }
    }

    override fun close() {
        runCatching { server.close() }
        pool.shutdownNow()
    }
}

class ManatanExtensionManagerTest {

    private fun buildTestManatan2(
        id: String = "demo",
        version: String = "1.0.0",
        versionCode: Long = 1,
        extraWasmSalt: String = "",
    ): Pair<ByteArray, String> {
        val manifestJson = """
            {
              "schemaVersion": 2,
              "id": "$id",
              "name": "Demo",
              "version": "$version",
              "versionCode": $versionCode,
              "apiVersion": 2,
              "wasm": "extension.wasm",
              "contentType": "manga",
              "publisher": {
                "id": "org.demo",
                "publicKey": "${"0".repeat(64)}"
              },
              "sources": [
                {
                  "id": "$id",
                  "name": "Demo",
                  "lang": "en",
                  "contentType": "manga",
                  "contentRating": "safe"
                }
              ]
            }
        """.trimIndent()
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zip ->
            zip.putNextEntry(ZipEntry("manifest.json"))
            zip.write(manifestJson.toByteArray(Charsets.UTF_8))
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("extension.wasm"))
            zip.write("wasm-bytes-$versionCode-$extraWasmSalt".toByteArray(Charsets.UTF_8))
            zip.closeEntry()
        }
        val bytes = baos.toByteArray()
        return bytes to ManatanPackageValidator.sha256Hex(bytes)
    }

    private fun repoJsonEntry(
        id: String,
        version: String,
        versionCode: Long,
        sha256: String,
        packageUrl: String,
    ): String = """
        {
          "schemaVersion": 2,
          "pkgName": "manatan:$id",
          "id": "$id",
          "packageId": "$id",
          "name": "Demo",
          "versionName": "$version",
          "version": "$version",
          "versionCode": $versionCode,
          "contentType": "manga",
          "extensionType": "manatan2",
          "packageUrl": "$packageUrl",
          "sha256": "$sha256"
        }
    """.trimIndent()

    @Test
    fun `conditional repo caching forceRefresh and HEAD metadata fallback`(@TempDir tempDir: File) {
        val (pkgBytes, pkgSha) = buildTestManatan2("demo", "1.0.0", 1)
        val repoCalls = AtomicInteger(0)
        lateinit var baseUrl: String
        val server = LocalTestHttpServer { method, path, headers ->
            when (path) {
                "/index.json" -> {
                    repoCalls.incrementAndGet()
                    if (headers["if-none-match"] == "\"v1\"") {
                        LocalTestHttpServer.HttpResp(304)
                    } else {
                        val body = "[${repoJsonEntry("demo", "1.0.0", 1, pkgSha, "$baseUrl/demo.manatan2")}]"
                        LocalTestHttpServer.HttpResp(200, mapOf("ETag" to "\"v1\""), body.toByteArray())
                    }
                }
                "/demo.manatan2" -> {
                    if (method == "HEAD") {
                        LocalTestHttpServer.HttpResp(
                            200,
                            mapOf(
                                "ETag" to "\"b1\"",
                                "Last-Modified" to "Wed, 01 Jan 2027 00:00:00 GMT",
                                "Content-Length" to pkgBytes.size.toString(),
                            ),
                        )
                    } else {
                        LocalTestHttpServer.HttpResp(200, body = pkgBytes)
                    }
                }
                "/no-head.manatan2" -> LocalTestHttpServer.HttpResp(405)
                else -> LocalTestHttpServer.HttpResp(404)
            }
        }
        baseUrl = server.baseUrl
        server.use {
            val client = ManatanRepoClient(
                repoCacheDir = File(tempDir, "repo-cache"),
                downloadCacheDir = File(tempDir, "dl-cache"),
            )
            val first = client.fetchRepository("$baseUrl/index.json")
            assertEquals(1, first.size)

            val second = client.fetchRepository("$baseUrl/index.json")
            assertEquals(1, second.size)
            assertEquals(2, repoCalls.get())

            val forced = client.fetchRepository("$baseUrl/index.json", forceRefresh = true)
            assertEquals(1, forced.size)

            client.clearRepositoryCache()

            val head = client.headMetadata("$baseUrl/index.json", first.first())
            assertNotNull(head)
            assertEquals("\"b1\"", head?.eTag)

            val noHeadEntry = first.first().copy(packageUrl = "$baseUrl/no-head.manatan2")
            assertNull(client.headMetadata("$baseUrl/index.json", noHeadEntry))
        }
    }

    @Test
    fun `resumable Range 206 and 416 recovery with progress and checksum guard`(@TempDir tempDir: File) {
        val (pkgBytes, pkgSha) = buildTestManatan2("demo", "1.0.0", 1)
        val server = LocalTestHttpServer { _, path, headers ->
            if (path == "/demo.manatan2") {
                val range = headers["range"]
                if (range != null && range.startsWith("bytes=")) {
                    val start = range.removePrefix("bytes=").substringBefore('-').toInt()
                    if (start >= pkgBytes.size) {
                        LocalTestHttpServer.HttpResp(416)
                    } else {
                        val slice = pkgBytes.copyOfRange(start, pkgBytes.size)
                        LocalTestHttpServer.HttpResp(206, mapOf("ETag" to "\"etag-1\""), slice)
                    }
                } else {
                    LocalTestHttpServer.HttpResp(200, mapOf("ETag" to "\"etag-1\""), pkgBytes)
                }
            } else {
                LocalTestHttpServer.HttpResp(404)
            }
        }
        server.use {
            val baseUrl = server.baseUrl
            val client = ManatanRepoClient(downloadCacheDir = File(tempDir, "dl-cache"))

            val cachedTarget = File(tempDir, "dl-cache/demo/1/demo-1.manatan2")
            cachedTarget.parentFile.mkdirs()
            File(cachedTarget.parentFile, "${cachedTarget.name}.part").writeBytes(ByteArray(pkgBytes.size + 100))

            val progressCalls = AtomicInteger(0)
            client.downloadResumable("$baseUrl/demo.manatan2", cachedTarget, pkgSha) { _, _ ->
                progressCalls.incrementAndGet()
            }
            assertTrue(progressCalls.get() > 0)
            assertEquals(pkgSha, ManatanPackageValidator.sha256Hex(cachedTarget.readBytes()))

            assertThrows<PackageValidationException> {
                client.downloadResumable("$baseUrl/demo.manatan2", File(tempDir, "bad.manatan2"), "f".repeat(64))
            }
            assertFalse(File(tempDir, "bad.manatan2").exists())

            client.removeCachedItem("demo", keepVersion = 1L)
            assertTrue(cachedTarget.exists())
            client.clearDownloadCache()
            assertFalse(cachedTarget.exists())
        }
    }

    @Test
    fun `update detection multi-repo rollback eviction and batch updates`(@TempDir tempDir: File) = runBlocking {
        val (v1Bytes, v1Sha) = buildTestManatan2("demo", "1.0.0", 1, "a")
        val (v1RebuildBytes, v1RebuildSha) = buildTestManatan2("demo", "1.0.0", 1, "b")
        val (v2Bytes, v2Sha) = buildTestManatan2("demo", "2.0.0", 2, "c")

        lateinit var baseUrl: String
        val server = LocalTestHttpServer { _, path, _ ->
            when (path) {
                "/repo1.json" -> LocalTestHttpServer.HttpResp(
                    200,
                    body = "[${repoJsonEntry("demo", "1.0.0", 1, v1RebuildSha, "$baseUrl/v1r.manatan2")}]".toByteArray(),
                )
                "/repo2.json" -> LocalTestHttpServer.HttpResp(
                    200,
                    body = "[${repoJsonEntry("demo", "2.0.0", 2, v2Sha, "$baseUrl/v2.manatan2")}]".toByteArray(),
                )
                "/v1.manatan2" -> LocalTestHttpServer.HttpResp(200, body = v1Bytes)
                "/v1r.manatan2" -> LocalTestHttpServer.HttpResp(200, body = v1RebuildBytes)
                "/v2.manatan2" -> LocalTestHttpServer.HttpResp(200, body = v2Bytes)
                else -> LocalTestHttpServer.HttpResp(404)
            }
        }
        baseUrl = server.baseUrl
        server.use {
            val extDir = File(tempDir, "extensions")
            val manager = ManatanExtensionManager(
                extensionsDir = extDir,
                repoClient = ManatanRepoClient(downloadCacheDir = File(tempDir, "dl-cache")),
            )

            val v1Entry = RepoExtensionEntry(
                pkgName = "manatan:demo",
                id = "demo",
                packageId = "demo",
                name = "Demo",
                versionName = "1.0.0",
                versionCode = 1,
                contentType = "manga",
                extensionType = "manatan2",
                packageUrl = "$baseUrl/v1.manatan2",
                sha256 = v1Sha,
            )
            val instV1 = manager.install("$baseUrl/repo1.json", v1Entry, verifySignature = false)
            assertEquals(1L, instV1.versionCode)

            val instanceClosed = AtomicBoolean(false)
            manager.registerActiveInstance(
                "demo",
                object : LoadedExtensionInstance {
                    override fun init() {}
                    override fun callGuest(exportName: String, sourceId: String, requestJson: String) = "{}"
                    override fun dispatch(sourceId: String, operation: String, requestJson: String) = "{}"
                    override fun processPageBytes(
                        sourceId: String,
                        contextJson: String,
                        bytes: ByteArray,
                        mimeType: String?,
                    ): ProcessedImage? = null
                    override fun close() { instanceClosed.set(true) }
                },
            )

            val rebuildCheck = manager.checkUpdates("$baseUrl/repo1.json")
            assertEquals(1, rebuildCheck.badgeCount)
            assertTrue(rebuildCheck.updates.single().isRebuild)

            val multiCheck = manager.checkUpdates(listOf("$baseUrl/repo1.json", "$baseUrl/repo2.json"))
            assertEquals(1, multiCheck.badgeCount)
            assertEquals(2L, multiCheck.updates.single().newVersionCode)
            assertTrue(multiCheck.updates.single().isBreakingChange)

            val skipped = manager.updateAll(
                listOf("$baseUrl/repo1.json", "$baseUrl/repo2.json"),
                includeBreaking = false,
                verifySignature = false,
            )
            assertTrue(skipped.isEmpty())

            val applied = manager.updateAll(
                listOf("$baseUrl/repo1.json", "$baseUrl/repo2.json"),
                includeBreaking = true,
                verifySignature = false,
            )
            assertEquals(1, applied.size)
            assertTrue(applied.single() is BatchResult.Success)
            assertTrue(instanceClosed.get())
            assertTrue(manager.hasPreviousVersion("demo"))

            val rolledBack = manager.rollback("demo", verifySignature = false)
            assertEquals(1L, rolledBack.versionCode)
            val rolledForward = manager.rollback("demo", targetVersionCode = 2L, verifySignature = false)
            assertEquals(2L, rolledForward.versionCode)

            manager.uninstall("demo")
            assertFalse(manager.hasPreviousVersion("demo"))
            assertTrue(manager.scanInstalled().isEmpty())
        }
    }
}
