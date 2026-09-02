package io.legado.app.ui.book.source.dedup

import android.app.Application
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.legado.app.R
import io.legado.app.data.AppDatabase
import io.legado.app.data.repository.BookSourceRepository
import io.legado.app.domain.gateway.BookSourceCheckGateway
import io.legado.app.domain.gateway.CheckSourceSettingsGateway
import io.legado.app.domain.usecase.BookSourceDedupUseCase
import io.legado.app.domain.usecase.BookSourceMatchType
import io.legado.app.domain.usecase.ChangeBookSourceUseCase
import io.legado.app.domain.usecase.ChangeSourceMigrationOptions
import io.legado.app.domain.usecase.SourceDataMigrationDecision
import io.legado.app.domain.usecase.unresolvedMigrationConflictKeys
import io.legado.app.domain.usecase.UnknownCacheMigrationDecision
import io.legado.app.domain.usecase.FileCacheMigrationDecision
import io.legado.app.ui.book.source.manage.BookSourceDeletePreviewUi
import io.legado.app.ui.book.source.manage.BookSourceDedupGroupUi
import io.legado.app.ui.book.source.manage.BookSourceDedupSourceUi
import io.legado.app.ui.book.source.manage.toSettings
import io.legado.app.data.repository.behaviorFingerprint
import kotlinx.collections.immutable.toImmutableList
import kotlinx.collections.immutable.toImmutableSet
import kotlinx.collections.immutable.toImmutableMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * 书源去重页面的状态协调器：负责扫描候选、响应用户选择，并串联检查与数据迁移。
 * 去重判断由 [BookSourceDedupUseCase] 完成，本类只维护页面状态和一次性副作用。
 */
class BookSourceDedupViewModel(
    private val application: Application,
    private val database: AppDatabase,
    private val repository: BookSourceRepository,
    private val checkGateway: BookSourceCheckGateway,
    private val checkSettingsGateway: CheckSourceSettingsGateway,
    private val dedupUseCase: BookSourceDedupUseCase,
    private val changeBookSourceUseCase: ChangeBookSourceUseCase,
) : ViewModel() {
    private val _uiState = MutableStateFlow(BookSourceDedupUiState())
    val uiState = _uiState.asStateFlow()

    private val _effects = MutableSharedFlow<BookSourceDedupEffect>(extraBufferCapacity = 8)
    val effects = _effects.asSharedFlow()
    private var scanJob: Job? = null
    private var scanEnabled = true

    private val retained = MutableStateFlow<Set<String>>(emptySet())
    private val ignored = MutableStateFlow<Set<String>>(emptySet())
    private val ignoredGroupIds = MutableStateFlow<Set<String>>(emptySet())
    private val preferenceStore = application.getSharedPreferences("book_source_dedup", android.content.Context.MODE_PRIVATE)

    init {
        retained.value = preferenceStore.getStringSet("retained", emptySet()).orEmpty()
        ignored.value = preferenceStore.getStringSet("ignored", emptySet()).orEmpty()
        ignoredGroupIds.value = preferenceStore.getStringSet("ignored_groups", emptySet()).orEmpty()
        scan()
        viewModelScope.launch {
            _uiState.update { it.copy(checkOptions = checkSettingsGateway.currentSettings.toUiOptions()) }
            var previousState = checkGateway.state.value
            checkGateway.state.collect { state ->
                _uiState.update {
                    it.copy(
                        checkProgress = if (state.isRunning) application.getString(
                            R.string.progress_show,
                            state.currentSourceName,
                            state.completed,
                            state.total,
                        ) else null,
                    )
                }
                if (shouldRescanAfterCheckState(previousState, state) && scanEnabled) scan()
                previousState = state
            }
        }
        viewModelScope.launch {
            // 编辑页保存后书源仓库会发出新列表，返回去重页时自动重新计算所有关系。
            repository.flowAll().drop(1).collect {
                if (scanEnabled) scan()
            }
        }
    }

    /** 统一处理页面意图，保证扫描、选择、删除和迁移都经过同一入口。 */
    fun onIntent(intent: BookSourceDedupIntent) {
        when (intent) {
            BookSourceDedupIntent.Scan -> {
                scanEnabled = true
                scan()
            }
            BookSourceDedupIntent.StopScan -> stopScan()
            is BookSourceDedupIntent.SetSearchQuery -> _uiState.update { state ->
                val visible = visibleBookSourceDedupUrls(state.groups, state.filter, intent.query)
                state.copy(
                    searchQuery = intent.query,
                    selectedSourceUrls = state.selectedSourceUrls.intersect(visible).toImmutableSet(),
                )
            }
            BookSourceDedupIntent.ToggleSearch -> _uiState.update { it.copy(searchVisible = !it.searchVisible) }
            BookSourceDedupIntent.MarkResultsStale -> _uiState.update { it.copy(resultsStale = true) }
            is BookSourceDedupIntent.OpenCheck -> _uiState.update { it.copy(checkSourceUrls = intent.sourceUrls) }
            BookSourceDedupIntent.ToggleSelectionMode -> _uiState.update {
                it.copy(selectionMode = !it.selectionMode, selectedSourceUrls = kotlinx.collections.immutable.persistentSetOf())
            }
            is BookSourceDedupIntent.SetSelection -> _uiState.update {
                it.copy(
                    selectionMode = intent.sourceUrls.isNotEmpty(),
                    selectedSourceUrls = intent.sourceUrls,
                )
            }
            is BookSourceDedupIntent.ToggleSelection -> _uiState.update { state ->
                val selected = state.selectedSourceUrls.toMutableSet().apply {
                    if (!add(intent.sourceUrl)) remove(intent.sourceUrl)
                }
                state.copy(
                    selectionMode = selected.isNotEmpty(),
                    selectedSourceUrls = selected.toImmutableSet(),
                )
            }
            BookSourceDedupIntent.SelectVisible -> _uiState.update { state ->
                val visible = visibleBookSourceDedupUrls(state.groups, state.filter, state.searchQuery)
                state.copy(
                    selectionMode = visible.isNotEmpty(),
                    selectedSourceUrls = selectVisibleBookSourceDedupUrls(visible, state.selectedSourceUrls),
                )
            }
            is BookSourceDedupIntent.SetCheckOptions -> _uiState.update { it.copy(checkOptions = intent.options) }
            BookSourceDedupIntent.CloseCheck -> _uiState.update { it.copy(checkSourceUrls = null) }
            is BookSourceDedupIntent.StartCheck -> startCheck(intent)
            BookSourceDedupIntent.CancelCheck -> _effects.tryEmit(BookSourceDedupEffect.CancelCheck)
            is BookSourceDedupIntent.SetFilter -> _uiState.update { state ->
                val visible = visibleBookSourceDedupUrls(state.groups, intent.matchType, state.searchQuery)
                state.copy(
                    filter = intent.matchType,
                    selectedSourceUrls = state.selectedSourceUrls.intersect(visible).toImmutableSet(),
                )
            }
            is BookSourceDedupIntent.SetSort -> _uiState.update { it.copy(sort = intent.sort) }
            is BookSourceDedupIntent.SetEnabled -> setEnabled(intent.sourceUrl, intent.enabled)
            is BookSourceDedupIntent.SetEnabledBatch -> viewModelScope.launch(Dispatchers.IO) {
                intent.sourceUrls.forEach { repository.setEnabled(it, intent.enabled) }
                scan()
            }
            is BookSourceDedupIntent.ToggleRetained -> {
                retained.update { it.toggle(intent.sourceUrl) }
                persistMarks()
                updateGroupFlags()
            }
            is BookSourceDedupIntent.SetRetainedBatch -> {
                retained.update { current ->
                    current.toMutableSet().apply {
                        if (intent.retained) addAll(intent.sourceUrls) else removeAll(intent.sourceUrls)
                    }
                }
                persistMarks()
                updateGroupFlags()
            }
            is BookSourceDedupIntent.ToggleIgnored -> {
                val groupId = _uiState.value.groups.firstOrNull { group ->
                    group.sources.any { it.sourceUrl == intent.sourceUrl }
                }?.groupId
                if (!groupId.isNullOrBlank()) ignoredGroupIds.update { it.toggle(groupId) }
                else ignored.update { it.toggle(intent.sourceUrl) }
                persistMarks()
                updateGroupFlags()
            }
            is BookSourceDedupIntent.SetIgnoredBatch -> {
                val groups = _uiState.value.groups.filter { group ->
                    group.sources.any { it.sourceUrl in intent.sourceUrls }
                }.map { it.groupId }.filter(String::isNotBlank).toSet()
                ignoredGroupIds.update { current -> current.toMutableSet().apply {
                    if (intent.ignored) addAll(groups) else removeAll(groups)
                } }
                persistMarks()
                updateGroupFlags()
            }
            is BookSourceDedupIntent.PrepareDelete -> prepareDelete(intent.sourceUrl)
            is BookSourceDedupIntent.PrepareDeleteBatch -> prepareDeleteBatch(intent.sourceUrls)
            BookSourceDedupIntent.CancelDelete -> _uiState.update { it.copy(deletePreview = null) }
            BookSourceDedupIntent.ConfirmDirectDelete -> confirmDirectDelete()
            BookSourceDedupIntent.ConfirmKeepUnknownCache -> _uiState.update {
                val preview = it.deletePreview
                it.copy(
                    deletePreview = preview?.copy(keepUnknownCacheConfirmed = true),
                    confirmedUnknownCacheSourceUrls = (
                        it.confirmedUnknownCacheSourceUrls + preview?.sourceUrls.orEmpty()
                    ).toImmutableSet(),
                )
            }
            BookSourceDedupIntent.ConfirmDeleteUnknownCache -> _uiState.update {
                val preview = it.deletePreview
                it.copy(
                    deletePreview = preview?.copy(keepUnknownCacheConfirmed = true),
                    deletedUnknownCacheSourceUrls = (
                        it.deletedUnknownCacheSourceUrls + preview?.sourceUrls.orEmpty()
                    ).toImmutableSet(),
                )
            }
            is BookSourceDedupIntent.SetUnknownCacheDecision -> _uiState.update { state ->
                val current = state.unknownCacheDecisionsBySource[intent.sourceUrl].orEmpty()
                state.copy(
                    unknownCacheDecisionsBySource = (
                        state.unknownCacheDecisionsBySource +
                            (intent.sourceUrl to (current + (intent.key to intent.decision)).toImmutableMap())
                        ).toImmutableMap(),
                )
            }
            is BookSourceDedupIntent.SetUnknownFileCacheDecision -> _uiState.update { state ->
                val current = state.unknownFileCacheDecisionsBySource[intent.sourceUrl].orEmpty()
                state.copy(
                    unknownFileCacheDecisionsBySource = (
                        state.unknownFileCacheDecisionsBySource +
                            (intent.sourceUrl to (current + (intent.path to intent.decision)).toImmutableMap())
                        ).toImmutableMap(),
                )
            }
            BookSourceDedupIntent.ConfirmKeepCookie -> _uiState.update {
                val preview = it.deletePreview
                it.copy(
                    confirmedCookieSourceUrls = (
                        it.confirmedCookieSourceUrls + preview?.sourceUrls.orEmpty()
                    ).toImmutableSet(),
                )
            }
            BookSourceDedupIntent.ConfirmCopyCookie -> _uiState.update {
                val preview = it.deletePreview
                it.copy(
                    confirmedCookieSourceUrls = (
                        it.confirmedCookieSourceUrls + preview?.sourceUrls.orEmpty()
                    ).toImmutableSet(),
                    copyCookieSourceUrls = (
                        it.copyCookieSourceUrls + preview?.sourceUrls.orEmpty()
                    ).toImmutableSet(),
                )
            }
            BookSourceDedupIntent.ConfirmDeleteCookie -> _uiState.update {
                val preview = it.deletePreview
                if (preview?.sharedCookieSourceUrls?.isNotEmpty() == true &&
                    preview.sourceUrls.any { url -> url !in it.confirmedSharedCookieDeleteSourceUrls }
                ) {
                    return@update it.copy(
                        confirmedSharedCookieDeleteSourceUrls = (
                            it.confirmedSharedCookieDeleteSourceUrls + preview.sourceUrls
                        ).toImmutableSet(),
                    )
                }
                it.copy(
                    confirmedCookieSourceUrls = (it.confirmedCookieSourceUrls + preview?.sourceUrls.orEmpty()).toImmutableSet(),
                    deleteCookieSourceUrls = (it.deleteCookieSourceUrls + preview?.sourceUrls.orEmpty()).toImmutableSet(),
                )
            }
            BookSourceDedupIntent.ConfirmChangeSourceDelete -> confirmChangeSourceDelete()
            is BookSourceDedupIntent.RetryMigration -> retryMigration(intent.sourceUrl)
            is BookSourceDedupIntent.RetryMigrationKeepTargetData -> retryMigration(intent.sourceUrl, keepTargetData = true)
            is BookSourceDedupIntent.ConfirmKeepTargetDataKey -> _uiState.update { state ->
                val confirmed = (state.confirmedTargetDataKeysBySource[intent.sourceUrl].orEmpty() + intent.key)
                    .toImmutableSet()
                state.copy(
                    confirmedTargetDataKeysBySource = (
                        state.confirmedTargetDataKeysBySource + (intent.sourceUrl to confirmed)
                    ).toImmutableMap(),
                )
            }
            is BookSourceDedupIntent.ConfirmUseSourceDataKey -> _uiState.update { state ->
                val confirmed = (state.confirmedTargetDataKeysBySource[intent.sourceUrl].orEmpty() + intent.key).toImmutableSet()
                val overwrite = (state.overwriteTargetDataKeysBySource[intent.sourceUrl].orEmpty() + intent.key).toImmutableSet()
                state.copy(
                    confirmedTargetDataKeysBySource = (state.confirmedTargetDataKeysBySource + (intent.sourceUrl to confirmed)).toImmutableMap(),
                    overwriteTargetDataKeysBySource = (state.overwriteTargetDataKeysBySource + (intent.sourceUrl to overwrite)).toImmutableMap(),
                )
            }
            is BookSourceDedupIntent.ConfirmKeepBothSourceDataKey -> _uiState.update { state ->
                val confirmed = (state.confirmedTargetDataKeysBySource[intent.sourceUrl].orEmpty() + intent.key).toImmutableSet()
                val keepBoth = (state.keepBothTargetDataKeysBySource[intent.sourceUrl].orEmpty() + intent.key).toImmutableSet()
                state.copy(
                    confirmedTargetDataKeysBySource = (state.confirmedTargetDataKeysBySource + (intent.sourceUrl to confirmed)).toImmutableMap(),
                    keepBothTargetDataKeysBySource = (state.keepBothTargetDataKeysBySource + (intent.sourceUrl to keepBoth)).toImmutableMap(),
                )
            }
            is BookSourceDedupIntent.ConfirmSkipSourceDataKey -> _uiState.update { state ->
                val confirmed = (state.confirmedTargetDataKeysBySource[intent.sourceUrl].orEmpty() + intent.key).toImmutableSet()
                val skipped = (state.skipTargetDataKeysBySource[intent.sourceUrl].orEmpty() + intent.key).toImmutableSet()
                state.copy(
                    confirmedTargetDataKeysBySource = (state.confirmedTargetDataKeysBySource + (intent.sourceUrl to confirmed)).toImmutableMap(),
                    skipTargetDataKeysBySource = (state.skipTargetDataKeysBySource + (intent.sourceUrl to skipped)).toImmutableMap(),
                )
            }
            BookSourceDedupIntent.DismissMigrationResults -> _uiState.update {
                it.copy(migrationResults = kotlinx.collections.immutable.persistentListOf())
            }
            is BookSourceDedupIntent.SelectDeleteTarget -> _uiState.update {
                it.copy(deletePreview = it.deletePreview?.copy(recommendedTargetSourceUrl = intent.sourceUrl))
            }
            is BookSourceDedupIntent.SelectDeleteTargetForSource -> _uiState.update {
                it.copy(deletePreview = it.deletePreview?.copy(
                    migrationTargets = (it.deletePreview.migrationTargets + (intent.sourceUrl to intent.targetUrl)).toImmutableMap(),
                    recommendedTargetSourceUrl = intent.targetUrl,
                ))
            }
        }
    }

    private fun startCheck(intent: BookSourceDedupIntent.StartCheck) {
        _uiState.update {
            it.copy(
                checkSourceUrls = null,
                checkOptions = intent.options,
            )
        }
        viewModelScope.launch(Dispatchers.IO) {
            checkSettingsGateway.update(intent.options.toSettings())
            _effects.emit(BookSourceDedupEffect.StartCheck(intent.sourceUrls, intent.keyword))
        }
    }

    /** 在后台重新计算候选组；旧扫描未结束时由 [scanJob] 负责取消/替换。 */
    private fun scan() {
        if (!scanEnabled || scanJob?.isActive == true || _uiState.value.scanning) return
        _uiState.update { it.copy(scanning = true) }
        scanJob = viewModelScope.launch(Dispatchers.IO) {
            try {
                val existingUrls = database.bookSourceDao.all.map { it.bookSourceUrl }.toSet()
                retained.update { it.intersect(existingUrls) }
                ignored.update { it.intersect(existingUrls) }
                persistMarks()
                val checkState = checkGateway.state.value
                val stale = database.bookSourceDao.all.any { source ->
                    checkState.results[source.bookSourceUrl]?.let { result ->
                        result.sourceFingerprint != null &&
                            result.sourceFingerprint != source.behaviorFingerprint()
                    } == true
                }
                runCatching { dedupUseCase.scan(checkState) }
                .onSuccess { groups ->
                    _uiState.update { state ->
                        val mappedGroups = groups.map { group ->
                            BookSourceDedupGroupUi(
                                groupId = stableCandidateGroupId(group.matchType, group.sources.map { it.source.bookSourceUrl }),
                                matchType = group.matchType,
                                sources = group.sources.map { profile ->
                                    BookSourceDedupSourceUi(
                                        sourceUrl = profile.source.bookSourceUrl,
                                        name = profile.source.bookSourceName,
                                        enabled = profile.source.enabled,
                                        referencedBookCount = profile.referencedBookCount,
                                        score = profile.score,
                                        availabilityScore = profile.availabilityScore,
                                        retentionValue = profile.retentionValue,
                                        evidenceTypes = profile.evidenceTypes.toImmutableList(),
                                        relationshipEvidence = profile.relationshipEvidence.toImmutableList(),
                                        availabilityCapabilities = profile.availabilityCapabilities.toImmutableList(),
                                        reasons = profile.reasons.toImmutableList(),
                                        hasCookie = profile.hasCookie,
                                        hasVariablesOrCache = profile.hasVariablesOrCache,
                                        rules = profile.rules,
                                        retained = profile.source.bookSourceUrl in retained.value,
                                    )
                                }.toImmutableList(),
                                recommendedSourceUrl = group.recommendation.sourceUrl,
                                ignored = stableCandidateGroupId(group.matchType, group.sources.map { it.source.bookSourceUrl }) in ignoredGroupIds.value,
                            )
                        }.toImmutableList()
                        val effectiveFilter = state.filter?.takeIf { filter -> mappedGroups.any { it.matchType == filter } }
                        state.copy(
                            groups = mappedGroups,
                            filter = effectiveFilter,
                            selectedSourceUrls = state.selectedSourceUrls
                                .intersect(visibleBookSourceDedupUrls(mappedGroups.toImmutableList(), effectiveFilter, state.searchQuery))
                                .toImmutableSet(),
                            scanning = false,
                            resultsStale = stale,
                        )
                    }
                }
                .onFailure {
                    _effects.tryEmit(
                        BookSourceDedupEffect.ShowMessage(
                            application.getString(R.string.book_source_duplicate_scan_failed)
                        )
                    )
                }
            } finally {
                _uiState.update { it.copy(scanning = false) }
                scanJob = null
            }
        }
    }

    private fun stopScan() {
        scanEnabled = false
        scanJob?.cancel()
        scanJob = null
        _uiState.update { it.copy(scanning = false) }
    }

    private fun setEnabled(sourceUrl: String, enabled: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            repository.setEnabled(sourceUrl, enabled)
            scan()
        }
    }

    private fun updateGroupFlags() {
        _uiState.update { state ->
            state.copy(groups = state.groups.map { group ->
                group.copy(
                    ignored = group.groupId in ignoredGroupIds.value,
                    sources = group.sources.map { source ->
                        source.copy(retained = source.sourceUrl in retained.value)
                    }.toImmutableList(),
                )
            }.toImmutableList())
        }
    }

    private fun persistMarks() {
        preferenceStore.edit()
            .putStringSet("retained", retained.value)
            .putStringSet("ignored", ignored.value)
            .putStringSet("ignored_groups", ignoredGroupIds.value)
            .apply()
    }

    private fun prepareDelete(sourceUrl: String) {
        viewModelScope.launch(Dispatchers.IO) {
            _uiState.update {
                it.copy(deletePreview = BookSourceDeletePreviewUi(
                    sourceUrls = setOf(sourceUrl).toImmutableSet(), loading = true
                ))
            }
            val preview = dedupUseCase.previewDelete(sourceUrl)
            if (preview == null) {
                _uiState.update { it.copy(deletePreview = null) }
                return@launch
            }
            val group = _uiState.value.groups.firstOrNull { group ->
                group.matchType == BookSourceMatchType.NormalizedUrl &&
                    group.sources.any { it.sourceUrl == sourceUrl }
            }
            val targets = group?.sources.orEmpty().map { it.sourceUrl }
                .filterNot { it == sourceUrl }.distinct()
            val preferred = targets.firstOrNull { it in retained.value }
                ?: group?.recommendedSourceUrl?.takeUnless { it == sourceUrl }
            _uiState.update {
                it.copy(deletePreview = BookSourceDeletePreviewUi(
                    sourceUrls = setOf(sourceUrl).toImmutableSet(),
                    referencedBookCount = preview.referencedBooks.size,
                    hasCookie = preview.hasCookie,
                    hasVariablesOrCache = preview.hasVariablesOrCache,
                    cookieUrls = preview.cookieUrls.toImmutableList(),
                    sharedCookieSourceUrls = preview.sharedCookieSourceUrls.toImmutableList(),
                    sourceDataKeys = preview.sourceDataKeys.toImmutableList(),
                    sourceDataItems = preview.sourceDataItems.toImmutableList(),
                    unknownSourceDataItems = preview.unknownSourceDataItems.toImmutableList(),
                    fileCacheItems = preview.fileCacheItems.toImmutableList(),
                    unknownFileCacheItems = preview.unknownFileCacheItems.toImmutableList(),
                    recommendedTargetSourceUrl = preferred,
                    targetSourceUrls = targets.toImmutableList(),
                ))
            }
        }
    }

    private fun prepareDeleteBatch(sourceUrls: Set<String>) {
        if (sourceUrls.isEmpty()) return
        viewModelScope.launch(Dispatchers.IO) {
            val previews = sourceUrls.mapNotNull { dedupUseCase.previewDelete(it) }
            if (previews.isEmpty()) return@launch
            val targets = _uiState.value.groups
                .flatMap { group -> group.sources.map { source -> source.sourceUrl } }
                .filterNot { it in sourceUrls }
                .distinct()
            _uiState.update {
                it.copy(deletePreview = BookSourceDeletePreviewUi(
                    sourceUrls = sourceUrls.toImmutableSet(),
                    referencedBookCount = previews.sumOf { preview -> preview.referencedBooks.size },
                    hasCookie = previews.any { preview -> preview.hasCookie },
                    hasVariablesOrCache = previews.any { preview -> preview.hasVariablesOrCache },
                    cookieUrls = previews.flatMap { it.cookieUrls }.distinct().toImmutableList(),
                    sharedCookieSourceUrls = previews.flatMap { it.sharedCookieSourceUrls }.distinct().toImmutableList(),
                    sourceDataKeys = previews.flatMap { it.sourceDataKeys }.distinct().toImmutableList(),
                    sourceDataItems = previews.flatMap { it.sourceDataItems }.toImmutableList(),
                    unknownSourceDataItems = previews.flatMap { it.unknownSourceDataItems }.toImmutableList(),
                    fileCacheItems = previews.flatMap { it.fileCacheItems }.toImmutableList(),
                    unknownFileCacheItems = previews.flatMap { it.unknownFileCacheItems }.toImmutableList(),
                    targetSourceUrls = targets.toImmutableList(),
                    migrationTargets = sourceUrls.associateWith { null }.toImmutableMap(),
                    loading = false,
                ))
            }
        }
    }

    private fun confirmDirectDelete() {
        val preview = _uiState.value.deletePreview ?: return
        if ((preview.hasCookie && preview.sourceUrls.any { it !in _uiState.value.confirmedCookieSourceUrls }) ||
            preview.sourceDataItems.isNotEmpty() || preview.referencedBookCount > 0 ||
            ((preview.unknownSourceDataItems.isNotEmpty() || preview.unknownFileCacheItems.isNotEmpty()) &&
                !preview.keepUnknownCacheConfirmed)
        ) {
            viewModelScope.launch {
                _effects.emit(BookSourceDedupEffect.ShowMessage(application.getString(R.string.book_source_delete_change_incomplete, 0, 0)))
            }
            return
        }
        val ids = preview.sourceUrls
        viewModelScope.launch(Dispatchers.IO) {
            scanJob?.cancel()
            scanJob = null
            repository.deleteSourceParts(ids.mapNotNull { repository.getBookSourcePart(it) })
            checkGateway.clearResults(ids)
            _uiState.update {
                val selected = (it.selectedSourceUrls - ids).toImmutableSet()
                it.copy(
                    deletePreview = null,
                    selectionMode = selected.isNotEmpty(),
                    selectedSourceUrls = selected,
                    confirmedUnknownCacheSourceUrls = (it.confirmedUnknownCacheSourceUrls - ids).toImmutableSet(),
                    deletedUnknownCacheSourceUrls = (it.deletedUnknownCacheSourceUrls - ids).toImmutableSet(),
                    unknownCacheDecisionsBySource = (it.unknownCacheDecisionsBySource - ids).toImmutableMap(),
                    unknownFileCacheDecisionsBySource = (it.unknownFileCacheDecisionsBySource - ids).toImmutableMap(),
                    confirmedCookieSourceUrls = (it.confirmedCookieSourceUrls - ids).toImmutableSet(),
                    copyCookieSourceUrls = (it.copyCookieSourceUrls - ids).toImmutableSet(),
                    deleteCookieSourceUrls = (it.deleteCookieSourceUrls - ids).toImmutableSet(),
                    confirmedSharedCookieDeleteSourceUrls = (it.confirmedSharedCookieDeleteSourceUrls - ids).toImmutableSet(),
                )
            }
            scan()
        }
    }

    private fun confirmChangeSourceDelete() {
        val preview = _uiState.value.deletePreview ?: return
        viewModelScope.launch(Dispatchers.IO) {
            scanJob?.cancel()
            scanJob = null
            val results = preview.sourceUrls.map { sourceUrl ->
                val targetUrl = preview.migrationTargets[sourceUrl]
                    ?: preview.recommendedTargetSourceUrl
                if (targetUrl != null) {
                    val conflictKeys = changeBookSourceUseCase
                        .planSourceDataMigration(sourceUrl, targetUrl)
                        .filter { it.decision == SourceDataMigrationDecision.Confirm }
                        .map { it.key }
                    val confirmedKeys = _uiState.value.confirmedTargetDataKeysBySource[sourceUrl].orEmpty()
                    val unresolvedKeys = conflictKeys.filterNot { it in confirmedKeys }
                    if (unresolvedKeys.isNotEmpty()) {
                        return@map BookSourceMigrationResultUi(
                            sourceUrl = sourceUrl,
                            targetUrl = targetUrl,
                            succeeded = false,
                            failureReason = application.getString(
                                R.string.book_source_delete_change_data_conflict,
                                unresolvedKeys.size,
                            ),
                            conflictKeys = unresolvedKeys.toImmutableList(),
                        )
                    }
                }
                migrateAndDeleteSource(sourceUrl, targetUrl)
            }
            val succeededUrls = results.filter { it.succeeded }.map { it.sourceUrl }.toSet()
            _uiState.update {
                it.copy(
                    deletePreview = null,
                    selectionMode = (it.selectedSourceUrls - succeededUrls).isNotEmpty(),
                    selectedSourceUrls = (it.selectedSourceUrls - succeededUrls).toImmutableSet(),
                    confirmedUnknownCacheSourceUrls = (it.confirmedUnknownCacheSourceUrls - succeededUrls).toImmutableSet(),
                    confirmedTargetDataKeysBySource = (it.confirmedTargetDataKeysBySource - succeededUrls).toImmutableMap(),
                    overwriteTargetDataKeysBySource = (it.overwriteTargetDataKeysBySource - succeededUrls).toImmutableMap(),
                    keepBothTargetDataKeysBySource = (it.keepBothTargetDataKeysBySource - succeededUrls).toImmutableMap(),
                    skipTargetDataKeysBySource = (it.skipTargetDataKeysBySource - succeededUrls).toImmutableMap(),
                    copyCookieSourceUrls = (it.copyCookieSourceUrls - succeededUrls).toImmutableSet(),
                    migrationResults = results.toImmutableList(),
                )
            }
            val failed = results.count { !it.succeeded }
            _effects.emit(BookSourceDedupEffect.ShowMessage(
                if (failed == 0) application.getString(R.string.book_source_delete_change_success)
                else application.getString(R.string.book_source_delete_change_incomplete, failed, 0)
            ))
            scan()
        }
    }

    private fun retryMigration(sourceUrl: String, keepTargetData: Boolean = false) {
        val previous = _uiState.value.migrationResults.firstOrNull { it.sourceUrl == sourceUrl }
            ?: return
        viewModelScope.launch(Dispatchers.IO) {
            val conflictKeys = previous.targetUrl?.let { targetUrl ->
                changeBookSourceUseCase.planSourceDataMigration(sourceUrl, targetUrl)
                    .filter { it.decision == SourceDataMigrationDecision.Confirm }
                    .map { it.key }
            }.orEmpty()
            val confirmedKeys = _uiState.value.confirmedTargetDataKeysBySource[sourceUrl].orEmpty()
            val pendingConflictKeys = unresolvedMigrationConflictKeys(conflictKeys, confirmedKeys, keepTargetData)
            val result = if (pendingConflictKeys.isNotEmpty()) {
                BookSourceMigrationResultUi(
                    sourceUrl = sourceUrl,
                    targetUrl = previous.targetUrl,
                    succeeded = false,
                    failureReason = application.getString(
                        R.string.book_source_delete_change_data_conflict,
                        pendingConflictKeys.size,
                    ),
                    conflictKeys = pendingConflictKeys.toImmutableList(),
                )
            } else migrateAndDeleteSource(sourceUrl, previous.targetUrl)
            _uiState.update { state ->
                state.copy(
                    selectedSourceUrls = if (result.succeeded) {
                        (state.selectedSourceUrls - sourceUrl).toImmutableSet()
                    } else state.selectedSourceUrls,
                    selectionMode = if (result.succeeded) {
                        (state.selectedSourceUrls - sourceUrl).isNotEmpty()
                    } else state.selectionMode,
                    confirmedTargetDataKeysBySource = if (result.succeeded) {
                        (state.confirmedTargetDataKeysBySource - sourceUrl).toImmutableMap()
                    } else state.confirmedTargetDataKeysBySource,
                    overwriteTargetDataKeysBySource = if (result.succeeded) {
                        (state.overwriteTargetDataKeysBySource - sourceUrl).toImmutableMap()
                    } else state.overwriteTargetDataKeysBySource,
                    keepBothTargetDataKeysBySource = if (result.succeeded) {
                        (state.keepBothTargetDataKeysBySource - sourceUrl).toImmutableMap()
                    } else state.keepBothTargetDataKeysBySource,
                    skipTargetDataKeysBySource = if (result.succeeded) {
                        (state.skipTargetDataKeysBySource - sourceUrl).toImmutableMap()
                    } else state.skipTargetDataKeysBySource,
                    copyCookieSourceUrls = if (result.succeeded) {
                        (state.copyCookieSourceUrls - sourceUrl).toImmutableSet()
                    } else state.copyCookieSourceUrls,
                    migrationResults = state.migrationResults.map {
                        if (it.sourceUrl == sourceUrl) result else it
                    }.toImmutableList(),
                )
            }
            scan()
        }
    }

    private suspend fun migrateAndDeleteSource(
        sourceUrl: String,
        targetUrl: String?,
    ): BookSourceMigrationResultUi {
        if (targetUrl == null) {
            return BookSourceMigrationResultUi(
                sourceUrl = sourceUrl,
                targetUrl = null,
                succeeded = false,
                failureReason = application.getString(R.string.book_source_delete_target_missing),
            )
        }
        val target = repository.getBookSource(targetUrl)
            ?: return BookSourceMigrationResultUi(
                sourceUrl = sourceUrl,
                targetUrl = targetUrl,
                succeeded = false,
                failureReason = application.getString(R.string.book_source_delete_target_missing),
            )
        val keepUnknownCache = sourceUrl in _uiState.value.confirmedUnknownCacheSourceUrls ||
            _uiState.value.deletePreview?.keepUnknownCacheConfirmed == true
        val deleteUnknownCache = sourceUrl in _uiState.value.deletedUnknownCacheSourceUrls
        val unknownPlans = changeBookSourceUseCase.planCacheMigration(sourceUrl)
            .filter { it.ownership == io.legado.app.domain.usecase.SourceCacheOwnership.Unknown }
        val unknownDecisions = _uiState.value.unknownCacheDecisionsBySource[sourceUrl].orEmpty()
        val unresolvedUnknown = unknownPlans.filter { it.key !in unknownDecisions }
        val unknownFileCount = dedupUseCase.previewDelete(sourceUrl)?.unknownFileCacheItems?.size ?: 0
        if (unknownPlans.isNotEmpty() && unresolvedUnknown.isNotEmpty() && !keepUnknownCache) {
            return BookSourceMigrationResultUi(sourceUrl, targetUrl, false,
                application.getString(R.string.book_source_delete_change_incomplete, unresolvedUnknown.size, 0))
        }
        if (unknownFileCount > 0 && !keepUnknownCache) {
            val fileDecisions = _uiState.value.unknownFileCacheDecisionsBySource[sourceUrl].orEmpty()
            val unresolvedFiles = dedupUseCase.previewDelete(sourceUrl)?.unknownFileCacheItems.orEmpty()
                .count { it.path !in fileDecisions }
            if (unresolvedFiles > 0) return BookSourceMigrationResultUi(sourceUrl, targetUrl, false,
                application.getString(R.string.book_source_delete_change_incomplete, unresolvedFiles, 0))
        }
        val cookieConfirmed = sourceUrl in _uiState.value.confirmedCookieSourceUrls
        if (dedupUseCase.previewDelete(sourceUrl)?.hasCookie == true && !cookieConfirmed) {
            return BookSourceMigrationResultUi(
                sourceUrl = sourceUrl,
                targetUrl = targetUrl,
                succeeded = false,
                failureReason = application.getString(R.string.book_source_delete_change_incomplete, 1, 0),
            )
        }
        val cookiePlan = if (cookieConfirmed) {
            changeBookSourceUseCase.planCookieMigration(sourceUrl, targetUrl)
        } else null
        if (sourceUrl in _uiState.value.copyCookieSourceUrls) {
            val cookieMigration = runCatching {
                changeBookSourceUseCase.applyCookieMigration(
                    cookiePlan ?: changeBookSourceUseCase.planCookieMigration(sourceUrl, targetUrl),
                    io.legado.app.domain.usecase.CookieMigrationDecision.Copy,
                )
            }
            if (cookieMigration.isFailure) {
                return BookSourceMigrationResultUi(
                    sourceUrl = sourceUrl,
                    targetUrl = targetUrl,
                    succeeded = false,
                    failureReason = application.getString(R.string.book_source_delete_change_incomplete, 1, 0),
                )
            }
        }
        val prepared = changeBookSourceUseCase.prepareBatchChangeTo(
            books = database.bookDao.getByOrigin(sourceUrl),
            source = target,
            onProgress = { _, _, _ -> },
        )
        if (!prepared.canApply) {
            return BookSourceMigrationResultUi(
                sourceUrl = sourceUrl,
                targetUrl = targetUrl,
                succeeded = false,
                failureReason = application.getString(
                    R.string.book_source_delete_change_incomplete,
                    prepared.failedCount,
                    prepared.skippedCount,
                ),
            )
        }
        val result = runCatching {
            changeBookSourceUseCase.applyPreparedBatchChange(prepared, ChangeSourceMigrationOptions())
        }.getOrElse {
            return BookSourceMigrationResultUi(
                sourceUrl = sourceUrl,
                targetUrl = targetUrl,
                succeeded = false,
                failureReason = application.getString(R.string.book_source_delete_change_incomplete, 1, 0),
            )
        }
        if (!result.canDeleteOriginalSource) {
            return BookSourceMigrationResultUi(
                sourceUrl = sourceUrl,
                targetUrl = targetUrl,
                succeeded = false,
                failureReason = application.getString(
                    R.string.book_source_delete_change_incomplete,
                    result.failedCount,
                    result.skippedCount,
                ),
            )
        }
        val sourceDataMigration = runCatching {
            changeBookSourceUseCase.migrateSourceData(
                sourceUrl,
                targetUrl,
                _uiState.value.overwriteTargetDataKeysBySource[sourceUrl].orEmpty(),
                _uiState.value.keepBothTargetDataKeysBySource[sourceUrl].orEmpty(),
                _uiState.value.skipTargetDataKeysBySource[sourceUrl].orEmpty(),
            )
        }
        if (sourceDataMigration.isFailure) {
            return BookSourceMigrationResultUi(
                sourceUrl = sourceUrl,
                targetUrl = targetUrl,
                succeeded = false,
                failureReason = application.getString(
                    R.string.book_source_delete_change_incomplete,
                    1,
                    0,
                ),
            )
        }
        if (unknownDecisions.isNotEmpty() ||
            _uiState.value.unknownFileCacheDecisionsBySource[sourceUrl].orEmpty().isNotEmpty() ||
            deleteUnknownCache
        ) {
            val unknown = unknownPlans.filter { deleteUnknownCache || unknownDecisions[it.key] == UnknownCacheMigrationDecision.Delete }
            val move = unknownPlans.filter { !deleteUnknownCache && unknownDecisions[it.key] == UnknownCacheMigrationDecision.Move }
            changeBookSourceUseCase.deleteCacheItems(unknown)
            changeBookSourceUseCase.migrateUnknownCacheItems(sourceUrl, targetUrl, move)
            dedupUseCase.previewDelete(sourceUrl)?.let { preview ->
                val fileDecisions = _uiState.value.unknownFileCacheDecisionsBySource[sourceUrl].orEmpty()
                val filesToDelete = preview.unknownFileCacheItems.mapNotNull { item ->
                    if (!deleteUnknownCache && fileDecisions[item.path] != FileCacheMigrationDecision.Delete) return@mapNotNull null
                    io.legado.app.domain.usecase.FileCacheMigrationItem(item.path, item.sizeBytes, item.lastModified, FileCacheMigrationDecision.Delete)
                }
                val deletedCount = changeBookSourceUseCase.deleteFileCacheItems(filesToDelete)
                if (deletedCount != filesToDelete.size) {
                    return BookSourceMigrationResultUi(
                        sourceUrl = sourceUrl,
                        targetUrl = targetUrl,
                        succeeded = false,
                        failureReason = application.getString(
                            R.string.book_source_delete_change_incomplete,
                            filesToDelete.size - deletedCount,
                            0,
                        ),
                    )
                }
            }
        }
        val deleteResult = runCatching {
            repository.deleteSourceParts(listOfNotNull(repository.getBookSourcePart(sourceUrl)))
        }
        if (deleteResult.isFailure) {
            return BookSourceMigrationResultUi(
                sourceUrl = sourceUrl,
                targetUrl = targetUrl,
                succeeded = false,
                failureReason = application.getString(
                    R.string.book_source_delete_change_incomplete,
                    1,
                    0,
                ),
            )
        }
        if (sourceUrl in _uiState.value.deleteCookieSourceUrls) {
            changeBookSourceUseCase.applyCookieMigration(
                cookiePlan ?: changeBookSourceUseCase.planCookieMigration(sourceUrl, targetUrl),
                io.legado.app.domain.usecase.CookieMigrationDecision.Delete,
                allowSharedDelete = sourceUrl in _uiState.value.confirmedSharedCookieDeleteSourceUrls,
            )
        }
        changeBookSourceUseCase.clearSourceData(sourceUrl)
        if (sourceUrl in _uiState.value.copyCookieSourceUrls) {
            cookiePlan?.let {
                changeBookSourceUseCase.clearCookieIfExclusive(it)
            }
        }
        checkGateway.clearResults(setOf(sourceUrl))
        return BookSourceMigrationResultUi(
            sourceUrl = sourceUrl,
            targetUrl = targetUrl,
            succeeded = true,
        )
    }

    private fun Set<String>.toggle(value: String): Set<String> =
        if (value in this) this - value else this + value
}

internal fun shouldRescanAfterCheckState(
    previous: io.legado.app.domain.gateway.BookSourceCheckState,
    current: io.legado.app.domain.gateway.BookSourceCheckState,
): Boolean {
    val checkFinished = previous.isRunning && !current.isRunning
    // 校验记录从本地数据库异步恢复后，即使当前没有运行校验，也需要刷新一次去重结果。
    val persistedResultsLoaded = !previous.isRunning &&
        !current.isRunning && previous.results != current.results
    return checkFinished || persistedResultsLoaded
}

private fun io.legado.app.domain.gateway.CheckSourceSettings.toUiOptions() =
    io.legado.app.ui.book.source.manage.BookSourceCheckOptionsUi(
        timeoutSeconds = timeoutMillis / 1000,
        checkSearch = checkSearch,
        checkDiscovery = checkDiscovery,
        checkInfo = checkInfo,
        checkCategory = checkCategory,
        checkContent = checkContent,
    )
