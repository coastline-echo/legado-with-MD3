package io.legado.app.ui.book.source.manage

import io.legado.app.constant.AppPattern
import io.legado.app.data.entities.BookSource
import io.legado.app.domain.usecase.BookSourceImportAnalysis
import io.legado.app.domain.usecase.BookSourceImportDecision
import io.legado.app.domain.usecase.BookSourceImportItemStatus
import io.legado.app.utils.isInvalidBookSourceImportPattern
import io.legado.app.utils.splitNotBlank
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.toImmutableList

/** 导入保存前的最终计划：要么就绪落库，要么因目标主键重复/非法而阻断。 */
internal sealed interface BookSourceSavePlan {
    data class Ready(
        val sources: List<BookSource>,
        val newCount: Int,
        val updateCount: Int,
        val keepBothCount: Int,
        val skippedCount: Int,
    ) : BookSourceSavePlan

    data class DuplicateTargetUrls(val urls: Set<String>) : BookSourceSavePlan
    data object InvalidTargetUrls : BookSourceSavePlan
}

internal fun BookSourceImportDecision?.selectsImport(): Boolean =
    this == BookSourceImportDecision.UseImport || this == BookSourceImportDecision.KeepBoth

/**
 * 将领域导入分析结果映射为书源专属 UI 列表，按展示分组与重复主项优先顺序排列，
 * 并保持非新增冲突项默认不勾选（不静默覆盖本地书源）。
 */
internal fun buildBookSourceImportWrappers(
    analysis: BookSourceImportAnalysis,
): ImmutableList<BookSourceImportItemUi> = analysis.candidates
    .sortedWith(
        compareBy<io.legado.app.domain.usecase.BookSourceImportCandidate> { it.displayGroupIndex }
            .thenBy { it.status == BookSourceImportItemStatus.InternalDuplicate }
            .thenBy { it.originalIndex }
    )
    .map { candidate ->
        BookSourceImportItemUi(
            data = candidate.source,
            oldData = candidate.matchedLocal,
            isSelected = candidate.selectable && candidate.defaultDecision.selectsImport(),
            status = candidate.status,
            underlyingLocalStatus = candidate.underlyingLocalStatus,
            isSelectable = candidate.selectable,
            canKeepBoth = candidate.canKeepBoth,
            decision = candidate.defaultDecision,
            normalizedUrl = candidate.identity?.canonicalUrl,
            host = candidate.identity?.host,
            searchUrlHint = candidate.searchUrlHint,
            localReference = candidate.localReference,
            duplicateGroupKey = candidate.duplicateGroupKey,
            displayGroupIndex = candidate.displayGroupIndex,
            duplicatePeers = candidate.duplicatePeers.toImmutableList(),
            valueScore = candidate.valueScore,
            originalIndex = candidate.originalIndex,
        )
    }
    .toImmutableList()

/** 切换单条导入项的勾选与决策；同批内部重复组内只允许保留一项。 */
internal fun toggleBookSourceImportItem(
    items: List<BookSourceImportItemUi>,
    index: Int,
): ImmutableList<BookSourceImportItemUi> {
    val target = items.getOrNull(index)
    if (target == null || !target.isSelectable) return items.toImmutableList()
    val willSelect = !target.isSelected
    return items.mapIndexed { idx, item ->
        when {
            idx == index -> {
                val nextDecision = if (willSelect) {
                    if (item.effectiveLocalStatus == BookSourceImportItemStatus.HostConflict && item.canKeepBoth) {
                        BookSourceImportDecision.KeepBoth
                    } else {
                        BookSourceImportDecision.UseImport
                    }
                } else {
                    if (item.oldData != null) {
                        BookSourceImportDecision.KeepLocal
                    } else {
                        BookSourceImportDecision.Skip
                    }
                }
                item.copy(isSelected = willSelect, decision = nextDecision)
            }

            willSelect &&
                target.duplicateGroupKey != null &&
                item.duplicateGroupKey == target.duplicateGroupKey -> {
                item.copy(isSelected = false, decision = BookSourceImportDecision.Skip)
            }

            else -> item
        }
    }.toImmutableList()
}

/** 全选时按重复组仅选中每组推荐主项（最高分/最先出现），跳过非法项与次要重复项。 */
internal fun toggleAllBookSourceImportItems(
    items: List<BookSourceImportItemUi>,
    selected: Boolean,
): ImmutableList<BookSourceImportItemUi> {
    if (!selected) {
        return items.map { item ->
            if (!item.isSelectable) {
                item
            } else {
                val fallback = if (item.oldData != null) {
                    BookSourceImportDecision.KeepLocal
                } else {
                    BookSourceImportDecision.Skip
                }
                item.copy(isSelected = false, decision = fallback)
            }
        }.toImmutableList()
    }
    val recommendedByGroup = items
        .filter { it.isSelectable && it.status != BookSourceImportItemStatus.InternalDuplicate }
        .groupBy { it.duplicateGroupKey }
        .mapValues { (_, group) ->
            group.maxWithOrNull(
                compareBy<BookSourceImportItemUi> { it.valueScore }
                    .thenByDescending { -it.originalIndex }
            )?.entryId
        }
    return items.map { item ->
        if (!item.isSelectable) {
            item
        } else {
            val isSecondaryDuplicate = item.status == BookSourceImportItemStatus.InternalDuplicate
            val shouldSelect = !isSecondaryDuplicate &&
                (item.duplicateGroupKey == null ||
                    recommendedByGroup[item.duplicateGroupKey] == item.entryId)
            val nextDecision = when {
                !shouldSelect -> BookSourceImportDecision.Skip
                item.effectiveLocalStatus == BookSourceImportItemStatus.HostConflict && item.canKeepBoth ->
                    BookSourceImportDecision.KeepBoth
                else -> BookSourceImportDecision.UseImport
            }
            item.copy(isSelected = shouldSelect, decision = nextDecision)
        }
    }.toImmutableList()
}

/** 按指定导入状态批量勾选，严格保持同一内部重复组互斥。 */
internal fun selectBookSourceImportStatus(
    items: List<BookSourceImportItemUi>,
    status: BookSourceImportItemStatus,
): ImmutableList<BookSourceImportItemUi> {
    val selectedGroups = hashSetOf<String>()
    return items.map { item ->
        val groupKey = item.duplicateGroupKey
        val matches = item.isSelectable && item.status == status &&
            (groupKey == null || selectedGroups.add(groupKey))
        if (matches) {
            val nextDecision = if (item.effectiveLocalStatus == BookSourceImportItemStatus.HostConflict && item.canKeepBoth) {
                BookSourceImportDecision.KeepBoth
            } else {
                BookSourceImportDecision.UseImport
            }
            item.copy(isSelected = true, decision = nextDecision)
        } else {
            item
        }
    }.map { item ->
        if (item.duplicateGroupKey != null &&
            item.duplicateGroupKey in selectedGroups &&
            item.status != status &&
            item.isSelected
        ) {
            item.copy(isSelected = false, decision = BookSourceImportDecision.Skip)
        } else {
            item
        }
    }.toImmutableList()
}

/** 更新单条导入项的决策，并同步修正勾选状态与同重复组互斥关系。 */
internal fun setBookSourceImportDecision(
    items: List<BookSourceImportItemUi>,
    index: Int,
    requestedDecision: BookSourceImportDecision,
): ImmutableList<BookSourceImportItemUi> {
    val target = items.getOrNull(index) ?: return items.toImmutableList()
    if (!target.isSelectable) return items.toImmutableList()
    val sanitized = requestedDecision
        .takeUnless { target.oldData == null && it == BookSourceImportDecision.KeepLocal }
        .takeUnless { !target.canKeepBoth && it == BookSourceImportDecision.KeepBoth }
        ?: BookSourceImportDecision.Skip
    val select = sanitized.selectsImport()
    return items.mapIndexed { idx, item ->
        when {
            idx == index -> item.copy(isSelected = select, decision = sanitized)
            select &&
                target.duplicateGroupKey != null &&
                item.duplicateGroupKey == target.duplicateGroupKey -> {
                item.copy(isSelected = false, decision = BookSourceImportDecision.Skip)
            }
            else -> item
        }
    }.toImmutableList()
}

/**
 * 对全部可选项批量应用冲突决策：
 * - `KeepLocal` 仅取消所有存在本地冲突的条目（保持无冲突的新增项不变）；
 * - `UseImport` 不自动选中内部重复次要项。
 */
internal fun setBookSourceImportDecisionForAll(
    items: List<BookSourceImportItemUi>,
    requestedDecision: BookSourceImportDecision,
): ImmutableList<BookSourceImportItemUi> = items.map { item ->
    if (!item.isSelectable) {
        item
    } else {
        when (requestedDecision) {
            BookSourceImportDecision.KeepLocal -> {
                if (item.oldData != null) {
                    item.copy(decision = BookSourceImportDecision.KeepLocal, isSelected = false)
                } else {
                    item
                }
            }

            BookSourceImportDecision.UseImport -> {
                if (item.status == BookSourceImportItemStatus.InternalDuplicate) {
                    item.copy(decision = BookSourceImportDecision.Skip, isSelected = false)
                } else {
                    item.copy(decision = BookSourceImportDecision.UseImport, isSelected = true)
                }
            }

            BookSourceImportDecision.KeepBoth -> {
                if (item.status != BookSourceImportItemStatus.InternalDuplicate &&
                    item.oldData != null &&
                    item.canKeepBoth
                ) {
                    item.copy(decision = BookSourceImportDecision.KeepBoth, isSelected = true)
                } else {
                    item.copy(decision = BookSourceImportDecision.Skip, isSelected = false)
                }
            }

            BookSourceImportDecision.Skip -> {
                item.copy(decision = BookSourceImportDecision.Skip, isSelected = false)
            }
        }
    }
}.toImmutableList()

/** 按条目类型循环切换合法的冲突决策。 */
internal fun nextBookSourceImportDecision(
    item: BookSourceImportItemUi,
    current: BookSourceImportDecision?,
): BookSourceImportDecision = when {
    !item.isSelectable -> BookSourceImportDecision.Skip
    item.oldData == null -> when (current) {
        BookSourceImportDecision.UseImport -> BookSourceImportDecision.Skip
        else -> BookSourceImportDecision.UseImport
    }
    item.canKeepBoth -> when (current) {
        BookSourceImportDecision.KeepLocal -> BookSourceImportDecision.UseImport
        BookSourceImportDecision.UseImport -> BookSourceImportDecision.KeepBoth
        BookSourceImportDecision.KeepBoth -> BookSourceImportDecision.Skip
        BookSourceImportDecision.Skip, null -> BookSourceImportDecision.KeepLocal
    }
    else -> when (current) {
        BookSourceImportDecision.KeepLocal -> BookSourceImportDecision.UseImport
        BookSourceImportDecision.UseImport -> BookSourceImportDecision.Skip
        BookSourceImportDecision.KeepBoth,
        BookSourceImportDecision.Skip,
        null -> BookSourceImportDecision.KeepLocal
    }
}

/**
 * 根据最终选择与决策构建待保存书源列表：
 * - `NormalizedConflict`（含选中的内部重复副项）选「使用导入」时沿用本地主键，避免已有书籍与 Cookie/缓存失联；
 * - `HostConflict` 选 `UseImport` 时保留自身主键独立导入，不串写其他局部匹配源的元数据；
 * - `KeepBoth` 时保留导入原始主键并独立新建；
 * - 写入前校验主键非空/合法及无同批重复目标主键。
 */
internal fun prepareBookSourcesForSave(
    state: BookSourceImportUiState.Success,
): BookSourceSavePlan {
    var newCount = 0
    var updateCount = 0
    var keepBothCount = 0
    var skippedCount = 0
    val prepared = mutableListOf<BookSource>()

    state.items.forEach { wrapper ->
        val decision = wrapper.decision
        val shouldImport = wrapper.isSelectable && wrapper.isSelected && decision.selectsImport()
        if (!shouldImport) {
            skippedCount++
            return@forEach
        }
        val effectiveStatus = wrapper.effectiveLocalStatus
        val isHostConflict = effectiveStatus == BookSourceImportItemStatus.HostConflict
        val isKeepBoth = decision == BookSourceImportDecision.KeepBoth &&
            wrapper.oldData != null &&
            wrapper.canKeepBoth
        val inheritsLocalTarget = !isKeepBoth && !isHostConflict && wrapper.oldData != null
        val copy = wrapper.data.copy().apply {
            if (inheritsLocalTarget) {
                wrapper.oldData.let { old ->
                    if (effectiveStatus == BookSourceImportItemStatus.NormalizedConflict) {
                        bookSourceUrl = old.bookSourceUrl
                    }
                    if (state.keepOriginalName) bookSourceName = old.bookSourceName
                    if (state.keepOriginalGroup) bookSourceGroup = old.bookSourceGroup
                    if (state.keepOriginalEnable) {
                        enabled = old.enabled
                        enabledExplore = old.enabledExplore
                    }
                    customOrder = old.customOrder
                }
            }
            state.customGroup?.let { group ->
                bookSourceGroup = if (state.isAddGroup) {
                    linkedSetOf<String>().apply {
                        bookSourceGroup?.splitNotBlank(AppPattern.splitGroupRegex)?.let(::addAll)
                        add(group)
                    }.joinToString(",")
                } else {
                    group
                }
            }
        }
        if (copy.bookSourceUrl.isBlank() || isInvalidBookSourceImportPattern(copy.bookSourceUrl)) {
            return BookSourceSavePlan.InvalidTargetUrls
        }
        prepared += copy
        when {
            isKeepBoth || (isHostConflict && wrapper.oldData != null) -> keepBothCount++
            inheritsLocalTarget -> updateCount++
            else -> newCount++
        }
    }

    val duplicateTargets = prepared.groupingBy { it.bookSourceUrl }.eachCount()
        .filterValues { it > 1 }
        .keys
    if (duplicateTargets.isNotEmpty()) {
        return BookSourceSavePlan.DuplicateTargetUrls(duplicateTargets)
    }
    return BookSourceSavePlan.Ready(
        sources = prepared,
        newCount = newCount,
        updateCount = updateCount,
        keepBothCount = keepBothCount,
        skippedCount = skippedCount,
    )
}
