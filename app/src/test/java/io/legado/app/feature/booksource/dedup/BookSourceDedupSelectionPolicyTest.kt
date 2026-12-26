package io.legado.app.feature.booksource.dedup

import io.legado.app.domain.usecase.BookSourceMatchLevel
import io.legado.app.domain.usecase.BookSourceMatchType
import kotlinx.collections.immutable.persistentListOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BookSourceDedupSelectionPolicyTest {

    private fun group(
        id: String,
        type: BookSourceMatchType,
        level: BookSourceMatchLevel,
        isIgnored: Boolean = false,
        vararg urls: String,
    ) = BookSourceDedupGroupUi(
        groupId = id,
        matchType = type,
        level = level,
        isIgnored = isIgnored,
        recommendedUrl = urls.first(),
        sources = persistentListOf(
            *urls.mapIndexed { idx, url ->
                BookSourceDedupSourceUi(
                    sourceUrl = url,
                    name = "源-$url",
                    enabled = idx % 2 == 0,
                    isRecommended = idx == 0,
                    score = 100 - idx * 10,
                )
            }.toTypedArray()
        ),
    )

    @Test
    fun `partitionRetainedForDelete skips retained sources while keeping others deletable`() {
        val result = partitionRetainedForDelete(
            requestedUrls = setOf("a", "b", "c"),
            retainedUrls = setOf("b", "d"),
        )
        assertEquals(setOf("a", "c"), result.deletableUrls)
        assertEquals(setOf("b"), result.skippedRetainedUrls)

        val allProtected = partitionRetainedForDelete(
            requestedUrls = setOf("b"),
            retainedUrls = setOf("b", "d"),
        )
        assertTrue(allProtected.deletableUrls.isEmpty())
        assertEquals(setOf("b"), allProtected.skippedRetainedUrls)
    }

    @Test
    fun `filterAndSortDedupGroups respects ignored flag match filter and enabled filter`() {
        val g1 = group(
            "g1",
            BookSourceMatchType.SameBaseAddress,
            BookSourceMatchLevel.Determined,
            isIgnored = false,
            "https://a.example",
            "https://a.example/",
        )
        val g2 = group(
            "g2",
            BookSourceMatchType.SimilarName,
            BookSourceMatchLevel.WeakHint,
            isIgnored = true,
            "https://b.example",
            "https://b2.example",
        )

        val defaultVisible = filterAndSortDedupGroups(
            groups = listOf(g2, g1),
            query = "",
            matchFilter = null,
            enabledFilter = BookSourceEnabledFilter.All,
            sort = BookSourceDedupSort.DuplicateCount,
            showIgnored = false,
        )
        assertEquals(listOf("g1"), defaultVisible.map { it.groupId })

        val withIgnored = filterAndSortDedupGroups(
            groups = listOf(g2, g1),
            query = "",
            matchFilter = null,
            enabledFilter = BookSourceEnabledFilter.All,
            sort = BookSourceDedupSort.DuplicateCount,
            showIgnored = true,
        )
        assertEquals(listOf("g1", "g2"), withIgnored.map { it.groupId })

        val disabledOnly = filterAndSortDedupGroups(
            groups = listOf(g1, g2),
            query = "",
            matchFilter = BookSourceMatchType.SameBaseAddress,
            enabledFilter = BookSourceEnabledFilter.Disabled,
            sort = BookSourceDedupSort.Name,
            showIgnored = false,
        )
        assertEquals(listOf("https://a.example/"), disabledOnly.single().sources.map { it.sourceUrl })
    }

    @Test
    fun `filterAndSortDedupGroups matches both primary type and secondary evidence`() {
        val primarySearch = group(
            "g-search",
            BookSourceMatchType.SameSearchEntry,
            BookSourceMatchLevel.WeakHint,
            isIgnored = false,
            "https://s1.example",
            "https://s2.example",
        )
        val baseWithSearchEvidence = BookSourceDedupGroupUi(
            groupId = "g-base",
            matchType = BookSourceMatchType.SameBaseAddress,
            level = BookSourceMatchLevel.HighlySuspected,
            recommendedUrl = "https://b1.example",
            sources = persistentListOf(
                BookSourceDedupSourceUi(
                    sourceUrl = "https://b1.example",
                    name = "Base1",
                    evidenceTypes = persistentListOf(
                        BookSourceMatchType.SameBaseAddress,
                        BookSourceMatchType.SameSearchEntry,
                    ),
                ),
                BookSourceDedupSourceUi(
                    sourceUrl = "https://b2.example",
                    name = "Base2",
                    evidenceTypes = persistentListOf(
                        BookSourceMatchType.SameBaseAddress,
                        BookSourceMatchType.SameSearchEntry,
                    ),
                ),
            ),
        )
        val unrelated = group(
            "g-name",
            BookSourceMatchType.SimilarName,
            BookSourceMatchLevel.WeakHint,
            isIgnored = false,
            "https://n1.example",
            "https://n2.example",
        )

        val matched = filterAndSortDedupGroups(
            groups = listOf(primarySearch, baseWithSearchEvidence, unrelated),
            query = "",
            matchFilter = BookSourceMatchType.SameSearchEntry,
            enabledFilter = BookSourceEnabledFilter.All,
            sort = BookSourceDedupSort.DuplicateCount,
            showIgnored = false,
        )

        assertEquals(setOf("g-search", "g-base"), matched.map { it.groupId }.toSet())
    }
}
