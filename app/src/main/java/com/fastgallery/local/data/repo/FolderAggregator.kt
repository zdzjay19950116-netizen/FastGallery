package com.fastgallery.local.data.repo

import com.fastgallery.local.data.media.MediaEntry

/**
 * 文件夹聚合（§5.1），纯函数，方便 JVM 单测：
 * "查所有图片（P5 起含视频），按父目录分组，组内 ≥1 张就是有图文件夹"——不遍历文件系统。
 *
 * 视频单列计数：[FolderAgg.videoCount] 供"只有视频的目录是否显示"的开关判断，
 * 也供文件夹页显示"x 张 · y 视频"。封面只取图片；纯视频目录才用视频首帧。
 *
 * SD4：`aggregate` 从"每组 sortedWith 全排序再 filter 取 4 张"改成**单遍取 top4**。
 * 1500 个目录 × 平均 20 张时，旧实现是 1500 次 O(n log n) 排序 + 大量临时列表；
 * 新实现每个分组只维护 4 个槽，输入一遍就完。输出必须与旧实现逐字段一致
 * （`FolderAggregatorTop4Test` 用随机语料把两套实现对着跑）。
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
        val groups = LinkedHashMap<String, Group>(entries.size / 8 + 8)
        for (entry in entries) {
            groups.getOrPut(normalizePath(entry.folderPath)) { Group() }.accept(entry, coverCount)
        }
        return groups.map { (path, group) ->
            FolderAgg(
                path = path,
                imageCount = group.imageCount,
                latestModified = group.latestModified,
                coverRefs = group.coverRefs(),
                videoCount = group.videoCount,
            )
        }.sortedWith(
            compareByDescending<FolderAgg> { it.latestModified }.thenBy { it.path },
        )
    }

    /**
     * 一个分组的累加器：计数 + 两个 top4 槽（全部 / 仅图片）。
     * 槽里始终是"按 (modified desc, ref desc) 排好的前 coverCount 个"，插入一次即可。
     */
    private class Group {

        var imageCount = 0
            private set

        private var totalCount = 0

        var latestModified = Long.MIN_VALUE
            private set

        private val topAll = ArrayList<MediaEntry>(COVER_COUNT)
        private val topImages = ArrayList<MediaEntry>(COVER_COUNT)

        val videoCount: Int get() = totalCount - imageCount

        fun accept(entry: MediaEntry, limit: Int) {
            totalCount++
            if (entry.modified > latestModified) latestModified = entry.modified
            // 视频也要进 topAll：纯视频目录要用视频首帧当封面（旧实现的 coverSource 规则）
            insertTop(topAll, entry, limit)
            if (entry.isVideo) return
            imageCount++
            insertTop(topImages, entry, limit)
        }

        /** 图片有就只用图片封面；纯视频目录退回全部（和旧实现的 coverSource 规则一致） */
        fun coverRefs(): List<String> {
            val source = if (topImages.isNotEmpty()) topImages else topAll
            return source.map { it.ref }
        }

        private fun insertTop(list: MutableList<MediaEntry>, entry: MediaEntry, limit: Int) {
            if (limit <= 0) return
            var index = 0
            // 等于（同一秒同一 ref）时排在后面：与稳定排序"先出现的在前"一致
            while (index < list.size && NEWER_FIRST.compare(list[index], entry) <= 0) index++
            if (index >= limit) return
            list.add(index, entry)
            if (list.size > limit) list.removeAt(list.size - 1)
        }
    }

    /** 与旧实现 `compareByDescending { modified }.thenByDescending { ref }` 同一个比较器 */
    private val NEWER_FIRST: Comparator<MediaEntry> =
        compareByDescending<MediaEntry> { it.modified }.thenByDescending { it.ref }
}
