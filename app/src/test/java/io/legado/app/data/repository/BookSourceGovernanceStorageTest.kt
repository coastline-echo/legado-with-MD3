package io.legado.app.data.repository

import io.legado.app.data.entities.BookSource
import io.legado.app.data.entities.BookSourceCheckRecord
import io.legado.app.data.entities.rule.SearchRule
import io.legado.app.domain.usecase.BookSourceCheckEffectiveStatus
import io.legado.app.domain.usecase.BookSourceCheckSnapshot
import io.legado.app.domain.usecase.BookSourceCheckStage
import io.legado.app.domain.usecase.behaviorFingerprint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BookSourceGovernanceStorageTest {

    @Test
    fun `check record round trips snapshot with stages resolvedUrl and fingerprint`() {
        val source = BookSource(
            bookSourceUrl = "https://api.example.com/books",
            bookSourceName = "示例书源",
            searchUrl = "/search?q={{key}}",
            respondTime = 320L,
            ruleSearch = SearchRule(bookList = "//div"),
        )
        val snapshot = BookSourceCheckSnapshot(
            status = BookSourceCheckEffectiveStatus.Succeeded,
            detail = null,
            stageStatuses = mapOf(
                BookSourceCheckStage.Search to BookSourceCheckEffectiveStatus.Succeeded,
                BookSourceCheckStage.SearchInfo to BookSourceCheckEffectiveStatus.Succeeded,
                BookSourceCheckStage.SearchToc to BookSourceCheckEffectiveStatus.Failed,
                BookSourceCheckStage.Login to BookSourceCheckEffectiveStatus.Succeeded,
            ),
            sourceFingerprint = source.behaviorFingerprint(),
            resolvedUrl = "https://cdn.example.com/books",
            keyword = "凡人",
            settingsFingerprint = """{"timeoutMillis":60000}""",
            checkedAt = 1_700_000_000_000L,
        )

        val record = snapshot.toRecord(source)
        assertEquals(source.bookSourceUrl, record.sourceUrl)
        assertEquals(320L, record.responseTime)
        assertEquals("https://cdn.example.com/books", record.resolvedUrl)

        val restored = record.toSnapshot()
        assertEquals(snapshot.status, restored.status)
        assertEquals(snapshot.stageStatuses, restored.stageStatuses)
        assertEquals(snapshot.sourceFingerprint, restored.sourceFingerprint)
        assertEquals(snapshot.resolvedUrl, restored.resolvedUrl)
        assertEquals(snapshot.keyword, restored.keyword)
        assertEquals(snapshot.settingsFingerprint, restored.settingsFingerprint)
        assertEquals(snapshot.checkedAt, restored.checkedAt)
    }

    @Test
    fun `unknown persisted status falls back safely to Failed`() {
        val record = BookSourceCheckRecord(
            sourceUrl = "https://api.example.com",
            checkedAt = 100L,
            sourceFingerprint = "fp",
            overallStatus = "LEGACY_UNKNOWN_STATUS",
            searchStatus = "WEIRD_STAGE_STATUS",
        )

        val restored = record.toSnapshot()
        assertEquals(BookSourceCheckEffectiveStatus.Failed, restored.status)
        assertEquals(
            BookSourceCheckEffectiveStatus.Failed,
            restored.stageStatuses[BookSourceCheckStage.Search],
        )
    }

    @Test
    fun `dedup scan storage compresses large json and rejects invalid snapshots`() {
        val largeJson = buildString {
            append('[')
            repeat(500) { index ->
                if (index > 0) append(',')
                append("""{"url":"https://source-$index.example.com","score":42}""")
            }
            append(']')
        }

        val encoded = encodeBookSourceDedupScanJson { it.write(largeJson) }
        assertTrue(encoded.startsWith("gz:"))
        assertTrue(encoded.length < largeJson.length)
        assertEquals(largeJson, decodeBookSourceDedupScanJson(encoded) { it.readText() })

        listOf("[]", "gz:broken").forEach { invalid ->
            assertTrue(runCatching { decodeBookSourceDedupScanJson(invalid) { it.readText() } }.isFailure)
        }
    }

    @Test
    fun `variable keys distinguish overlapping source and variable names`() {
        val owners = setOf("a", "a_b")
        assertEquals(null, io.legado.app.data.entities.migratedVariableKey("v_a_b_token", owners))
        assertEquals("v2_1_a_token", io.legado.app.data.entities.migratedVariableKey("v_a_token", owners))
        assertEquals("v2_3_a_b_token", io.legado.app.data.entities.sourceVariableKey("a_b", "token"))
    }
}
