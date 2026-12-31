package io.legado.app.domain.usecase

import io.legado.app.data.entities.BookSource
import io.legado.app.utils.BookSourceUrlIdentity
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
    /** 同一地址（忽略标注 fragment）的弱关联键；仅用于展示分组，不改变状态与决策。 */
    val siteGroupKey: String? = null,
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

fun analyzeBookSourceImport(
    incoming: List<BookSource>,
    existingSources: List<BookSource>,
    localReferences: Map<String, BookSourceLocalReferenceSummary> = emptyMap(),
): BookSourceImportAnalysis = BookSourceImportSession(incoming, existingSources, localReferences).analysis()

/**
 * 每个导入会话持有一次本地快照。编辑在同一个串行任务队列中执行，已发布的候选项不会被原地修改。
 * 用倒排表记录展示关系，修改时只重算旧连通分量和新连接到的分量。展示关系不参与写库决策。
 */
class BookSourceImportSession(
    incoming: List<BookSource>,
    existingSources: List<BookSource>,
    private val localReferences: Map<String, BookSourceLocalReferenceSummary> = emptyMap(),
) {
    private val existingByRawUrl = existingSources.associateBy { it.bookSourceUrl }
    internal fun localSource(url: String): BookSource? = existingByRawUrl[url]
    internal fun containsLocal(url: String): Boolean = url in existingByRawUrl

    private val existingByCanonicalUrl = hashMapOf<String, BookSource>()
    private val existingByHost = hashMapOf<String, BookSource>()
    private val candidates = ArrayList<BookSourceImportCandidate>(incoming.size)
    private val links = hashMapOf<String, MutableSet<Int>>()

    init {
        for (source in existingSources) {
            val identity = normalizeBookSourceIdentity(source.bookSourceUrl) ?: continue
            existingByCanonicalUrl.putIfAbsent(identity.canonicalUrl, source)
            existingByHost.putIfAbsent(identity.host, source)
        }
        incoming.forEachIndexed { index, source ->
            val item = classify(index, source)
            candidates.add(item)
            addLinks(index, keys(item))
        }
        regroup(candidates.indices)
        links.keys.filter { it.startsWith("url:") }.forEach(::rank)
    }

    private fun keys(item: BookSourceImportCandidate): Set<String> = buildSet {
        normalizeImportDisplayName(item.source.bookSourceName)?.let { add("name:$it") }
        item.siteGroupKey?.let { add("site:$it") }
        item.searchUrlHint?.let { add("search:$it") }
        duplicateKey(item)?.let(::add)
    }

    private fun duplicateKey(item: BookSourceImportCandidate): String? =
        if (item.selectable) "url:" + (item.identity?.canonicalUrl ?: item.source.bookSourceUrl.trim()) else null

    private fun addLinks(index: Int, keys: Set<String>) {
        keys.forEach { links.getOrPut(it) { linkedSetOf() }.add(index) }
    }

    private fun regroup(seeds: Iterable<Int>) {
        val visited = hashSetOf<Int>()
        val expanded = hashSetOf<String>()
        for (seed in seeds) {
            if (!visited.add(seed)) continue
            val members = arrayListOf(seed)
            var cursor = 0
            while (cursor < members.size) {
                for (key in keys(candidates[members[cursor++]])) {
                    if (!expanded.add(key)) continue
                    for (neighbor in links[key].orEmpty()) {
                        if (visited.add(neighbor)) members.add(neighbor)
                    }
                }
            }
            val first = members.min()
            for (id in members) {
                val item = candidates[id]
                if (item.displayGroupIndex != first) candidates[id] = item.copy(displayGroupIndex = first)
            }
        }
    }

    private fun rank(key: String) {
        val ordered = links[key]?.sortedWith(
            compareByDescending<Int> { candidates[it].valueScore }
                .thenByDescending { candidates[it].source.lastUpdateTime }
                .thenBy { it }
        ) ?: return
        val peers = if (ordered.size <= 1) emptyList() else ordered.map { index ->
            val item = candidates[index]
            BookSourceImportDuplicateRef(index, item.source.bookSourceName, item.source.bookSourceUrl, item.valueScore)
        }
        for (index in ordered) {
            val item = candidates[index]
            val secondary = index != ordered.first()
            val local = item.underlyingLocalStatus ?: item.status
            val decision = when {
                secondary -> BookSourceImportDecision.Skip
                local == BookSourceImportItemStatus.HostConflict -> BookSourceImportDecision.KeepBoth
                local == BookSourceImportItemStatus.New -> BookSourceImportDecision.UseImport
                else -> BookSourceImportDecision.KeepLocal
            }
            candidates[index] = item.copy(
                status = if (secondary) BookSourceImportItemStatus.InternalDuplicate else local,
                underlyingLocalStatus = if (secondary) local else null,
                defaultDecision = decision,
                duplicateGroupKey = if (peers.isEmpty()) null else key.removePrefix("url:"),
                duplicatePeers = peers,
            )
        }
    }

    fun edit(index: Int, source: BookSource) {
        val previous = candidates[index]
        val fresh = classify(index, source).copy(displayGroupIndex = previous.displayGroupIndex)
        val before = keys(previous)
        val after = keys(fresh)
        candidates[index] = fresh
        if (before != after) {
            // 删除旧边可能拆组，旧边的其余端点也必须作为重算起点。
            val seeds = hashSetOf(index)
            for (key in before - after) {
                val members = links.getValue(key)
                members.remove(index)
                if (members.isEmpty()) links.remove(key) else seeds.add(members.first())
            }
            addLinks(index, after - before)
            regroup(seeds)
        }
        setOfNotNull(duplicateKey(previous), duplicateKey(fresh)).forEach(::rank)
    }

    private fun classify(index: Int, source: BookSource): BookSourceImportCandidate {
        val rawUrl = source.bookSourceUrl
        val identity = normalizeBookSourceIdentity(rawUrl)
        val exactLocal = existingByRawUrl[rawUrl]
        val searchHint = normalizeBookSourceSearchUrl(source.searchUrl, rawUrl)
        val valueScore = bookSourceImportValueScore(source)
        val invalid = when {
            rawUrl.isBlank() -> BookSourceImportItemStatus.MissingSourceKey
            isInvalidBookSourceImportPattern(rawUrl) -> BookSourceImportItemStatus.InvalidPattern
            identity == null && exactLocal == null && !isCustomBookSourceKey(rawUrl) -> BookSourceImportItemStatus.InvalidUrl
            else -> null
        }
        if (invalid != null) {
            return BookSourceImportCandidate(
                originalIndex = index,
                source = source,
                matchedLocal = null,
                identity = null,
                searchUrlHint = searchHint,
                status = invalid,
                defaultDecision = BookSourceImportDecision.Skip,
                selectable = false,
                canKeepBoth = false,
                valueScore = valueScore,
                duplicateGroupKey = null,
                duplicatePeers = emptyList(),
                displayGroupIndex = index,
                localReference = null,
            )
        }

        val normalizedLocal = if (exactLocal == null && identity != null) {
            existingByCanonicalUrl[identity.canonicalUrl]
        } else {
            null
        }
        val hostLocal = if (exactLocal == null && normalizedLocal == null && identity != null) {
            existingByHost[identity.host]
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

        return BookSourceImportCandidate(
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
            duplicateGroupKey = null,
            duplicatePeers = emptyList(),
            displayGroupIndex = index,
            localReference = localRef,
            underlyingLocalStatus = localStatus,
            siteGroupKey = identity?.siteUrl,
        )
    }

    fun analysis(): BookSourceImportAnalysis {
        val candidates = this.candidates.toList()
        return BookSourceImportAnalysis(
            candidates = candidates,
            totalInputCount = candidates.size,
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
}

private fun normalizeImportDisplayName(value: String): String? = value
    .filterNot { it.isWhitespace() || it.isISOControl() }
    .lowercase(Locale.ROOT)
    .takeIf(String::isNotEmpty)
