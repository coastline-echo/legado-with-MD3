package io.legado.app.domain.usecase

import io.legado.app.data.entities.BookSource
import io.legado.app.utils.BookSourceUrlIdentity
import io.legado.app.utils.bookSourceImportDuplicateKey
import io.legado.app.utils.isCustomBookSourceKey
import io.legado.app.utils.isInvalidBookSourceImportPattern
import io.legado.app.utils.normalizeBookSourceIdentity
import io.legado.app.utils.normalizeBookSourceSearchUrl
import java.util.Locale

enum class BookSourceImportDecision {
    KeepLocal,
    UseImport,
    KeepBoth,
    Skip,
}

enum class BookSourceImportItemStatus {
    New,
    Update,
    Existing,
    RawSourceKeyConflict,
    NormalizedConflict,
    HostConflict,
    InternalDuplicate,
    InvalidUrl,
    InvalidPattern,
    MissingSourceKey,
    IncompleteImport,
    IncompleteLocal,
}

data class BookSourceLocalReferenceSummary(
    val bookCount: Int = 0,
    val hasCookie: Boolean = false,
    val hasVariablesOrCache: Boolean = false,
)

data class BookSourceImportDuplicateRef(
    val originalIndex: Int,
    val name: String,
    val url: String,
    val valueScore: Int,
)

data class BookSourceImportDisplayEntry(
    val index: Int,
    val name: String,
    val url: String,
    val searchUrl: String?,
)

data class BookSourceImportCandidate(
    val originalIndex: Int,
    val source: BookSource,
    val matchedLocal: BookSource?,
    val identity: BookSourceUrlIdentity?,
    val searchUrlHint: String?,
    val status: BookSourceImportItemStatus,
    val defaultDecision: BookSourceImportDecision,
    val selectable: Boolean,
    val canKeepBoth: Boolean,
    val valueScore: Int,
    val duplicateGroupKey: String?,
    val duplicatePeers: List<BookSourceImportDuplicateRef>,
    val displayGroupIndex: Int,
    val localReference: BookSourceLocalReferenceSummary?,
    val underlyingLocalStatus: BookSourceImportItemStatus? = null,
)

data class BookSourceImportAnalysis(
    val candidates: List<BookSourceImportCandidate>,
    val totalInputCount: Int,
    val newCount: Int,
    val updateCount: Int,
    val existingCount: Int,
    val conflictCount: Int,
    val sameHostCount: Int,
    val internalDuplicateCount: Int,
    val invalidCount: Int,
)

/** 导入阶段用于内部重复排序和推荐的规则完整度评分。 */
fun bookSourceImportValueScore(source: BookSource): Int = listOf(
    source.ruleSearch,
    source.ruleExplore,
    source.ruleBookInfo,
    source.ruleToc,
    source.ruleContent,
).count { it != null } * 10 + if (!source.loginUrl.isNullOrBlank()) 2 else 0

/** 判断书源是否具备检索、详情、目录、正文四项核心规则。 */
fun BookSource.hasCoreRules(): Boolean =
    ruleSearch != null && ruleBookInfo != null && ruleToc != null && ruleContent != null

/**
 * 按名称、书源规范化地址与静态搜索入口构建导入预览的连续视觉分组。
 * 仅用于 UI 连续展示，不改变冲突分类或存储主键。
 */
fun groupBookSourceImportDisplay(entries: List<BookSourceImportDisplayEntry>): List<List<Int>> {
    if (entries.isEmpty()) return emptyList()
    val parent = IntArray(entries.size) { it }
    fun find(value: Int): Int {
        var root = value
        while (parent[root] != root) root = parent[root]
        var current = value
        while (parent[current] != current) {
            val next = parent[current]
            parent[current] = root
            current = next
        }
        return root
    }
    fun union(first: Int, second: Int) {
        val a = find(first)
        val b = find(second)
        if (a != b) parent[b] = a
    }

    val firstByKey = hashMapOf<String, Int>()
    entries.forEachIndexed { position, entry ->
        val keys = buildSet {
            normalizeImportDisplayName(entry.name)?.let { add("name:$it") }
            entry.url.takeIf(String::isNotBlank)?.let {
                add("url:${bookSourceImportDuplicateKey(it)}")
            }
            normalizeBookSourceSearchUrl(entry.searchUrl, entry.url)?.let {
                add("search:$it")
            }
        }
        keys.forEach { key ->
            firstByKey[key]?.let { union(position, it) } ?: run { firstByKey[key] = position }
        }
    }

    return entries.indices.groupBy(::find).values.map { group ->
        group.map { position -> entries[position].index }
    }
}

/**
 * 分析批量导入的书源列表：
 * - 拦截空地址、仅有名称/规则但无地址、正则式非法地址；
 * - 折叠并关联同批次内部重复条目（保留全量候选供用户切换保留项）；
 * - 对精确命中与规范化冲突默认保留本地（不静默覆盖），同主机不同路径仅提示并默认允许并存。
 */
fun analyzeBookSourceImport(
    incoming: List<BookSource>,
    existingSources: List<BookSource>,
    localReferences: Map<String, BookSourceLocalReferenceSummary> = emptyMap(),
): BookSourceImportAnalysis {
    if (incoming.isEmpty()) {
        return BookSourceImportAnalysis(
            candidates = emptyList(),
            totalInputCount = 0,
            newCount = 0,
            updateCount = 0,
            existingCount = 0,
            conflictCount = 0,
            sameHostCount = 0,
            internalDuplicateCount = 0,
            invalidCount = 0,
        )
    }

    val existingByRawUrl = existingSources.associateBy { it.bookSourceUrl }
    val existingIdentities = existingSources.mapNotNull { source ->
        normalizeBookSourceIdentity(source.bookSourceUrl)?.let { it to source }
    }
    val existingByCanonicalUrl = existingIdentities.groupBy({ it.first.canonicalUrl }, { it.second })
    val existingByHost = existingIdentities.groupBy({ it.first.host }, { it.second })

    val identitiesByIndex = incoming.map { normalizeBookSourceIdentity(it.bookSourceUrl) }
    val scoresByIndex = incoming.map(::bookSourceImportValueScore)

    // 先识别合法条目（非空、非正则模式、且可解析为 URL 或合法自定义主键或精确命中本地旧键）
    val validIndices = incoming.indices.filter { index ->
        val rawUrl = incoming[index].bookSourceUrl
        rawUrl.isNotBlank() &&
            !isInvalidBookSourceImportPattern(rawUrl) &&
            (identitiesByIndex[index] != null ||
                rawUrl in existingByRawUrl ||
                isCustomBookSourceKey(rawUrl))
    }

    val duplicateGroupsByKey = validIndices
        .groupBy { index -> bookSourceImportDuplicateKey(incoming[index].bookSourceUrl) }

    val primaryIndexByGroupKey = hashMapOf<String, Int>()
    val peersByGroupKey = hashMapOf<String, List<BookSourceImportDuplicateRef>>()
    duplicateGroupsByKey.forEach { (groupKey, indices) ->
        val sorted = indices.sortedWith(
            compareByDescending<Int> { scoresByIndex[it] }
                .thenByDescending { incoming[it].lastUpdateTime }
                .thenBy { it }
        )
        primaryIndexByGroupKey[groupKey] = sorted.first()
        if (sorted.size > 1) {
            peersByGroupKey[groupKey] = sorted.map { idx ->
                BookSourceImportDuplicateRef(
                    originalIndex = idx,
                    name = incoming[idx].bookSourceName,
                    url = incoming[idx].bookSourceUrl,
                    valueScore = scoresByIndex[idx],
                )
            }
        }
    }

    val displayGroups = groupBookSourceImportDisplay(
        incoming.mapIndexed { index, source ->
            BookSourceImportDisplayEntry(
                index = index,
                name = source.bookSourceName,
                url = source.bookSourceUrl,
                searchUrl = source.searchUrl,
            )
        }
    )
    val displayGroupIndexByOriginal = hashMapOf<Int, Int>()
    displayGroups.forEachIndexed { groupIdx, memberIndices ->
        memberIndices.forEach { member -> displayGroupIndexByOriginal[member] = groupIdx }
    }

    val candidates = incoming.mapIndexed { index, source ->
        val rawUrl = source.bookSourceUrl
        val identity = identitiesByIndex[index]
        val exactLocal = existingByRawUrl[rawUrl]
        val searchHint = normalizeBookSourceSearchUrl(source.searchUrl, rawUrl)
        val valueScore = scoresByIndex[index]
        val displayGroupIdx = displayGroupIndexByOriginal[index] ?: index

        if (rawUrl.isBlank()) {
            return@mapIndexed BookSourceImportCandidate(
                originalIndex = index,
                source = source,
                matchedLocal = null,
                identity = null,
                searchUrlHint = searchHint,
                status = BookSourceImportItemStatus.MissingSourceKey,
                defaultDecision = BookSourceImportDecision.Skip,
                selectable = false,
                canKeepBoth = false,
                valueScore = valueScore,
                duplicateGroupKey = null,
                duplicatePeers = emptyList(),
                displayGroupIndex = displayGroupIdx,
                localReference = null,
            )
        }

        if (isInvalidBookSourceImportPattern(rawUrl)) {
            return@mapIndexed BookSourceImportCandidate(
                originalIndex = index,
                source = source,
                matchedLocal = null,
                identity = null,
                searchUrlHint = searchHint,
                status = BookSourceImportItemStatus.InvalidPattern,
                defaultDecision = BookSourceImportDecision.Skip,
                selectable = false,
                canKeepBoth = false,
                valueScore = valueScore,
                duplicateGroupKey = null,
                duplicatePeers = emptyList(),
                displayGroupIndex = displayGroupIdx,
                localReference = null,
            )
        }

        if (identity == null && exactLocal == null && !isCustomBookSourceKey(rawUrl)) {
            return@mapIndexed BookSourceImportCandidate(
                originalIndex = index,
                source = source,
                matchedLocal = null,
                identity = null,
                searchUrlHint = searchHint,
                status = BookSourceImportItemStatus.InvalidUrl,
                defaultDecision = BookSourceImportDecision.Skip,
                selectable = false,
                canKeepBoth = false,
                valueScore = valueScore,
                duplicateGroupKey = null,
                duplicatePeers = emptyList(),
                displayGroupIndex = displayGroupIdx,
                localReference = null,
            )
        }

        val normalizedLocal = if (exactLocal == null && identity != null) {
            existingByCanonicalUrl[identity.canonicalUrl]?.firstOrNull()
        } else {
            null
        }
        val hostLocal = if (exactLocal == null && normalizedLocal == null && identity != null) {
            existingByHost[identity.host]?.firstOrNull()
        } else {
            null
        }
        val matchedLocal = exactLocal ?: normalizedLocal ?: hostLocal
        val localRef = matchedLocal?.bookSourceUrl?.let(localReferences::get)

        val (localStatus, defaultDecision, canKeepBoth) = when {
            exactLocal != null -> when {
                !source.hasCoreRules() && exactLocal.hasCoreRules() ->
                    Triple(BookSourceImportItemStatus.IncompleteImport, BookSourceImportDecision.KeepLocal, false)
                source.hasCoreRules() && !exactLocal.hasCoreRules() ->
                    Triple(BookSourceImportItemStatus.IncompleteLocal, BookSourceImportDecision.KeepLocal, false)
                source.lastUpdateTime > exactLocal.lastUpdateTime ->
                    Triple(BookSourceImportItemStatus.Update, BookSourceImportDecision.KeepLocal, false)
                else ->
                    Triple(BookSourceImportItemStatus.Existing, BookSourceImportDecision.KeepLocal, false)
            }
            normalizedLocal != null ->
                Triple(BookSourceImportItemStatus.NormalizedConflict, BookSourceImportDecision.KeepLocal, true)
            hostLocal != null ->
                Triple(BookSourceImportItemStatus.HostConflict, BookSourceImportDecision.KeepBoth, true)
            else ->
                Triple(BookSourceImportItemStatus.New, BookSourceImportDecision.UseImport, true)
        }

        val dupKey = bookSourceImportDuplicateKey(rawUrl)
        val peers = peersByGroupKey[dupKey].orEmpty()
        val isPrimary = primaryIndexByGroupKey[dupKey] == index
        if (!isPrimary) {
            return@mapIndexed BookSourceImportCandidate(
                originalIndex = index,
                source = source,
                matchedLocal = matchedLocal,
                identity = identity,
                searchUrlHint = searchHint,
                status = BookSourceImportItemStatus.InternalDuplicate,
                defaultDecision = BookSourceImportDecision.Skip,
                selectable = true,
                canKeepBoth = canKeepBoth,
                valueScore = valueScore,
                duplicateGroupKey = dupKey,
                duplicatePeers = peers,
                displayGroupIndex = displayGroupIdx,
                localReference = localRef,
                underlyingLocalStatus = localStatus,
            )
        }

        BookSourceImportCandidate(
            originalIndex = index,
            source = source,
            matchedLocal = matchedLocal,
            identity = identity,
            searchUrlHint = searchHint,
            status = localStatus,
            defaultDecision = defaultDecision,
            selectable = true,
            canKeepBoth = canKeepBoth,
            valueScore = valueScore,
            duplicateGroupKey = dupKey,
            duplicatePeers = peers,
            displayGroupIndex = displayGroupIdx,
            localReference = localRef,
            underlyingLocalStatus = localStatus,
        )
    }

    return BookSourceImportAnalysis(
        candidates = candidates,
        totalInputCount = incoming.size,
        newCount = candidates.count { it.status == BookSourceImportItemStatus.New },
        updateCount = candidates.count { it.status == BookSourceImportItemStatus.Update },
        existingCount = candidates.count { it.status == BookSourceImportItemStatus.Existing },
        conflictCount = candidates.count {
            it.status == BookSourceImportItemStatus.NormalizedConflict ||
                it.status == BookSourceImportItemStatus.RawSourceKeyConflict ||
                it.status == BookSourceImportItemStatus.IncompleteImport ||
                it.status == BookSourceImportItemStatus.IncompleteLocal
        },
        sameHostCount = candidates.count { it.status == BookSourceImportItemStatus.HostConflict },
        internalDuplicateCount = candidates.count { it.status == BookSourceImportItemStatus.InternalDuplicate },
        invalidCount = candidates.count {
            it.status == BookSourceImportItemStatus.InvalidUrl ||
                it.status == BookSourceImportItemStatus.InvalidPattern ||
                it.status == BookSourceImportItemStatus.MissingSourceKey
        },
    )
}

private fun normalizeImportDisplayName(value: String): String? = value
    .filterNot { it.isWhitespace() || it.isISOControl() }
    .lowercase(Locale.ROOT)
    .takeIf(String::isNotEmpty)
