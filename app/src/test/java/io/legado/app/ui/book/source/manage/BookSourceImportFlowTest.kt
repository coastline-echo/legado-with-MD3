package io.legado.app.ui.book.source.manage

import io.legado.app.data.entities.BookSource
import io.legado.app.data.entities.rule.BookInfoRule
import io.legado.app.data.entities.rule.ContentRule
import io.legado.app.data.entities.rule.SearchRule
import io.legado.app.data.entities.rule.TocRule
import io.legado.app.domain.usecase.BookSourceImportSession
import io.legado.app.domain.usecase.BookSourceImportDecision
import io.legado.app.domain.usecase.BookSourceImportItemStatus
import io.legado.app.domain.usecase.analyzeBookSourceImport
import kotlinx.collections.immutable.toImmutableList
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BookSourceImportFlowTest {

    @Test
    fun selectAllRespectsCategoryAndSearchInBothDirections() {
        val items = listOf(
            BookSourceImportItemUi(BookSourceImportSnapshot(fullSource("a", "match")), isSelected = false),
            BookSourceImportItemUi(BookSourceImportSnapshot(fullSource("b", "other")), isSelected = false),
            BookSourceImportItemUi(BookSourceImportSnapshot(fullSource("c", "match")), status = BookSourceImportItemStatus.Update),
        )
        val selected = toggleAllBookSourceImportItems(items, true, BookSourceImportStatusFilter.New, "match")
        assertEquals(listOf(true, false, false), selected.map { it.isSelected })
        val manuallySelected = toggleBookSourceImportItem(selected, 2)
        val cleared = toggleAllBookSourceImportItems(manuallySelected, false, BookSourceImportStatusFilter.New, "match")
        assertEquals(listOf(false, false, true), cleared.map { it.isSelected })
    }

    private fun fullSource(
        url: String,
        name: String = "书源-$url",
        group: String? = "分组",
        lastUpdateTime: Long = 100L,
        enabled: Boolean = true,
        customOrder: Int = 1,
    ) = BookSource(
        bookSourceUrl = url,
        bookSourceName = name,
        bookSourceGroup = group,
        lastUpdateTime = lastUpdateTime,
        enabled = enabled,
        customOrder = customOrder,
        searchUrl = "/search?q={{key}}",
        ruleSearch = SearchRule(bookList = "//div"),
        ruleBookInfo = BookInfoRule(name = "//h1"),
        ruleToc = TocRule(chapterList = "//li"),
        ruleContent = ContentRule(content = "//p"),
    )

    @Test
    fun `default selection selects new and host conflict while keeping conflicts and invalid items unselected`() {
        val localExact = fullSource("https://exact.example.com", lastUpdateTime = 100L)
        val localNorm = fullSource("https://norm.example.com/", lastUpdateTime = 100L)
        val localHost = fullSource("https://host.example.com/a", lastUpdateTime = 100L)

        val incoming = listOf(
            fullSource("https://new.example.com"),
            fullSource("https://host.example.com/b"),
            fullSource("https://exact.example.com", lastUpdateTime = 200L),
            fullSource("https://norm.example.com##已校验"),
            BookSource(bookSourceUrl = "https://exact.example.com", bookSourceName = "残缺"),
            BookSource(bookSourceUrl = "", bookSourceName = "空地址"),
            BookSource(bookSourceUrl = "https://bad.example.com/.*", bookSourceName = "正则"),
        )

        val wrappers = buildBookSourceImportWrappers(
            analyzeBookSourceImport(incoming, listOf(localExact, localNorm, localHost))
        )

        val byName = wrappers.associateBy { it.data.bookSourceName }
        // 新源与同主机不同路径默认勾选，其余冲突与非法项默认不勾选
        assertTrue(byName.getValue("书源-https://new.example.com").isSelected)
        assertTrue(byName.getValue("书源-https://host.example.com/b").isSelected)
        assertEquals(BookSourceImportDecision.KeepBoth, byName.getValue("书源-https://host.example.com/b").decision)

        assertFalse(byName.getValue("书源-https://exact.example.com").isSelected)
        assertFalse(byName.getValue("书源-https://norm.example.com##已校验").isSelected)
        assertFalse(byName.getValue("残缺").isSelected)
        assertFalse(byName.getValue("空地址").isSelectable)
        assertFalse(byName.getValue("正则").isSelectable)
    }

    @Test
    fun `toggling internal duplicate peer deselects previous peer and select all preserves a chosen peer`() {
        val incoming = listOf(
            BookSource(bookSourceUrl = "https://dup.example.com", bookSourceName = "弱版本"),
            fullSource("https://dup.example.com/", name = "强版本"),
            BookSource(bookSourceUrl = "", bookSourceName = "空地址"),
        )

        val initial = buildBookSourceImportWrappers(analyzeBookSourceImport(incoming, emptyList()))
        assertEquals(3, initial.size)

        val primaryIdx = initial.indexOfFirst { it.data.bookSourceName == "强版本" }
        val secondaryIdx = initial.indexOfFirst { it.data.bookSourceName == "弱版本" }
        assertTrue(initial[primaryIdx].isSelected)
        assertFalse(initial[secondaryIdx].isSelected)
        assertEquals(BookSourceImportItemStatus.InternalDuplicate, initial[secondaryIdx].status)

        // 切换到次要候选时，原主项自动取消勾选
        val switched = toggleBookSourceImportItem(initial, secondaryIdx)
        assertFalse(switched[primaryIdx].isSelected)
        assertTrue(switched[secondaryIdx].isSelected)
        assertEquals(BookSourceImportDecision.UseImport, switched[secondaryIdx].decision)

        // 全选时保留已选择的副项，非法项不勾选
        val allSelected = toggleAllBookSourceImportItems(switched, selected = true)
        assertFalse(allSelected[primaryIdx].isSelected)
        assertTrue(allSelected[secondaryIdx].isSelected)
        assertFalse(allSelected.first { it.data.bookSourceName == "空地址" }.isSelected)
    }

    @Test
    fun `normalized conflict preserves local key on UseImport and keeps imported key on KeepBoth`() {
        val local = fullSource(
            url = "https://api.example.com/v1/",
            name = "本地原名",
            group = "本地分组",
            enabled = false,
            customOrder = 42,
        )
        val imported = fullSource(
            url = "https://api.example.com/v1",
            name = "导入新名",
            group = "导入分组",
            enabled = true,
            customOrder = 1,
        )

        val initial = buildBookSourceImportWrappers(analyzeBookSourceImport(listOf(imported), listOf(local)))
        assertEquals(BookSourceImportItemStatus.NormalizedConflict, initial.single().status)

        // 选「使用导入」时沿用本地主键并套用保留配置
        val useImportItems = setBookSourceImportDecision(initial, 0, BookSourceImportDecision.UseImport)
        val useImportPlan = prepareBookSourcesForSave(
            BookSourceImportUiState.Success(
                source = "mem",
                items = useImportItems,
                keepOriginalName = true,
                keepOriginalGroup = true,
                keepOriginalEnable = true,
            )
        ) as BookSourceSavePlan.Ready
        val updated = useImportPlan.sources.single()
        assertEquals("https://api.example.com/v1/", updated.bookSourceUrl)
        assertEquals("本地原名", updated.bookSourceName)
        assertEquals("本地分组", updated.bookSourceGroup)
        assertFalse(updated.enabled)
        assertEquals(42, updated.customOrder)
        assertEquals(1, useImportPlan.updateCount)

        // 选「两者保留」时保留导入原始地址且不套用本地覆盖选项
        val keepBothItems = setBookSourceImportDecision(initial, 0, BookSourceImportDecision.KeepBoth)
        val keepBothPlan = prepareBookSourcesForSave(
            BookSourceImportUiState.Success(
                source = "mem",
                items = keepBothItems,
                keepOriginalName = true,
                keepOriginalGroup = true,
                keepOriginalEnable = true,
            )
        ) as BookSourceSavePlan.Ready
        val keptBoth = keepBothPlan.sources.single()
        assertEquals("https://api.example.com/v1", keptBoth.bookSourceUrl)
        assertEquals("导入新名", keptBoth.bookSourceName)
        assertTrue(keptBoth.enabled)
        assertEquals(1, keepBothPlan.keepBothCount)
    }

    @Test
    fun `prepareBookSourcesForSave blocks duplicate target urls and host conflict does not copy unrelated metadata`() {
        val local = fullSource("https://dup.example.com/")
        val itemA = fullSource("https://dup.example.com", name = "A")
        val itemB = fullSource("https://dup.example.com/", name = "B")

        val wrappers = buildBookSourceImportWrappers(
            analyzeBookSourceImport(listOf(itemA, itemB), listOf(local))
        )
        val forced = wrappers.map {
            it.copy(isSelected = true, decision = BookSourceImportDecision.UseImport)
        }.toImmutableList()
        val plan = prepareBookSourcesForSave(BookSourceImportUiState.Success("mem", forced))
        assertTrue(plan is BookSourceSavePlan.DuplicateTargetUrls)
        assertEquals(
            setOf("https://dup.example.com/"),
            (plan as BookSourceSavePlan.DuplicateTargetUrls).urls,
        )

        // KeepLocal 批量操作应保留无冲突的新增源，仅取消本地冲突源
        val newItem = fullSource("https://fresh.example.com", name = "纯新增")
        val hostLocal = fullSource("https://host.example.com/a", name = "宿主本地", group = "原组", enabled = false)
        val hostImport = fullSource("https://host.example.com/b", name = "宿主导入", group = "新组", enabled = true)
        val mixed = buildBookSourceImportWrappers(
            analyzeBookSourceImport(listOf(newItem, hostImport), listOf(hostLocal))
        )
        val keepLocalMixed = setBookSourceImportDecisionForAll(mixed, BookSourceImportDecision.KeepLocal)
        assertTrue(keepLocalMixed.first { it.data.bookSourceUrl == "https://fresh.example.com" }.isSelected)
        assertFalse(keepLocalMixed.first { it.data.bookSourceUrl == "https://host.example.com/b" }.isSelected)

        // HostConflict 切到 UseImport 时不得把 /a 的名称/启用态串写到 /b
        val hostUseImport = setBookSourceImportDecision(mixed, 1, BookSourceImportDecision.UseImport)
        val hostPlan = prepareBookSourcesForSave(
            BookSourceImportUiState.Success(
                source = "mem",
                items = hostUseImport,
                keepOriginalName = true,
                keepOriginalGroup = true,
                keepOriginalEnable = true,
            )
        ) as BookSourceSavePlan.Ready
        val importedHost = hostPlan.sources.first { it.bookSourceUrl == "https://host.example.com/b" }
        assertEquals("宿主导入", importedHost.bookSourceName)
        assertTrue(importedHost.enabled)
    }

    @Test
    fun `setBookSourceImportDecisionForAll keepBoth excludes internal duplicate secondary peers`() {
        val local = BookSource(
            bookSourceUrl = "https://dup.example.com/a",
            bookSourceName = "本地同站源",
            bookSourceGroup = "小说",
            searchUrl = "https://dup.example.com/search?q={{key}}",
            ruleSearch = io.legado.app.data.entities.rule.SearchRule(bookList = "div.item"),
        )
        val primary = BookSource(
            bookSourceUrl = "https://dup.example.com/b",
            bookSourceName = "主导入",
            searchUrl = "https://dup.example.com/s?q={{key}}",
            ruleSearch = io.legado.app.data.entities.rule.SearchRule(bookList = "div.item"),
            ruleBookInfo = io.legado.app.data.entities.rule.BookInfoRule(name = "h1"),
        )
        val secondary = primary.copy().apply {
            bookSourceName = "次重复"
            ruleBookInfo = null
        }

        val analysis = analyzeBookSourceImport(
            incoming = listOf(primary, secondary),
            existingSources = listOf(local),
        )
        val wrappers = buildBookSourceImportWrappers(analysis)
        val updated = setBookSourceImportDecisionForAll(wrappers, BookSourceImportDecision.KeepBoth)
        assertEquals(1, updated.count { it.isSelected })
        assertFalse(updated.first { it.status == BookSourceImportItemStatus.InternalDuplicate }.isSelected)

        val plan = prepareBookSourcesForSave(
            BookSourceImportUiState.Success(
                source = "keep-both-dup",
                items = updated,
            )
        )
        assertTrue(plan is BookSourceSavePlan.Ready)
    }

    @Test
    fun `selectBookSourceImportStatus internalDuplicate selects at most one item per duplicate group`() {
        val first = BookSource(
            bookSourceUrl = "https://same-group.example.com",
            bookSourceName = "组主项",
            searchUrl = "https://same-group.example.com/s?q={{key}}",
            ruleSearch = io.legado.app.data.entities.rule.SearchRule(bookList = "div.a"),
            ruleBookInfo = io.legado.app.data.entities.rule.BookInfoRule(name = "h1"),
        )
        val second = first.copy().apply { bookSourceName = "次项1"; ruleBookInfo = null }
        val third = first.copy().apply { bookSourceName = "次项2"; ruleBookInfo = null }

        val analysis = analyzeBookSourceImport(
            incoming = listOf(first, second, third),
            existingSources = emptyList(),
        )
        val wrappers = buildBookSourceImportWrappers(analysis)
        val selected = selectBookSourceImportStatus(
            wrappers,
            BookSourceImportItemStatus.InternalDuplicate,
        )
        assertEquals(1, selected.count { it.isSelected })
    }

    @Test
    fun `duplicate filter and replacement selection use real analyzer output`() {
        val incoming = listOf(
            fullSource("https://a.test", "primary"),
            fullSource("https://a.test/", "secondary"),
            fullSource("https://b.test", "single"),
        )
        val items = buildBookSourceImportWrappers(analyzeBookSourceImport(incoming, emptyList()))
        val filter = BookSourceImportStatusFilter.InternalDuplicate
        assertEquals(2, countBookSourceImportFilter(items, filter))
        assertFalse(isImportSelectionComplete(items, filter, "secondary"))
        val selected = toggleAllBookSourceImportItems(items, true, filter, "secondary")
        assertEquals(listOf("secondary"), selected.filter { it.isSelected }.map { it.data.bookSourceName })
        assertTrue(isImportSelectionComplete(selected, filter, "secondary"))
        assertTrue(isImportSelectionComplete(selected, filter, ""))
        val forced = items.map { it.copy(isSelected = true, decision = BookSourceImportDecision.UseImport) }
        assertTrue(prepareBookSourcesForSave(BookSourceImportUiState.Success("mem", forced.toImmutableList()))
            is BookSourceSavePlan.DuplicateTargetUrls)
    }

    @Test
    fun `replacement preserves keep both through commit planning`() {
        val local = fullSource("https://a.test")
        val incoming = listOf(fullSource("https://a.test/"), fullSource("https://b.test"))
        val items = buildBookSourceImportWrappers(analyzeBookSourceImport(incoming, listOf(local)))
        val kept = setBookSourceImportDecision(items, 0, BookSourceImportDecision.KeepBoth)
        val selected = toggleAllBookSourceImportItems(kept, true, BookSourceImportStatusFilter.Conflict)
        val plan = prepareBookSourcesForSave(BookSourceImportUiState.Success("mem", selected))
            as BookSourceSavePlan.Ready
        assertEquals("https://a.test/", plan.sources.single().bookSourceUrl)
        assertEquals(1, plan.keepBothCount)
    }

    @Test
    fun `edited primary cannot steal selection and display components split after rename`() {
        val incoming = listOf(fullSource("https://a.test", "same"), fullSource("https://a.test/", "peer"),
            fullSource("https://b.test", "same"))
        val session = BookSourceImportSession(incoming, emptyList())
        val initial = buildBookSourceImportWrappers(session.analysis())
        val selected = toggleBookSourceImportItem(initial, initial.indexOfFirst { it.originalIndex == 1 })
        val renamed = incoming.first().copy(bookSourceName = "changed")
        session.edit(0, renamed)
        val analysis = session.analysis()
        val updated = reconcileImportItems(analysis, selected, 0)
        assertEquals(setOf(1, 2), updated.filter { it.isSelected }.map { it.originalIndex }.toSet())
        assertEquals("changed", updated.first().data.bookSourceName)
        assertEquals(initial.first().entryId, updated.first().entryId)
        assertTrue(initial.first() != updated.first())
        val groups = analysis.candidates.map { it.displayGroupIndex }
        assertEquals(groups[0], groups[1])
        assertTrue(groups[0] != groups[2])
    }
}
