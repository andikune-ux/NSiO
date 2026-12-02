package com.example.data.plugin

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RepositoryCatalogPolicyTest {

    @Test
    fun normalizesEquivalentRepositoryUrls() {
        assertEquals(
            "https://example.com/repo.json",
            RepositoryCatalogPolicy.normalizeUrl("  HTTPS://Example.COM/repo.json/  ")
        )
        assertEquals(
            "https://example.com/repo.json",
            RepositoryCatalogPolicy.normalizeUrl("https://example.com:443/repo.json")
        )
        assertNull(RepositoryCatalogPolicy.normalizeUrl("ftp://example.com/repo.json"))
        assertNull(RepositoryCatalogPolicy.normalizeUrl("example.com/repo.json"))
        assertNull(RepositoryCatalogPolicy.normalizeUrl("https://"))
    }

    @Test
    fun parsesAndDeduplicatesCatalog() {
        val document = RepositoryCatalogPolicy.parseCatalog(
            """
            {
              "version": 3,
              "repositories": [
                {"name": "One", "url": "https://example.com/repo.json"},
                {"name": "Duplicate", "url": "https://example.com/repo.json/"},
                {"name": "", "url": "http://insecure.example.com/repo.json"},
                {"name": "Two", "url": "https://two.example.com/repo.json"}
              ]
            }
            """.trimIndent()
        )
        assertEquals(3, document?.version)
        assertEquals(2, document?.repositories?.size)
        assertEquals("One", document?.repositories?.first()?.name)
    }

    @Test
    fun rejectsDocumentWithoutUsableRepositories() {
        assertNull(RepositoryCatalogPolicy.parseCatalog("{}"))
        assertNull(RepositoryCatalogPolicy.parseCatalog("[]"))
        assertNull(
            RepositoryCatalogPolicy.parseCatalog(
                """{"repositories":[{"name":"Bad","url":"ftp://example.com"}]}"""
            )
        )
    }

    @Test
    fun mergeKeepsUserRepositoriesAndOrdering() {
        val custom = item("Custom", "https://custom.example.com/repo.json", builtIn = false)
        val retainedBuiltIn = item("Old Built-in", "https://old.example.com/repo.json", builtIn = true)
        val retiredBuiltIn = item("Retired", "https://retired.example.com/repo.json", builtIn = true)

        val merged = RepositoryCatalogPolicy.merge(
            existing = listOf(custom, retainedBuiltIn, retiredBuiltIn),
            recommended = listOf(
                RecommendedRepository("Official", "Official repo", "https://official.example.com/repo.json"),
                RecommendedRepository("Old Built-in", "Updated", "https://old.example.com/repo.json")
            ),
            keepBuiltIn = { it.name == "Retired" }
        )

        assertEquals(
            listOf(
                "Official",
                "Old Built-in",
                "Custom",
                "Retired"
            ),
            merged.map { it.name }
        )
        assertTrue(merged.first().isBuiltIn)
        assertFalse(merged.first { it.name == "Custom" }.isBuiltIn)
        assertEquals(
            "https://official.example.com/repo.json",
            merged.first().sourceUrl
        )
        assertEquals(
            "https://official.example.com/repo.json",
            merged.first().pluginLists.single()
        )
    }

    @Test
    fun mergeDropsRetiredBuiltInWithoutInstalledPlugins() {
        val retired = item("Retired", "https://retired.example.com/repo.json", builtIn = true)
        val merged = RepositoryCatalogPolicy.merge(
            existing = listOf(retired),
            recommended = listOf(
                RecommendedRepository("Official", "Official", "https://official.example.com/repo.json")
            ),
            keepBuiltIn = { false }
        )
        assertEquals(listOf("Official"), merged.map { it.name })
    }

    @Test
    fun mergeKeepsLastKnownGoodPluginSnapshot() {
        val existing = RepositoryCatalogItem(
            name = "Old Name",
            description = "Old",
            manifestVersion = 1,
            pluginLists = listOf("https://official.example.com/plugins.json"),
            sourceUrl = "https://official.example.com/repo.json",
            plugins = listOf("provider-a"),
            isBuiltIn = true
        )
        val merged = RepositoryCatalogPolicy.merge(
            existing = listOf(existing),
            recommended = listOf(
                RecommendedRepository("New Name", "New", "https://official.example.com/repo.json")
            ),
            keepBuiltIn = { false }
        )
        assertEquals(1, merged.size)
        assertEquals("New Name", merged.single().name)
        assertEquals(listOf("provider-a"), merged.single().plugins)
        assertEquals(listOf("https://official.example.com/plugins.json"), merged.single().pluginLists)
    }

    @Test
    fun refreshBecomesStaleAfterOneHour() {
        val now = 10_000_000L
        assertTrue(RepositoryCatalogPolicy.isStale(0L, now, 3_600_000L))
        assertTrue(RepositoryCatalogPolicy.isStale(now - 3_600_000L, now, 3_600_000L))
        assertFalse(RepositoryCatalogPolicy.isStale(now - 3_599_999L, now, 3_600_000L))
        assertTrue(RepositoryCatalogPolicy.isStale(now + 1L, now, 3_600_000L))
    }

    private fun item(
        name: String,
        url: String,
        builtIn: Boolean
    ) = RepositoryCatalogItem<String>(
        name = name,
        description = "",
        manifestVersion = 1,
        pluginLists = listOf(url),
        sourceUrl = url,
        plugins = emptyList(),
        isBuiltIn = builtIn
    )
}
