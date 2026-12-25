package io.legado.app.ui.widget.components.importComponents

import android.annotation.SuppressLint
import androidx.activity.compose.BackHandler
import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.FileDownload
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.SelectAll
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.google.gson.JsonElement
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive
import io.legado.app.R
import io.legado.app.domain.usecase.BookSourceImportDecision
import io.legado.app.ui.theme.LegadoTheme
import io.legado.app.ui.widget.components.AppTextField
import io.legado.app.ui.widget.components.alert.AppAlertDialog
import io.legado.app.ui.widget.components.button.ActionChip
import io.legado.app.ui.widget.components.button.series.SmallPlainButton
import io.legado.app.ui.widget.components.card.GlassCard
import io.legado.app.ui.widget.components.card.SelectionItemCard
import io.legado.app.ui.widget.components.modalBottomSheet.AppModalBottomSheet
import io.legado.app.ui.widget.components.modalBottomSheet.SheetAction
import io.legado.app.ui.widget.components.progressIndicator.AppCircularProgressIndicator
import io.legado.app.ui.widget.components.settingItem.SwitchSettingItem
import io.legado.app.ui.widget.components.text.AppText
import io.legado.app.utils.GSON
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.CancellationException

@Composable
fun SourceInputDialog(
    show: Boolean,
    title: String = "网络导入",
    hint: String = "请输入 URL 或 JSON",
    initialValue: String = "",
    historyValues: List<String> = emptyList(),
    onDismissRequest: () -> Unit,
    onConfirm: (String) -> Unit
) {
    var text by remember(show) { mutableStateOf(initialValue) }

    AppAlertDialog(
        show = show,
        onDismissRequest = onDismissRequest,
        title = title,
        content = {
            Column {
                AppTextField(
                    value = text,
                    onValueChange = { text = it },
                    backgroundColor = LegadoTheme.colorScheme.onSheetContent,
                    label = hint,
                    modifier = Modifier.fillMaxWidth(),
                    maxLines = 5
                )

                if (historyValues.isNotEmpty()) {
                    Spacer(modifier = Modifier.height(8.dp))
                    AppText(stringResource(R.string.history_label), style = LegadoTheme.typography.labelSmall)
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        items(historyValues) { history ->
                            ActionChip(
                                label = history,
                                onClick = { text = history },
                            )
                        }
                    }
                }
            }
        },
        confirmText = stringResource(android.R.string.ok),
        onConfirm = {
            // 拦截空输入，非空才执行回调
            if (text.isNotBlank()) onConfirm(text)
        },
        dismissText = stringResource(android.R.string.cancel),
        onDismiss = onDismissRequest
    )
}

//TODO: 动画
@SuppressLint("ConfigurationScreenWidthHeight")
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun <T> BatchImportDialog(
    title: String,
    importState: BaseImportUiState<T>,
    onDismissRequest: () -> Unit,
    onConfirm: (List<T>) -> Unit,
    onToggleItem: (index: Int) -> Unit,
    onToggleAll: (isSelected: Boolean) -> Unit,
    onItemInfoClick: (index: Int) -> Unit = {},
    onUpdateItem: (index: Int, data: T) -> Unit = { _, _ -> },
    onEditItem: ((index: Int) -> Unit)? = null,
    /**
     * 可选的配置页内容。非 null 时顶栏出现「配置 ↔ 列表」切换按钮，配置页隐藏全选与导入按钮；
     * 列表页保持原有行为。用于把「多选开关」这类需要常驻可见、可连续切换的项从下拉菜单里拿出来，
     * 避免为了少数页面给命令菜单扩展「动作后保持展开」语义。
     */
    configContent: (@Composable () -> Unit)? = null,
    itemTitle: (data: T) -> String,
    itemSubtitle: (data: T) -> String? = { null },
    itemConflictSubtitle: (@Composable (ImportItemWrapper<T>) -> String?)? = null,
    itemDetailText: (@Composable (ImportItemWrapper<T>) -> String?)? = null,
    itemDecisionLabel: (@Composable (ImportItemWrapper<T>, BookSourceImportDecision?) -> String?)? = null,
    onNextItemDecision: ((ImportItemWrapper<T>, BookSourceImportDecision?) -> BookSourceImportDecision)? = null,
    onSetItemDecision: ((index: Int, decision: BookSourceImportDecision) -> Unit)? = null,
    itemDecisionEnabled: (ImportItemWrapper<T>) -> Boolean = { true },
    onItemBlockedClick: ((ImportItemWrapper<T>) -> Unit)? = null,
    groupInternalDuplicates: Boolean = false,
) {
    AppAlertDialog(
        data = importState as? BaseImportUiState.Loading,
        onDismissRequest = onDismissRequest,
        title = stringResource(R.string.loading),
        content = {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 16.dp),
                contentAlignment = Alignment.Center
            ) {
                AppCircularProgressIndicator()
            }
        }
    )

    AppAlertDialog(
        data = importState as? BaseImportUiState.Error,
        onDismissRequest = onDismissRequest,
        title = stringResource(R.string.error),
        onConfirm = { onDismissRequest() },
        content = { error ->
            AppText(error.msg)
        }
    )

    val show = importState is BaseImportUiState.Success<T>

    var cachedState by remember { mutableStateOf<BaseImportUiState.Success<T>?>(null) }
    if (importState is BaseImportUiState.Success<T>) {
        cachedState = importState
    }

    if (!show && cachedState == null) return

    val currentState = cachedState!!
    val listState = rememberLazyListState()
    LaunchedEffect(currentState.source) { listState.scrollToItem(0) }
    var editingIndex by remember(currentState.source) { mutableStateOf<Int?>(null) }
    var infoIndex by remember(currentState.source) { mutableStateOf<Int?>(null) }
    var expandedDuplicateGroups by remember(currentState.source) { mutableStateOf<Set<String>>(emptySet()) }
    val editingItem = editingIndex?.let { currentState.items.getOrNull(it) }
    val infoItem = infoIndex?.let { currentState.items.getOrNull(it) }
    val isEditing = editingItem != null
    val config = configContent
    var showConfig by remember(currentState.source) { mutableStateOf(false) }
    val showConfigPage = showConfig && config != null && !isEditing
    val selectedCount = currentState.items.count { it.isSelected }
    val totalCount = currentState.items.size
    val selectableItems = currentState.items.filter { it.isSelectable }
    // 文件内重复候选会在全选时自动收敛为推荐主项，因此不阻断再次点击全不选。
    val allSelected = selectableItems.isNotEmpty() && selectableItems.all {
        it.isSelected || it.status == ImportStatus.InternalDuplicate
    }
    val sheetTitle = when {
        isEditing -> itemTitle(editingItem.data)
        showConfigPage -> stringResource(R.string.setting)
        selectedCount > 0 -> {
            stringResource(
                R.string.select_count,
                selectedCount,
                totalCount
            )
        }

        else -> title
    }

    AppModalBottomSheet(
        show = show,
        onDismissRequest = {
            when {
                isEditing -> editingIndex = null
                showConfigPage -> showConfig = false
                else -> onDismissRequest()
            }
        },
        modifier = Modifier.heightIn(max = LocalConfiguration.current.screenHeightDp.dp * 0.8f),
        title = sheetTitle,
        startSheetAction = if (isEditing) {
            SheetAction(
                onClick = { editingIndex = null },
                icon = Icons.AutoMirrored.Filled.ArrowBack,
                contentDescription = stringResource(R.string.back),
            )
        } else if (showConfigPage) {
            SheetAction(
                onClick = { showConfig = false },
                icon = Icons.AutoMirrored.Filled.ArrowBack,
                contentDescription = stringResource(R.string.back),
            )
        } else {
            null
        },
        startSheetActions = if (isEditing || showConfigPage) {
            persistentListOf()
        } else {
            listOfNotNull(
                config?.let {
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
        endSheetAction = if (!isEditing && !showConfigPage && selectedCount > 0) {
            SheetAction(
                onClick = {
                    val selectedData = currentState.items.filter { it.isSelected }.map { it.data }
                    onConfirm(selectedData)
                },
                icon = Icons.Default.FileDownload,
                text = stringResource(R.string.import_action),
            )
        } else {
            null
        }
    ) {
        if (isEditing || showConfigPage) {
            // 优先在弹窗内部拦截系统返回与预测返回手势，逐级退回列表页。
            BackHandler(enabled = true) {
                if (isEditing) editingIndex = null else showConfig = false
            }
            PredictiveBackHandler(enabled = true) { progress ->
                try {
                    progress.collect { }
                    if (isEditing) editingIndex = null else showConfig = false
                } catch (e: CancellationException) {
                    throw e
                }
            }
        }
        if (isEditing) {
            BatchImportJsonEditContent(
                data = editingItem.data,
                version = currentState.version
            ) { data ->
                editingIndex?.let { onUpdateItem(it, data) }
            }
        } else if (showConfigPage) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = LocalConfiguration.current.screenHeightDp.dp * 0.58f)
                    .verticalScroll(rememberScrollState()),
            ) {
                config()
            }
        } else {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = LocalConfiguration.current.screenHeightDp.dp * 0.58f)
            ) {
                val expandLabel = stringResource(R.string.expand)
                val collapseLabel = stringResource(R.string.collapse)
                val indexByEntryId = remember(currentState.items) {
                    currentState.items.withIndex().associate { (idx, item) -> item.entryId to idx }
                }
                LazyColumn(
                    state = listState,
                    contentPadding = PaddingValues(vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    if (groupInternalDuplicates) {
                        val groupedItems = currentState.items.groupBy {
                            it.duplicateGroupKey ?: "__single_${it.entryId}"
                        }
                        groupedItems.forEach { (groupKey, groupItems) ->
                            val isDuplicateGroup = groupItems.size > 1
                            val expanded = groupKey in expandedDuplicateGroups
                            val visibleItems = if (isDuplicateGroup && !expanded) {
                                val selected = groupItems.firstOrNull { it.isSelected }
                                listOf(
                                    selected
                                        ?: groupItems.firstOrNull { it.status != ImportStatus.InternalDuplicate }
                                        ?: groupItems.first()
                                )
                            } else {
                                groupItems
                            }
                            if (isDuplicateGroup) {
                                val groupStatus = groupItems
                                    .firstOrNull { it.status != ImportStatus.InternalDuplicate }
                                    ?.status
                                    ?: ImportStatus.InternalDuplicate
                                item(key = "duplicate-group:$groupKey") {
                                    Column(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .background(LegadoTheme.colorScheme.surfaceContainer)
                                            .padding(8.dp),
                                        verticalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .background(LegadoTheme.colorScheme.surfaceContainerHigh)
                                                .padding(horizontal = 12.dp, vertical = 4.dp),
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                            verticalAlignment = Alignment.CenterVertically,
                                        ) {
                                            Row(verticalAlignment = Alignment.CenterVertically) {
                                                ImportStatusChip(status = groupStatus, onClick = {})
                                                AppText(text = "  (${groupItems.size})")
                                            }
                                            SmallPlainButton(
                                                text = if (expanded) collapseLabel else expandLabel,
                                                onClick = {
                                                    expandedDuplicateGroups = if (expanded) {
                                                        expandedDuplicateGroups - groupKey
                                                    } else {
                                                        expandedDuplicateGroups + groupKey
                                                    }
                                                },
                                            )
                                        }
                                        visibleItems.forEach { itemWrapper ->
                                            val realIndex = indexByEntryId[itemWrapper.entryId] ?: return@forEach
                                            ImportItemRow(
                                                title = itemTitle(itemWrapper.data),
                                                subtitle = itemConflictSubtitle?.invoke(itemWrapper)
                                                    ?: itemSubtitle(itemWrapper.data),
                                                isSelected = itemWrapper.isSelected,
                                                status = itemWrapper.status,
                                                onClick = {
                                                    if (itemWrapper.isSelectable) {
                                                        onToggleItem(realIndex)
                                                    } else {
                                                        onItemBlockedClick?.invoke(itemWrapper)
                                                    }
                                                },
                                                onInfoClick = {
                                                    onItemInfoClick(realIndex)
                                                    when {
                                                        itemDetailText != null -> infoIndex = realIndex
                                                        onEditItem == null -> editingIndex = realIndex
                                                        else -> onEditItem(realIndex)
                                                    }
                                                },
                                                editAction = onEditItem != null,
                                                decisionLabel = itemDecisionLabel?.invoke(itemWrapper, itemWrapper.decision),
                                                decisionEnabled = itemDecisionEnabled(itemWrapper),
                                                onDecisionClick = onSetItemDecision?.let { callback ->
                                                    {
                                                        val next = onNextItemDecision?.invoke(
                                                            itemWrapper,
                                                            itemWrapper.decision,
                                                        ) ?: BookSourceImportDecision.Skip
                                                        callback(realIndex, next)
                                                    }
                                                },
                                                isSelectable = itemWrapper.isSelectable,
                                                isDuplicateCandidate = itemWrapper.status == ImportStatus.InternalDuplicate,
                                            )
                                        }
                                    }
                                }
                            } else {
                                visibleItems.forEach { itemWrapper ->
                                    item(key = itemWrapper.entryId) {
                                        val realIndex = indexByEntryId[itemWrapper.entryId] ?: return@item
                                        ImportItemRow(
                                            title = itemTitle(itemWrapper.data),
                                            subtitle = itemConflictSubtitle?.invoke(itemWrapper)
                                                ?: itemSubtitle(itemWrapper.data),
                                            isSelected = itemWrapper.isSelected,
                                            status = itemWrapper.status,
                                            onClick = {
                                                if (itemWrapper.isSelectable) {
                                                    onToggleItem(realIndex)
                                                } else {
                                                    onItemBlockedClick?.invoke(itemWrapper)
                                                }
                                            },
                                            onInfoClick = {
                                                onItemInfoClick(realIndex)
                                                when {
                                                    itemDetailText != null -> infoIndex = realIndex
                                                    onEditItem == null -> editingIndex = realIndex
                                                    else -> onEditItem(realIndex)
                                                }
                                            },
                                            editAction = onEditItem != null,
                                            decisionLabel = itemDecisionLabel?.invoke(itemWrapper, itemWrapper.decision),
                                            decisionEnabled = itemDecisionEnabled(itemWrapper),
                                            onDecisionClick = onSetItemDecision?.let { callback ->
                                                {
                                                    val next = onNextItemDecision?.invoke(
                                                        itemWrapper,
                                                        itemWrapper.decision,
                                                    ) ?: BookSourceImportDecision.Skip
                                                    callback(realIndex, next)
                                                }
                                            },
                                            isSelectable = itemWrapper.isSelectable,
                                        )
                                    }
                                }
                            }
                        }
                    } else {
                        itemsIndexed(
                            currentState.items,
                            key = { _, item -> item.entryId }
                        ) { index, itemWrapper ->
                            ImportItemRow(
                                title = itemTitle(itemWrapper.data),
                                subtitle = itemConflictSubtitle?.invoke(itemWrapper)
                                    ?: itemSubtitle(itemWrapper.data),
                                isSelected = itemWrapper.isSelected,
                                status = itemWrapper.status,
                                onClick = {
                                    if (itemWrapper.isSelectable) {
                                        onToggleItem(index)
                                    } else {
                                        onItemBlockedClick?.invoke(itemWrapper)
                                    }
                                },
                                onInfoClick = {
                                    onItemInfoClick(index)
                                    when {
                                        itemDetailText != null -> infoIndex = index
                                        onEditItem == null -> editingIndex = index
                                        else -> onEditItem(index)
                                    }
                                },
                                editAction = onEditItem != null,
                                decisionLabel = itemDecisionLabel?.invoke(itemWrapper, itemWrapper.decision),
                                decisionEnabled = itemDecisionEnabled(itemWrapper),
                                onDecisionClick = onSetItemDecision?.let { callback ->
                                    {
                                        val next = onNextItemDecision?.invoke(
                                            itemWrapper,
                                            itemWrapper.decision,
                                        ) ?: BookSourceImportDecision.Skip
                                        callback(index, next)
                                    }
                                },
                                isSelectable = itemWrapper.isSelectable,
                            )
                        }
                    }
                }
            }
        }

        Spacer(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .height(8.dp)
        )
    }

    if (itemDetailText != null) {
        AppAlertDialog(
            show = infoItem != null,
            onDismissRequest = { infoIndex = null },
            title = infoItem?.let { itemTitle(it.data) },
            content = {
                val detail = infoItem?.let { itemDetailText(it).orEmpty() }.orEmpty()
                SelectionContainer {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = LocalConfiguration.current.screenHeightDp.dp * 0.4f)
                            .verticalScroll(rememberScrollState()),
                    ) {
                        AppText(detail)
                    }
                }
            },
            confirmText = stringResource(R.string.edit),
            onConfirm = {
                val targetIndex = infoIndex
                infoIndex = null
                if (targetIndex != null) {
                    if (onEditItem == null) editingIndex = targetIndex else onEditItem(targetIndex)
                }
            },
            dismissText = stringResource(android.R.string.cancel),
            onDismiss = { infoIndex = null },
        )
    }
}

@SuppressLint("ConfigurationScreenWidthHeight")
@Composable
private fun <T> BatchImportJsonEditContent(
    data: T,
    version: Int,
    onDataChange: (T) -> Unit
) {
    val jsonObject = remember(version) { data.toImportJsonObject() }

    if (jsonObject == null) {
        AppText(stringResource(R.string.edit_not_supported))
        return
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(max = LocalConfiguration.current.screenHeightDp.dp * 0.58f),
        contentPadding = PaddingValues(vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        items(
            items = jsonObject.entrySet().toList(),
            key = { it.key }
        ) { entry ->
            BatchImportJsonField(
                name = entry.key,
                value = entry.value,
                onValueChange = { value ->
                    val updatedJsonObject = data.toImportJsonObject() ?: return@BatchImportJsonField
                    updatedJsonObject.add(entry.key, value)
                    updatedJsonObject.toImportDataLike(data)?.let(onDataChange)
                }
            )
        }
    }
}

@Composable
private fun BatchImportJsonField(
    name: String,
    value: JsonElement,
    onValueChange: (JsonElement) -> Unit
) {
    val primitive = value.takeIf { it.isJsonPrimitive }?.asJsonPrimitive
    if (primitive?.isBoolean == true) {
        GlassCard(
            containerColor = LegadoTheme.colorScheme.onSheetContent
        ) {
            SwitchSettingItem(
                title = name,
                checked = primitive.asBoolean,
                onCheckedChange = { onValueChange(JsonPrimitive(it)) }
            )
        }

        return
    }

    val isJsonText = value.isJsonObject || value.isJsonArray
    val initialText = value.toImportEditText()
    var text by remember(name, initialText) { mutableStateOf(initialText) }

    AppTextField(
        value = text,
        onValueChange = { newText ->
            text = newText
            newText.toImportJsonElement(value)?.let(onValueChange)
        },
        label = name,
        modifier = Modifier.fillMaxWidth(),
        singleLine = !isJsonText,
        maxLines = if (isJsonText) 8 else 1
    )
}

@Composable
fun ImportItemRow(
    title: String,
    subtitle: String? = null,
    isSelected: Boolean,
    status: ImportStatus,
    onClick: () -> Unit,
    onInfoClick: () -> Unit,
    editAction: Boolean = false,
    decisionLabel: String? = null,
    decisionEnabled: Boolean = true,
    onDecisionClick: (() -> Unit)? = null,
    isSelectable: Boolean = true,
    isDuplicateCandidate: Boolean = false,
) {
    SelectionItemCard(
        title = title,
        subtitle = subtitle,
        isSelected = isSelected,
        inSelectionMode = isSelectable,
        modifier = if (isDuplicateCandidate) Modifier.padding(start = 16.dp) else Modifier,
        onToggleSelection = onClick,
        containerColor = LegadoTheme.colorScheme.onSheetContent,
        trailingAction = {
            ImportStatusChip(status = status, onClick = onInfoClick)

            if (decisionLabel != null && isSelectable && onDecisionClick != null) {
                SmallPlainButton(
                    onClick = onDecisionClick,
                    text = decisionLabel,
                    enabled = decisionEnabled,
                    contentDescription = decisionLabel,
                )
            }

            SmallPlainButton(
                onClick = onInfoClick,
                icon = if (editAction) Icons.Default.Edit else Icons.Default.Info,
                contentDescription = stringResource(if (editAction) R.string.edit else R.string.details)
            )
        }
    )
}

@Composable
internal fun ImportStatusChip(
    status: ImportStatus,
    onClick: () -> Unit,
) {
    val labelColor = when (status) {
        ImportStatus.New -> LegadoTheme.colorScheme.primary
        ImportStatus.Update,
        ImportStatus.InternalDuplicate -> LegadoTheme.colorScheme.tertiary
        ImportStatus.NormalizedConflict -> LegadoTheme.colorScheme.secondary
        ImportStatus.HostConflict,
        ImportStatus.IncompleteImport,
        ImportStatus.IncompleteLocal -> LegadoTheme.colorScheme.onSurfaceVariant
        ImportStatus.Error,
        ImportStatus.RawSourceKeyConflict,
        ImportStatus.InvalidUrl,
        ImportStatus.InvalidPattern,
        ImportStatus.MissingSourceKey -> LegadoTheme.colorScheme.error
        ImportStatus.Existing -> LegadoTheme.colorScheme.outline
    }
    SmallPlainButton(
        onClick = onClick,
        text = status.labelText(),
        contentDescription = status.labelText(),
        contentColor = labelColor,
    )
}

@Composable
internal fun ImportStatus.labelText(): String = stringResource(
    when (this) {
        ImportStatus.New -> R.string.import_status_new
        ImportStatus.Update -> R.string.import_status_update
        ImportStatus.Existing -> R.string.import_status_existing
        ImportStatus.Error -> R.string.import_status_error
        ImportStatus.RawSourceKeyConflict -> R.string.import_status_raw_source_key_conflict
        ImportStatus.NormalizedConflict -> R.string.import_status_normalized_conflict
        ImportStatus.HostConflict -> R.string.import_status_host_conflict
        ImportStatus.InternalDuplicate -> R.string.import_status_internal_duplicate
        ImportStatus.InvalidUrl -> R.string.import_status_invalid_url
        ImportStatus.InvalidPattern -> R.string.import_status_invalid_pattern
        ImportStatus.MissingSourceKey -> R.string.import_status_missing_source_key
        ImportStatus.IncompleteImport -> R.string.import_status_incomplete_import
        ImportStatus.IncompleteLocal -> R.string.import_status_incomplete_local
    }
)

private fun Any?.toImportJsonObject(): JsonObject? {
    return GSON.toJsonTree(this).takeIf { it.isJsonObject }?.asJsonObject
}

@Suppress("UNCHECKED_CAST")
private fun <T> JsonObject.toImportDataLike(data: T): T? {
    val clazz = data?.let { it::class.java } ?: return null
    return runCatching { GSON.fromJson(this, clazz) as T }.getOrNull()
}

private fun JsonElement.toImportEditText(): String {
    return when {
        this is JsonNull || isJsonNull -> ""
        isJsonObject || isJsonArray -> GSON.toJson(this)
        isJsonPrimitive -> asJsonPrimitive.asString
        else -> toString()
    }
}

private fun String.toImportJsonElement(oldValue: JsonElement): JsonElement? {
    val text = trim()
    if (oldValue.isJsonNull) {
        return if (text.isEmpty()) JsonNull.INSTANCE else JsonPrimitive(this)
    }

    if (oldValue.isJsonObject || oldValue.isJsonArray) {
        if (text.isEmpty()) return JsonNull.INSTANCE
        return runCatching { JsonParser.parseString(this) }.getOrNull()
    }

    if (!oldValue.isJsonPrimitive) return JsonPrimitive(this)

    val primitive = oldValue.asJsonPrimitive
    return when {
        primitive.isNumber -> {
            if (text.isEmpty()) {
                JsonNull.INSTANCE
            } else {
                text.toLongOrNull()?.let { JsonPrimitive(it) }
                    ?: text.toDoubleOrNull()?.let { JsonPrimitive(it) }
            }
        }

        else -> JsonPrimitive(this)
    }
}
