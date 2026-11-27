package com.fastgallery.local.data.media

import com.fastgallery.local.core.log.Lg
import com.fastgallery.local.core.perf.Perf
import com.fastgallery.local.data.db.DirIndexEntity
import com.fastgallery.local.data.db.MediaIndexEntity
import com.fastgallery.local.data.db.toMediaEntry
import com.fastgallery.local.image.FormatSniffer
import kotlinx.coroutines.yield
import java.io.File
import java.nio.file.Files

/** SD4：一次直扫的扫描口径。`FULL` 忽略索引里的复用信息，把每个文件重新 stat + 嗅探 */
enum class ScanMode { INCREMENTAL, FULL }

/**
 * SD4：扫描前一次性读出来的索引快照（`dir_index` + `media_index`）。
 *
 * 刻意做成普通数据类、由调用方从 Room 查好传进来：`DirectScanner` 因此仍然不依赖数据库，
 * 纯 JVM 单测（`DirectScannerTest`）不用起 Room。
 *
 * 三个视图指向同一批 `MediaIndexEntity` 对象（只多两个 HashMap），3 万行大约多占几 MB，
 * 扫完即随结果一起释放。
 */
data class ScanIndexSnapshot(
    /** key = 相对目录路径（根目录 = ""） */
    val dirs: Map<String, DirIndexEntity>,
    /** key = 相对目录路径 → 该目录下的文件行 */
    val mediaByFolder: Map<String, List<MediaIndexEntity>>,
    /** key = 文件绝对路径 */
    val rowsByPath: Map<String, MediaIndexEntity>,
) {

    val isEmpty: Boolean get() = dirs.isEmpty() && rowsByPath.isEmpty()

    /** 快速窗口命中时：整卷结果直接从索引还原，一次磁盘遍历都不做 */
    fun allEntries(): List<MediaEntry> {
        if (mediaByFolder.isEmpty()) return emptyList()
        val out = ArrayList<MediaEntry>(rowsByPath.size)
        mediaByFolder.values.forEach { rows -> rows.forEach { out.add(it.toMediaEntry()) } }
        return out
    }

    companion object {
        fun of(dirRows: List<DirIndexEntity>, mediaRows: List<MediaIndexEntity>): ScanIndexSnapshot {
            val dirs = HashMap<String, DirIndexEntity>(dirRows.size * 2)
            dirRows.forEach { dirs[it.path] = it }
            val rowsByPath = HashMap<String, MediaIndexEntity>(mediaRows.size * 2)
            val byFolder = HashMap<String, MutableList<MediaIndexEntity>>()
            mediaRows.forEach { row ->
                rowsByPath[row.path] = row
                byFolder.getOrPut(row.folderPath) { ArrayList(8) }.add(row)
            }
            return ScanIndexSnapshot(dirs, byFolder, rowsByPath)
        }
    }
}

/** SD4：快速窗口校验的结果。三样都空才算"卡上一点没动" */
data class FastVerify(
    val checked: Int,
    val changed: List<String>,
    val missing: List<String>,
) {
    val ok: Boolean get() = changed.isEmpty() && missing.isEmpty()
}

/** SD4：扫描中每 200ms 回吐一次进度。[entries] 是**活视图**，只在回调期间有效，不要持有 */
data class ScanTick(
    val dirs: Int,
    val files: Int,
    val skippedDirs: Int,
    val entries: List<MediaEntry>,
)

/** SD4：一次扫描的全部产物。索引写入由调用方在一个事务里完成（扫描器自己不碰数据库） */
data class ScanResult(
    val entries: List<MediaEntry>,
    val stats: DirectScanner.ScanStats,
    val dirUpserts: List<DirIndexEntity> = emptyList(),
    val mediaUpserts: List<MediaIndexEntity> = emptyList(),
    /** 本次重扫过的目录：落库时要先删这些目录的旧行、再插 [mediaUpserts] */
    val replacedFolders: List<String> = emptyList(),
    /** 本次没走到、盘上也不存在的目录：`dir_index` 与 `media_index` 的行都要删 */
    val removedFolders: List<String> = emptyList(),
    val aborted: Boolean = false,
)

/** SD3：单目录兜底扫描的产物（进目录时这个目录还没有索引行才用） */
data class FolderScanResult(
    val folderPath: String,
    val entries: List<MediaEntry> = emptyList(),
    val mediaUpserts: List<MediaIndexEntity> = emptyList(),
    /** 这个目录的指纹行；目录不存在 / 读不了时为 null */
    val dirUpsert: DirIndexEntity? = null,
    val aborted: Boolean = false,
)

/**
 * 可移动卷（TF / SD / OTG）的文件系统直扫（§5.5）。
 *
 * 为什么卡上不用 MediaStore：卡里的图多半是电脑拷进去的，系统常常根本没入库，
 * 而且系统不认 AVIF/WebP 的 MIME 时也不会入库。直扫一遍写进 Room，之后走缓存。
 *
 * 过滤规则（与任务卡一致）：
 * - 跳过 .nomedia 目录、Android/data、Android/obb、隐藏目录（"." 开头）、0 字节文件
 * - 扩展名初筛 + 魔数复核
 * - 递归深度上限 12，符号链接不跟随
 *
 * P5 起图片和视频一起扫（视频归 P5 的 §17.5）：扩展名初筛分两条白名单，魔数复核后按
 * [FormatSniffer.Kind.isVideo] 打标。卡上视频**不读时长**，避免每文件开一次解码器把扫卡拖慢。
 *
 * SD4 起是**目录级增量**（计划书 §4.4 第 1 条）：
 * 1. 目录指纹（`mtime + fileCount + dirCount`）与 `dir_index` 全等 → 整目录跳过：
 *    不 stat 文件、不嗅探，直接把库里这一目录的行吐回结果；
 * 2. 指纹变了才逐文件看 `size + modified`：没变就不 sniff，只复用库里的行；
 * 3. 收尾把"这次没走到、盘上也不存在"的目录整个删掉（未重扫目录的行一律保留）。
 *
 * 第 1 条不是"不 readdir"：子目录还是要走（否则它的子树会被当成已消失），
 * 省掉的是每个文件的两次 stat 与一次嗅探——这两项正是 SD1 基线 18.4s 里的 11.8s sniff + 5s stat。
 */
class DirectScanner(private val cardIo: CardIo = CardIo()) {

    /**
     * 一次直扫的分段耗时。只用于打点（`scan.stat` / `scan.walk` / `scan.sniff`），
     * 不参与任何业务判定；[Perf.enabled] 为 false 时全 0，调用方照旧忽略。
     */
    data class ScanStats(
        val totalMs: Long,
        val walkMs: Long,
        val sniffMs: Long,
        val dirs: Int,
        val files: Int,
        val sniffed: Int,
        /** SD4：整目录跳过的个数（指纹命中） */
        val skippedDirs: Int = 0,
        /** SD4：真正重扫过的目录数 */
        val rescannedDirs: Int = 0,
        /** SD4：按 size+modified 复用、没 sniff 的文件数 */
        val reusedFiles: Int = 0,
        /** SD4：readdir 失败的目录数（有失败就跳过收尾清理，别误删） */
        val failedDirs: Int = 0,
        val aborted: Boolean = false,
    ) {
        companion object {
            val EMPTY = ScanStats(0, 0, 0, 0, 0, 0)
        }
    }

    /**
     * 快速窗口里的"只 stat 目录"校验（计划书 §4.4 第 2 条）：
     * 1500 个目录各一次 `lastModified`，约 0.2 秒；全等就直接用索引出结果，不 readdir。
     *
     * 有任何一个目录 mtime 变了 / 不在了，调用方就退回 [scan] 走完整增量。
     */
    suspend fun verifyFast(
        volume: VolumeInfo,
        index: ScanIndexSnapshot,
        shouldStop: () -> Boolean = { false },
    ): FastVerify = verifyFast(volume, index.dirs, shouldStop)

    /**
     * SD3：只吃目录行的校验（快速窗口的常用形态）。
     *
     * SD4 交接 §5.6 / §7.2 说得很清楚：窗口命中时 `scan.total` 的 790 ms 几乎全是
     * `loadIndex()` 把 4 万行文件读进内存，而校验只用到 1536 行目录。这里把两条分开，
     * 命中路径只读目录（约 13 ms），**没命中才去读文件行**给增量扫描复用。
     */
    suspend fun verifyFast(
        volume: VolumeInfo,
        dirs: Map<String, DirIndexEntity>,
        shouldStop: () -> Boolean = { false },
    ): FastVerify = cardIo.with(CardIo.Kind.SCAN) {
        val root = File(volume.rootPath)
        if (!root.isDirectory) return@with FastVerify(0, emptyList(), listOf(""))
        val changed = ArrayList<String>(8)
        val missing = ArrayList<String>(8)
        var checked = 0
        for ((path, row) in dirs) {
            if (shouldStop()) break
            checked++
            val dir = if (path.isEmpty()) root else File(root, path)
            if (!dir.isDirectory) {
                missing.add(path)
                continue
            }
            if (dir.lastModified() / 1000L != row.mtime) changed.add(path)
        }
        FastVerify(checked, changed, missing)
    }

    /**
     * SD3：**只扫一个目录**（进目录时这个目录还没有索引行才用）。
     *
     * 计划书 §4.3 第 6 条的兜底：绝不为了一个目录去扫全卡。口径与 [scan] 的目录内层循环一致：
     * 隐藏项跳过、扩展名初筛 + 魔数复核、0 字节丢弃；同时算出与整盘扫描同口径的目录指纹
     * （`mtime / fileCount / dirCount`），这样下一次增量扫描对这个目录的判定不会失真。
     *
     * 不递归：网格页只显示本目录的文件，子目录是另外的卡片。
     */
    suspend fun scanFolder(
        volume: VolumeInfo,
        folderPath: String,
        shouldStop: () -> Boolean = { false },
    ): FolderScanResult = cardIo.with(CardIo.Kind.SCAN) {
        val root = File(volume.rootPath)
        val dir = if (folderPath.isEmpty()) root else File(root, folderPath)
        if (!dir.isDirectory || dir.isNoMediaDir()) {
            return@with FolderScanResult(folderPath)
        }
        val children = dir.listFiles() ?: return@with FolderScanResult(folderPath)
        if (shouldStop()) return@with FolderScanResult(folderPath, aborted = true)

        var fileCount = 0
        var dirCount = 0
        val entries = ArrayList<MediaEntry>(children.size)
        val rows = ArrayList<MediaIndexEntity>(children.size)
        for (child in children) {
            if (child.isDirectory) {
                dirCount++
                continue
            }
            fileCount++
            val name = child.name
            if (name.startsWith(".")) continue
            val namedImage = FormatSniffer.looksLikeImageByName(name)
            val namedVideo = !namedImage && FormatSniffer.looksLikeVideoByName(name)
            if (!namedImage && !namedVideo) continue
            val size = child.length()
            if (size <= 0L) continue
            val kind = FormatSniffer.sniff(child)
            if (kind == FormatSniffer.Kind.UNKNOWN) continue
            val modified = child.lastModified() / 1000L
            entries.add(
                MediaEntry(
                    volumeId = volume.id,
                    folderPath = folderPath,
                    ref = child.absolutePath,
                    modified = modified,
                    size = size,
                    mimeType = null,
                    isVideo = kind.isVideo,
                    durationMs = 0L,
                    path = child.absolutePath,
                    thumbUri = null,
                ),
            )
            rows.add(
                MediaIndexEntity(
                    volumeId = volume.id,
                    path = child.absolutePath,
                    name = name,
                    folderPath = folderPath,
                    modified = modified,
                    size = size,
                    isVideo = kind.isVideo,
                    durationMs = 0L,
                    mime = null,
                    thumbUri = null,
                ),
            )
        }
        Lg.i(
            "SD3 scanFolder volume=${volume.id} path=$folderPath files=${fileCount} " +
                "dirs=$dirCount media=${entries.size}",
        )
        FolderScanResult(
            folderPath = folderPath,
            entries = entries,
            mediaUpserts = rows,
            dirUpsert = DirIndexEntity(
                volumeId = volume.id,
                path = folderPath,
                mtime = dir.lastModified() / 1000L,
                fileCount = fileCount,
                dirCount = dirCount,
                scannedAt = System.currentTimeMillis(),
            ),
            aborted = shouldStop(),
        )
    }

    /**
     * 扫一张卡。[index] 为空 = 全新扫描（等价于 [ScanMode.FULL]）。
     *
     * 返回的 [ScanResult] 里带"要写回索引的差集"，由调用方落库；
     * `entries` 仍是整张卡的全量清单（含整目录跳过的那些），所以上层聚合/落库口径不变。
     */
    suspend fun scan(
        volume: VolumeInfo,
        mode: ScanMode = ScanMode.INCREMENTAL,
        index: ScanIndexSnapshot? = null,
        shouldStop: () -> Boolean = { false },
        /**
         * SD4：只扫这些目录（快速窗口里 [verifyFast] 报出来的"mtime 变了的目录"及其全部祖先）。
         *
         * 祖先链上的目录都真扫；不在链上的目录**整棵子树**直接从索引铺回来，连 readdir 都不做 ——
         * 这是"新增 100 张 ≤2 秒"（T3）唯一可行的做法：全盘 readdir 一遍本身就要 2–4 秒，
         * 靠"扫一遍再算差"永远达不到。**为什么按祖先链剪枝是安全的**：[verifyFast] 已经逐个
         * stat 过全盘目录（0.2 秒），子树里任何一个目录变了，它的祖先就会在链上，不可能被剪掉。
         *
         * null = 不剪枝，走完整遍历（超出 10 分钟窗口时的口径，靠 fileCount/dirCount 兜 mtime 精度）。
         */
        pruneTo: Set<String>? = null,
        onProgress: suspend (ScanTick) -> Unit = {},
    ): ScanResult = cardIo.with(CardIo.Kind.SCAN) {
        scanLocked(volume, mode, index, pruneTo, shouldStop, onProgress)
    }

    // ------------------------------------------------------------------ 真干活的部分

    private suspend fun scanLocked(
        volume: VolumeInfo,
        mode: ScanMode,
        index: ScanIndexSnapshot?,
        pruneTo: Set<String>?,
        shouldStop: () -> Boolean,
        onProgress: suspend (ScanTick) -> Unit,
    ): ScanResult {
        val root = File(volume.rootPath)
        if (!root.isDirectory) return ScanResult(emptyList(), ScanStats.EMPTY)
        if (root.isNoMediaDir()) return ScanResult(emptyList(), ScanStats.EMPTY)

        // SD4 实测**不要**把扫卡线程降到 THREAD_PRIORITY_BACKGROUND：Android 会把该优先级归进
        // 后台 cgroup（约 5% CPU），全盘扫描从 18 s 掉到"每 3 s 一个目录"（s1 实测 420 s 只走完 134 个
        // 目录）。占住 CPU 的不是扫卡本身，而是进程里的解码/发布，靠 CardIo 配额隔开就够。
        return walk(volume, root, mode, index, pruneTo, shouldStop, onProgress)
    }

    private suspend fun walk(
        volume: VolumeInfo,
        root: File,
        mode: ScanMode,
        index: ScanIndexSnapshot?,
        pruneTo: Set<String>?,
        shouldStop: () -> Boolean,
        onProgress: suspend (ScanTick) -> Unit,
    ): ScanResult {
        val timing = Perf.enabled
        val startedNanos = if (timing) System.nanoTime() else 0L
        var sniffNanos = 0L
        var dirs = 0
        var files = 0
        var sniffed = 0
        var skippedDirs = 0
        var rescannedDirs = 0
        var reusedFiles = 0
        var failedDirs = 0
        var aborted = false

        val oldDirs = index?.dirs ?: emptyMap()
        // FULL 模式连"文件能不能复用"都不认，保证周复核真的重新嗅一遍
        val oldRows = if (mode == ScanMode.FULL) emptyMap() else (index?.rowsByPath ?: emptyMap())
        val oldByFolder = if (mode == ScanMode.FULL) emptyMap() else (index?.mediaByFolder ?: emptyMap())

        val entries = ArrayList<MediaEntry>(1024)
        val dirUpserts = ArrayList<DirIndexEntity>(64)
        val mediaUpserts = ArrayList<MediaIndexEntity>(2048)
        val replacedFolders = ArrayList<String>(32)
        val visited = HashSet<String>(oldDirs.size + 64)
        val scannedAt = System.currentTimeMillis()
        var lastTickAt = System.currentTimeMillis()

        // stack 里放 (目录, 相对路径, 深度)
        val stack = ArrayDeque<Triple<File, String, Int>>()
        stack.addLast(Triple(root, "", 0))
        var processed = 0

        // 剪枝模式：预先铺一张"父 → 子目录"表，整棵子树一次从索引取回（O(n)，不用逐个前缀比较）
        val childrenByPath: Map<String, List<String>> = if (pruneTo != null) {
            val map = HashMap<String, MutableList<String>>(oldDirs.size * 2)
            oldDirs.keys.forEach { path ->
                if (path.isEmpty()) return@forEach
                map.getOrPut(path.substringBeforeLast('/', "")) { ArrayList(8) }.add(path)
            }
            map
        } else {
            emptyMap()
        }

        while (stack.isNotEmpty()) {
            if (shouldStop()) {
                aborted = true
                break
            }
            val (dir, relative, depth) = stack.removeLast()
            dirs++
            processed++
            // SD4：每 50 个目录让一次，别让一张大卡把 IO 线程吃满
            if (processed % YIELD_EVERY_DIRS == 0) yield()

            // SD4：不在"脏目录祖先链"上的子树整棵从索引铺回来 —— 不 readdir、不 stat、不 sniff
            if (pruneTo != null && oldDirs[relative] != null && relative !in pruneTo) {
                val expanded = expandSubtree(relative, childrenByPath, oldByFolder, visited, entries)
                skippedDirs += expanded
                dirs += expanded - 1
                continue
            }

            val children = dir.listFiles()
            if (children == null) {
                // 读不了（权限 / 拔卡 / IO 错）：这个目录与整棵子树的旧行原样保留，
                // 条目也按旧行吐回去，免得一次抖动把张数算少
                failedDirs++
                visited.add(relative)
                oldByFolder[relative]?.forEach { entries.add(it.toMediaEntry()) }
                if (relative.isNotEmpty()) {
                    val prefix = "$relative/"
                    oldDirs.keys.forEach { if (it.startsWith(prefix)) visited.add(it) }
                }
                continue
            }

            // 一遍 readdir 同时拿到两个计数（原始子项计数，含隐藏项；只用来做指纹比较）
            // SD4：`dir_index` 里已经有这个子目录的，不再重复探测 —— 上次扫过就说明它既不是隐藏项、
            //       也不是符号链接 / .nomedia / Android-data，`Files.isSymbolicLink` 那一趟 lstat 在
            //       1500 个子目录上要 1.2 秒，是增量扫描里最不该付的固定开销
            val isDir = BooleanArray(children.size)
            var fileCount = 0
            var dirCount = 0
            for (i in children.indices) {
                val child = children[i]
                val childRelative = if (relative.isEmpty()) child.name else "$relative/${child.name}"
                val isDirectoryEntry = oldDirs.containsKey(childRelative) || child.isDirectory
                isDir[i] = isDirectoryEntry
                if (isDirectoryEntry) dirCount++ else fileCount++
            }
            val mtime = dir.lastModified() / 1000L
            val known = oldDirs[relative]
            val unchanged = known != null && ScanDecision.dirUnchanged(
                ScanDecision.DirFingerprint(known.mtime, known.fileCount, known.dirCount),
                mtime,
                fileCount,
                dirCount,
            )
            visited.add(relative)

            // 子目录一律入栈 —— 跳过的目录也得继续往下走，否则子树会被收尾当成"已消失"
            for (i in children.indices) {
                if (!isDir[i]) continue
                val child = children[i]
                val name = child.name
                val childRelative = if (relative.isEmpty()) name else "$relative/$name"
                if (!oldDirs.containsKey(childRelative)) {
                    if (name.startsWith(".")) continue
                    if (isSymlink(child)) continue
                    if (isBlockedDir(relative, name)) continue
                    if (depth >= MAX_DEPTH) continue
                    if (child.isNoMediaDir()) continue
                }
                stack.addLast(Triple(child, childRelative, depth + 1))
            }

            if (unchanged) {
                skippedDirs++
                // 整目录跳过：不 stat 文件、不 sniff，直接把库里的行吐回去
                oldByFolder[relative]?.forEach { entries.add(it.toMediaEntry()) }
            } else {
                rescannedDirs++
                replacedFolders.add(relative)
                for (i in children.indices) {
                    if (isDir[i]) continue
                    val child = children[i]
                    val name = child.name
                    if (name.startsWith(".")) continue
                    val namedImage = FormatSniffer.looksLikeImageByName(name)
                    val namedVideo = !namedImage && FormatSniffer.looksLikeVideoByName(name)
                    if (!namedImage && !namedVideo) continue
                    val size = child.length()
                    if (size <= 0L) continue
                    files++
                    val modified = child.lastModified() / 1000L
                    val knownRow = oldRows[child.absolutePath]
                    if (knownRow != null &&
                        ScanDecision.fileReusable(knownRow.size, knownRow.modified, size, modified)
                    ) {
                        // size + modified 都没变：不用 sniff，沿用库里的类型/时长，只把目录路径对齐
                        reusedFiles++
                        entries.add(
                            MediaEntry(
                                volumeId = volume.id,
                                folderPath = relative,
                                ref = child.absolutePath,
                                modified = modified,
                                size = size,
                                mimeType = knownRow.mime,
                                isVideo = knownRow.isVideo,
                                durationMs = knownRow.durationMs,
                                path = child.absolutePath,
                                thumbUri = knownRow.thumbUri,
                            ),
                        )
                        mediaUpserts.add(knownRow.copy(folderPath = relative, name = name))
                    } else {
                        val kind = if (timing) {
                            val sniffStart = System.nanoTime()
                            val sniffedKind = FormatSniffer.sniff(child)
                            sniffNanos += System.nanoTime() - sniffStart
                            sniffed++
                            sniffedKind
                        } else {
                            sniffed++
                            FormatSniffer.sniff(child)
                        }
                        if (kind == FormatSniffer.Kind.UNKNOWN) continue
                        entries.add(
                            MediaEntry(
                                volumeId = volume.id,
                                folderPath = relative,
                                ref = child.absolutePath,
                                modified = modified,
                                size = size,
                                mimeType = null,
                                isVideo = kind.isVideo,
                                durationMs = 0L, // 卡上不读时长，见类注释
                                path = child.absolutePath,
                                thumbUri = null,
                            ),
                        )
                        mediaUpserts.add(
                            MediaIndexEntity(
                                volumeId = volume.id,
                                path = child.absolutePath,
                                name = name,
                                folderPath = relative,
                                modified = modified,
                                size = size,
                                isVideo = kind.isVideo,
                                durationMs = 0L,
                                mime = null,
                                thumbUri = null,
                            ),
                        )
                    }
                }
                dirUpserts.add(
                    DirIndexEntity(
                        volumeId = volume.id,
                        path = relative,
                        mtime = mtime,
                        fileCount = fileCount,
                        dirCount = dirCount,
                        scannedAt = scannedAt,
                    ),
                )
            }

            if (!aborted) {
                val now = System.currentTimeMillis()
                if (now - lastTickAt >= TICK_MS) {
                    lastTickAt = now
                    onProgress(ScanTick(dirs, files, skippedDirs, entries))
                }
            }
        }

        // 收尾：这次没走到的目录 = 盘上已不存在（或被挡）。有 readdir 失败就整段跳过，宁可留脏行
        val removedFolders = ArrayList<String>(8)
        if (!aborted && failedDirs == 0) {
            for (path in oldDirs.keys) {
                if (path !in visited) removedFolders.add(path)
            }
        }

        val videos = entries.count { it.isVideo }
        Lg.i(
            "P2Perf directScan volume=${volume.id} images=${entries.size - videos} " +
                "videos=$videos root=${volume.rootPath} skippedDirs=$skippedDirs " +
                "rescanned=$rescannedDirs reusedFiles=$reusedFiles sniffed=$sniffed failed=$failedDirs",
        )

        val stats = if (timing) {
            val totalMs = (System.nanoTime() - startedNanos) / 1_000_000L
            val sniffMs = sniffNanos / 1_000_000L
            // walk = 遍历 + readdir + stat 的总时间（嗅探已单独计时，从总时间里扣掉）
            val walkMs = (totalMs - sniffMs).coerceAtLeast(0L)
            ScanStats(
                totalMs = totalMs,
                walkMs = walkMs,
                sniffMs = sniffMs,
                dirs = dirs,
                files = files,
                sniffed = sniffed,
                skippedDirs = skippedDirs,
                rescannedDirs = rescannedDirs,
                reusedFiles = reusedFiles,
                failedDirs = failedDirs,
                aborted = aborted,
            ).also { stat ->
                Perf.mark(
                    "scan.stat",
                    "volume" to volume.id,
                    "ms" to stat.totalMs,
                    "walkMs" to stat.walkMs,
                    "sniffMs" to stat.sniffMs,
                    "dirs" to dirs,
                    "files" to files,
                    "sniffed" to sniffed,
                    "skippedDirs" to skippedDirs,
                    "rescanned" to rescannedDirs,
                    "reused" to reusedFiles,
                    "failed" to failedDirs,
                    "full" to (mode == ScanMode.FULL),
                )
            }
        } else {
            ScanStats.EMPTY
        }

        return ScanResult(
            entries = entries,
            stats = stats,
            dirUpserts = dirUpserts,
            mediaUpserts = mediaUpserts,
            replacedFolders = replacedFolders,
            removedFolders = removedFolders,
            aborted = aborted,
        )
    }

    /**
     * SD4：把一整棵"判定为没变"的子树从索引铺回结果，返回涉及的目录数（含 [start] 自己）。
     * 只读索引，不碰磁盘。
     */
    private fun expandSubtree(
        start: String,
        childrenByPath: Map<String, List<String>>,
        mediaByFolder: Map<String, List<MediaIndexEntity>>,
        visited: MutableSet<String>,
        entries: MutableList<MediaEntry>,
    ): Int {
        var count = 0
        val queue = ArrayDeque<String>()
        queue.addLast(start)
        visited.add(start)
        while (queue.isNotEmpty()) {
            val path = queue.removeFirst()
            count++
            mediaByFolder[path]?.forEach { entries.add(it.toMediaEntry()) }
            childrenByPath[path]?.forEach { child ->
                if (visited.add(child)) queue.addLast(child)
            }
        }
        return count
    }

    private fun File.isNoMediaDir(): Boolean = File(this, NOMEDIA).exists()

    private fun isSymlink(file: File): Boolean =
        runCatching { Files.isSymbolicLink(file.toPath()) }.getOrDefault(false)

    /** 只在 Android 下面挡 data / obb 两棵树；Android/media 里可能有聊天软件存的图，不挡 */
    private fun isBlockedDir(parentRelative: String, name: String): Boolean {
        val relative = if (parentRelative.isEmpty()) name else "$parentRelative/$name"
        val lower = relative.lowercase()
        return lower == "android/data" || lower.startsWith("android/data/") ||
            lower == "android/obb" || lower.startsWith("android/obb/")
    }

    companion object {
        const val MAX_DEPTH = 12
        private const val NOMEDIA = ".nomedia"

        /** SD4：进度回吐的节流窗口（计划书 §4.4 第 3 条） */
        private const val TICK_MS = 200L

        /** SD4：每处理这么多个目录让出一次时间片 */
        private const val YIELD_EVERY_DIRS = 50
    }
}
