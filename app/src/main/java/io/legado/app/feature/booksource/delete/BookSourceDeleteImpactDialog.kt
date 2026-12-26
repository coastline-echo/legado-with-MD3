package io.legado.app.feature.booksource.delete

import android.annotation.SuppressLint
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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.legado.app.R
import io.legado.app.domain.usecase.BookSourceDeleteExecutionOutcome
import io.legado.app.domain.usecase.BookSourceDeleteImpactSummary
import io.legado.app.domain.usecase.CookieMigrationDecision
import io.legado.app.ui.theme.LegadoTheme
import io.legado.app.ui.widget.components.SearchBar
import io.legado.app.ui.widget.components.alert.AppAlertDialog
import io.legado.app.ui.widget.components.button.PrimaryButton
import io.legado.app.ui.widget.components.button.SecondaryButton
import io.legado.app.ui.widget.components.button.series.SmallPlainButton
import io.legado.app.ui.widget.components.card.GlassCard
import io.legado.app.ui.widget.components.checkBox.CheckboxItem
import io.legado.app.ui.widget.components.icon.AppIcon
import io.legado.app.ui.widget.components.lazylist.FastScrollLazyColumn
import io.legado.app.ui.widget.components.menu.AppChoiceDropdown
import io.legado.app.ui.widget.components.menu.AppChoiceOption
import io.legado.app.ui.widget.components.modalBottomSheet.AppModalBottomSheet
import io.legado.app.ui.widget.components.progressIndicator.AppCircularProgressIndicator
import io.legado.app.ui.widget.components.text.AppText
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.ImmutableMap
import kotlinx.collections.immutable.ImmutableSet
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.persistentMapOf
import kotlinx.collections.immutable.toImmutableList

@Immutable
data class BookSourceDeleteImpactItemUi(
    val sourceUrl: String,
    val sourceName: String,
    val referencedBookCount: Int,
    val cookieCount: Int,
    val sharedCookieSourceCount: Int,
    val explicitCacheCount: Int,
    val unknownCacheCount: Int,
    val fileCacheCount: Int = 0,
    val fileCacheBytes: Long = 0L,
) {
    val hasImpact: Boolean
        get() = referencedBookCount > 0 || cookieCount > 0 || explicitCacheCount > 0 || unknownCacheCount > 0
}

@Immutable
data class BookSourceDeleteTargetOptionUi(
    val sourceUrl: String,
    val sourceName: String,
)

@Immutable
data class BookSourceDeleteOutcomeUi(
    val sourceUrl: String,
    val targetUrl: String?,
    val migratedSucceeded: Boolean,
    val deleted: Boolean,
    val failureReason: String? = null,
    val conflictKeys: ImmutableList<String> = persistentListOf(),
)

@Stable
data class BookSourceDeletePreviewState(
    val sourceUrls: ImmutableSet<String>,
    val items: ImmutableList<BookSourceDeleteImpactItemUi> = persistentListOf(),
    val targetOptions: ImmutableList<BookSourceDeleteTargetOptionUi> = persistentListOf(),
    val targetsBySource: ImmutableMap<String, String?> = persistentMapOf(),
    val cookieDecision: CookieMigrationDecision = CookieMigrationDecision.Keep,
    val overwriteDataConflicts: Boolean = false,
    val deleteUnknownCache: Boolean = false,
    val loading: Boolean = true,
    val executing: Boolean = false,
    val outcomes: ImmutableList<BookSourceDeleteOutcomeUi> = persistentListOf(),
) {
    val requiresMigration: Boolean
        get() = items.any { it.hasImpact }

    val canConfirmMigrate: Boolean
        get() = !loading && !executing && items.isNotEmpty() &&
            targetOptions.isNotEmpty() &&
            items.filter { it.hasImpact }.all { !targetsBySource[it.sourceUrl].isNullOrBlank() }
}

/** 将领域删除影响摘要转为 UI 模型。 */
fun BookSourceDeleteImpactSummary.toDeleteImpactItemUi(
    sourceName: String,
): BookSourceDeleteImpactItemUi = BookSourceDeleteImpactItemUi(
    sourceUrl = sourceUrl,
    sourceName = sourceName.ifBlank { sourceUrl },
    referencedBookCount = referencedBookCount,
    cookieCount = cookieUrls.size,
    sharedCookieSourceCount = sharedCookieSourceUrls.size,
    explicitCacheCount = sourceDataItems.size,
    unknownCacheCount = unknownSourceDataItems.size,
    fileCacheCount = fileCacheItems.size,
    fileCacheBytes = fileCacheItems.sumOf { it.sizeBytes },
)

/** 将领域删除执行结果转为不可变 UI 模型。 */
fun BookSourceDeleteExecutionOutcome.toUi(): BookSourceDeleteOutcomeUi = BookSourceDeleteOutcomeUi(
    sourceUrl = sourceUrl,
    targetUrl = targetUrl,
    migratedSucceeded = migratedSucceeded,
    deleted = deleted,
    failureReason = failureReason,
    conflictKeys = conflictKeys.toImmutableList(),
)

private sealed interface DeleteTargetPickerRequest {
    data object ForAll : DeleteTargetPickerRequest
    data class ForSource(val sourceUrl: String, val sourceName: String) : DeleteTargetPickerRequest
}

/**
 * 书源管理页与去重页共用的删除影响预览与结果弹窗：
 * - 无关联数据时提供轻量直接确认弹窗；
 * - 有关联书籍/Cookie/变量缓存时使用底部表单 + `FastScrollLazyColumn`（带滚动条）+
 *   折叠 0 关联项 + 底部固定操作栏 + 可搜索虚拟化目标选择器。
 */
@OptIn(ExperimentalMaterial3Api::class)
@SuppressLint("ConfigurationScreenWidthHeight")
@Composable
fun BookSourceDeleteImpactDialog(
    state: BookSourceDeletePreviewState?,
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
    if (state == null) return
    val maxDialogHeight = LocalConfiguration.current.screenHeightDp.dp * 0.48f
    val maxSheetHeight = LocalConfiguration.current.screenHeightDp.dp * 0.85f

    if (state.outcomes.isNotEmpty()) {
        val hasFailed = state.outcomes.any { !it.deleted }
        val namesByUrl = remember(state.items) { state.items.associate { it.sourceUrl to it.sourceName } }
        AppAlertDialog(
            show = true,
            onDismissRequest = onDismissOutcomes,
            title = stringResource(R.string.book_source_delete_outcomes_title),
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
            dismissText = stringResource(R.string.retry),
            onDismiss = if (hasFailed && onRetryFailedDeletes != null) onRetryFailedDeletes else null,
        )
        return
    }

    if (state.loading) {
        AppAlertDialog(
            show = true,
            onDismissRequest = onDismissRequest,
            title = stringResource(R.string.book_source_delete_preview_title),
            dismissible = false,
            content = {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    AppCircularProgressIndicator()
                    AppText(stringResource(R.string.book_source_delete_preview_loading))
                }
            },
            dismissText = stringResource(R.string.cancel),
            onDismiss = onDismissRequest,
        )
        return
    }

    if (!state.requiresMigration) {
        AppAlertDialog(
            show = true,
            onDismissRequest = onDismissRequest,
            title = stringResource(R.string.delete),
            text = if (state.executing) stringResource(R.string.book_source_delete_executing)
            else stringResource(R.string.sure_del),
            dismissible = !state.executing,
            confirmText = stringResource(R.string.ok),
            confirmEnabled = !state.executing,
            onConfirm = onConfirmDirectDelete,
            dismissText = stringResource(R.string.cancel),
            onDismiss = if (state.executing) null else onDismissRequest,
        )
        return
    }

    val namesByTarget = remember(state.targetOptions) {
        state.targetOptions.associate { it.sourceUrl to it.sourceName }
    }
    val impactedItems = remember(state.items) { state.items.filter { it.hasImpact } }
    val unimpactedItems = remember(state.items) { state.items.filterNot { it.hasImpact } }
    var expandUnimpacted by remember(state.sourceUrls) { mutableStateOf(false) }
    var targetPickerRequest by remember(state.sourceUrls) { mutableStateOf<DeleteTargetPickerRequest?>(null) }
    val listState = rememberLazyListState()

    AppModalBottomSheet(
        show = true,
        onDismissRequest = { if (!state.executing) onDismissRequest() },
        modifier = Modifier.heightIn(max = maxSheetHeight),
        title = stringResource(R.string.book_source_delete_preview_title),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = maxSheetHeight * 0.88f)
                .navigationBarsPadding(),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            // 顶部风险总览与统一目标选择器
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                AppText(
                    text = stringResource(
                        R.string.book_source_delete_overview_summary,
                        state.items.size,
                        impactedItems.size,
                        unimpactedItems.size,
                    ),
                    style = LegadoTheme.typography.bodySmall,
                    color = LegadoTheme.colorScheme.onSurfaceVariant,
                )

                if (state.executing) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        AppCircularProgressIndicator()
                        AppText(
                            text = stringResource(R.string.book_source_delete_executing),
                            style = LegadoTheme.typography.bodyMedium,
                        )
                    }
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
                                    targetPickerRequest = DeleteTargetPickerRequest.ForAll
                                }
                                .padding(horizontal = 8.dp, vertical = 6.dp),
                        )
                    }
                }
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
                items(
                    items = impactedItems,
                    key = { "impact:${it.sourceUrl}" },
                ) { item ->
                    DeleteImpactItemCard(
                        item = item,
                        targetLabel = state.targetsBySource[item.sourceUrl]
                            ?.let { namesByTarget[it] ?: it }
                            ?: stringResource(R.string.book_source_delete_target_unselected),
                        hasTargets = state.targetOptions.isNotEmpty(),
                        executing = state.executing,
                        onPickTarget = {
                            targetPickerRequest = DeleteTargetPickerRequest.ForSource(
                                sourceUrl = item.sourceUrl,
                                sourceName = item.sourceName,
                            )
                        },
                    )
                }

                if (unimpactedItems.isNotEmpty()) {
                    item(key = "unimpacted-header") {
                        GlassCard(
                            containerColor = LegadoTheme.colorScheme.onSheetContent,
                            onClick = { expandUnimpacted = !expandUnimpacted },
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                AppText(
                                    text = stringResource(
                                        R.string.book_source_delete_unimpacted_collapsed,
                                        unimpactedItems.size,
                                    ),
                                    style = LegadoTheme.typography.bodySmall,
                                    color = LegadoTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.weight(1f),
                                )
                                AppIcon(
                                    imageVector = if (expandUnimpacted) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                                    contentDescription = stringResource(
                                        if (expandUnimpacted) R.string.collapse else R.string.expand
                                    ),
                                )
                            }
                        }
                    }
                    if (expandUnimpacted) {
                        items(
                            items = unimpactedItems,
                            key = { "plain:${it.sourceUrl}" },
                        ) { item ->
                            DeleteImpactItemCard(
                                item = item,
                                targetLabel = null,
                                hasTargets = false,
                                executing = state.executing,
                                onPickTarget = {},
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
                    SmallPlainButton(
                        text = stringResource(R.string.book_source_delete_direct_action),
                        enabled = !state.executing,
                        onClick = onConfirmDirectDelete,
                    )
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

    targetPickerRequest?.let { request ->
        val selectedUrl = when (request) {
            DeleteTargetPickerRequest.ForAll -> impactedItems
                .map { state.targetsBySource[it.sourceUrl] }
                .distinct()
                .singleOrNull()
            is DeleteTargetPickerRequest.ForSource -> state.targetsBySource[request.sourceUrl]
        }
        val title = when (request) {
            DeleteTargetPickerRequest.ForAll -> stringResource(R.string.book_source_delete_target_all_label)
            is DeleteTargetPickerRequest.ForSource -> request.sourceName
        }
        DeleteTargetPickerDialog(
            title = title,
            options = state.targetOptions,
            selectedUrl = selectedUrl,
            onDismissRequest = { targetPickerRequest = null },
            onSelect = { targetUrl ->
                when (request) {
                    DeleteTargetPickerRequest.ForAll -> onSelectTargetForAll(targetUrl)
                    is DeleteTargetPickerRequest.ForSource -> onSelectTarget(request.sourceUrl, targetUrl)
                }
                targetPickerRequest = null
            },
        )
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
@SuppressLint("ConfigurationScreenWidthHeight")
@Composable
private fun DeleteTargetPickerDialog(
    title: String,
    options: ImmutableList<BookSourceDeleteTargetOptionUi>,
    selectedUrl: String?,
    onDismissRequest: () -> Unit,
    onSelect: (String) -> Unit,
) {
    var query by remember { mutableStateOf("") }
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
    val pickerHeight = LocalConfiguration.current.screenHeightDp.dp * 0.56f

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
                                    .clickable { onSelect(option.sourceUrl) }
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
