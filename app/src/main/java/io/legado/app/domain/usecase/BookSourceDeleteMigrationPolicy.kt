package io.legado.app.domain.usecase

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.legado.app.data.entities.Cookie
import io.legado.app.utils.normalizeBookSourceIdentity
import okhttp3.internal.publicsuffix.PublicSuffixDatabase
import java.net.URI
import java.util.Locale

enum class BookSourceDataType {
    Variable,
    UserInfo,
    LoginHeader,
    Cache,
}

data class BookSourceDataPreview(
    val type: BookSourceDataType,
    val key: String,
    val sizeBytes: Int,
    val deadline: Long,
)

data class BookSourceFileCachePreview(
    val path: String,
    val sizeBytes: Long,
    val lastModified: Long,
    val bookUrl: String? = null,
)

enum class SourceCacheOwnership {
    Explicit,
    Unknown,
}

enum class SourceDataMigrationDecision {
    Move,
    Merge,
    KeepTarget,
    KeepBoth,
    Skip,
    Confirm,
}

enum class CookieMigrationDecision {
    Keep,
    Copy,
    Delete,
    Confirm,
}

enum class UnknownCacheMigrationDecision {
    Keep,
    Delete,
    Move,
}

enum class FileCacheMigrationDecision {
    Keep,
    Delete,
    Move,
}

data class CookieMigrationPlan(
    val oldDomain: String?,
    val targetDomain: String?,
    val cookies: List<Cookie> = emptyList(),
    val sharedByOtherSources: Boolean = false,
    val targetHasCookie: Boolean = false,
) {
    val defaultDecision: CookieMigrationDecision
        get() = classifyCookieMigration(
            oldDomain = oldDomain,
            targetDomain = targetDomain,
            targetHasCookie = targetHasCookie,
            sharedByOtherSources = sharedByOtherSources,
        )
}

data class SourceDataMigrationItem(
    val key: String,
    val decision: SourceDataMigrationDecision,
)

data class CookieImpactAnalysis(
    val cookieUrls: List<String>,
    val sharedCookieSourceUrls: List<String>,
)

data class BookSourceDeleteImpactSummary(
    val sourceUrl: String,
    val referencedBookCount: Int,
    val hasCookie: Boolean,
    val hasVariablesOrCache: Boolean,
    val cookieUrls: List<String> = emptyList(),
    val sharedCookieSourceUrls: List<String> = emptyList(),
    val sourceDataItems: List<BookSourceDataPreview> = emptyList(),
    val unknownSourceDataItems: List<BookSourceDataPreview> = emptyList(),
    val fileCacheItems: List<BookSourceFileCachePreview> = emptyList(),
) {
    val requiresConfirmation: Boolean
        get() = referencedBookCount > 0 || hasCookie || hasVariablesOrCache
}

data class BookSourceBatchDeleteValidation(
    val canProceed: Boolean,
    val missingTargetSourceUrls: Set<String> = emptySet(),
    val invalidTargetSourceUrls: Map<String, String> = emptyMap(),
)

data class BookSourceDeleteExecutionOutcome(
    val sourceUrl: String,
    val targetUrl: String?,
    val migratedSucceeded: Boolean,
    val deleted: Boolean,
    val failureReason: String? = null,
    val conflictKeys: List<String> = emptyList(),
)

private val IPV4_HOST_REGEX = Regex("^\\d{1,3}(?:\\.\\d{1,3}){3}$")

/** 提取 Cookie 对应的规范化域名（用于识别同域共享 Cookie，避免误删影响其他书源）。 */
fun cookieDomainOf(value: String): String? = runCatching {
    val raw = value.substringBefore('|').trim()
    if (raw.isBlank()) return@runCatching null
    val candidate = if (raw.contains("://")) raw else "https://$raw"
    val host = URI(candidate).host?.lowercase(Locale.ROOT)?.trimStart('.') ?: return@runCatching null
    if (host.contains(':') || IPV4_HOST_REGEX.matches(host)) {
        host
    } else {
        val effective = runCatching { PublicSuffixDatabase.get().getEffectiveTldPlusOne(host) }
            .getOrNull()
        effective?.takeIf { it != host || host.count { c -> c == '.' } < 2 }
            ?: host.split('.').takeLast(2).joinToString(".")
    }
}.getOrNull()

/** 判定 Cookie 迁移默认策略：被其他源共享时默认保留，目标已有 Cookie 时需人工确认。 */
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

/** 分析待删除书源关联的 Cookie 及同域共享该 Cookie 的其他书源。 */
fun findCookieImpact(
    sourceUrl: String,
    allCookieUrls: Collection<String>,
    allSourceUrls: Collection<String>,
): CookieImpactAnalysis {
    val sourceHost = normalizeBookSourceIdentity(sourceUrl)?.host
    val cookieDomains = allCookieUrls.mapNotNull(::cookieDomainOf)
        .filter { domain -> sourceHost == domain || sourceHost?.endsWith(".$domain") == true }
        .toSet()
    val matchedCookieUrls = allCookieUrls.filter { url ->
        url == sourceUrl || (cookieDomainOf(url) in cookieDomains)
    }
    val sharedSourceUrls = if (cookieDomains.isEmpty()) {
        emptyList()
    } else {
        allSourceUrls
            .filterNot { it == sourceUrl }
            .filter { candidate ->
                val host = normalizeBookSourceIdentity(candidate)?.host
                cookieDomains.any { domain -> host == domain || host?.endsWith(".$domain") == true }
            }
    }
    return CookieImpactAnalysis(
        cookieUrls = matchedCookieUrls,
        sharedCookieSourceUrls = sharedSourceUrls,
    )
}

/** 识别缓存键对特定书源的归属程度（显式键 vs 仅包含 URL 的未知键）。 */
fun classifySourceCacheKey(key: String, sourceUrl: String): SourceCacheOwnership? = when {
    sourceUrl.isBlank() -> null
    key == sourceUrl ||
        key == "sourceVariable_$sourceUrl" ||
        key.startsWith("v_${sourceUrl}_") ||
        key == "userInfo_$sourceUrl" ||
        key == "loginHeader_$sourceUrl" -> SourceCacheOwnership.Explicit
    key.contains(sourceUrl) -> SourceCacheOwnership.Unknown
    else -> null
}

/**
 * 为变量、用户信息和登录头生成默认迁移计划。
 * 目标存在冲突值时绝不静默覆盖，必须返回 [SourceDataMigrationDecision.Confirm]。
 */
fun planSourceDataMigration(
    oldData: Map<String, String?>,
    targetData: Map<String, String?>,
): List<SourceDataMigrationItem> = oldData.map { (key, value) ->
    val targetValue = targetData[key]
    val decision = when {
        value == null -> SourceDataMigrationDecision.Skip
        targetValue == null -> SourceDataMigrationDecision.Move
        value == targetValue -> SourceDataMigrationDecision.Skip
        canMergeJsonObjectsWithoutConflict(value, targetValue) -> SourceDataMigrationDecision.Merge
        else -> SourceDataMigrationDecision.Confirm
    }
    SourceDataMigrationItem(key = key, decision = decision)
}

fun unresolvedMigrationConflictKeys(
    conflictKeys: List<String>,
    confirmedKeys: Set<String>,
    keepAll: Boolean = false,
): List<String> = if (keepAll) emptyList() else conflictKeys.filterNot { it in confirmedKeys }

/** 原子删除保护：仅当迁移成功且无未决冲突键时才允许删除原书源。 */
fun canDeleteSourceAfterMigration(
    migrationSucceeded: Boolean,
    unresolvedConflicts: List<String>,
): Boolean = migrationSucceeded && unresolvedConflicts.isEmpty()

/**
 * 校验批量删除/迁移的目标映射：
 * - 无关联书籍的源可直接删除，不需要迁移目标；
 * - 有关联书籍的源必须各自指定有效目标，且目标不能是自身或另一个待删除源。
 */
fun validateBatchDeleteTargets(
    sourceUrls: Set<String>,
    referencedBookCounts: Map<String, Int>,
    migrationTargets: Map<String, String?>,
): BookSourceBatchDeleteValidation {
    val missing = mutableSetOf<String>()
    val invalid = mutableMapOf<String, String>()
    sourceUrls.forEach { sourceUrl ->
        val bookCount = referencedBookCounts[sourceUrl] ?: 0
        if (bookCount > 0) {
            val target = migrationTargets[sourceUrl]
            when {
                target.isNullOrBlank() -> missing += sourceUrl
                target == sourceUrl || target in sourceUrls -> invalid[sourceUrl] = target
            }
        }
    }
    return BookSourceBatchDeleteValidation(
        canProceed = missing.isEmpty() && invalid.isEmpty(),
        missingTargetSourceUrls = missing,
        invalidTargetSourceUrls = invalid,
    )
}

private fun canMergeJsonObjectsWithoutConflict(first: String, second: String): Boolean {
    val firstObj = runCatching { JsonParser.parseString(first) }.getOrNull() as? JsonObject ?: return false
    val secondObj = runCatching { JsonParser.parseString(second) }.getOrNull() as? JsonObject ?: return false
    val overlappingKeys = firstObj.keySet().intersect(secondObj.keySet())
    return overlappingKeys.all { key -> firstObj.get(key) == secondObj.get(key) }
}
