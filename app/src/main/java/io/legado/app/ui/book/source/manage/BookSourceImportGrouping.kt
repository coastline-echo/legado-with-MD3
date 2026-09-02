package io.legado.app.ui.book.source.manage

import io.legado.app.utils.bookSourceImportDuplicateKey
import io.legado.app.utils.normalizeBookSourceUrl
import io.legado.app.utils.normalizeSearchUrlHint
import java.util.Locale

data class BookSourceImportDisplayEntry(
    val index: Int,
    val name: String,
    val url: String,
    val searchUrl: String?,
)

/**
 * 按名称、书源地址和搜索地址构建导入预览的连续展示组。
 * 使用并查集合并有任一关系的条目，避免同一批导入项被拆成多个视觉分组。
 */
fun groupBookSourceImportDisplay(entries: List<BookSourceImportDisplayEntry>): List<List<Int>> {
    val parent = IntArray(entries.size) { it }
    fun find(value: Int): Int {
        var root = value
        while (parent[root] != root) root = parent[root]
        var current = value
        while (parent[current] != current) {
            val next = parent[current]
            parent[current] = root
            current = next
        }
        return root
    }
    fun union(first: Int, second: Int) {
        val a = find(first)
        val b = find(second)
        if (a != b) parent[b] = a
    }
    val firstByKey = hashMapOf<String, Int>()
    entries.forEachIndexed { position, entry ->
        entry.displayKeys().forEach { key ->
            firstByKey[key]?.let { union(position, it) } ?: run { firstByKey[key] = position }
        }
    }
    return entries.indices.groupBy(::find).values.map { group ->
        group.map { position -> entries[position].index }
    }
}

private fun BookSourceImportDisplayEntry.displayKeys(): Set<String> = buildSet {
    normalizeImportDisplayName(name)?.let(::add)
    url.takeIf(String::isNotBlank)?.let { add("url:${bookSourceImportDuplicateKey(it)}") }
    normalizeSearchUrlHint(searchUrl, url)?.let {
        add("search:$it")
    }
}

fun normalizeImportDisplayName(value: String): String? = value
    .filterNot { it.isWhitespace() || it.isISOControl() }
    .lowercase(Locale.ROOT)
    .takeIf(String::isNotEmpty)
