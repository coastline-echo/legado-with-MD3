package io.legado.app.data.repository

import io.legado.app.data.dao.BookSourceDedupScanRecordDao
import io.legado.app.data.entities.BookSourceDedupScanRecord
import kotlinx.coroutines.flow.Flow

interface BookSourceDedupScanRepository {
    suspend fun get(): BookSourceDedupScanRecord?
    fun flow(): Flow<BookSourceDedupScanRecord?>
    suspend fun save(record: BookSourceDedupScanRecord)
    suspend fun clear()
}

class DefaultBookSourceDedupScanRepository(
    private val dao: BookSourceDedupScanRecordDao,
) : BookSourceDedupScanRepository {
    override suspend fun get(): BookSourceDedupScanRecord? = dao.get()
    override fun flow(): Flow<BookSourceDedupScanRecord?> = dao.flow()
    override suspend fun save(record: BookSourceDedupScanRecord) = dao.upsert(record)
    override suspend fun clear() = dao.clear()
}
