package io.legado.app.service

import io.legado.app.data.entities.BookSourceDedupScanRecord
import io.legado.app.data.repository.BookSourceDedupScanRepository
import io.legado.app.data.repository.decodeBookSourceDedupScanJson
import io.legado.app.data.repository.encodeBookSourceDedupScanJson
import io.legado.app.domain.usecase.BookSourceDedupUseCase
import io.legado.app.domain.usecase.BookSourceScanCheckpoint
import io.legado.app.utils.GSON
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/** 去重扫描执行器；与 WorkManager 生命周期解耦，便于测试恢复、取消和失败流程。 */
class BookSourceDedupScanRunner(
    private val currentSourceSignature: suspend () -> String,
    private val scan: suspend (
        BookSourceScanCheckpoint?,
        suspend (BookSourceScanCheckpoint) -> Unit,
        suspend (List<io.legado.app.domain.usecase.BookSourceCandidateGroup>) -> Unit,
        suspend (io.legado.app.domain.usecase.BookSourceScanProgress) -> Unit,
    ) -> List<io.legado.app.domain.usecase.BookSourceCandidateGroup>,
    private val repository: BookSourceDedupScanRepository,
) {
    suspend fun run(): RunResult = withContext(Dispatchers.Default) {
        val saved = repository.get()
        val signature = currentSourceSignature()
        if (saved?.status == "Complete" && saved.sourceSignature == signature && !saved.resultJson.isNullOrBlank()) {
            return@withContext RunResult.Completed
        }
        val checkpoint = saved?.checkpointJson?.let {
            runCatching { GSON.fromJson(decodeBookSourceDedupScanJson(it), BookSourceScanCheckpoint::class.java) }.getOrNull()
        }
        var record = (saved ?: BookSourceDedupScanRecord(status = "Running", algorithmVersion = 1)).copy(
            status = "Running", sourceSignature = signature, updatedAt = System.currentTimeMillis()
        )
        repository.save(record)
        var lastProgressAt = 0L
        return@withContext try {
            val groups = scan(checkpoint, { value ->
                    record = record.copy(status = "Running", sourceSignature = value.sourceSignature,
                        algorithmVersion = value.algorithmVersion,
                        checkpointJson = encodeBookSourceDedupScanJson(GSON.toJson(value)), updatedAt = System.currentTimeMillis())
                    repository.save(record)
                }, { value ->
                    record = record.copy(status = "Running", resultJson = encodeBookSourceDedupScanJson(GSON.toJson(value)), updatedAt = System.currentTimeMillis())
                    repository.save(record)
                }, { value ->
                    val now = System.currentTimeMillis()
                    if (!shouldPersistDedupProgress(lastProgressAt, now, value.completed, value.total)) return@scan
                    lastProgressAt = now
                    record = record.copy(status = "Running", phase = value.phase.name, completed = value.completed, total = value.total, updatedAt = now)
                    repository.save(record)
                })
            record = record.copy(status = "Complete", resultJson = encodeBookSourceDedupScanJson(GSON.toJson(groups)), checkpointJson = null, updatedAt = System.currentTimeMillis())
            repository.save(record)
            RunResult.Completed
        } catch (error: CancellationException) {
            withContext(NonCancellable) {
                repository.save(record.copy(status = "Cancelled", updatedAt = System.currentTimeMillis()))
            }
            RunResult.Cancelled
        } catch (error: Exception) {
            withContext(NonCancellable) {
                repository.save(record.copy(status = "Failed", updatedAt = System.currentTimeMillis()))
            }
            RunResult.Failed
        }
    }

    enum class RunResult { Completed, Cancelled, Failed }
}
