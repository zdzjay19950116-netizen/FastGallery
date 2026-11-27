package com.fastgallery.local.delete

import android.content.Context
import android.content.IntentSender
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.SystemClock
import android.provider.MediaStore
import com.fastgallery.local.core.log.Lg
import com.fastgallery.local.core.perf.Perf
import com.fastgallery.local.core.permission.PermissionHelper
import com.fastgallery.local.data.db.GalleryDatabase
import com.fastgallery.local.data.db.PendingDeleteEntity
import com.fastgallery.local.data.db.TrashMetaEntity
import com.fastgallery.local.data.prefs.DeletePrefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 删除的唯一入口（§9.2 三条路径 + §9.3 一致性 + §9.6 卡上删除）。
 *
 * 分支顺序写死，不许在 UI 里再判断一次：
 * 1. 回收站模式：能进回收站的先 rename 进去（默认卡上不进）
 * 2. 有「所有文件访问」：`resolver.delete` / `File.delete`，无弹窗
 * 3. 没有 / 被 ROM 拦（SecurityException）：这批改走系统 `createDeleteRequest`，每批 200
 *
 * 手感上的取舍：`delete()` 只做"调用"，不等 1 秒复查就返回，UI 立刻把项摘掉；
 * 复查由 [verify] 在后台补，发现其实没删掉再拉回来提示 —— 500 张才能真的做到 1 秒级。
 */
class DeleteEngine(
    private val context: Context,
    private val db: GalleryDatabase,
    private val trash: TrashStore,
    private val prefs: DeletePrefs,
) {

    private val appContext = context.applicationContext
    private val resolver get() = appContext.contentResolver

    // ------------------------------------------------------------------ 删除

    /**
     * @param onProgress 每结算一项（删掉 / 转系统确认 / 失败都算）回调一次，参数是本轮累计已结算数。
     * 默认空实现，网格页与查看器的现有调用不用改。
     */
    suspend fun delete(
        items: List<DeleteItem>,
        mode: DeleteMode,
        onProgress: (Int) -> Unit = {},
    ): DeleteOutcome =
        withContext(Dispatchers.IO) {
            if (items.isEmpty()) return@withContext DeleteOutcome()

            val started = SystemClock.elapsedRealtime()
            val removed = ArrayList<DeleteItem>(items.size)
            val trashedIds = ArrayList<Long>()
            val needsConfirm = ArrayList<DeleteItem>()
            val failures = ArrayList<DeleteFailure>()
            val scanPaths = ArrayList<String>(items.size)
            var settled = 0
            val settle: () -> Unit = {
                settled++
                runCatching { onProgress(settled) }
            }

            // 能不能直删要最先算：回收站靠 rename，没「所有文件访问」时连真实路径都拿不到
            val canDirect = PermissionHelper.canDeleteDirectly()

            // 1) 回收站分支（没全盘权限时回收站不可用，直接落到系统确认框，不硬判失败）
            val trashTargets =
                if (mode == DeleteMode.TRASH && canDirect) items.filter { canTrash(it) } else emptyList()
            val trashedRefs = HashSet<String>(trashTargets.size)
            val confirmRefs = HashSet<String>(items.size)
            for (item in trashTargets) {
                trashedRefs.add(item.ref)
                val result = trash.move(item)
                val entity = result.entity
                if (entity != null) {
                    removed.add(item)
                    trashedIds.add(entity.id)
                } else {
                    val reason = result.reason ?: DeleteFailureReason.UNKNOWN
                    if (reason == DeleteFailureReason.NO_SOURCE || reason == DeleteFailureReason.NO_PERMISSION) {
                        // 拿不到真实文件（多数是没全盘权限）：降级成系统确认框
                        Lg.i("P6 trash unavailable ref=${item.ref} reason=$reason -> system confirm")
                        confirmRefs.add(item.ref)
                        needsConfirm.add(item)
                    } else {
                        failures.add(DeleteFailure(item, reason, result.detail))
                    }
                }
                settle()
            }

            // 2) 直删 / 3) 系统确认框
            val directItems =
                items.filter { it.isContent && it.ref !in trashedRefs && it.ref !in confirmRefs }
            val fileItems =
                items.filter { !it.isContent && it.ref !in trashedRefs && it.ref !in confirmRefs }

            if (!canDirect) {
                needsConfirm.addAll(directItems)
                repeat(directItems.size) { settle() }
            } else {
                deleteInBatches(directItems, removed, needsConfirm, failures, settle)
            }
            for (item in fileItems) {
                val failure = deleteFile(item, scanPaths)
                if (failure != null) failures.add(failure) else removed.add(item)
                settle()
            }

            if (scanPaths.isNotEmpty()) {
                runCatching {
                    MediaScannerConnection.scanFile(appContext, scanPaths.toTypedArray(), null, null)
                }.onFailure { Lg.w("delete scanFile failed paths=${scanPaths.size} ${it.message}") }
            }

            // SD3：删掉的卡上文件同步从 media_index 摘掉 —— 否则重进目录会看到"幽灵格子"，
            // 要等下一次增量扫描（目录 fileCount 变了）才被清掉。卡卷才建索引，内置卷不用管。
            syncMediaIndex(removed)

            val elapsed = SystemClock.elapsedRealtime() - started
            Lg.i(
                "P6 delete ms=$elapsed requested=${items.size} removed=${removed.size} " +
                    "trashed=${trashedIds.size} confirm=${needsConfirm.size} fail=${failures.size} " +
                    "mode=$mode direct=$canDirect",
            )
            // 兜底对齐：中途任何分支没结算到，也让进度条走到头
            if (settled != items.size) runCatching { onProgress(items.size) }
            DeleteOutcome(
                requested = items.size,
                removed = removed,
                trashedIds = trashedIds,
                needsConfirm = needsConfirm,
                failures = failures,
                elapsedMs = elapsed,
            )
        }

    /**
     * 直删走 `_id IN (...)` 批量 + 有限并发：逐条 `resolver.delete` 每次约 8~9ms，500 张要 7 秒；
     * 单线程分批 200 降到 1.5 秒；再按 100 一批并发 4 路，模拟器实测 500 张约 1.1 秒（瓶颈是模拟 SD 的 unlink）。
     * 某一批返回的删除数对不上（ROM 拒 / 选择条件不支持）时，退回逐条，保证不漏判失败。
     */
    private suspend fun deleteInBatches(
        items: List<DeleteItem>,
        removed: MutableList<DeleteItem>,
        needsConfirm: MutableList<DeleteItem>,
        failures: MutableList<DeleteFailure>,
        settle: () -> Unit = {},
    ) {
        if (items.isEmpty()) return
        val lock = Any()
        var batched = 0
        val retry = ArrayList<DeleteItem>()
        val gate = Semaphore(BATCH_PARALLELISM)
        coroutineScope {
            for ((base, group) in items.groupBy { DeleteBatching.collectionOf(it.ref) }) {
                group.chunked(DeleteBatching.CHUNK).map { chunk ->
                    async(Dispatchers.IO) {
                        val ids = chunk.mapNotNull { DeleteBatching.idOf(it.ref) }
                        val deleted = if (ids.size != chunk.size) null else gate.withPermit {
                            runCatching {
                                resolver.delete(Uri.parse(base), DeleteBatching.selectionOf(ids), null)
                            }.getOrNull()
                        }
                        // R1 真机验收补丁：谁回来谁结算，别攒到 awaitAll 之后。
                        // 内置存储只有一个 collection，原来的写法是整批并发跑完才 settle，
                        // 3000 张会一直显示「正在删除 0 / 3000」，直到最后一刻跳满。
                        synchronized(lock) {
                            if (deleted != null && deleted >= chunk.size) {
                                removed.addAll(chunk)
                                batched++
                                repeat(chunk.size) { settle() }
                            } else {
                                retry.addAll(chunk)
                            }
                        }
                    }
                }.awaitAll()
            }
        }
        if (retry.isNotEmpty()) deleteOneByOne(retry, removed, needsConfirm, failures, settle)
        Lg.i("P6 delete batch chunks=$batched retry=${retry.size} items=${items.size}")
    }

    private suspend fun deleteOneByOne(
        items: List<DeleteItem>,
        removed: MutableList<DeleteItem>,
        needsConfirm: MutableList<DeleteItem>,
        failures: MutableList<DeleteFailure>,
        settle: () -> Unit = {},
    ) {
        for (item in items) {
            try {
                val count = resolver.delete(Uri.parse(item.ref), null, null)
                if (count > 0) {
                    removed.add(item)
                } else {
                    notePending(item, DeleteFailureReason.NO_SOURCE)
                    failures.add(DeleteFailure(item, DeleteFailureReason.NO_SOURCE))
                }
            } catch (security: SecurityException) {
                // 全盘权限被 ROM 拦掉，或文件属于别的 App：降级成系统确认框
                needsConfirm.add(item)
            } catch (t: Throwable) {
                val reason = classify(t)
                notePending(item, reason)
                failures.add(DeleteFailure(item, reason, t.message))
            }
            settle()
        }
    }

    private suspend fun deleteFile(item: DeleteItem, scanPaths: MutableList<String>): DeleteFailure? {
        val file = File(item.ref)
        if (!file.exists()) return null
        val parent = file.parentFile
        if (parent == null || !parent.exists()) {
            // 卡已经拔了：记进 pending_delete，等重新挂载或下次启动再复查（§9.6）
            notePending(item, DeleteFailureReason.UNMOUNTED)
            return DeleteFailure(item, DeleteFailureReason.UNMOUNTED)
        }
        if (!file.canWrite()) return DeleteFailure(item, DeleteFailureReason.READ_ONLY)
        val deleted = try {
            file.delete()
        } catch (t: Throwable) {
            val reason = classify(t)
            notePending(item, reason)
            return DeleteFailure(item, reason, t.message)
        }
        if (!deleted) {
            notePending(item, DeleteFailureReason.ROM_BLOCKED)
            return DeleteFailure(item, DeleteFailureReason.ROM_BLOCKED)
        }
        scanPaths.add(item.ref)
        return null
    }

    // ------------------------------------------------------------------ 索引同步（SD3）

    /**
     * 删成功（含进回收站、转系统确认框但已移除）的卡上文件，同步删 `media_index` 行。
     *
     * 网格批量删、查看器单张删、删整个目录都走这里 —— 只认 `isRemovable`，卡卷才有索引行。
     * 失败不影响删除结果（索引落后一拍最多多显示一格，下一次扫描会修），所以只记日志不抛。
     */
    private suspend fun syncMediaIndex(removed: List<DeleteItem>) {
        val targets = removed.filter { it.isRemovable }
        if (targets.isEmpty()) return
        runCatching {
            targets.groupBy { it.volumeId }.forEach { (volumeId, items) ->
                items.map { it.ref }.chunked(INDEX_CHUNK).forEach { chunk ->
                    db.mediaIndexDao().deleteRefs(volumeId, chunk)
                }
            }
            Lg.i("SD3 media_index synced refs=${targets.size} volumes=${targets.map { it.volumeId }.distinct().size}")
            Perf.mark(
                "index.delete",
                "refs" to targets.size,
                "volumes" to targets.map { it.volumeId }.distinct().size,
            )
        }.onFailure {
            Lg.w("SD3 media_index sync failed refs=${targets.size} ${it.message}")
        }
    }

    // ------------------------------------------------------------------ 系统确认框

    /** 按 200 一批切成 IntentSender；拿不到的一批直接跳过（不阻塞其余批次） */
    fun systemDeleteRequests(items: List<DeleteItem>): List<IntentSender> {
        val uris = items.filter { it.isContent }.mapNotNull { item ->
            runCatching { Uri.parse(item.ref) }.getOrNull()
        }
        if (uris.isEmpty()) return emptyList()
        return uris.chunked(PermissionHelper.SYSTEM_DELETE_CHUNK).mapNotNull { chunk ->
            runCatching { MediaStore.createDeleteRequest(resolver, chunk).intentSender }
                .onFailure { Lg.e("createDeleteRequest failed chunk=${chunk.size}", it) }
                .getOrNull()
        }
    }

    // ------------------------------------------------------------------ 复查

    /** 删除后 1 秒按 id 复查（§9.3 第 2 条）：还在的记为 UNVERIFIED 并落 pending */
    suspend fun verify(items: List<DeleteItem>): List<DeleteFailure> = withContext(Dispatchers.IO) {
        if (items.isEmpty()) return@withContext emptyList()
        delay(VERIFY_DELAY_MS)
        val survivors = ArrayList<DeleteFailure>()
        val dao = db.pendingDeleteDao()
        for (item in items) {
            if (exists(item)) {
                survivors.add(DeleteFailure(item, DeleteFailureReason.UNVERIFIED))
                notePending(item, DeleteFailureReason.UNVERIFIED)
            } else {
                dao.delete(item.ref)
            }
        }
        if (survivors.isNotEmpty()) Lg.w("P6 delete verify survivors=${survivors.size}/${items.size}")
        survivors
    }

    private fun exists(item: DeleteItem): Boolean {
        if (!item.isContent) return File(item.ref).exists()
        return runCatching {
            resolver.query(
                Uri.parse(item.ref),
                arrayOf(MediaStore.MediaColumns._ID),
                null,
                null,
                null,
            )?.use { it.count > 0 } ?: false
        }.getOrDefault(false)
    }

    /** 启动 / 卡重新挂载时复查 pending：没了就销账，还在就留着（算欠账） */
    suspend fun recheckPending(): Int = withContext(Dispatchers.IO) {
        val rows = db.pendingDeleteDao().all()
        if (rows.isEmpty()) return@withContext 0
        var alive = 0
        for (row in rows) {
            val item = DeleteItem(
                ref = row.ref,
                name = row.displayName,
                volumeId = row.volumeId,
                isRemovable = row.isRemovable,
                isVideo = false,
            )
            if (exists(item)) {
                alive++
            } else {
                db.pendingDeleteDao().delete(row.ref)
            }
        }
        Lg.i("P6 pending recheck rows=${rows.size} alive=$alive")
        alive
    }

    // ------------------------------------------------------------------ 回收站

    suspend fun trashItems(): List<TrashMetaEntity> = withContext(Dispatchers.IO) { trash.list() }

    suspend fun trashCount(): Int = withContext(Dispatchers.IO) { trash.count() }

    suspend fun restore(ids: List<Long>): Int = withContext(Dispatchers.IO) {
        val rows = trash.list().filter { it.id in ids }
        var restored = 0
        for (row in rows) if (trash.restore(row)) restored++
        Lg.i("P6 trash restore requested=${ids.size} restored=$restored")
        restored
    }

    suspend fun deleteFromTrash(ids: List<Long>): Int = trash.deleteEntities(ids)

    suspend fun clearTrash(): Int = trash.clearAll()

    suspend fun purgeExpired(): Int = trash.purgeExpired(prefs.retentionDays)

    /** 冷启动维护：先清过期，再给 pending 销账（失败不影响主流程） */
    suspend fun housekeeping() {
        runCatching { purgeExpired() }.onFailure { Lg.w("purge trash failed ${it.message}") }
        runCatching { recheckPending() }.onFailure { Lg.w("pending recheck failed ${it.message}") }
    }

    // ------------------------------------------------------------------ 工具

    /** 卡上默认不进回收站（§9.6：FAT32 没有回收站，跨卷搬运会卡） */
    private fun canTrash(item: DeleteItem): Boolean =
        !(item.isRemovable && prefs.skipTrashOnRemovable)

    private suspend fun notePending(item: DeleteItem, reason: DeleteFailureReason) {
        runCatching {
            db.pendingDeleteDao().upsert(
                PendingDeleteEntity(
                    ref = item.ref,
                    displayName = item.name,
                    volumeId = item.volumeId,
                    isRemovable = item.isRemovable,
                    notedAt = System.currentTimeMillis(),
                    reason = reason.name,
                ),
            )
        }.onFailure { Lg.w("note pending failed ref=${item.ref} ${it.message}") }
    }

    private fun classify(t: Throwable): DeleteFailureReason = when {
        t is SecurityException -> DeleteFailureReason.NO_PERMISSION
        t is java.io.IOException -> DeleteFailureReason.OCCUPIED
        else -> DeleteFailureReason.UNKNOWN
    }

    companion object {
        private const val VERIFY_DELAY_MS = 1000L
        private const val BATCH_PARALLELISM = 4

        /** SD3：删索引行的批次（SQLite 单条语句 999 个变量上限，留余量） */
        private const val INDEX_CHUNK = 500
    }
}


