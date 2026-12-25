package io.legado.app.feature.booksource.dedup

import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.legado.app.service.BookSourceCheckService
import kotlinx.coroutines.flow.collectLatest
import org.koin.androidx.compose.koinViewModel

@Composable
fun BookSourceDedupRoute(
    viewModel: BookSourceDedupViewModel = koinViewModel(),
    onBackClick: () -> Unit,
    onEditSource: (String) -> Unit,
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val snackbarHostState = remember { SnackbarHostState() }

    LaunchedEffect(viewModel) {
        viewModel.effects.collectLatest { effect ->
            when (effect) {
                is BookSourceDedupEffect.ShowMessage -> {
                    snackbarHostState.showSnackbar(
                        message = effect.message,
                        withDismissAction = true,
                    )
                }

                is BookSourceDedupEffect.StartCheck -> {
                    BookSourceCheckService.start(
                        context = context,
                        ids = effect.sourceUrls,
                        keyword = effect.keyword,
                        settings = effect.settings,
                    )
                }

                BookSourceDedupEffect.CancelCheck -> BookSourceCheckService.stop(context)
                BookSourceDedupEffect.ResumeCheckQueue -> BookSourceCheckService.resume(context)
            }
        }
    }

    BookSourceDedupScreen(
        state = state,
        snackbarHostState = snackbarHostState,
        onIntent = viewModel::onIntent,
        onBackClick = onBackClick,
        onEditSource = onEditSource,
    )
}
