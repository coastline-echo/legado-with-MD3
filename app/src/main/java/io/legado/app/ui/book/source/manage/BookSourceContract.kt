package io.legado.app.ui.book.source.manage

import android.net.Uri
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable
import io.legado.app.data.entities.BookSource
import io.legado.app.domain.gateway.CheckSourceSettings
import io.legado.app.domain.usecase.BookSourceImportDecision
import io.legado.app.domain.usecase.BookSourceImportItemStatus
import io.legado.app.domain.usecase.BookSourceLocalReferenceSummary
import io.legado.app.ui.widget.components.list.InteractionState
import io.legado.app.ui.widget.components.list.ListUiState
import io.legado.app.ui.widget.components.list.SelectableItem
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.ImmutableSet
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.persistentSetOf

@Immutable
data class BookSourceItemUi(
    override val id: String,
    val domain: String,
    val name: String,
    val group: String?,
    val enabled: Boolean,
    val enabledExplore: Boolean,
    val hasLoginUrl: Boolean,
    val hasExploreUrl: Boolean,
    val checkMessage: String? = null,
    val customOrder: Int,
) : SelectableItem<String>

@Immutable
data class BookSourceCheckOptionsUi(
    val timeoutSeconds: Long = CheckSourceSettings.DEFAULT_TIMEOUT_MILLIS / 1000,
    val threadCount: Int = CheckSourceSettings.DEFAULT_THREAD_COUNT,
    val writeSourceComment: Boolean = true,
    val quickMode: Boolean = false,
    val checkDomain: Boolean = false,
    val checkSearch: Boolean = true,
    val checkDiscovery: Boolean = true,
    val checkInfo: Boolean = true,
    val checkCategory: Boolean = true,
    val checkContent: Boolean = true,
)

/** 实体只在导入会话内使用，UI 仅读取快照。相同 URL 的不同版本不能用实体 equals 比较。 */
@Stable
class BookSourceImportSnapshot internal constructor(private val source: BookSource) {
    val bookSourceUrl = source.bookSourceUrl
    val bookSourceName = source.bookSourceName
    val bookSourceGroup = source.bookSourceGroup
    val bookSourceType = source.bookSourceType
    val enabled = source.enabled
    val enabledExplore = source.enabledExplore
    val customOrder = source.customOrder
    val hasSearch = source.ruleSearch != null
    val hasExplore = source.ruleExplore != null
    val hasInfo = source.ruleBookInfo != null
    val hasToc = source.ruleToc != null
    val hasContent = source.ruleContent != null
    val hasLogin = !source.loginUrl.isNullOrBlank()

    internal fun copySource() = source.copy()
    internal fun represents(candidate: BookSource) = source === candidate
}

/** 书源专属批量导入条目 UI 状态（从通用 ImportState 彻底剥离）。 */
@Stable
data class BookSourceImportItemUi(
    val data: BookSourceImportSnapshot,
    val oldData: BookSourceImportSnapshot? = null,
    val isSelected: Boolean = true,
    val status: BookSourceImportItemStatus = BookSourceImportItemStatus.New,
    val underlyingLocalStatus: BookSourceImportItemStatus? = null,
    val isSelectable: Boolean = true,
    val canKeepBoth: Boolean = false,
    val decision: BookSourceImportDecision = BookSourceImportDecision.UseImport,
    val normalizedUrl: String? = null,
    val host: String? = null,
    val searchUrlHint: String? = null,
    val localReference: BookSourceLocalReferenceSummary? = null,
    val duplicateGroupKey: String? = null,
    /** 同一地址（忽略标注 fragment）的弱关联键；仅用于展示分组，不改变状态与决策。 */
    val siteGroupKey: String? = null,
    val displayGroupIndex: Int = 0,
    val duplicateCount: Int = 0,
    val valueScore: Int = 0,
    val originalIndex: Int = 0,
) {
    val entryId: String get() = "row:$originalIndex"
    val effectiveLocalStatus: BookSourceImportItemStatus
        get() = underlyingLocalStatus ?: status
}

/** 书源导入加载阶段，用于在大文件解析和冲突分析期间提供明确的进度提示。 */
enum class BookSourceImportLoadingStage {
    Parsing,
    Analyzing,
}

@Stable
class BookSourceImportEditor internal constructor(val originalIndex: Int, source: BookSource) {
    internal val draft = io.legado.app.ui.widget.components.importComponents.ImportJsonDraft(source)
}

/** 书源专属批量导入流转状态。 */
@Stable
sealed interface BookSourceImportUiState {
    data object Idle : BookSourceImportUiState
    data object Finished : BookSourceImportUiState
    data class Loading(
        val stage: BookSourceImportLoadingStage = BookSourceImportLoadingStage.Parsing,
    ) : BookSourceImportUiState
    data class Error(val msg: String) : BookSourceImportUiState
    data class Success(
        val source: String,
        val items: ImmutableList<BookSourceImportItemUi>,
        val version: Int = 0,
        val reanalyzing: Boolean = false,
        val saving: Boolean = false,
        val sessionId: Long = 0L,
        val editor: BookSourceImportEditor? = null,
        val keepOriginalName: Boolean = false,
        val keepOriginalGroup: Boolean = false,
        val keepOriginalEnable: Boolean = false,
        val customGroup: String? = null,
        val isAddGroup: Boolean = false,
        val inlineError: String? = null,
    ) : BookSourceImportUiState
}

@Stable
data class BookSourceUiState(
    override val items: ImmutableList<BookSourceItemUi> = persistentListOf(),
    override val selectedIds: ImmutableSet<String> = persistentSetOf(),
    override val searchKey: String = "",
    val groupFilterName: String? = null,
    val activeFilter: String? = null,
    val groups: ImmutableList<String> = persistentListOf(),
    val sort: BookSourceSort = BookSourceSort.Default,
    val sortAscending: Boolean = true,
    val groupByDomain: Boolean = false,
    val importState: BookSourceImportUiState = BookSourceImportUiState.Idle,
    val checkProgress: String? = null,
    val checkOptions: BookSourceCheckOptionsUi = BookSourceCheckOptionsUi(),
    val pendingCheckQueue: Boolean = false,
    val interaction: InteractionState = InteractionState(isLoading = true),
    val deleting: Boolean = false,
) : ListUiState<BookSourceItemUi> {
    override val isSearch get() = interaction.isSearchMode
    override val isLoading get() = interaction.isLoading
}

sealed interface BookSourceIntent {
    data class SetSearchMode(val enabled: Boolean) : BookSourceIntent
    data class SetSearchQuery(val query: String) : BookSourceIntent
    data class SetSelection(val ids: Set<String>) : BookSourceIntent
    data class ToggleSelection(val id: String) : BookSourceIntent
    data class SetFilter(val filter: String?) : BookSourceIntent
    data class SetSort(val sort: BookSourceSort) : BookSourceIntent
    data object ToggleSortDirection : BookSourceIntent
    data object ToggleGroupByDomain : BookSourceIntent
    data class SetEnabled(val id: String, val enabled: Boolean) : BookSourceIntent
    data class SetEnabledForSelection(val ids: Set<String>, val enabled: Boolean) : BookSourceIntent
    data class SetExploreEnabled(val ids: Set<String>, val enabled: Boolean) : BookSourceIntent
    data class Delete(val ids: Set<String>) : BookSourceIntent
    data class MoveToEdge(val ids: Set<String>, val toTop: Boolean) : BookSourceIntent
    data class MoveItem(val from: Int, val to: Int) : BookSourceIntent
    data object SaveSortOrder : BookSourceIntent
    data class CommitSortOrder(
        val ids: List<String>,
        val ascending: Boolean,
    ) : BookSourceIntent

    data class AddToGroup(val ids: Set<String>, val group: String) : BookSourceIntent
    data class RemoveFromGroup(val ids: Set<String>, val group: String) : BookSourceIntent
    data class UpdateGroup(val old: String, val new: String) : BookSourceIntent
    data class DeleteGroup(val group: String) : BookSourceIntent
    data class DeleteGroups(val groups: List<String>) : BookSourceIntent
    data class CheckSelectedInterval(val ids: Set<String>) : BookSourceIntent
    data class StartCheck(
        val ids: Set<String>,
        val keyword: String,
        val options: BookSourceCheckOptionsUi,
    ) : BookSourceIntent

    data class UpdateCheckOptions(val options: BookSourceCheckOptionsUi) : BookSourceIntent
    data object CancelCheck : BookSourceIntent
    data object ResumeCheckQueue : BookSourceIntent
    data object DiscardCheckQueue : BookSourceIntent
    /**
     * 导入书源。[input] 支持三种形态：书源 JSON 文本、在线地址（http/https）、
     * 本地文件 URI（content://、file://）。
     */
    data class Import(val input: String, val external: Boolean = false) : BookSourceIntent
    data class EditImportItem(val originalIndex: Int) : BookSourceIntent
    data object DiscardImportEdit : BookSourceIntent
    data class Export(val uri: Uri, val ids: Set<String>) : BookSourceIntent
    data class Upload(val ids: Set<String>) : BookSourceIntent
    data class ToggleImportItem(val index: Int) : BookSourceIntent
    data class ToggleImportAll(
        val selected: Boolean,
        val filter: BookSourceImportStatusFilter,
        val query: String,
    ) : BookSourceIntent
    data class SetImportDecision(val index: Int, val decision: BookSourceImportDecision) : BookSourceIntent
    data class SetImportDecisionForAll(val decision: BookSourceImportDecision) : BookSourceIntent
    data class UpdateImportItem(val index: Int, val source: BookSource) : BookSourceIntent
    data class SelectImportStatus(val status: BookSourceImportItemStatus) : BookSourceIntent
    data class SetImportKeepName(val enabled: Boolean) : BookSourceIntent
    data class SetImportKeepGroup(val enabled: Boolean) : BookSourceIntent
    data class SetImportKeepEnable(val enabled: Boolean) : BookSourceIntent
    data class SetImportCustomGroup(val group: String?, val add: Boolean) : BookSourceIntent
    data object CancelImport : BookSourceIntent
    data object SaveImportedSources : BookSourceIntent
}

sealed interface BookSourceEffect {
    data class StartCheck(
        val ids: Set<String>,
        val keyword: String,
        val settings: CheckSourceSettings,
    ) : BookSourceEffect

    data object CancelCheck : BookSourceEffect
    data object ResumeCheckQueue : BookSourceEffect

    data class ShowSnackbar(
        val message: String,
        val actionLabel: String? = null,
        val url: String? = null,
    ) : BookSourceEffect
}
