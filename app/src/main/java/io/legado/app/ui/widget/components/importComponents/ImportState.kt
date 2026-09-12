package io.legado.app.ui.widget.components.importComponents

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.ImmutableMap
import kotlinx.collections.immutable.persistentMapOf
import kotlinx.collections.immutable.persistentListOf

/** 导入预览中的单条记录，集中保存判重结果、选择状态和冲突处理决策。 */
@Stable
data class ImportItemWrapper<T>(
    val data: T,// 具体的数据对象（替换规则、书源等）
    val oldData: T? = null,
    /** 本地冲突候选的原始标识，避免规范化索引丢失其他书源。 */
    val localCandidateKeys: ImmutableList<String> = persistentListOf(),
    val isSelected: Boolean = true,
    val isSelectable: Boolean = true,
    val canKeepBoth: Boolean = true,
    val status: ImportStatus = ImportStatus.New, // 用于UI显示颜色
    val conflictReason: ImportConflictReason? = null,
    val normalizedUrl: String? = null,
    val host: String? = null,
    /** 弱重复提示；不会单独改变书源身份或最终写入决策。 */
    val searchUrlHint: String? = null,
    val matchedSearchUrls: ImmutableList<String> = persistentListOf(),
    val decision: ImportDecision? = null,
    val localMetadata: ImportLocalMetadata? = null,
    /** 每个本地冲突候选的引用和数据状态。 */
    val localCandidateMetadata: ImmutableMap<String, ImportLocalMetadata> = persistentMapOf(),
    /** 导入文件中与当前条目使用相同地址的其他条目。 */
    val duplicateItems: ImmutableList<ImportDuplicateItem> = persistentListOf(),
    /** 导入文件内用于连续展示的书源身份。 */
    val duplicateGroupKey: String? = null,
    /** 仅用于按名称、地址和搜索入口的关联关系连续展示。 */
    val displayGroupKey: String? = null,
    /** 仅用于同组排序，不代表验证结果。 */
    val valueScore: Int = 0,
    val originalIndex: Int = 0,
)

@Immutable
data class ImportDuplicateItem(
    val index: Int,
    val name: String,
    val url: String,
)

@Immutable
data class ImportLocalMetadata(
    val bookReferenceCount: Int = 0,
    val hasCookie: Boolean = false,
    val hasVariablesOrCache: Boolean = false,
)

enum class ImportDecision {
    KeepLocal,
    UseImport,
    KeepBoth,
    Skip,
}

enum class ImportConflictReason {
    RawSourceKey,
    MissingSourceKey,
    NormalizedUrl,
    SameHost,
    InternalDuplicate,
    InvalidUrl,
    InvalidPattern,
    IncompleteImport,
    IncompleteLocal,
    ExistingUrl,
}

enum class ImportStatus {
    New, // 新书源：主题主色；GR主题下为绿色
    Update, // 导入项有更新：黄色
    Existing, // 本地已有且无更新：灰色
    RawSourceKeyConflict, // 原始书源地址相同：错误 红色
    NormalizedConflict, // 导入身份规范化后可能相同：信息提示 蓝色
    HostConflict, // 域名相同但地址不同：辅助提示 灰色
    InternalDuplicate, // 导入文件内重复：黄色
    InvalidUrl, // 地址无效：红色
    InvalidPattern, // 地址格式错误：红色
    MissingSourceKey, // 缺少书源标识：红色
    IncompleteImport, // 导入规则较少：灰色变体
    IncompleteLocal, // 本地规则较少：灰色变体
}

enum class ImportStatusTone {
    Primary,
    Warning,
    Info,
    Muted,
    Secondary,
    Error,
}

fun ImportStatus.tone(): ImportStatusTone = when (this) {
    ImportStatus.New -> ImportStatusTone.Primary
    ImportStatus.Update -> ImportStatusTone.Warning
    ImportStatus.RawSourceKeyConflict -> ImportStatusTone.Error
    ImportStatus.NormalizedConflict -> ImportStatusTone.Info
    ImportStatus.HostConflict -> ImportStatusTone.Secondary
    ImportStatus.IncompleteImport,
    ImportStatus.IncompleteLocal -> ImportStatusTone.Secondary
    ImportStatus.Existing -> ImportStatusTone.Info
    ImportStatus.InternalDuplicate -> ImportStatusTone.Warning
    ImportStatus.InvalidUrl,
    ImportStatus.InvalidPattern,
    ImportStatus.MissingSourceKey -> ImportStatusTone.Error
}

/** 整个批量导入流程的 UI 状态；Success 中的 items 是唯一选择状态源。 */
sealed interface BaseImportUiState<out T> {
    data object Idle : BaseImportUiState<Nothing>
    data class Loading(
        val message: String? = null,
        val stage: String? = null,
        val current: Int = 0,
        val total: Int = 0,
    ) : BaseImportUiState<Nothing>
    data class Error(val msg: String) : BaseImportUiState<Nothing>
    @Stable
    data class Success<T>(
        val source: String,
        val items: ImmutableList<ImportItemWrapper<T>>,
        val version: Int = 0,
        // 导入配置项
        val keepOriginalName: Boolean = false,
        val keepOriginalGroup: Boolean = false,
        val keepOriginalEnable: Boolean = false,
        val customGroup: String? = null,
        val isAddGroup: Boolean = false,
        /** 文件内重复项数量（重复项在主列表中折叠后仍用于汇总统计）。 */
        val internalDuplicateCount: Int = 0,
    ) : BaseImportUiState<T>
}
