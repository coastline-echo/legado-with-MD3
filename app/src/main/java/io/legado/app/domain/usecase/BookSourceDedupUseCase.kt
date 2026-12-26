package io.legado.app.domain.usecase

import io.legado.app.data.dao.BookSourceCheckRecordDao
import io.legado.app.data.repository.BookSourceLocalReferenceRepository
import io.legado.app.data.repository.BookSourceRepository
import io.legado.app.data.repository.toSnapshot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** 单次去重扫描的完整输出与对应书源快照签名，避免签名与数据读取之间发生 TOCTOU 竞态。 */
data class BookSourceDedupScanResult(
    val groups: List<BookSourceCandidateGroup>,
    val sourceSignature: String,
)

/**
 * 书源去重扫描领域用例：
 * 聚合全部书源、持久化校验快照与本地引用摘要，委托纯分析引擎执行分组与评分。
 */
class BookSourceDedupUseCase(
    private val bookSourceRepository: BookSourceRepository,
    private val checkRecordDao: BookSourceCheckRecordDao,
    private val localReferenceRepository: BookSourceLocalReferenceRepository,
) {
    suspend fun computeSignature(): String = withContext(Dispatchers.Default) {
        BookSourceDedupAnalyzer.computeSourceSignature(bookSourceRepository.getAll())
    }

    suspend fun scanWithSignature(
        checkpoint: BookSourceScanCheckpoint? = null,
        onCheckpoint: suspend (BookSourceScanCheckpoint) -> Unit = {},
        onPartialGroups: suspend (List<BookSourceCandidateGroup>) -> Unit = {},
        onProgress: suspend (BookSourceScanProgress) -> Unit = {},
    ): BookSourceDedupScanResult {
        val sources = withContext(Dispatchers.IO) { bookSourceRepository.getAll() }
        if (sources.isEmpty()) {
            val emptySignature = withContext(Dispatchers.Default) {
                BookSourceDedupAnalyzer.computeSourceSignatureFromFingerprints(emptyMap())
            }
            return BookSourceDedupScanResult(groups = emptyList(), sourceSignature = emptySignature)
        }
        val recordsByUrl = withContext(Dispatchers.IO) {
            checkRecordDao.getAll().associateBy { it.sourceUrl }
        }
        val referencesByUrl = localReferenceRepository.loadReferenceSummaries(
            sources.map { it.bookSourceUrl }
        )
        val inputs = sources.map { source ->
            val ref = referencesByUrl[source.bookSourceUrl]
            BookSourceDedupSourceInput(
                source = source,
                checkSnapshot = recordsByUrl[source.bookSourceUrl]?.toSnapshot(),
                referencedBookCount = ref?.bookCount ?: 0,
                hasCookie = ref?.hasCookie == true,
                hasVariablesOrCache = ref?.hasVariablesOrCache == true,
            )
        }
        var computedSignature = ""
        val groups = withContext(Dispatchers.Default) {
            BookSourceDedupAnalyzer.analyze(
                inputs = inputs,
                checkpoint = checkpoint,
                onCheckpoint = onCheckpoint,
                onPartialGroups = onPartialGroups,
                onProgress = onProgress,
                onSignatureComputed = { computedSignature = it },
            )
        }
        return BookSourceDedupScanResult(groups = groups, sourceSignature = computedSignature)
    }

    suspend fun scan(
        checkpoint: BookSourceScanCheckpoint? = null,
        onCheckpoint: suspend (BookSourceScanCheckpoint) -> Unit = {},
        onPartialGroups: suspend (List<BookSourceCandidateGroup>) -> Unit = {},
        onProgress: suspend (BookSourceScanProgress) -> Unit = {},
    ): List<BookSourceCandidateGroup> = scanWithSignature(
        checkpoint = checkpoint,
        onCheckpoint = onCheckpoint,
        onPartialGroups = onPartialGroups,
        onProgress = onProgress,
    ).groups
}
