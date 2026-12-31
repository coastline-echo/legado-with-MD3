package io.legado.app.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BookSourceIdentityNormalizerTest {

    @Test
    fun `acceptance 1 trailing slash casing and book source annotation merge to same canonical`() {
        val base = normalizeBookSourceIdentity("https://api.example.com")
        val trailingSlash = normalizeBookSourceIdentity("https://api.example.com/")
        val upperScheme = normalizeBookSourceIdentity("HTTPS://api.example.com")
        val annotated = normalizeBookSourceIdentity("https://api.example.com##@标注")
        val defaultPort = normalizeBookSourceIdentity("https://api.example.com:443/")

        assertNotNull(base)
        assertEquals("https://api.example.com", base?.canonicalUrl)
        assertEquals(base, trailingSlash)
        assertEquals(base, upperScheme)
        assertEquals(base, annotated)
        assertEquals(base, defaultPort)
    }

    @Test
    fun `acceptance 1 distinguishes scheme port path and query parameters`() {
        val httpsBase = normalizeBookSourceIdentity("https://api.example.com")
        val httpBase = normalizeBookSourceIdentity("http://api.example.com")
        val port8443 = normalizeBookSourceIdentity("https://api.example.com:8443")
        val path = normalizeBookSourceIdentity("https://api.example.com/path")
        val query1 = normalizeBookSourceIdentity("https://api.example.com/path?a=1")
        val query2 = normalizeBookSourceIdentity("https://api.example.com/path?a=2")

        assertNotEquals(httpsBase, httpBase)
        assertNotEquals(httpsBase, port8443)
        assertNotEquals(httpsBase, path)
        assertNotEquals(path, query1)
        assertNotEquals(query1, query2)
        assertEquals("https://api.example.com/path?a=1", query1?.canonicalUrl)
        assertEquals("https://api.example.com/path?a=2", query2?.canonicalUrl)
    }

    @Test
    fun `acceptance 1 does not merge different subdomains`() {
        val www = normalizeBookSourceIdentity("www.example.com")
        val api = normalizeBookSourceIdentity("api.example.com")

        assertNotNull(www)
        assertNotNull(api)
        assertNotEquals(www?.canonicalUrl, api?.canonicalUrl)
        assertNotEquals(www?.host, api?.host)
        assertEquals("www.example.com", www?.host)
        assertEquals("api.example.com", api?.host)
    }

    @Test
    fun `acceptance 1 preserves normal url fragment while stripping source markers`() {
        val frag1 = normalizeBookSourceIdentity("https://api.example.com/path#section1")
        val frag2 = normalizeBookSourceIdentity("https://api.example.com/path#section2")
        val noFrag = normalizeBookSourceIdentity("https://api.example.com/path")
        val fragWithMarker = normalizeBookSourceIdentity("https://api.example.com/path#section1##@标注")
        val requestWithoutUa = normalizeBookSourceIdentity("https://api.example.com/path#requestWithoutUA")

        assertNotEquals(frag1, frag2)
        assertNotEquals(frag1, noFrag)
        assertEquals("https://api.example.com/path#section1", frag1?.canonicalUrl)
        assertEquals(frag1, fragWithMarker)
        assertEquals(noFrag, requestWithoutUa)
    }

    @Test
    fun `site url ignores plain fragment while canonical url keeps it`() {
        val markerA = normalizeBookSourceIdentity("https://www.missevan.com#活力宝")
        val markerB = normalizeBookSourceIdentity("https://www.missevan.com # pb1025")
        val doubleMarker = normalizeBookSourceIdentity("https://www.missevan.com##")
        val bare = normalizeBookSourceIdentity("https://www.missevan.com")

        assertNotNull(markerA)
        assertNotNull(markerB)
        assertNotNull(doubleMarker)
        // 主键层语义不变：普通 fragment 仍参与 canonicalUrl
        assertEquals("https://www.missevan.com#活力宝", markerA?.canonicalUrl)
        assertNotEquals(markerA?.canonicalUrl, markerB?.canonicalUrl)
        assertEquals("https://www.missevan.com", doubleMarker?.canonicalUrl)

        // 弱关联层：忽略 fragment 后四者指向同一地址
        assertEquals("https://www.missevan.com", markerA?.siteUrl)
        assertEquals(markerA?.siteUrl, markerB?.siteUrl)
        assertEquals(markerA?.siteUrl, doubleMarker?.siteUrl)
        assertEquals(markerA?.siteUrl, bare?.siteUrl)

        // 路径与查询参数仍参与 siteUrl 区分
        val withPath = normalizeBookSourceIdentity("https://www.missevan.com/x#a")
        val withQuery = normalizeBookSourceIdentity("https://www.missevan.com?a=1#b")
        assertNotEquals(markerA?.siteUrl, withPath?.siteUrl)
        assertNotEquals(markerA?.siteUrl, withQuery?.siteUrl)
    }

    @Test
    fun `acceptance 1 excludes custom keys from network url normalization`() {
        assertNull(normalizeBookSourceIdentity("小说站A"))
        assertNull(normalizeBookSourceIdentity("my-source-001"))
        assertNull(normalizeBookSourceIdentity("DQuestQBall#001"))
        assertTrue(isCustomBookSourceKey("小说站A"))
        assertTrue(isCustomBookSourceKey("my-source-001"))
        assertTrue(isCustomBookSourceKey("DQuestQBall#001"))

        assertEquals(
            BookSourceUrlConflict.None,
            classifyBookSourceUrlConflict("DQuestQBall#001", listOf("other-key")),
        )
        assertEquals(
            BookSourceUrlConflict.Exact,
            classifyBookSourceUrlConflict("DQuestQBall#001", listOf("DQuestQBall#001")),
        )
    }

    @Test
    fun `handles invalid regex patterns ipv6 and idn hosts`() {
        assertNull(normalizeBookSourceIdentity(""))
        assertNull(normalizeBookSourceIdentity("https?://example.com/.*"))
        assertTrue(isInvalidBookSourceImportPattern("https?://example.com/.*"))
        assertFalse(isCustomBookSourceKey("https?://example.com/.*"))

        val ipv6 = normalizeBookSourceIdentity("https://[2001:DB8::1]/search/")
        assertEquals("https://[2001:db8::1]/search", ipv6?.canonicalUrl)
        assertEquals("2001:db8::1", ipv6?.host)

        val idn = normalizeBookSourceIdentity("https://\n中文.example.com/list/")
        assertNotNull(idn)
        assertTrue(idn?.host?.startsWith("xn--") == true)
    }

    @Test
    fun `classifies exact normalized and same host conflicts accurately`() {
        val existing = listOf("https://api.example.com/v1")

        assertEquals(
            BookSourceUrlConflict.Exact,
            classifyBookSourceUrlConflict("https://api.example.com/v1", existing),
        )
        assertEquals(
            BookSourceUrlConflict.Normalized,
            classifyBookSourceUrlConflict("HTTPS://API.EXAMPLE.COM:443/v1/##@备注", existing),
        )
        assertEquals(
            BookSourceUrlConflict.SameHost,
            classifyBookSourceUrlConflict("https://api.example.com/v2", existing),
        )
        assertEquals(
            BookSourceUrlConflict.SameHost,
            classifyBookSourceUrlConflict("http://api.example.com/v1", existing),
        )
        assertEquals(
            BookSourceUrlConflict.None,
            classifyBookSourceUrlConflict("https://www.example.com/v1", existing),
        )
    }

    @Test
    fun `preserves explicit port on underscore or idn hosts and rejects invalid ports or leading space patterns`() {
        val underscorePort = normalizeBookSourceIdentity("http://my_site.com:8080/api/")
        assertEquals("http://my_site.com:8080/api", underscorePort?.canonicalUrl)

        val idnPort = normalizeBookSourceIdentity("https://中文.example.com:8443/v1/")
        assertNotNull(idnPort)
        assertTrue(idnPort!!.canonicalUrl.contains(":8443/v1"))

        assertNull(normalizeBookSourceIdentity("http://example.com:9999999999/a"))
        assertNull(normalizeBookSourceIdentity("http://example.com:0/a"))
        assertTrue(isInvalidBookSourceImportPattern(" https?://example.com/.*"))
    }

    @Test
    fun `status labels never change query data or merge credentialed authorities`() {
        val base = "https://example.com"
        assertEquals(normalizeBookSourceIdentity(base), normalizeBookSourceIdentity(base + "已整理"))
        for (suffix in listOf("?status=已整理", "/api已验证", "?q=.*")) {
            assertEquals(base + suffix, normalizeBookSourceIdentity(base + suffix)?.canonicalUrl)
        }
        assertNull(normalizeBookSourceIdentity("https://user@example.com"))
        assertNull(normalizeBookSourceIdentity("$base/a b"))
    }
}
