package io.legado.app.ui.config.backupConfig

import androidx.annotation.StringRes
import androidx.compose.runtime.Stable
import io.legado.app.domain.model.settings.BackupSettings
import io.legado.app.domain.model.RestoreMode
import io.legado.app.domain.model.RestorePreview
import io.legado.app.domain.model.BackupSensitiveCategory
import io.legado.app.help.storage.BackupRestoreProgress
import io.legado.app.domain.model.BackupRestoreResult
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf

@Stable
data class BackupConfigUiState(
    val settings: BackupSettings = BackupSettings(),
    val activeSheet: BackupConfigSheet? = null,
    val activeDialog: BackupConfigDialog? = null,
    val backupNames: ImmutableList<String> = persistentListOf(),
    val ignoreItems: ImmutableList<BackupIgnoreItem> = persistentListOf(),
    val backupIgnoreItems: ImmutableList<BackupIgnoreItem> = persistentListOf(),
    val dbIgnoreItems: ImmutableList<BackupIgnoreItem> = persistentListOf(),
    val backupDbIgnoreItems: ImmutableList<BackupIgnoreItem> = persistentListOf(),
    val sensitiveItems: ImmutableList<BackupSensitiveItem> = persistentListOf(),
    val lastResult: BackupRestoreResult? = null,
    val showBackupManifest: Boolean = false,
    val showRestoreDetails: Boolean = false,
    val showRestorePreview: Boolean = false,
)

@Stable
data class BackupIgnoreItem(
    val key: String,
    val title: String,
    val checked: Boolean,
)

enum class BackupConfigReportType {
    BACKUP,
    RESTORE,
}

enum class BackupConfigResultSource {
    LOCAL,
    WEBDAV,
}

@Stable
data class BackupSensitiveItem(
    val category: BackupSensitiveCategory,
    val title: String,
    val checked: Boolean,
)

sealed interface BackupConfigSheet {
    data object ChooseBackupPath : BackupConfigSheet
    data object ChooseBackupAndRun : BackupConfigSheet
    data object BackupOptions : BackupConfigSheet
    data object RestoreOptions : BackupConfigSheet
    data object RestoreFiles : BackupConfigSheet
    data object IgnoreRestoreItems : BackupConfigSheet
    data object IgnoreBackupItems : BackupConfigSheet
    data object SensitiveItems : BackupConfigSheet
    data object ImportOldData : BackupConfigSheet
}

sealed interface BackupConfigDialog {
    data class WebDavAuth(
        val account: String,
        val password: String,
        val passwordVisible: Boolean = false,
    ) : BackupConfigDialog

    data class ConfirmLocalRestoreFallback(
        @StringRes val reasonRes: Int,
    ) : BackupConfigDialog
    data class RestorePreview(
        val uri: String,
        val preview: io.legado.app.domain.model.RestorePreview,
        val mode: RestoreMode,
        val networkName: String? = null,
        val localPassword: String = "",
        val selectedCategories: Set<String> = emptySet(),
        val categoryModes: Map<String, RestoreMode> = emptyMap(),
    ) : BackupConfigDialog
    data class ConfirmClearRestore(
        val uri: String,
        val networkName: String? = null,
        val selectedCategories: Set<String> = emptySet(),
        val localPassword: String = "",
        val mode: RestoreMode = RestoreMode.CLEAR_THEN_RESTORE,
    ) : BackupConfigDialog
    data class Loading(
        @StringRes val titleRes: Int,
        val progress: BackupRestoreProgress? = null,
    ) : BackupConfigDialog
    data class ConfigIntegrityReport(
        val result: BackupRestoreResult,
        val message: String? = null,
        val type: BackupConfigReportType = BackupConfigReportType.BACKUP,
        val source: BackupConfigResultSource? = null,
        val sourceDetail: String? = null,
    ) : BackupConfigDialog
}

sealed interface BackupConfigIntent {
    data class SetWebDavUrl(val value: String) : BackupConfigIntent
    data class SetWebDavDir(val value: String) : BackupConfigIntent
    data class SetWebDavDeviceName(val value: String) : BackupConfigIntent
    data class SetSyncBookProgress(val value: Boolean) : BackupConfigIntent
    data class SetSyncBookProgressPlus(val value: Boolean) : BackupConfigIntent
    data class SetAutoCheckNewBackup(val value: Boolean) : BackupConfigIntent
    data class SetOnlyLatestBackup(val value: Boolean) : BackupConfigIntent
    data class SetBackupSyncMode(val value: String) : BackupConfigIntent
    data class OpenSheet(val sheet: BackupConfigSheet) : BackupConfigIntent
    data object DismissSheet : BackupConfigIntent
    data object OpenWebDavAuth : BackupConfigIntent
    data class EditWebDavAccount(val value: String) : BackupConfigIntent
    data class EditWebDavPassword(val value: String) : BackupConfigIntent
    data object TogglePasswordVisibility : BackupConfigIntent
    data object SaveWebDavAuth : BackupConfigIntent
    data object TestWebDav : BackupConfigIntent
    data object OpenIgnoreDialog : BackupConfigIntent
    data class ToggleIgnoreItem(val key: String, val value: Boolean) : BackupConfigIntent
    data object SaveIgnoreItems : BackupConfigIntent
    data object OpenBackupIgnoreDialog : BackupConfigIntent
    data class ToggleBackupIgnoreItem(val key: String, val value: Boolean) : BackupConfigIntent
    data object SaveBackupIgnoreItems : BackupConfigIntent
    data class ToggleDbIgnoreItem(val key: String, val value: Boolean) : BackupConfigIntent
    data object SaveDbIgnoreItems : BackupConfigIntent
    data class ToggleBackupDbIgnoreItem(val key: String, val value: Boolean) : BackupConfigIntent
    data object SaveBackupDbIgnoreItems : BackupConfigIntent
    data object OpenSensitiveItems : BackupConfigIntent
    data class ToggleSensitiveItem(val category: BackupSensitiveCategory, val value: Boolean) : BackupConfigIntent
    data object SaveSensitiveItems : BackupConfigIntent
    data object DismissDialog : BackupConfigIntent
    data object OpenBackupManifest : BackupConfigIntent
    data object CloseBackupManifest : BackupConfigIntent
    data object OpenRestoreDetails : BackupConfigIntent
    data object CloseRestoreDetails : BackupConfigIntent
    data object CloseRestorePreview : BackupConfigIntent
    data object SelectBackupDirectory : BackupConfigIntent
    data object SelectBackupAndRunDirectory : BackupConfigIntent
    data class BackupDirectorySelected(val path: String, val runBackup: Boolean) : BackupConfigIntent
    data object BackupDirectorySelectionCancelled : BackupConfigIntent
    data class RequestBackup(val mode: String) : BackupConfigIntent
    data class PerformBackup(val path: String, val mode: String) : BackupConfigIntent
    data class RequestLocalRestore(val mode: RestoreMode = RestoreMode.KEEP_APPLICATION) : BackupConfigIntent
    data class RestoreLocal(val uri: String) : BackupConfigIntent
    data class ConfirmRestorePreview(
        val uri: String,
        val selectedCategories: Set<String> = emptySet(),
        val categoryModes: Map<String, RestoreMode> = emptyMap(),
        val localPassword: String = "",
        val mode: RestoreMode = RestoreMode.KEEP_APPLICATION,
    ) : BackupConfigIntent
    data class ConfirmNetworkRestorePreview(
        val name: String,
        val selectedCategories: Set<String> = emptySet(),
        val categoryModes: Map<String, RestoreMode> = emptyMap(),
        val localPassword: String = "",
        val mode: RestoreMode = RestoreMode.KEEP_APPLICATION,
    ) : BackupConfigIntent
    data class RequestClearRestoreConfirmation(
        val uri: String,
        val networkName: String? = null,
        val selectedCategories: Set<String> = emptySet(),
        val localPassword: String = "",
        val mode: RestoreMode = RestoreMode.CLEAR_THEN_RESTORE,
    ) : BackupConfigIntent
    data class ConfirmClearRestore(
        val uri: String,
        val networkName: String? = null,
        val selectedCategories: Set<String> = emptySet(),
        val localPassword: String = "",
        val mode: RestoreMode = RestoreMode.CLEAR_THEN_RESTORE,
    ) : BackupConfigIntent
    data class ToggleRestorePreviewCategory(val category: String) : BackupConfigIntent
    data class SetAllRestorePreviewCategories(val selected: Boolean) : BackupConfigIntent
    data class SetAllRestorePreviewCategoryModes(val mode: RestoreMode) : BackupConfigIntent
    data class SetRestorePreviewCategoryMode(val category: String, val mode: RestoreMode) : BackupConfigIntent
    data class SetRestoreBackupPassword(val value: String) : BackupConfigIntent
    data class RequestNetworkRestore(val mode: RestoreMode = RestoreMode.KEEP_APPLICATION) : BackupConfigIntent
    data class RestoreNetwork(val name: String, val mode: RestoreMode = RestoreMode.KEEP_APPLICATION) : BackupConfigIntent
    data object ConfirmLocalRestoreFallback : BackupConfigIntent
    data object RequestImportOldData : BackupConfigIntent
    data object SelectOldDataFile : BackupConfigIntent
    data object SelectOldDataDirectory : BackupConfigIntent
}

enum class BackupConfigMessageSeverity {
    INFO,
    SUCCESS,
    ERROR,
}

sealed interface BackupConfigEffect {
    data object LaunchBackupDirectoryPicker : BackupConfigEffect
    data object LaunchBackupAndRunDirectoryPicker : BackupConfigEffect
    data object LaunchRestoreFilePicker : BackupConfigEffect
    data object LaunchImportOldDataFilePicker : BackupConfigEffect
    data object LaunchImportOldDataDirectoryPicker : BackupConfigEffect
    data object BackupDirectorySelectionCancelled : BackupConfigEffect
    data class RequestStoragePermission(val path: String, val mode: String) : BackupConfigEffect
    data class ShowMessage(
        @StringRes val messageRes: Int,
        val argument: String? = null,
        val severity: BackupConfigMessageSeverity = BackupConfigMessageSeverity.INFO,
    ) : BackupConfigEffect
}
