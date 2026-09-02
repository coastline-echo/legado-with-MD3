package io.legado.app.ui.book.source.manage

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalContext
import io.legado.app.R
import io.legado.app.domain.gateway.CheckSourceSettings
import io.legado.app.ui.widget.components.AppTextField
import io.legado.app.ui.widget.components.button.series.MediumTonalButton
import io.legado.app.ui.widget.components.icon.AppIcons
import io.legado.app.ui.widget.components.modalBottomSheet.AppModalBottomSheet

internal fun BookSourceCheckOptionsUi.toSettings() = CheckSourceSettings(
    timeoutMillis = timeoutSeconds * 1000,
    checkSearch = checkSearch,
    checkDiscovery = checkDiscovery,
    checkInfo = checkInfo,
    checkCategory = checkCategory,
    checkContent = checkContent,
)

@Composable
fun CheckBookSourceSheet(
    sourceIds: Set<String>?,
    options: BookSourceCheckOptionsUi,
    onDismissRequest: () -> Unit,
    onOpenSettings: () -> Unit,
    onConfirm: (Set<String>, String, BookSourceCheckOptionsUi) -> Unit,
) {
    val context = LocalContext.current
    val preferences = remember(context) {
        context.getSharedPreferences("book_source_check", android.content.Context.MODE_PRIVATE)
    }
    var keyword by remember(sourceIds, preferences) {
        mutableStateOf(preferences.getString("keyword", "我的").orEmpty())
    }
    AppModalBottomSheet(
        data = sourceIds,
        onDismissRequest = onDismissRequest,
        title = stringResource(R.string.check_book_source),
        startAction = {
            MediumTonalButton(
                icon = AppIcons.Settings,
                contentDescription = stringResource(R.string.check_source_config),
                onClick = onOpenSettings,
            )
        },
        endAction = {
            MediumTonalButton(
                icon = AppIcons.Check,
                contentDescription = stringResource(R.string.check_book_source),
                onClick = {
                    val normalizedKeyword = keyword.trim().ifBlank { "我的" }
                    keyword = normalizedKeyword
                    preferences.edit().putString("keyword", normalizedKeyword).apply()
                    sourceIds?.let { onConfirm(it, normalizedKeyword, options) }
                },
            )
        },
    ) {
        AppTextField(
            value = keyword,
            onValueChange = {
                keyword = it
                preferences.edit().putString("keyword", it).apply()
            },
            label = stringResource(R.string.search_book_key),
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = 16.dp),
            singleLine = true,
        )
    }
}
