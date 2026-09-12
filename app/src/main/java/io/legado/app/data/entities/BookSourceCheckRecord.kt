package io.legado.app.data.entities

import androidx.room.Entity
import androidx.room.PrimaryKey

/** 书源网络检测的持久化结果，包含阶段状态、关键词、设置指纹和最终响应地址。 */
@Entity(tableName = "book_source_check_records")
data class BookSourceCheckRecord(
    @PrimaryKey val sourceUrl: String,
    val checkedAt: Long,
    val sourceFingerprint: String,
    val overallStatus: String,
    val searchStatus: String? = null,
    val exploreStatus: String? = null,
    val infoStatus: String? = null,
    val tocStatus: String? = null,
    val contentStatus: String? = null,
    val searchInfoStatus: String? = null,
    val exploreInfoStatus: String? = null,
    val searchTocStatus: String? = null,
    val exploreTocStatus: String? = null,
    val searchContentStatus: String? = null,
    val exploreContentStatus: String? = null,
    val loginStatus: String? = null,
    val responseTime: Long = 0L,
    val errorMessage: String? = null,
    val keyword: String = "",
    val settingsJson: String = "",
    val resolvedUrl: String? = null,
)
