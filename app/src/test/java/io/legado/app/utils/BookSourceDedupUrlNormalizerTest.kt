package io.legado.app.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BookSourceDedupUrlNormalizerTest {
    @Test
    fun `markers fragments and trailing slash are ignored`() {
        val first = normalizeBookSourceDedupUrl("example.com/##@曦灵")
        val second = normalizeBookSourceDedupUrl("example.com/#")
        val third = normalizeBookSourceDedupUrl("example.com/")

        assertEquals(first, second)
        assertEquals(second, third)
        assertEquals("https://example.com:443", first?.normalizedUrl)
    }

    @Test
    fun `path protocol and non default port participate`() {
        assertNotEquals(
            normalizeBookSourceDedupUrl("https://example.com/a"),
            normalizeBookSourceDedupUrl("https://example.com/b"),
        )
        assertNotEquals(
            normalizeBookSourceDedupUrl("http://example.com/a"),
            normalizeBookSourceDedupUrl("https://example.com/a"),
        )
        assertNotEquals(
            normalizeBookSourceDedupUrl("https://example.com/a"),
            normalizeBookSourceDedupUrl("https://example.com:8443/a"),
        )
        assertEquals(
            normalizeBookSourceDedupUrl("https://example.com/a"),
            normalizeBookSourceDedupUrl("https://EXAMPLE.COM:443/a/"),
        )
    }

    @Test
    fun `path casing and encoded path remain significant`() {
        assertNotEquals(
            normalizeBookSourceDedupUrl("https://example.com/api"),
            normalizeBookSourceDedupUrl("https://example.com/API"),
        )
        assertNotEquals(
            normalizeBookSourceDedupUrl("https://example.com/%2F"),
            normalizeBookSourceDedupUrl("https://example.com//"),
        )
    }

    @Test
    fun `userinfo query and fragment do not affect base identity`() {
        assertEquals(
            normalizeBookSourceDedupUrl("https://user:pass@example.com/api?token=1#fragment"),
            normalizeBookSourceDedupUrl("https://example.com/api?token=2"),
        )
    }

    @Test
    fun `custom keys and invalid patterns are excluded`() {
        assertNull(normalizeBookSourceDedupUrl("my-source-001"))
        assertNull(normalizeBookSourceDedupUrl("https?://example.com/(?!.*new)"))
    }
}
