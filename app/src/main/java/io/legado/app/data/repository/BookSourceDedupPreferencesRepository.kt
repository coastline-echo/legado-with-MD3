package io.legado.app.data.repository

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import io.legado.app.service.decodeBookSourceCheckQueue
import io.legado.app.service.encodeBookSourceCheckQueue
import io.legado.app.service.withoutSources
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import java.io.IOException

/**
 * 书源治理本机状态专用 DataStore，与跨设备备份配置彻底隔离，
 * 确保本机去重忽略/保留锁、未完成校验队列不会混入备份恢复。
 */
private val Context.bookSourceGovernanceDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "book_source_governance_local",
    corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
)

data class BookSourceGovernanceLocalState(
    val ignoredGroupIds: Set<String> = emptySet(),
    val retainedSourceUrls: Set<String> = emptySet(),
    val pendingCheckQueueJson: String? = null,
)

interface BookSourceGovernancePreferencesRepository {
    val removedSources: Flow<Set<String>>
    suspend fun removePendingSources(ids: Set<String>)
    val state: Flow<BookSourceGovernanceLocalState>
    suspend fun updateIgnoredGroupIds(transform: (Set<String>) -> Set<String>)
    suspend fun updateRetainedSourceUrls(transform: (Set<String>) -> Set<String>)
    suspend fun setPendingCheckQueueJson(queueJson: String?)
    suspend fun clearPendingCheckQueue()
}

class DefaultBookSourceGovernancePreferencesRepository(
    private val context: Context,
) : BookSourceGovernancePreferencesRepository {

    private companion object {
        val KEY_IGNORED_GROUP_IDS = stringSetPreferencesKey("ignored_group_ids")
        val KEY_RETAINED_SOURCE_URLS = stringSetPreferencesKey("retained_source_urls")
        val KEY_PENDING_CHECK_QUEUE = stringPreferencesKey("pending_check_queue_json")
    }

    override val state: Flow<BookSourceGovernanceLocalState> =
        context.bookSourceGovernanceDataStore.data
            .catch { error ->
                if (error is IOException) emit(emptyPreferences()) else throw error
            }
            .map { prefs ->
                BookSourceGovernanceLocalState(
                    ignoredGroupIds = prefs[KEY_IGNORED_GROUP_IDS].orEmpty(),
                    retainedSourceUrls = prefs[KEY_RETAINED_SOURCE_URLS].orEmpty(),
                    pendingCheckQueueJson = prefs[KEY_PENDING_CHECK_QUEUE],
                )
            }

    override suspend fun updateIgnoredGroupIds(transform: (Set<String>) -> Set<String>) {
        context.bookSourceGovernanceDataStore.edit { prefs ->
            prefs[KEY_IGNORED_GROUP_IDS] = transform(prefs[KEY_IGNORED_GROUP_IDS].orEmpty())
        }
    }

    override suspend fun updateRetainedSourceUrls(transform: (Set<String>) -> Set<String>) {
        context.bookSourceGovernanceDataStore.edit { prefs ->
            prefs[KEY_RETAINED_SOURCE_URLS] = transform(prefs[KEY_RETAINED_SOURCE_URLS].orEmpty())
        }
    }

    override suspend fun setPendingCheckQueueJson(queueJson: String?) {
        context.bookSourceGovernanceDataStore.edit { prefs ->
            if (queueJson.isNullOrBlank()) {
                prefs.remove(KEY_PENDING_CHECK_QUEUE)
            } else {
                prefs[KEY_PENDING_CHECK_QUEUE] = queueJson
            }
        }
    }

    private val removals = MutableSharedFlow<Set<String>>()
    override val removedSources = removals.asSharedFlow()

    override suspend fun removePendingSources(ids: Set<String>) {
        if (ids.isEmpty()) return
        removals.emit(ids)
        context.bookSourceGovernanceDataStore.edit { prefs ->
            val raw = prefs[KEY_PENDING_CHECK_QUEUE] ?: return@edit
            val remaining = encodeBookSourceCheckQueue(decodeBookSourceCheckQueue(raw).withoutSources(ids))
            if (remaining == null) prefs.remove(KEY_PENDING_CHECK_QUEUE)
            else prefs[KEY_PENDING_CHECK_QUEUE] = remaining
        }
    }

    override suspend fun clearPendingCheckQueue() {
        setPendingCheckQueueJson(null)
    }
}
