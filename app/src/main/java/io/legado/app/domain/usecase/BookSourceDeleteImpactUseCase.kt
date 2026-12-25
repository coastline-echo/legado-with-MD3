package io.legado.app.domain.usecase

import io.legado.app.data.dao.BookDao
import io.legado.app.data.dao.CacheDao
import io.legado.app.data.dao.CookieDao
import io.legado.app.data.entities.BookSource
import io.legado.app.data.repository.BookSourceRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 书源删除影响分析用例：
 * 统计待删除书源关联的书籍数量、Cookie（含同域共享保护识别）、显式与未知缓存键。
 */
class BookSourceDeleteImpactUseCase(
    private val bookDao: BookDao,
    private val cookieDao: CookieDao,
    private val cacheDao: CacheDao,
    private val bookSourceRepository: BookSourceRepository,
) {
    suspend fun analyze(sourceUrls: Set<String>): List<BookSourceDeleteImpactSummary> =
        withContext(Dispatchers.IO) {
            if (sourceUrls.isEmpty()) return@withContext emptyList()
            val allSources = bookSourceRepository.getAll()
            val allSourceUrls = allSources.map { it.bookSourceUrl }
            val allCookieUrls = cookieDao.allUrls()
            val allCacheKeys = cacheDao.allKeys()

            sourceUrls.map { url ->
                val bookCount = bookDao.countByOrigin(url)
                val cookieImpact = findCookieImpact(
                    sourceUrl = url,
                    allCookieUrls = allCookieUrls,
                    allSourceUrls = allSourceUrls,
                )
                val explicitCaches = mutableListOf<BookSourceDataPreview>()
                val unknownCaches = mutableListOf<BookSourceDataPreview>()
                allCacheKeys.forEach { key ->
                    when (classifySourceCacheKey(key, url)) {
                        SourceCacheOwnership.Explicit -> {
                            explicitCaches += BookSourceDataPreview(
                                type = resolveDataType(key, url),
                                key = key,
                                sizeBytes = 0,
                                deadline = 0L,
                            )
                        }

                        SourceCacheOwnership.Unknown -> {
                            unknownCaches += BookSourceDataPreview(
                                type = BookSourceDataType.Cache,
                                key = key,
                                sizeBytes = 0,
                                deadline = 0L,
                            )
                        }

                        null -> Unit
                    }
                }
                BookSourceDeleteImpactSummary(
                    sourceUrl = url,
                    referencedBookCount = bookCount,
                    hasCookie = cookieImpact.cookieUrls.isNotEmpty(),
                    hasVariablesOrCache = explicitCaches.isNotEmpty() || unknownCaches.isNotEmpty(),
                    cookieUrls = cookieImpact.cookieUrls,
                    sharedCookieSourceUrls = cookieImpact.sharedCookieSourceUrls,
                    sourceDataItems = explicitCaches,
                    unknownSourceDataItems = unknownCaches,
                )
            }
        }

    suspend fun listAvailableTargets(excludingUrls: Set<String>): List<BookSource> =
        withContext(Dispatchers.IO) {
            bookSourceRepository.getAll()
                .filterNot { it.bookSourceUrl in excludingUrls }
                .sortedWith(
                    compareByDescending<BookSource> { it.enabled }
                        .thenBy { it.bookSourceName }
                )
        }

    private fun resolveDataType(key: String, sourceUrl: String): BookSourceDataType = when {
        key == "sourceVariable_$sourceUrl" || key.startsWith("v_${sourceUrl}_") ->
            BookSourceDataType.Variable
        key == "userInfo_$sourceUrl" -> BookSourceDataType.UserInfo
        key == "loginHeader_$sourceUrl" -> BookSourceDataType.LoginHeader
        else -> BookSourceDataType.Cache
    }
}
