package com.fastgallery.local.ui.folders

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.fastgallery.local.core.ServiceLocator
import com.fastgallery.local.data.prefs.SortKey
import com.fastgallery.local.data.repo.FolderRepository
import com.fastgallery.local.data.repo.FoldersUiState
import com.fastgallery.local.delete.DeleteEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/**
 * 文件夹页只做转发：状态、刷新、生命周期校验都在 Repository 里，
 * 避免这一层堆业务逻辑（P3 加网格页时会复用同一套数据层）。
 *
 * P6 起在 init 里顺手跑一次删除维护（回收站过期清理 + pending_delete 复查）：
 * 这是冷启动唯一的新增后台任务，跑在 IO 线程，不参与首帧预算。
 */
class FoldersViewModel(
    private val repository: FolderRepository,
    private val deleteEngine: DeleteEngine,
) : ViewModel() {

    val state: StateFlow<FoldersUiState> = repository.state

    init {
        repository.start()
        repository.bootstrap()
        viewModelScope.launch(Dispatchers.IO) { deleteEngine.housekeeping() }
    }

    fun refresh() {
        repository.refresh()
    }

    fun onResume() {
        repository.onResumeCheck()
    }

    /** P5：切换"显示只有视频的文件夹"，只重算展示口径，不重扫（§5.1） */
    fun setShowVideoFolders(enabled: Boolean) {
        repository.setShowVideoFolders(enabled)
    }

    // ---------------------------------------------------------- P0 补救（R-02 / R-04）

    fun setShowHidden(enabled: Boolean) = repository.setShowHidden(enabled)

    fun setFolderSort(key: SortKey, ascending: Boolean) = repository.setFolderSort(key, ascending)

    fun setFolderHidden(volumeId: String, path: String, hidden: Boolean) =
        repository.setFolderHidden(volumeId, path, hidden)

    fun setPinned(volumeId: String, path: String, pinned: Boolean) =
        repository.setPinned(volumeId, path, pinned)

    override fun onCleared() {
        repository.stop()
        super.onCleared()
    }

    companion object {
        val Factory: ViewModelProvider.Factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T =
                FoldersViewModel(ServiceLocator.repository, ServiceLocator.deleteEngine) as T
        }
    }
}
