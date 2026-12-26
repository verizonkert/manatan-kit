package com.manatan.kit.host

import com.manatan.kit.model.ManatanJson
import kotlinx.serialization.encodeToString
import java.io.File
import java.net.URI
import java.util.concurrent.ConcurrentHashMap

/**
 * File-backed [KeyValueStore] that persists each namespace as a JSON file inside [rootDir].
 * Suitable for Android (`File(context.filesDir, "manatan_store")`) and desktop JVM hosts.
 */
class FileKeyValueStore(
    private val rootDir: File,
) : KeyValueStore {
    private val cache = ConcurrentHashMap<String, ConcurrentHashMap<String, String>>()
    private val lock = Any()

    init {
        rootDir.mkdirs()
    }

    override fun get(namespace: String, key: String): String? = loadNamespace(namespace)[key]

    override fun set(namespace: String, key: String, valueJson: String) {
        synchronized(lock) {
            val map = loadNamespace(namespace)
            map[key] = valueJson
            flushNamespace(namespace, map)
        }
    }

    override fun delete(namespace: String, key: String) {
        synchronized(lock) {
            val map = loadNamespace(namespace)
            if (map.remove(key) != null) {
                flushNamespace(namespace, map)
            }
        }
    }

    override fun listEntries(namespace: String): List<Pair<String, String>> =
        loadNamespace(namespace).entries.map { it.key to it.value }

    private fun loadNamespace(namespace: String): ConcurrentHashMap<String, String> =
        cache.getOrPut(namespace) {
            val file = namespaceFile(namespace)
            val loaded = if (file.isFile) {
                runCatching {
                    ManatanJson.decodeFromString<Map<String, String>>(file.readText())
                }.getOrDefault(emptyMap())
            } else {
                emptyMap()
            }
            ConcurrentHashMap(loaded)
        }

    private fun flushNamespace(namespace: String, map: Map<String, String>) {
        rootDir.mkdirs()
        val target = namespaceFile(namespace)
        val tmp = File(rootDir, "${target.name}.tmp")
        tmp.writeText(ManatanJson.encodeToString(map))
        if (!tmp.renameTo(target)) {
            target.writeText(tmp.readText())
            tmp.delete()
        }
    }

    private fun namespaceFile(namespace: String): File {
        val safe = namespace.replace(Regex("[^a-zA-Z0-9._-]"), "_")
        return File(rootDir, "$safe.json")
    }
}

/**
 * File-backed [CookieStore] that persists domain-scoped cookies as JSON in [storageFile].
 * Suitable for Android (`File(context.filesDir, "manatan_cookies.json")`) and desktop JVM hosts.
 */
class FileCookieStore(
    private val storageFile: File,
) : CookieStore {
    private val jar = ConcurrentHashMap<String, MutableList<HostCookie>>()
    private val lock = Any()

    init {
        storageFile.parentFile?.mkdirs()
        if (storageFile.isFile) {
            val loaded = runCatching {
                ManatanJson.decodeFromString<Map<String, List<HostCookie>>>(storageFile.readText())
            }.getOrDefault(emptyMap())
            loaded.forEach { (domain, cookies) ->
                jar[domain] = cookies.toMutableList()
            }
        }
    }

    override fun get(url: String): HostCookieSnapshot {
        val host = runCatching { URI(url).host?.lowercase() }.getOrNull()
            ?: return HostCookieSnapshot()
        val nowSeconds = System.currentTimeMillis() / 1000L
        val matching = synchronized(lock) {
            jar.entries
                .filter { (domain, _) -> host == domain || host.endsWith(".$domain") }
                .flatMap { it.value }
                .filter { cookie -> cookie.expiresAt == null || cookie.expiresAt > nowSeconds }
        }
        val header = if (matching.isEmpty()) {
            null
        } else {
            matching.joinToString("; ") { "${it.name}=${it.value}" }
        }
        return HostCookieSnapshot(header = header, cookies = matching)
    }

    override fun set(url: String, cookies: List<HostCookie>) {
        val fallbackDomain = runCatching { URI(url).host?.lowercase() }.getOrNull() ?: ""
        synchronized(lock) {
            for (cookie in cookies) {
                val domain = cookie.domain.ifBlank { fallbackDomain }.lowercase().removePrefix(".")
                val list = jar.computeIfAbsent(domain) { mutableListOf() }
                list.removeAll { it.name == cookie.name && it.path == cookie.path }
                list.add(cookie)
            }
            flush()
        }
    }

    private fun flush() {
        storageFile.parentFile?.mkdirs()
        val tmp = File(storageFile.parentFile, "${storageFile.name}.tmp")
        val snapshot = jar.mapValues { it.value.toList() }
        tmp.writeText(ManatanJson.encodeToString(snapshot))
        if (!tmp.renameTo(storageFile)) {
            storageFile.writeText(tmp.readText())
            tmp.delete()
        }
    }
}
