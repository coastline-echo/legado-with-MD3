package io.legado.app.data.repository

import android.app.Application
import io.legado.app.data.entities.BookSource
import io.legado.app.data.entities.rule.SearchRule
import io.legado.app.domain.gateway.BookSourceCheckStatus
import io.legado.app.domain.gateway.CheckSourceSettings
import io.legado.app.domain.gateway.CheckSourceSettingsGateway
import io.legado.app.domain.usecase.BookSourceCheckStage
import io.legado.app.domain.usecase.behaviorFingerprint
import io.legado.app.support.InMemoryAppDatabaseFixture
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import splitties.init.injectAsAppCtx

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class BookSourceCheckRepositoryTest {

    private lateinit var fixture: InMemoryAppDatabaseFixture
    private val db get() = fixture.database
    private lateinit var bookSourceRepository: BookSourceRepository

    private class FakeCheckSettingsGateway(
        initial: CheckSourceSettings = CheckSourceSettings(),
    ) : CheckSourceSettingsGateway {
        private val _settings = MutableStateFlow(initial)
        override val currentSettings: CheckSourceSettings get() = _settings.value
        override val settings = _settings.asStateFlow()
        override suspend fun update(settings: CheckSourceSettings) {
            _settings.value = settings
        }
    }

    @Before
    fun setUp() {
        val app = RuntimeEnvironment.getApplication()
        app.injectAsAppCtx()
        fixture = InMemoryAppDatabaseFixture(app)
        bookSourceRepository = BookSourceRepository(db.bookSourceDao)
    }

    @Test
    fun removalCancelsOnlyTheDeletedSource() = runBlocking {
        val a = "https://a.example.com"
        val b = "https://b.example.com"
        db.bookSourceDao.insert(sampleSource(a), sampleSource(b))
        val started = CompletableDeferred<Unit>()
        val repository = BookSourceCheckRepository(
            bookSourceRepository, FakeCheckSettingsGateway(), db.bookSourceCheckRecordDao,
            observeSourceChanges = false,
            sourceChecker = { source, _, _, _, _ ->
                if (source.bookSourceUrl == a) {
                    started.complete(Unit)
                    kotlinx.coroutines.awaitCancellation()
                }
            },
        )
        withTimeout(10_000) {
            val check = launch { repository.check(setOf(a, b), "test") }
            started.await()
            db.bookSourceDao.delete(a)
            repository.clearResults(setOf(a))
            check.join()
        }
        assertEquals(setOf(b), repository.state.value.results.keys)
        assertEquals(1, repository.state.value.total)
        assertEquals(1, repository.state.value.completed)
    }

    @Test
    fun `deleting during validation never resurrects a result`() = runBlocking {
        val url = "https://removed.example.com"
        db.bookSourceDao.insert(sampleSource(url))
        val repository = BookSourceCheckRepository(
            bookSourceRepository, FakeCheckSettingsGateway(), db.bookSourceCheckRecordDao,
            observeSourceChanges = false,
            sourceChecker = { _, _, _, _, _ -> db.bookSourceDao.delete(url) },
        )
        repository.check(setOf(url), "test")
        assertFalse(url in repository.state.value.results)
        org.junit.Assert.assertNull(db.bookSourceCheckRecordDao.get(url))
    }

    @After
    fun tearDown() {
        fixture.close()
    }

    private fun sampleSource(
        url: String,
        name: String = "源-$url",
        group: String = "默认",
        searchUrl: String = "/search?q={{key}}",
        enabled: Boolean = true,
        customOrder: Int = 1,
    ) = BookSource(
        bookSourceUrl = url,
        bookSourceName = name,
        bookSourceGroup = group,
        searchUrl = searchUrl,
        enabled = enabled,
        customOrder = customOrder,
        ruleSearch = SearchRule(bookList = "//div"),
    )

    @Test
    fun `persists stages resolvedUrl and fingerprint and restores across repository instances`() = runBlocking {
        val source = sampleSource("https://a.example.com")
        db.bookSourceDao.insert(source)
        val settingsGateway = FakeCheckSettingsGateway()

        val repo1 = BookSourceCheckRepository(
            bookSourceRepository = bookSourceRepository,
            settingsGateway = settingsGateway,
            recordDao = db.bookSourceCheckRecordDao,
            ioDispatcher = Dispatchers.IO,
            observeSourceChanges = false,
            sourceChecker = { _, _, _, stages, onResolvedUrl ->
                stages[BookSourceCheckStage.Search] = BookSourceCheckStatus.Succeeded
                stages[BookSourceCheckStage.SearchInfo] = BookSourceCheckStatus.Succeeded
                onResolvedUrl("https://cdn.a.example.com/search")
            },
        )

        repo1.check(setOf(source.bookSourceUrl), "凡人")

        val live = repo1.state.value.results[source.bookSourceUrl]!!
        assertEquals(BookSourceCheckStatus.Succeeded, live.status)
        assertEquals(BookSourceCheckStatus.Succeeded, live.stageStatuses[BookSourceCheckStage.Search])
        assertEquals(BookSourceCheckStatus.Succeeded, live.stageStatuses[BookSourceCheckStage.SearchInfo])
        assertEquals("https://cdn.a.example.com/search", live.resolvedUrl)
        assertEquals("凡人", live.keyword)
        assertEquals(source.behaviorFingerprint(), live.sourceFingerprint)

        // 新建仓储实例模拟进程重启恢复
        val repo2 = BookSourceCheckRepository(
            bookSourceRepository = bookSourceRepository,
            settingsGateway = settingsGateway,
            recordDao = db.bookSourceCheckRecordDao,
            ioDispatcher = Dispatchers.IO,
            observeSourceChanges = false,
        )
        repo2.refreshExpiration()

        val restored = repo2.state.value.results[source.bookSourceUrl]!!
        assertEquals(BookSourceCheckStatus.Succeeded, restored.status)
        assertEquals(live.stageStatuses, restored.stageStatuses)
        assertEquals("https://cdn.a.example.com/search", restored.resolvedUrl)
        assertEquals("凡人", restored.keyword)
        assertEquals(live.settingsFingerprint, restored.settingsFingerprint)
        assertEquals(source.behaviorFingerprint(), restored.sourceFingerprint)
    }

    @Test
    fun `incremental checks preserve previous results and count only current batch`() = runBlocking {
        val sourceA = sampleSource("https://a.example.com")
        val sourceB = sampleSource("https://b.example.com")
        db.bookSourceDao.insert(sourceA, sourceB)

        val repo = BookSourceCheckRepository(
            bookSourceRepository = bookSourceRepository,
            settingsGateway = FakeCheckSettingsGateway(),
            recordDao = db.bookSourceCheckRecordDao,
            ioDispatcher = Dispatchers.IO,
            observeSourceChanges = false,
            sourceChecker = { source, _, _, stages, _ ->
                if (source.bookSourceUrl == sourceB.bookSourceUrl) {
                    stages[BookSourceCheckStage.Search] = BookSourceCheckStatus.Failed
                    throw IllegalStateException("源B校验失败")
                }
                stages[BookSourceCheckStage.Search] = BookSourceCheckStatus.Succeeded
            },
        )

        repo.check(setOf(sourceA.bookSourceUrl), "我的")
        assertEquals(1, repo.state.value.succeededCount)
        assertEquals(0, repo.state.value.failedCount)

        repo.check(setOf(sourceB.bookSourceUrl), "我的")
        assertEquals(BookSourceCheckStatus.Succeeded, repo.state.value.results[sourceA.bookSourceUrl]?.status)
        assertEquals(BookSourceCheckStatus.Failed, repo.state.value.results[sourceB.bookSourceUrl]?.status)
        assertEquals(setOf(sourceB.bookSourceUrl), repo.state.value.checkedSourceIds)
        assertEquals(0, repo.state.value.succeededCount)
        assertEquals(1, repo.state.value.failedCount)
    }

    @Test
    fun `cancelling batch preserves completed items and persists cancelled items`() = runBlocking {
        val sourceC = sampleSource("https://c.example.com")
        val sourceD = sampleSource("https://d.example.com")
        db.bookSourceDao.insert(sourceC, sourceD)
        val dStarted = CompletableDeferred<Unit>()
        val dGate = CompletableDeferred<Unit>()

        val repo = BookSourceCheckRepository(
            bookSourceRepository = bookSourceRepository,
            settingsGateway = FakeCheckSettingsGateway(CheckSourceSettings(threadCount = 2)),
            recordDao = db.bookSourceCheckRecordDao,
            ioDispatcher = Dispatchers.IO,
            observeSourceChanges = false,
            sourceChecker = { source, _, _, stages, _ ->
                if (source.bookSourceUrl == sourceC.bookSourceUrl) {
                    stages[BookSourceCheckStage.Search] = BookSourceCheckStatus.Succeeded
                } else {
                    dStarted.complete(Unit)
                    dGate.await()
                }
            },
        )

        val job = launch {
            repo.check(setOf(sourceC.bookSourceUrl, sourceD.bookSourceUrl), "我的")
        }
        withTimeout(5_000) {
            repo.state.first {
                it.results[sourceC.bookSourceUrl]?.status == BookSourceCheckStatus.Succeeded
            }
        }
        dStarted.await()
        job.cancelAndJoin()

        assertFalse(repo.state.value.isRunning)
        assertEquals(BookSourceCheckStatus.Succeeded, repo.state.value.results[sourceC.bookSourceUrl]?.status)
        assertEquals(BookSourceCheckStatus.Cancelled, repo.state.value.results[sourceD.bookSourceUrl]?.status)

        val repoAfterRestart = BookSourceCheckRepository(
            bookSourceRepository = bookSourceRepository,
            settingsGateway = FakeCheckSettingsGateway(),
            recordDao = db.bookSourceCheckRecordDao,
            ioDispatcher = Dispatchers.IO,
            observeSourceChanges = false,
        )
        repoAfterRestart.refreshExpiration()
        assertEquals(
            BookSourceCheckStatus.Succeeded,
            repoAfterRestart.state.value.results[sourceC.bookSourceUrl]?.status,
        )
        assertEquals(
            BookSourceCheckStatus.Cancelled,
            repoAfterRestart.state.value.results[sourceD.bookSourceUrl]?.status,
        )
    }

    @Test
    fun `display edits keep status valid while behavior edits mark result expired until rechecked`() = runBlocking {
        val base = sampleSource("https://e.example.com")
        db.bookSourceDao.insert(base)

        val repo = BookSourceCheckRepository(
            bookSourceRepository = bookSourceRepository,
            settingsGateway = FakeCheckSettingsGateway(),
            recordDao = db.bookSourceCheckRecordDao,
            ioDispatcher = Dispatchers.IO,
            observeSourceChanges = false,
            sourceChecker = { _, _, _, stages, _ ->
                stages[BookSourceCheckStage.Search] = BookSourceCheckStatus.Succeeded
            },
        )

        repo.check(setOf(base.bookSourceUrl), "我的")
        assertEquals(BookSourceCheckStatus.Succeeded, repo.state.value.results[base.bookSourceUrl]?.status)

        // 修改名称/分组等展示字段，不应过期
        db.bookSourceDao.update(base.copy(bookSourceName = "新名字", bookSourceGroup = "新分组"))
        repo.refreshExpiration()
        assertEquals(BookSourceCheckStatus.Succeeded, repo.state.value.results[base.bookSourceUrl]?.status)

        // 修改规则/请求行为字段，应标记为 Expired
        db.bookSourceDao.update(base.copy(searchUrl = "/v2/search?q={{key}}"))
        repo.refreshExpiration()
        assertEquals(BookSourceCheckStatus.Expired, repo.state.value.results[base.bookSourceUrl]?.status)

        // 重新检测后恢复 Succeeded
        repo.check(setOf(base.bookSourceUrl), "我的")
        assertEquals(BookSourceCheckStatus.Succeeded, repo.state.value.results[base.bookSourceUrl]?.status)
    }

    @Test
    fun `check writes only targeted columns without overwriting concurrent enabled or order edits`() = runBlocking {
        val source = sampleSource(
            url = "https://f.example.com",
            enabled = true,
            customOrder = 1,
        )
        db.bookSourceDao.insert(source)

        val repo = BookSourceCheckRepository(
            bookSourceRepository = bookSourceRepository,
            settingsGateway = FakeCheckSettingsGateway(),
            recordDao = db.bookSourceCheckRecordDao,
            ioDispatcher = Dispatchers.IO,
            observeSourceChanges = false,
            sourceChecker = { checkingSource, _, _, stages, _ ->
                stages[BookSourceCheckStage.Search] = BookSourceCheckStatus.Succeeded
                // 模拟用户在校验期间并发修改了启用状态和排序
                db.bookSourceDao.enable(checkingSource.bookSourceUrl, false)
                db.bookSourceDao.upOrder(checkingSource.bookSourceUrl, 99)
                checkingSource.addGroup("并发分组")
            },
        )

        repo.check(setOf(source.bookSourceUrl), "我的")

        val updated = db.bookSourceDao.getBookSource(source.bookSourceUrl)!!
        assertFalse(updated.enabled)
        assertEquals(99, updated.customOrder)
        assertTrue(updated.bookSourceGroup?.contains("并发分组") == true)
    }

    @Test
    fun `clearResults removes target source from memory and Room without touching others`() = runBlocking {
        val sourceA = sampleSource("https://g1.example.com")
        val sourceB = sampleSource("https://g2.example.com")
        db.bookSourceDao.insert(sourceA, sourceB)

        val repo = BookSourceCheckRepository(
            bookSourceRepository = bookSourceRepository,
            settingsGateway = FakeCheckSettingsGateway(),
            recordDao = db.bookSourceCheckRecordDao,
            ioDispatcher = Dispatchers.IO,
            observeSourceChanges = false,
            sourceChecker = { _, _, _, stages, _ ->
                stages[BookSourceCheckStage.Search] = BookSourceCheckStatus.Succeeded
            },
        )

        repo.check(setOf(sourceA.bookSourceUrl, sourceB.bookSourceUrl), "我的")
        repo.clearResults(setOf(sourceA.bookSourceUrl))

        assertNull(repo.state.value.results[sourceA.bookSourceUrl])
        assertNull(db.bookSourceCheckRecordDao.get(sourceA.bookSourceUrl))
        assertEquals(BookSourceCheckStatus.Succeeded, repo.state.value.results[sourceB.bookSourceUrl]?.status)
        assertEquals(sourceB.bookSourceUrl, db.bookSourceCheckRecordDao.get(sourceB.bookSourceUrl)?.sourceUrl)
    }

    @Test
    fun `observing source changes marks modified source expired automatically`() = runBlocking {
        val source = sampleSource("https://h.example.com")
        db.bookSourceDao.insert(source)
        val observerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val repo = BookSourceCheckRepository(
                bookSourceRepository = bookSourceRepository,
                settingsGateway = FakeCheckSettingsGateway(),
                recordDao = db.bookSourceCheckRecordDao,
                ioDispatcher = Dispatchers.IO,
                restoreScope = observerScope,
                observeSourceChanges = true,
                sourceChecker = { _, _, _, stages, _ ->
                    stages[BookSourceCheckStage.Search] = BookSourceCheckStatus.Succeeded
                },
            )

            repo.check(setOf(source.bookSourceUrl), "我的")
            assertEquals(BookSourceCheckStatus.Succeeded, repo.state.value.results[source.bookSourceUrl]?.status)

            db.bookSourceDao.update(source.copy(header = """{"User-Agent":"changed"}"""))
            val expiredState = withTimeout(5_000) {
                repo.state.first {
                    it.results[source.bookSourceUrl]?.status == BookSourceCheckStatus.Expired
                }
            }
            assertEquals(BookSourceCheckStatus.Expired, expiredState.results[source.bookSourceUrl]?.status)
        } finally {
            observerScope.cancel()
        }
    }

    @Test
    fun `resolvedUrl only keeps entry stage url and does not get overwritten by content stage`() = runBlocking {
        val source = sampleSource("https://entry.example.com")
        db.bookSourceDao.insert(source)

        val repo = BookSourceCheckRepository(
            bookSourceRepository = bookSourceRepository,
            settingsGateway = FakeCheckSettingsGateway(),
            recordDao = db.bookSourceCheckRecordDao,
            ioDispatcher = Dispatchers.IO,
            observeSourceChanges = false,
            sourceChecker = { _, _, _, stages, onResolvedUrl ->
                onResolvedUrl("https://redirect-host.example.com/search")
                onResolvedUrl("https://redirect-host.example.com/chapter/1")
                stages[BookSourceCheckStage.Search] = BookSourceCheckStatus.Succeeded
            },
        )

        repo.check(setOf(source.bookSourceUrl), "我的")
        assertEquals(
            "https://redirect-host.example.com/search",
            repo.state.value.results[source.bookSourceUrl]?.resolvedUrl,
        )
    }
}
