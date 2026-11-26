package com.fastgallery.local.data.db

import androidx.room.Dao
import androidx.room.Query
import androidx.room.Upsert

@Dao
interface PendingDeleteDao {

    @Query("SELECT * FROM pending_delete ORDER BY notedAt ASC")
    suspend fun all(): List<PendingDeleteEntity>

    @Query("SELECT COUNT(*) FROM pending_delete")
    suspend fun count(): Int

    @Upsert
    suspend fun upsert(entity: PendingDeleteEntity)

    @Query("DELETE FROM pending_delete WHERE ref = :ref")
    suspend fun delete(ref: String)

    @Query("DELETE FROM pending_delete")
    suspend fun deleteAll()
}
