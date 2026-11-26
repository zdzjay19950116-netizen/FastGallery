package com.fastgallery.local.ui.settings

import android.content.Intent
import android.os.Bundle
import android.view.View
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
import com.fastgallery.local.data.prefs.DeletePrefs
import com.fastgallery.local.delete.DeleteMode
import com.fastgallery.local.databinding.ActivitySettingsBinding
import com.fastgallery.local.ui.trash.TrashActivity
import kotlinx.coroutines.launch

/**
 * P6 设置页（§2.2 删除确认的"提供设置项" / §9.2 回收站开关 / §9.4 权限）。
 *
 * 只放三块：删除方式、回收站、权限状态。P5 的两个视频开关仍留在各自的溢出菜单里，
 * 这一阶段不搬（避免顺手改 P5 的入口），P7 做兼容时统一收进来。
 */
class SettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySettingsBinding
    private val deletePrefs: DeletePrefs get() = ServiceLocator.deletePrefs

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { grants ->
            Lg.i("settings read permission result=$grants")
            syncPermissionRows()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)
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
    }

    override fun onResume() {
        super.onResume()
        syncPermissionRows()
        syncTrashEntry()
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
