package com.fastgallery.local.delete

import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import com.fastgallery.local.core.log.Lg
import com.fastgallery.local.data.db.TrashMetaDao
import com.fastgallery.local.data.db.TrashMetaEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 私有回收站（§9.2「可选：回收站」）。
 *
 * 目录：`filesDir/trash/<yyyyMMdd>/<原文件名>`。
 * - 同卷：`renameTo` 瞬间完成（内置存储删图走这条）
 * - 跨卷：copy + 校验 + 删源（卡上的图，默认不进回收站，见 [DeletePrefs.skipTrashOnRemovable]）
 * - `content://` 拿不到真实路径时：流拷贝进回收站，再删 MediaStore 行（速度慢，兜底用）
 *
 * 一律写内置存储：卡上随机写只有几 MB/s，把回收站放卡上会把浏览拖垮（§6.1 同样的道理）。
 */
class TrashStore(private val context: Context, private val dao: TrashMetaDao) {

    private val appContext = context.applicationContext
    private val resolver get() = appContext.contentResolver
    private val root = File(appContext.filesDir, DIR_NAME)

    data class MoveResult(
        val entity: TrashMetaEntity?,
        val reason: DeleteFailureReason? = null,
        val detail: String? = null,
    )

    suspend fun list(): List<TrashMetaEntity> = withContext(Dispatchers.IO) { dao.all() }

    suspend fun count(): Int = withContext(Dispatchers.IO) { dao.count() }

    /** 把一个文件移进回收站并落库；失败的项会带回原因，由调用方汇总提示 */
    suspend fun move(item: DeleteItem): MoveResult = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        val day = File(root, DAY_FORMAT.format(Date(now)))
        if (!day.isDirectory && !day.mkdirs()) {
            return@withContext MoveResult(null, DeleteFailureReason.NO_SOURCE, "无法创建回收站目录")
        }
        val name = item.name.ifBlank { item.ref.substringAfterLast('/') }.ifBlank { FALLBACK_NAME }
        val dest = uniqueTarget(day, name)
        val source = MediaPaths.absolutePath(appContext, item.ref)
        var originalPath = source?.absolutePath.orEmpty()

        val moved = if (source != null && source.isFile) {
            moveFile(source, dest)
        } else {
            copyFromContent(item.ref, dest)
        }
        if (!moved) {
            runCatching { dest.delete() }
            val reason = when {
                item.isRemovable -> DeleteFailureReason.OCCUPIED
                else -> DeleteFailureReason.NO_SOURCE
            }
            return@withContext MoveResult(null, reason, "无法移入回收站")
        }

        // 源这边要清干净：content:// 删行，普通路径靠 scanFile 让系统把索引撤掉
        if (item.isContent) {
            runCatching { resolver.delete(Uri.parse(item.ref), null, null) }
                .onFailure { Lg.w("trash: media row delete failed ref=${item.ref} ${it.message}") }
        }
        if (originalPath.isNotBlank()) {
            runCatching {
                MediaScannerConnection.scanFile(appContext, arrayOf(originalPath), null, null)
            }
        }

        val entity = TrashMetaEntity(
            originalPath = originalPath,
            originalRef = item.ref,
            displayName = name,
            trashedPath = dest.absolutePath,
            sizeBytes = dest.length(),
            deletedAt = now,
            isVideo = item.isVideo,
            volumeId = item.volumeId,
        )
        val id = dao.insert(entity)
        Lg.i("P6 trash moved name=$name size=${entity.sizeBytes} from=$originalPath")
        MoveResult(entity.copy(id = id))
    }

    /** 恢复一条：搬回原路径（重名自动加序号），scanFile 重新入库 */
    suspend fun restore(entity: TrashMetaEntity): Boolean = withContext(Dispatchers.IO) {
        val trashed = File(entity.trashedPath)
        if (!trashed.isFile) {
            dao.deleteIds(listOf(entity.id))
            Lg.w("trash restore: file missing id=${entity.id}")
            return@withContext false
        }
        if (entity.originalPath.isBlank()) return@withContext false
        val original = File(entity.originalPath)
        val parent = original.parentFile ?: return@withContext false
        if (!parent.isDirectory && !parent.mkdirs()) return@withContext false
        val dest = uniqueTarget(parent, original.name)
        if (!moveFile(trashed, dest)) return@withContext false
        runCatching {
            MediaScannerConnection.scanFile(appContext, arrayOf(dest.absolutePath), null, null)
        }
        dao.deleteIds(listOf(entity.id))
        cleanupDayDir(trashed.parentFile)
        Lg.i("P6 trash restored name=${entity.displayName} to=${dest.absolutePath}")
        true
    }

    /** 7 天到期清理；返回清掉的条数 */
    suspend fun purgeExpired(retentionDays: Int): Int = withContext(Dispatchers.IO) {
        val cutoff = System.currentTimeMillis() - retentionDays * DAY_MS
        val expired = dao.expired(cutoff)
        if (expired.isEmpty()) return@withContext 0
        var removed = 0
        for (entity in expired) {
            runCatching { File(entity.trashedPath).delete() }
            dao.deleteIds(listOf(entity.id))
            removed++
        }
        cleanupAllEmptyDirs()
        Lg.i("P6 trash purge expired=$removed days=$retentionDays")
        removed
    }

    /** 彻底清空（"清空回收站"与"彻底删除"共用） */
    suspend fun deleteEntities(ids: List<Long>): Int = withContext(Dispatchers.IO) {
        if (ids.isEmpty()) return@withContext 0
        val rows = dao.byIds(ids)
        var removed = 0
        for (entity in rows) {
            runCatching { File(entity.trashedPath).delete() }
            dao.deleteIds(listOf(entity.id))
            removed++
        }
        cleanupAllEmptyDirs()
        Lg.i("P6 trash purge manually removed=$removed")
        removed
    }

    suspend fun clearAll(): Int = withContext(Dispatchers.IO) {
        val rows = dao.all()
        for (entity in rows) runCatching { File(entity.trashedPath).delete() }
        dao.deleteAll()
        runCatching { root.listFiles()?.forEach { it.deleteRecursively() } }
        Lg.i("P6 trash cleared items=${rows.size}")
        rows.size
    }

    // ------------------------------------------------------------------ 文件搬运

    private fun moveFile(source: File, dest: File): Boolean {
        if (!source.isFile) return false
        if (source.renameTo(dest)) return true

        val copied = runCatching {
            source.inputStream().use { input ->
                dest.outputStream().use { output -> input.copyTo(output, BUFFER_BYTES) }
            }
            true
        }.getOrElse { t ->
            Lg.e("trash copy failed ${source.absolutePath} -> ${dest.absolutePath}", t)
            false
        }
        if (!copied) return false
        val expected = source.length()
        if (expected > 0L && dest.length() != expected) {
            runCatching { dest.delete() }
            return false
        }
        if (!runCatching { source.delete() }.getOrDefault(false)) {
            // 源删不掉（只读卡）：副本撤掉，别留两份
            runCatching { dest.delete() }
            return false
        }
        return true
    }

    private fun copyFromContent(ref: String, dest: File): Boolean {
        val input = runCatching { resolver.openInputStream(Uri.parse(ref)) }.getOrNull() ?: return false
        return runCatching {
            input.use { source -> dest.outputStream().use { sink -> source.copyTo(sink, BUFFER_BYTES) } }
            true
        }.getOrElse { t ->
            Lg.e("trash stream copy failed ref=$ref", t)
            false
        }
    }

    /** 同名时加 " (1)" 后缀，避免覆盖回收站里已有的同名文件 */
    private fun uniqueTarget(dir: File, name: String): File {
        var candidate = File(dir, name)
        if (!candidate.exists()) return candidate
        val base = name.substringBeforeLast('.', name)
        val extension = name.substringAfterLast('.', "")
        var index = 1
        while (candidate.exists() && index <= MAX_UNIQUE) {
            val next = if (extension.isEmpty()) "$base ($index)" else "$base ($index).$extension"
            candidate = File(dir, next)
            index++
        }
        return candidate
    }

    private fun cleanupDayDir(dir: File?) {
        if (dir == null) return
        val children = dir.listFiles() ?: return
        if (children.isEmpty()) runCatching { dir.delete() }
    }

    private fun cleanupAllEmptyDirs() {
        root.listFiles()?.forEach { dir ->
            if (dir.isDirectory && dir.listFiles()?.isEmpty() == true) runCatching { dir.delete() }
        }
    }

    companion object {
        private const val DIR_NAME = "trash"
        private const val BUFFER_BYTES = 64 * 1024
        private const val MAX_UNIQUE = 999
        private const val FALLBACK_NAME = "file"
        private const val DAY_MS = 24L * 60 * 60 * 1000
        private val DAY_FORMAT = SimpleDateFormat("yyyyMMdd", Locale.US)
    }
}
