package io.legado.app.service

import io.legado.app.data.entities.BookSourceDedupScanRecord
import io.legado.app.data.repository.BookSourceDedupScanRepository
import io.legado.app.domain.usecase.BookSourceCandidateGroup
import io.legado.app.domain.usecase.BookSourceScanCheckpoint
import io.legado.app.domain.usecase.BookSourceScanProgress
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import io.legado.app.utils.GSON
import org.junit.Assert.assertEquals
import org.junit.Test

class BookSourceDedupScanRunnerTest {
    @Test
    fun `complete record is reused without scanning`() = runTest {
        val repository = FakeScanRepository(BookSourceDedupScanRecord(status = "Complete", sourceSignature = "sig", resultJson = "[]"))
        val engine = FakeScanEngine(signature = "sig")
        assertEquals(BookSourceDedupScanRunner.RunResult.Completed, runner(engine, repository).run())
        assertEquals(0, engine.scanCalls)
    }

    @Test
    fun `failed engine records failed state`() = runTest {
        val repository = FakeScanRepository()
        val engine = FakeScanEngine(signature = "sig", failure = IllegalStateException("boom"))
        assertEquals(BookSourceDedupScanRunner.RunResult.Failed, runner(engine, repository).run())
        assertEquals("Failed", repository.records.last().status)
    }

    @Test
    fun `cancelled engine preserves cancelled state`() = runTest {
        val repository = FakeScanRepository()
        val engine = FakeScanEngine(signature = "sig", failure = CancellationException("cancel"))
        assertEquals(BookSourceDedupScanRunner.RunResult.Cancelled, runner(engine, repository).run())
        assertEquals("Cancelled", repository.records.last().status)
    }

    @Test
    fun `saved checkpoint is passed back to engine`() = runTest {
        val checkpoint = BookSourceScanCheckpoint(sourceSignature = "old", algorithmVersion = 1)
        val repository = FakeScanRepository(BookSourceDedupScanRecord(
            status = "Cancelled", sourceSignature = "old",
            checkpointJson = GSON.toJson(checkpoint),
        ))
        val engine = FakeScanEngine(signature = "new")
        assertEquals(BookSourceDedupScanRunner.RunResult.Completed, runner(engine, repository).run())
        assertEquals(checkpoint, engine.receivedCheckpoint)
        assertEquals("Complete", repository.records.last().status)
        assertEquals(null, repository.records.last().checkpointJson)
    }

    private class FakeScanRepository(initial: BookSourceDedupScanRecord? = null) : BookSourceDedupScanRepository {
        val records = mutableListOf<BookSourceDedupScanRecord>()
        init { initial?.let(records::add) }
        override suspend fun get() = records.lastOrNull()
        override fun flow(): Flow<BookSourceDedupScanRecord?> = emptyFlow()
        override suspend fun save(record: BookSourceDedupScanRecord) { records += record }
    }

    private fun runner(engine: FakeScanEngine, repository: FakeScanRepository) = BookSourceDedupScanRunner(
        currentSourceSignature = engine::currentSourceSignature,
        scan = engine::scan,
        repository = repository,
    )

    private class FakeScanEngine(
        private val signature: String,
        private val failure: Exception? = null,
    ) {
        var scanCalls = 0
        var receivedCheckpoint: BookSourceScanCheckpoint? = null
        suspend fun currentSourceSignature() = signature
        suspend fun scan(checkpoint: BookSourceScanCheckpoint?, onCheckpoint: suspend (BookSourceScanCheckpoint) -> Unit, onPartialGroups: suspend (List<BookSourceCandidateGroup>) -> Unit, onProgress: suspend (BookSourceScanProgress) -> Unit): List<BookSourceCandidateGroup> {
            scanCalls++
            receivedCheckpoint = checkpoint
            failure?.let { throw it }
            return emptyList()
        }
    }
}
