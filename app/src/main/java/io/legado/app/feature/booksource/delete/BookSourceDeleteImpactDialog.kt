package io.legado.app.feature.booksource.delete

import android.annotation.SuppressLint
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable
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
import io.legado.app.ui.widget.components.alert.AppAlertDialog
import io.legado.app.ui.widget.components.button.series.SmallPlainButton
import io.legado.app.ui.widget.components.card.GlassCard
import io.legado.app.ui.widget.components.checkBox.CheckboxItem
import io.legado.app.ui.widget.components.menu.AppChoiceDropdown
import io.legado.app.ui.widget.components.menu.AppChoiceOption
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
            items.all { !targetsBySource[it.sourceUrl].isNullOrBlank() }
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

/**
 * 书源管理页与去重页共用的删除影响预览与结果弹窗：
 * - 无关联数据时提供轻量直接确认；
 * - 有关联书籍/Cookie/变量缓存时强制展示影响与分源迁移目标选择，并保留直接删除入口。
 */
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

    if (state.outcomes.isNotEmpty()) {
        val hasFailed = state.outcomes.any { !it.deleted }
        AppAlertDialog(
            show = true,
            onDismissRequest = onDismissOutcomes,
            title = stringResource(R.string.book_source_delete_outcomes_title),
            contentMaxHeight = maxDialogHeight,
            content = {
                val namesByUrl = state.items.associate { it.sourceUrl to it.sourceName }
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    state.outcomes.forEach { outcome ->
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

    val choiceOptions = state.targetOptions.map { option ->
        AppChoiceOption(
            id = option.sourceUrl,
            label = "${option.sourceName} (${option.sourceUrl})",
        )
    }.toImmutableList()
    val namesByTarget = state.targetOptions.associate { it.sourceUrl to it.sourceName }

    AppAlertDialog(
        show = true,
        onDismissRequest = onDismissRequest,
        title = stringResource(R.string.book_source_delete_preview_title),
        dismissible = !state.executing,
        contentMaxHeight = maxDialogHeight,
        content = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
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

                if (choiceOptions.isEmpty()) {
                    AppText(
                        text = stringResource(R.string.book_source_delete_no_target_hint),
                        style = LegadoTheme.typography.bodySmall,
                        color = LegadoTheme.colorScheme.secondary,
                    )
                }

                if (state.items.size > 1 && choiceOptions.isNotEmpty()) {
                    val commonTarget = state.items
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
                        AppChoiceDropdown(
                            options = choiceOptions,
                            selectedId = commonTarget,
                            onSelect = onSelectTargetForAll,
                            title = stringResource(R.string.book_source_delete_target_all_label),
                            compact = true,
                            enabled = !state.executing,
                        ) {
                            AppText(
                                text = allLabel,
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

                state.items.forEach { item ->
                    val targetUrl = state.targetsBySource[item.sourceUrl]
                    val targetLabel = targetUrl?.let { namesByTarget[it] ?: it }
                        ?: stringResource(R.string.book_source_delete_target_unselected)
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
                                    color = LegadoTheme.colorScheme.secondary,
                                )
                            }
                            if (choiceOptions.isNotEmpty()) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    AppText(
                                        text = stringResource(R.string.book_source_delete_target_label),
                                        style = LegadoTheme.typography.labelMedium,
                                    )
                                    AppChoiceDropdown(
                                        options = choiceOptions,
                                        selectedId = targetUrl,
                                        onSelect = { onSelectTarget(item.sourceUrl, it) },
                                        title = stringResource(R.string.book_source_delete_target_label),
                                        compact = true,
                                        enabled = !state.executing,
                                    ) {
                                        AppText(
                                            text = targetLabel,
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
                    }
                }

                if (state.items.any { it.cookieCount > 0 }) {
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

                if (state.items.any { it.explicitCacheCount > 0 }) {
                    CheckboxItem(
                        title = stringResource(R.string.book_source_delete_overwrite_conflicts),
                        checked = state.overwriteDataConflicts,
                        enabled = !state.executing,
                        onCheckedChange = onOverwriteConflictsChange,
                    )
                }

                if (state.items.any { it.unknownCacheCount > 0 }) {
                    CheckboxItem(
                        title = stringResource(R.string.book_source_delete_unknown_cache),
                        checked = state.deleteUnknownCache,
                        enabled = !state.executing,
                        onCheckedChange = onDeleteUnknownCacheChange,
                    )
                }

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
            }
        },
        confirmText = stringResource(R.string.book_source_delete_migrate_action),
        confirmEnabled = state.canConfirmMigrate,
        onConfirm = onConfirmMigrateAndDelete,
        dismissText = stringResource(R.string.cancel),
        onDismiss = if (state.executing) null else onDismissRequest,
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
