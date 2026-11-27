package com.fastgallery.local.data.media

/**
 * SD2：卡卷"双源合并"——快源（MediaStore）与慢源（DirectScanner）按小写全路径去重。
 *
 * 规则（`docs/plan/极速图库-SD卡性能优化计划书.md` §4.2）：
 * - 同一文件两边都有：**MediaStore 行优先**（它带 `thumbUri` 与视频 `durationMs`，SD5 要用）；
 * - 只有直扫有（卡上没入库的文件）：保留直扫行；
 * - 只有 MediaStore 有：保留（直扫被 `.nomedia`/权限/Rom 差异漏掉的行靠它补）；
 * - 键统一用"小写绝对路径"：`DATA` 大小写在不同 ROM 上会漂（`/storage/8348-141F` vs `/Storage/...`）。
 *
 * 抽成纯函数：一个 Unit 5 写法就能测，不需要插卡。
 */
object EntryMerger {

    /** 去重键：优先绝对路径（`path`），直扫行只有 `ref`（也是绝对路径）就用它 */
    fun key(entry: MediaEntry): String = (entry.path ?: entry.ref).trim().lowercase()

    fun merge(quick: List<MediaEntry>, direct: List<MediaEntry>): List<MediaEntry> {
        // 纯直扫（卡上没入库 / 快源没数据）时原样返回，不做无意义的复制
        if (quick.isEmpty()) return direct
        val out = LinkedHashMap<String, MediaEntry>(quick.size + direct.size)
        for (entry in quick) out[key(entry)] = entry
        for (entry in direct) {
            val key = key(entry)
            if (out.containsKey(key)) continue
            // 直扫行补一个 path（后面进索引、当封面 ref 都用得上），已经带了就原样留
            out[key] = if (entry.path == null) entry.copy(path = entry.ref) else entry
        }
        return out.values.toList()
    }
}
