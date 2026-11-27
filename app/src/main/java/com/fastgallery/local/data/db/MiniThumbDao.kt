package com.fastgallery.local.data.db

import androidx.room.Dao
import androidx.room.Query
import androidx.room.Upsert

/**
 * SD7：`mini_thumb` 的读写（目录级 96px 兜底图）。
 *
 * 写只有两处：后台补生成（[upsert]，一次一条或小批）、目录/卷被删（[deleteFolder] / [deleteVolume]）。
 * 读只有一处：`bootstrap` 时一次性读全（1500 行、3–5MB），塞进内存里的
 * [com.fastgallery.local.image.MiniThumbStore]；**不在 bind 路径上查库**。
 */
@Dao
interface MiniThumbDao {

    @Query("SELECT * FROM mini_thumb")
    suspend fun all(): List<MiniThumbEntity>

    @Query("SELECT * FROM mini_thumb WHERE volumeId = :volumeId")
    suspend fun byVolume(volumeId: String): List<MiniThumbEntity>

    @Upsert
    suspend fun upsert(items: List<MiniThumbEntity>)

    @Query("SELECT COUNT(*) FROM mini_thumb")
    suspend fun count(): Int

    /** 删目录 / 目录已不存在时同步清掉，别等下次覆盖 */
    @Query("DELETE FROM mini_thumb WHERE volumeId = :volumeId AND path IN (:paths)")
    suspend fun deleteFolders(volumeId: String, paths: List<String>)

    @Query("DELETE FROM mini_thumb WHERE volumeId = :volumeId")
    suspend fun deleteVolume(volumeId: String)

    /** 卷已经不在挂载列表里（拔卡 / 卸载） */
    @Query("DELETE FROM mini_thumb WHERE volumeId NOT IN (:keepVolumeIds)")
    suspend fun deleteVolumesNotIn(keepVolumeIds: List<String>)

    /** 设置页"重建索引"用 */
    @Query("DELETE FROM mini_thumb")
    suspend fun deleteAll()
}
