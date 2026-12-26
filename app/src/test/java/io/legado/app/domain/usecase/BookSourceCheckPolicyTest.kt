package io.legado.app.domain.usecase

import io.legado.app.data.entities.BookSource
import io.legado.app.data.entities.rule.SearchRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BookSourceCheckPolicyTest {

    private fun sampleSource(
        url: String = "https://api.example.com",
        name: String = "源A",
        group: String = "分组1",
        searchUrl: String = "/search?q={{key}}",
        header: String? = null,
        jsLib: String? = null,
    ) = BookSource(
        bookSourceUrl = url,
        bookSourceName = name,
        bookSourceGroup = group,
        searchUrl = searchUrl,
        header = header,
        jsLib = jsLib,
        ruleSearch = SearchRule(bookList = "//div"),
    )

    @Test
    fun `acceptance 3 incremental checks keep earlier results and preserve completed items on cancel`() {
        val stateAfterA = mergeIncrementalCheckSnapshots(emptyMap(), setOf("A")) +
            ("A" to BookSourceCheckSnapshot(BookSourceCheckEffectiveStatus.Succeeded, sourceFingerprint = "fpA"))

        val stateBeforeB = mergeIncrementalCheckSnapshots(stateAfterA, setOf("B"))
        assertEquals(BookSourceCheckEffectiveStatus.Succeeded, stateBeforeB["A"]?.status)
        assertEquals(BookSourceCheckEffectiveStatus.Pending, stateBeforeB["B"]?.status)

        val stateAfterB = stateBeforeB +
            ("B" to BookSourceCheckSnapshot(BookSourceCheckEffectiveStatus.Succeeded, sourceFingerprint = "fpB"))

        val batchCD = mergeIncrementalCheckSnapshots(stateAfterB, setOf("C", "D")) +
            ("C" to BookSourceCheckSnapshot(BookSourceCheckEffectiveStatus.Succeeded, sourceFingerprint = "fpC"))
        val cancelledState = finalizeInterruptedCheckSnapshots(
            existing = batchCD,
            batchIds = setOf("C", "D"),
            completedNormally = false,
        )

        assertEquals(BookSourceCheckEffectiveStatus.Succeeded, cancelledState["A"]?.status)
        assertEquals(BookSourceCheckEffectiveStatus.Succeeded, cancelledState["B"]?.status)
        assertEquals(BookSourceCheckEffectiveStatus.Succeeded, cancelledState["C"]?.status)
        assertEquals(BookSourceCheckEffectiveStatus.Cancelled, cancelledState["D"]?.status)
    }

    @Test
    fun `acceptance 4 editing display fields keeps fingerprint valid while behavior edits expire result`() {
        val base = sampleSource()
        val baseFp = base.behaviorFingerprint()
        val snapshot = BookSourceCheckSnapshot(
            status = BookSourceCheckEffectiveStatus.Succeeded,
            sourceFingerprint = baseFp,
        )

        val displayEdited = base.copy(
            bookSourceName = "新名称",
            bookSourceGroup = "新分组",
            customOrder = 99,
            enabled = false,
            bookSourceComment = "备注",
        )
        assertEquals(baseFp, displayEdited.behaviorFingerprint())
        assertFalse(isBookSourceCheckSnapshotStale(snapshot, displayEdited.behaviorFingerprint()))
        assertEquals(
            BookSourceCheckEffectiveStatus.Succeeded,
            resolveEffectiveCheckStatus(snapshot, displayEdited.behaviorFingerprint()),
        )

        val searchEdited = base.copy(searchUrl = "/v2/search?q={{key}}")
        val ruleEdited = base.copy(ruleSearch = SearchRule(bookList = "//ul"))
        val headerEdited = base.copy(header = """{"User-Agent":"custom"}""")
        val jsEdited = base.copy(jsLib = "function helper() { return 1; }")

        listOf(searchEdited, ruleEdited, headerEdited, jsEdited).forEach { modified ->
            val fp = modified.behaviorFingerprint()
            assertNotEquals(baseFp, fp)
            assertTrue(isBookSourceCheckSnapshotStale(snapshot, fp))
            assertEquals(
                BookSourceCheckEffectiveStatus.Expired,
                resolveEffectiveCheckStatus(snapshot, fp),
            )
        }

        // 重新校验后写入新指纹，状态恢复有效
        val rechecked = snapshot.copy(sourceFingerprint = searchEdited.behaviorFingerprint())
        assertEquals(
            BookSourceCheckEffectiveStatus.Succeeded,
            resolveEffectiveCheckStatus(rechecked, searchEdited.behaviorFingerprint()),
        )
    }

    @Test
    fun `deduplicateBookSourceCheckIds removes active and queued ids`() {
        val newIds = deduplicateBookSourceCheckIds(
            requestedIds = setOf("A", "B", "C", "D"),
            activeIds = setOf("A"),
            queuedIds = setOf("C"),
        )
        assertEquals(setOf("B", "D"), newIds)
    }

    @Test
    fun `toLowerHexString matches format hex encoding`() {
        val sample = byteArrayOf(0x00, 0x0f, 0x10, 0xab.toByte(), 0xff.toByte())
        val expected = sample.joinToString("") { "%02x".format(it) }
        assertEquals(expected, sample.toLowerHexString())

        val fp = sampleSource().behaviorFingerprint()
        assertEquals(64, fp.length)
        assertTrue(fp.all { it in '0'..'9' || it in 'a'..'f' })
    }
}
