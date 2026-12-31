package io.legado.app.ui.book.source.manage

import android.app.Application
import android.net.Uri
import android.text.TextUtils
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.legado.app.data.entities.BookSource
import io.legado.app.data.entities.BookSourcePart
import io.legado.app.data.repository.BookSourceGovernanceLocalState
import io.legado.app.data.repository.BookSourceGovernancePreferencesRepository
import io.legado.app.R
import io.legado.app.utils.splitNotBlank
import io.legado.app.data.repository.BookSourceImporter
import io.legado.app.data.repository.ImportTargetChanged
import io.legado.app.domain.usecase.BookSourceImportSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import io.legado.app.data.repository.BookSourceRepository
import io.legado.app.data.repository.UploadRepository
import io.legado.app.domain.gateway.BookSourceCheckFailure
import io.legado.app.domain.gateway.BookSourceCheckGateway
import io.legado.app.domain.gateway.BookSourceCheckResult
import io.legado.app.domain.gateway.BookSourceCheckStatus
import io.legado.app.domain.gateway.CheckSourceSettings
import io.legado.app.domain.gateway.CheckSourceSettingsGateway
import io.legado.app.domain.gateway.OtherSettingsGateway
import io.legado.app.domain.usecase.BookSourceImportItemStatus
import io.legado.app.domain.usecase.BookSourceSafeDeleteUseCase
import io.legado.app.service.hasPendingBookSourceCheckQueue
import io.legado.app.utils.GSON
import io.legado.app.utils.NetworkUtils
import java.io.FileNotFoundException
import java.io.IOException
import kotlinx.collections.immutable.toImmutableList
import kotlinx.collections.immutable.toImmutableSet
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

class BookSourceViewModel(
    private val application: Application,
    private val repository: BookSourceRepository,
    private val importer: BookSourceImporter,
    private val uploadRepository: UploadRepository,
    private val otherSettingsGateway: OtherSettingsGateway,
    private val checkGateway: BookSourceCheckGateway,
    private val checkSettingsGateway: CheckSourceSettingsGateway,
    private val safeDeleteUseCase: BookSourceSafeDeleteUseCase,
    private val governancePreferences: BookSourceGovernancePreferencesRepository? = null,
) : ViewModel() {
    companion object {
        const val FILTER_ENABLED = "@enabled"
        const val FILTER_DISABLED = "@disabled"
        const val FILTER_LOGIN = "@login"
        const val FILTER_NO_GROUP = "@noGroup"
        const val FILTER_ENABLED_EXPLORE = "@enabledExplore"
        const val FILTER_DISABLED_EXPLORE = "@disabledExplore"
        const val PREFIX_GROUP = "group:"
    }

    private val searchKey = MutableStateFlow("")
    private val isSearchMode = MutableStateFlow(false)
    private val filter = MutableStateFlow<String?>(null)
    private val selectedIds = MutableStateFlow<Set<String>>(emptySet())
    private val sort = MutableStateFlow(BookSourceSort.Default)
    private val sortAscending = MutableStateFlow(true)
    private val groupByDomain = MutableStateFlow(false)
    private val localItems = MutableStateFlow<List<BookSourcePart>?>(null)
    private val enabledOverrides = MutableStateFlow<Map<String, Boolean>>(emptyMap())
    private val importState =
        MutableStateFlow<BookSourceImportUiState>(BookSourceImportUiState.Idle)
    private val deleting = MutableStateFlow(false)
    private var importJob: Job? = null
    private var importSession: BookSourceImportSession? = null
    private var importGeneration = 0L
    private var externalInput: String? = null
    private var pendingEdits = mutableMapOf<Int, BookSource>()
    private val _effects = MutableSharedFlow<BookSourceEffect>(extraBufferCapacity = 16)
    val effects = _effects.asSharedFlow()

    init {
        viewModelScope.launch {
            var wasRunning = false
            checkGateway.state.collect { state ->
                if (wasRunning && !state.isRunning) {
                    val message = if (state.cancelledCount > 0) {
                        application.getString(
                            io.legado.app.R.string.book_source_check_cancelled,
                            state.succeededCount,
                            state.failedCount,
                            state.cancelledCount,
                        )
                    } else {
                        application.getString(
                            io.legado.app.R.string.book_source_check_completed,
                            state.succeededCount,
                            state.failedCount,
                        )
                    }
                    _effects.tryEmit(BookSourceEffect.ShowSnackbar(message))
                }
                wasRunning = state.isRunning
            }
        }
    }

    private val sourceFilter = combine(searchKey, filter) { query, activeFilter ->
        SourceFilter(query, activeFilter)
    }

    private val sourceSort = combine(sort, sortAscending, groupByDomain) {
            activeSort,
            ascending,
            byDomain,
        ->
        SourceSort(activeSort, ascending, byDomain)
    }

    private val importedOrFilteredItems = combine(
        repository.flowAll(),
        localItems,
        sourceFilter,
    ) { sourceItems, local, activeFilter ->
        if (local == null) {
            sourceItems.filterFor(activeFilter.name, activeFilter.query)
        } else {
            val latestById = sourceItems.associateBy { it.bookSourceUrl }
            local.mapNotNull { latestById[it.bookSourceUrl] }
        }
    }

    private val visibleItems = combine(importedOrFilteredItems, localItems, sourceSort) {
            items,
            local,
            activeSort,
        ->
        if (local == null) {
            items.sortFor(activeSort.sort, activeSort.ascending, activeSort.groupByDomain)
        } else {
            items
        }
    }

    private val listConfiguration = combine(
        sourceFilter,
        isSearchMode,
        selectedIds,
        sourceSort,
        enabledOverrides,
    ) { activeFilter, searchMode, selected, activeSort, pendingEnabled ->
        ListConfiguration(activeFilter, searchMode, selected, activeSort, pendingEnabled)
    }

    private val listState = combine(
        visibleItems,
        repository.flowGroups(),
        listConfiguration,
    ) { visible, groups, configuration ->
        BookSourceUiState(
            items = visible.map { source ->
                BookSourceItemUi(
                    id = source.bookSourceUrl,
                    domain = NetworkUtils.getSubDomainOrNull(source.bookSourceUrl) ?: "#",
                    name = source.bookSourceName,
                    group = source.bookSourceGroup,
                    enabled = configuration.enabledOverrides[source.bookSourceUrl] ?: source.enabled,
                    enabledExplore = source.enabledExplore,
                    hasLoginUrl = source.hasLoginUrl,
                    hasExploreUrl = source.hasExploreUrl,
                    customOrder = source.customOrder,
                )
            }.toImmutableList(),
            selectedIds = configuration.selectedIds.intersect(visible.map { it.bookSourceUrl }.toSet())
                .toImmutableSet(),
            searchKey = configuration.filter.query,
            groupFilterName = configuration.filter.name?.displayName(application),
            activeFilter = configuration.filter.name,
            groups = groups.toImmutableList(),
            sort = configuration.sort.sort,
            sortAscending = configuration.sort.ascending,
            groupByDomain = configuration.sort.groupByDomain,
            interaction = io.legado.app.ui.widget.components.list.InteractionState(
                isSearchMode = configuration.isSearchMode,
            ),
        )
    }.flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), BookSourceUiState())

    private data class SourceFilter(
        val query: String,
        val name: String?,
    )

    private data class SourceSort(
        val sort: BookSourceSort,
        val ascending: Boolean,
        val groupByDomain: Boolean,
    )

    private data class ListConfiguration(
        val filter: SourceFilter,
        val isSearchMode: Boolean,
        val selectedIds: Set<String>,
        val sort: SourceSort,
        val enabledOverrides: Map<String, Boolean>,
    )

    private val baseState = combine(
        listState,
        importState,
        checkGateway.state,
        checkSettingsGateway.settings,
        deleting,
    ) { state, importing, check, settings, deleteState ->
        state.copy(
            items = state.items.map { item ->
                item.copy(
                    checkMessage = check.results[item.id]?.displayMessage(application)
                )
            }
                .toImmutableList(),
            importState = importing,
            checkProgress = if (check.isRunning) application.getString(
                io.legado.app.R.string.progress_show,
                check.currentSourceName,
                check.completed,
                check.total,
            ) else null,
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
            deleting = deleteState,
        )
    }

    val uiState = combine(
        baseState,
        checkGateway.state,
        governancePreferences?.state ?: flowOf(BookSourceGovernanceLocalState()),
    ) { state, check, prefs ->
        state.copy(
            pendingCheckQueue = !check.isRunning &&
                hasPendingBookSourceCheckQueue(prefs.pendingCheckQueueJson),
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), BookSourceUiState())

    fun onIntent(intent: BookSourceIntent) {
        if ((importState.value as? BookSourceImportUiState.Success)?.saving == true) return
        when (intent) {
            is BookSourceIntent.SetSearchMode -> {
                isSearchMode.value = intent.enabled
                if (!intent.enabled) searchKey.value = ""
            }

            is BookSourceIntent.SetSearchQuery -> {
                localItems.value = null; searchKey.value = intent.query
            }

            is BookSourceIntent.SetSelection -> selectedIds.value = intent.ids
            is BookSourceIntent.ToggleSelection -> selectedIds.update { if (intent.id in it) it - intent.id else it + intent.id }
            is BookSourceIntent.SetFilter -> {
                localItems.value = null; filter.value = intent.filter
            }

            is BookSourceIntent.SetSort -> {
                localItems.value = null; sort.value = intent.sort
            }

            BookSourceIntent.ToggleSortDirection -> {
                localItems.value = null; sortAscending.update { !it }
            }

            BookSourceIntent.ToggleGroupByDomain -> {
                localItems.value = null; groupByDomain.update { !it }
            }

            is BookSourceIntent.SetEnabled -> setEnabled(intent.id, intent.enabled)
            is BookSourceIntent.SetEnabledForSelection -> launch {
                repository.setEnabled(
                    intent.enabled,
                    parts(intent.ids)
                )
            }

            is BookSourceIntent.SetExploreEnabled -> updateExplore(intent.ids, intent.enabled)
            is BookSourceIntent.Delete -> deleteSources(intent.ids)
            is BookSourceIntent.MoveToEdge -> moveToEdge(intent.ids, intent.toTop)
            is BookSourceIntent.MoveItem -> moveItem(intent.from, intent.to)
            BookSourceIntent.SaveSortOrder -> saveSortOrder()
            is BookSourceIntent.CommitSortOrder -> commitSortOrder(intent.ids, intent.ascending)
            is BookSourceIntent.AddToGroup -> updateGroups(intent.ids, intent.group, true)
            is BookSourceIntent.RemoveFromGroup -> updateGroups(intent.ids, intent.group, false)
            is BookSourceIntent.UpdateGroup -> updateGroup(intent.old, intent.new)
            is BookSourceIntent.DeleteGroup -> updateGroup(intent.group, "")
            is BookSourceIntent.DeleteGroups -> deleteGroups(intent.groups)
            is BookSourceIntent.CheckSelectedInterval -> checkInterval(intent.ids)
            is BookSourceIntent.StartCheck -> {
                if (checkGateway.state.value.isRunning) {
                    _effects.tryEmit(
                        BookSourceEffect.ShowSnackbar(
                            application.getString(io.legado.app.R.string.source_already_checking)
                        )
                    )
                } else {
                    val settings = intent.options.toSettings()
                    viewModelScope.launch {
                        checkSettingsGateway.update(settings)
                        _effects.emit(BookSourceEffect.StartCheck(intent.ids, intent.keyword, settings))
                    }
                }
            }

            is BookSourceIntent.UpdateCheckOptions -> viewModelScope.launch {
                checkSettingsGateway.update(intent.options.toSettings())
            }

            BookSourceIntent.CancelCheck -> _effects.tryEmit(BookSourceEffect.CancelCheck)
            BookSourceIntent.ResumeCheckQueue -> _effects.tryEmit(BookSourceEffect.ResumeCheckQueue)
            BookSourceIntent.DiscardCheckQueue -> viewModelScope.launch {
                if (!checkGateway.state.value.isRunning) {
                    governancePreferences?.clearPendingCheckQueue()
                }
            }
            is BookSourceIntent.Import -> importSources(intent.input, intent.external)
            is BookSourceIntent.EditImportItem -> {
                val state = importState.value as? BookSourceImportUiState.Success ?: return
                val item = state.items.firstOrNull { it.originalIndex == intent.originalIndex } ?: return
                val source = pendingEdits[intent.originalIndex] ?: item.data.copySource()
                importState.value = state.copy(editor = BookSourceImportEditor(intent.originalIndex, source))
            }
            BookSourceIntent.DiscardImportEdit -> {
                val state = importState.value as? BookSourceImportUiState.Success ?: return
                importState.value = state.copy(editor = null)
            }
            is BookSourceIntent.Export -> exportSources(intent.uri, intent.ids)
            is BookSourceIntent.Upload -> uploadSources(intent.ids)
            is BookSourceIntent.ToggleImportItem -> updateImportItems { items ->
                toggleBookSourceImportItem(items, items.indexOfFirst { it.originalIndex == intent.index })
            }

            is BookSourceIntent.ToggleImportAll -> updateImportItems { items ->
                toggleAllBookSourceImportItems(items, intent.selected, intent.filter, intent.query)
            }

            is BookSourceIntent.SetImportDecision -> updateImportItems { items ->
                setBookSourceImportDecision(items, items.indexOfFirst { it.originalIndex == intent.index }, intent.decision)
            }

            is BookSourceIntent.SetImportDecisionForAll -> updateImportItems { items ->
                setBookSourceImportDecisionForAll(items, intent.decision)
            }

            is BookSourceIntent.UpdateImportItem -> updateAndReanalyzeImportItem(intent.index, intent.source)

            is BookSourceIntent.SelectImportStatus -> selectImportStatus(intent.status)
            is BookSourceIntent.SetImportKeepName -> updateImportOptions { it.copy(keepOriginalName = intent.enabled) }
            is BookSourceIntent.SetImportKeepGroup -> updateImportOptions {
                it.copy(
                    keepOriginalGroup = intent.enabled
                )
            }

            is BookSourceIntent.SetImportKeepEnable -> updateImportOptions {
                it.copy(
                    keepOriginalEnable = intent.enabled
                )
            }

            is BookSourceIntent.SetImportCustomGroup -> updateImportOptions {
                it.copy(
                    customGroup = intent.group?.trim()?.takeIf(String::isNotEmpty),
                    isAddGroup = intent.add
                )
            }

            BookSourceIntent.CancelImport -> closeImport()
            BookSourceIntent.SaveImportedSources -> saveImportedSources()
        }
    }

    private fun deleteSources(ids: Set<String>) {
        if (ids.isEmpty() || !deleting.compareAndSet(false, true)) return
        launch {
            try {
                val results = safeDeleteUseCase.deleteDirect(ids)
                val deleted = results.filter { it.deleted }.mapTo(hashSetOf()) { it.sourceUrl }
                val retained = results.count { it.failureReason == "retained" }
                selectedIds.update { it - deleted }
                _effects.emit(BookSourceEffect.ShowSnackbar(application.getString(
                    io.legado.app.R.string.source_direct_delete_result, deleted.size, retained, ids.size - deleted.size - retained
                )))
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                _effects.emit(BookSourceEffect.ShowSnackbar(error.localizedMessage ?: application.getString(io.legado.app.R.string.error)))
            } finally {
                deleting.value = false
            }
        }
    }

    private fun launch(block: suspend () -> Unit) =
        viewModelScope.launch(Dispatchers.IO) { block() }

    private fun setEnabled(id: String, enabled: Boolean) {
        enabledOverrides.update { it + (id to enabled) }
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                repository.setEnabled(id, enabled)
                repository.flowAll().first { sources ->
                    sources.firstOrNull { it.bookSourceUrl == id }?.enabled == enabled
                }
            }
            enabledOverrides.update { it - id }
        }
    }

    private suspend fun parts(ids: Set<String>) =
        repository.getAllPart().filter { it.bookSourceUrl in ids }
    private fun updateExplore(ids: Set<String>, enabled: Boolean) =
        launch { repository.setExploreEnabled(enabled, parts(ids)) }

    private fun updateGroups(ids: Set<String>, group: String, add: Boolean) = launch {
        val changed = parts(ids).map { part ->
            part.copy().apply { if (add) addGroup(group) else removeGroup(group) }
        }
        repository.updateGroups(changed)
    }

    private fun updateGroup(old: String, new: String) = launch {
        val sources = repository.getByGroup(old)
        sources.forEach { source ->
            source.bookSourceGroup?.splitNotBlank(",")?.toHashSet()
                ?.apply { remove(old); if (new.isNotBlank()) add(new) }
                ?.let { source.bookSourceGroup = TextUtils.join(",", it) }
        }
        repository.updateSources(*sources.toTypedArray())
    }

    private fun deleteGroups(groups: List<String>) = launch {
        val toRemove = groups.toSet()
        val allSources = mutableMapOf<String, io.legado.app.data.entities.BookSource>()
        groups.forEach { group ->
            repository.getByGroup(group).forEach { source ->
                val current = allSources.getOrPut(source.bookSourceUrl) { source }
                current.bookSourceGroup?.splitNotBlank(",")?.toHashSet()?.let { set ->
                    set.removeAll(toRemove)
                    current.bookSourceGroup = TextUtils.join(",", set)
                }
            }
        }
        if (allSources.isNotEmpty()) {
            repository.updateSources(*allSources.values.toTypedArray())
        }
    }

    private fun moveToEdge(ids: Set<String>, toTop: Boolean) = launch {
        repository.moveToEdge(parts(ids), toTop)
    }

    private fun moveItem(from: Int, to: Int) {
        if (sort.value != BookSourceSort.Default || groupByDomain.value) return
        val moved = (localItems.value ?: uiState.value.items.map { item ->
            BookSourcePart(bookSourceUrl = item.id, customOrder = item.customOrder)
        }).toMutableList()
        if (from !in moved.indices || to !in moved.indices) return
        moved.add(to, moved.removeAt(from)); localItems.value = moved
    }

    private fun saveSortOrder() {
        val items = localItems.value ?: return
        launch {
            repository.updateOrder(items.mapIndexed { index, item -> item.copy(customOrder = index + 1) }); localItems.value =
            null
        }
    }

    /**
     * 提交拖动后的顺序。
     *
     * 被拖动的这一批书源放回它们原本占的位次（所以带分组/搜索过滤时不会把可见项挤到最前面），
     * 然后把全表的 customOrder 归一化成唯一值：`customOrder` 会因为导入、合并出现重复，
     * 重复的序号无法表达交换后的顺序，不能直接沿用它们分配槽位。
     *
     * 升序列表里越靠前 customOrder 越小，降序列表里越靠前 customOrder 越大，否则保存后
     * 重新排序会把列表整体反转。
     */
    private fun commitSortOrder(ids: List<String>, ascending: Boolean) = launch {
        if (ids.isEmpty()) return@launch
        val ordered = reorderBookSources(repository.getAllPart(), ids, ascending)
        if (ordered.isNotEmpty()) repository.updateOrder(ordered)
    }

    private fun checkInterval(ids: Set<String>) {
        val items = uiState.value.items
        val positions = items.mapIndexedNotNull { index, item -> index.takeIf { item.id in ids } }
        if (positions.isNotEmpty()) selectedIds.value =
            items.subList(positions.min(), positions.max() + 1).map { it.id }.toSet()
    }

    private fun closeImport() {
        importGeneration++
        importJob?.cancel()
        importJob = null
        importSession = null
        pendingEdits.clear()
        importState.value = if (externalInput != null) {
            BookSourceImportUiState.Finished
        } else BookSourceImportUiState.Idle
    }

    private fun importSources(input: String, external: Boolean) {
        if (external && externalInput == input) return
        externalInput = if (external) input else null
        importJob?.cancel()
        importSession = null
        pendingEdits.clear()
        val generation = ++importGeneration
        importState.value = BookSourceImportUiState.Loading()
        importJob = viewModelScope.launch {
            try {
                val sources = try {
                    importer.read(input)
                } finally {
                    // 解析后会话独立持有数据，取消或读取失败时也释放本次关联入口的私有副本。
                    withContext(NonCancellable) { importer.cleanUp(input) }
                }
                if (generation != importGeneration) return@launch
                importState.value = BookSourceImportUiState.Loading(BookSourceImportLoadingStage.Analyzing)
                val session = importer.open(sources)
                val items = withContext(Dispatchers.Default) { buildBookSourceImportWrappers(session.analysis()) }
                if (generation != importGeneration) return@launch
                val settings = otherSettingsGateway.currentSettings
                importSession = session
                importState.value = BookSourceImportUiState.Success(
                    source = input,
                    sessionId = generation,
                    items = items,
                    keepOriginalName = settings.importKeepName,
                    keepOriginalGroup = settings.importKeepGroup,
                    keepOriginalEnable = settings.importKeepEnable,
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                if (generation == importGeneration) {
                    importState.value = BookSourceImportUiState.Error(formatBookSourceImportError(application, error))
                }
            }
        }
    }

    private fun updateImportItems(
        transform: (List<BookSourceImportItemUi>) -> kotlinx.collections.immutable.ImmutableList<BookSourceImportItemUi>,
    ) {
        val state = importState.value as? BookSourceImportUiState.Success ?: return
        importState.value = state.copy(
            items = transform(state.items),
            version = state.version + 1,
            inlineError = null,
        )
    }

    /** 返回列表立即关闭编辑器；同一会话内串行增量计算，避免过期结果覆盖后续输入。 */
    private fun updateAndReanalyzeImportItem(index: Int, updatedSource: BookSource) {
        val state = importState.value as? BookSourceImportUiState.Success ?: return
        val session = importSession ?: return
        if (state.editor?.originalIndex != index) return
        importState.value = state.copy(editor = null, reanalyzing = true, inlineError = null)
        pendingEdits[index] = updatedSource
        if (importJob?.isActive == true) return
        importJob = viewModelScope.launch {
            while (pendingEdits.isNotEmpty() && importSession === session) {
                val (id, source) = pendingEdits.entries.first()
                try {
                    val analysis = withContext(Dispatchers.Default) {
                        session.edit(id, source)
                        session.analysis()
                    }
                    // 计算期间仍可操作列表。若用户改了选择，基于最新选择重新合并。
                    while (importSession === session) {
                        val before = importState.value as? BookSourceImportUiState.Success ?: return@launch
                        val items = withContext(Dispatchers.Default) { reconcileImportItems(analysis, before.items, id) }
                        val current = importState.value as? BookSourceImportUiState.Success ?: return@launch
                        if (current.items !== before.items) continue
                        if (pendingEdits[id] === source) pendingEdits.remove(id)
                        importState.value = current.copy(
                            items = items,
                            version = current.version + 1,
                            reanalyzing = pendingEdits.isNotEmpty(),
                        )
                        break
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    val current = importState.value as? BookSourceImportUiState.Success ?: return@launch
                    if (importSession === session) {
                        // 恢复已展示的条目，避免失败的编辑留在会话索引中或阻塞后续保存。
                        val previous = current.items.first { it.originalIndex == id }.data.copySource()
                        withContext(Dispatchers.Default) { session.edit(id, previous) }
                        if (importSession !== session) return@launch
                        val latest = importState.value as? BookSourceImportUiState.Success ?: return@launch
                        if (pendingEdits[id] === source) pendingEdits.remove(id)
                        importState.value = latest.copy(
                            reanalyzing = pendingEdits.isNotEmpty(),
                            inlineError = formatBookSourceImportError(application, error),
                            editor = latest.editor ?: BookSourceImportEditor(id, pendingEdits[id] ?: source),
                        )
                    }
                }
            }
        }
    }

    private fun updateImportOptions(
        transform: (BookSourceImportUiState.Success) -> BookSourceImportUiState.Success,
    ) {
        val state = importState.value as? BookSourceImportUiState.Success ?: return
        val updated = transform(state)
        importState.value = updated
        viewModelScope.launch {
            otherSettingsGateway.update { settings ->
                settings.copy(
                    importKeepName = updated.keepOriginalName,
                    importKeepGroup = updated.keepOriginalGroup,
                    importKeepEnable = updated.keepOriginalEnable,
                )
            }
        }
    }

    private fun selectImportStatus(status: BookSourceImportItemStatus) {
        val state = importState.value as? BookSourceImportUiState.Success ?: return
        val matching = state.items.filter { it.status == status && it.isSelectable }
        if (matching.isEmpty()) return
        importState.value = state.copy(
            items = selectBookSourceImportStatus(state.items, status),
            version = state.version + 1,
            inlineError = null,
        )
    }

    private fun saveImportedSources() {
        val state = importState.value as? BookSourceImportUiState.Success ?: return
        val session = importSession ?: return
        if (state.reanalyzing || state.saving || state.editor != null || pendingEdits.isNotEmpty()) return
        importState.value = state.copy(saving = true, inlineError = null)
        viewModelScope.launch {
            try {
                when (val plan = withContext(Dispatchers.Default) { prepareBookSourcesForSave(state) }) {
                    is BookSourceSavePlan.DuplicateTargetUrls -> importState.value = state.copy(
                        inlineError = application.getString(R.string.import_conflict_duplicate_target),
                    )
                    BookSourceSavePlan.InvalidTargetUrls -> importState.value = state.copy(
                        inlineError = application.getString(R.string.import_status_invalid_url),
                    )
                    is BookSourceSavePlan.Ready -> {
                        val receipt = importer.save(session, plan.sources)
                        val rejected = plan.sources.size - receipt.saved.size
                        val kept = plan.keepBothUrls.count { it in receipt.saved }
                        val updates = receipt.saved.count { session.containsLocal(it) }
                        val summary = application.getString(
                            R.string.book_source_import_summary,
                            receipt.saved.size - updates - kept, updates, kept, plan.skippedCount + rejected,
                        )
                        val message = buildString {
                            append(summary)
                            if (rejected > 0) appendLine().append(
                                application.getString(R.string.book_source_import_rejected, rejected)
                            )
                            if (receipt.refreshFailed) appendLine().append(
                                application.getString(R.string.book_source_import_refresh_failed)
                            )
                        }
                        if (receipt.saved.isEmpty()) {
                            importState.value = state.copy(inlineError = message)
                            return@launch
                        }
                        closeImport()
                        _effects.tryEmit(BookSourceEffect.ShowSnackbar(message))
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: ImportTargetChanged) {
                try {
                    val incoming = state.items.sortedBy { it.originalIndex }.map { it.data.copySource() }
                    val refreshed = importer.open(incoming)
                    val items = withContext(Dispatchers.Default) {
                        buildBookSourceImportWrappers(refreshed.analysis())
                    }
                    importSession = refreshed
                    importState.value = state.copy(
                        items = items,
                        version = state.version + 1,
                        inlineError = application.getString(R.string.book_source_import_targets_changed),
                    )
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    importState.value = state.copy(inlineError = formatBookSourceImportError(application, error))
                }
            } catch (error: Exception) {
                importState.value = state.copy(inlineError = formatBookSourceImportError(application, error))
            }
        }
    }

    private fun exportSources(uri: Uri, ids: Set<String>) = launch {
        runCatching {
            val selected = repository.getAll().filter { ids.isEmpty() || it.bookSourceUrl in ids }
            application.contentResolver.openOutputStream(uri)?.bufferedWriter()
                ?.use { it.write(GSON.toJson(selected)) }
                ?: error(application.getString(io.legado.app.R.string.book_source_export_open_failed))
        }.onSuccess {
            _effects.tryEmit(
                BookSourceEffect.ShowSnackbar(
                    application.getString(io.legado.app.R.string.export_success)
                )
            )
        }.onFailure {
            _effects.tryEmit(
                BookSourceEffect.ShowSnackbar(
                    application.getString(
                        io.legado.app.R.string.book_source_export_failed,
                        it.localizedMessage.orEmpty(),
                    )
                )
            )
        }
    }

    private fun uploadSources(ids: Set<String>) = launch {
        runCatching {
            val selected = repository.getAll().filter { ids.isEmpty() || it.bookSourceUrl in ids }
            uploadRepository.upload(
                fileName = "bookSource.json",
                file = GSON.toJson(selected),
                contentType = "application/json",
            )
        }.onSuccess { url ->
            _effects.tryEmit(
                BookSourceEffect.ShowSnackbar(
                    message = application.getString(io.legado.app.R.string.book_source_upload_success, url),
                    actionLabel = application.getString(io.legado.app.R.string.copy_url),
                    url = url,
                )
            )
        }.onFailure {
            _effects.tryEmit(
                BookSourceEffect.ShowSnackbar(
                    application.getString(
                        io.legado.app.R.string.book_source_upload_failed,
                        it.localizedMessage.orEmpty(),
                    )
                )
            )
        }
    }

}

/** 将书源导入异常转换为普通用户可理解的本地化错误说明，避免暴露权限栈与 Provider 细节。 */
internal fun formatBookSourceImportError(application: Application, error: Throwable): String = when (error) {
    is SecurityException -> application.getString(io.legado.app.R.string.book_source_import_error_permission)
    is FileNotFoundException -> application.getString(io.legado.app.R.string.book_source_import_error_not_found)
    is OutOfMemoryError -> application.getString(io.legado.app.R.string.book_source_import_error_oom)
    is IOException -> application.getString(io.legado.app.R.string.book_source_import_error_io)
    else -> error.localizedMessage?.takeIf(String::isNotBlank)
        ?: application.getString(io.legado.app.R.string.book_source_import_failed)
}

internal fun reorderBookSources(
    stored: List<BookSourcePart>,
    ids: List<String>,
    ascending: Boolean,
): List<BookSourcePart> {
    if (ids.isEmpty() || stored.isEmpty()) return emptyList()
    // 与界面的手动排序保持一致，重复序号的条目也保留原相对顺序。
    val uiOrder = stored.sortFor(BookSourceSort.Default, ascending, byDomain = false)
    val byId = uiOrder.associateBy { it.bookSourceUrl }
    val dragged = ids.mapNotNull { byId[it] }
    if (dragged.isEmpty()) return emptyList()
    val draggedIds = dragged.map { it.bookSourceUrl }.toSet()
    val positions = uiOrder.withIndex()
        .filter { it.value.bookSourceUrl in draggedIds }
        .map { it.index }
    val reordered = uiOrder.toMutableList()
    positions.forEachIndexed { index, position ->
        reordered[position] = dragged[index]
    }
    return reordered.mapIndexed { index, part ->
        part.copy(customOrder = if (ascending) index + 1 else reordered.size - index)
    }
}

private fun BookSourceCheckOptionsUi.toSettings() = CheckSourceSettings(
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

private fun BookSourceCheckResult.displayMessage(application: Application): String {
    val errorDetail = detail ?: application.getString(io.legado.app.R.string.unknown_error)
    return when (status) {
        BookSourceCheckStatus.Pending -> application.getString(
            io.legado.app.R.string.book_source_check_waiting
        )

        BookSourceCheckStatus.Running -> application.getString(
            io.legado.app.R.string.book_source_check_running
        )

        BookSourceCheckStatus.Succeeded -> application.getString(
            io.legado.app.R.string.book_source_check_succeeded
        )

        BookSourceCheckStatus.Cancelled -> application.getString(
            io.legado.app.R.string.book_source_check_item_cancelled
        )

        BookSourceCheckStatus.Expired -> application.getString(
            io.legado.app.R.string.book_source_check_results_expired
        )

        BookSourceCheckStatus.Failed -> when (failure) {
            BookSourceCheckFailure.SourceMissing -> application.getString(
                io.legado.app.R.string.book_source_check_source_missing
            )

            BookSourceCheckFailure.SaveFailed -> application.getString(
                io.legado.app.R.string.book_source_check_save_failed,
                errorDetail,
            )

            BookSourceCheckFailure.Incomplete -> application.getString(
                io.legado.app.R.string.book_source_check_incomplete
            )

            BookSourceCheckFailure.CheckFailed,
            null -> application.getString(
                io.legado.app.R.string.book_source_check_failed,
                errorDetail,
            )
        }
    }
}

private fun List<BookSourcePart>.filterFor(filter: String?, query: String): List<BookSourcePart> =
    filter { source ->
        val filterMatch = when (filter) {
            null -> true; BookSourceViewModel.FILTER_ENABLED -> source.enabled; BookSourceViewModel.FILTER_DISABLED -> !source.enabled
            BookSourceViewModel.FILTER_LOGIN -> source.hasLoginUrl; BookSourceViewModel.FILTER_NO_GROUP -> source.bookSourceGroup.isNullOrBlank()
            BookSourceViewModel.FILTER_ENABLED_EXPLORE -> source.enabledExplore; BookSourceViewModel.FILTER_DISABLED_EXPLORE -> !source.enabledExplore
            else -> filter.startsWith(BookSourceViewModel.PREFIX_GROUP) && source.bookSourceGroup?.split(
                ","
            )?.contains(filter.removePrefix(BookSourceViewModel.PREFIX_GROUP)) == true
        }
        filterMatch && (query.isBlank() || listOf(
            source.bookSourceName,
            source.bookSourceUrl,
            source.bookSourceGroup
        ).any { it?.contains(query, true) == true })
    }

private fun List<BookSourcePart>.sortFor(
    sort: BookSourceSort,
    ascending: Boolean,
    byDomain: Boolean
): List<BookSourcePart> {
    if (byDomain) {
        val domains = associateWith { NetworkUtils.getSubDomainOrNull(it.bookSourceUrl) ?: "#" }
        return sortedWith(compareBy<BookSourcePart> { domains.getValue(it) == "#" }
            .thenBy { domains.getValue(it) }
            .thenByDescending { it.lastUpdateTime })
    }
    val comparator = when (sort) {
        BookSourceSort.Name -> compareBy<BookSourcePart> { it.bookSourceName }
        BookSourceSort.Url -> compareBy { it.bookSourceUrl }; BookSourceSort.Weight -> compareBy { it.weight }
        BookSourceSort.Update -> compareByDescending<BookSourcePart> { it.lastUpdateTime }; BookSourceSort.Respond -> compareBy { it.respondTime }
        BookSourceSort.Enable -> compareByDescending<BookSourcePart> { it.enabled }.thenBy { it.bookSourceName }
        BookSourceSort.Default -> compareBy { it.customOrder }
    }
    return if (ascending) sortedWith(comparator) else sortedWith(comparator.reversed())
}

private fun String.displayName(application: Application) = when (this) {
    BookSourceViewModel.FILTER_ENABLED -> application.getString(io.legado.app.R.string.enabled)
    BookSourceViewModel.FILTER_DISABLED -> application.getString(io.legado.app.R.string.disabled)
    BookSourceViewModel.FILTER_LOGIN -> application.getString(io.legado.app.R.string.need_login)
    BookSourceViewModel.FILTER_NO_GROUP -> application.getString(io.legado.app.R.string.no_group)
    BookSourceViewModel.FILTER_ENABLED_EXPLORE -> application.getString(io.legado.app.R.string.enabled_explore)
    BookSourceViewModel.FILTER_DISABLED_EXPLORE -> application.getString(io.legado.app.R.string.disabled_explore)
    else -> removePrefix(BookSourceViewModel.PREFIX_GROUP)
}
