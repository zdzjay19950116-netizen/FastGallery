package com.fastgallery.local.ui.grid

import android.os.SystemClock
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.fastgallery.local.core.log.Lg
import com.fastgallery.local.core.perf.Perf
import com.fastgallery.local.data.media.MediaCursor
import com.fastgallery.local.data.media.MediaItem
import com.fastgallery.local.data.media.MediaPageSource
import com.fastgallery.local.data.prefs.SortKey
import com.fastgallery.local.data.prefs.SortPrefs
import com.fastgallery.local.data.prefs.ViewPrefs
import com.fastgallery.local.data.repo.GridRepository
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * 网格页状态：只负责"翻页"这一件事，选中状态归 Adapter（它要跟 item 位置绑定）。
 *
 * 分页口径（§5.2）：每页 [PAGE_SIZE] 条，距底 20 项时取下一页；游标用 [MediaCursor]，
 * 到底后不再查库，滚动也不会反复触发。
 */
class GridViewModel(
    private val repository: GridRepository,
    private val prefs: ViewPrefs,
    private val sortPrefs: SortPrefs,
    private val volumeId: String,
    private val folderPath: String,
    private val allPhotos: Boolean,
) : ViewModel() {

    /** 当前"视频是否混排"（菜单勾选状态从这里取，避免 UI 自己读 SharedPreferences） */
    val showVideos: Boolean get() = prefs.showVideos

    /** P0 补救 R-04：当前排序口径（菜单勾选状态从这里取） */
    val sortKey: SortKey get() = sortPrefs.gridSort
    val sortAscending: Boolean get() = sortPrefs.gridAsc

    data class UiState(
        val items: List<MediaItem> = emptyList(),
        val loading: Boolean = true,
        val endReached: Boolean = false,
        val failed: Boolean = false,
    )

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    private val items = ArrayList<MediaItem>(PAGE_SIZE * 4)
    private var source: MediaPageSource? = null
    private var cursor: MediaCursor? = null
    private var loadJob: Job? = null

    /**
     * 每次 reset 自增。重载会 cancel 上一轮，但 cancel 是协作式的——旧任务可能正好在
     * `loadPage` 里还没走到下一个挂起点，回来后必须靠这个序号把自己丢掉。
     */
    private var generation = 0

    init {
        loadNextPage(reset = true)
    }

    fun loadMore() {
        val current = _state.value
        if (current.loading || current.endReached || current.failed) return
        loadNextPage(reset = false)
    }

    fun retry() {
        if (_state.value.loading) return
        loadNextPage(reset = true)
    }

    /** 从外部播放器回来 / 切换视频开关后重扫：重建数据源并回到第一页（位置由 Activity 记着再恢复） */
    fun reload() {
        loadNextPage(reset = true)
    }

    /**
     * 切换"显示视频"（§17.5）：落盘后立刻重建数据源。
     * 关掉时 GridRepository 连视频源都不建，不是为了少几行代码，是为了万张视频时不白跑一次游标。
     */
    fun setShowVideos(enabled: Boolean) {
        if (prefs.showVideos == enabled) return
        prefs.showVideos = enabled
        loadNextPage(reset = true)
    }

    /** P0 补救 R-04：改排序，落盘后按新口径重建数据源（位置由 Activity 兜住） */
    fun setSort(key: SortKey, ascending: Boolean) {
        if (sortPrefs.gridSort == key && sortPrefs.gridAsc == ascending) return
        sortPrefs.gridSort = key
        sortPrefs.gridAsc = ascending
        loadNextPage(reset = true)
    }

    /**
     * P0 补救 R-01："全选"必须先有整目录，而不只是已加载的 200 条。
     *
     * 实现上就是"把剩下的页全拉完再选"：Adapter 里已有 5000 项时 RecyclerView 照样正常，
     * 但 5012 个 ref 反而比另做一套"未加载选中集合"简单可靠（删除时不用二次解析）。
     *
     * @return 是否拉到了底；失败或超过安全阀返回 false，由 UI 提示"只选了已加载的项"。
     */
    suspend fun loadAll(): Boolean {
        loadJob?.join()
        var guard = 0
        while (!_state.value.endReached && !_state.value.failed && guard++ < MAX_LOAD_ALL_PAGES) {
            loadNextPage(reset = false)
            loadJob?.join()
        }
        return _state.value.endReached
    }

    /**
     * 恢复滚动位置用（P4）：保证已加载条数能盖住 [position]。
     * 只补页，不改既有翻页口径；Activity 在每次列表增长后会再调一次。
     */
    fun ensureLoadedUntil(position: Int) {
        if (position < items.size) return
        val current = _state.value
        if (current.loading || current.endReached || current.failed) return
        loadNextPage(reset = false)
    }

    /**
     * P6：删除成功后同步内部列表。
     *
     * 为什么必须同步：Activity 先让 Adapter 局部摘项（保滚动位置），ViewModel 这边如果还留着
     * 旧 item，下一次发状态就比 Adapter 条数多，render() 会误判成"列表变短"而整表重载。
     *
     * 只发一份与 Adapter 一致的快照，不改 cursor、不重载 —— 分页仍按原游标继续。
     */
    fun dropRefs(refs: Collection<String>) {
        if (refs.isEmpty()) return
        val target = if (refs is Set<String>) refs else refs.toHashSet()
        val before = items.size
        items.removeAll { target.contains(it.ref) }
        if (items.size == before) return
        _state.value = _state.value.copy(items = ArrayList(items))
        Lg.i("P6 grid dropRefs removed=${before - items.size} left=${items.size}")
    }

    private fun loadNextPage(reset: Boolean) {
        if (reset) {
            // 重载必须掐掉上一轮，否则旧任务的结果会在 clear() 之后被追加进来，列表出现重复项
            loadJob?.cancel()
        } else if (loadJob?.isActive == true) {
            return
        }
        val requestGeneration = if (reset) ++generation else generation
        loadJob = viewModelScope.launch {
            val started = SystemClock.elapsedRealtime()
            if (reset) {
                items.clear()
                cursor = null
                source?.close()
                source = null
                _state.value = UiState(loading = true)
            } else {
                _state.value = _state.value.copy(loading = true)
            }
            try {
                val pageSource = source ?: openSource().also { source = it }
                val page = pageSource.loadPage(cursor, PAGE_SIZE)
                // 陈旧结果直接丢弃：期间已经又发生了一次重载
                if (!isActive || requestGeneration != generation) return@launch
                if (page.isEmpty()) {
                    _state.value = _state.value.copy(
                        items = ArrayList(items),
                        loading = false,
                        endReached = true,
                        failed = false,
                    )
                    return@launch
                }
                items.addAll(page)
                cursor = MediaCursor.of(page.last())
                val isEnd = page.size < PAGE_SIZE
                _state.value = _state.value.copy(
                    items = ArrayList(items),
                    loading = false,
                    endReached = isEnd,
                    failed = false,
                )
                if (reset) {
                    // SD1：原来叫 P3Perf gridFirstPage，按 §4.1 统一成 grid.firstPage（T4/T8 的采集点）
                    Perf.mark(
                        "grid.firstPage",
                        "ms" to (SystemClock.elapsedRealtime() - started),
                        "items" to items.size,
                        "page" to page.size,
                        "allPhotos" to allPhotos,
                        "folder" to "$volumeId/$folderPath",
                    )
                }
            } catch (t: Throwable) {
                Lg.e("grid page failed", t)
                _state.value = _state.value.copy(loading = false, failed = true)
            }
        }
    }

    private suspend fun openSource(): MediaPageSource =
        if (allPhotos) {
            repository.allPhotosSource(sortPrefs.gridSort, sortPrefs.gridAsc)
        } else {
            repository.folderSource(volumeId, folderPath, sortPrefs.gridSort, sortPrefs.gridAsc)
        }

    override fun onCleared() {
        source?.close()
        super.onCleared()
    }

    companion object {
        const val PAGE_SIZE = 200

        /** "全选"最多再拉多少页（200 × 200 = 4 万条），防止异常情况下无限循环 */
        private const val MAX_LOAD_ALL_PAGES = 200

        fun factory(
            repository: GridRepository,
            prefs: ViewPrefs,
            sortPrefs: SortPrefs,
            volumeId: String,
            folderPath: String,
            allPhotos: Boolean,
        ): ViewModelProvider.Factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T =
                GridViewModel(repository, prefs, sortPrefs, volumeId, folderPath, allPhotos) as T
        }
    }
}
