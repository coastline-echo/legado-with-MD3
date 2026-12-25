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

    @Test
    fun `re-entering same session preserves draft and colliding url save refuses silent overwrite`() = runBlocking {
        val urlA = "https://edit-a.example.com"
        val urlB = "https://edit-b.example.com"
        db.bookSourceDao.insert(
            BookSource(bookSourceUrl = urlA, bookSourceName = "书源A"),
            BookSource(bookSourceUrl = urlB, bookSourceName = "书源B"),
        )

        val viewModel = BookSourceEditViewModel(app, BookSourceRepository(db.bookSourceDao))
        viewModel.onIntent(BookSourceEditIntent.Load(urlA))
        withTimeout(3_000) {
            viewModel.uiState.first { !it.loading && it.errorMessage == null }
        }

        viewModel.onIntent(BookSourceEditIntent.UpdateField("bookSourceName", "修改后A"))
        // 同一编辑会话内再次收到同路由 Load（如旋转屏幕或调试返回），不得丢弃未保存草稿
        viewModel.onIntent(BookSourceEditIntent.Load(urlA))
        val nameValue = viewModel.uiState.value.fieldGroups[BookSourceEditTab.Base]
            ?.firstOrNull { it.path == "bookSourceName" }?.value
        assertEquals("修改后A", nameValue)

        // 将地址改为已存在的 urlB 并保存，不得静默覆写 书源B，且 书源A 与 书源B 均完整保留
        viewModel.onIntent(BookSourceEditIntent.UpdateField("bookSourceUrl", urlB))
        viewModel.onIntent(BookSourceEditIntent.Save)
        withTimeout(3_000) {
            viewModel.uiState.first { !it.saving }
        }
        assertEquals("书源B", db.bookSourceDao.getBookSource(urlB)?.bookSourceName)
        assertNotNull(db.bookSourceDao.getBookSource(urlA))
    }
}
