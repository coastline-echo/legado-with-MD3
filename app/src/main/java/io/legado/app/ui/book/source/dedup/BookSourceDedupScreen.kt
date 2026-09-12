package io.legado.app.ui.book.source.dedup

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.AssistChip
import androidx.compose.material3.AssistChipDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.legado.app.R
import io.legado.app.service.BookSourceCheckService
import io.legado.app.service.BookSourceDedupScanWorker
import io.legado.app.domain.usecase.BookSourceMatchType
import io.legado.app.domain.usecase.BookSourceMatchLevel
import io.legado.app.domain.usecase.BookSourceScanPhase
import io.legado.app.domain.usecase.BookSourceRelationNote
import io.legado.app.domain.usecase.BookSourceRelationshipEvidence
import io.legado.app.domain.usecase.BookSourceRuleStatus
import io.legado.app.domain.gateway.BookSourceCheckStatus
import io.legado.app.domain.usecase.UnknownCacheMigrationDecision
import io.legado.app.domain.usecase.FileCacheMigrationDecision
import io.legado.app.ui.book.source.manage.BookSourceDeletePreviewUi
import io.legado.app.ui.book.source.manage.canMigrateAllSources
import io.legado.app.ui.book.source.manage.CheckBookSourceSheet
import io.legado.app.ui.book.source.manage.CheckSourceBottomSheet
import io.legado.app.ui.theme.LegadoTheme
import io.legado.app.ui.widget.components.ActionItem
import io.legado.app.ui.widget.components.SelectionActions
import io.legado.app.ui.widget.components.button.series.SmallPlainButton
import io.legado.app.ui.widget.components.button.series.MediumTonalButton
import io.legado.app.ui.widget.components.card.GlassCard
import io.legado.app.ui.widget.components.card.SelectionItemCard
import io.legado.app.ui.widget.components.lazylist.FastScrollLazyColumn
import io.legado.app.ui.widget.components.menuItem.RoundDropdownMenuItem
import io.legado.app.ui.widget.components.divider.PillDivider
import io.legado.app.ui.widget.components.text.AppText
import io.legado.app.ui.widget.components.progressIndicator.AppLinearProgressIndicator
import io.legado.app.ui.widget.components.icon.AppIcons
import io.legado.app.ui.widget.components.list.ListScaffold
import io.legado.app.ui.widget.components.topbar.TopBarActionButton
import io.legado.app.ui.widget.components.alert.AppAlertDialog
import io.legado.app.utils.toastOnUi
import kotlinx.coroutines.flow.collectLatest
import kotlinx.collections.immutable.toImmutableSet
import org.koin.androidx.compose.koinViewModel

@OptIn(ExperimentalMaterial3Api::class)
@Composable
/** 路由层负责连接 ViewModel、生命周期事件和宿主导航回调。 */
fun BookSourceDedupRouteScreen(
    viewModel: BookSourceDedupViewModel = koinViewModel(),
    onBackClick: () -> Unit,
    onEditSource: (String) -> Unit,
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val context = androidx.compose.ui.platform.LocalContext.current
    LaunchedEffect(viewModel) {
        viewModel.effects.collectLatest { effect ->
            when (effect) {
                is BookSourceDedupEffect.ShowMessage -> context.toastOnUi(effect.message)
                BookSourceDedupEffect.StartBackgroundScan -> BookSourceDedupScanWorker.enqueueOnce(context)
                BookSourceDedupEffect.StopBackgroundScan -> BookSourceDedupScanWorker.cancel(context)
                is BookSourceDedupEffect.StartCheck -> {
                    BookSourceCheckService.start(context, effect.sourceUrls, effect.keyword, effect.settings)
                }
                BookSourceDedupEffect.CancelCheck -> BookSourceCheckService.stop(context)
                BookSourceDedupEffect.ResumeCheckQueue -> BookSourceCheckService.resume(context)
                BookSourceDedupEffect.DiscardCheckQueue -> {
                    BookSourceCheckService.discardPendingQueue(context)
                }
            }
        }
    }
    BookSourceDedupScreen(
        state = state,
        onIntent = viewModel::onIntent,
        onBackClick = {
            onBackClick()
        },
        onEditSource = {
            onEditSource(it)
        },
    )
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
/** 无业务副作用的去重页面，根据状态渲染候选组、检查和迁移操作。 */
fun BookSourceDedupScreen(
    state: BookSourceDedupUiState,
    onIntent: (BookSourceDedupIntent) -> Unit,
    onBackClick: () -> Unit,
    onEditSource: (String) -> Unit,
) {
    var showCheckSettings by remember { mutableStateOf(false) }
    var checkOptionsDraft by remember(state.checkOptions) { mutableStateOf(state.checkOptions) }
    val groups = remember(state.groups, state.filter, state.enabledFilter, state.searchQuery, state.sort) {
        sortBookSourceDedupGroups(
            filterBookSourceDedupGroups(state.groups, state.filter, state.searchQuery, state.enabledFilter),
            state.sort,
        )
    }
    val visibleSourceUrls = remember(groups) {
        groups.flatMap { it.sources }.map { it.sourceUrl }.toImmutableSet()
    }
    ListScaffold(
        title = stringResource(R.string.book_source_duplicate_scan),
        subtitle = state.checkProgress,
        state = state,
        onBackClick = onBackClick,
        onSearchToggle = { onIntent(BookSourceDedupIntent.ToggleSearch) },
        onSearchQueryChange = { onIntent(BookSourceDedupIntent.SetSearchQuery(it)) },
        searchPlaceholder = stringResource(R.string.book_source_duplicate_search_hint),
        topBarActions = {
            TopBarActionButton(
                onClick = { onIntent(BookSourceDedupIntent.Scan) },
                imageVector = AppIcons.Replay,
                contentDescription = stringResource(R.string.book_source_duplicate_rescan),
            )
        },
        dropDownMenuContent = { dismiss ->
            RoundDropdownMenuItem(
                text = stringResource(R.string.all),
                isSelected = state.filter == null,
                onClick = { dismiss(); onIntent(BookSourceDedupIntent.SetFilter(null)) },
            )
            state.groups.map { it.matchType }.distinct().forEach { type ->
                RoundDropdownMenuItem(
                    text = type.labelText(),
                    isSelected = state.filter == type,
                    onClick = { dismiss(); onIntent(BookSourceDedupIntent.SetFilter(type)) },
                )
            }
            PillDivider()
            BookSourceEnabledFilter.entries.forEach { enabledFilter ->
                val label = when (enabledFilter) {
                    BookSourceEnabledFilter.All -> R.string.all
                    BookSourceEnabledFilter.Enabled -> R.string.enable
                    BookSourceEnabledFilter.Disabled -> R.string.disabled
                }
                RoundDropdownMenuItem(
                    text = stringResource(label),
                    isSelected = state.enabledFilter == enabledFilter,
                    onClick = { dismiss(); onIntent(BookSourceDedupIntent.SetEnabledFilter(enabledFilter)) },
                )
            }
            PillDivider()
            BookSourceDedupSort.entries.forEach { sort ->
                val label = when (sort) {
                    BookSourceDedupSort.DuplicateCount -> R.string.book_source_duplicate_sort_duplicate_count
                    BookSourceDedupSort.ReferencedBooks -> R.string.book_source_duplicate_sort_referenced_books
                    BookSourceDedupSort.Score -> R.string.book_source_duplicate_sort_score
                    BookSourceDedupSort.Name -> R.string.book_source_duplicate_sort_name
                }
                RoundDropdownMenuItem(
                    text = stringResource(label),
                    isSelected = state.sort == sort,
                    onClick = { dismiss(); onIntent(BookSourceDedupIntent.SetSort(sort)) },
                )
            }
            PillDivider()
        },
        selectionActions = SelectionActions(
            onClearSelection = { onIntent(BookSourceDedupIntent.SetSelection(kotlinx.collections.immutable.persistentSetOf())) },
            onSelectAll = { onIntent(BookSourceDedupIntent.SelectVisible) },
            onSelectInvert = {
                onIntent(
                    BookSourceDedupIntent.SetSelection(
                        invertBookSourceDedupSelection(visibleSourceUrls, state.selectedSourceUrls)
                    )
                )
            },
            primaryAction = ActionItem(stringResource(R.string.check_book_source), AppIcons.BugReport) {
                if (state.selectedSourceUrls.isNotEmpty()) {
                    onIntent(BookSourceDedupIntent.OpenCheck(state.selectedSourceUrls))
                } else {
                    onIntent(BookSourceDedupIntent.ShowSelectionHint)
                }
            },
            secondaryActions = listOf(
                ActionItem(stringResource(R.string.book_source_duplicate_enable)) { onIntent(BookSourceDedupIntent.SetEnabledBatch(state.selectedSourceUrls, true)) },
                ActionItem(stringResource(R.string.book_source_duplicate_disable)) { onIntent(BookSourceDedupIntent.SetEnabledBatch(state.selectedSourceUrls, false)) },
                ActionItem(stringResource(R.string.book_source_duplicate_ignore)) { onIntent(BookSourceDedupIntent.SetIgnoredBatch(state.selectedSourceUrls, true)) },
                ActionItem(stringResource(R.string.book_source_duplicate_unignore)) { onIntent(BookSourceDedupIntent.SetIgnoredBatch(state.selectedSourceUrls, false)) },
                ActionItem(stringResource(R.string.delete)) { onIntent(BookSourceDedupIntent.PrepareDeleteBatch(state.selectedSourceUrls)) },
            ),
        ),
        floatingActionButton = {},
    ) { padding ->
        Column(modifier = Modifier.fillMaxSize().padding(padding)) {
            if (state.selectedSourceUrls.isNotEmpty()) {
                AppText(
                    text = stringResource(R.string.selected_count, state.selectedSourceUrls.size),
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                    style = LegadoTheme.typography.bodySmall,
                )
            }
            if (state.scanning || state.scanIncomplete) {
                DedupScanStatusCard(
                    progress = state.scanProgress,
                    incomplete = state.scanIncomplete,
                    onCancel = if (state.scanning) ({ onIntent(BookSourceDedupIntent.CancelScan) }) else null,
                    onResume = if (state.scanIncomplete && state.scanCheckpointAvailable) {
                        { onIntent(BookSourceDedupIntent.Scan) }
                    } else null,
                    onDiscard = if (state.scanIncomplete && state.scanCheckpointAvailable) {
                        { onIntent(BookSourceDedupIntent.DiscardScanCheckpoint) }
                    } else null,
                )
            }
            if (!state.scanning && !state.scanIncomplete && state.scanCheckpointAvailable) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                ) {
                    AppText(
                        text = stringResource(R.string.book_source_duplicate_scan_checkpoint),
                    )
                    AppText(
                        text = stringResource(R.string.book_source_duplicate_scan_checkpoint_detail),
                        style = LegadoTheme.typography.bodySmall,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        SmallPlainButton(text = stringResource(R.string.book_source_duplicate_scan_continue), onClick = { onIntent(BookSourceDedupIntent.Scan) })
                        SmallPlainButton(text = stringResource(R.string.book_source_duplicate_scan_discard), onClick = { onIntent(BookSourceDedupIntent.DiscardScanCheckpoint) })
                    }
                }
            }
            if (state.pendingCheckQueue && state.checkProgress == null) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    AppText(
                        text = stringResource(R.string.book_source_check_queue_pending),
                        modifier = Modifier.weight(1f),
                    )
                    SmallPlainButton(
                        text = stringResource(R.string.book_source_check_queue_resume),
                        onClick = { onIntent(BookSourceDedupIntent.ResumeCheckQueue) },
                    )
                    SmallPlainButton(
                        text = stringResource(R.string.book_source_check_queue_discard),
                        onClick = { onIntent(BookSourceDedupIntent.DiscardCheckQueue) },
                    )
                }
            }
            state.checkProgress?.let { progress ->
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    AppText(text = progress, modifier = Modifier.weight(1f))
                    SmallPlainButton(
                        text = stringResource(R.string.cancel),
                        onClick = { onIntent(BookSourceDedupIntent.CancelCheck) },
                    )
                }
            }
            if (state.resultsStale && !state.scanning) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    AppText(
                        text = stringResource(
                            R.string.book_source_check_results_expired_count,
                            state.staleSourceUrls.size,
                        ),
                        modifier = Modifier.weight(1f),
                    )
                    SmallPlainButton(
                        text = stringResource(R.string.book_source_duplicate_rescan),
                        onClick = { onIntent(BookSourceDedupIntent.Scan) },
                    )
                }
            }
            if (groups.isEmpty() && state.scanning) {
                AppText(
                    text = stringResource(R.string.loading),
                    modifier = Modifier.fillMaxWidth().padding(24.dp),
                )
            } else if (groups.isEmpty() && state.scanIncomplete) {
                AppText(
                    text = stringResource(R.string.book_source_duplicate_scan_incomplete),
                    modifier = Modifier.fillMaxWidth().padding(24.dp),
                )
            } else if (groups.isEmpty()) {
                AppText(
                    text = stringResource(
                        if (state.searchQuery.isBlank()) R.string.book_source_duplicate_no_result
                        else R.string.book_source_duplicate_search_no_result,
                    ),
                    modifier = Modifier.fillMaxWidth().padding(24.dp),
                )
            } else {
                FastScrollLazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(bottom = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    groups.forEach { group ->
                        val groupKey = group.groupId.ifBlank { group.matchType.name }
                        item(key = "$groupKey:header", contentType = "dedup-header") {
                            DedupGroupHeader(group, onIntent)
                        }
                        group.sources.forEach { source ->
                            item(key = "$groupKey:${source.sourceUrl}", contentType = "dedup-source") {
                                DedupSourceCard(group, source, state.selectionMode, source.sourceUrl in state.selectedSourceUrls, onIntent, onEditSource)
                            }
                        }
                    }
                }
            }
        }
    }

    CheckBookSourceSheet(
        sourceIds = state.checkSourceUrls,
        options = state.checkOptions,
        onDismissRequest = { onIntent(BookSourceDedupIntent.CloseCheck) },
        onOpenSettings = {
            checkOptionsDraft = state.checkOptions
            showCheckSettings = true
        },
        onConfirm = { ids, keyword, options ->
            onIntent(BookSourceDedupIntent.StartCheck(ids.toImmutableSet(), keyword, options))
        },
    )

    AppAlertDialog(
        show = state.showRescanPrompt,
        onDismissRequest = { onIntent(BookSourceDedupIntent.DismissRescanPrompt) },
        title = stringResource(R.string.book_source_duplicate_rescan_prompt_title),
        text = stringResource(R.string.book_source_duplicate_rescan_prompt_message),
        confirmText = stringResource(R.string.book_source_duplicate_rescan_now),
        onConfirm = { onIntent(BookSourceDedupIntent.ConfirmRescan) },
        dismissText = stringResource(R.string.book_source_duplicate_rescan_later),
        onDismiss = { onIntent(BookSourceDedupIntent.DismissRescanPrompt) },
    )

    CheckSourceBottomSheet(
        show = showCheckSettings,
        timeoutSeconds = checkOptionsDraft.timeoutSeconds,
        checkSearch = checkOptionsDraft.checkSearch,
        checkDiscovery = checkOptionsDraft.checkDiscovery,
        checkInfo = checkOptionsDraft.checkInfo,
        checkCategory = checkOptionsDraft.checkCategory,
        checkContent = checkOptionsDraft.checkContent,
        onTimeoutChange = { checkOptionsDraft = checkOptionsDraft.copy(timeoutSeconds = it) },
        onCheckSearchChange = {
            checkOptionsDraft = checkOptionsDraft.copy(
                checkSearch = it,
                checkDiscovery = checkOptionsDraft.checkDiscovery || !it,
            )
        },
        onCheckDiscoveryChange = {
            checkOptionsDraft = checkOptionsDraft.copy(
                checkDiscovery = it,
                checkSearch = checkOptionsDraft.checkSearch || !it,
            )
        },
        onCheckInfoChange = {
            checkOptionsDraft = checkOptionsDraft.copy(
                checkInfo = it,
                checkCategory = checkOptionsDraft.checkCategory && it,
                checkContent = checkOptionsDraft.checkContent && it,
            )
        },
        onCheckCategoryChange = {
            checkOptionsDraft = checkOptionsDraft.copy(
                checkCategory = it,
                checkContent = checkOptionsDraft.checkContent && it,
            )
        },
        onCheckContentChange = { checkOptionsDraft = checkOptionsDraft.copy(checkContent = it) },
        onConfirm = {
            showCheckSettings = false
            onIntent(BookSourceDedupIntent.SetCheckOptions(checkOptionsDraft))
        },
        onDismiss = { showCheckSettings = false },
    )

    BookSourceDedupDeletePreviewDialog(
        preview = state.deletePreview,
        relationLevel = state.deleteRelationLevel,
        relationType = state.deleteRelationType,
        cookieConfirmed = state.deletePreview?.sourceUrls.orEmpty().all { it in state.confirmedCookieSourceUrls },
        sharedCookieDeleteConfirmed = state.deletePreview?.sourceUrls.orEmpty().all { it in state.confirmedSharedCookieDeleteSourceUrls },
        onCancel = { onIntent(BookSourceDedupIntent.CancelDelete) },
        onConfirm = { onIntent(BookSourceDedupIntent.ConfirmDirectDelete) },
        onConfirmKeepUnknownCache = { onIntent(BookSourceDedupIntent.ConfirmKeepUnknownCache) },
        onConfirmDeleteUnknownCache = { onIntent(BookSourceDedupIntent.ConfirmDeleteUnknownCache) },
        unknownSourceDataItemsBySource = state.unknownSourceDataItemsBySource,
        onUnknownCacheDecision = { source, key, decision ->
            onIntent(BookSourceDedupIntent.SetUnknownCacheDecision(source, key, decision))
        },
        unknownFileCacheDecisions = state.unknownFileCacheDecisionsBySource,
        unknownFileCacheItemsBySource = state.unknownFileCacheItemsBySource,
        onUnknownFileCacheDecision = { source, path, decision ->
            onIntent(BookSourceDedupIntent.SetUnknownFileCacheDecision(source, path, decision))
        },
        onConfirmKeepCookie = { onIntent(BookSourceDedupIntent.ConfirmKeepCookie) },
        onConfirmCopyCookie = { onIntent(BookSourceDedupIntent.ConfirmCopyCookie) },
        onConfirmDeleteCookie = { onIntent(BookSourceDedupIntent.ConfirmDeleteCookie) },
        onChangeSource = { onIntent(BookSourceDedupIntent.ConfirmChangeSourceDelete) },
        onSelectTarget = { onIntent(BookSourceDedupIntent.SelectDeleteTarget(it)) },
        onSelectTargetForSource = { source, target ->
            onIntent(BookSourceDedupIntent.SelectDeleteTargetForSource(source, target))
        },
    )
    BookSourceMigrationResultsDialog(
        results = state.migrationResults,
        onDismiss = { onIntent(BookSourceDedupIntent.DismissMigrationResults) },
        onRetry = { onIntent(BookSourceDedupIntent.RetryMigration(it)) },
        onKeepTargetDataKey = { sourceUrl, key ->
            onIntent(BookSourceDedupIntent.ConfirmKeepTargetDataKey(sourceUrl, key))
        },
        onUseSourceDataKey = { sourceUrl, key ->
            onIntent(BookSourceDedupIntent.ConfirmUseSourceDataKey(sourceUrl, key))
        },
        onKeepBothSourceDataKey = { sourceUrl, key ->
            onIntent(BookSourceDedupIntent.ConfirmKeepBothSourceDataKey(sourceUrl, key))
        },
        onSkipSourceDataKey = { sourceUrl, key ->
            onIntent(BookSourceDedupIntent.ConfirmSkipSourceDataKey(sourceUrl, key))
        },
    )
}

@Composable
private fun DedupScanStatusCard(
    progress: BookSourceDedupScanProgressUi?,
    incomplete: Boolean = false,
    onCancel: (() -> Unit)?,
    onResume: (() -> Unit)?,
    onDiscard: (() -> Unit)?,
) {
    val current = progress ?: BookSourceDedupScanProgressUi(BookSourceScanPhase.Indexing, 0, 0)
    val fraction = current.total.takeIf { it > 0 && !incomplete }?.let {
        (current.completed.toFloat() / it).coerceIn(0f, 1f)
    }
    GlassCard(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
    ) {
        Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                AppText(
                    text = if (incomplete) {
                        stringResource(R.string.book_source_duplicate_scan_cancelled_title)
                    } else when (current.phase) {
                        BookSourceScanPhase.Indexing -> stringResource(R.string.book_source_duplicate_scan_indexing)
                        BookSourceScanPhase.Analyzing -> stringResource(R.string.book_source_duplicate_scan_analyzing, current.completed, current.total)
                        BookSourceScanPhase.Finalizing -> stringResource(R.string.book_source_duplicate_scan_finalizing)
                    },
                    style = LegadoTheme.typography.titleSmall,
                    modifier = Modifier.weight(1f),
                )
                onCancel?.let { cancel -> MediumTonalButton(onClick = cancel, icon = AppIcons.Close, text = stringResource(R.string.cancel)) }
            }
            fraction?.let {
                AppLinearProgressIndicator(
                    progress = it,
                    modifier = Modifier.fillMaxWidth().padding(top = 10.dp),
                )
            }
            val detail = buildList {
                if (!incomplete && current.total > 0) add("${current.completed} / ${current.total}")
                if (!incomplete && current.candidateCount > 0) add(stringResource(R.string.book_source_duplicate_scan_candidate_count, current.candidateCount))
            }.joinToString("  ·  ")
            if (detail.isNotBlank()) {
                AppText(
                    text = detail,
                    style = LegadoTheme.typography.bodySmall,
                    modifier = Modifier.padding(top = 6.dp),
                )
            }
            if (onResume != null && onDiscard != null) {
                Row(
                    modifier = Modifier.padding(top = 10.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    SmallPlainButton(text = stringResource(R.string.book_source_duplicate_scan_continue), onClick = onResume)
                    SmallPlainButton(text = stringResource(R.string.book_source_duplicate_scan_discard), onClick = onDiscard)
                }
            }
        }
    }
}

@Composable
/** 展示批量迁移结果，并保留失败来源与冲突键供用户复核。 */
private fun BookSourceMigrationResultsDialog(
    results: List<BookSourceMigrationResultUi>,
    onDismiss: () -> Unit,
    onRetry: (String) -> Unit,
    onKeepTargetDataKey: (String, String) -> Unit,
    onUseSourceDataKey: (String, String) -> Unit,
    onKeepBothSourceDataKey: (String, String) -> Unit,
    onSkipSourceDataKey: (String, String) -> Unit,
) {
    AppAlertDialog(
        show = results.isNotEmpty(),
        onDismissRequest = onDismiss,
        title = stringResource(R.string.book_source_delete_change_result),
        content = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                results.forEach { result ->
                    GlassCard(modifier = Modifier.fillMaxWidth()) {
                        Column(modifier = Modifier.padding(8.dp)) {
                            AppText(result.sourceUrl, style = LegadoTheme.typography.labelMedium)
                            AppText(
                                result.targetUrl ?: stringResource(R.string.book_source_delete_target_missing),
                                style = LegadoTheme.typography.bodySmall,
                            )
                            if (result.succeeded) {
                                AppText(stringResource(R.string.book_source_delete_change_succeeded), color = LegadoTheme.colorScheme.primary)
                            } else {
                                AppText(result.failureReason.orEmpty(), color = LegadoTheme.colorScheme.error)
                                result.conflictKeys.forEach { key ->
                                    AppText(key, style = LegadoTheme.typography.bodySmall)
                                    SmallPlainButton(
                                        text = stringResource(R.string.book_source_delete_keep_target_data),
                                        onClick = { onKeepTargetDataKey(result.sourceUrl, key) },
                                    )
                                    SmallPlainButton(
                                        text = stringResource(R.string.book_source_delete_use_source_data),
                                        onClick = { onUseSourceDataKey(result.sourceUrl, key) },
                                    )
                                    SmallPlainButton(
                                        text = stringResource(R.string.book_source_delete_keep_both_data),
                                        onClick = { onKeepBothSourceDataKey(result.sourceUrl, key) },
                                    )
                                    SmallPlainButton(
                                        text = stringResource(R.string.book_source_delete_skip_data),
                                        onClick = { onSkipSourceDataKey(result.sourceUrl, key) },
                                    )
                                }
                                SmallPlainButton(
                                    text = stringResource(R.string.retry),
                                    onClick = { onRetry(result.sourceUrl) },
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmText = stringResource(android.R.string.ok),
        onConfirm = onDismiss,
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun UnknownCacheDecisionButtons(
    sourceUrl: String,
    key: String,
    onDecision: (String, String, UnknownCacheMigrationDecision) -> Unit,
) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        SmallPlainButton(text = stringResource(R.string.book_source_delete_keep_unknown_cache), onClick = {
            onDecision(sourceUrl, key, UnknownCacheMigrationDecision.Keep)
        })
        SmallPlainButton(text = stringResource(R.string.book_source_delete_remove_unknown_cache), onClick = {
            onDecision(sourceUrl, key, UnknownCacheMigrationDecision.Delete)
        })
        SmallPlainButton(text = stringResource(R.string.book_source_delete_move_unknown_cache), onClick = {
            onDecision(sourceUrl, key, UnknownCacheMigrationDecision.Move)
        })
    }
}

@Composable
private fun DedupGroupHeader(
    group: BookSourceDedupGroupUi,
    onIntent: (BookSourceDedupIntent) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().background(group.level.containerColor()).padding(8.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            AppText(
                text = group.level.labelText(),
                style = LegadoTheme.typography.titleMediumEmphasized,
                color = group.level.color(),
            )
            AppText(
                text = group.matchType.labelText(),
                style = LegadoTheme.typography.bodySmall,
                color = group.matchType.color(),
            )
            if (group.referencedBookCount > 0) {
                AppText(
                    text = stringResource(R.string.book_source_duplicate_group_books, group.referencedBookCount),
                    style = LegadoTheme.typography.bodySmall,
                )
            }
            if (group.ignored) {
                AppText(
                    text = stringResource(R.string.book_source_duplicate_ignored),
                    style = LegadoTheme.typography.labelSmall,
                    color = LegadoTheme.colorScheme.outline,
                )
            }
            group.relationNote?.let { note ->
                AppText(
                    text = when (note) {
                        BookSourceRelationNote.BaseAddressAndSearchSame -> stringResource(R.string.book_source_duplicate_base_search_same)
                        BookSourceRelationNote.BaseAddressSearchNotConfigured -> stringResource(R.string.book_source_duplicate_base_search_not_configured)
                        BookSourceRelationNote.BaseAddressSearchDifferent -> stringResource(R.string.book_source_duplicate_base_search_different)
                        BookSourceRelationNote.BaseAddressSearchUnknown -> stringResource(R.string.book_source_duplicate_base_search_unknown)
                        BookSourceRelationNote.BaseAddressSearchRuntime -> stringResource(R.string.book_source_duplicate_base_search_runtime)
                        BookSourceRelationNote.BaseAddressSearchInvalid -> stringResource(R.string.book_source_duplicate_base_search_invalid)
                        BookSourceRelationNote.SimilarStructureOnly -> stringResource(R.string.book_source_duplicate_similar_structure_note)
                    },
                    style = LegadoTheme.typography.bodySmall,
                )
            }
        }
        SmallPlainButton(
            text = stringResource(if (group.ignored) R.string.book_source_duplicate_unignore else R.string.book_source_duplicate_ignore),
            onClick = {
                onIntent(
                    BookSourceDedupIntent.SetIgnoredBatch(
                        group.sources.map { it.sourceUrl }.toImmutableSet(),
                        ignored = !group.ignored,
                    )
                )
            },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DedupSourceCard(
    group: BookSourceDedupGroupUi,
    source: BookSourceDedupSourceUi,
    selectionMode: Boolean,
    selected: Boolean,
    onIntent: (BookSourceDedupIntent) -> Unit,
    onEditSource: (String) -> Unit,
) {
    var expanded by remember(source.sourceUrl) { mutableStateOf(false) }
    SelectionItemCard(
        title = buildString {
            append(source.name.ifBlank { source.sourceUrl })
            if (source.sourceUrl == group.recommendedSourceUrl) {
                append(" · ")
                append(stringResource(R.string.book_source_duplicate_recommended))
            }
        },
        isEnabled = source.enabled,
        isSelected = selected,
        inSelectionMode = selectionMode || selected,
        // 列表项保持透明，避免大量卡片背景造成视觉噪音；选中项仍使用组件默认高亮色。
        containerColor = Color.Transparent,
        selectedContainerColor = LegadoTheme.colorScheme.primaryContainer,
        onToggleSelection = { onIntent(BookSourceDedupIntent.ToggleSelection(source.sourceUrl)) },
        supportingContent = {
            Column(
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                if (!source.enabled) {
                    AssistChip(
                        onClick = {},
                        label = { AppText(stringResource(R.string.disabled)) },
                        colors = AssistChipDefaults.assistChipColors(
                            containerColor = LegadoTheme.colorScheme.errorContainer,
                            labelColor = LegadoTheme.colorScheme.error,
                        ),
                    )
                }
                AppText(
                    text = stringResource(
                        R.string.book_source_duplicate_summary,
                        source.referencedBookCount,
                        source.score,
                    ),
                    style = LegadoTheme.typography.bodySmall,
                )
                SmallPlainButton(
                    text = stringResource(if (expanded) R.string.collapse else R.string.expand),
                    onClick = { expanded = !expanded },
                )
                if (expanded) {
                    AppText(source.sourceUrl, style = LegadoTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    AppText(stringResource(R.string.book_source_duplicate_score_explanation), style = LegadoTheme.typography.labelSmall)
                    RelationshipEvidenceChips(source, source.relationshipEvidence)
                }
                if (source.reasons.isNotEmpty()) {
                    RecommendationReasons(source.reasons)
                }
                val retentionFlags = listOfNotNull(
                    stringResource(R.string.book_source_duplicate_cookie).takeIf { source.hasCookie },
                    stringResource(R.string.book_source_duplicate_variables_cache).takeIf { source.hasVariablesOrCache },
                )
                if (retentionFlags.isNotEmpty()) {
                    AppText(
                        text = retentionFlags.joinToString(" · "),
                        style = LegadoTheme.typography.labelSmall,
                    )
                }
                RuleStatusSummary(source)
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    SmallPlainButton(text = stringResource(R.string.check_book_source), onClick = {
                        onIntent(BookSourceDedupIntent.OpenCheck(setOf(source.sourceUrl).toImmutableSet()))
                    })
                    SmallPlainButton(text = stringResource(R.string.book_source_duplicate_edit), onClick = { onEditSource(source.sourceUrl) })
                    SmallPlainButton(
                        text = stringResource(if (source.enabled) R.string.book_source_duplicate_disable else R.string.book_source_duplicate_enable),
                        onClick = { onIntent(BookSourceDedupIntent.SetEnabled(source.sourceUrl, !source.enabled)) },
                    )
                    SmallPlainButton(
                        text = stringResource(R.string.delete),
                        onClick = { onIntent(BookSourceDedupIntent.PrepareDelete(source.sourceUrl)) },
                    )
                }
            }
        },
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RecommendationReasons(
    reasons: List<io.legado.app.domain.usecase.BookSourceRecommendationReason>,
) {
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        reasons.forEach { reason ->
            AssistChip(
                onClick = {},
                label = {
                    AppText(
                        text = stringResource(reason.labelRes()),
                        style = LegadoTheme.typography.labelSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
                colors = AssistChipDefaults.assistChipColors(
                    containerColor = Color.Transparent,
                ),
            )
        }
    }
}

@androidx.annotation.StringRes
private fun io.legado.app.domain.usecase.BookSourceRecommendationReason.labelRes(): Int = when (this) {
    io.legado.app.domain.usecase.BookSourceRecommendationReason.SearchValidated -> R.string.book_source_duplicate_reason_search
    io.legado.app.domain.usecase.BookSourceRecommendationReason.ExploreValidated -> R.string.book_source_duplicate_reason_explore
    io.legado.app.domain.usecase.BookSourceRecommendationReason.InfoValidated -> R.string.book_source_duplicate_reason_info
    io.legado.app.domain.usecase.BookSourceRecommendationReason.TocValidated -> R.string.book_source_duplicate_reason_toc
    io.legado.app.domain.usecase.BookSourceRecommendationReason.ContentValidated -> R.string.book_source_duplicate_reason_content
    io.legado.app.domain.usecase.BookSourceRecommendationReason.ReferencedBooks -> R.string.book_source_duplicate_reason_referenced
    io.legado.app.domain.usecase.BookSourceRecommendationReason.RulesConfigured -> R.string.book_source_duplicate_reason_rules
    io.legado.app.domain.usecase.BookSourceRecommendationReason.NoValidatedAdvantage -> R.string.book_source_duplicate_reason_none
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RelationshipEvidenceChips(
    source: BookSourceDedupSourceUi,
    evidence: List<BookSourceRelationshipEvidence>,
) {
    if (evidence.isEmpty()) return
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        val labels = mutableListOf<String>()
        for (item in evidence.distinctBy { it.type }) {
                if (item.type == BookSourceMatchType.SimilarStructure) {
                    val stages = mutableListOf<String>()
                    if (source.rules.search != BookSourceRuleStatus.NotConfigured) stages += stringResource(R.string.source_tab_search)
                    if (source.rules.explore != BookSourceRuleStatus.NotConfigured) stages += stringResource(R.string.source_tab_find)
                    if (source.rules.info != BookSourceRuleStatus.NotConfigured) stages += stringResource(R.string.source_tab_info)
                    if (source.rules.toc != BookSourceRuleStatus.NotConfigured) stages += stringResource(R.string.source_tab_toc)
                    if (source.rules.content != BookSourceRuleStatus.NotConfigured) stages += stringResource(R.string.source_tab_content)
                    labels += stringResource(R.string.book_source_duplicate_rule_shape_detail, item.type.labelText(), stages.joinToString("、"))
                } else if (item.type == BookSourceMatchType.SameBaseAddress ||
                    item.type == BookSourceMatchType.SameSearchEntry ||
                    item.type == BookSourceMatchType.SameAccessSite ||
                    item.type == BookSourceMatchType.SameHostDifferentEndpoint ||
                    item.type == BookSourceMatchType.SameRedirectAddress
                ) {
                    labels += stringResource(
                        R.string.book_source_duplicate_evidence_detail,
                        item.type.labelText(),
                        item.relationKey,
                    )
                } else {
                    labels += item.type.labelText()
                }
        }
        AppText(
            text = labels.joinToString(" · "),
            style = LegadoTheme.typography.labelSmall,
            maxLines = Int.MAX_VALUE,
            overflow = TextOverflow.Clip,
        )
    }
}

@Composable
private fun RuleStatusSummary(source: BookSourceDedupSourceUi) {
    val rules = listOf(
        R.string.source_tab_search to source.rules.search,
        R.string.source_tab_find to source.rules.explore,
        R.string.source_tab_info to source.rules.info,
        R.string.source_tab_toc to source.rules.toc,
        R.string.source_tab_content to source.rules.content,
        R.string.login to source.rules.login,
    )
    val configured = rules.filter { (_, status) -> status != BookSourceRuleStatus.NotConfigured }
    if (configured.isEmpty() && source.checkStatus == null) return
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        source.checkStatus?.let { status ->
            AssistChip(
                onClick = {},
                label = {
                    AppText(
                        text = status.labelText(),
                        style = LegadoTheme.typography.labelSmall,
                    )
                },
                colors = AssistChipDefaults.assistChipColors(
                    containerColor = status.containerColor(),
                    labelColor = status.color(),
                ),
            )
        }
        configured.forEach { (label, status) ->
            AssistChip(
                onClick = {},
                label = {
                    AppText(
                        text = stringResource(label) + status.symbol(),
                        style = LegadoTheme.typography.labelSmall,
                    )
                },
                colors = AssistChipDefaults.assistChipColors(
                    containerColor = status.containerColor(),
                    labelColor = status.color(),
                ),
            )
        }
    }
}

@Composable
private fun BookSourceCheckStatus.labelText(): String = when (this) {
    BookSourceCheckStatus.Pending,
    BookSourceCheckStatus.Running -> stringResource(R.string.book_source_duplicate_check_pending)
    BookSourceCheckStatus.Succeeded -> stringResource(R.string.book_source_duplicate_check_succeeded)
    BookSourceCheckStatus.Failed -> stringResource(R.string.book_source_duplicate_check_failed)
    BookSourceCheckStatus.Cancelled -> stringResource(R.string.book_source_duplicate_check_cancelled)
    BookSourceCheckStatus.Expired -> stringResource(R.string.book_source_check_results_expired)
}

@Composable
private fun BookSourceCheckStatus.color() = when (this) {
    BookSourceCheckStatus.Succeeded -> LegadoTheme.colorScheme.primary
    BookSourceCheckStatus.Failed -> LegadoTheme.colorScheme.error
    BookSourceCheckStatus.Cancelled -> LegadoTheme.colorScheme.outline
    BookSourceCheckStatus.Expired -> LegadoTheme.colorScheme.outline
    BookSourceCheckStatus.Pending,
    BookSourceCheckStatus.Running -> LegadoTheme.colorScheme.tertiary
}

@Composable
private fun BookSourceCheckStatus.containerColor() = when (this) {
    BookSourceCheckStatus.Succeeded -> LegadoTheme.colorScheme.primaryContainer
    BookSourceCheckStatus.Failed -> LegadoTheme.colorScheme.errorContainer
    BookSourceCheckStatus.Cancelled -> LegadoTheme.colorScheme.surfaceContainerHighest
    BookSourceCheckStatus.Expired -> LegadoTheme.colorScheme.surfaceContainerHighest
    BookSourceCheckStatus.Pending,
    BookSourceCheckStatus.Running -> LegadoTheme.colorScheme.tertiaryContainer
}

private fun BookSourceRuleStatus.symbol(): String = when (this) {
    BookSourceRuleStatus.ConfiguredUnverified -> "?"
    BookSourceRuleStatus.ValidationSucceeded -> "✓"
    BookSourceRuleStatus.ValidationFailed -> "×"
    BookSourceRuleStatus.NotConfigured -> ""
}

@Composable
private fun BookSourceMatchType.labelText(): String = when (this) {
    BookSourceMatchType.SameBaseAddress -> stringResource(R.string.book_source_duplicate_same_base_address)
    BookSourceMatchType.SameAccessSite -> stringResource(R.string.book_source_duplicate_same_access_site)
    BookSourceMatchType.SameHostDifferentEndpoint -> stringResource(R.string.book_source_duplicate_same_host_different_endpoint)
    BookSourceMatchType.SameRedirectAddress -> stringResource(R.string.book_source_duplicate_same_redirect_address)
    BookSourceMatchType.SameSearchEntry -> stringResource(R.string.book_source_duplicate_search_entry)
    BookSourceMatchType.SimilarStructure -> stringResource(R.string.book_source_duplicate_similar_structure)
    BookSourceMatchType.SimilarName -> stringResource(R.string.book_source_duplicate_similar_name)
}

@Composable
private fun BookSourceMatchLevel.labelText(): String = when (this) {
    BookSourceMatchLevel.Determined,
    BookSourceMatchLevel.HighlySuspected -> stringResource(R.string.book_source_duplicate_level_high)
    BookSourceMatchLevel.WeakHint -> stringResource(R.string.book_source_duplicate_level_weak)
}

@Composable
private fun BookSourceMatchLevel.color() = when (this) {
    BookSourceMatchLevel.Determined,
    BookSourceMatchLevel.HighlySuspected -> LegadoTheme.colorScheme.primary
    BookSourceMatchLevel.WeakHint -> LegadoTheme.colorScheme.outline
}

@Composable
private fun BookSourceMatchLevel.containerColor() = when (this) {
    BookSourceMatchLevel.Determined,
    BookSourceMatchLevel.HighlySuspected -> LegadoTheme.colorScheme.primaryContainer
    BookSourceMatchLevel.WeakHint -> LegadoTheme.colorScheme.surfaceContainerHigh
}

@Composable
private fun BookSourceRuleStatus.color() = when (this) {
    BookSourceRuleStatus.NotConfigured -> LegadoTheme.colorScheme.outline
    BookSourceRuleStatus.ConfiguredUnverified -> LegadoTheme.colorScheme.tertiary
    BookSourceRuleStatus.ValidationSucceeded -> LegadoTheme.colorScheme.primary
    BookSourceRuleStatus.ValidationFailed -> LegadoTheme.colorScheme.error
}

@Composable
private fun BookSourceRuleStatus.containerColor() = when (this) {
    BookSourceRuleStatus.NotConfigured -> LegadoTheme.colorScheme.surfaceContainerHighest
    BookSourceRuleStatus.ConfiguredUnverified -> LegadoTheme.colorScheme.tertiaryContainer
    BookSourceRuleStatus.ValidationSucceeded -> LegadoTheme.colorScheme.primaryContainer
    BookSourceRuleStatus.ValidationFailed -> LegadoTheme.colorScheme.errorContainer
}

@Composable
private fun BookSourceMatchType.color() = when (this) {
    BookSourceMatchType.SameBaseAddress -> LegadoTheme.colorScheme.tertiary
    BookSourceMatchType.SameAccessSite,
    BookSourceMatchType.SameSearchEntry -> LegadoTheme.colorScheme.secondary
    BookSourceMatchType.SameHostDifferentEndpoint -> LegadoTheme.colorScheme.outline
    BookSourceMatchType.SameRedirectAddress -> LegadoTheme.colorScheme.outline
    BookSourceMatchType.SimilarStructure -> LegadoTheme.colorScheme.tertiary
    BookSourceMatchType.SimilarName -> LegadoTheme.colorScheme.outline
}

@Composable
private fun BookSourceMatchType.containerColor() = LegadoTheme.colorScheme.surfaceContainerHigh

@Composable
private fun BookSourceDedupDeletePreviewDialog(
    preview: BookSourceDeletePreviewUi?,
    relationLevel: BookSourceMatchLevel?,
    relationType: BookSourceMatchType?,
    cookieConfirmed: Boolean,
    sharedCookieDeleteConfirmed: Boolean,
    onCancel: () -> Unit,
    onConfirm: () -> Unit,
    onConfirmKeepUnknownCache: () -> Unit,
    onConfirmDeleteUnknownCache: () -> Unit,
    unknownSourceDataItemsBySource: Map<String, List<io.legado.app.domain.usecase.BookSourceDataPreview>>,
    onUnknownCacheDecision: (String, String, UnknownCacheMigrationDecision) -> Unit,
    unknownFileCacheDecisions: Map<String, Map<String, FileCacheMigrationDecision>>,
    unknownFileCacheItemsBySource: Map<String, List<io.legado.app.domain.usecase.BookSourceFileCachePreview>>,
    onUnknownFileCacheDecision: (String, String, FileCacheMigrationDecision) -> Unit,
    onConfirmKeepCookie: () -> Unit,
    onConfirmCopyCookie: () -> Unit,
    onConfirmDeleteCookie: () -> Unit,
    onChangeSource: () -> Unit,
    onSelectTarget: (String) -> Unit,
    onSelectTargetForSource: (String, String) -> Unit,
) {
    AppAlertDialog(
        show = preview != null,
        onDismissRequest = onCancel,
        title = stringResource(R.string.delete),
        text = when {
            preview?.loading == true -> stringResource(R.string.loading)
            preview == null -> ""
            relationLevel == BookSourceMatchLevel.WeakHint -> stringResource(
                R.string.book_source_duplicate_weak_delete_warning,
                relationType?.labelText() ?: stringResource(R.string.all),
            )
            preview.referencedBookCount > 0 -> stringResource(
                R.string.book_source_delete_referenced_warning,
                preview.referencedBookCount,
                if (preview.hasCookie) stringResource(R.string.yes) else stringResource(R.string.no),
                if (preview.hasVariablesOrCache) stringResource(R.string.yes) else stringResource(R.string.no),
            )
            else -> stringResource(R.string.sure_del)
        },
        content = preview?.takeIf {
            !it.loading && (it.referencedBookCount > 0 || it.hasCookie || it.unknownSourceDataItems.isNotEmpty() || it.unknownFileCacheItems.isNotEmpty())
        }?.let { current ->
            {
                AppText(
                    text = stringResource(
                        R.string.book_source_delete_data_counts,
                        current.cookieUrls.size,
                        current.sourceDataKeys.size,
                    ),
                )
                if (current.sharedCookieSourceUrls.isNotEmpty()) AppText(
                    text = stringResource(
                        R.string.book_source_delete_shared_cookie,
                        current.sharedCookieSourceUrls.size,
                    ),
                )
                current.sharedCookieSourceUrls.take(10).forEach { url ->
                    AppText(stringResource(R.string.book_source_delete_shared_cookie_source, url))
                }
                current.sourceDataItems.take(20).forEach { item ->
                    AppText(
                        text = stringResource(
                            R.string.book_source_delete_cache_item,
                            item.key,
                            item.sizeBytes,
                            item.deadline,
                        ),
                    )
                }
                if (current.unknownSourceDataItems.isNotEmpty()) {
                    AppText(
                        text = stringResource(
                            R.string.book_source_delete_unknown_cache,
                            current.unknownSourceDataItems.size,
                        ),
                    )
                    unknownSourceDataItemsBySource.flatMap { (sourceUrl, items) ->
                        items.take(10).map { sourceUrl to it }
                    }.forEach { (sourceUrl, item) ->
                        AppText(
                            text = stringResource(
                                R.string.book_source_delete_cache_item,
                                item.key,
                                item.sizeBytes,
                                item.deadline,
                            ),
                        )
                        UnknownCacheDecisionButtons(sourceUrl, item.key, onUnknownCacheDecision)
                    }
                }
                if (current.fileCacheItems.isNotEmpty()) {
                    AppText(stringResource(R.string.book_source_delete_file_cache, current.fileCacheItems.size))
                    current.fileCacheItems.take(20).forEach { item ->
                        AppText(
                            text = stringResource(
                                R.string.book_source_delete_file_cache_item,
                                item.path,
                                item.sizeBytes,
                                item.lastModified,
                                item.bookUrl.orEmpty(),
                            ),
                            style = LegadoTheme.typography.bodySmall,
                        )
                    }
                }
                if (current.unknownFileCacheItems.isNotEmpty()) {
                    AppText(stringResource(R.string.book_source_delete_unknown_file_cache, current.unknownFileCacheItems.size))
                    unknownFileCacheItemsBySource.flatMap { (sourceUrl, items) ->
                        items.take(20).map { sourceUrl to it }
                    }.forEach { (sourceUrl, item) ->
                        AppText(
                            text = stringResource(
                                R.string.book_source_delete_file_cache_item,
                                item.path,
                                item.sizeBytes,
                                item.lastModified,
                                item.bookUrl.orEmpty(),
                            ),
                            style = LegadoTheme.typography.bodySmall,
                        )
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            SmallPlainButton(text = stringResource(R.string.book_source_delete_keep_unknown_cache), onClick = {
                                onUnknownFileCacheDecision(sourceUrl, item.path, FileCacheMigrationDecision.Keep)
                            })
                            SmallPlainButton(text = stringResource(R.string.book_source_delete_remove_unknown_cache), onClick = {
                                onUnknownFileCacheDecision(sourceUrl, item.path, FileCacheMigrationDecision.Delete)
                            })
                            unknownFileCacheDecisions[sourceUrl]?.get(item.path)?.let { AppText(it.name, style = LegadoTheme.typography.labelSmall) }
                        }
                    }
                }
                if (current.hasCookie && !cookieConfirmed) {
                    MediumTonalButton(
                        text = stringResource(R.string.book_source_delete_keep_cookie),
                        onClick = onConfirmKeepCookie,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    MediumTonalButton(
                        text = stringResource(R.string.book_source_delete_copy_cookie),
                        onClick = onConfirmCopyCookie,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    MediumTonalButton(
                        text = stringResource(
                            if (current.sharedCookieSourceUrls.isNotEmpty() && !sharedCookieDeleteConfirmed)
                                R.string.book_source_delete_confirm_shared_cookie
                            else if (current.sharedCookieSourceUrls.isNotEmpty())
                                R.string.book_source_delete_remove_shared_cookie
                            else R.string.book_source_delete_remove_cookie
                        ),
                        onClick = onConfirmDeleteCookie,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                if ((current.unknownSourceDataItems.isNotEmpty() || current.unknownFileCacheItems.isNotEmpty()) &&
                    !current.keepUnknownCacheConfirmed
                ) {
                    MediumTonalButton(
                        text = stringResource(R.string.book_source_delete_keep_unknown_cache),
                        onClick = onConfirmKeepUnknownCache,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    MediumTonalButton(
                        text = stringResource(R.string.book_source_delete_remove_unknown_cache),
                        onClick = onConfirmDeleteUnknownCache,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                if (current.recommendedTargetSourceUrl != null || current.migrationTargets.isNotEmpty()) {
                    DeleteTargetContent(current, onSelectTarget, onSelectTargetForSource, onChangeSource)
                }
            }
        },
        confirmText = stringResource(R.string.book_source_delete_direct),
        onConfirm = onConfirm.takeUnless { preview?.loading == true },
        dismissText = stringResource(R.string.cancel),
        onDismiss = onCancel,
    )
}

@Composable
private fun DeleteTargetContent(
    preview: BookSourceDeletePreviewUi,
    onSelectTarget: (String) -> Unit,
    onSelectTargetForSource: (String, String) -> Unit,
    onChangeSource: () -> Unit,
) {
    if (preview.migrationTargets.isEmpty()) {
        preview.targetSourceUrls.forEach { target ->
            MediumTonalButton(
                text = target,
                selected = target == preview.recommendedTargetSourceUrl,
                onClick = { onSelectTarget(target) },
                modifier = Modifier.fillMaxWidth(),
            )
        }
    } else {
        preview.migrationTargets.forEach { (source, selectedTarget) ->
            AppText(text = source)
            preview.targetSourceUrls.forEach { target ->
                MediumTonalButton(
                    text = target,
                    selected = target == selectedTarget,
                    onClick = { onSelectTargetForSource(source, target) },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
    MediumTonalButton(
        icon = AppIcons.Check,
        text = stringResource(R.string.book_source_delete_change_then_delete),
        enabled = preview.canMigrateAllSources(),
        onClick = onChangeSource,
        modifier = Modifier.fillMaxWidth(),
    )
}
