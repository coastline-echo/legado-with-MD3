package io.legado.app.ui.book.source.manage

import android.content.ClipData
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.legado.app.R
import io.legado.app.data.entities.BookSource
import io.legado.app.service.BookSourceCheckService
import io.legado.app.ui.qrcode.QrCodeResult
import io.legado.app.ui.theme.LegadoTheme
import io.legado.app.ui.theme.adaptiveContentPadding
import io.legado.app.ui.widget.components.ActionItem
import io.legado.app.ui.widget.components.AppTextField
import io.legado.app.ui.widget.components.DraggableSelectionHandler
import io.legado.app.ui.widget.components.GroupManageBottomSheet
import io.legado.app.ui.widget.components.SearchBar
import io.legado.app.ui.widget.components.alert.AppAlertDialog
import io.legado.app.ui.widget.components.button.series.MediumTonalButton
import io.legado.app.ui.widget.components.button.series.SmallPlainButton
import io.legado.app.ui.widget.components.card.ReorderableSelectionItem
import io.legado.app.ui.widget.components.dialog.TextListInputDialog
import io.legado.app.ui.widget.components.divider.PillDivider
import io.legado.app.ui.widget.components.filePicker.FilePickerSheet
import io.legado.app.ui.widget.components.icon.AppIcons
import io.legado.app.ui.widget.components.importComponents.BaseImportUiState
import io.legado.app.ui.widget.components.importComponents.BatchImportDialog
import io.legado.app.ui.widget.components.importComponents.ImportStatus
import io.legado.app.ui.widget.components.importComponents.ImportDecision
import io.legado.app.ui.widget.components.importComponents.ImportItemWrapper
import io.legado.app.ui.widget.components.importComponents.SourceInputDialog
import io.legado.app.ui.widget.components.lazylist.FastScrollLazyColumn
import io.legado.app.ui.widget.components.menuItem.RoundDropdownMenu
import io.legado.app.ui.widget.components.menuItem.RoundDropdownMenuItem
import io.legado.app.ui.widget.components.modalBottomSheet.AppModalBottomSheet
import io.legado.app.ui.widget.components.rules.RuleListScaffold
import io.legado.app.ui.widget.components.settingItem.SwitchSettingItem
import io.legado.app.ui.widget.components.text.AppText
import io.legado.app.ui.widget.components.topbar.TopBarActionButton
import io.legado.app.utils.toastOnUi
import io.legado.app.domain.usecase.BookSourceMatchType
import io.legado.app.domain.usecase.BookSourceRecommendationReason
import kotlinx.coroutines.flow.collectLatest
import kotlinx.collections.immutable.ImmutableList
import org.koin.androidx.compose.koinViewModel
import sh.calvin.reorderable.rememberReorderableLazyListState
import androidx.compose.foundation.lazy.grid.items as gridItems

@Composable
fun BookSourceRouteScreen(
    viewModel: BookSourceViewModel = koinViewModel(),
    initialImportUrl: String? = null,
    closeAfterImport: Boolean = false,
    onImportClosed: () -> Unit = {},
    onBackClick: () -> Unit,
    onAddSource: () -> Unit,
    onEditSource: (String) -> Unit,
    onLoginSource: (String) -> Unit,
    onSearchSource: (String, String) -> Unit,
    onDebugSource: (String) -> Unit,
) {
    LaunchedEffect(initialImportUrl) {
        initialImportUrl?.let { viewModel.onIntent(BookSourceIntent.Import(it)) }
    }
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val snackbarHostState = remember { SnackbarHostState() }
    val clipboardManager = LocalClipboard.current
    LaunchedEffect(viewModel) {
        viewModel.effects.collectLatest { effect ->
            when (effect) {
                is BookSourceEffect.StartCheck -> {
                    BookSourceCheckService.start(context, effect.ids, effect.keyword)
                }

                BookSourceEffect.CancelCheck -> BookSourceCheckService.stop(context)

                is BookSourceEffect.ImportFinished -> {
                    snackbarHostState.showSnackbar(effect.summary)
                    if (closeAfterImport) onImportClosed()
                }

                is BookSourceEffect.ShowSnackbar -> {
                    val result = snackbarHostState.showSnackbar(
                        message = effect.message,
                        actionLabel = effect.actionLabel,
                        withDismissAction = true,
                    )
                    if (result == SnackbarResult.ActionPerformed && effect.url != null) {
                        clipboardManager.setClipEntry(
                            ClipEntry(ClipData.newPlainText("url", effect.url))
                        )
                    }
                }
            }
        }
    }
    BookSourceScreen(
        state = state,
        onIntent = viewModel::onIntent,
        snackbarHostState = snackbarHostState,
        onImportDismissed = {
            if (closeAfterImport) onImportClosed()
        },
        onBackClick = onBackClick,
        onAddSource = onAddSource,
        onEditSource = onEditSource,
        onLoginSource = onLoginSource,
        onSearchSource = onSearchSource,
        onDebugSource = onDebugSource,
    )
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun BookSourceScreen(
    state: BookSourceUiState,
    onIntent: (BookSourceIntent) -> Unit,
    snackbarHostState: SnackbarHostState,
    onImportDismissed: () -> Unit = {},
    onBackClick: () -> Unit,
    onAddSource: () -> Unit,
    onEditSource: (String) -> Unit,
    onLoginSource: (String) -> Unit,
    onSearchSource: (String, String) -> Unit,
    onDebugSource: (String) -> Unit,
) {
    val context = LocalContext.current
    val rules = state.items
    val selectedIds = state.selectedIds
    val listState = rememberLazyListState()
    var deleteIds by remember { mutableStateOf<Set<String>?>(null) }
    var addGroup by remember { mutableStateOf(false) }
    var removeGroup by remember { mutableStateOf(false) }
    var groupManage by remember { mutableStateOf(false) }
    var showGroupFilterSheet by remember { mutableStateOf(false) }
    var showOnlineImport by remember { mutableStateOf(false) }
    var checkSourceIds by remember { mutableStateOf<Set<String>?>(null) }
    var checkSheet by remember { mutableStateOf<CheckSheet?>(null) }
    var checkOptionsDraft by remember { mutableStateOf(state.checkOptions) }
    var pendingExportIds by remember { mutableStateOf<Set<String>>(emptySet()) }
    var showExportSheet by remember { mutableStateOf(false) }
    var showImportOptions by remember { mutableStateOf(false) }
    var showCustomGroup by remember { mutableStateOf(false) }
    var showDedupDialog by remember { mutableStateOf(false) }
    val importSuccess = state.importState as? BaseImportUiState.Success
    var dragOrder by remember { mutableStateOf<List<BookSourceItemUi>?>(null) }
    val displayedRules = dragOrder ?: rules
    val reorderState = rememberReorderableLazyListState(listState) { from, to ->
        val moved = (dragOrder ?: rules).toMutableList()
        if (from.index in moved.indices && to.index in moved.indices) {
            moved.add(to.index, moved.removeAt(from.index))
            dragOrder = moved
        }
    }
    LaunchedEffect(reorderState.isAnyItemDragging, rules) {
        if (!reorderState.isAnyItemDragging) {
            dragOrder?.let { pending ->
                val pendingIds = pending.map { it.id }
                if (rules.map { it.id } == pendingIds) {
                    dragOrder = null
                } else {
                    onIntent(BookSourceIntent.CommitSortOrder(pendingIds, state.sortAscending))
                }
            }
        }
    }
    val cancelLabel = stringResource(R.string.cancel)
    LaunchedEffect(state.checkProgress) {
        val progress = state.checkProgress ?: return@LaunchedEffect
        val result = snackbarHostState.showSnackbar(
            message = progress,
            actionLabel = cancelLabel,
            withDismissAction = false,
            duration = androidx.compose.material3.SnackbarDuration.Indefinite,
        )
        if (result == androidx.compose.material3.SnackbarResult.ActionPerformed) {
            onIntent(BookSourceIntent.CancelCheck)
        }
    }
    val importDocument =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            uri?.let { onIntent(BookSourceIntent.Import(it.toString())) }
        }
    val qrCodeImport =
        rememberLauncherForActivityResult(QrCodeResult()) { result ->
            result?.let { onIntent(BookSourceIntent.Import(it)) }
        }
    val exportDocument =
        rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
            uri?.let { onIntent(BookSourceIntent.Export(it, pendingExportIds)) }
        }
    FilePickerSheet(
        show = showExportSheet,
        onDismissRequest = { showExportSheet = false },
        title = stringResource(R.string.export),
        onSelectSysDir = {
            showExportSheet = false
            exportDocument.launch("bookSource.json")
        },
        onUpload = {
            showExportSheet = false
            onIntent(BookSourceIntent.Upload(pendingExportIds))
        },
        allowExtensions = arrayOf("json"),
    )
    SourceInputDialog(
        show = showOnlineImport,
        title = stringResource(R.string.import_on_line),
        onDismissRequest = { showOnlineImport = false },
        onConfirm = { text -> showOnlineImport = false; onIntent(BookSourceIntent.Import(text)) })

    BatchImportDialog(
        title = stringResource(R.string.import_book_source),
        importState = state.importState,
        onDismissRequest = {
            onIntent(BookSourceIntent.CancelImport)
            onImportDismissed()
        },
        onConfirm = { onIntent(BookSourceIntent.SaveImportedSources) },
        onToggleItem = { onIntent(BookSourceIntent.ToggleImportItem(it)) },
        onToggleAll = { onIntent(BookSourceIntent.ToggleImportAll(it)) },
        onUpdateItem = { index, source ->
            onIntent(
                BookSourceIntent.UpdateImportItem(
                    index,
                    source
                )
            )
        },
        topBarActions = {
            Box {
                MediumTonalButton(
                    modifier = Modifier.minimumInteractiveComponentSize(),
                    icon = AppIcons.MoreVert,
                    contentDescription = stringResource(R.string.menu),
                    onClick = { showImportOptions = true },
                )
                RoundDropdownMenu(showImportOptions, { showImportOptions = false }) { dismiss ->
                    RoundDropdownMenuItem(stringResource(R.string.select_new_source), onClick = {
                        dismiss(); onIntent(BookSourceIntent.SelectImportStatus(ImportStatus.New))
                    })
                    RoundDropdownMenuItem(stringResource(R.string.select_update_source), onClick = {
                        dismiss(); onIntent(BookSourceIntent.SelectImportStatus(ImportStatus.Update))
                    })
                    RoundDropdownMenuItem(stringResource(R.string.select_all), onClick = {
                        dismiss(); onIntent(BookSourceIntent.ToggleImportAll(true))
                    })
                    RoundDropdownMenuItem(stringResource(R.string.deselect_all), onClick = {
                        dismiss(); onIntent(BookSourceIntent.ToggleImportAll(false))
                    })
                    RoundDropdownMenuItem(stringResource(R.string.import_decision_use_import), onClick = {
                        dismiss(); onIntent(BookSourceIntent.SetImportDecisionForAll(ImportDecision.UseImport))
                    })
                    RoundDropdownMenuItem(stringResource(R.string.import_decision_keep_local), onClick = {
                        dismiss(); onIntent(BookSourceIntent.SetImportDecisionForAll(ImportDecision.KeepLocal))
                    })
                    RoundDropdownMenuItem(stringResource(R.string.import_decision_skip), onClick = {
                        dismiss(); onIntent(BookSourceIntent.SetImportDecisionForAll(ImportDecision.Skip))
                    })
                    RoundDropdownMenuItem(
                        text = stringResource(R.string.keep_original_name),
                        isSelected = importSuccess?.keepOriginalName == true,
                        modifier = Modifier.semantics {
                            this.selected = importSuccess?.keepOriginalName == true
                        },
                        onClick = { onIntent(BookSourceIntent.SetImportKeepName(importSuccess?.keepOriginalName != true)) },
                    )
                    RoundDropdownMenuItem(
                        text = stringResource(R.string.keep_group),
                        isSelected = importSuccess?.keepOriginalGroup == true,
                        modifier = Modifier.semantics {
                            this.selected = importSuccess?.keepOriginalGroup == true
                        },
                        onClick = { onIntent(BookSourceIntent.SetImportKeepGroup(importSuccess?.keepOriginalGroup != true)) },
                    )
                    RoundDropdownMenuItem(
                        text = stringResource(R.string.keep_enable),
                        isSelected = importSuccess?.keepOriginalEnable == true,
                        modifier = Modifier.semantics {
                            this.selected = importSuccess?.keepOriginalEnable == true
                        },
                        onClick = { onIntent(BookSourceIntent.SetImportKeepEnable(importSuccess?.keepOriginalEnable != true)) },
                    )
                    RoundDropdownMenuItem(stringResource(R.string.diy_source_group), onClick = {
                        dismiss(); showCustomGroup = true
                    })
                }
            }
        },
        itemTitle = { it.bookSourceName },
        itemSubtitle = { it.bookSourceUrl },
        itemConflictSubtitle = { item ->
            val conflictDetails = appendBookSourceImportRowConflictDetails(item)
            buildString {
                append(item.data.bookSourceUrl)
                append(conflictDetails)
            }
        },
        itemDetailText = { item ->
            val source = item.data
            val detailText = StringBuilder()
            val sourceType = when (source.bookSourceType) {
                1 -> stringResource(R.string.import_source_type_audio)
                2 -> stringResource(R.string.import_source_type_image)
                3 -> stringResource(R.string.import_source_type_file)
                else -> stringResource(R.string.import_source_type_text)
            }
            detailText.appendLine(stringResource(R.string.import_detail_import_section))
            detailText.appendLine(stringResource(R.string.import_detail_name, source.bookSourceName.ifBlank { "-" }))
            detailText.appendLine(stringResource(R.string.import_detail_address, source.bookSourceUrl))
            detailText.appendLine(stringResource(R.string.import_detail_type_group, sourceType, source.bookSourceGroup ?: "-"))
            detailText.appendLine()
            detailText.appendLine(stringResource(R.string.import_detail_result_section))
            appendBookSourceImportResultDetails(detailText, item)
            if (item.status !in setOf(
                    ImportStatus.InvalidUrl,
                    ImportStatus.InvalidPattern,
                    ImportStatus.MissingSourceKey,
                    ImportStatus.RawSourceKeyConflict,
                )
            ) {
                val ruleStates = listOf(
                    stringResource(R.string.source_tab_search) to (source.ruleSearch != null),
                    stringResource(R.string.source_tab_find) to (source.ruleExplore != null),
                    stringResource(R.string.source_tab_info) to (source.ruleBookInfo != null),
                    stringResource(R.string.source_tab_toc) to (source.ruleToc != null),
                    stringResource(R.string.source_tab_content) to (source.ruleContent != null),
                    stringResource(R.string.login) to (!source.loginUrl.isNullOrBlank()),
                )
                val missingRules = ruleStates.filterNot { it.second }.map { it.first }
                detailText.appendLine()
                detailText.appendLine(stringResource(R.string.import_detail_rules_section))
                detailText.appendLine(
                    stringResource(
                        R.string.import_detail_rule_configured_count,
                        ruleStates.count { it.second },
                        if (missingRules.isEmpty()) stringResource(R.string.import_detail_none)
                        else missingRules.joinToString(stringResource(R.string.import_detail_list_separator)),
                    )
                )
            }
            detailText.toString()
        },
        onSetItemDecision = { index, decision ->
            onIntent(BookSourceIntent.SetImportDecision(index, decision))
        },
        itemDecisionLabel = { decision ->
            when (decision) {
                ImportDecision.KeepLocal -> stringResource(R.string.import_decision_keep_local)
                ImportDecision.UseImport -> stringResource(R.string.import_decision_use_import)
                ImportDecision.KeepBoth -> stringResource(R.string.import_decision_keep_both)
                ImportDecision.Skip, null -> stringResource(R.string.import_decision_skip)
            }
        },
        itemCanKeepBoth = { it.canKeepBoth },
        itemCanSelect = { it.isSelectable },
        showLoadingState = false,
        onItemBlockedClick = { item ->
            if (item.status == ImportStatus.InternalDuplicate) {
                context.toastOnUi(context.getString(R.string.import_status_internal_duplicate))
            } else if (item.status == ImportStatus.MissingSourceKey) {
                context.toastOnUi(context.getString(R.string.import_status_missing_source_key))
            }
        },
    )

    BookSourceImportGroupDialog(
        show = showCustomGroup,
        initialGroup = importSuccess?.customGroup.orEmpty(),
        initialAdd = importSuccess?.isAddGroup == true,
        onDismissRequest = { showCustomGroup = false },
        onConfirm = { group, add ->
            showCustomGroup = false
            onIntent(BookSourceIntent.SetImportCustomGroup(group, add))
        },
    )

    CheckBookSourceSheet(
        sourceIds = checkSourceIds.takeIf { checkSheet == CheckSheet.Run },
        options = checkOptionsDraft,
        onDismissRequest = { checkSheet = null },
        onOpenSettings = { checkSheet = CheckSheet.Settings },
        onConfirm = { ids, keyword, options ->
            checkSheet = null
            onIntent(BookSourceIntent.StartCheck(ids, keyword, options))
        },
    )

    CheckSourceBottomSheet(
        show = checkSheet == CheckSheet.Settings,
        timeoutSeconds = checkOptionsDraft.timeoutSeconds,
        checkSearch = checkOptionsDraft.checkSearch,
        checkDiscovery = checkOptionsDraft.checkDiscovery,
        checkInfo = checkOptionsDraft.checkInfo,
        checkCategory = checkOptionsDraft.checkCategory,
        checkContent = checkOptionsDraft.checkContent,
        onTimeoutChange = { checkOptionsDraft = checkOptionsDraft.copy(timeoutSeconds = it) },
        onCheckSearchChange = { enabled ->
            checkOptionsDraft = checkOptionsDraft.copy(
                checkSearch = enabled,
                checkDiscovery = checkOptionsDraft.checkDiscovery || !enabled,
            )
        },
        onCheckDiscoveryChange = { enabled ->
            checkOptionsDraft = checkOptionsDraft.copy(
                checkDiscovery = enabled,
                checkSearch = checkOptionsDraft.checkSearch || !enabled,
            )
        },
        onCheckInfoChange = { enabled ->
            checkOptionsDraft = checkOptionsDraft.copy(
                checkInfo = enabled,
                checkCategory = checkOptionsDraft.checkCategory && enabled,
                checkContent = checkOptionsDraft.checkContent && enabled,
            )
        },
        onCheckCategoryChange = { enabled ->
            checkOptionsDraft = checkOptionsDraft.copy(
                checkCategory = enabled,
                checkContent = checkOptionsDraft.checkContent && enabled,
            )
        },
        onCheckContentChange = { checkOptionsDraft = checkOptionsDraft.copy(checkContent = it) },
        onConfirm = {
            onIntent(BookSourceIntent.UpdateCheckOptions(checkOptionsDraft))
            checkSheet = CheckSheet.Run
        },
        onDismiss = { checkSheet = CheckSheet.Run },
    )

    BookSourceDedupDialog(
        show = showDedupDialog,
        groups = state.dedupGroups,
        scanning = state.dedupScanning,
        onDismissRequest = { showDedupDialog = false },
        onRescan = { onIntent(BookSourceIntent.ScanDuplicateSources) },
        onEditSource = onEditSource,
        onSetEnabled = { sourceUrl, enabled -> onIntent(BookSourceIntent.SetEnabled(sourceUrl, enabled)) },
        onToggleRetained = { onIntent(BookSourceIntent.ToggleDedupRetained(it)) },
        onIgnoreGroup = { onIntent(BookSourceIntent.IgnoreDedupGroup(it)) },
    )

    BookSourceDeletePreviewDialog(
        preview = state.deletePreview,
        onCancel = { onIntent(BookSourceIntent.CancelDelete) },
        onConfirm = { onIntent(BookSourceIntent.ConfirmDirectDelete) },
        onChangeSource = { onIntent(BookSourceIntent.ConfirmChangeSourceDelete) },
        onSelectTarget = { onIntent(BookSourceIntent.SelectDeleteTarget(it)) },
    )

    BookSourceGroupFilterSheet(
        show = showGroupFilterSheet,
        state = state,
        onDismissRequest = { showGroupFilterSheet = false },
        onSelect = { value ->
            showGroupFilterSheet = false
            onIntent(BookSourceIntent.SetFilter(value))
        },
    )

    TextListInputDialog(
        show = addGroup,
        title = stringResource(R.string.add_group),
        hint = stringResource(R.string.group_name),
        suggestions = state.groups,
        onDismissRequest = { addGroup = false },
        onConfirm = { onIntent(BookSourceIntent.AddToGroup(selectedIds, it)); addGroup = false })
    TextListInputDialog(
        show = removeGroup,
        title = stringResource(R.string.remove_group),
        hint = stringResource(R.string.group_name),
        suggestions = state.groups,
        onDismissRequest = { removeGroup = false },
        onConfirm = {
            onIntent(BookSourceIntent.RemoveFromGroup(selectedIds, it)); removeGroup = false
        })
    GroupManageBottomSheet(
        groupManage, state.groups, { groupManage = false },
        onUpdateGroup = { old, new -> onIntent(BookSourceIntent.UpdateGroup(old, new)) },
        onDeleteGroup = { onIntent(BookSourceIntent.DeleteGroup(it)) }
    )
    RuleListScaffold(
        title = stringResource(R.string.book_source),
        subtitle = state.groupFilterName ?: stringResource(R.string.all),
        state = state,
        onBackClick = onBackClick,
        onSearchToggle = { onIntent(BookSourceIntent.SetSearchMode(it)) },
        onSearchQueryChange = { onIntent(BookSourceIntent.SetSearchQuery(it)) },
        searchPlaceholder = stringResource(R.string.search_book_source),
        onClearSelection = { onIntent(BookSourceIntent.SetSelection(emptySet())) },
        onSelectAll = {
            onIntent(BookSourceIntent.SetSelection(displayedRules.map { it.id }.toSet()))
        },
        onSelectInvert = {
            onIntent(BookSourceIntent.SetSelection(displayedRules.map { it.id }
                .toSet() - selectedIds))
        },
        topBarActions = {
            TopBarActionButton(
                onClick = { showGroupFilterSheet = true },
                imageVector = AppIcons.Filter,
                contentDescription = stringResource(R.string.menu_action_group),
            )
        },
        snackbarHostState = snackbarHostState,
        onAddClick = onAddSource,
        selectionSecondaryActions = listOf(
            ActionItem(stringResource(R.string.enable_selection)) {
                onIntent(
                    BookSourceIntent.SetEnabledForSelection(
                        selectedIds,
                        true
                    )
                )
            },
            ActionItem(stringResource(R.string.disable_selection)) {
                onIntent(
                    BookSourceIntent.SetEnabledForSelection(
                        selectedIds,
                        false
                    )
                )
            },
            ActionItem(stringResource(R.string.enable_explore)) {
                onIntent(
                    BookSourceIntent.SetExploreEnabled(
                        selectedIds,
                        true
                    )
                )
            },
            ActionItem(stringResource(R.string.disable_explore)) {
                onIntent(
                    BookSourceIntent.SetExploreEnabled(
                        selectedIds,
                        false
                    )
                )
            },
            ActionItem(stringResource(R.string.add_group)) { addGroup = true },
            ActionItem(stringResource(R.string.remove_group)) { removeGroup = true },
            ActionItem(stringResource(R.string.selection_to_top)) {
                onIntent(
                    BookSourceIntent.MoveToEdge(
                        selectedIds,
                        true
                    )
                )
            },
            ActionItem(stringResource(R.string.selection_to_bottom)) {
                onIntent(
                    BookSourceIntent.MoveToEdge(
                        selectedIds,
                        false
                    )
                )
            },
            ActionItem(stringResource(R.string.check_selected_interval)) {
                onIntent(
                    BookSourceIntent.CheckSelectedInterval(
                        selectedIds
                    )
                )
            },
            ActionItem(stringResource(R.string.check_book_source)) {
                checkSourceIds = selectedIds
                checkOptionsDraft = state.checkOptions
                checkSheet = CheckSheet.Run
                onIntent(BookSourceIntent.SetSelection(emptySet()))
            },
            ActionItem(stringResource(R.string.export)) {
                pendingExportIds = selectedIds
                showExportSheet = true
            },
        ),
        onDeleteSelected = { ids ->
            @Suppress("UNCHECKED_CAST")
            onIntent(BookSourceIntent.PrepareDelete(ids as Set<String>))
        },
        deleteIds = deleteIds,
        onDeleteIdsChange = { deleteIds = it?.mapNotNull { id -> id as? String }?.toSet() },
        dropDownMenuContent = { dismiss ->
            RoundDropdownMenuItem(
                text = stringResource(R.string.group_manage),
                onClick = { dismiss(); groupManage = true })
            RoundDropdownMenuItem(
                text = stringResource(R.string.import_local),
                onClick = {
                    dismiss(); importDocument.launch(
                    arrayOf(
                        "application/json",
                        "text/plain",
                        "text/*"
                    )
                )
                })
            RoundDropdownMenuItem(
                text = stringResource(R.string.import_by_qr_code),
                onClick = { dismiss(); qrCodeImport.launch(null) })
            RoundDropdownMenuItem(
                text = stringResource(R.string.import_on_line),
                onClick = { dismiss(); showOnlineImport = true })
            RoundDropdownMenuItem(
                text = stringResource(R.string.book_source_duplicate_scan),
                onClick = {
                    dismiss()
                    showDedupDialog = true
                    onIntent(BookSourceIntent.ScanDuplicateSources)
                })
            RoundDropdownMenuItem(
                text = stringResource(R.string.group_sources_by_domain),
                isSelected = state.groupByDomain,
                modifier = Modifier.semantics { this.selected = state.groupByDomain },
                onClick = { dismiss(); onIntent(BookSourceIntent.ToggleGroupByDomain) },
            )
            PillDivider()
            SortMenuItem(R.string.sort_manual, BookSourceSort.Default, state, dismiss, onIntent)
            SortMenuItem(R.string.sort_auto, BookSourceSort.Weight, state, dismiss, onIntent)
            SortMenuItem(R.string.sort_by_name, BookSourceSort.Name, state, dismiss, onIntent)
            SortMenuItem(R.string.sort_by_url, BookSourceSort.Url, state, dismiss, onIntent)
            SortMenuItem(
                R.string.sort_by_lastUpdateTime,
                BookSourceSort.Update,
                state,
                dismiss,
                onIntent
            )
            SortMenuItem(
                R.string.sort_by_respondTime,
                BookSourceSort.Respond,
                state,
                dismiss,
                onIntent
            )
            SortMenuItem(R.string.is_enabled, BookSourceSort.Enable, state, dismiss, onIntent)
            RoundDropdownMenuItem(
                text = stringResource(R.string.sort_desc),
                isSelected = !state.sortAscending,
                modifier = Modifier.semantics { this.selected = !state.sortAscending },
                onClick = { dismiss(); onIntent(BookSourceIntent.ToggleSortDirection) },
            )
        }
    ) { padding ->
        Box(Modifier.fillMaxSize()) {
            FastScrollLazyColumn(
                modifier = Modifier.fillMaxSize(),
                state = listState,
                contentPadding = adaptiveContentPadding(
                    top = padding.calculateTopPadding(),
                    bottom = padding.calculateBottomPadding() + 120.dp
                ),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                displayedRules.forEachIndexed { index, item ->
                    if (state.groupByDomain && (index == 0 || displayedRules[index - 1].domain != item.domain)) {
                        item(key = "domain:${item.domain}", contentType = "domain-header") {
                            AppText(
                                text = item.domain,
                                style = LegadoTheme.typography.titleSmall,
                                color = LegadoTheme.colorScheme.primary,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .semantics { heading() }
                                    .padding(horizontal = 16.dp, vertical = 8.dp),
                            )
                        }
                    }
                    item(key = item.id, contentType = "book-source") {
                        val canReorder = state.sort == BookSourceSort.Default && !state.groupByDomain
                        val enabledState = stringResource(
                            if (item.enabled) R.string.enabled else R.string.disabled
                        )
                        val discoveryState = if (item.hasExploreUrl) {
                            stringResource(
                                if (item.enabledExplore) R.string.enabled_explore
                                else R.string.disabled_explore
                            )
                        } else {
                            null
                        }
                        val reorderHint = if (canReorder) {
                            stringResource(R.string.a11y_long_press_reorder)
                        } else {
                            null
                        }
                        val itemDescription = listOfNotNull(
                            item.name,
                            item.domain.takeUnless { it == "#" },
                            item.group,
                            enabledState,
                            discoveryState,
                            item.checkMessage,
                            reorderHint,
                        ).joinToString()
                        ReorderableSelectionItem(
                            state = reorderState,
                            key = item.id,
                            reorderIndex = index,
                            reorderItemCount = displayedRules.size,
                            onMoveItem = { from, to ->
                                val moved = displayedRules.toMutableList()
                                if (from in moved.indices && to in moved.indices) {
                                    moved.add(to, moved.removeAt(from))
                                    dragOrder = moved
                                    onIntent(
                                        BookSourceIntent.CommitSortOrder(
                                            moved.map { it.id },
                                            state.sortAscending
                                        )
                                    )
                                }
                            },
                            title = item.name,
                            supportingContent = if (
                                item.group != null || item.checkMessage != null
                            ) {
                                {
                                    Column {
                                        item.group?.let { group ->
                                            AppText(
                                                text = group,
                                                style = LegadoTheme.typography.bodySmall,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                        item.checkMessage?.let { message ->
                                            AppText(
                                                text = message,
                                                style = LegadoTheme.typography.bodySmall,
                                            )
                                        }
                                    }
                                }
                            } else {
                                null
                            },
                            isEnabled = item.enabled,
                            isSelected = item.id in selectedIds,
                            canReorder = canReorder,
                            inSelectionMode = selectedIds.isNotEmpty(),
                            onToggleSelection = { onIntent(BookSourceIntent.ToggleSelection(item.id)) },
                            onEnabledChange = {
                                onIntent(
                                    BookSourceIntent.SetEnabled(
                                        item.id,
                                        it
                                    )
                                )
                            },
                            contentDescription = itemDescription,
                            trailingAction = {
                                SmallPlainButton(
                                    icon = AppIcons.Edit,
                                    contentDescription = stringResource(R.string.edit),
                                    onClick = { onEditSource(item.id) },
                                )
                                BookSourceItemMenu(
                                    item = item,
                                    canMoveToEdge = canReorder,
                                    onMoveToEdge = { toTop ->
                                        onIntent(BookSourceIntent.MoveToEdge(setOf(item.id), toTop))
                                    },
                                    onLogin = { onLoginSource(item.id) },
                                    onSearch = { onSearchSource(item.name, item.id) },
                                    onDebug = { onDebugSource(item.id) },
                                    onDelete = { deleteIds = setOf(item.id) },
                                    onSetExploreEnabled = { enabled ->
                                        onIntent(
                                            BookSourceIntent.SetExploreEnabled(
                                                setOf(item.id),
                                                enabled
                                            )
                                        )
                                    },
                                )
                            })
                    }
                }
            }
            if (selectedIds.isNotEmpty()) DraggableSelectionHandler(
                listState = listState,
                items = displayedRules,
                selectedIds = selectedIds,
                onSelectionChange = { onIntent(BookSourceIntent.SetSelection(it)) },
                idProvider = { it.id },
                modifier = Modifier
                    .fillMaxHeight()
                    .width(60.dp)
                    .align(Alignment.TopStart)
            )
        }
    }
}

@Composable
private fun appendBookSourceImportRowConflictDetails(
    item: ImportItemWrapper<BookSource>,
): String {
    val reason = item.conflictReason?.let { conflictReason ->
        when (conflictReason) {
            io.legado.app.ui.widget.components.importComponents.ImportConflictReason.NormalizedUrl ->
                stringResource(R.string.import_conflict_normalized_url)
            io.legado.app.ui.widget.components.importComponents.ImportConflictReason.SameHost ->
                stringResource(R.string.import_conflict_same_host)
            io.legado.app.ui.widget.components.importComponents.ImportConflictReason.InternalDuplicate ->
                stringResource(R.string.import_conflict_internal_duplicate)
            io.legado.app.ui.widget.components.importComponents.ImportConflictReason.RawSourceKey ->
                stringResource(R.string.import_conflict_raw_source_key)
            io.legado.app.ui.widget.components.importComponents.ImportConflictReason.ExistingUrl ->
                stringResource(R.string.import_status_existing)
            io.legado.app.ui.widget.components.importComponents.ImportConflictReason.InvalidUrl ->
                stringResource(R.string.import_status_invalid_url)
            io.legado.app.ui.widget.components.importComponents.ImportConflictReason.MissingSourceKey ->
                stringResource(R.string.import_status_missing_source_key)
            io.legado.app.ui.widget.components.importComponents.ImportConflictReason.InvalidPattern ->
                stringResource(R.string.import_status_invalid_pattern)
            io.legado.app.ui.widget.components.importComponents.ImportConflictReason.IncompleteImport ->
                stringResource(R.string.import_status_incomplete_import)
            io.legado.app.ui.widget.components.importComponents.ImportConflictReason.IncompleteLocal ->
                stringResource(R.string.import_status_incomplete_local)
        }
    }
    return reason?.let { "\n$it" }.orEmpty()
}

@Composable
private fun appendBookSourceImportResultDetails(
    details: StringBuilder,
    item: ImportItemWrapper<BookSource>,
) {
    val imported = item.data
    val local = item.oldData as? BookSource
    val duplicateItems = item.duplicateItems
    val blockedReason = when (item.status) {
        ImportStatus.InvalidUrl -> stringResource(R.string.import_status_invalid_url)
        ImportStatus.InvalidPattern -> stringResource(R.string.import_status_invalid_pattern)
        ImportStatus.MissingSourceKey -> stringResource(R.string.import_status_missing_source_key)
        ImportStatus.RawSourceKeyConflict -> stringResource(R.string.import_status_raw_source_key_conflict)
        else -> null
    }
    if (item.status == ImportStatus.RawSourceKeyConflict) {
        if (local != null) {
            details.appendLine(stringResource(R.string.import_detail_same_source_key_section))
            details.appendLine(stringResource(R.string.import_detail_import_identifier, imported.bookSourceUrl))
            details.appendLine(stringResource(R.string.import_detail_local_source_name, local.bookSourceName))
            details.appendLine(stringResource(R.string.import_detail_local_identifier, local.bookSourceUrl))
            item.localMetadata?.let { metadata ->
                details.appendLine(stringResource(
                    R.string.import_detail_local_usage,
                    metadata.bookReferenceCount,
                    if (metadata.hasCookie) stringResource(R.string.yes) else stringResource(R.string.no),
                    if (metadata.hasVariablesOrCache) stringResource(R.string.yes) else stringResource(R.string.no),
                ))
            }
        } else {
            details.appendLine(blockedReason ?: stringResource(R.string.import_status_raw_source_key_conflict))
        }
        return
    }
    if (blockedReason != null) {
        details.appendLine(blockedReason)
        return
    }
    if (duplicateItems.isNotEmpty()) {
        if (item.status == ImportStatus.New) {
            details.appendLine(stringResource(R.string.import_detail_new_source_can_import))
            details.appendLine()
        }
        details.appendLine(stringResource(R.string.import_detail_file_duplicate_section))
        duplicateItems.forEach { duplicate ->
            details.appendLine(stringResource(R.string.import_detail_duplicate_item, duplicate.index, duplicate.name))
            details.appendLine(stringResource(R.string.import_detail_address, duplicate.url))
        }
    }
    if (local != null && item.conflictReason == io.legado.app.ui.widget.components.importComponents.ImportConflictReason.SameHost) {
        details.appendLine()
        details.appendLine(stringResource(R.string.import_detail_same_host_section))
        details.appendLine(stringResource(R.string.import_detail_local_source_name, local.bookSourceName))
        details.appendLine(stringResource(R.string.import_detail_address, local.bookSourceUrl))
    } else if (local != null) {
        details.appendLine()
        details.appendLine(stringResource(R.string.import_detail_local_existing_section))
        if (item.conflictReason == io.legado.app.ui.widget.components.importComponents.ImportConflictReason.NormalizedUrl) {
            details.appendLine(stringResource(R.string.import_detail_normalized_match))
        }
        details.appendLine(stringResource(R.string.import_detail_local_source_name, local.bookSourceName))
        if (imported.bookSourceUrl == local.bookSourceUrl) {
            details.appendLine(stringResource(R.string.import_detail_same_address))
        } else {
            details.appendLine(stringResource(R.string.import_detail_address_diff_section))
            details.appendLine(stringResource(R.string.import_detail_import_address, imported.bookSourceUrl))
            details.appendLine(stringResource(R.string.import_detail_local_address, local.bookSourceUrl))
        }
        val changed = mutableListOf<String>()
        if (imported.bookSourceName != local.bookSourceName) changed += stringResource(R.string.import_diff_name)
        if (imported.bookSourceGroup != local.bookSourceGroup) changed += stringResource(R.string.import_diff_group)
        if (imported.bookSourceType != local.bookSourceType) changed += stringResource(R.string.import_diff_type)
        if ((imported.ruleSearch != null) != (local.ruleSearch != null)) changed += stringResource(R.string.import_diff_search_rule)
        if ((imported.ruleExplore != null) != (local.ruleExplore != null)) changed += stringResource(R.string.import_diff_explore_rule)
        if ((imported.ruleBookInfo != null) != (local.ruleBookInfo != null)) changed += stringResource(R.string.import_diff_info_rule)
        if ((imported.ruleToc != null) != (local.ruleToc != null)) changed += stringResource(R.string.import_diff_toc_rule)
        if ((imported.ruleContent != null) != (local.ruleContent != null)) changed += stringResource(R.string.import_diff_content_rule)
        details.appendLine()
        if (item.status == ImportStatus.Update) {
            details.appendLine(stringResource(R.string.import_detail_update_reason))
        }
        details.appendLine(stringResource(R.string.import_detail_diff_section))
        details.appendLine(
            when {
                item.status == ImportStatus.Update && changed.isEmpty() -> stringResource(R.string.import_detail_no_other_difference)
                changed.isEmpty() -> stringResource(R.string.import_detail_no_difference)
                else -> stringResource(
                    R.string.import_detail_differences,
                    changed.joinToString(stringResource(R.string.import_detail_list_separator)),
                )
            }
        )
        item.localMetadata?.let { metadata ->
            details.appendLine(stringResource(
                R.string.import_detail_local_usage,
                metadata.bookReferenceCount,
                if (metadata.hasCookie) stringResource(R.string.yes) else stringResource(R.string.no),
                if (metadata.hasVariablesOrCache) stringResource(R.string.yes) else stringResource(R.string.no),
            ))
        }
    }
    if (item.searchUrlHint != null && local == null) {
        details.appendLine()
        details.appendLine(stringResource(R.string.import_detail_search_hint_section))
        details.appendLine(stringResource(R.string.import_detail_local_source_name, item.searchUrlHint))
    }
    if (duplicateItems.isEmpty() && local == null && item.searchUrlHint == null) {
        details.appendLine(stringResource(R.string.import_detail_can_add))
    }
}

@Composable
private fun BookSourceImportGroupDialog(
    show: Boolean,
    initialGroup: String,
    initialAdd: Boolean,
    onDismissRequest: () -> Unit,
    onConfirm: (String, Boolean) -> Unit,
) {
    var group by remember(show, initialGroup) { mutableStateOf(initialGroup) }
    var add by remember(show, initialAdd) { mutableStateOf(initialAdd) }
    AppAlertDialog(
        show = show,
        onDismissRequest = onDismissRequest,
        title = stringResource(R.string.diy_source_group),
        content = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                AppTextField(
                    value = group,
                    onValueChange = { group = it },
                    label = stringResource(R.string.group_name),
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                )
                SwitchSettingItem(
                    title = stringResource(R.string.add_group),
                    checked = add,
                    onCheckedChange = { add = it },
                )
            }
        },
        confirmText = stringResource(R.string.ok),
        onConfirm = { onConfirm(group.trim(), add) },
        dismissText = stringResource(R.string.cancel),
        onDismiss = onDismissRequest,
    )
}

@Composable
private fun BookSourceDedupDialog(
    show: Boolean,
    groups: ImmutableList<BookSourceDedupGroupUi>,
    scanning: Boolean,
    onDismissRequest: () -> Unit,
    onRescan: () -> Unit,
    onEditSource: (String) -> Unit,
    onSetEnabled: (String, Boolean) -> Unit,
    onToggleRetained: (String) -> Unit,
    onIgnoreGroup: (String) -> Unit,
) {
    AppAlertDialog(
        show = show,
        onDismissRequest = onDismissRequest,
        title = stringResource(R.string.book_source_duplicate_scan),
        content = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (scanning) {
                    AppText(stringResource(R.string.progress_show))
                } else if (groups.isEmpty()) {
                    AppText(stringResource(R.string.book_source_duplicate_no_result))
                } else {
                    FastScrollLazyColumn(
                        modifier = Modifier.heightIn(max = 420.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        groups.forEach { group ->
                            item(key = "${group.matchType.name}:${group.sources.joinToString("|") { it.sourceUrl }}") {
                                AppText(
                                    text = when (group.matchType) {
                                        BookSourceMatchType.NormalizedUrl -> stringResource(R.string.book_source_duplicate_normalized_url)
                                        BookSourceMatchType.SameHost -> stringResource(R.string.book_source_duplicate_same_host)
                                        BookSourceMatchType.SameSearchEntry -> stringResource(R.string.book_source_duplicate_search_entry)
                                        BookSourceMatchType.SimilarStructure -> stringResource(R.string.book_source_duplicate_similar_structure)
                                        BookSourceMatchType.SimilarName -> stringResource(R.string.book_source_duplicate_similar_name)
                                        else -> group.matchType.name
                                    },
                                    style = LegadoTheme.typography.titleSmall,
                                    color = LegadoTheme.colorScheme.primary,
                                )
                                group.sources.forEach { source ->
                                    AppText(
                                        text = buildString {
                                            append(source.name.ifBlank { source.sourceUrl })
                                            if (source.sourceUrl == group.recommendedSourceUrl) {
                                                append(" · ")
                                                append(stringResource(R.string.book_source_duplicate_recommended))
                                            }
                                            append("\n")
                                            append(source.sourceUrl)
                                            append("\n")
                                            append(stringResource(
                                                R.string.book_source_duplicate_referenced_books,
                                                source.referencedBookCount,
                                            ))
                                            append("\n")
                                            append(stringResource(R.string.book_source_duplicate_score, source.score))
                                            append("\n")
                                            append(stringResource(
                                                R.string.book_source_duplicate_source_state,
                                                if (source.hasCookie) stringResource(R.string.yes) else stringResource(R.string.no),
                                                if (source.hasVariablesOrCache) stringResource(R.string.yes) else stringResource(R.string.no),
                                            ))
                                            source.reasons.forEach { reason ->
                                                append("\n")
                                                append(stringResource(reason.stringRes))
                                            }
                                        },
                                        modifier = Modifier.fillMaxWidth(),
                                    )
                                    SmallPlainButton(
                                        text = stringResource(R.string.book_source_duplicate_edit),
                                        onClick = { onEditSource(source.sourceUrl) },
                                    )
                                    SmallPlainButton(
                                        text = stringResource(
                                            if (source.enabled) R.string.book_source_duplicate_disable
                                            else R.string.book_source_duplicate_enable,
                                        ),
                                        onClick = { onSetEnabled(source.sourceUrl, !source.enabled) },
                                    )
                                    SmallPlainButton(
                                        text = if (source.retained) {
                                            stringResource(R.string.book_source_duplicate_unmark_retain)
                                        } else {
                                            stringResource(R.string.book_source_duplicate_mark_retain)
                                        },
                                        onClick = { onToggleRetained(source.sourceUrl) },
                                    )
                                }
                                SmallPlainButton(
                                    text = stringResource(
                                        if (group.ignored) R.string.book_source_duplicate_unignore
                                        else R.string.book_source_duplicate_ignore
                                    ),
                                    onClick = {
                                        group.sources.firstOrNull()?.sourceUrl?.let(onIgnoreGroup)
                                    },
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmText = stringResource(R.string.book_source_duplicate_scan),
        onConfirm = onRescan,
        dismissText = stringResource(R.string.cancel),
        onDismiss = onDismissRequest,
    )
}

private val BookSourceRecommendationReason.stringRes: Int
    get() = when (this) {
        BookSourceRecommendationReason.SearchValidated -> R.string.book_source_recommend_search_validated
        BookSourceRecommendationReason.ExploreValidated -> R.string.book_source_recommend_explore_validated
        BookSourceRecommendationReason.InfoValidated -> R.string.book_source_recommend_info_validated
        BookSourceRecommendationReason.TocValidated -> R.string.book_source_recommend_toc_validated
        BookSourceRecommendationReason.ContentValidated -> R.string.book_source_recommend_content_validated
        BookSourceRecommendationReason.ReferencedBooks -> R.string.book_source_recommend_referenced_books
        BookSourceRecommendationReason.RulesConfigured -> R.string.book_source_recommend_rules_configured
        BookSourceRecommendationReason.NoValidatedAdvantage -> R.string.book_source_recommend_no_advantage
    }

@Composable
private fun BookSourceDeletePreviewDialog(
    preview: BookSourceDeletePreviewUi?,
    onCancel: () -> Unit,
    onConfirm: () -> Unit,
    onChangeSource: () -> Unit,
    onSelectTarget: (String) -> Unit,
) {
    AppAlertDialog(
        show = preview != null,
        onDismissRequest = onCancel,
        title = stringResource(R.string.delete),
        text = when {
            preview?.loading == true -> stringResource(R.string.progress_show)
            preview == null -> ""
            preview.referencedBookCount > 0 -> stringResource(
                R.string.book_source_delete_referenced_warning,
                preview.referencedBookCount,
                if (preview.hasCookie) stringResource(R.string.yes) else stringResource(R.string.no),
                if (preview.hasVariablesOrCache) stringResource(R.string.yes) else stringResource(R.string.no),
            )
            else -> stringResource(R.string.sure_del)
        },
        content = if (preview?.recommendedTargetSourceUrl != null && preview.referencedBookCount > 0) {
            {
                preview?.targetSourceUrls.orEmpty().forEach { sourceUrl ->
                    SmallPlainButton(
                        text = if (sourceUrl == preview?.recommendedTargetSourceUrl) "✓ $sourceUrl" else sourceUrl,
                        onClick = { onSelectTarget(sourceUrl) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                MediumTonalButton(
                    text = stringResource(R.string.book_source_delete_change_then_delete),
                    onClick = onChangeSource,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        } else null,
        confirmText = stringResource(R.string.book_source_delete_direct),
        onConfirm = onConfirm,
        dismissText = stringResource(R.string.cancel),
        onDismiss = onCancel,
    )
}

@Composable
private fun CheckBookSourceSheet(
    sourceIds: Set<String>?,
    options: BookSourceCheckOptionsUi,
    onDismissRequest: () -> Unit,
    onOpenSettings: () -> Unit,
    onConfirm: (Set<String>, String, BookSourceCheckOptionsUi) -> Unit,
) {
    var keyword by remember(sourceIds) { mutableStateOf("我的") }
    AppModalBottomSheet(
        data = sourceIds,
        onDismissRequest = onDismissRequest,
        title = stringResource(R.string.check_book_source),
        startAction = {
            MediumTonalButton(
                icon = AppIcons.Settings,
                contentDescription = stringResource(R.string.check_source_config),
                onClick = onOpenSettings,
            )
        },
        endAction = {
            MediumTonalButton(
                icon = AppIcons.Check,
                contentDescription = stringResource(R.string.check_book_source),
                onClick = { sourceIds?.let { onConfirm(it, keyword.trim(), options) } },
            )
        },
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
}

private enum class CheckSheet { Run, Settings }

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun BookSourceItemMenu(
    item: BookSourceItemUi,
    canMoveToEdge: Boolean,
    onMoveToEdge: (Boolean) -> Unit,
    onLogin: () -> Unit,
    onSearch: () -> Unit,
    onDebug: () -> Unit,
    onDelete: () -> Unit,
    onSetExploreEnabled: (Boolean) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        SmallPlainButton(
            icon = AppIcons.MoreVert,
            contentDescription = stringResource(R.string.menu),
            onClick = { expanded = true },
        )
        RoundDropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
        ) { dismiss ->
            if (canMoveToEdge) {
                RoundDropdownMenuItem(stringResource(R.string.to_top), onClick = {
                    dismiss(); onMoveToEdge(true)
                })
                RoundDropdownMenuItem(stringResource(R.string.to_bottom), onClick = {
                    dismiss(); onMoveToEdge(false)
                })
            }
            if (item.hasLoginUrl) {
                RoundDropdownMenuItem(stringResource(R.string.login), onClick = {
                    dismiss(); onLogin()
                })
            }
            RoundDropdownMenuItem(stringResource(R.string.search), onClick = {
                dismiss(); onSearch()
            })
            RoundDropdownMenuItem(stringResource(R.string.debug), onClick = {
                dismiss(); onDebug()
            })
            RoundDropdownMenuItem(stringResource(R.string.delete), onClick = {
                dismiss(); onDelete()
            })
            if (item.hasExploreUrl) {
                RoundDropdownMenuItem(
                    text = stringResource(
                        if (item.enabledExplore) R.string.disable_explore else R.string.enable_explore
                    ),
                    onClick = {
                        dismiss(); onSetExploreEnabled(!item.enabledExplore)
                    },
                )
            }
        }
    }
}

@Composable
private fun SortMenuItem(
    textRes: Int,
    sort: BookSourceSort,
    state: BookSourceUiState,
    dismiss: () -> Unit,
    onIntent: (BookSourceIntent) -> Unit,
) = RoundDropdownMenuItem(
    text = stringResource(textRes),
    isSelected = state.sort == sort,
    modifier = Modifier.semantics { this.selected = state.sort == sort },
    onClick = { dismiss(); onIntent(BookSourceIntent.SetSort(sort)) },
)

@Composable
private fun BookSourceGroupFilterSheet(
    show: Boolean,
    state: BookSourceUiState,
    onDismissRequest: () -> Unit,
    onSelect: (String?) -> Unit,
) {
    var query by remember(show) { mutableStateOf("") }
    val defaultOptions = listOf(
        stringResource(R.string.all) to null,
        stringResource(R.string.enabled) to BookSourceViewModel.FILTER_ENABLED,
        stringResource(R.string.disabled) to BookSourceViewModel.FILTER_DISABLED,
        stringResource(R.string.need_login) to BookSourceViewModel.FILTER_LOGIN,
        stringResource(R.string.no_group) to BookSourceViewModel.FILTER_NO_GROUP,
        stringResource(R.string.enabled_explore) to BookSourceViewModel.FILTER_ENABLED_EXPLORE,
        stringResource(R.string.disabled_explore) to BookSourceViewModel.FILTER_DISABLED_EXPLORE,
    )
    val otherOptions = state.groups.map { group ->
        group to "${BookSourceViewModel.PREFIX_GROUP}$group"
    }
    val filteredDefaultOptions = remember(defaultOptions, query) {
        if (query.isBlank()) defaultOptions else defaultOptions.filter { (label, _) ->
            label.contains(query, ignoreCase = true)
        }
    }
    val filteredOtherOptions = remember(otherOptions, query) {
        if (query.isBlank()) otherOptions else otherOptions.filter { (label, _) ->
            label.contains(query, ignoreCase = true)
        }
    }

    AppModalBottomSheet(
        show = show,
        onDismissRequest = onDismissRequest,
        title = stringResource(R.string.menu_action_group),
    ) {
        Column(Modifier.fillMaxWidth()) {
            SearchBar(
                query = query,
                onQueryChange = { query = it },
                placeholder = stringResource(R.string.search_placeholder),
                autoFocus = false,
            )
            Spacer(Modifier.height(8.dp))
            LazyVerticalGrid(
                columns = GridCells.Fixed(2),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (filteredDefaultOptions.isNotEmpty()) {
                    item(key = "default-groups-header", span = { GridItemSpan(maxLineSpan) }) {
                        GroupFilterSectionTitle(stringResource(R.string.book_source_default_groups))
                    }
                }
                gridItems(
                    filteredDefaultOptions,
                    key = { (_, value) -> value ?: "@all" }) { (label, value) ->
                    GroupFilterItem(label, value, state.activeFilter, onSelect)
                }
                if (filteredOtherOptions.isNotEmpty()) {
                    item(key = "other-groups-header", span = { GridItemSpan(maxLineSpan) }) {
                        GroupFilterSectionTitle(stringResource(R.string.book_source_other_groups))
                    }
                }
                gridItems(filteredOtherOptions, key = { (_, value) -> value }) { (label, value) ->
                    GroupFilterItem(label, value, state.activeFilter, onSelect)
                }
            }
        }
    }
}

@Composable
private fun GroupFilterSectionTitle(text: String) {
    AppText(
        text = text,
        style = LegadoTheme.typography.labelMedium,
        color = LegadoTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier
            .fillMaxWidth()
            .semantics { heading() }
            .padding(horizontal = 4.dp, vertical = 6.dp),
    )
}

@Composable
private fun GroupFilterItem(
    label: String,
    value: String?,
    activeFilter: String?,
    onSelect: (String?) -> Unit,
) {
    val selected = activeFilter == value
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clip(shape = RoundedCornerShape(12.dp))
            .background(
                color = if (selected) LegadoTheme.colorScheme.primaryContainer
                else LegadoTheme.colorScheme.onSheetContent
            )
            .selectable(
                selected = selected,
                role = Role.RadioButton,
                onClick = { onSelect(value) },
            )
            .padding(horizontal = 12.dp, vertical = 8.dp),
    ) {
        AppText(
            text = label,
            style = LegadoTheme.typography.labelMediumEmphasized,
            color = if (selected) LegadoTheme.colorScheme.onPrimaryContainer
            else LegadoTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
        )
    }
}
