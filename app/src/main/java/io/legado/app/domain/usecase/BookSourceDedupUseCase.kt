package io.legado.app.domain.usecase

import io.legado.app.data.AppDatabase
import io.legado.app.data.entities.BookSource
import io.legado.app.data.entities.Book
import io.legado.app.domain.gateway.BookSourceCheckState
import io.legado.app.domain.gateway.BookSourceCheckStatus
import io.legado.app.domain.gateway.BookSourceCheckStage
import io.legado.app.domain.gateway.BookSourceCheckResult
import io.legado.app.utils.BookSourceUrlIdentity
import io.legado.app.utils.normalizeBookSourceUrl
import io.legado.app.data.repository.behaviorFingerprint
import io.legado.app.utils.GSON
import io.legado.app.utils.normalizeSearchUrlHint
import io.legado.app.help.book.BookHelp
import java.io.File
import java.util.Locale
import java.net.URI

enum class BookSourceMatchType {
    NormalizedUrl,
    SameHost,
    SameSearchEntry,
    SimilarStructure,
    SimilarName,
}

enum class BookSourceRuleStatus {
    NotConfigured,
    ConfiguredUnverified,
    ValidationSucceeded,
    ValidationFailed,
}

enum class BookSourceRecommendationReason {
    SearchValidated,
    ExploreValidated,
    InfoValidated,
    TocValidated,
    ContentValidated,
    ReferencedBooks,
    RulesConfigured,
    NoValidatedAdvantage,
}

/** 用户可以依赖书源执行的已验证操作。 */
enum class BookSourceAvailabilityCapability {
    Search,
    Explore,
    Info,
    Toc,
    Content,
}

/**
 * 书源参与重复候选分组的一条具体关系证据。
 *
 * 一个候选只归属一个主分组，但可以携带多条证据；保留关系键后，界面可以展示
 * 这些关系而不必为同一个书源创建重复卡片。
 */
data class BookSourceRelationshipEvidence(
    val type: BookSourceMatchType,
    val relationKey: String,
)

data class BookSourceRuleProfile(
    val search: BookSourceRuleStatus,
    val explore: BookSourceRuleStatus,
    val info: BookSourceRuleStatus,
    val toc: BookSourceRuleStatus,
    val content: BookSourceRuleStatus,
    val login: BookSourceRuleStatus,
)

data class BookSourceValueProfile(
    val source: BookSource,
    val identity: BookSourceUrlIdentity?,
    val rules: BookSourceRuleProfile,
    val referencedBookCount: Int,
    val hasCookie: Boolean,
    val hasVariablesOrCache: Boolean,
    val lastCheckStatus: BookSourceRuleStatus,
    val responseTime: Long,
    val lastUpdateTime: Long,
    val availabilityScore: Int,
    val retentionValue: Int,
    val score: Int,
    val reasons: List<BookSourceRecommendationReason>,
    val evidenceTypes: List<BookSourceMatchType> = emptyList(),
    val relationshipEvidence: List<BookSourceRelationshipEvidence> = emptyList(),
    val availabilityCapabilities: List<BookSourceAvailabilityCapability> = emptyList(),
)

data class BookSourceRecommendation(
    val sourceUrl: String,
    val score: Int,
    val reasons: List<BookSourceRecommendationReason>,
)

data class BookSourceCandidateGroup(
    val matchType: BookSourceMatchType,
    val sources: List<BookSourceValueProfile>,
    val recommendation: BookSourceRecommendation,
)

data class BookSourceDeletePreview(
    val source: BookSource,
    val referencedBooks: List<Book>,
    val hasCookie: Boolean,
    val hasVariablesOrCache: Boolean,
    val cookieUrls: List<String> = emptyList(),
    val sharedCookieSourceUrls: List<String> = emptyList(),
    val sourceDataKeys: List<String> = emptyList(),
    val sourceDataItems: List<BookSourceDataPreview> = emptyList(),
    val unknownSourceDataItems: List<BookSourceDataPreview> = emptyList(),
    val fileCacheItems: List<BookSourceFileCachePreview> = emptyList(),
    val unknownFileCacheItems: List<BookSourceFileCachePreview> = emptyList(),
) {
    val requiresBookDecision: Boolean
        get() = referencedBooks.isNotEmpty()
}

fun bookSourceImportValueScore(source: BookSource): Int = listOf(
        source.ruleSearch,
        source.ruleExplore,
        source.ruleBookInfo,
        source.ruleToc,
        source.ruleContent,
    ).count { it != null } * 10 +
        if (!source.loginUrl.isNullOrBlank()) 2 else 0

/*
 * 扫描和删除预览仍由 BookSourceDedupUseCase 提供，价值评分单独提取为纯函数，
 * 便于在不创建 Room 测试夹具的情况下验证导入排序。
 */

/** 书源重复检测和价值比较。只读分析，不修改任何书源或关联数据。 */
/** 只读计算书源重复关系、候选评分和删除前影响范围的领域用例。 */
class BookSourceDedupUseCase(
    private val database: AppDatabase,
) {
    fun importValueScore(source: BookSource): Int = bookSourceImportValueScore(source)

    /** 汇总删除书源会影响的书籍、Cookie、变量、缓存和文件缓存。 */
    suspend fun previewDelete(sourceUrl: String): BookSourceDeletePreview? {
        val source = database.bookSourceDao.getBookSource(sourceUrl) ?: return null
        val sourceDataItems = database.cacheDao.getSourceData(sourceUrl).map { cache ->
            BookSourceDataPreview(
                type = when {
                    cache.key == "sourceVariable_$sourceUrl" || cache.key.startsWith("v_${sourceUrl}_") -> BookSourceDataType.Variable
                    cache.key == "userInfo_$sourceUrl" -> BookSourceDataType.UserInfo
                    cache.key == "loginHeader_$sourceUrl" -> BookSourceDataType.LoginHeader
                    else -> BookSourceDataType.Cache
                },
                key = cache.key,
                sizeBytes = cache.value?.toByteArray(Charsets.UTF_8)?.size ?: 0,
                deadline = cache.deadline,
            )
        }
        val sourceDataKeys = sourceDataItems.map { it.key }
        val unknownSourceDataItems = database.cacheDao.allKeys()
            .filter { it.contains(sourceUrl) && it !in sourceDataKeys }
            .let { keys ->
                if (keys.isEmpty()) return@let emptyList()
                val cachesByKey = database.cacheDao.getByKeys(keys).associateBy { it.key }
                keys.mapNotNull { key -> cachesByKey[key]?.let { cache ->
                    BookSourceDataPreview(
                        type = BookSourceDataType.Cache,
                        key = cache.key,
                        sizeBytes = cache.value?.toByteArray(Charsets.UTF_8)?.size ?: 0,
                        deadline = cache.deadline,
                    )
                } }
            }
        val referencedBooks = database.bookDao.getByOrigin(sourceUrl)
        val referencedFolders = referencedBooks.associateBy { it.getFolderName() }
        val fileCacheItems = referencedFolders.flatMap { (folderName, book) ->
            File(BookHelp.cachePath, folderName).takeIf { it.exists() }
                ?.walkTopDown()
                ?.filter { it.isFile }
                ?.map { file -> BookSourceFileCachePreview(file.path, file.length(), file.lastModified(), book.bookUrl) }
                ?.toList()
                .orEmpty()
        }
        val knownFolders = database.bookDao.all.asSequence().map { it.getFolderName() }.toSet()
        val unknownFileCacheItems = File(BookHelp.cachePath).listFiles().orEmpty()
            .filter { it.isDirectory && it.name !in knownFolders }
            .flatMap { folder ->
                folder.walkTopDown().filter { it.isFile }
                    .map { file -> BookSourceFileCachePreview(file.path, file.length(), file.lastModified()) }
                    .toList()
            }
        val sourceHost = normalizeBookSourceUrl(sourceUrl)?.host
        val allCookieUrls = database.cookieDao.allUrls()
        val cookieDomains = allCookieUrls.mapNotNull(::cookieDomain)
            .filter { domain -> sourceHost == domain || sourceHost?.endsWith(".$domain") == true }
        val cookieUrls = allCookieUrls.filter { url ->
            url == sourceUrl || cookieDomain(url) in cookieDomains
        }
        val sharedCookieSourceUrls = if (cookieDomains.isEmpty()) emptyList() else {
            database.bookSourceDao.all
                .filterNot { it.bookSourceUrl == sourceUrl }
                .filter { candidate ->
                    val host = normalizeBookSourceUrl(candidate.bookSourceUrl)?.host
                    cookieDomains.any { domain -> host == domain || host?.endsWith(".$domain") == true }
                }
                .map { it.bookSourceUrl }
        }
        return BookSourceDeletePreview(
            source = source,
            referencedBooks = referencedBooks,
            hasCookie = cookieUrls.isNotEmpty(),
            hasVariablesOrCache = sourceDataKeys.isNotEmpty() || unknownSourceDataItems.isNotEmpty() ||
                fileCacheItems.isNotEmpty() || unknownFileCacheItems.isNotEmpty(),
            cookieUrls = cookieUrls,
            sharedCookieSourceUrls = sharedCookieSourceUrls,
            sourceDataKeys = sourceDataKeys,
            sourceDataItems = sourceDataItems,
            unknownSourceDataItems = unknownSourceDataItems,
            fileCacheItems = fileCacheItems,
            unknownFileCacheItems = unknownFileCacheItems,
        )
    }

    /** 扫描本地书源并按可解释的关系证据构建候选重复组。 */
    suspend fun scan(checkState: BookSourceCheckState = BookSourceCheckState()): List<BookSourceCandidateGroup> {
        val sources = database.bookSourceDao.all
        val bookCountsByOrigin = database.bookDao.countByOrigins()
        val exactBookCounts = bookCountsByOrigin.associate { it.origin to it.count }
        val cookieUrls = database.cookieDao.allUrls().toHashSet()
        val cacheKeys = database.cacheDao.allKeys().toHashSet()
        val profiles = sources.map { source ->
            val check = checkState.results[source.bookSourceUrl]
                ?.takeIf { it.sourceFingerprint == source.behaviorFingerprint() }
            BookSourceValueProfile(
                source = source,
                identity = normalizeBookSourceUrl(source.bookSourceUrl),
                rules = source.ruleProfile(check),
                // 书籍关联使用原始 origin；规范化身份只用于检测分组，不能合并引用数量。
                referencedBookCount = exactBookCounts[source.bookSourceUrl] ?: 0,
                hasCookie = source.bookSourceUrl in cookieUrls,
                hasVariablesOrCache = cacheKeys.hasSourceData(source.bookSourceUrl),
                lastCheckStatus = check?.status.toRuleStatus(),
                responseTime = source.respondTime,
                lastUpdateTime = source.lastUpdateTime,
                availabilityScore = 0,
                retentionValue = 0,
                score = 0,
                reasons = emptyList(),
            ).let { profile ->
                profile.copy(
                    availabilityScore = availabilityScore(profile),
                    retentionValue = retentionValue(profile),
                    score = score(profile),
                    reasons = reasons(profile),
                    availabilityCapabilities = availabilityCapabilities(profile.rules),
                )
            }
        }
        // 弱关系相似度需要大量字符串比较；书源数量较大时跳过，避免扫描长时间占用 CPU。
        // 确定关系（规范化 URL、搜索入口、主机）不受影响。
        val weakSimilarityEnabled = profiles.size <= WEAK_SIMILARITY_MAX_SOURCES
        val similarStructureGroups = if (weakSimilarityEnabled) {
            similarStructureCandidateGroups(profiles)
        } else {
            emptyList()
        }
        val similarNameGroups = if (weakSimilarityEnabled) {
            similarNameCandidateGroups(profiles)
        } else {
            emptyList()
        }
        val evidence = buildBookSourceRelationshipEvidence(
            profiles,
            similarStructureGroups,
            similarNameGroups,
        )
        val profilesWithEvidence = profiles.map { profile ->
            val sourceEvidence = evidence[profile.source.bookSourceUrl].orEmpty()
            profile.copy(
                evidenceTypes = sourceEvidence.map { it.type },
                relationshipEvidence = sourceEvidence,
            )
        }
        val relationCandidates = listOf(
            BookSourceMatchType.NormalizedUrl to profilesWithEvidence
                .filter { it.identity != null }
                .groupBy { it.identity!!.normalizedUrl }
                .values,
            // 搜索入口只有与请求结构同时一致时才形成“可能重复”候选；
            // 单独相同的搜索入口只能保留为附加证据。
            BookSourceMatchType.SameSearchEntry to profilesWithEvidence
                .mapNotNull { profile ->
                    normalizeSearchHint(profile.source.searchUrl, profile.source.bookSourceUrl)
                        ?.let { hint -> (hint to ruleShape(profile.source)) to profile }
                }
                .filter { (key, _) -> key.second != 0 }
                .groupBy({ it.first }, { it.second })
                .values,
            // 同主机、同名和规则结构属于弱关联提示，仅用于尚未归组的书源。
            BookSourceMatchType.SameHost to profilesWithEvidence
                .filter { it.identity != null }
                .groupBy { it.identity!!.host }
                .values,
            BookSourceMatchType.SimilarName to similarNameGroups,
            BookSourceMatchType.SimilarStructure to similarStructureGroups,
        )
        // 按关系优先级分配候选，每个书源最多归属一个分组；弱关系不能合并已确定的强关系组。
        val assigned = mutableSetOf<String>()
        val groups = buildList {
            relationCandidates.forEach { (type, candidates) ->
                candidates.forEach { items ->
                    val available = items.filter { it.source.bookSourceUrl !in assigned }
                    if (available.size > 1) {
                        add(type to available)
                        assigned += available.map { it.source.bookSourceUrl }
                    }
                }
            }
        }
        return groups.map { (type, items) ->
            val sorted = items.sortedWith(compareByDescending<BookSourceValueProfile> { it.score }
                .thenBy { it.responseTime }
                .thenByDescending { it.lastUpdateTime }
                .thenBy { it.source.bookSourceUrl })
            BookSourceCandidateGroup(type, sorted, recommendation(sorted.first()))
        }
    }

    /** 将评分及其可解释原因封装成 UI 可展示的推荐结果。 */
    private fun recommendation(profile: BookSourceValueProfile): BookSourceRecommendation =
        BookSourceRecommendation(profile.source.bookSourceUrl, score(profile), reasons(profile))

    /** 综合可用性与保留价值；分值只用于候选排序，不直接决定删除。 */
    private fun score(profile: BookSourceValueProfile): Int = availabilityScore(profile) + retentionValue(profile)

    private fun availabilityScore(profile: BookSourceValueProfile): Int = buildList {
        add(profile.rules.search.weight())
        add(profile.rules.explore.weight())
        add(profile.rules.info.weight())
        add(profile.rules.toc.weight())
        add(profile.rules.content.weight())
        add(profile.rules.login.weight())
        if (profile.lastCheckStatus == BookSourceRuleStatus.ValidationSucceeded &&
            profile.rules.hasValidatedStage() && profile.rules.hasNoFailedStage()
        ) add(20)
        if (profile.lastCheckStatus == BookSourceRuleStatus.ValidationSucceeded && profile.responseTime > 0) {
            add((180000L - profile.responseTime).coerceIn(0, 180000L).toInt() / 1000)
        }
    }.sum()

    private fun retentionValue(profile: BookSourceValueProfile): Int = buildList {
        if (profile.referencedBookCount > 0) add(10)
        if (profile.hasCookie) add(2)
        if (profile.hasVariablesOrCache) add(2)
    }.sum()

    private fun reasons(profile: BookSourceValueProfile): List<BookSourceRecommendationReason> = buildList {
        if (profile.rules.search == BookSourceRuleStatus.ValidationSucceeded) add(BookSourceRecommendationReason.SearchValidated)
        if (profile.rules.explore == BookSourceRuleStatus.ValidationSucceeded) add(BookSourceRecommendationReason.ExploreValidated)
        if (profile.rules.info == BookSourceRuleStatus.ValidationSucceeded) add(BookSourceRecommendationReason.InfoValidated)
        if (profile.rules.toc == BookSourceRuleStatus.ValidationSucceeded) add(BookSourceRecommendationReason.TocValidated)
        if (profile.rules.content == BookSourceRuleStatus.ValidationSucceeded) add(BookSourceRecommendationReason.ContentValidated)
        if (profile.referencedBookCount > 0) add(BookSourceRecommendationReason.ReferencedBooks)
        if (isConfigured(profile.rules)) add(BookSourceRecommendationReason.RulesConfigured)
        if (isEmpty()) add(BookSourceRecommendationReason.NoValidatedAdvantage)
    }

    private fun isConfigured(rules: BookSourceRuleProfile) = listOf(
        rules.search, rules.explore, rules.info, rules.toc, rules.content
    ).count { it != BookSourceRuleStatus.NotConfigured } >= 4

    private fun BookSourceRuleProfile.hasNoFailedStage() = listOf(
        search, explore, info, toc, content, login
    ).none { it == BookSourceRuleStatus.ValidationFailed }

    private fun BookSourceRuleProfile.hasValidatedStage() = listOf(
        search, explore, info, toc, content, login
    ).any { it == BookSourceRuleStatus.ValidationSucceeded }
}

private const val WEAK_SIMILARITY_MAX_SOURCES = 200

private fun Set<String>.hasSourceData(sourceUrl: String): Boolean =
    sourceUrl in this ||
        "sourceVariable_$sourceUrl" in this ||
        "userInfo_$sourceUrl" in this ||
        "loginHeader_$sourceUrl" in this ||
        any { it.startsWith("v_${sourceUrl}_") }

data class BookSourceFileCachePreview(
    val path: String,
    val sizeBytes: Long,
    val lastModified: Long,
    val bookUrl: String? = null,
)

private fun cookieDomain(value: String): String? = runCatching {
    val normalized = value.trim().removePrefix(".")
    val candidate = if (normalized.contains("://")) normalized else "https://$normalized"
    URI(candidate).host?.lowercase(Locale.ROOT)?.trimStart('.')
}.getOrNull()

data class BookSourceDataPreview(
    val type: BookSourceDataType,
    val key: String,
    val sizeBytes: Int,
    val deadline: Long,
)

enum class BookSourceDataType { Variable, UserInfo, LoginHeader, Cache }

internal fun availabilityCapabilities(
    rules: BookSourceRuleProfile,
): List<BookSourceAvailabilityCapability> = buildList {
    if (rules.search == BookSourceRuleStatus.ValidationSucceeded) {
        add(BookSourceAvailabilityCapability.Search)
    }
    if (rules.explore == BookSourceRuleStatus.ValidationSucceeded) {
        add(BookSourceAvailabilityCapability.Explore)
    }
    if (rules.info == BookSourceRuleStatus.ValidationSucceeded) {
        add(BookSourceAvailabilityCapability.Info)
    }
    if (rules.toc == BookSourceRuleStatus.ValidationSucceeded) {
        add(BookSourceAvailabilityCapability.Toc)
    }
    if (rules.content == BookSourceRuleStatus.ValidationSucceeded) {
        add(BookSourceAvailabilityCapability.Content)
    }
}

internal fun buildBookSourceRelationshipEvidence(
    profiles: List<BookSourceValueProfile>,
    similarStructureGroups: List<List<BookSourceValueProfile>> = similarStructureCandidateGroups(profiles),
    similarNameGroups: List<List<BookSourceValueProfile>> = similarNameCandidateGroups(profiles),
): Map<String, List<BookSourceRelationshipEvidence>> {
    val evidence = linkedMapOf<String, MutableList<BookSourceRelationshipEvidence>>()
    fun record(
        type: BookSourceMatchType,
        candidates: Map<String, List<BookSourceValueProfile>>,
    ) {
        candidates.forEach { (relationKey, group) ->
            if (group.size <= 1) return@forEach
            group.forEach { profile ->
                evidence.getOrPut(profile.source.bookSourceUrl) { mutableListOf() }
                    .add(BookSourceRelationshipEvidence(type, relationKey))
            }
        }
    }
    record(
        BookSourceMatchType.NormalizedUrl,
        profiles.mapNotNull { profile -> profile.identity?.normalizedUrl?.let { it to profile } }
            .groupBy({ it.first }, { it.second }),
    )
    record(
        BookSourceMatchType.SameSearchEntry,
        profiles.mapNotNull { profile -> normalizeSearchHint(profile.source.searchUrl, profile.source.bookSourceUrl)?.let { it to profile } }
            .groupBy({ it.first }, { it.second }),
    )
    similarStructureGroups.forEach { group ->
        if (group.size > 1) {
            val relationKey = group.map { ruleShape(it.source).toString() }.distinct().single()
            group.forEach { profile ->
                evidence.getOrPut(profile.source.bookSourceUrl) { mutableListOf() }
                    .add(BookSourceRelationshipEvidence(BookSourceMatchType.SimilarStructure, relationKey))
            }
        }
    }
    similarNameGroups.forEach { group ->
        if (group.size > 1) {
            val relationKey = group.map { normalizeSourceName(it.source.bookSourceName) }
                .sorted().joinToString("~")
            group.forEach { profile ->
                evidence.getOrPut(profile.source.bookSourceUrl) { mutableListOf() }
                    .add(BookSourceRelationshipEvidence(BookSourceMatchType.SimilarName, relationKey))
            }
        }
    }
    record(
        BookSourceMatchType.SameHost,
        profiles.mapNotNull { profile -> profile.identity?.host?.let { it to profile } }
            .groupBy({ it.first }, { it.second }),
    )
    return evidence.mapValues { (_, values) -> values.distinct() }
}

internal fun ruleShape(source: BookSource): Int {
    var shape = 0
    if (source.ruleSearch != null) shape = shape or 1
    if (source.ruleExplore != null) shape = shape or 2
    if (source.ruleBookInfo != null) shape = shape or 4
    if (source.ruleToc != null) shape = shape or 8
    if (source.ruleContent != null) shape = shape or 16
    return shape
}

internal fun normalizeSourceName(value: String): String = value
    .filterNot { it.isWhitespace() || it.isISOControl() }
    .lowercase(Locale.ROOT)
    .replace(Regex("[书源源站站点网站\\-_.()（）【】\\[\\]]"), "")

/** 名称相似度阈值仅用于弱关联提示，不参与确定重复。 */
internal fun sourceNameSimilarity(first: String, second: String): Double {
    val a = normalizeSourceName(first)
    val b = normalizeSourceName(second)
    if (a.isBlank() || b.isBlank()) return 0.0
    if (a == b) return 1.0
    val distance = levenshteinDistance(a, b)
    return 1.0 - distance.toDouble() / maxOf(a.length, b.length)
}

internal fun ruleContentSimilarity(first: BookSource, second: BookSource): Double {
    if (first.bookSourceType != second.bookSourceType || ruleShape(first) != ruleShape(second)) return 0.0
    val a = GSON.toJson(listOf(first.ruleSearch, first.ruleExplore, first.ruleBookInfo, first.ruleToc, first.ruleContent))
    val b = GSON.toJson(listOf(second.ruleSearch, second.ruleExplore, second.ruleBookInfo, second.ruleToc, second.ruleContent))
    if (a == b) return 1.0
    return 1.0 - levenshteinDistance(a, b).toDouble() / maxOf(a.length, b.length)
}

private fun levenshteinDistance(first: String, second: String): Int {
    var previous = IntArray(second.length + 1) { it }
    for (i in first.indices) {
        val current = IntArray(second.length + 1)
        current[0] = i + 1
        for (j in second.indices) {
            current[j + 1] = minOf(
                current[j] + 1,
                previous[j + 1] + 1,
                previous[j] + if (first[i] == second[j]) 0 else 1,
            )
        }
        previous = current
    }
    return previous[second.length]
}

private fun similarNameCandidateGroups(
    profiles: List<BookSourceValueProfile>,
): List<List<BookSourceValueProfile>> {
    val remaining = profiles.filter { it.source.bookSourceName.isNotBlank() }.toMutableList()
    val groups = mutableListOf<List<BookSourceValueProfile>>()
    while (remaining.isNotEmpty()) {
        val seed = remaining.removeAt(0)
        val seedName = normalizeSourceName(seed.source.bookSourceName)
        val group = remaining.filter {
            val candidateName = normalizeSourceName(it.source.bookSourceName)
            // 相似度阈值为 0.8 时，长度差过大的名称不可能匹配，先跳过昂贵的编辑距离计算。
            val maxLength = maxOf(seedName.length, candidateName.length)
            maxLength > 0 &&
                kotlin.math.abs(seedName.length - candidateName.length) <= maxLength * 0.2 &&
                sourceNameSimilarity(seed.source.bookSourceName, it.source.bookSourceName) >= 0.8
        }
        remaining.removeAll(group.toSet())
        if (group.isNotEmpty()) groups += listOf(seed) + group
    }
    return groups
}

private fun similarStructureCandidateGroups(
    profiles: List<BookSourceValueProfile>,
): List<List<BookSourceValueProfile>> {
    // ruleContentSimilarity 本身要求 ruleShape 相同；先按形状分桶可避免
    // 对不同形状的书源进行无意义的 Levenshtein 两两比较。
    return profiles
        .filter { ruleShape(it.source) != 0 }
        .groupBy { it.source.bookSourceType to ruleShape(it.source) }
        .values
        .flatMap { bucket ->
            val remaining = bucket.toMutableList()
            val groups = mutableListOf<List<BookSourceValueProfile>>()
            while (remaining.isNotEmpty()) {
                val seed = remaining.removeAt(0)
                val group = remaining.filter {
                    ruleContentSimilarity(seed.source, it.source) >= 0.8
                }
                remaining.removeAll(group.toSet())
                if (group.isNotEmpty()) groups += listOf(seed) + group
            }
            groups
        }
}

private fun BookSource.ruleProfile(check: BookSourceCheckResult?): BookSourceRuleProfile =
    BookSourceRuleProfile(
        search = ruleStatus(ruleSearch != null, check?.stageStatuses?.get(BookSourceCheckStage.Search)),
        explore = ruleStatus(ruleExplore != null, check?.stageStatuses?.get(BookSourceCheckStage.Explore)),
        info = ruleStatus(ruleBookInfo != null, check?.stageStatuses?.bestStage(BookSourceCheckStage.Info)),
        toc = ruleStatus(ruleToc != null, check?.stageStatuses?.bestStage(BookSourceCheckStage.Toc)),
        content = ruleStatus(ruleContent != null, check?.stageStatuses?.bestStage(BookSourceCheckStage.Content)),
        login = ruleStatus(!loginUrl.isNullOrBlank(), check?.stageStatuses?.get(BookSourceCheckStage.Login)),
    )

private fun Map<BookSourceCheckStage, BookSourceCheckStatus>.bestStage(
    generic: BookSourceCheckStage,
): BookSourceCheckStatus? = when (generic) {
    BookSourceCheckStage.Info -> this[BookSourceCheckStage.SearchInfo]
        ?: this[BookSourceCheckStage.ExploreInfo] ?: this[generic]
    BookSourceCheckStage.Toc -> this[BookSourceCheckStage.SearchToc]
        ?: this[BookSourceCheckStage.ExploreToc] ?: this[generic]
    BookSourceCheckStage.Content -> this[BookSourceCheckStage.SearchContent]
        ?: this[BookSourceCheckStage.ExploreContent] ?: this[generic]
    else -> this[generic]
}

private fun ruleStatus(configured: Boolean, stageStatus: BookSourceCheckStatus?): BookSourceRuleStatus =
    when {
        !configured -> BookSourceRuleStatus.NotConfigured
        stageStatus == BookSourceCheckStatus.Succeeded -> BookSourceRuleStatus.ValidationSucceeded
        stageStatus == BookSourceCheckStatus.Failed -> BookSourceRuleStatus.ValidationFailed
        else -> BookSourceRuleStatus.ConfiguredUnverified
    }

private fun BookSourceCheckStatus?.toRuleStatus() = when (this) {
    BookSourceCheckStatus.Succeeded -> BookSourceRuleStatus.ValidationSucceeded
    BookSourceCheckStatus.Failed -> BookSourceRuleStatus.ValidationFailed
    else -> BookSourceRuleStatus.ConfiguredUnverified
}

private fun BookSourceRuleStatus.weight() = when (this) {
    BookSourceRuleStatus.NotConfigured -> 0
    BookSourceRuleStatus.ConfiguredUnverified -> 5
    BookSourceRuleStatus.ValidationSucceeded -> 12
    BookSourceRuleStatus.ValidationFailed -> 1
}

private fun normalizeSearchHint(value: String?, baseUrl: String?): String? =
    normalizeSearchUrlHint(value, baseUrl)
