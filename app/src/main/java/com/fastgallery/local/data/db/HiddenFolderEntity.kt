package com.fastgallery.local.data.db

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Query
import androidx.room.Upsert

/**
 * 隐藏的文件夹（P0 规格表 R13 / F7）。
 *
 * 只记"哪个卷的哪个相对路径被藏了"，不碰文件本身：隐藏是可逆的展示口径，
 * 删掉这一行立刻回来，和"删除文件夹"是两件事（后者走 DeleteEngine）。
 * 主键是 (volumeId, path)：同一路径在不同卷下是不同目录。
 */
@Entity(tableName = "hidden_folder", primaryKeys = ["volumeId", "path"])
data class HiddenFolderEntity(
    val volumeId: String,
    val path: String,
    val createdAt: Long = System.currentTimeMillis(),
)

@Dao
interface HiddenFolderDao {

    @Query("SELECT * FROM hidden_folder")
    suspend fun all(): List<HiddenFolderEntity>

    @Upsert
    suspend fun upsert(row: HiddenFolderEntity)

    @Query("DELETE FROM hidden_folder WHERE volumeId = :volumeId AND path = :path")
    suspend fun delete(volumeId: String, path: String)

    @Query("SELECT COUNT(*) FROM hidden_folder")
    suspend fun count(): Int
}
