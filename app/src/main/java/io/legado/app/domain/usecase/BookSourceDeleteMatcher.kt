package io.legado.app.domain.usecase

import io.legado.app.data.dao.BookDao
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookSource
import io.legado.app.domain.gateway.BookSourceCheckResult
import io.legado.app.domain.gateway.BookSourceCheckStatus
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull

data class BookSourceBookMatch(
    val sourceUrl: String,
    val bookUrl: String,
    val name: String,
    val author: String,
    val targetUrl: String?,
)

/** 每本书最多尝试八个候选，每轮只并行处理三本。匹配只读，最终提交时重新核实目录。 */
internal class BookSourceDeleteMatcher(
    private val bookDao: BookDao,
    private val change: ChangeBookSourceUseCase,
) {
    suspend fun match(
        all: List<BookSource>,
        selected: Set<String>,
        preferred: Map<String, String?>,
        retained: Set<String>,
        results: Map<String, BookSourceCheckResult>,
        onProgress: (Int, Int, String) -> Unit,
    ): List<BookSourceBookMatch> = coroutineScope {
        val byUrl = all.associateBy { it.bookSourceUrl }
        val cutoff = System.currentTimeMillis() - 7L * 24 * 60 * 60 * 1000
        val verified = all.mapNotNullTo(hashSetOf()) { source ->
            val result = results[source.bookSourceUrl] ?: return@mapNotNullTo null
            source.bookSourceUrl.takeIf {
                result.status == BookSourceCheckStatus.Succeeded && result.checkedAt >= cutoff &&
                    result.sourceFingerprint == source.behaviorFingerprint()
            }
        }
        val pool = all.filter { it.enabled && it.bookSourceUrl !in selected && !it.searchUrl.isNullOrBlank() }
            .sortedWith(compareByDescending<BookSource> { it.bookSourceUrl in retained }
                .thenByDescending { it.bookSourceUrl in verified }.thenBy { it.customOrder })
            .groupBy { it.bookSourceType }
        val total = bookDao.countByOrigins().filter { it.origin in selected }.sumOf { it.count }
        val matches = mutableListOf<BookSourceBookMatch>()
        val claimed = hashSetOf<String>()
        val memo = mutableMapOf<Triple<String, String, String>, String?>()
        for (origin in selected) {
            val old = byUrl[origin] ?: continue
            val preferredTarget = preferred[origin]?.let(byUrl::get)?.takeIf {
                it.bookSourceUrl !in selected && it.bookSourceType == old.bookSourceType && it.enabled
            }
            val candidates = (listOfNotNull(preferredTarget) + pool[old.bookSourceType].orEmpty().take(8))
                .distinctBy { it.bookSourceUrl }.take(8)
            val books = bookDao.getByOrigin(origin)
            val assigned = mutableMapOf<String, String>()
            for (candidate in candidates) {
                currentCoroutineContext().ensureActive()
                val pending = books.filterNot { it.bookUrl in assigned }
                if (pending.isEmpty()) break
                val targetUrl = candidate.bookSourceUrl
                fun key(book: Book) = Triple(book.name, book.author, targetUrl)
                pending.distinctBy(::key).filterNot { key(it) in memo }.chunked(3).forEach { chunk ->
                    onProgress(matches.size + assigned.size, total, chunk.first().name)
                    val probes = chunk.map { book ->
                        async {
                            key(book) to withTimeoutOrNull(12_000L) {
                                change.prepareChange(book, candidate.copy())?.newBook?.bookUrl
                            }
                        }
                    }.awaitAll()
                    memo.putAll(probes)
                }
                for (book in pending) {
                    val destination = memo[key(book)] ?: continue
                    if (destination != book.bookUrl && bookDao.has(destination)) continue
                    if (claimed.add(destination)) assigned[book.bookUrl] = targetUrl
                }
            }
            for (book in books) {
                matches += BookSourceBookMatch(origin, book.bookUrl, book.name, book.author, assigned[book.bookUrl])
                onProgress(matches.size, total, book.name)
            }
        }
        matches
    }
}
