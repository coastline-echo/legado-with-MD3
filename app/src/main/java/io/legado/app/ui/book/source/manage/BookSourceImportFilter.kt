package io.legado.app.ui.book.source.manage

import io.legado.app.domain.usecase.BookSourceImportItemStatus

/**
 * 导入预览列表的状态筛选分类（纯视图层，不改变任何勾选/决策状态）。
 */
enum class BookSourceImportStatusFilter {
    All,
    New,
    Update,
    Conflict,
    InternalDuplicate,
    Invalid,
}

/** 需要人工确认的冲突类状态。 */
private val conflictStatuses = setOf(
    BookSourceImportItemStatus.NormalizedConflict,
    BookSourceImportItemStatus.RawSourceKeyConflict,
    BookSourceImportItemStatus.HostConflict,
    BookSourceImportItemStatus.IncompleteImport,
    BookSourceImportItemStatus.IncompleteLocal,
)

/** 禁止导入的非法类状态。 */
private val invalidStatuses = setOf(
    BookSourceImportItemStatus.InvalidUrl,
    BookSourceImportItemStatus.InvalidPattern,
    BookSourceImportItemStatus.MissingSourceKey,
)

/** 判断单条导入项是否命中状态分类；「同批重复」按重复组标识判定，保证整组可见。 */
internal fun matchesBookSourceImportFilter(
    item: BookSourceImportItemUi,
    filter: BookSourceImportStatusFilter,
): Boolean = when (filter) {
    BookSourceImportStatusFilter.All -> true
    BookSourceImportStatusFilter.New -> item.status == BookSourceImportItemStatus.New
    // 「更新」同时覆盖本地已有且无需更新的条目，避免这类条目在筛选后消失
    BookSourceImportStatusFilter.Update -> item.status == BookSourceImportItemStatus.Update ||
        item.status == BookSourceImportItemStatus.Existing
    BookSourceImportStatusFilter.Conflict -> item.status in conflictStatuses
    BookSourceImportStatusFilter.InternalDuplicate ->
        item.status == BookSourceImportItemStatus.InternalDuplicate ||
            item.duplicateGroupKey != null
    BookSourceImportStatusFilter.Invalid -> item.status in invalidStatuses
}

/** 名称或地址命中搜索词（忽略大小写与首尾空格）。 */
internal fun matchesBookSourceImportQuery(
    item: BookSourceImportItemUi,
    query: String,
): Boolean {
    val normalized = query.trim()
    if (normalized.isBlank()) return true
    return item.data.bookSourceName.contains(normalized, ignoreCase = true) ||
        item.data.bookSourceUrl.contains(normalized, ignoreCase = true)
}

/** 直接保留条目身份，展示排序和筛选都不能改变回调所指的原始行。 */
internal fun filterBookSourceImportItems(
    items: List<BookSourceImportItemUi>,
    filter: BookSourceImportStatusFilter,
    query: String,
): List<BookSourceImportItemUi> = items.filter {
    matchesBookSourceImportFilter(it, filter) && matchesBookSourceImportQuery(it, query)
}

/** 统计命中指定状态分类的条目数（忽略搜索词），用于筛选 Chip 上的数量。 */
internal fun countBookSourceImportFilter(
    items: List<BookSourceImportItemUi>,
    filter: BookSourceImportStatusFilter,
): Int = items.count { matchesBookSourceImportFilter(it, filter) }
