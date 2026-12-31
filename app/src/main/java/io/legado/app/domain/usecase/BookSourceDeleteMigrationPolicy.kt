package io.legado.app.domain.usecase

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.legado.app.data.entities.BookSource
import io.legado.app.data.entities.Cache
import io.legado.app.data.entities.sourceVariablePrefix
import io.legado.app.utils.GSON
import io.legado.app.utils.NetworkUtils
import java.net.URI
import java.security.MessageDigest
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
    Skip,
    Confirm,
}

enum class CookieMigrationDecision {
    Keep,
    Copy,
    Delete,
    Confirm,
}

enum class CredentialMigrationDecision {
    Unspecified,
    Delete,
    Move,
}

/** 登录凭据的授权只在显式 HTTPS 同源时有效，不能沿用 Cookie 的注册域规则。 */
fun canMoveCredentials(sourceUrl: String, targetUrl: String): Boolean {
    fun origin(value: String): Pair<String, Int>? {
        val uri = runCatching { URI(value) }.getOrNull() ?: return null
        if (!uri.scheme.equals("https", true) || uri.rawUserInfo != null) return null
        val host = uri.host?.lowercase(Locale.ROOT) ?: return null
        val port = if (uri.port == -1) 443 else uri.port
        return if (port in 1..65535) host to port else null
    }
    val old = origin(sourceUrl) ?: return false
    return old == origin(targetUrl)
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
    val revision: String = "",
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

/** 提取 Cookie 对应的规范化域名（用于识别同域共享 Cookie，避免误删影响其他书源）。 */
fun cookieDomainOf(value: String): String? = runCatching {
    val raw = value.substringBefore('|').trim()
    if (raw.isBlank()) return@runCatching null
    val candidate = if (raw.contains("://")) raw else "https://$raw"
    val host = URI(candidate).host?.lowercase(Locale.ROOT) ?: return@runCatching null
    NetworkUtils.getSubDomainOrNull("https://$host")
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
    val domain = cookieDomainOf(sourceUrl)
    val matchedCookieUrls = allCookieUrls.filter { url ->
        url == sourceUrl || (domain != null && cookieDomainOf(url) == domain)
    }
    val sharedSourceUrls = if (domain == null || matchedCookieUrls.isEmpty()) {
        emptyList()
    } else {
        allSourceUrls
            .filterNot { it == sourceUrl }
            .filter { cookieDomainOf(it) == domain }
    }
    return CookieImpactAnalysis(
        cookieUrls = matchedCookieUrls,
        sharedCookieSourceUrls = sharedSourceUrls,
    )
}

/** 识别缓存键对特定书源的归属程度（显式键 vs 仅包含 URL 的未知键）。 */
fun classifySourceCacheKey(key: String, sourceUrl: String): SourceCacheOwnership? = when {
    sourceUrl.isBlank() -> null
    key.startsWith("v_") -> null // 137 升级后仍保留的旧键归属不明，禁止猜测删除
    explicitCacheOwner(key) != null -> SourceCacheOwnership.Explicit.takeIf { explicitCacheOwner(key) == sourceUrl }
    key == sourceUrl -> SourceCacheOwnership.Explicit
    key.contains(sourceUrl) -> SourceCacheOwnership.Unknown
    else -> null
}

internal fun explicitCacheOwner(key: String): String? {
    if (key.startsWith("v2_")) {
        val separator = key.indexOf('_', 3)
        if (separator < 4) return null
        val length = key.substring(3, separator).toIntOrNull() ?: return null
        if (length !in 1 until key.length - separator - 1) return null
        val owner = key.substring(separator + 1, separator + 1 + length)
        return owner.takeIf { key.startsWith(sourceVariablePrefix(it)) }
    }
    return when {
        key.startsWith("sourceVariable_") -> key.removePrefix("sourceVariable_")
        key.startsWith("userInfo_") -> key.removePrefix("userInfo_")
        key.startsWith("loginHeader_") -> key.removePrefix("loginHeader_")
        else -> null
    }
}

/** 未知键只匹配一次。相同前缀来源的多个命中必须全部保留，避免误删仍有引用的键。 */
internal class SourceCacheIndex(sourceUrls: Collection<String>, keys: Collection<String>) {
    private class Node {
        val children = hashMapOf<Char, Node>()
        var owner: String? = null
    }

    private val explicit = hashSetOf<String>()
    private val unknown = hashMapOf<String, MutableList<String>>()

    init {
        val urls = sourceUrls.filterTo(hashSetOf()) { it.isNotBlank() }
        val root by lazy {
            val node = Node()
            for (url in urls) {
                var current = node
                for (char in url) current = current.children.getOrPut(char, ::Node)
                current.owner = url
            }
            node
        }
        for (key in keys) {
            if (key.startsWith("v_")) continue
            val owner = explicitCacheOwner(key) ?: key.takeIf { it in urls }
            if (owner != null) {
                explicit.add(owner)
                continue
            }
            if (key.startsWith("v2_")) continue
            for (start in key.indices) {
                var current = root
                for (i in start until key.length) {
                    current = current.children[key[i]] ?: break
                    val matched = current.owner ?: continue
                    val matches = unknown.getOrPut(matched) { arrayListOf() }
                    if (matches.lastOrNull() != key) matches += key
                }
            }
        }
    }

    fun hasData(url: String) = url in explicit || url in unknown
    fun unknownKeys(url: String): List<String> = unknown[url].orEmpty()
}

/** 只把摘要传给预览层，不暴露账户或缓存值。书籍进度在提交时从数据库重新读取。 */
internal fun deletionRevision(
    source: BookSource?,
    bookUrls: List<String>,
    entries: Collection<Cache>,
    cookieUrls: Collection<String>,
    unknownKeys: Collection<String>,
): String {
    val payload = listOf(source?.behaviorFingerprint(), source?.bookSourceName, bookUrls.sorted(),
        entries.sortedBy { it.key }, cookieUrls.sorted(), unknownKeys.sorted())
    return MessageDigest.getInstance("SHA-256").digest(GSON.toJson(payload).toByteArray()).toLowerHexString()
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
