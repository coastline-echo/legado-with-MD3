package io.legado.app.feature.booksource.delete

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.selection.selectable
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.LocalDensity
import io.legado.app.domain.usecase.CredentialMigrationDecision
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.legado.app.R
import io.legado.app.domain.usecase.CookieMigrationDecision
import io.legado.app.ui.theme.LegadoTheme
import io.legado.app.ui.widget.components.SearchBar
import io.legado.app.ui.widget.components.alert.AppAlertDialog
import io.legado.app.ui.widget.components.button.PrimaryButton
import io.legado.app.ui.widget.components.button.SecondaryButton
import io.legado.app.ui.widget.components.card.GlassCard
import io.legado.app.ui.widget.components.checkBox.CheckboxItem
import io.legado.app.ui.widget.components.icon.AppIcon
import io.legado.app.ui.widget.components.lazylist.FastScrollLazyColumn
import io.legado.app.ui.widget.components.menu.AppChoiceDropdown
import io.legado.app.ui.widget.components.menu.AppChoiceOption
import io.legado.app.ui.widget.components.modalBottomSheet.AppModalBottomSheet
import io.legado.app.ui.widget.components.modalBottomSheet.SheetAction
import io.legado.app.ui.widget.components.progressIndicator.AppCircularProgressIndicator
import io.legado.app.ui.widget.components.progressIndicator.AppLinearProgressIndicator
import io.legado.app.ui.widget.components.text.AppText
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList

private sealed interface DeleteTargetPickerRequest {
    data object ForAll : DeleteTargetPickerRequest
    data class ForBook(val match: BookSourceBookMatchUi) : DeleteTargetPickerRequest
    data class ForSource(val sourceUrl: String, val sourceName: String) : DeleteTargetPickerRequest
}

/**
 * 去重页删除影响预览与结果弹窗：
 * - 无关联数据时提供轻量直接确认弹窗；
 * - 有关联书籍/Cookie/变量缓存时使用底部表单 + `FastScrollLazyColumn`（带滚动条）+
 *   无关联书源只读核验面板 + 底部固定操作栏 + 可搜索虚拟化目标选择器。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BookSourceDeleteImpactDialog(
    state: BookSourceDeletePreviewState?,
    onMatchBooks: () -> Unit,
    onCancelMatching: () -> Unit,
    onSelectBookTarget: (String, String) -> Unit,
    onSetCredentials: (CredentialMigrationDecision) -> Unit,
    onDismissRequest: () -> Unit,
    onSelectTarget: (sourceUrl: String, targetUrl: String) -> Unit,
    onSelectTargetForAll: (targetUrl: String) -> Unit,
    onCookieDecisionChange: (CookieMigrationDecision) -> Unit,
    onOverwriteConflictsChange: (Boolean) -> Unit,
    onDeleteUnknownCacheChange: (Boolean) -> Unit = {},
    onConfirmDirectDelete: () -> Unit,
    onConfirmMigrateAndDelete: () -> Unit,
    onRetryFailedDeletes: (() -> Unit)? = null,
    onDismissOutcomes: () -> Unit,
) {
    val windowHeight = with(LocalDensity.current) { LocalWindowInfo.current.containerSize.height.toDp() }
    val maxDialogHeight = windowHeight * 0.48f
    val maxSheetHeight = windowHeight * 0.85f

    // 结果弹窗与预览互斥；执行期间不可关闭，全部跑完后由调用方决定何时清空 state
    if (state != null && state.outcomes.isNotEmpty()) {
        val hasFailed = state.outcomes.any { !it.deleted }
        val namesByUrl = remember(state.items) { state.items.associate { it.sourceUrl to it.sourceName } }
        val deleted = state.outcomes.count { it.deleted }
        val failed = state.outcomes.filterNot { it.deleted }.mapTo(hashSetOf()) { it.sourceUrl }
        val rematch = state.targetsBySource.isNotEmpty() &&
            state.items.any { it.referencedBookCount > 0 && it.sourceUrl in failed }
        AppAlertDialog(
            show = true,
            onDismissRequest = onDismissOutcomes,
            title = stringResource(R.string.governance_result, deleted, state.outcomes.size - deleted),
            contentMaxHeight = maxDialogHeight,
            fixedContentHeight = state.outcomes.size > 6,
            content = {
                if (state.outcomes.size > 6) {
                    FastScrollLazyColumn(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        items(state.outcomes, key = { it.sourceUrl }) { outcome ->
                            DeleteOutcomeCard(outcome = outcome, namesByUrl = namesByUrl)
                        }
                    }
                } else {
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        state.outcomes.forEach { outcome ->
                            DeleteOutcomeCard(outcome = outcome, namesByUrl = namesByUrl)
                        }
                    }
                }
            },
            confirmText = stringResource(R.string.ok),
            onConfirm = onDismissOutcomes,
            dismissText = stringResource(if (rematch) R.string.governance_rematch else R.string.retry),
            onDismiss = if (hasFailed && onRetryFailedDeletes != null) onRetryFailedDeletes else null,
        )
    }

    // 轻量弹窗：分析中 → 零影响确认 → 执行期进度共用同一个弹窗就地切换，避免「关一个弹一个」；
    // 只有分析出关联数据时才切换到下方底部表单（有风险场景才付这一次容器切换的代价）。
    val lightweightState = state?.takeIf { it.outcomes.isEmpty() && (it.loading || !it.requiresMigration) }
    if (lightweightState != null) {
        val loading = lightweightState.loading
        val executing = lightweightState.executing
        val contentSlot: (@Composable () -> Unit)? = when {
            loading -> {
                {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(vertical = 12.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        AppCircularProgressIndicator()
                        AppText(stringResource(R.string.book_source_delete_preview_loading))
                    }
                }
            }
            executing && lightweightState.hasProgress -> {
                {
                    AppLinearProgressIndicator(
                        modifier = Modifier.fillMaxWidth(),
                        progress = lightweightState.progressFraction,
                    )
                }
            }
            else -> null
        }
        AppAlertDialog(
            show = true,
            onDismissRequest = onDismissRequest,
            title = stringResource(
                if (loading) R.string.book_source_delete_preview_title else R.string.delete
            ),
            text = when {
                loading -> null
                executing && lightweightState.hasProgress -> stringResource(
                    R.string.book_source_delete_progress,
                    lightweightState.progressCurrent,
                    lightweightState.progressTotal,
                    lightweightState.progressSourceName,
                )
                executing -> stringResource(R.string.book_source_delete_executing)
                else -> stringResource(
                    R.string.book_source_delete_confirm_count,
                    lightweightState.sourceUrls.size,
                )
            },
            content = contentSlot,
            // 分析中与执行中都不允许点遮罩/按返回关闭；分析中仍保留取消按钮，执行期连取消也不给
            dismissible = !loading && !executing,
            confirmText = stringResource(R.string.ok),
            confirmEnabled = !loading && !executing,
            onConfirm = onConfirmDirectDelete,
            dismissText = stringResource(R.string.cancel),
            onDismiss = if (executing) null else onDismissRequest,
        )
    }

    // 有关联数据时使用底部表单：用 nullable data 重载，保证 state 变为 null 或进入结果态时
    // 先播退场动画再卸载，避免 Mochi / Miuix / COUI 面板残留在宿主窗口上吞掉触摸。
    val sheetState = state?.takeIf { !it.loading && it.outcomes.isEmpty() && it.requiresMigration }
    var showUnimpactedViewer by rememberSaveable(sheetState?.sourceUrls) { mutableStateOf(false) }
    var targetPickerRequest by remember(sheetState?.sourceUrls) {
        mutableStateOf<DeleteTargetPickerRequest?>(null)
    }

    val unimpactedItems = remember(sheetState?.items) {
        sheetState?.items?.filterNot { it.hasImpact }.orEmpty().toImmutableList()
    }
    val viewing = showUnimpactedViewer && sheetState?.executing == false && unimpactedItems.size > 1
    val previewListState = rememberLazyListState()
    val closeViewer = { showUnimpactedViewer = false }
    AppModalBottomSheet(
        data = sheetState,
        onDismissRequest = {
            if (viewing) closeViewer() else if (sheetState?.executing != true) onDismissRequest()
        },
        modifier = Modifier.heightIn(max = maxSheetHeight),
        title = if (viewing) {
            stringResource(R.string.book_source_delete_unimpacted_sheet_title, unimpactedItems.size)
        } else {
            stringResource(R.string.book_source_delete_preview_title)
        },
        startSheetAction = if (viewing) SheetAction(
            icon = Icons.AutoMirrored.Filled.ArrowBack,
            contentDescription = stringResource(R.string.back),
            onClick = closeViewer,
        ) else null,
    ) { sheet ->
        if (viewing) {
            BackHandler(onBack = closeViewer)
            UnimpactedViewerContent(items = unimpactedItems, maxSheetHeight = maxSheetHeight)
        } else {
            DeleteImpactSheetContent(
                state = sheet,
                onMatchBooks = onMatchBooks,
                onCancelMatching = onCancelMatching,
                onSetCredentials = onSetCredentials,
                listState = previewListState,
                maxSheetHeight = maxSheetHeight,
                onOpenUnimpactedViewer = { showUnimpactedViewer = true },
                onPickTarget = { targetPickerRequest = it },
                onCookieDecisionChange = onCookieDecisionChange,
                onOverwriteConflictsChange = onOverwriteConflictsChange,
                onDeleteUnknownCacheChange = onDeleteUnknownCacheChange,
                onConfirmDirectDelete = onConfirmDirectDelete,
                onConfirmMigrateAndDelete = onConfirmMigrateAndDelete,
                onDismissRequest = onDismissRequest,
            )
        }
    }

    val pickerState = sheetState
    val pickerRequest = targetPickerRequest
    if (pickerState != null && pickerRequest != null) {
        val impactedItems = pickerState.items.filter { it.hasImpact }
        val selectedUrl = when (pickerRequest) {
            DeleteTargetPickerRequest.ForAll -> impactedItems
                .map { pickerState.targetsBySource[it.sourceUrl] }
                .distinct()
                .singleOrNull()

            is DeleteTargetPickerRequest.ForBook -> pickerRequest.match.targetUrl
            is DeleteTargetPickerRequest.ForSource ->
                pickerState.targetsBySource[pickerRequest.sourceUrl]
        }
        val pickerTitle = when (pickerRequest) {
            DeleteTargetPickerRequest.ForAll -> stringResource(R.string.book_source_delete_target_all_label)
            is DeleteTargetPickerRequest.ForBook -> pickerRequest.match.name
            is DeleteTargetPickerRequest.ForSource -> pickerRequest.sourceName
        }
        DeleteTargetPickerDialog(
            title = pickerTitle,
            options = pickerState.targetOptions,
            selectedUrl = selectedUrl,
            onDismissRequest = { targetPickerRequest = null },
            onSelect = { targetUrl ->
                when (pickerRequest) {
                    DeleteTargetPickerRequest.ForAll -> onSelectTargetForAll(targetUrl)
                    is DeleteTargetPickerRequest.ForBook -> onSelectBookTarget(pickerRequest.match.bookUrl, targetUrl)
                    is DeleteTargetPickerRequest.ForSource ->
                        onSelectTarget(pickerRequest.sourceUrl, targetUrl)
                }
                targetPickerRequest = null
            },
        )
    }
}

@Composable
private fun DeleteImpactSheetContent(
    listState: LazyListState,
    state: BookSourceDeletePreviewState,
    onMatchBooks: () -> Unit,
    onCancelMatching: () -> Unit,
    onSetCredentials: (CredentialMigrationDecision) -> Unit,
    maxSheetHeight: Dp,
    onOpenUnimpactedViewer: () -> Unit,
    onPickTarget: (DeleteTargetPickerRequest) -> Unit,
    onCookieDecisionChange: (CookieMigrationDecision) -> Unit,
    onOverwriteConflictsChange: (Boolean) -> Unit,
    onDeleteUnknownCacheChange: (Boolean) -> Unit,
    onConfirmDirectDelete: () -> Unit,
    onConfirmMigrateAndDelete: () -> Unit,
    onDismissRequest: () -> Unit,
) {
    val namesByTarget = remember(state.targetOptions) {
        state.targetOptions.associate { it.sourceUrl to it.sourceName }
    }
    val impactedItems = remember(state.items) { state.items.filter { it.hasImpact } }
    val unimpactedCount = state.items.size - impactedItems.size
    val bySource = remember(state.matches) { state.matches.groupBy { it.sourceUrl } }
    var expandedSource by rememberSaveable(state.sourceUrls) { mutableStateOf<String?>(null) }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(max = maxSheetHeight * 0.88f)
            .navigationBarsPadding(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (state.executing || state.matching) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    AppCircularProgressIndicator()
                    AppText(
                        text = if (state.hasProgress) {
                            stringResource(
                                if (state.matching) R.string.governance_match_progress else R.string.book_source_delete_progress,
                                state.progressCurrent,
                                state.progressTotal,
                                state.progressSourceName,
                            )
                        } else {
                            stringResource(if (state.matching) R.string.governance_matching else R.string.book_source_delete_executing)
                        },
                        style = LegadoTheme.typography.bodyMedium,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (state.hasProgress) {
                    AppLinearProgressIndicator(
                        modifier = Modifier.fillMaxWidth(),
                        progress = state.progressFraction,
                    )
                }
            }
            if (state.matching) {
                SecondaryButton(
                    text = stringResource(R.string.cancel),
                    onClick = onCancelMatching,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            return@Column
        }
        // 中部虚拟化可滚动区（带侧边快速滚动条）
        FastScrollLazyColumn(
            state = listState,
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f, fill = false),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            item(key = "overview") {
                // 顶部风险总览与统一目标选择器
                Column(
                    modifier = Modifier
                        .fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    AppText(
                        text = stringResource(
                            R.string.book_source_delete_overview_summary,
                            state.items.size,
                            impactedItems.size,
                        ),
                        style = LegadoTheme.typography.bodySmall,
                        color = LegadoTheme.colorScheme.onSurfaceVariant,
                    )
                    AppText(
                        text = stringResource(R.string.governance_direct_hint),
                        style = LegadoTheme.typography.bodySmall,
                    )
                    if (unimpactedCount > 1) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .minimumInteractiveComponentSize()
                                .clickable(enabled = !state.executing, role = Role.Button) { onOpenUnimpactedViewer() }
                                .padding(vertical = 4.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            AppText(
                                text = stringResource(
                                    R.string.book_source_delete_unimpacted_entry,
                                    unimpactedCount,
                                ),
                                style = LegadoTheme.typography.bodySmall,
                                color = if (state.executing) {
                                    LegadoTheme.colorScheme.onSurfaceVariant
                                } else {
                                    LegadoTheme.colorScheme.primary
                                },
                            )
                            AppIcon(
                                imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                                contentDescription = null,
                            )
                        }
                    }

                    if (state.targetOptions.isNotEmpty() && impactedItems.any { it.referencedBookCount > 0 }) {
                        SecondaryButton(
                            text = stringResource(R.string.governance_match),
                            onClick = onMatchBooks,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        AppText(
                            text = stringResource(R.string.governance_match_hint),
                            style = LegadoTheme.typography.bodySmall,
                        )
                    }
                    if (state.targetOptions.isEmpty()) {
                        AppText(
                            text = stringResource(R.string.book_source_delete_no_target_hint),
                            style = LegadoTheme.typography.bodySmall,
                            color = LegadoTheme.colorScheme.onSurfaceVariant,
                        )
                    } else if (impactedItems.size > 1) {
                        val commonTarget = impactedItems
                            .map { state.targetsBySource[it.sourceUrl] }
                            .distinct()
                            .singleOrNull()
                        val allLabel = commonTarget?.let { namesByTarget[it] ?: it }
                            ?: stringResource(R.string.book_source_delete_target_unselected)
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            AppText(
                                text = stringResource(R.string.book_source_delete_target_all_label),
                                style = LegadoTheme.typography.labelLarge,
                            )
                            AppText(
                                text = allLabel,
                                style = LegadoTheme.typography.labelMedium,
                                color = LegadoTheme.colorScheme.primary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier
                                    .minimumInteractiveComponentSize()
                                    .clickable(enabled = !state.executing) {
                                        onPickTarget(DeleteTargetPickerRequest.ForAll)
                                    }
                                    .padding(horizontal = 8.dp, vertical = 6.dp),
                            )
                        }
                    }
                }

            }
            if (unimpactedCount == 1) {
                item(key = "single-unimpacted") {
                    val source = state.items.first { !it.hasImpact }
                    GlassCard(containerColor = LegadoTheme.colorScheme.onSheetContent) {
                        Column(
                            modifier = Modifier.fillMaxWidth().padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            AppText(
                                text = stringResource(R.string.book_source_delete_unimpacted_sheet_title, 1),
                                style = LegadoTheme.typography.labelMedium,
                                color = LegadoTheme.colorScheme.onSurfaceVariant,
                            )
                            AppText(text = source.sourceName, style = LegadoTheme.typography.bodyMedium)
                            AppText(
                                text = source.sourceUrl,
                                style = LegadoTheme.typography.bodySmall,
                                color = LegadoTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
            impactedItems.forEach { item ->
                val books = bySource[item.sourceUrl].orEmpty()
                item(key = "impact:${item.sourceUrl}") {
                    DeleteImpactItemCard(
                        item = item,
                        targetLabel = state.targetsBySource[item.sourceUrl]
                            ?.let { namesByTarget[it] ?: it }
                            ?: stringResource(R.string.book_source_delete_target_unselected),
                        hasTargets = state.targetOptions.isNotEmpty(),
                        executing = state.executing,
                        onPickTarget = {
                            onPickTarget(
                                DeleteTargetPickerRequest.ForSource(
                                    sourceUrl = item.sourceUrl,
                                    sourceName = item.sourceName,
                                )
                            )
                        },
                    )
                    if (books.isNotEmpty()) {
                        val action = if (expandedSource == item.sourceUrl) R.string.governance_hide_books else R.string.governance_show_books
                        AppText(
                            text = stringResource(action, books.count { it.targetUrl != null }, books.size),
                            modifier = Modifier.fillMaxWidth().clickable(role = Role.Button) {
                                expandedSource = item.sourceUrl.takeUnless { it == expandedSource }
                            }.padding(12.dp),
                            color = LegadoTheme.colorScheme.primary,
                        )
                    }
                }
                if (expandedSource == item.sourceUrl) {
                    items(books, key = { "book:${it.bookUrl}" }) { book ->
                        val target = book.targetUrl
                        val label = when {
                            target == null -> stringResource(R.string.governance_unmatched)
                            book.verified -> stringResource(R.string.governance_verified)
                            else -> stringResource(R.string.governance_manual)
                        }
                        Column(
                            Modifier.fillMaxWidth().clickable(role = Role.Button) {
                                onPickTarget(DeleteTargetPickerRequest.ForBook(book))
                            }.padding(12.dp)
                        ) {
                            AppText(text = listOf(book.name, book.author).filter { it.isNotBlank() }.joinToString(" · "))
                            AppText(
                                text = listOfNotNull(label, target?.let { namesByTarget[it] ?: it }).joinToString(" · "),
                                style = LegadoTheme.typography.bodySmall,
                                color = if (target == null) LegadoTheme.colorScheme.error else LegadoTheme.colorScheme.primary,
                            )
                        }
                    }
                }
            }
            if (state.items.any { it.hasCredentials }) {
                item(key = "credentials") {
                    Column(Modifier.fillMaxWidth()) {
                        AppText(text = stringResource(R.string.governance_credentials_warning))
                        CheckboxItem(
                            title = stringResource(R.string.governance_delete_credentials),
                            checked = state.credentialDecision == CredentialMigrationDecision.Delete,
                            onCheckedChange = {
                                onSetCredentials(if (it) CredentialMigrationDecision.Delete else CredentialMigrationDecision.Unspecified)
                            },
                        )
                        CheckboxItem(
                            title = stringResource(R.string.governance_move_credentials),
                            checked = state.credentialDecision == CredentialMigrationDecision.Move,
                            enabled = state.canMoveAllCredentials,
                            onCheckedChange = {
                                onSetCredentials(if (it) CredentialMigrationDecision.Move else CredentialMigrationDecision.Unspecified)
                            },
                        )
                    }
                }
            }

            if (state.items.any { it.cookieCount > 0 }) {
                item(key = "cookie-strategy") {
                    val cookieOptions = persistentListOf(
                        AppChoiceOption(
                            id = CookieMigrationDecision.Keep.name,
                            label = stringResource(R.string.book_source_delete_cookie_keep),
                        ),
                        AppChoiceOption(
                            id = CookieMigrationDecision.Copy.name,
                            label = stringResource(R.string.book_source_delete_cookie_copy),
                        ),
                        AppChoiceOption(
                            id = CookieMigrationDecision.Delete.name,
                            label = stringResource(R.string.book_source_delete_cookie_delete),
                        ),
                    )
                    val selectedCookieLabel = when (state.cookieDecision) {
                        CookieMigrationDecision.Copy -> stringResource(R.string.book_source_delete_cookie_copy)
                        CookieMigrationDecision.Delete -> stringResource(R.string.book_source_delete_cookie_delete)
                        CookieMigrationDecision.Keep,
                        CookieMigrationDecision.Confirm -> stringResource(R.string.book_source_delete_cookie_keep)
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        AppText(
                            text = stringResource(R.string.book_source_delete_cookie_strategy_label),
                            style = LegadoTheme.typography.labelLarge,
                        )
                        AppChoiceDropdown(
                            options = cookieOptions,
                            selectedId = state.cookieDecision.name,
                            onSelect = { id ->
                                val next = CookieMigrationDecision.entries.firstOrNull { it.name == id }
                                    ?: CookieMigrationDecision.Keep
                                onCookieDecisionChange(next)
                            },
                            title = stringResource(R.string.book_source_delete_cookie_strategy_label),
                            compact = true,
                            enabled = !state.executing,
                        ) {
                            AppText(
                                text = selectedCookieLabel,
                                style = LegadoTheme.typography.labelMedium,
                                color = LegadoTheme.colorScheme.primary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier
                                    .minimumInteractiveComponentSize()
                                    .padding(horizontal = 8.dp, vertical = 6.dp),
                            )
                        }
                    }
                }
            }

            if (state.items.any { it.explicitCacheCount > 0 }) {
                item(key = "overwrite-conflicts") {
                    CheckboxItem(
                        title = stringResource(R.string.book_source_delete_overwrite_conflicts),
                        checked = state.overwriteDataConflicts,
                        enabled = !state.executing,
                        onCheckedChange = onOverwriteConflictsChange,
                    )
                }
            }

            if (state.items.any { it.unknownCacheCount > 0 }) {
                item(key = "delete-unknown-cache") {
                    CheckboxItem(
                        title = stringResource(R.string.book_source_delete_unknown_cache),
                        checked = state.deleteUnknownCache,
                        enabled = !state.executing,
                        onCheckedChange = onDeleteUnknownCacheChange,
                    )
                }
            }
        }

        // 底部固定常驻操作栏：取消 / 直接删除 / 迁移并删除 随时一键可达
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
            ) {
                Button(
                    modifier = Modifier.fillMaxWidth(),
                    onClick = onConfirmDirectDelete,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = LegadoTheme.colorScheme.errorContainer,
                        contentColor = LegadoTheme.colorScheme.onErrorContainer,
                    ),
                ) {
                    AppText(
                        text = stringResource(R.string.book_source_delete_direct_action),
                        color = LegadoTheme.colorScheme.onErrorContainer,
                    )
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                SecondaryButton(
                    text = stringResource(R.string.cancel),
                    enabled = !state.executing,
                    modifier = Modifier.weight(1f),
                    onClick = onDismissRequest,
                )
                PrimaryButton(
                    text = stringResource(R.string.book_source_delete_migrate_action),
                    enabled = state.canConfirmMigrate,
                    modifier = Modifier.weight(1f),
                    onClick = onConfirmMigrateAndDelete,
                )
            }
        }
    }
}
/** 无关联条目的只读核验面板：仅按名称/地址搜索抽查，不提供任何删除或迁移操作。 */
@Composable
private fun UnimpactedViewerContent(
    items: ImmutableList<BookSourceDeleteImpactItemUi>,
    maxSheetHeight: Dp,
) {
    var query by rememberSaveable { mutableStateOf("") }
    val filtered = remember(items, query) {
        val trimmed = query.trim()
        if (trimmed.isBlank()) {
            items
        } else {
            items.filter {
                it.sourceName.contains(trimmed, ignoreCase = true) ||
                    it.sourceUrl.contains(trimmed, ignoreCase = true)
            }
        }
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(max = maxSheetHeight * 0.88f)
            .navigationBarsPadding(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (items.size > 5) {
            SearchBar(
                query = query,
                onQueryChange = { query = it },
                onClear = { query = "" },
                placeholder = stringResource(R.string.book_source_delete_unimpacted_search_hint),
                autoFocus = false,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp),
            )
        }
        if (filtered.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(120.dp),
                contentAlignment = Alignment.Center,
            ) {
                AppText(
                    text = stringResource(R.string.not_available),
                    style = LegadoTheme.typography.bodyMedium,
                    color = LegadoTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            FastScrollLazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f, fill = false),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                items(items = filtered, key = { it.sourceUrl }) { item ->
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 8.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        AppText(
                            text = item.sourceName,
                            style = LegadoTheme.typography.bodyMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        AppText(
                            text = item.sourceUrl,
                            style = LegadoTheme.typography.bodySmall,
                            color = LegadoTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}


@Composable
private fun DeleteOutcomeCard(
    outcome: BookSourceDeleteOutcomeUi,
    namesByUrl: Map<String, String>,
) {
    val title = namesByUrl[outcome.sourceUrl] ?: outcome.sourceUrl
    val detail = when {
        outcome.deleted && outcome.migratedSucceeded ->
            stringResource(R.string.book_source_delete_outcome_migrated)
        outcome.deleted ->
            stringResource(R.string.book_source_delete_outcome_deleted)
        else -> {
            val reasonText = formatDeleteFailureReason(outcome.failureReason)
            stringResource(R.string.book_source_delete_outcome_failed, reasonText)
        }
    }
    GlassCard(containerColor = LegadoTheme.colorScheme.onSheetContent) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            AppText(
                text = title,
                style = LegadoTheme.typography.titleSmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            AppText(
                text = detail,
                style = LegadoTheme.typography.bodySmall,
                color = if (outcome.deleted) {
                    LegadoTheme.colorScheme.primary
                } else {
                    LegadoTheme.colorScheme.error
                },
            )
            if (outcome.conflictKeys.isNotEmpty()) {
                AppText(
                    text = stringResource(
                        R.string.book_source_delete_conflict_keys,
                        outcome.conflictKeys.joinToString(", "),
                    ),
                    style = LegadoTheme.typography.bodySmall,
                    color = LegadoTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun DeleteImpactItemCard(
    item: BookSourceDeleteImpactItemUi,
    targetLabel: String?,
    hasTargets: Boolean,
    executing: Boolean,
    onPickTarget: () -> Unit,
) {
    GlassCard(containerColor = LegadoTheme.colorScheme.onSheetContent) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            AppText(
                text = item.sourceName,
                style = LegadoTheme.typography.titleSmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            AppText(
                text = stringResource(
                    R.string.book_source_delete_impact_summary,
                    item.referencedBookCount,
                    item.cookieCount,
                    item.explicitCacheCount,
                    item.unknownCacheCount,
                ),
                style = LegadoTheme.typography.bodySmall,
                color = LegadoTheme.colorScheme.onSurfaceVariant,
            )
            if (item.hasCredentials) {
                AppText(
                    text = stringResource(R.string.governance_has_credentials),
                    style = LegadoTheme.typography.bodySmall,
                    color = LegadoTheme.colorScheme.error,
                )
            }
            if (item.fileCacheCount > 0) {
                AppText(
                    text = stringResource(
                        R.string.book_source_delete_file_cache_summary,
                        item.fileCacheCount,
                        formatByteSize(item.fileCacheBytes),
                    ),
                    style = LegadoTheme.typography.bodySmall,
                    color = LegadoTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (item.sharedCookieSourceCount > 0) {
                AppText(
                    text = stringResource(
                        R.string.book_source_delete_shared_cookie_hint,
                        item.sharedCookieSourceCount,
                    ),
                    style = LegadoTheme.typography.bodySmall,
                    color = LegadoTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (hasTargets && targetLabel != null) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    AppText(
                        text = stringResource(R.string.book_source_delete_target_label),
                        style = LegadoTheme.typography.labelMedium,
                    )
                    AppText(
                        text = targetLabel,
                        style = LegadoTheme.typography.labelMedium,
                        color = LegadoTheme.colorScheme.primary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .clickable(enabled = !executing, onClick = onPickTarget)
                            .padding(horizontal = 8.dp, vertical = 6.dp),
                    )
                }
            }
        }
    }
}

/**
 * 可搜索的虚拟化目标书源选择器：
 * 替代原本会一次性组合数千项导致卡顿的非虚拟化 `AppChoiceDropdown`。
 */
@Composable
internal fun DeleteTargetPickerDialog(
    title: String,
    options: ImmutableList<BookSourceDeleteTargetOptionUi>,
    selectedUrl: String?,
    onDismissRequest: () -> Unit,
    onSelect: (String) -> Unit,
) {
    var query by rememberSaveable { mutableStateOf("") }
    val filteredOptions = remember(options, query, selectedUrl) {
        val trimmed = query.trim()
        val matched = if (trimmed.isBlank()) {
            options
        } else {
            options.filter {
                it.sourceName.contains(trimmed, ignoreCase = true) ||
                    it.sourceUrl.contains(trimmed, ignoreCase = true)
            }
        }
        // 已选目标置顶，方便用户确认或快速切换
        if (selectedUrl != null) {
            val selected = matched.firstOrNull { it.sourceUrl == selectedUrl }
            if (selected != null) listOf(selected) + matched.filterNot { it.sourceUrl == selectedUrl }
            else matched
        } else {
            matched
        }
    }
    val pickerHeight = with(LocalDensity.current) { LocalWindowInfo.current.containerSize.height.toDp() } * 0.56f

    AppAlertDialog(
        show = true,
        onDismissRequest = onDismissRequest,
        title = title,
        contentMaxHeight = pickerHeight,
        fixedContentHeight = true,
        content = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                SearchBar(
                    query = query,
                    onQueryChange = { query = it },
                    onClear = { query = "" },
                    placeholder = stringResource(R.string.book_source_delete_target_search_hint),
                    modifier = Modifier.fillMaxWidth(),
                )
                if (filteredOptions.isEmpty()) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(120.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        AppText(
                            text = stringResource(R.string.not_available),
                            style = LegadoTheme.typography.bodyMedium,
                            color = LegadoTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                } else {
                    FastScrollLazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        items(
                            items = filteredOptions,
                            key = { it.sourceUrl },
                        ) { option ->
                            val isSelected = option.sourceUrl == selectedUrl
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .selectable(selected = isSelected, role = Role.RadioButton) { onSelect(option.sourceUrl) }
                                    .padding(horizontal = 8.dp, vertical = 10.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(
                                    modifier = Modifier.weight(1f),
                                    verticalArrangement = Arrangement.spacedBy(2.dp),
                                ) {
                                    AppText(
                                        text = option.sourceName.ifBlank { option.sourceUrl },
                                        style = LegadoTheme.typography.bodyMedium,
                                        color = if (isSelected) LegadoTheme.colorScheme.primary
                                        else LegadoTheme.colorScheme.onSurface,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    AppText(
                                        text = option.sourceUrl,
                                        style = LegadoTheme.typography.bodySmall,
                                        color = LegadoTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                if (isSelected) {
                                    AppIcon(
                                        imageVector = Icons.Default.Check,
                                        contentDescription = null,
                                        tint = LegadoTheme.colorScheme.primary,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        },
        dismissText = stringResource(R.string.cancel),
        onDismiss = onDismissRequest,
    )
}

@Composable
private fun formatDeleteFailureReason(reason: String?): String = when {
    reason == "retained" -> stringResource(R.string.book_source_dedup_retained_protected)
    reason == "credentials_pending" -> stringResource(R.string.governance_credentials_warning)
    reason == "unsafe_credentials" -> stringResource(R.string.governance_unsafe)
    reason == "book_conflict" -> stringResource(R.string.governance_collision)
    reason == "source_changed" -> stringResource(R.string.governance_changed)
    reason == null -> stringResource(R.string.unknown_error)
    reason == "missing_target" || reason == "invalid_target" ->
        stringResource(R.string.book_source_delete_missing_target)
    reason.startsWith("book_migration_failed:") -> {
        val count = reason.substringAfter(":").toIntOrNull() ?: 1
        stringResource(R.string.book_source_delete_book_migration_failed, count)
    }
    reason == "data_conflict" ->
        stringResource(R.string.book_source_delete_data_conflict_reason)
    reason == "aborted" ->
        stringResource(R.string.book_source_delete_aborted_reason)
    else -> reason
}

private fun formatByteSize(bytes: Long): String = when {
    bytes >= 1024L * 1024L -> String.format(java.util.Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
    bytes >= 1024L -> String.format(java.util.Locale.US, "%.1f KB", bytes / 1024.0)
    else -> "$bytes B"
}
