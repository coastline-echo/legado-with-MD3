package io.legado.app.data.entities

import androidx.room.Entity
import androidx.room.PrimaryKey

/** 去重扫描任务及最近一次结果快照；JSON 内容由领域层负责编码。 */
@Entity(tableName = "book_source_dedup_scan_records")
data class BookSourceDedupScanRecord(
    @PrimaryKey val id: Int = 1,
    val status: String,
    val phase: String? = null,
    val completed: Int = 0,
    val total: Int = 0,
    val sourceSignature: String = "",
    val algorithmVersion: Int = 1,
    val resultJson: String? = null,
    val checkpointJson: String? = null,
    val updatedAt: Long = 0L,
)
