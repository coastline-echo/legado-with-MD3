package io.legado.app.ui.widget.components.importComponents

import android.annotation.SuppressLint
import androidx.activity.compose.BackHandler
import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.FileDownload
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.SelectAll
import androidx.compose.material3.AssistChip
import androidx.compose.material3.AssistChipDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.text.selection.SelectionContainer
import com.google.gson.JsonElement
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive
import io.legado.app.R
import io.legado.app.ui.theme.LegadoTheme
import io.legado.app.ui.widget.components.AppTextField
import io.legado.app.ui.widget.components.alert.AppAlertDialog
import io.legado.app.ui.widget.components.button.series.MediumTonalButton
import io.legado.app.ui.widget.components.button.series.SmallPlainButton
import io.legado.app.ui.widget.components.card.GlassCard
import io.legado.app.ui.widget.components.card.SelectionItemCard
import io.legado.app.ui.widget.components.modalBottomSheet.AppModalBottomSheet
import io.legado.app.ui.widget.components.lazylist.FastScrollLazyColumn
import io.legado.app.ui.widget.components.progressIndicator.AppCircularProgressIndicator
import io.legado.app.ui.widget.components.settingItem.SwitchSettingItem
import io.legado.app.ui.widget.components.text.AppText
import io.legado.app.utils.GSON
import kotlinx.coroutines.flow.collect

@Composable
fun SourceInputDialog(
    show: Boolean,
    title: String = stringResource(R.string.import_network_title),
    hint: String = stringResource(R.string.import_source_input_hint),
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
                            AssistChip(
                                onClick = { text = history },
                                label = { AppText(history, maxLines = 1) }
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
/** 批量导入预览弹窗：渲染选择、冲突决策、重复组和详情编辑。 */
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
    topBarActions: @Composable RowScope.() -> Unit = {},
    itemTitle: (data: T) -> String,
    itemSubtitle: (data: T) -> String? = { null },
    itemConflictSubtitle: @Composable (item: ImportItemWrapper<T>) -> String? = { itemSubtitle(it.data) },
    itemDetailText: @Composable (item: ImportItemWrapper<T>) -> String? = itemConflictSubtitle,
    onSetItemDecision: ((index: Int, decision: ImportDecision) -> Unit)? = null,
    onNextItemDecision: (item: ImportItemWrapper<T>, decision: ImportDecision?) -> ImportDecision = { item, decision ->
        when (decision) {
            ImportDecision.KeepLocal -> ImportDecision.UseImport
            ImportDecision.UseImport -> if (item.canKeepBoth) ImportDecision.KeepBoth else ImportDecision.Skip
            ImportDecision.KeepBoth -> ImportDecision.Skip
            ImportDecision.Skip, null -> ImportDecision.KeepLocal
        }
    },
    itemDecisionLabel: @Composable (item: ImportItemWrapper<T>, decision: ImportDecision?) -> String? = { _, _ -> null },
    itemDecisionEnabled: (item: ImportItemWrapper<T>) -> Boolean = { true },
    itemCanKeepBoth: (item: ImportItemWrapper<T>) -> Boolean = { true },
    itemCanSelect: (item: ImportItemWrapper<T>) -> Boolean = { true },
    onItemBlockedClick: (item: ImportItemWrapper<T>) -> Unit = {},
    showLoadingState: Boolean = true,
) {
    val loadingState = importState as? BaseImportUiState.Loading
    if (showLoadingState) {
        // 通用导入保留原有的加载弹窗；书源页面通过 showLoadingState=false 单独关闭加载弹窗。
        AppAlertDialog(
            data = loadingState,
            onDismissRequest = onDismissRequest,
            title = stringResource(R.string.loading),
            content = {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 16.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    AppCircularProgressIndicator()
                    loadingState?.let { state ->
                        val progress = state.stage?.takeIf { it.isNotBlank() }?.let { stage ->
                            if (state.total > 0) "$stage ${state.current} / ${state.total}" else stage
                        }
                        progress?.let { AppText(it, modifier = Modifier.padding(top = 56.dp)) }
                    }
                }
            },
        )
    }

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
    val selectedCount = currentState.items.count { it.isSelected }
    val totalCount = currentState.items.size
    val selectableItems = currentState.items.filter(itemCanSelect)
    // 文件内重复候选会在“全选”时自动收敛为推荐主项，因此不应阻止再次点击“全不选”。
    val allSelected = selectableItems.isNotEmpty() && selectableItems.all {
        it.isSelected || it.status == ImportStatus.InternalDuplicate
    }
    val sheetTitle = when {
        isEditing -> itemTitle(editingItem.data)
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
        onDismissRequest = { if (isEditing) editingIndex = null else onDismissRequest() },
        sheetGesturesEnabled = !isEditing,
        modifier = Modifier.heightIn(max = LocalConfiguration.current.screenHeightDp.dp * 0.8f),
        title = sheetTitle,
        startAction = if (isEditing) {
            {
                MediumTonalButton(
                    onClick = { editingIndex = null },
                    icon = Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = stringResource(R.string.back)
                )
            }
        } else {
            {
                Row(
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    topBarActions()
                    MediumTonalButton(
                        onClick = { onToggleAll(!allSelected) },
                        icon = Icons.Default.SelectAll,
                        contentDescription = stringResource(if (allSelected) R.string.deselect_all else R.string.select_all)
                    )
                }
            }
        },
        endAction = if (!isEditing && selectedCount > 0) {
            {
                MediumTonalButton(
                    onClick = {
                        val selectedData = currentState.items.filter { it.isSelected }.map { it.data }
                        onConfirm(selectedData)
                    },
                    icon = Icons.Default.FileDownload,
                    text = stringResource(R.string.import_action)
                )
            }
        } else {
            null
        }
    ) {
        // 放在底部弹窗内容内，优先于弹窗自身处理系统/预测返回。
        BackHandler {
            if (isEditing) editingIndex = null else onDismissRequest()
        }
        PredictiveBackHandler { progress ->
            progress.collect { }
            if (isEditing) editingIndex = null else onDismissRequest()
        }
        if (isEditing) {
            BatchImportJsonEditContent(
                data = editingItem.data,
                version = currentState.version
            ) { data ->
                editingIndex?.let { onUpdateItem(it, data) }
            }
        } else {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = LocalConfiguration.current.screenHeightDp.dp * 0.58f)
            ) {
                val expandLabel = stringResource(R.string.expand)
                val collapseLabel = stringResource(R.string.collapse)
                FastScrollLazyColumn(
                    state = listState,
                    contentPadding = PaddingValues(vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    val groupedItems = currentState.items.groupBy { it.duplicateGroupKey ?: "__single_${it.originalIndex}" }
                    groupedItems.forEach { (groupKey, groupItems) ->
                        val isDuplicateGroup = groupItems.size > 1
                        val expanded = groupKey in expandedDuplicateGroups
                        val visibleItems = if (isDuplicateGroup && !expanded) {
                            val selected = groupItems.firstOrNull { it.isSelected }
                            listOf(selected ?: groupItems.firstOrNull { it.status != ImportStatus.InternalDuplicate } ?: groupItems.first())
                        } else groupItems
                        if (isDuplicateGroup) {
                            val groupStatus = groupItems.firstOrNull { it.status != ImportStatus.InternalDuplicate }?.status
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
                                        val index = currentState.items.indexOfFirst {
                            it.originalIndex == itemWrapper.originalIndex
                        }
                                        val canSelect = itemCanSelect(itemWrapper)
                                        ImportItemRow(
                            title = itemTitle(itemWrapper.data),
                            subtitle = itemConflictSubtitle(itemWrapper),
                            isSelected = itemWrapper.isSelected,
                            status = itemWrapper.status,
                            onClick = {
                                if (canSelect) onToggleItem(index) else onItemBlockedClick(itemWrapper)
                            },
                            onInfoClick = {
                                onItemInfoClick(index)
                                infoIndex = index
                            },
                            decision = itemWrapper.decision,
                            decisionLabel = itemDecisionLabel(itemWrapper, itemWrapper.decision),
                            decisionEnabled = itemDecisionEnabled(itemWrapper),
                            canKeepBoth = itemCanKeepBoth(itemWrapper),
                            onDecisionClick = onSetItemDecision?.let { callback ->
                                { _ -> callback(index, onNextItemDecision(itemWrapper, itemWrapper.decision)) }
                            },
                            isSelectable = canSelect,
                            isDuplicateCandidate = isDuplicateGroup && itemWrapper.status == ImportStatus.InternalDuplicate,
                                        )
                                    }
                                }
                            }
                        } else visibleItems.forEach { itemWrapper ->
                        item(key = "row:${itemWrapper.originalIndex}") {
                            val index = currentState.items.indexOfFirst { it.originalIndex == itemWrapper.originalIndex }
                            val canSelect = itemCanSelect(itemWrapper)
                            ImportItemRow(
                                title = itemTitle(itemWrapper.data),
                                subtitle = itemConflictSubtitle(itemWrapper),
                                isSelected = itemWrapper.isSelected,
                                status = itemWrapper.status,
                                onClick = { if (canSelect) onToggleItem(index) else onItemBlockedClick(itemWrapper) },
                                onInfoClick = { onItemInfoClick(index); infoIndex = index },
                                decision = itemWrapper.decision,
                                decisionLabel = itemDecisionLabel(itemWrapper, itemWrapper.decision),
                                decisionEnabled = itemDecisionEnabled(itemWrapper),
                                canKeepBoth = itemCanKeepBoth(itemWrapper),
                                onDecisionClick = onSetItemDecision?.let { callback ->
                                    { _ -> callback(index, onNextItemDecision(itemWrapper, itemWrapper.decision)) }
                                },
                                isSelectable = canSelect,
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

    AppAlertDialog(
        show = infoItem != null,
        onDismissRequest = { infoIndex = null },
        title = infoItem?.let { itemTitle(it.data) },
        contentScrollable = false,
        content = {
            val detailLines = infoItem?.let { itemDetailText(it).orEmpty().lines() }.orEmpty()
            val detailListState = rememberLazyListState()
            LaunchedEffect(infoIndex) { detailListState.scrollToItem(0) }
            SelectionContainer {
                FastScrollLazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(LocalConfiguration.current.screenHeightDp.dp * 0.2f),
                    state = detailListState,
                    contentPadding = PaddingValues(vertical = 4.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    itemsIndexed(
                        detailLines,
                        key = { index, _ -> index },
                    ) { _, line ->
                        AppText(line)
                    }
                }
            }
        },
        confirmText = stringResource(R.string.edit),
        onConfirm = {
            editingIndex = infoIndex
            infoIndex = null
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
    decision: ImportDecision? = null,
    decisionLabel: String? = null,
    onDecisionClick: ((ImportDecision) -> Unit)? = null,
    canKeepBoth: Boolean = true,
    isSelectable: Boolean = true,
    isDuplicateCandidate: Boolean = false,
    decisionEnabled: Boolean = true,
) {
    SelectionItemCard(
        title = title,
        titleMaxLines = 2,
        subtitle = subtitle,
        isSelected = isSelected,
        inSelectionMode = isSelectable,
        modifier = if (isDuplicateCandidate) Modifier.padding(start = 16.dp) else Modifier,
        onToggleSelection = onClick,
        trailingAction = {
            ImportStatusChip(status = status, onClick = onInfoClick)

            if (decisionLabel != null && isSelectable) {
                SmallPlainButton(
                    onClick = {
                        val next = when (decision) {
                            // 冲突项优先在“使用导入”和“保留本地”之间切换；
                            // 允许并存时再进入“两者保留”，最后才是跳过。
                            ImportDecision.KeepLocal -> ImportDecision.UseImport
                            ImportDecision.UseImport -> ImportDecision.KeepLocal
                            ImportDecision.KeepBoth -> ImportDecision.Skip
                            ImportDecision.Skip, null -> if (canKeepBoth) ImportDecision.KeepBoth else ImportDecision.KeepLocal
                        }
                        onDecisionClick?.invoke(next)
                    },
                    text = decisionLabel,
                    enabled = decisionEnabled && onDecisionClick != null &&
                        status != ImportStatus.InvalidUrl &&
                        status != ImportStatus.InvalidPattern &&
                        status != ImportStatus.MissingSourceKey &&
                        status != ImportStatus.InternalDuplicate,
                    contentDescription = decisionLabel,
                )
            }

            SmallPlainButton(
                onClick = onInfoClick,
                icon = Icons.Default.Info,
                contentDescription = stringResource(R.string.details)
            )
        }
    )
}

@Composable
internal fun ImportStatusChip(
    status: ImportStatus,
    onClick: () -> Unit,
) {
    val tone = status.tone()
    val labelColor = when (tone) {
        ImportStatusTone.Primary ->
            LegadoTheme.colorScheme.primary
        ImportStatusTone.Warning ->
            LegadoTheme.colorScheme.tertiary
        ImportStatusTone.Info ->
            LegadoTheme.colorScheme.secondary
        ImportStatusTone.Muted ->
            LegadoTheme.colorScheme.outline
        ImportStatusTone.Secondary ->
            LegadoTheme.colorScheme.onSurfaceVariant
        ImportStatusTone.Error ->
            LegadoTheme.colorScheme.error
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
