package io.legado.app.domain.usecase

import androidx.room.withTransaction
import com.google.gson.JsonParser
import io.legado.app.constant.AppLog
import io.legado.app.data.AppDatabase
import io.legado.app.data.dao.BookDao
import io.legado.app.data.dao.CacheDao
import io.legado.app.data.dao.CookieDao
import io.legado.app.data.entities.BookSource
import io.legado.app.data.entities.Cache
import io.legado.app.data.entities.Cookie
import io.legado.app.data.entities.sourceVariablePrefix
import io.legado.app.data.repository.BookSourceGovernancePreferencesRepository
import io.legado.app.data.repository.BookSourceRepository
import io.legado.app.domain.gateway.BookSourceCheckGateway
import io.legado.app.help.CacheManager
import io.legado.app.help.config.SourceConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 每个原源独立提交。网络请求在事务外完成，事务内重读源、书架、授权与缓存；
 * 只有本源所有目标均通过核验才改动书架。共享数据清理使用实际存活集合。
 */
class BookSourceSafeDeleteUseCase(
    private val bookDao: BookDao,
    private val cookieDao: CookieDao,
    private val cacheDao: CacheDao,
    private val bookSourceRepository: BookSourceRepository,
    private val checkGateway: BookSourceCheckGateway,
    private val changeBookSourceUseCase: ChangeBookSourceUseCase,
    private val database: AppDatabase,
    private val governancePreferences: BookSourceGovernancePreferencesRepository? = null,
) {
    private suspend fun retained() = governancePreferences?.state?.first()?.retainedSourceUrls.orEmpty()

    suspend fun smartMatch(
        sourceUrls: Set<String>,
        preferredBySource: Map<String, String?> = emptyMap(),
        onProgress: (Int, Int, String) -> Unit = { _, _, _ -> },
    ): List<BookSourceBookMatch> = withContext(Dispatchers.IO) {
        BookSourceDeleteMatcher(bookDao, changeBookSourceUseCase).match(
            bookSourceRepository.getAll(), sourceUrls, preferredBySource,
            retained(), checkGateway.state.value.results, onProgress,
        )
    }

    suspend fun deleteDirect(
        sourceUrls: Set<String>,
        expectedRevisions: Map<String, String> = emptyMap(),
        onSourceProgress: (Int, Int, String) -> Unit = { _, _, _ -> },
    ) = execute(sourceUrls, expectedRevisions, null, onSourceProgress)

    suspend fun migrateAndDelete(
        sourceUrls: Set<String>,
        targetsBySource: Map<String, String?>,
        cookieDecision: CookieMigrationDecision = CookieMigrationDecision.Keep,
        overwriteDataConflicts: Boolean = false,
        deleteUnknownCache: Boolean = false,
        credentialDecision: CredentialMigrationDecision = CredentialMigrationDecision.Unspecified,
        targetsByBook: Map<String, String?> = emptyMap(),
        expectedRevisions: Map<String, String> = emptyMap(),
        expectedTargetFingerprints: Map<String, String> = emptyMap(),
        onProgress: (Int, Int, String) -> Unit = { _, _, _ -> },
        onSourceProgress: (Int, Int, String) -> Unit = { _, _, _ -> },
    ) = execute(
        sourceUrls, expectedRevisions,
        Migration(targetsBySource, targetsByBook, expectedTargetFingerprints, cookieDecision,
            credentialDecision, overwriteDataConflicts, deleteUnknownCache, onProgress),
        onSourceProgress,
    )

    private data class Migration(
        val bySource: Map<String, String?>,
        val byBook: Map<String, String?>,
        val targetFingerprints: Map<String, String>,
        val cookie: CookieMigrationDecision,
        val credentials: CredentialMigrationDecision,
        val overwrite: Boolean,
        val deleteUnknown: Boolean,
        val onProgress: (Int, Int, String) -> Unit,
    )

    private data class SharedSnapshot(
        val cacheIndex: SourceCacheIndex,
        val cookiesByDomain: Map<String, List<String>>,
        val cookieUrls: Set<String>,
        val unknownValues: Map<String, Cache>,
        val cookieValues: Map<String, Cookie>,
    ) {
        fun cookies(url: String): Set<String> = buildSet {
            if (url in cookieUrls) add(url)
            addAll(cookiesByDomain[cookieDomainOf(url)].orEmpty())
        }
    }

    private fun snapshot(urls: Set<String>, migration: Migration?): SharedSnapshot {
        val owners = database.bookSourceDao.allPart.map { it.bookSourceUrl }
        val index = SourceCacheIndex(owners, cacheDao.allKeys())
        val cookieUrls = cookieDao.allUrls()
        val unknown = if (migration?.deleteUnknown == true) {
            urls.flatMapTo(hashSetOf(), index::unknownKeys).chunked(500)
                .flatMap(cacheDao::getByKeys).associateBy { it.key }
        } else emptyMap()
        val cookies = if (migration?.cookie == CookieMigrationDecision.Delete) {
            cookieUrls.mapNotNull(cookieDao::get).associateBy { it.url }
        } else emptyMap()
        return SharedSnapshot(
            index, cookieUrls.mapNotNull { url -> cookieDomainOf(url)?.let { it to url } }
                .groupBy({ it.first }, { it.second }), cookieUrls.toSet(), unknown, cookies,
        )
    }

    private suspend fun execute(
        urls: Set<String>,
        expected: Map<String, String>,
        migration: Migration?,
        progress: (Int, Int, String) -> Unit,
    ): List<BookSourceDeleteExecutionOutcome> = withContext(Dispatchers.IO) {
        if (urls.isEmpty()) return@withContext emptyList()
        // 管理页直接删除不读全库书源、书架、Cookie 和缓存来生成预览。
        val shared = if (expected.isNotEmpty() || migration != null) snapshot(urls, migration) else null
        val deleted = linkedSetOf<String>()
        val outcomes = mutableListOf<BookSourceDeleteExecutionOutcome>()
        try {
            for ((index, url) in urls.withIndex()) {
                currentCoroutineContext().ensureActive()
                progress(index + 1, urls.size, url)
                val target = migration?.bySource?.get(url)?.takeIf { it.isNotBlank() }
                try {
                    check(url.isNotBlank() && url !in retained()) { "retained" }
                    val request = prepare(url, target, urls, expected, migration, shared)
                    currentCoroutineContext().ensureActive()
                    // 提交后即使外层取消也必须登记成功项，防止清理结果和实际数据库状态脱节。
                    withContext(NonCancellable) {
                        database.withTransaction {
                            check(url !in retained()) { "retained" }
                            commit(request, migration, shared)
                        }
                        deleted += url
                        runCatching {
                            request.entries.forEach { CacheManager.deleteMemory(it.key) }
                            request.writes.forEach { CacheManager.deleteMemory(it.key) }
                        }.onFailure { AppLog.put("书源已删除，清理内存缓存失败", it) }
                        runCatching { changeBookSourceUseCase.publishChanges(request.changes) }
                            .onFailure { AppLog.put("书源迁移后同步章节缓存失败", it) }
                    }
                    outcomes += BookSourceDeleteExecutionOutcome(url, target, migration != null, true)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    outcomes += BookSourceDeleteExecutionOutcome(
                        url, target, false, false, error.message ?: error.javaClass.simpleName,
                        (error as? CacheConflict)?.keys.orEmpty(),
                    )
                }
            }
        } finally {
            if (deleted.isNotEmpty()) withContext(NonCancellable) {
                val surviving = database.bookSourceDao.allPart.mapTo(hashSetOf()) { it.bookSourceUrl }
                val removed = deleted - surviving
                if (shared != null && migration != null && removed.isNotEmpty()) {
                    runCatching { cleanupShared(removed, shared, migration) }
                        .onFailure { AppLog.put("书源迁移后共享数据清理失败，保留共享数据", it) }
                }
                removed.forEach { url ->
                    runCatching { SourceConfig.removeSource(url, surviving) }
                        .onFailure { AppLog.put("书源已删除，清理配置失败", it) }
                }
                runCatching { checkGateway.clearResults(removed) }
                    .onFailure { AppLog.put("书源已删除，清理校验任务失败", it) }
                runCatching { governancePreferences?.updateRetainedSourceUrls { it - removed } }
                    .onFailure { AppLog.put("书源已删除，清理保留锁失败", it) }
            }
        }
        outcomes
    }

    private data class PreparedSource(
        val url: String,
        val target: String?,
        val sourceFingerprint: String?,
        val targets: Map<String, String>,
        val entries: List<Cache>,
        val existing: Map<String, Cache>,
        val writes: List<Cache>,
        val changes: List<PreparedBookChange>,
        val revision: String?,
        val rssShared: Boolean,
    )

    private fun entries(url: String): List<Cache> =
        cacheDao.getSourceData(url).filter { classifySourceCacheKey(it.key, url) == SourceCacheOwnership.Explicit }
            .sortedBy { it.key }

    private suspend fun prepare(
        url: String,
        target: String?,
        deleting: Set<String>,
        expected: Map<String, String>,
        migration: Migration?,
        shared: SharedSnapshot?,
    ): PreparedSource {
        val source = database.bookSourceDao.getBookSource(url)
        check(source != null) { "source_changed" }
        val entries = entries(url)
        val books = if (shared != null) bookDao.getByOrigin(url) else emptyList()
        val revision = expected[url]
        if (expected.isNotEmpty()) {
            check(revision != null && shared != null && revision == deletionRevision(
                source, books.map { it.bookUrl }, entries, shared.cookies(url), shared.cacheIndex.unknownKeys(url),
            )) { "source_changed" }
        }
        val rssShared = database.rssSourceDao.has(url)
        val request = PreparedSource(url, target, source.behaviorFingerprint(), emptyMap(), entries,
            emptyMap(), emptyList(), emptyList(), revision, rssShared)
        if (migration == null) return request
        if (target == null) {
            check(books.isEmpty() && (entries.isEmpty() || rssShared)) { "missing_target" }
            return request
        }
        val targets = mutableMapOf<String, BookSource>()
        fun resolve(key: String): BookSource = targets.getOrPut(key) {
            check(key !in deleting) { "invalid_target" }
            val candidate = database.bookSourceDao.getBookSource(key)
            check(candidate != null) { "missing_target" }
            if (migration.targetFingerprints.isNotEmpty()) {
                check(migration.targetFingerprints[key] == candidate.behaviorFingerprint()) { "source_changed" }
            }
            candidate
        }
        resolve(target)
        val now = System.currentTimeMillis()
        val old = entries.filterNot { rssShared || (it.deadline != 0L && it.deadline <= now) }
        val mapped = old.mapNotNull { item ->
            if (isCredential(item.key, url)) {
                when (migration.credentials) {
                    CredentialMigrationDecision.Unspecified -> error("credentials_pending")
                    CredentialMigrationDecision.Delete -> return@mapNotNull null
                    CredentialMigrationDecision.Move -> check(canMoveCredentials(url, target)) { "unsafe_credentials" }
                }
            }
            val key = mapKey(item.key, url, target)
            check(classifySourceCacheKey(key, target) == SourceCacheOwnership.Explicit) { "invalid_target" }
            item.copy(key = key)
        }
        check(mapped.isEmpty() || !database.rssSourceDao.has(target)) { "unsafe_credentials" }
        val existing = loadTargets(mapped)
        val writes = planWrites(mapped, existing, target, migration.overwrite, now)
        val changes = books.mapIndexed { index, book ->
            currentCoroutineContext().ensureActive()
            migration.onProgress(index + 1, books.size, book.name)
            val key = if (book.bookUrl in migration.byBook) migration.byBook[book.bookUrl] else target
            check(!key.isNullOrBlank()) { "missing_target" }
            val chosen = resolve(key)
            check(chosen.bookSourceType == source.bookSourceType) { "invalid_target" }
            val prepared = withTimeoutOrNull(30_000L) {
                changeBookSourceUseCase.prepareChange(book, chosen.copy())
            }
            checkNotNull(prepared) { "book_migration_failed:1" }
        }
        return request.copy(
            targets = targets.mapValues { it.value.behaviorFingerprint() },
            existing = existing, writes = writes, changes = changes,
        )
    }

    private suspend fun commit(request: PreparedSource, migration: Migration?, shared: SharedSnapshot?) {
        val url = request.url
        val source = database.bookSourceDao.getBookSource(url)
        check(source != null && source.behaviorFingerprint() == request.sourceFingerprint &&
            database.rssSourceDao.has(url) == request.rssShared && entries(url) == request.entries
        ) { "source_changed" }
        val books = if (shared != null) bookDao.getByOrigin(url) else emptyList()
        if (request.revision != null && shared != null) {
            check(request.revision == deletionRevision(
                source, books.map { it.bookUrl }, request.entries,
                shared.cookies(url), shared.cacheIndex.unknownKeys(url),
            )) { "source_changed" }
        }
        if (migration != null) {
            check(books.map { it.bookUrl }.toSet() == request.changes.map { it.oldBook.bookUrl }.toSet()) {
                "source_changed"
            }
            request.targets.forEach { (target, fingerprint) ->
                check(database.bookSourceDao.getBookSource(target)?.behaviorFingerprint() == fingerprint) {
                    "source_changed"
                }
            }
            if (request.writes.isNotEmpty()) {
                check(request.target != null && !database.rssSourceDao.has(request.target)) { "unsafe_credentials" }
                check(loadTargets(request.writes) == request.existing) { "source_changed" }
            }
            changeBookSourceUseCase.commitPreparedChanges(request.changes)
            if (request.writes.isNotEmpty()) cacheDao.insert(*request.writes.toTypedArray())
            if (migration.cookie == CookieMigrationDecision.Copy && request.target != null) {
                copyCookie(url, request.target, migration.overwrite)
            }
        }
        if (!request.rssShared) request.entries.forEach { cacheDao.delete(it.key) }
        database.bookSourceCheckRecordDao.delete(url)
        database.bookSourceDao.delete(url)
    }

    private fun loadTargets(mapped: List<Cache>): Map<String, Cache> =
        mapped.map { it.key }.chunked(500).flatMap(cacheDao::getByKeys).associateBy { it.key }

    private class CacheConflict(val keys: List<String>) : IllegalStateException("data_conflict")

    private fun planWrites(
        mapped: List<Cache>,
        existing: Map<String, Cache>,
        target: String,
        overwrite: Boolean,
        now: Long,
    ): List<Cache> {
        val live = existing.filterValues { it.deadline == 0L || it.deadline > now }
        val plan = planSourceDataMigration(mapped.associate { it.key to it.value }, live.mapValues { it.value.value })
        val conflicts = mutableListOf<String>()
        val writes = mapped.mapIndexed { index, item ->
            val previous = live[item.key] ?: return@mapIndexed item
            val decision = plan[index].decision
            val credential = isCredential(item.key, target)
            // 登录头和账户是整体，禁止拼接来自不同凭据的字段。
            if (decision == SourceDataMigrationDecision.Confirm || (credential && previous.value != item.value)) {
                if (!overwrite) conflicts += item.key
                item
            } else if (decision == SourceDataMigrationDecision.Merge) {
                val merged = JsonParser.parseString(item.value).asJsonObject
                JsonParser.parseString(previous.value).asJsonObject.entrySet().forEach { (k, v) -> merged.add(k, v) }
                val deadline = if (item.deadline == 0L || previous.deadline == 0L) 0L
                    else maxOf(item.deadline, previous.deadline)
                item.copy(value = merged.toString(), deadline = deadline)
            } else if (decision == SourceDataMigrationDecision.Skip) previous else item
        }
        if (conflicts.isNotEmpty()) throw CacheConflict(conflicts)
        return writes
    }

    private fun mapKey(key: String, old: String, target: String): String = when (key) {
        old -> target
        "sourceVariable_$old" -> "sourceVariable_$target"
        "userInfo_$old" -> "userInfo_$target"
        "loginHeader_$old" -> "loginHeader_$target"
        else -> sourceVariablePrefix(target) + key.removePrefix(sourceVariablePrefix(old))
    }

    private fun isCredential(key: String, origin: String) =
        key == "userInfo_$origin" || key == "loginHeader_$origin"

    private fun copyCookie(old: String, target: String, overwrite: Boolean) {
        val domain = cookieDomainOf(old) ?: return
        if (domain != cookieDomainOf(target) || old == domain) return
        val cookie = cookieDao.get(old) ?: return
        if (cookieDao.hasUrl(domain) && !overwrite) return
        if (database.bookSourceDao.allPart.any {
                it.bookSourceUrl != old && it.bookSourceUrl != target && cookieDomainOf(it.bookSourceUrl) == domain
            } || database.rssSourceDao.all.any { cookieDomainOf(it.sourceUrl) == domain }) return
        cookieDao.insert(Cookie(domain, cookie.cookie))
        CacheManager.deleteMemory("${domain}_cookie")
        CacheManager.deleteMemory("${target}_cookie")
    }

    /** 不清理预览后新增或已变更的数据，批次中的失败项、重新导入的源及 RSS 共同保护共享项。 */
    private suspend fun cleanupShared(deleted: Set<String>, snapshot: SharedSnapshot, migration: Migration) {
        if (!migration.deleteUnknown && migration.cookie != CookieMigrationDecision.Delete) return
        database.withTransaction {
            val surviving = database.bookSourceDao.allPart.mapTo(hashSetOf()) { it.bookSourceUrl }
            database.rssSourceDao.all.mapTo(surviving) { it.sourceUrl }
            if (migration.cookie == CookieMigrationDecision.Delete) {
                val protected = surviving.mapNotNullTo(hashSetOf(), ::cookieDomainOf)
                for (key in deleted.flatMapTo(hashSetOf(), snapshot::cookies)) {
                    val domain = cookieDomainOf(key) ?: continue
                    val value = snapshot.cookieValues[key] ?: continue
                    if (domain !in protected && cookieDao.get(key) == value) {
                        cookieDao.delete(key)
                        CacheManager.deleteMemory("${key}_cookie")
                    }
                }
            }
            if (migration.deleteUnknown) {
                val keys = deleted.flatMapTo(hashSetOf(), snapshot.cacheIndex::unknownKeys)
                val live = SourceCacheIndex(surviving, keys)
                val protected = surviving.flatMapTo(hashSetOf(), live::unknownKeys)
                for (key in keys) {
                    val value = snapshot.unknownValues[key] ?: continue
                    if (key !in surviving && key !in protected && cacheDao.get(key) == value) {
                        cacheDao.delete(key)
                        CacheManager.deleteMemory(key)
                    }
                }
            }
        }
    }
}
