package io.legado.app.ui.book.source.edit

import android.app.Application
import io.legado.app.data.entities.BookSource
import io.legado.app.data.repository.BookSourceRepository
import io.legado.app.support.InMemoryAppDatabaseFixture
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import splitties.init.injectAsAppCtx

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class BookSourceEditViewModelTest {

    private lateinit var app: Application
    private lateinit var fixture: InMemoryAppDatabaseFixture
    private val db get() = fixture.database
    private val mainDispatcher = UnconfinedTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(mainDispatcher)
        app = RuntimeEnvironment.getApplication()
        app.injectAsAppCtx()
        fixture = InMemoryAppDatabaseFixture(app)
    }

    @After
    fun tearDown() {
        fixture.close()
        Dispatchers.resetMain()
    }

    @Test
    fun `loading missing source exposes errorMessage instead of blank source`() = runBlocking {
        val viewModel = BookSourceEditViewModel(app, BookSourceRepository(db.bookSourceDao))
        viewModel.onIntent(BookSourceEditIntent.Load("https://missing.example.com"))

        val errorState = withTimeout(3_000) {
            viewModel.uiState.first { !it.loading }
        }
        assertNotNull(errorState.errorMessage)
    }

    @Test
    fun `saving changed url writes new source and deletes old source`() = runBlocking {
        val oldUrl = "https://old-edit.example.com"
        val newUrl = "https://new-edit.example.com"
        db.bookSourceDao.insert(BookSource(bookSourceUrl = oldUrl, bookSourceName = "原书源"))

        val viewModel = BookSourceEditViewModel(app, BookSourceRepository(db.bookSourceDao))
        viewModel.onIntent(BookSourceEditIntent.Load(oldUrl))
        withTimeout(3_000) {
            viewModel.uiState.first { !it.loading && it.errorMessage == null }
        }

        viewModel.onIntent(BookSourceEditIntent.UpdateField("bookSourceUrl", newUrl))
        viewModel.onIntent(BookSourceEditIntent.Save)

        withTimeout(3_000) {
            viewModel.uiState.first { !it.saving && !it.dirty && db.bookSourceDao.getBookSource(newUrl) != null }
        }
        assertNotNull(db.bookSourceDao.getBookSource(newUrl))
        assertNull(db.bookSourceDao.getBookSource(oldUrl))
        assertFalse(viewModel.uiState.value.dirty)
    }
}
