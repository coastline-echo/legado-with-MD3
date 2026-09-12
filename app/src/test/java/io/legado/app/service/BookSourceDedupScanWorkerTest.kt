package io.legado.app.service

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BookSourceDedupScanWorkerTest {
    @Test
    fun `progress is throttled until interval`() {
        assertFalse(shouldPersistDedupProgress(1_000L, 1_200L, 2, 10))
        assertTrue(shouldPersistDedupProgress(1_000L, 1_300L, 2, 10))
    }

    @Test
    fun `final progress is always persisted`() {
        assertTrue(shouldPersistDedupProgress(1_000L, 1_001L, 10, 10))
    }

    @Test
    fun `scan retries are capped`() {
        assertTrue(shouldRetryDedupScan(0))
        assertTrue(shouldRetryDedupScan(2))
        assertFalse(shouldRetryDedupScan(3))
    }

    @Test
    fun `manual scan uses stable unique work name`() {
        assertTrue(BookSourceDedupScanWorker.manualWorkNameForTest() == "book_source_dedup_scan_manual")
    }

}
