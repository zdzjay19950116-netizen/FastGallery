package com.fastgallery.local.ui.trash

import android.os.Bundle
import android.view.View
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.fastgallery.local.R
import com.fastgallery.local.core.ServiceLocator
import com.fastgallery.local.core.ui.applySystemBarInsets
import com.fastgallery.local.data.db.TrashMetaEntity
import com.fastgallery.local.databinding.ActivityTrashBinding
import com.fastgallery.local.ui.common.tintDangerPositive
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.launch

/**
 * 最近删除（§9.2）：恢复 / 彻底删除 / 清空。7 天到期由冷启动的 housekeeping 清，
 * 这里不主动扫过期，避免进页面就删文件。
 */
class TrashActivity : AppCompatActivity() {

    private lateinit var binding: ActivityTrashBinding
    private lateinit var adapter: TrashAdapter
    private var items: List<TrashMetaEntity> = emptyList()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityTrashBinding.inflate(layoutInflater)
        setContentView(binding.root)
        applySystemBarInsets(binding.root)

        binding.toolbar.setNavigationOnClickListener { finish() }
        binding.toolbar.inflateMenu(R.menu.menu_trash)
        binding.toolbar.setOnMenuItemClickListener { item ->
            if (item.itemId == R.id.action_clear) {
                confirmClear()
                true
            } else {
                false
            }
        }

        adapter = TrashAdapter(
            loader = ServiceLocator.thumbnailLoader,
            onRestore = { entity -> restore(entity) },
            onDelete = { entity -> confirmDeleteForever(entity) },
        )
        binding.recycler.layoutManager = LinearLayoutManager(this)
        binding.recycler.adapter = adapter
    }

    override fun onResume() {
        super.onResume()
        reload()
    }

    override fun onDestroy() {
        adapter.cancel()
        super.onDestroy()
    }

    private fun reload() {
        lifecycleScope.launch {
            items = ServiceLocator.deleteEngine.trashItems()
            adapter.submit(items)
            binding.empty.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
            binding.toolbar.title = if (items.isEmpty()) {
                getString(R.string.trash_title)
            } else {
                getString(R.string.trash_title_count, items.size)
            }
        }
    }

    private fun restore(entity: TrashMetaEntity) {
        lifecycleScope.launch {
            val restored = ServiceLocator.deleteEngine.restore(listOf(entity.id))
            if (restored > 0) {
                // 恢复后要让文件夹页计数跟着回来（不等下次全量扫描）
                ServiceLocator.repository.refresh()
                Snackbar.make(binding.root, getString(R.string.trash_restored, restored), Snackbar.LENGTH_SHORT).show()
            } else {
                Snackbar.make(binding.root, R.string.trash_restore_failed, Snackbar.LENGTH_LONG).show()
            }
            reload()
        }
    }

    private fun confirmDeleteForever(entity: TrashMetaEntity) {
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.trash_delete_confirm, entity.displayName))
            .setNegativeButton(R.string.delete_cancel, null)
            .setPositiveButton(R.string.delete_confirm_ok) { _, _ ->
                lifecycleScope.launch {
                    val removed = ServiceLocator.deleteEngine.deleteFromTrash(listOf(entity.id))
                    Snackbar.make(binding.root, getString(R.string.trash_clear_done, removed), Snackbar.LENGTH_SHORT)
                        .show()
                    reload()
                }
            }
            .create()
        dialog.show()
        dialog.tintDangerPositive(this)
    }

    private fun confirmClear() {
        if (items.isEmpty()) return
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.trash_clear_confirm, items.size))
            .setNegativeButton(R.string.delete_cancel, null)
            // A3：清空弹窗的按钮原来是复用的「删除」，正文写的是"清空回收站里 N 项"，文案对不上
            .setPositiveButton(R.string.trash_clear_ok) { _, _ ->
                lifecycleScope.launch {
                    val removed = ServiceLocator.deleteEngine.clearTrash()
                    Snackbar.make(binding.root, getString(R.string.trash_clear_done, removed), Snackbar.LENGTH_SHORT)
                        .show()
                    reload()
                }
            }
            .create()
        dialog.show()
        dialog.tintDangerPositive(this)
    }
}
