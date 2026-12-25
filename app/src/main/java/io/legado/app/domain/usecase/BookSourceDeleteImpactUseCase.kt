package io.legado.app.domain.usecase

import io.legado.app.data.dao.BookDao
import io.legado.app.data.dao.CacheDao
import io.legado.app.data.dao.CookieDao
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookSource
import io.legado.app.data.repository.BookSourceRepository
import io.legado.app.help.book.BookHelp
import io.legado.app.help.book.getFolderNameNoCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 书源删除影响分析用例：
 * 统计待删除书源关联的书籍数量、Cookie（含同域共享保护识别）、显式与未知缓存键以及关联书籍的本地章节文件缓存。
 */
class BookSourceDeleteImpactUseCase(
    private val bookDao: BookDao,
    private val cookieDao: CookieDao,
    private val cacheDao: CacheDao,
    private val bookSourceRepository: BookSourceRepository,
    private val fileCacheScanner: (List<Book>) -> List<BookSourceFileCachePreview> = ::scanBookChapterFileCaches,
) {
    suspend fun analyze(sourceUrls: Set<String>): List<BookSourceDeleteImpactSummary> =
        withContext(Dispatchers.IO) {
            if (sourceUrls.isEmpty()) return@withContext emptyList()
            val allSources = bookSourceRepository.getAll()
            val bookCountsByOrigin = bookDao.countByOrigins().associate { it.origin to it.count }
            val allCookieUrls = cookieDao.allUrls()
            val allCookieUrlSet = allCookieUrls.toHashSet()
            val allCacheKeys = cacheDao.allKeys()

            // 预计算与 findCookieImpact 同口径的域名索引，消除 M×S 重复 URI/PSL 解析
            val domainBySourceUrl = allSources.associate {
                it.bookSourceUrl to cookieDomainOf(it.bookSourceUrl)
            }
            val domainByCookieUrl = allCookieUrls.associateWith { cookieDomainOf(it) }
            val cookieUrlsByDomain = allCookieUrls
                .mapNotNull { cUrl -> domainByCookieUrl[cUrl]?.let { it to cUrl } }
                .groupBy({ it.first }, { it.second })
            val sourceUrlsByDomain = allSources
                .mapNotNull { src -> domainBySourceUrl[src.bookSourceUrl]?.let { it to src.bookSourceUrl } }
                .groupBy({ it.first }, { it.second })
            val explicitCacheUrlsByKey = HashMap<String, String>()
            allCacheKeys.forEach { key ->
                extractExplicitSourceUrl(key)?.let { owner -> explicitCacheUrlsByKey[key] = owner }
            }

            sourceUrls.map { url ->
                val bookCount = bookCountsByOrigin[url] ?: 0
                val sourceDomain = domainBySourceUrl[url] ?: cookieDomainOf(url)
                val cookieUrls = buildSet {
                    if (url in allCookieUrlSet) add(url)
                    sourceDomain?.let { addAll(cookieUrlsByDomain[it].orEmpty()) }
                }.toList()
                val sharedCookieSourceUrls = if (sourceDomain == null || cookieUrls.isEmpty()) {
                    emptyList()
                } else {
                    sourceUrlsByDomain[sourceDomain].orEmpty().filterNot { it == url }
                }

                val explicitEntriesByKey = if (url.isBlank()) {
                    emptyMap()
                } else {
                    cacheDao.getSourceData(url).associateBy { it.key }
                }
                val explicitCaches = mutableListOf<BookSourceDataPreview>()
                val unknownCaches = mutableListOf<BookSourceDataPreview>()
                explicitEntriesByKey.forEach { (key, entry) ->
                    explicitCaches += BookSourceDataPreview(
                        type = resolveDataType(key, url),
                        key = key,
                        sizeBytes = entry.value?.toByteArray(Charsets.UTF_8)?.size ?: 0,
                        deadline = entry.deadline,
                    )
                }
                if (url.isNotBlank()) {
                    allCacheKeys.forEach { key ->
                        if (key !in explicitEntriesByKey && explicitCacheUrlsByKey[key] == null && key.contains(url)) {
                            unknownCaches += BookSourceDataPreview(
                                type = BookSourceDataType.Cache,
                                key = key,
                                sizeBytes = 0,
                                deadline = 0L,
                            )
                        }
                    }
                }
                val fileCacheItems = if (bookCount > 0) {
                    runCatching { fileCacheScanner(bookDao.getByOrigin(url)) }.getOrDefault(emptyList())
                } else {
                    emptyList()
                }
                BookSourceDeleteImpactSummary(
                    sourceUrl = url,
                    referencedBookCount = bookCount,
                    hasCookie = cookieUrls.isNotEmpty(),
                    hasVariablesOrCache = explicitCaches.isNotEmpty() || unknownCaches.isNotEmpty(),
                    cookieUrls = cookieUrls,
                    sharedCookieSourceUrls = sharedCookieSourceUrls,
                    sourceDataItems = explicitCaches,
                    unknownSourceDataItems = unknownCaches,
                    fileCacheItems = fileCacheItems,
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

    private fun extractExplicitSourceUrl(key: String): String? = when {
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

    private fun resolveDataType(key: String, sourceUrl: String): BookSourceDataType = when {
        key == "sourceVariable_$sourceUrl" || key.startsWith("v_${sourceUrl}_") ->
            BookSourceDataType.Variable
        key == "userInfo_$sourceUrl" -> BookSourceDataType.UserInfo
        key == "loginHeader_$sourceUrl" -> BookSourceDataType.LoginHeader
        else -> BookSourceDataType.Cache
    }
}

private fun scanBookChapterFileCaches(books: List<Book>): List<BookSourceFileCachePreview> {
    if (books.isEmpty()) return emptyList()
    val root = File(BookHelp.cachePath)
    if (!root.exists()) return emptyList()
    return books.mapNotNull { book ->
        val folder = File(root, book.getFolderNameNoCache())
        if (!folder.exists() || !folder.isDirectory) return@mapNotNull null
        var totalSize = 0L
        var latestModified = folder.lastModified()
        folder.walkTopDown().forEach { file ->
            if (file.isFile) {
                totalSize += file.length()
                if (file.lastModified() > latestModified) {
                    latestModified = file.lastModified()
                }
            }
        }
        if (totalSize == 0L && folder.list().isNullOrEmpty()) return@mapNotNull null
        BookSourceFileCachePreview(
            path = folder.absolutePath,
            sizeBytes = totalSize,
            lastModified = latestModified,
            bookUrl = book.bookUrl,
        )
    }
}
