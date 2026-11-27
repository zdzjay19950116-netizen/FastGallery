package com.fastgallery.local.data.db

import androidx.room.Dao
import androidx.room.Query
import androidx.room.Upsert

/**
 * SD4：`media_index` 的读写。
 *
 * 写入口只有两处：增量扫描落库（先删该目录旧行、再整段插入新行）、删除链路同步删行。
 * `IN (...)` 的批次上限由调用方切块（见 `FolderRepository.chunkedPaths`）。
 */
@Dao
interface MediaIndexDao {

    @Query("SELECT * FROM media_index WHERE volumeId = :volumeId")
    suspend fun byVolume(volumeId: String): List<MediaIndexEntity>

    @Upsert
    suspend fun upsert(items: List<MediaIndexEntity>)

    /** 目录整段替换：先按目录删，再插这一批（两次调用必须包在同一个事务里） */
    @Query("DELETE FROM media_index WHERE volumeId = :volumeId AND folderPath IN (:folderPaths)")
    suspend fun deleteByFolders(volumeId: String, folderPaths: List<String>)

    @Query("DELETE FROM media_index WHERE volumeId = :volumeId")
    suspend fun deleteVolume(volumeId: String)

    /** 卷已经不在挂载列表里（拔卡 / 卸载）：整卷的行一起清 */
    @Query("DELETE FROM media_index WHERE volumeId NOT IN (:keepVolumeIds)")
    suspend fun deleteVolumesNotIn(keepVolumeIds: List<String>)

    /** 设置页"重建索引"用 */
    @Query("DELETE FROM media_index")
    suspend fun deleteAll()
}
