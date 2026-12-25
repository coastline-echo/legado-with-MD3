package io.legado.app.data.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import io.legado.app.data.entities.BookSourceDedupScanRecord
import kotlinx.coroutines.flow.Flow

@Dao
interface BookSourceDedupScanRecordDao {
    @Query("select * from book_source_dedup_scan_records where id = 1")
    suspend fun get(): BookSourceDedupScanRecord?

    @Query("select * from book_source_dedup_scan_records where id = 1")
    fun flow(): Flow<BookSourceDedupScanRecord?>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(record: BookSourceDedupScanRecord)

    @Query("delete from book_source_dedup_scan_records")
    suspend fun clear()
}
