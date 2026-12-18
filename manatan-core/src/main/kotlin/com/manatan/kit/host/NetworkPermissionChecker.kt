package com.manatan.kit.host

import com.manatan.kit.model.NetworkPermissions
import java.net.URI

/**
 * Enforces Manatan v2 `permissions.network.allow` rules with DNS-label aware
 * wildcard matching and same-origin `cookieUrl` validation.
 */
object NetworkPermissionChecker {

    fun isUrlAllowed(url: String, permissions: NetworkPermissions): Boolean {
        val uri = parseHttpUri(url) ?: return false
        val scheme = uri.scheme.lowercase()
        val host = uri.host.lowercase()
        val port = effectivePort(uri)

        return permissions.allow.any { pattern ->
            matchesPattern(scheme, host, port, pattern.trim())
        }
    }

    fun isSameOrigin(urlA: String, urlB: String): Boolean {
        val a = parseHttpUri(urlA) ?: return false
        val b = parseHttpUri(urlB) ?: return false
        return a.scheme.equals(b.scheme, ignoreCase = true) &&
            a.host.equals(b.host, ignoreCase = true) &&
            effectivePort(a) == effectivePort(b)
    }

    fun requireAllowed(url: String, permissions: NetworkPermissions, context: String = "request") {
        if (!isUrlAllowed(url, permissions)) {
            throw SecurityException("Network $context URL not permitted by manifest: $url")
        }
    }

    fun requireCookieUrlAllowed(
        requestUrl: String,
        cookieUrl: String,
        permissions: NetworkPermissions,
    ) {
        requireAllowed(cookieUrl, permissions, "cookieUrl")
        if (!isSameOrigin(requestUrl, cookieUrl)) {
            throw SecurityException(
                "cookieUrl ($cookieUrl) must have the same origin as requestUrl ($requestUrl)",
            )
        }
    }

    private fun matchesPattern(
        scheme: String,
        host: String,
        port: Int,
        pattern: String,
    ): Boolean {
        if (pattern == "*") return true
        val parsed = runCatching { URI(pattern) }.getOrNull() ?: return false
        val patScheme = parsed.scheme?.lowercase() ?: return false
        if (patScheme != scheme) return false

        val patAuthority = parsed.rawAuthority?.lowercase() ?: return false
        val (patHost, patPort) = splitHostPort(patAuthority)
        if (patPort != null && patPort != port) return false

        return matchesHost(host, patHost)
    }

    private fun matchesHost(host: String, patternHost: String): Boolean {
        if (patternHost == host) return true
        if (patternHost.startsWith("*.")) {
            val base = patternHost.removePrefix("*.")
            if (!host.endsWith(".$base")) return false
            val prefix = host.removeSuffix(".$base")
            // Exactly one non-empty DNS label; never apex or nested subdomain
            return prefix.isNotEmpty() && !prefix.contains('.')
        }
        return false
    }

    private fun splitHostPort(authority: String): Pair<String, Int?> {
        val atIdx = authority.lastIndexOf('@')
        val hostPort = if (atIdx >= 0) authority.substring(atIdx + 1) else authority
        val colonIdx = hostPort.lastIndexOf(':')
        return if (colonIdx > 0 && !hostPort.endsWith(']')) {
            val h = hostPort.substring(0, colonIdx)
            val p = hostPort.substring(colonIdx + 1).toIntOrNull()
            h to p
        } else {
            hostPort to null
        }
    }

    private fun parseHttpUri(raw: String): URI? {
        val uri = runCatching { URI(raw) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase() ?: return null
        if (scheme != "http" && scheme != "https") return null
        if (uri.host.isNullOrBlank()) return null
        return uri
    }

    private fun effectivePort(uri: URI): Int = when {
        uri.port > 0 -> uri.port
        uri.scheme.equals("https", ignoreCase = true) -> 443
        else -> 80
    }
}
