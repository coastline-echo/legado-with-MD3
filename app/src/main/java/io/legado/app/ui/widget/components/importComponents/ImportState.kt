package io.legado.app.ui.widget.components.importComponents

import io.legado.app.domain.usecase.BookSourceImportDecision
import io.legado.app.domain.usecase.BookSourceImportDuplicateRef
import io.legado.app.domain.usecase.BookSourceLocalReferenceSummary
import java.util.UUID

/** 单个导入条目的状态包装；扩展字段全部带默认值，保持其他模块调用兼容。 */
data class ImportItemWrapper<T>(
    val data: T,
    val oldData: T? = null,
    val isSelected: Boolean = true,
    val status: ImportStatus = ImportStatus.New,
    // 每次导入生成的条目唯一 id；批量导入可能出现完全相同的条目，
    // Lazy item key 不能用 data.hashCode()，否则重复条目会崩溃
    val entryId: String = UUID.randomUUID().toString(),
    val isSelectable: Boolean = true,
    val canKeepBoth: Boolean = true,
    val decision: BookSourceImportDecision? = null,
    val normalizedUrl: String? = null,
    val host: String? = null,
    val searchUrlHint: String? = null,
    val localReference: BookSourceLocalReferenceSummary? = null,
    val duplicateGroupKey: String? = null,
    val displayGroupIndex: Int = 0,
    val duplicatePeers: List<BookSourceImportDuplicateRef> = emptyList(),
    val valueScore: Int = 0,
    val originalIndex: Int = 0,
)

/** 导入状态枚举；保留通用四态并扩展书源冲突与校验分级。 */
enum class ImportStatus {
    New,
    Update,
    Existing,
    Error,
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

/** 整个导入流程的 UI 状态。 */
sealed interface BaseImportUiState<out T> {
    data object Idle : BaseImportUiState<Nothing>
    data object Loading : BaseImportUiState<Nothing>
    data class Error(val msg: String) : BaseImportUiState<Nothing>
    data class Success<T>(
        val source: String,
        val items: List<ImportItemWrapper<T>>,
        val version: Int = 0,
        // 导入配置项
        val keepOriginalName: Boolean = false,
        val keepOriginalGroup: Boolean = false,
        val keepOriginalEnable: Boolean = false,
        val customGroup: String? = null,
        val isAddGroup: Boolean = false,
        val internalDuplicateCount: Int = 0,
    ) : BaseImportUiState<T>
}
