package io.legado.app.domain.usecase

import io.legado.app.data.dao.BookSourceCheckRecordDao
import io.legado.app.data.repository.BookSourceLocalReferenceRepository
import io.legado.app.data.repository.BookSourceRepository
import io.legado.app.data.repository.toSnapshot

/**
 * 书源去重扫描领域用例：
 * 聚合全部书源、持久化校验快照与本地引用摘要，委托纯分析引擎执行分组与评分。
 */
class BookSourceDedupUseCase(
    private val bookSourceRepository: BookSourceRepository,
    private val checkRecordDao: BookSourceCheckRecordDao,
    private val localReferenceRepository: BookSourceLocalReferenceRepository,
) {
    suspend fun computeSignature(): String =
        BookSourceDedupAnalyzer.computeSourceSignature(bookSourceRepository.getAll())

    suspend fun scan(
        checkpoint: BookSourceScanCheckpoint? = null,
        onCheckpoint: suspend (BookSourceScanCheckpoint) -> Unit = {},
        onPartialGroups: suspend (List<BookSourceCandidateGroup>) -> Unit = {},
        onProgress: suspend (BookSourceScanProgress) -> Unit = {},
    ): List<BookSourceCandidateGroup> {
        val sources = bookSourceRepository.getAll()
        if (sources.isEmpty()) return emptyList()
        val recordsByUrl = checkRecordDao.getAll().associateBy { it.sourceUrl }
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
        return BookSourceDedupAnalyzer.analyze(
            inputs = inputs,
            checkpoint = checkpoint,
            onCheckpoint = onCheckpoint,
            onPartialGroups = onPartialGroups,
            onProgress = onProgress,
        )
    }
}
