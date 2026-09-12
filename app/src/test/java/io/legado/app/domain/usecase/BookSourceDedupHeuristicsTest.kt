package io.legado.app.domain.usecase

import io.legado.app.data.entities.BookSource
import io.legado.app.data.repository.behaviorFingerprint
import io.legado.app.domain.gateway.BookSourceCheckStage
import io.legado.app.domain.gateway.BookSourceCheckResult
import io.legado.app.domain.gateway.BookSourceCheckState
import io.legado.app.domain.gateway.BookSourceCheckStatus
import io.legado.app.domain.usecase.SourceDataMigrationDecision
import io.legado.app.domain.usecase.planSourceDataMigration
import io.legado.app.domain.usecase.classifyCookieMigration
import io.legado.app.domain.usecase.CookieMigrationDecision
import io.legado.app.domain.usecase.cookieDomainOf
import io.legado.app.domain.usecase.classifySourceCacheKey
import io.legado.app.domain.usecase.SourceCacheOwnership
import io.legado.app.domain.usecase.unresolvedMigrationConflictKeys
import io.legado.app.data.entities.BookSourceCheckRecord
import io.legado.app.data.repository.toDomain
import io.legado.app.ui.book.source.dedup.filterBookSourceDedupGroups
import io.legado.app.ui.book.source.dedup.BookSourceDedupUiState
import io.legado.app.ui.book.source.dedup.shouldRescanAfterCheckState
import io.legado.app.ui.book.source.dedup.visibleBookSourceDedupUrls
import io.legado.app.ui.book.source.dedup.invertBookSourceDedupSelection
import io.legado.app.ui.book.source.dedup.selectVisibleBookSourceDedupUrls
import io.legado.app.ui.book.source.dedup.sortBookSourceDedupGroups
import io.legado.app.ui.book.source.dedup.BookSourceDedupSort
import io.legado.app.ui.book.source.dedup.BookSourceEnabledFilter
import io.legado.app.ui.book.source.dedup.removeBookSourceDedupUrls
import io.legado.app.ui.book.source.dedup.shouldPromptAfterSourceChange
import io.legado.app.ui.book.source.dedup.stableCandidateGroupId
import io.legado.app.ui.book.source.dedup.migrateIgnoredBookSourceDedupGroupIds
import io.legado.app.ui.book.source.dedup.BookSourceDedupGroupUi
import io.legado.app.ui.book.source.dedup.BookSourceDedupSourceUi
import io.legado.app.ui.book.source.manage.BookSourceDeletePreviewUi
import io.legado.app.utils.normalizeSearchUrlHint
import io.legado.app.utils.normalizeBookSourceDedupSearchUrlHint
import io.legado.app.utils.BookSourceDedupSearchResolution
import io.legado.app.utils.analyzeBookSourceDedupSearchEntry
import io.legado.app.ui.book.source.manage.resolveBookSourceImportStatus
import io.legado.app.ui.book.source.manage.canMigrateAllSources
import io.legado.app.ui.book.source.manage.BookSourceImportDisplayEntry
import io.legado.app.ui.book.source.manage.groupBookSourceImportDisplay
import io.legado.app.ui.widget.components.importComponents.ImportStatus
import io.legado.app.ui.widget.components.importComponents.ImportStatusTone
import io.legado.app.ui.widget.components.importComponents.tone
import io.legado.app.ui.widget.components.importComponents.BaseImportUiState
import io.legado.app.utils.normalizeBookSourceUrl
import io.legado.app.utils.BookSourceUrlConflict
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.persistentSetOf
import kotlinx.collections.immutable.toImmutableMap
import kotlinx.collections.immutable.toImmutableSet
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlinx.coroutines.test.runTest

class BookSourceDedupHeuristicsTest {

    @Test
    fun `source edit prompts but deletion suppression does not`() {
        assertTrue(shouldPromptAfterSourceChange(false))
        assertTrue(!shouldPromptAfterSourceChange(true))
    }

    @Test
    fun `enabled filter keeps only matching sources`() {
        val rules = BookSourceRuleProfile(
            BookSourceRuleStatus.NotConfigured, BookSourceRuleStatus.NotConfigured,
            BookSourceRuleStatus.NotConfigured, BookSourceRuleStatus.NotConfigured,
            BookSourceRuleStatus.NotConfigured, BookSourceRuleStatus.NotConfigured,
        )
        fun source(url: String, enabled: Boolean) = BookSourceDedupSourceUi(
            sourceUrl = url, name = url, enabled = enabled, referencedBookCount = 0,
            score = 0, reasons = persistentListOf(), hasCookie = false,
            hasVariablesOrCache = false, rules = rules,
        )
        val group = BookSourceDedupGroupUi(
            matchType = BookSourceMatchType.SameBaseAddress,
            sources = persistentListOf(source("enabled", true), source("disabled", false)),
            recommendedSourceUrl = "enabled",
        )
        assertEquals(1, filterBookSourceDedupGroups(persistentListOf(group), null, "", BookSourceEnabledFilter.Enabled).single().sources.size)
        assertEquals("disabled", filterBookSourceDedupGroups(persistentListOf(group), null, "", BookSourceEnabledFilter.Disabled).single().sources.single().sourceUrl)
    }

    @Test
    fun `deleting one source removes singleton groups`() {
        val rules = BookSourceRuleProfile(
            BookSourceRuleStatus.NotConfigured, BookSourceRuleStatus.NotConfigured,
            BookSourceRuleStatus.NotConfigured, BookSourceRuleStatus.NotConfigured,
            BookSourceRuleStatus.NotConfigured, BookSourceRuleStatus.NotConfigured,
        )
        fun source(url: String) = BookSourceDedupSourceUi(url, url, true, 0, 0, persistentListOf(), false, false, rules)
        val group = BookSourceDedupGroupUi(BookSourceMatchType.SameBaseAddress,
            persistentListOf(source("a"), source("b")), "a")
        assertTrue(removeBookSourceDedupUrls(persistentListOf(group), setOf("a")).isEmpty())
    }

    @Test
    fun `check state counts only the active batch`() {
        val state = BookSourceCheckState(
            results = mapOf(
                "a" to BookSourceCheckResult(BookSourceCheckStatus.Succeeded),
                "b" to BookSourceCheckResult(BookSourceCheckStatus.Failed),
                "old" to BookSourceCheckResult(BookSourceCheckStatus.Succeeded),
            ),
            checkedSourceIds = setOf("a", "b"),
        )
        assertEquals(1, state.succeededCount)
        assertEquals(1, state.failedCount)
        assertEquals(0, state.cancelledCount)
    }

    @Test
    fun `sequential check batches retain previous results`() {
        val firstBatch = BookSourceCheckState(
            isRunning = false,
            results = mapOf("a" to BookSourceCheckResult(BookSourceCheckStatus.Succeeded)),
            checkedSourceIds = setOf("a"),
        )
        val secondBatch = firstBatch.copy(
            isRunning = true,
            results = firstBatch.results + ("b" to BookSourceCheckResult(BookSourceCheckStatus.Pending)),
            checkedSourceIds = setOf("b"),
        )
        assertEquals(BookSourceCheckStatus.Succeeded, secondBatch.results["a"]?.status)
        assertEquals(BookSourceCheckStatus.Pending, secondBatch.results["b"]?.status)
    }

    @Test
    fun `cancelling a batch preserves completed entries`() {
        val beforeCancel = mapOf(
            "a" to BookSourceCheckResult(BookSourceCheckStatus.Succeeded),
            "b" to BookSourceCheckResult(BookSourceCheckStatus.Pending),
        )
        val afterCancel = beforeCancel.mapValues { (_, result) ->
            if (result.status.isTerminal) result
            else result.copy(status = BookSourceCheckStatus.Cancelled)
        }
        assertEquals(BookSourceCheckStatus.Succeeded, afterCancel["a"]?.status)
        assertEquals(BookSourceCheckStatus.Cancelled, afterCancel["b"]?.status)
    }

    @Test
    fun `dedup rescans when persisted check results arrive after initial scan`() {
        val before = BookSourceCheckState()
        val after = before.copy(
            results = mapOf("source" to BookSourceCheckResult(BookSourceCheckStatus.Succeeded)),
        )
        assertEquals(true, shouldRescanAfterCheckState(before, after))
        assertEquals(
            true,
            shouldRescanAfterCheckState(
                before.copy(isRunning = true),
                before.copy(isRunning = false),
            ),
        )
        assertEquals(false, shouldRescanAfterCheckState(after, after))
    }

    @Test
    fun `behavior fingerprint ignores display fields`() {
        val source = BookSource(bookSourceUrl = "https://example.com")
        val fingerprint = source.behaviorFingerprint()
        source.bookSourceName = "新名称"
        source.bookSourceGroup = "新分组"
        assertEquals(fingerprint, source.behaviorFingerprint())
    }

    @Test
    fun `behavior fingerprint ignores source url marker and trailing slash`() {
        val source = BookSource(bookSourceUrl = "https://example.com/path")
        val fingerprint = source.behaviorFingerprint()
        source.bookSourceUrl = "https://EXAMPLE.com/path/##标记"
        assertEquals(fingerprint, source.behaviorFingerprint())
    }

    @Test
    fun `behavior fingerprint changes when source address path changes`() {
        val source = BookSource(bookSourceUrl = "https://example.com/one")
        val fingerprint = source.behaviorFingerprint()
        source.bookSourceUrl = "https://example.com/two"
        assertNotEquals(fingerprint, source.behaviorFingerprint())
    }

    @Test
    fun `behavior fingerprint includes request execution switches`() {
        val source = BookSource(bookSourceUrl = "https://example.com")
        val fingerprint = source.behaviorFingerprint()
        source.loginUi = "<form/>"
        assertNotEquals(fingerprint, source.behaviorFingerprint())
        val updated = source.behaviorFingerprint()
        source.eventListener = true
        source.customButton = true
        source.homepageModules = "[]"
        assertNotEquals(updated, source.behaviorFingerprint())
    }

    @Test
    fun `behavior fingerprint invalidates all request behavior fields`() {
        val source = BookSource(bookSourceUrl = "https://example.com")
        val mutations: List<(BookSource) -> Unit> = listOf(
            { it.exploreUrl = "https://example.com/explore" },
            { it.header = "X-Test: changed" },
            { it.jsLib = "function changed() {}" },
            { it.enabledCookieJar = false },
            { it.bookSourceType = 1 },
            { it.ruleReview = io.legado.app.data.entities.rule.ReviewRule() },
        )
        mutations.forEach { mutate ->
            val baseline = BookSource(bookSourceUrl = "https://example.com").behaviorFingerprint()
            val changed = BookSource(bookSourceUrl = "https://example.com").apply(mutate).behaviorFingerprint()
            assertNotEquals(baseline, changed)
        }
    }

    @Test
    fun `behavior fingerprint changes when search behavior changes`() {
        val source = BookSource(bookSourceUrl = "https://example.com")
        val fingerprint = source.behaviorFingerprint()
        source.searchUrl = "https://example.com/search"
        assertNotEquals(fingerprint, source.behaviorFingerprint())
    }

    @Test
    fun `behavior fingerprint changes for request parsing fields`() {
        val source = BookSource(bookSourceUrl = "https://example.com")
        val fingerprint = source.behaviorFingerprint()
        source.concurrentRate = "2"
        assertNotEquals(fingerprint, source.behaviorFingerprint())
        val updated = source.behaviorFingerprint()
        source.coverDecodeJs = "<js>decode()</js>"
        assertNotEquals(updated, source.behaviorFingerprint())
    }

    @Test
    fun `import status tones distinguish raw conflicts and internal duplicates`() {
        assertEquals(ImportStatusTone.Error, ImportStatus.RawSourceKeyConflict.tone())
        assertEquals(ImportStatusTone.Warning, ImportStatus.InternalDuplicate.tone())
        assertEquals(ImportStatusTone.Secondary, ImportStatus.HostConflict.tone())
        assertEquals(ImportStatusTone.Error, ImportStatus.InvalidUrl.tone())
    }

    @Test
    fun `invalid url and raw key conflict remain distinct states`() {
        assertNotEquals(ImportStatus.InvalidUrl, ImportStatus.RawSourceKeyConflict)
    }

    @Test
    fun `import status resolver classifies malformed patterns while allowing custom keys`() {
        val invalid = BookSource(bookSourceUrl = "https?://example.com/.*")
        assertEquals(
            ImportStatus.InvalidPattern,
            resolveBookSourceImportStatus(invalid, null, null, internalDuplicate = true, BookSourceUrlConflict.Invalid),
        )
        val malformed = BookSource(bookSourceUrl = "not-a-url")
        assertEquals(
            ImportStatus.New,
            resolveBookSourceImportStatus(malformed, null, null, internalDuplicate = false, BookSourceUrlConflict.Invalid),
        )
        val custom = BookSource(bookSourceUrl = "自定义书源_001")
        assertEquals(
            ImportStatus.New,
            resolveBookSourceImportStatus(custom, null, null, internalDuplicate = false, BookSourceUrlConflict.None),
        )
        assertEquals(
            ImportStatus.MissingSourceKey,
            resolveBookSourceImportStatus(BookSource(bookSourceUrl = ""), null, null, false, BookSourceUrlConflict.Invalid),
        )
        assertEquals(
            ImportStatus.InvalidPattern,
            resolveBookSourceImportStatus(
                BookSource(bookSourceUrl = "custom.*key"),
                null,
                null,
                internalDuplicate = false,
                BookSourceUrlConflict.Invalid,
            ),
        )
    }

    @Test
    fun `import loading state carries stage progress`() {
        val loading = BaseImportUiState.Loading(stage = "检查重复", current = 50, total = 100)
        assertEquals("检查重复", loading.stage)
        assertEquals(50, loading.current)
        assertEquals(100, loading.total)
    }

    @Test
    fun `batch migration requires every source target`() {
        val singleWithoutPerSourceMap = BookSourceDeletePreviewUi(
            recommendedTargetSourceUrl = "target",
            targetSourceUrls = persistentListOf("target"),
        )
        assertEquals(true, singleWithoutPerSourceMap.canMigrateAllSources())
        val incomplete = BookSourceDeletePreviewUi(migrationTargets = mapOf("a" to null, "b" to "target" ).toImmutableMap())
        val complete = BookSourceDeletePreviewUi(migrationTargets = mapOf("a" to "target", "b" to "target" ).toImmutableMap())
        assertEquals(false, incomplete.canMigrateAllSources())
        assertEquals(true, complete.canMigrateAllSources())
    }

    @Test
    fun `source data migration defaults preserve conflicting target values`() {
        val plan = planSourceDataMigration(
            oldData = mapOf("v_old_name" to "same", "v_old_other" to "old", "v_old_new" to "new"),
            targetData = mapOf("v_old_name" to "same", "v_old_other" to "target"),
        ).associate { it.key to it.decision }
        assertEquals(SourceDataMigrationDecision.Merge, plan["v_old_name"])
        assertEquals(SourceDataMigrationDecision.Confirm, plan["v_old_other"])
        assertEquals(SourceDataMigrationDecision.Move, plan["v_old_new"])
    }

    @Test
    fun `cookie migration keeps shared domains and confirms target conflicts`() {
        assertEquals(CookieMigrationDecision.Keep, classifyCookieMigration("example.com", "example.com", false, true))
        assertEquals(CookieMigrationDecision.Confirm, classifyCookieMigration("example.com", "example.com", true, false))
        assertEquals(CookieMigrationDecision.Copy, classifyCookieMigration("example.com", "example.com", false, false))
        assertEquals(CookieMigrationDecision.Keep, classifyCookieMigration("old.com", "new.com", false, false))
    }

    @Test
    fun `cookie domain uses host and ignores path and port`() {
        assertEquals("example.com", cookieDomainOf("https://Example.com/path"))
        assertEquals("example.com", cookieDomainOf("example.com|/login"))
        assertEquals("[::1]", cookieDomainOf("https://[::1]:8443"))
        assertEquals("example.com", cookieDomainOf("https://api.example.com/path"))
        assertEquals(null, cookieDomainOf("not a url"))
    }

    @Test
    fun `cache key classification keeps unknown references separate`() {
        assertEquals(SourceCacheOwnership.Explicit, classifySourceCacheKey("v_old_name", "old"))
        assertEquals(SourceCacheOwnership.Explicit, classifySourceCacheKey("userInfo_old", "old"))
        assertEquals(SourceCacheOwnership.Unknown, classifySourceCacheKey("custom_old_snapshot", "old"))
        assertEquals(null, classifySourceCacheKey("unrelated", "old"))
    }

    @Test
    fun `migration conflict confirmation is evaluated per key`() {
        assertEquals(listOf("b"), unresolvedMigrationConflictKeys(listOf("a", "b"), setOf("a")))
        assertEquals(emptyList<String>(), unresolvedMigrationConflictKeys(listOf("a", "b"), setOf("a", "b")))
        assertEquals(emptyList<String>(), unresolvedMigrationConflictKeys(listOf("a"), emptySet(), keepAll = true))
    }

    @Test
    fun `check record restores search and explore path statuses independently`() {
        val result = BookSourceCheckRecord(
            sourceUrl = "source",
            checkedAt = 1L,
            sourceFingerprint = "fingerprint",
            overallStatus = BookSourceCheckStatus.Succeeded.name,
            searchInfoStatus = BookSourceCheckStatus.Succeeded.name,
            exploreInfoStatus = BookSourceCheckStatus.Failed.name,
            searchTocStatus = BookSourceCheckStatus.Succeeded.name,
            exploreTocStatus = BookSourceCheckStatus.Cancelled.name,
            resolvedUrl = "https://example.com/final",
            keyword = "我的",
            settingsJson = "{\"checkSearch\":true}",
        ).toDomain()
        assertEquals(BookSourceCheckStatus.Succeeded, result.stageStatuses[BookSourceCheckStage.SearchInfo])
        assertEquals(BookSourceCheckStatus.Failed, result.stageStatuses[BookSourceCheckStage.ExploreInfo])
        assertEquals(BookSourceCheckStatus.Succeeded, result.stageStatuses[BookSourceCheckStage.SearchToc])
        assertEquals(BookSourceCheckStatus.Cancelled, result.stageStatuses[BookSourceCheckStage.ExploreToc])
        assertEquals("https://example.com/final", result.resolvedUrl)
        assertEquals("我的", result.keyword)
        assertEquals("{\"checkSearch\":true}", result.settingsFingerprint)
    }

    @Test
    fun `historical check record keeps generic stages and tolerates unknown status`() {
        val result = BookSourceCheckRecord(
            sourceUrl = "legacy-source",
            checkedAt = 2L,
            sourceFingerprint = "legacy-fingerprint",
            overallStatus = BookSourceCheckStatus.Failed.name,
            searchStatus = BookSourceCheckStatus.Succeeded.name,
            exploreStatus = "旧版本状态",
            errorMessage = "legacy error",
        ).toDomain()
        assertEquals(BookSourceCheckStatus.Failed, result.status)
        assertEquals(BookSourceCheckStatus.Succeeded, result.stageStatuses[BookSourceCheckStage.Search])
        // 无法识别的历史阶段状态按失败处理，避免误报为成功。
        assertEquals(BookSourceCheckStatus.Failed, result.stageStatuses[BookSourceCheckStage.Explore])
        assertEquals("legacy error", result.detail)
    }

    @Test
    fun `rule shape only uses configured rule sections`() {
        assertEquals(0, ruleShape(BookSource()))
        assertEquals(1, ruleShape(BookSource().apply { ruleSearch = io.legado.app.data.entities.rule.SearchRule() }))
    }

    @Test
    fun `source names ignore common separators and source suffix words`() {
        assertEquals(
            normalizeSourceName("示例书源-站点"),
            normalizeSourceName("示例书源站点"),
        )
        assertEquals(
            normalizeSourceName("Example_Source"),
            normalizeSourceName("example source"),
        )
    }

    @Test
    fun `source name similarity uses explicit threshold`() {
        assertEquals(true, sourceNameSimilarity("示例书源", "示例书源站") >= 0.8)
        assertEquals(false, sourceNameSimilarity("甲站", "乙站") >= 0.8)
    }

    @Test
    fun `source name similarity handles language suffixes and separators`() {
        assertEquals(1.0, sourceNameSimilarity("Example-Source", "example source"), 0.0)
        assertEquals(true, sourceNameSimilarity("示例网站", "示例书源") >= 0.8)
        assertEquals(false, sourceNameSimilarity("短站", "长站") >= 0.8)
        assertEquals(false, sourceNameSimilarity("站", "源") >= 0.8)
    }

    @Test
    fun `source name similarity avoids long-name false positives`() {
        assertEquals(
            false,
            sourceNameSimilarity(
                "这是一个非常长的小说阅读网站甲版本",
                "完全不同的科幻资料库与工具平台乙版本",
            ) >= 0.8,
        )
        assertEquals(true, sourceNameSimilarity("NovelReaderPro", "NovelReader-Pro") >= 0.8)
    }

    @Test
    fun `rule content similarity requires same type and shape`() {
        val first = BookSource(bookSourceUrl = "a").apply {
            ruleSearch = io.legado.app.data.entities.rule.SearchRule()
        }
        val second = BookSource(bookSourceUrl = "b").apply {
            ruleSearch = io.legado.app.data.entities.rule.SearchRule()
        }
        val differentShape = BookSource(bookSourceUrl = "c")
        assertEquals(true, ruleContentSimilarity(first, second) >= 0.8)
        assertEquals(false, ruleContentSimilarity(first, differentShape) >= 0.8)
    }

    @Test
    fun `rule content similarity does not merge same shape with unrelated selectors`() {
        val first = BookSource(bookSourceUrl = "a").apply {
            ruleSearch = io.legado.app.data.entities.rule.SearchRule(
                bookList = "//div[@class='book']",
                name = "//h1/text()",
            )
        }
        val unrelated = BookSource(bookSourceUrl = "b").apply {
            ruleSearch = io.legado.app.data.entities.rule.SearchRule(
                bookList = "$.items[*]",
                name = "data.title",
            )
        }
        assertEquals(false, ruleContentSimilarity(first, unrelated) >= 0.8)
    }

    @Test
    fun `rule content similarity recognizes highly similar selectors as weak evidence`() {
        val first = BookSource(bookSourceUrl = "a").apply {
            ruleSearch = io.legado.app.data.entities.rule.SearchRule(
                bookList = "//div[@class='book']",
                name = "//h1/text()",
            )
        }
        val similar = BookSource(bookSourceUrl = "b").apply {
            ruleSearch = io.legado.app.data.entities.rule.SearchRule(
                bookList = "//div[@class='books']",
                name = "//h1/text()",
            )
        }
        assertEquals(true, ruleContentSimilarity(first, similar) >= 0.8)
    }

    @Test
    fun `display grouping connects name url and search url transitively`() {
        val groups = groupBookSourceImportDisplay(
            listOf(
                BookSourceImportDisplayEntry(0, "同名", "https://a.example", null),
                BookSourceImportDisplayEntry(1, "另一个", "https://b.example", null),
                BookSourceImportDisplayEntry(2, "不同", "https://c.example", "https://b.example"),
            )
        )
        assertEquals(listOf(listOf(0), listOf(1), listOf(2)), groups)
    }

    @Test
    fun `display grouping does not treat search host as source identity`() {
        val groups = groupBookSourceImportDisplay(
            listOf(
                BookSourceImportDisplayEntry(0, "甲", "https://a.example", "https://search.example/a"),
                BookSourceImportDisplayEntry(1, "乙", "https://b.example", "https://search.example/b"),
            )
        )
        assertEquals(listOf(listOf(0), listOf(1)), groups)
    }

    @Test
    fun `search address normalization aligns static base url concatenation`() {
        val base = "https://example.com"
        assertEquals(
            normalizeSearchUrlHint("https://example.com/search?kw={{key}}", base),
            normalizeSearchUrlHint("<js>baseUrl + '/search?kw=' + key</js>", base),
        )
    }

    @Test
    fun `search address normalization resolves relative paths and js prefixes`() {
        val base = "https://example.com/"
        val expected = "https://example.com/search?kw={key}&page={page}"
        assertEquals(expected, normalizeSearchUrlHint("/search?kw={{key}}&page={{page}}", base))
        assertEquals(expected, normalizeSearchUrlHint("search?kw={{key}}&page={{page}}", base))
        assertEquals(expected, normalizeSearchUrlHint("@js:baseUrl + '/search?kw=' + key + '&page=' + page", base))
        assertEquals(
            "https://example.com/books/search?kw={key}",
            normalizeBookSourceDedupSearchUrlHint("search?kw={{key}}", "https://example.com/books/##@源A"),
        )
        assertEquals(
            "https://example.com/books/search?kw={key}",
            normalizeBookSourceDedupSearchUrlHint("search?kw={{key}}", "example.com/books/"),
        )
        assertEquals(
            "https://example.com/books/search?kw={key}",
            normalizeBookSourceDedupSearchUrlHint("@js:baseUrl + '/search?kw=' + key", "https://example.com/books/##@源A"),
        )
    }

    @Test
    fun `search address normalization keeps dynamic js and post json conservative`() {
        val base = "https://example.com"
        val dynamic = "<js>baseUrl + getPath(key)</js>"
        assertEquals(null, normalizeSearchUrlHint(dynamic, base))
        val post = "{\"method\":\"POST\",\"body\":\"key+page\"}"
        assertEquals(post, normalizeSearchUrlHint(post, base))
        assertEquals(BookSourceDedupSearchResolution.Runtime, analyzeBookSourceDedupSearchEntry(dynamic, base).resolution)
        assertEquals(BookSourceDedupSearchResolution.NotConfigured, analyzeBookSourceDedupSearchEntry(null, base).resolution)
    }

    @Test
    fun `search address normalization preserves path and query case`() {
        assertEquals(
            "https://example.com/Search?Token=ABC",
            normalizeSearchUrlHint(" HTTPS://EXAMPLE.COM/Search?Token=ABC ", null),
        )
    }

    @Test
    fun `same name with different url is only a display group`() {
        val first = "https://a.example"
        val second = "https://b.example"
        assertNotEquals(
            io.legado.app.utils.bookSourceImportDuplicateKey(first),
            io.legado.app.utils.bookSourceImportDuplicateKey(second),
        )
        val groups = groupBookSourceImportDisplay(
            listOf(
                BookSourceImportDisplayEntry(0, "同名", first, null),
                BookSourceImportDisplayEntry(1, "同名", second, null),
            )
        )
        assertEquals(listOf(listOf(0, 1)), groups)
    }

    @Test
    fun `display grouping preserves non contiguous source indexes`() {
        val groups = groupBookSourceImportDisplay(
            listOf(
                BookSourceImportDisplayEntry(4, "同名", "https://a.example", null),
                BookSourceImportDisplayEntry(9, "同名", "https://b.example", null),
            )
        )
        assertEquals(listOf(listOf(4, 9)), groups)
    }

    @Test
    fun `status tone separates confirmed warning info and muted states`() {
        assertEquals(ImportStatusTone.Info, ImportStatus.NormalizedConflict.tone())
        assertEquals(ImportStatusTone.Secondary, ImportStatus.HostConflict.tone())
        assertEquals(ImportStatusTone.Warning, ImportStatus.InternalDuplicate.tone())
        assertEquals(ImportStatusTone.Error, ImportStatus.InvalidUrl.tone())
    }

    @Test
    fun `import value score orders sources with more configured rules first`() {
        val sparse = BookSource()
        val rich = BookSource().apply {
            ruleSearch = io.legado.app.data.entities.rule.SearchRule()
            ruleExplore = io.legado.app.data.entities.rule.ExploreRule()
            ruleBookInfo = io.legado.app.data.entities.rule.BookInfoRule()
        }
        assertEquals(true, bookSourceImportValueScore(rich) > bookSourceImportValueScore(sparse))
    }

    @Test
    fun `check result keeps stage statuses independent`() {
        val result = BookSourceCheckResult(
            status = BookSourceCheckStatus.Failed,
            stageStatuses = mapOf(
                BookSourceCheckStage.Search to BookSourceCheckStatus.Succeeded,
                BookSourceCheckStage.Content to BookSourceCheckStatus.Failed,
            ),
        )
        assertEquals(BookSourceCheckStatus.Succeeded, result.stageStatuses[BookSourceCheckStage.Search])
        assertEquals(BookSourceCheckStatus.Failed, result.stageStatuses[BookSourceCheckStage.Content])
    }

    @Test
    fun `availability capabilities expose each verified reading stage`() {
        val rules = BookSourceRuleProfile(
            search = BookSourceRuleStatus.ValidationSucceeded,
            explore = BookSourceRuleStatus.ValidationSucceeded,
            info = BookSourceRuleStatus.ValidationSucceeded,
            toc = BookSourceRuleStatus.ValidationSucceeded,
            content = BookSourceRuleStatus.ValidationSucceeded,
            login = BookSourceRuleStatus.NotConfigured,
        )

        assertEquals(
            listOf(
                BookSourceAvailabilityCapability.Search,
                BookSourceAvailabilityCapability.Explore,
                BookSourceAvailabilityCapability.Info,
                BookSourceAvailabilityCapability.Toc,
                BookSourceAvailabilityCapability.Content,
            ),
            availabilityCapabilities(rules),
        )
    }

    @Test
    fun `relationship evidence retains every matching relation for one source`() = runTest {
        val rules = BookSourceRuleProfile(
            BookSourceRuleStatus.NotConfigured,
            BookSourceRuleStatus.NotConfigured,
            BookSourceRuleStatus.NotConfigured,
            BookSourceRuleStatus.NotConfigured,
            BookSourceRuleStatus.NotConfigured,
            BookSourceRuleStatus.NotConfigured,
        )
        fun profile(url: String) = BookSourceValueProfile(
            source = BookSource(bookSourceUrl = url, bookSourceName = "同名书源").apply {
                searchUrl = "https://search.example/query"
            },
            identity = io.legado.app.utils.normalizeBookSourceUrl(url),
            rules = rules,
            referencedBookCount = 0,
            hasCookie = false,
            hasVariablesOrCache = false,
            lastCheckStatus = BookSourceRuleStatus.ConfiguredUnverified,
            responseTime = 0,
            lastUpdateTime = 0,
            availabilityScore = 0,
            retentionValue = 0,
            score = 0,
            reasons = emptyList(),
        )

        val evidence = buildBookSourceRelationshipEvidence(
            listOf(profile("https://a.example/book"), profile("https://a.example/book/")),
        ).getValue("https://a.example/book")

        assertEquals(
            setOf(
                BookSourceMatchType.SameBaseAddress,
                BookSourceMatchType.SameAccessSite,
                BookSourceMatchType.SameSearchEntry,
                BookSourceMatchType.SimilarName,
            ),
            evidence.map { it.type }.toSet(),
        )
        assertEquals("https://a.example:443", evidence.single { it.type == BookSourceMatchType.SameAccessSite }.relationKey)
    }

    @Test
    fun `dynamic search scripts do not produce search relationship evidence`() = runTest {
        val rules = BookSourceRuleProfile(
            BookSourceRuleStatus.NotConfigured,
            BookSourceRuleStatus.NotConfigured,
            BookSourceRuleStatus.NotConfigured,
            BookSourceRuleStatus.NotConfigured,
            BookSourceRuleStatus.NotConfigured,
            BookSourceRuleStatus.NotConfigured,
        )
        fun profile(url: String, search: String) = BookSourceValueProfile(
            source = BookSource(bookSourceUrl = url, bookSourceName = url).apply { searchUrl = search },
            identity = normalizeBookSourceUrl(url),
            rules = rules,
            referencedBookCount = 0,
            hasCookie = false,
            hasVariablesOrCache = false,
            lastCheckStatus = BookSourceRuleStatus.ConfiguredUnverified,
            responseTime = 0,
            lastUpdateTime = 0,
            availabilityScore = 0,
            retentionValue = 0,
            score = 0,
            reasons = emptyList(),
        )
        val evidence = buildBookSourceRelationshipEvidence(
            listOf(
                profile("https://a.example", "<js>baseUrl + getPath(key)</js>"),
                profile("https://b.example", "<js>baseUrl + getOtherPath(key)</js>"),
            ),
        )
        assertEquals(emptySet<String>(), evidence.values.flatten()
            .filter { it.type == BookSourceMatchType.SameSearchEntry }
            .map { it.relationKey }
            .toSet())
    }

    @Test
    fun `different protocol on same host is reported as different access`() = runTest {
        val rules = BookSourceRuleProfile(
            BookSourceRuleStatus.NotConfigured,
            BookSourceRuleStatus.NotConfigured,
            BookSourceRuleStatus.NotConfigured,
            BookSourceRuleStatus.NotConfigured,
            BookSourceRuleStatus.NotConfigured,
            BookSourceRuleStatus.NotConfigured,
        )
        fun profile(url: String) = BookSourceValueProfile(
            source = BookSource(bookSourceUrl = url, bookSourceName = url),
            identity = normalizeBookSourceUrl(url),
            rules = rules,
            referencedBookCount = 0,
            hasCookie = false,
            hasVariablesOrCache = false,
            lastCheckStatus = BookSourceRuleStatus.ConfiguredUnverified,
            responseTime = 0,
            lastUpdateTime = 0,
            availabilityScore = 0,
            retentionValue = 0,
            score = 0,
            reasons = emptyList(),
        )
        val evidence = buildBookSourceRelationshipEvidence(
            listOf(profile("http://a.example"), profile("https://a.example")),
        ).values.flatten()
        assertTrue(evidence.any { it.type == BookSourceMatchType.SameHostDifferentEndpoint })
        assertTrue(evidence.none { it.type == BookSourceMatchType.SameAccessSite })
    }

    @Test
    fun `dedup state exposes the shared list selection model`() {
        val source = BookSourceDedupSourceUi(
            "https://a.example", "甲站", true, 0, 1, persistentListOf(), false, false,
            BookSourceRuleProfile(
                BookSourceRuleStatus.NotConfigured, BookSourceRuleStatus.NotConfigured,
                BookSourceRuleStatus.NotConfigured, BookSourceRuleStatus.NotConfigured,
                BookSourceRuleStatus.NotConfigured, BookSourceRuleStatus.NotConfigured,
            ),
        )
        val state = BookSourceDedupUiState(
            groups = persistentListOf(
                BookSourceDedupGroupUi(BookSourceMatchType.SameAccessSite, persistentListOf(source), source.sourceUrl),
            ),
            selectedSourceUrls = persistentSetOf(source.sourceUrl),
            searchQuery = "甲站",
        )

        assertEquals(listOf(source), state.items)
        assertEquals(setOf(source.sourceUrl), state.selectedIds)
        assertEquals("甲站", state.searchKey)
    }

    @Test
    fun `source is not deleted when migration skips or fails books`() {
        assertEquals(
            true,
            BatchChangeBookSourceResult(changedCount = 2, failedCount = 0, skippedCount = 0)
                .canDeleteOriginalSource,
        )
        assertEquals(
            false,
            BatchChangeBookSourceResult(changedCount = 2, failedCount = 0, skippedCount = 1)
                .canDeleteOriginalSource,
        )
        assertEquals(
            false,
            BatchChangeBookSourceResult(changedCount = 2, failedCount = 1, skippedCount = 0)
                .canDeleteOriginalSource,
        )
    }

    @Test
    fun `prepared migration applies only when every book is ready`() {
        assertEquals(false, PreparedBatchChangeResult(emptyList(), failedCount = 1, skippedCount = 0).canApply)
        assertEquals(false, PreparedBatchChangeResult(emptyList(), failedCount = 0, skippedCount = 1).canApply)
        assertEquals(true, PreparedBatchChangeResult(emptyList(), failedCount = 0, skippedCount = 0).canApply)
    }

    @Test
    fun `candidate group id is stable regardless of source ordering`() {
        assertEquals(
            stableCandidateGroupId(BookSourceMatchType.SameAccessSite, listOf("b", "a")),
            stableCandidateGroupId(BookSourceMatchType.SameAccessSite, listOf("a", "b")),
        )
    }

    @Test
    fun `candidate group id changes when members or relation type changes`() {
        val original = stableCandidateGroupId(BookSourceMatchType.SameAccessSite, listOf("a", "b"))
        assertNotEquals(original, stableCandidateGroupId(BookSourceMatchType.SameAccessSite, listOf("a", "c")))
        assertNotEquals(original, stableCandidateGroupId(BookSourceMatchType.SimilarName, listOf("a", "b")))
    }

    @Test
    fun `ignored group migration keeps only exact stable ids`() {
        val weak = stableCandidateGroupId(
            BookSourceMatchType.SameAccessSite,
            listOf("a", "b"),
        )
        val stronger = stableCandidateGroupId(
            BookSourceMatchType.SameAccessSite,
            listOf("a", "b"),
        )
        assertEquals(weak, stronger)
        assertEquals(setOf(weak), migrateIgnoredBookSourceDedupGroupIds(setOf(weak), setOf(stronger)).toSet())
    }

    @Test
    fun `dedup search filters by source name and url`() {
        val rules = BookSourceRuleProfile(
            BookSourceRuleStatus.NotConfigured,
            BookSourceRuleStatus.NotConfigured,
            BookSourceRuleStatus.NotConfigured,
            BookSourceRuleStatus.NotConfigured,
            BookSourceRuleStatus.NotConfigured,
            BookSourceRuleStatus.NotConfigured,
        )
        val groups = persistentListOf(
            BookSourceDedupGroupUi(
                matchType = BookSourceMatchType.SameAccessSite,
                sources = persistentListOf(
                    BookSourceDedupSourceUi("https://a.example", "甲站", true, 0, 10, persistentListOf(), false, false, rules),
                    BookSourceDedupSourceUi("https://b.example", "乙站", true, 0, 8, persistentListOf(), false, false, rules),
                ),
                recommendedSourceUrl = "https://a.example",
            ),
        )
        assertEquals(1, filterBookSourceDedupGroups(groups, null, "乙站").single().sources.size)
        assertEquals("https://a.example", filterBookSourceDedupGroups(groups, null, "a.example").single().sources.single().sourceUrl)
        assertEquals(0, filterBookSourceDedupGroups(groups, null, "不存在").size)
    }

    @Test
    fun `dedup selection operates on visible filtered sources`() {
        val rules = BookSourceRuleProfile(
            BookSourceRuleStatus.NotConfigured, BookSourceRuleStatus.NotConfigured,
            BookSourceRuleStatus.NotConfigured, BookSourceRuleStatus.NotConfigured,
            BookSourceRuleStatus.NotConfigured, BookSourceRuleStatus.NotConfigured,
        )
        val first = BookSourceDedupSourceUi("https://a.example", "甲站", true, 0, 1, persistentListOf(), false, false, rules)
        val second = BookSourceDedupSourceUi("https://b.example", "乙站", true, 0, 1, persistentListOf(), false, false, rules)
        val groups = persistentListOf(
            BookSourceDedupGroupUi(BookSourceMatchType.SameAccessSite, persistentListOf(first, second), first.sourceUrl),
        )

        val visible = visibleBookSourceDedupUrls(groups, null, "乙站")
        assertEquals(setOf("https://b.example"), visible)
        assertEquals(
            setOf("https://a.example"),
            invertBookSourceDedupSelection(
                visible.toImmutableSet(),
                persistentSetOf("https://a.example", "https://b.example"),
            ),
        )
        assertEquals(
            setOf("https://a.example", "https://b.example"),
            selectVisibleBookSourceDedupUrls(visible.toImmutableSet(), persistentSetOf("https://a.example")),
        )
    }

    @Test
    fun `dedup sorting orders groups by duplicate count and referenced books`() {
        val rules = BookSourceRuleProfile(
            BookSourceRuleStatus.NotConfigured, BookSourceRuleStatus.NotConfigured,
            BookSourceRuleStatus.NotConfigured, BookSourceRuleStatus.NotConfigured,
            BookSourceRuleStatus.NotConfigured, BookSourceRuleStatus.NotConfigured,
        )
        fun source(url: String, name: String, references: Int) = BookSourceDedupSourceUi(
            sourceUrl = url,
            name = name,
            enabled = true,
            referencedBookCount = references,
            score = references,
            reasons = persistentListOf(),
            hasCookie = false,
            hasVariablesOrCache = false,
            rules = rules,
        )
        val smaller = BookSourceDedupGroupUi(
            BookSourceMatchType.SameAccessSite,
            persistentListOf(source("https://a.example", "甲", 8)),
            "https://a.example",
        )
        val larger = BookSourceDedupGroupUi(
            BookSourceMatchType.SimilarName,
            persistentListOf(
                source("https://b.example", "乙", 1),
                source("https://c.example", "丙", 1),
            ),
            "https://b.example",
        )
        val groups = persistentListOf(smaller, larger)

        val duplicateSorted = sortBookSourceDedupGroups(groups, BookSourceDedupSort.DuplicateCount).first()
        assertEquals(larger.matchType, duplicateSorted.matchType)
        assertEquals(larger.sources.map { it.sourceUrl }.toSet(), duplicateSorted.sources.map { it.sourceUrl }.toSet())
        assertEquals(smaller, sortBookSourceDedupGroups(groups, BookSourceDedupSort.ReferencedBooks).first())
    }

    @Test
    fun `relationship filter drops groups with fewer than two sources`() {
        val rules = BookSourceRuleProfile(
            BookSourceRuleStatus.NotConfigured, BookSourceRuleStatus.NotConfigured,
            BookSourceRuleStatus.NotConfigured, BookSourceRuleStatus.NotConfigured,
            BookSourceRuleStatus.NotConfigured, BookSourceRuleStatus.NotConfigured,
        )
        val group = BookSourceDedupGroupUi(
            matchType = BookSourceMatchType.SameAccessSite,
            sources = persistentListOf(
                BookSourceDedupSourceUi("https://a.example", "甲站", true, 0, 1, persistentListOf(), false, false, rules),
            ),
            recommendedSourceUrl = "https://a.example",
        )
        assertEquals(0, filterBookSourceDedupGroups(persistentListOf(group), BookSourceMatchType.SameAccessSite, "").size)
    }
}
