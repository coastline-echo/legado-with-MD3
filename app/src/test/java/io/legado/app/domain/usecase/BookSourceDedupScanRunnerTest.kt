package io.legado.app.domain.usecase

import android.app.Application
import io.legado.app.data.entities.BookSource
import io.legado.app.data.entities.BookSourceDedupScanRecord
import io.legado.app.data.entities.rule.SearchRule
import io.legado.app.data.repository.BookSourceLocalReferenceRepository
import io.legado.app.data.repository.BookSourceRepository
import io.legado.app.data.repository.DefaultBookSourceDedupScanRepository
import io.legado.app.support.InMemoryAppDatabaseFixture
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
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
class BookSourceDedupScanRunnerTest {

    private lateinit var fixture: InMemoryAppDatabaseFixture
    private val db get() = fixture.database
    private lateinit var scanRepository: DefaultBookSourceDedupScanRepository
    private lateinit var runner: BookSourceDedupScanRunner

    @Before
    fun setUp() {
        val app = RuntimeEnvironment.getApplication()
        app.injectAsAppCtx()
        fixture = InMemoryAppDatabaseFixture(app)
        scanRepository = DefaultBookSourceDedupScanRepository(db.bookSourceDedupScanRecordDao)
        val useCase = BookSourceDedupUseCase(
            bookSourceRepository = BookSourceRepository(db.bookSourceDao),
            checkRecordDao = db.bookSourceCheckRecordDao,
            localReferenceRepository = BookSourceLocalReferenceRepository(
                bookDao = db.bookDao,
                cookieDao = db.cookieDao,
                cacheDao = db.cacheDao,
            ),
        )
        runner = BookSourceDedupScanRunner(useCase, scanRepository)
    }

    @Test
    fun `cancel after checkpoint cannot relabel previous results`() = runBlocking {
        val a = BookSource(bookSourceUrl = "https://a.org", bookSourceName = "a")
        db.bookSourceDao.insert(a, a.copy(bookSourceUrl = "https://a.org/"))
        runner.run(false)
        db.bookSourceDao.update(a.copy(searchUrl = "/changed"))
        try {
            runner.run(false, onProgress = {
                if (it.phase == BookSourceScanPhase.Finalizing) throw kotlinx.coroutines.CancellationException()
            })
            throw AssertionError("Expected cancellation")
        } catch (_: kotlinx.coroutines.CancellationException) {
            assertTrue(runner.loadPersisted()!!.hasCheckpoint)
        }
        runner.discardCheckpoint()
        assertTrue(runner.loadPersisted()!!.isStale)
    }

    @After
    fun tearDown() {
        fixture.close()
    }

    @Test
    fun `run persists compressed results and detects staleness when sources change`() = runBlocking {
        val sourceA = BookSource(
            bookSourceUrl = "https://dup.example.com/",
            bookSourceName = "书源A",
            ruleSearch = SearchRule(bookList = "//div"),
        )
        val sourceB = BookSource(
            bookSourceUrl = "https://dup.example.com",
            bookSourceName = "书源B",
            ruleSearch = SearchRule(bookList = "//div"),
        )
        db.bookSourceDao.insert(sourceA, sourceB)

        val groups = runner.run(resumeFromCheckpoint = false)
        assertEquals(1, groups.size)
        assertEquals(2, groups.single().sources.size)

        val persisted = runner.loadPersisted()!!
        assertEquals(BookSourceDedupScanRunner.STATUS_COMPLETED, persisted.status)
        assertFalse(persisted.hasCheckpoint)
        assertFalse(persisted.isStale)
        assertEquals(1, persisted.groups.size)

        // 修改任一书源的行为规则后，持久化扫描结果应标记为过期
        db.bookSourceDao.update(sourceB.copy(searchUrl = "/v2/search?q={{key}}"))
        val stalePersisted = runner.loadPersisted()!!
        assertTrue(stalePersisted.isStale)
    }

    @Test
    fun `discardCheckpoint clears checkpoint while keeping last completed groups`() = runBlocking {
        val sourceA = BookSource(bookSourceUrl = "https://a.example.com", bookSourceName = "A")
        val sourceB = BookSource(bookSourceUrl = "https://a.example.com/", bookSourceName = "B")
        db.bookSourceDao.insert(sourceA, sourceB)

        runner.run(resumeFromCheckpoint = false)
        val saved = scanRepository.get()!!
        scanRepository.save(
            saved.copy(
                status = BookSourceDedupScanRunner.STATUS_CANCELLED,
                checkpointJson = io.legado.app.data.repository.encodeBookSourceDedupScanJson {
                    io.legado.app.utils.GSON.toJson(BookSourceScanCheckpoint("sig"), it)
                },
            )
        )
        assertTrue(runner.loadPersisted()!!.hasCheckpoint)

        runner.discardCheckpoint()
        val afterDiscard = runner.loadPersisted()!!
        assertFalse(afterDiscard.hasCheckpoint)
        assertEquals(1, afterDiscard.groups.size)
        assertNull(scanRepository.get()?.checkpointJson)

        // 无历史结果时直接清空记录
        scanRepository.save(
            BookSourceDedupScanRecord(
                status = BookSourceDedupScanRunner.STATUS_CANCELLED,
                algorithmVersion = SCAN_ALGORITHM_VERSION,
                resultJson = null,
                checkpointJson = io.legado.app.data.repository.encodeBookSourceDedupScanJson {
                    io.legado.app.utils.GSON.toJson(BookSourceScanCheckpoint("sig"), it)
                },
            )
        )
        runner.discardCheckpoint()
        assertNull(scanRepository.get())
    }

    @Test
    fun `persisted dto omits full BookSource rules and coordinator handles cancel-restart cleanly`() = runBlocking {
        val sourceA = BookSource(
            bookSourceUrl = "https://slim-a.example.com",
            bookSourceName = "SlimA",
            jsLib = "function veryLargeJsPayload(){ return 'secret'; }",
        )
        val sourceB = BookSource(
            bookSourceUrl = "https://slim-a.example.com/",
            bookSourceName = "SlimB",
        )
        db.bookSourceDao.insert(sourceA, sourceB)

        val groups = runner.run(resumeFromCheckpoint = false)
        assertEquals(1, groups.size)
        val rawRecord = scanRepository.get()!!
        val decodedJson = io.legado.app.data.repository.decodeBookSourceDedupScanJson(rawRecord.resultJson!!) { it.readText() }
        assertFalse(decodedJson.contains("veryLargeJsPayload"))

        val coordinator = BookSourceDedupScanCoordinator(runner)
        coordinator.startScan(resumeFromCheckpoint = false)
        coordinator.cancelScan()
        coordinator.startScan(resumeFromCheckpoint = false)
        val completed = kotlinx.coroutines.withTimeout(5_000) {
            coordinator.state.first {
                !it.isScanning && it.lastOutcome == BookSourceDedupScanOutcome.Completed
            }
        }
        assertEquals(BookSourceDedupScanOutcome.Completed, completed.lastOutcome)
        assertEquals(1, completed.completedGroups?.size)
    }

    @Test
    fun `loadPersistedSnapshot returns groups quickly without stale check and isSignatureStale detects changes`() = runBlocking {
        val sourceA = BookSource(
            bookSourceUrl = "https://snap.example.com",
            bookSourceName = "SnapA",
            ruleSearch = SearchRule(bookList = "//div"),
        )
        val sourceB = BookSource(
            bookSourceUrl = "https://snap.example.com/",
            bookSourceName = "SnapB",
            ruleSearch = SearchRule(bookList = "//div"),
        )
        db.bookSourceDao.insert(sourceA, sourceB)
        runner.run(resumeFromCheckpoint = false)

        db.bookSourceDao.update(sourceB.copy(searchUrl = "/changed?q={{key}}"))
        val snapshot = runner.loadPersistedSnapshot()!!
        assertEquals(1, snapshot.groups.size)
        assertFalse(snapshot.isStale)
        assertTrue(runner.isSignatureStale(snapshot.sourceSignature))
    }

    @Test
    fun `loadPersistedSnapshot discards results persisted by an older algorithm version`() = runBlocking {
        val sourceA = BookSource(
            bookSourceUrl = "https://legacy.example.com",
            bookSourceName = "LegacyA",
            ruleSearch = SearchRule(bookList = "//div"),
        )
        val sourceB = BookSource(
            bookSourceUrl = "https://legacy.example.com/",
            bookSourceName = "LegacyB",
            ruleSearch = SearchRule(bookList = "//div"),
        )
        db.bookSourceDao.insert(sourceA, sourceB)
        runner.run(resumeFromCheckpoint = false)
        assertEquals(1, runner.loadPersistedSnapshot()!!.groups.size)

        val record = scanRepository.get()!!
        val oldVersion = record.algorithmVersion - 1
        val checkpoint = """{"sourceSignature":"${record.sourceSignature}","algorithmVersion":$oldVersion}"""
        scanRepository.save(record.copy(algorithmVersion = oldVersion, checkpointJson = checkpoint))

        val snapshot = runner.loadPersistedSnapshot()!!
        assertTrue(snapshot.algorithmOutdated)
        assertTrue(snapshot.groups.isEmpty())
        assertFalse(snapshot.hasCheckpoint)
        assertFalse(runner.loadPersisted()!!.isStale)

        try {
            runner.run(resumeFromCheckpoint = true, onProgress = {
                throw kotlinx.coroutines.CancellationException("stop rescan")
            })
            org.junit.Assert.fail("Expected cancellation")
        } catch (_: kotlinx.coroutines.CancellationException) {
            val cancelled = scanRepository.get()!!
            assertEquals(BookSourceDedupScanRunner.STATUS_CANCELLED, cancelled.status)
            assertNull(cancelled.resultJson)
            assertFalse(cancelled.checkpointJson == checkpoint)
        }
        assertEquals(1, runner.run(resumeFromCheckpoint = false).size)
        assertFalse(runner.loadPersistedSnapshot()!!.algorithmOutdated)
    }
}
