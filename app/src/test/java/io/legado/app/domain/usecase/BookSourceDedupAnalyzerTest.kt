package io.legado.app.domain.usecase

import io.legado.app.data.entities.BookSource
import io.legado.app.data.entities.rule.BookInfoRule
import io.legado.app.data.entities.rule.ContentRule
import io.legado.app.data.entities.rule.SearchRule
import io.legado.app.data.entities.rule.TocRule
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BookSourceDedupAnalyzerTest {

    private fun makeSource(
        url: String,
        name: String,
        searchUrl: String? = "/search?q={{key}}",
    ) = BookSource(
        bookSourceUrl = url,
        bookSourceName = name,
        searchUrl = searchUrl,
        ruleSearch = SearchRule(bookList = "//div[@class='item']"),
        ruleBookInfo = BookInfoRule(name = "//h1"),
        ruleToc = TocRule(chapterList = "//li"),
        ruleContent = ContentRule(content = "//p"),
    )

    @Test
    fun `acceptance 5 avoids transitive chain merging and keeps each source once with secondary evidence`() = runBlocking {
        // A-B：规范化 URL 相同；B-C：同主机不同端点；C-D：同名不同 URL
        val a = makeSource("https://api.example.com/books", "起点书站")
        val b = makeSource("https://api.example.com/books/", "起点小说")
        val c = makeSource("http://api.example.com/other", "全网小说库")
        val d = makeSource("https://another-domain.example.org/lib", "全网小说库").copy(ruleToc = null, ruleContent = null, ruleSearch = null)

        val groups = BookSourceDedupAnalyzer.analyze(
            inputs = listOf(
                BookSourceDedupSourceInput(a),
                BookSourceDedupSourceInput(b),
                BookSourceDedupSourceInput(c),
                BookSourceDedupSourceInput(d),
            )
        )

        // 不会合并成 4 个源的错误大组；每个书源最多出现一次
        val allGroupedUrls = groups.flatMap { group -> group.sources.map { it.source.bookSourceUrl } }
        assertEquals(allGroupedUrls.size, allGroupedUrls.distinct().size)
        assertTrue(groups.none { it.sources.size >= 3 })

        val abGroup = groups.first { group ->
            group.sources.any { it.source.bookSourceUrl == a.bookSourceUrl }
        }
        assertEquals(BookSourceMatchType.SameBaseAddress, abGroup.matchType)
        assertEquals(BookSourceMatchLevel.HighlySuspected, abGroup.level)
        assertEquals(setOf(a.bookSourceUrl, b.bookSourceUrl), abGroup.sources.map { it.source.bookSourceUrl }.toSet())

        // B 归属 A-B，但仍保留同主机附加证据
        val bProfile = abGroup.sources.first { it.source.bookSourceUrl == b.bookSourceUrl }
        assertTrue(BookSourceMatchType.SameHostDifferentEndpoint in bProfile.evidenceTypes)

        // C 与 D 仅同名不同 URL，绝不能标为确定重复，只能是 WeakHint
        val cdGroup = groups.firstOrNull { group ->
            group.sources.any { it.source.bookSourceUrl == d.bookSourceUrl }
        }
        assertNotEquals(null, cdGroup)
        assertEquals(BookSourceMatchType.SimilarName, cdGroup?.matchType)
        assertEquals(BookSourceMatchLevel.WeakHint, cdGroup?.level)
        assertNotEquals(BookSourceMatchLevel.Determined, cdGroup?.level)
    }

    @Test
    fun `acceptance 4 expired check results do not contribute to recommendation score`() = runBlocking {
        val freshSource = makeSource("https://site.example.com", "已验证有效")
        val staleSource = makeSource("https://site.example.com/", "已过期")
        val validSnapshot = BookSourceCheckSnapshot(
            status = BookSourceCheckEffectiveStatus.Succeeded,
            stageStatuses = mapOf(
                BookSourceCheckStage.Search to BookSourceCheckEffectiveStatus.Succeeded,
                BookSourceCheckStage.Content to BookSourceCheckEffectiveStatus.Succeeded,
            ),
            sourceFingerprint = freshSource.behaviorFingerprint(),
        )
        val staleSnapshot = BookSourceCheckSnapshot(
            status = BookSourceCheckEffectiveStatus.Succeeded,
            stageStatuses = mapOf(
                BookSourceCheckStage.Search to BookSourceCheckEffectiveStatus.Succeeded,
                BookSourceCheckStage.Content to BookSourceCheckEffectiveStatus.Succeeded,
            ),
            sourceFingerprint = "outdated-fingerprint",
        )

        val groups = BookSourceDedupAnalyzer.analyze(
            inputs = listOf(
                BookSourceDedupSourceInput(freshSource, checkSnapshot = validSnapshot),
                BookSourceDedupSourceInput(staleSource, checkSnapshot = staleSnapshot),
            )
        )

        val group = groups.single()
        val freshProfile = group.sources.first { it.source.bookSourceUrl == freshSource.bookSourceUrl }
        val staleProfile = group.sources.first { it.source.bookSourceUrl == staleSource.bookSourceUrl }

        assertEquals(BookSourceCheckEffectiveStatus.Succeeded, freshProfile.checkStatus)
        assertEquals(BookSourceCheckEffectiveStatus.Expired, staleProfile.checkStatus)
        assertTrue(freshProfile.availabilityCapabilities.isNotEmpty())
        assertTrue(staleProfile.availabilityCapabilities.isEmpty())
        assertTrue(freshProfile.score > staleProfile.score)
        assertEquals(freshSource.bookSourceUrl, group.recommendation.sourceUrl)
        assertFalse(BookSourceRecommendationReason.SearchValidated in staleProfile.reasons)
    }

    @Test
    fun `similar name preserves evidence types detects rename in signature and crosses bucket boundaries`() = runBlocking {
        // 长度 7 与 8 跨过 length/4 分桶边界，应仍能命中 SimilarName 且保留 evidenceTypes
        val s1 = makeSource("https://n1.example.com", "超级小说网一二")
        val s2 = makeSource("https://n2.example.com", "超级小说网一二三").copy(ruleToc = null, ruleContent = null, ruleSearch = null)
        val sigBefore = BookSourceDedupAnalyzer.computeSourceSignature(listOf(s1, s2))
        val sigRenamed = BookSourceDedupAnalyzer.computeSourceSignature(
            listOf(s1.copy(bookSourceName = "完全改名"), s2)
        )
        assertNotEquals(sigBefore, sigRenamed)

        val groups = BookSourceDedupAnalyzer.analyze(
            inputs = listOf(BookSourceDedupSourceInput(s1), BookSourceDedupSourceInput(s2))
        )
        val group = groups.single()
        assertEquals(BookSourceMatchType.SimilarName, group.matchType)
        assertTrue(group.sources.all { BookSourceMatchType.SimilarName in it.evidenceTypes })
    }

    @Test
    fun `same static search entry across different hosts forms primary group`() = runBlocking {
        val s1 = makeSource(
            url = "https://mirror-a.example.com",
            name = "镜像A",
            searchUrl = "https://shared-search.example.net/search?q={{key}}",
        )
        val s2 = makeSource(
            url = "https://mirror-b.example.org",
            name = "完全不同的名字",
            searchUrl = "https://shared-search.example.net/search?q={{key}}",
        )

        val groups = BookSourceDedupAnalyzer.analyze(
            inputs = listOf(
                BookSourceDedupSourceInput(s1),
                BookSourceDedupSourceInput(s2),
            )
        )

        val group = groups.single()
        assertEquals(BookSourceMatchType.SameSearchEntry, group.matchType)
        assertEquals(BookSourceMatchLevel.WeakHint, group.level)
        assertEquals(setOf(s1.bookSourceUrl, s2.bookSourceUrl), group.sources.map { it.source.bookSourceUrl }.toSet())
    }

    @Test
    fun `groups sources that differ only by marker fragment as same base address weak hint`() = runBlocking {
        val markerA = makeSource("https://www.missevan.com#活力宝", "活力宝")
        val markerB = makeSource("https://www.missevan.com # pb1025", "pb1025")
        val doubleMarker = makeSource("https://www.missevan.com##", "无标注")

        val groups = BookSourceDedupAnalyzer.analyze(
            inputs = listOf(
                BookSourceDedupSourceInput(markerA),
                BookSourceDedupSourceInput(markerB),
                BookSourceDedupSourceInput(doubleMarker),
            )
        )

        val group = groups.first { g -> g.sources.any { it.source.bookSourceUrl == markerA.bookSourceUrl } }
        assertEquals(BookSourceMatchType.SameBaseAddress, group.matchType)
        assertEquals(BookSourceMatchLevel.WeakHint, group.level)
        assertEquals(BookSourceRelationNote.BaseAddressMarkerOnlyDifferent, group.relationNote)
        assertEquals(3, group.sources.size)
        assertNotEquals(BookSourceMatchLevel.Determined, group.level)

        // 每个书源最多出现一次，且不会被更弱的同站点关系重复收纳
        val urls = groups.flatMap { g -> g.sources.map { it.source.bookSourceUrl } }
        assertEquals(urls.size, urls.distinct().size)
    }

    @Test
    fun `computeSourceSignature is stable lowercase sha256 hex`() {
        val s1 = makeSource("https://a.example.com", "A")
        val s2 = makeSource("https://b.example.com", "B")
        val sig1 = BookSourceDedupAnalyzer.computeSourceSignature(listOf(s1, s2))
        val sig2 = BookSourceDedupAnalyzer.computeSourceSignature(listOf(s2, s1))
        assertEquals(sig1, sig2)
        assertEquals(64, sig1.length)
        assertTrue(sig1.all { it in '0'..'9' || it in 'a'..'f' })
    }

    @Test
    fun `removing a higher priority anchor cannot join unrelated neighbors`() = runBlocking {
        val sources = listOf(
            BookSource(bookSourceUrl = "https://a.org", bookSourceName = "xycdefghij"),
            BookSource(bookSourceUrl = "https://b.org/b", bookSourceName = "abcdefghij"),
            BookSource(bookSourceUrl = "https://b.org/d", bookSourceName = "other"),
            BookSource(bookSourceUrl = "https://c.org", bookSourceName = "abcdefghuv"),
        )
        val groups = BookSourceDedupAnalyzer.analyze(sources.map { BookSourceDedupSourceInput(it) })
        assertEquals(listOf(BookSourceMatchType.SameAccessSite), groups.map { it.matchType })
    }
}
