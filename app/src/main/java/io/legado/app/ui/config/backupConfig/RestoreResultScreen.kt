package io.legado.app.ui.config.backupConfig

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.legado.app.R
import io.legado.app.domain.model.BackupRestoreResult
import io.legado.app.ui.theme.LegadoTheme
import io.legado.app.ui.theme.adaptiveContentPadding
import io.legado.app.ui.widget.components.AppScaffold
import io.legado.app.ui.widget.components.button.series.MediumTonalButton
import io.legado.app.ui.widget.components.CollapsibleHeader
import io.legado.app.ui.widget.components.topbar.GlassMediumFlexibleTopAppBar
import io.legado.app.ui.widget.components.topbar.GlassTopAppBarDefaults
import io.legado.app.ui.widget.components.topbar.TopBarNavigationButton

/** 展示本次恢复实际处理结果；不读取备份清单，避免混淆备份内容和恢复结果。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun RestoreResultScreen(
    result: BackupRestoreResult,
    sourceLabel: String? = null,
    onBackClick: () -> Unit,
) {
    BackHandler(onBack = onBackClick)
    val failed = result.failedCategories
    // Miuix 某些调色板会把 error 映射成接近主题色；恢复失败必须保持稳定的错误色。
    val restoreErrorColor = if (LegadoTheme.isDark) Color(0xFFFFB4AB) else Color(0xFFBA1A1A)
    val outcomeColor = when (result.outcome) {
        io.legado.app.domain.model.BackupRestoreOutcome.FAILED,
        io.legado.app.domain.model.BackupRestoreOutcome.PRECONDITION_FAILED,
        io.legado.app.domain.model.BackupRestoreOutcome.PARTIAL -> restoreErrorColor
        io.legado.app.domain.model.BackupRestoreOutcome.SUCCESS_WITH_WARNINGS -> LegadoTheme.colorScheme.tertiary
        io.legado.app.domain.model.BackupRestoreOutcome.SUCCESS -> LegadoTheme.colorScheme.primary
    }
    val restored = result.categoryStats.filter { (category, stats) ->
        category !in failed && stats.inserted + stats.updated + stats.deleted > 0
    }
    val unchanged = result.categoryStats.filter { (category, stats) ->
        category !in failed && stats.inserted + stats.updated + stats.deleted == 0
    }
    val skippedByIgnore = (result.restoreSelectedCategories - result.categoryStats.keys - failed).sorted()
    val ignoredConfigItems = result.backupConfigKeyStatus.entries
        .filter { it.value == "已忽略" }
        .sortedBy { result.backupConfigKeyLabels[it.key].orEmpty() }
    val notSelected = (result.restoreAvailableCategories - result.restoreSelectedCategories).sorted()
    // 详情页默认收起普通分组，避免项目较多时进入页面直接铺满；失败分组默认展开。
    var showRestored by rememberSaveable(result.operationId) { mutableStateOf(false) }
    var showUnchanged by rememberSaveable(result.operationId) { mutableStateOf(false) }
    var showFailed by rememberSaveable(result.operationId) { mutableStateOf(true) }
    var showSkippedByIgnore by rememberSaveable(result.operationId) { mutableStateOf(false) }
    var showNotSelected by rememberSaveable(result.operationId) { mutableStateOf(false) }
    var showIgnoredConfig by rememberSaveable(result.operationId) { mutableStateOf(false) }
    var showWarnings by rememberSaveable(result.operationId) { mutableStateOf(false) }
    val hasExpandableGroups = restored.isNotEmpty() || unchanged.isNotEmpty() || failed.isNotEmpty() ||
        skippedByIgnore.isNotEmpty() || notSelected.isNotEmpty() ||
        ignoredConfigItems.isNotEmpty() || result.warningDetails.isNotEmpty()
    val scrollBehavior = GlassTopAppBarDefaults.defaultScrollBehavior()
    AppScaffold(
        topBar = {
            GlassMediumFlexibleTopAppBar(
                title = stringResource(R.string.restore_result_details_title),
                scrollBehavior = scrollBehavior,
                navigationIcon = { TopBarNavigationButton(onClick = onBackClick) },
            )
        },
    ) { paddingValues ->
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = adaptiveContentPadding(
                top = paddingValues.calculateTopPadding(),
                bottom = paddingValues.calculateBottomPadding() + 32.dp,
            ),
        ) {
            item {
                if (result.restoreAvailableCategories.isNotEmpty()) {
                    Text(
                        text = stringResource(
                            R.string.restore_preview_selected_summary,
                            result.restoreSelectedCategories.size,
                            result.restoreAvailableCategories.size,
                        ),
                        color = LegadoTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                    )
                }
                Text(
                    text = stringResource(
                        R.string.restore_result_details_summary,
                        restored.size,
                        unchanged.size,
                        failed.size,
                        skippedByIgnore.size,
                    ),
                    color = outcomeColor,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                )
                sourceLabel?.let {
                    Text(
                        text = it,
                        color = LegadoTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                    )
                }
            }
            if (hasExpandableGroups) {
                item {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 4.dp),
                    ) {
                        MediumTonalButton(
                            onClick = {
                                showRestored = true
                                showUnchanged = true
                                showFailed = true
                                showSkippedByIgnore = true
                                showNotSelected = true
                            },
                            text = stringResource(R.string.restore_result_expand_all),
                            modifier = Modifier.weight(1f),
                        )
                        MediumTonalButton(
                            onClick = {
                                showRestored = false
                                showUnchanged = false
                                showFailed = false
                                showSkippedByIgnore = false
                                showNotSelected = false
                            },
                            text = stringResource(R.string.restore_result_collapse_all),
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
            if (result.warningDetails.isNotEmpty()) {
                item {
                    CollapsibleHeader(
                        isCollapsed = !showWarnings,
                        title = stringResource(R.string.restore_result_warnings, result.warningDetails.size),
                        onToggle = { showWarnings = !showWarnings },
                    )
                }
                if (showWarnings) {
                    items(result.warningDetails, key = { "warning:$it" }) { warning ->
                        Text(
                            text = warning,
                            color = LegadoTheme.colorScheme.tertiary,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                        )
                    }
                }
            }
            if (restored.isNotEmpty()) {
                item {
                    CollapsibleHeader(
                        isCollapsed = !showRestored,
                        title = stringResource(R.string.restore_result_success_categories),
                        onToggle = { showRestored = !showRestored },
                    )
                }
                if (showRestored) {
                    items(restored.toList(), key = { "restored:${it.first}" }) { (category, stats) ->
                        ManifestStatusRow(
                            name = restoreCategoryTitle(category),
                            status = stringResource(R.string.restore_result_status_success),
                            detail = restoreStatsText(stats.inserted, stats.updated, stats.deleted),
                            statusColorOverride = LegadoTheme.colorScheme.primary,
                        )
                    }
                }
            }
            if (unchanged.isNotEmpty()) {
                item {
                    CollapsibleHeader(
                        isCollapsed = !showUnchanged,
                        title = stringResource(R.string.restore_result_unchanged_categories_title),
                        onToggle = { showUnchanged = !showUnchanged },
                    )
                }
                if (showUnchanged) {
                    items(unchanged.toList(), key = { "unchanged:${it.first}" }) { (category, _) ->
                        ManifestStatusRow(
                            name = restoreCategoryTitle(category),
                            status = stringResource(R.string.restore_result_status_unchanged),
                            detail = "",
                        )
                    }
                }
            }
            if (failed.isNotEmpty()) {
                item {
                    CollapsibleHeader(
                        isCollapsed = !showFailed,
                        onToggle = { showFailed = !showFailed },
                        title = stringResource(R.string.restore_result_failures_title),
                        titleContent = {
                            Text(
                                text = stringResource(R.string.restore_result_failures_title),
                                color = restoreErrorColor,
                            )
                        },
                    )
                }
                if (showFailed) {
                    items(failed.toList(), key = { "failed:$it" }) { category ->
                        val details = result.failedCategoryDetails[category].orEmpty().distinct()
                            .map { readableRestoreFailure(it) }
                        ManifestStatusRow(
                            name = restoreCategoryTitle(category),
                            status = stringResource(R.string.restore_result_status_failed),
                            detail = details.joinToString(stringResource(R.string.backup_config_summary_separator))
                                .ifBlank { stringResource(R.string.restore_result_failure_unknown) },
                            statusColorOverride = restoreErrorColor,
                            detailColorOverride = restoreErrorColor,
                        )
                    }
                }
            }
            if (skippedByIgnore.isNotEmpty()) {
                item {
                    CollapsibleHeader(
                        isCollapsed = !showSkippedByIgnore,
                        title = stringResource(
                            R.string.restore_result_ignored_categories_count,
                            skippedByIgnore.size,
                        ),
                        onToggle = { showSkippedByIgnore = !showSkippedByIgnore },
                    )
                }
                if (showSkippedByIgnore) {
                    items(skippedByIgnore, key = { "ignored:$it" }) { category ->
                        ManifestStatusRow(
                            name = restoreCategoryTitle(category),
                            status = stringResource(R.string.restore_result_status_ignored),
                            detail = "",
                        )
                    }
                }
            }
            if (ignoredConfigItems.isNotEmpty()) {
                item {
                    CollapsibleHeader(
                        isCollapsed = !showIgnoredConfig,
                        title = stringResource(
                            R.string.backup_manifest_excluded_config_title,
                            ignoredConfigItems.size,
                        ),
                        onToggle = { showIgnoredConfig = !showIgnoredConfig },
                    )
                }
                if (showIgnoredConfig) items(ignoredConfigItems, key = { "ignored-config:${it.key}" }) { (key, _) ->
                    ManifestStatusRow(
                        name = result.backupConfigKeyLabels[key].orEmpty(),
                        status = stringResource(R.string.backup_manifest_status_excluded),
                        detail = result.backupConfigKeyDetails[key].orEmpty(),
                        muted = true,
                    )
                }
            }
            if (notSelected.isNotEmpty()) {
                item {
                    CollapsibleHeader(
                        isCollapsed = !showNotSelected,
                        title = stringResource(R.string.restore_result_not_selected_title, notSelected.size),
                        onToggle = { showNotSelected = !showNotSelected },
                    )
                }
                if (showNotSelected) {
                    items(notSelected, key = { "not-selected:$it" }) { category ->
                        ManifestStatusRow(
                            name = restoreCategoryTitle(category),
                            status = stringResource(R.string.restore_result_status_not_selected),
                            detail = "",
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun restoreStatsText(inserted: Int, updated: Int, deleted: Int): String =
    listOfNotNull(
        inserted.takeIf { it > 0 }?.let { stringResource(R.string.restore_result_added, it) },
        updated.takeIf { it > 0 }?.let { stringResource(R.string.restore_result_updated, it) },
        deleted.takeIf { it > 0 }?.let { stringResource(R.string.restore_result_deleted, it) },
    ).joinToString(stringResource(R.string.backup_config_summary_separator))

@Composable
private fun RestoreResultSectionTitle(
    @androidx.annotation.StringRes resId: Int,
    color: Color = LegadoTheme.colorScheme.primary,
) {
    Text(
        text = stringResource(resId),
        color = color,
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
    )
}
