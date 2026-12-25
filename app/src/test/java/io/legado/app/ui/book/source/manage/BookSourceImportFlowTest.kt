package io.legado.app.ui.book.source.manage

import io.legado.app.data.entities.BookSource
import io.legado.app.data.entities.rule.BookInfoRule
import io.legado.app.data.entities.rule.ContentRule
import io.legado.app.data.entities.rule.SearchRule
import io.legado.app.data.entities.rule.TocRule
import io.legado.app.domain.usecase.BookSourceImportDecision
import io.legado.app.domain.usecase.analyzeBookSourceImport
import io.legado.app.ui.widget.components.importComponents.BaseImportUiState
import io.legado.app.ui.widget.components.importComponents.ImportStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BookSourceImportFlowTest {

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
    fun `toggling internal duplicate peer deselects previous peer and select all keeps one primary per group`() {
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
        assertEquals(ImportStatus.InternalDuplicate, initial[secondaryIdx].status)

        // 切换到次要候选时，原主项自动取消勾选
        val switched = toggleBookSourceImportItem(initial, secondaryIdx)
        assertFalse(switched[primaryIdx].isSelected)
        assertTrue(switched[secondaryIdx].isSelected)
        assertEquals(BookSourceImportDecision.UseImport, switched[secondaryIdx].decision)

        // 全选时恢复为每组仅选推荐主项，非法项不勾选
        val allSelected = toggleAllBookSourceImportItems(switched, selected = true)
        assertTrue(allSelected[primaryIdx].isSelected)
        assertFalse(allSelected[secondaryIdx].isSelected)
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
        assertEquals(ImportStatus.NormalizedConflict, initial.single().status)

        // 选「使用导入」时沿用本地主键并套用保留配置
        val useImportItems = setBookSourceImportDecision(initial, 0, BookSourceImportDecision.UseImport)
        val useImportPlan = prepareBookSourcesForSave(
            BaseImportUiState.Success(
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
            BaseImportUiState.Success(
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
    fun `prepareBookSourcesForSave blocks duplicate target urls and batch decision respects constraints`() {
        val local = fullSource("https://dup.example.com/")
        val itemA = fullSource("https://dup.example.com", name = "A")
        val itemB = fullSource("https://dup.example.com/", name = "B")

        val wrappers = buildBookSourceImportWrappers(
            analyzeBookSourceImport(listOf(itemA, itemB), listOf(local))
        )
        // 手动强制把两条都设为使用导入（绕过同组互斥）以验证写库前的最终防重守卫
        val forced = wrappers.map {
            it.copy(isSelected = true, decision = BookSourceImportDecision.UseImport)
        }
        val plan = prepareBookSourcesForSave(BaseImportUiState.Success("mem", forced))
        assertTrue(plan is BookSourceSavePlan.DuplicateTargetUrls)
        assertEquals(
            setOf("https://dup.example.com/"),
            (plan as BookSourceSavePlan.DuplicateTargetUrls).urls,
        )

        // 批量设为「保留本地」时，无本地匹配的源回退为 Skip
        val newOnly = buildBookSourceImportWrappers(
            analyzeBookSourceImport(listOf(fullSource("https://fresh.example.com")), emptyList())
        )
        val keepLocalForAll = setBookSourceImportDecisionForAll(newOnly, BookSourceImportDecision.KeepLocal)
        assertFalse(keepLocalForAll.single().isSelected)
        assertEquals(BookSourceImportDecision.Skip, keepLocalForAll.single().decision)
        assertEquals(
            BookSourceImportDecision.UseImport,
            nextBookSourceImportDecision(keepLocalForAll.single(), keepLocalForAll.single().decision),
        )
    }
}
