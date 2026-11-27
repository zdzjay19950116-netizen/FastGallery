package com.fastgallery.local.data.db

import androidx.room.Dao
import androidx.room.Query
import androidx.room.Upsert

/**
 * SD4：`media_index` 的写入口；SD3：`media_index` 的读入口（键集分页）。
 *
 * 写入只有两处：扫描落库（先删该目录旧行、再整段插入新行）、删除链路同步删行。
 * `IN (...)` 的批次上限由调用方切块（见 `FolderRepository.chunkedPaths`）。
 *
 * 两条分页 SQL 的游标谓词与 [com.fastgallery.local.data.media.MediaOrder.compare] **严格等价**：
 * 卡上的行 `sortId` 恒为 0，所以
 * - 游标也来自卡（`afterSortId = 0`）→ 同秒按 `path` 倒序续页；
 * - 游标来自内置卷（`afterSortId = _ID > 0`）→ `MediaOrder` 认为卡行（sortId=0）比它更旧，
 *   同一秒的卡行**全部**属于下一页，不能再用 `path` 比较，否则"全部照片"跨卷合并时
 *   会漏掉同一秒里 `path` 排在游标后面的那些卡图。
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

    /** SD3：删图 / 删目录成功后同步删行；批次由调用方切（SQLite 999 变量上限） */
    @Query("DELETE FROM media_index WHERE volumeId = :volumeId AND path IN (:paths)")
    suspend fun deleteRefs(volumeId: String, paths: List<String>)

    @Query("DELETE FROM media_index WHERE volumeId = :volumeId")
    suspend fun deleteVolume(volumeId: String)

    /** 卷已经不在挂载列表里（拔卡 / 卸载）：整卷的行一起清 */
    @Query("DELETE FROM media_index WHERE volumeId NOT IN (:keepVolumeIds)")
    suspend fun deleteVolumesNotIn(keepVolumeIds: List<String>)

    /** 设置页"重建索引"用 */
    @Query("DELETE FROM media_index")
    suspend fun deleteAll()

    /**
     * SD3：进目录的键集分页（T4）。`ORDER BY modified DESC, path DESC` 正好走 `idx_media_folder`。
     *
     * [afterModified] 为 null 表示第一页；[afterSortId] / [afterPath] 见类注释的口径。
     */
    @Query(
        "SELECT * FROM media_index " +
            "WHERE volumeId = :volumeId AND folderPath = :folderPath " +
            "AND (:includeVideos OR isVideo = 0) " +
            "AND (:afterModified IS NULL " +
            "OR modified < :afterModified " +
            "OR (modified = :afterModified " +
            "AND (:afterSortId > 0 OR path < :afterPath))) " +
            "ORDER BY modified DESC, path DESC " +
            "LIMIT :limit",
    )
    suspend fun pageByFolder(
        volumeId: String,
        folderPath: String,
        includeVideos: Boolean,
        afterModified: Long?,
        afterSortId: Long,
        afterPath: String,
        limit: Int,
    ): List<MediaIndexEntity>

    /**
     * SD3："全部照片"的卡卷分页（T8）：不再把整卷读进内存，一页一条 SQL。
     * 走的是 SD3 新增的 `idx_media_time(volumeId, modified, path)`，否则每页都要对 4 万行全排序。
     */
    @Query(
        "SELECT * FROM media_index " +
            "WHERE volumeId = :volumeId " +
            "AND (:includeVideos OR isVideo = 0) " +
            "AND (:afterModified IS NULL " +
            "OR modified < :afterModified " +
            "OR (modified = :afterModified " +
            "AND (:afterSortId > 0 OR path < :afterPath))) " +
            "ORDER BY modified DESC, path DESC " +
            "LIMIT :limit",
    )
    suspend fun pageByVolume(
        volumeId: String,
        includeVideos: Boolean,
        afterModified: Long?,
        afterSortId: Long,
        afterPath: String,
        limit: Int,
    ): List<MediaIndexEntity>

    /** SD3：删整个目录前先把清单定下来（低频重操作，一次性读全，和 P0 的删除口径一致） */
    @Query(
        "SELECT * FROM media_index WHERE volumeId = :volumeId AND folderPath = :folderPath " +
            "AND (:includeVideos OR isVideo = 0) ORDER BY modified DESC, path DESC",
    )
    suspend fun rowsByFolder(
        volumeId: String,
        folderPath: String,
        includeVideos: Boolean,
    ): List<MediaIndexEntity>

    /**
     * SD3：快速窗口"整卷跳过"的一致性守卫 —— 库里的目录张数和索引行数对得上，
     * 才允许不重算 `folder_index`。对不上就退回原来的"读索引 + 重新聚合"。
     */
    @Query("SELECT COUNT(*) FROM media_index WHERE volumeId = :volumeId")
    suspend fun countByVolume(volumeId: String): Int
}
