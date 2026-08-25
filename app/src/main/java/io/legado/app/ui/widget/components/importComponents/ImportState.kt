package io.legado.app.ui.widget.components.importComponents

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf

// 单个条目的状态包装
@Stable
data class ImportItemWrapper<T>(
    val data: T,// 具体的数据对象（替换规则、书源等）
    val oldData: T? = null,
    val isSelected: Boolean = true,
    val isSelectable: Boolean = true,
    val canKeepBoth: Boolean = true,
    val status: ImportStatus = ImportStatus.New, // 用于UI显示颜色
    val conflictReason: ImportConflictReason? = null,
    val normalizedUrl: String? = null,
    val host: String? = null,
    /** 弱重复提示；不会单独改变书源身份或最终写入决策。 */
    val searchUrlHint: String? = null,
    val decision: ImportDecision? = null,
    val localMetadata: ImportLocalMetadata? = null,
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

// 导入状态枚举
enum class ImportStatus {
    New,      // 新增 绿
    Update,   // 更新 黄
    Existing, // 已有 灰
    RawSourceKeyConflict,
    NormalizedConflict,
    HostConflict,
    InternalDuplicate,
    InvalidUrl,
    InvalidPattern,
    MissingSourceKey,
    IncompleteImport,
    IncompleteLocal,
    Error     // 错误 红
}

// 整个导入流程的 UI State
sealed interface BaseImportUiState<out T> {
    data object Idle : BaseImportUiState<Nothing>
    data class Loading(val message: String? = null) : BaseImportUiState<Nothing>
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
        val isAddGroup: Boolean = false
    ) : BaseImportUiState<T>
}
