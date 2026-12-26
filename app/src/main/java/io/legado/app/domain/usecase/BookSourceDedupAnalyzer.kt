package io.legado.app.domain.usecase

import io.legado.app.data.entities.BookSource
import io.legado.app.utils.BookSourceSearchResolution
import io.legado.app.utils.BookSourceUrlIdentity
import io.legado.app.utils.GSON
import io.legado.app.utils.analyzeBookSourceSearchEntry
import io.legado.app.utils.normalizeBookSourceIdentity
import io.legado.app.utils.normalizeBookSourceSearchUrl
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.yield
import java.security.MessageDigest
import java.util.Locale
import kotlin.coroutines.coroutineContext

private val SOURCE_NAME_NOISE_REGEX = Regex("[书源源站站点网站\\-_.()（）【】\\[\\]]")
private val RULE_TOKEN_REGEX = Regex("[A-Za-z_][A-Za-z0-9_]{2,}")
private val JSON_FIELD_KEY_REGEX = Regex("\"[A-Za-z0-9_]+\"\\s*:")

/** 候选关系本身；可信程度由 [BookSourceMatchLevel] 单独表达。 */
enum class BookSourceMatchType {
    SameBaseAddress,
    SameAccessSite,
    SameHostDifferentEndpoint,
    SameRedirectAddress,
    SameSearchEntry,
    SimilarStructure,
    SimilarName,
}

/** 候选关系向普通用户展示的可信程度。 */
enum class BookSourceMatchLevel {
    Determined,
    HighlySuspected,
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
    val algorithmVersion: Int = SCAN_ALGORITHM_VERSION,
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

enum class BookSourceAvailabilityCapability {
    Search,
    Explore,
    Info,
    Toc,
    Content,
}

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
    val searchIdentity: String? = null,
    val searchOptionsFingerprint: String? = null,
    val searchResolution: BookSourceSearchResolution = BookSourceSearchResolution.Invalid,
    val checkStatus: BookSourceCheckEffectiveStatus? = null,
    val resolvedIdentity: BookSourceUrlIdentity? = null,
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

data class BookSourceDedupSourceInput(
    val source: BookSource,
    val checkSnapshot: BookSourceCheckSnapshot? = null,
    val referencedBookCount: Int = 0,
    val hasCookie: Boolean = false,
    val hasVariablesOrCache: Boolean = false,
)

/** 分组算法版本号：断点与扫描记录共用，升级后旧结果与旧断点一并作废。 */
internal const val SCAN_ALGORITHM_VERSION = 1

/**
 * 纯领域本地书源去重分析引擎（无数据库/Android 依赖）。
 *
 * - 每个书源最多归属一个主分组，按关系强度优先级分配，禁止传递闭包形成错误大组；
 * - 其余命中的关系保留在 [BookSourceValueProfile.relationshipEvidence] 作为附加证据；
 * - 过期检测结果不参与推荐加分。
 */
object BookSourceDedupAnalyzer {

    /** 计算当前书源集合的去重签名（含名称与行为指纹），用于判定持久化结果或检查点是否可复用。 */
    fun computeSourceSignature(sources: List<BookSource>): String {
        val fingerprints = HashMap<String, String>(sources.size)
        sources.forEach { source ->
            fingerprints[source.bookSourceUrl] = source.dedupSignatureFingerprint()
        }
        return computeSourceSignatureFromFingerprints(fingerprints)
    }

    /** 基于已计算的书源指纹映射流式生成去重签名，避免拼接超大字符串与重复哈希计算。 */
    fun computeSourceSignatureFromFingerprints(fingerprintsByUrl: Map<String, String>): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val separator = byteArrayOf(0)
        val colon = byteArrayOf(':'.code.toByte())
        val sortedUrls = fingerprintsByUrl.keys.sorted()
        sortedUrls.forEachIndexed { index, url ->
            if (index > 0) digest.update(separator)
            digest.update(url.toByteArray(Charsets.UTF_8))
            digest.update(colon)
            digest.update(fingerprintsByUrl.getValue(url).toByteArray(Charsets.UTF_8))
        }
        return digest.digest().toLowerHexString()
    }

    suspend fun analyze(
        inputs: List<BookSourceDedupSourceInput>,
        checkpoint: BookSourceScanCheckpoint? = null,
        onCheckpoint: suspend (BookSourceScanCheckpoint) -> Unit = {},
        onPartialGroups: suspend (List<BookSourceCandidateGroup>) -> Unit = {},
        onProgress: suspend (BookSourceScanProgress) -> Unit = {},
        onSignatureComputed: ((String) -> Unit)? = null,
    ): List<BookSourceCandidateGroup> {
        onProgress(BookSourceScanProgress(BookSourceScanPhase.Indexing, 0, inputs.size))
        val profiles = ArrayList<BookSourceValueProfile>(inputs.size)
        val dedupFingerprints = HashMap<String, String>(inputs.size)

        inputs.forEachIndexed { index, input ->
            coroutineContext.ensureActive()
            val source = input.source
            val behaviorFp = source.behaviorFingerprint()
            dedupFingerprints[source.bookSourceUrl] = source.bookSourceName + "\u0001" + behaviorFp
            val effectiveCheckStatus = resolveEffectiveCheckStatus(
                snapshot = input.checkSnapshot,
                currentSourceFingerprint = behaviorFp,
            )
            val validCheck = input.checkSnapshot?.takeIf {
                effectiveCheckStatus != null &&
                    effectiveCheckStatus != BookSourceCheckEffectiveStatus.Expired
            }
            val searchAnalysis = analyzeBookSourceSearchEntry(source.searchUrl, source.bookSourceUrl)
            val baseProfile = BookSourceValueProfile(
                source = source,
                identity = normalizeBookSourceIdentity(source.bookSourceUrl),
                searchIdentity = searchAnalysis.identity,
                searchOptionsFingerprint = searchAnalysis.optionsFingerprint,
                searchResolution = searchAnalysis.resolution,
                checkStatus = effectiveCheckStatus,
                resolvedIdentity = validCheck?.resolvedUrl?.let(::normalizeBookSourceIdentity),
                rules = source.toRuleProfile(validCheck),
                referencedBookCount = input.referencedBookCount,
                hasCookie = input.hasCookie,
                hasVariablesOrCache = input.hasVariablesOrCache,
                lastCheckStatus = validCheck?.status.toRuleStatus(),
                responseTime = source.respondTime,
                lastUpdateTime = source.lastUpdateTime,
                availabilityScore = 0,
                retentionValue = 0,
                score = 0,
                reasons = emptyList(),
            )
            val availScore = availabilityScore(baseProfile)
            val retValue = retentionValue(baseProfile)
            profiles += baseProfile.copy(
                availabilityScore = availScore,
                retentionValue = retValue,
                score = availScore + retValue,
                reasons = buildReasons(baseProfile),
                availabilityCapabilities = buildAvailabilityCapabilities(baseProfile.rules),
            )
            if ((index + 1) % 32 == 0) {
                onProgress(BookSourceScanProgress(BookSourceScanPhase.Indexing, index + 1, inputs.size))
                yield()
            }
        }

        val sourceSignature = computeSourceSignatureFromFingerprints(dedupFingerprints)
        onSignatureComputed?.invoke(sourceSignature)
        onProgress(BookSourceScanProgress(BookSourceScanPhase.Indexing, profiles.size, inputs.size))
        yield()

        val profilesByUrl = profiles.associateBy { it.source.bookSourceUrl }
        val currentUrls = profiles.mapTo(hashSetOf()) { it.source.bookSourceUrl }
        val reusableCheckpoint = checkpoint?.takeIf {
            it.algorithmVersion == SCAN_ALGORITHM_VERSION &&
                (it.sourceSignature == sourceSignature ||
                    (it.sourceFingerprints.isNotEmpty() &&
                        it.sourceFingerprints.keys == currentUrls &&
                        it.sourceFingerprints.all { (url, fp) -> dedupFingerprints[url] == fp }))
        }

        val scanContext = coroutineContext
        val scanActive = { scanContext.isActive }

        val similarStructureGroups = if (reusableCheckpoint?.structureComplete == true) {
            reusableCheckpoint.similarStructureGroups.mapNotNull { urls ->
                urls.mapNotNull(profilesByUrl::get).takeIf { it.size > 1 }
            }
        } else {
            onProgress(BookSourceScanProgress(BookSourceScanPhase.Analyzing, 0, profiles.size))
            similarStructureCandidateGroups(
                profiles = profiles,
                isActive = scanActive,
                processedUrls = reusableCheckpoint?.structureProcessedUrls?.toSet().orEmpty(),
                initialEdges = reusableCheckpoint?.structureEdges?.mapValues { it.value.toSet() }.orEmpty(),
                onCheckpoint = { processed, edges ->
                    val partial = BookSourceScanCheckpoint(
                        sourceSignature = sourceSignature,
                        sourceFingerprints = dedupFingerprints,
                        structureProcessedUrls = processed,
                        structureEdges = edges.mapValues { it.value.toList() },
                        algorithmVersion = SCAN_ALGORITHM_VERSION,
                    )
                    onCheckpoint(partial)
                    onPartialGroups(partialGroups(profilesByUrl, partial))
                },
                onProgress = { completed, total ->
                    onProgress(BookSourceScanProgress(BookSourceScanPhase.Analyzing, completed, total))
                },
            ).also { groups ->
                val completedCp = BookSourceScanCheckpoint(
                    sourceSignature = sourceSignature,
                    sourceFingerprints = dedupFingerprints,
                    similarStructureGroups = groups.map { g -> g.map { it.source.bookSourceUrl } },
                    structureComplete = true,
                    algorithmVersion = SCAN_ALGORITHM_VERSION,
                )
                onCheckpoint(completedCp)
                onPartialGroups(partialGroups(profilesByUrl, completedCp))
            }
        }

        yield()

        val similarNameGroups = if (reusableCheckpoint?.nameComplete == true) {
            reusableCheckpoint.similarNameGroups.mapNotNull { urls ->
                urls.mapNotNull(profilesByUrl::get).takeIf { it.size > 1 }
            }
        } else {
            onProgress(BookSourceScanProgress(BookSourceScanPhase.Analyzing, 0, profiles.size))
            similarNameCandidateGroups(
                profiles = profiles,
                isActive = scanActive,
                processedUrls = reusableCheckpoint?.nameProcessedUrls?.toSet().orEmpty(),
                initialEdges = reusableCheckpoint?.nameEdges?.mapValues { it.value.toSet() }.orEmpty(),
                onCheckpoint = { processed, edges ->
                    val partial = BookSourceScanCheckpoint(
                        sourceSignature = sourceSignature,
                        sourceFingerprints = dedupFingerprints,
                        similarStructureGroups = similarStructureGroups.map { g -> g.map { it.source.bookSourceUrl } },
                        structureComplete = true,
                        nameProcessedUrls = processed,
                        nameEdges = edges.mapValues { it.value.toList() },
                        nameComplete = false,
                        algorithmVersion = SCAN_ALGORITHM_VERSION,
                    )
                    onCheckpoint(partial)
                    onPartialGroups(partialGroups(profilesByUrl, partial))
                },
                onProgress = { completed, total ->
                    onProgress(BookSourceScanProgress(BookSourceScanPhase.Analyzing, completed, total))
                },
            ).also { groups ->
                val completedCp = BookSourceScanCheckpoint(
                    sourceSignature = sourceSignature,
                    sourceFingerprints = dedupFingerprints,
                    similarStructureGroups = similarStructureGroups.map { g -> g.map { it.source.bookSourceUrl } },
                    structureComplete = true,
                    similarNameGroups = groups.map { g -> g.map { it.source.bookSourceUrl } },
                    nameComplete = true,
                    algorithmVersion = SCAN_ALGORITHM_VERSION,
                )
                onCheckpoint(completedCp)
                onPartialGroups(partialGroups(profilesByUrl, completedCp))
            }
        }

        onProgress(
            BookSourceScanProgress(
                phase = BookSourceScanPhase.Analyzing,
                completed = profiles.size,
                total = profiles.size,
                candidateCount = similarStructureGroups.size + similarNameGroups.size,
            )
        )

        val evidenceByUrl = buildRelationshipEvidence(profiles, similarStructureGroups, similarNameGroups)
        val profilesWithEvidence = profiles.map { profile ->
            val ev = evidenceByUrl[profile.source.bookSourceUrl].orEmpty()
            profile.copy(
                evidenceTypes = ev.map { it.type },
                relationshipEvidence = ev,
            )
        }
        val profilesWithEvidenceByUrl = profilesWithEvidence.associateBy { it.source.bookSourceUrl }

        onProgress(BookSourceScanProgress(BookSourceScanPhase.Finalizing, 0, profilesWithEvidence.size))

        val baseGroups = profilesWithEvidence
            .mapNotNull { profile -> profile.identity?.canonicalUrl?.let { it to profile } }
            .groupBy({ it.first }, { it.second })
            .values

        val highConfidenceGroups = baseGroups.filter { items ->
            if (items.size < 2) return@filter false
            val searchIdentities = items.map { it.searchIdentity }
            val optionFingerprints = items.map { it.searchOptionsFingerprint }
            searchIdentities.all { it != null } &&
                items.all { it.searchResolution == BookSourceSearchResolution.Static } &&
                searchIdentities.distinct().size == 1 &&
                optionFingerprints.distinct().size == 1
        }

        // 按关系强度优先级分配唯一主分组，每个书源最多出现一次；绝不传递合并。
        val assigned = mutableSetOf<String>()
        val rawGroups = buildList {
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
                .mapNotNull { profile -> profile.resolvedIdentity?.canonicalUrl?.let { it to profile } }
                .groupBy({ it.first }, { it.second }).values.forEach { items ->
                    val available = items.filter { it.source.bookSourceUrl !in assigned }
                    if (available.size > 1) {
                        add(Triple(BookSourceMatchType.SameRedirectAddress, BookSourceMatchLevel.WeakHint, available))
                        assigned += available.map { it.source.bookSourceUrl }
                    }
                }
            profilesWithEvidence
                .filter { profile ->
                    profile.searchResolution == BookSourceSearchResolution.Static &&
                        profile.searchIdentity != null
                }
                .groupBy { profile ->
                    profile.searchIdentity to profile.searchOptionsFingerprint
                }.values.forEach { items ->
                    val available = items.filter { it.source.bookSourceUrl !in assigned }
                    if (available.size > 1) {
                        add(Triple(BookSourceMatchType.SameSearchEntry, BookSourceMatchLevel.WeakHint, available))
                        assigned += available.map { it.source.bookSourceUrl }
                    }
                }
            profilesWithEvidence
                .mapNotNull { profile -> profile.identity?.accessSite?.let { it to profile } }
                .groupBy({ it.first }, { it.second }).values.forEach { items ->
                    val available = items.filter { it.source.bookSourceUrl !in assigned }
                    if (available.size > 1) {
                        add(Triple(BookSourceMatchType.SameAccessSite, BookSourceMatchLevel.WeakHint, available))
                        assigned += available.map { it.source.bookSourceUrl }
                    }
                }
            profilesWithEvidence
                .mapNotNull { profile -> profile.identity?.host?.let { it to profile } }
                .groupBy({ it.first }, { it.second }).values
                .filter { items -> items.mapNotNull { it.identity?.accessSite }.distinct().size > 1 }
                .forEach { items ->
                    val available = items.filter { it.source.bookSourceUrl !in assigned }
                    if (available.size > 1) {
                        add(Triple(BookSourceMatchType.SameHostDifferentEndpoint, BookSourceMatchLevel.WeakHint, available))
                        assigned += available.map { it.source.bookSourceUrl }
                    }
                }
            similarNameGroups.forEach { rawItems ->
                val available = rawItems
                    .mapNotNull { profilesWithEvidenceByUrl[it.source.bookSourceUrl] }
                    .filter { it.source.bookSourceUrl !in assigned }
                if (available.size > 1) {
                    add(Triple(BookSourceMatchType.SimilarName, BookSourceMatchLevel.WeakHint, available))
                    assigned += available.map { it.source.bookSourceUrl }
                }
            }
            similarStructureGroups.forEach { rawItems ->
                val available = rawItems
                    .mapNotNull { profilesWithEvidenceByUrl[it.source.bookSourceUrl] }
                    .filter { it.source.bookSourceUrl !in assigned }
                if (available.size > 1) {
                    add(Triple(BookSourceMatchType.SimilarStructure, BookSourceMatchLevel.WeakHint, available))
                    assigned += available.map { it.source.bookSourceUrl }
                }
            }
        }

        val result = rawGroups.map { (type, level, items) ->
            val sorted = items.sortedWith(
                compareByDescending<BookSourceValueProfile> { it.score }
                    .thenBy { it.responseTime }
                    .thenByDescending { it.lastUpdateTime }
                    .thenBy { it.source.bookSourceUrl }
            )
            val relationNote = when {
                type == BookSourceMatchType.SameBaseAddress && level == BookSourceMatchLevel.HighlySuspected ->
                    BookSourceRelationNote.BaseAddressAndSearchSame
                type == BookSourceMatchType.SameBaseAddress && level == BookSourceMatchLevel.WeakHint -> {
                    val resolutions = items.map { it.searchResolution }
                    val hints = items.map {
                        it.searchIdentity ?: normalizeBookSourceSearchUrl(it.source.searchUrl, it.source.bookSourceUrl)
                    }
                    when {
                        hints.all { it != null } && hints.distinct().size > 1 ->
                            BookSourceRelationNote.BaseAddressSearchDifferent
                        resolutions.any { it == BookSourceSearchResolution.NotConfigured } ->
                            BookSourceRelationNote.BaseAddressSearchNotConfigured
                        resolutions.any { it == BookSourceSearchResolution.Runtime } ->
                            BookSourceRelationNote.BaseAddressSearchRuntime
                        resolutions.any { it == BookSourceSearchResolution.Invalid } ->
                            BookSourceRelationNote.BaseAddressSearchInvalid
                        hints.any { it == null } ->
                            BookSourceRelationNote.BaseAddressSearchUnknown
                        else -> null
                    }
                }
                type == BookSourceMatchType.SimilarStructure -> BookSourceRelationNote.SimilarStructureOnly
                else -> null
            }
            val top = sorted.first()
            BookSourceCandidateGroup(
                matchType = type,
                sources = sorted,
                recommendation = BookSourceRecommendation(top.source.bookSourceUrl, top.score, top.reasons),
                level = level,
                relationNote = relationNote,
            )
        }

        onProgress(
            BookSourceScanProgress(
                phase = BookSourceScanPhase.Finalizing,
                completed = profilesWithEvidence.size,
                total = profilesWithEvidence.size,
                candidateCount = result.size,
            )
        )
        return result
    }

    private fun partialGroups(
        profilesByUrl: Map<String, BookSourceValueProfile>,
        checkpoint: BookSourceScanCheckpoint,
    ): List<BookSourceCandidateGroup> = buildList {
        fun appendFromGroups(type: BookSourceMatchType, groups: List<List<String>>) {
            groups.forEach { urls ->
                val sorted = urls.mapNotNull(profilesByUrl::get)
                    .sortedByDescending(BookSourceValueProfile::score)
                if (sorted.size > 1) {
                    val top = sorted.first()
                    add(
                        BookSourceCandidateGroup(
                            matchType = type,
                            sources = sorted,
                            recommendation = BookSourceRecommendation(top.source.bookSourceUrl, top.score, top.reasons),
                        )
                    )
                }
            }
        }
        fun appendFromEdges(type: BookSourceMatchType, edges: Map<String, List<String>>) {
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
                val top = sorted.first()
                add(
                    BookSourceCandidateGroup(
                        matchType = type,
                        sources = sorted,
                        recommendation = BookSourceRecommendation(top.source.bookSourceUrl, top.score, top.reasons),
                    )
                )
            }
        }
        if (checkpoint.structureComplete && checkpoint.similarStructureGroups.isNotEmpty()) {
            appendFromGroups(BookSourceMatchType.SimilarStructure, checkpoint.similarStructureGroups)
        } else {
            appendFromEdges(BookSourceMatchType.SimilarStructure, checkpoint.structureEdges)
        }
        if (checkpoint.nameComplete && checkpoint.similarNameGroups.isNotEmpty()) {
            appendFromGroups(BookSourceMatchType.SimilarName, checkpoint.similarNameGroups)
        } else {
            appendFromEdges(BookSourceMatchType.SimilarName, checkpoint.nameEdges)
        }
    }

    private fun availabilityScore(profile: BookSourceValueProfile): Int = buildList {
        add(profile.rules.search.weight())
        add(profile.rules.explore.weight())
        add(profile.rules.info.weight())
        add(profile.rules.toc.weight())
        add(profile.rules.content.weight())
        add(profile.rules.login.weight())
        if (profile.lastCheckStatus == BookSourceRuleStatus.ValidationSucceeded &&
            profile.rules.hasValidatedStage() && profile.rules.hasNoFailedStage()
        ) {
            add(20)
        }
        if (profile.lastCheckStatus == BookSourceRuleStatus.ValidationSucceeded && profile.responseTime > 0) {
            add((180_000L - profile.responseTime).coerceIn(0, 180_000L).toInt() / 1000)
        }
    }.sum()

    private fun retentionValue(profile: BookSourceValueProfile): Int = buildList {
        if (profile.referencedBookCount > 0) add(10)
        if (profile.hasCookie) add(2)
        if (profile.hasVariablesOrCache) add(2)
    }.sum()

    private fun buildReasons(profile: BookSourceValueProfile): List<BookSourceRecommendationReason> = buildList {
        if (profile.rules.search == BookSourceRuleStatus.ValidationSucceeded) add(BookSourceRecommendationReason.SearchValidated)
        if (profile.rules.explore == BookSourceRuleStatus.ValidationSucceeded) add(BookSourceRecommendationReason.ExploreValidated)
        if (profile.rules.info == BookSourceRuleStatus.ValidationSucceeded) add(BookSourceRecommendationReason.InfoValidated)
        if (profile.rules.toc == BookSourceRuleStatus.ValidationSucceeded) add(BookSourceRecommendationReason.TocValidated)
        if (profile.rules.content == BookSourceRuleStatus.ValidationSucceeded) add(BookSourceRecommendationReason.ContentValidated)
        if (profile.referencedBookCount > 0) add(BookSourceRecommendationReason.ReferencedBooks)
        if (isConfigured(profile.rules)) add(BookSourceRecommendationReason.RulesConfigured)
        if (isEmpty()) add(BookSourceRecommendationReason.NoValidatedAdvantage)
    }

    private fun isConfigured(rules: BookSourceRuleProfile): Boolean = listOf(
        rules.search, rules.explore, rules.info, rules.toc, rules.content
    ).count { it != BookSourceRuleStatus.NotConfigured } >= 4

    private fun BookSourceRuleProfile.hasNoFailedStage(): Boolean = listOf(
        search, explore, info, toc, content, login
    ).none { it == BookSourceRuleStatus.ValidationFailed }

    private fun BookSourceRuleProfile.hasValidatedStage(): Boolean = listOf(
        search, explore, info, toc, content, login
    ).any { it == BookSourceRuleStatus.ValidationSucceeded }
}

private fun buildRelationshipEvidence(
    profiles: List<BookSourceValueProfile>,
    similarStructureGroups: List<List<BookSourceValueProfile>>,
    similarNameGroups: List<List<BookSourceValueProfile>>,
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
        BookSourceMatchType.SameBaseAddress,
        profiles.mapNotNull { p -> p.identity?.canonicalUrl?.let { it to p } }
            .groupBy({ it.first }, { it.second }),
    )
    record(
        BookSourceMatchType.SameSearchEntry,
        profiles.mapNotNull { p ->
            (p.searchIdentity ?: normalizeBookSourceSearchUrl(p.source.searchUrl, p.source.bookSourceUrl))
                ?.let { it to p }
        }.groupBy({ it.first }, { it.second }),
    )
    similarStructureGroups.forEach { group ->
        if (group.size > 1) {
            val relationKey = group.map { ruleShape(it.source).toString() }.distinct().sorted().joinToString(",")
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
        BookSourceMatchType.SameAccessSite,
        profiles.mapNotNull { p -> p.identity?.accessSite?.let { it to p } }
            .groupBy({ it.first }, { it.second }),
    )
    record(
        BookSourceMatchType.SameRedirectAddress,
        profiles.mapNotNull { p -> p.resolvedIdentity?.canonicalUrl?.let { it to p } }
            .groupBy({ it.first }, { it.second }),
    )
    profiles.mapNotNull { p -> p.identity?.host?.let { it to p } }
        .groupBy({ it.first }, { it.second }).values.forEach { group ->
            val accessGroups = group.mapNotNull { p -> p.identity?.accessSite?.let { it to p } }
                .groupBy({ it.first }, { it.second })
            if (accessGroups.size > 1) {
                accessGroups.forEach { (accessSite, items) ->
                    val host = group.first().identity?.host.orEmpty()
                    items.forEach { profile ->
                        evidence.getOrPut(profile.source.bookSourceUrl) { mutableListOf() }
                            .add(BookSourceRelationshipEvidence(BookSourceMatchType.SameHostDifferentEndpoint, "$host:$accessSite"))
                    }
                }
            }
        }
    return evidence.mapValues { (_, values) -> values.distinct() }
}

private fun buildAvailabilityCapabilities(
    rules: BookSourceRuleProfile,
): List<BookSourceAvailabilityCapability> = buildList {
    if (rules.search == BookSourceRuleStatus.ValidationSucceeded) add(BookSourceAvailabilityCapability.Search)
    if (rules.explore == BookSourceRuleStatus.ValidationSucceeded) add(BookSourceAvailabilityCapability.Explore)
    if (rules.info == BookSourceRuleStatus.ValidationSucceeded) add(BookSourceAvailabilityCapability.Info)
    if (rules.toc == BookSourceRuleStatus.ValidationSucceeded) add(BookSourceAvailabilityCapability.Toc)
    if (rules.content == BookSourceRuleStatus.ValidationSucceeded) add(BookSourceAvailabilityCapability.Content)
}

private fun ruleShape(source: BookSource): Int {
    var shape = 0
    if (source.ruleSearch != null) shape = shape or 1
    if (source.ruleExplore != null) shape = shape or 2
    if (source.ruleBookInfo != null) shape = shape or 4
    if (source.ruleToc != null) shape = shape or 8
    if (source.ruleContent != null) shape = shape or 16
    return shape
}

private fun BookSource.dedupSignatureFingerprint(): String =
    bookSourceName + "\u0001" + behaviorFingerprint()

private fun normalizeSourceName(value: String): String = value
    .filterNot { it.isWhitespace() || it.isISOControl() }
    .lowercase(Locale.ROOT)
    .replace(SOURCE_NAME_NOISE_REGEX, "")

private suspend fun similarNameCandidateGroups(
    profiles: List<BookSourceValueProfile>,
    isActive: () -> Boolean,
    processedUrls: Set<String>,
    initialEdges: Map<String, Set<String>>,
    onCheckpoint: suspend (List<String>, Map<String, Set<String>>) -> Unit,
    onProgress: suspend (Int, Int) -> Unit,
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
            initialEdges[entry.profile.source.bookSourceUrl].orEmpty()
                .mapNotNull(byUrl::get)
                .forEach(::add)
        }
    }

    val completed = processedUrls.toMutableSet()
    val workBudget = ScanWorkBudget(isActive)
    val checkpointInterval = (fuzzyNamed.size / 100).coerceIn(32, 512)

    fuzzyNamed.forEach { entry ->
        if (!isActive()) throw CancellationException()
        val name = entry.normalized
        val profile = entry.profile
        val sourceUrl = profile.source.bookSourceUrl
        if (sourceUrl in completed) return@forEach

        val candidates = buildSet {
            val lengthBucket = name.length / 4
            for (delta in -1..1) {
                val b = lengthBucket + delta
                if (b < 0) continue
                addAll(index["prefix:${name.take(2)}:$b"].orEmpty())
                entry.ngrams.forEach { addAll(index["gram:$it:$b"].orEmpty()) }
            }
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
                levenshteinDistanceWithin(name, candidateName, (maxLength * 0.2).toInt(), isActive)
            ) {
                adjacency.getValue(profile) += candidate
                adjacency.getValue(candidate) += profile
            }
        }
        completed += sourceUrl
        onProgress(completed.size, fuzzyNamed.size)
        if (completed.size % checkpointInterval == 0) {
            onCheckpoint(completed.toList(), checkpointEdges(adjacency))
        }
    }
    onCheckpoint(completed.toList(), checkpointEdges(adjacency))
    return exactGroups + directRelationGroups(fuzzyNamed.map { it.profile }, adjacency)
}

private suspend fun similarStructureCandidateGroups(
    profiles: List<BookSourceValueProfile>,
    isActive: () -> Boolean,
    processedUrls: Set<String>,
    initialEdges: Map<String, Set<String>>,
    onCheckpoint: suspend (List<String>, Map<String, Set<String>>) -> Unit,
    onProgress: suspend (Int, Int) -> Unit,
): List<List<BookSourceValueProfile>> {
    val candidates = profiles.filter { ruleShape(it.source) != 0 }
    if (candidates.size < 2) return emptyList()

    val fingerprints = candidates.associateWith { ruleFingerprint(it.source) }
    val exactGroups = fingerprints.entries
        .groupBy({ it.value }, { it.key })
        .values
        .filter { it.size > 1 }
    val exactProfiles = exactGroups.flatten().toSet()
    val fuzzyCandidates = candidates.filterNot { it in exactProfiles }
    if (fuzzyCandidates.size < 2) return exactGroups

    val fuzzyFingerprints = fuzzyCandidates.associateWith(fingerprints::getValue)
    val tokensByProfile = fuzzyFingerprints.mapValues { (_, fp) -> ruleBlockingTokens(fp) }
    val windowTokensByProfile = fuzzyFingerprints.mapValues { (_, fp) -> ruleWindowTokens(fp) }
    val tokenFrequency = tokensByProfile.values.flatten().groupingBy { it }.eachCount()
    val index = hashMapOf<String, MutableList<BookSourceValueProfile>>()
    fuzzyFingerprints.forEach { (profile, fp) ->
        val bucket = "${profile.source.bookSourceType}:${ruleShape(profile.source)}:${fp.length / 512}"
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
    val checkpointInterval = (fuzzyCandidates.size / 100).coerceIn(32, 512)

    fuzzyCandidates.forEach { profile ->
        if (!isActive()) throw CancellationException()
        val sourceUrl = profile.source.bookSourceUrl
        if (sourceUrl in completed) return@forEach
        val fp = fuzzyFingerprints.getValue(profile)
        val lengthBucket = fp.length / 512
        val typeAndShape = "${profile.source.bookSourceType}:${ruleShape(profile.source)}"
        val topTokens = tokensByProfile.getValue(profile)
            .sortedBy { tokenFrequency.getValue(it) }
            .take(4)
        val possible = buildSet {
            for (delta in -1..1) {
                val lb = lengthBucket + delta
                if (lb < 0) continue
                val bucket = "$typeAndShape:$lb"
                topTokens.forEach { addAll(index["token:$bucket:$it"].orEmpty()) }
                if (topTokens.isEmpty()) addAll(index["bucket:$bucket"].orEmpty())
            }
        }
        val profileWindowTokens = windowTokensByProfile.getValue(profile)
        possible.forEach { candidate ->
            workBudget.checkpoint()
            if (candidate === profile) return@forEach
            if (candidate.source.bookSourceUrl <= sourceUrl) return@forEach
            val candidateFp = fuzzyFingerprints.getValue(candidate)
            val candidateWindowTokens = windowTokensByProfile.getValue(candidate)
            val maxDistance = ruleDistanceBudget(fp, candidateFp)
            if (hasCompatibleRuleLength(fp, candidateFp) &&
                profileWindowTokens.any(candidateWindowTokens::contains) &&
                levenshteinDistanceWithin(fp, candidateFp, maxDistance, isActive)
            ) {
                adjacency.getValue(profile) += candidate
                adjacency.getValue(candidate) += profile
            }
        }
        completed += sourceUrl
        onProgress(completed.size, fuzzyCandidates.size)
        if (completed.size % checkpointInterval == 0) {
            onCheckpoint(completed.toList(), checkpointEdges(adjacency))
        }
    }
    onCheckpoint(completed.toList(), checkpointEdges(adjacency))
    return exactGroups + directRelationGroups(fuzzyCandidates, adjacency)
}

/** 弱关系只允许与组锚点直接匹配，禁止传递合并。 */
private fun directRelationGroups(
    profiles: List<BookSourceValueProfile>,
    adjacency: Map<BookSourceValueProfile, Set<BookSourceValueProfile>>,
): List<List<BookSourceValueProfile>> {
    val remaining = profiles.sortedBy { it.source.bookSourceUrl }.toMutableSet()
    return buildList {
        while (remaining.isNotEmpty()) {
            val anchor = remaining.maxWithOrNull(
                compareBy<BookSourceValueProfile> { adjacency.getValue(it).count(remaining::contains) }
                    .thenByDescending { it.source.bookSourceUrl }
            ) ?: break
            val members = adjacency.getValue(anchor).filter(remaining::contains)
            remaining.remove(anchor)
            if (members.isNotEmpty()) {
                remaining.removeAll(members.toSet())
                add(listOf(anchor) + members.sortedBy { it.source.bookSourceUrl })
            }
        }
    }
}

private fun checkpointEdges(
    adjacency: Map<BookSourceValueProfile, Set<BookSourceValueProfile>>,
): Map<String, Set<String>> = adjacency.mapNotNull { (profile, related) ->
    related.takeIf { it.isNotEmpty() }
        ?.let { profile.source.bookSourceUrl to it.mapTo(linkedSetOf()) { item -> item.source.bookSourceUrl } }
}.toMap()

private fun nameNgrams(value: String): Set<String> = when {
    value.length < 3 -> setOf(value)
    else -> value.windowed(3).toSet()
}

private fun ngramSimilarity(a: Set<String>, b: Set<String>): Double {
    if (a.isEmpty() && b.isEmpty()) return 1.0
    return a.intersect(b).size.toDouble() / a.union(b).size
}

private fun ruleBlockingTokens(value: String): Set<String> {
    val valuesOnly = value.replace(JSON_FIELD_KEY_REGEX, " ")
    return RULE_TOKEN_REGEX
        .findAll(valuesOnly)
        .map { it.value.lowercase(Locale.ROOT) }
        .take(64)
        .toSet()
}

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

private fun ruleWindowTokens(value: String): Set<String> {
    if (value.isEmpty()) return emptySet()
    val windowSize = minOf(128, value.length)
    val starts = setOf(0, (value.length - windowSize) / 2, value.length - windowSize)
    return starts.flatMap { start -> ruleBlockingTokens(value.substring(start, start + windowSize)) }.toSet()
}

private fun ruleFingerprint(source: BookSource): String = GSON.toJson(
    listOf(source.ruleSearch, source.ruleExplore, source.ruleBookInfo, source.ruleToc, source.ruleContent)
)

/** 纯带宽 Levenshtein 距离判定，复用双行缓冲避免大批量扫描触发 GC 抖动。 */
private fun levenshteinDistanceWithin(
    first: String,
    second: String,
    maxDistance: Int,
    isActive: () -> Boolean = { true },
): Boolean {
    if (kotlin.math.abs(first.length - second.length) > maxDistance) return false
    if (first.isEmpty() || second.isEmpty()) return maxOf(first.length, second.length) <= maxDistance
    val inf = maxDistance + 1
    var previous = IntArray(second.length + 1) { it }
    var current = IntArray(second.length + 1) { inf }
    for (i in first.indices) {
        if ((i and 31) == 0 && !isActive()) throw CancellationException()
        val start = maxOf(1, i + 1 - maxDistance)
        val end = minOf(second.length, i + 1 + maxDistance)
        if (start > 1) current[start - 1] = inf
        current[0] = if (start == 1) i + 1 else inf
        var rowMin = current[0]
        for (j in start..end) {
            current[j] = minOf(
                current[j - 1] + 1,
                previous[j] + 1,
                previous[j - 1] + if (first[i] == second[j - 1]) 0 else 1,
            )
            rowMin = minOf(rowMin, current[j])
        }
        if (end < second.length) current[end + 1] = inf
        if (rowMin > maxDistance) return false
        val swap = previous
        previous = current
        current = swap
    }
    return previous[second.length] <= maxDistance
}

private class ScanWorkBudget(
    private val isActive: () -> Boolean,
) {
    private var processed = 0

    fun checkpoint() {
        processed++
        if ((processed and 63) == 0) {
            if (!isActive()) throw CancellationException()
        }
    }
}

private fun BookSource.toRuleProfile(check: BookSourceCheckSnapshot?): BookSourceRuleProfile =
    BookSourceRuleProfile(
        search = ruleStatus(ruleSearch != null, check?.stageStatuses?.get(BookSourceCheckStage.Search)),
        explore = ruleStatus(ruleExplore != null, check?.stageStatuses?.get(BookSourceCheckStage.Explore)),
        info = ruleStatus(ruleBookInfo != null, check?.stageStatuses?.bestStage(BookSourceCheckStage.Info)),
        toc = ruleStatus(ruleToc != null, check?.stageStatuses?.bestStage(BookSourceCheckStage.Toc)),
        content = ruleStatus(ruleContent != null, check?.stageStatuses?.bestStage(BookSourceCheckStage.Content)),
        login = ruleStatus(!loginUrl.isNullOrBlank(), check?.stageStatuses?.get(BookSourceCheckStage.Login)),
    )

private fun Map<BookSourceCheckStage, BookSourceCheckEffectiveStatus>.bestStage(
    generic: BookSourceCheckStage,
): BookSourceCheckEffectiveStatus? {
    val candidates = when (generic) {
        BookSourceCheckStage.Info -> listOfNotNull(
            this[BookSourceCheckStage.SearchInfo],
            this[BookSourceCheckStage.ExploreInfo],
            this[generic],
        )
        BookSourceCheckStage.Toc -> listOfNotNull(
            this[BookSourceCheckStage.SearchToc],
            this[BookSourceCheckStage.ExploreToc],
            this[generic],
        )
        BookSourceCheckStage.Content -> listOfNotNull(
            this[BookSourceCheckStage.SearchContent],
            this[BookSourceCheckStage.ExploreContent],
            this[generic],
        )
        else -> listOfNotNull(this[generic])
    }
    return candidates.firstOrNull { it == BookSourceCheckEffectiveStatus.Succeeded }
        ?: candidates.firstOrNull { it == BookSourceCheckEffectiveStatus.Failed }
        ?: candidates.firstOrNull()
}

private fun ruleStatus(configured: Boolean, stageStatus: BookSourceCheckEffectiveStatus?): BookSourceRuleStatus =
    when {
        !configured -> BookSourceRuleStatus.NotConfigured
        stageStatus == BookSourceCheckEffectiveStatus.Succeeded -> BookSourceRuleStatus.ValidationSucceeded
        stageStatus == BookSourceCheckEffectiveStatus.Failed -> BookSourceRuleStatus.ValidationFailed
        else -> BookSourceRuleStatus.ConfiguredUnverified
    }

private fun BookSourceCheckEffectiveStatus?.toRuleStatus(): BookSourceRuleStatus = when (this) {
    BookSourceCheckEffectiveStatus.Succeeded -> BookSourceRuleStatus.ValidationSucceeded
    BookSourceCheckEffectiveStatus.Failed -> BookSourceRuleStatus.ValidationFailed
    else -> BookSourceRuleStatus.ConfiguredUnverified
}

private fun BookSourceRuleStatus.weight(): Int = when (this) {
    BookSourceRuleStatus.NotConfigured -> 0
    BookSourceRuleStatus.ConfiguredUnverified -> 5
    BookSourceRuleStatus.ValidationSucceeded -> 12
    BookSourceRuleStatus.ValidationFailed -> 1
}
