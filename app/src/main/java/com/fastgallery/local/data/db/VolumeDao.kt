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

    @Query("DELETE FROM volumes WHERE volumeId = :volumeId")
    suspend fun delete(volumeId: String)

    @Query("DELETE FROM volumes WHERE volumeId NOT IN (:keepVolumeIds)")
    suspend fun deleteNotIn(keepVolumeIds: List<String>)
}
