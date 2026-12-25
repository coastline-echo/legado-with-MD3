package io.legado.app.domain.usecase

import io.legado.app.data.entities.BookSourceDedupScanRecord
import io.legado.app.data.repository.BookSourceDedupScanRepository
import io.legado.app.data.repository.decodeBookSourceDedupScanJson
import io.legado.app.data.repository.encodeBookSourceDedupScanJson
import io.legado.app.utils.GSON
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/** 已持久化去重扫描结果的读取视图。 */
data class PersistedBookSourceDedupScan(
    val status: String,
    val sourceSignature: String,
    val groups: List<BookSourceCandidateGroup>,
    val hasCheckpoint: Boolean,
    val isStale: Boolean,
    val updatedAt: Long,
)

/**
 * 书源去重扫描执行器：
 * 负责断点持久化、gzip 压缩存储结果以及取消/失败时保留历史完整结果。
 */
class BookSourceDedupScanRunner(
    private val dedupUseCase: BookSourceDedupUseCase,
    private val scanRepository: BookSourceDedupScanRepository,
) {
    companion object {
        const val STATUS_RUNNING = "RUNNING"
        const val STATUS_COMPLETED = "COMPLETED"
        const val STATUS_CANCELLED = "CANCELLED"
        const val STATUS_FAILED = "FAILED"
        private const val ALGORITHM_VERSION = 2
    }

    suspend fun loadPersisted(): PersistedBookSourceDedupScan? {
        val record = scanRepository.get() ?: return null
        val groups = decodeGroups(record.resultJson)
        val currentSignature = dedupUseCase.computeSignature()
        return PersistedBookSourceDedupScan(
            status = record.status,
            sourceSignature = record.sourceSignature,
            groups = groups,
            hasCheckpoint = !record.checkpointJson.isNullOrBlank(),
            isStale = record.sourceSignature.isNotBlank() && record.sourceSignature != currentSignature,
            updatedAt = record.updatedAt,
        )
    }

    suspend fun discardCheckpoint() {
        val existing = scanRepository.get() ?: return
        if (existing.resultJson.isNullOrBlank()) {
            scanRepository.clear()
        } else {
            scanRepository.save(
                existing.copy(
                    status = STATUS_COMPLETED,
                    phase = null,
                    checkpointJson = null,
                    updatedAt = System.currentTimeMillis(),
                )
            )
        }
    }

    suspend fun run(
        resumeFromCheckpoint: Boolean,
        onProgress: (BookSourceScanProgress) -> Unit = {},
        onPartialGroups: (List<BookSourceCandidateGroup>) -> Unit = {},
    ): List<BookSourceCandidateGroup> {
        val existing = scanRepository.get()
        val preservedResultJson = existing?.resultJson
        var latestCheckpointJson = if (resumeFromCheckpoint) existing?.checkpointJson else null
        val initialCheckpoint = if (resumeFromCheckpoint) {
            decodeCheckpoint(latestCheckpointJson)
        } else {
            null
        }
        val signature = dedupUseCase.computeSignature()
        var lastPhase: String? = BookSourceScanPhase.Indexing.name
        var lastCompleted = 0
        var lastTotal = 0

        scanRepository.save(
            BookSourceDedupScanRecord(
                status = STATUS_RUNNING,
                phase = lastPhase,
                completed = 0,
                total = 0,
                sourceSignature = signature,
                algorithmVersion = ALGORITHM_VERSION,
                resultJson = preservedResultJson,
                checkpointJson = latestCheckpointJson,
                updatedAt = System.currentTimeMillis(),
            )
        )

        return try {
            val groups = dedupUseCase.scan(
                checkpoint = initialCheckpoint,
                onCheckpoint = { checkpoint ->
                    latestCheckpointJson = encodeBookSourceDedupScanJson(GSON.toJson(checkpoint))
                    scanRepository.save(
                        BookSourceDedupScanRecord(
                            status = STATUS_RUNNING,
                            phase = lastPhase,
                            completed = lastCompleted,
                            total = lastTotal,
                            sourceSignature = signature,
                            algorithmVersion = ALGORITHM_VERSION,
                            resultJson = preservedResultJson,
                            checkpointJson = latestCheckpointJson,
                            updatedAt = System.currentTimeMillis(),
                        )
                    )
                },
                onPartialGroups = { partial ->
                    onPartialGroups(partial)
                },
                onProgress = { progress ->
                    lastPhase = progress.phase.name
                    lastCompleted = progress.completed
                    lastTotal = progress.total
                    onProgress(progress)
                },
            )
            val encodedResult = encodeBookSourceDedupScanJson(GSON.toJson(groups))
            scanRepository.save(
                BookSourceDedupScanRecord(
                    status = STATUS_COMPLETED,
                    phase = BookSourceScanPhase.Finalizing.name,
                    completed = lastTotal,
                    total = lastTotal,
                    sourceSignature = signature,
                    algorithmVersion = ALGORITHM_VERSION,
                    resultJson = encodedResult,
                    checkpointJson = null,
                    updatedAt = System.currentTimeMillis(),
                )
            )
            groups
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) {
                scanRepository.save(
                    BookSourceDedupScanRecord(
                        status = STATUS_CANCELLED,
                        phase = lastPhase,
                        completed = lastCompleted,
                        total = lastTotal,
                        sourceSignature = signature,
                        algorithmVersion = ALGORITHM_VERSION,
                        resultJson = preservedResultJson,
                        checkpointJson = latestCheckpointJson,
                        updatedAt = System.currentTimeMillis(),
                    )
                )
            }
            throw cancelled
        } catch (error: Throwable) {
            withContext(NonCancellable) {
                scanRepository.save(
                    BookSourceDedupScanRecord(
                        status = STATUS_FAILED,
                        phase = lastPhase,
                        completed = lastCompleted,
                        total = lastTotal,
                        sourceSignature = signature,
                        algorithmVersion = ALGORITHM_VERSION,
                        resultJson = preservedResultJson,
                        checkpointJson = latestCheckpointJson,
                        updatedAt = System.currentTimeMillis(),
                    )
                )
            }
            throw error
        }
    }

    private fun decodeGroups(raw: String?): List<BookSourceCandidateGroup> {
        if (raw.isNullOrBlank()) return emptyList()
        val json = decodeBookSourceDedupScanJson(raw)
        return runCatching {
            GSON.fromJson(json, Array<BookSourceCandidateGroup>::class.java)?.toList().orEmpty()
        }.getOrDefault(emptyList())
    }

    private fun decodeCheckpoint(raw: String?): BookSourceScanCheckpoint? {
        if (raw.isNullOrBlank()) return null
        val json = decodeBookSourceDedupScanJson(raw)
        return runCatching {
            GSON.fromJson(json, BookSourceScanCheckpoint::class.java)
        }.getOrNull()
    }
}
