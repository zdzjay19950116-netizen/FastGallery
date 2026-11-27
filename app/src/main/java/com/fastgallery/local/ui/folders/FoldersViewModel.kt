package com.fastgallery.local.ui.folders

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.fastgallery.local.core.ServiceLocator
import com.fastgallery.local.core.log.Lg
import com.fastgallery.local.data.prefs.SortKey
import com.fastgallery.local.data.repo.FolderDeleteFailure
import com.fastgallery.local.data.repo.FolderRepository
import com.fastgallery.local.data.repo.FoldersUiState
import com.fastgallery.local.delete.DeleteEngine
import com.fastgallery.local.delete.DeleteFailureReason
import com.fastgallery.local.delete.DeleteItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * 文件夹页只做转发：状态、刷新、生命周期校验都在 Repository 里，
 * 避免这一层堆业务逻辑（P3 加网格页时会复用同一套数据层）。
 *
 * P6 起在 init 里顺手跑一次删除维护（回收站过期清理 + pending_delete 复查）：
 * 这是冷启动唯一的新增后台任务，跑在 IO 线程，不参与首帧预算。
 *
 * R1 起多了一个真正干活的 [deleteFolders]：整轮删除跑在 [ServiceLocator.appScope]，
 * 离开页面也会删完，不会留下删了一半的目录。
 */
class FoldersViewModel(
    private val repository: FolderRepository,
    private val deleteEngine: DeleteEngine,
) : ViewModel() {

    val state: StateFlow<FoldersUiState> = repository.state

    /**
     * 没有「所有文件访问」时，删除会落到系统确认框，而确认框只能由 Activity 发起。
     * 删除流程把要确认的项放在这里，Activity 在 STARTED 时取走（[consumeSystemConfirm]）。
     */
    private val _systemConfirm = MutableStateFlow<List<DeleteItem>?>(null)
    val systemConfirm: StateFlow<List<DeleteItem>?> = _systemConfirm.asStateFlow()

    private var deleteJob: Job? = null

    /**
     * 这一轮删除是否已转交给系统确认框。转交的那些项在引擎里也算"已处理"，
     * 但用户可能点拒绝，所以 UI 不能据此提示"已删除 N 项"。
     */
    var handedOffToSystem: Boolean = false
        private set

    init {
        repository.start()
        repository.bootstrap()
        viewModelScope.launch(Dispatchers.IO) { deleteEngine.housekeeping() }
    }

    fun refresh() {
        repository.refresh()
    }

    /** SD4：文件夹页溢出菜单的「重建索引」——清空扫卡索引后强制一次全量重扫 */
    fun rebuildIndex() {
        repository.rebuildIndex()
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

    // ---------------------------------------------------------- R1：多选

    /** 多选态下点一张卡片：选中 / 取消选中。[selectable] 是当前可选的全部 key（不含"全部照片"） */
    fun toggleSelected(key: String, selectable: Collection<String>) {
        repository.setSelected(
            FolderSelection.toggle(repository.state.value.selectedKeys, key, selectable),
        )
    }

    fun selectAll(selectable: Collection<String>) = repository.setSelected(selectable.toSet())

    /** R2：滑动选择一次写回整段 key（拖选在 Adapter 里算好区间，这里只负责落状态） */
    fun setSelectedKeys(keys: Set<String>) = repository.setSelected(keys)

    fun clearSelection() = repository.clearSelection()

    /**
     * 批量隐藏 / 取消隐藏、置顶 / 取消置顶。
     * 传进来的 [cards] 是当前选中的卡片；执行"隐藏"还是"取消隐藏"由 UI 按 [FolderSelection.wantsHide] 决定。
     */
    fun setFoldersHidden(cards: List<FolderListItem.Card>, hidden: Boolean) {
        repository.setFoldersHidden(cards.map { it.volumeId to it.path }, hidden)
        repository.clearSelection()
    }

    fun setFoldersPinned(cards: List<FolderListItem.Card>, pinned: Boolean) {
        cards.forEach { ServiceLocator.sortPrefs.setPinned(it.key, pinned) }
        repository.reloadFromCache()
        repository.clearSelection()
    }

    // ---------------------------------------------------------- R1：批量删除

    /**
     * 删除选中的文件夹。同一个时刻只允许一轮：
     * 1. 立刻把目标记进 deletingKeys —— 卡片当场从列表消失（不等真正删完）；
     * 2. 逐个文件夹"收集清单 → 交给 DeleteEngine"，进度回写到 state；
     * 3. 删干净一个就删一个索引行，失败的把卡片放回列表并记下原因；
     * 4. 不论成败，最后做一次普通刷新把实际结果对齐。
     */
    fun deleteFolders(targets: List<FolderTarget>) {
        if (targets.isEmpty() || deleteJob?.isActive == true) return
        handedOffToSystem = false
        deleteJob = ServiceLocator.appScope.launch {
            val showVideos = ServiceLocator.viewPrefs.showVideos
            val (images, videos) = FolderSelection.deleteTotals(targets, showVideos)
            repository.markDeleting(targets.map { it.key }.toSet(), images + videos)

            var settled = 0
            try {
                for (target in targets) {
                    try {
                        val items = ServiceLocator.gridRepository
                            .collectFolderItems(target.volumeId, target.path)
                        val outcome = deleteEngine.delete(items, ServiceLocator.deletePrefs.mode) { done ->
                            repository.updateDeleteProgress(settled + done)
                        }
                        settled += items.size
                        when {
                            // 系统确认框要由 Activity 发起：本轮到此为止，这个和后面的文件夹都先回到列表
                            outcome.needsConfirm.isNotEmpty() -> {
                                handedOffToSystem = true
                                restoreRest(targets, targets.indexOf(target))
                                _systemConfirm.value = outcome.needsConfirm
                                return@launch
                            }
                            // 一项都没删掉才算失败；删了一部分的按实际结果刷新
                            outcome.failures.isNotEmpty() && outcome.removed.isEmpty() -> {
                                val failure = outcome.failures.first()
                                repository.onFolderDeleteFailed(
                                    FolderDeleteFailure(
                                        target.key, target.volumeId, target.path,
                                        failure.reason, failure.detail,
                                    ),
                                )
                            }
                            else -> repository.onFolderDeleted(target.volumeId, target.path)
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (t: Throwable) {
                        // 保险：任何一步抛异常都不能让 App 闪退，卡片放回列表并提示
                        Lg.e("R1 delete folder failed key=${target.key}", t)
                        repository.onFolderDeleteFailed(
                            FolderDeleteFailure(
                                target.key, target.volumeId, target.path,
                                DeleteFailureReason.UNKNOWN, t.message,
                            ),
                        )
                    }
                }
            } finally {
                repository.finishDelete()
            }
            Lg.i("R1 folders delete finished folders=${targets.size} items=$settled")
        }
    }

    fun consumeSystemConfirm(): List<DeleteItem>? {
        val items = _systemConfirm.value ?: return null
        _systemConfirm.value = null
        return items
    }

    /** UI 提示完（或点了重试）后调用 */
    fun clearDeleteFailures() = repository.clearDeleteFailures()

    /** 从 [from]（含）开始的文件夹都回到列表（不算失败，不提示） */
    private fun restoreRest(targets: List<FolderTarget>, from: Int) {
        repository.restoreFolders(targets.drop(from).map { it.key }.toSet())
    }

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
