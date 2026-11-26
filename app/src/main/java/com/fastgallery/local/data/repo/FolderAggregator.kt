package com.fastgallery.local.data.repo

import com.fastgallery.local.data.media.MediaEntry

/**
 * 文件夹聚合（§5.1），纯函数，方便 JVM 单测：
 * "查所有图片（P5 起含视频），按父目录分组，组内 ≥1 张就是有图文件夹"——不遍历文件系统。
 *
 * 视频单列计数：[FolderAgg.videoCount] 供"只有视频的目录是否显示"的开关判断，
 * 也供文件夹页显示"x 张 · y 视频"。封面只取图片；纯视频目录才用视频首帧。
 */
object FolderAggregator {

    const val COVER_COUNT = 4

    data class FolderAgg(
        val path: String,
        val imageCount: Int,
        val latestModified: Long,
        val coverRefs: List<String>,
        val videoCount: Int = 0,
    )

    /** 目录路径规范化：反斜杠统一、去首尾斜杠；根目录用空串 */
    fun normalizePath(raw: String?): String {
        if (raw.isNullOrBlank()) return ""
        return raw.replace('\\', '/').trim().trim('/')
    }

    /** 展示名取最后一段；根目录返回空串，由 UI 换成"根目录" */
    fun displayNameFor(path: String): String = path.substringAfterLast('/')

    /** 组内按修改时间倒序；封面优先取最新 4 张图片，纯视频目录取最新 4 个视频 */
    fun aggregate(entries: List<MediaEntry>, coverCount: Int = COVER_COUNT): List<FolderAgg> {
        if (entries.isEmpty()) return emptyList()
        val groups = LinkedHashMap<String, MutableList<MediaEntry>>()
        for (entry in entries) {
            val key = normalizePath(entry.folderPath)
            groups.getOrPut(key) { ArrayList() }.add(entry)
        }
        return groups.map { (path, list) ->
            val ordered = list.sortedWith(
                compareByDescending<MediaEntry> { it.modified }.thenByDescending { it.ref },
            )
            val images = ordered.filter { !it.isVideo }
            val coverSource = if (images.isNotEmpty()) images else ordered
            FolderAgg(
                path = path,
                imageCount = images.size,
                latestModified = ordered.first().modified,
                coverRefs = coverSource.take(coverCount).map { it.ref },
                videoCount = list.size - images.size,
            )
        }.sortedWith(
            compareByDescending<FolderAgg> { it.latestModified }.thenBy { it.path },
        )
    }
}
