package com.manatan.kit.host

import com.manatan.kit.model.NetworkPermissions
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class NetworkPermissionCheckerTest {

    @Test
    fun `dns label aware wildcard matches single subdomain only`() {
        val perms = NetworkPermissions(allow = listOf("https://*.gold-usergeneratedcontent.net", "https://hitomi.la"))

        assertTrue(NetworkPermissionChecker.isUrlAllowed("https://hitomi.la/index.html", perms))
        assertTrue(NetworkPermissionChecker.isUrlAllowed("https://a.gold-usergeneratedcontent.net/img.webp", perms))

        // Must NOT match apex, nested subdomains, or suffix attacks
        assertFalse(NetworkPermissionChecker.isUrlAllowed("https://gold-usergeneratedcontent.net/img.webp", perms))
        assertFalse(NetworkPermissionChecker.isUrlAllowed("https://a.b.gold-usergeneratedcontent.net/img.webp", perms))
        assertFalse(NetworkPermissionChecker.isUrlAllowed("https://evilhitomi.la/", perms))
        assertFalse(NetworkPermissionChecker.isUrlAllowed("http://hitomi.la/", perms))
    }

    @Test
    fun `cookieUrl must share origin with requestUrl`() {
        val perms = NetworkPermissions(allow = listOf("https://example.com", "https://cdn.example.com"))

        NetworkPermissionChecker.requireCookieUrlAllowed(
            requestUrl = "https://example.com/api",
            cookieUrl = "https://example.com/login",
            permissions = perms,
        )

        assertThrows<SecurityException> {
            NetworkPermissionChecker.requireCookieUrlAllowed(
                requestUrl = "https://cdn.example.com/image.png",
                cookieUrl = "https://example.com/login",
                permissions = perms,
            )
        }
    }
}
