package io.legado.app.ui.book.source.manage

import android.annotation.SuppressLint
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.FileDownload
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.SelectAll
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import io.legado.app.R
import io.legado.app.data.entities.BookSource
import io.legado.app.domain.usecase.BookSourceImportDecision
import io.legado.app.domain.usecase.BookSourceImportItemStatus
import io.legado.app.ui.theme.LegadoTheme
import io.legado.app.ui.theme.LocalAppUiConfiguration
import io.legado.app.ui.widget.components.SearchBar
import io.legado.app.ui.widget.components.alert.AppAlertDialog
import io.legado.app.ui.widget.components.alert.DisableEInkDialogWindowEffects
import io.legado.app.ui.widget.components.button.PrimaryButton
import io.legado.app.ui.widget.components.button.SecondaryButton
import io.legado.app.ui.widget.components.button.ToggleChip
import io.legado.app.ui.widget.components.button.series.SmallPlainButton
import io.legado.app.ui.widget.components.card.GlassCard
import io.legado.app.ui.widget.components.checkBox.AppCheckbox
import io.legado.app.ui.widget.components.icon.AppIcon
import io.legado.app.ui.widget.components.importComponents.BatchImportJsonEditContent
import io.legado.app.ui.widget.components.importComponents.ImportJsonDraft
import io.legado.app.ui.widget.components.modalBottomSheet.AppModalBottomSheet
import io.legado.app.ui.widget.components.modalBottomSheet.SheetAction
import io.legado.app.ui.widget.components.progressIndicator.AppCircularProgressIndicator
import io.legado.app.ui.widget.components.text.AppText
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList

private val ImportWarningLightColor = Color(0xFFB25E00)
private val ImportWarningDarkColor = Color(0xFFFFB74D)

/**
 * 书源专属批量导入预览弹窗：
 * - 独立于通用 `BatchImportDialog`，承载书源冲突分级、本地引用警告与同批次重复容器分组；
 * - 详情页「编辑」使用逐字段 JSON 编辑器（内存草稿模式，不写库）；
 * - 提升 `LazyListState` 保留编辑/设置/详情返回后的滚动位置。
 */
@OptIn(ExperimentalMaterial3Api::class)
@SuppressLint("ConfigurationScreenWidthHeight")
@Composable
fun BookSourceImportSheet(
    importState: BookSourceImportUiState,
    title: String,
    onDismissRequest: () -> Unit,
    onToggleItem: (Int) -> Unit,
    onToggleAll: (Boolean, BookSourceImportStatusFilter, String) -> Unit,
    onEditItem: (Int) -> Unit,
    onDiscardEdit: () -> Unit,
    onUpdateItem: (Int, BookSource) -> Unit,
    onSetDecision: (Int, BookSourceImportDecision) -> Unit,
    onConfirm: () -> Unit,
    onBlockedClick: (BookSourceImportItemUi) -> Unit,
    configContent: (@Composable () -> Unit)? = null,
    itemTitle: (BookSourceImportSnapshot) -> String = { it.bookSourceName },
    itemSubtitle: (BookSourceImportSnapshot) -> String = { it.bookSourceUrl },
    itemConflictSubtitle: @Composable (BookSourceImportItemUi) -> String? = { null },
    itemDetailText: @Composable (BookSourceImportItemUi) -> String? = { null },
) {
    val loadingState = importState as? BookSourceImportUiState.Loading
    AppAlertDialog(
        show = loadingState != null,
        onDismissRequest = onDismissRequest,
        title = title,
        dismissible = true,
        dismissText = stringResource(R.string.cancel),
        onDismiss = onDismissRequest,
        content = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 16.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                AppCircularProgressIndicator()
                AppText(
                    text = stringResource(
                        when (loadingState?.stage ?: BookSourceImportLoadingStage.Parsing) {
                            BookSourceImportLoadingStage.Parsing -> R.string.book_source_import_loading_parsing
                            BookSourceImportLoadingStage.Analyzing -> R.string.book_source_import_loading_analyzing
                        }
                    ),
                    style = LegadoTheme.typography.bodyMedium,
                    color = LegadoTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
    )

    AppAlertDialog(
        data = importState as? BookSourceImportUiState.Error,
        onDismissRequest = onDismissRequest,
        title = stringResource(R.string.error),
        onConfirm = { onDismissRequest() },
        content = { error ->
            AppText(error.msg)
        },
    )

    val show = importState is BookSourceImportUiState.Success
    var cachedState by remember { mutableStateOf<BookSourceImportUiState.Success?>(null) }
    if (importState is BookSourceImportUiState.Success) {
        cachedState = importState
    }

    val currentState = cachedState ?: return
    val session = currentState.sessionId
    var infoIndex by rememberSaveable(session) { mutableStateOf<Int?>(null) }
    var showConfig by rememberSaveable(session) { mutableStateOf(false) }
    var expandedDuplicateGroups by remember(session) { mutableStateOf(emptySet<String>()) }
    var statusFilter by rememberSaveable(session) { mutableStateOf(BookSourceImportStatusFilter.All) }
    var searchQuery by rememberSaveable(session) { mutableStateOf("") }
    val listState = androidx.compose.runtime.key(session) { rememberLazyListState() }
    LaunchedEffect(show) { if (!show) cachedState = null }
    val editor = currentState.editor
    val editingItem = editor?.let { edit -> currentState.items.find { it.originalIndex == edit.originalIndex } }
    val showConfigPage = showConfig && configContent != null
    val draft = editor?.draft
    var showInvalidFields by remember(draft) { mutableStateOf(false) }
    val applyDraftEdit: () -> Unit = {
        when {
            draft != null && draft.errors.isNotEmpty() -> showInvalidFields = true
            draft != null && draft.inputs.isNotEmpty() -> onUpdateItem(editor.originalIndex, draft.value)
            else -> onDiscardEdit()
        }
    }
    val selectedCount = currentState.items.count { it.isSelected && it.isSelectable }
    val density = LocalDensity.current
    val insets = WindowInsets.safeDrawing
    val availableHeight = with(density) {
        (LocalWindowInfo.current.containerSize.height - insets.getTop(this) - insets.getBottom(this))
            .coerceAtLeast(0).toDp()
    }
    val selectableItems = remember(currentState.items, statusFilter, searchQuery) {
        currentState.items.filter {
            it.isSelectable && matchesBookSourceImportFilter(it, statusFilter) &&
                matchesBookSourceImportQuery(it, searchQuery)
        }
    }
    val allSelected = remember(currentState.items, statusFilter, searchQuery) {
        isImportSelectionComplete(currentState.items, statusFilter, searchQuery)
    }

    val sheetTitle = when {
        editingItem != null -> itemTitle(editingItem.data)
        showConfigPage -> stringResource(R.string.setting)
        selectedCount > 0 -> stringResource(R.string.select_count, selectedCount, currentState.items.size)
        else -> title
    }

    val navigateBack: () -> Unit = {
        when {
            editingItem != null -> applyDraftEdit()
            showConfigPage -> showConfig = false
            else -> onDismissRequest()
        }
    }

    AppModalBottomSheet(
        show = show,
        onDismissRequest = navigateBack,
        modifier = Modifier.height(availableHeight * 0.75f),
        title = sheetTitle,
        startSheetAction = when {
            editingItem != null -> SheetAction(
                onClick = applyDraftEdit,
                icon = Icons.AutoMirrored.Filled.ArrowBack,
                contentDescription = stringResource(R.string.back),
            )
            showConfigPage -> SheetAction(
                onClick = { showConfig = false },
                icon = Icons.AutoMirrored.Filled.ArrowBack,
                contentDescription = stringResource(R.string.back),
            )
            else -> null
        },
        startSheetActions = if (editingItem != null || showConfigPage) {
            persistentListOf()
        } else {
            listOfNotNull(
                configContent?.let {
                    SheetAction(
                        onClick = { showConfig = true },
                        icon = Icons.Default.Settings,
                        contentDescription = stringResource(R.string.setting),
                    )
                },
                if (selectableItems.isEmpty()) null else SheetAction(
                    onClick = { onToggleAll(!allSelected, statusFilter, searchQuery) },
                    icon = Icons.Default.SelectAll,
                    contentDescription = stringResource(
                        if (allSelected) R.string.deselect_all else R.string.select_all
                    ),
                ),
            ).toImmutableList()
        },
        endSheetAction = if (editingItem == null && !showConfigPage && selectedCount > 0 && !currentState.reanalyzing && !currentState.saving) {
            SheetAction(
                onClick = onConfirm,
                icon = Icons.Default.FileDownload,
                text = stringResource(R.string.import_action),
            )
        } else {
            null
        },
    ) {
        if (currentState.saving || currentState.reanalyzing) {
            androidx.compose.material3.LinearProgressIndicator(Modifier.fillMaxWidth())
        }
        if (editingItem != null && draft != null) {
            BackHandler(onBack = applyDraftEdit)
            run {
                currentState.inlineError?.let {
                    AppText(text = it, color = LegadoTheme.colorScheme.error)
                }
                BatchImportJsonEditContent(
                    draft = draft,
                    priorityKeys = BookSourceImportCoreFieldKeys,
                    scrollToError = showInvalidFields,
                    fieldLabel = { key ->
                        bookSourceImportFieldLabelRes(key)?.let { stringResource(it) } ?: key
                    },
                )
            }
            if (showInvalidFields) {
                val labels = draft.errors.keys.map { key ->
                    bookSourceImportFieldLabelRes(key)?.let { stringResource(it) } ?: key
                }
                AppAlertDialog(
                    show = true,
                    onDismissRequest = { showInvalidFields = false },
                    title = stringResource(R.string.edit),
                    text = stringResource(R.string.book_source_import_invalid_fields, labels.joinToString()),
                    onConfirm = { showInvalidFields = false },
                    confirmText = stringResource(R.string.back),
                    dismissText = stringResource(R.string.book_source_import_discard_edits),
                    onDismiss = onDiscardEdit,
                )
            }
        } else if (showConfigPage) {
            BackHandler(onBack = navigateBack)
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = LocalConfiguration.current.screenHeightDp.dp * 0.58f)
                    .verticalScroll(rememberScrollState()),
            ) {
                configContent()
            }
        } else {
            BookSourceImportListContent(
                state = currentState,
                listState = listState,
                expandedDuplicateGroups = expandedDuplicateGroups,
                statusFilter = statusFilter,
                onStatusFilterChange = { statusFilter = it },
                searchQuery = searchQuery,
                onSearchQueryChange = { searchQuery = it },
                onToggleExpandGroup = { key ->
                    expandedDuplicateGroups = if (key in expandedDuplicateGroups) {
                        expandedDuplicateGroups - key
                    } else {
                        expandedDuplicateGroups + key
                    }
                },
                onToggleItem = onToggleItem,
                onNextDecision = { item ->
                    val next = nextBookSourceImportDecision(item, item.decision)
                    onSetDecision(item.originalIndex, next)
                },
                onBlockedClick = onBlockedClick,
                onOpenInfo = { index -> infoIndex = index },
                itemTitle = itemTitle,
                itemSubtitle = itemSubtitle,
                itemConflictSubtitle = itemConflictSubtitle,
            )
        }
    }

    val infoItem = infoIndex?.let { id -> currentState.items.find { it.originalIndex == id } }
    if (infoItem == null) return
    val item = infoItem
    val infoTitle = stringResource(R.string.details)
    Dialog(
        onDismissRequest = { infoIndex = null },
        properties = DialogProperties(windowTitle = infoTitle),
    ) {
        DisableEInkDialogWindowEffects()
        GlassCard(
            modifier = Modifier.fillMaxWidth().height(availableHeight * 0.5f),
            containerColor = LegadoTheme.colorScheme.surfaceContainer,
        ) {
            AppText(
                text = infoTitle,
                style = LegadoTheme.typography.titleLarge,
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 12.dp),
            )
            Column(
                modifier = Modifier.fillMaxWidth().weight(1f)
                    .padding(horizontal = 20.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                itemDetailText(item)?.takeIf { it.isNotBlank() }?.let { detail ->
                    AppText(
                        text = detail,
                        style = LegadoTheme.typography.bodyMedium,
                    )
                }
                GlassCard(containerColor = LegadoTheme.colorScheme.onSheetContent) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        AppText(
                            text = itemTitle(item.data),
                            style = LegadoTheme.typography.titleSmall,
                        )
                        AppText(
                            text = itemSubtitle(item.data),
                            style = LegadoTheme.typography.bodySmall,
                            color = LegadoTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth().padding(12.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                SecondaryButton(
                    text = stringResource(R.string.edit),
                    modifier = Modifier.weight(1f),
                    onClick = {
                        onEditItem(item.originalIndex)
                        infoIndex = null
                    },
                )
                PrimaryButton(
                    text = stringResource(R.string.ok),
                    modifier = Modifier.weight(1f),
                    onClick = { infoIndex = null },
                )
            }
        }
    }
}

/** 导入编辑页置顶的核心字段（其余字段保持原始 JSON key 顺序）。 */
private val BookSourceImportCoreFieldKeys = listOf(
    "bookSourceName",
    "bookSourceUrl",
    "bookSourceGroup",
    "searchUrl",
    "exploreUrl",
)

/** 核心字段的中文标签资源；未命中时回退为原始 JSON key。 */
private fun bookSourceImportFieldLabelRes(key: String): Int? = when (key) {
    "bookSourceName" -> R.string.source_name
    "bookSourceUrl" -> R.string.source_url
    "bookSourceGroup" -> R.string.source_group
    "searchUrl" -> R.string.r_search_url
    "exploreUrl" -> R.string.r_find_url
    else -> null
}

@Composable
private fun BookSourceImportListContent(
    state: BookSourceImportUiState.Success,
    listState: LazyListState,
    expandedDuplicateGroups: Set<String>,
    statusFilter: BookSourceImportStatusFilter,
    onStatusFilterChange: (BookSourceImportStatusFilter) -> Unit,
    searchQuery: String,
    onSearchQueryChange: (String) -> Unit,
    onToggleExpandGroup: (String) -> Unit,
    onToggleItem: (Int) -> Unit,
    onNextDecision: (BookSourceImportItemUi) -> Unit,
    onBlockedClick: (BookSourceImportItemUi) -> Unit,
    onOpenInfo: (Int) -> Unit,
    itemTitle: (BookSourceImportSnapshot) -> String,
    itemSubtitle: (BookSourceImportSnapshot) -> String,
    itemConflictSubtitle: @Composable (BookSourceImportItemUi) -> String?,
) {
    // 过滤只裁剪可见下标，回调仍按原始下标回传，避免与 ViewModel 列表错位
    val visibleItems = remember(state.items, state.version, statusFilter, searchQuery) {
        filterBookSourceImportItems(state.items, statusFilter, searchQuery)
    }
    val groupsByKey = remember(visibleItems) {
        visibleItems
            .filter { item -> item.duplicateGroupKey != null }
            .groupBy { item -> item.duplicateGroupKey!! }
    }
    val innerEntries = remember(visibleItems, groupsByKey, expandedDuplicateGroups) {
        val emittedGroups = hashSetOf<String>()
        buildList<ImportRenderEntry> {
            visibleItems.forEach { item ->
                val groupKey = item.duplicateGroupKey
                val groupMembers = groupKey?.let { groupsByKey[it] }.orEmpty()
                if (groupKey != null && groupMembers.size > 1) {
                    if (emittedGroups.add(groupKey)) {
                        add(
                            ImportRenderEntry.DuplicateGroup(
                                groupKey = groupKey,
                                members = groupMembers,
                                expanded = groupKey in expandedDuplicateGroups,
                            )
                        )
                    }
                } else {
                    add(ImportRenderEntry.Row(item))
                }
            }
        }
    }
    // 仅把「相邻且同一地址（忽略标注 fragment）」的条目包一层只读提示分组，不重排、不改状态与决策
    val renderedEntries = remember(innerEntries) {
        buildList<ImportRenderEntry> {
            var index = 0
            while (index < innerEntries.size) {
                val siteKey = innerEntries[index].siteGroupKey
                if (siteKey == null) {
                    add(innerEntries[index])
                    index++
                    continue
                }
                var end = index + 1
                while (end < innerEntries.size && innerEntries[end].siteGroupKey == siteKey) end++
                if (end - index > 1) {
                    add(ImportRenderEntry.SiteGroup(siteKey, innerEntries.subList(index, end).toList()))
                } else {
                    add(innerEntries[index])
                }
                index = end
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .navigationBarsPadding(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        BookSourceImportFilterBar(
            allItems = state.items,
            statusFilter = statusFilter,
            onStatusFilterChange = onStatusFilterChange,
            searchQuery = searchQuery,
            onSearchQueryChange = onSearchQueryChange,
        )

        state.inlineError?.takeIf { it.isNotBlank() }?.let { err ->
            GlassCard(containerColor = LegadoTheme.colorScheme.errorContainer) {
                AppText(
                    text = err,
                    style = LegadoTheme.typography.bodySmall,
                    color = LegadoTheme.colorScheme.onErrorContainer,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                )
            }
        }

        if (renderedEntries.isEmpty()) {
            AppText(
                text = stringResource(R.string.book_source_import_filter_empty),
                style = LegadoTheme.typography.bodyMedium,
                color = LegadoTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 24.dp),
            )
        }

        LazyColumn(
            state = listState,
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = LocalConfiguration.current.screenHeightDp.dp * 0.56f),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            items(
                items = renderedEntries,
                key = { entry ->
                    when (entry) {
                        is ImportRenderEntry.SiteGroup -> "site:${entry.firstMemberId}"
                        is ImportRenderEntry.DuplicateGroup -> "dup:${entry.groupKey}"
                        is ImportRenderEntry.Row -> entry.item.entryId
                    }
                },
            ) { entry ->
                ImportRenderEntryContent(
                    entry = entry,
                    onToggleExpandGroup = onToggleExpandGroup,
                    onToggleItem = onToggleItem,
                    onNextDecision = onNextDecision,
                    onBlockedClick = onBlockedClick,
                    onOpenInfo = onOpenInfo,
                    itemTitle = itemTitle,
                    itemSubtitle = itemSubtitle,
                    itemConflictSubtitle = itemConflictSubtitle,
                )
            }
        }
    }
}

@Composable
private fun ImportRenderEntryContent(
    entry: ImportRenderEntry,
    onToggleExpandGroup: (String) -> Unit,
    onToggleItem: (Int) -> Unit,
    onNextDecision: (BookSourceImportItemUi) -> Unit,
    onBlockedClick: (BookSourceImportItemUi) -> Unit,
    onOpenInfo: (Int) -> Unit,
    itemTitle: (BookSourceImportSnapshot) -> String,
    itemSubtitle: (BookSourceImportSnapshot) -> String,
    itemConflictSubtitle: @Composable (BookSourceImportItemUi) -> String?,
) {
    when (entry) {
        is ImportRenderEntry.SiteGroup -> {
            // 只读提示分组：同一地址、仅标注 fragment 不同；不提供整组操作，避免误删不同主键的书源
            GlassCard(
                modifier = Modifier.fillMaxWidth(),
                containerColor = LegadoTheme.colorScheme.surfaceContainerHigh,
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    AppText(
                        text = stringResource(
                            R.string.book_source_import_site_group,
                            entry.itemCount,
                        ),
                        style = LegadoTheme.typography.labelMedium,
                        color = LegadoTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    entry.entries.forEach { inner ->
                        ImportRenderEntryContent(
                            entry = inner,
                            onToggleExpandGroup = onToggleExpandGroup,
                            onToggleItem = onToggleItem,
                            onNextDecision = onNextDecision,
                            onBlockedClick = onBlockedClick,
                            onOpenInfo = onOpenInfo,
                            itemTitle = itemTitle,
                            itemSubtitle = itemSubtitle,
                            itemConflictSubtitle = itemConflictSubtitle,
                        )
                    }
                }
            }
        }

        is ImportRenderEntry.DuplicateGroup -> {
            // 将同批次重复标题与组内条目包裹在同一个外层分组卡片中，与独立书源明确区分边界
            GlassCard(
                modifier = Modifier.fillMaxWidth(),
                containerColor = LegadoTheme.colorScheme.surfaceContainerHigh,
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    DuplicateGroupHeaderRow(
                        count = entry.members.size,
                        expanded = entry.expanded,
                        onToggle = { onToggleExpandGroup(entry.groupKey) },
                    )
                    val visibleMembers = if (entry.expanded) {
                        entry.members
                    } else {
                        listOf(
                            entry.members.firstOrNull { m -> m.isSelected }
                                ?: entry.members.first()
                        )
                    }
                    visibleMembers.forEach { member ->
                        BookSourceImportItemRow(
                            item = member,
                            title = itemTitle(member.data),
                            subtitle = itemConflictSubtitle(member) ?: itemSubtitle(member.data),
                            onToggle = {
                                if (member.isSelectable) onToggleItem(member.originalIndex)
                                else onBlockedClick(member)
                            },
                            onNextDecision = { onNextDecision(member) },
                            onInfoClick = { onOpenInfo(member.originalIndex) },
                        )
                    }
                }
            }
        }

        is ImportRenderEntry.Row -> {
            BookSourceImportItemRow(
                item = entry.item,
                title = itemTitle(entry.item.data),
                subtitle = itemConflictSubtitle(entry.item) ?: itemSubtitle(entry.item.data),
                onToggle = {
                    if (entry.item.isSelectable) onToggleItem(entry.item.originalIndex)
                    else onBlockedClick(entry.item)
                },
                onNextDecision = { onNextDecision(entry.item) },
                onInfoClick = { onOpenInfo(entry.item.originalIndex) },
            )
        }
    }
}

private sealed interface ImportRenderEntry {
    /** 相邻且同一地址（忽略标注 fragment）的只读提示分组。 */
    data class SiteGroup(
        val siteKey: String,
        val entries: List<ImportRenderEntry>,
    ) : ImportRenderEntry {
        val itemCount: Int
            get() = entries.sumOf { entry ->
                when (entry) {
                    is SiteGroup -> entry.itemCount
                    is DuplicateGroup -> entry.members.size
                    is Row -> 1
                }
            }
    }

    data class DuplicateGroup(
        val groupKey: String,
        val members: List<BookSourceImportItemUi>,
        val expanded: Boolean,
    ) : ImportRenderEntry

    data class Row(
        val item: BookSourceImportItemUi,
    ) : ImportRenderEntry
}

private val ImportRenderEntry.firstMemberId: String
    get() = when (this) {
        is ImportRenderEntry.SiteGroup -> entries.first().firstMemberId
        is ImportRenderEntry.DuplicateGroup -> members.first().entryId
        is ImportRenderEntry.Row -> item.entryId
    }

private val ImportRenderEntry.siteGroupKey: String?
    get() = when (this) {
        is ImportRenderEntry.SiteGroup -> null
        is ImportRenderEntry.DuplicateGroup -> members.firstOrNull()?.siteGroupKey
        is ImportRenderEntry.Row -> item.siteGroupKey
    }

@Composable
private fun BookSourceImportFilterBar(
    allItems: List<BookSourceImportItemUi>,
    statusFilter: BookSourceImportStatusFilter,
    onStatusFilterChange: (BookSourceImportStatusFilter) -> Unit,
    searchQuery: String,
    onSearchQueryChange: (String) -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        // 状态筛选 Chip：点哪个分类就只看哪类，筛选不改动勾选与决策
        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            items(BookSourceImportStatusFilter.entries, key = { it.name }) { filter ->
                ToggleChip(
                    label = "${bookSourceImportFilterLabel(filter)} ${countBookSourceImportFilter(allItems, filter)}",
                    selected = statusFilter == filter,
                    onToggle = { onStatusFilterChange(filter) },
                )
            }
        }
        SearchBar(
            query = searchQuery,
            onQueryChange = onSearchQueryChange,
            onClear = { onSearchQueryChange("") },
            placeholder = stringResource(R.string.book_source_import_search_hint),
            autoFocus = false,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

/** 筛选 Chip 的分类文案；冲突与无效使用聚合标签，其余复用既有状态文案。 */
@Composable
private fun bookSourceImportFilterLabel(filter: BookSourceImportStatusFilter): String = when (filter) {
    BookSourceImportStatusFilter.All -> stringResource(R.string.all)
    BookSourceImportStatusFilter.New -> stringResource(R.string.import_status_new)
    BookSourceImportStatusFilter.Update -> stringResource(R.string.import_status_update)
    BookSourceImportStatusFilter.Conflict -> stringResource(R.string.book_source_import_filter_conflict)
    BookSourceImportStatusFilter.InternalDuplicate ->
        stringResource(R.string.import_status_internal_duplicate)
    BookSourceImportStatusFilter.Invalid -> stringResource(R.string.book_source_import_filter_invalid)
}

@Composable
private fun DuplicateGroupHeaderRow(
    count: Int,
    expanded: Boolean,
    onToggle: () -> Unit,
) {
    val toggleLabel = stringResource(
        if (expanded) R.string.collapse else R.string.expand
    )
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .minimumInteractiveComponentSize()
            .clickable(onClick = onToggle)
            .padding(horizontal = 4.dp, vertical = 2.dp)
            .semantics {
                contentDescription = "$toggleLabel ($count)"
            },
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        AppText(
            text = stringResource(R.string.import_detail_duplicate_peers, count),
            style = LegadoTheme.typography.labelMedium,
            color = LegadoTheme.colorScheme.primary,
        )
        AppIcon(
            imageVector = if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
            contentDescription = null,
        )
    }
}

@Composable
private fun BookSourceImportItemRow(
    item: BookSourceImportItemUi,
    title: String,
    subtitle: String,
    onToggle: () -> Unit,
    onNextDecision: () -> Unit,
    onInfoClick: () -> Unit,
) {
    val statusLabel = importStatusLabel(item.status)
    val decisionLabel = if (item.isSelectable) {
        when (item.decision) {
            BookSourceImportDecision.KeepLocal -> stringResource(R.string.import_decision_keep_local)
            BookSourceImportDecision.UseImport -> stringResource(R.string.import_decision_use_import)
            BookSourceImportDecision.KeepBoth -> stringResource(R.string.import_decision_keep_both)
            BookSourceImportDecision.Skip -> stringResource(R.string.import_decision_skip)
        }
    } else {
        null
    }
    val isEInkTheme = LocalAppUiConfiguration.current.isEInkTheme
    val warningColor = when {
        isEInkTheme -> LegadoTheme.colorScheme.onSurface
        LegadoTheme.isDark -> ImportWarningDarkColor
        else -> ImportWarningLightColor
    }
    val statusColor = when (item.status) {
        BookSourceImportItemStatus.New -> LegadoTheme.colorScheme.primary
        BookSourceImportItemStatus.Update,
        BookSourceImportItemStatus.IncompleteLocal -> LegadoTheme.colorScheme.tertiary
        BookSourceImportItemStatus.NormalizedConflict,
        BookSourceImportItemStatus.RawSourceKeyConflict,
        BookSourceImportItemStatus.HostConflict,
        BookSourceImportItemStatus.IncompleteImport -> warningColor
        BookSourceImportItemStatus.InvalidUrl,
        BookSourceImportItemStatus.InvalidPattern,
        BookSourceImportItemStatus.MissingSourceKey -> LegadoTheme.colorScheme.error
        BookSourceImportItemStatus.Existing,
        BookSourceImportItemStatus.InternalDuplicate -> LegadoTheme.colorScheme.onSurfaceVariant
    }

    GlassCard(
        modifier = Modifier.fillMaxWidth(),
        containerColor = LegadoTheme.colorScheme.onSheetContent,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(
                    role = if (item.isSelectable) Role.Checkbox else Role.Button,
                    onClick = onToggle,
                )
                .semantics {
                    if (item.isSelectable) {
                        toggleableState = ToggleableState(item.isSelected)
                    }
                    stateDescription = statusLabel
                }
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            AppCheckbox(
                checked = item.isSelected,
                enabled = item.isSelectable,
                onCheckedChange = null,
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    AppText(
                        text = title.ifBlank { subtitle },
                        style = LegadoTheme.typography.titleSmall,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    AppText(
                        text = statusLabel,
                        style = LegadoTheme.typography.labelSmall,
                        color = statusColor,
                    )
                }
                AppText(
                    text = subtitle,
                    style = LegadoTheme.typography.bodySmall,
                    color = LegadoTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (decisionLabel != null) {
                SmallPlainButton(
                    text = decisionLabel,
                    onClick = onNextDecision,
                )
            }
            SmallPlainButton(
                onClick = onInfoClick,
                icon = Icons.Default.Info,
                contentDescription = stringResource(R.string.details),
            )
        }
    }
}

@Composable
private fun importStatusLabel(status: BookSourceImportItemStatus): String = when (status) {
    BookSourceImportItemStatus.New -> stringResource(R.string.import_status_new)
    BookSourceImportItemStatus.Update -> stringResource(R.string.import_status_update)
    BookSourceImportItemStatus.Existing -> stringResource(R.string.import_status_existing)
    BookSourceImportItemStatus.RawSourceKeyConflict -> stringResource(R.string.import_status_raw_source_key_conflict)
    BookSourceImportItemStatus.NormalizedConflict -> stringResource(R.string.import_status_normalized_conflict)
    BookSourceImportItemStatus.HostConflict -> stringResource(R.string.import_status_host_conflict)
    BookSourceImportItemStatus.InternalDuplicate -> stringResource(R.string.import_status_internal_duplicate)
    BookSourceImportItemStatus.InvalidUrl -> stringResource(R.string.import_status_invalid_url)
    BookSourceImportItemStatus.InvalidPattern -> stringResource(R.string.import_status_invalid_pattern)
    BookSourceImportItemStatus.MissingSourceKey -> stringResource(R.string.import_status_missing_source_key)
    BookSourceImportItemStatus.IncompleteImport -> stringResource(R.string.import_status_incomplete_import)
    BookSourceImportItemStatus.IncompleteLocal -> stringResource(R.string.import_status_incomplete_local)
}
