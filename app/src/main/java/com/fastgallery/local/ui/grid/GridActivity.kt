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
            volumeId = intent.getStringExtra(EXTRA_VOLUME_ID).orEmpty(),
            folderPath = intent.getStringExtra(EXTRA_FOLDER_PATH).orEmpty(),
            allPhotos = intent.getBooleanExtra(EXTRA_ALL_PHOTOS, false),
        )
    }

    private val spanPrefs by lazy { getSharedPreferences(PREFS_NAME, MODE_PRIVATE) }
    private var spanCount = DEFAULT_SPAN
    private var totalCount = 0
    private var idleJob: kotlinx.coroutines.Job? = null

    private lateinit var scrollListener: RecyclerView.OnScrollListener

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityGridBinding.inflate(layoutInflater)
        setContentView(binding.root)

        spanCount = spanPrefs.getInt(KEY_SPAN, DEFAULT_SPAN).coerceIn(GridTouchController.MIN_SPAN, GridTouchController.MAX_SPAN)
        totalCount = intent.getIntExtra(EXTRA_COUNT, 0)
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
        binding.toolbar.subtitle = getString(R.string.grid_subtitle, totalCount)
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
        } else {
            binding.toolbar.title = intent.getStringExtra(EXTRA_TITLE).orEmpty()
                .ifBlank { getString(R.string.grid_title) }
            binding.toolbar.subtitle = getString(R.string.grid_subtitle, totalCount)
            binding.selectAll.visibility = View.GONE
        }
    }

    // ------------------------------------------------------------------ 交互

    private fun onItemTap(position: Int) {
        if (adapter.selectionMode) {
            adapter.toggle(position)
            syncSelectionUi()
        } else {
            // 查看器是 P4 的事，这里明确不做假功能
            Lg.i("grid item tap position=$position（查看器在 P4）")
        }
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

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    companion object {
        const val EXTRA_VOLUME_ID = "volume_id"
        const val EXTRA_FOLDER_PATH = "folder_path"
        const val EXTRA_TITLE = "title"
        const val EXTRA_ALL_PHOTOS = "all_photos"
        const val EXTRA_COUNT = "count"

        private const val PREFS_NAME = "grid_prefs"
        private const val KEY_SPAN = "span"
        private const val DEFAULT_SPAN = 4
        private const val PAGE_TRIGGER = 20
        private const val IDLE_RELOAD_MS = 150L
        private const val ITEM_GAP_DP = 1

        fun intent(
            context: Context,
            volumeId: String,
            folderPath: String,
            title: String,
            allPhotos: Boolean,
            count: Int,
        ): Intent = Intent(context, GridActivity::class.java).apply {
            putExtra(EXTRA_VOLUME_ID, volumeId)
            putExtra(EXTRA_FOLDER_PATH, folderPath)
            putExtra(EXTRA_TITLE, title)
            putExtra(EXTRA_ALL_PHOTOS, allPhotos)
            putExtra(EXTRA_COUNT, count)
        }
    }
}
