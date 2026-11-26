package com.fastgallery.local.ui.viewer

import android.os.SystemClock
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.fastgallery.local.core.log.Lg
import com.fastgallery.local.data.media.MediaCursor
import com.fastgallery.local.data.media.MediaItem
import com.fastgallery.local.data.media.MediaPageSource
import com.fastgallery.local.data.prefs.SortPrefs
import com.fastgallery.local.data.repo.GridRepository
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * 查看器的数据源（§5.2 同一套分页口径，不另起一套）。
 *
 * 复刻"翻 100 张不白屏"的关键：查看器**不预载全部**，跟着当前位置一页一页要；
 * 从网格点进来时可能落在第 3 页之后，用 [ensureLoaded] 按需补到那个位置。
 *
 * 数据源与网格页共用 [GridRepository]，所以"全部照片"、内置卷、SD 卡三种场景口径完全一致。
 */
class ViewerViewModel(
    private val repository: GridRepository,
    private val sortPrefs: SortPrefs,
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

    /** 保证已加载的条数能盖住 [position]；翻到接近末尾时也会调它 */
    fun ensureLoaded(position: Int) {
        if (position < items.size) return
        val current = _state.value
        if (current.endReached || current.failed) return
        loadNextPage(reset = false)
    }

    fun retry() {
        if (_state.value.loading) return
        loadNextPage(reset = true)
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
                _state.value = _state.value.copy(
                    items = ArrayList(items),
                    loading = false,
                    endReached = page.size < PAGE_SIZE,
                    failed = false,
                )
                Lg.i(
                    "P4Perf viewerPage ms=${SystemClock.elapsedRealtime() - started} " +
                        "loaded=${items.size} allPhotos=$allPhotos folder=$volumeId/$folderPath",
                )
            } catch (t: Throwable) {
                Lg.e("viewer page failed", t)
                _state.value = _state.value.copy(loading = false, failed = true)
            }
        }
    }

    private suspend fun openSource(): MediaPageSource =
        if (allPhotos) {
            repository.allPhotosSource(sortPrefs.gridSort, sortPrefs.gridAsc)
        } else {
            repository.folderSource(volumeId, folderPath, sortPrefs.gridSort, sortPrefs.gridAsc)
        }

    override fun onCleared() {
        source?.close()
        super.onCleared()
    }

    companion object {
        const val PAGE_SIZE = 200

        fun factory(
            repository: GridRepository,
            sortPrefs: SortPrefs,
            volumeId: String,
            folderPath: String,
            allPhotos: Boolean,
        ): ViewModelProvider.Factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T =
                ViewerViewModel(repository, sortPrefs, volumeId, folderPath, allPhotos) as T
        }
    }
}
