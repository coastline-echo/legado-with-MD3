package io.legado.app.feature.booksource.dedup

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable
import io.legado.app.domain.gateway.BookSourceCheckStatus
import io.legado.app.domain.gateway.CheckSourceSettings
import io.legado.app.domain.usecase.BookSourceMatchLevel
import io.legado.app.domain.usecase.BookSourceMatchType
import io.legado.app.domain.usecase.BookSourceScanPhase
import io.legado.app.domain.usecase.CookieMigrationDecision
import io.legado.app.domain.usecase.CredentialMigrationDecision
import io.legado.app.feature.booksource.delete.BookSourceDeleteTargetOptionUi
import io.legado.app.feature.booksource.delete.BookSourceDeletePreviewState
import io.legado.app.ui.book.source.manage.BookSourceCheckOptionsUi
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.ImmutableSet
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.persistentSetOf
import kotlinx.collections.immutable.toImmutableList

internal enum class DedupEmptyReason {
    NotScanned, NoDuplicates, Filtered, Incomplete, AlgorithmOutdated,
}

enum class BookSourceDedupSort {
    DuplicateCount,
    ReferencedBooks,
    Score,
    Name,
}

enum class BookSourceEnabledFilter {
    All,
    Enabled,
    Disabled,
}

@Immutable
data class BookSourceDedupScanProgressUi(
    val phase: BookSourceScanPhase,
    val completed: Int,
    val total: Int,
    val candidateCount: Int = 0,
)

@Immutable
data class BookSourceDedupSourceUi(
    val sourceUrl: String,
    val name: String,
    val group: String? = null,
    val enabled: Boolean = true,
    val isRecommended: Boolean = false,
    val isRetained: Boolean = false,
    val checkStatus: BookSourceCheckStatus? = null,
    val referencedBookCount: Int = 0,
    val hasCookie: Boolean = false,
    val hasVariablesOrCache: Boolean = false,
    val score: Int = 0,
    val evidenceTypes: ImmutableList<BookSourceMatchType> = persistentListOf(),
)

@Immutable
data class BookSourceDedupGroupUi(
    val groupId: String,
    val matchType: BookSourceMatchType,
    val level: BookSourceMatchLevel,
    val isIgnored: Boolean = false,
    val recommendedUrl: String,
    val sources: ImmutableList<BookSourceDedupSourceUi> = persistentListOf(),
)

@Stable
data class BookSourceDedupUiState(
    val groups: ImmutableList<BookSourceDedupGroupUi> = persistentListOf(),
    val initialLoading: Boolean = true,
    val scanning: Boolean = false,
    val scanProgress: BookSourceDedupScanProgressUi? = null,
    val scanCheckpointAvailable: Boolean = false,
    val scanIncomplete: Boolean = false,
    val pendingCheckQueue: Boolean = false,
    val hasScanRecord: Boolean = false,
    val scanAlgorithmOutdated: Boolean = false,
    val resultsStale: Boolean = false,
    val verifying: Boolean = false,
    val inspectOptions: ImmutableList<BookSourceDeleteTargetOptionUi>? = null,
    val showRescanPrompt: Boolean = false,
    val searchQuery: String = "",
    val searchVisible: Boolean = false,
    val filter: BookSourceMatchType? = null,
    val enabledFilter: BookSourceEnabledFilter = BookSourceEnabledFilter.All,
    val sort: BookSourceDedupSort = BookSourceDedupSort.DuplicateCount,
    val showIgnored: Boolean = false,
    val selectionMode: Boolean = false,
    val selectedSourceUrls: ImmutableSet<String> = persistentSetOf(),
    val checkProgress: String? = null,
    val checkOptions: BookSourceCheckOptionsUi = BookSourceCheckOptionsUi(),
    val checkSourceUrls: ImmutableSet<String>? = null,
    val deletePreview: BookSourceDeletePreviewState? = null,
) {
    val canUseRecommendations: Boolean
        get() = hasScanRecord && !initialLoading && !scanning && !verifying && !resultsStale && !scanAlgorithmOutdated

    internal val emptyReason: DedupEmptyReason
        get() = when {
            scanAlgorithmOutdated -> DedupEmptyReason.AlgorithmOutdated
            groups.isNotEmpty() -> DedupEmptyReason.Filtered
            scanIncomplete || scanCheckpointAvailable -> DedupEmptyReason.Incomplete
            !hasScanRecord -> DedupEmptyReason.NotScanned
            else -> DedupEmptyReason.NoDuplicates
        }

    fun withClearedFilters() = copy(
        searchQuery = "",
        filter = null,
        enabledFilter = BookSourceEnabledFilter.All,
        showIgnored = groups.isNotEmpty() && groups.all { it.isIgnored },
    )

    val visibleGroups: ImmutableList<BookSourceDedupGroupUi>
        get() = filterAndSortDedupGroups(
            groups = groups,
            query = searchQuery,
            matchFilter = filter,
            enabledFilter = enabledFilter,
            sort = sort,
            showIgnored = showIgnored,
        )
}

/** 根据匹配类型和稳定排序后的地址生成跨扫描不变的组标识。 */
fun stableCandidateGroupId(
    type: BookSourceMatchType,
    sourceUrls: Collection<String>,
): String = type.name + ":" + sourceUrls.sorted().joinToString("") { "${it.length}:$it" }

/** 过滤并排序去重分组；退出选择模式后筛选条件完整保留。 */
fun filterAndSortDedupGroups(
    groups: List<BookSourceDedupGroupUi>,
    query: String,
    matchFilter: BookSourceMatchType?,
    enabledFilter: BookSourceEnabledFilter,
    sort: BookSourceDedupSort,
    showIgnored: Boolean,
): ImmutableList<BookSourceDedupGroupUi> {
    val normalizedQuery = query.trim()
    val filtered = groups.mapNotNull { group ->
        if (!showIgnored && group.isIgnored) return@mapNotNull null
        if (matchFilter != null) {
            val matchesType = group.matchType == matchFilter ||
                group.sources.any { matchFilter in it.evidenceTypes }
            if (!matchesType) return@mapNotNull null
        }
        val matchedSources = group.sources.filter { source ->
            val enabledOk = when (enabledFilter) {
                BookSourceEnabledFilter.All -> true
                BookSourceEnabledFilter.Enabled -> source.enabled
                BookSourceEnabledFilter.Disabled -> !source.enabled
            }
            val queryOk = normalizedQuery.isBlank() ||
                source.name.contains(normalizedQuery, ignoreCase = true) ||
                source.sourceUrl.contains(normalizedQuery, ignoreCase = true) ||
                source.group?.contains(normalizedQuery, ignoreCase = true) == true
            enabledOk && queryOk
        }
        if (matchedSources.isEmpty()) null
        else group.copy(sources = matchedSources.toImmutableList())
    }
    return filtered.sortedWith(
        when (sort) {
            BookSourceDedupSort.DuplicateCount ->
                compareBy<BookSourceDedupGroupUi> { it.level.ordinal }
                    .thenByDescending { it.sources.size }

            BookSourceDedupSort.ReferencedBooks ->
                compareBy<BookSourceDedupGroupUi> { it.level.ordinal }
                    .thenByDescending { group -> group.sources.sumOf { it.referencedBookCount } }

            BookSourceDedupSort.Score ->
                compareBy<BookSourceDedupGroupUi> { it.level.ordinal }
                    .thenByDescending { group -> group.sources.maxOfOrNull { it.score } ?: 0 }

            BookSourceDedupSort.Name ->
                compareBy<BookSourceDedupGroupUi> { it.level.ordinal }
                    .thenBy { group -> group.sources.firstOrNull()?.name.orEmpty() }
        }
    ).toImmutableList()
}

/** 批量删除前过滤掉受「保留保护锁」保护的书源。 */
data class RetainedDeletePartition(
    val deletableUrls: Set<String>,
    val skippedRetainedUrls: Set<String>,
)

fun partitionRetainedForDelete(
    requestedUrls: Set<String>,
    retainedUrls: Set<String>,
): RetainedDeletePartition {
    val skipped = requestedUrls.intersect(retainedUrls)
    val deletable = requestedUrls - skipped
    return RetainedDeletePartition(
        deletableUrls = deletable,
        skippedRetainedUrls = skipped,
    )
}

/**
 * 按「每组只保留推荐项」策略收集冗余源：
 * - 只统计传入的分组（调用方应传当前筛选结果），不触碰未展示的分组；
 * - 跳过推荐保留项与受「保留保护锁」保护的源；
 * - 组内没有可勾选冗余源时不产出任何地址。
 */
fun selectRedundantKeepingRecommended(
    groups: List<BookSourceDedupGroupUi>,
): Set<String> {
    val redundant = LinkedHashSet<String>()
    groups.forEach { group ->
        group.sources.forEach { source ->
            if (!source.isRecommended && !source.isRetained) {
                redundant += source.sourceUrl
            }
        }
    }
    groups.forEach { group ->
        redundant.remove(group.recommendedUrl)
        group.sources.forEach { if (it.isRetained || it.isRecommended) redundant.remove(it.sourceUrl) }
    }
    return redundant
}

sealed interface BookSourceDedupIntent {
    data object ClearFilters : BookSourceDedupIntent
    data object Scan : BookSourceDedupIntent
    data object ConfirmRescan : BookSourceDedupIntent
    data object DismissRescanPrompt : BookSourceDedupIntent
    data object CancelScan : BookSourceDedupIntent
    data object DiscardScanCheckpoint : BookSourceDedupIntent
    data object ResumeCheckQueue : BookSourceDedupIntent
    data object DiscardCheckQueue : BookSourceDedupIntent

    data object ToggleSearch : BookSourceDedupIntent
    data class SetSearchQuery(val query: String) : BookSourceDedupIntent
    data class SetFilter(val matchType: BookSourceMatchType?) : BookSourceDedupIntent
    data class SetEnabledFilter(val filter: BookSourceEnabledFilter) : BookSourceDedupIntent
    data class SetSort(val sort: BookSourceDedupSort) : BookSourceDedupIntent
    data class SetShowIgnored(val show: Boolean) : BookSourceDedupIntent

    data class ToggleSelection(val sourceUrl: String) : BookSourceDedupIntent
    data class SelectGroup(val groupId: String) : BookSourceDedupIntent
    data object SelectFiltered : BookSourceDedupIntent
    data object SelectAll : BookSourceDedupIntent
    data object InvertSelection : BookSourceDedupIntent
    data object SelectRedundantKeepingRecommended : BookSourceDedupIntent
    data object ExitSelectionMode : BookSourceDedupIntent

    data class ToggleRetained(val sourceUrl: String) : BookSourceDedupIntent
    data class SetRetainedBatch(val sourceUrls: Set<String>, val retained: Boolean) : BookSourceDedupIntent
    data class ToggleGroupIgnored(val groupId: String) : BookSourceDedupIntent
    data class SetSelectedGroupsIgnored(val ignored: Boolean) : BookSourceDedupIntent

    data class SetEnabled(val sourceUrl: String, val enabled: Boolean) : BookSourceDedupIntent
    data class SetEnabledBatch(val sourceUrls: Set<String>, val enabled: Boolean) : BookSourceDedupIntent

    data class OpenCheck(val sourceUrls: Set<String>) : BookSourceDedupIntent
    data object CloseCheck : BookSourceDedupIntent
    data class SetCheckOptions(val options: BookSourceCheckOptionsUi) : BookSourceDedupIntent
    data class StartCheck(
        val sourceUrls: Set<String>,
        val keyword: String,
        val options: BookSourceCheckOptionsUi,
    ) : BookSourceDedupIntent
    data object CancelCheck : BookSourceDedupIntent

    data object InspectSources : BookSourceDedupIntent
    data object DismissInspect : BookSourceDedupIntent
    data object MatchBooks : BookSourceDedupIntent
    data object CancelMatching : BookSourceDedupIntent
    data class SelectBookTarget(val bookUrl: String, val targetUrl: String) : BookSourceDedupIntent
    data class SetCredentials(val decision: CredentialMigrationDecision) : BookSourceDedupIntent
    data class PrepareDelete(val sourceUrl: String) : BookSourceDedupIntent
    data class PrepareDeleteBatch(val sourceUrls: Set<String>) : BookSourceDedupIntent
    data object CancelDelete : BookSourceDedupIntent
    data class SelectDeleteTarget(val sourceUrl: String, val targetUrl: String) : BookSourceDedupIntent
    data class SelectDeleteTargetForAll(val targetUrl: String) : BookSourceDedupIntent
    data class SetDeleteCookieDecision(val decision: CookieMigrationDecision) : BookSourceDedupIntent
    data class SetDeleteOverwriteConflicts(val overwrite: Boolean) : BookSourceDedupIntent
    data class SetDeleteUnknownCache(val delete: Boolean) : BookSourceDedupIntent
    data object ConfirmDirectDelete : BookSourceDedupIntent
    data object ConfirmMigrateAndDelete : BookSourceDedupIntent
    data object RetryFailedDeletes : BookSourceDedupIntent
    data object DismissDeleteOutcomes : BookSourceDedupIntent
}

sealed interface BookSourceDedupEffect {
    data class ShowMessage(val message: String) : BookSourceDedupEffect
    data class StartCheck(
        val sourceUrls: Set<String>,
        val keyword: String,
        val settings: CheckSourceSettings,
    ) : BookSourceDedupEffect
    data object CancelCheck : BookSourceDedupEffect
    data object ResumeCheckQueue : BookSourceDedupEffect
}
