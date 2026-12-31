package io.legado.app.feature.booksource.dedup

import io.legado.app.domain.usecase.BookSourceMatchLevel
import io.legado.app.domain.usecase.BookSourceMatchType
import kotlinx.collections.immutable.persistentListOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BookSourceDedupSelectionPolicyTest {

    @Test
    fun `automatic selection requires verified results`() {
        val ready = BookSourceDedupUiState(initialLoading = false, hasScanRecord = true)
        assertTrue(ready.canUseRecommendations)
        assertTrue(!ready.copy(scanning = true).canUseRecommendations)
        assertTrue(!ready.copy(verifying = true).canUseRecommendations)
        assertTrue(!ready.copy(resultsStale = true).canUseRecommendations)
        assertTrue(!ready.copy(scanAlgorithmOutdated = true).canUseRecommendations)
    }

    @Test
    fun `recommended member in any overlapping group is never redundant`() {
        val ab = group("ab", BookSourceMatchType.SimilarStructure, BookSourceMatchLevel.WeakHint, false, "a", "b")
        val bc = group("bc", BookSourceMatchType.SimilarName, BookSourceMatchLevel.WeakHint, false, "b", "c")
        assertEquals(setOf("c"), selectRedundantKeepingRecommended(listOf(ab, bc)))
    }

    @Test
    fun `group identity preserves custom key boundaries`() {
        val type = BookSourceMatchType.SimilarName
        assertTrue(stableCandidateGroupId(type, listOf("a", "b|c")) != stableCandidateGroupId(type, listOf("a|b", "c")))
        assertEquals(stableCandidateGroupId(type, listOf("b", "a")), stableCandidateGroupId(type, listOf("a", "b")))
    }

    @Test
    fun emptyStateDistinguishesMissingIncompleteCompletedAndOutdatedScans() {
        val initial = BookSourceDedupUiState(initialLoading = false)
        val complete = initial.copy(hasScanRecord = true)
        val interrupted = complete.copy(scanIncomplete = true)
        assertEquals(DedupEmptyReason.NotScanned, initial.emptyReason)
        assertEquals(DedupEmptyReason.NoDuplicates, complete.emptyReason)
        assertEquals(DedupEmptyReason.Incomplete, interrupted.emptyReason)
        assertEquals(DedupEmptyReason.AlgorithmOutdated, interrupted.copy(scanAlgorithmOutdated = true).emptyReason)
    }

    @Test
    fun clearFiltersRestoresHiddenResultsAndKeepsSort() {
        val ignored = group("a", BookSourceMatchType.SimilarName, BookSourceMatchLevel.WeakHint, true, "a", "b")
        val state = BookSourceDedupUiState(
            groups = persistentListOf(ignored),
            searchQuery = "missing",
            filter = BookSourceMatchType.SameBaseAddress,
            enabledFilter = BookSourceEnabledFilter.Disabled,
            sort = BookSourceDedupSort.Name,
        )
        assertTrue(state.visibleGroups.isEmpty())
        assertEquals(DedupEmptyReason.Filtered, state.emptyReason)
        val cleared = state.withClearedFilters()
        assertEquals(state.groups, cleared.visibleGroups)
        assertEquals(state.sort, cleared.sort)
    }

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

    @Test
    fun `selectRedundantKeepingRecommended excludes recommended and retained sources`() {
        val group = BookSourceDedupGroupUi(
            groupId = "g1",
            matchType = BookSourceMatchType.SameBaseAddress,
            level = BookSourceMatchLevel.Determined,
            recommendedUrl = "https://a.example",
            sources = persistentListOf(
                BookSourceDedupSourceUi(
                    sourceUrl = "https://a.example",
                    name = "推荐项",
                    isRecommended = true,
                ),
                BookSourceDedupSourceUi(
                    sourceUrl = "https://b.example",
                    name = "受保护项",
                    isRetained = true,
                ),
                BookSourceDedupSourceUi(
                    sourceUrl = "https://c.example",
                    name = "冗余项",
                ),
            ),
        )

        assertEquals(
            setOf("https://c.example"),
            selectRedundantKeepingRecommended(listOf(group)),
        )
    }

    @Test
    fun `selectRedundantKeepingRecommended skips groups without redundant sources`() {
        val onlyRecommended = group(
            "g1",
            BookSourceMatchType.SameBaseAddress,
            BookSourceMatchLevel.Determined,
            isIgnored = false,
            "https://a.example",
        )
        val allProtected = BookSourceDedupGroupUi(
            groupId = "g2",
            matchType = BookSourceMatchType.SameBaseAddress,
            level = BookSourceMatchLevel.HighlySuspected,
            recommendedUrl = "https://b.example",
            sources = persistentListOf(
                BookSourceDedupSourceUi(
                    sourceUrl = "https://b.example",
                    name = "推荐项",
                    isRecommended = true,
                ),
                BookSourceDedupSourceUi(
                    sourceUrl = "https://b2.example",
                    name = "受保护项",
                    isRetained = true,
                ),
            ),
        )

        assertTrue(
            selectRedundantKeepingRecommended(listOf(onlyRecommended, allProtected)).isEmpty()
        )
    }

    @Test
    fun `selectRedundantKeepingRecommended only considers visible filtered groups`() {
        val visible = group(
            "g1",
            BookSourceMatchType.SameBaseAddress,
            BookSourceMatchLevel.Determined,
            isIgnored = false,
            "https://a.example",
            "https://a.example/",
        )
        val ignored = group(
            "g2",
            BookSourceMatchType.SimilarName,
            BookSourceMatchLevel.WeakHint,
            isIgnored = true,
            "https://b.example",
            "https://b2.example",
        )

        val filtered = filterAndSortDedupGroups(
            groups = listOf(visible, ignored),
            query = "",
            matchFilter = null,
            enabledFilter = BookSourceEnabledFilter.All,
            sort = BookSourceDedupSort.DuplicateCount,
            showIgnored = false,
        )

        assertEquals(
            setOf("https://a.example/"),
            selectRedundantKeepingRecommended(filtered),
        )
    }
}
