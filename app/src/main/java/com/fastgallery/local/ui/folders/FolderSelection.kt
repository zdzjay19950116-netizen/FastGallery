package com.fastgallery.local.ui.folders

/**
 * 一个待删除的文件夹。只带删除要用的字段，不把整张卡片对象传进 ViewModel。
 * [imageCount] / [videoCount] 来自文件夹索引，只用于确认弹窗与进度条的总数（估值）。
 */
data class FolderTarget(
    val key: String,
    val volumeId: String,
    val path: String,
    val imageCount: Int,
    val videoCount: Int,
)

/**
 * 文件夹页多选的纯计算（R1）。不碰 Android 类，方便进 JVM 单测。
 * "全部照片"那张卡永远不可选：所有入口都以 [selectable] / `!allPhotos` 把它排除。
 */
internal object FolderSelection {

    /** 单击一张卡片：选中 / 取消选中。不可选的 key 原样返回 */
    fun toggle(selected: Set<String>, key: String, selectable: Collection<String>): Set<String> =
        when {
            key !in selectable -> selected
            key in selected -> selected - key
            else -> selected + key
        }

    /** 把选中的 key 还原成待删除目标，顺序跟随列表（而不是选中顺序） */
    fun targetsOf(selected: Set<String>, cards: List<FolderListItem.Card>): List<FolderTarget> =
        cards
            .filter { !it.allPhotos && it.key in selected }
            .map {
                FolderTarget(
                    key = it.key,
                    volumeId = it.volumeId,
                    path = it.path,
                    imageCount = it.count,
                    videoCount = it.videoCount,
                )
            }

    /** 所选里有未隐藏的就执行隐藏，全部已隐藏则执行取消隐藏（置顶同理） */
    fun wantsHide(cards: List<FolderListItem.Card>): Boolean = cards.any { !it.hidden }

    fun wantsPin(cards: List<FolderListItem.Card>): Boolean = cards.any { !it.pinned }

    /** 确认弹窗与进度条的总数：视频按"显示视频"开关算，与卡片上的计数口径一致 */
    fun deleteTotals(targets: List<FolderTarget>, showVideos: Boolean): Pair<Int, Int> {
        val images = targets.sumOf { it.imageCount }
        val videos = if (showVideos) targets.sumOf { it.videoCount } else 0
        return images to videos
    }
}
