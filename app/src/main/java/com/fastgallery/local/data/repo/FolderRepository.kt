package com.fastgallery.local.data.repo

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.ContentObserver
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.Process as AndroidProcess
import android.os.SystemClock
import android.os.storage.StorageManager
import android.os.storage.StorageVolume
import android.provider.MediaStore
import androidx.core.content.ContextCompat
import androidx.room.withTransaction
import com.fastgallery.local.core.log.Lg
import com.fastgallery.local.core.perf.Perf
import com.fastgallery.local.core.permission.PermissionGate
import com.fastgallery.local.data.db.DirIndexDao
import com.fastgallery.local.data.db.FolderIndexEntity
import com.fastgallery.local.data.db.GalleryDatabase
import com.fastgallery.local.data.db.HiddenFolderEntity
import com.fastgallery.local.data.db.MediaIndexDao
import com.fastgallery.local.data.db.MiniThumbDao
import com.fastgallery.local.data.db.MiniThumbEntity
import com.fastgallery.local.data.db.VolumeEntity
import com.fastgallery.local.data.db.coverRefList
import com.fastgallery.local.data.media.CardIo
import com.fastgallery.local.data.media.DirectScanner
import com.fastgallery.local.data.media.EntryMerger
import com.fastgallery.local.data.media.MediaEntry
import com.fastgallery.local.data.media.MediaStoreSource
import com.fastgallery.local.data.media.ScanDecision
import com.fastgallery.local.data.media.ScanIndexSnapshot
import com.fastgallery.local.data.media.ScanResult
import com.fastgallery.local.data.media.ScanTick
import com.fastgallery.local.data.media.ScanMode
import com.fastgallery.local.data.media.VolumeEnumerator
import com.fastgallery.local.data.media.VolumeInfo
import com.fastgallery.local.data.media.VolumeScanGate
import com.fastgallery.local.data.prefs.SortKey
import com.fastgallery.local.data.prefs.SortPrefs
import com.fastgallery.local.data.prefs.ViewPrefs
import com.fastgallery.local.image.FormatSniffer
import com.fastgallery.local.image.MiniThumb
import com.fastgallery.local.image.MiniThumbStore
import com.fastgallery.local.image.ThumbRequest
import com.fastgallery.local.image.ThumbSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

/**
 * 文件夹页唯一的数据源（§5.3 的刷新流程）：
 *
 * 1. 冷启动先读 Room 缓存渲染（不等 MediaStore）
 * 2. 同时在后台做全量聚合，只 diff 变化项写库
 * 3. ContentObserver 300ms 防抖，只重扫内置卷
 * 4. onResume 轻量校验：卷集合变了、或距上次刷新超过 5 分钟才真扫
 * 5. 拔卡：取消该卷扫描、删该卷缓存行、清封面缓存键
 * 6. P5：内置卷同时聚合视频（只计数，不影响"只有视频的目录默认不显示"——那是展示层的过滤）
 */
class FolderRepository(
    private val context: Context,
    private val db: GalleryDatabase,
    private val volumeEnumerator: VolumeEnumerator,
    private val mediaStoreSource: MediaStoreSource,
    private val directScanner: DirectScanner,
    private val scanGate: VolumeScanGate,
    private val prefs: ViewPrefs,
    private val sortPrefs: SortPrefs,
    /** SD4：目录指纹 */
    private val dirIndexDao: DirIndexDao,
    /** SD4：文件级索引 */
    private val mediaIndexDao: MediaIndexDao,
    /** SD7：目录级 96px 兜底图（`mini_thumb`） */
    private val miniThumbDao: MiniThumbDao,
    /** SD7：兜底图的内存副本；null = 功能关闭，行为与 SD6 完全一致 */
    private val miniThumbs: MiniThumbStore? = null,
    /** SD7：补生成用的解码器（①系统缩略 → ②EXIF 内嵌 → ③ImageDecoder，不兜底整图） */
    private val thumbSource: ThumbSource? = null,
    /** SD7：补生成走 `CardIo` 的 PREFETCH 牌，不跟扫描/缩略图/封面抢名额 */
    private val cardIo: CardIo? = null,
    private val onVolumeKeysEvicted: () -> Unit = {},
) {

    private data class Snapshot(
        val groups: List<VolumeGroup>,
        val totalImages: Int,
        val totalVideos: Int,
        val allCoverRefs: List<String>,
        val hiddenCount: Int = 0,
        val hiddenKeys: Set<String> = emptySet(),
    )

    private val _state = MutableStateFlow(FoldersUiState())
    val state: StateFlow<FoldersUiState> = _state.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val refreshMutex = Mutex()

    /** 已经拔掉的卷。扫描循环每轮检查一次，拔卡时立刻停手，避免 IOException 风暴 */
    private val cancelledVolumes: MutableSet<String> = Collections.synchronizedSet(mutableSetOf())

    /**
     * SD2 快源覆盖层：卷 ID → 用卡卷 MediaStore 推出的目录列表。
     *
     * 只在该卷**还没有**直扫结果落库时挂上（首次装机 / 清数据 / 刚插卡），作用是把"空态转圈"
     * 换成"先给你目录"。段 2 直扫落库后立刻摘掉，之后一切以库为准，不用内存态骗人。
     */
    private val quickOverlay = ConcurrentHashMap<String, List<FolderAggregator.FolderAgg>>()

    /** SD4：上一次"渐进发布"的时刻（节流用，扫描协程里读写，不需要原子性） */
    private var lastOverlayPublishAt = 0L

    private var debounceJob: Job? = null
    /** SD7：补生成 96px 兜底图的后台任务（一次只跑一轮，新扫描会把它换掉） */
    private var miniJob: Job? = null
    private var lastRefreshAt = 0L
    private var observerRegistered = false
    private var receiverRegistered = false

    // ------------------------------------------------------------------ 生命周期

    fun start() {
        registerObserver()
        registerVolumeReceiver()
    }

    fun stop() {
        if (observerRegistered) {
            runCatching { context.contentResolver.unregisterContentObserver(mediaObserver) }
            observerRegistered = false
        }
        if (receiverRegistered) {
            runCatching { context.unregisterReceiver(volumeReceiver) }
            receiverRegistered = false
        }
        debounceJob?.cancel()
    }

    /** 冷启动：缓存先上屏，再后台全量。Activity/ViewModel 初始化时调用一次 */
    fun bootstrap() {
        scope.launch {
            val volumes = withContext(Dispatchers.IO) {
                runCatching { volumeEnumerator.enumerate() }.getOrDefault(emptyList())
            }
            val cacheStart = SystemClock.elapsedRealtime()
            val snapshot = withContext(Dispatchers.IO) { readSnapshot(volumes.map { it.id }.toSet()) }
            val cacheReadMs = SystemClock.elapsedRealtime() - cacheStart
            publish(snapshot, fromCache = true)
            Lg.i(
                "P2Perf cacheFirstScreen ms=${sinceProcessStart()} cacheReadMs=$cacheReadMs " +
                    "folders=${snapshot.groups.sumOf { it.folders.size }} images=${snapshot.totalImages}",
            )
            // SD7：兜底图的内存副本在首屏之后灌（3–5MB / 1500 行，不能让首帧等它）
            loadMiniThumbs()
            refreshAll()
        }
    }

    fun refresh() {
        scope.launch { refreshAll() }
    }

    /**
     * SD4：设置页 / 文件夹页的"重建索引"。
     *
     * 清空两张索引表（`folder_index` 一行不动，冷启动缓存仍在）+ 清掉闸门里的复用结果，
     * 然后强制一次全量扫描。用于"卡上长时间没动但索引明显不对"的兜底，也是周复核的手动版。
     */
    fun rebuildIndex() {
        scope.launch {
            withContext(Dispatchers.IO) {
                db.withTransaction {
                    db.dirIndexDao().deleteAll()
                    db.mediaIndexDao().deleteAll()
                    // SD7：96px 兜底图一并作废（它们的 srcModified 会跟着新索引一起重来）
                    db.miniThumbDao().deleteAll()
                }
            }
            miniThumbs?.clear()
            scanGate.invalidate()
            prefs.lastFullScanAt = 0L
            Lg.i("SD4 rebuildIndex: 索引已清空，开始全量重扫")
            refreshAll(forceFull = true)
        }
    }

    /** 每次 onResume：卷集合变了 / 超过 5 分钟没扫 → 全量；否则什么都不做 */
    fun onResumeCheck() {
        scope.launch {
            val mountedNow = withContext(Dispatchers.IO) {
                runCatching { volumeEnumerator.enumerate() }.getOrDefault(emptyList())
            }.map { it.id }.toSet()
            val known = _state.value.groups.map { it.volume.volumeId }.toSet()
            val volumeSetChanged = mountedNow != known
            if (prefsChangedSincePublish()) {
                // 开关在网格页改过：先按新口径重算一次展示（只读库，不扫盘）
                publish(withContext(Dispatchers.IO) { readSnapshot(mountedNow) }, fromCache = true)
            }
            val stale = System.currentTimeMillis() - lastRefreshAt > LIGHT_CHECK_INTERVAL_MS
            if (volumeSetChanged || stale) {
                Lg.i("P2Perf onResume refresh changed=$volumeSetChanged stale=$stale")
                refreshAll()
            }
        }
    }

    /**
     * 切换"显示视频文件夹"（§5.1）：只改展示口径，立刻按库里的 videoCount 重算，不重扫。
     * 已经在 P5 建好了视频计数，所以这个开关是 O(读库)，切了不会转圈。
     */
    fun setShowVideoFolders(enabled: Boolean) {
        if (prefs.showVideoFolders == enabled) return
        prefs.showVideoFolders = enabled
        scope.launch {
            val mounted = withContext(Dispatchers.IO) {
                runCatching { volumeEnumerator.enumerate() }.getOrDefault(emptyList())
            }.map { it.id }.toSet()
            publish(withContext(Dispatchers.IO) { readSnapshot(mounted) }, fromCache = true)
            Lg.i("P5 showVideoFolders=$enabled republished folders=${_state.value.groups.sumOf { it.folders.size }}")
        }
    }

    private fun prefsChangedSincePublish(): Boolean =
        _state.value.showVideos != prefs.showVideos ||
            _state.value.showVideoFolders != prefs.showVideoFolders ||
            _state.value.showHidden != sortPrefs.showHidden ||
            _state.value.folderSort != sortPrefs.folderSort ||
            _state.value.folderAsc != sortPrefs.folderAsc

    // ------------------------------------------------------------------ P0 补救（R-02 / R-04 / R-19）

    /** 隐藏 / 取消隐藏某个目录：只重算展示口径，不重扫盘 */
    fun setFolderHidden(volumeId: String, path: String, hidden: Boolean) {
        scope.launch {
            withContext(Dispatchers.IO) {
                if (hidden) {
                    db.hiddenFolderDao().upsert(HiddenFolderEntity(volumeId, path))
                } else {
                    db.hiddenFolderDao().delete(volumeId, path)
                }
            }
            republish()
            Lg.i("P0fix hidden=$hidden volume=$volumeId path=$path")
        }
    }

    fun setShowHidden(enabled: Boolean) {
        if (sortPrefs.showHidden == enabled) return
        sortPrefs.showHidden = enabled
        scope.launch { republish() }
    }

    /** 设置页改"显示视频"：文件夹页的张数/视频计数口径要跟着变，只重算展示 */
    fun setShowVideos(enabled: Boolean) {
        if (prefs.showVideos == enabled) return
        prefs.showVideos = enabled
        scope.launch { republish() }
    }

    fun setFolderSort(key: SortKey, ascending: Boolean) {
        sortPrefs.folderSort = key
        sortPrefs.folderAsc = ascending
        scope.launch { republish() }
    }

    fun setPinned(volumeId: String, path: String, pinned: Boolean) {
        sortPrefs.setPinned("$volumeId/$path", pinned)
        scope.launch { republish() }
    }

    /** 设置页要显示"已隐藏 N 个文件夹"，只读一行 count，不重扫 */
    suspend fun hiddenCount(): Int = withContext(Dispatchers.IO) { db.hiddenFolderDao().count() }

    /** 展示口径变了：按库里的索引重排一次，不重新扫盘 */
    /** 展示口径变了：按库里的索引重排一次，不重新扫盘 */
    suspend fun republish() {
        val mounted = withContext(Dispatchers.IO) {
            runCatching { volumeEnumerator.enumerate() }.getOrDefault(emptyList())
        }.map { it.id }.toSet()
        publish(withContext(Dispatchers.IO) { readSnapshot(mounted) }, fromCache = true)
    }

    /** R1：多选批量隐藏 / 取消隐藏。只写一次库、只重发一次快照 */
    fun setFoldersHidden(targets: List<Pair<String, String>>, hidden: Boolean) {
        if (targets.isEmpty()) return
        scope.launch {
            withContext(Dispatchers.IO) {
                targets.forEach { (volumeId, path) ->
                    if (hidden) {
                        db.hiddenFolderDao().upsert(HiddenFolderEntity(volumeId, path))
                    } else {
                        db.hiddenFolderDao().delete(volumeId, path)
                    }
                }
            }
            republish()
            Lg.i("R1 folders hidden=$hidden count=${targets.size}")
        }
    }

    /** R1：置顶写在 SharedPreferences 里（不经过这里），改完后调这个重发一次快照 */
    fun reloadFromCache() {
        scope.launch { republish() }
    }

    // ------------------------------------------------------------------ 全量刷新

    /**
     * 全量刷新。[forceFull] = true 时忽略一切复用（手动"重建索引"、或距上次全量复核超过 7 天）。
     *
     * SD4：每个卷的 `lastScanAt` 不再在扫描**前**写上（那会让失败的扫描也把 10 分钟快速窗口撑住），
     * 改成读旧值给扫描用、扫成功后再 [VolumeDao.touch]。
     */
    private suspend fun refreshAll(forceFull: Boolean = false) {
        if (!refreshMutex.tryLock()) {
            Lg.i("refresh skipped: another refresh is running")
            return
        }
        try {
            val volumes = withContext(Dispatchers.IO) {
                runCatching { volumeEnumerator.enumerate() }.getOrDefault(emptyList())
            }
            val mountedIds = volumes.map { it.id }.toSet()
            val existing = withContext(Dispatchers.IO) { db.volumeDao().all().associateBy { it.volumeId } }

            withContext(Dispatchers.IO) {
                db.withTransaction {
                    if (mountedIds.isNotEmpty()) {
                        // 卷已经不在了：卷表 / 目录表 / SD4 两张索引表同步清掉，UI 不再回显
                        db.volumeDao().deleteNotIn(mountedIds.toList())
                        db.folderIndexDao().deleteVolumesNotIn(mountedIds.toList())
                        db.dirIndexDao().deleteVolumesNotIn(mountedIds.toList())
                        db.mediaIndexDao().deleteVolumesNotIn(mountedIds.toList())
                    }
                    db.volumeDao().upsert(
                        volumes.map { it.toEntity(existing[it.id]?.lastScanAt ?: 0L) },
                    )
                }
            }

            // SD4：每周一次全量复核（FAT 目录 mtime 精度 2s、"改内容不改 mtime"都只能靠它兜）
            val weeklyDue = !forceFull &&
                System.currentTimeMillis() - prefs.lastFullScanAt > FULL_RECHECK_MS
            val full = forceFull || weeklyDue
            if (weeklyDue) Lg.i("SD4 weekly full recheck due, lastFullScanAt=${prefs.lastFullScanAt}")

            volumes.forEach { volume ->
                refreshVolumeInternal(
                    volume = volume,
                    mountedIds = mountedIds,
                    fullScan = full,
                    lastScanAt = existing[volume.id]?.lastScanAt ?: 0L,
                )
            }
            clearScanProgress()

            lastRefreshAt = System.currentTimeMillis()
            val snapshot = withContext(Dispatchers.IO) { readSnapshot(mountedIds) }
            publish(snapshot, fromCache = false)
            Lg.i(
                "P2Perf refreshDone ms=${sinceProcessStart()} volumes=${volumes.size} " +
                    "folders=${snapshot.groups.sumOf { it.folders.size }} images=${snapshot.totalImages} " +
                    "full=$full",
            )
        } catch (t: Throwable) {
            Lg.e("refreshAll failed", t)
            clearScanProgress()
        } finally {
            refreshMutex.unlock()
        }
    }

    /**
     * 一个卷的刷新。
     *
     * SD4 给可移动卷加了第三条路（在 SD2 的"快源 → 直扫"之前）：`lastScanAt` 还在 10 分钟窗口内时，
     * 只 stat 一遍目录（[DirectScanner.verifyFast]），全等就直接用索引出结果，一次 readdir 都不做；
     * 有任何一个目录变了才退回增量扫描。
     */
    private suspend fun refreshVolumeInternal(
        volume: VolumeInfo,
        mountedIds: Set<String>,
        fullScan: Boolean = false,
        lastScanAt: Long = 0L,
    ) {
        val started = SystemClock.elapsedRealtime()
        // SD1 埋点：直扫的分段耗时由 DirectScanner 返回，这里只做汇总，不看就不记录
        var scanStats: DirectScanner.ScanStats? = null

        // ---- SD3：卡卷的取数顺序整体交给 scanCardVolume（快速校验 → 快源 → 扫描），
        // 这样"整卷跳过"就不用先白花一次快源查询（SD4 退化态实测那一次要 1.7 s）
        val entries: List<MediaEntry>
        var quickEntries: List<MediaEntry> = emptyList()
        var usedFast = false
        var scannedFull = false
        if (volume.isRemovable) {
            val card = scanCardVolume(volume, mountedIds, fullScan, lastScanAt)
            if (card.reusedFolderIndex) {
                // SD3/SD4 §5.6：目录全等 + folder_index 与索引行数一致 → 不读 4 万行、不聚合、不重写
                val totalMs = SystemClock.elapsedRealtime() - started
                Lg.i(
                    "P2Perf volume=${volume.id} reused=FolderIndex folders=${card.folderCount} ms=$totalMs",
                )
                Perf.mark(
                    "scan.total",
                    "volume" to volume.id,
                    "ms" to totalMs,
                    "walkMs" to 0L,
                    "sniffMs" to 0L,
                    "entries" to 0,
                    "quick" to 0,
                    "folders" to card.folderCount,
                    "removable" to true,
                    "fast" to true,
                    "reused" to true,
                    "skippedDirs" to card.checkedDirs,
                )
                clearScanProgress()
                return
            }
            quickEntries = card.quick
            entries = card.entries
            scanStats = card.stats
            usedFast = card.usedFast
            scannedFull = card.full
        } else {
            // 内置卷没有索引表，照旧走 MediaStore（P5 起图片 + 视频两条）
            entries = withContext(Dispatchers.IO) {
                mediaStoreSource.queryImages(volume) + mediaStoreSource.queryVideos(volume)
            }
        }
        val merged = if (volume.isRemovable) EntryMerger.merge(quickEntries, entries) else entries
        Perf.mark(
            "scan.merge",
            "volume" to volume.id,
            "quick" to quickEntries.size,
            "direct" to entries.size,
            "merged" to merged.size,
        )
        scanStats?.let { stats ->
            Perf.mark(
                "scan.walk",
                "volume" to volume.id,
                "ms" to stats.walkMs,
                "dirs" to stats.dirs,
                "files" to stats.files,
            )
            Perf.mark(
                "scan.sniff",
                "volume" to volume.id,
                "ms" to stats.sniffMs,
                "files" to stats.sniffed,
            )
        }
        val aggregateStarted = Perf.nowMs()
        val folders = FolderAggregator.aggregate(merged)
        Perf.mark(
            "scan.aggregate",
            "volume" to volume.id,
            "ms" to (Perf.nowMs() - aggregateStarted),
            "entries" to merged.size,
            "folders" to folders.size,
        )
        val quickOnly = volume.isRemovable && entries.isEmpty() && quickEntries.isNotEmpty()
        if (quickOnly) {
            // 直扫被权限 / IO 挡住但快源有行：不能拿空表写库（会把已经显示的目录清掉），
            // 本次会话继续用快源覆盖层，下次刷新再试直扫
            Lg.w("SD2 direct empty, keep quick overlay volume=${volume.id} folders=${folders.size}")
        } else {
            val persistStarted = Perf.nowMs()
            withContext(Dispatchers.IO) { persistFolders(volume, folders) }
            Perf.mark(
                "scan.persist",
                "volume" to volume.id,
                "ms" to (Perf.nowMs() - persistStarted),
                "folders" to folders.size,
            )
            // 段 2 已落库：摘掉覆盖层，之后一切以库为准
            quickOverlay.remove(volume.id)
            // SD4：扫描**成功**才写 lastScanAt —— 10 分钟快速窗口只认"真扫过/真校验过"的卷
            withContext(Dispatchers.IO) { db.volumeDao().touch(volume.id, System.currentTimeMillis()) }
            if (scannedFull) prefs.lastFullScanAt = System.currentTimeMillis()
        }
        val totalMs = SystemClock.elapsedRealtime() - started
        Lg.i(
            "P2Perf volume=${volume.id} images=${merged.size} folders=${folders.size} " +
                "ms=$totalMs fast=$usedFast",
        )
        Perf.mark(
            "scan.total",
            "volume" to volume.id,
            "ms" to totalMs,
            "walkMs" to (scanStats?.walkMs ?: 0L),
            "sniffMs" to (scanStats?.sniffMs ?: 0L),
            "entries" to merged.size,
            "quick" to quickEntries.size,
            "folders" to folders.size,
            "removable" to volume.isRemovable,
            "fast" to usedFast,
            "skippedDirs" to (scanStats?.skippedDirs ?: 0),
            "reusedFiles" to (scanStats?.reusedFiles ?: 0),
            "sniffed" to (scanStats?.sniffed ?: 0),
        )
        clearScanProgress()
        // SD7：扫完之后补 96px 兜底图（只在卡卷；单轮 60 个目录，走 PREFETCH 牌）
        if (volume.isRemovable && !quickOnly) scheduleMiniThumbs(volume.id, folders)
    }

    /**
     * SD2 段 1：卡卷 MediaStore 快源。没读权限就返回空表（由段 2 兜底，不 publish 空态）。
     * 只读系统索引、不打开任何文件，所以比直扫快一个数量级。
     */
    private fun quickCardEntries(volume: VolumeInfo): List<MediaEntry> {
        if (!PermissionGate.hasReadPermission(context)) return emptyList()
        return runCatching {
            mediaStoreSource.queryImages(volume) + mediaStoreSource.queryVideos(volume)
        }.onFailure { Lg.e("SD2 quick query failed volume=${volume.id}", it) }
            .getOrDefault(emptyList())
    }

    /**
     * 一个卡卷这一轮的结果。
     *
     * [stats] / [usedFast] / [full] 只用于打点；SD3 多了 [quick]（SD2 的快源行）
     * 与 [reusedFolderIndex]（整卷跳过，见 [scanCardVolume]）。
     */
    private data class CardScan(
        val entries: List<MediaEntry>,
        val quick: List<MediaEntry> = emptyList(),
        val stats: DirectScanner.ScanStats? = null,
        val usedFast: Boolean = false,
        val full: Boolean = false,
        /** SD3：目录指纹全等且 `folder_index` 与索引行数一致 → 整卷什么都不用做 */
        val reusedFolderIndex: Boolean = false,
        val folderCount: Int = 0,
        val checkedDirs: Int = 0,
    )

    /**
     * SD4/SD3：卡卷的三条路（顺序即返回值里的分支）。
     *
     * 1. 快速窗口（距上次成功扫描 <10 分钟）：只 stat 目录（目录行而不是整个索引）。
     *    全等 → 再校验 `folder_index` 与索引行数是否一致，一致就**整卷跳过**（SD3）；
     *    不一致就退回"读索引 + 重新聚合"。
     * 2. 索引在、窗口过了：增量扫描（目录指纹 + 文件复用），扫完把差集写回两张表。
     * 3. 没有索引 / 手动重建：全量扫。
     *
     * SD2 的快源查询放在这三种判定**之后**：能整卷跳过时就不该先花 1.7 s 去读 MediaStore。
     * 扫描本身仍然走 [VolumeScanGate]（同卷串行 + 60s 结果复用），SD2 的语义不变。
     */
    private suspend fun scanCardVolume(
        volume: VolumeInfo,
        mountedIds: Set<String>,
        fullScan: Boolean,
        lastScanAt: Long,
    ): CardScan {
        if (!PermissionGate.hasAllFilesAccess()) {
            // 没有全盘权限时卡内文件读不到，UI 顶部会提示去开启（§5.5 的降级说明）
            Lg.i("skip removable volume ${volume.id}: no all-files access")
            return CardScan(emptyList())
        }

        // SD3：先只读目录行（约 1500 行）。SD4 交接 §5.6 说得很明白：二次冷启动 803 ms 里
        // 近 790 ms 是"为了校验把 4 万文件行读进来"，而校验只看目录的 mtime。
        val dirRows = withContext(Dispatchers.IO) {
            runCatching { dirIndexDao.byVolume(volume.id) }
                .onFailure { Lg.e("SD3 load dir index failed volume=${volume.id}", it) }
                .getOrDefault(emptyList())
        }

        val verify = if (dirRows.isNotEmpty() && !fullScan &&
            ScanDecision.withinFastWindow(lastScanAt, System.currentTimeMillis())
        ) {
            val verifyStarted = Perf.nowMs()
            val result = directScanner.verifyFast(volume, dirRows.associateBy { it.path }) {
                volume.id in cancelledVolumes
            }
            Perf.mark(
                "scan.fast",
                "volume" to volume.id,
                "ms" to (Perf.nowMs() - verifyStarted),
                "dirs" to result.checked,
                "changed" to result.changed.size,
                "missing" to result.missing.size,
            )
            result
        } else {
            null
        }

        // 窗口内 verify 没过时，只重扫"变了的目录 + 它们的祖先"，其余子树从索引里直接铺回来（T3 的关键）
        var pruneTo: Set<String>? = null

        if (verify?.ok == true) {
            // SD3：目录全等 → 先问"能不能整卷跳过"。只有 folder_index 的张数与索引行数对得上才敢跳，
            // 否则退回"读索引 + 重新聚合"（快源行没进索引、或 folder_index 是旧口径时都会走到这里）
            val folderRows = withContext(Dispatchers.IO) { db.folderIndexDao().byVolume(volume.id) }
            val indexedCount = withContext(Dispatchers.IO) { mediaIndexDao.countByVolume(volume.id) }
            val folderTotal = folderRows.sumOf { it.imageCount + it.videoCount }
            if (folderRows.isNotEmpty() && folderTotal == indexedCount) {
                Lg.i(
                    "SD3 fast window reuse volume=${volume.id} dirs=${verify.checked} " +
                        "folders=${folderRows.size} rows=$indexedCount",
                )
                return CardScan(
                    entries = emptyList(),
                    usedFast = true,
                    reusedFolderIndex = true,
                    folderCount = folderRows.size,
                    checkedDirs = verify.checked,
                )
            }
            val index = withContext(Dispatchers.IO) {
                runCatching { loadIndex(volume.id) }
                    .onFailure { Lg.e("SD3 load index failed volume=${volume.id}", it) }
                    .getOrNull()
            }
            val entries = index?.allEntries() ?: emptyList()
            Lg.i(
                "SD4 fast window hit volume=${volume.id} dirs=${verify.checked} " +
                    "rows=${index?.rowsByPath?.size ?: 0} reAggregate=true",
            )
            return CardScan(entries = entries, usedFast = true)
        }

        if (verify != null) {
            Lg.i(
                "SD4 fast window miss volume=${volume.id} changed=${verify.changed.size} " +
                    "missing=${verify.missing.size}",
            )
            pruneTo = ancestorChain(verify.changed, verify.missing)
        }

        // 没命中（或没有索引）：这时才把文件行读进来给增量/全量扫描复用
        val index = if (dirRows.isEmpty()) {
            null
        } else {
            withContext(Dispatchers.IO) {
                runCatching { loadIndex(volume.id) }
                    .onFailure { Lg.e("SD3 load index failed volume=${volume.id}", it) }
                    .getOrNull()
            }
        }

        // ---- SD2 段 1（快源）：只在"确实要重扫"时才查（整卷跳过已经在上面 return 了）
        val quickStarted = Perf.nowMs()
        val quickEntries = withContext(Dispatchers.IO) { quickCardEntries(volume) }
        Perf.mark(
            "scan.quick",
            "volume" to volume.id,
            "ms" to (Perf.nowMs() - quickStarted),
            "entries" to quickEntries.size,
        )
        if (quickEntries.isNotEmpty()) {
            val quickFolders = withContext(Dispatchers.Default) {
                FolderAggregator.aggregate(quickEntries)
            }
            // 只在库里还没有这张卡的行时才铺：已经有直扫结果就让它先显示，别让张数先缩后涨
            val dbRows = withContext(Dispatchers.IO) { db.folderIndexDao().byVolume(volume.id) }
            if (dbRows.isEmpty()) {
                quickOverlay[volume.id] = quickFolders
                publish(withContext(Dispatchers.IO) { readSnapshot(mountedIds) }, fromCache = true)
                Lg.i(
                    "SD2 quick publish volume=${volume.id} entries=${quickEntries.size} " +
                        "folders=${quickFolders.size}",
                )
            } else {
                Lg.i("SD2 quick volume=${volume.id} skipped publish, db rows=${dbRows.size}")
            }
        } else {
            // 段 1 空表（未入库 / 只部分授权）：不发布空态，静默等段 2（§4.2 第 4 条）
            Lg.i("SD2 quick volume=${volume.id} no rows, waiting for direct scan")
        }

        val mode = if (fullScan || index == null) ScanMode.FULL else ScanMode.INCREMENTAL
        var stats: DirectScanner.ScanStats? = null
        val entries = try {
            scanGate.scan(volume.id) {
                val result = directScanner.scan(
                    volume = volume,
                    mode = mode,
                    index = index,
                    shouldStop = { volume.id in cancelledVolumes },
                    pruneTo = pruneTo.takeIf { mode == ScanMode.INCREMENTAL },
                    onProgress = { tick -> onScanTick(volume, tick, mountedIds) },
                )
                stats = result.stats
                // 索引落库放在门内：一次扫描只写一次；排队等锁的那一方拿到的是已经落库的结果。
                // 中途被打断（拔卡 / 取消 / 用户退出）时**不落库**：半份 dir_index 会让下一次
                // `verifyFast` 误判"卡没动"（它只校验库里有的目录），把缺的目录当成没有。
                if (!result.aborted) withContext(Dispatchers.IO) { persistScanIndex(volume.id, result) }
                result.entries
            }
        } catch (t: Throwable) {
            Lg.e("scan volume ${volume.id} failed", t)
            emptyList()
        }
        return CardScan(
            entries = entries,
            quick = quickEntries,
            stats = stats,
            full = mode == ScanMode.FULL,
        )
    }

    /**
     * SD4：把"变了的目录"扩成"这些目录 + 全部祖先"。
     *
     * 剪枝规则是"不在链上的子树整棵跳过"，所以祖先必须都在链上 —— 否则父目录被跳过，
     * 里面那个变了的子目录就永远走不到。根目录 `""` 恒在链上。
     */
    private fun ancestorChain(changed: Collection<String>, missing: Collection<String>): Set<String> {
        val out = HashSet<String>((changed.size + missing.size) * 4 + 8)
        out.add("")
        for (path in changed) {
            var current = path
            while (current.isNotEmpty()) {
                out.add(current)
                current = current.substringBeforeLast('/', "")
            }
        }
        // 已消失的目录：它的父目录必须真扫一遍，收尾才能把旧行清掉
        for (path in missing) {
            var current = path.substringBeforeLast('/', "")
            if (current == path) current = ""
            while (current.isNotEmpty()) {
                out.add(current)
                current = current.substringBeforeLast('/', "")
            }
        }
        return out
    }

    /** SD4：把两张索引表整卷读成一次扫描用的快照；没有 `dir_index` 行就当作"没索引" */
    private suspend fun loadIndex(volumeId: String): ScanIndexSnapshot? {
        val dirRows = dirIndexDao.byVolume(volumeId)
        if (dirRows.isEmpty()) return null
        val mediaRows = mediaIndexDao.byVolume(volumeId)
        return ScanIndexSnapshot.of(dirRows, mediaRows)
    }

    /**
     * SD4：把扫描的差集写回索引（单事务）。
     *
     * 顺序不能反：先删"重扫过的目录 + 已消失的目录"的旧行，再插新行 —— 否则同一目录里
     * 被删掉的文件会留在库里，下次增量就把它们又算回来。
     */
    private suspend fun persistScanIndex(volumeId: String, result: ScanResult) {
        val started = Perf.nowMs()
        val deleteFolders = ArrayList<String>(result.replacedFolders.size + result.removedFolders.size)
        deleteFolders.addAll(result.replacedFolders)
        deleteFolders.addAll(result.removedFolders)
        db.withTransaction {
            deleteFolders.chunked(PATH_CHUNK).forEach { chunk ->
                mediaIndexDao.deleteByFolders(volumeId, chunk)
            }
            result.removedFolders.chunked(PATH_CHUNK).forEach { chunk ->
                dirIndexDao.deletePaths(volumeId, chunk)
            }
            if (result.dirUpserts.isNotEmpty()) dirIndexDao.upsert(result.dirUpserts)
            result.mediaUpserts.chunked(ROW_CHUNK).forEach { chunk -> mediaIndexDao.upsert(chunk) }
        }
        Perf.mark(
            "scan.index",
            "volume" to volumeId,
            "ms" to (Perf.nowMs() - started),
            "dirs" to result.dirUpserts.size,
            "rows" to result.mediaUpserts.size,
            "removedFolders" to result.removedFolders.size,
            "aborted" to result.aborted,
        )
        Lg.i(
            "SD4 index volume=$volumeId dirs=${result.dirUpserts.size} rows=${result.mediaUpserts.size} " +
                "replaced=${result.replacedFolders.size} removed=${result.removedFolders.size} " +
                "ms=${Perf.nowMs() - started}",
        )
    }

    /**
     * SD4：渐进发布 —— 扫描中每 200ms 更新一次进度文字，每 [OVERLAY_PUBLISH_MS] 把"已扫到的目录"
     * 用 SD2 的覆盖层机制先上屏（**不写库**，写库只发生在扫完之后，避免半份结果删掉未扫目录）。
     *
     * 这里跑在扫描协程里（[DirectScanner] 的 onProgress 是同步调用），所以 `tick.entries`
     * 只在本函数执行期间有效，绝不往外传。
     */
    private suspend fun onScanTick(
        volume: VolumeInfo,
        tick: ScanTick,
        mountedIds: Set<String>,
    ) {
        setScanProgress(ScanProgress(volume.id, volume.isRemovable, tick.dirs, tick.files))
        if (tick.entries.isEmpty()) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastOverlayPublishAt < OVERLAY_PUBLISH_MS) return
        lastOverlayPublishAt = now
        val partial = FolderAggregator.aggregate(tick.entries)
        quickOverlay[volume.id] = partial
        publish(withContext(Dispatchers.IO) { readSnapshot(mountedIds) }, fromCache = true)
        Lg.i(
            "SD4 progressive volume=${volume.id} dirs=${tick.dirs} files=${tick.files} " +
                "folders=${partial.size}",
        )
    }

    private fun setScanProgress(progress: ScanProgress?) {
        if (_state.value.scanProgress == progress) return
        _state.value = _state.value.copy(scanProgress = progress)
    }

    private fun clearScanProgress() = setScanProgress(null)

    private suspend fun persistFolders(volume: VolumeInfo, folders: List<FolderAggregator.FolderAgg>) {
        val dao = db.folderIndexDao()
        val existing = dao.byVolume(volume.id).associateBy { it.path }
        val now = System.currentTimeMillis()
        val entities = folders.map { agg ->
            FolderIndexEntity(
                volumeId = volume.id,
                path = agg.path,
                displayName = FolderAggregator.displayNameFor(agg.path),
                imageCount = agg.imageCount,
                videoCount = agg.videoCount,
                coverRefs = agg.coverRefs.joinToString("\n"),
                latestModified = agg.latestModified,
                scannedAt = now,
            )
        }
        val changed = entities.filter { entity ->
            val old = existing[entity.path]
            old == null || old.imageCount != entity.imageCount ||
                old.videoCount != entity.videoCount ||
                old.latestModified != entity.latestModified || old.coverRefs != entity.coverRefs
        }
        if (changed.isNotEmpty()) dao.upsert(changed)
        val gone = existing.keys - entities.map { it.path }.toSet()
        if (gone.isNotEmpty()) dao.deletePaths(volume.id, gone.toList())
        if (changed.isNotEmpty() || gone.isNotEmpty()) {
            Lg.i("diff volume=${volume.id} upsert=${changed.size} delete=${gone.size}")
        }
    }

    // ------------------------------------------------------------------ SD7 96px 兜底图

    /** 冷启动把 `mini_thumb` 整表灌进内存（1500 行 / 3–5MB；在首屏之后、扫描之前） */
    private suspend fun loadMiniThumbs() {
        val store = miniThumbs ?: return
        val started = Perf.nowMs()
        val rows = withContext(Dispatchers.IO) {
            runCatching { miniThumbDao.all() }.getOrDefault(emptyList())
        }
        store.load(rows)
        Perf.mark("mini.load", "ms" to (Perf.nowMs() - started), "rows" to rows.size, "kb" to (rows.sumOf { it.bytes.size } / 1024))
    }

    /**
     * SD7：补生成"没有 / 已过期"的目录兜底图（用户选 B：每个目录一张 96px）。
     *
     * 三条约束（都是硬红线）：
     * 1. **不抢卡**：走 `CardIo.Kind.PREFETCH`（1 张牌），和扫描/缩略图/封面共用总闸；
     * 2. **不阻塞首屏**：挂在扫描**之后**的独立协程里，每生成一张 `yield()` 一次；
     * 3. **切片推进**：一次 40 个目录、切完停 120ms，单轮最多 [MINI_MAX_PER_PASS] 个；
     *    剩下的下次扫描/下次启动继续补。幂等 —— 靠 `srcModified` 判断，补过的直接跳过。
     *
     * 实测（本机 FGSD 语料）：解码 96px + WebP 编码合计 ≈7.5ms/目录、平均 0.87KB/张，
     * 所以 1512 个目录全量也就 ≈11s 的卡 IO，摊到多轮里完全不占用户时间。
     */
    private fun scheduleMiniThumbs(volumeId: String, folders: List<FolderAggregator.FolderAgg>) {
        val store = miniThumbs ?: return
        val source = thumbSource ?: return
        miniJob?.cancel()
        miniJob = scope.launch {
            val known = withContext(Dispatchers.IO) {
                runCatching { miniThumbDao.byVolume(volumeId) }.getOrDefault(emptyList())
            }.associateBy { it.path }
            val todo = folders.asSequence()
                .filter { it.coverRefs.isNotEmpty() && it.imageCount > 0 }
                .filter { agg ->
                    val row = known[agg.path]
                    row == null || row.srcModified != agg.latestModified
                }
                .toList()
            if (todo.isEmpty()) return@launch
            val started = SystemClock.elapsedRealtime()
            var ok = 0
            var failed = 0
            var bytes = 0L
            var handled = 0
            for (slice in todo.chunked(MINI_SLICE)) {
                if (!isActive || volumeId in cancelledVolumes || handled >= MINI_MAX_PER_PASS) break
                for (agg in slice) {
                    if (!isActive || volumeId in cancelledVolumes) break
                    val ref = agg.coverRefs.first()
                    val request = ThumbRequest(
                        ref = ref,
                        modified = agg.latestModified,
                        isRemovable = true,
                        isVideo = FormatSniffer.looksLikeVideoByName(ref),
                        name = ref.substringAfterLast('/'),
                    )
                    val decoded = runCatching {
                        if (cardIo != null) {
                            cardIo.with(CardIo.Kind.PREFETCH) {
                                source.decode(request, MiniThumb.TARGET_PX, coarseEmbedded = true, lastResortFullDecode = false)
                            }
                        } else {
                            source.decode(request, MiniThumb.TARGET_PX, coarseEmbedded = true, lastResortFullDecode = false)
                        }
                    }.getOrNull()
                    val bitmap = decoded?.bitmap
                    if (bitmap == null) {
                        failed++
                        continue
                    }
                    val encoded = MiniThumb.encode(bitmap)
                    bitmap.recycle()
                    if (encoded == null) {
                        failed++
                        continue
                    }
                    val entity = MiniThumbEntity(
                        volumeId = volumeId,
                        path = agg.path,
                        bytes = encoded,
                        srcRef = ref,
                        srcModified = agg.latestModified,
                        createdAt = System.currentTimeMillis(),
                    )
                    runCatching { withContext(Dispatchers.IO) { miniThumbDao.upsert(listOf(entity)) } }
                    store.put(entity)
                    ok++
                    bytes += encoded.size
                    yield()
                }
                handled += slice.size
                // 切与切之间让出卡（扫描/缩略图/封面随时可能插进来）
                delay(MINI_SLICE_PAUSE_MS)
            }
            Perf.mark(
                "mini.gen",
                "volume" to volumeId,
                "ms" to (SystemClock.elapsedRealtime() - started),
                "ok" to ok,
                "failed" to failed,
                "kb" to (bytes / 1024),
                "todo" to todo.size,
                "handled" to handled,
            )
        }
    }

    // ------------------------------------------------------------------ 读缓存

    private suspend fun readSnapshot(mountedIds: Set<String>): Snapshot {
        val volumes = db.volumeDao().all()
        val rows = db.folderIndexDao().all()
        val hidden = db.hiddenFolderDao().all()
        return buildSnapshot(volumes, rows, hidden, mountedIds, _state.value.deletingKeys)
    }

    /**
     * SD2：快源覆盖层 —— 该卷还没有直扫结果落库时，用 MediaStore 推出的目录顶上。
     * 有覆盖层的卷，库里的旧行整段让位（不混着发，免得同一个目录冒出两张卡）。
     */
    private fun applyQuickOverlay(rows: List<FolderIndexEntity>): List<FolderIndexEntity> {
        if (quickOverlay.isEmpty()) return rows
        val overlayIds = quickOverlay.keys
        val base = rows.filter { it.volumeId !in overlayIds }
        val overlay = ArrayList<FolderIndexEntity>(512)
        quickOverlay.entries.forEach { (volumeId, folders) ->
            folders.forEach { overlay.add(it.toIndexEntity(volumeId)) }
        }
        return base + overlay
    }

    private fun FolderAggregator.FolderAgg.toIndexEntity(volumeId: String): FolderIndexEntity =
        FolderIndexEntity(
            volumeId = volumeId,
            path = path,
            displayName = FolderAggregator.displayNameFor(path),
            imageCount = imageCount,
            videoCount = videoCount,
            coverRefs = coverRefs.joinToString("\n"),
            latestModified = latestModified,
            // 覆盖层是临时的，扫描时间戳记 0，不冒充已落库的行
            scannedAt = 0L,
        )

    private fun buildSnapshot(
        volumes: List<VolumeEntity>,
        rows: List<FolderIndexEntity>,
        hiddenRows: List<HiddenFolderEntity>,
        mountedIds: Set<String>,
        deletingKeys: Set<String> = emptySet(),
    ): Snapshot {
        val hiddenKeys = hiddenRows.mapTo(HashSet(hiddenRows.size)) { "${it.volumeId}/${it.path}" }
        // R1：正在删除的目录不参与渲染。删除期间 MediaStore 会触发防抖刷新，
        // 不挡住的话"删了一半"的目录会带着剩余张数重新冒出来
        val visibleRows = excludeDeleting(applyQuickOverlay(rows), deletingKeys)
        val groups = volumes
            .filter { it.volumeId in mountedIds }
            .sortedWith(compareBy({ if (it.isRemovable) 1 else 0 }, { it.volumeId }))
            .mapNotNull { volume ->
                val folders = visibleRows
                    .filter { it.volumeId == volume.volumeId }
                    // §5.1：只有视频的目录默认不显示；开关打开后才进列表（不重扫库，只重算展示）
                    .filter { it.imageCount > 0 || (prefs.showVideoFolders && it.videoCount > 0) }
                    // P0 规格表 R13：隐藏的目录默认不出现，打开"显示隐藏文件夹"才回来
                    .filter { sortPrefs.showHidden || !hiddenKeys.contains("${it.volumeId}/${it.path}") }
                    .let { sortFolders(it, hiddenKeys) }
                if (folders.isEmpty()) null else VolumeGroup(volume, folders)
            }
        val totalImages = groups.sumOf { group -> group.folders.sumOf { it.imageCount } }
        val totalVideos = groups.sumOf { group -> group.folders.sumOf { it.videoCount } }
        val allCoverRefs = groups
            .flatMap { it.folders }
            .sortedByDescending { it.latestModified }
            .flatMap { it.coverRefList() }
            .take(FolderAggregator.COVER_COUNT)
        return Snapshot(groups, totalImages, totalVideos, allCoverRefs, hiddenRows.size, hiddenKeys)
    }

    /**
     * 文件夹排序（P0 规格表 R19 / F7）：置顶优先，再按时间 / 名称 / 张数，升降序由用户在设置里选。
     * 张数含视频：关掉视频混排时只算图片，和卡片上的计数口径保持一致。
     */
    private fun sortFolders(
        folders: List<FolderIndexEntity>,
        hiddenKeys: Set<String>,
    ): List<FolderIndexEntity> {
        val key = sortPrefs.folderSort
        val ascending = sortPrefs.folderAsc
        val byKey: Comparator<FolderIndexEntity> = when (key) {
            SortKey.NAME -> compareBy<FolderIndexEntity> { it.displayName.lowercase() }
            SortKey.COUNT, SortKey.SIZE -> compareBy<FolderIndexEntity> {
                it.imageCount + if (prefs.showVideos) it.videoCount else 0
            }
            SortKey.TIME -> compareBy<FolderIndexEntity> { it.latestModified }
        }.thenBy { it.path }
        val ordered = if (ascending) byKey else byKey.reversed()
        return folders.sortedWith(
            // 隐藏的往后放（只有"显示隐藏"打开时才看得见），置顶的往前放
            compareBy<FolderIndexEntity> { hiddenKeys.contains("${it.volumeId}/${it.path}") }
                .thenByDescending { sortPrefs.isPinned("${it.volumeId}/${it.path}") }
                .then(ordered),
        )
    }

    private fun publish(snapshot: Snapshot, fromCache: Boolean) {
        // SD1：发布一次快照 = UI 拿到的一屏数据，T2/T4 的分界点之一
        Perf.mark(
            "folders.publish",
            "fromCache" to fromCache,
            "folders" to snapshot.groups.sumOf { it.folders.size },
            "images" to snapshot.totalImages,
            "videos" to snapshot.totalVideos,
            "volumes" to snapshot.groups.size,
        )
        // R1：多选与删除中的状态不来自快照，发布新快照时原样带过去
        val previous = _state.value
        _state.value = FoldersUiState(
            groups = snapshot.groups,
            totalImages = snapshot.totalImages,
            totalVideos = snapshot.totalVideos,
            allCoverRefs = snapshot.allCoverRefs,
            loading = false,
            fromCache = fromCache,
            needsReadPermission = !PermissionGate.hasReadPermission(context),
            needsAllFilesAccess = !PermissionGate.hasAllFilesAccess(),
            lastRefreshAt = lastRefreshAt,
            showVideos = prefs.showVideos,
            showVideoFolders = prefs.showVideoFolders,
            showHidden = sortPrefs.showHidden,
            hiddenCount = snapshot.hiddenCount,
            hiddenKeys = snapshot.hiddenKeys,
            folderSort = sortPrefs.folderSort,
            folderAsc = sortPrefs.folderAsc,
            selectedKeys = previous.selectedKeys,
            deletingKeys = previous.deletingKeys,
            deleteDone = previous.deleteDone,
            deleteTotal = previous.deleteTotal,
            deleteFailures = previous.deleteFailures,
            // SD4：扫描进度不来自快照，发布新快照时原样带过去（扫完由 clearScanProgress 清）
            scanProgress = previous.scanProgress,
        )
    }

    // ------------------------------------------------------------------ R1：多选与批量删除

    /** 多选态只存集合：怎么算由 UI 决定（"全部照片"不可选、单击切换都在那里） */
    fun setSelected(keys: Set<String>) {
        if (_state.value.selectedKeys == keys) return
        _state.value = _state.value.copy(selectedKeys = keys)
    }

    fun clearSelection() = setSelected(emptySet())

    /**
     * 确认删除的那一刻调用：被选的文件夹立刻进 deletingKeys（列表不再渲染它们，卡片渐隐），
     * 并按缓存重发一次快照，让卷标题张数、"全部照片"的总数与封面同步把它们排除。
     */
    fun markDeleting(keys: Set<String>, totalItems: Int) {
        if (keys.isEmpty()) return
        _state.value = _state.value.copy(
            selectedKeys = emptySet(),
            deletingKeys = keys,
            deleteDone = 0,
            deleteTotal = totalItems,
            deleteFailures = emptyList(),
        )
        scope.launch { republish() }
    }

    /** 删除进度。每 [PROGRESS_STEP] 项才发布一次，几千张也不会每删一张就刷一遍界面 */
    fun updateDeleteProgress(done: Int) {
        val current = _state.value
        if (current.deletingKeys.isEmpty()) return
        val clamped = done.coerceIn(0, current.deleteTotal)
        if (clamped == current.deleteDone) return
        if (clamped < current.deleteTotal && clamped - current.deleteDone < PROGRESS_STEP) return
        _state.value = current.copy(deleteDone = clamped)
    }

    /** 一个文件夹删干净了：马上删掉索引行，下次冷启动不会先闪出它（不用等全量重扫） */
    suspend fun onFolderDeleted(volumeId: String, path: String) {
        withContext(Dispatchers.IO) {
            runCatching {
                db.folderIndexDao().deletePaths(volumeId, listOf(path))
                // SD4：两张索引表同步删（含子目录）。不删的话增量扫描会把已经删掉的目录"复活"——
                // 它不再出现在盘上，但库里还有行，整目录跳过时就会把旧行吐回结果
                val dirRows = dirIndexDao.byVolume(volumeId)
                val gone = dirRows
                    .filter { it.path == path || (path.isNotEmpty() && it.path.startsWith("$path/")) }
                    .map { it.path }
                if (gone.isNotEmpty()) {
                    dirIndexDao.deletePaths(volumeId, gone)
                    gone.chunked(PATH_CHUNK).forEach { chunk ->
                        mediaIndexDao.deleteByFolders(volumeId, chunk)
                    }
                    Lg.i("SD4 index removed with folder volume=$volumeId path=$path dirs=${gone.size}")
                }
                // SD7：96px 兜底图跟着目录一起删，别留一张属于已删目录的旧图
                if (miniThumbs != null) {
                    miniThumbDao.deleteFolders(volumeId, gone.ifEmpty { listOf(path) })
                    miniThumbs.remove(volumeId, path)
                    gone.forEach { miniThumbs.remove(volumeId, it) }
                }
            }.onFailure {
                Lg.w("R1 index row delete failed volume=$volumeId path=$path ${it.message}")
            }
        }
    }

    /** 一个文件夹没删掉：从 deletingKeys 移除（卡片回到列表），并记下原因等 UI 提示 */
    fun onFolderDeleteFailed(failure: FolderDeleteFailure) {
        if (restoreFolders(setOf(failure.key))) {
            _state.value = _state.value.copy(deleteFailures = _state.value.deleteFailures + failure)
        }
    }

    /**
     * 把文件夹放回列表（不算失败、不提示）。用于"要走系统确认框"的情形：
     * 确认框由 Activity 发起，用户取消时卡片本来就已经回来了。
     * 返回 true 表示确实有 key 被移出了 deletingKeys。
     */
    fun restoreFolders(keys: Set<String>): Boolean {
        val current = _state.value
        val removed = keys.intersect(current.deletingKeys)
        if (removed.isEmpty()) return false
        _state.value = current.copy(deletingKeys = current.deletingKeys - removed)
        // markDeleting 发过的快照里已经没有它们了，按缓存重发一次让它们回来
        scope.launch { republish() }
        return true
    }

    /** 整轮删除结束：清掉 deleting 状态并做一次普通刷新，把实际结果对齐 */
    fun finishDelete() {
        if (_state.value.deletingKeys.isEmpty()) return
        _state.value = _state.value.copy(deletingKeys = emptySet())
        refresh()
    }

    /** UI 提示完（或点了重试）后调用，同一条失败不重复提示 */
    fun clearDeleteFailures() {
        if (_state.value.deleteFailures.isEmpty()) return
        _state.value = _state.value.copy(deleteFailures = emptyList())
    }

    // ------------------------------------------------------------------ 变更监听

    private val mediaObserver = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean, uri: Uri?) {
            scheduleDebouncedRefresh()
        }
    }

    private fun registerObserver() {
        if (observerRegistered) return
        runCatching {
            context.contentResolver.registerContentObserver(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                true,
                mediaObserver,
            )
            observerRegistered = true
            Lg.i("ContentObserver registered")
        }.onFailure { Lg.e("register observer failed", it) }
    }

    /** 拍照/微信存图等变更 300ms 防抖后只重扫内置卷（卡上的变化靠 onResume / 插卡触发） */
    private fun scheduleDebouncedRefresh() {
        if (debounceJob?.isActive == true) debounceJob?.cancel()
        debounceJob = scope.launch {
            delay(DEBOUNCE_MS)
            if (!refreshMutex.tryLock()) return@launch
            try {
                val allVolumes = withContext(Dispatchers.IO) {
                    runCatching { volumeEnumerator.enumerate() }.getOrDefault(emptyList())
                }
                val mounted = allVolumes.map { it.id }.toSet()
                allVolumes.filter { !it.isRemovable }.forEach { refreshVolumeInternal(it, mounted) }
                lastRefreshAt = System.currentTimeMillis()
                publish(withContext(Dispatchers.IO) { readSnapshot(mounted) }, fromCache = false)
                Lg.i("P2Perf debouncedRefresh done ms=${sinceProcessStart()}")
            } catch (t: Throwable) {
                Lg.e("debounced refresh failed", t)
            } finally {
                refreshMutex.unlock()
            }
        }
    }

    private val volumeReceiver = object : BroadcastReceiver() {
        override fun onReceive(receiverContext: Context?, intent: Intent?) {
            val action = intent?.action ?: return
            val volumeId = volumeIdFrom(intent)
            Lg.i("volume broadcast action=$action volume=$volumeId")
            when (action) {
                Intent.ACTION_MEDIA_MOUNTED -> {
                    if (volumeId != null) cancelledVolumes.remove(volumeId)
                    scope.launch {
                        delay(MOUNT_SETTLE_MS)
                        refreshAll()
                    }
                }
                Intent.ACTION_MEDIA_UNMOUNTED,
                Intent.ACTION_MEDIA_EJECT,
                Intent.ACTION_MEDIA_REMOVED,
                -> if (volumeId != null && volumeId != VolumeInfo.PRIMARY_ID) onVolumeUnmounted(volumeId)
            }
        }
    }

    private fun registerVolumeReceiver() {
        if (receiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_MEDIA_MOUNTED)
            addAction(Intent.ACTION_MEDIA_UNMOUNTED)
            addAction(Intent.ACTION_MEDIA_EJECT)
            addAction(Intent.ACTION_MEDIA_REMOVED)
            addDataScheme("file")
        }
        runCatching {
            ContextCompat.registerReceiver(context, volumeReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
            receiverRegistered = true
            Lg.i("volume receiver registered")
        }.onFailure { Lg.e("register volume receiver failed", it) }
    }

    /** "/storage/1234-ABCD" → "1234-ABCD"；拿不到就用 intent 里附带的 StorageVolume */
    private fun volumeIdFrom(intent: Intent): String? {
        val path = intent.data?.path
        if (!path.isNullOrBlank()) {
            val last = path.trimEnd('/').substringAfterLast('/')
            if (last.isNotBlank()) return last.uppercase()
        }
        return runCatching {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra<StorageVolume>(EXTRA_STORAGE_VOLUME)?.uuid?.uppercase()
        }.getOrNull()
    }

    private fun onVolumeUnmounted(volumeId: String) {
        cancelledVolumes.add(volumeId)
        // SD2：拔掉的卡不留在门里，也不留快源覆盖层（插回来会重新扫）
        scanGate.invalidate(volumeId)
        quickOverlay.remove(volumeId)
        clearScanProgress()
        onVolumeKeysEvicted()
        scope.launch {
            withContext(Dispatchers.IO) {
                db.withTransaction {
                    db.folderIndexDao().deleteVolume(volumeId)
                    db.volumeDao().delete(volumeId)
                    // SD4：拔卡的索引一起清，插回来是第一轮全量
                    db.dirIndexDao().deleteVolume(volumeId)
                    db.mediaIndexDao().deleteVolume(volumeId)
                    // SD7：96px 兜底图同理（卡拔了那些图也不该再被贴出来）
                    db.miniThumbDao().deleteVolume(volumeId)
                }
            }
            miniThumbs?.removeVolume(volumeId)
            val mounted = withContext(Dispatchers.IO) {
                runCatching { volumeEnumerator.enumerate() }.getOrDefault(emptyList())
            }.map { it.id }.toSet()
            publish(withContext(Dispatchers.IO) { readSnapshot(mounted) }, fromCache = false)
            Lg.i("volume unmounted $volumeId: rows deleted, cover cache cleared")
        }
    }

    // ------------------------------------------------------------------ 工具

    private fun VolumeInfo.toEntity(lastScanAt: Long): VolumeEntity = VolumeEntity(
        volumeId = id,
        mediaStoreName = mediaStoreName,
        description = description,
        rootPath = rootPath,
        isRemovable = isRemovable,
        lastScanAt = lastScanAt,
    )

    private fun sinceProcessStart(): Long =
        SystemClock.elapsedRealtime() - AndroidProcess.getStartElapsedRealtime()

    companion object {
        private const val DEBOUNCE_MS = 300L
        private const val MOUNT_SETTLE_MS = 500L
        private const val LIGHT_CHECK_INTERVAL_MS = 5 * 60 * 1000L

        /** ACTION_MEDIA_MOUNTED 附带的 StorageVolume 是隐藏常量，只能写字面量 */
        private const val EXTRA_STORAGE_VOLUME = "android.os.storage.extra.STORAGE_VOLUME"

        /** R1：删除进度的发布粒度（项） */
        private const val PROGRESS_STEP = 8

        /** SD4：渐进发布的节流窗口（进度文字是 200ms，这里给"先出部分目录"留一点余量） */
        private const val OVERLAY_PUBLISH_MS = 500L

        /** SD4：每周一次全量复核（FAT 目录 mtime 精度 2s / 改内容不改 mtime 的兜底） */
        private const val FULL_RECHECK_MS = 7 * 24 * 60 * 60 * 1000L

        /** SQLite 单条语句的变量上限是 999，这里留余量 */
        private const val PATH_CHUNK = 500

        /** 批量 upsert 的行数（单事务内多批） */
        private const val ROW_CHUNK = 1000

        /** SD7：补生成 96px 兜底图的切片（40 个目录 ≈ 300ms 卡 IO，切完停一下让别人插队） */
        private const val MINI_SLICE = 40

        /** 切片之间的让路窗口 */
        private const val MINI_SLICE_PAUSE_MS = 120L

        /** 单轮最多补这么多（1512 个目录分 3–4 轮补满；避免一次启动把卡占满 10 秒） */
        private const val MINI_MAX_PER_PASS = 600
    }
}

/** R1：正在删除的目录不参与渲染 —— 列表、卷标题张数、"全部照片"的总数与封面都不算它们 */
internal fun excludeDeleting(
    rows: List<FolderIndexEntity>,
    deletingKeys: Set<String>,
): List<FolderIndexEntity> {
    if (deletingKeys.isEmpty()) return rows
    return rows.filter { "${it.volumeId}/${it.path}" !in deletingKeys }
}
