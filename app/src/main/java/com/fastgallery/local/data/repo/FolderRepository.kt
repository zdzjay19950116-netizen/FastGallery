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
import com.fastgallery.local.core.log.Lg
import com.fastgallery.local.core.perf.Perf
import com.fastgallery.local.core.permission.PermissionGate
import com.fastgallery.local.data.db.FolderIndexEntity
import com.fastgallery.local.data.db.GalleryDatabase
import com.fastgallery.local.data.db.HiddenFolderEntity
import com.fastgallery.local.data.db.VolumeEntity
import com.fastgallery.local.data.db.coverRefList
import com.fastgallery.local.data.media.DirectScanner
import com.fastgallery.local.data.media.MediaEntry
import com.fastgallery.local.data.media.MediaStoreSource
import com.fastgallery.local.data.media.VolumeEnumerator
import com.fastgallery.local.data.media.VolumeInfo
import com.fastgallery.local.data.prefs.SortKey
import com.fastgallery.local.data.prefs.SortPrefs
import com.fastgallery.local.data.prefs.ViewPrefs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import java.util.Collections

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
    private val prefs: ViewPrefs,
    private val sortPrefs: SortPrefs,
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

    private var debounceJob: Job? = null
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
            refreshAll()
        }
    }

    fun refresh() {
        scope.launch { refreshAll() }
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

    private suspend fun refreshAll() {
        if (!refreshMutex.tryLock()) {
            Lg.i("refresh skipped: another refresh is running")
            return
        }
        try {
            val volumes = withContext(Dispatchers.IO) {
                runCatching { volumeEnumerator.enumerate() }.getOrDefault(emptyList())
            }
            val mountedIds = volumes.map { it.id }.toSet()

            withContext(Dispatchers.IO) {
                if (mountedIds.isNotEmpty()) {
                    // 卷已经不在了：卷表与目录表同步清掉，UI 不再回显
                    db.volumeDao().deleteNotIn(mountedIds.toList())
                    db.folderIndexDao().deleteVolumesNotIn(mountedIds.toList())
                }
                val now = System.currentTimeMillis()
                db.volumeDao().upsert(volumes.map { it.toEntity(now) })
            }

            volumes.forEach { refreshVolumeInternal(it) }

            lastRefreshAt = System.currentTimeMillis()
            val snapshot = withContext(Dispatchers.IO) { readSnapshot(mountedIds) }
            publish(snapshot, fromCache = false)
            Lg.i(
                "P2Perf refreshDone ms=${sinceProcessStart()} volumes=${volumes.size} " +
                    "folders=${snapshot.groups.sumOf { it.folders.size }} images=${snapshot.totalImages}",
            )
        } catch (t: Throwable) {
            Lg.e("refreshAll failed", t)
        } finally {
            refreshMutex.unlock()
        }
    }

    private suspend fun refreshVolumeInternal(volume: VolumeInfo) {
        val started = SystemClock.elapsedRealtime()
        // SD1 埋点：直扫的分段耗时由 DirectScanner 回调给出，这里只做汇总，不看就不记录
        var scanStats: DirectScanner.ScanStats? = null
        val entries = withContext(Dispatchers.IO) {
            scanVolume(volume) { stats -> scanStats = stats }
        }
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
        val folders = FolderAggregator.aggregate(entries)
        Perf.mark(
            "scan.aggregate",
            "volume" to volume.id,
            "ms" to (Perf.nowMs() - aggregateStarted),
            "entries" to entries.size,
            "folders" to folders.size,
        )
        val persistStarted = Perf.nowMs()
        withContext(Dispatchers.IO) { persistFolders(volume, folders) }
        Perf.mark(
            "scan.persist",
            "volume" to volume.id,
            "ms" to (Perf.nowMs() - persistStarted),
            "folders" to folders.size,
        )
        val totalMs = SystemClock.elapsedRealtime() - started
        Lg.i(
            "P2Perf volume=${volume.id} images=${entries.size} folders=${folders.size} " +
                "ms=$totalMs",
        )
        Perf.mark(
            "scan.total",
            "volume" to volume.id,
            "ms" to totalMs,
            "walkMs" to (scanStats?.walkMs ?: 0L),
            "sniffMs" to (scanStats?.sniffMs ?: 0L),
            "entries" to entries.size,
            "folders" to folders.size,
            "removable" to volume.isRemovable,
        )
    }

    private fun scanVolume(
        volume: VolumeInfo,
        onScanStats: (DirectScanner.ScanStats) -> Unit = {},
    ): List<MediaEntry> = try {
        if (volume.isRemovable) {
            if (!PermissionGate.hasAllFilesAccess()) {
                // 没有全盘权限时卡内文件读不到，UI 顶部会提示去开启（§5.5 的降级说明）
                Lg.i("skip removable volume ${volume.id}: no all-files access")
                emptyList()
            } else {
                directScanner.scan(
                    volume,
                    shouldStop = { volume.id in cancelledVolumes },
                    onStats = onScanStats,
                )
            }
        } else {
            // 图片 + 视频分两次查（Video 集合才有 DURATION）；聚合层把两份结果按目录合并
            mediaStoreSource.queryImages(volume) + mediaStoreSource.queryVideos(volume)
        }
    } catch (t: Throwable) {
        Lg.e("scan volume ${volume.id} failed", t)
        emptyList()
    }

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

    // ------------------------------------------------------------------ 读缓存

    private suspend fun readSnapshot(mountedIds: Set<String>): Snapshot {
        val volumes = db.volumeDao().all()
        val rows = db.folderIndexDao().all()
        val hidden = db.hiddenFolderDao().all()
        return buildSnapshot(volumes, rows, hidden, mountedIds, _state.value.deletingKeys)
    }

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
        val visibleRows = excludeDeleting(rows, deletingKeys)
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
            runCatching { db.folderIndexDao().deletePaths(volumeId, listOf(path)) }
                .onFailure { Lg.w("R1 index row delete failed volume=$volumeId path=$path ${it.message}") }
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
                val volumes = withContext(Dispatchers.IO) {
                    runCatching { volumeEnumerator.enumerate() }.getOrDefault(emptyList())
                }.filter { !it.isRemovable }
                volumes.forEach { refreshVolumeInternal(it) }
                lastRefreshAt = System.currentTimeMillis()
                val mounted = withContext(Dispatchers.IO) {
                    runCatching { volumeEnumerator.enumerate() }.getOrDefault(emptyList())
                }.map { it.id }.toSet()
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
        onVolumeKeysEvicted()
        scope.launch {
            withContext(Dispatchers.IO) {
                db.folderIndexDao().deleteVolume(volumeId)
                db.volumeDao().delete(volumeId)
            }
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
