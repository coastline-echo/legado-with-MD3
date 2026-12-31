package io.legado.app.ui.book.source.manage

import io.legado.app.data.entities.BookSource
import io.legado.app.domain.usecase.BookSourceImportItemStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BookSourceImportFilterTest {

    private fun item(
        name: String,
        url: String,
        status: BookSourceImportItemStatus,
        duplicateGroupKey: String? = null,
    ) = BookSourceImportItemUi(
        data = BookSourceImportSnapshot(BookSource(bookSourceUrl = url, bookSourceName = name)),
        status = status,
        duplicateGroupKey = duplicateGroupKey,
    )

    private val items = listOf(
        item("新增源", "https://new.example.com", BookSourceImportItemStatus.New),
        item("更新源", "https://update.example.com", BookSourceImportItemStatus.Update),
        item("已有源", "https://existing.example.com", BookSourceImportItemStatus.Existing),
        item("规范化冲突", "https://norm.example.com", BookSourceImportItemStatus.NormalizedConflict),
        item("主键冲突", "https://raw.example.com", BookSourceImportItemStatus.RawSourceKeyConflict),
        item("同主机冲突", "https://host.example.com/b", BookSourceImportItemStatus.HostConflict),
        item("导入残缺", "https://incomplete.example.com", BookSourceImportItemStatus.IncompleteImport),
        item("本地残缺", "https://local.example.com", BookSourceImportItemStatus.IncompleteLocal),
        item("组内主项", "https://dup.example.com", BookSourceImportItemStatus.New, duplicateGroupKey = "g1"),
        item("组内次项", "https://dup.example.com/", BookSourceImportItemStatus.InternalDuplicate, duplicateGroupKey = "g1"),
        item("空地址", "", BookSourceImportItemStatus.InvalidUrl),
        item("正则地址", "https://bad.example.com/.*", BookSourceImportItemStatus.InvalidPattern),
        item("缺主键", "", BookSourceImportItemStatus.MissingSourceKey),
    )

    @Test
    fun `status filter conflict includes normalized raw host and incomplete items`() {
        val matched = items.filter { matchesBookSourceImportFilter(it, BookSourceImportStatusFilter.Conflict) }
        assertEquals(
            listOf("规范化冲突", "主键冲突", "同主机冲突", "导入残缺", "本地残缺"),
            matched.map { it.data.bookSourceName },
        )
    }

    @Test
    fun `status filter invalid includes invalid url pattern and missing key`() {
        val matched = items.filter { matchesBookSourceImportFilter(it, BookSourceImportStatusFilter.Invalid) }
        assertEquals(
            listOf("空地址", "正则地址", "缺主键"),
            matched.map { it.data.bookSourceName },
        )
    }

    @Test
    fun `status filter update covers existing items and duplicate filter keeps whole group`() {
        val updateMatched = items.filter { matchesBookSourceImportFilter(it, BookSourceImportStatusFilter.Update) }
        assertEquals(listOf("更新源", "已有源"), updateMatched.map { it.data.bookSourceName })

        val duplicateMatched = items.filter {
            matchesBookSourceImportFilter(it, BookSourceImportStatusFilter.InternalDuplicate)
        }
        assertEquals(listOf("组内主项", "组内次项"), duplicateMatched.map { it.data.bookSourceName })
    }

    @Test
    fun `search query matches name and url case insensitively`() {
        val byName = items.filter { matchesBookSourceImportQuery(it, "更新") }
        assertEquals(listOf("更新源"), byName.map { it.data.bookSourceName })

        val byUrl = items.filter { matchesBookSourceImportQuery(it, "HOST.example.com") }
        assertEquals(listOf("同主机冲突"), byUrl.map { it.data.bookSourceName })

        assertTrue(items.all { matchesBookSourceImportQuery(it, "   ") })
    }

    @Test
    fun `filter keeps original indexes for toggle callbacks`() {
        val reordered = items.mapIndexed { index, item -> item.copy(originalIndex = index) }.reversed()
        val indexes = filterBookSourceImportItems(
            items = reordered,
            filter = BookSourceImportStatusFilter.Invalid,
            query = "",
        )
        assertEquals(listOf(12, 11, 10), indexes.map { it.originalIndex })

        val combined = filterBookSourceImportItems(
            items = reordered,
            filter = BookSourceImportStatusFilter.All,
            query = "dup.example.com",
        )
        assertEquals(listOf(9, 8), combined.map { it.originalIndex })
    }

    @Test
    fun `filter counts ignore search query and cover every category`() {
        assertEquals(items.size, countBookSourceImportFilter(items, BookSourceImportStatusFilter.All))
        assertEquals(2, countBookSourceImportFilter(items, BookSourceImportStatusFilter.New))
        assertEquals(2, countBookSourceImportFilter(items, BookSourceImportStatusFilter.Update))
        assertEquals(5, countBookSourceImportFilter(items, BookSourceImportStatusFilter.Conflict))
        assertEquals(2, countBookSourceImportFilter(items, BookSourceImportStatusFilter.InternalDuplicate))
        assertEquals(3, countBookSourceImportFilter(items, BookSourceImportStatusFilter.Invalid))
    }
}
