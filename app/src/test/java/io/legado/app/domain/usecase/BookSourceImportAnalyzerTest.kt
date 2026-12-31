package io.legado.app.domain.usecase

import io.legado.app.data.entities.BookSource
import io.legado.app.data.entities.rule.BookInfoRule
import io.legado.app.data.entities.rule.ContentRule
import io.legado.app.data.entities.rule.SearchRule
import io.legado.app.data.entities.rule.TocRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BookSourceImportAnalyzerTest {

    private fun fullSource(
        url: String,
        name: String = "测试书源",
        lastUpdateTime: Long = 100L,
        searchUrl: String? = null,
    ) = BookSource(
        bookSourceUrl = url,
        bookSourceName = name,
        lastUpdateTime = lastUpdateTime,
        searchUrl = searchUrl,
        ruleSearch = SearchRule(bookList = "//div"),
        ruleBookInfo = BookInfoRule(name = "//h1"),
        ruleToc = TocRule(chapterList = "//li"),
        ruleContent = ContentRule(content = "//p"),
    )

    @Test
    fun `allows valid offline url and blocks empty regex and missing-url entries`() {
        val incoming = listOf(
            fullSource("https://closed-site.example.invalid/book", "已关闭站点"),
            BookSource(bookSourceUrl = "", bookSourceName = "空地址"),
            BookSource(bookSourceUrl = "https?://example.com/.*", bookSourceName = "正则地址"),
            BookSource(bookSourceUrl = "", bookSourceName = "只有名称无URL"),
            BookSource(
                bookSourceUrl = "",
                bookSourceName = "只有规则无URL",
                ruleSearch = SearchRule(bookList = "//a"),
            ),
        )

        val analysis = analyzeBookSourceImport(incoming, existingSources = emptyList())

        assertEquals(5, analysis.totalInputCount)
        assertEquals(1, analysis.newCount)
        assertEquals(4, analysis.invalidCount)
        assertEquals(BookSourceImportItemStatus.New, analysis.candidates[0].status)
        assertTrue(analysis.candidates[0].selectable)
        assertEquals(BookSourceImportDecision.UseImport, analysis.candidates[0].defaultDecision)

        assertEquals(BookSourceImportItemStatus.MissingSourceKey, analysis.candidates[1].status)
        assertEquals(BookSourceImportItemStatus.InvalidPattern, analysis.candidates[2].status)
        assertEquals(BookSourceImportItemStatus.MissingSourceKey, analysis.candidates[3].status)
        assertEquals(BookSourceImportItemStatus.MissingSourceKey, analysis.candidates[4].status)
        (1..4).forEach { idx ->
            assertFalse(analysis.candidates[idx].selectable)
            assertEquals(BookSourceImportDecision.Skip, analysis.candidates[idx].defaultDecision)
        }
    }

    @Test
    fun `requires confirmation without silent overwrite for exact and normalized conflicts`() {
        val existing = listOf(
            fullSource("https://api.example.com/a", "本地A", lastUpdateTime = 100L),
            fullSource("https://api.example.com/b", "本地B", lastUpdateTime = 100L),
        )
        val incoming = listOf(
            fullSource("https://api.example.com/a", "导入A更新", lastUpdateTime = 200L),
            fullSource("HTTPS://API.EXAMPLE.COM/b/##@标注", "导入B规范化冲突", lastUpdateTime = 200L),
            fullSource("https://api.example.com/c", "同主机不同路径", lastUpdateTime = 200L),
        )

        val analysis = analyzeBookSourceImport(incoming, existing)

        assertEquals(BookSourceImportItemStatus.Update, analysis.candidates[0].status)
        assertEquals(BookSourceImportDecision.KeepLocal, analysis.candidates[0].defaultDecision)

        assertEquals(BookSourceImportItemStatus.NormalizedConflict, analysis.candidates[1].status)
        assertEquals(BookSourceImportDecision.KeepLocal, analysis.candidates[1].defaultDecision)
        assertTrue(analysis.candidates[1].canKeepBoth)

        assertEquals(BookSourceImportItemStatus.HostConflict, analysis.candidates[2].status)
        assertEquals(BookSourceImportDecision.KeepBoth, analysis.candidates[2].defaultDecision)
        assertTrue(analysis.candidates[2].canKeepBoth)

        assertEquals(1, analysis.updateCount)
        assertEquals(1, analysis.conflictCount)
        assertEquals(1, analysis.sameHostCount)
    }

    @Test
    fun `protects complete local source from empty-rule import and marks incomplete local`() {
        val existing = listOf(
            fullSource("https://full.example.com", "完整本地源", lastUpdateTime = 100L),
            BookSource(bookSourceUrl = "https://empty.example.com", bookSourceName = "残缺本地源"),
        )
        val incoming = listOf(
            BookSource(
                bookSourceUrl = "https://full.example.com",
                bookSourceName = "空规则导入",
                lastUpdateTime = 999L,
            ),
            fullSource("https://empty.example.com", "完整本地升级源", lastUpdateTime = 200L),
        )

        val analysis = analyzeBookSourceImport(incoming, existing)

        assertEquals(BookSourceImportItemStatus.IncompleteImport, analysis.candidates[0].status)
        assertEquals(BookSourceImportDecision.KeepLocal, analysis.candidates[0].defaultDecision)

        assertEquals(BookSourceImportItemStatus.IncompleteLocal, analysis.candidates[1].status)
        assertEquals(BookSourceImportDecision.KeepLocal, analysis.candidates[1].defaultDecision)
        assertEquals(2, analysis.conflictCount)
    }

    @Test
    fun `groups marker-only variants by site key without changing status or strict duplicates`() {
        val incoming = listOf(
            fullSource("https://www.missevan.com#活力宝", "活力宝"),
            fullSource("https://www.missevan.com#活力宝", "活力宝重复"),
            fullSource("https://www.missevan.com # pb1025", "pb1025"),
            fullSource("https://www.missevan.com##", "无标注"),
        )

        val analysis = analyzeBookSourceImport(incoming, existingSources = emptyList())

        // 严格重复口径不变：只有规范化地址完全相同的前两条折叠
        assertEquals(1, analysis.internalDuplicateCount)
        assertEquals(BookSourceImportItemStatus.New, analysis.candidates[0].status)
        assertEquals(BookSourceImportItemStatus.InternalDuplicate, analysis.candidates[1].status)
        // 其余两条状态与默认决策不受 siteUrl 影响
        assertEquals(BookSourceImportItemStatus.New, analysis.candidates[2].status)
        assertEquals(BookSourceImportItemStatus.New, analysis.candidates[3].status)
        assertEquals(BookSourceImportDecision.UseImport, analysis.candidates[2].defaultDecision)
        assertEquals(BookSourceImportDecision.UseImport, analysis.candidates[3].defaultDecision)

        // 弱关联键：四条共享同一地址（忽略标注 fragment）
        val siteKeys = analysis.candidates.mapNotNull { it.siteGroupKey }.distinct()
        assertEquals(1, siteKeys.size)
        assertEquals("https://www.missevan.com", siteKeys.first())

        // 展示分组：四条进入同一连续分组
        assertEquals(1, analysis.candidates.map { it.displayGroupIndex }.distinct().size)
    }

    @Test
    fun `folds internal duplicates while preserving all peers for user selection`() {
        val emptyDup = BookSource(
            bookSourceUrl = "https://dup.example.com/##@旧",
            bookSourceName = "重复源-空规则",
        )
        val fullDup = fullSource("https://dup.example.com/", "重复源-完整规则")

        val analysis = analyzeBookSourceImport(listOf(emptyDup, fullDup), emptyList())

        assertEquals(1, analysis.internalDuplicateCount)
        assertEquals(1, analysis.newCount)
        assertEquals(BookSourceImportItemStatus.InternalDuplicate, analysis.candidates[0].status)
        assertEquals(BookSourceImportItemStatus.New, analysis.candidates[1].status)
        assertEquals(2, analysis.candidates[0].duplicatePeers.size)
        assertEquals(2, analysis.candidates[1].duplicatePeers.size)
        assertEquals(1, analysis.candidates[1].duplicatePeers.first().originalIndex)
    }
}
