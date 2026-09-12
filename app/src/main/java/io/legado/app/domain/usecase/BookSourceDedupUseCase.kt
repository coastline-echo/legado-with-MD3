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
import io.legado.app.utils.normalizeBookSourceDedupUrl
import io.legado.app.data.repository.behaviorFingerprint
import io.legado.app.utils.GSON
import io.legado.app.utils.normalizeBookSourceDedupSearchUrlHint
import io.legado.app.utils.BookSourceDedupSearchResolution
import io.legado.app.utils.analyzeBookSourceDedupSearchEntry
import io.legado.app.help.book.BookHelp
import java.io.File
import java.util.Locale
import java.net.URI
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.LinkedHashMap
import kotlinx.coroutines.yield
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.isActive
import kotlinx.coroutines.ensureActive
import kotlin.coroutines.coroutineContext

/** 候选关系本身；可信程度由 [BookSourceMatchLevel] 单独表达。 */
enum class BookSourceMatchType {
    /** 去重专用基础地址规范化后相同，不代表原始主键相同。 */
    SameBaseAddress,
    /** 协议、主机和有效端口相同。 */
    SameAccessSite,
    /** 主机相同，但协议或有效端口不同。仅作弱提示。 */
    SameHostDifferentEndpoint,
    /** 检测时多个书源重定向到同一最终地址，仅作弱提示。 */
    SameRedirectAddress,
    /** 解析后的静态搜索入口相同。 */
    SameSearchEntry,
    /** 规则字段结构相似，仅作弱提示。 */
    SimilarStructure,
    /** 书源名称相似，仅作弱提示。 */
    SimilarName,
}

/** 候选关系向普通用户展示的可信程度。 */
enum class BookSourceMatchLevel {
    /** 原始存储身份相同；本地去重页通常不会产生此级别。 */
    Determined,
    /** 基础地址和有效搜索入口等强证据同时命中。 */
    HighlySuspected,
    /** 需要人工确认的关系提示。 */
    WeakHint,
}

enum class BookSourceScanPhase {
    Indexing,
    Analyzing,
    Finalizing,
}

enum class BookSourceRelationNote {
    BaseAddressAndSearchSame,
    BaseAddressSearchNotConfigured,
    BaseAddressSearchDifferent,
    BaseAddressSearchUnknown,
    BaseAddressSearchRuntime,
    BaseAddressSearchInvalid,
    SimilarStructureOnly,
}

data class BookSourceScanProgress(
    val phase: BookSourceScanPhase,
    val completed: Int,
    val total: Int,
    val candidateCount: Int = 0,
)

data class BookSourceScanCheckpoint(
    val sourceSignature: String,
    val sourceFingerprints: Map<String, String> = emptyMap(),
    val similarStructureGroups: List<List<String>> = emptyList(),
    val similarNameGroups: List<List<String>> = emptyList(),
    val structureProcessedUrls: List<String> = emptyList(),
    val nameProcessedUrls: List<String> = emptyList(),
    val structureEdges: Map<String, List<String>> = emptyMap(),
    val nameEdges: Map<String, List<String>> = emptyMap(),
    val structureComplete: Boolean = false,
    val nameComplete: Boolean = false,
    val algorithmVersion: Int = 1,
)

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
    /** 推荐保留分，不表示重复概率。 */
    val score: Int,
    val reasons: List<BookSourceRecommendationReason>,
    /** 去重页专用地址身份；与导入流程的 [identity] 规则隔离。 */
    val dedupIdentity: io.legado.app.utils.BookSourceDedupUrlIdentity? = null,
    /** 基于完整 bookSourceUrl 解析后的静态搜索入口。 */
    val searchIdentity: String? = null,
    /** URL 选项（method/body/headers 等）的稳定指纹；缺失与存在不视为相同。 */
    val searchOptionsFingerprint: String? = null,
    val searchResolution: BookSourceDedupSearchResolution = BookSourceDedupSearchResolution.Invalid,
    val checkStatus: BookSourceCheckStatus? = null,
    val resolvedIdentity: io.legado.app.utils.BookSourceDedupUrlIdentity? = null,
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
    val level: BookSourceMatchLevel = BookSourceMatchLevel.WeakHint,
    val relationNote: BookSourceRelationNote? = null,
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

/** 只读计算书源重复关系、候选评分和删除前影响范围的领域用例。 */
class BookSourceDedupUseCase(
    private val database: AppDatabase,
) {
    /** 当前书源规则输入的稳定签名，用于判断持久化结果是否仍可复用。 */
    suspend fun currentSourceSignature(): String {
        val sources = database.bookSourceDao.all
        val fingerprints = sources.associate { it.bookSourceUrl to it.behaviorFingerprint() }
        val payload = sources.sortedBy { it.bookSourceUrl }.joinToString("\u0000") {
            it.bookSourceUrl + ":" + fingerprints.getValue(it.bookSourceUrl)
        }
        return MessageDigest.getInstance("SHA-256")
            .digest(payload.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }
    /** 只读取书籍、Cookie、变量和缓存，生成删除前影响预览，不执行删除。 */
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
        // 孤立目录无法可靠映射到具体书源；不要在任意书源删除预览中展示或删除全局文件。
        val unknownFileCacheItems = emptyList<BookSourceFileCachePreview>()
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

    /** 扫描本地书源并按可解释的关系证据构建候选重复组；支持取消和检查点恢复。 */
    suspend fun scan(
        checkState: BookSourceCheckState = BookSourceCheckState(),
        checkpoint: BookSourceScanCheckpoint? = null,
        onCheckpoint: suspend (BookSourceScanCheckpoint) -> Unit = {},
        onPartialGroups: suspend (List<BookSourceCandidateGroup>) -> Unit = {},
        onProgress: suspend (BookSourceScanProgress) -> Unit = {},
    ): List<BookSourceCandidateGroup> {
        // 清理上次扫描的 Levenshtein 缓存，避免内存泄漏
        levenshteinCache.clear()
        val sources = database.bookSourceDao.all
        onProgress(BookSourceScanProgress(BookSourceScanPhase.Indexing, 0, sources.size))
        val bookCountsByOrigin = database.bookDao.countByOrigins()
        val exactBookCounts = bookCountsByOrigin.associate { it.origin to it.count }
        val cookieUrls = database.cookieDao.allUrls().toHashSet()
        val cacheKeys = database.cacheDao.allKeys().toHashSet()
        val profiles = ArrayList<BookSourceValueProfile>(sources.size)
        val fingerprints = HashMap<String, String>(sources.size)
        sources.forEachIndexed { index, source ->
            coroutineContext.ensureActive()
            val behaviorFingerprint = source.behaviorFingerprint().also {
                fingerprints[source.bookSourceUrl] = it
            }
            val check = checkState.results[source.bookSourceUrl]
                ?.takeIf { it.sourceFingerprint == behaviorFingerprint }
            val storedCheck = checkState.results[source.bookSourceUrl]
            val searchAnalysis = analyzeBookSourceDedupSearchEntry(source.searchUrl, source.bookSourceUrl)
            BookSourceValueProfile(
                source = source,
                identity = normalizeBookSourceUrl(source.bookSourceUrl),
                dedupIdentity = normalizeBookSourceDedupUrl(source.bookSourceUrl),
                searchIdentity = searchAnalysis.identity,
                searchOptionsFingerprint = searchAnalysis.optionsFingerprint,
                searchResolution = searchAnalysis.resolution,
                checkStatus = if (storedCheck != null && check == null) BookSourceCheckStatus.Expired else check?.status,
                resolvedIdentity = check?.resolvedUrl?.let(::normalizeBookSourceDedupUrl),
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
                val availabilityScore = availabilityScore(profile)
                val retentionValue = retentionValue(profile)
                profile.copy(
                    availabilityScore = availabilityScore,
                    retentionValue = retentionValue,
                    score = availabilityScore + retentionValue,
                    reasons = reasons(profile),
                    availabilityCapabilities = availabilityCapabilities(profile.rules),
                )
            }.also(profiles::add)
            if ((index + 1) % 32 == 0) {
                onProgress(BookSourceScanProgress(BookSourceScanPhase.Indexing, index + 1, sources.size))
                yield()
            }
        }
        val sourcePayload = sources.sortedBy { it.bookSourceUrl }.joinToString("\u0000") { source ->
            source.bookSourceUrl + ":" + fingerprints.getValue(source.bookSourceUrl)
        }
        val sourceSignature = MessageDigest.getInstance("SHA-256")
            .digest(sourcePayload.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        onProgress(BookSourceScanProgress(BookSourceScanPhase.Indexing, profiles.size, sources.size))
        yield()
        // 弱关系先通过各自的候选分桶再计算相似度，不再按书源数量静默跳过。
        val profilesByUrl = profiles.associateBy { it.source.bookSourceUrl }
        val currentUrls = profiles.map { it.source.bookSourceUrl }.toSet()
        val reusableCheckpoint = checkpoint?.takeIf {
            it.algorithmVersion == SCAN_ALGORITHM_VERSION &&
                (it.sourceSignature == sourceSignature ||
                    (it.sourceFingerprints.isNotEmpty() &&
                        // 必须验证 URL 集合完全一致，防止书源增删时错误复用 checkpoint
                        it.sourceFingerprints.keys.toSet() == currentUrls &&
                        it.sourceFingerprints.all { (url, fingerprint) -> fingerprints[url] == fingerprint }))
        }
        val scanContext = coroutineContext
        val scanActive = { scanContext.isActive }
        val similarStructureGroups = if (reusableCheckpoint?.structureComplete == true) {
            reusableCheckpoint.similarStructureGroups.mapNotNull { urls -> urls.mapNotNull(profilesByUrl::get).takeIf { it.size > 1 } }
        } else {
            onProgress(BookSourceScanProgress(BookSourceScanPhase.Analyzing, 0, profiles.size))
            similarStructureCandidateGroups(
                profiles = profiles,
                isActive = scanActive,
                processedUrls = reusableCheckpoint?.structureProcessedUrls?.toSet().orEmpty(),
                initialEdges = reusableCheckpoint?.structureEdges?.mapValues { it.value.toSet() }.orEmpty(),
                onCheckpoint = { processed, edges ->
                val partialCheckpoint = BookSourceScanCheckpoint(
                        sourceSignature = sourceSignature,
                        sourceFingerprints = fingerprints,
                        structureProcessedUrls = processed,
                        structureEdges = edges.mapValues { it.value.toList() },
                        algorithmVersion = SCAN_ALGORITHM_VERSION,
                    )
                onCheckpoint(partialCheckpoint)
                onPartialGroups(partialGroups(profilesByUrl, partialCheckpoint))
                }, onProgress = { completed, total ->
                onProgress(BookSourceScanProgress(BookSourceScanPhase.Analyzing, completed, total))
            }).also { groups ->
                val completedCheckpoint = BookSourceScanCheckpoint(
                        sourceSignature = sourceSignature,
                        sourceFingerprints = fingerprints,
                        similarStructureGroups = groups.map { it.map { profile -> profile.source.bookSourceUrl } },
                        structureComplete = true,
                        algorithmVersion = SCAN_ALGORITHM_VERSION,
                    )
                onCheckpoint(completedCheckpoint)
                onPartialGroups(partialGroups(profilesByUrl, completedCheckpoint))
            }
        }
        yield()
        val similarNameGroups = if (reusableCheckpoint?.nameComplete == true) {
            reusableCheckpoint.similarNameGroups.mapNotNull { urls -> urls.mapNotNull(profilesByUrl::get).takeIf { it.size > 1 } }
        } else {
            onProgress(BookSourceScanProgress(BookSourceScanPhase.Analyzing, 0, profiles.size))
            similarNameCandidateGroups(
                profiles = profiles,
                isActive = scanActive,
                processedUrls = reusableCheckpoint?.nameProcessedUrls?.toSet().orEmpty(),
                initialEdges = reusableCheckpoint?.nameEdges?.mapValues { it.value.toSet() }.orEmpty(),
                onCheckpoint = { processed, edges ->
                val partialCheckpoint = BookSourceScanCheckpoint(
                        sourceSignature = sourceSignature,
                        sourceFingerprints = fingerprints,
                        similarStructureGroups = similarStructureGroups.map { it.map { profile -> profile.source.bookSourceUrl } },
                        nameProcessedUrls = processed,
                        nameEdges = edges.mapValues { it.value.toList() },
                        nameComplete = false,
                        algorithmVersion = SCAN_ALGORITHM_VERSION,
                    )
                onCheckpoint(partialCheckpoint)
                onPartialGroups(partialGroups(profilesByUrl, partialCheckpoint))
                }, onProgress = { completed, total ->
                onProgress(BookSourceScanProgress(BookSourceScanPhase.Analyzing, completed, total))
            }).also { groups ->
                val completedCheckpoint = BookSourceScanCheckpoint(
                        sourceSignature = sourceSignature,
                        sourceFingerprints = fingerprints,
                        similarStructureGroups = similarStructureGroups.map { it.map { profile -> profile.source.bookSourceUrl } },
                        structureComplete = true,
                        similarNameGroups = groups.map { it.map { profile -> profile.source.bookSourceUrl } },
                        nameComplete = true,
                        algorithmVersion = SCAN_ALGORITHM_VERSION,
                    )
                onCheckpoint(completedCheckpoint)
                onPartialGroups(partialGroups(profilesByUrl, completedCheckpoint))
            }
        }
        onProgress(BookSourceScanProgress(BookSourceScanPhase.Analyzing, profiles.size, profiles.size, similarStructureGroups.size + similarNameGroups.size))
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
        onProgress(BookSourceScanProgress(BookSourceScanPhase.Finalizing, 0, profilesWithEvidence.size))
        val baseGroups = profilesWithEvidence
            .mapNotNull { profile -> (profile.dedupIdentity ?: normalizeBookSourceDedupUrl(profile.source.bookSourceUrl))?.normalizedUrl
                ?.let { it to profile } }
            .groupBy({ it.first }, { it.second })
            .values
        val highConfidenceGroups = baseGroups.filter { items ->
            if (items.size < 2) return@filter false
            val searchIdentities = items.map { it.searchIdentity }
            val optionFingerprints = items.map { it.searchOptionsFingerprint }
            searchIdentities.all { it != null } && items.all { it.searchResolution == BookSourceDedupSearchResolution.Static } &&
                searchIdentities.distinct().size == 1 && optionFingerprints.distinct().size == 1
        }
        // 按关系优先级分配候选，每个书源最多归属一个分组；弱关系不能合并已确定的强关系组。
        val assigned = mutableSetOf<String>()
        val groups = buildList {
            highConfidenceGroups.forEach { items ->
                val available = items.filter { it.source.bookSourceUrl !in assigned }
                if (available.size > 1) {
                    add(Triple(BookSourceMatchType.SameBaseAddress, BookSourceMatchLevel.HighlySuspected, available))
                    assigned += available.map { it.source.bookSourceUrl }
                }
            }
            baseGroups.forEach { items ->
                val available = items.filter { it.source.bookSourceUrl !in assigned }
                if (available.size > 1) {
                    add(Triple(BookSourceMatchType.SameBaseAddress, BookSourceMatchLevel.WeakHint, available))
                    assigned += available.map { it.source.bookSourceUrl }
                }
            }
            profilesWithEvidence
                .mapNotNull { profile -> profile.resolvedIdentity?.normalizedUrl?.let { it to profile } }
                .groupBy({ it.first }, { it.second }).values.forEach { items ->
                    val available = items.filter { it.source.bookSourceUrl !in assigned }
                    if (available.size > 1) {
                        add(Triple(BookSourceMatchType.SameRedirectAddress, BookSourceMatchLevel.WeakHint, available))
                        assigned += available.map { it.source.bookSourceUrl }
                    }
                }
            profilesWithEvidence
                .mapNotNull { profile -> (profile.dedupIdentity ?: normalizeBookSourceDedupUrl(profile.source.bookSourceUrl))?.accessSite
                    ?.let { it to profile } }
                .groupBy({ it.first }, { it.second }).values.forEach { items ->
                    val available = items.filter { it.source.bookSourceUrl !in assigned }
                    if (available.size > 1) {
                        add(Triple(BookSourceMatchType.SameAccessSite, BookSourceMatchLevel.WeakHint, available))
                        assigned += available.map { it.source.bookSourceUrl }
                    }
                }
            profilesWithEvidence
                .mapNotNull { profile -> (profile.dedupIdentity ?: normalizeBookSourceDedupUrl(profile.source.bookSourceUrl))?.host
                    ?.let { it to profile } }
                .groupBy({ it.first }, { it.second }).values
                .filter { items -> items.mapNotNull { (it.dedupIdentity ?: normalizeBookSourceDedupUrl(it.source.bookSourceUrl))?.accessSite }.distinct().size > 1 }
                .forEach { items ->
                    val available = items.filter { it.source.bookSourceUrl !in assigned }
                    if (available.size > 1) {
                        add(Triple(BookSourceMatchType.SameHostDifferentEndpoint, BookSourceMatchLevel.WeakHint, available))
                        assigned += available.map { it.source.bookSourceUrl }
                    }
                }
            similarNameGroups.forEach { items ->
                val available = items.filter { it.source.bookSourceUrl !in assigned }
                if (available.size > 1) {
                    add(Triple(BookSourceMatchType.SimilarName, BookSourceMatchLevel.WeakHint, available))
                    assigned += available.map { it.source.bookSourceUrl }
                }
            }
            similarStructureGroups.forEach { items ->
                val available = items.filter { it.source.bookSourceUrl !in assigned }
                if (available.size > 1) {
                    add(Triple(BookSourceMatchType.SimilarStructure, BookSourceMatchLevel.WeakHint, available))
                    assigned += available.map { it.source.bookSourceUrl }
                }
            }
        }
        val result = groups.map { (type, level, items) ->
            val sorted = items.sortedWith(compareByDescending<BookSourceValueProfile> { it.score }
                .thenBy { it.responseTime }
                .thenByDescending { it.lastUpdateTime }
                .thenBy { it.source.bookSourceUrl })
            val relationNote = if (type == BookSourceMatchType.SameBaseAddress && level == BookSourceMatchLevel.HighlySuspected) {
                BookSourceRelationNote.BaseAddressAndSearchSame
            } else if (type == BookSourceMatchType.SameBaseAddress && level == BookSourceMatchLevel.WeakHint) {
                val resolutions = items.map { it.searchResolution }
                val hints = items.map { it.searchIdentity ?: normalizeSearchHint(it.source.searchUrl, it.source.bookSourceUrl) }
                when {
                    hints.all { it != null } && hints.distinct().size > 1 -> BookSourceRelationNote.BaseAddressSearchDifferent
                    resolutions.any { it == BookSourceDedupSearchResolution.NotConfigured } -> BookSourceRelationNote.BaseAddressSearchNotConfigured
                    resolutions.any { it == BookSourceDedupSearchResolution.Runtime } -> BookSourceRelationNote.BaseAddressSearchRuntime
                    resolutions.any { it == BookSourceDedupSearchResolution.Invalid } -> BookSourceRelationNote.BaseAddressSearchInvalid
                    hints.any { it == null } -> BookSourceRelationNote.BaseAddressSearchUnknown
                    else -> null
                }
            } else if (type == BookSourceMatchType.SimilarStructure) {
                BookSourceRelationNote.SimilarStructureOnly
            } else null
            BookSourceCandidateGroup(type, sorted, recommendation(sorted.first()), level, relationNote)
        }
        onProgress(BookSourceScanProgress(BookSourceScanPhase.Finalizing, profilesWithEvidence.size, profilesWithEvidence.size, result.size))
        return result
    }

    /** 将评分及其可解释原因封装成 UI 可展示的推荐结果。 */
    private fun partialGroups(
        profilesByUrl: Map<String, BookSourceValueProfile>,
        checkpoint: BookSourceScanCheckpoint,
    ): List<BookSourceCandidateGroup> = buildList {
        fun append(type: BookSourceMatchType, edges: Map<String, List<String>>) {
            val profiles = edges.keys.mapNotNull(profilesByUrl::get)
            val adjacency = profiles.associateWith { linkedSetOf<BookSourceValueProfile>() }
            edges.forEach { (url, relatedUrls) ->
                val profile = profilesByUrl[url] ?: return@forEach
                relatedUrls.mapNotNull(profilesByUrl::get).forEach { related ->
                    adjacency[profile]?.add(related)
                    adjacency[related]?.add(profile)
                }
            }
            directRelationGroups(profiles, adjacency).forEach { items ->
                val sorted = items.sortedByDescending(BookSourceValueProfile::score)
                add(BookSourceCandidateGroup(type, sorted, recommendation(sorted.first())))
            }
        }
        append(BookSourceMatchType.SimilarStructure, checkpoint.structureEdges)
        append(BookSourceMatchType.SimilarName, checkpoint.nameEdges)
    }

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

private const val SCAN_ALGORITHM_VERSION = 1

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

internal suspend fun buildBookSourceRelationshipEvidence(
    profiles: List<BookSourceValueProfile>,
    similarStructureGroups: List<List<BookSourceValueProfile>>? = null,
    similarNameGroups: List<List<BookSourceValueProfile>>? = null,
): Map<String, List<BookSourceRelationshipEvidence>> {
    val structureGroups = similarStructureGroups ?: similarStructureCandidateGroups(profiles)
    val nameGroups = similarNameGroups ?: similarNameCandidateGroups(profiles)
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
        BookSourceMatchType.SameBaseAddress,
        profiles.mapNotNull { profile -> (profile.dedupIdentity ?: normalizeBookSourceDedupUrl(profile.source.bookSourceUrl))?.normalizedUrl?.let { it to profile } }
            .groupBy({ it.first }, { it.second }),
    )
    record(
        BookSourceMatchType.SameSearchEntry,
        profiles.mapNotNull { profile -> (profile.searchIdentity ?: normalizeSearchHint(profile.source.searchUrl, profile.source.bookSourceUrl))?.let { it to profile } }
            .groupBy({ it.first }, { it.second }),
    )
    structureGroups.forEach { group ->
        if (group.size > 1) {
            val relationKey = group.map { ruleShape(it.source).toString() }.distinct().single()
            group.forEach { profile ->
                evidence.getOrPut(profile.source.bookSourceUrl) { mutableListOf() }
                    .add(BookSourceRelationshipEvidence(BookSourceMatchType.SimilarStructure, relationKey))
            }
        }
    }
    nameGroups.forEach { group ->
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
        BookSourceMatchType.SameAccessSite,
        profiles.mapNotNull { profile -> (profile.dedupIdentity ?: normalizeBookSourceDedupUrl(profile.source.bookSourceUrl))?.accessSite?.let { it to profile } }
            .groupBy({ it.first }, { it.second }),
    )
    record(
        BookSourceMatchType.SameRedirectAddress,
        profiles.mapNotNull { profile -> profile.resolvedIdentity?.normalizedUrl?.let { it to profile } }
            .groupBy({ it.first }, { it.second }),
    )
    profiles.mapNotNull { profile -> (profile.dedupIdentity ?: normalizeBookSourceDedupUrl(profile.source.bookSourceUrl))?.host?.let { it to profile } }
        .groupBy({ it.first }, { it.second }).values.forEach { group ->
            val accessGroups = group.mapNotNull { profile ->
                (profile.dedupIdentity ?: normalizeBookSourceDedupUrl(profile.source.bookSourceUrl))?.accessSite?.let { it to profile }
            }.groupBy({ it.first }, { it.second })
            if (accessGroups.size > 1) {
                accessGroups.forEach { (accessSite, items) ->
                    items.forEach { profile ->
                        evidence.getOrPut(profile.source.bookSourceUrl) { mutableListOf() }
                            .add(BookSourceRelationshipEvidence(BookSourceMatchType.SameHostDifferentEndpoint, "${group.first().let { (it.dedupIdentity ?: normalizeBookSourceDedupUrl(it.source.bookSourceUrl))?.host.orEmpty() }}:$accessSite"))
                    }
                }
            }
        }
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
    return normalizedNameSimilarity(a, b)
}

private fun normalizedNameSimilarity(a: String, b: String): Double {
    if (a.isBlank() || b.isBlank()) return 0.0
    if (a == b) return 1.0
    val distance = levenshteinDistance(a, b)
    return 1.0 - distance.toDouble() / maxOf(a.length, b.length)
}

internal fun ruleContentSimilarity(first: BookSource, second: BookSource): Double {
    if (first.bookSourceType != second.bookSourceType || ruleShape(first) != ruleShape(second)) return 0.0
    return ruleContentSimilarity(ruleFingerprint(first), ruleFingerprint(second))
}

private fun ruleContentSimilarity(a: String, b: String): Double {
    if (a == b) return 1.0
    if (a.isEmpty() || b.isEmpty()) return 0.0
    return 1.0 - levenshteinDistance(a, b).toDouble() / maxOf(a.length, b.length)
}

/** Levenshtein 编辑距离缓存，避免重复计算相同字符串对的距离。 */
private class LevenshteinCache {
    /** 最大缓存条目数，防止内存无限增长。 */
    private val maxSize = 2048
    private val cache = object : LinkedHashMap<Pair<String, String>, Int>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: Map.Entry<Pair<String, String>, Int>): Boolean = size > maxSize
    }
    private val concurrentCache = ConcurrentHashMap<Pair<String, String>, Int>()

    fun getOrCompute(first: String, second: String, compute: () -> Int): Int {
        val key = if (first <= second) first to second else second to first
        return concurrentCache.computeIfAbsent(key) { compute() }.also { result ->
            // 同步到 LRU 缓存以维护访问顺序
            cache[key] = result
        }
    }

    fun clear() {
        concurrentCache.clear()
        cache.clear()
    }
}

/** 单例缓存，扫描期间复用。 */
private val levenshteinCache = LevenshteinCache()

private fun levenshteinDistance(first: String, second: String): Int {
    return levenshteinCache.getOrCompute(first, second) {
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
        previous[second.length]
    }
}

/** 使用名称索引阻断候选，再计算局部相似度，不把弱关系升级为重复。 */
private suspend fun similarNameCandidateGroups(
    profiles: List<BookSourceValueProfile>,
    isActive: () -> Boolean = { true },
    processedUrls: Set<String> = emptySet(),
    initialEdges: Map<String, Set<String>> = emptyMap(),
    onCheckpoint: suspend (List<String>, Map<String, Set<String>>) -> Unit = { _, _ -> },
    onProgress: suspend (Int, Int) -> Unit = { _, _ -> },
): List<List<BookSourceValueProfile>> {
    data class NameEntry(
        val profile: BookSourceValueProfile,
        val normalized: String,
        val ngrams: Set<String>,
    )
    val named = profiles.mapNotNull { profile ->
        normalizeSourceName(profile.source.bookSourceName)
            .takeIf(String::isNotBlank)
            ?.let { normalized -> NameEntry(profile, normalized, nameNgrams(normalized)) }
    }
    if (named.size < 2) return emptyList()
    // 精确同名项直接成组，并从模糊名称比较中移除。
    val exactGroups = named.groupBy { it.normalized }
        .values
        .filter { it.size > 1 }
        .map { entries -> entries.map { it.profile } }
    val exactProfiles = exactGroups.flatten().toSet()
    val fuzzyNamed = named.filterNot { it.profile in exactProfiles }
    if (fuzzyNamed.size < 2) return exactGroups
    val index = hashMapOf<String, MutableList<BookSourceValueProfile>>()
    fuzzyNamed.forEach { entry ->
        if (!isActive()) throw CancellationException()
        val name = entry.normalized
        val lengthBucket = name.length / 4
        val keys = buildSet {
            add("prefix:${name.take(2)}:$lengthBucket")
            entry.ngrams.forEach { add("gram:$it:$lengthBucket") }
        }
        keys.forEach { key -> index.getOrPut(key) { mutableListOf() } += entry.profile }
    }
    val byUrl = fuzzyNamed.associate { it.profile.source.bookSourceUrl to it.profile }
    val entriesByProfile = fuzzyNamed.associateBy { it.profile }
    val adjacency = fuzzyNamed.associate { entry ->
        entry.profile to linkedSetOf<BookSourceValueProfile>().apply {
            val url = entry.profile.source.bookSourceUrl
            initialEdges[url].orEmpty().mapNotNull(byUrl::get).forEach(::add)
        }
    }
    val completed = processedUrls.toMutableSet()
    val workBudget = ScanWorkBudget(isActive)
    /** 自适应 checkpoint 间隔：目标约 100 个 checkpoint，最小 32，最大 512。 */
    val checkpointInterval = (fuzzyNamed.size / 100).coerceIn(32, 512)
    fuzzyNamed.forEach { entry ->
        if (!isActive()) throw CancellationException()
        val name = entry.normalized
        val profile = entry.profile
        val sourceUrl = profile.source.bookSourceUrl
        if (sourceUrl in completed) return@forEach
        val candidates = buildSet {
            val lengthBucket = name.length / 4
            addAll(index["prefix:${name.take(2)}:$lengthBucket"].orEmpty())
            entry.ngrams.forEach { addAll(index["gram:$it:$lengthBucket"].orEmpty()) }
        }
        candidates.forEach { candidate ->
            workBudget.checkpoint()
            if (candidate === profile) return@forEach
            val candidateEntry = entriesByProfile.getValue(candidate)
            val candidateName = candidateEntry.normalized
            if (candidateName == name || candidate.source.bookSourceUrl <= sourceUrl) return@forEach
            val maxLength = maxOf(name.length, candidateName.length)
            if (maxLength > 0 &&
                kotlin.math.abs(name.length - candidateName.length) <= maxLength * 0.2 &&
                ngramSimilarity(entry.ngrams, candidateEntry.ngrams) >= 0.45 &&
                levenshteinDistanceWithin(name, candidateName, (maxLength * 0.2).toInt())
            ) {
                adjacency.getValue(profile) += candidate
                adjacency.getValue(candidate) += profile
            }
        }
        completed += sourceUrl
        onProgress(completed.size, fuzzyNamed.size)
        if (completed.size % checkpointInterval == 0) {
            onCheckpoint(
                completed.toList(),
                checkpointEdges(adjacency),
            )
        }
    }
    onCheckpoint(
        completed.toList(),
        checkpointEdges(adjacency),
    )
    return exactGroups + directRelationGroups(fuzzyNamed.map { it.profile }, adjacency)
}

private fun nameNgrams(value: String): Set<String> = when {
    value.length < 3 -> setOf(value)
    else -> value.windowed(3).toSet()
}

private fun nameNgramSimilarity(first: String, second: String): Double {
    return ngramSimilarity(nameNgrams(first), nameNgrams(second))
}

private fun ngramSimilarity(a: Set<String>, b: Set<String>): Double {
    if (a.isEmpty() && b.isEmpty()) return 1.0
    return a.intersect(b).size.toDouble() / a.union(b).size
}

/** 使用规则形状和指纹分桶减少比较量，并按批次保存关系边检查点。 */
private suspend fun similarStructureCandidateGroups(
    profiles: List<BookSourceValueProfile>,
    isActive: () -> Boolean = { true },
    processedUrls: Set<String> = emptySet(),
    initialEdges: Map<String, Set<String>> = emptyMap(),
    onCheckpoint: suspend (List<String>, Map<String, Set<String>>) -> Unit = { _, _ -> },
    onProgress: suspend (Int, Int) -> Unit = { _, _ -> },
): List<List<BookSourceValueProfile>> {
    val candidates = profiles.filter { ruleShape(it.source) != 0 }
    if (candidates.size < 2) return emptyList()
    val fingerprints = candidates.associateWith { ruleFingerprint(it.source) }
    // 精确相同项直接成组，绝不再进入 token 索引和模糊比较循环。
    val exactGroups = fingerprints.entries
        .groupBy({ it.value }, { it.key })
        .values
        .filter { it.size > 1 }
    val exactProfiles = exactGroups.flatten().toSet()
    val fuzzyCandidates = candidates.filterNot { it in exactProfiles }
    if (fuzzyCandidates.size < 2) return exactGroups
    val fuzzyFingerprints = fuzzyCandidates.associateWith(fingerprints::getValue)
    val tokensByProfile = fuzzyFingerprints.mapValues { (_, fingerprint) -> ruleBlockingTokens(fingerprint) }
    val tokenFrequency = tokensByProfile.values.flatten().groupingBy { it }.eachCount()
    val index = hashMapOf<String, MutableList<BookSourceValueProfile>>()
    fuzzyFingerprints.forEach { (profile, fingerprint) ->
        val bucket = "${profile.source.bookSourceType}:${ruleShape(profile.source)}:${fingerprint.length / 512}"
        val keys = buildSet {
            tokensByProfile.getValue(profile)
                .sortedBy { tokenFrequency.getValue(it) }
                .take(4)
                .forEach { add("token:$bucket:$it") }
            if (isEmpty()) add("bucket:$bucket")
        }
        keys.forEach { index.getOrPut(it) { mutableListOf() } += profile }
    }
    val byUrl = fuzzyCandidates.associate { it.source.bookSourceUrl to it }
    val adjacency = fuzzyCandidates.associateWith { profile ->
        linkedSetOf<BookSourceValueProfile>().apply {
            initialEdges[profile.source.bookSourceUrl].orEmpty().mapNotNull(byUrl::get).forEach(::add)
        }
    }
    val completed = processedUrls.toMutableSet()
    val workBudget = ScanWorkBudget(isActive)
    /** 自适应 checkpoint 间隔：目标约 100 个 checkpoint，最小 32，最大 512。 */
    val checkpointInterval = (fuzzyCandidates.size / 100).coerceIn(32, 512)
    fuzzyCandidates.forEach { profile ->
        if (!isActive()) throw CancellationException()
        val sourceUrl = profile.source.bookSourceUrl
        if (sourceUrl in completed) return@forEach
        val fingerprint = fuzzyFingerprints.getValue(profile)
        val bucket = "${profile.source.bookSourceType}:${ruleShape(profile.source)}:${fingerprint.length / 512}"
        val possible = buildSet {
            tokensByProfile.getValue(profile)
                .sortedBy { tokenFrequency.getValue(it) }
                .take(4)
                .forEach { addAll(index["token:$bucket:$it"].orEmpty()) }
            if (isEmpty()) addAll(index["bucket:$bucket"].orEmpty())
        }
        possible.forEach { candidate ->
            workBudget.checkpoint()
            if (candidate === profile) return@forEach
            val candidateFingerprint = fuzzyFingerprints.getValue(candidate)
            if (candidate.source.bookSourceUrl <= sourceUrl) return@forEach
            val maxDistance = ruleDistanceBudget(fingerprint, candidateFingerprint)
            if (hasCompatibleRuleLength(fingerprint, candidateFingerprint) &&
                hasSharedRuleWindowToken(fingerprint, candidateFingerprint) &&
                levenshteinDistanceWithin(fingerprint, candidateFingerprint, maxDistance)) {
                adjacency.getValue(profile) += candidate
                adjacency.getValue(candidate) += profile
            }
        }
        completed += sourceUrl
        onProgress(completed.size, fuzzyCandidates.size)
        if (completed.size % checkpointInterval == 0) {
            onCheckpoint(
                completed.toList(),
                checkpointEdges(adjacency),
            )
        }
    }
    onCheckpoint(
        completed.toList(),
        checkpointEdges(adjacency),
    )
    return exactGroups + directRelationGroups(fuzzyCandidates, adjacency)
}

/** 弱关系只允许与组锚点直接匹配，避免 A-B-C 的传递合并。 */
private fun directRelationGroups(
    profiles: List<BookSourceValueProfile>,
    adjacency: Map<BookSourceValueProfile, Set<BookSourceValueProfile>>,
): List<List<BookSourceValueProfile>> {
    val remaining = profiles.sortedBy { it.source.bookSourceUrl }.toMutableSet()
    return buildList {
        while (remaining.isNotEmpty()) {
            val anchor = remaining.maxWithOrNull(
                compareBy<BookSourceValueProfile> { adjacency.getValue(it).count(remaining::contains) }
                    .thenByDescending { it.source.bookSourceUrl },
            ) ?: break
            val members = adjacency.getValue(anchor).filter(remaining::contains)
            remaining.remove(anchor)
            if (members.isNotEmpty()) {
                remaining.removeAll(members)
                add(listOf(anchor) + members.sortedBy { it.source.bookSourceUrl })
            }
        }
    }
}

/** checkpoint 只保存实际存在的关系边，避免把所有无关系节点序列化。 */
private fun checkpointEdges(
    adjacency: Map<BookSourceValueProfile, Set<BookSourceValueProfile>>,
): Map<String, Set<String>> = adjacency.mapNotNull { (profile, related) ->
    related.takeIf { it.isNotEmpty() }
        ?.let { profile.source.bookSourceUrl to it.mapTo(linkedSetOf()) { item -> item.source.bookSourceUrl } }
}.toMap()

/** 规则阻断只提取有限语义 token，避免为长 JSON 创建完整 3-gram 集合。 */
private fun ruleBlockingTokens(value: String): Set<String> =
    Regex("[A-Za-z_][A-Za-z0-9_]{2,}")
        .findAll(value)
        .map { it.value.lowercase(Locale.ROOT) }
        .take(64)
        .toSet()

private fun ruleDistanceBudget(first: String, second: String): Int = when (maxOf(first.length, second.length)) {
    in 0..511 -> (maxOf(first.length, second.length) * 0.15).toInt().coerceAtLeast(1)
    in 512..1024 -> 48
    else -> 64
}

private fun hasCompatibleRuleLength(first: String, second: String): Boolean {
    val maxLength = maxOf(first.length, second.length)
    val limit = if (maxLength > 2048) 128 else 256
    return kotlin.math.abs(first.length - second.length) <= limit
}

/** 首、中、尾窗口保留规则各阶段特征；无共同语义 token 的候选不值得进入编辑距离。 */
private fun hasSharedRuleWindowToken(first: String, second: String): Boolean {
    val firstTokens = ruleWindowTokens(first)
    val secondTokens = ruleWindowTokens(second)
    return firstTokens.any(secondTokens::contains)
}

private fun ruleWindowTokens(value: String): Set<String> {
    if (value.isEmpty()) return emptySet()
    val windowSize = minOf(128, value.length)
    val starts = setOf(0, (value.length - windowSize) / 2, value.length - windowSize)
    return starts.flatMap { start -> ruleBlockingTokens(value.substring(start, start + windowSize)) }.toSet()
}

private fun ruleFingerprint(source: BookSource): String = GSON.toJson(
    listOf(source.ruleSearch, source.ruleExplore, source.ruleBookInfo, source.ruleToc, source.ruleContent)
)

/** 只判断编辑距离是否在阈值内，使用带宽 DP 避免为明显不相似的长规则完整分配矩阵。 */
private fun levenshteinDistanceWithin(first: String, second: String, maxDistance: Int): Boolean {
    if (kotlin.math.abs(first.length - second.length) > maxDistance) return false
    if (first.isEmpty() || second.isEmpty()) return maxOf(first.length, second.length) <= maxDistance
    // 先尝试从缓存获取完整距离，如果已计算过且小于等于阈值，直接返回
    val fullDistance = levenshteinCache.getOrCompute(first, second) {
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
        previous[second.length]
    }
    if (fullDistance <= maxDistance) return true
    // 缓存中没有或距离超过阈值，使用带宽 DP 快速判断
    var previous = IntArray(second.length + 1) { it }
    for (i in first.indices) {
        val current = IntArray(second.length + 1) { maxDistance + 1 }
        val start = maxOf(1, i + 1 - maxDistance)
        val end = minOf(second.length, i + 1 + maxDistance)
        if (start == 1) current[0] = i + 1
        var rowMin = current[0]
        for (j in start..end) {
            current[j] = minOf(
                current[j - 1] + 1,
                previous[j] + 1,
                previous[j - 1] + if (first[i] == second[j - 1]) 0 else 1,
            )
            rowMin = minOf(rowMin, current[j])
        }
        if (rowMin > maxDistance) return false
        previous = current
    }
    return previous[second.length] <= maxDistance
}

/** 根据最近一批耗时动态调整让出 CPU 的频率，兼顾低端设备响应和高端设备吞吐。 */
/** 根据批次耗时调整让出 CPU 的频率，并在比较过程中响应取消。 */
private class ScanWorkBudget(
    private val isActive: () -> Boolean,
) {
    private var batchSize = 32
    private var processed = 0
    private var lastYieldNanos = System.nanoTime()

    /** 记录一次候选比较；达到批次上限时让出线程并调整批次大小。 */
    fun checkpoint() {
        if (!isActive()) throw CancellationException()
        processed++
        if (processed < batchSize) return
        val now = System.nanoTime()
        val elapsedMillis = (now - lastYieldNanos) / 1_000_000
        Thread.yield()
        batchSize = when {
            elapsedMillis > 24 -> maxOf(4, batchSize / 2)
            elapsedMillis < 4 -> minOf(256, batchSize * 2)
            else -> batchSize
        }
        processed = 0
        lastYieldNanos = System.nanoTime()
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
    normalizeBookSourceDedupSearchUrlHint(value, baseUrl)
