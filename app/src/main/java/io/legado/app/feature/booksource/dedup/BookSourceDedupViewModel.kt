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
import io.legado.app.feature.booksource.delete.BookSourceBookMatchUi
import io.legado.app.domain.usecase.CredentialMigrationDecision
import io.legado.app.domain.usecase.behaviorFingerprint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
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
    private var matchingJob: Job? = null
    private var refreshPersistedJob: Job? = null

    private data class PersistedScanMeta(
        val checkpointAvailable: Boolean = false,
        val incomplete: Boolean = false,
        val hasRecord: Boolean = false,
        val algorithmOutdated: Boolean = false,
        val stale: Boolean = false,
        val verifying: Boolean = false,
    )

    init {
        observeReactiveSources()
        refreshPersistedScan()
    }

    private fun refreshPersistedScan() {
        refreshPersistedJob?.cancel()
        persistedMeta.update { it.copy(verifying = true) }
        refreshPersistedJob = viewModelScope.launch {
            try {
                val snapshot = withContext(Dispatchers.IO) { scanCoordinator.loadPersistedSnapshot() }
                ensureActive()
                persistedGroups.value = snapshot?.groups.orEmpty()
                val signature = snapshot?.sourceSignature.orEmpty()
                persistedMeta.value = PersistedScanMeta(
                    hasRecord = snapshot != null,
                    algorithmOutdated = snapshot?.algorithmOutdated == true,
                    checkpointAvailable = snapshot?.hasCheckpoint == true,
                    incomplete = snapshot != null && !snapshot.algorithmOutdated && (
                        snapshot.status == BookSourceDedupScanRunner.STATUS_CANCELLED ||
                            snapshot.status == BookSourceDedupScanRunner.STATUS_FAILED ||
                            snapshot.status == BookSourceDedupScanRunner.STATUS_RUNNING
                        ),
                    verifying = signature.isNotBlank(),
                )
                initialLoaded.value = true
                if (signature.isNotBlank()) {
                    val stale = scanCoordinator.isSignatureStale(signature)
                    ensureActive()
                    persistedMeta.update { it.copy(stale = stale, verifying = false) }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                initialLoaded.value = true
                persistedMeta.update { it.copy(stale = true, verifying = false) }
                showError(error)
            }
        }
    }

    private fun showError(error: Exception) {
        _effects.tryEmit(BookSourceDedupEffect.ShowMessage(error.localizedMessage ?: application.getString(R.string.error)))
    }

    @OptIn(FlowPreview::class)
    private fun observeReactiveSources() {
        viewModelScope.launch {
            scanCoordinator.errors.collect { error ->
                _effects.tryEmit(BookSourceDedupEffect.ShowMessage(error))
            }
        }
        viewModelScope.launch {
            var lastVersion = scanCoordinator.state.value.version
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
                            persistedMeta.value = PersistedScanMeta(hasRecord = true, verifying = true)
                            persistedGroups.value = coord.completedGroups
                            initialLoaded.value = true
                        }
                        // 重扫期间的变更也必须验签，内存结果仅用于即时展示。
                        refreshPersistedScan()
                    }
                }
            }
        }
        viewModelScope.launch {
            checkGateway.state.map { it.isRunning }.distinctUntilChanged().drop(1).collect { running ->
                if (!running && !scanCoordinator.state.value.isScanning) refreshPersistedScan()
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
                    val remainingSelection = if (rendered.scanning || (rendered.stale && !current.resultsStale)) persistentSetOf<String>() else current.selectedSourceUrls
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
                        hasScanRecord = rendered.hasRecord,
                        scanAlgorithmOutdated = rendered.algorithmOutdated,
                        resultsStale = rendered.stale,
                        verifying = rendered.verifying,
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
        val hasRecord: Boolean,
        val algorithmOutdated: Boolean,
        val stale: Boolean,
        val verifying: Boolean,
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
        // 阶段性候选还未完成唯一分组，只展示上一次完整结果，禁用自动选择与删除。
        val rawGroups = scan.persistedGroups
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
            hasRecord = scan.meta.hasRecord,
            algorithmOutdated = scan.meta.algorithmOutdated,
            stale = scan.meta.stale,
            verifying = scan.meta.verifying || checkState.isRunning,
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

            BookSourceDedupIntent.ClearFilters -> _uiState.update { it.withClearedFilters() }

            BookSourceDedupIntent.ConfirmRescan -> {
                if (_uiState.value.scanning || _uiState.value.initialLoading) return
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

            BookSourceDedupIntent.SelectRedundantKeepingRecommended -> _uiState.update { state ->
                // 只勾选当前筛选结果中的冗余源，替换历史选择，避免与旧选择混合导致误删
                if (!state.canUseRecommendations || scanCoordinator.state.value.isScanning) return@update state
                val redundant = selectRedundantKeepingRecommended(state.visibleGroups)
                state.copy(
                    selectionMode = redundant.isNotEmpty(),
                    selectedSourceUrls = redundant.toImmutableSet(),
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

            BookSourceDedupIntent.InspectSources -> {
                if (scanCoordinator.state.value.isScanning) return
                prepareDeleteJob?.cancel()
                prepareDeleteJob = viewModelScope.launch {
                    try {
                        val options = bookSourceRepository.getAllPart().map {
                            BookSourceDeleteTargetOptionUi(it.bookSourceUrl, it.bookSourceName)
                        }.toImmutableList()
                        ensureActive()
                        _uiState.update { it.copy(inspectOptions = options) }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        showError(error)
                    }
                }
            }
            BookSourceDedupIntent.DismissInspect -> _uiState.update { it.copy(inspectOptions = null) }
            is BookSourceDedupIntent.PrepareDelete -> prepareDelete(setOf(intent.sourceUrl))
            is BookSourceDedupIntent.PrepareDeleteBatch -> prepareDelete(intent.sourceUrls)
            BookSourceDedupIntent.CancelDelete, BookSourceDedupIntent.DismissDeleteOutcomes -> {
                if (_uiState.value.deletePreview?.executing == true) return
                prepareDeleteJob?.cancel()
                matchingJob?.cancel()
                _uiState.update { it.copy(deletePreview = null) }
            }
            is BookSourceDedupIntent.SelectDeleteTarget -> editPreview {
                it.selectTarget(intent.sourceUrl, intent.targetUrl)
            }
            is BookSourceDedupIntent.SelectDeleteTargetForAll -> editPreview {
                it.selectTarget(null, intent.targetUrl)
            }
            is BookSourceDedupIntent.SelectBookTarget -> editPreview { preview ->
                val source = preview.matches.firstOrNull { it.bookUrl == intent.bookUrl } ?: return@editPreview preview
                val targets = if (preview.targetsBySource[source.sourceUrl] == null) {
                    (preview.targetsBySource + (source.sourceUrl to intent.targetUrl)).toImmutableMap()
                } else preview.targetsBySource
                preview.copy(
                    targetsBySource = targets,
                    matches = preview.matches.map {
                        if (it.bookUrl == intent.bookUrl) it.copy(targetUrl = intent.targetUrl, verified = false) else it
                    }.toImmutableList(),
                    credentialDecision = CredentialMigrationDecision.Unspecified,
                    overwriteDataConflicts = false,
                )
            }
            BookSourceDedupIntent.MatchBooks -> matchBooks()
            BookSourceDedupIntent.CancelMatching -> {
                matchingJob?.cancel()
                _uiState.update { it.copy(deletePreview = it.deletePreview?.copy(matching = false)) }
            }
            is BookSourceDedupIntent.SetCredentials -> editPreview { it.copy(credentialDecision = intent.decision) }
            is BookSourceDedupIntent.SetDeleteCookieDecision -> editPreview { it.copy(cookieDecision = intent.decision) }
            is BookSourceDedupIntent.SetDeleteOverwriteConflicts -> editPreview {
                it.copy(overwriteDataConflicts = intent.overwrite)
            }
            is BookSourceDedupIntent.SetDeleteUnknownCache -> editPreview { it.copy(deleteUnknownCache = intent.delete) }
            BookSourceDedupIntent.ConfirmDirectDelete -> executeDelete(migrate = false)
            BookSourceDedupIntent.ConfirmMigrateAndDelete -> executeDelete(migrate = true)
            BookSourceDedupIntent.RetryFailedDeletes -> {
                val previous = _uiState.value.deletePreview ?: return
                val failed = previous.outcomes.filterNot { it.deleted }.mapTo(hashSetOf()) { it.sourceUrl }
                prepareDelete(failed, previous)
            }
        }
    }

    private fun editPreview(transform: (BookSourceDeletePreviewState) -> BookSourceDeletePreviewState) {
        _uiState.update { state ->
            val preview = state.deletePreview ?: return@update state
            if (preview.loading || preview.executing || preview.matching || preview.outcomes.isNotEmpty()) state
            else state.copy(deletePreview = transform(preview))
        }
    }

    private fun prepareDelete(requestedUrls: Set<String>, retry: BookSourceDeletePreviewState? = null) {
        if (requestedUrls.isEmpty() || scanCoordinator.state.value.isScanning) return
        if (_uiState.value.deletePreview?.executing == true) return
        prepareDeleteJob?.cancel()
        matchingJob?.cancel()
        _uiState.update {
            it.copy(
                inspectOptions = null,
                deletePreview = BookSourceDeletePreviewState(sourceUrls = requestedUrls.toImmutableSet()),
            )
        }
        prepareDeleteJob = viewModelScope.launch {
            try {
                // 检查入口也能选择非重复源，保护范围不能仅取自当前分组。
                val retained = governancePreferences.state.first().retainedSourceUrls
                val partition = partitionRetainedForDelete(requestedUrls, retained)
                val targetIds = partition.deletableUrls.toImmutableSet()
                if (partition.skippedRetainedUrls.isNotEmpty()) {
                    val message = when {
                        requestedUrls.size == 1 -> application.getString(R.string.book_source_dedup_retained_protected)
                        targetIds.isEmpty() -> application.getString(R.string.book_source_dedup_all_retained_skipped)
                        else -> application.getString(
                            R.string.book_source_dedup_retained_skipped_count, partition.skippedRetainedUrls.size
                        )
                    }
                    _effects.tryEmit(BookSourceDedupEffect.ShowMessage(message))
                    if (targetIds.isEmpty()) {
                        _uiState.update { it.copy(deletePreview = null) }
                        return@launch
                    }
                }
                val names = bookSourceRepository.getAllPart().associate { it.bookSourceUrl to it.bookSourceName }
                val items = deleteImpactUseCase.analyze(targetIds).map {
                    it.toDeleteImpactItemUi(names[it.sourceUrl].orEmpty())
                }.toImmutableList()
                val targets = if (items.any { it.hasImpact }) {
                    withContext(Dispatchers.Default) {
                        deleteImpactUseCase.listAvailableTargets(targetIds).map {
                            BookSourceDeleteTargetOptionUi(it.bookSourceUrl, it.bookSourceName, it.behaviorFingerprint())
                        }.toImmutableList()
                    }
                } else kotlinx.collections.immutable.persistentListOf()
                val available = targets.mapTo(hashSetOf()) { it.sourceUrl }
                val oldChoices = items.filter { it.hasImpact }.mapNotNull { item ->
                    retry?.targetsBySource?.get(item.sourceUrl)?.takeIf { it in available }?.let { item.sourceUrl to it }
                }.toMap().toImmutableMap()
                ensureActive()
                val preview = BookSourceDeletePreviewState(
                    sourceUrls = targetIds,
                    items = items,
                    targetOptions = targets,
                    targetsBySource = oldChoices,
                    loading = false,
                )
                _uiState.update { it.copy(deletePreview = preview) }
                if (retry != null && retry.targetsBySource.isNotEmpty() && items.any { it.referencedBookCount > 0 }) {
                    matchBooks()
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                _uiState.update { it.copy(deletePreview = null) }
                showError(error)
            }
        }
    }

    private fun matchBooks() {
        val state = _uiState.value
        val preview = state.deletePreview ?: return
        if (preview.loading || preview.executing || preview.matching || preview.targetOptions.isEmpty()) return
        val preferred = buildMap<String, String?> {
            if (state.canUseRecommendations) {
                state.groups.forEach { group ->
                    if (group.recommendedUrl !in preview.sourceUrls) {
                        group.sources.forEach { put(it.sourceUrl, group.recommendedUrl) }
                    }
                }
            }
            putAll(preview.targetsBySource)
        }
        matchingJob?.cancel()
        _uiState.update { it.copy(deletePreview = preview.copy(matching = true, progressTotal = 0)) }
        matchingJob = viewModelScope.launch {
            try {
                val matches = safeDeleteUseCase.smartMatch(preview.sourceUrls, preferred) { current, total, name ->
                    ensureActive()
                    updateProgress(current, total, name)
                }.map { BookSourceBookMatchUi(it.sourceUrl, it.bookUrl, it.name, it.author, it.targetUrl) }
                ensureActive()
                // 书籍逐本选择。源级变量默认跟随匹配书籍最多的目标，仍需展示给用户确认。
                val targets = preview.targetsBySource.toMutableMap()
                matches.groupBy { it.sourceUrl }.forEach { (source, results) ->
                    targets[source] = results.mapNotNull { it.targetUrl }.groupingBy { it }.eachCount()
                        .maxByOrNull { it.value }?.key
                }
                _uiState.update {
                    it.copy(deletePreview = preview.copy(
                        matches = matches.toImmutableList(),
                        targetsBySource = targets.toImmutableMap(),
                        overwriteDataConflicts = false,
                        credentialDecision = CredentialMigrationDecision.Unspecified,
                        cookieDecision = io.legado.app.domain.usecase.CookieMigrationDecision.Keep,
                    ))
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                _uiState.update { it.copy(deletePreview = preview) }
                showError(error)
            }
        }
    }

    private fun updateProgress(current: Int, total: Int, name: String) {
        _uiState.update { state ->
            val preview = state.deletePreview ?: return@update state
            if (!preview.executing && !preview.matching) return@update state
            state.copy(deletePreview = preview.copy(
                progressCurrent = current, progressTotal = total, progressSourceName = name,
            ))
        }
    }

    private fun executeDelete(migrate: Boolean) {
        val preview = _uiState.value.deletePreview ?: return
        if (preview.loading || preview.executing || preview.matching || preview.outcomes.isNotEmpty()) return
        if (migrate && !preview.canConfirmMigrate) return
        _uiState.update {
            it.copy(deletePreview = preview.copy(
                executing = true, progressCurrent = 0, progressTotal = preview.sourceUrls.size, progressSourceName = "",
            ))
        }
        val namesByUrl = preview.items.associate { it.sourceUrl to it.sourceName }
        val revisions = preview.items.associate { it.sourceUrl to it.revision }
        val progress = { current: Int, total: Int, url: String -> updateProgress(current, total, namesByUrl[url] ?: url) }
        viewModelScope.launch {
            try {
                val outcomes = if (migrate) {
                    safeDeleteUseCase.migrateAndDelete(
                        sourceUrls = preview.sourceUrls,
                        targetsBySource = preview.targetsBySource,
                        targetsByBook = preview.matches.associate { it.bookUrl to it.targetUrl },
                        expectedRevisions = revisions,
                        expectedTargetFingerprints = preview.targetOptions.associate { it.sourceUrl to it.fingerprint },
                        credentialDecision = preview.credentialDecision,
                        cookieDecision = preview.cookieDecision,
                        overwriteDataConflicts = preview.overwriteDataConflicts,
                        deleteUnknownCache = preview.deleteUnknownCache,
                        onSourceProgress = progress,
                    )
                } else {
                    safeDeleteUseCase.deleteDirect(
                        sourceUrls = preview.sourceUrls, expectedRevisions = revisions, onSourceProgress = progress,
                    )
                }
                val deleted = outcomes.filter { it.deleted }.mapTo(hashSetOf()) { it.sourceUrl }
                _uiState.update { state ->
                    val remaining = (state.selectedSourceUrls - deleted).toImmutableSet()
                    state.copy(
                        selectedSourceUrls = remaining,
                        selectionMode = remaining.isNotEmpty(),
                        deletePreview = if (!migrate && outcomes.all { it.deleted }) null else {
                            preview.copy(outcomes = outcomes.map { it.toUi() }.toImmutableList())
                        },
                    )
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                _uiState.update { it.copy(deletePreview = preview) }
                showError(error)
            } finally {
                refreshPersistedScan()
            }
        }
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
