package io.legado.app.domain.usecase

import android.app.Application
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookSource
import io.legado.app.data.entities.BookSourceCheckRecord
import io.legado.app.data.entities.Cache
import io.legado.app.data.entities.Cookie
import io.legado.app.data.repository.BookSourceCheckRepository
import io.legado.app.data.repository.BookSourceRepository
import io.legado.app.data.repository.ReadRecordRepository
import io.legado.app.data.repository.SettingsRepository
import io.legado.app.domain.gateway.CheckSourceSettings
import io.legado.app.domain.gateway.CheckSourceSettingsGateway
import io.legado.app.domain.gateway.OtherSettingsGateway
import io.legado.app.domain.gateway.ReadSettingsGateway
import io.legado.app.domain.model.settings.OtherSettings
import io.legado.app.domain.model.settings.ReadSettings
import io.legado.app.help.config.AppConfigStore
import io.legado.app.support.InMemoryAppDatabaseFixture
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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
class BookSourceSafeDeleteUseCaseTest {

    private lateinit var fixture: InMemoryAppDatabaseFixture
    private val db get() = fixture.database
    private lateinit var impactUseCase: BookSourceDeleteImpactUseCase
    private lateinit var safeDeleteUseCase: BookSourceSafeDeleteUseCase

    private class FakeOtherSettingsGateway : OtherSettingsGateway {
        private val _settings = MutableStateFlow(OtherSettings())
        override val currentSettings: OtherSettings get() = _settings.value
        override val settings = _settings.asStateFlow()
        override suspend fun update(transform: (OtherSettings) -> OtherSettings) {
            _settings.value = transform(_settings.value)
        }
    }

    private class FakeReadSettingsGateway : ReadSettingsGateway {
        private val _settings = MutableStateFlow(ReadSettings())
        override val currentSettings: ReadSettings get() = _settings.value
        override val settings = _settings.asStateFlow()
        override suspend fun update(transform: (ReadSettings) -> ReadSettings) {
            _settings.value = transform(_settings.value)
        }
    }

    private class FakeCheckSettingsGateway : CheckSourceSettingsGateway {
        private val _settings = MutableStateFlow(CheckSourceSettings())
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
        AppConfigStore.init(app)
        fixture = InMemoryAppDatabaseFixture(app)
        val bookSourceRepo = BookSourceRepository(db.bookSourceDao)
        val checkRepo = BookSourceCheckRepository(
            bookSourceRepository = bookSourceRepo,
            settingsGateway = FakeCheckSettingsGateway(),
            recordDao = db.bookSourceCheckRecordDao,
            observeSourceChanges = false,
        )
        val changeBookSourceUseCase = ChangeBookSourceUseCase(
            database = db,
            bookDao = db.bookDao,
            bookChapterDao = db.bookChapterDao,
            otherSettingsGateway = FakeOtherSettingsGateway(),
            readSettingsGateway = FakeReadSettingsGateway(),
            readRecordRepository = ReadRecordRepository(db.readRecordDao, db, SettingsRepository()),
        )
        impactUseCase = BookSourceDeleteImpactUseCase(
            bookDao = db.bookDao,
            cookieDao = db.cookieDao,
            cacheDao = db.cacheDao,
            bookSourceRepository = bookSourceRepo,
        )
        safeDeleteUseCase = BookSourceSafeDeleteUseCase(
            bookDao = db.bookDao,
            cookieDao = db.cookieDao,
            cacheDao = db.cacheDao,
            bookSourceRepository = bookSourceRepo,
            checkGateway = checkRepo,
            changeBookSourceUseCase = changeBookSourceUseCase,
        )
    }

    @After
    fun tearDown() {
        fixture.close()
    }

    @Test
    fun `analyze reports books shared cookies explicit caches and unknown caches`() = runBlocking {
        val oldUrl = "https://sub.example.com"
        val peerUrl = "https://www.example.com"
        db.bookSourceDao.insert(
            BookSource(bookSourceUrl = oldUrl, bookSourceName = "旧源"),
            BookSource(bookSourceUrl = peerUrl, bookSourceName = "同域源"),
        )
        db.bookDao.insert(Book(bookUrl = "book-1", origin = oldUrl, name = "书1", author = "作者1"))
        db.cookieDao.insert(Cookie(url = "example.com", cookie = "sid=1"))
        db.cacheDao.insert(
            Cache(key = "sourceVariable_$oldUrl", value = "v1"),
            Cache(key = "extra_${oldUrl}_token", value = "v2"),
        )

        val summary = impactUseCase.analyze(setOf(oldUrl)).single()
        assertEquals(1, summary.referencedBookCount)
        assertTrue(summary.hasCookie)
        assertEquals(listOf(peerUrl), summary.sharedCookieSourceUrls)
        assertEquals(1, summary.sourceDataItems.size)
        assertEquals(1, summary.unknownSourceDataItems.size)
    }

    @Test
    fun `migrateAndDelete blocks deletion on data conflict unless overwrite is confirmed`() = runBlocking {
        val oldUrl = "https://old.example.com"
        val targetUrl = "https://new.example.com"
        db.bookSourceDao.insert(
            BookSource(bookSourceUrl = oldUrl, bookSourceName = "旧源"),
            BookSource(bookSourceUrl = targetUrl, bookSourceName = "新源"),
        )
        db.bookSourceCheckRecordDao.upsert(
            BookSourceCheckRecord(
                sourceUrl = oldUrl,
                checkedAt = 1L,
                sourceFingerprint = "fp",
                overallStatus = "Succeeded",
            )
        )
        db.cacheDao.insert(
            Cache(key = "sourceVariable_$oldUrl", value = "old-secret"),
            Cache(key = "sourceVariable_$targetUrl", value = "new-secret"),
        )

        val bookSourceUrl = "https://with-book.example.com"
        db.bookSourceDao.insert(BookSource(bookSourceUrl = bookSourceUrl, bookSourceName = "有书源"))
        db.bookDao.insert(
            Book(bookUrl = "book-old-1", origin = bookSourceUrl, name = "在读书", author = "作者")
        )

        // 1. 有关联书籍但缺少有效目标时不执行删除
        val missingTarget = safeDeleteUseCase.migrateAndDelete(
            sourceUrls = setOf(bookSourceUrl),
            targetsBySource = mapOf(bookSourceUrl to null),
        )
        assertFalse(missingTarget.single().deleted)
        assertNotNull(db.bookSourceDao.getBookSource(bookSourceUrl))

        // 2. 存在键冲突且未允许覆写时，保留原源并上报冲突键
        val conflictOutcomes = safeDeleteUseCase.migrateAndDelete(
            sourceUrls = setOf(oldUrl),
            targetsBySource = mapOf(oldUrl to targetUrl),
            overwriteDataConflicts = false,
        )
        assertFalse(conflictOutcomes.single().deleted)
        assertEquals(listOf("sourceVariable_$targetUrl"), conflictOutcomes.single().conflictKeys)
        assertNotNull(db.bookSourceDao.getBookSource(oldUrl))

        // 3. 明确允许覆写冲突后迁移成功并删除原源、同步清理校验记录
        val overwrittenOutcomes = safeDeleteUseCase.migrateAndDelete(
            sourceUrls = setOf(oldUrl),
            targetsBySource = mapOf(oldUrl to targetUrl),
            overwriteDataConflicts = true,
        )
        assertTrue(overwrittenOutcomes.single().deleted)
        assertTrue(overwrittenOutcomes.single().migratedSucceeded)
        assertNull(db.bookSourceDao.getBookSource(oldUrl))
        assertNull(db.bookSourceCheckRecordDao.get(oldUrl))
        assertEquals("old-secret", db.cacheDao.get("sourceVariable_$targetUrl")?.value)
    }

    @Test
    fun `mixed batch with zero-book source succeeds and permanent deadline stays zero on merge`() = runBlocking {
        val oldUrl = "https://old-mix.example.com"
        val zeroBookUrl = "https://zero-mix.example.com"
        val targetUrl = "https://target-mix.example.com"
        db.bookSourceDao.insert(
            BookSource(bookSourceUrl = oldUrl, bookSourceName = "旧源"),
            BookSource(bookSourceUrl = zeroBookUrl, bookSourceName = "零书源"),
            BookSource(bookSourceUrl = targetUrl, bookSourceName = "目标源"),
        )
        // 目标源存在永久登录缓存 deadline = 0L，待迁移源存在有限过期缓存 deadline > 0 且无重叠键
        db.cacheDao.insert(
            Cache(key = "sourceVariable_$targetUrl", value = """{"b":"2"}""", deadline = 0L),
            Cache(key = "sourceVariable_$oldUrl", value = """{"a":"1"}""", deadline = System.currentTimeMillis() + 60_000L),
        )
        // 另一存活源下的未知缓存（包含 oldUrl 字符串但属于存活源）不得被误删
        val survivorUrl = "$oldUrl/v2"
        db.bookSourceDao.insert(BookSource(bookSourceUrl = survivorUrl, bookSourceName = "存活源"))
        db.cacheDao.insert(Cache(key = "sourceVariable_$survivorUrl", value = "keep-me"))

        val outcomes = safeDeleteUseCase.migrateAndDelete(
            sourceUrls = setOf(oldUrl, zeroBookUrl),
            targetsBySource = mapOf(oldUrl to targetUrl, zeroBookUrl to null),
            deleteUnknownCache = true,
        )
        assertTrue(outcomes.all { it.deleted })
        assertNull(db.bookSourceDao.getBookSource(oldUrl))
        assertNull(db.bookSourceDao.getBookSource(zeroBookUrl))
        assertEquals(0L, db.cacheDao.get("sourceVariable_$targetUrl")?.deadline)
        assertEquals("keep-me", db.cacheDao.get("sourceVariable_$survivorUrl")?.value)
    }

    @Test
    fun `cookie delete protects shared domain cookie used by target and copy preserves target cookie`() = runBlocking {
        val oldUrl = "https://a.cookie-share.example.com/s1"
        val targetUrl = "https://b.cookie-share.example.com/s2"
        db.bookSourceDao.insert(
            BookSource(bookSourceUrl = oldUrl, bookSourceName = "旧源"),
            BookSource(bookSourceUrl = targetUrl, bookSourceName = "目标源"),
        )
        db.cookieDao.insert(
            Cookie(url = "cookie-share.example.com", cookie = "target-session=1"),
            Cookie(url = oldUrl, cookie = "old-session=2"),
        )

        // 1. Copy 且 overwriteDataConflicts = false 时不覆盖已存在的目标域名 Cookie
        val copyOutcomes = safeDeleteUseCase.migrateAndDelete(
            sourceUrls = setOf(oldUrl),
            targetsBySource = mapOf(oldUrl to targetUrl),
            cookieDecision = CookieMigrationDecision.Copy,
            overwriteDataConflicts = false,
        )
        assertTrue(copyOutcomes.single().deleted)
        assertEquals("target-session=1", db.cookieDao.get("cookie-share.example.com")?.cookie)

        // 2. Delete 时若目标源仍存活且同域，不得删除共享域名 Cookie
        val old2Url = "https://c.cookie-share.example.com/s3"
        db.bookSourceDao.insert(BookSource(bookSourceUrl = old2Url, bookSourceName = "旧源2"))
        val deleteOutcomes = safeDeleteUseCase.migrateAndDelete(
            sourceUrls = setOf(old2Url),
            targetsBySource = mapOf(old2Url to targetUrl),
            cookieDecision = CookieMigrationDecision.Delete,
        )
        assertTrue(deleteOutcomes.single().deleted)
        assertEquals("target-session=1", db.cookieDao.get("cookie-share.example.com")?.cookie)
    }
}
