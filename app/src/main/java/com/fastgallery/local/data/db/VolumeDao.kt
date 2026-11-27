package com.fastgallery.local.data.db

import androidx.room.Dao
import androidx.room.Query
import androidx.room.Upsert

@Dao
interface VolumeDao {

    @Query("SELECT * FROM volumes")
    suspend fun all(): List<VolumeEntity>

    @Upsert
    suspend fun upsert(items: List<VolumeEntity>)

    /**
     * SD4：扫描**成功之后**才落 `lastScanAt`。
     *
     * 以前 `refreshAll` 在扫描前就把 `lastScanAt` 写成"现在"，一旦这轮扫失败（权限被撤 / 拔卡），
     * 10 分钟快速窗口会被脏数据撑住，下次冷启动就会拿着旧索引当真。
     */
    @Query("UPDATE volumes SET lastScanAt = :scanAt WHERE volumeId = :volumeId")
    suspend fun touch(volumeId: String, scanAt: Long)

    @Query("DELETE FROM volumes WHERE volumeId = :volumeId")
    suspend fun delete(volumeId: String)

    @Query("DELETE FROM volumes WHERE volumeId NOT IN (:keepVolumeIds)")
    suspend fun deleteNotIn(keepVolumeIds: List<String>)
}
