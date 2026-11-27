package com.fastgallery.local.ui.settings

import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.fastgallery.local.BuildConfig
import com.fastgallery.local.R
import com.fastgallery.local.core.ServiceLocator
import com.fastgallery.local.core.log.Lg
import com.fastgallery.local.core.permission.PermissionGate
import com.fastgallery.local.core.permission.PermissionHelper
import com.fastgallery.local.core.ui.applySystemBarInsets
import com.fastgallery.local.data.prefs.DeletePrefs
import com.fastgallery.local.data.prefs.SortKey
import com.fastgallery.local.delete.DeleteMode
import com.fastgallery.local.databinding.ActivitySettingsBinding
import com.fastgallery.local.ui.grid.GridActivity
import com.fastgallery.local.ui.grid.GridTouchController
import com.fastgallery.local.ui.trash.TrashActivity
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import kotlinx.coroutines.launch

/**
 * P6 设置页（§2.2 删除确认的"提供设置项" / §9.2 回收站开关 / §9.4 权限）。
 *
 * 只放三块：删除方式、回收站、权限状态。P5 的两个视频开关仍留在各自的溢出菜单里，
 * 这一阶段不搬（避免顺手改 P5 的入口），P7 做兼容时统一收进来。
 *
 * 开源后在页面底部加了「关于」：许可证全文与第三方组件清单直接来自 `res/raw`，
 * 保证随 APK 分发的许可证副本与仓库里的 LICENSE 是同一份。
 */
class SettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySettingsBinding
    private val deletePrefs: DeletePrefs get() = ServiceLocator.deletePrefs
    private val sortPrefs get() = ServiceLocator.sortPrefs
    private val viewPrefs get() = ServiceLocator.viewPrefs

    private val spanPrefs by lazy { getSharedPreferences(GridActivity.PREFS_NAME, MODE_PRIVATE) }

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { grants ->
            Lg.i("settings read permission result=$grants")
            syncPermissionRows()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        applySystemBarInsets(binding.root)
        binding.toolbar.setNavigationOnClickListener { finish() }

        // 删除方式：三选一，改完立刻落盘（网格页下次删除就按新口径走）
        binding.radioConfirm.isChecked = deletePrefs.mode == DeleteMode.CONFIRM
        binding.radioDirect.isChecked = deletePrefs.mode == DeleteMode.DIRECT
        binding.radioTrash.isChecked = deletePrefs.mode == DeleteMode.TRASH
        binding.deleteModeGroup.setOnCheckedChangeListener { _, checkedId ->
            val mode = when (checkedId) {
                R.id.radioDirect -> DeleteMode.DIRECT
                R.id.radioTrash -> DeleteMode.TRASH
                else -> DeleteMode.CONFIRM
            }
            deletePrefs.mode = mode
            Lg.i("settings delete mode=${mode.key}")
        }

        binding.switchSkipTrashCard.isChecked = deletePrefs.skipTrashOnRemovable
        binding.switchSkipTrashCard.setOnCheckedChangeListener { _, checked ->
            deletePrefs.skipTrashOnRemovable = checked
        }

        binding.trashEntry.setOnClickListener { startActivity(Intent(this, TrashActivity::class.java)) }
        binding.readButton.setOnClickListener {
            permissionLauncher.launch(PermissionHelper.fullReadPermissions())
        }
        binding.allFilesButton.setOnClickListener { openAllFilesSettings() }
        binding.version.text = getString(R.string.settings_version, BuildConfig.VERSION_NAME)
        setupBrowseSection()
        setupHiddenSection()
        setupAboutSection()
    }

    override fun onResume() {
        super.onResume()
        syncPermissionRows()
        syncTrashEntry()
        syncSortRows()
        syncHiddenCount()
    }

    // ------------------------------------------------------------------ P0 补救 R-07（浏览 / 隐藏两组）

    private fun setupBrowseSection() {
        val span = spanPrefs.getInt(GridActivity.KEY_SPAN, GridActivity.DEFAULT_SPAN)
        binding.spanSeek.progress = span - GridTouchController.MIN_SPAN
        syncSpanLabel(span)
        binding.spanSeek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                val value = progress + GridTouchController.MIN_SPAN
                syncSpanLabel(value)
                spanPrefs.edit().putInt(GridActivity.KEY_SPAN, value).apply()
                Lg.i("settings grid span=$value")
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit

            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })

        binding.switchShowVideos.isChecked = viewPrefs.showVideos
        binding.switchShowVideos.setOnCheckedChangeListener { _, checked ->
            viewPrefs.showVideos = checked
            ServiceLocator.repository.setShowVideos(checked)
        }

        binding.switchShowVideoFolders.isChecked = viewPrefs.showVideoFolders
        binding.switchShowVideoFolders.setOnCheckedChangeListener { _, checked ->
            ServiceLocator.repository.setShowVideoFolders(checked)
        }

        // 首屏「全部照片」卡片：纯展示口径，改完只落盘，首屏 onResume 时自己对齐
        binding.switchShowAllPhotos.isChecked = viewPrefs.showAllPhotosCard
        binding.switchShowAllPhotos.setOnCheckedChangeListener { _, checked ->
            viewPrefs.showAllPhotosCard = checked
            Lg.i("settings show all photos card=$checked")
        }

        binding.sortFolderRow.setOnClickListener { showSortDialog(folder = true) }
        binding.sortGridRow.setOnClickListener { showSortDialog(folder = false) }
    }

    private fun setupHiddenSection() {
        binding.switchShowHidden.isChecked = sortPrefs.showHidden
        binding.switchShowHidden.setOnCheckedChangeListener { _, checked ->
            ServiceLocator.repository.setShowHidden(checked)
        }
    }

    // ------------------------------------------------------------------ 关于（开源许可）

    private fun setupAboutSection() {
        binding.aboutLicense.setOnClickListener {
            showRawTextDialog(getString(R.string.settings_about_license), R.raw.license_gpl3)
        }
        binding.aboutThirdParty.setOnClickListener {
            showRawTextDialog(getString(R.string.settings_about_third_party), R.raw.third_party_notices)
        }
    }

    /**
     * 许可证全文（GPL-3.0 约 35KB）这类长文本：弹窗内滚动、可长按选择复制。
     * 文案直接读 `res/raw`，与仓库里的 LICENSE / THIRD-PARTY-NOTICES 是同一份，
     * 分发 APK 时随二进制一起给出许可证副本（GPL-3.0 §4 的要求）。
     */
    private fun showRawTextDialog(title: String, rawRes: Int) {
        val view = layoutInflater.inflate(R.layout.dialog_text, null)
        view.findViewById<TextView>(R.id.dialogText).text = runCatching {
            resources.openRawResource(rawRes).use { stream ->
                stream.bufferedReader().use { it.readText() }
            }
        }.getOrElse { tr ->
            Lg.w("read raw res $rawRes failed", tr)
            getString(R.string.settings_about_read_failed)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(title)
            .setView(view)
            .setPositiveButton(R.string.action_close, null)
            .show()
    }

    private fun syncSpanLabel(span: Int) {
        binding.spanLabel.text = getString(R.string.settings_span) + " · " +
            getString(R.string.settings_span_value, span)
    }

    private fun syncSortRows() {
        binding.sortFolderRow.text = getString(R.string.settings_sort_folder) + " · " +
            getString(R.string.settings_sort_value, keyText(sortPrefs.folderSort), directionText(sortPrefs.folderAsc))
        binding.sortGridRow.text = getString(R.string.settings_sort_grid) + " · " +
            getString(R.string.settings_sort_value, keyText(sortPrefs.gridSort), directionText(sortPrefs.gridAsc))
    }

    private fun syncHiddenCount() {
        lifecycleScope.launch {
            val count = ServiceLocator.repository.hiddenCount()
            binding.hiddenCount.text = getString(R.string.settings_hidden_count, count)
        }
    }

    private fun keyText(key: SortKey): String = getString(
        when (key) {
            SortKey.TIME -> R.string.sort_time
            SortKey.NAME -> R.string.sort_name
            SortKey.COUNT -> R.string.sort_count
            SortKey.SIZE -> R.string.sort_size
        },
    )

    private fun directionText(ascending: Boolean): String =
        getString(if (ascending) R.string.sort_asc else R.string.sort_desc)

    /** 排序对话框与网格页共用；文件夹场景把第三项文案换成"张数"（文件夹没有总大小的索引） */
    private fun showSortDialog(folder: Boolean) {
        val view = layoutInflater.inflate(R.layout.dialog_sort, null)
        val group = view.findViewById<RadioGroup>(R.id.sortGroup)
        val ascSwitch = view.findViewById<MaterialSwitch>(R.id.sortAsc)
        val key = if (folder) sortPrefs.folderSort else sortPrefs.gridSort
        ascSwitch.isChecked = if (folder) sortPrefs.folderAsc else sortPrefs.gridAsc
        view.findViewById<RadioButton>(R.id.radioSize).setText(
            if (folder) R.string.sort_count else R.string.sort_size,
        )
        when (key) {
            SortKey.NAME -> group.check(R.id.radioName)
            SortKey.SIZE, SortKey.COUNT -> group.check(R.id.radioSize)
            SortKey.TIME -> group.check(R.id.radioTime)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.sort_title)
            .setView(view)
            .setNegativeButton(R.string.delete_cancel, null)
            .setPositiveButton(R.string.sort_apply) { _, _ ->
                val newKey = when (group.checkedRadioButtonId) {
                    R.id.radioName -> SortKey.NAME
                    R.id.radioSize -> if (folder) SortKey.COUNT else SortKey.SIZE
                    else -> SortKey.TIME
                }
                if (folder) {
                    sortPrefs.folderSort = newKey
                    sortPrefs.folderAsc = ascSwitch.isChecked
                    ServiceLocator.repository.setFolderSort(newKey, ascSwitch.isChecked)
                } else {
                    sortPrefs.gridSort = newKey
                    sortPrefs.gridAsc = ascSwitch.isChecked
                }
                syncSortRows()
            }
            .show()
    }

    private fun syncTrashEntry() {
        lifecycleScope.launch {
            val count = ServiceLocator.deleteEngine.trashCount()
            binding.trashEntry.text = getString(R.string.settings_trash_count, count)
            binding.trashEntry.visibility = View.VISIBLE
        }
    }

    private fun syncPermissionRows() {
        val readText = when (PermissionHelper.readAccess(this)) {
            PermissionHelper.ReadAccess.FULL -> getString(R.string.settings_read_granted)
            PermissionHelper.ReadAccess.PARTIAL -> getString(R.string.settings_read_partial)
            PermissionHelper.ReadAccess.NONE -> getString(R.string.settings_read_denied)
        }
        binding.readStatus.text = getString(R.string.settings_read_permission) + " · " + readText
        binding.readButton.visibility =
            if (PermissionHelper.readAccess(this) == PermissionHelper.ReadAccess.FULL) View.GONE else View.VISIBLE

        val allFiles = PermissionGate.hasAllFilesAccess()
        val allFilesText = if (allFiles) {
            getString(R.string.settings_all_files_on)
        } else {
            getString(R.string.settings_all_files_off)
        }
        binding.allFilesStatus.text = getString(R.string.settings_all_files) + " · " + allFilesText
        binding.allFilesButton.visibility = if (allFiles) View.GONE else View.VISIBLE
    }

    /** 国产 ROM 入口深浅不一，逐个 Intent 试（§10）；全都跳不过去给手动路径文案 */
    private fun openAllFilesSettings() {
        for (intent in PermissionGate.allFilesAccessIntents(this)) {
            val launched = runCatching { startActivity(intent) }.isSuccess
            if (launched) return
        }
        Toast.makeText(this, R.string.all_files_manual_hint, Toast.LENGTH_LONG).show()
    }
}
