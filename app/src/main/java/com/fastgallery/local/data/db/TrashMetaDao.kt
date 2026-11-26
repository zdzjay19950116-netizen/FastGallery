package com.fastgallery.local.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query

@Dao
interface TrashMetaDao {

    @Query("SELECT * FROM trash_meta ORDER BY deletedAt DESC")
    suspend fun all(): List<TrashMetaEntity>

    @Query("SELECT COUNT(*) FROM trash_meta")
    suspend fun count(): Int

    @Query("SELECT * FROM trash_meta WHERE id IN (:ids)")
    suspend fun byIds(ids: List<Long>): List<TrashMetaEntity>

    /** 按删除时间升序取过期项，清理时先删最老的 */
    @Query("SELECT * FROM trash_meta WHERE deletedAt < :cutoff ORDER BY deletedAt ASC")
    suspend fun expired(cutoff: Long): List<TrashMetaEntity>

    @Insert
    suspend fun insert(entity: TrashMetaEntity): Long

    @Query("DELETE FROM trash_meta WHERE id IN (:ids)")
    suspend fun deleteIds(ids: List<Long>)

    @Query("DELETE FROM trash_meta")
    suspend fun deleteAll()
}
