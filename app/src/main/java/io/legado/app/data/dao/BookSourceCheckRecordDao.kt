package io.legado.app.data.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import io.legado.app.data.entities.BookSource
import io.legado.app.domain.usecase.behaviorFingerprint
import io.legado.app.data.entities.BookSourceCheckRecord
import kotlinx.coroutines.flow.Flow

@Dao
interface BookSourceCheckRecordDao {
    @Query("SELECT * FROM book_sources WHERE bookSourceUrl = :url")
    suspend fun currentSource(url: String): BookSource?

    @Transaction
    suspend fun saveCurrent(record: BookSourceCheckRecord): Boolean {
        val source = currentSource(record.sourceUrl) ?: return false
        if (source.behaviorFingerprint() != record.sourceFingerprint) return false
        upsert(record)
        return true
    }

    @Query("select * from book_source_check_records")
    fun flowAll(): Flow<List<BookSourceCheckRecord>>

    @Query("select * from book_source_check_records")
    suspend fun getAll(): List<BookSourceCheckRecord>

    @Query("select * from book_source_check_records where sourceUrl = :sourceUrl")
    suspend fun get(sourceUrl: String): BookSourceCheckRecord?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(record: BookSourceCheckRecord)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(records: List<BookSourceCheckRecord>)

    @Query("delete from book_source_check_records where sourceUrl = :sourceUrl")
    suspend fun delete(sourceUrl: String)

    @Query("delete from book_source_check_records where sourceUrl in (:sourceUrls)")
    suspend fun deleteByUrls(sourceUrls: List<String>)

    @Query("delete from book_source_check_records")
    suspend fun deleteAll()
}
