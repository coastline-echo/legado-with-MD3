package io.legado.app.ui.book.source.manage

import android.app.Application
import io.legado.app.data.entities.BookSource
import io.legado.app.data.repository.BookSourceImporter
import io.legado.app.data.repository.BookSourceLocalReferenceRepository
import io.legado.app.data.repository.ImportTargetChanged
import io.legado.app.domain.gateway.BookSourceCheckGateway
import io.legado.app.domain.gateway.BookSourceCheckState
import io.legado.app.domain.gateway.CheckSourceSettings
import io.legado.app.domain.usecase.BookSourceImportDecision
import io.legado.app.help.config.AppConfigStore
import io.legado.app.support.InMemoryAppDatabaseFixture
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import splitties.init.injectAsAppCtx

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class BookSourceImportCommitTest {
    @Test
    fun `replacement selection and keep both persist only chosen rows and reject stale edits atomically`() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        app.injectAsAppCtx()
        AppConfigStore.init(app)
        okhttp3.OkHttp.initialize(app)
        InMemoryAppDatabaseFixture(app).use { fixture ->
            val db = fixture.database
            val dao = db.bookSourceDao
            val gateway = object : BookSourceCheckGateway {
                override val state = MutableStateFlow(BookSourceCheckState())
                override suspend fun check(sourceIds: Set<String>, keyword: String, settingsOverride: CheckSourceSettings?) =
                    error("unexpected")
                override suspend fun clearResults(sourceIds: Set<String>) = error("unexpected")
                override suspend fun refreshExpiration(sourceIds: Set<String>) = Unit
            }
            val importer = BookSourceImporter(
                app, db, BookSourceLocalReferenceRepository(db.bookDao, db.cookieDao, db.cacheDao), gateway,
            )
            val local = BookSource(bookSourceUrl = "https://a.example.com", bookSourceName = "local")
            val conflict = local.copy(bookSourceUrl = local.bookSourceUrl + "##test", bookSourceName = "incoming")
            val other = local.copy(bookSourceUrl = "https://b.example.com")
            dao.insert(local)
            val session = importer.open(listOf(conflict, other))
            val items = buildBookSourceImportWrappers(session.analysis())
            val chosen = setBookSourceImportDecision(items, 0, BookSourceImportDecision.KeepBoth)
            val filtered = toggleAllBookSourceImportItems(chosen, true, BookSourceImportStatusFilter.Conflict, "")
            val plan = prepareBookSourcesForSave(BookSourceImportUiState.Success("", filtered)) as BookSourceSavePlan.Ready
            val receipt = importer.save(session, plan.sources)
            assertEquals(setOf(conflict.bookSourceUrl), receipt.saved)
            assertEquals("local", dao.getBookSource(local.bookSourceUrl)?.bookSourceName)
            assertEquals("incoming", dao.getBookSource(conflict.bookSourceUrl)?.bookSourceName)
            assertNull(dao.getBookSource(other.bookSourceUrl))

            val next = importer.open(listOf(local, other))
            dao.insert(local.copy(bookSourceName = "concurrent"))
            val failure = runCatching { importer.save(next, listOf(other, local)) }.exceptionOrNull()
            assertTrue(failure is ImportTargetChanged)
            assertEquals("concurrent", dao.getBookSource(local.bookSourceUrl)?.bookSourceName)
            assertNull(dao.getBookSource(other.bookSourceUrl))
        }
    }
}
