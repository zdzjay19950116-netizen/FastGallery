package com.fastgallery.local.data.db

import androidx.room.Dao
import androidx.room.Query
import androidx.room.Upsert

@Dao
interface FolderIndexDao {

    @Query("SELECT * FROM folder_index")
    suspend fun all(): List<FolderIndexEntity>

    @Query("SELECT * FROM folder_index WHERE volumeId = :volumeId")
    suspend fun byVolume(volumeId: String): List<FolderIndexEntity>

    @Upsert
    suspend fun upsert(items: List<FolderIndexEntity>)

    @Query("DELETE FROM folder_index WHERE volumeId = :volumeId AND path IN (:paths)")
    suspend fun deletePaths(volumeId: String, paths: List<String>)

    @Query("DELETE FROM folder_index WHERE volumeId = :volumeId")
    suspend fun deleteVolume(volumeId: String)

    @Query("DELETE FROM folder_index WHERE volumeId NOT IN (:keepVolumeIds)")
    suspend fun deleteVolumesNotIn(keepVolumeIds: List<String>)
}
