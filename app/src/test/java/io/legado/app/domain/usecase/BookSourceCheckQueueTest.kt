package io.legado.app.domain.usecase

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import io.legado.app.domain.gateway.BookSourceCheckStatus
import io.legado.app.domain.gateway.BookSourceCheckResult
import io.legado.app.utils.GSON
import org.junit.Test

class BookSourceCheckQueueTest {
    @Test
    fun `queued and active source ids are removed from a new request`() {
        assertEquals(
            setOf("d"),
            deduplicateBookSourceCheckIds(
                requestedIds = setOf("a", "b", "c", "d"),
                activeIds = setOf("a"),
                queuedIds = setOf("b", "c"),
            ),
        )
    }

    @Test
    fun `empty request remains empty`() {
        assertEquals(emptySet<String>(), deduplicateBookSourceCheckIds(emptySet(), emptySet(), emptySet()))
    }

    @Test
    fun `expired check results are terminal`() {
        assertTrue(BookSourceCheckStatus.Expired.isTerminal)
    }

    @Test
    fun `scan checkpoint round trips completion and relation edges`() {
        val checkpoint = BookSourceScanCheckpoint(
            sourceSignature = "sig",
            structureProcessedUrls = listOf("a", "b"),
            structureEdges = mapOf("a" to listOf("b")),
            structureComplete = true,
            nameProcessedUrls = listOf("a"),
            nameEdges = mapOf("a" to listOf("b")),
            nameComplete = false,
            algorithmVersion = 2,
            sourceFingerprints = mapOf("a" to "fp-a", "b" to "fp-b"),
        )
        val restored = GSON.fromJson(GSON.toJson(checkpoint), BookSourceScanCheckpoint::class.java)
        assertEquals(checkpoint, restored)
    }

    @Test
    fun `checkpoint preserves per-source fingerprints for incremental reuse`() {
        val checkpoint = BookSourceScanCheckpoint(
            sourceSignature = "old",
            sourceFingerprints = mapOf("unchanged" to "fp-1"),
            structureProcessedUrls = listOf("unchanged"),
        )
        val restored = GSON.fromJson(GSON.toJson(checkpoint), BookSourceScanCheckpoint::class.java)
        assertEquals("fp-1", restored.sourceFingerprints["unchanged"])
    }

    @Test
    fun `check result becomes stale when source settings or keyword changes`() {
        val result = BookSourceCheckResult(
            status = BookSourceCheckStatus.Succeeded,
            sourceFingerprint = "source-v1",
            keyword = "旧关键词",
            settingsFingerprint = "settings-v1",
        )
        assertTrue(isBookSourceCheckResultStale(result, "source-v2", "旧关键词", "settings-v1"))
        assertTrue(isBookSourceCheckResultStale(result, "source-v1", "新关键词", "settings-v1"))
        assertTrue(isBookSourceCheckResultStale(result, "source-v1", "旧关键词", "settings-v2"))
        assertEquals(false, isBookSourceCheckResultStale(result, "source-v1", "旧关键词", "settings-v1"))
    }
}
