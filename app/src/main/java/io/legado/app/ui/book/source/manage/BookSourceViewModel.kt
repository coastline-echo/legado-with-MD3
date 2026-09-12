package io.legado.app.ui.book.source.manage

import android.app.Application
import io.legado.app.R
import android.net.Uri
import android.text.TextUtils
import androidx.core.net.toUri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.google.gson.JsonParser
import io.legado.app.constant.AppConst
import io.legado.app.data.AppDatabase
import io.legado.app.constant.AppPattern
import io.legado.app.data.entities.BookSource
import io.legado.app.data.entities.BookSourcePart
import io.legado.app.data.repository.BookSourceRepository
import io.legado.app.data.repository.UploadRepository
import io.legado.app.domain.gateway.BookSourceCheckFailure
import io.legado.app.domain.gateway.BookSourceCheckGateway
import io.legado.app.domain.gateway.BookSourceCheckResult
import io.legado.app.domain.gateway.BookSourceCheckStatus
import io.legado.app.domain.gateway.CheckSourceSettingsGateway
import io.legado.app.domain.gateway.OtherSettingsGateway
import io.legado.app.help.book.ContentProcessor
import io.legado.app.domain.usecase.BookSourceDedupUseCase
import io.legado.app.domain.usecase.bookSourceImportValueScore
import io.legado.app.domain.usecase.ChangeBookSourceUseCase
import io.legado.app.domain.usecase.ChangeSourceMigrationOptions
import io.legado.app.domain.usecase.BatchChangeBookSourceResult
import io.legado.app.help.http.decompressed
import io.legado.app.help.http.newCallResponseBody
import io.legado.app.help.http.okHttpClient
import io.legado.app.help.http.text
import io.legado.app.help.source.SourceHelp
import io.legado.app.ui.widget.components.importComponents.BaseImportUiState
import io.legado.app.ui.widget.components.importComponents.ImportItemWrapper
import io.legado.app.ui.widget.components.importComponents.ImportDuplicateItem
import io.legado.app.ui.widget.components.importComponents.ImportStatus
import io.legado.app.ui.widget.components.importComponents.ImportConflictReason
import io.legado.app.ui.widget.components.importComponents.ImportDecision
import io.legado.app.utils.GSON
import io.legado.app.utils.NetworkUtils
import io.legado.app.utils.BookSourceUrlConflict
import io.legado.app.utils.bookSourceImportDuplicateKey
import io.legado.app.utils.isInvalidBookSourceImportPattern
import io.legado.app.utils.isCustomBookSourceKey
import io.legado.app.utils.normalizeBookSourceUrl
import io.legado.app.utils.normalizeSearchUrlHint
import io.legado.app.utils.fromJsonArray
import io.legado.app.utils.fromJsonObject
import io.legado.app.utils.inputStream
import io.legado.app.utils.isAbsUrl
import io.legado.app.utils.isJsonArray
import io.legado.app.utils.isJsonObject
import io.legado.app.utils.isUri
import io.legado.app.utils.splitNotBlank
import kotlinx.collections.immutable.toImmutableList
import kotlinx.collections.immutable.toImmutableMap
import kotlinx.collections.immutable.toImmutableSet
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

class BookSourceViewModel(
    private val application: Application,
    private val database: AppDatabase,
    private val repository: BookSourceRepository,
    private val uploadRepository: UploadRepository,
    private val otherSettingsGateway: OtherSettingsGateway,
    private val checkGateway: BookSourceCheckGateway,
    private val checkSettingsGateway: CheckSourceSettingsGateway,
    private val dedupUseCase: BookSourceDedupUseCase,
    private val changeBookSourceUseCase: ChangeBookSourceUseCase,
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
        MutableStateFlow<BaseImportUiState<BookSource>>(BaseImportUiState.Idle)
    private val deletePreview = MutableStateFlow<BookSourceDeletePreviewUi?>(null)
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

    private val baseUiState = combine(
        listState,
        importState,
        checkGateway.state,
        checkSettingsGateway.settings,
    ) { state, importing, check, settings ->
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
                checkSearch = settings.checkSearch,
                checkDiscovery = settings.checkDiscovery,
                checkInfo = settings.checkInfo,
                checkCategory = settings.checkCategory,
                checkContent = settings.checkContent,
            ),
        )
    }

    val uiState = combine(baseUiState, deletePreview) { state, deleting ->
        state.copy(deletePreview = deleting)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), BookSourceUiState())

    fun onIntent(intent: BookSourceIntent) {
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
            is BookSourceIntent.Delete -> prepareDelete(intent.ids)
            is BookSourceIntent.PrepareDelete -> prepareDelete(intent.ids)
            BookSourceIntent.CancelDelete -> deletePreview.value = null
            BookSourceIntent.ConfirmDirectDelete -> confirmDirectDelete()
            BookSourceIntent.ConfirmChangeSourceDelete -> confirmChangeSourceDelete()
            is BookSourceIntent.SelectDeleteTarget -> deletePreview.update {
                it?.copy(recommendedTargetSourceUrl = intent.sourceUrl)
            }
            is BookSourceIntent.MoveToEdge -> moveToEdge(intent.ids, intent.toTop)
            is BookSourceIntent.MoveItem -> moveItem(intent.from, intent.to)
            BookSourceIntent.SaveSortOrder -> saveSortOrder()
            is BookSourceIntent.CommitSortOrder -> commitSortOrder(intent.ids, intent.ascending)
            is BookSourceIntent.AddToGroup -> updateGroups(intent.ids, intent.group, true)
            is BookSourceIntent.RemoveFromGroup -> updateGroups(intent.ids, intent.group, false)
            is BookSourceIntent.UpdateGroup -> updateGroup(intent.old, intent.new)
            is BookSourceIntent.DeleteGroup -> updateGroup(intent.group, "")
            is BookSourceIntent.CheckSelectedInterval -> checkInterval(intent.ids)
            is BookSourceIntent.StartCheck -> {
                if (checkGateway.state.value.isRunning) {
                    _effects.tryEmit(
                        BookSourceEffect.ShowSnackbar(
                            application.getString(io.legado.app.R.string.source_already_checking)
                        )
                    )
                } else {
                    viewModelScope.launch {
                        checkSettingsGateway.update(intent.options.toSettings())
                        _effects.emit(BookSourceEffect.StartCheck(intent.ids, intent.keyword))
                    }
                }
            }

            is BookSourceIntent.UpdateCheckOptions -> viewModelScope.launch {
                checkSettingsGateway.update(intent.options.toSettings())
            }

            BookSourceIntent.CancelCheck -> _effects.tryEmit(BookSourceEffect.CancelCheck)
            is BookSourceIntent.Import -> importSources(intent.text)
            is BookSourceIntent.Export -> exportSources(intent.uri, intent.ids)
            is BookSourceIntent.Upload -> uploadSources(intent.ids)
            is BookSourceIntent.ToggleImportItem -> updateImportItems { items ->
                val target = items.getOrNull(intent.index)
                if (target == null || !target.isSelectable) items else items.mapIndexed { index, item ->
                    when {
                        index == intent.index -> item.copy(
                            isSelected = !item.isSelected,
                            decision = if (!item.isSelected) ImportDecision.UseImport else ImportDecision.Skip,
                        )
                        target.duplicateGroupKey != null &&
                            item.duplicateGroupKey == target.duplicateGroupKey &&
                            !target.isSelected -> item.copy(isSelected = false, decision = ImportDecision.Skip)
                        else -> item
                    }
                }
            }

            is BookSourceIntent.ToggleImportAll -> updateImportItems { items ->
                if (!intent.selected) items.map { it.copy(isSelected = false) }
                else {
                    // 全选时按导入文件内重复组收敛，保留预先计算的推荐主项；
                    // 不依赖当前列表排序，重复候选统一取消选中。
                    val recommendedByGroup = items
                        .filter { it.isSelectable && it.status != ImportStatus.InternalDuplicate }
                        .groupBy { it.duplicateGroupKey }
                        .mapValues { (_, group) -> group.maxWithOrNull(
                            compareBy<ImportItemWrapper<BookSource>> { it.valueScore }
                                .thenBy { it.originalIndex }
                        )?.originalIndex }
                    items.map { item ->
                        val duplicate = item.status == ImportStatus.InternalDuplicate
                        val selected = item.isSelectable && !duplicate &&
                            (item.duplicateGroupKey == null || recommendedByGroup[item.duplicateGroupKey] == item.originalIndex)
                        item.copy(
                            isSelected = selected,
                            decision = if (selected) ImportDecision.UseImport else if (duplicate) ImportDecision.Skip else item.decision,
                        )
                    }
                }
            }

            is BookSourceIntent.SetImportDecision -> updateImportItems { items ->
                val target = items.getOrNull(intent.index)
                items.mapIndexed { index, item ->
                    if (index == intent.index && item.isSelectable) {
                        val decision = intent.decision
                            .takeUnless { item.oldData == null && it == ImportDecision.KeepLocal }
                            .takeUnless {
                            it == ImportDecision.KeepBoth && !item.canKeepBoth
                        } ?: ImportDecision.Skip
                        item.copy(
                            decision = decision,
                            isSelected = decision == ImportDecision.UseImport ||
                                decision == ImportDecision.KeepBoth,
                        )
                    } else if (target?.duplicateGroupKey != null &&
                        item.duplicateGroupKey == target.duplicateGroupKey &&
                        item.originalIndex != target.originalIndex &&
                        decisionSelectsImport(intent.decision)
                    ) {
                        item.copy(isSelected = false, decision = ImportDecision.Skip)
                    } else item
                }
            }

            is BookSourceIntent.SetImportDecisionForAll -> updateImportItems { items ->
                items.map { item ->
                    if (!item.isSelectable) item else when (intent.decision) {
                        ImportDecision.KeepLocal -> {
                            if (item.oldData != null) {
                                item.copy(decision = ImportDecision.KeepLocal, isSelected = false)
                            } else {
                                item.copy(decision = ImportDecision.Skip, isSelected = false)
                            }
                        }

                        ImportDecision.UseImport -> {
                            if (item.status == ImportStatus.InternalDuplicate) {
                                item.copy(decision = ImportDecision.Skip, isSelected = false)
                            } else {
                                item.copy(decision = ImportDecision.UseImport, isSelected = true)
                            }
                        }

                        ImportDecision.KeepBoth -> {
                            if (item.oldData != null && item.canKeepBoth) {
                                item.copy(decision = ImportDecision.KeepBoth, isSelected = true)
                            } else {
                                item.copy(decision = ImportDecision.Skip, isSelected = false)
                            }
                        }

                        ImportDecision.Skip -> item.copy(
                            decision = ImportDecision.Skip,
                            isSelected = false,
                        )
                    }
                }
            }

            is BookSourceIntent.UpdateImportItem -> updateImportItems { items ->
                items.mapIndexed { index, item -> if (index == intent.index) item.copy(data = intent.source) else item }
            }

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

            BookSourceIntent.CancelImport -> importState.value = BaseImportUiState.Idle
            BookSourceIntent.SaveImportedSources -> saveImportedSources()
        }
    }

    private fun prepareDelete(ids: Set<String>) {
        if (ids.isEmpty()) return
        viewModelScope.launch(Dispatchers.IO) {
            deletePreview.value = BookSourceDeletePreviewUi(
                sourceUrls = ids.toImmutableSet(),
                loading = true,
            )
            // 删除预览只需要查找规范化 URL 相同的书源，避免触发完整重复检测扫描。
            val selectedIdentities = ids.mapNotNull { normalizeBookSourceUrl(it)?.normalizedUrl }.toSet()
            val targetUrls = if (selectedIdentities.isEmpty()) {
                emptyList()
            } else {
                database.bookSourceDao.allUrls()
                    .asSequence()
                    .filter { sourceUrl ->
                        sourceUrl !in ids &&
                            normalizeBookSourceUrl(sourceUrl)?.normalizedUrl in selectedIdentities
                    }
                    .distinct()
                    .toList()
            }
            val previews = ids.mapNotNull { dedupUseCase.previewDelete(it) }
            deletePreview.value = BookSourceDeletePreviewUi(
                sourceUrls = previews.map { it.source.bookSourceUrl }.toImmutableSet(),
                referencedBookCount = previews.sumOf { it.referencedBooks.size },
                hasCookie = previews.any { it.hasCookie },
                hasVariablesOrCache = previews.any { it.hasVariablesOrCache },
                cookieUrls = previews.flatMap { it.cookieUrls }.distinct().toImmutableList(),
                sharedCookieSourceUrls = previews.flatMap { it.sharedCookieSourceUrls }.distinct().toImmutableList(),
                sourceDataKeys = previews.flatMap { it.sourceDataKeys }.distinct().toImmutableList(),
                sourceDataItems = previews.flatMap { it.sourceDataItems }.toImmutableList(),
                recommendedTargetSourceUrl = targetUrls.firstOrNull(),
                targetSourceUrls = targetUrls.toImmutableList(),
            )
        }
    }

    private fun confirmDirectDelete() {
        val preview = deletePreview.value ?: return
        if (preview.hasCookie || preview.hasVariablesOrCache || preview.referencedBookCount > 0) {
            _effects.tryEmit(BookSourceEffect.ShowSnackbar(application.getString(io.legado.app.R.string.book_source_delete_requires_data_decision)))
            return
        }
        val ids = preview.sourceUrls
        deletePreview.value = null
        launch {
            repository.deleteSourceParts(parts(ids))
            checkGateway.clearResults(ids)
            selectedIds.update { it - ids }
        }
    }

    private fun confirmChangeSourceDelete() {
        val preview = deletePreview.value ?: return
        val targetUrl = preview.recommendedTargetSourceUrl ?: return
        viewModelScope.launch(Dispatchers.IO) {
            val target = repository.getBookSource(targetUrl)
            if (target == null) {
                _effects.emit(
                    BookSourceEffect.ShowSnackbar(
                        application.getString(io.legado.app.R.string.book_source_delete_target_missing)
                    )
                )
                return@launch
            }
            val books = preview.sourceUrls.flatMap { database.bookDao.getByOrigin(it) }
            val prepared = changeBookSourceUseCase.prepareBatchChangeTo(
                books = books,
                source = target,
                onProgress = { _, _, _ -> },
            )
            val result = if (prepared.canApply) {
                runCatching {
                    changeBookSourceUseCase.applyPreparedBatchChange(prepared, ChangeSourceMigrationOptions())
                }.getOrElse { BatchChangeBookSourceResult(0, 1, 0) }
            } else {
                BatchChangeBookSourceResult(0, prepared.failedCount, prepared.skippedCount)
            }
            if (!result.canDeleteOriginalSource) {
                _effects.emit(
                    BookSourceEffect.ShowSnackbar(
                        application.getString(
                            io.legado.app.R.string.book_source_delete_change_incomplete,
                            result.failedCount,
                            result.skippedCount,
                        )
                    )
                )
                return@launch
            }
            repository.deleteSourceParts(parts(preview.sourceUrls))
            checkGateway.clearResults(preview.sourceUrls)
            selectedIds.update { it - preview.sourceUrls }
            deletePreview.value = null
            _effects.emit(
                BookSourceEffect.ShowSnackbar(
                    application.getString(io.legado.app.R.string.book_source_delete_change_success)
                )
            )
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

    private fun commitSortOrder(ids: List<String>, ascending: Boolean) = launch {
        val sourcesById = repository.getAllPart().associateBy { it.bookSourceUrl }
        val orderSlots = ids.mapNotNull { sourcesById[it]?.customOrder }
            .let { if (ascending) it.sorted() else it.sortedDescending() }
        val ordered = ids.mapIndexedNotNull { index, id ->
            sourcesById[id]?.copy(
                customOrder = orderSlots.getOrNull(index) ?: return@mapIndexedNotNull null
            )
        }
        repository.updateOrder(ordered)
    }

    private fun checkInterval(ids: Set<String>) {
        val items = uiState.value.items
        val positions = items.mapIndexedNotNull { index, item -> index.takeIf { item.id in ids } }
        if (positions.isNotEmpty()) selectedIds.value =
            items.subList(positions.min(), positions.max() + 1).map { it.id }.toSet()
    }

    /** 解析导入内容、建立本地判重索引，并生成可交互的导入预览。 */
    private fun importSources(input: String) {
        importState.value = BaseImportUiState.Loading()
        launch {
            runCatching {
                fun progress(stage: String, current: Int = 0, total: Int = 0) {
                    importState.value = BaseImportUiState.Loading(stage = stage, current = current, total = total)
                }
                progress(application.getString(R.string.import_stage_read_file))
                // 大文件读取、JSON 解析、数据库查询和冲突预览都在 IO 线程完成，
                // 让每个阶段的 Loading 状态有机会在主线程重绘。
                withContext(Dispatchers.IO) {
                val text = if (input.isAbsUrl()) {
                    okHttpClient.newCallResponseBody {
                        if (input.endsWith("#requestWithoutUA")) {
                            url(input.substringBeforeLast("#requestWithoutUA")); header(
                                AppConst.UA_NAME,
                                "null"
                            )
                        } else url(input)
                    }.decompressed().text("utf-8")
                } else if (input.isUri()) {
                    input.toUri().inputStream(application).getOrThrow()
                        .bufferedReader()
                        .use { it.readText() }
                } else input
                progress(application.getString(R.string.import_stage_parse_content))
                val sources = parseImportSources(text, application)
                val settings = otherSettingsGateway.currentSettings
                progress(application.getString(R.string.import_stage_build_index))
                val localSources = repository.getAll()
                val referenceCounts = database.bookDao.countByOrigins().associate { it.origin to it.count }
                val cookieUrls = database.cookieDao.allUrls().toHashSet()
                val cacheKeys = database.cacheDao.allKeys().toHashSet()
                val variableCacheSources = cacheKeys.asSequence()
                    // v_<书源地址>_<变量名> 的格式用于建立来源索引。
                    .filter { it.startsWith("v_") }
                    .mapNotNull { it.removePrefix("v_").substringBeforeLast('_', "").takeIf(String::isNotBlank) }
                    .toHashSet()
                val localByUrl = localSources.associateBy { it.bookSourceUrl }
                val localIdentities = localSources.mapNotNull { normalizeBookSourceUrl(it.bookSourceUrl) }
                val localNormalizedUrls = localIdentities.mapTo(hashSetOf()) { it.normalizedUrl }
                val localHosts = localIdentities.mapTo(hashSetOf()) { it.host }
                val localByNormalizedUrl = localSources.mapNotNull { source ->
                    normalizeBookSourceUrl(source.bookSourceUrl)?.normalizedUrl?.let { it to source }
                }.groupBy({ it.first }, { it.second })
                val localByHost = localSources.mapNotNull { source ->
                    normalizeBookSourceUrl(source.bookSourceUrl)?.host?.let { it to source }
                }.groupBy({ it.first }, { it.second })
                val localBySearchHint = localSources.mapNotNull { source ->
                    normalizeSearchUrlHint(source.searchUrl, source.bookSourceUrl)?.let { it to source }
                }.groupBy({ it.first }, { it.second })
                val importEntries = sources.mapIndexed { index, source ->
                    ImportSourceEntry(
                        source = source,
                        originalIndex = index,
                        duplicateGroupKey = bookSourceImportDuplicateKey(source.bookSourceUrl),
                        valueScore = bookSourceImportValueScore(source),
                        lastUpdateTime = source.lastUpdateTime,
                    )
                }
                val displayGroupKeys = linkedMapOf<Int, String>()
                val displayGroups = groupBookSourceImportDisplay(
                    importEntries.map { entry ->
                        BookSourceImportDisplayEntry(
                            index = entry.originalIndex,
                            name = entry.source.bookSourceName,
                            url = entry.source.bookSourceUrl,
                            searchUrl = entry.source.searchUrl,
                        )
                    }
                )
                displayGroups.forEachIndexed { index, group ->
                    val label = group.asSequence()
                        .mapNotNull { importEntries[it].source.bookSourceName.trim().takeIf(String::isNotEmpty) }
                        .minOrNull()
                        ?: group.asSequence().map { importEntries[it].source.bookSourceUrl }.minOrNull().orEmpty()
                    group.forEach { displayGroupKeys[it] = "${label.lowercase(Locale.ROOT)}\u0000$index" }
                }
                val canonicalIndexes = importEntries.groupBy { it.duplicateGroupKey }
                    .mapValues { (_, entries) ->
                        entries.maxWithOrNull(
                            compareBy<ImportSourceEntry> { it.lastUpdateTime }
                                .thenBy { it.valueScore }
                                .thenByDescending { -it.originalIndex }
                        )?.originalIndex
                    }
                val duplicateGroupSizes = importEntries.groupingBy { it.duplicateGroupKey }.eachCount()
                val duplicateItemsByKey = importEntries.groupBy { it.duplicateGroupKey }
                    .mapValues { (_, entries) ->
                        entries.map { entry ->
                            ImportDuplicateItem(
                                index = entry.originalIndex + 1,
                                name = entry.source.bookSourceName,
                                url = entry.source.bookSourceUrl,
                            )
                        }.toImmutableList()
                    }
                progress(application.getString(R.string.import_stage_check_duplicates), total = importEntries.size)
                progress(application.getString(R.string.import_stage_prepare_details), total = importEntries.size)
                val wrappers = importEntries.mapIndexed { index, entry ->
                    if (index % 50 == 0) progress(application.getString(R.string.import_stage_prepare_details), index, importEntries.size)
                    val source = entry.source
                    val old = localByUrl[source.bookSourceUrl]
                    val identity = normalizeBookSourceUrl(source.bookSourceUrl)
                    val internalDuplicate = canonicalIndexes[entry.duplicateGroupKey] != entry.originalIndex &&
                        duplicateGroupSizes.getValue(entry.duplicateGroupKey) > 1
                    // 只有原始或比较后的地址相同，才能认定为同一个存储书源。
                    // 仅主机名或搜索地址相同都只是提示，不能自动替换已有书源。
                    val conflict = when {
                        identity == null && old != null -> BookSourceUrlConflict.Exact
                        identity == null && isCustomBookSourceKey(source.bookSourceUrl) -> BookSourceUrlConflict.None
                        identity == null -> BookSourceUrlConflict.Invalid
                        old != null -> BookSourceUrlConflict.Exact
                        identity.normalizedUrl in localNormalizedUrls -> BookSourceUrlConflict.Normalized
                        identity.host in localHosts -> BookSourceUrlConflict.SameHost
                        else -> BookSourceUrlConflict.None
                    }
                    val status = resolveBookSourceImportStatus(source, old, identity, internalDuplicate, conflict)
                    val comparisonSource = old ?: when (conflict) {
                        BookSourceUrlConflict.Normalized -> identity?.normalizedUrl
                            ?.let(localByNormalizedUrl::get)?.orEmpty()?.firstOrNull()
                        BookSourceUrlConflict.SameHost -> identity?.host
                            ?.let(localByHost::get)?.orEmpty()?.firstOrNull()
                        else -> null
                    }
                    val localCandidates = when (conflict) {
                        BookSourceUrlConflict.Normalized -> identity?.normalizedUrl
                            ?.let(localByNormalizedUrl::get).orEmpty()
                        BookSourceUrlConflict.SameHost -> identity?.host
                            ?.let(localByHost::get).orEmpty()
                        else -> old?.let { listOf(it) }.orEmpty()
                    }
                    // 搜索入口只提供辅助证据，但预览必须保留该入口命中的全部本地候选，
                    // 不能因 firstOrNull 丢失用户可选择的冲突对象。
                    val searchCandidates = normalizeSearchUrlHint(source.searchUrl, source.bookSourceUrl)
                        ?.let(localBySearchHint::get).orEmpty()
                    val allLocalCandidates = (localCandidates + searchCandidates)
                        .map { it.bookSourceUrl }
                        .distinct()
                        .toImmutableList()
                    val localCandidateMetadata = localCandidates.associate { candidate ->
                        candidate.bookSourceUrl to io.legado.app.ui.widget.components.importComponents.ImportLocalMetadata(
                            bookReferenceCount = referenceCounts[candidate.bookSourceUrl] ?: 0,
                            hasCookie = candidate.bookSourceUrl in cookieUrls,
                            hasVariablesOrCache = candidate.bookSourceUrl.hasCachedSourceData(cacheKeys, variableCacheSources),
                        )
                    }.toImmutableMap()
                    val searchUrlHint = normalizeSearchUrlHint(source.searchUrl, source.bookSourceUrl)
                        ?.let(localBySearchHint::get)?.firstOrNull()
                    ImportItemWrapper(
                            data = source,
                            oldData = comparisonSource,
                            localCandidateKeys = allLocalCandidates,
                            isSelected = status == ImportStatus.New ||
                                status == ImportStatus.IncompleteLocal,
                            isSelectable = status != ImportStatus.InvalidUrl &&
                                status != ImportStatus.InvalidPattern &&
                                status != ImportStatus.MissingSourceKey,
                            canKeepBoth = status == ImportStatus.HostConflict &&
                                comparisonSource != null &&
                                comparisonSource.bookSourceUrl != source.bookSourceUrl,
                            status = status,
                            conflictReason = when (status) {
                                ImportStatus.NormalizedConflict -> ImportConflictReason.NormalizedUrl
                                ImportStatus.HostConflict -> ImportConflictReason.SameHost
                                ImportStatus.InternalDuplicate -> ImportConflictReason.InternalDuplicate
                                ImportStatus.RawSourceKeyConflict -> ImportConflictReason.RawSourceKey
                                ImportStatus.InvalidUrl -> ImportConflictReason.InvalidUrl
                                ImportStatus.InvalidPattern -> ImportConflictReason.InvalidPattern
                                ImportStatus.MissingSourceKey -> ImportConflictReason.MissingSourceKey
                                ImportStatus.IncompleteImport -> ImportConflictReason.IncompleteImport
                                ImportStatus.IncompleteLocal -> ImportConflictReason.IncompleteLocal
                                ImportStatus.Update, ImportStatus.Existing -> ImportConflictReason.ExistingUrl
                                else -> null
                            },
                            normalizedUrl = identity?.normalizedUrl,
                            host = identity?.host,
                            searchUrlHint = searchUrlHint?.bookSourceName,
                            matchedSearchUrls = searchCandidates.map { it.searchUrl.orEmpty() }
                                .filter { it.isNotBlank() }.distinct().toImmutableList(),
                            decision = when {
                                status == ImportStatus.InvalidUrl || status == ImportStatus.InvalidPattern || status == ImportStatus.MissingSourceKey -> ImportDecision.Skip
                                status == ImportStatus.IncompleteImport -> ImportDecision.KeepLocal
                                status == ImportStatus.IncompleteLocal -> ImportDecision.UseImport
                                status == ImportStatus.New -> ImportDecision.UseImport
                                else -> ImportDecision.KeepLocal
                            },
                            localMetadata = comparisonSource?.let { local ->
                                io.legado.app.ui.widget.components.importComponents.ImportLocalMetadata(
                                    bookReferenceCount = referenceCounts[local.bookSourceUrl] ?: 0,
                                    hasCookie = local.bookSourceUrl in cookieUrls,
                                    hasVariablesOrCache = local.bookSourceUrl.hasCachedSourceData(cacheKeys, variableCacheSources),
                                )
                            },
                            localCandidateMetadata = localCandidateMetadata,
                            duplicateItems = duplicateItemsByKey[entry.duplicateGroupKey]
                                .orEmpty()
                                .filterNot { it.index == entry.originalIndex + 1 }
                                .toImmutableList(),
                            duplicateGroupKey = entry.duplicateGroupKey,
                            displayGroupKey = displayGroupKeys[entry.originalIndex],
                            valueScore = entry.valueScore,
                            originalIndex = entry.originalIndex,
                    )
                }
                progress(application.getString(R.string.import_stage_generate_preview), importEntries.size, importEntries.size)
                BaseImportUiState.Success(
                    source = input,
                    internalDuplicateCount = wrappers.count { it.status == ImportStatus.InternalDuplicate },
                    items = wrappers.sortedWith(
                        compareBy<ImportItemWrapper<BookSource>> { it.displayGroupKey ?: "\uFFFF" }
                            .thenBy { it.duplicateGroupKey ?: "\uFFFF" }
                            .thenByDescending { it.valueScore }
                            .thenBy { importStatusPriority(it.status) }
                            .thenBy { it.originalIndex }
                    ).toImmutableList(),
                    keepOriginalName = settings.importKeepName,
                    keepOriginalGroup = settings.importKeepGroup,
                    keepOriginalEnable = settings.importKeepEnable,
                )
                }
            }.onSuccess { importState.value = it }
                .onFailure {
                    val message = if (it is SecurityException) {
                        application.getString(io.legado.app.R.string.book_source_import_file_read_failed)
                    } else {
                        it.localizedMessage ?: application.getString(io.legado.app.R.string.book_source_import_failed)
                    }
                    importState.value = BaseImportUiState.Error(message)
                }
        }
    }

/** 仅解析导入文本并校验结构，不写入数据库，也不执行网络请求。 */
private suspend fun parseImportSources(text: String, application: Application): List<BookSource> {
        val sources = when {
            text.isJsonArray() -> GSON.fromJsonArray<BookSource>(text).getOrThrow()
            text.isJsonObject() -> {
                val objectValue = JsonParser.parseString(text).asJsonObject
                val sourceUrls = objectValue.getAsJsonArray("sourceUrls")
                if (sourceUrls != null) {
                    coroutineScope {
                        sourceUrls.map { element ->
                            async(Dispatchers.IO) {
                                val url = element.asString
                                val sourceText = okHttpClient.newCallResponseBody {
                                    if (url.endsWith("#requestWithoutUA")) {
                                        url(url.substringBeforeLast("#requestWithoutUA")); header(
                                            AppConst.UA_NAME,
                                            "null"
                                        )
                                    } else url(url)
                                }.decompressed().text("utf-8")
                                parseImportSources(sourceText, application)
                            }
                        }.awaitAll().flatten()
                    }
                } else listOf(GSON.fromJsonObject<BookSource>(text).getOrThrow())
            }

            else -> error(application.getString(io.legado.app.R.string.book_source_import_invalid_format))
        }
    require(sources.isNotEmpty() && sources.all { it.hasImportPayload() }) {
        application.getString(io.legado.app.R.string.book_source_import_not_source)
    }
    return sources
}

private fun String.hasCachedSourceData(cacheKeys: Set<String>, variableCacheSources: Set<String>): Boolean =
    this in cacheKeys ||
        "sourceVariable_$this" in cacheKeys ||
        "userInfo_$this" in cacheKeys ||
        "loginHeader_$this" in cacheKeys ||
        this in variableCacheSources

private fun BookSource.hasImportPayload(): Boolean =
    bookSourceUrl.isNotBlank() ||
        bookSourceName.isNotBlank() ||
        !searchUrl.isNullOrBlank() ||
        !exploreUrl.isNullOrBlank() ||
        !bookUrlPattern.isNullOrBlank() ||
        ruleSearch != null ||
        ruleExplore != null ||
        ruleBookInfo != null ||
        ruleToc != null ||
        ruleContent != null

    /** 以不可变快照更新导入预览，统一递增版本以刷新编辑和详情内容。 */
    private fun updateImportItems(transform: (List<ImportItemWrapper<BookSource>>) -> List<ImportItemWrapper<BookSource>>) {
        val state = importState.value as? BaseImportUiState.Success<BookSource> ?: return
        importState.value = state.copy(items = transform(state.items).toImmutableList(), version = state.version + 1)
    }

    private fun updateImportOptions(
        transform: (BaseImportUiState.Success<BookSource>) -> BaseImportUiState.Success<BookSource>
    ) {
        val state = importState.value as? BaseImportUiState.Success<BookSource> ?: return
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

    /** 按状态批量切换选择，不改变条目的判重结果或冲突决策。 */
    private fun selectImportStatus(status: ImportStatus) {
        val state = importState.value as? BaseImportUiState.Success<BookSource> ?: return
        val matching = state.items.filter { it.status == status }
        val select = matching.any { !it.isSelected }
        importState.value = state.copy(
            items = state.items.map { if (it.status == status) it.copy(isSelected = select) else it }
                .toImmutableList()
        )
    }

    /** 按最终选择和决策写入书源，并在写入前检查重复目标地址。 */
    private fun saveImportedSources() {
        val state = importState.value as? BaseImportUiState.Success<BookSource> ?: return
        launch {
            val newCount = state.items.count { it.isSelected && it.oldData == null && it.status == ImportStatus.New }
            val updateCount = state.items.count {
                it.isSelected && (
                    it.status == ImportStatus.Update ||
                        it.status == ImportStatus.Existing ||
                        it.status == ImportStatus.RawSourceKeyConflict ||
                        it.status == ImportStatus.NormalizedConflict
                    )
            }
            val skippedCount = state.items.count { !it.isSelected }
            val importedCount = state.items.count { it.isSelected }
            val sources = state.items.filter {
                it.isSelected &&
                    decisionSelectsImport(it.decision ?: ImportDecision.Skip) &&
                    it.status != ImportStatus.InvalidUrl &&
                    it.status != ImportStatus.InvalidPattern &&
                    it.status != ImportStatus.MissingSourceKey
            }.map { wrapper ->
                wrapper.data.copy().apply {
                    wrapper.oldData?.let { old ->
                        // 规范化地址冲突仍代表同一个存储书源。使用导入规则时沿用本地主键，
                        // 避免已有书籍的 origin、Cookie、缓存和变量因 URL 格式差异而失联。
                        if (wrapper.status == ImportStatus.NormalizedConflict) {
                            bookSourceUrl = old.bookSourceUrl
                        }
                        if (state.keepOriginalName) bookSourceName = old.bookSourceName
                        if (state.keepOriginalGroup) bookSourceGroup = old.bookSourceGroup
                        if (state.keepOriginalEnable) {
                            enabled = old.enabled
                            enabledExplore = old.enabledExplore
                        }
                        customOrder = old.customOrder
                    }
                    state.customGroup?.let { group ->
                        bookSourceGroup = if (state.isAddGroup) {
                            linkedSetOf<String>().apply {
                                bookSourceGroup?.splitNotBlank(AppPattern.splitGroupRegex)
                                    ?.let(::addAll)
                                add(group)
                            }.joinToString(",")
                        } else group
                    }
                }
            }
            val duplicateTargetKeys = sources.groupingBy { it.bookSourceUrl }.eachCount()
                .filterValues { it > 1 }
            if (duplicateTargetKeys.isNotEmpty()) {
                _effects.tryEmit(BookSourceEffect.ShowSnackbar(
                    application.getString(io.legado.app.R.string.import_status_normalized_conflict)
                ))
                return@launch
            }
            SourceHelp.insertBookSource(*sources.toTypedArray())
            ContentProcessor.upReplaceRules()
            importState.value = BaseImportUiState.Idle
            val summary = application.getString(
                io.legado.app.R.string.import_summary,
                importedCount,
                skippedCount,
                newCount,
                updateCount,
                state.items.count { it.status == ImportStatus.Existing },
                state.items.count { it.status == ImportStatus.NormalizedConflict },
                state.items.count { it.status == ImportStatus.HostConflict },
                state.internalDuplicateCount,
                state.items.count { it.status == ImportStatus.InvalidUrl || it.status == ImportStatus.InvalidPattern || it.status == ImportStatus.MissingSourceKey },
                state.items.count { it.status == ImportStatus.IncompleteImport || it.status == ImportStatus.IncompleteLocal },
            )
            _effects.tryEmit(BookSourceEffect.ImportFinished(summary))
        }
    }

    private fun exportSources(uri: Uri, ids: Set<String>) = launch {
        runCatching {
            val selected = repository.getAll().filter { ids.isEmpty() || it.bookSourceUrl in ids }
            application.contentResolver.openOutputStream(uri)?.bufferedWriter()
                ?.use { it.write(GSON.toJson(selected)) }
                ?: error(application.getString(io.legado.app.R.string.book_source_export_open_failed))
        }.onSuccess {
            _effects.tryEmit(BookSourceEffect.ShowSnackbar(application.getString(io.legado.app.R.string.export_success)))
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
                    actionLabel = application.getString(io.legado.app.R.string.book_source_copy_link),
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

private fun importStatusPriority(status: ImportStatus): Int = when (status) {
    ImportStatus.InvalidUrl, ImportStatus.InvalidPattern -> 0
    ImportStatus.MissingSourceKey -> 0
    ImportStatus.NormalizedConflict -> 1
    // 文件内重复项不可导入，放在可导入项之后，避免遮住第一条有效条目。
    ImportStatus.InternalDuplicate -> 7
    ImportStatus.Update, ImportStatus.Existing, ImportStatus.RawSourceKeyConflict -> 3
    ImportStatus.HostConflict -> 4
    ImportStatus.IncompleteImport, ImportStatus.IncompleteLocal -> 5
    ImportStatus.New -> 6
}

private fun decisionSelectsImport(decision: ImportDecision): Boolean =
    decision == ImportDecision.UseImport || decision == ImportDecision.KeepBoth

internal fun resolveBookSourceImportStatus(
    source: BookSource,
    old: BookSource?,
    identity: io.legado.app.utils.BookSourceUrlIdentity?,
    internalDuplicate: Boolean,
    conflict: BookSourceUrlConflict,
): ImportStatus = when {
    source.bookSourceUrl.isBlank() -> ImportStatus.MissingSourceKey
    isInvalidBookSourceImportPattern(source.bookSourceUrl) -> ImportStatus.InvalidPattern
    // 与本地完全相同的地址按已有书源处理，不显示为红色冲突。
    identity == null && old != null && source.bookSourceUrl == old.bookSourceUrl ->
        if (source.lastUpdateTime > old.lastUpdateTime) ImportStatus.Update else ImportStatus.Existing
    identity == null && old != null -> ImportStatus.RawSourceKeyConflict
    identity == null && isCustomBookSourceKey(source.bookSourceUrl) ->
        if (old == null) ImportStatus.New
        else if (source.lastUpdateTime > old.lastUpdateTime) ImportStatus.Update
        else ImportStatus.Existing
    identity == null -> ImportStatus.InvalidUrl
    internalDuplicate -> ImportStatus.InternalDuplicate
    conflict == BookSourceUrlConflict.Normalized -> ImportStatus.NormalizedConflict
    conflict == BookSourceUrlConflict.SameHost -> ImportStatus.HostConflict
    old != null && !source.hasCoreRules() && old.hasCoreRules() -> ImportStatus.IncompleteImport
    old != null && source.hasCoreRules() && !old.hasCoreRules() -> ImportStatus.IncompleteLocal
    old == null -> ImportStatus.New
    source.lastUpdateTime > old.lastUpdateTime -> ImportStatus.Update
    else -> ImportStatus.Existing
}

private data class ImportSourceEntry(
    val source: BookSource,
    val originalIndex: Int,
    val duplicateGroupKey: String,
    val valueScore: Int,
    val lastUpdateTime: Long,
)

private fun BookSource.hasCoreRules(): Boolean =
    ruleSearch != null && ruleBookInfo != null && ruleToc != null && ruleContent != null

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
        BookSourceSort.Url -> compareBy<BookSourcePart> {
            normalizeBookSourceUrl(it.bookSourceUrl)?.normalizedUrl ?: it.bookSourceUrl
        }.thenBy { it.bookSourceUrl }
        BookSourceSort.Weight -> compareBy { it.weight }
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
