package io.legado.app.domain.usecase

import android.database.sqlite.SQLiteBlobTooBigException
import io.legado.app.data.entities.BookSourceDedupScanRecord
import io.legado.app.data.repository.BookSourceDedupScanRepository
import io.legado.app.data.repository.decodeBookSourceDedupScanJson
import io.legado.app.data.repository.encodeBookSourceDedupScanJson
import io.legado.app.utils.GSON
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/** 瘦身持久化候选成员（不序列化完整 BookSource 实体，避免超 CursorWindow 2MB 限制）。 */
data class PersistedBookSourceDedupMember(
    val sourceUrl: String,
    val sourceName: String = "",
    val score: Int = 0,
    val checkStatus: BookSourceCheckEffectiveStatus? = null,
    val referencedBookCount: Int = 0,
    val hasCookie: Boolean = false,
    val hasVariablesOrCache: Boolean = false,
    val evidenceTypes: List<BookSourceMatchType> = emptyList(),
    val relationshipEvidence: List<BookSourceRelationshipEvidence> = emptyList(),
    val reasons: List<BookSourceRecommendationReason> = emptyList(),
)

/** 瘦身持久化候选分组视图。 */
data class PersistedBookSourceDedupGroup(
    val matchType: BookSourceMatchType,
    val level: BookSourceMatchLevel = BookSourceMatchLevel.WeakHint,
    val recommendedUrl: String,
    val sources: List<PersistedBookSourceDedupMember> = emptyList(),
)

/** 已持久化去重扫描结果的读取视图。 */
data class PersistedBookSourceDedupScan(
    val status: String,
    val sourceSignature: String,
    val groups: List<PersistedBookSourceDedupGroup>,
    val hasCheckpoint: Boolean,
    val isStale: Boolean,
    val updatedAt: Long,
)

fun BookSourceCandidateGroup.toPersistedDto(): PersistedBookSourceDedupGroup =
    PersistedBookSourceDedupGroup(
        matchType = matchType,
        level = level,
        recommendedUrl = recommendation.sourceUrl,
        sources = sources.map { profile ->
            PersistedBookSourceDedupMember(
                sourceUrl = profile.source.bookSourceUrl,
                sourceName = profile.source.bookSourceName,
                score = profile.score,
                checkStatus = profile.checkStatus,
                referencedBookCount = profile.referencedBookCount,
                hasCookie = profile.hasCookie,
                hasVariablesOrCache = profile.hasVariablesOrCache,
                evidenceTypes = profile.evidenceTypes,
                relationshipEvidence = profile.relationshipEvidence,
                reasons = profile.reasons,
            )
        },
    )

/**
 * 书源去重扫描执行器：
 * 负责断点持久化、瘦身结果 gzip 压缩存储以及取消/失败时保留历史完整结果。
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
    }

    /** 仅读取并解压持久化结果快照，不计算全库签名，供首屏毫秒级展示结果。 */
    suspend fun loadPersistedSnapshot(): PersistedBookSourceDedupScan? {
        val record = safeGetRecord() ?: return null
        // 分组算法升级后旧结果一律作废，避免展示缺少新分组类型的过期结论。
        if (record.algorithmVersion != SCAN_ALGORITHM_VERSION) return null
        val groups = withContext(Dispatchers.Default) { decodeGroups(record.resultJson) }
        return PersistedBookSourceDedupScan(
            status = record.status,
            sourceSignature = record.sourceSignature,
            groups = groups,
            hasCheckpoint = !record.checkpointJson.isNullOrBlank(),
            isStale = false,
            updatedAt = record.updatedAt,
        )
    }

    /** 独立计算当前书源集合签名并与持久化签名比对，判定结果是否过期。 */
    suspend fun isSignatureStale(persistedSignature: String): Boolean {
        if (persistedSignature.isBlank()) return false
        val currentSignature = dedupUseCase.computeSignature()
        return persistedSignature != currentSignature
    }

    suspend fun loadPersisted(): PersistedBookSourceDedupScan? {
        val snapshot = loadPersistedSnapshot() ?: return null
        return snapshot.copy(isStale = isSignatureStale(snapshot.sourceSignature))
    }

    suspend fun discardCheckpoint() {
        val existing = safeGetRecord() ?: return
        withContext(Dispatchers.IO) {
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
    }

    suspend fun run(
        resumeFromCheckpoint: Boolean,
        onProgress: (BookSourceScanProgress) -> Unit = {},
        onPartialGroups: (List<PersistedBookSourceDedupGroup>) -> Unit = {},
    ): List<PersistedBookSourceDedupGroup> {
        val existing = safeGetRecord()
        val preservedResultJson = existing?.resultJson
        var latestCheckpointJson = if (resumeFromCheckpoint) existing?.checkpointJson else null
        val initialCheckpoint = withContext(Dispatchers.Default) {
            if (resumeFromCheckpoint) decodeCheckpoint(latestCheckpointJson) else null
        }
        var activeSignature = existing?.sourceSignature.orEmpty()
        var lastPhase: String? = BookSourceScanPhase.Indexing.name
        var lastCompleted = 0
        var lastTotal = 0

        withContext(Dispatchers.IO) {
            scanRepository.save(
                BookSourceDedupScanRecord(
                    status = STATUS_RUNNING,
                    phase = lastPhase,
                    completed = 0,
                    total = 0,
                    sourceSignature = activeSignature,
                    algorithmVersion = SCAN_ALGORITHM_VERSION,
                    resultJson = preservedResultJson,
                    checkpointJson = latestCheckpointJson,
                    updatedAt = System.currentTimeMillis(),
                )
            )
        }

        return try {
            val scanResult = dedupUseCase.scanWithSignature(
                checkpoint = initialCheckpoint,
                onCheckpoint = { checkpoint ->
                    activeSignature = checkpoint.sourceSignature
                    val encodedCp = withContext(Dispatchers.Default) {
                        encodeBookSourceDedupScanJson(GSON.toJson(checkpoint))
                    }
                    latestCheckpointJson = encodedCp
                    withContext(Dispatchers.IO) {
                        scanRepository.save(
                            BookSourceDedupScanRecord(
                                status = STATUS_RUNNING,
                                phase = lastPhase,
                                completed = lastCompleted,
                                total = lastTotal,
                                sourceSignature = activeSignature,
                                algorithmVersion = SCAN_ALGORITHM_VERSION,
                                resultJson = preservedResultJson,
                                checkpointJson = encodedCp,
                                updatedAt = System.currentTimeMillis(),
                            )
                        )
                    }
                },
                onPartialGroups = { partial ->
                    onPartialGroups(partial.map { it.toPersistedDto() })
                },
                onProgress = { progress ->
                    lastPhase = progress.phase.name
                    lastCompleted = progress.completed
                    lastTotal = progress.total
                    onProgress(progress)
                },
            )
            activeSignature = scanResult.sourceSignature
            val slimGroups = scanResult.groups.map { it.toPersistedDto() }
            val encodedResult = withContext(Dispatchers.Default) {
                encodeBookSourceDedupScanJson(GSON.toJson(slimGroups))
            }
            withContext(Dispatchers.IO) {
                scanRepository.save(
                    BookSourceDedupScanRecord(
                        status = STATUS_COMPLETED,
                        phase = BookSourceScanPhase.Finalizing.name,
                        completed = lastTotal,
                        total = lastTotal,
                        sourceSignature = activeSignature,
                        algorithmVersion = SCAN_ALGORITHM_VERSION,
                        resultJson = encodedResult,
                        checkpointJson = null,
                        updatedAt = System.currentTimeMillis(),
                    )
                )
            }
            slimGroups
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable + Dispatchers.IO) {
                scanRepository.save(
                    BookSourceDedupScanRecord(
                        status = STATUS_CANCELLED,
                        phase = lastPhase,
                        completed = lastCompleted,
                        total = lastTotal,
                        sourceSignature = activeSignature,
                        algorithmVersion = SCAN_ALGORITHM_VERSION,
                        resultJson = preservedResultJson,
                        checkpointJson = latestCheckpointJson,
                        updatedAt = System.currentTimeMillis(),
                    )
                )
            }
            throw cancelled
        } catch (error: Throwable) {
            withContext(NonCancellable + Dispatchers.IO) {
                scanRepository.save(
                    BookSourceDedupScanRecord(
                        status = STATUS_FAILED,
                        phase = lastPhase,
                        completed = lastCompleted,
                        total = lastTotal,
                        sourceSignature = activeSignature,
                        algorithmVersion = SCAN_ALGORITHM_VERSION,
                        resultJson = preservedResultJson,
                        checkpointJson = latestCheckpointJson,
                        updatedAt = System.currentTimeMillis(),
                    )
                )
            }
            throw error
        }
    }

    private suspend fun safeGetRecord(): BookSourceDedupScanRecord? = withContext(Dispatchers.IO) {
        runCatching { scanRepository.get() }.getOrElse { error ->
            if (error is SQLiteBlobTooBigException) {
                runCatching { scanRepository.clear() }
                null
            } else {
                throw error
            }
        }
    }

    private fun decodeGroups(raw: String?): List<PersistedBookSourceDedupGroup> {
        if (raw.isNullOrBlank()) return emptyList()
        val json = decodeBookSourceDedupScanJson(raw)
        val slim = runCatching {
            GSON.fromJson(json, Array<PersistedBookSourceDedupGroup>::class.java)?.toList()
        }.getOrNull()
        if (slim != null && slim.all { !it.recommendedUrl.isNullOrBlank() && it.sources.isNotEmpty() }) {
            return slim
        }
        // 兼容旧版完整 BookSourceCandidateGroup 快照
        return runCatching {
            GSON.fromJson(json, Array<BookSourceCandidateGroup>::class.java)
                ?.map { it.toPersistedDto() }
                .orEmpty()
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
