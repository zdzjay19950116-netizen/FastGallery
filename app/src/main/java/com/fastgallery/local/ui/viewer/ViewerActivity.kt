package com.fastgallery.local.ui.viewer

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.PagerSnapHelper
import androidx.recyclerview.widget.RecyclerView
import com.fastgallery.local.R
import com.fastgallery.local.core.ServiceLocator
import com.fastgallery.local.core.log.Lg
import com.fastgallery.local.data.media.MediaItem
import com.fastgallery.local.databinding.ActivityViewerBinding
import com.fastgallery.local.delete.DeleteItem
import com.fastgallery.local.delete.DeleteMode
import com.fastgallery.local.image.AnimatedSource
import com.fastgallery.local.image.ViewerImageLoader
import com.fastgallery.local.media.VideoLauncher
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlin.math.max

/**
 * 大图查看器（§11.4 / §17.4）。
 *
 * 四件事：
 * 1. 横向翻页：RecyclerView + [PagerSnapHelper]（不引入 ViewPager2，守 §12.1「中途不加库」）
 * 2. 手势：见 [ZoomImageView]；放大后不翻页，未放大时纵向下拉交给 [DragDismissLayout] 退出
 * 3. 预加载：翻页落定后取前后各 1 张（×1 尺寸），当前页按 ×2 解码
 * 4. 动图：自动播放 + 工具栏"暂停/继续"，翻走即停（防内存增长）
 *
 * 内存：进来时先 `clearMemory()` 把网格缩略图 L1 让出来；返回网格由 `onResume` 从 L2 重新绑回。
 */
class ViewerActivity : AppCompatActivity() {

    private lateinit var binding: ActivityViewerBinding
    private lateinit var adapter: ViewerAdapter
    private lateinit var layoutManager: LinearLayoutManager
    private lateinit var snapHelper: PagerSnapHelper
    private lateinit var imageLoader: ViewerImageLoader
    private lateinit var animatedSource: AnimatedSource

    private val viewModel: ViewerViewModel by viewModels {
        ViewerViewModel.factory(
            repository = ServiceLocator.gridRepository,
            sortPrefs = ServiceLocator.sortPrefs,
            volumeId = intent.getStringExtra(EXTRA_VOLUME_ID).orEmpty(),
            folderPath = intent.getStringExtra(EXTRA_FOLDER_PATH).orEmpty(),
            allPhotos = intent.getBooleanExtra(EXTRA_ALL_PHOTOS, false),
        )
    }

    private var totalCount = 0
    private var currentPosition = 0
    private var pendingScroll = -1
    private var barsVisible = true

    /** P5：拉起过外部播放器，回来要重绑当前页（文件可能被播放器删了） */
    private var openedExternal = false

    // ---------------- P0 补救 R-03：查看器内删除
    private var deleting = false
    private var pendingRefs: List<String> = emptyList()

    private val systemDeleteLauncher: ActivityResultLauncher<IntentSenderRequest> =
        registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
            if (result.resultCode == RESULT_OK && pendingRefs.isNotEmpty()) {
                deliverAndFinish(pendingRefs)
            }
            pendingRefs = emptyList()
        }

    override fun onResume() {
        super.onResume()
        if (!openedExternal) return
        openedExternal = false
        // 只重绑当前页，不重建 Adapter、不动位置：位置与页码都保持原样
        adapter.notifyItemChanged(currentPosition)
        binding.pager.post { settleCurrentPage() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityViewerBinding.inflate(layoutInflater)
        setContentView(binding.root)
        overridePendingTransition(android.R.anim.fade_in, 0)

        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, binding.root).isAppearanceLightStatusBars = false

        imageLoader = ViewerImageLoader(this)
        animatedSource = AnimatedSource(this)
        // 查看器吃大图内存，先让网格缩略图的 L1 退场；返回时 GridActivity.onResume 会重新绑回来
        ServiceLocator.thumbnailLoader.clearMemory()

        totalCount = intent.getIntExtra(EXTRA_TOTAL, 0)
        currentPosition = savedInstanceState?.getInt(STATE_POSITION)
            ?: intent.getIntExtra(EXTRA_POSITION, 0).coerceAtLeast(0)
        pendingScroll = currentPosition

        layoutManager = LinearLayoutManager(this, RecyclerView.HORIZONTAL, false)
        binding.pager.layoutManager = layoutManager
        binding.pager.itemAnimator = null
        binding.pager.setHasFixedSize(true)
        snapHelper = PagerSnapHelper()
        snapHelper.attachToRecyclerView(binding.pager)

        adapter = ViewerAdapter(
            loader = imageLoader,
            animated = animatedSource,
            onSingleTap = { toggleBars() },
            onZoomChanged = { zoomed -> if (zoomed) binding.pagerHost.resetState() },
            onPageStateChanged = { refreshBars() },
            onVideoPlay = { item ->
                openedExternal = VideoLauncher.open(this, item)
            },
        )
        binding.pager.adapter = adapter

        binding.pager.addOnScrollListener(
            object : RecyclerView.OnScrollListener() {
                override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                    if (newState == RecyclerView.SCROLL_STATE_IDLE) settleCurrentPage()
                }
            },
        )

        // 只有"当前页没放大"才允许下拉退出（放大时纵向拖动是看下半张图）
        binding.pagerHost.canDismiss = { currentHolder()?.isZoomed?.not() ?: true }
        binding.pagerHost.onProgress = { progress -> applyDragProgress(progress) }
        binding.pagerHost.onDismiss = { finishViewer() }

        binding.back.setOnClickListener { finishViewer() }
        binding.animButton.setOnClickListener { toggleAnimation() }
        binding.delete.setOnClickListener { onDeleteClick() }

        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() = finishViewer()
            },
        )

        applyInsets()

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.state.collectLatest { state -> render(state) }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putInt(STATE_POSITION, currentPosition)
        super.onSaveInstanceState(outState)
    }

    override fun onDestroy() {
        adapter.cancel()
        Lg.i(imageLoader.statsLine())
        imageLoader.clear()
        super.onDestroy()
    }

    // ------------------------------------------------------------------ 渲染

    private fun render(state: ViewerViewModel.UiState) {
        val known = adapter.itemCount
        when {
            state.items.size < known -> adapter.submit(state.items, reset = true)
            state.items.size > known -> adapter.submit(state.items.subList(known, state.items.size), reset = false)
        }

        if (pendingScroll >= 0) {
            if (adapter.itemCount > pendingScroll) {
                layoutManager.scrollToPositionWithOffset(pendingScroll, 0)
                currentPosition = pendingScroll
                pendingScroll = -1
                binding.firstLoad.visibility = View.GONE
                binding.pager.post { settleCurrentPage() }
            } else {
                // 从网格点进来时位置可能落在第 3 页之后，按需补页
                viewModel.ensureLoaded(pendingScroll)
            }
        }

        if (adapter.itemCount == 0 && state.loading) {
            binding.firstLoad.visibility = View.VISIBLE
        } else if (adapter.itemCount > 0) {
            binding.firstLoad.visibility = View.GONE
        }
        refreshBars()
    }

    private fun settleCurrentPage() {
        val snapView = snapHelper.findSnapView(layoutManager) ?: return
        val position = binding.pager.getChildAdapterPosition(snapView)
        if (position == RecyclerView.NO_POSITION) return

        if (position != currentPosition) {
            currentPosition = position
            binding.pagerHost.resetState()
        }
        refreshBars()
        preloadNeighbors()
        // 看不见的页别再解码动图：多路动图是低端机卡顿的头号原因，也是内存涨的主因
        adapter.pauseAnimationsExcept(binding.pager, position)
        viewModel.ensureLoaded(position + 2)
    }

    private fun refreshBars() {
        val item = adapter.item(currentPosition)
        binding.title.text = item?.name ?: getString(R.string.viewer_title_fallback)
        val total = if (totalCount > 0) max(totalCount, adapter.itemCount) else adapter.itemCount
        binding.counter.text = getString(R.string.viewer_counter, currentPosition + 1, total.coerceAtLeast(1))

        val holder = currentHolder()
        if (holder?.isAnimated == true) {
            binding.animButton.visibility = View.VISIBLE
            binding.animButton.text = if (holder.isPlaying) {
                getString(R.string.viewer_anim_pause)
            } else {
                getString(R.string.viewer_anim_play)
            }
        } else {
            binding.animButton.visibility = View.GONE
        }
    }

    private fun currentHolder(): ViewerAdapter.Holder? =
        binding.pager.findViewHolderForAdapterPosition(currentPosition) as? ViewerAdapter.Holder

    // ------------------------------------------------------------------ 交互

    private fun preloadNeighbors() {
        val neighbors = ArrayList<MediaItem>(2)
        adapter.item(currentPosition - 1)?.let { if (!it.isVideo) neighbors.add(it) }
        adapter.item(currentPosition + 1)?.let { if (!it.isVideo) neighbors.add(it) }
        if (neighbors.isNotEmpty()) imageLoader.preload(neighbors, ViewerAdapter.NEIGHBOR_SCALE)
        if (adapter.itemCount - 1 - currentPosition < 2) viewModel.ensureLoaded(currentPosition + 2)
    }

    private fun toggleBars() {
        barsVisible = !barsVisible
        val alpha = if (barsVisible) 1f else 0f
        val topVisibility = if (barsVisible) View.VISIBLE else View.INVISIBLE
        val bottomVisibility = if (barsVisible) View.VISIBLE else View.INVISIBLE
        if (barsVisible) {
            binding.topBar.visibility = View.VISIBLE
            binding.bottomBar.visibility = View.VISIBLE
        }
        binding.topBar.animate().alpha(alpha).setDuration(BAR_ANIM_MS)
            .withEndAction { binding.topBar.visibility = topVisibility }.start()
        binding.bottomBar.animate().alpha(alpha).setDuration(BAR_ANIM_MS)
            .withEndAction { binding.bottomBar.visibility = bottomVisibility }.start()
    }

    private fun toggleAnimation() {
        currentHolder()?.toggleAnimation()
        refreshBars()
    }

    // ------------------------------------------------------------------ P0 补救 R-03：删除当前这张

    /**
     * 查看器里的删除：确认 → DeleteEngine（三种模式沿用设置）→ 关掉查看器并把删掉的 ref 交给网格。
     *
     * 为什么删完直接退出：查看器只加载了当前页附近几十张，删掉后自己重排页码容易和网格口径错开；
     * 交给网格按 ref 摘项，位置和信息都以网格为准（规格表 R-03 的验收口径也是这样写的）。
     */
    private fun onDeleteClick() {
        if (deleting) return
        val item = adapter.item(currentPosition) ?: return
        val mode = ServiceLocator.deletePrefs.mode
        if (mode == DeleteMode.CONFIRM) {
            val dialog = MaterialAlertDialogBuilder(this)
                .setTitle(R.string.viewer_delete_title)
                .setMessage(R.string.viewer_delete_message)
                .setNegativeButton(R.string.delete_cancel, null)
                .setPositiveButton(R.string.delete_confirm_ok) { _, _ -> performDelete(item, mode) }
                .create()
            dialog.show()
            dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.setTextColor(
                ContextCompat.getColor(this, R.color.delete_red),
            )
        } else {
            performDelete(item, mode)
        }
    }

    private fun performDelete(item: MediaItem, mode: DeleteMode) {
        if (deleting) return
        deleting = true
        binding.delete.isEnabled = false
        lifecycleScope.launch {
            val deleteItem = item.toDeleteItem()
            val outcome = ServiceLocator.deleteEngine.delete(listOf(deleteItem), mode)
            deleting = false
            binding.delete.isEnabled = true
            when {
                outcome.removed.isNotEmpty() -> deliverAndFinish(outcome.removed.map { it.ref })
                outcome.needsConfirm.isNotEmpty() -> startSystemConfirm(outcome.needsConfirm)
                outcome.failures.isNotEmpty() -> {
                    val reason = outcome.failures.first().reason
                    Toast.makeText(
                        this@ViewerActivity,
                        getString(R.string.viewer_delete_failed, reason.name),
                        Toast.LENGTH_SHORT,
                    ).show()
                }
            }
        }
    }

    /** 没有全盘权限：走系统的 createDeleteRequest，确认后同样把 ref 交给网格 */
    private fun startSystemConfirm(items: List<DeleteItem>) {
        val senders = ServiceLocator.deleteEngine.systemDeleteRequests(items)
        val sender = senders.firstOrNull()
        if (sender == null) {
            Toast.makeText(this, R.string.delete_no_system_request, Toast.LENGTH_LONG).show()
            return
        }
        pendingRefs = items.map { it.ref }
        runCatching {
            systemDeleteLauncher.launch(IntentSenderRequest.Builder(sender).build())
        }.onFailure {
            pendingRefs = emptyList()
            Toast.makeText(this, R.string.delete_no_system_request, Toast.LENGTH_LONG).show()
        }
    }

    private fun MediaItem.toDeleteItem(): DeleteItem = DeleteItem(
        ref = ref,
        name = name,
        volumeId = volumeId,
        isRemovable = isRemovable,
        isVideo = isVideo,
    )

    private fun deliverAndFinish(refs: List<String>) {
        if (refs.isEmpty()) return
        setResult(
            RESULT_OK,
            Intent().putStringArrayListExtra(EXTRA_DELETED_REFS, ArrayList(refs)),
        )
        finishViewer()
    }

    private fun applyDragProgress(progress: Float) {
        binding.scrim.alpha = 1f - DRAG_FADE * progress
        binding.topBar.alpha = 1f - progress
        binding.bottomBar.alpha = 1f - progress
    }

    private fun finishViewer() {
        if (isFinishing) return
        finish()
        overridePendingTransition(0, android.R.anim.fade_out)
    }

    // ------------------------------------------------------------------ 工具

    private fun applyInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.topBar) { view, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout(),
            )
            view.updatePadding(top = bars.top + dp(6))
            insets
        }
        ViewCompat.setOnApplyWindowInsetsListener(binding.bottomBar) { view, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout(),
            )
            view.updatePadding(bottom = bars.bottom)
            insets
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    companion object {
        const val EXTRA_VOLUME_ID = "volume_id"
        const val EXTRA_FOLDER_PATH = "folder_path"
        const val EXTRA_ALL_PHOTOS = "all_photos"
        const val EXTRA_POSITION = "position"
        const val EXTRA_TOTAL = "total"

        /** R-03：查看器里删掉的 ref，回传给网格摘项 */
        const val EXTRA_DELETED_REFS = "deleted_refs"
        private const val STATE_POSITION = "state_position"
        private const val BAR_ANIM_MS = 150L
        private const val DRAG_FADE = 0.55f

        fun intent(
            context: Context,
            volumeId: String,
            folderPath: String,
            allPhotos: Boolean,
            position: Int,
            total: Int,
        ): Intent = Intent(context, ViewerActivity::class.java).apply {
            putExtra(EXTRA_VOLUME_ID, volumeId)
            putExtra(EXTRA_FOLDER_PATH, folderPath)
            putExtra(EXTRA_ALL_PHOTOS, allPhotos)
            putExtra(EXTRA_POSITION, position)
            putExtra(EXTRA_TOTAL, total)
        }
    }
}
