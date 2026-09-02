package io.legado.app.data.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import io.legado.app.data.entities.Cache

@Dao
interface CacheDao {

    /** 导入冲突预览使用：检查书源变量、用户信息、登录头和相关缓存是否存在。 */
    @Query("SELECT EXISTS(SELECT 1 FROM caches WHERE `key` = :sourceUrl OR `key` = 'sourceVariable_' || :sourceUrl OR `key` LIKE 'v_' || :sourceUrl || '_%' OR `key` = 'userInfo_' || :sourceUrl OR `key` = 'loginHeader_' || :sourceUrl)")
    fun hasSourceData(sourceUrl: String): Boolean

    @Query("SELECT `key` FROM caches")
    fun allKeys(): List<String>

    @Query("SELECT * FROM caches WHERE `key` = :sourceUrl OR `key` = 'sourceVariable_' || :sourceUrl OR `key` LIKE 'v_' || :sourceUrl || '_%' OR `key` = 'userInfo_' || :sourceUrl OR `key` = 'loginHeader_' || :sourceUrl")
    fun getSourceData(sourceUrl: String): List<Cache>

    @Query("select * from caches where `key` = :key")
    fun get(key: String): Cache?

    @Query("select * from caches where `key` in (:keys)")
    fun getByKeys(keys: List<String>): List<Cache>

    @Query("select value from caches where `key` = :key and (deadline = 0 or deadline > :now)")
    fun get(key: String, now: Long): String?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun insert(vararg cache: Cache)

    @Query("delete from caches where `key` = :key")
    fun delete(key: String)

    @Query(
        """delete from caches where `key` like 'v_' || :key || '_%'
        or `key` = 'userInfo_' || :key
        or `key` = 'loginHeader_' || :key
        or `key` = 'sourceVariable_' || :key"""
    )
    fun deleteSourceVariables(key: String)

    @Query("delete from caches where deadline > 0 and deadline < :now")
    fun clearDeadline(now: Long)

}
