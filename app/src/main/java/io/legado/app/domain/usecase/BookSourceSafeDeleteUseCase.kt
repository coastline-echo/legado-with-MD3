package io.legado.app.domain.usecase

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.legado.app.data.dao.BookDao
import io.legado.app.data.dao.CacheDao
import io.legado.app.data.dao.CookieDao
import io.legado.app.data.entities.Cache
import io.legado.app.data.entities.Cookie
import io.legado.app.data.repository.BookSourceRepository
import io.legado.app.domain.gateway.BookSourceCheckGateway
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 书源安全删除与数据迁移用例：
 * 组合调用 [ChangeBookSourceUseCase] 完成书籍换源，并负责 Cookie 与显式变量/缓存迁移；
 * 任一换源失败或存在未决数据键冲突时，严禁删除原书源。
 */
class BookSourceSafeDeleteUseCase(
    private val bookDao: BookDao,
    private val cookieDao: CookieDao,
    private val cacheDao: CacheDao,
    private val bookSourceRepository: BookSourceRepository,
    private val checkGateway: BookSourceCheckGateway,
    private val changeBookSourceUseCase: ChangeBookSourceUseCase,
) {
    suspend fun deleteDirect(sourceUrls: Set<String>): List<BookSourceDeleteExecutionOutcome> =
        withContext(Dispatchers.IO) {
            if (sourceUrls.isEmpty()) return@withContext emptyList()
            val outcomes = sourceUrls.map { url ->
                runCatching {
                    bookSourceRepository.deleteSource(url)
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
            if (deletedUrls.isNotEmpty()) {
                checkGateway.clearResults(deletedUrls)
            }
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
        val referencedBookCounts = sourceUrls.associateWith { bookDao.countByOrigin(it) }
        val validation = validateBatchDeleteTargets(
            sourceUrls = sourceUrls,
            referencedBookCounts = referencedBookCounts,
            migrationTargets = targetsBySource,
        )
        if (!validation.canProceed) {
            return@withContext sourceUrls.map { url ->
                val reason = validation.invalidTargetSourceUrls[url]
                    ?: if (url in validation.missingTargetSourceUrls) "missing_target" else "invalid_target"
                BookSourceDeleteExecutionOutcome(
                    sourceUrl = url,
                    targetUrl = targetsBySource[url],
                    migratedSucceeded = false,
                    deleted = false,
                    failureReason = reason,
                )
            }
        }
        val missingOrInvalidTarget = sourceUrls.filter { url ->
            val target = targetsBySource[url]
            target.isNullOrBlank() || target !in allSourcesByUrl || target in sourceUrls
        }
        if (missingOrInvalidTarget.isNotEmpty()) {
            return@withContext sourceUrls.map { url ->
                BookSourceDeleteExecutionOutcome(
                    sourceUrl = url,
                    targetUrl = targetsBySource[url],
                    migratedSucceeded = false,
                    deleted = false,
                    failureReason = if (url in missingOrInvalidTarget) "missing_target" else "aborted",
                )
            }
        }

        val allCookieUrls = cookieDao.allUrls()
        val allCacheKeys = cacheDao.allKeys()
        val outcomes = mutableListOf<BookSourceDeleteExecutionOutcome>()

        sourceUrls.forEach { sourceUrl ->
            val targetUrl = targetsBySource[sourceUrl]
            val targetSource = targetUrl?.let(allSourcesByUrl::get)
            if (targetUrl == null || targetSource == null) {
                outcomes += BookSourceDeleteExecutionOutcome(
                    sourceUrl = sourceUrl,
                    targetUrl = targetUrl,
                    migratedSucceeded = false,
                    deleted = false,
                    failureReason = "missing_target",
                )
                return@forEach
            }

            var hasMigrationFailure = false
            var failureReason: String? = null

            // 1. 书籍换源迁移（组合调用既有 ChangeBookSourceUseCase，不改动其内部职责）
            val books = bookDao.getByOrigin(sourceUrl)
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

            // 2. 显式变量/缓存迁移与冲突检查
            val conflictKeys = migrateExplicitCaches(
                sourceUrl = sourceUrl,
                targetUrl = targetUrl,
                overwriteDataConflicts = overwriteDataConflicts,
            )
            if (conflictKeys.isNotEmpty()) {
                failureReason = failureReason ?: "data_conflict"
            }

            // 3. Cookie 迁移（共享 Cookie 自动保护，仅同域且明确选择 Copy 时复制）
            if (!hasMigrationFailure && conflictKeys.isEmpty()) {
                migrateCookies(
                    sourceUrl = sourceUrl,
                    targetUrl = targetUrl,
                    allCookieUrls = allCookieUrls,
                    allSourceUrls = allSourcesByUrl.keys,
                    requestedDecision = cookieDecision,
                )
                if (deleteUnknownCache) {
                    allCacheKeys.forEach { key ->
                        if (classifySourceCacheKey(key, sourceUrl) == SourceCacheOwnership.Unknown &&
                            classifySourceCacheKey(key, targetUrl) == null
                        ) {
                            cacheDao.delete(key)
                        }
                    }
                }
            }

            val allowDelete = canDeleteSourceAfterMigration(
                migrationSucceeded = !hasMigrationFailure,
                unresolvedConflicts = conflictKeys,
            )
            if (allowDelete) {
                bookSourceRepository.deleteSource(sourceUrl)
                checkGateway.clearResults(setOf(sourceUrl))
            }
            outcomes += BookSourceDeleteExecutionOutcome(
                sourceUrl = sourceUrl,
                targetUrl = targetUrl,
                migratedSucceeded = !hasMigrationFailure && conflictKeys.isEmpty(),
                deleted = allowDelete,
                failureReason = failureReason,
                conflictKeys = conflictKeys,
            )
        }
        outcomes
    }

    private fun migrateExplicitCaches(
        sourceUrl: String,
        targetUrl: String,
        overwriteDataConflicts: Boolean,
    ): List<String> {
        val oldEntries = cacheDao.getSourceData(sourceUrl)
        if (oldEntries.isEmpty()) return emptyList()

        val mappedPairs = oldEntries.mapNotNull { entry ->
            val targetKey = mapSourceDataKey(entry.key, sourceUrl, targetUrl) ?: return@mapNotNull null
            Triple(entry, targetKey, entry.value)
        }
        val targetExisting = if (mappedPairs.isEmpty()) {
            emptyMap()
        } else {
            cacheDao.getByKeys(mappedPairs.map { it.second }).associateBy { it.key }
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
        if (unresolved.isNotEmpty()) {
            return unresolved
        }

        val planByKey = plan.associateBy { it.key }
        mappedPairs.forEach { (oldEntry, targetKey, oldValue) ->
            val decision = planByKey[targetKey]?.decision ?: SourceDataMigrationDecision.Skip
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
                }

                SourceDataMigrationDecision.Merge -> {
                    val merged = mergeJsonObjects(
                        existingJson = targetExisting[targetKey]?.value,
                        incomingJson = oldValue,
                    ) ?: oldValue
                    cacheDao.insert(
                        Cache(
                            key = targetKey,
                            value = merged,
                            deadline = maxOf(oldEntry.deadline, targetExisting[targetKey]?.deadline ?: 0L),
                        )
                    )
                    cacheDao.delete(oldEntry.key)
                }

                SourceDataMigrationDecision.KeepTarget,
                SourceDataMigrationDecision.KeepBoth,
                SourceDataMigrationDecision.Skip -> Unit
            }
        }
        return emptyList()
    }

    private fun migrateCookies(
        sourceUrl: String,
        targetUrl: String,
        allCookieUrls: Collection<String>,
        allSourceUrls: Collection<String>,
        requestedDecision: CookieMigrationDecision,
    ) {
        if (requestedDecision != CookieMigrationDecision.Copy) return
        val impact = findCookieImpact(sourceUrl, allCookieUrls, allSourceUrls)
        val oldDomain = cookieDomainOf(sourceUrl)
        val targetDomain = cookieDomainOf(targetUrl)
        val targetHasCookie = cookieDao.hasUrl(targetUrl) ||
            (targetDomain != null && cookieDao.hasUrl(targetDomain))
        val effectiveDecision = classifyCookieMigration(
            oldDomain = oldDomain,
            targetDomain = targetDomain,
            targetHasCookie = targetHasCookie,
            sharedByOtherSources = impact.sharedCookieSourceUrls.isNotEmpty(),
        )
        if (effectiveDecision != CookieMigrationDecision.Copy || targetDomain.isNullOrBlank()) return

        val sourceCookie = cookieDao.get(sourceUrl)
            ?: oldDomain?.let { cookieDao.get(it) }
            ?: return
        cookieDao.insert(Cookie(url = targetDomain, cookie = sourceCookie.cookie))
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
