package com.manatan.kit.repo

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

class ManatanRepoIntegrationTest {

    companion object {
        private const val REPO_URL =
            "https://raw.githubusercontent.com/Manatan-Community/extensions/main/manga.min.json"
    }

    @Test
    fun `parses live Manatan manga repo and validates Ed25519 signed manatan2 package`() {
        val client = ManatanRepoClient()
        val entries = client.fetchRepository(REPO_URL)
        assertTrue(entries.isNotEmpty(), "Expected at least one manatan2 entry in manga.min.json")

        val hitomi = entries.firstOrNull { it.id == "hitomi" || it.packageId == "hitomi" }
            ?: entries.first()
        assertEquals(2, hitomi.schemaVersion)
        assertEquals("manga", hitomi.contentType)
        assertFalse(hitomi.sha256.isNullOrBlank())

        val tempPkg = File.createTempFile("manatan-test-", ".manatan2")
        try {
            val validated = client.downloadAndValidate(
                indexUrl = REPO_URL,
                entry = hitomi,
                destinationFile = tempPkg,
                requireSha256 = true,
                verifySignature = true,
            )
            assertEquals(2, validated.manifest.schemaVersion)
            assertEquals(2, validated.manifest.apiVersion)
            assertTrue(validated.wasmBytes.isNotEmpty())
            assertTrue(validated.manifest.sources.isNotEmpty())
        } finally {
            tempPkg.delete()
        }
    }
}
