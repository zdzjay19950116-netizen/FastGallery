package com.fastgallery.local.ui.grid

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.View
import androidx.activity.OnBackPressedCallback
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.doOnLayout
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.fastgallery.local.R
import com.fastgallery.local.core.ServiceLocator
import com.fastgallery.local.core.log.Lg
import com.fastgallery.local.databinding.ActivityGridBinding
import com.fastgallery.local.media.VideoLauncher
import com.fastgallery.local.ui.viewer.ViewerActivity
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * 网格页（§11.3）：一个文件夹或"全部照片"的缩略图墙。
 *
 * P3 只做浏览 + 多选，不做删除（P6）、不做查看器（P4）；
 * 视频与动图也还没接（P5 / P4），网格里一律只显示首帧。
 */
class GridActivity : AppCompatActivity() {

    private lateinit var binding: ActivityGridBinding
    private lateinit var adapter: GridAdapter
    private lateinit var layoutManager: GridLayoutManager

    private val viewModel: GridViewModel by viewModels {
        GridViewModel.factory(
            repository = ServiceLocator.gridRepository,
            prefs = ServiceLocator.viewPrefs,
            volumeId = intent.getStringExtra(EXTRA_VOLUME_ID).orEmpty(),
            folderPath = intent.getStringExtra(EXTRA_FOLDER_PATH).orEmpty(),
            allPhotos = intent.getBooleanExtra(EXTRA_ALL_PHOTOS, false),
        )
    }

    private val spanPrefs by lazy { getSharedPreferences(PREFS_NAME, MODE_PRIVATE) }
    private var spanCount = DEFAULT_SPAN
    private var totalCount = 0

    /** P5：目录里的视频数；副标题和查看器总数都按"开关是否打开"算 */
    private var totalVideoCount = 0
    private var idleJob: kotlinx.coroutines.Job? = null

    /** P4：从查看器返回 / 重建后要恢复到的位置（-1 表示不需要恢复） */
    private var pendingScrollPosition = -1
    private var pendingScrollOffset = 0

    /** 打开过查看器：查看器会把缩略图 L1 清掉，回来时要重新绑一次可见项 */
    private var reopenedFromViewer = false

    /** P5：刚从外部播放器回来，要重扫当前目录（播放器里可能删/改了文件，§8） */
    private var pendingExternalRefresh = false

    private lateinit var scrollListener: RecyclerView.OnScrollListener

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityGridBinding.inflate(layoutInflater)
        setContentView(binding.root)

        spanCount = spanPrefs.getInt(KEY_SPAN, DEFAULT_SPAN).coerceIn(GridTouchController.MIN_SPAN, GridTouchController.MAX_SPAN)
        totalCount = intent.getIntExtra(EXTRA_COUNT, 0)
        totalVideoCount = intent.getIntExtra(EXTRA_VIDEO_COUNT, 0)
        pendingScrollPosition = savedInstanceState?.getInt(STATE_FIRST_POSITION, -1) ?: -1
        pendingScrollOffset = savedInstanceState?.getInt(STATE_FIRST_OFFSET, 0) ?: 0
        val title = intent.getStringExtra(EXTRA_TITLE).orEmpty().ifBlank { getString(R.string.grid_title) }

        layoutManager = GridLayoutManager(this, spanCount)
        binding.recycler.layoutManager = layoutManager
        // 网格不需要 item 动画：滚动时任何动画都在抢帧
        binding.recycler.itemAnimator = null

        adapter = GridAdapter(
            loader = ServiceLocator.thumbnailLoader,
            onItemClick = { position -> onItemTap(position) },
        )
        binding.recycler.adapter = adapter

        binding.recycler.addOnItemTouchListener(
            GridTouchController(
                context = this,
                recycler = binding.recycler,
                adapter = adapter,
                currentSpan = { spanCount },
                onSpanChanged = { span -> applySpan(span) },
                onSelectionChanged = { syncSelectionUi() },
            ),
        )

        scrollListener = object : RecyclerView.OnScrollListener() {
            override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                val flinging = newState == RecyclerView.SCROLL_STATE_SETTLING
                adapter.fastScrolling = flinging
                if (flinging) {
                    idleJob?.cancel()
                    return
                }
                // 停手 150ms 后再把可见范围重新绑一次：FLING 期间只画了占位
                idleJob?.cancel()
                idleJob = lifecycleScope.launch {
                    delay(IDLE_RELOAD_MS)
                    val range = visibleRange()
                    adapter.notifyRangeChanged(range.first, range.second)
                    adapter.prefetchAround(range.first, range.second, spanCount)
                }
            }

            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                if (dy <= 0) return
                val last = layoutManager.findLastVisibleItemPosition()
                if (last != RecyclerView.NO_POSITION && last >= adapter.itemCount - PAGE_TRIGGER) {
                    viewModel.loadMore()
                }
            }
        }
        binding.recycler.addOnScrollListener(scrollListener)

        binding.toolbar.title = title
        binding.toolbar.subtitle = subtitleText()
        binding.toolbar.inflateMenu(R.menu.menu_grid)
        binding.toolbar.menu.findItem(R.id.action_show_videos).isChecked = viewModel.showVideos
        binding.toolbar.setOnMenuItemClickListener { item ->
            if (item.itemId == R.id.action_show_videos) {
                item.isChecked = !item.isChecked
                val enabled = item.isChecked
                reloadKeepingPosition { viewModel.setShowVideos(enabled) }
                true
            } else {
                false
            }
        }
        binding.toolbar.setNavigationOnClickListener {
            if (adapter.selectionMode) {
                exitSelection()
            } else {
                finish()
            }
        }
        binding.selectAll.setOnClickListener { toggleSelectAll() }
        binding.emptyBack.setOnClickListener { finish() }

        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    if (adapter.selectionMode) exitSelection() else finish()
                }
            },
        )

        binding.recycler.doOnLayout {
            updateCellSize()
            adapter.notifyRangeChanged(0, layoutManager.findLastVisibleItemPosition().coerceAtLeast(0))
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.state.collectLatest { state -> render(state) }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        val first = layoutManager.findFirstVisibleItemPosition()
        if (first != RecyclerView.NO_POSITION) {
            val view = layoutManager.findViewByPosition(first)
            outState.putInt(STATE_FIRST_POSITION, first)
            outState.putInt(STATE_FIRST_OFFSET, view?.top ?: 0)
        }
    }

    override fun onResume() {
        super.onResume()
        if (pendingExternalRefresh) {
            pendingExternalRefresh = false
            // 从外部播放器回来：重扫当前目录，但滚动位置不动（§11.5 / §8）
            reloadKeepingPosition { viewModel.reload() }
            return
        }
        if (!reopenedFromViewer) return
        reopenedFromViewer = false
        // 查看器进场时清掉了缩略图 L1，这里从 L2 重新绑回来（毫秒级，位置不动）
        binding.recycler.doOnLayout { rebindVisibleItems() }
    }

    /** 记下当前位置再执行一次重载：重载会清空 Adapter，位置必须由 GridActivity 兜住 */
    private fun reloadKeepingPosition(action: () -> Unit) {
        val first = layoutManager.findFirstVisibleItemPosition()
        if (first != RecyclerView.NO_POSITION) {
            pendingScrollPosition = first
            pendingScrollOffset = layoutManager.findViewByPosition(first)?.top ?: 0
        }
        action()
    }

    private fun rebindVisibleItems() {
        if (adapter.itemCount == 0) return
        val range = visibleRange()
        adapter.notifyRangeChanged(range.first, range.second)
        adapter.prefetchAround(range.first, range.second, spanCount)
    }

    override fun onDestroy() {
        idleJob?.cancel()
        binding.recycler.removeOnScrollListener(scrollListener)
        adapter.cancel()
        Lg.i(ServiceLocator.thumbnailLoader.statsLine())
        super.onDestroy()
    }

    // ------------------------------------------------------------------ 渲染

    private fun render(state: GridViewModel.UiState) {
        val known = adapter.itemCount
        when {
            state.items.size < known -> adapter.submit(state.items, reset = true)
            state.items.size > known -> adapter.submit(state.items.subList(known, state.items.size), reset = false)
        }

        if (pendingScrollPosition >= 0) {
            if (adapter.itemCount > pendingScrollPosition) {
                // 恢复位置：不重载、不回顶（§11.5 返回保留滚动位置）
                layoutManager.scrollToPositionWithOffset(pendingScrollPosition, pendingScrollOffset)
                pendingScrollPosition = -1
            } else {
                viewModel.ensureLoadedUntil(pendingScrollPosition)
            }
        }

        val hasData = adapter.itemCount > 0
        binding.progress.visibility = if (state.loading && !hasData) View.VISIBLE else View.GONE
        binding.emptyState.visibility = if (!state.loading && !hasData) View.VISIBLE else View.GONE
        binding.emptyText.text = getString(R.string.grid_empty)

        if (hasData && state.loading) {
            // 翻页时把下一屏预取拉起来，落地更平滑
            val range = visibleRange()
            adapter.prefetchAround(range.first, range.second, spanCount)
        }
        syncSelectionUi()
    }

    private fun syncSelectionUi() {
        if (adapter.selectionMode) {
            binding.toolbar.title = getString(R.string.grid_selected, adapter.selectedCount())
            binding.toolbar.subtitle = ""
            binding.selectAll.visibility = View.VISIBLE
            binding.selectAll.text = if (adapter.selectedCount() >= adapter.itemCount && adapter.itemCount > 0) {
                getString(R.string.grid_select_none)
            } else {
                getString(R.string.grid_select_all)
            }
            // 多选态下把溢出菜单收起来，否则和"全选"挤在同一个角落
            binding.toolbar.menu.findItem(R.id.action_show_videos)?.isVisible = false
        } else {
            binding.toolbar.title = intent.getStringExtra(EXTRA_TITLE).orEmpty()
                .ifBlank { getString(R.string.grid_title) }
            binding.toolbar.subtitle = subtitleText()
            binding.selectAll.visibility = View.GONE
            binding.toolbar.menu.findItem(R.id.action_show_videos)?.isVisible = true
        }
    }

    // ------------------------------------------------------------------ 交互

    private fun onItemTap(position: Int) {
        if (adapter.selectionMode) {
            adapter.toggle(position)
            syncSelectionUi()
            return
        }
        val item = adapter.itemOrNull(position) ?: return
        // §17.5：视频不在本 App 内播，直接交给外部播放器；回来时重扫当前目录
        if (item.isVideo) {
            if (VideoLauncher.open(this, item)) pendingExternalRefresh = true
            return
        }
        // 数据源口径跟网格页一致：带"全部照片"标记和当前卷/目录，查看器自己再开一条同样的分页源
        reopenedFromViewer = true
        startActivity(
            ViewerActivity.intent(
                context = this,
                volumeId = intent.getStringExtra(EXTRA_VOLUME_ID).orEmpty(),
                folderPath = intent.getStringExtra(EXTRA_FOLDER_PATH).orEmpty(),
                allPhotos = intent.getBooleanExtra(EXTRA_ALL_PHOTOS, false),
                position = position,
                total = if (totalCount > 0) {
                    totalCount + if (viewModel.showVideos) totalVideoCount else 0
                } else {
                    adapter.itemCount
                },
            ),
        )
    }

    private fun toggleSelectAll() {
        adapter.toggleSelectAll()
        syncSelectionUi()
    }

    private fun exitSelection() {
        adapter.exitSelection()
        syncSelectionUi()
    }

    // ------------------------------------------------------------------ 列数 / 尺寸

    private fun applySpan(span: Int) {
        val clamped = span.coerceIn(GridTouchController.MIN_SPAN, GridTouchController.MAX_SPAN)
        if (clamped == layoutManager.spanCount) return
        layoutManager.spanCount = clamped
        spanCount = clamped
        spanPrefs.edit().putInt(KEY_SPAN, clamped).apply()
        // 只改 spanCount + 重新绑定可见项，不重建 Adapter（§11.3）
        updateCellSize()
        val range = visibleRange()
        adapter.notifyRangeChanged(range.first, range.second)
    }

    private fun updateCellSize() {
        val width = binding.recycler.width
        if (width <= 0) return
        val gap = dp(ITEM_GAP_DP).toFloat()
        adapter.cellPx = (width / spanCount - gap * 2).toInt().coerceAtLeast(24)
        Lg.i("P3Perf cellPx=${adapter.cellPx} span=$spanCount width=$width")
    }

    private fun visibleRange(): Pair<Int, Int> {
        val first = layoutManager.findFirstVisibleItemPosition()
        val last = layoutManager.findLastVisibleItemPosition()
        if (first == RecyclerView.NO_POSITION || last == RecyclerView.NO_POSITION) return 0 to 0
        return first to last
    }

    /** 副标题：有视频且开关打开时是"x 张 · y 视频"，否则保持原来的"x 张" */
    private fun subtitleText(): String {
        val videos = if (viewModel.showVideos) totalVideoCount else 0
        return if (videos > 0) {
            getString(R.string.grid_subtitle_videos, totalCount, videos)
        } else {
            getString(R.string.grid_subtitle, totalCount)
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    companion object {
        const val EXTRA_VOLUME_ID = "volume_id"
        const val EXTRA_FOLDER_PATH = "folder_path"
        const val EXTRA_TITLE = "title"
        const val EXTRA_ALL_PHOTOS = "all_photos"
        const val EXTRA_COUNT = "count"

        /** P5：该目录的视频数（只用于副标题"x 张 · y 视频"，视频开关关掉时不显示） */
        const val EXTRA_VIDEO_COUNT = "video_count"

        private const val PREFS_NAME = "grid_prefs"
        private const val KEY_SPAN = "span"
        private const val DEFAULT_SPAN = 4
        private const val PAGE_TRIGGER = 20
        private const val IDLE_RELOAD_MS = 150L
        private const val ITEM_GAP_DP = 1
        private const val STATE_FIRST_POSITION = "state_first_position"
        private const val STATE_FIRST_OFFSET = "state_first_offset"

        fun intent(
            context: Context,
            volumeId: String,
            folderPath: String,
            title: String,
            allPhotos: Boolean,
            count: Int,
            videoCount: Int = 0,
        ): Intent = Intent(context, GridActivity::class.java).apply {
            putExtra(EXTRA_VOLUME_ID, volumeId)
            putExtra(EXTRA_FOLDER_PATH, folderPath)
            putExtra(EXTRA_TITLE, title)
            putExtra(EXTRA_ALL_PHOTOS, allPhotos)
            putExtra(EXTRA_COUNT, count)
            putExtra(EXTRA_VIDEO_COUNT, videoCount)
        }
    }
}
