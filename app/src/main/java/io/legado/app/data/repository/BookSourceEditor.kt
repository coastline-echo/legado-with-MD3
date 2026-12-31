package io.legado.app.data.repository

import androidx.room.withTransaction
import io.legado.app.data.AppDatabase
import io.legado.app.data.entities.BookSource
import io.legado.app.data.entities.sourceVariablePrefix
import io.legado.app.domain.usecase.SourceCacheOwnership
import io.legado.app.domain.usecase.classifySourceCacheKey
import io.legado.app.help.CacheManager
import io.legado.app.help.config.SourceConfig
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

/** URL 改名在一次事务内更新书架引用及独占变量。用户确认后清除原登录状态，不转交凭据。 */
class BookSourceEditor(
    private val db: AppDatabase,
    private val preferences: BookSourceGovernancePreferencesRepository,
) {
    class Conflict : Exception()

    suspend fun save(original: BookSource?, source: BookSource) {
        val old = original?.bookSourceUrl
        val target = source.bookSourceUrl
        val rename = old != null && old != target
        val retained = rename && old in preferences.state.first().retainedSourceUrls
        val invalidated = mutableListOf<String>()
        withContext(NonCancellable) {
            db.withTransaction {
                if (old != target && db.bookSourceDao.has(target)) throw Conflict()
                if (old != null && !db.bookSourceDao.has(old)) throw Conflict()
                if (rename) {
                    if (db.rssSourceDao.has(target) || db.cacheDao.getSourceData(target).isNotEmpty()) throw Conflict()
                    if (!db.rssSourceDao.has(old)) {
                        db.cacheDao.getSourceData(old).forEach { cache ->
                            if (classifySourceCacheKey(cache.key, old) != SourceCacheOwnership.Explicit) return@forEach
                            val key = when (cache.key) {
                                "userInfo_$old", "loginHeader_$old" -> null
                                "sourceVariable_$old" -> "sourceVariable_$target"
                                old -> target
                                else -> sourceVariablePrefix(target) + cache.key.removePrefix(sourceVariablePrefix(old))
                            }
                            if (key != null) {
                                if (classifySourceCacheKey(key, target) != SourceCacheOwnership.Explicit) throw Conflict()
                                db.cacheDao.insert(cache.copy(key = key))
                                invalidated += key
                            }
                            db.cacheDao.delete(cache.key)
                            invalidated += cache.key
                        }
                    }
                    db.bookDao.renameBookSource(old, target, source.bookSourceName)
                    db.bookSourceCheckRecordDao.delete(old)
                    db.bookSourceDao.delete(old)
                }
                db.bookSourceDao.insert(source)
            }
            if (rename) {
                invalidated.forEach { CacheManager.deleteMemory(it) }
                if (retained) preferences.updateRetainedSourceUrls { it - old + target }
                SourceConfig.removeSource(old, db.bookSourceDao.allPart.mapTo(hashSetOf()) { it.bookSourceUrl })
            }
        }
    }
}
