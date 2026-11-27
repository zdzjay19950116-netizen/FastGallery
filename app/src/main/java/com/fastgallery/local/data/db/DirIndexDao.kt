package com.fastgallery.local.data.db

import androidx.room.Dao
import androidx.room.Query
import androidx.room.Upsert

/**
 * SD4：`dir_index` 的读写。
 *
 * 只给增量扫描用：进扫描前整卷读一次（1500 行，几十毫秒），扫完把变过的目录批量写回。
 * `IN (:paths)` 的批次上限（SQLite 999 个变量）由调用方切块，DAO 不自己拼 SQL。
 */
@Dao
interface DirIndexDao {

    @Query("SELECT * FROM dir_index WHERE volumeId = :volumeId")
    suspend fun byVolume(volumeId: String): List<DirIndexEntity>

    /** SD3：进目录前判断"这个目录有没有被扫过"（没有才做单目录兜底扫描） */
    @Query("SELECT * FROM dir_index WHERE volumeId = :volumeId AND path = :path")
    suspend fun row(volumeId: String, path: String): DirIndexEntity?

    @Upsert
    suspend fun upsert(items: List<DirIndexEntity>)

    @Query("DELETE FROM dir_index WHERE volumeId = :volumeId AND path IN (:paths)")
    suspend fun deletePaths(volumeId: String, paths: List<String>)

    @Query("DELETE FROM dir_index WHERE volumeId = :volumeId")
    suspend fun deleteVolume(volumeId: String)

    /** 卷已经不在挂载列表里（拔卡 / 卸载）：整卷的行一起清 */
    @Query("DELETE FROM dir_index WHERE volumeId NOT IN (:keepVolumeIds)")
    suspend fun deleteVolumesNotIn(keepVolumeIds: List<String>)

    /** 设置页"重建索引"用：全部清掉，下次全量重扫 */
    @Query("DELETE FROM dir_index")
    suspend fun deleteAll()
}
