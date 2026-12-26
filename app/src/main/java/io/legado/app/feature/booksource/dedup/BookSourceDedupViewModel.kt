package io.legado.app.feature.booksource.dedup

import android.app.Application
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.legado.app.R
import io.legado.app.data.entities.BookSourcePart
import io.legado.app.data.repository.BookSourceGovernancePreferencesRepository
import io.legado.app.data.repository.BookSourceRepository
import io.legado.app.data.repository.toGatewayStatus
import io.legado.app.domain.gateway.BookSourceCheckGateway
import io.legado.app.domain.gateway.BookSourceCheckResult
import io.legado.app.domain.gateway.BookSourceCheckState
import io.legado.app.domain.gateway.CheckSourceSettings
import io.legado.app.domain.gateway.CheckSourceSettingsGateway
import io.legado.app.domain.usecase.BookSourceDedupScanCoordinator
import io.legado.app.domain.usecase.BookSourceDedupScanCoordinatorState
import io.legado.app.domain.usecase.BookSourceDedupScanOutcome
import io.legado.app.domain.usecase.BookSourceDedupScanRunner
import io.legado.app.domain.usecase.BookSourceDeleteImpactUseCase
import io.legado.app.domain.usecase.BookSourceSafeDeleteUseCase
import io.legado.app.domain.usecase.PersistedBookSourceDedupGroup
import io.legado.app.feature.booksource.delete.BookSourceDeletePreviewState
import io.legado.app.feature.booksource.delete.BookSourceDeleteTargetOptionUi
import io.legado.app.feature.booksource.delete.toDeleteImpactItemUi
import io.legado.app.feature.booksource.delete.toUi
import io.legado.app.service.hasPendingBookSourceCheckQueue
import io.legado.app.ui.book.source.manage.BookSourceCheckOptionsUi
import kotlinx.collections.immutable.persistentSetOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.collections.immutable.toImmutableMap
import kotlinx.collections.immutable.toImmutableSet
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * 书源去重页 ViewModel：
 * - 不直接持有或注入数据库/DAO，所有数据读写经仓储与用例完成；
 * - 保留保护锁与分组忽略语义分离持久化在独立本机 DataStore；
 * - 退出选择模式保留筛选/搜索条件。
 */
class BookSourceDedupViewModel(
    private val application: Application,
    private val bookSourceRepository: BookSourceRepository,
    private val scanCoordinator: BookSourceDedupScanCoordinator,
    private val governancePreferences: BookSourceGovernancePreferencesRepository,
    private val checkGateway: BookSourceCheckGateway,
    private val checkSettingsGateway: CheckSourceSettingsGateway,
    private val deleteImpactUseCase: BookSourceDeleteImpactUseCase,
    private val safeDeleteUseCase: BookSourceSafeDeleteUseCase,
) : ViewModel() {

    private val _uiState = MutableStateFlow(BookSourceDedupUiState())
    val uiState = _uiState.asStateFlow()

    private val _effects = MutableSharedFlow<BookSourceDedupEffect>(extraBufferCapacity = 16)
    val effects = _effects.asSharedFlow()

    private val persistedGroups = MutableStateFlow<List<PersistedBookSourceDedupGroup>>(emptyList())
    private val persistedMeta = MutableStateFlow(PersistedScanMeta())
    private val initialLoaded = MutableStateFlow(false)
    private var prepareDeleteJob: Job? = null
    private var refreshPersistedJob: Job? = null

    private data class PersistedScanMeta(
        val checkpointAvailable: Boolean = false,
        val incomplete: Boolean = false,
        val stale: Boolean = false,
    )

    init {
        refreshPersistedScan()
        observeReactiveSources()
    }

    private fun refreshPersistedScan() {
        refreshPersistedJob?.cancel()
        refreshPersistedJob = viewModelScope.launch(Dispatchers.IO) {
            val snapshot = scanCoordinator.loadPersistedSnapshot()
            if (snapshot != null) {
                val runningInCoordinator = scanCoordinator.state.value.isScanning
                persistedGroups.value = snapshot.groups
                persistedMeta.value = persistedMeta.value.copy(
                    checkpointAvailable = if (runningInCoordinator) false else snapshot.hasCheckpoint,
                    incomplete = !runningInCoordinator && (
                        snapshot.status == BookSourceDedupScanRunner.STATUS_CANCELLED ||
                            snapshot.status == BookSourceDedupScanRunner.STATUS_FAILED ||
                            snapshot.status == BookSourceDedupScanRunner.STATUS_RUNNING
                        ),
                )
            }
            initialLoaded.value = true
            if (snapshot != null && snapshot.sourceSignature.isNotBlank() && !scanCoordinator.state.value.isScanning) {
                val stale = scanCoordinator.isSignatureStale(snapshot.sourceSignature)
                persistedMeta.update { it.copy(stale = stale) }
            } else if (snapshot == null) {
                persistedMeta.value = PersistedScanMeta()
            }
        }
    }

    @OptIn(FlowPreview::class)
    private fun observeReactiveSources() {
        viewModelScope.launch {
            scanCoordinator.errors.collect { error ->
                _effects.tryEmit(BookSourceDedupEffect.ShowMessage(error))
            }
        }
        viewModelScope.launch {
            var lastVersion = -1L
            scanCoordinator.state.collectLatest { coord ->
                if (coord.isScanning) {
                    persistedMeta.update { it.copy(checkpointAvailable = false, incomplete = false) }
                    initialLoaded.value = true
                }
                if (coord.version != lastVersion) {
                    lastVersion = coord.version
                    if (!coord.isScanning) {
                        if (coord.lastOutcome == BookSourceDedupScanOutcome.Completed && coord.completedGroups != null) {
                            // 扫描完成后立即同步内存结果与清空断点提示，消除异步读库导致的几秒闪现空窗。
                            refreshPersistedJob?.cancel()
                            persistedGroups.value = coord.completedGroups
                            persistedMeta.value = PersistedScanMeta(
                                checkpointAvailable = false,
                                incomplete = false,
                                stale = false,
                            )
                            initialLoaded.value = true
                        } else if (coord.lastOutcome != null) {
                            refreshPersistedScan()
                        }
                    }
                }
            }
        }
        // 编辑页保存或导入/恢复备份导致书源变动时，防抖后刷新过期横幅；批量删除执行期间跳过，完成后统一刷新一次。
        viewModelScope.launch {
            bookSourceRepository.flowAll()
                .drop(1)
                .debounce(400L)
                .collectLatest {
                    val deleting = _uiState.value.deletePreview?.executing == true
                    if (!deleting && !scanCoordinator.state.value.isScanning) {
                        refreshPersistedScan()
                    }
                }
        }

        viewModelScope.launch {
            combine(
                combine(
                    persistedGroups,
                    persistedMeta,
                    initialLoaded,
                    scanCoordinator.state,
                    bookSourceRepository.flowAll(),
                ) { groups, meta, loaded, coord, liveParts ->
                    LiveScanSnapshot(groups, meta, loaded, coord, liveParts)
                },
                governancePreferences.state,
                checkGateway.state,
                checkSettingsGateway.settings,
            ) { scan, prefs, check, settings ->
                buildRenderedState(
                    scan = scan,
                    retainedUrls = prefs.retainedSourceUrls,
                    ignoredGroupIds = prefs.ignoredGroupIds,
                    pendingCheckQueue = !check.isRunning &&
                        hasPendingBookSourceCheckQueue(prefs.pendingCheckQueueJson),
                    checkState = check,
                    settings = settings,
                )
            }.collect { rendered ->
                _uiState.update { current ->
                    val availableUrls = rendered.groups
                        .flatMapTo(hashSetOf()) { group -> group.sources.map { it.sourceUrl } }
                    val remainingSelection = current.selectedSourceUrls
                        .intersect(availableUrls)
                        .toImmutableSet()
                    current.copy(
                        groups = rendered.groups,
                        initialLoading = rendered.initialLoading,
                        scanning = rendered.scanning,
                        scanProgress = rendered.scanProgress,
                        scanCheckpointAvailable = rendered.checkpointAvailable,
                        scanIncomplete = rendered.incomplete,
                        pendingCheckQueue = rendered.pendingCheckQueue,
                        resultsStale = rendered.stale,
                        checkProgress = rendered.checkProgress,
                        checkOptions = rendered.checkOptions,
                        selectedSourceUrls = remainingSelection,
                        selectionMode = current.selectionMode && remainingSelection.isNotEmpty(),
                    )
                }
            }
        }
    }

    private data class LiveScanSnapshot(
        val persistedGroups: List<PersistedBookSourceDedupGroup>,
        val meta: PersistedScanMeta,
        val initialLoaded: Boolean,
        val coordinator: BookSourceDedupScanCoordinatorState,
        val liveParts: List<BookSourcePart>,
    )

    private data class RenderedDedupSnapshot(
        val groups: kotlinx.collections.immutable.ImmutableList<BookSourceDedupGroupUi>,
        val initialLoading: Boolean,
        val scanning: Boolean,
        val scanProgress: BookSourceDedupScanProgressUi?,
        val checkpointAvailable: Boolean,
        val incomplete: Boolean,
        val pendingCheckQueue: Boolean,
        val stale: Boolean,
        val checkProgress: String?,
        val checkOptions: BookSourceCheckOptionsUi,
    )

    private fun buildRenderedState(
        scan: LiveScanSnapshot,
        retainedUrls: Set<String>,
        ignoredGroupIds: Set<String>,
        pendingCheckQueue: Boolean,
        checkState: BookSourceCheckState,
        settings: CheckSourceSettings,
    ): RenderedDedupSnapshot {
        val rawGroups = if (scan.coordinator.isScanning && scan.coordinator.partialGroups.isNotEmpty()) {
            scan.coordinator.partialGroups
        } else {
            scan.persistedGroups
        }
        val liveByUrl = scan.liveParts.associateBy { it.bookSourceUrl }
        val uiGroups = rawGroups.mapNotNull { group ->
            val liveMembers = group.sources.filter { it.sourceUrl in liveByUrl }
            if (liveMembers.size < 2) return@mapNotNull null
            val groupId = stableCandidateGroupId(group.matchType, liveMembers.map { it.sourceUrl })
            val recommendedUrl = group.recommendedUrl.takeIf { it in liveByUrl }
                ?: liveMembers.maxByOrNull { it.score }?.sourceUrl
                ?: return@mapNotNull null
            BookSourceDedupGroupUi(
                groupId = groupId,
                matchType = group.matchType,
                level = group.level,
                isIgnored = groupId in ignoredGroupIds,
                recommendedUrl = recommendedUrl,
                sources = liveMembers.map { profile ->
                    val url = profile.sourceUrl
                    val part = liveByUrl.getValue(url)
                    val liveCheck: BookSourceCheckResult? = checkState.results[url]
                    BookSourceDedupSourceUi(
                        sourceUrl = url,
                        name = part.bookSourceName,
                        group = part.bookSourceGroup,
                        enabled = part.enabled,
                        isRecommended = url == recommendedUrl,
                        isRetained = url in retainedUrls,
                        checkStatus = liveCheck?.status ?: profile.checkStatus?.toGatewayStatus(),
                        referencedBookCount = profile.referencedBookCount,
                        hasCookie = profile.hasCookie,
                        hasVariablesOrCache = profile.hasVariablesOrCache,
                        score = profile.score,
                        evidenceTypes = profile.evidenceTypes.toImmutableList(),
                    )
                }.toImmutableList(),
            )
        }.toImmutableList()

        return RenderedDedupSnapshot(
            groups = uiGroups,
            initialLoading = !scan.initialLoaded && !scan.coordinator.isScanning && uiGroups.isEmpty(),
            scanning = scan.coordinator.isScanning,
            scanProgress = scan.coordinator.progress?.let {
                BookSourceDedupScanProgressUi(
                    phase = it.phase,
                    completed = it.completed,
                    total = it.total,
                    candidateCount = it.candidateCount,
                )
            },
            checkpointAvailable = scan.meta.checkpointAvailable && !scan.coordinator.isScanning,
            incomplete = scan.meta.incomplete && !scan.coordinator.isScanning,
            pendingCheckQueue = pendingCheckQueue,
            stale = scan.meta.stale,
            checkProgress = if (checkState.isRunning) {
                application.getString(
                    R.string.progress_show,
                    checkState.currentSourceName,
                    checkState.completed,
                    checkState.total,
                )
            } else {
                null
            },
            checkOptions = BookSourceCheckOptionsUi(
                timeoutSeconds = settings.timeoutMillis / 1000,
                threadCount = settings.threadCount,
                writeSourceComment = settings.writeSourceComment,
                quickMode = settings.quickMode,
                checkDomain = settings.checkDomain,
                checkSearch = settings.checkSearch,
                checkDiscovery = settings.checkDiscovery,
                checkInfo = settings.checkInfo,
                checkCategory = settings.checkCategory,
                checkContent = settings.checkContent,
            ),
        )
    }

    fun onIntent(intent: BookSourceDedupIntent) {
        when (intent) {
            BookSourceDedupIntent.Scan -> {
                if (_uiState.value.scanning || _uiState.value.initialLoading) return
                if (_uiState.value.groups.isNotEmpty() && !_uiState.value.scanCheckpointAvailable) {
                    _uiState.update { it.copy(showRescanPrompt = true) }
                } else {
                    persistedMeta.update { it.copy(checkpointAvailable = false, incomplete = false) }
                    scanCoordinator.startScan(resumeFromCheckpoint = true)
                }
            }

            BookSourceDedupIntent.ConfirmRescan -> {
                _uiState.update { it.copy(showRescanPrompt = false) }
                scanCoordinator.startScan(resumeFromCheckpoint = false)
            }

            BookSourceDedupIntent.DismissRescanPrompt -> {
                _uiState.update { it.copy(showRescanPrompt = false) }
            }

            BookSourceDedupIntent.CancelScan -> scanCoordinator.cancelScan()

            BookSourceDedupIntent.DiscardScanCheckpoint -> viewModelScope.launch {
                scanCoordinator.discardCheckpoint()
                refreshPersistedScan()
            }

            BookSourceDedupIntent.ResumeCheckQueue -> {
                _effects.tryEmit(BookSourceDedupEffect.ResumeCheckQueue)
            }

            BookSourceDedupIntent.DiscardCheckQueue -> viewModelScope.launch {
                if (!checkGateway.state.value.isRunning) {
                    governancePreferences.clearPendingCheckQueue()
                }
            }

            BookSourceDedupIntent.ToggleSearch -> _uiState.update { state ->
                val nextVisible = !state.searchVisible
                state.copy(
                    searchVisible = nextVisible,
                    searchQuery = if (nextVisible) state.searchQuery else "",
                )
            }

            is BookSourceDedupIntent.SetSearchQuery -> {
                _uiState.update { it.copy(searchQuery = intent.query) }
            }

            is BookSourceDedupIntent.SetFilter -> {
                _uiState.update { it.copy(filter = intent.matchType) }
            }

            is BookSourceDedupIntent.SetEnabledFilter -> {
                _uiState.update { it.copy(enabledFilter = intent.filter) }
            }

            is BookSourceDedupIntent.SetSort -> {
                _uiState.update { it.copy(sort = intent.sort) }
            }

            is BookSourceDedupIntent.SetShowIgnored -> {
                _uiState.update { it.copy(showIgnored = intent.show) }
            }

            is BookSourceDedupIntent.ToggleSelection -> _uiState.update { state ->
                val next = if (intent.sourceUrl in state.selectedSourceUrls) {
                    state.selectedSourceUrls - intent.sourceUrl
                } else {
                    state.selectedSourceUrls + intent.sourceUrl
                }
                state.copy(
                    selectionMode = next.isNotEmpty(),
                    selectedSourceUrls = next.toImmutableSet(),
                )
            }

            is BookSourceDedupIntent.SelectGroup -> _uiState.update { state ->
                val groupUrls = state.visibleGroups
                    .firstOrNull { it.groupId == intent.groupId }
                    ?.sources
                    ?.mapTo(hashSetOf()) { it.sourceUrl }
                    .orEmpty()
                val next = state.selectedSourceUrls + groupUrls
                state.copy(
                    selectionMode = next.isNotEmpty(),
                    selectedSourceUrls = next.toImmutableSet(),
                )
            }

            BookSourceDedupIntent.SelectFiltered -> _uiState.update { state ->
                val filteredUrls = state.visibleGroups
                    .flatMapTo(hashSetOf()) { group -> group.sources.map { it.sourceUrl } }
                state.copy(
                    selectionMode = filteredUrls.isNotEmpty(),
                    selectedSourceUrls = filteredUrls.toImmutableSet(),
                )
            }

            BookSourceDedupIntent.SelectAll -> _uiState.update { state ->
                val allUrls = state.groups
                    .filter { state.showIgnored || !it.isIgnored }
                    .flatMapTo(hashSetOf()) { group -> group.sources.map { it.sourceUrl } }
                state.copy(
                    selectionMode = allUrls.isNotEmpty(),
                    selectedSourceUrls = allUrls.toImmutableSet(),
                )
            }

            BookSourceDedupIntent.InvertSelection -> _uiState.update { state ->
                val visibleUrls = state.visibleGroups
                    .flatMapTo(hashSetOf()) { group -> group.sources.map { it.sourceUrl } }
                val next = (visibleUrls - state.selectedSourceUrls) +
                    (state.selectedSourceUrls - visibleUrls)
                state.copy(
                    selectionMode = next.isNotEmpty(),
                    selectedSourceUrls = next.toImmutableSet(),
                )
            }

            BookSourceDedupIntent.ExitSelectionMode -> _uiState.update { state ->
                // 退出选择模式时保留筛选与搜索条件
                state.copy(
                    selectionMode = false,
                    selectedSourceUrls = persistentSetOf(),
                )
            }

            is BookSourceDedupIntent.ToggleRetained -> viewModelScope.launch {
                governancePreferences.updateRetainedSourceUrls { current ->
                    if (intent.sourceUrl in current) current - intent.sourceUrl
                    else current + intent.sourceUrl
                }
            }

            is BookSourceDedupIntent.SetRetainedBatch -> viewModelScope.launch {
                governancePreferences.updateRetainedSourceUrls { current ->
                    if (intent.retained) current + intent.sourceUrls
                    else current - intent.sourceUrls
                }
            }

            is BookSourceDedupIntent.ToggleGroupIgnored -> viewModelScope.launch {
                governancePreferences.updateIgnoredGroupIds { current ->
                    if (intent.groupId in current) current - intent.groupId
                    else current + intent.groupId
                }
            }

            is BookSourceDedupIntent.SetSelectedGroupsIgnored -> viewModelScope.launch {
                val selected = _uiState.value.selectedSourceUrls
                val affectedGroupIds = _uiState.value.groups
                    .filter { group -> group.sources.any { it.sourceUrl in selected } }
                    .mapTo(hashSetOf()) { it.groupId }
                if (affectedGroupIds.isEmpty()) return@launch
                governancePreferences.updateIgnoredGroupIds { current ->
                    if (intent.ignored) current + affectedGroupIds
                    else current - affectedGroupIds
                }
            }

            is BookSourceDedupIntent.SetEnabled -> viewModelScope.launch {
                bookSourceRepository.setEnabled(intent.sourceUrl, intent.enabled)
            }

            is BookSourceDedupIntent.SetEnabledBatch -> viewModelScope.launch {
                val parts = bookSourceRepository.getAllPart()
                    .filter { it.bookSourceUrl in intent.sourceUrls }
                bookSourceRepository.setEnabled(intent.enabled, parts)
            }

            is BookSourceDedupIntent.OpenCheck -> _uiState.update {
                it.copy(checkSourceUrls = intent.sourceUrls.toImmutableSet())
            }

            BookSourceDedupIntent.CloseCheck -> _uiState.update {
                it.copy(checkSourceUrls = null)
            }

            is BookSourceDedupIntent.SetCheckOptions -> viewModelScope.launch {
                checkSettingsGateway.update(intent.options.toSettings())
            }

            is BookSourceDedupIntent.StartCheck -> {
                if (checkGateway.state.value.isRunning) {
                    _effects.tryEmit(
                        BookSourceDedupEffect.ShowMessage(
                            application.getString(R.string.source_already_checking)
                        )
                    )
                } else {
                    val settings = intent.options.toSettings()
                    _uiState.update { it.copy(checkSourceUrls = null) }
                    viewModelScope.launch {
                        checkSettingsGateway.update(settings)
                        _effects.emit(
                            BookSourceDedupEffect.StartCheck(
                                sourceUrls = intent.sourceUrls,
                                keyword = intent.keyword,
                                settings = settings,
                            )
                        )
                    }
                }
            }

            BookSourceDedupIntent.CancelCheck -> {
                _effects.tryEmit(BookSourceDedupEffect.CancelCheck)
            }

            is BookSourceDedupIntent.PrepareDelete -> prepareDelete(setOf(intent.sourceUrl), isSingle = true)
            is BookSourceDedupIntent.PrepareDeleteBatch -> prepareDelete(intent.sourceUrls, isSingle = false)
            BookSourceDedupIntent.CancelDelete -> {
                if (_uiState.value.deletePreview?.executing == true) return
                prepareDeleteJob?.cancel()
                prepareDeleteJob = null
                _uiState.update { it.copy(deletePreview = null) }
            }
            is BookSourceDedupIntent.SelectDeleteTarget -> _uiState.update { state ->
                state.copy(
                    deletePreview = state.deletePreview?.let { preview ->
                        preview.copy(
                            targetsBySource = (preview.targetsBySource + (intent.sourceUrl to intent.targetUrl))
                                .toImmutableMap(),
                        )
                    }
                )
            }
            is BookSourceDedupIntent.SelectDeleteTargetForAll -> _uiState.update { state ->
                state.copy(
                    deletePreview = state.deletePreview?.let { preview ->
                        preview.copy(
                            targetsBySource = preview.items
                                .associate { it.sourceUrl to intent.targetUrl }
                                .toImmutableMap(),
                        )
                    }
                )
            }
            is BookSourceDedupIntent.SetDeleteCookieDecision -> _uiState.update { state ->
                state.copy(
                    deletePreview = state.deletePreview?.copy(cookieDecision = intent.decision)
                )
            }
            is BookSourceDedupIntent.SetDeleteOverwriteConflicts -> _uiState.update { state ->
                state.copy(
                    deletePreview = state.deletePreview?.copy(overwriteDataConflicts = intent.overwrite)
                )
            }
            is BookSourceDedupIntent.SetDeleteUnknownCache -> _uiState.update { state ->
                state.copy(
                    deletePreview = state.deletePreview?.copy(deleteUnknownCache = intent.delete)
                )
            }
            BookSourceDedupIntent.ConfirmDirectDelete -> executeDirectDelete()
            BookSourceDedupIntent.ConfirmMigrateAndDelete -> executeMigrateAndDelete()
            BookSourceDedupIntent.RetryFailedDeletes -> retryFailedDeletes()
            BookSourceDedupIntent.DismissDeleteOutcomes -> _uiState.update {
                it.copy(deletePreview = null)
            }
        }
    }

    private fun prepareDelete(requestedUrls: Set<String>, isSingle: Boolean) {
        if (requestedUrls.isEmpty()) return
        val retainedUrls = _uiState.value.groups
            .flatMap { it.sources }
            .filter { it.isRetained }
            .mapTo(hashSetOf()) { it.sourceUrl }
        val partition = partitionRetainedForDelete(requestedUrls, retainedUrls)
        if (partition.deletableUrls.isEmpty()) {
            val msg = if (isSingle) {
                application.getString(R.string.book_source_dedup_retained_protected)
            } else {
                application.getString(R.string.book_source_dedup_all_retained_skipped)
            }
            _effects.tryEmit(BookSourceDedupEffect.ShowMessage(msg))
            return
        }
        if (partition.skippedRetainedUrls.isNotEmpty()) {
            _effects.tryEmit(
                BookSourceDedupEffect.ShowMessage(
                    application.getString(
                        R.string.book_source_dedup_retained_skipped_count,
                        partition.skippedRetainedUrls.size,
                    )
                )
            )
        }

        val targetIds = partition.deletableUrls.toImmutableSet()
        prepareDeleteJob?.cancel()
        _uiState.update {
            it.copy(deletePreview = BookSourceDeletePreviewState(sourceUrls = targetIds, loading = true))
        }
        prepareDeleteJob = viewModelScope.launch {
            val namesByUrl = bookSourceRepository.getAllPart()
                .associate { it.bookSourceUrl to it.bookSourceName }
            val impacts = deleteImpactUseCase.analyze(targetIds)
            val targets = deleteImpactUseCase.listAvailableTargets(targetIds)
            val fallbackTarget = targets.firstOrNull()?.bookSourceUrl
            val currentGroups = _uiState.value.groups
            val targetsBySource = impacts.associate { impact ->
                val groupRecommended = currentGroups
                    .firstOrNull { group -> group.sources.any { it.sourceUrl == impact.sourceUrl } }
                    ?.recommendedUrl
                    ?.takeIf { it !in targetIds }
                impact.sourceUrl to (groupRecommended ?: fallbackTarget)
            }.toImmutableMap()
            _uiState.update { state ->
                val current = state.deletePreview
                if (current == null || !current.loading || current.sourceUrls != targetIds) {
                    state
                } else {
                    state.copy(
                        deletePreview = BookSourceDeletePreviewState(
                            sourceUrls = targetIds,
                            items = impacts.map { it.toDeleteImpactItemUi(namesByUrl[it.sourceUrl].orEmpty()) }
                                .toImmutableList(),
                            targetOptions = targets.map {
                                BookSourceDeleteTargetOptionUi(it.bookSourceUrl, it.bookSourceName)
                            }.toImmutableList(),
                            targetsBySource = targetsBySource,
                            loading = false,
                        )
                    )
                }
            }
        }
    }

    private fun executeDirectDelete() {
        val preview = _uiState.value.deletePreview ?: return
        if (preview.executing) return
        _uiState.update { it.copy(deletePreview = preview.copy(executing = true)) }
        viewModelScope.launch {
            try {
                val outcomes = safeDeleteUseCase.deleteDirect(preview.sourceUrls)
                val deleted = outcomes.filter { it.deleted }.mapTo(hashSetOf()) { it.sourceUrl }
                _uiState.update { state ->
                    val remainingSelection = (state.selectedSourceUrls - deleted).toImmutableSet()
                    state.copy(
                        selectedSourceUrls = remainingSelection,
                        selectionMode = remainingSelection.isNotEmpty(),
                        deletePreview = if (outcomes.all { it.deleted }) null else {
                            state.deletePreview?.copy(
                                executing = false,
                                outcomes = outcomes.map { it.toUi() }.toImmutableList(),
                            )
                        },
                    )
                }
                refreshPersistedScan()
            } catch (error: Throwable) {
                _uiState.update { state ->
                    state.copy(deletePreview = state.deletePreview?.copy(executing = false))
                }
                _effects.tryEmit(
                    BookSourceDedupEffect.ShowMessage(
                        error.localizedMessage ?: application.getString(R.string.error)
                    )
                )
            }
        }
    }

    private fun executeMigrateAndDelete() {
        val preview = _uiState.value.deletePreview ?: return
        if (preview.executing) return
        _uiState.update { it.copy(deletePreview = preview.copy(executing = true)) }
        viewModelScope.launch {
            try {
                val outcomes = safeDeleteUseCase.migrateAndDelete(
                    sourceUrls = preview.sourceUrls,
                    targetsBySource = preview.targetsBySource,
                    cookieDecision = preview.cookieDecision,
                    overwriteDataConflicts = preview.overwriteDataConflicts,
                    deleteUnknownCache = preview.deleteUnknownCache,
                )
                val deleted = outcomes.filter { it.deleted }.mapTo(hashSetOf()) { it.sourceUrl }
                _uiState.update { state ->
                    val remainingSelection = (state.selectedSourceUrls - deleted).toImmutableSet()
                    state.copy(
                        selectedSourceUrls = remainingSelection,
                        selectionMode = remainingSelection.isNotEmpty(),
                        deletePreview = state.deletePreview?.copy(
                            executing = false,
                            outcomes = outcomes.map { it.toUi() }.toImmutableList(),
                        ),
                    )
                }
                refreshPersistedScan()
            } catch (error: Throwable) {
                _uiState.update { state ->
                    state.copy(deletePreview = state.deletePreview?.copy(executing = false))
                }
                _effects.tryEmit(
                    BookSourceDedupEffect.ShowMessage(
                        error.localizedMessage ?: application.getString(R.string.error)
                    )
                )
            }
        }
    }

    private fun retryFailedDeletes() {
        val preview = _uiState.value.deletePreview ?: return
        val failedUrls = preview.outcomes.filterNot { it.deleted }.mapTo(hashSetOf()) { it.sourceUrl }
        if (failedUrls.isEmpty()) {
            _uiState.update { it.copy(deletePreview = null) }
            return
        }
        prepareDelete(failedUrls, isSingle = failedUrls.size == 1)
    }

    private fun BookSourceCheckOptionsUi.toSettings(): CheckSourceSettings = CheckSourceSettings(
        timeoutMillis = timeoutSeconds * 1000,
        threadCount = threadCount,
        writeSourceComment = writeSourceComment,
        quickMode = quickMode,
        checkDomain = checkDomain,
        checkSearch = checkSearch,
        checkDiscovery = checkDiscovery,
        checkInfo = checkInfo,
        checkCategory = checkCategory,
        checkContent = checkContent,
    ).normalized()
}
