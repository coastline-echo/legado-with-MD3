package io.legado.app.ui.book.source.manage

import android.annotation.SuppressLint
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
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
import io.legado.app.R
import io.legado.app.data.entities.BookSource
import io.legado.app.domain.usecase.BookSourceImportDecision
import io.legado.app.domain.usecase.BookSourceImportItemStatus
import io.legado.app.ui.theme.LegadoTheme
import io.legado.app.ui.theme.LocalAppUiConfiguration
import io.legado.app.ui.widget.components.alert.AppAlertDialog
import io.legado.app.ui.widget.components.button.series.SmallPlainButton
import io.legado.app.ui.widget.components.card.GlassCard
import io.legado.app.ui.widget.components.checkBox.AppCheckbox
import io.legado.app.ui.widget.components.icon.AppIcon
import io.legado.app.ui.widget.components.importComponents.BatchImportJsonEditContent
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
 * - 详情页「编辑」复用完整 `BookSourceEditScreen`（内存草稿模式，不写库）；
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
    onToggleAll: (Boolean) -> Unit,
    onUpdateItem: (Int, BookSource) -> Unit,
    onSetDecision: (Int, BookSourceImportDecision) -> Unit,
    onConfirm: () -> Unit,
    onBlockedClick: (BookSourceImportItemUi) -> Unit,
    configContent: (@Composable () -> Unit)? = null,
    itemTitle: (BookSource) -> String = { it.bookSourceName },
    itemSubtitle: (BookSource) -> String = { it.bookSourceUrl },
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

    var editingIndex by remember { mutableStateOf<Int?>(null) }
    var infoIndex by remember { mutableStateOf<Int?>(null) }
    var showConfig by remember { mutableStateOf(false) }
    var expandedDuplicateGroups by remember { mutableStateOf(emptySet<String>()) }
    val listState = rememberLazyListState()

    val currentSourceKey = (importState as? BookSourceImportUiState.Success)?.source
    LaunchedEffect(show, currentSourceKey) {
        editingIndex = null
        infoIndex = null
        showConfig = false
        expandedDuplicateGroups = emptySet()
        if (show) {
            listState.scrollToItem(0)
        } else {
            cachedState = null
        }
    }

    if (!show && cachedState == null) return
    val currentState = cachedState ?: return

    val editingItem = editingIndex?.let { currentState.items.getOrNull(it) }
    val showConfigPage = showConfig && configContent != null
    // 编辑页在内存草稿上改，返回时一次性回写并重新分析，避免每次按键都触发全量冲突分析。
    var draftSource by remember(editingIndex, currentState.version) { mutableStateOf(editingItem?.data) }
    var draftDirty by remember(editingIndex, currentState.version) { mutableStateOf(false) }
    val applyDraftEdit: () -> Unit = {
        val index = editingIndex
        val updated = draftSource
        val dirty = draftDirty
        editingIndex = null
        if (index != null && updated != null && dirty) {
            onUpdateItem(index, updated)
        }
    }
    val selectedCount = currentState.items.count { it.isSelected && it.isSelectable }
    val selectableItems = currentState.items.filter { it.isSelectable }
    val allSelected = selectableItems.isNotEmpty() && selectableItems.all { item ->
        item.isSelected || item.status == BookSourceImportItemStatus.InternalDuplicate
    }

    val sheetTitle = when {
        editingItem != null -> itemTitle(editingItem.data)
        showConfigPage -> stringResource(R.string.setting)
        selectedCount > 0 -> stringResource(R.string.select_count, selectedCount, currentState.items.size)
        else -> title
    }

    if (editingItem != null || showConfigPage) {
        BackHandler(enabled = true) {
            if (editingItem != null) applyDraftEdit() else showConfig = false
        }
    }

    AppModalBottomSheet(
        show = show,
        onDismissRequest = onDismissRequest,
        modifier = Modifier.heightIn(max = LocalConfiguration.current.screenHeightDp.dp * 0.85f),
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
                SheetAction(
                    onClick = { onToggleAll(!allSelected) },
                    icon = Icons.Default.SelectAll,
                    contentDescription = stringResource(
                        if (allSelected) R.string.deselect_all else R.string.select_all
                    ),
                ),
            ).toImmutableList()
        },
        endSheetAction = if (editingItem == null && !showConfigPage && selectedCount > 0) {
            SheetAction(
                onClick = onConfirm,
                icon = Icons.Default.FileDownload,
                text = stringResource(R.string.import_action),
            )
        } else {
            null
        },
    ) {
        if (editingItem != null) {
            // 与 main 一致的竖排全字段编辑：核心字段置顶并显示中文标签，长 URL / 规则可换行查看。
            BatchImportJsonEditContent(
                data = draftSource ?: editingItem.data,
                version = currentState.version,
                onDataChange = { updated ->
                    draftSource = updated
                    draftDirty = true
                },
                priorityKeys = BookSourceImportCoreFieldKeys,
                fieldLabel = { key ->
                    bookSourceImportFieldLabelRes(key)?.let { stringResource(it) } ?: key
                },
            )
        } else if (showConfigPage) {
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
                onToggleExpandGroup = { key ->
                    expandedDuplicateGroups = if (key in expandedDuplicateGroups) {
                        expandedDuplicateGroups - key
                    } else {
                        expandedDuplicateGroups + key
                    }
                },
                onToggleItem = onToggleItem,
                onNextDecision = { index, item ->
                    val next = nextBookSourceImportDecision(item, item.decision)
                    onSetDecision(index, next)
                },
                onBlockedClick = onBlockedClick,
                onOpenInfo = { index -> infoIndex = index },
                itemTitle = itemTitle,
                itemSubtitle = itemSubtitle,
                itemConflictSubtitle = itemConflictSubtitle,
            )
        }
    }

    val infoItem = infoIndex?.let { currentState.items.getOrNull(it) }
    val infoDialogMaxHeight = LocalConfiguration.current.screenHeightDp.dp * 0.48f
    AppAlertDialog(
        data = infoItem,
        onDismissRequest = { infoIndex = null },
        title = stringResource(R.string.details),
        contentMaxHeight = infoDialogMaxHeight,
        onConfirm = { infoIndex = null },
        dismissText = stringResource(R.string.edit),
        onDismiss = {
            editingIndex = infoIndex
            infoIndex = null
        },
        content = { item ->
            Column(
                modifier = Modifier.fillMaxWidth(),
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
        },
    )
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
    onToggleExpandGroup: (String) -> Unit,
    onToggleItem: (Int) -> Unit,
    onNextDecision: (Int, BookSourceImportItemUi) -> Unit,
    onBlockedClick: (BookSourceImportItemUi) -> Unit,
    onOpenInfo: (Int) -> Unit,
    itemTitle: (BookSource) -> String,
    itemSubtitle: (BookSource) -> String,
    itemConflictSubtitle: @Composable (BookSourceImportItemUi) -> String?,
) {
    val indexedItems = remember(state.items, state.version) {
        state.items.mapIndexed { idx, item -> idx to item }
    }
    val groupsByKey = remember(indexedItems) {
        indexedItems
            .filter { (_, item) -> item.duplicateGroupKey != null }
            .groupBy { (_, item) -> item.duplicateGroupKey!! }
    }
    val renderedEntries = remember(indexedItems, groupsByKey, expandedDuplicateGroups) {
        val emittedGroups = hashSetOf<String>()
        buildList<ImportRenderEntry> {
            indexedItems.forEach { (idx, item) ->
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
                    add(ImportRenderEntry.Row(idx, item))
                }
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .navigationBarsPadding(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        BookSourceImportSummaryBar(items = state.items)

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
                        is ImportRenderEntry.DuplicateGroup -> "dup:${entry.groupKey}"
                        is ImportRenderEntry.Row -> entry.item.entryId
                    }
                },
            ) { entry ->
                when (entry) {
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
                                        entry.members.firstOrNull { (_, m) -> m.isSelected }
                                            ?: entry.members.first()
                                    )
                                }
                                visibleMembers.forEach { (memberIdx, member) ->
                                    BookSourceImportItemRow(
                                        item = member,
                                        title = itemTitle(member.data),
                                        subtitle = itemConflictSubtitle(member) ?: itemSubtitle(member.data),
                                        onToggle = {
                                            if (member.isSelectable) onToggleItem(memberIdx)
                                            else onBlockedClick(member)
                                        },
                                        onNextDecision = { onNextDecision(memberIdx, member) },
                                        onInfoClick = { onOpenInfo(memberIdx) },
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
                                if (entry.item.isSelectable) onToggleItem(entry.index)
                                else onBlockedClick(entry.item)
                            },
                            onNextDecision = { onNextDecision(entry.index, entry.item) },
                            onInfoClick = { onOpenInfo(entry.index) },
                        )
                    }
                }
            }
        }
    }
}

private sealed interface ImportRenderEntry {
    data class DuplicateGroup(
        val groupKey: String,
        val members: List<Pair<Int, BookSourceImportItemUi>>,
        val expanded: Boolean,
    ) : ImportRenderEntry

    data class Row(
        val index: Int,
        val item: BookSourceImportItemUi,
    ) : ImportRenderEntry
}

@Composable
private fun BookSourceImportSummaryBar(
    items: List<BookSourceImportItemUi>,
) {
    val newCount = items.count { it.status == BookSourceImportItemStatus.New }
    val updateCount = items.count { it.status == BookSourceImportItemStatus.Update }
    val conflictCount = items.count {
        it.status == BookSourceImportItemStatus.NormalizedConflict ||
            it.status == BookSourceImportItemStatus.RawSourceKeyConflict ||
            it.status == BookSourceImportItemStatus.HostConflict ||
            it.status == BookSourceImportItemStatus.IncompleteImport ||
            it.status == BookSourceImportItemStatus.IncompleteLocal
    }
    val selectedCount = items.count { it.isSelected && it.isSelectable }
    AppText(
        text = stringResource(
            R.string.book_source_import_preview_summary,
            items.size,
            newCount,
            updateCount,
            conflictCount,
            selectedCount,
        ),
        style = LegadoTheme.typography.labelMedium,
        color = LegadoTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp),
    )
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
