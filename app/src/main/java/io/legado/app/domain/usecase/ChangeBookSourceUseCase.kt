package io.legado.app.domain.usecase

import androidx.room.withTransaction
import io.legado.app.constant.AppLog
import io.legado.app.constant.BookType
import io.legado.app.data.AppDatabase
import io.legado.app.data.dao.BookChapterDao
import io.legado.app.data.dao.BookDao
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.data.entities.BookSource
import io.legado.app.data.entities.Cookie
import io.legado.app.domain.gateway.OtherSettingsGateway
import io.legado.app.domain.gateway.ReadSettingsGateway
import io.legado.app.help.book.BookHelp
import io.legado.app.help.book.ContentProcessor
import io.legado.app.help.book.isLocal
import io.legado.app.help.book.removeType
import io.legado.app.help.book.getFolderNameNoCache
import io.legado.app.help.http.CookieStore
import io.legado.app.model.ReadBook
import io.legado.app.model.webBook.WebBook
import io.legado.app.utils.mapAsync
import okhttp3.internal.publicsuffix.PublicSuffixDatabase
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.toList
import java.util.concurrent.atomic.AtomicInteger

/** 书源切换时对目标缓存/变量数据的处理方式。 */
enum class SourceDataMigrationDecision {
    Move,
    Merge,
    KeepTarget,
    KeepBoth,
    Skip,
    Confirm,
}

enum class CookieMigrationDecision { Keep, Copy, Delete, Confirm }

/** Cookie 迁移预览，记录可复制、保留或删除的来源关系。 */
data class CookieMigrationPlan(
    val oldDomain: String?,
    val targetDomain: String?,
    val cookies: List<Cookie> = emptyList(),
    val sharedByOtherSources: Boolean = false,
    val targetHasCookie: Boolean = false,
) {
    val defaultDecision: CookieMigrationDecision
        get() = classifyCookieMigration(
            oldDomain,
            targetDomain,
            targetHasCookie,
            sharedByOtherSources,
        )
}

/** Cookie 的持久化键是域名（而非书源 URL），仅用于迁移预览和决策。 */
fun cookieDomainOf(value: String): String? = runCatching {
    val raw = value.substringBefore('|').trim()
    if (raw.isBlank()) return null
    val candidate = if (raw.contains("://")) raw else "https://$raw"
    val host = java.net.URI(candidate).host?.lowercase() ?: return null
    if (host.contains(":")) host
    else {
        val effective = runCatching { PublicSuffixDatabase.get().getEffectiveTldPlusOne(host) }
            .getOrNull()
        effective?.takeIf { it != host || host.count { c -> c == '.' } < 2 }
            ?: host.split('.').takeLast(2).joinToString(".")
    }
}.getOrNull()

fun classifyCookieMigration(
    oldDomain: String?,
    targetDomain: String?,
    targetHasCookie: Boolean,
    sharedByOtherSources: Boolean,
): CookieMigrationDecision = when {
    oldDomain.isNullOrBlank() || targetDomain.isNullOrBlank() -> CookieMigrationDecision.Keep
    sharedByOtherSources -> CookieMigrationDecision.Keep
    targetHasCookie -> CookieMigrationDecision.Confirm
    oldDomain == targetDomain -> CookieMigrationDecision.Copy
    else -> CookieMigrationDecision.Keep
}

data class SourceDataMigrationItem(
    val key: String,
    val decision: SourceDataMigrationDecision,
)

enum class SourceCacheOwnership { Explicit, Unknown }

enum class FileCacheMigrationDecision { Keep, Delete, Move }

enum class UnknownCacheMigrationDecision { Keep, Delete, Move }

data class SourceCacheMigrationItem(
    val key: String,
    val sizeBytes: Int,
    val deadline: Long,
    val ownership: SourceCacheOwnership,
)

data class FileCacheMigrationItem(
    val path: String,
    val sizeBytes: Long,
    val lastModified: Long,
    val decision: FileCacheMigrationDecision = FileCacheMigrationDecision.Keep,
)

fun unresolvedMigrationConflictKeys(
    conflictKeys: List<String>,
    confirmedKeys: Set<String>,
    keepAll: Boolean = false,
): List<String> = if (keepAll) emptyList() else conflictKeys.filterNot { it in confirmedKeys }

fun classifySourceCacheKey(key: String, sourceUrl: String): SourceCacheOwnership? = when {
    key == sourceUrl || key == "sourceVariable_$sourceUrl" ||
        key.startsWith("v_${sourceUrl}_") || key == "userInfo_$sourceUrl" ||
        key == "loginHeader_$sourceUrl" -> SourceCacheOwnership.Explicit
    key.contains(sourceUrl) -> SourceCacheOwnership.Unknown
    else -> null
}

/** 生成变量、用户信息和登录头的默认迁移决策；不读写数据库。 */
fun planSourceDataMigration(
    oldData: Map<String, String?>,
    targetData: Map<String, String?>,
): List<SourceDataMigrationItem> = oldData.map { (key, value) ->
    val decision = when {
        key !in targetData -> SourceDataMigrationDecision.Move
        targetData[key] == value -> SourceDataMigrationDecision.Merge
        else -> SourceDataMigrationDecision.Confirm
    }
    SourceDataMigrationItem(key, decision)
}

data class ChangeSourceMigrationOptions(
    val migrateChapters: Boolean = true,
    val migrateReadingProgress: Boolean = true,
    val migrateGroup: Boolean = true,
    val migrateCover: Boolean = true,
    val migrateCategory: Boolean = true,
    val migrateRemark: Boolean = true,
    val migrateReadConfig: Boolean = true,
    val deleteDownloadedChapters: Boolean = false,
)

data class ChangeBookSourceResult(
    val oldBookUrl: String,
    val book: Book,
)

data class BatchChangeBookSourceResult(
    val changedCount: Int,
    val failedCount: Int,
    val skippedCount: Int,
) {
    val canDeleteOriginalSource: Boolean
        get() = failedCount == 0 && skippedCount == 0
}

/** 网络预检完成但尚未写入数据库的单本迁移。 */
data class PreparedBookSourceMigration(
    val oldBook: Book,
    val newBook: Book,
    val chapters: List<BookChapter>,
)

data class PreparedBatchChangeResult(
    val migrations: List<PreparedBookSourceMigration>,
    val failedCount: Int,
    val skippedCount: Int,
) {
    val canApply: Boolean
        get() = failedCount == 0 && skippedCount == 0
}

data class BatchChangeSourceCandidate(
    val source: BookSource,
    val book: Book,
    val chapterCount: Int,
)

data class BatchChangeSourcePreviewItem(
    val oldBook: Book,
    val candidates: List<BatchChangeSourceCandidate> = emptyList(),
    val selectedCandidateIndex: Int = 0,
    val status: BatchChangeSourcePreviewStatus = BatchChangeSourcePreviewStatus.NotFound,
) {
    val selectedCandidate: BatchChangeSourceCandidate?
        get() = candidates.getOrNull(selectedCandidateIndex)

    val canMigrate: Boolean
        get() = status == BatchChangeSourcePreviewStatus.Matched && selectedCandidate != null
}

enum class BatchChangeSourcePreviewStatus {
    Matched,
    NotFound,
    Skipped,
}

/** 执行书源替换及其关联书籍、Cookie、缓存和变量迁移的事务用例。 */
class ChangeBookSourceUseCase(
    private val database: AppDatabase,
    private val bookDao: BookDao,
    private val bookChapterDao: BookChapterDao,
    private val otherSettingsGateway: OtherSettingsGateway,
    private val readSettingsGateway: ReadSettingsGateway,
) {

    /** 计算 Cookie 在旧书源与目标书源之间的可执行迁移方案。 */
    /** 仅规划 Cookie 去向，不执行复制、删除或覆盖。 */
    suspend fun planCookieMigration(oldSourceUrl: String, targetSourceUrl: String): CookieMigrationPlan {
        val oldDomain = cookieDomainOf(oldSourceUrl)
        val targetDomain = cookieDomainOf(targetSourceUrl)
        val allCookieUrls = database.cookieDao.allUrls()
        val cookieUrls = allCookieUrls
            .filter { cookieDomainOf(it) == oldDomain }
        val cookies = if (cookieUrls.isEmpty()) emptyList()
        else database.cookieDao.getByUrls(cookieUrls)
        val shared = oldDomain != null && database.bookSourceDao.all.any { source ->
            source.bookSourceUrl != oldSourceUrl && cookieDomainOf(source.bookSourceUrl) == oldDomain
        }
        val targetHasCookie = targetDomain != null && targetDomain != oldDomain && allCookieUrls
            .any { cookieDomainOf(it) == targetDomain }
        return CookieMigrationPlan(oldDomain, targetDomain, cookies, shared, targetHasCookie)
    }

    /** 仅在用户明确选择 Copy 时写入；Keep/Confirm 不会改动任何 Cookie。 */
    /** 按已确认的 Cookie 决策执行复制或删除。 */
    suspend fun applyCookieMigration(
        plan: CookieMigrationPlan,
        decision: CookieMigrationDecision,
        allowSharedDelete: Boolean = false,
    ) {
        if (decision == CookieMigrationDecision.Delete) {
            if (allowSharedDelete || !plan.sharedByOtherSources) {
                plan.cookies.forEach {
                    database.cookieDao.delete(it.url)
                    CookieStore.removeCookie(it.url)
                }
            }
            return
        }
        if (decision != CookieMigrationDecision.Copy || plan.cookies.isEmpty()) return
        val targetDomain = plan.targetDomain ?: return
        val existing = database.cookieDao.get(targetDomain)
        if (existing != null) return
        val merged = plan.cookies.joinToString("; ") { it.cookie }.trim()
        if (merged.isNotBlank()) {
            // CookieStore 负责数据库和内存状态；WebView 还需单独同步。
            CookieStore.setCookie(targetDomain, merged)
            android.webkit.CookieManager.getInstance().setCookie(targetDomain, merged)
            android.webkit.CookieManager.getInstance().flush()
        }
    }

    suspend fun clearCookieIfExclusive(plan: CookieMigrationPlan) {
        if (!plan.sharedByOtherSources) {
            plan.cookies.forEach {
                database.cookieDao.delete(it.url)
                CookieStore.removeCookie(it.url)
            }
        }
    }

    /** 生成变量、用户信息和缓存的迁移预览，不在规划阶段修改数据库。 */
    /** 规划变量、用户信息和缓存键迁移，并标出需要用户决策的冲突。 */
    suspend fun planSourceDataMigration(oldSourceUrl: String, targetSourceUrl: String): List<SourceDataMigrationItem> {
        val oldData = database.cacheDao.getSourceData(oldSourceUrl).associate { cache ->
            cache.key.replace(oldSourceUrl, targetSourceUrl) to cache.value
        }
        val targetData = database.cacheDao.getSourceData(targetSourceUrl).associate { it.key to it.value }
        return io.legado.app.domain.usecase.planSourceDataMigration(oldData, targetData)
    }

    /** 列出明确关联和疑似关联缓存；疑似项必须由用户逐项决定。 */
    /** 列出来源缓存及其归属，供删除预览和未知项确认使用。 */
    suspend fun planCacheMigration(sourceUrl: String): List<SourceCacheMigrationItem> =
        database.cacheDao.allKeys().mapNotNull { key -> classifySourceCacheKey(key, sourceUrl)?.let { key to it } }
            .let { candidates ->
                if (candidates.isEmpty()) return@let emptyList()
                val cachesByKey = database.cacheDao.getByKeys(candidates.map { it.first }).associateBy { it.key }
                candidates.mapNotNull { (key, ownership) ->
                    val cache = cachesByKey[key] ?: return@mapNotNull null
                    SourceCacheMigrationItem(
                        key = key,
                        sizeBytes = cache.value?.toByteArray(Charsets.UTF_8)?.size ?: 0,
                        deadline = cache.deadline,
                        ownership = ownership,
                    )
                }
            }

    /** 仅迁移无冲突的书源关联缓存；调用方必须先完成冲突确认。 */
    /** 根据用户确认执行来源数据迁移，并处理目标键冲突。 */
    /** 按逐项决策迁移来源数据；未确认的冲突不会被静默覆盖。 */
    suspend fun migrateSourceData(
        oldSourceUrl: String,
        targetSourceUrl: String,
        overwriteKeys: Set<String> = emptySet(),
        keepBothKeys: Set<String> = emptySet(),
        skipKeys: Set<String> = emptySet(),
    ) {
        database.withTransaction {
            val oldItems = database.cacheDao.getSourceData(oldSourceUrl)
            val targetKeys = database.cacheDao.getSourceData(targetSourceUrl)
                .map { it.key }
                .toMutableSet()
            oldItems.forEach { cache ->
                val targetKey = cache.key.replace(oldSourceUrl, targetSourceUrl)
                if (targetKey in skipKeys) return@forEach
                val destination = when {
                    targetKey in overwriteKeys -> targetKey
                    targetKey in keepBothKeys -> uniqueCacheKey(targetKey, targetKeys)
                    targetKey !in targetKeys -> targetKey
                    else -> null
                }
                if (destination != null) {
                    database.cacheDao.insert(cache.copy(key = destination))
                    // 同一批次后续项目也必须避开刚生成的重命名 key。
                    targetKeys += destination
                }
            }
        }
    }

    private fun uniqueCacheKey(base: String, existing: Set<String>): String {
        var index = 1
        var candidate = "${base}_old"
        while (candidate in existing) candidate = "${base}_old${index++}"
        return candidate
    }

    suspend fun clearSourceData(sourceUrl: String) {
        database.withTransaction {
            database.cacheDao.getSourceData(sourceUrl).forEach { database.cacheDao.delete(it.key) }
        }
    }

    suspend fun deleteCacheItems(items: List<SourceCacheMigrationItem>) {
        database.withTransaction {
            items.filter { it.ownership == SourceCacheOwnership.Unknown }
                .forEach { database.cacheDao.delete(it.key) }
        }
    }

    /** 处理无法自动归属的缓存项，明确区分保留、删除和移动。 */
    suspend fun migrateUnknownCacheItems(
        oldSourceUrl: String,
        targetSourceUrl: String,
        items: List<SourceCacheMigrationItem>,
    ) {
        database.withTransaction {
            val existing = database.cacheDao.allKeys().toMutableSet()
            items.filter { it.ownership == SourceCacheOwnership.Unknown }
                .forEach { item ->
                    val cache = database.cacheDao.get(item.key) ?: return@forEach
                    val targetKey = item.key.replace(oldSourceUrl, targetSourceUrl)
                    if (targetKey !in existing) {
                        database.cacheDao.insert(cache.copy(key = targetKey))
                        existing += targetKey
                    }
                }
        }
    }

    /** 仅删除用户明确选择的文件；调用方必须传入预览所得路径。 */
    /** 删除用户明确选择的文件缓存，并返回实际删除数量。 */
    fun deleteFileCacheItems(items: List<FileCacheMigrationItem>): Int {
        var deleted = 0
        val root = java.io.File(io.legado.app.help.book.BookHelp.cachePath).canonicalFile
        items.filter { it.decision == FileCacheMigrationDecision.Delete }.forEach { item ->
            val file = java.io.File(item.path).canonicalFile
            if (!file.path.startsWith(root.path + java.io.File.separator) || !file.isFile) return@forEach
            if (file.delete()) deleted++
        }
        return deleted
    }

    fun applyMigration(
        oldBook: Book,
        newBook: Book,
        chapters: List<BookChapter>,
        options: ChangeSourceMigrationOptions,
    ): Book {
        oldBook.applyMigrationTo(
            newBook,
            chapters,
            options,
            otherSettingsGateway.currentSettings.replaceEnableDefault,
            readSettingsGateway.currentSettings.chineseConverterType,
        )
        newBook.removeType(BookType.updateError)
        return newBook
    }

    /** 将单本书切换到目标书源，并按选项迁移关联状态。 */
    /** 完成单个书源的数据迁移和替换；失败时保留原来源。 */
    suspend fun changeTo(
        oldBook: Book,
        newBook: Book,
        chapters: List<BookChapter>,
        options: ChangeSourceMigrationOptions,
    ): ChangeBookSourceResult {
        val oldBookUrl = oldBook.bookUrl
        applyMigration(oldBook, newBook, chapters, options)
        val cacheFolderMoved = !options.deleteDownloadedChapters &&
            oldBook.bookUrl != newBook.bookUrl &&
            oldBook.getFolderNameNoCache() != newBook.getFolderNameNoCache()
        if (options.deleteDownloadedChapters) {
            BookHelp.clearCache(oldBook)
        } else if (oldBook.bookUrl != newBook.bookUrl) {
            BookHelp.updateCacheFolder(oldBook, newBook)
        }
        try {
            database.withTransaction {
                bookChapterDao.delByBook(oldBook.bookUrl)
                bookDao.delete(oldBook)
                bookDao.insert(newBook)
                if (options.migrateChapters) {
                    bookChapterDao.insert(*chapters.toTypedArray())
                }
            }
        } catch (error: Throwable) {
            if (cacheFolderMoved) {
                runCatching { BookHelp.updateCacheFolder(newBook, oldBook) }
            }
            throw error
        }
        if (options.migrateChapters) {
            ReadBook.onChapterListUpdated(newBook)
        }
        return ChangeBookSourceResult(oldBookUrl, newBook)
    }

    /** 批量切换书源；单本失败不会回滚已经成功迁移的其他书籍。 */
    /** 顺序处理批量换源，每个来源独立返回结果。 */
    suspend fun batchChangeTo(
        books: List<Book>,
        source: BookSource,
        options: ChangeSourceMigrationOptions,
        onProgress: (current: Int, total: Int, bookName: String) -> Unit,
    ): BatchChangeBookSourceResult {
        var changedCount = 0
        var failedCount = 0
        var skippedCount = 0
        books.forEachIndexed { index, book ->
            onProgress(index + 1, books.size, book.name)
            if (book.isLocal || book.origin == source.bookSourceUrl) {
                skippedCount++
                return@forEachIndexed
            }
            val newBook = WebBook.preciseSearchAwait(source, book.name, book.author)
                .onFailure {
                    AppLog.put("搜索书籍出错\n${it.localizedMessage}", it, true)
                }.getOrNull()
            if (newBook == null) {
                failedCount++
                return@forEachIndexed
            }
            val infoLoaded = kotlin.runCatching {
                if (newBook.tocUrl.isEmpty()) {
                    WebBook.getBookInfoAwait(source, newBook)
                }
            }.onFailure {
                AppLog.put("获取书籍详情出错\n${it.localizedMessage}", it, true)
            }.isSuccess
            if (!infoLoaded) {
                failedCount++
                return@forEachIndexed
            }
            val chapters = WebBook.getChapterListAwait(source, newBook)
                .onFailure {
                    AppLog.put("获取目录出错\n${it.localizedMessage}", it, true)
                }.getOrNull()
            if (chapters == null) {
                failedCount++
            } else {
                // 单本迁移失败不能中断整个批次；失败项保留原书籍，继续处理后续项目。
                runCatching { changeTo(book, newBook, chapters, options) }
                    .onSuccess { changedCount++ }
                    .onFailure {
                        failedCount++
                        AppLog.put("迁移书籍出错\n${it.localizedMessage}", it, true)
                    }
            }
        }
        return BatchChangeBookSourceResult(changedCount, failedCount, skippedCount)
    }

    /**
     * 先完成所有网络搜索、详情和目录读取；任一书籍无法准备时不写入任何书籍数据。
     * 删除书源流程使用此方法，避免旧实现边搜索边迁移造成部分迁移。
     */
    /** 生成批量换源计划，不执行数据库或缓存写入。 */
    suspend fun prepareBatchChangeTo(
        books: List<Book>,
        source: BookSource,
        onProgress: (current: Int, total: Int, bookName: String) -> Unit,
    ): PreparedBatchChangeResult {
        val migrations = mutableListOf<PreparedBookSourceMigration>()
        var failedCount = 0
        var skippedCount = 0
        books.forEachIndexed { index, book ->
            onProgress(index + 1, books.size, book.name)
            if (book.isLocal || book.origin == source.bookSourceUrl) {
                skippedCount++
                return@forEachIndexed
            }
            val newBook = WebBook.preciseSearchAwait(source, book.name, book.author).getOrNull()
            if (newBook == null) {
                failedCount++
                return@forEachIndexed
            }
            val infoLoaded = runCatching {
                if (newBook.tocUrl.isEmpty()) WebBook.getBookInfoAwait(source, newBook)
            }.isSuccess
            if (!infoLoaded) {
                failedCount++
                return@forEachIndexed
            }
            val chapters = WebBook.getChapterListAwait(source, newBook).getOrNull()
            if (chapters == null) {
                failedCount++
            } else {
                migrations += PreparedBookSourceMigration(book, newBook, chapters)
            }
        }
        return PreparedBatchChangeResult(migrations, failedCount, skippedCount)
    }

    /** 应用已确认的批量换源计划，并保留失败项供重试。 */
    suspend fun applyPreparedBatchChange(
        prepared: PreparedBatchChangeResult,
        options: ChangeSourceMigrationOptions,
    ): BatchChangeBookSourceResult {
        if (!prepared.canApply) {
            return BatchChangeBookSourceResult(0, prepared.failedCount, prepared.skippedCount)
        }
        val moved = mutableListOf<Pair<Book, Book>>()
        try {
            prepared.migrations.forEach { migration ->
                applyMigration(migration.oldBook, migration.newBook, migration.chapters, options)
                if (!options.deleteDownloadedChapters &&
                    migration.oldBook.bookUrl != migration.newBook.bookUrl &&
                    migration.oldBook.getFolderNameNoCache() != migration.newBook.getFolderNameNoCache()
                ) {
                    BookHelp.updateCacheFolder(migration.oldBook, migration.newBook)
                    moved += migration.oldBook to migration.newBook
                }
            }
            database.withTransaction {
                prepared.migrations.forEach { migration ->
                    bookChapterDao.delByBook(migration.oldBook.bookUrl)
                    bookDao.delete(migration.oldBook)
                    bookDao.insert(migration.newBook)
                    if (options.migrateChapters) bookChapterDao.insert(*migration.chapters.toTypedArray())
                }
            }
        } catch (error: Throwable) {
            moved.asReversed().forEach { (oldBook, newBook) ->
                runCatching { BookHelp.updateCacheFolder(newBook, oldBook) }
            }
            throw error
        }
        if (options.migrateChapters) prepared.migrations.forEach { ReadBook.onChapterListUpdated(it.newBook) }
        return BatchChangeBookSourceResult(prepared.migrations.size, 0, 0)
    }

    suspend fun prepareBatchChange(
        books: List<Book>,
        sources: List<BookSource>,
        concurrency: Int,
        onProgress: (current: Int, total: Int, bookName: String) -> Unit,
    ): List<BatchChangeSourcePreviewItem> {
        val progress = AtomicInteger(0)
        return books.withIndex().asFlow()
            .mapAsync(concurrency.coerceAtLeast(1)) { indexedBook ->
                val book = indexedBook.value
                onProgress(progress.incrementAndGet(), books.size, book.name)
                val previewItem = if (book.isLocal) {
                    BatchChangeSourcePreviewItem(
                        oldBook = book,
                        status = BatchChangeSourcePreviewStatus.Skipped
                    )
                } else {
                    val candidates = arrayListOf<BatchChangeSourceCandidate>()
                    sources.filterNot { it.bookSourceUrl == book.origin }.forEach { source ->
                        findBookInSource(book, source)?.let { candidate ->
                            candidates.add(candidate)
                        }
                    }
                    if (candidates.isEmpty()) {
                        BatchChangeSourcePreviewItem(oldBook = book)
                    } else {
                        BatchChangeSourcePreviewItem(
                            oldBook = book,
                            candidates = candidates,
                            status = BatchChangeSourcePreviewStatus.Matched
                        )
                    }
                }
                indexedBook.index to previewItem
            }
            .toList()
            .sortedBy { it.first }
            .map { it.second }
    }

    private suspend fun findBookInSource(
        oldBook: Book,
        source: BookSource,
    ): BatchChangeSourceCandidate? {
        val newBook = WebBook.preciseSearchAwait(source, oldBook.name, oldBook.author)
            .onFailure {
                AppLog.put("搜索书籍出错\n${it.localizedMessage}", it, true)
            }.getOrNull() ?: return null
        val chapters = loadCandidateChapters(source, newBook) ?: return null
        return BatchChangeSourceCandidate(
            source = source,
            book = newBook,
            chapterCount = chapters.size,
        )
    }

    suspend fun loadCandidateChapters(
        source: BookSource,
        book: Book,
    ): List<BookChapter>? {
        val infoLoaded = kotlin.runCatching {
            if (book.tocUrl.isEmpty()) {
                WebBook.getBookInfoAwait(source, book)
            }
        }.onFailure {
            AppLog.put("获取书籍详情出错\n${it.localizedMessage}", it, true)
        }.isSuccess
        if (!infoLoaded) return null
        val chapters = WebBook.getChapterListAwait(source, book)
            .onFailure {
                AppLog.put("获取目录出错\n${it.localizedMessage}", it, true)
            }.getOrNull() ?: return null
        book.totalChapterNum = chapters.size
        return chapters
    }

    private fun Book.applyMigrationTo(
        newBook: Book,
        chapters: List<BookChapter>,
        options: ChangeSourceMigrationOptions,
        defaultReplaceEnabled: Boolean,
        chineseConverterType: Int,
    ) {
        newBook.totalChapterNum = chapters.size
        if (options.migrateReadingProgress && chapters.isNotEmpty()) {
            newBook.durChapterIndex = BookHelp
                .getDurChapter(durChapterIndex, durChapterTitle, chapters, totalChapterNum)
                .coerceIn(0, chapters.lastIndex)
            newBook.durChapterTitle = chapters[newBook.durChapterIndex].getDisplayTitle(
                ContentProcessor.get(newBook.name, newBook.origin).getTitleReplaceRules(),
                getUseReplaceRule(defaultReplaceEnabled),
                chineseConverterType = chineseConverterType,
            )
            newBook.durChapterPos = durChapterPos
            newBook.durChapterTime = durChapterTime
        } else {
            newBook.durChapterIndex = 0
            newBook.durChapterTitle = chapters.firstOrNull()?.getDisplayTitle(
                ContentProcessor.get(newBook.name, newBook.origin).getTitleReplaceRules(),
                getUseReplaceRule(defaultReplaceEnabled),
                chineseConverterType = chineseConverterType,
            )
            newBook.durChapterPos = 0
            newBook.durChapterTime = System.currentTimeMillis()
        }
        if (options.migrateGroup) {
            newBook.group = group
            newBook.order = order
        }
        if (options.migrateCover) {
            newBook.customCoverUrl = customCoverUrl
        }
        if (options.migrateCategory) {
            newBook.customTag = customTag
        }
        if (options.migrateRemark) {
            newBook.customIntro = customIntro
            newBook.remark = remark
        }
        newBook.canUpdate = canUpdate
        if (config.fixedType) {
            newBook.type = type
        }
        if (options.migrateReadConfig) {
            newBook.readConfig = readConfig
        }
        if (newBook.wordCount.isNullOrBlank()) {
            newBook.wordCount = wordCount
        }
    }
}
