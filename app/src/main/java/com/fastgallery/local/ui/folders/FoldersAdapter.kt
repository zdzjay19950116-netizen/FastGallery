package com.fastgallery.local.ui.folders

import android.content.Context
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.fastgallery.local.R
import com.fastgallery.local.databinding.ItemAllPhotosBinding
import com.fastgallery.local.databinding.ItemFolderBinding
import com.fastgallery.local.databinding.ItemVolumeHeaderBinding
import com.fastgallery.local.image.CoverLoader
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * 文件夹页适配器。只做两件事：绑文字、异步取四宫格封面。
 *
 * 封面回调必须校验 tag（同 §18.1 的防错位思路）：卡片被复用后旧任务回来不能覆盖新图。
 * 三类行：卷分组标题（占满一行）、全部照片（占满一行，横向卡片）、普通文件夹卡片。
 */
class FoldersAdapter(
    private val coverLoader: CoverLoader,
    private val coverCellSize: Int,
    private val allPhotosCellSize: Int,
    private val onCardClick: (FolderListItem.Card) -> Unit,
    private val onCardLongClick: (FolderListItem.Card, android.view.View) -> Unit,
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    private var items: List<FolderListItem> = emptyList()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    fun submit(newItems: List<FolderListItem>) {
        items = newItems
        notifyDataSetChanged()
    }

    fun cancel() {
        scope.cancel()
    }

    override fun getItemCount(): Int = items.size

    override fun getItemViewType(position: Int): Int = when (val item = items[position]) {
        is FolderListItem.Header -> TYPE_HEADER
        is FolderListItem.Card -> if (item.allPhotos) TYPE_ALL_PHOTOS else TYPE_CARD
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return when (viewType) {
            TYPE_HEADER -> HeaderHolder(ItemVolumeHeaderBinding.inflate(inflater, parent, false))
            TYPE_ALL_PHOTOS -> AllPhotosHolder(ItemAllPhotosBinding.inflate(inflater, parent, false))
            else -> CardHolder(ItemFolderBinding.inflate(inflater, parent, false))
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val item = items[position]) {
            is FolderListItem.Header -> (holder as HeaderHolder).bind(item)
            is FolderListItem.Card ->
                if (item.allPhotos) {
                    (holder as AllPhotosHolder).bind(item)
                } else {
                    (holder as CardHolder).bind(item)
                }
        }
    }

    private class HeaderHolder(private val binding: ItemVolumeHeaderBinding) :
        RecyclerView.ViewHolder(binding.root) {
        fun bind(item: FolderListItem.Header) {
            binding.headerTitle.text = item.title
        }
    }

    private inner class AllPhotosHolder(private val binding: ItemAllPhotosBinding) :
        RecyclerView.ViewHolder(binding.root) {

        fun bind(item: FolderListItem.Card) {
            val context = binding.root.context
            binding.name.text = item.title
            binding.count.text = countText(context, item)
            binding.cover.tag = item.key
            binding.cover.setImageDrawable(null)
            binding.root.setOnClickListener { onCardClick(item) }
            if (item.refs.isEmpty()) return
            scope.launch {
                val bitmap = coverLoader.load(item.refs, allPhotosCellSize)
                if (binding.cover.tag == item.key) {
                    binding.cover.setImageBitmap(bitmap)
                }
            }
        }
    }

    private inner class CardHolder(private val binding: ItemFolderBinding) :
        RecyclerView.ViewHolder(binding.root) {

        fun bind(item: FolderListItem.Card) {
            val context = binding.root.context
            binding.name.text = item.title
            binding.count.text = countText(context, item)
            binding.cover.tag = item.key
            binding.cover.setImageDrawable(null)
            binding.root.setOnClickListener { onCardClick(item) }
            if (!item.allPhotos) {
                binding.root.setOnLongClickListener {
                    onCardLongClick(item, binding.root)
                    true
                }
            } else {
                binding.root.setOnLongClickListener(null)
            }

            if (item.refs.isEmpty()) return
            scope.launch {
                val bitmap = coverLoader.load(item.refs, coverCellSize)
                if (binding.cover.tag == item.key) {
                    binding.cover.setImageBitmap(bitmap)
                }
            }
        }
    }

    /** P5：有视频时显示"x 张 · y 视频"，纯图片目录保持原来的"x 张" */
    private fun countText(context: Context, item: FolderListItem.Card): String =
        if (item.videoCount > 0) {
            context.getString(R.string.folder_count_videos, item.count, item.videoCount)
        } else {
            context.getString(R.string.folder_count, item.count)
        }

    companion object {
        const val TYPE_HEADER = 1
        const val TYPE_CARD = 2
        const val TYPE_ALL_PHOTOS = 3

        /** 半跨行（标题 / 全部照片）判定，Activity 的 SpanSizeLookup 用它 */
        fun isFullSpan(viewType: Int): Boolean = viewType == TYPE_HEADER || viewType == TYPE_ALL_PHOTOS
    }
}
