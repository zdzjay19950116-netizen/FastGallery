package com.fastgallery.local.ui.grid

import android.os.SystemClock
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.fastgallery.local.core.log.Lg
import com.fastgallery.local.data.media.MediaCursor
import com.fastgallery.local.data.media.MediaItem
import com.fastgallery.local.data.media.MediaPageSource
import com.fastgallery.local.data.repo.GridRepository
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * 网格页状态：只负责"翻页"这一件事，选中状态归 Adapter（它要跟 item 位置绑定）。
 *
 * 分页口径（§5.2）：每页 [PAGE_SIZE] 条，距底 20 项时取下一页；游标用 [MediaCursor]，
 * 到底后不再查库，滚动也不会反复触发。
 */
class GridViewModel(
    private val repository: GridRepository,
    private val volumeId: String,
    private val folderPath: String,
    private val allPhotos: Boolean,
) : ViewModel() {

    data class UiState(
        val items: List<MediaItem> = emptyList(),
        val loading: Boolean = true,
        val endReached: Boolean = false,
        val failed: Boolean = false,
    )

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    private val items = ArrayList<MediaItem>(PAGE_SIZE * 4)
    private var source: MediaPageSource? = null
    private var cursor: MediaCursor? = null
    private var loadJob: Job? = null

    init {
        loadNextPage(reset = true)
    }

    fun loadMore() {
        val current = _state.value
        if (current.loading || current.endReached || current.failed) return
        loadNextPage(reset = false)
    }

    fun retry() {
        if (_state.value.loading) return
        loadNextPage(reset = true)
    }

    /**
     * 恢复滚动位置用（P4）：保证已加载条数能盖住 [position]。
     * 只补页，不改既有翻页口径；Activity 在每次列表增长后会再调一次。
     */
    fun ensureLoadedUntil(position: Int) {
        if (position < items.size) return
        val current = _state.value
        if (current.endReached || current.failed) return
        loadNextPage(reset = false)
    }

    private fun loadNextPage(reset: Boolean) {
        if (loadJob?.isActive == true) return
        loadJob = viewModelScope.launch {
            val started = SystemClock.elapsedRealtime()
            if (reset) {
                items.clear()
                cursor = null
                source?.close()
                source = null
                _state.value = UiState(loading = true)
            } else {
                _state.value = _state.value.copy(loading = true)
            }
            try {
                val pageSource = source ?: openSource().also { source = it }
                val page = pageSource.loadPage(cursor, PAGE_SIZE)
                if (page.isEmpty()) {
                    _state.value = _state.value.copy(
                        items = ArrayList(items),
                        loading = false,
                        endReached = true,
                        failed = false,
                    )
                    return@launch
                }
                items.addAll(page)
                cursor = MediaCursor.of(page.last())
                val isEnd = page.size < PAGE_SIZE
                _state.value = _state.value.copy(
                    items = ArrayList(items),
                    loading = false,
                    endReached = isEnd,
                    failed = false,
                )
                if (reset) {
                    Lg.i(
                        "P3Perf gridFirstPage ms=${SystemClock.elapsedRealtime() - started} " +
                            "items=${items.size} allPhotos=$allPhotos folder=$volumeId/$folderPath",
                    )
                }
            } catch (t: Throwable) {
                Lg.e("grid page failed", t)
                _state.value = _state.value.copy(loading = false, failed = true)
            }
        }
    }

    private suspend fun openSource(): MediaPageSource =
        if (allPhotos) repository.allPhotosSource() else repository.folderSource(volumeId, folderPath)

    override fun onCleared() {
        source?.close()
        super.onCleared()
    }

    companion object {
        const val PAGE_SIZE = 200

        fun factory(
            repository: GridRepository,
            volumeId: String,
            folderPath: String,
            allPhotos: Boolean,
        ): ViewModelProvider.Factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T =
                GridViewModel(repository, volumeId, folderPath, allPhotos) as T
        }
    }
}
