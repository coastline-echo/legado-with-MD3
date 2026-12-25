package io.legado.app.domain.usecase

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.legado.app.data.dao.BookDao
import io.legado.app.data.dao.CacheDao
import io.legado.app.data.dao.CookieDao
import io.legado.app.data.entities.Cache
import io.legado.app.data.entities.Cookie
import io.legado.app.data.repository.BookSourceGovernancePreferencesRepository
import io.legado.app.data.repository.BookSourceRepository
import io.legado.app.domain.gateway.BookSourceCheckGateway
import io.legado.app.help.CacheManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 书源安全删除与数据迁移用例：
 * 组合调用 [ChangeBookSourceUseCase] 完成书籍换源，并负责 Cookie 与显式变量/缓存迁移；
 * 先预检缓存冲突再换源，换源失败或存在未决数据键冲突时严禁删除原书源及原源缓存。
 */
class BookSourceSafeDeleteUseCase(
    private val bookDao: BookDao,
    private val cookieDao: CookieDao,
    private val cacheDao: CacheDao,
    private val bookSourceRepository: BookSourceRepository,
    private val checkGateway: BookSourceCheckGateway,
    private val changeBookSourceUseCase: ChangeBookSourceUseCase,
    private val governancePreferences: BookSourceGovernancePreferencesRepository? = null,
) {
    suspend fun deleteDirect(sourceUrls: Set<String>): List<BookSourceDeleteExecutionOutcome> =
        withContext(Dispatchers.IO) {
            if (sourceUrls.isEmpty()) return@withContext emptyList()
            val outcomes = sourceUrls.map { url ->
                runCatching {
                    bookSourceRepository.deleteSource(url)
                    cacheDao.delete(url)
                    runCatching { CacheManager.deleteMemory(url) }
                }.fold(
                    onSuccess = {
                        BookSourceDeleteExecutionOutcome(
                            sourceUrl = url,
                            targetUrl = null,
                            migratedSucceeded = false,
                            deleted = true,
                        )
                    },
                    onFailure = { error ->
                        if (error is CancellationException) throw error
                        BookSourceDeleteExecutionOutcome(
                            sourceUrl = url,
                            targetUrl = null,
                            migratedSucceeded = false,
                            deleted = false,
                            failureReason = error.localizedMessage ?: error.javaClass.simpleName,
                        )
                    },
                )
            }
            val deletedUrls = outcomes.filter { it.deleted }.mapTo(hashSetOf()) { it.sourceUrl }
            cleanupPostDelete(deletedUrls)
            outcomes
        }

    suspend fun migrateAndDelete(
        sourceUrls: Set<String>,
        targetsBySource: Map<String, String?>,
        cookieDecision: CookieMigrationDecision = CookieMigrationDecision.Keep,
        overwriteDataConflicts: Boolean = false,
        deleteUnknownCache: Boolean = false,
        onProgress: (Int, Int, String) -> Unit = { _, _, _ -> },
    ): List<BookSourceDeleteExecutionOutcome> = withContext(Dispatchers.IO) {
        if (sourceUrls.isEmpty()) return@withContext emptyList()
        val allSourcesByUrl = bookSourceRepository.getAll().associateBy { it.bookSourceUrl }
        val survivingSourceUrls = allSourcesByUrl.keys - sourceUrls
        val bookCountsByOrigin = bookDao.countByOrigins().associate { it.origin to it.count }
        val referencedBookCounts = sourceUrls.associateWith { bookCountsByOrigin[it] ?: 0 }
        val validation = validateBatchDeleteTargets(
            sourceUrls = sourceUrls,
            referencedBookCounts = referencedBookCounts,
            migrationTargets = targetsBySource,
        )
        if (!validation.canProceed) {
            return@withContext sourceUrls.map { url ->
                val reason = when (url) {
                    in validation.invalidTargetSourceUrls -> "invalid_target"
                    in validation.missingTargetSourceUrls -> "missing_target"
                    else -> "aborted"
                }
                BookSourceDeleteExecutionOutcome(
                    sourceUrl = url,
                    targetUrl = targetsBySource[url],
                    migratedSucceeded = false,
                    deleted = false,
                    failureReason = reason,
                )
            }
        }

        // 仅对“有关联书籍”或“显式指定了非空迁移目标”的源校验目标必须存在且不在待删集内
        val invalidOrMissingSources = sourceUrls.filter { url ->
            val target = targetsBySource[url]
            val requiresTarget = (referencedBookCounts[url] ?: 0) > 0 || !target.isNullOrBlank()
            requiresTarget && (target.isNullOrBlank() || target !in allSourcesByUrl || target in sourceUrls)
        }
        if (invalidOrMissingSources.isNotEmpty()) {
            val invalidSet = invalidOrMissingSources.toSet()
            return@withContext sourceUrls.map { url ->
                val target = targetsBySource[url]
                val reason = when {
                    url !in invalidSet -> "aborted"
                    target.isNullOrBlank() || target !in allSourcesByUrl -> "missing_target"
                    else -> "invalid_target"
                }
                BookSourceDeleteExecutionOutcome(
                    sourceUrl = url,
                    targetUrl = target,
                    migratedSucceeded = false,
                    deleted = false,
                    failureReason = reason,
                )
            }
        }

        val allCookieUrls = cookieDao.allUrls()
        val allCacheKeys = cacheDao.allKeys()
        val outcomes = mutableListOf<BookSourceDeleteExecutionOutcome>()
        val deletedUrls = mutableSetOf<String>()

        sourceUrls.forEach { sourceUrl ->
            val targetUrl = targetsBySource[sourceUrl]?.takeIf { it.isNotBlank() }
            val targetSource = targetUrl?.let(allSourcesByUrl::get)
            val books = bookDao.getByOrigin(sourceUrl)
            if (books.isNotEmpty() && (targetUrl == null || targetSource == null)) {
                outcomes += BookSourceDeleteExecutionOutcome(
                    sourceUrl = sourceUrl,
                    targetUrl = targetUrl,
                    migratedSucceeded = false,
                    deleted = false,
                    failureReason = "missing_target",
                )
                return@forEach
            }

            // 无目标源且无关联书籍时，直接安全删除并清理本源残留
            if (targetUrl == null || targetSource == null) {
                val directResult = runCatching {
                    bookSourceRepository.deleteSource(sourceUrl)
                    cacheDao.delete(sourceUrl)
                    runCatching { CacheManager.deleteMemory(sourceUrl) }
                }
                val deleted = directResult.isSuccess
                if (deleted) deletedUrls += sourceUrl
                directResult.exceptionOrNull()?.let { if (it is CancellationException) throw it }
                outcomes += BookSourceDeleteExecutionOutcome(
                    sourceUrl = sourceUrl,
                    targetUrl = null,
                    migratedSucceeded = deleted,
                    deleted = deleted,
                    failureReason = directResult.exceptionOrNull()
                        ?.let { it.localizedMessage ?: it.javaClass.simpleName },
                )
                return@forEach
            }

            val itemOutcome = runCatching {
                // 0. 先只读预检显式变量/缓存冲突：存在未决冲突时绝不提前改写书架书籍
                val cachePlan = prepareExplicitCacheMigration(
                    sourceUrl = sourceUrl,
                    targetUrl = targetUrl,
                    overwriteDataConflicts = overwriteDataConflicts,
                )
                if (cachePlan.unresolvedConflicts.isNotEmpty()) {
                    return@runCatching BookSourceDeleteExecutionOutcome(
                        sourceUrl = sourceUrl,
                        targetUrl = targetUrl,
                        migratedSucceeded = false,
                        deleted = false,
                        failureReason = "data_conflict",
                        conflictKeys = cachePlan.unresolvedConflicts,
                    )
                }

                // 1. 书籍换源迁移（组合调用既有 ChangeBookSourceUseCase，不改动其内部职责）
                var hasMigrationFailure = false
                var failureReason: String? = null
                if (books.isNotEmpty()) {
                    val changeResult = changeBookSourceUseCase.batchChangeTo(
                        books = books,
                        source = targetSource,
                        options = ChangeSourceMigrationOptions(),
                        onProgress = onProgress,
                    )
                    if (changeResult.failedCount > 0) {
                        hasMigrationFailure = true
                        failureReason = "book_migration_failed:${changeResult.failedCount}"
                    }
                }

                // 2. 仅在书籍换源全部成功后才迁移/删除显式缓存与 Cookie，避免残留源失活
                if (!hasMigrationFailure) {
                    applyExplicitCacheMigration(cachePlan)
                    migrateCookies(
                        sourceUrl = sourceUrl,
                        targetUrl = targetUrl,
                        allCookieUrls = allCookieUrls,
                        survivingSourceUrls = survivingSourceUrls,
                        requestedDecision = cookieDecision,
                        overwriteDataConflicts = overwriteDataConflicts,
                    )
                    if (deleteUnknownCache && sourceUrl.isNotBlank()) {
                        allCacheKeys.forEach { key ->
                            val matchesSource = classifySourceCacheKey(key, sourceUrl) == SourceCacheOwnership.Unknown
                            val ownedByTarget = classifySourceCacheKey(key, targetUrl) != null
                            val ownedByOtherSurviving = survivingSourceUrls.any { other ->
                                classifySourceCacheKey(key, other) != null
                            }
                            if (matchesSource && !ownedByTarget && !ownedByOtherSurviving) {
                                cacheDao.delete(key)
                                runCatching { CacheManager.deleteMemory(key) }
                            }
                        }
                    }
                }

                val allowDelete = canDeleteSourceAfterMigration(
                    migrationSucceeded = !hasMigrationFailure,
                    unresolvedConflicts = cachePlan.unresolvedConflicts,
                )
                if (allowDelete) {
                    bookSourceRepository.deleteSource(sourceUrl)
                    cacheDao.delete(sourceUrl)
                    runCatching { CacheManager.deleteMemory(sourceUrl) }
                    deletedUrls += sourceUrl
                }
                BookSourceDeleteExecutionOutcome(
                    sourceUrl = sourceUrl,
                    targetUrl = targetUrl,
                    migratedSucceeded = !hasMigrationFailure,
                    deleted = allowDelete,
                    failureReason = failureReason,
                )
            }.getOrElse { error ->
                if (error is CancellationException) throw error
                BookSourceDeleteExecutionOutcome(
                    sourceUrl = sourceUrl,
                    targetUrl = targetUrl,
                    migratedSucceeded = false,
                    deleted = false,
                    failureReason = error.localizedMessage ?: error.javaClass.simpleName,
                )
            }
            outcomes += itemOutcome
        }
        cleanupPostDelete(deletedUrls)
        outcomes
    }

    private suspend fun cleanupPostDelete(deletedUrls: Set<String>) {
        if (deletedUrls.isEmpty()) return
        checkGateway.clearResults(deletedUrls)
        governancePreferences?.updateRetainedSourceUrls { current -> current - deletedUrls }
    }

    private data class PreparedExplicitCacheMigration(
        val mappedPairs: List<Triple<Cache, String, String?>>,
        val targetExisting: Map<String, Cache>,
        val planByKey: Map<String, SourceDataMigrationItem>,
        val unresolvedConflicts: List<String>,
    )

    private fun prepareExplicitCacheMigration(
        sourceUrl: String,
        targetUrl: String,
        overwriteDataConflicts: Boolean,
    ): PreparedExplicitCacheMigration {
        val now = System.currentTimeMillis()
        val oldEntries = cacheDao.getSourceData(sourceUrl).filter { entry ->
            classifySourceCacheKey(entry.key, sourceUrl) == SourceCacheOwnership.Explicit &&
                (entry.deadline == 0L || entry.deadline > now)
        }
        if (oldEntries.isEmpty()) {
            return PreparedExplicitCacheMigration(emptyList(), emptyMap(), emptyMap(), emptyList())
        }

        val mappedPairs = oldEntries.mapNotNull { entry ->
            val targetKey = mapSourceDataKey(entry.key, sourceUrl, targetUrl) ?: return@mapNotNull null
            Triple(entry, targetKey, entry.value)
        }
        val targetExisting = if (mappedPairs.isEmpty()) {
            emptyMap()
        } else {
            mappedPairs.map { it.second }
                .distinct()
                .chunked(500)
                .flatMap { cacheDao.getByKeys(it) }
                .filter { it.deadline == 0L || it.deadline > now }
                .associateBy { it.key }
        }
        val oldMap = mappedPairs.associate { it.second to it.third }
        val targetMap = mappedPairs.associate { (_, targetKey, _) ->
            targetKey to targetExisting[targetKey]?.value
        }
        val plan = planSourceDataMigration(oldMap, targetMap)
        val rawConflicts = plan.filter { it.decision == SourceDataMigrationDecision.Confirm }
            .map { it.key }
        val unresolved = unresolvedMigrationConflictKeys(
            conflictKeys = rawConflicts,
            confirmedKeys = emptySet(),
            keepAll = overwriteDataConflicts,
        )
        return PreparedExplicitCacheMigration(
            mappedPairs = mappedPairs,
            targetExisting = targetExisting,
            planByKey = plan.associateBy { it.key },
            unresolvedConflicts = unresolved,
        )
    }

    private fun applyExplicitCacheMigration(prepared: PreparedExplicitCacheMigration) {
        prepared.mappedPairs.forEach { (oldEntry, targetKey, oldValue) ->
            val decision = prepared.planByKey[targetKey]?.decision ?: SourceDataMigrationDecision.Skip
            when (decision) {
                SourceDataMigrationDecision.Move,
                SourceDataMigrationDecision.Confirm -> {
                    cacheDao.insert(
                        Cache(
                            key = targetKey,
                            value = oldValue,
                            deadline = oldEntry.deadline,
                        )
                    )
                    cacheDao.delete(oldEntry.key)
                    runCatching {
                        CacheManager.deleteMemory(oldEntry.key)
                        CacheManager.deleteMemory(targetKey)
                    }
                }

                SourceDataMigrationDecision.Merge -> {
                    val existing = prepared.targetExisting[targetKey]
                    val merged = mergeJsonObjects(
                        existingJson = existing?.value,
                        incomingJson = oldValue,
                    ) ?: oldValue
                    cacheDao.insert(
                        Cache(
                            key = targetKey,
                            value = merged,
                            deadline = mergeDeadline(oldEntry.deadline, existing?.deadline ?: 0L),
                        )
                    )
                    cacheDao.delete(oldEntry.key)
                    runCatching {
                        CacheManager.deleteMemory(oldEntry.key)
                        CacheManager.deleteMemory(targetKey)
                    }
                }

                SourceDataMigrationDecision.KeepTarget,
                SourceDataMigrationDecision.KeepBoth,
                SourceDataMigrationDecision.Skip -> Unit
            }
        }
    }

    private fun mergeDeadline(first: Long, second: Long): Long =
        if (first == 0L || second == 0L) 0L else maxOf(first, second)

    private fun migrateCookies(
        sourceUrl: String,
        targetUrl: String,
        allCookieUrls: Collection<String>,
        survivingSourceUrls: Collection<String>,
        requestedDecision: CookieMigrationDecision,
        overwriteDataConflicts: Boolean,
    ) {
        if (requestedDecision == CookieMigrationDecision.Keep) return
        val oldDomain = cookieDomainOf(sourceUrl)
        val targetDomain = cookieDomainOf(targetUrl)

        when (requestedDecision) {
            CookieMigrationDecision.Copy -> {
                val impact = findCookieImpact(sourceUrl, allCookieUrls, survivingSourceUrls - targetUrl)
                if (oldDomain.isNullOrBlank() || targetDomain.isNullOrBlank() || oldDomain != targetDomain) {
                    return
                }
                if (impact.sharedCookieSourceUrls.isNotEmpty()) return
                val sourceUrlCookie = cookieDao.get(sourceUrl)
                val targetHasCookie = cookieDao.hasUrl(targetDomain)
                if (sourceUrlCookie != null && sourceUrl != targetDomain && targetHasCookie && !overwriteDataConflicts) {
                    return
                }
                val sourceCookie = sourceUrlCookie ?: cookieDao.get(oldDomain) ?: return
                cookieDao.insert(Cookie(url = targetDomain, cookie = sourceCookie.cookie))
                runCatching {
                    CacheManager.deleteMemory("${targetDomain}_cookie")
                    CacheManager.deleteMemory("${targetUrl}_cookie")
                }
            }

            CookieMigrationDecision.Delete -> {
                // 删除 Cookie 必须同时保护迁移目标源（以及其它存活源）正在使用的同域 Cookie
                val impact = findCookieImpact(sourceUrl, allCookieUrls, survivingSourceUrls)
                if (impact.sharedCookieSourceUrls.isNotEmpty()) return
                impact.cookieUrls.forEach { cookieUrl ->
                    cookieDao.delete(cookieUrl)
                    runCatching { CacheManager.deleteMemory("${cookieUrl}_cookie") }
                }
                oldDomain?.let { domain ->
                    cookieDao.delete(domain)
                    runCatching { CacheManager.deleteMemory("${domain}_cookie") }
                }
            }

            CookieMigrationDecision.Keep,
            CookieMigrationDecision.Confirm -> Unit
        }
    }

    private fun mapSourceDataKey(
        oldKey: String,
        sourceUrl: String,
        targetUrl: String,
    ): String? = when {
        oldKey == sourceUrl -> targetUrl
        oldKey == "sourceVariable_$sourceUrl" -> "sourceVariable_$targetUrl"
        oldKey == "userInfo_$sourceUrl" -> "userInfo_$targetUrl"
        oldKey == "loginHeader_$sourceUrl" -> "loginHeader_$targetUrl"
        oldKey.startsWith("v_${sourceUrl}_") ->
            "v_${targetUrl}_${oldKey.removePrefix("v_${sourceUrl}_")}"
        else -> null
    }

    private fun mergeJsonObjects(existingJson: String?, incomingJson: String?): String? {
        val existingObj = existingJson?.let { runCatching { JsonParser.parseString(it) }.getOrNull() as? JsonObject }
            ?: return incomingJson
        val incomingObj = incomingJson?.let { runCatching { JsonParser.parseString(it) }.getOrNull() as? JsonObject }
            ?: return existingJson
        val merged = JsonObject()
        incomingObj.entrySet().forEach { (k, v) -> merged.add(k, v) }
        existingObj.entrySet().forEach { (k, v) -> merged.add(k, v) }
        return merged.toString()
    }
}
