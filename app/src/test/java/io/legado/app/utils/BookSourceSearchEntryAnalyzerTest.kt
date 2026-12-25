package io.legado.app.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BookSourceSearchEntryAnalyzerTest {

    @Test
    fun `returns NotConfigured for blank searchUrl`() {
        val analysis = analyzeBookSourceSearchEntry(null, "https://api.example.com")
        assertEquals(BookSourceSearchResolution.NotConfigured, analysis.resolution)
        assertNull(analysis.identity)
    }

    @Test
    fun `resolves relative searchUrl against full baseUrl path`() {
        val analysis = analyzeBookSourceSearchEntry(
            value = "search?q={{key}}&p={{page}}",
            baseUrl = "https://api.example.com/books/",
        )
        assertEquals(BookSourceSearchResolution.Static, analysis.resolution)
        assertEquals("https://api.example.com/books/search?q={key}&p={page}", analysis.identity)
    }

    @Test
    fun `distinguishes request options fingerprint for POST vs GET`() {
        val getSearch = analyzeBookSourceSearchEntry(
            value = "https://api.example.com/search?q={{key}}",
            baseUrl = "https://api.example.com",
        )
        val postSearch = analyzeBookSourceSearchEntry(
            value = """https://api.example.com/search,{"method":"POST","body":"q={{key}}"}""",
            baseUrl = "https://api.example.com",
        )

        assertEquals(BookSourceSearchResolution.Static, getSearch.resolution)
        assertEquals(BookSourceSearchResolution.Static, postSearch.resolution)
        assertEquals("POST", postSearch.method)
        assertNotEquals(getSearch.optionsFingerprint, postSearch.optionsFingerprint)
    }

    @Test
    fun `marks embedded runtime scripts as Runtime`() {
        val jsSearch = analyzeBookSourceSearchEntry(
            value = "@js:java.ajax('https://api.example.com')",
            baseUrl = "https://api.example.com",
        )
        val embeddedSearch = analyzeBookSourceSearchEntry(
            value = "{{source.getKey()}}/search?q={{key}}",
            baseUrl = "https://api.example.com",
        )

        assertEquals(BookSourceSearchResolution.Runtime, jsSearch.resolution)
        assertEquals(BookSourceSearchResolution.Runtime, embeddedSearch.resolution)
        assertNull(jsSearch.identity)
    }

    @Test
    fun `expands simple baseUrl concatenation`() {
        val analysis = analyzeBookSourceSearchEntry(
            value = "baseUrl + '/search?kw=' + key",
            baseUrl = "https://api.example.com/",
        )
        assertEquals(BookSourceSearchResolution.Static, analysis.resolution)
        assertEquals("https://api.example.com/search?kw={key}", analysis.identity)
    }

    @Test
    fun `handles comma template parameters baseUrl placeholder case-insensitive js and canonical options hash`() {
        val commaTemplate = analyzeBookSourceSearchEntry(
            value = "https://api.example.com/search?a=1,{{key}}",
            baseUrl = "https://api.example.com",
        )
        assertEquals(BookSourceSearchResolution.Static, commaTemplate.resolution)
        assertEquals("https://api.example.com/search?a=1,{key}", commaTemplate.identity)

        val basePlaceholder = analyzeBookSourceSearchEntry(
            value = "{{baseUrl}}/search?q={{key}}",
            baseUrl = "https://api.example.com",
        )
        assertEquals(BookSourceSearchResolution.Static, basePlaceholder.resolution)
        assertEquals("{{baseUrl}}/search?q={key}", basePlaceholder.identity)

        val uppercaseJs = analyzeBookSourceSearchEntry(
            value = "@JS:source.getKey() + '/s'",
            baseUrl = "https://api.example.com",
        )
        assertEquals(BookSourceSearchResolution.Runtime, uppercaseJs.resolution)

        val optA = analyzeBookSourceSearchEntry(
            value = """https://api.example.com/s,{"method":"POST","body":"k={{key}}"}""",
            baseUrl = "https://api.example.com",
        )
        val optB = analyzeBookSourceSearchEntry(
            value = """https://api.example.com/s, {"body": "k={{key}}", "method": "POST"}""",
            baseUrl = "https://api.example.com",
        )
        assertEquals(optA.optionsFingerprint, optB.optionsFingerprint)
    }
}
