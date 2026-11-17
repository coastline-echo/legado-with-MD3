package io.legado.app.ui.config.backupConfig

import android.net.Uri
import java.net.ConnectException
import java.net.MalformedURLException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.legado.app.R
import io.legado.app.domain.gateway.BackupSettingsGateway
import io.legado.app.domain.model.settings.BackupSettings
import io.legado.app.domain.usecase.BackupRestoreUseCase
import io.legado.app.domain.usecase.WebDavBackupUseCase
import io.legado.app.domain.model.RestoreMode
import io.legado.app.domain.model.BackupSensitiveCategory
import io.legado.app.help.storage.BackupRestoreProgressBus
import io.legado.app.help.storage.BackupRestoreResultBus
import io.legado.app.domain.model.BackupRestoreResult
import io.legado.app.domain.model.BackupRestoreOutcome
import io.legado.app.utils.isContentScheme
import kotlinx.collections.immutable.toImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withContext

class BackupConfigViewModel(
    private val settingsGateway: BackupSettingsGateway,
    private val webDavBackupUseCase: WebDavBackupUseCase,
    private val backupRestoreUseCase: BackupRestoreUseCase,
) : ViewModel() {
    private val _uiState = MutableStateFlow(
        BackupConfigUiState(
            settings = settingsGateway.currentSettings,
            activeSheet = io.legado.app.help.config.LocalConfig.backupSensitiveNoticeShown
                .takeIf { it == false }
                ?.let { BackupConfigSheet.SensitiveItems },
            ignoreItems = persistentListOf(),
            backupIgnoreItems = persistentListOf(),
            dbIgnoreItems = persistentListOf(),
            backupDbIgnoreItems = persistentListOf(),
            sensitiveItems = persistentListOf(),
        )
    )
    val uiState = _uiState.asStateFlow()

    private val _effects = MutableSharedFlow<BackupConfigEffect>(extraBufferCapacity = 16)
    val effects = _effects.asSharedFlow()

    /** 当前页面正在等待的备份/恢复操作；拒绝其他操作的进度污染 Loading。 */
    private var activeOperationId: String? = null

    /** 选择目录后立即执行时，保留用户最初选择的备份目标。 */
    private var pendingPathBackupMode: String = "local"

    init {
        viewModelScope.launch {
            settingsGateway.settings.collect { settings ->
                _uiState.update { it.copy(settings = settings) }
            }
        }
        // 恢复与备份共用进度总线；不能等到发起过备份后才开始监听。
        viewModelScope.launch {
            BackupRestoreProgressBus.events.collect { progress ->
                val operationId = progress.operationId.takeIf { it.isNotBlank() }
                if (operationId != null) {
                    val current = activeOperationId
                    if (current == null) {
                        activeOperationId = operationId
                    } else if (current != operationId) {
                        return@collect
                    }
                }
                _uiState.update { state ->
                    val loading = state.activeDialog as? BackupConfigDialog.Loading
                        ?: return@update state
                    state.copy(activeDialog = loading.copy(progress = progress))
                }
            }
        }
        viewModelScope.launch {
            BackupRestoreResultBus.events.collect { result ->
                _uiState.update { it.copy(lastResult = result) }
            }
        }
        // 异步加载忽略配置和敏感选择，避免阻塞 UI 线程
        viewModelScope.launch(Dispatchers.IO) {
            _uiState.update { it.copy(
                ignoreItems = loadIgnoreItems(),
                backupIgnoreItems = loadBackupIgnoreItems(),
                dbIgnoreItems = loadDbIgnoreItems(),
                backupDbIgnoreItems = loadBackupDbIgnoreItems(),
                sensitiveItems = loadSensitiveItems(),
            ) }
        }
    }

    fun onIntent(intent: BackupConfigIntent) {
        when (intent) {
            is BackupConfigIntent.SetWebDavUrl -> update { it.copy(webDavUrl = intent.value) }
            is BackupConfigIntent.SetWebDavDir -> update { it.copy(webDavDir = intent.value) }
            is BackupConfigIntent.SetWebDavDeviceName ->
                update { it.copy(webDavDeviceName = intent.value) }
            is BackupConfigIntent.SetSyncBookProgress -> setSyncBookProgress(intent.value)
            is BackupConfigIntent.SetSyncBookProgressPlus ->
                update { it.copy(syncBookProgressPlus = intent.value) }
            is BackupConfigIntent.SetAutoCheckNewBackup ->
                update { it.copy(autoCheckNewBackup = intent.value) }
            is BackupConfigIntent.SetOnlyLatestBackup ->
                update { it.copy(onlyLatestBackup = intent.value) }
            is BackupConfigIntent.SetBackupSyncMode ->
                update { it.copy(backupSyncMode = intent.value) }
            is BackupConfigIntent.OpenSheet -> _uiState.update { it.copy(activeSheet = intent.sheet) }
            BackupConfigIntent.DismissSheet -> _uiState.update { it.copy(activeSheet = null) }
            BackupConfigIntent.OpenWebDavAuth -> openWebDavAuth()
            is BackupConfigIntent.EditWebDavAccount -> updateAuth { it.copy(account = intent.value) }
            is BackupConfigIntent.EditWebDavPassword -> updateAuth { it.copy(password = intent.value) }
            BackupConfigIntent.TogglePasswordVisibility ->
                updateAuth { it.copy(passwordVisible = !it.passwordVisible) }
            BackupConfigIntent.SaveWebDavAuth -> saveWebDavAuth()
            BackupConfigIntent.TestWebDav -> testWebDav()
            BackupConfigIntent.OpenIgnoreDialog ->
                _uiState.update { it.copy(activeSheet = BackupConfigSheet.IgnoreRestoreItems) }
            is BackupConfigIntent.ToggleIgnoreItem -> toggleIgnoreItem(intent.key, intent.value)
            BackupConfigIntent.SaveIgnoreItems -> saveIgnoreItems()
            BackupConfigIntent.OpenBackupIgnoreDialog ->
                _uiState.update { it.copy(activeSheet = BackupConfigSheet.IgnoreBackupItems) }

            is BackupConfigIntent.ToggleBackupIgnoreItem -> toggleBackupIgnoreItem(
                intent.key,
                intent.value
            )

            BackupConfigIntent.SaveBackupIgnoreItems -> saveBackupIgnoreItems()
            is BackupConfigIntent.ToggleDbIgnoreItem -> toggleDbIgnoreItem(intent.key, intent.value)
            BackupConfigIntent.SaveDbIgnoreItems -> saveDbIgnoreItems()
            is BackupConfigIntent.ToggleBackupDbIgnoreItem -> toggleBackupDbIgnoreItem(
                intent.key,
                intent.value
            )

            BackupConfigIntent.SaveBackupDbIgnoreItems -> saveBackupDbIgnoreItems()
            BackupConfigIntent.OpenSensitiveItems ->
                _uiState.update { it.copy(activeSheet = BackupConfigSheet.SensitiveItems) }
            is BackupConfigIntent.ToggleSensitiveItem -> _uiState.update { state ->
                state.copy(sensitiveItems = state.sensitiveItems.map { item ->
                    if (item.category == intent.category) item.copy(checked = intent.value) else item
                }.toImmutableList())
            }
            BackupConfigIntent.SaveSensitiveItems -> saveSensitiveItems()
            BackupConfigIntent.OpenBackupManifest -> _uiState.update { state ->
                if (state.activeDialog !is BackupConfigDialog.ConfigIntegrityReport) state
                else state.copy(showBackupManifest = true)
            }
            BackupConfigIntent.CloseBackupManifest ->
                _uiState.update { it.copy(showBackupManifest = false) }
            BackupConfigIntent.OpenRestoreDetails -> _uiState.update { state ->
                if (state.activeDialog !is BackupConfigDialog.ConfigIntegrityReport ||
                    state.activeDialog.type != BackupConfigReportType.RESTORE
                ) state else state.copy(showRestoreDetails = true)
            }
            BackupConfigIntent.CloseRestoreDetails ->
                _uiState.update { it.copy(showRestoreDetails = false) }
            BackupConfigIntent.CloseRestorePreview ->
                _uiState.update { it.copy(showRestorePreview = false, activeDialog = null) }
            BackupConfigIntent.DismissDialog -> _uiState.update {
                it.copy(activeDialog = null, showBackupManifest = false, showRestoreDetails = false, showRestorePreview = false)
            }
            BackupConfigIntent.SelectBackupDirectory -> launchDirectoryPicker(runBackup = false)
            BackupConfigIntent.SelectBackupAndRunDirectory -> launchDirectoryPicker(runBackup = true)
            is BackupConfigIntent.BackupDirectorySelected -> saveBackupPath(intent.path, intent.runBackup)
            BackupConfigIntent.BackupDirectorySelectionCancelled ->
                _effects.tryEmit(BackupConfigEffect.ShowMessage(R.string.backup_directory_not_selected))
            is BackupConfigIntent.RequestBackup -> requestBackup(intent.mode)
            is BackupConfigIntent.PerformBackup -> performBackup(intent.path, intent.mode)
            is BackupConfigIntent.RequestLocalRestore -> requestLocalRestore(intent.mode)
            is BackupConfigIntent.RestoreLocal -> restoreLocal(intent.uri)
            is BackupConfigIntent.ConfirmRestorePreview -> {
                _uiState.update { it.copy(showRestorePreview = false) }
                performRestoreLocal(intent.uri, intent.selectedCategories, intent.categoryModes, intent.localPassword, intent.mode)
            }
            is BackupConfigIntent.ConfirmNetworkRestorePreview -> {
                _uiState.update { it.copy(showRestorePreview = false) }
                performRestoreNetwork(intent.name, intent.selectedCategories, intent.categoryModes, intent.localPassword, intent.mode)
            }
            is BackupConfigIntent.RequestClearRestoreConfirmation -> _uiState.update {
                it.copy(
                    showRestorePreview = false,
                    activeDialog = BackupConfigDialog.ConfirmClearRestore(
                        intent.uri, intent.networkName, intent.selectedCategories, intent.localPassword, intent.mode,
                    ),
                )
            }
            is BackupConfigIntent.ConfirmClearRestore -> {
                if (intent.networkName != null) {
                    performRestoreNetwork(intent.networkName, intent.selectedCategories, confirmedPassword = intent.localPassword, confirmedMode = intent.mode)
                } else {
                    performRestoreLocal(intent.uri, intent.selectedCategories, confirmedPassword = intent.localPassword, confirmedMode = intent.mode)
                }
            }
            is BackupConfigIntent.ToggleRestorePreviewCategory -> _uiState.update { state ->
                val dialog = state.activeDialog as? BackupConfigDialog.RestorePreview ?: return@update state
                val selected = if (intent.category in dialog.selectedCategories) {
                    dialog.selectedCategories - intent.category
                } else {
                    dialog.selectedCategories + intent.category
                }
                state.copy(activeDialog = dialog.copy(selectedCategories = selected))
            }
            is BackupConfigIntent.SetAllRestorePreviewCategories -> _uiState.update { state ->
                val dialog = state.activeDialog as? BackupConfigDialog.RestorePreview ?: return@update state
                val available = dialog.preview.categories.keys
                state.copy(activeDialog = dialog.copy(
                    selectedCategories = if (intent.selected) available else emptySet(),
                ))
            }
            is BackupConfigIntent.SetAllRestorePreviewCategoryModes -> _uiState.update { state ->
                val dialog = state.activeDialog as? BackupConfigDialog.RestorePreview ?: return@update state
                state.copy(activeDialog = dialog.copy(
                    categoryModes = dialog.preview.categories.keys.associateWith { intent.mode },
                ))
            }
            is BackupConfigIntent.SetRestorePreviewCategoryMode -> _uiState.update { state ->
                val dialog = state.activeDialog as? BackupConfigDialog.RestorePreview ?: return@update state
                state.copy(activeDialog = dialog.copy(categoryModes = dialog.categoryModes + (intent.category to intent.mode)))
            }
            is BackupConfigIntent.SetRestoreBackupPassword -> _uiState.update { state ->
                val dialog = state.activeDialog as? BackupConfigDialog.RestorePreview ?: return@update state
                state.copy(activeDialog = dialog.copy(localPassword = intent.value))
            }
            is BackupConfigIntent.RequestNetworkRestore -> loadNetworkBackups(intent.mode)
            is BackupConfigIntent.RestoreNetwork -> restoreNetwork(intent.name, selectedRestoreMode)
            BackupConfigIntent.ConfirmLocalRestoreFallback -> requestLocalRestore(selectedRestoreMode)
            BackupConfigIntent.RequestImportOldData -> _uiState.update {
                it.copy(activeSheet = BackupConfigSheet.ImportOldData)
            }
            BackupConfigIntent.SelectOldDataFile -> {
                _uiState.update { it.copy(activeSheet = null) }
                _effects.tryEmit(BackupConfigEffect.LaunchImportOldDataFilePicker)
            }
            BackupConfigIntent.SelectOldDataDirectory -> {
                _uiState.update { it.copy(activeSheet = null) }
                _effects.tryEmit(BackupConfigEffect.LaunchImportOldDataDirectoryPicker)
            }
        }
    }

    private fun update(transform: (BackupSettings) -> BackupSettings) {
        viewModelScope.launch { settingsGateway.update(transform) }
    }

    private fun setSyncBookProgress(value: Boolean) {
        viewModelScope.launch {
            settingsGateway.update {
                it.copy(
                    syncBookProgress = value,
                    syncBookProgressPlus = it.syncBookProgressPlus && value,
                )
            }
        }
    }

    private fun openWebDavAuth() {
        val settings = _uiState.value.settings
        _uiState.update {
            it.copy(
                activeDialog = BackupConfigDialog.WebDavAuth(
                    account = settings.webDavAccount,
                    password = settings.webDavPassword,
                )
            )
        }
    }

    private fun updateAuth(transform: (BackupConfigDialog.WebDavAuth) -> BackupConfigDialog.WebDavAuth) {
        _uiState.update { state ->
            val dialog = state.activeDialog as? BackupConfigDialog.WebDavAuth ?: return@update state
            state.copy(activeDialog = transform(dialog))
        }
    }

    private fun saveWebDavAuth() {
        val dialog = _uiState.value.activeDialog as? BackupConfigDialog.WebDavAuth ?: return
        viewModelScope.launch {
            settingsGateway.update {
                it.copy(webDavAccount = dialog.account, webDavPassword = dialog.password)
            }
            // testWebDav() 内部会调 upConfig() 重建 authorization，故这里不需要额外触发。
            testWebDav()
        }
    }

    private fun testWebDav() {
        _uiState.update { it.copy(activeDialog = BackupConfigDialog.Loading(R.string.test_sync_loading_text)) }
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                webDavBackupUseCase.test()
            }
            _uiState.update { it.copy(activeDialog = null) }
            _effects.tryEmit(
                result.fold(
                    onSuccess = {
                        BackupConfigEffect.ShowMessage(
                            messageRes = R.string.test_sync_status_success,
                            severity = BackupConfigMessageSeverity.SUCCESS,
                        )
                    },
                    onFailure = { error ->
                        BackupConfigEffect.ShowMessage(
                            messageRes = webDavRestoreFailureReason(error),
                            severity = BackupConfigMessageSeverity.ERROR,
                        )
                    },
                )
            )
        }
    }

    private fun toggleIgnoreItem(key: String, value: Boolean) {
        _uiState.update { state ->
            state.copy(
                ignoreItems = state.ignoreItems.map { item ->
                    if (item.key == key) item.copy(checked = value) else item
                }.toImmutableList()
            )
        }
    }

    private fun saveIgnoreItems() {
        _uiState.value.ignoreItems.forEach { item ->
            io.legado.app.help.storage.BackupConfig.ignoreConfig[item.key] = item.checked
        }
        _uiState.value.dbIgnoreItems.forEach { item ->
            io.legado.app.help.storage.BackupConfig.dbIgnoreConfig[item.key] = item.checked
        }
        io.legado.app.help.storage.BackupConfig.saveIgnoreConfig()
        io.legado.app.help.storage.BackupConfig.saveDbIgnoreConfig()
        _uiState.update { it.copy(activeSheet = null) }
    }

    private fun toggleBackupIgnoreItem(key: String, value: Boolean) {
        _uiState.update { state ->
            state.copy(
                backupIgnoreItems = state.backupIgnoreItems.map { item ->
                    if (item.key == key) item.copy(checked = value) else item
                }.toImmutableList()
            )
        }
    }

    private fun saveBackupIgnoreItems() {
        _uiState.value.backupIgnoreItems.forEach { item ->
            io.legado.app.help.storage.BackupConfig.backupIgnoreConfig[item.key] = item.checked
        }
        _uiState.value.backupDbIgnoreItems.forEach { item ->
            io.legado.app.help.storage.BackupConfig.backupDbIgnoreConfig[item.key] = item.checked
        }
        io.legado.app.help.storage.BackupConfig.saveBackupIgnoreConfig()
        io.legado.app.help.storage.BackupConfig.saveBackupDbIgnoreConfig()
        _uiState.update { it.copy(activeSheet = null) }
    }

    private fun toggleDbIgnoreItem(key: String, value: Boolean) {
        _uiState.update { state ->
            state.copy(
                dbIgnoreItems = state.dbIgnoreItems.map { item ->
                    if (item.key == key) item.copy(checked = value) else item
                }.toImmutableList()
            )
        }
    }

    private fun saveDbIgnoreItems() {
        _uiState.value.dbIgnoreItems.forEach { item ->
            io.legado.app.help.storage.BackupConfig.dbIgnoreConfig[item.key] = item.checked
        }
        io.legado.app.help.storage.BackupConfig.saveDbIgnoreConfig()
    }

    private fun toggleBackupDbIgnoreItem(key: String, value: Boolean) {
        _uiState.update { state ->
            state.copy(
                backupDbIgnoreItems = state.backupDbIgnoreItems.map { item ->
                    if (item.key == key) item.copy(checked = value) else item
                }.toImmutableList()
            )
        }
    }

    private fun saveBackupDbIgnoreItems() {
        _uiState.value.backupDbIgnoreItems.forEach { item ->
            io.legado.app.help.storage.BackupConfig.backupDbIgnoreConfig[item.key] = item.checked
        }
        io.legado.app.help.storage.BackupConfig.saveBackupDbIgnoreConfig()
    }

    private fun launchDirectoryPicker(runBackup: Boolean) {
        _uiState.update { it.copy(activeSheet = null) }
        _effects.tryEmit(
            if (runBackup) BackupConfigEffect.LaunchBackupAndRunDirectoryPicker
            else BackupConfigEffect.LaunchBackupDirectoryPicker
        )
    }

    private fun saveBackupPath(path: String, runBackup: Boolean) {
        viewModelScope.launch {
            settingsGateway.update { it.copy(backupPath = path) }
            if (runBackup && path.isNotEmpty()) requestBackup(pendingPathBackupMode, path)
        }
    }

    private fun requestBackup(mode: String, selectedPath: String? = null) {
        _uiState.update { it.copy(activeSheet = null) }
        val path = selectedPath ?: _uiState.value.settings.backupPath.orEmpty()
        if (path.isEmpty() && mode != "webdav") {
            pendingPathBackupMode = mode
            _effects.tryEmit(BackupConfigEffect.LaunchBackupAndRunDirectoryPicker)
            return
        }
        if (path.isNotEmpty() && !path.isContentScheme()) {
            _effects.tryEmit(BackupConfigEffect.RequestStoragePermission(path, mode))
        } else {
            performBackup(path, mode)
        }
    }

    private fun performBackup(path: String, mode: String) {
        activeOperationId = null
        _uiState.update { it.copy(activeDialog = BackupConfigDialog.Loading(R.string.backup)) }
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val operationId = when (mode) {
                    "webdav" -> {
                        backupRestoreUseCase.backup(null, "webdav")
                    }
                    "both" -> {
                        backupRestoreUseCase.backup(path, "both")
                    }
                    else -> {
                        backupRestoreUseCase.backup(path, "local")
                    }
                }
                // 等待本次操作的结果（通过事件总线），而非依赖全局 latest
                val result = BackupRestoreResultBus.events
                    .first { it.operationId == operationId }
                activeOperationId = null
                BackupRestoreResultBus.removeResult(operationId)
                withContext(Dispatchers.Main) {
                    _uiState.update {
                        it.copy(activeDialog = BackupConfigDialog.ConfigIntegrityReport(result))
                    }
                }
            } catch (error: Exception) {
                activeOperationId = null
                withContext(Dispatchers.Main) {
                    _uiState.update {
                        it.copy(
                            activeDialog = BackupConfigDialog.ConfigIntegrityReport(
                                result = BackupRestoreResult(
                                    outcome = BackupRestoreOutcome.FAILED,
                                    failures = 1,
                                    parseFailed = true,
                                ),
                                message = error.localizedMessage,
                            ),
                        )
                    }
                }
            }
        }
    }

    private var selectedRestoreMode = RestoreMode.KEEP_APPLICATION

    private fun requestLocalRestore(mode: RestoreMode) {
        selectedRestoreMode = mode
        _uiState.update { it.copy(activeSheet = null, activeDialog = null) }
        _effects.tryEmit(BackupConfigEffect.LaunchRestoreFilePicker)
    }

    private fun restoreLocal(uri: String) {
        _uiState.update { it.copy(activeDialog = BackupConfigDialog.Loading(R.string.on_restore)) }
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { backupRestoreUseCase.previewLocal(Uri.parse(uri).toString()) }
                .onSuccess { preview -> withContext(Dispatchers.Main) {
                    _uiState.update {
                        it.copy(
                            activeDialog = BackupConfigDialog.RestorePreview(
                                uri = uri,
                                preview = preview,
                                mode = selectedRestoreMode,
                                selectedCategories = preview.categories
                                    .filterValues { selectedRestoreMode != RestoreMode.CLEAR_THEN_RESTORE || it > 0 }
                                    .keys,
                                categoryModes = preview.categories.keys.associateWith { RestoreMode.KEEP_APPLICATION },
                                localPassword = "",
                            ),
                            showRestorePreview = selectedRestoreMode == RestoreMode.BY_CATEGORY ||
                                selectedRestoreMode == RestoreMode.CLEAR_THEN_RESTORE,
                        )
                    }
                } }
                .onFailure { finishRestoreFailure(it.localizedMessage) }
        }
    }

    private fun saveSensitiveItems() {
        val selected = _uiState.value.sensitiveItems.filter { it.checked }
            .map { it.category }.toSet()
        io.legado.app.help.storage.BackupConfig.saveSensitiveSelection(
            io.legado.app.domain.model.BackupSensitiveSelection(selected = selected)
        )
        io.legado.app.help.config.LocalConfig.backupSensitiveNoticeShown = true
        _uiState.update { it.copy(activeSheet = null) }
    }

    private fun performRestoreLocal(
        uri: String,
        confirmedCategories: Set<String> = emptySet(),
        confirmedCategoryModes: Map<String, RestoreMode> = emptyMap(),
        confirmedPassword: String = "",
        confirmedMode: RestoreMode? = null,
    ) {
        activeOperationId = null
        val dialog = _uiState.value.activeDialog as? BackupConfigDialog.RestorePreview
        val clearDialog = _uiState.value.activeDialog as? BackupConfigDialog.ConfirmClearRestore
        val categories = confirmedCategories.takeIf { it.isNotEmpty() }
            ?: dialog?.selectedCategories?.takeIf { it.isNotEmpty() }
            ?: clearDialog?.selectedCategories.orEmpty()
        val localPassword = confirmedPassword
            .ifBlank { dialog?.localPassword ?: clearDialog?.localPassword.orEmpty() }
        val categoryModes = confirmedCategoryModes.takeIf { it.isNotEmpty() }
            ?: dialog?.categoryModes.orEmpty()
        val restoreMode = confirmedMode ?: dialog?.mode ?: selectedRestoreMode
        _uiState.update { it.copy(activeDialog = BackupConfigDialog.Loading(R.string.on_restore)) }
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                backupRestoreUseCase.restoreLocal(
                    Uri.parse(uri).toString(),
                    restoreMode,
                    categories,
                    categoryModes,
                    localPassword,
                )
            }
                .fold(
                    onSuccess = { operationId ->
                        // 等待本次恢复操作的结果
                        runCatching { awaitRestoreResult(operationId) }.fold(
                            onSuccess = { result ->
                                activeOperationId = null
                                BackupRestoreResultBus.removeResult(operationId)
                                finishRestoreSuccess(result, sourceDetail = localRestoreSourceName(uri))
                            },
                            onFailure = { activeOperationId = null; finishRestoreFailure(it.localizedMessage) },
                        )
                    },
                    onFailure = { activeOperationId = null; finishRestoreFailure(it.localizedMessage) },
                )
        }
    }

    private fun loadNetworkBackups(mode: RestoreMode) {
        selectedRestoreMode = mode
        _uiState.update {
            it.copy(activeSheet = null, activeDialog = BackupConfigDialog.Loading(R.string.loading))
        }
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { webDavBackupUseCase.getBackupNames() }
                .onSuccess { names ->
                    withContext(Dispatchers.Main) {
                        _uiState.update {
                            it.copy(
                                activeDialog = null,
                                activeSheet = BackupConfigSheet.RestoreFiles,
                                backupNames = names.toImmutableList(),
                            )
                        }
                        if (names.isEmpty()) {
                            // 空远端不是“加载成功后无反馈”：保留列表页显示空状态，
                            // 同时用页面公共 Snackbar 明确告知用户没有可恢复文件。
                            _effects.tryEmit(
                                BackupConfigEffect.ShowMessage(
                                    messageRes = R.string.webdav_no_backup_files,
                                    severity = BackupConfigMessageSeverity.INFO,
                                )
                            )
                        }
                    }
                }
                .onFailure { error ->
                    withContext(Dispatchers.Main) {
                        _uiState.update {
                            it.copy(
                                activeDialog = BackupConfigDialog.ConfirmLocalRestoreFallback(
                                    reasonRes = webDavRestoreFailureReason(error),
                                )
                            )
                        }
                    }
                }
        }
    }

    private fun restoreNetwork(name: String, mode: RestoreMode) {
        selectedRestoreMode = mode
        _uiState.update {
            it.copy(activeSheet = null, activeDialog = BackupConfigDialog.Loading(R.string.loading))
        }
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { webDavBackupUseCase.preview(name) }.fold(
                onSuccess = { preview -> withContext(Dispatchers.Main) {
                    _uiState.update {
                        it.copy(
                            activeDialog = BackupConfigDialog.RestorePreview(
                                uri = "",
                                preview = preview,
                                mode = selectedRestoreMode,
                                networkName = name,
                                selectedCategories = preview.categories
                                    .filterValues { selectedRestoreMode != RestoreMode.CLEAR_THEN_RESTORE || it > 0 }
                                    .keys,
                                categoryModes = preview.categories.keys.associateWith { RestoreMode.KEEP_APPLICATION },
                                localPassword = "",
                            ),
                            showRestorePreview = selectedRestoreMode == RestoreMode.BY_CATEGORY ||
                                selectedRestoreMode == RestoreMode.CLEAR_THEN_RESTORE,
                        )
                    }
                } },
                onFailure = { finishRestoreFailure(it.localizedMessage, webDav = true, sourceDetail = name) },
            )
        }
    }

    private fun performRestoreNetwork(
        name: String,
        confirmedCategories: Set<String> = emptySet(),
        confirmedCategoryModes: Map<String, RestoreMode> = emptyMap(),
        confirmedPassword: String = "",
        confirmedMode: RestoreMode? = null,
    ) {
        activeOperationId = null
        val previewDialog = _uiState.value.activeDialog as? BackupConfigDialog.RestorePreview
        val clearDialog = _uiState.value.activeDialog as? BackupConfigDialog.ConfirmClearRestore
        val password = confirmedPassword
            .ifBlank { previewDialog?.localPassword ?: clearDialog?.localPassword.orEmpty() }
        val categoryModes = confirmedCategoryModes.takeIf { it.isNotEmpty() }
            ?: previewDialog?.categoryModes.orEmpty()
        val categories = confirmedCategories.takeIf { it.isNotEmpty() }
            ?: previewDialog?.selectedCategories?.takeIf { it.isNotEmpty() }
            ?: clearDialog?.selectedCategories.orEmpty()
        _uiState.update { it.copy(activeDialog = BackupConfigDialog.Loading(R.string.on_restore)) }
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                webDavBackupUseCase.restore(name, confirmedMode ?: previewDialog?.mode ?: selectedRestoreMode, categories, categoryModes, password)
            }
                .fold(
                    onSuccess = { operationId ->
                        runCatching { awaitRestoreResult(operationId) }.fold(
                            onSuccess = { result ->
                                activeOperationId = null
                                BackupRestoreResultBus.removeResult(operationId)
                                finishRestoreSuccess(result, webDav = true, sourceDetail = name)
                            },
                            onFailure = { activeOperationId = null; finishRestoreFailure(it.localizedMessage, webDav = true, sourceDetail = name) },
                        )
                    },
                    onFailure = { activeOperationId = null; finishRestoreFailure(it.localizedMessage, webDav = true, sourceDetail = name) },
                )
        }
    }

    /** 恢复异常时也必须退出 Loading，不能无限等待结果总线。 */
    private suspend fun awaitRestoreResult(operationId: String): BackupRestoreResult =
        withTimeout(5 * 60_000L) {
            BackupRestoreResultBus.events.first { it.operationId == operationId }
        }

    private suspend fun finishRestoreSuccess(
        result: BackupRestoreResult,
        webDav: Boolean = false,
        sourceDetail: String? = null,
    ) = withContext(Dispatchers.Main) {
        // 恢复结果使用完整性弹窗展示，避免重要失败信息被短暂提示遮蔽。
        _uiState.update {
            it.copy(
                activeDialog = BackupConfigDialog.ConfigIntegrityReport(
                    result = result,
                    type = BackupConfigReportType.RESTORE,
                    source = if (webDav) BackupConfigResultSource.WEBDAV else BackupConfigResultSource.LOCAL,
                    sourceDetail = sourceDetail,
                )
            )
        }
    }

    private suspend fun finishRestoreFailure(
        message: String?,
        webDav: Boolean = false,
        sourceDetail: String? = null,
    ) = withContext(Dispatchers.Main) {
            _uiState.update {
                it.copy(
                    activeDialog = BackupConfigDialog.ConfigIntegrityReport(
                        result = BackupRestoreResult(
                            outcome = BackupRestoreOutcome.FAILED,
                            failures = 1,
                            webDavDownloadFailed = webDav,
                            parseFailed = !webDav,
                        ),
                        message = message,
                        type = BackupConfigReportType.RESTORE,
                        source = if (webDav) BackupConfigResultSource.WEBDAV else BackupConfigResultSource.LOCAL,
                        sourceDetail = sourceDetail,
                    ),
                )
            }
        }

    private fun localRestoreSourceName(uri: String): String? =
        uri.substringAfterLast('/').takeIf { it.isNotBlank() }

    private fun webDavRestoreFailureReason(error: Throwable): Int {
        val detail = error.localizedMessage.orEmpty()
        return when {
            detail.contains("账号和密码为空") -> R.string.webdav_restore_reason_credentials_missing
            detail.contains("账号为空") -> R.string.webdav_restore_reason_account_missing
            detail.contains("密码为空") -> R.string.webdav_restore_reason_password_missing
            // 兼容旧版本抛出的合并文案。
            detail.contains("webDav没有配置", ignoreCase = true) ||
                detail.contains("账号或密码为空") ||
                detail.contains("未配置") -> R.string.webdav_restore_reason_not_configured
            error is MalformedURLException ||
                detail.contains("url为空", ignoreCase = true) ||
                detail.contains("url不能为空", ignoreCase = true) ||
                detail.contains("格式不正确") -> R.string.webdav_restore_reason_invalid_url
            detail.contains("401") ||
                detail.contains("认证") ||
                detail.contains("授权") ||
                detail.contains("验证") -> R.string.webdav_restore_reason_auth_failed
            error is UnknownHostException ||
                error is ConnectException ||
                error is SocketTimeoutException ||
                detail.contains("网络不可用") ||
                detail.contains("timeout", ignoreCase = true) ||
                detail.contains("timed out", ignoreCase = true) -> R.string.webdav_restore_reason_network
            detail.contains("400") || detail.contains("403") || detail.contains("404") ||
                detail.contains("405") || detail.contains("500") || detail.contains("501") ||
                detail.contains("502") || detail.contains("503") -> R.string.webdav_restore_reason_server
            else -> R.string.webdav_restore_reason_unknown
        }
    }

private companion object {
        @Suppress("UNUSED_PARAMETER")
        suspend fun loadIgnoreItems() = withContext(Dispatchers.IO) {
            io.legado.app.help.storage.BackupConfig.ignoreKeys
                .mapIndexed { index, key ->
                    BackupIgnoreItem(
                        key = key,
                        title = io.legado.app.help.storage.BackupConfig.ignoreTitle[index],
                        checked = io.legado.app.help.storage.BackupConfig.ignoreConfig[key] ?: false,
                    )
                }
                .toImmutableList()
        }

        @Suppress("UNUSED_PARAMETER")
        suspend fun loadBackupIgnoreItems() = withContext(Dispatchers.IO) {
            io.legado.app.help.storage.BackupConfig.backupIgnoreKeys
                .mapIndexed { index, key ->
                    BackupIgnoreItem(
                        key = key,
                        title = io.legado.app.help.storage.BackupConfig.backupIgnoreTitle[index],
                        checked = io.legado.app.help.storage.BackupConfig.backupIgnoreConfig[key]
                            ?: false,
                    )
                }
                .toImmutableList()
        }

        @Suppress("UNUSED_PARAMETER")
        suspend fun loadDbIgnoreItems() = withContext(Dispatchers.IO) {
            io.legado.app.help.storage.BackupConfig.dbIgnoreKeys
                .mapIndexed { index, key ->
                    BackupIgnoreItem(
                        key = key,
                        title = io.legado.app.help.storage.BackupConfig.dbIgnoreTitle[index],
                        checked = io.legado.app.help.storage.BackupConfig.dbIgnoreConfig[key] ?: false,
                    )
                }
                .toImmutableList()
        }

        @Suppress("UNUSED_PARAMETER")
        suspend fun loadBackupDbIgnoreItems() = withContext(Dispatchers.IO) {
            io.legado.app.help.storage.BackupConfig.backupDbIgnoreKeys
                .mapIndexed { index, key ->
                    BackupIgnoreItem(
                        key = key,
                        title = io.legado.app.help.storage.BackupConfig.backupDbIgnoreTitle[index],
                        checked = io.legado.app.help.storage.BackupConfig.backupDbIgnoreConfig[key]
                            ?: false,
                    )
                }
                .toImmutableList()
        }

        @Suppress("UNUSED_PARAMETER")
        suspend fun loadSensitiveItems() = withContext(Dispatchers.IO) {
            // OTHER 目前没有对应的备份字段，保留枚举值仅用于兼容旧配置，不在界面展示空选项。
            BackupSensitiveCategory.entries.filter { it != BackupSensitiveCategory.OTHER }.map { category ->
                BackupSensitiveItem(
                    category = category,
                    title = category.name,
                    checked = io.legado.app.help.storage.BackupConfig.sensitiveSelection.includes(category),
                )
            }.toImmutableList()
        }

    }
}
