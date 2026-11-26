package com.fastgallery.local.ui.trash

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.fastgallery.local.databinding.ItemTrashBinding
import com.fastgallery.local.data.db.TrashMetaEntity
import com.fastgallery.local.image.ThumbRequest
import com.fastgallery.local.image.ThumbnailLoader
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 回收站列表。缩略图复用 P3 的 [ThumbnailLoader]：回收站文件在私有目录里，
 * 传路径 ref + `isRemovable = true` 就会走"文件解码"这条分支（不碰系统缩略图库）。
 */
class TrashAdapter(
    private val loader: ThumbnailLoader,
    private val onRestore: (TrashMetaEntity) -> Unit,
    private val onDelete: (TrashMetaEntity) -> Unit,
) : RecyclerView.Adapter<TrashAdapter.Holder>() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val items = ArrayList<TrashMetaEntity>()
    private var thumbPx = 0

    fun submit(list: List<TrashMetaEntity>) {
        items.clear()
        items.addAll(list)
        notifyDataSetChanged()
    }

    fun cancel() {
        scope.cancel()
    }

    override fun getItemCount(): Int = items.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        if (thumbPx <= 0) {
            thumbPx = (THUMB_DP * parent.resources.displayMetrics.density).toInt().coerceAtLeast(24)
        }
        val holder = Holder(ItemTrashBinding.inflate(LayoutInflater.from(parent.context), parent, false))
        holder.binding.restoreButton.setOnClickListener {
            val position = holder.bindingAdapterPosition
            if (position != RecyclerView.NO_POSITION) onRestore(items[position])
        }
        holder.binding.root.setOnLongClickListener {
            val position = holder.bindingAdapterPosition
            if (position != RecyclerView.NO_POSITION) onDelete(items[position])
            true
        }
        return holder
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        holder.bind(items[position], thumbPx)
    }

    override fun onViewRecycled(holder: Holder) {
        holder.recycle()
        super.onViewRecycled(holder)
    }

    override fun onDetachedFromRecyclerView(recyclerView: RecyclerView) {
        cancel()
        super.onDetachedFromRecyclerView(recyclerView)
    }

    inner class Holder(val binding: ItemTrashBinding) : RecyclerView.ViewHolder(binding.root) {

        private var job: Job? = null

        fun bind(entity: TrashMetaEntity, targetPx: Int) {
            job?.cancel()
            binding.thumb.setImageDrawable(null)
            binding.thumb.tag = entity.trashedPath
            binding.name.text = entity.displayName
            binding.info.text = binding.root.context.getString(
                com.fastgallery.local.R.string.trash_item_info,
                DATE_FORMAT.format(Date(entity.deletedAt)),
                sizeText(entity.sizeBytes),
            )
            if (targetPx <= 0) return
            job = scope.launch {
                val bitmap = loader.load(
                    ThumbRequest(
                        ref = entity.trashedPath,
                        modified = entity.deletedAt,
                        isRemovable = true,
                        isVideo = entity.isVideo,
                    ),
                    targetPx,
                )
                if (binding.thumb.tag == entity.trashedPath && bitmap != null) {
                    binding.thumb.setImageBitmap(bitmap)
                }
            }
        }

        fun recycle() {
            job?.cancel()
            job = null
            binding.thumb.tag = null
            binding.thumb.setImageDrawable(null)
        }
    }

    private fun sizeText(bytes: Long): String = when {
        bytes >= 1024L * 1024L * 1024L -> String.format(Locale.US, "%.1f GB", bytes / 1024.0 / 1024.0 / 1024.0)
        bytes >= 1024L * 1024L -> String.format(Locale.US, "%.1f MB", bytes / 1024.0 / 1024.0)
        bytes >= 1024L -> String.format(Locale.US, "%.0f KB", bytes / 1024.0)
        else -> "$bytes B"
    }

    companion object {
        private const val THUMB_DP = 56
        private val DATE_FORMAT = SimpleDateFormat("MM-dd HH:mm", Locale.US)
    }
}
