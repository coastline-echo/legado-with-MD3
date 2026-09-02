package io.legado.app.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BookSourceUrlNormalizerTest {
    @Test fun normalizesHostMarkerAndTrailingSlash() {
        val identity = normalizeBookSourceUrl(" \u0000 HTTP://API.Example.com/##@曦灵 \n")
        assertEquals("http://api.example.com", identity?.normalizedUrl)
        assertEquals("api.example.com", identity?.host)
    }

    @Test fun identityIgnoresPathQueryAndFragment() {
        assertEquals("http://example.com", normalizeBookSourceUrl("http://example.com/path?a=/#fragment")?.normalizedUrl)
        assertNotEquals(
            normalizeBookSourceUrl("http://example.com/path?a=1"),
            normalizeBookSourceUrl("https://example.com/path?a=1")
        )
        assertNotEquals(
            normalizeBookSourceUrl("http://example.com:80/path"),
            normalizeBookSourceUrl("http://example.com:81/path")
        )
        assertEquals(
            normalizeBookSourceUrl("http://user:pass@example.com/a"),
            normalizeBookSourceUrl("http://example.com/b"),
        )
    }

    @Test fun invalidAndEmptyUrlsReturnNull() {
        assertNull(normalizeBookSourceUrl(""))
        assertNull(normalizeBookSourceUrl("not a url"))
        assertNull(normalizeBookSourceUrl("小说站A"))
        assertNull(normalizeBookSourceUrl("https?://api.example.com/(?!.*newsearch)."))
    }

    @Test fun acceptsCustomSourceKeysWithoutUrlNormalization() {
        assertTrue(isCustomBookSourceKey("my-source-001"))
        assertTrue(isCustomBookSourceKey("DQuestQBall#001"))
        assertNull(normalizeBookSourceUrl("my-source-001"))
        assertNull(normalizeBookSourceUrl("DQuestQBall#001"))
        assertFalse(isCustomBookSourceKey("https?://example.com/.*"))
    }

    @Test fun usesNormalizedUrlForUrlDuplicateKeyAndRawValueForNameKey() {
        assertEquals(
            "https://api.example.com",
            bookSourceImportDuplicateKey(" HTTPS://API.Example.com/search/##已校验"),
        )
        assertEquals("小说站A", bookSourceImportDuplicateKey("小说站A"))
        assertNotEquals(
            bookSourceImportDuplicateKey("http://api.example.com/search"),
            bookSourceImportDuplicateKey("https://api.example.com/search"),
        )
        assertNotEquals(
            bookSourceImportDuplicateKey("https://api.example.com:8443/search"),
            bookSourceImportDuplicateKey("https://api.example.com/search"),
        )
        assertEquals(
            bookSourceImportDuplicateKey("https://api.example.com/search?a=1"),
            bookSourceImportDuplicateKey("https://api.example.com/search?a=2"),
        )
    }

    @Test fun identifiesInvalidImportPatterns() {
        assertTrue(isInvalidBookSourceImportPattern("https?://api.example.com"))
        assertTrue(isInvalidBookSourceImportPattern("https://api.example.com/(?!.*newsearch)"))
        assertFalse(isInvalidBookSourceImportPattern("https://api.example.com/search"))
    }

    @Test fun normalizesIpv6WithoutTreatingColonsAsPortSeparators() {
        assertEquals(
            "https://[2001:db8::1]",
            normalizeBookSourceUrl("https://[2001:DB8::1]/search")?.normalizedUrl,
        )
        assertEquals("2001:db8::1", normalizeBookSourceUrl("https://[2001:DB8::1]/search")?.host)
    }

    @Test fun stripsBookSourceAnnotations() {
        assertEquals("https://www.txtduo.net", normalizeBookSourceUrl("https://www.txtduo.net/##Rosiapng")?.normalizedUrl)
        assertEquals("https://m.kanman.com", normalizeBookSourceUrl("https://m.kanman.com已校验")?.normalizedUrl)
        assertEquals("https://api-bc.wtzw.com", normalizeBookSourceUrl("https://api-bc.wtzw.com＃妍希")?.normalizedUrl)
    }

    @Test fun acceptsLegacyBookSourceAddressesForImport() {
        assertEquals("https://novel.html5.qq.com", normalizeBookSourceUrl("novel.html5.qq.com")?.normalizedUrl)
        assertEquals(
            "http://m.gulongbbs.com",
            normalizeBookSourceUrl("http://m.gulongbbs.com/wuxia/")?.normalizedUrl
        )
        assertEquals("http://m.zhangyue.com", normalizeBookSourceUrl("http://m.zhangyue.com")?.normalizedUrl)
        assertEquals(
            "https://网易云音乐.luoyacheng.ip-ddns.com",
            normalizeBookSourceUrl("https://\n网易云音乐.luoyacheng.ip-ddns.com")?.normalizedUrl
        )
    }

    @Test fun classifiesConflictByFullHostName() {
        val local = listOf("http://api.example.com/")
        assertEquals(BookSourceUrlConflict.Normalized, classifyBookSourceUrlConflict("http://api.example.com", local))
        assertEquals(BookSourceUrlConflict.Normalized, classifyBookSourceUrlConflict("http://api.example.com/books", local))
        assertEquals(BookSourceUrlConflict.None, classifyBookSourceUrlConflict("http://www.example.com", local))
    }

    @Test fun resolvesRelativeSearchAgainstFullBookSourcePath() {
        assertEquals(
            "https://example.com/books/search?kw={key}",
            normalizeSearchUrlHint("search?kw={{key}}", "https://example.com/books/")
        )
    }

    @Test fun ignoresEmbeddedJsSearchTemplates() {
        val dynamic = "{{url=source.getKey(); cookie.removeCookie(url) java.ajax(url).match(/search.*action=\"(.+?)\"/)[1]}}?searchkey={{key}}"
        assertNull(normalizeSearchUrlHint(dynamic, "http://www.xs55.org"))
    }

    @Test fun classifiesCustomKeysByExactMatchOnly() {
        assertEquals(
            BookSourceUrlConflict.None,
            classifyBookSourceUrlConflict("my-source", listOf("other-source")),
        )
        assertEquals(
            BookSourceUrlConflict.Exact,
            classifyBookSourceUrlConflict("my-source", listOf("my-source")),
        )
    }
}
