package io.legado.app.feature.booksource.dedup

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.runtime.Immutable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.legado.app.R
import io.legado.app.domain.gateway.BookSourceCheckStatus
import io.legado.app.domain.usecase.BookSourceMatchLevel
import io.legado.app.domain.usecase.BookSourceMatchType
import io.legado.app.domain.usecase.BookSourceScanPhase
import io.legado.app.feature.booksource.delete.BookSourceDeleteImpactDialog
import io.legado.app.feature.booksource.delete.DeleteTargetPickerDialog
import io.legado.app.ui.book.source.manage.BookSourceCheckOptionsUi
import io.legado.app.ui.book.source.manage.CheckSourceBottomSheet
import io.legado.app.ui.theme.LegadoTheme
import io.legado.app.ui.theme.adaptiveContentPadding
import io.legado.app.ui.widget.components.AppScaffold
import io.legado.app.ui.widget.components.AppTextField
import io.legado.app.ui.widget.components.SearchBar
import io.legado.app.ui.widget.components.alert.AppAlertDialog
import io.legado.app.ui.widget.components.button.ActionChip
import io.legado.app.ui.widget.components.button.PrimaryButton
import io.legado.app.ui.widget.components.button.SecondaryButton
import io.legado.app.ui.widget.components.button.ToggleChip
import io.legado.app.ui.widget.components.button.series.SmallPlainButton
import io.legado.app.ui.widget.components.card.GlassCard
import io.legado.app.ui.widget.components.card.SelectionItemCard
import io.legado.app.ui.widget.components.icon.AppIcon
import io.legado.app.ui.widget.components.icon.AppIcons
import io.legado.app.ui.widget.components.lazylist.FastScrollLazyColumn
import io.legado.app.ui.widget.components.menu.AppAction
import io.legado.app.ui.widget.components.menu.AppActionGroup
import io.legado.app.ui.widget.components.menu.AppActionMenu
import io.legado.app.ui.widget.components.menu.AppMenuAnchor
import io.legado.app.ui.widget.components.modalBottomSheet.AppModalBottomSheet
import io.legado.app.ui.widget.components.modalBottomSheet.SheetAction
import io.legado.app.ui.widget.components.progressIndicator.AppCircularProgressIndicator
import io.legado.app.ui.widget.components.progressIndicator.AppLinearProgressIndicator
import io.legado.app.ui.widget.components.text.AppText
import io.legado.app.ui.widget.components.topbar.GlassMediumFlexibleTopAppBar
import io.legado.app.ui.widget.components.topbar.GlassTopAppBarDefaults
import io.legado.app.ui.widget.components.topbar.TopBarActionButton
import io.legado.app.ui.widget.components.topbar.TopBarNavigationButton
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.collections.immutable.toImmutableSet

private enum class DedupCheckSheet { Run, Settings }

@Immutable
private data class DedupEvidenceDetailUi(
    val group: BookSourceDedupGroupUi,
    val source: BookSourceDedupSourceUi,
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BookSourceDedupScreen(
    state: BookSourceDedupUiState,
    snackbarHostState: SnackbarHostState,
    onIntent: (BookSourceDedupIntent) -> Unit,
    onBackClick: () -> Unit,
    onEditSource: (String) -> Unit,
) {
    // 提交期间禁止退出页面，避免中途取消批次。
    val deleteExecuting = state.deletePreview?.executing == true
    BackHandler(enabled = deleteExecuting || state.selectionMode || state.searchVisible) {
        when {
            deleteExecuting -> Unit
            state.selectionMode -> onIntent(BookSourceDedupIntent.ExitSelectionMode)
            state.searchVisible -> onIntent(BookSourceDedupIntent.ToggleSearch)
        }
    }

    val scrollBehavior = GlassTopAppBarDefaults.defaultScrollBehavior()
    val listState = rememberLazyListState()
    val visibleGroups = remember(
        state.groups,
        state.searchQuery,
        state.filter,
        state.enabledFilter,
        state.sort,
        state.showIgnored,
    ) {
        state.visibleGroups
    }
    val visibleSourceCount = remember(visibleGroups) {
        visibleGroups.flatMapTo(hashSetOf()) { group -> group.sources.map { it.sourceUrl } }.size
    }
    var checkSheet by remember(state.checkSourceUrls) {
        mutableStateOf(if (state.checkSourceUrls != null) DedupCheckSheet.Run else null)
    }
    var checkOptionsDraft by remember(state.checkOptions) { mutableStateOf(state.checkOptions) }
    var evidenceDetail by remember { mutableStateOf<DedupEvidenceDetailUi?>(null) }

    DedupCheckSheets(
        sourceUrlsKey = state.checkSourceUrls,
        sourceUrls = state.checkSourceUrls.takeIf { checkSheet == DedupCheckSheet.Run },
        showSettings = checkSheet == DedupCheckSheet.Settings,
        options = checkOptionsDraft,
        onOptionsChange = { checkOptionsDraft = it },
        onOpenSettings = { checkSheet = DedupCheckSheet.Settings },
        onDismiss = {
            checkSheet = null
            checkOptionsDraft = state.checkOptions
            onIntent(BookSourceDedupIntent.CloseCheck)
        },
        onDismissSettings = {
            checkOptionsDraft = state.checkOptions
            checkSheet = DedupCheckSheet.Run
        },
        onSaveSettings = {
            onIntent(BookSourceDedupIntent.SetCheckOptions(checkOptionsDraft))
            checkSheet = DedupCheckSheet.Run
        },
        onConfirmCheck = { urls, keyword, options ->
            checkSheet = null
            onIntent(BookSourceDedupIntent.StartCheck(urls, keyword, options))
        },
    )

    AppAlertDialog(
        show = state.showRescanPrompt,
        onDismissRequest = { onIntent(BookSourceDedupIntent.DismissRescanPrompt) },
        title = stringResource(R.string.book_source_dedup_rescan),
        text = stringResource(R.string.book_source_dedup_rescan_confirm),
        confirmText = stringResource(R.string.ok),
        onConfirm = { onIntent(BookSourceDedupIntent.ConfirmRescan) },
        dismissText = stringResource(R.string.cancel),
        onDismiss = { onIntent(BookSourceDedupIntent.DismissRescanPrompt) },
    )

    DedupEvidenceDetailDialog(
        detail = evidenceDetail,
        onDismissRequest = { evidenceDetail = null },
    )

    state.inspectOptions?.let { options ->
        DeleteTargetPickerDialog(
            title = stringResource(R.string.governance_inspect),
            options = options,
            selectedUrl = null,
            onDismissRequest = { onIntent(BookSourceDedupIntent.DismissInspect) },
            onSelect = { onIntent(BookSourceDedupIntent.PrepareDelete(it)) },
        )
    }

    BookSourceDeleteImpactDialog(
        onMatchBooks = { onIntent(BookSourceDedupIntent.MatchBooks) },
        onCancelMatching = { onIntent(BookSourceDedupIntent.CancelMatching) },
        onSelectBookTarget = { book, target -> onIntent(BookSourceDedupIntent.SelectBookTarget(book, target)) },
        onSetCredentials = { onIntent(BookSourceDedupIntent.SetCredentials(it)) },
        state = state.deletePreview,
        onDismissRequest = { onIntent(BookSourceDedupIntent.CancelDelete) },
        onSelectTarget = { sourceUrl, targetUrl ->
            onIntent(BookSourceDedupIntent.SelectDeleteTarget(sourceUrl, targetUrl))
        },
        onSelectTargetForAll = { targetUrl ->
            onIntent(BookSourceDedupIntent.SelectDeleteTargetForAll(targetUrl))
        },
        onCookieDecisionChange = { onIntent(BookSourceDedupIntent.SetDeleteCookieDecision(it)) },
        onOverwriteConflictsChange = {
            onIntent(BookSourceDedupIntent.SetDeleteOverwriteConflicts(it))
        },
        onDeleteUnknownCacheChange = {
            onIntent(BookSourceDedupIntent.SetDeleteUnknownCache(it))
        },
        onConfirmDirectDelete = { onIntent(BookSourceDedupIntent.ConfirmDirectDelete) },
        onConfirmMigrateAndDelete = { onIntent(BookSourceDedupIntent.ConfirmMigrateAndDelete) },
        onRetryFailedDeletes = { onIntent(BookSourceDedupIntent.RetryFailedDeletes) },
        onDismissOutcomes = { onIntent(BookSourceDedupIntent.DismissDeleteOutcomes) },
    )

    AppScaffold(
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            GlassMediumFlexibleTopAppBar(
                title = if (state.selectionMode) {
                    stringResource(
                        R.string.book_source_dedup_selected_count,
                        state.selectedSourceUrls.size,
                    )
                } else {
                    stringResource(R.string.book_source_dedup)
                },
                scrollBehavior = scrollBehavior,
                navigationIcon = {
                    if (state.selectionMode) {
                        TopBarActionButton(
                            onClick = { onIntent(BookSourceDedupIntent.ExitSelectionMode) },
                            imageVector = Icons.Default.Close,
                            contentDescription = stringResource(R.string.cancel),
                        )
                    } else {
                        TopBarNavigationButton(onClick = { if (!deleteExecuting) onBackClick() })
                    }
                },
                actions = {
                    if (state.selectionMode) {
                        SelectionTopBarActions(state = state, onIntent = onIntent)
                    } else {
                        NormalTopBarActions(state = state, onIntent = onIntent)
                    }
                },
                bottomContent = if (state.searchVisible) {
                    {
                        SearchBar(
                            query = state.searchQuery,
                            onQueryChange = { onIntent(BookSourceDedupIntent.SetSearchQuery(it)) },
                            onClear = { onIntent(BookSourceDedupIntent.SetSearchQuery("")) },
                            placeholder = stringResource(R.string.search_book_source),
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 6.dp),
                        )
                    }
                } else {
                    null
                },
            )
        },
    ) { padding ->
        FastScrollLazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .imePadding(),
            state = listState,
            contentPadding = adaptiveContentPadding(
                top = padding.calculateTopPadding(),
                bottom = padding.calculateBottomPadding() + 32.dp,
                horizontal = 16.dp,
            ),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            // 固定占位的顶部横幅槽位，始终位于筛选栏之前，
            // 避免异步加载完成后插入新 item 触发 LazyListState 锚定上推导致与顶栏重叠或被遮挡。
            item(key = "top-banners") {
                val hasAnyBanner = state.checkProgress != null ||
                    state.pendingCheckQueue ||
                    (state.scanning && state.scanProgress != null) ||
                    (!state.scanning && state.scanCheckpointAvailable) ||
                    (!state.scanning && !state.scanCheckpointAvailable && state.resultsStale)
                if (hasAnyBanner) {
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        state.checkProgress?.let { progressText ->
                            CheckProgressBanner(
                                text = progressText,
                                onCancel = { onIntent(BookSourceDedupIntent.CancelCheck) },
                            )
                        }
                        if (state.pendingCheckQueue) {
                            PendingCheckQueueBanner(
                                onResume = { onIntent(BookSourceDedupIntent.ResumeCheckQueue) },
                                onDiscard = { onIntent(BookSourceDedupIntent.DiscardCheckQueue) },
                            )
                        }
                        if (state.scanning && state.scanProgress != null) {
                            ScanProgressBanner(
                                progress = state.scanProgress,
                                onCancel = { onIntent(BookSourceDedupIntent.CancelScan) },
                            )
                        } else if (state.scanCheckpointAvailable) {
                            ScanCheckpointBanner(
                                showPreviousResults = state.scanIncomplete && state.groups.isNotEmpty(),
                                onResume = { onIntent(BookSourceDedupIntent.Scan) },
                                onFullRescan = { onIntent(BookSourceDedupIntent.ConfirmRescan) },
                                onDiscard = { onIntent(BookSourceDedupIntent.DiscardScanCheckpoint) },
                            )
                        } else if (state.resultsStale) {
                            StaleResultsBanner(
                                onRescan = { onIntent(BookSourceDedupIntent.Scan) },
                            )
                        }
                    }
                } else {
                    Spacer(modifier = Modifier.fillMaxWidth())
                }
            }

            item(key = "filter-row") {
                DedupFilterBar(state = state, onIntent = onIntent)
            }

            if (visibleGroups.isNotEmpty()) {
                item(key = "summary") {
                    AppText(
                        text = stringResource(
                            R.string.book_source_dedup_summary,
                            visibleGroups.size,
                            visibleSourceCount,
                        ),
                        style = LegadoTheme.typography.labelMedium,
                        color = LegadoTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }

            if (state.initialLoading && !state.scanning && visibleGroups.isEmpty()) {
                item(key = "initial-loading") {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 48.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        AppCircularProgressIndicator()
                    }
                }
            } else if (visibleGroups.isEmpty() && !state.scanning) {
                item(key = "empty-state") {
                    EmptyDedupState(state, onIntent)
                }
            } else {
                visibleGroups.forEach { group ->
                    item(key = "group:${group.groupId}") {
                        DedupGroupCard(
                            group = group,
                            canDelete = !state.scanning,
                            selectionMode = state.selectionMode,
                            selectedSourceUrls = state.selectedSourceUrls,
                            onIntent = onIntent,
                            onEditSource = onEditSource,
                            onShowEvidence = { source ->
                                evidenceDetail = DedupEvidenceDetailUi(group = group, source = source)
                            },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun NormalTopBarActions(
    state: BookSourceDedupUiState,
    onIntent: (BookSourceDedupIntent) -> Unit,
) {
    TopBarActionButton(
        onClick = { onIntent(BookSourceDedupIntent.ToggleSearch) },
        imageVector = Icons.Default.Search,
        contentDescription = stringResource(R.string.search),
    )
    TopBarActionButton(
        onClick = {
            if (state.scanning) onIntent(BookSourceDedupIntent.CancelScan)
            else onIntent(BookSourceDedupIntent.Scan)
        },
        imageVector = if (state.scanning) Icons.Default.Close else Icons.Default.Refresh,
        contentDescription = stringResource(
            if (state.scanning) R.string.cancel else R.string.book_source_dedup_scan
        ),
    )
    val sortActions = persistentListOf(
        AppAction(
            id = "sort_count",
            label = stringResource(R.string.book_source_dedup_sort_count),
            selected = state.sort == BookSourceDedupSort.DuplicateCount,
        ),
        AppAction(
            id = "sort_books",
            label = stringResource(R.string.book_source_dedup_sort_books),
            selected = state.sort == BookSourceDedupSort.ReferencedBooks,
        ),
        AppAction(
            id = "sort_score",
            label = stringResource(R.string.book_source_dedup_sort_score),
            selected = state.sort == BookSourceDedupSort.Score,
        ),
        AppAction(
            id = "sort_name",
            label = stringResource(R.string.book_source_dedup_sort_name),
            selected = state.sort == BookSourceDedupSort.Name,
        ),
    )
    val viewActions = persistentListOf(
        AppAction(
            id = "inspect_sources",
            label = stringResource(R.string.governance_inspect),
            enabled = !state.scanning,
        ),
        AppAction(
            id = "toggle_ignored",
            label = stringResource(R.string.book_source_dedup_show_ignored),
            checked = state.showIgnored,
        ),
        AppAction(
            id = "select_filtered",
            label = stringResource(R.string.book_source_dedup_select_filtered),
        ),
        AppAction(
            id = "select_redundant",
            enabled = state.canUseRecommendations,
            label = stringResource(R.string.book_source_dedup_select_redundant),
        ),
        AppAction(
            id = "select_all",
            label = stringResource(R.string.select_all),
        ),
    )
    AppActionMenu(
        groups = persistentListOf(
            AppActionGroup(id = "dedup_sort", actions = sortActions),
            AppActionGroup(id = "dedup_view", actions = viewActions),
        ),
        onAction = { id ->
            when (id) {
                "sort_count" -> onIntent(BookSourceDedupIntent.SetSort(BookSourceDedupSort.DuplicateCount))
                "sort_books" -> onIntent(BookSourceDedupIntent.SetSort(BookSourceDedupSort.ReferencedBooks))
                "sort_score" -> onIntent(BookSourceDedupIntent.SetSort(BookSourceDedupSort.Score))
                "sort_name" -> onIntent(BookSourceDedupIntent.SetSort(BookSourceDedupSort.Name))
                "toggle_ignored" -> onIntent(BookSourceDedupIntent.SetShowIgnored(!state.showIgnored))
                "inspect_sources" -> onIntent(BookSourceDedupIntent.InspectSources)
                "select_filtered" -> onIntent(BookSourceDedupIntent.SelectFiltered)
                "select_redundant" -> onIntent(BookSourceDedupIntent.SelectRedundantKeepingRecommended)
                "select_all" -> onIntent(BookSourceDedupIntent.SelectAll)
            }
        },
        anchor = AppMenuAnchor.Icon,
        title = stringResource(R.string.menu),
    ) {
        AppIcon(
            imageVector = Icons.Default.MoreVert,
            contentDescription = stringResource(R.string.menu),
            modifier = this.modifier,
        )
    }
}

@Composable
private fun SelectionTopBarActions(
    state: BookSourceDedupUiState,
    onIntent: (BookSourceDedupIntent) -> Unit,
) {
    val selected = state.selectedSourceUrls
    if (!state.scanning) TopBarActionButton(
        onClick = { onIntent(BookSourceDedupIntent.PrepareDeleteBatch(selected)) },
        imageVector = Icons.Default.Delete,
        contentDescription = stringResource(R.string.delete),
    )
    AppActionMenu(
        groups = persistentListOf(
            AppActionGroup(
                id = "dedup_selection_scope",
                actions = persistentListOf(
                    AppAction("select_filtered", stringResource(R.string.book_source_dedup_select_filtered)),
                    AppAction("select_all", stringResource(R.string.select_all)),
                    AppAction("invert_selection", stringResource(R.string.invert_selection)),
                ),
            ),
            AppActionGroup(
                id = "dedup_selection_actions",
                actions = persistentListOf(
                    AppAction("mark_retained", stringResource(R.string.book_source_dedup_mark_retained)),
                    AppAction("unmark_retained", stringResource(R.string.book_source_dedup_unmark_retained)),
                    AppAction("enable_batch", stringResource(R.string.enable_selection)),
                    AppAction("disable_batch", stringResource(R.string.disable_selection)),
                    AppAction("ignore_groups", stringResource(R.string.book_source_dedup_ignore_group)),
                    AppAction("unignore_groups", stringResource(R.string.book_source_dedup_unignore_group)),
                    AppAction("check_batch", stringResource(R.string.check_book_source)),
                ),
            ),
        ),
        onAction = { id ->
            when (id) {
                "select_filtered" -> onIntent(BookSourceDedupIntent.SelectFiltered)
                "select_all" -> onIntent(BookSourceDedupIntent.SelectAll)
                "invert_selection" -> onIntent(BookSourceDedupIntent.InvertSelection)
                "mark_retained" -> onIntent(BookSourceDedupIntent.SetRetainedBatch(selected, true))
                "unmark_retained" -> onIntent(BookSourceDedupIntent.SetRetainedBatch(selected, false))
                "enable_batch" -> onIntent(BookSourceDedupIntent.SetEnabledBatch(selected, true))
                "disable_batch" -> onIntent(BookSourceDedupIntent.SetEnabledBatch(selected, false))
                "ignore_groups" -> onIntent(BookSourceDedupIntent.SetSelectedGroupsIgnored(true))
                "unignore_groups" -> onIntent(BookSourceDedupIntent.SetSelectedGroupsIgnored(false))
                "check_batch" -> onIntent(BookSourceDedupIntent.OpenCheck(selected))
            }
        },
        anchor = AppMenuAnchor.Icon,
        title = stringResource(R.string.menu),
    ) {
        AppIcon(
            imageVector = Icons.Default.MoreVert,
            contentDescription = stringResource(R.string.menu),
            modifier = this.modifier,
        )
    }
}

@Composable
private fun DedupFilterBar(
    state: BookSourceDedupUiState,
    onIntent: (BookSourceDedupIntent) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            item(key = "enabled:all") {
                ToggleChip(
                    label = stringResource(R.string.all),
                    selected = state.enabledFilter == BookSourceEnabledFilter.All,
                    onToggle = { onIntent(BookSourceDedupIntent.SetEnabledFilter(BookSourceEnabledFilter.All)) },
                )
            }
            item(key = "enabled:on") {
                ToggleChip(
                    label = stringResource(R.string.enabled),
                    selected = state.enabledFilter == BookSourceEnabledFilter.Enabled,
                    onToggle = { onIntent(BookSourceDedupIntent.SetEnabledFilter(BookSourceEnabledFilter.Enabled)) },
                )
            }
            item(key = "enabled:off") {
                ToggleChip(
                    label = stringResource(R.string.disabled),
                    selected = state.enabledFilter == BookSourceEnabledFilter.Disabled,
                    onToggle = { onIntent(BookSourceDedupIntent.SetEnabledFilter(BookSourceEnabledFilter.Disabled)) },
                )
            }
            items(BookSourceMatchType.entries, key = { it.name }) { type ->
                ToggleChip(
                    label = matchTypeLabel(type),
                    selected = state.filter == type,
                    onToggle = {
                        onIntent(
                            BookSourceDedupIntent.SetFilter(
                                if (state.filter == type) null else type
                            )
                        )
                    },
                )
            }
            if (state.canUseRecommendations) item(key = "select_redundant") {
                ActionChip(
                    label = stringResource(R.string.book_source_dedup_select_redundant),
                    onClick = {
                        onIntent(BookSourceDedupIntent.SelectRedundantKeepingRecommended)
                    },
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DedupGroupCard(
    canDelete: Boolean,
    group: BookSourceDedupGroupUi,
    selectionMode: Boolean,
    selectedSourceUrls: Set<String>,
    onIntent: (BookSourceDedupIntent) -> Unit,
    onEditSource: (String) -> Unit,
    onShowEvidence: (BookSourceDedupSourceUi) -> Unit,
) {
    GlassCard {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .semantics { heading() },
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    AppText(
                        text = levelLabel(group.level),
                        style = LegadoTheme.typography.labelMedium,
                        color = when (group.level) {
                            BookSourceMatchLevel.Determined -> LegadoTheme.colorScheme.error
                            BookSourceMatchLevel.HighlySuspected -> LegadoTheme.colorScheme.primary
                            BookSourceMatchLevel.WeakHint -> LegadoTheme.colorScheme.onSurfaceVariant
                        },
                    )
                    AppText(
                        text = "${matchTypeLabel(group.matchType)} (${group.sources.size})",
                        style = LegadoTheme.typography.titleSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (group.isIgnored) {
                        AppText(
                            text = stringResource(R.string.book_source_dedup_group_ignored_tag),
                            style = LegadoTheme.typography.labelSmall,
                            color = LegadoTheme.colorScheme.outline,
                        )
                    }
                }
                AppActionMenu(
                    groups = persistentListOf(
                        AppActionGroup(
                            id = "group_actions",
                            actions = persistentListOf(
                                AppAction(
                                    id = "select_group",
                                    label = stringResource(R.string.book_source_dedup_select_group),
                                ),
                                AppAction(
                                    id = "check_group",
                                    label = stringResource(R.string.book_source_dedup_check_group),
                                ),
                                AppAction(
                                    id = "toggle_ignore",
                                    label = stringResource(
                                        if (group.isIgnored) R.string.book_source_dedup_unignore_group
                                        else R.string.book_source_dedup_ignore_group
                                    ),
                                ),
                            ),
                        )
                    ),
                    onAction = { id ->
                        when (id) {
                            "select_group" -> onIntent(BookSourceDedupIntent.SelectGroup(group.groupId))
                            "check_group" -> onIntent(
                                BookSourceDedupIntent.OpenCheck(
                                    group.sources.mapTo(hashSetOf()) { it.sourceUrl }
                                )
                            )
                            "toggle_ignore" -> onIntent(BookSourceDedupIntent.ToggleGroupIgnored(group.groupId))
                        }
                    },
                    anchor = AppMenuAnchor.Row,
                    title = stringResource(R.string.menu),
                ) {
                    SmallPlainButton(
                        onClick = null,
                        icon = Icons.Default.MoreVert,
                        contentDescription = stringResource(R.string.menu),
                    )
                }
            }

            group.sources.forEach { source ->
                // 标签按「文本 to 是否强调」收集：强调项用 primary，其余用 onSurfaceVariant
                val tags = buildList {
                    if (source.isRecommended) {
                        add(stringResource(R.string.book_source_dedup_recommended) to true)
                    }
                    if (source.isRetained) {
                        add(stringResource(R.string.book_source_dedup_retained) to true)
                    }
                    source.checkStatus?.let { add(checkStatusLabel(it) to true) }
                    add(stringResource(R.string.book_source_dedup_score_format, source.score) to false)
                    if (source.referencedBookCount > 0) {
                        add(
                            stringResource(R.string.book_source_dedup_books_count, source.referencedBookCount) to false
                        )
                    }
                    if (source.hasCookie) {
                        add(stringResource(R.string.book_source_dedup_cookie_tag) to false)
                    }
                    if (source.hasVariablesOrCache) {
                        add(stringResource(R.string.book_source_dedup_cache_tag) to false)
                    }
                }
                val tagsLine = tags.joinToString(" · ") { it.first }
                val extraEvidences = source.evidenceTypes
                    .filterNot { it == group.matchType }
                    .distinct()
                    .map { matchTypeLabel(it) }
                val extraEvidenceText = if (extraEvidences.isNotEmpty()) {
                    stringResource(
                        R.string.book_source_dedup_extra_evidence,
                        extraEvidences.joinToString(" · "),
                    )
                } else {
                    null
                }
                val fullA11yDesc = buildString {
                    append(source.name).append(", ").append(source.sourceUrl)
                    if (tagsLine.isNotEmpty()) append(", ").append(tagsLine)
                    if (extraEvidenceText != null) append(", ").append(extraEvidenceText)
                }
                SelectionItemCard(
                    title = source.name,
                    supportingContent = {
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            AppText(
                                text = source.sourceUrl,
                                style = LegadoTheme.typography.bodySmall,
                                color = LegadoTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            if (tags.isNotEmpty()) {
                                // 元信息按原子 token 排布：单个标签不折行，避免「校验成功」被拆成两行
                                FlowRow(
                                    modifier = Modifier.clearAndSetSemantics { },
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalArrangement = Arrangement.spacedBy(2.dp),
                                ) {
                                    tags.forEach { (tagText, emphasized) ->
                                        AppText(
                                            text = tagText,
                                            style = LegadoTheme.typography.labelSmall,
                                            color = if (emphasized) {
                                                LegadoTheme.colorScheme.primary
                                            } else {
                                                LegadoTheme.colorScheme.onSurfaceVariant
                                            },
                                            maxLines = 1,
                                            softWrap = false,
                                        )
                                    }
                                }
                            }
                            if (extraEvidences.isNotEmpty()) {
                                // 卡片只给证据数量，全文交给证据详情弹窗，避免长证据被截断
                                AppText(
                                    text = stringResource(
                                        R.string.book_source_dedup_extra_evidence_count,
                                        extraEvidences.size,
                                    ),
                                    style = LegadoTheme.typography.labelSmall,
                                    color = LegadoTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.clickable { onShowEvidence(source) },
                                )
                            }
                        }
                    },
                    isEnabled = source.enabled,
                    isSelected = source.sourceUrl in selectedSourceUrls,
                    inSelectionMode = selectionMode,
                    containerColor = LegadoTheme.colorScheme.onSheetContent,
                    contentDescription = fullA11yDesc,
                    enableSwitchContentDescription = stringResource(
                        R.string.book_source_dedup_toggle_enable,
                        source.name,
                    ),
                    onToggleSelection = {
                        onIntent(BookSourceDedupIntent.ToggleSelection(source.sourceUrl))
                    },
                    onEnabledChange = { enabled ->
                        onIntent(BookSourceDedupIntent.SetEnabled(source.sourceUrl, enabled))
                    },
                    trailingAction = {
                        SmallPlainButton(
                            onClick = { onEditSource(source.sourceUrl) },
                            icon = AppIcons.Edit,
                            contentDescription = stringResource(R.string.edit),
                        )
                        AppActionMenu(
                            groups = persistentListOf(
                                AppActionGroup(
                                    id = "source_row_actions",
                                    actions = persistentListOf(
                                        AppAction(
                                            id = "show_evidence",
                                            label = stringResource(R.string.book_source_dedup_evidence_detail_action),
                                        ),
                                        AppAction(
                                            id = "toggle_retained",
                                            label = stringResource(
                                                if (source.isRetained) R.string.book_source_dedup_unmark_retained
                                                else R.string.book_source_dedup_mark_retained
                                            ),
                                        ),
                                        AppAction(
                                            id = "check_source",
                                            label = stringResource(R.string.check_book_source),
                                        ),
                                        AppAction(
                                            id = "delete_source",
                                            enabled = canDelete,
                                            label = stringResource(R.string.delete),
                                            destructive = true,
                                        ),
                                    ),
                                )
                            ),
                            onAction = { id ->
                                when (id) {
                                    "show_evidence" -> onShowEvidence(source)
                                    "toggle_retained" -> onIntent(BookSourceDedupIntent.ToggleRetained(source.sourceUrl))
                                    "check_source" -> onIntent(BookSourceDedupIntent.OpenCheck(setOf(source.sourceUrl)))
                                    "delete_source" -> onIntent(BookSourceDedupIntent.PrepareDelete(source.sourceUrl))
                                }
                            },
                            anchor = AppMenuAnchor.Row,
                            title = "${source.name} ${stringResource(R.string.menu)}",
                        ) {
                            SmallPlainButton(
                                onClick = null,
                                icon = Icons.Default.MoreVert,
                                contentDescription = stringResource(R.string.menu),
                            )
                        }
                    },
                )
            }
        }
    }
}

@Composable
private fun CheckProgressBanner(
    text: String,
    onCancel: () -> Unit,
) {
    GlassCard {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            AppText(
                text = text,
                style = LegadoTheme.typography.bodyMedium,
                modifier = Modifier.weight(1f),
            )
            SmallPlainButton(
                text = stringResource(R.string.cancel),
                onClick = onCancel,
            )
        }
    }
}

@Composable
private fun PendingCheckQueueBanner(
    onResume: () -> Unit,
    onDiscard: () -> Unit,
) {
    GlassCard {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            AppText(
                text = stringResource(R.string.book_source_dedup_pending_check_banner),
                style = LegadoTheme.typography.bodyMedium,
                modifier = Modifier.weight(1f),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                SmallPlainButton(
                    text = stringResource(R.string.book_source_dedup_discard_check),
                    onClick = onDiscard,
                )
                SmallPlainButton(
                    text = stringResource(R.string.book_source_dedup_resume_check),
                    icon = Icons.Default.PlayArrow,
                    onClick = onResume,
                )
            }
        }
    }
}

@Composable
private fun ScanProgressBanner(
    progress: BookSourceDedupScanProgressUi,
    onCancel: () -> Unit,
) {
    val phaseLabel = when (progress.phase) {
        BookSourceScanPhase.Indexing -> stringResource(R.string.book_source_dedup_phase_indexing)
        BookSourceScanPhase.Analyzing -> stringResource(R.string.book_source_dedup_phase_analyzing)
        BookSourceScanPhase.Finalizing -> stringResource(R.string.book_source_dedup_phase_finalizing)
    }
    GlassCard {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                AppText(
                    text = stringResource(
                        R.string.book_source_dedup_scanning_progress,
                        phaseLabel,
                        progress.completed,
                        progress.total,
                        progress.candidateCount,
                    ),
                    style = LegadoTheme.typography.bodyMedium,
                    modifier = Modifier.weight(1f),
                )
                SmallPlainButton(
                    text = stringResource(R.string.cancel),
                    onClick = onCancel,
                )
            }
            if (progress.total > 0) {
                AppLinearProgressIndicator(
                    progress = (progress.completed.toFloat() / progress.total).coerceIn(0f, 1f),
                    modifier = Modifier.fillMaxWidth(),
                )
            } else {
                AppLinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }
        }
    }
}

@Composable
private fun ScanCheckpointBanner(
    showPreviousResults: Boolean,
    onResume: () -> Unit,
    onDiscard: () -> Unit,
    onFullRescan: () -> Unit,
) {
    GlassCard {
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 16.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                AppText(
                    text = stringResource(R.string.book_source_dedup_unfinished),
                    style = LegadoTheme.typography.titleSmall,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = onDiscard) {
                    AppText(
                        text = stringResource(R.string.book_source_dedup_discard_checkpoint),
                        style = LegadoTheme.typography.labelLarge,
                        color = LegadoTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            if (showPreviousResults) {
                AppText(
                    text = stringResource(R.string.book_source_dedup_incomplete_hint),
                    style = LegadoTheme.typography.bodySmall,
                    color = LegadoTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(bottom = 12.dp),
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                SecondaryButton(
                    text = stringResource(R.string.book_source_dedup_full_rescan),
                    modifier = Modifier.weight(1f),
                    onClick = onFullRescan,
                )
                PrimaryButton(
                    text = stringResource(R.string.book_source_dedup_resume_scan),
                    modifier = Modifier.weight(1f),
                    onClick = onResume,
                )
            }
        }
    }
}

@Composable
private fun StaleResultsBanner(onRescan: () -> Unit) {
    GlassCard {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            AppText(
                text = stringResource(R.string.book_source_dedup_stale_hint),
                style = LegadoTheme.typography.bodyMedium,
                modifier = Modifier.weight(1f),
            )
            SmallPlainButton(
                text = stringResource(R.string.book_source_dedup_rescan),
                onClick = onRescan,
            )
        }
    }
}

@Composable
private fun EmptyDedupState(
    state: BookSourceDedupUiState,
    onIntent: (BookSourceDedupIntent) -> Unit,
) {
    val (message, action, intent) = when (state.emptyReason) {
        DedupEmptyReason.AlgorithmOutdated -> Triple(
            R.string.book_source_dedup_algorithm_outdated_hint,
            R.string.book_source_dedup_full_rescan, BookSourceDedupIntent.ConfirmRescan,
        )
        DedupEmptyReason.Filtered -> Triple(
            R.string.book_source_dedup_filter_empty_hint,
            R.string.book_source_dedup_clear_filter, BookSourceDedupIntent.ClearFilters,
        )
        DedupEmptyReason.Incomplete -> Triple(
            R.string.book_source_dedup_unfinished,
            R.string.book_source_dedup_full_rescan, BookSourceDedupIntent.ConfirmRescan,
        )
        DedupEmptyReason.NotScanned -> Triple(
            R.string.book_source_dedup_not_scanned,
            R.string.book_source_dedup_scan, BookSourceDedupIntent.Scan,
        )
        DedupEmptyReason.NoDuplicates -> Triple(
            R.string.book_source_dedup_empty_hint,
            R.string.book_source_dedup_rescan, BookSourceDedupIntent.ConfirmRescan,
        )
    }
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 48.dp),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            AppText(
                text = stringResource(message),
                style = LegadoTheme.typography.bodyLarge,
                color = LegadoTheme.colorScheme.onSurfaceVariant,
            )
            if (!state.scanCheckpointAvailable || state.groups.isNotEmpty()) {
                ActionChip(label = stringResource(action), onClick = { onIntent(intent) })
            }
        }
    }
}

@Composable
private fun DedupCheckSheets(
    sourceUrlsKey: Set<String>?,
    sourceUrls: Set<String>?,
    showSettings: Boolean,
    options: BookSourceCheckOptionsUi,
    onOptionsChange: (BookSourceCheckOptionsUi) -> Unit,
    onOpenSettings: () -> Unit,
    onDismiss: () -> Unit,
    onDismissSettings: () -> Unit,
    onSaveSettings: () -> Unit,
    onConfirmCheck: (Set<String>, String, BookSourceCheckOptionsUi) -> Unit,
) {
    val defaultKeyword = stringResource(R.string.book_source_check_default_keyword)
    var keyword by remember(sourceUrlsKey, defaultKeyword) { mutableStateOf(defaultKeyword) }

    AppModalBottomSheet(
        data = sourceUrls,
        onDismissRequest = onDismiss,
        title = stringResource(R.string.check_book_source),
        startSheetAction = SheetAction(
            onClick = onOpenSettings,
            icon = AppIcons.Settings,
            contentDescription = stringResource(R.string.check_source_config),
        ),
        endSheetAction = SheetAction(
            onClick = { sourceUrls?.let { onConfirmCheck(it, keyword.trim(), options) } },
            icon = AppIcons.Check,
            contentDescription = stringResource(R.string.check_book_source),
        ),
    ) {
        AppTextField(
            value = keyword,
            onValueChange = { keyword = it },
            label = stringResource(R.string.search_book_key),
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = 16.dp),
            singleLine = true,
        )
    }

    CheckSourceBottomSheet(
        show = showSettings,
        timeoutSeconds = options.timeoutSeconds,
        threadCount = options.threadCount,
        writeSourceComment = options.writeSourceComment,
        quickMode = options.quickMode,
        checkDomain = options.checkDomain,
        checkSearch = options.checkSearch,
        checkDiscovery = options.checkDiscovery,
        checkInfo = options.checkInfo,
        checkCategory = options.checkCategory,
        checkContent = options.checkContent,
        onTimeoutChange = { onOptionsChange(options.copy(timeoutSeconds = it)) },
        onThreadCountChange = { onOptionsChange(options.copy(threadCount = it)) },
        onWriteSourceCommentChange = { onOptionsChange(options.copy(writeSourceComment = it)) },
        onQuickModeChange = { onOptionsChange(options.copy(quickMode = it)) },
        onCheckDomainChange = { onOptionsChange(options.copy(checkDomain = it)) },
        onCheckSearchChange = { enabled ->
            onOptionsChange(
                options.copy(
                    checkSearch = enabled,
                    checkDiscovery = options.checkDiscovery || !enabled,
                )
            )
        },
        onCheckDiscoveryChange = { enabled ->
            onOptionsChange(
                options.copy(
                    checkDiscovery = enabled,
                    checkSearch = options.checkSearch || !enabled,
                )
            )
        },
        onCheckInfoChange = { enabled ->
            onOptionsChange(
                options.copy(
                    checkInfo = enabled,
                    checkCategory = options.checkCategory && enabled,
                    checkContent = options.checkContent && enabled,
                )
            )
        },
        onCheckCategoryChange = { enabled ->
            onOptionsChange(
                options.copy(
                    checkCategory = enabled,
                    checkContent = options.checkContent && enabled,
                )
            )
        },
        onCheckContentChange = { onOptionsChange(options.copy(checkContent = it)) },
        onConfirm = onSaveSettings,
        onDismiss = onDismissSettings,
    )
}

@Composable
private fun DedupEvidenceDetailDialog(
    detail: DedupEvidenceDetailUi?,
    onDismissRequest: () -> Unit,
) {
    AppAlertDialog(
        data = detail,
        onDismissRequest = onDismissRequest,
        title = stringResource(R.string.book_source_dedup_evidence_detail_title),
        onConfirm = { onDismissRequest() },
        content = { item ->
            val group = item.group
            val source = item.source
            val allEvidences = source.evidenceTypes.distinct().map { matchTypeLabel(it) }
            val extraEvidences = source.evidenceTypes
                .filterNot { it == group.matchType }
                .distinct()
                .map { matchTypeLabel(it) }
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                GlassCard(containerColor = LegadoTheme.colorScheme.onSheetContent) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        AppText(
                            text = source.name,
                            style = LegadoTheme.typography.titleSmall,
                        )
                        AppText(
                            text = source.sourceUrl,
                            style = LegadoTheme.typography.bodySmall,
                            color = LegadoTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                AppText(
                    text = stringResource(
                        R.string.book_source_dedup_evidence_primary,
                        matchTypeLabel(group.matchType),
                        levelLabel(group.level),
                    ),
                    style = LegadoTheme.typography.bodyMedium,
                )
                AppText(
                    text = stringResource(
                        R.string.book_source_dedup_evidence_extra_all,
                        if (extraEvidences.isNotEmpty()) extraEvidences.joinToString(" · ")
                        else if (allEvidences.isNotEmpty()) allEvidences.joinToString(" · ")
                        else stringResource(R.string.not_available),
                    ),
                    style = LegadoTheme.typography.bodyMedium,
                    color = LegadoTheme.colorScheme.onSurfaceVariant,
                )
                val summaryTags = buildList {
                    if (source.isRecommended) add(stringResource(R.string.book_source_dedup_recommended))
                    if (source.isRetained) add(stringResource(R.string.book_source_dedup_retained))
                    add(stringResource(R.string.book_source_dedup_score_format, source.score))
                    if (source.referencedBookCount > 0) {
                        add(stringResource(R.string.book_source_dedup_books_count, source.referencedBookCount))
                    }
                    if (source.hasCookie) add(stringResource(R.string.book_source_dedup_cookie_tag))
                    if (source.hasVariablesOrCache) add(stringResource(R.string.book_source_dedup_cache_tag))
                    source.checkStatus?.let { add(checkStatusLabel(it)) }
                }
                if (summaryTags.isNotEmpty()) {
                    AppText(
                        text = summaryTags.joinToString(" · "),
                        style = LegadoTheme.typography.bodySmall,
                        color = LegadoTheme.colorScheme.primary,
                    )
                }
            }
        },
    )
}

@Composable
private fun levelLabel(level: BookSourceMatchLevel): String = stringResource(
    when (level) {
        BookSourceMatchLevel.Determined -> R.string.book_source_dedup_level_determined
        BookSourceMatchLevel.HighlySuspected -> R.string.book_source_dedup_level_high
        BookSourceMatchLevel.WeakHint -> R.string.book_source_dedup_level_weak
    }
)

@Composable
private fun matchTypeLabel(type: BookSourceMatchType): String = stringResource(
    when (type) {
        BookSourceMatchType.SameBaseAddress -> R.string.book_source_dedup_match_same_base
        BookSourceMatchType.SameAccessSite -> R.string.book_source_dedup_match_same_site
        BookSourceMatchType.SameHostDifferentEndpoint -> R.string.book_source_dedup_match_same_host
        BookSourceMatchType.SameRedirectAddress -> R.string.book_source_dedup_match_same_redirect
        BookSourceMatchType.SameSearchEntry -> R.string.book_source_dedup_match_same_search
        BookSourceMatchType.SimilarStructure -> R.string.book_source_dedup_match_similar_structure
        BookSourceMatchType.SimilarName -> R.string.book_source_dedup_match_similar_name
    }
)

@Composable
private fun checkStatusLabel(status: BookSourceCheckStatus): String = stringResource(
    when (status) {
        BookSourceCheckStatus.Pending -> R.string.book_source_check_waiting
        BookSourceCheckStatus.Running -> R.string.book_source_check_running
        BookSourceCheckStatus.Succeeded -> R.string.book_source_check_succeeded
        BookSourceCheckStatus.Failed -> R.string.import_status_error
        BookSourceCheckStatus.Cancelled -> R.string.book_source_check_item_cancelled
        BookSourceCheckStatus.Expired -> R.string.book_source_check_results_expired
    }
)
