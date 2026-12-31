package io.legado.app.ui.widget.components.importComponents

import io.legado.app.data.entities.BookSource
import io.legado.app.data.entities.rule.SearchRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ImportJsonDraftTest {
    @Test
    fun editsAccumulateEvenWhenSourceIdentityIsUnchanged() {
        val source = BookSource(
            bookSourceUrl = "https://example.org", bookSourceName = "A",
            bookSourceGroup = "one", ruleSearch = SearchRule(bookList = "old"),
        )
        val draft = ImportJsonDraft(source)
        draft.change("bookSourceName", "B")
        draft.change("bookSourceGroup", "two")
        draft.change("ruleSearch", "{bad}")
        draft.change("enabled", "false")
        assertTrue("ruleSearch" in draft.errors)
        draft.change("ruleSearch", """{"bookList":"new"}""")
        assertTrue(draft.errors.isEmpty())
        assertEquals("B", draft.value.bookSourceName)
        assertEquals("two", draft.value.bookSourceGroup)
        assertEquals(false, draft.value.enabled)
        assertEquals("new", draft.value.ruleSearch?.bookList)
        assertEquals("A", source.bookSourceName)
    }
}
