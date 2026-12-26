package com.manatan.kit.host

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class PersistentStoresTest {

    @Test
    fun `file key value store persists across instances`(@TempDir tempDir: File) {
        val store1 = FileKeyValueStore(tempDir)
        store1.set("ext:prefs", "quality", "\"high\"")
        assertEquals("\"high\"", store1.get("ext:prefs", "quality"))

        val store2 = FileKeyValueStore(tempDir)
        assertEquals("\"high\"", store2.get("ext:prefs", "quality"))
        assertEquals(listOf("quality" to "\"high\""), store2.listEntries("ext:prefs"))

        store2.delete("ext:prefs", "quality")
        assertNull(FileKeyValueStore(tempDir).get("ext:prefs", "quality"))
    }

    @Test
    fun `file cookie store persists and filters expired cookies`(@TempDir tempDir: File) {
        val cookieFile = File(tempDir, "cookies.json")
        val jar1 = FileCookieStore(cookieFile)
        val futureEpoch = (System.currentTimeMillis() / 1000L) + 3600L
        jar1.set(
            "https://example.com/login",
            listOf(
                HostCookie(name = "session", value = "abc123", domain = "example.com", expiresAt = futureEpoch),
                HostCookie(name = "expired", value = "old", domain = "example.com", expiresAt = 1L),
            ),
        )

        val jar2 = FileCookieStore(cookieFile)
        val snap = jar2.get("https://cdn.example.com/img.png")
        assertEquals("session=abc123", snap.header)
        assertEquals(1, snap.cookies.size)
    }
}
