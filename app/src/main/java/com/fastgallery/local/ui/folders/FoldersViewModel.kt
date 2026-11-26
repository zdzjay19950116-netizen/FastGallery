package com.fastgallery.local.ui.folders

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import com.fastgallery.local.core.ServiceLocator
import com.fastgallery.local.data.repo.FolderRepository
import com.fastgallery.local.data.repo.FoldersUiState
import kotlinx.coroutines.flow.StateFlow

/**
 * 文件夹页只做转发：状态、刷新、生命周期校验都在 Repository 里，
 * 避免这一层堆业务逻辑（P3 加网格页时会复用同一套数据层）。
 */
class FoldersViewModel(private val repository: FolderRepository) : ViewModel() {

    val state: StateFlow<FoldersUiState> = repository.state

    init {
        repository.start()
        repository.bootstrap()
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

    override fun onCleared() {
        repository.stop()
        super.onCleared()
    }

    companion object {
        val Factory: ViewModelProvider.Factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T =
                FoldersViewModel(ServiceLocator.repository) as T
        }
    }
}
