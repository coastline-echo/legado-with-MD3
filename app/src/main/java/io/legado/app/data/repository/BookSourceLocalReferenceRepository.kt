package io.legado.app.data.repository

import io.legado.app.data.dao.BookDao
import io.legado.app.data.dao.CacheDao
import io.legado.app.data.dao.CookieDao
import io.legado.app.domain.usecase.BookSourceLocalReferenceSummary
import io.legado.app.domain.usecase.SourceCacheIndex
import io.legado.app.domain.usecase.cookieDomainOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 书源本地关联数据只读摘要仓库：
 * 供导入冲突分析与去重评分/删除预览复用，避免 UI/ViewModel 直接注入数据库或 DAO。
 */
class BookSourceLocalReferenceRepository(
    private val bookDao: BookDao,
    private val cookieDao: CookieDao,
    private val cacheDao: CacheDao,
) {
    suspend fun loadReferenceSummaries(
        sourceUrls: Collection<String> = emptyList(),
    ): Map<String, BookSourceLocalReferenceSummary> = withContext(Dispatchers.IO) {
        val bookCounts = bookDao.countByOrigins().associate { it.origin to it.count }
        val cookieUrls = cookieDao.allUrls().toHashSet()
        val cookieDomains = cookieUrls.mapNotNullTo(hashSetOf()) { cookieDomainOf(it) }
        val cacheKeys = cacheDao.allKeys()

        val targetUrls = if (sourceUrls.isEmpty()) {
            bookCounts.keys
        } else {
            sourceUrls.toSet()
        }

        val cacheIndex = SourceCacheIndex(targetUrls, cacheKeys)
        targetUrls.associateWith { url ->
            val domain = cookieDomainOf(url)
            BookSourceLocalReferenceSummary(
                bookCount = bookCounts[url] ?: 0,
                hasCookie = url in cookieUrls || (domain != null && domain in cookieDomains),
                hasVariablesOrCache = cacheIndex.hasData(url),
            )
        }
    }

}
