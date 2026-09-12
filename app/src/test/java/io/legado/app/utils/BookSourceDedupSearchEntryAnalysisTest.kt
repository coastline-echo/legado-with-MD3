package io.legado.app.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BookSourceDedupSearchEntryAnalysisTest {
    @Test
    fun `empty search is not configured`() {
        assertEquals(
            BookSourceDedupSearchResolution.NotConfigured,
            analyzeBookSourceDedupSearchEntry("  ", "https://example.com").resolution,
        )
    }

    @Test
    fun `runtime expression never becomes static identity`() {
        val result = analyzeBookSourceDedupSearchEntry("{{source.getKey()}}", "https://example.com")
        assertEquals(BookSourceDedupSearchResolution.Runtime, result.resolution)
        assertNull(result.identity)
    }

    @Test
    fun `relative static entry resolves against full source url`() {
        val result = analyzeBookSourceDedupSearchEntry("/search?q={{key}}", "https://example.com/api")
        assertEquals(BookSourceDedupSearchResolution.Static, result.resolution)
        assertEquals("https://example.com/search?q={key}", result.identity)
    }

    @Test
    fun `url options are fingerprinted for future comparison`() {
        val result = analyzeBookSourceDedupSearchEntry(
            "https://example.com/search,{'method':'POST','body':'x={{key}}','headers':{'X-Test':'1'},'charset':'utf-8'}",
            "https://example.com",
        )
        assertNotNull(result.optionsFingerprint)
        assertEquals("POST", result.method)
        assertNotNull(result.bodyFingerprint)
        assertNotNull(result.headersFingerprint)
        assertEquals("UTF-8", result.charset)
    }

    @Test
    fun `different url options produce different fingerprints`() {
        val first = analyzeBookSourceDedupSearchEntry(
            "https://example.com/search,{'method':'GET'}",
            "https://example.com",
        )
        val second = analyzeBookSourceDedupSearchEntry(
            "https://example.com/search,{'method':'POST'}",
            "https://example.com",
        )
        assertNotNull(first.optionsFingerprint)
        assertNotNull(second.optionsFingerprint)
        assertNotEquals(first.optionsFingerprint, second.optionsFingerprint)
    }
}
