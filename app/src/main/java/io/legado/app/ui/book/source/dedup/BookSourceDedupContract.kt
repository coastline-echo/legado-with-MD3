package io.legado.app.ui.book.source.dedup

import androidx.compose.runtime.Stable
import io.legado.app.domain.usecase.BookSourceMatchType
import io.legado.app.ui.book.source.manage.BookSourceCheckOptionsUi
import io.legado.app.ui.book.source.manage.BookSourceDeletePreviewUi
import io.legado.app.ui.book.source.manage.BookSourceDedupGroupUi
import io.legado.app.ui.book.source.manage.BookSourceDedupSourceUi
import io.legado.app.domain.usecase.UnknownCacheMigrationDecision
import io.legado.app.domain.usecase.FileCacheMigrationDecision
import io.legado.app.ui.widget.components.list.ListUiState
import androidx.compose.runtime.Immutable
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.ImmutableMap
import kotlinx.collections.immutable.ImmutableSet
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.persistentMapOf
import kotlinx.collections.immutable.persistentSetOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.collections.immutable.toImmutableSet

enum class BookSourceDedupSort {
    DuplicateCount,
    ReferencedBooks,
    Score,
    Name,
}

/** 由匹配类型和稳定排序后的地址生成跨扫描保持不变的组标识。 */
fun stableCandidateGroupId(type: BookSourceMatchType, sourceUrls: Collection<String>): String =
    type.name + ":" + sourceUrls.sorted().joinToString("|")

@Stable
data class BookSourceDedupUiState(
    val groups: ImmutableList<BookSourceDedupGroupUi> = persistentListOf(),
    val scanning: Boolean = false,
    val searchQuery: String = "",
    val searchVisible: Boolean = false,
    val resultsStale: Boolean = false,
    val filter: BookSourceMatchType? = null,
    val sort: BookSourceDedupSort = BookSourceDedupSort.DuplicateCount,
    val checkProgress: String? = null,
    val checkOptions: BookSourceCheckOptionsUi = BookSourceCheckOptionsUi(),
    val checkSourceUrls: ImmutableSet<String>? = null,
    val selectionMode: Boolean = false,
    val selectedSourceUrls: ImmutableSet<String> = kotlinx.collections.immutable.persistentSetOf(),
    val deletePreview: BookSourceDeletePreviewUi? = null,
    val migrationResults: ImmutableList<BookSourceMigrationResultUi> = persistentListOf(),
    val confirmedUnknownCacheSourceUrls: ImmutableSet<String> = persistentSetOf(),
    val deletedUnknownCacheSourceUrls: ImmutableSet<String> = persistentSetOf(),
    val unknownCacheDecisionsBySource: ImmutableMap<String, ImmutableMap<String, UnknownCacheMigrationDecision>> = persistentMapOf(),
    val unknownFileCacheDecisionsBySource: ImmutableMap<String, ImmutableMap<String, FileCacheMigrationDecision>> = persistentMapOf(),
    val confirmedCookieSourceUrls: ImmutableSet<String> = persistentSetOf(),
    val copyCookieSourceUrls: ImmutableSet<String> = persistentSetOf(),
    val deleteCookieSourceUrls: ImmutableSet<String> = persistentSetOf(),
    val confirmedSharedCookieDeleteSourceUrls: ImmutableSet<String> = persistentSetOf(),
    val confirmedTargetDataKeysBySource: ImmutableMap<String, ImmutableSet<String>> = persistentMapOf(),
    val overwriteTargetDataKeysBySource: ImmutableMap<String, ImmutableSet<String>> = persistentMapOf(),
    val keepBothTargetDataKeysBySource: ImmutableMap<String, ImmutableSet<String>> = persistentMapOf(),
    val skipTargetDataKeysBySource: ImmutableMap<String, ImmutableSet<String>> = persistentMapOf(),
) : ListUiState<BookSourceDedupSourceUi> {
    // 与 RuleListScaffold 使用相同的列表和选择契约；即使本页按候选分组渲染，选择操作仍只有一个状态源。
    override val items: ImmutableList<BookSourceDedupSourceUi>
        get() = groups.flatMap { it.sources }.toImmutableList()
    override val selectedIds: ImmutableSet<String>
        get() = selectedSourceUrls
    override val searchKey: String
        get() = searchQuery
    override val isSearch: Boolean
        get() = searchVisible || searchQuery.isNotBlank()
    override val isLoading: Boolean
        get() = scanning
}

@Immutable
data class BookSourceMigrationResultUi(
    val sourceUrl: String,
    val targetUrl: String?,
    val succeeded: Boolean,
    val failureReason: String? = null,
    val conflictKeys: ImmutableList<String> = persistentListOf(),
)

internal fun filterBookSourceDedupGroups(
    groups: ImmutableList<BookSourceDedupGroupUi>,
    filter: BookSourceMatchType?,
    query: String,
): ImmutableList<BookSourceDedupGroupUi> {
    val normalizedQuery = query.trim()
    return groups.mapNotNull { group ->
        if (filter != null && group.matchType != filter) return@mapNotNull null
        val sources = group.sources.filter { source ->
            normalizedQuery.isBlank() || source.name.contains(normalizedQuery, ignoreCase = true) ||
                source.sourceUrl.contains(normalizedQuery, ignoreCase = true)
        }
        sources.takeIf { it.size > if (normalizedQuery.isBlank()) 1 else 0 }
            ?.let { group.copy(sources = it.toImmutableList()) }
    }.toImmutableList()
}

internal fun visibleBookSourceDedupUrls(
    groups: ImmutableList<BookSourceDedupGroupUi>,
    filter: BookSourceMatchType?,
    query: String,
): ImmutableSet<String> = filterBookSourceDedupGroups(groups, filter, query)
    .flatMap { it.sources }
    .map { it.sourceUrl }
    .toImmutableSet()

internal fun invertBookSourceDedupSelection(
    visibleSourceUrls: ImmutableSet<String>,
    selectedSourceUrls: ImmutableSet<String>,
): ImmutableSet<String> = (visibleSourceUrls - selectedSourceUrls).toImmutableSet()

internal fun selectVisibleBookSourceDedupUrls(
    visibleSourceUrls: ImmutableSet<String>,
    selectedSourceUrls: ImmutableSet<String>,
): ImmutableSet<String> = (selectedSourceUrls + visibleSourceUrls).toImmutableSet()

internal fun sortBookSourceDedupGroups(
    groups: ImmutableList<BookSourceDedupGroupUi>,
    sort: BookSourceDedupSort,
): ImmutableList<BookSourceDedupGroupUi> = groups
    .map { group ->
        group.copy(
            sources = when (sort) {
                BookSourceDedupSort.ReferencedBooks -> group.sources.sortedWith(
                    compareByDescending<BookSourceDedupSourceUi> { it.referencedBookCount }
                        .thenByDescending { it.score }
                        .thenBy { it.sourceUrl }
                )
                BookSourceDedupSort.Score -> group.sources.sortedWith(
                    compareByDescending<BookSourceDedupSourceUi> { it.score }
                        .thenBy { it.sourceUrl }
                )
                BookSourceDedupSort.Name -> group.sources.sortedWith(
                    compareBy<BookSourceDedupSourceUi> { it.name }
                        .thenBy { it.sourceUrl }
                )
                BookSourceDedupSort.DuplicateCount -> group.sources.sortedWith(
                    compareByDescending<BookSourceDedupSourceUi> { it.score }
                        .thenBy { it.name }
                        .thenBy { it.sourceUrl }
                )
            }.toImmutableList()
        )
    }
    .sortedWith(
        when (sort) {
            BookSourceDedupSort.DuplicateCount -> compareByDescending<BookSourceDedupGroupUi> { it.sources.size }
            BookSourceDedupSort.ReferencedBooks -> compareByDescending<BookSourceDedupGroupUi> {
                it.sources.sumOf(BookSourceDedupSourceUi::referencedBookCount)
            }
            BookSourceDedupSort.Score -> compareByDescending<BookSourceDedupGroupUi> {
                it.sources.maxOfOrNull(BookSourceDedupSourceUi::score) ?: 0
            }
            BookSourceDedupSort.Name -> compareBy { it.sources.firstOrNull()?.name.orEmpty() }
        }
    ).toImmutableList()

sealed interface BookSourceDedupIntent {
    data object Scan : BookSourceDedupIntent
    data object StopScan : BookSourceDedupIntent
    data class SetSearchQuery(val query: String) : BookSourceDedupIntent
    data object ToggleSearch : BookSourceDedupIntent
    data object MarkResultsStale : BookSourceDedupIntent
    data class SetFilter(val matchType: BookSourceMatchType?) : BookSourceDedupIntent
    data class SetSort(val sort: BookSourceDedupSort) : BookSourceDedupIntent
    data class StartCheck(val sourceUrls: ImmutableSet<String>, val keyword: String, val options: BookSourceCheckOptionsUi) : BookSourceDedupIntent
    data class OpenCheck(val sourceUrls: ImmutableSet<String>) : BookSourceDedupIntent
    data object ToggleSelectionMode : BookSourceDedupIntent
    data class SetSelection(val sourceUrls: ImmutableSet<String>) : BookSourceDedupIntent
    data class ToggleSelection(val sourceUrl: String) : BookSourceDedupIntent
    data object SelectVisible : BookSourceDedupIntent
    data class SetCheckOptions(val options: BookSourceCheckOptionsUi) : BookSourceDedupIntent
    data object CancelCheck : BookSourceDedupIntent
    data object CloseCheck : BookSourceDedupIntent
    data class SetEnabled(val sourceUrl: String, val enabled: Boolean) : BookSourceDedupIntent
    data class SetEnabledBatch(val sourceUrls: ImmutableSet<String>, val enabled: Boolean) : BookSourceDedupIntent
    data class ToggleRetained(val sourceUrl: String) : BookSourceDedupIntent
    data class SetRetainedBatch(val sourceUrls: ImmutableSet<String>, val retained: Boolean) : BookSourceDedupIntent
    data class ToggleIgnored(val sourceUrl: String) : BookSourceDedupIntent
    data class SetIgnoredBatch(val sourceUrls: ImmutableSet<String>, val ignored: Boolean) : BookSourceDedupIntent
    data class PrepareDelete(val sourceUrl: String) : BookSourceDedupIntent
    data class PrepareDeleteBatch(val sourceUrls: ImmutableSet<String>) : BookSourceDedupIntent
    data object CancelDelete : BookSourceDedupIntent
    data object ConfirmDirectDelete : BookSourceDedupIntent
    data object ConfirmKeepUnknownCache : BookSourceDedupIntent
    data object ConfirmDeleteUnknownCache : BookSourceDedupIntent
    data class SetUnknownCacheDecision(val sourceUrl: String, val key: String, val decision: UnknownCacheMigrationDecision) : BookSourceDedupIntent
    data class SetUnknownFileCacheDecision(val sourceUrl: String, val path: String, val decision: FileCacheMigrationDecision) : BookSourceDedupIntent
    data object ConfirmKeepCookie : BookSourceDedupIntent
    data object ConfirmCopyCookie : BookSourceDedupIntent
    data object ConfirmDeleteCookie : BookSourceDedupIntent
    data object ConfirmChangeSourceDelete : BookSourceDedupIntent
    data class RetryMigration(val sourceUrl: String) : BookSourceDedupIntent
    data class RetryMigrationKeepTargetData(val sourceUrl: String) : BookSourceDedupIntent
    data class ConfirmKeepTargetDataKey(val sourceUrl: String, val key: String) : BookSourceDedupIntent
    data class ConfirmUseSourceDataKey(val sourceUrl: String, val key: String) : BookSourceDedupIntent
    data class ConfirmKeepBothSourceDataKey(val sourceUrl: String, val key: String) : BookSourceDedupIntent
    data class ConfirmSkipSourceDataKey(val sourceUrl: String, val key: String) : BookSourceDedupIntent
    data object DismissMigrationResults : BookSourceDedupIntent
    data class SelectDeleteTarget(val sourceUrl: String) : BookSourceDedupIntent
    data class SelectDeleteTargetForSource(val sourceUrl: String, val targetUrl: String) : BookSourceDedupIntent
}

sealed interface BookSourceDedupEffect {
    data class ShowMessage(val message: String) : BookSourceDedupEffect
    data class StartCheck(val sourceUrls: ImmutableSet<String>, val keyword: String) : BookSourceDedupEffect
    data object CancelCheck : BookSourceDedupEffect
}
