package io.legado.app.data.repository

import io.legado.app.data.dao.BookDao
import io.legado.app.data.dao.CacheDao
import io.legado.app.data.dao.CookieDao
import io.legado.app.domain.usecase.BookSourceLocalReferenceSummary
import io.legado.app.domain.usecase.classifySourceCacheKey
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

        val explicitCacheUrls = HashSet<String>()
        val rawCacheKeysSet = cacheKeys.toHashSet()
        val unknownCacheKeys = ArrayList<String>()
        cacheKeys.forEach { key ->
            val explicitOwner = extractExplicitSourceUrlFromCacheKey(key)
            if (explicitOwner != null) {
                explicitCacheUrls.add(explicitOwner)
            } else {
                unknownCacheKeys.add(key)
            }
        }

        val targetUrls = if (sourceUrls.isEmpty()) {
            bookCounts.keys
        } else {
            sourceUrls.toSet()
        }

        targetUrls.associateWith { url ->
            val domain = cookieDomainOf(url)
            val hasExplicitCache = url.isNotBlank() && (url in explicitCacheUrls || url in rawCacheKeysSet)
            val hasUnknownCache = !hasExplicitCache && url.isNotBlank() &&
                unknownCacheKeys.any { key -> key.contains(url) }
            BookSourceLocalReferenceSummary(
                bookCount = bookCounts[url] ?: 0,
                hasCookie = url in cookieUrls || (domain != null && domain in cookieDomains),
                hasVariablesOrCache = hasExplicitCache || hasUnknownCache,
            )
        }
    }

    private fun extractExplicitSourceUrlFromCacheKey(key: String): String? = when {
        key.startsWith("sourceVariable_") -> key.removePrefix("sourceVariable_")
        key.startsWith("userInfo_") -> key.removePrefix("userInfo_")
        key.startsWith("loginHeader_") -> key.removePrefix("loginHeader_")
        key.startsWith("v_") -> {
            val rest = key.removePrefix("v_")
            val sep = rest.lastIndexOf('_')
            if (sep > 0) rest.substring(0, sep) else null
        }
        else -> null
    }?.takeIf { it.isNotBlank() }
}
