# 狐图快看 FastGallery · SD 卡读取与缩略图性能优化计划书（SD1–SD7）

> **怎么用这份文档**：整份丢给 AI，但**一次会话只做一轮（SD1 → SD7）**，开头写明"本轮只做 SDx"。
> 每轮 AI 必须先输出"新建/修改文件清单 + 每条一句话"，等你说"可以"再动代码；做完构建通过、真机自测、更新 `docs/progress.md` 并写交接单，然后**明确停下**。
> 禁止一轮里顺手做下一轮的事——这七轮有严格先后依赖。

> **基线**：工程 `F:\AndroidDev\projects\FastGallery`，当前 `0.11.0-r4` / versionCode 13 / tag `r4-polish`。
> **测试机**：Lenovo TB128FU，Android 13（SDK 33），SD 卡 `public:179,1` → `/storage/8348-141F`，单测 53 例全绿。
> **不在范围**：包体压缩、P7 遗留的真机矩阵、新功能、依赖升级、UI 改版。

---

## 0. 先说结论

"读卡慢"不是一处代码慢，是**三条读路径同时抢同一张卡**，而且每次都要重新扫、重新解：

1. **每次冷启动都全卡重扫**。`lastRefreshAt` 只在内存里，进程一死就归零，`refreshAll()` 无条件跑一遍 `DirectScanner`；`GridRepository` 里卡扫描结果只有 60 秒 TTL，超时后**进任意一个文件夹都会在关键路径上再扫一次全卡**（`GridRepository.kt:200-209`）。用户看到的"点进文件夹要等很久"，前半段其实根本没在解码缩略图，是在扫盘。
2. **文件夹页封面是 6000 次全图解码**。1500 个目录 × 4 张封面 = 6000 次"读整个文件 + 全图解码"，而且 `CoverLoader` **只有内存 LRU、没有落盘、没有任何并发上限**（`CoverLoader.kt:40-47`、`FoldersAdapter.kt:199-206`）。一次滑动就能把几百个解码任务同时压到卡上，扫描和缩略图全被拖死。
3. **缩略图每次都从卡上整文件解**。卡卷解码并发固定 2，L2 只有 300MB；3 万张图按列宽各存一份根本放不下，回看等于冷启动。且没有"先用内嵌缩略图顶上"的快路径（`ThumbnailLoader.kt:112-170`）。

**只修其中一条都不会明显变快**：只做索引，封面依旧把 IO 打满；只做封面缓存，进目录还是要扫全卡。所以顺序是 **先量（SD1）→ 先让目录秒出（SD2）→ 让进目录零扫描（SD3）→ 让重扫变秒级（SD4）→ 最后才是缩略图与封面（SD5、SD6）**。

---

## 1. 现状：实测 + 代码热点

### 1.1 环境与已知事实

| 项 | 值 |
|---|---|
| 设备 | Lenovo TB128FU，Android 13 / SDK 33，卡 `8348-141F`，全盘访问已允许、`READ_MEDIA_IMAGES/VIDEO` 已授予 |
| 装机版本 | `0.11.0-r4`（release 签名，versionCode 13） |
| 用户真实库 | 1500+ 个目录，目录内大量图片/视频（本轮按此规模设计） |
| 日志现状 | `Lg.i` 只在 `BuildConfig.DEBUG` 打，**release 包看不到任何 P2Perf/P3Perf 打点** → SD1 必须先解决 |

### 1.2 探针实测（本轮已做，可复现）

在空卡上造 `100 个目录 × 10 张 2.8KB jpg = 1001 个文件`，实测（含 `adb shell` 约 65ms 启动开销）：

| 操作 | 1001 文件耗时 | 折算 |
|---|---|---|
| readdir + `isDirectory` 判定 | 180ms | ≈0.115ms/文件 |
| 追加读 `mtime` + `size` 两个 stat | 188ms | +可以忽略 |
| 单文件 `open` + 读 64 字节（进程内） | 约 1–2ms | 这是 `FormatSniffer.sniff` 的真实单价 |
| 10 次 `dd`（含 fork/exec 5.4ms/次） | 173ms | 用来拆出进程开销 |

**外推 3 万文件 / 1500 目录**：stat 约 3.5s，readdir 约 2s，**嗅探 30–60s**，加上目录级 `.nomedia` 探测与符号链接判定，**首次全扫落在 40–90 秒**。这还没算封面与缩略图解码同时抢卡。

> 注意：探针用的是 2.8KB 小图，只能证明"每条文件的开销"，不能代替大图解码成本。大图成本见 §1.4。

### 1.3 热点清单（改之前先认这些）

| # | 位置 | 现状 | 为什么慢 |
|---|---|---|---|
| H1 | `GridRepository.kt:200-209` `cardItems()` | 卡扫描结果 60s TTL，过期就在 `folderSource()` 里同步全卡扫 | 进目录的**关键路径**上有一次全卡扫，UI 只能转圈 |
| H2 | `FolderRepository.kt:251-286` `refreshAll()` | `lastRefreshAt` 只在内存；每次冷启动全量扫所有卷；**所有卷扫完才 publish** | 进程一死就重扫；扫描期间界面无进度、无中间结果 |
| H3 | `DirectScanner.kt:39-57` | 每文件 `length()` + `lastModified()` + `isSymlink`/`.nomedia` + `RandomAccessFile` 读 64B | 每文件 3–4 次系统调用 + 1 次打开，FUSE 卡上单价 1–2ms |
| H4 | `FolderAggregator.kt:41-53` | 每个分组 `sortedWith` 全排序 + `filter` 取 4 张 | O(n log n) 与大量临时对象；其实只要 top4 |
| H5 | `FolderRepository.kt:288-297` + `FoldersUiState` | 无扫描进度，`loading` 永远 false | 用户看到的是"空/旧"，不是"正在扫" |
| H6 | `CoverLoader.kt:40-47` | 只有内存 LRU（24MB 上限），无落盘 | 冷启动 6000 次解码；滚回去又解一遍 |
| H7 | `FoldersAdapter.kt:199-206` | 每次 bind 直接 `scope.launch { coverLoader.load() }`，`load()` 内部 `withContext(Dispatchers.IO)` | **并发无上限**：快速滑动时几百个 4 图解码任务同时压卡 |
| H8 | `ThumbnailLoader.kt:130-134` | 卡卷固定 2 并发，每次 `ImageDecoder`/`BitmapFactory` 解整文件 | 单张 12MP JPEG 要读 3–5MB；首屏 35 格 ≈ 105–175MB 读 |
| H9 | `ThumbnailLoader.kt` L2 | 300MB、键含 `w×h`、无 pin | 3 万张 × 2 档尺寸远超容量，回看即冷 |
| H10 | `MediaStoreSource.kt:24-38` | 只服务主卷；`VolumeInfo.mediaStoreName` 是**大写 uuid**，不能直接拼卡卷 URI | 卡上明明有系统索引却没用；大写 uuid 拼 URI 会 IllegalArgumentException |

### 1.4 大图成本的量级（按 12MP JPEG / 3.5MB 估）

| 场景 | 次数 | 读取量 | 40MB/s 卡上理论耗时 |
|---|---|---|---|
| 文件夹页 1500 张卡的四宫格封面 | 6000 | ≈21GB | **≈525s** |
| 网格首屏铺满（5 列 × 7 行） | 35 | ≈120MB | ≈3s |
| 翻 30 屏（≈1050 格，L2 空） | 1050 | ≈3.7GB | ≈92s |

所以"文件夹页慢"的体感主要来自**封面**，"进目录慢"来自**扫盘 + 首屏解码**叠加。EXIF 内嵌缩略图通常只有 20–60KB，封面走它能把这 21GB 压到 240MB 量级（数量级收益，见 SD5/SD6）。

---

## 2. 目标（每轮都往这张表上填数）

| 编号 | 场景 | 现状（待 SD1 实测填） | 目标 | 采集点 |
|---|---|---|---|---|
| T1 | 首次全卡扫描（1500 目录 / 3 万文件） | 预计 40–90s | **≤20s**，且 3s 内先出部分目录 | `Perf` `scan.total` |
| T2 | 二次冷启动（索引已建） | 同上（会重扫） | **≤3s 出全部目录**，扫描不阻塞首屏 | `folders.firstScreen` |
| T3 | 增量扫描（新增 100 张） | 同 T1 | **≤2s** | `scan.total` |
| T4 | 进目录首屏条目（1 万张目录） | 数秒–数十秒 | **≤300ms** | `grid.firstPage` |
| T5 | 首屏缩略图铺满（L2 空） | 数秒 | **≤1.0s**；L2 命中 **≤150ms** | `thumb.firstOnScreen` |
| T6 | 1500 目录连续滑动 | 封面常缺、掉帧明显 | 封面首帧 **≤100ms**、停滚 300ms 补齐、掉帧 **≤1%** | `cover.firstCard` + gfxinfo |
| T7 | 内存 | — | **PSS ≤200MB** | `dumpsys meminfo` |
| T8 | "全部照片"首屏（内置 + 卡） | 数秒 | **≤1s** | `grid.firstPage` |

红线（沿用 R3–R6）：掉帧一经测量**不许比 0.00% / p99 10ms 更差**（同手势 A/B）；单测每轮必须全绿；不出 INTERNET 权限。

---

## 3. 总体方案

### 3.1 结构变化

```
改前（三条路各走各的，都直接打 SD 卡）
  FolderRepository ─ DirectScanner（全卡扫，每次都扫）
  GridRepository   ─ DirectScanner（TTL 过期再全卡扫）+ 全表 filter
  ThumbnailLoader  ─ ImageDecoder 整文件（2 并发）
  CoverLoader      ─ 4 张全图解码（并发无上限）

改后（一次扫描沉淀成索引，读卡统一走配额）
  CardMediaStore ──（快源，200-500ms）──┐
  DirectScanner ──（慢源，只扫目录）────┴─→ media_index / dir_index（Room）
                                            │
              FolderRepository ← 渐进 publish（带进度）
              GridRepository   ← CardIndexPageSource（keyset 分页，零扫描）
              ThumbnailLoader  ← ThumbSource（系统缩略 → EXIF 内嵌 → 整文件）
              CoverLoader      ← 磁盘缓存 + CardIo 配额 + 滚动门控
```

**SD7 收口时按实现后的真实状态回填（和上面这张图的差异都在这里，别按图去看代码）**

```
卡卷数据源（SD2 的"快源"降级，SD3 换权威）
  MediaStoreSource ──（卡卷行在本机 ZUI MediaProvider 上时有时无）──┐
  DirectScanner    ──（目录级增量：FULL / INCREMENTAL / pruneTo / scanFolder）──┴─→ dir_index + media_index（Room v5）
        ↑ 不碰数据库（SD4 改的），指纹判定在 ScanDecision，落库走 FolderRepository.persistScanIndex 单事务
                                         │
   FolderRepository ── 渐进 publish（scanProgress 进度条）+ verifyFast 10 分钟快速窗口 + 整卷跳过
   GridRepository   ── CardIndexPageSource（keyset：`(modified DESC, path DESC)`，一次磁盘遍历都不做）
                        · 进目录：pageByFolder   · 全部照片：pageByVolume（新增 idx_media_time）
   ThumbnailLoader  ── ThumbSource：① thumbUri → ② EXIF 内嵌 → ③ ImageDecoder → ④ BitmapFactory
                        · 两段式：phase1(SMALL/160px) 先铺格 → 停手 150ms 后 phase2(EXACT/列宽) 替换
                        · L2 512MB + thumbs_small 30MB，pinned 保留集；线程道 primary4/removable2/small2/exact1/prefetch1
   CoverLoader      ── 三层：L1 24MB LruCache + L2 `cacheDir/covers` 150MB + 解码走 ThumbSource（封面关 ④）
                        · 卡 2 / 内置 4，从 CardIo 取 COVER 牌；滚动中不发解码，IDLE+120ms 两波批量
```

> 与计划的偏差（已写入 `docs/reports/SD2/3/4/5/6-交接.md`）：①卡卷 MediaStore 只当"可选快源"，`media_index` 才是权威；
> ②SD4 与 SD3 顺序对调（先做增量与表，再做键集分页），DB 因此直接到 v5；③`DirectScanner` 不再 `THREAD_PRIORITY_BACKGROUND`（Android 把它压进后台 cgroup，全盘扫描从 18s 掉到"3s 一个目录"）。

### 3.2 四个新部件（按轮次落地）

| 部件 | 轮次 | 职责 | 落地状态 |
|---|---|---|---|
| `core/perf/Perf.kt` | SD1 | 统一打点，`Log.isLoggable` 门控，**release 包也能测** | ✅ 已落地（`setprop log.tag.FastGalleryPerf INFO` 后 force-stop 重开才生效） |
| `VolumeInfo.mediaStoreVolumeName` + 卡卷 MediaStore 查询 | SD2 | 卡上"秒出目录"的快源 | ⚠️ 降级保留：卡卷行在本机 ZUI MediaProvider 上时有时无，只当可选快源，不当权威 |
| `data/db/MediaIndexEntity` + `dir_index` + `CardIndexPageSource` | SD3/SD4 | 文件级索引，进目录零扫描 | ✅ 已落地（DB v5：`idx_media_folder` + `idx_media_time`） |
| `CardIo`（统一 IO 配额）+ `ThumbSource`（快路径解码） | SD4 / SD5 | 三条读路径不再抢卡 | ✅ 已落地（`scan1/thumb2/cover2/prefetch1` + 外部总闸 4，`CardIo.peak` 实测 ≤2） |
| `CoverLoader` 三层 + 滚动门控 | SD6 | 封面不抢卡、冷启动秒出 | ✅ 已落地（L1 24MB / L2 150MB / 卡 2 内置 4 / `IDLE+120ms`） |

### 3.3 关键取舍（想清楚再动手）

| 决策 | 选它 | 不选另一个的理由 |
|---|---|---|
| 卡卷也查 MediaStore | ✅ 快，且带 DURATION | 直扫永远更慢；"卡上没入库"只对**部分**文件成立，直扫留作兜底 |
| 建 `media_index` 文件级索引 | ✅ 进目录 = 一条 SQL | 继续"全卡扫 + 内存分页"= 每次进目录 40s 起 |
| ref 仍是文件绝对路径 | ✅ 删除/FileProvider/查看器零改动 | 若改成 content://，删除链路、FileProvider、回收站全要重验，风险过高 |
| 缩略图优先 EXIF 内嵌缩略图 | ✅ 读 20–60KB 而不是 3.5MB | 直接整文件解 = 每次翻页都在读原始大图 |
| 封面落盘到内置存储 | ✅ 冷启动也就几十 MB | 写 SD 卡（随机写几 MB/s）会把浏览拖垮 |
| 不做卡上 `.thumbnails` 目录 | ✅ 兼容性差、易被清理 | 各 ROM 行为不一，收益不稳定 |
| 不引 WorkManager / Glide / Coil 重写 | ✅ 现有自建管线已经够 | 依赖升级会连带 R8/ABI 与 9 格式回归，本轮不需要 |

---

## 4. 分轮计划

每轮的固定口令（写进每次会话开头）：

```
【项目】狐图快看 FastGallery，F:\AndroidDev\projects\FastGallery
【本轮范围】只做 SD{n}，见 docs/plan/极速图库-SD卡性能优化计划书.md §4.n
【第一步】先读该节 + 列"新建/修改文件清单（每条一句话）"，等我回复"可以"再动代码
【收尾】构建通过 → 单测全绿 → 真机按验收表自测 → 更新 docs/progress.md → 写 docs/reports/SD{n}交接.md → 说"本轮结束，停止"
【红线】不升级依赖、不加 INTERNET 权限、不在主线程做 IO、不顺手优化本轮没写的文件
```

---

### SD1 · 度量与基线（不改任何行为）

**目标**：让后面的每一轮都有数字可比对。本轮**不改任何业务逻辑**，只加埋点、建语料、采基线。

**任务**

1. 新增 `core/perf/Perf.kt`：

```kotlin
object Perf {
    private const val TAG = "FastGalleryPerf"

    // release 包也能打开：adb shell setprop log.tag.FastGalleryPerf INFO
    val enabled: Boolean get() = BuildConfig.DEBUG || Log.isLoggable(TAG, Log.INFO)

    inline fun <T> span(name: String, block: () -> T): T {
        if (!enabled) return block()
        val t0 = SystemClock.elapsedRealtime()
        try { return block() } finally { Log.i(TAG, "$name ms=${SystemClock.elapsedRealtime() - t0}") }
    }

    fun mark(name: String, vararg kv: Pair<String, Any?>) {
        if (!enabled) return
        Log.i(TAG, buildString { append(name); kv.forEach { append(" ").append(it.first).append('=').append(it.second) } })
    }
}
```

2. 埋点**只加这 12 个**，不要铺开：

| 位置 | 打点名 | 内容 |
|---|---|---|
| `FolderRepository.refreshVolumeInternal` | `scan.total` / `scan.walk` / `scan.sniff` / `scan.aggregate` / `scan.persist` | 各阶段 ms、目录数、文件数 |
| `DirectScanner.scan` | `scan.stat`（新增分段） | 统计阶段耗时与嗅探文件数 |
| `FolderRepository.publish` | `folders.publish` | fromCache、文件夹数、总张数 |
| `GridRepository.cardItems` | `grid.cardScan` | 是否命中 TTL、耗时、条数 |
| `GridViewModel` | `grid.firstPage`（已有 `P3Perf`，改名统一） | ms + items |
| `ThumbnailLoader.decodeAndCache` | `thumb.decode` / `thumb.l2hit` | >20ms 才记；命中计数器 |
| `ThumbnailLoader` | `thumb.peak` | in-flight 峰值（AtomicInteger） |
| `CoverLoader.compose` | `cover.decode` / `cover.compose` | 单图 ms、合成 ms、累计次数 |
| `FoldersAdapter` | `cover.requests` | 一次滑动发起的封面请求数 |
| `FoldersActivity` | `folders.firstScreen` | 首帧完成 ms |

3. 打点代码必须在 `Perf.enabled == false` 时**零成本**（先判 `if (!Perf.enabled) return`，不要拼字符串）。

4. 建测试语料（脚本见 §6），先做"缩小版 1500×8"，时间不够再补到 1500×20。

5. 采样并填满 §2 表格：**每场景 3 次，取中位数**。至少覆盖 8 个场景：首扫、二次冷启动、进 1 万张目录（首次/二次）、1500 目录滚动、全部照片首屏、下拉刷新、插拔卡后。

6. 出临时包便于测：`versionCode 14` / `versionName 0.11.1-sd1perf`；记录 `cover.decode` 累计次数（用来验证 §1.4 的 6000 次假设）。

**不许做**：不改扫描算法、不改缩略图、不改封面并发、不改 UI 布局。

**验收**：`docs/reports/SD1-基线.md` 有完整 8×3 数据表；滚动 1500 目录后 `cover.decode` 次数 ≥5000（印证封面是重头）；单测 53 例仍全绿。

**交接**：基线表 + 语料位置 + 采集命令 + 当前包 SHA-256。

---

### SD2 · 卡卷快源：先出目录，再后台补齐

**目标**：插卡/冷启动后 **3 秒内**看到目录列表（哪怕还在后台补），彻底消掉"空着转圈一分钟"。

**任务**

1. `VolumeInfo` 增字段 `mediaStoreVolumeName`；`VolumeEnumerator` 用 **`StorageVolume.getMediaStoreVolumeName()`**（API 29+，返回 `external_primary` 或 `1a2b-3cd4` 这类小写名），取不到再退 `uuid.lowercase()`。
   > 现有 `mediaStoreName`（大写 uuid）**不能**拼卡卷 URI，`MediaStore.Images.Media.getContentUri()` 对未知卷名会抛 `IllegalArgumentException` 或返回空表。
2. `MediaStoreSource.query()` 扩到卡卷，projection 增加 `MediaStore.MediaColumns.DATA`（取绝对路径）与视频 `DURATION`；`MediaEntry` 增加 `path: String?`、`thumbUri: String?`。
3. `FolderRepository.scanVolume(removable)` 改成**两段式**：
   - 段 1（快）：卡卷 MediaStore 查图片 + 视频 → 过滤 `size > 0` → `aggregate` → **立刻 publish 一次**（`fromCache = true`，UI 先有内容）。
   - 段 2（慢，后台）：`DirectScanner.scan` → 与段 1 按**小写全路径**合并去重（MediaStore 行优先，保留其 `thumbUri` / `durationMs`）→ `aggregate` → `persistFolders` → publish。
4. 段 1 若返回 0 行（未入库 / 仅部分授权），**不要 publish 空态**，静默等段 2；段 2 也空才按现有空态处理。
5. `GridRepository.folderSource()` 卡分支暂时**继续用现有扫描结果**（SD3 才换索引），但 `MediaStore` 已有行时优先用其 `thumbUri`（供 SD5 使用）。
6. `DeleteEngine` / `Viewer` / `FileProvider` 一行不改：卡上 `ref` 仍是绝对路径。

**不许做**：不改分页、不改缩略图解码、不改封面、不动删除链路。

**验收**

- 清 App 数据 + 插卡后首屏目录 ≤3s（1500 目录），后台补齐期间可正常滚动、无 ANR。
- 抽 10 个目录核对张数：App 显示 = `find <dir> -type f` 计数（含视频）。
- 双源去重：日志里合并后条数 = 直扫条数，不得出现重复卡片或重复格子。
- 内置卷行为与 R4 完全一致（9 类格式 + 删除 + 回收站回归）。

**交接**：卡卷 MediaStore 实测行数/覆盖率（占直扫的比例）、首屏 ms、合并去重规则、已知缺失（未入库文件只能靠直扫）。

---

### SD3 · 文件级索引 `media_index`：进目录零扫描

**目标**：进任何目录都只查库，**≤300ms 出首屏**；"全部照片"也不再触发全卡扫。

**任务**

1. Room v4（新增两表，`folder_index` 一字不动，保住冷启动缓存）：

```sql
CREATE TABLE media_index (
  volumeId   TEXT NOT NULL,
  ref        TEXT NOT NULL,          -- 卡上=绝对路径
  folderPath TEXT NOT NULL,          -- 规范化相对路径，根目录=""
  name       TEXT NOT NULL,
  modified   INTEGER NOT NULL,       -- 秒
  size       INTEGER NOT NULL,
  isVideo    INTEGER NOT NULL,
  durationMs INTEGER NOT NULL,
  thumbUri   TEXT,                   -- 卡卷 MediaStore content URI，可空
  PRIMARY KEY(volumeId, ref));
CREATE INDEX idx_media_folder ON media_index(volumeId, folderPath, modified DESC, ref DESC);

CREATE TABLE dir_index (
  volumeId   TEXT NOT NULL,
  path       TEXT NOT NULL,          -- 相对路径，根=""
  mtime      INTEGER NOT NULL,
  fileCount  INTEGER NOT NULL,
  dirCount   INTEGER NOT NULL,
  scannedAt  INTEGER NOT NULL,
  PRIMARY KEY(volumeId, path));
```

2. `MIGRATION_3_4` 手写建表 + 建索引（沿用 `MIGRATION_1_2` 的写法），并在仪器测试里验一次 `3 → 4` 升级后首屏不慢、`folder_index` 行数不变。
3. `MediaIndexDao`：`pageByFolder`（keyset）、`refsByFolder`、`countByFolder`、`upsert(list)`、`deleteRefs(list)`、`deleteFolder`、`deleteVolume`、`allByVolume`（"全部照片"用）。
4. `CardIndexPageSource` 实现 `MediaPageSource`，SQL 必须与 `MediaOrder` 严格一致：

```sql
SELECT ref, name, modified, size, isVideo, durationMs, thumbUri FROM media_index
WHERE volumeId = :volumeId AND folderPath = :folderPath
  AND (:afterModified IS NULL
       OR modified < :afterModified
       OR (modified = :afterModified AND ref < :afterRef))
ORDER BY modified DESC, ref DESC
LIMIT :limit
```

（`sortId` 固定 0，`ref` 兜底——和 `MediaOrder.compare` 的三元组完全对齐。）
5. `GridRepository.folderSource()` 卡分支 → `CardIndexPageSource`；`allPhotosSource()` 卡分支 → 索引表 keyset 合并，**不再调 `DirectScanner`**。
6. 索引为空时（全新目录 / 刚插卡）的兜底：新增 `DirectScanner.scanFolder(volume, folderPath)` **只扫这一个目录**，写库后再查；**禁止**退化成全卡扫。
7. 扫描写入：`persistMediaIndex` 按 1000 行一批、单事务；只 diff `ref + size + modified` 变化行。
8. 删除链路接上：删图/删目录成功后同步删 `media_index` 行（`DeleteEngine` 回调或 `FolderRepository.onFolderDeleted` 里加一步），别等下次全扫。
9. `MediaItem` 增加 `thumbUri: String? = null`（默认 null，其他构造点零改动）。

**不许做**：不改 UI、不改缩略图策略、不动 `folder_index` 主键、不做"索引算命"（如按目录预生成缩略图）。

**验收**

- 1 万张目录首屏 ≤300ms；杀进程后重进 ≤300ms；"全部照片"（内置 1.5 万 + 卡 3 万）首屏 ≤1s。
- 索引行数 = `find -type f` 的媒体文件数（抽样 5 个目录逐条核对）。
- DB 体积实测（3 万行预期 3–6MB），冷启动 `cacheFirstScreen` 不比基线慢 >100ms。
- 删 50 张后，重进目录不再显示它们（索引同步），且不触发全卡扫。

**交接**：新表 DDL、迁移结果、三个场景 ms、DB 体积、删除同步点。

---

### SD4 · 增量扫描 + 渐进发布 + IO 配额

**目标**：第二次扫描 ≤5s，新增 100 张 ≤2s；扫描期间界面有进度、可交互；三条读路径不再互相抢卡。

**任务**

1. `DirectScanner` 改为"目录级增量"：

```
遍历目录树（BFS）
  for 每个目录:
    names = listFiles()
    curMtime / curFileCount / curDirCount
    if dir_index 命中 && mtime/fileCount/dirCount 全等 → 整目录跳过（不 stat、不嗅探）
    else → 逐文件: 已有 media_index 行且 size+modified 相同 → 复用（不 sniff）
                    否则 → sniff
    写回 dir_index
  收尾: 对"本次重扫过的目录"，删除库里多出来的 ref（未重扫目录的行一律保留）
```

   > FAT32/exFAT 目录 mtime 精度 2s、且"原地改内容不改 mtime"，所以必须同时校验 `fileCount`，并保留**每周一次全量复核**（设置页"重建索引"按钮 + `lastFullScanAt`）。

2. `VolumeEntity.lastScanAt` 真正用起来：冷启动时若 `now - lastScanAt < 10min`，只做目录指纹校验（只 readdir，不 stat 文件），通过就跳过全扫。
3. 渐进发布：`FoldersUiState` 增 `scanProgress`（卷名、已发现目录数、已处理文件数、阶段）；每 200ms 节流发布一次；扫描结束/失败清空。文件夹页顶部显示一条细进度条 + "正在扫描 SD 卡 · 已发现 N 个文件夹"。
4. `CardIo` 统一配额（新建 `data/media/CardIo.kt`）：卡卷上"扫描 1 / 缩略图 2 / 封面 2 / 预取 1"，**总 in-flight 打开数 ≤4**；`ThumbnailLoader`、`CoverLoader`、`DirectScanner` 全部从它取令牌；日志记峰值。
5. `DirectScanner` 线程优先级降到 `Process.THREAD_PRIORITY_BACKGROUND`，每处理 50 个目录 `yield()` 一次；`shouldStop` 保持可取消。
6. `FolderAggregator.aggregate` 改成单遍取 top4（不再每组全排序），保持输出完全一致（补单测对比新旧实现）。

**不许做**：不改分页键、不改 UI 版式、不加后台常驻 Service。

**验收**

- 二次冷启动（指纹命中）：`scan.total` ≤5s，首屏不晚于基线。
- 新增 100 张后：≤2s。
- 扫描进行中滚动 1500 目录：掉帧 ≤ 基线 +1%（同手势 A/B）。
- 进度条文案与数字正确：扫描中 → 完成 → 消失；拔卡立刻停。
- `CardIo` 峰值 ≤4（日志可证）。

**交接**：增量判定规则与边界（mtime 精度、mtime 不变场景）、`scan.total` 前后对比、`CardIo` 峰值。

---

### SD5 · 缩略图：内嵌缩略图快路径 + 两段式

**目标**：首屏缩略图 ≤1.0s 铺满（L2 空），命中 ≤150ms；单张平均解码 <25ms。

**任务**

1. 新增 `image/ThumbSource.kt`，卡上文件解码顺序**写死**（与 `FastImageLoader` 的解码器顺序同理，不许自由发挥）：

```
① MediaItem.thumbUri != null → resolver.loadThumbnail(target)     // 系统缩略图，最快
② JPEG → android.media.ExifInterface(path).getThumbnail()          // 只读 APP1，20–60KB
     短边 ≥ target/1.5 才用（否则太糊，转 ③）
③ ImageDecoder 按 target 降采样（现有实现）
④ BitmapFactory inSampleSize（现有兜底）
```

2. 两段式加载（同一格两次替换，不要加新控件）：
   - phase1：①/② 得到的 ≤160px 图，直接铺格（目标 ≤150ms）；
   - phase2：列宽精解（idle 队列，1 并发）到位后替换；`phase1` 与 `phase2` 用不同 L2 键。
3. L2 调整：300MB → **512MB**；新增 `pinnedFolderRefs`（当前目录最多 200 条，trim 时跳过）；phase1 小图单独写 `cacheDir/thumbs_small`（30MB）。
4. 进目录预热：`GridActivity` 打开后，对**前 2 屏**以 2 并发发 phase1（优先级高于普通预取、低于可见项）；滚动停手 150ms 再发 phase2。
5. 视频封面：优先 `thumbUri`（`loadThumbnail`）→ 否则 `MediaMetadataRetriever` **1 并发且只对可见格**；时长未知维持现状（不标时长）。
6. `ThumbKeys` 增加 phase 维度（或复用 px 维度），确认换列数不串键。

**不许做**：不改查看器解码（`ViewerDecodePlan` 一行不动）、不在网格播动图、不改角标逻辑。

**验收**

- 冷 L2 首次进 1 万张目录：首屏 35 格 ≤1.0s 全出（截图逐格核对）；L2 命中 ≤150ms。
- `thumb.decode` 平均 <25ms（3 万张抽样日志）。
- 翻 30 屏无残留占位、无错位（tag 校验仍生效）。
- PSS ≤200MB；`thumbs_small` + `thumbs` 总量不超 542MB。
- 9 类格式缩略图全部正常（AVIF/HEIC 仍走整文件路径，允许慢但不许白块）。

**交接**：解码顺序命中率（①②③④ 各占多少）、首屏 ms、L2 命中率、新缓存体积。

---

### SD6 · 文件夹页封面：落盘 + 限流 + 滚动门控

**目标**：1500 目录滚动时封面首帧 ≤100ms、停滚 300ms 补齐、掉帧 ≤1%，二次启动秒出。

**任务**

1. `CoverLoader` 三层：内存 LRU（24MB，保持）+ **磁盘 `cacheDir/covers`（150MB）** + 解码；键 `cellSize#refs 的 hash#maxModified`。
2. 卡卷封面解码走 `ThumbSource` 快路径（EXIF 内嵌缩略图 → `BitmapFactory` 降采样），**不再直接 `decodeFile` 解整图**；抽帧视频封面保持现状。
3. 并发：卡 2 / 内置 4，从 `CardIo` 取令牌。
4. 滚动门控：`FoldersActivity` 监听 `RecyclerView.SCROLL_STATE_DRAGGING / SETTLING / IDLE`；非 IDLE 不发封面请求，IDLE 后 120ms 批量发起；`onViewRecycled` 取消（用 `Job` + tag 校验，双保险）。
5. 首图快出：bind 时先取 `refs[0]` 铺满整卡（≤50ms），IDLE 后再补成 4 宫格（**保留 D1 的四宫格设计**，只是分两步出现）。
6. `compose()` 复用 `Paint`/`Canvas` 对象，避免每卡新建；拼贴结果写磁盘。

**不许做**：不改卡片布局/尺寸、不改长按多选与滑动选择、不改卷分组标题。

**验收**

- 1500 目录快速滑 10 次：`cover.firstCard` 中位数 ≤100ms；停手 300ms 内当前屏全部补齐。
- 二次冷启动进入文件夹页：全部封面 ≤1s 出（磁盘命中）。
- gfxinfo 同手势 A/B：掉帧 ≤1%，p99 不比 R5 基线（0.00% / p99 10ms）差。
- 内存：cover 磁盘 150MB、内存 24MB 上限不破。

**交接**：磁盘命中率、首帧 ms、掉帧数据、磁盘体积。

---

### SD7 · 回归、验收矩阵、出包

**目标**：把前面 6 轮的收益固化成可交付的版本，并证明没有踩坏旧功能。

**任务**

1. 单测补：增量判定（mtime/fileCount 边界）、top4 聚合与旧实现逐条对比、双源去重、keyset SQL 参数、EXIF 快路径选择规则（不达标要转整文件）。目标 ≥65 例全绿。
2. 仪器测试：`3 → 4` 迁移、`:memory:` 库上 `pageByFolder` 分页不重不漏、删除后索引同步。
3. 真机验收矩阵（§2 的 T1–T8 + 9 类格式 + 删除/回收站 + 查看器 + 深色 + 字体 1.3 + 拔卡/只读卡）。
4. 出包：`versionCode 15` / `versionName 0.12.0-sd`，arm64 + universal，签名沿用 `keystore.properties`。
5. 文档：`docs/reports/SD7-验收报告.md` + `docs/progress.md` 追加一段 + 架构说明 §4/§3 更新（缩略图管线与卡卷数据源已变）。
6. tag `sd-perf`；保留 R4 包用于回滚对照。

**验收**：T1–T8 全部达标或写明未达标原因与下一步；`logcat -b crash` 无本 App 记录；覆盖升级（13 → 15）安装成功。

**交接**：包路径 + SHA-256、验收表、遗留清单（明确哪些指标没测、为什么）。

---

## 5. 硬约束（每轮都生效）

1. 只用 Kotlin；View/RecyclerView；Coil 3.4.0 + Room 2.7.2；minSdk 30 / targetSdk 36 / compileSdk 36。
2. 磁盘、数据库、解码一律 `Dispatchers.IO` 或 `CardIo` 内的限定并发；主线程只做绑定。
3. 缩略图解码尺寸跟随列宽，**永不按原图尺寸解**。
4. 不升级依赖、不加 INTERNET 权限、不改 `applicationId`。
5. 字符串进 `strings.xml`，代码里不写死中文。
6. 一次只做一轮；改之前先出文件清单等"可以"。
7. 同一个问题修两次不成就回滚到上一个 tag，换方案并写进 `progress.md`。
8. 任何"顺手优化"先量再改——没有数字的优化一律不做。

---

## 6. 测试语料与采集

### 6.1 生成语料（一次性，页面外操作）

卡已连：`/storage/8348-141F`。**缩小版**先跑（1500 目录 × 8 张 = 1.2 万文件，约 6–7 分钟）：

```powershell
$adb='F:\AndroidDev\sdk\platform-tools\adb.exe'; $root='/storage/8348-141F/DCIM/FGSD'
& $adb shell "mkdir -p $root"
& $adb push F:\AndroidDev\testdata\base.jpg "$root/seed.jpg"
& $adb push F:\AndroidDev\testdata\format-samples\anim_webp.webp "$root/seed.webp"
# 分 3 批跑，每批 500 个目录，避免单条命令超时
& $adb shell "cd $root && for d in `$(seq -w 1 500); do mkdir -p F`$d; for f in `$(seq -w 1 8); do cp seed.jpg F`$d/`$f.jpg; done; done"
```

**完整版**把批次写成 1–500 / 501–1000 / 1001–1500，每目录 20 张（3 万文件，约 16 分钟）。再掺入真实感的干扰：

- 每 50 个目录放 1 个 `.nomedia` 目录（验证跳过规则）
- 放 3 个嵌套 4 层的目录（验证递归深度）
- 放 2 个 `Movies/FGSD_Video` 目录，各 10 个 mp4（验证视频与时长）
- 放 1 个 `Android/data/com.x/` 目录（验证被挡）

### 6.2 采集

```powershell
$adb='F:\AndroidDev\sdk\platform-tools\adb.exe'
& $adb shell setprop log.tag.FastGalleryPerf INFO        # 打开 release 包打点
& $adb shell am force-stop com.fastgallery.local
& $adb logcat -c
& $adb shell am start -W -n com.fastgallery.local/.ui.folders.FoldersActivity
Start-Sleep -Seconds 60
& $adb logcat -d -v time | Select-String 'FastGalleryPerf' > F:\AndroidDev\logs\sd-perf.txt
```

滚动/进目录的采样按 R5 的老办法：先截图记录手势，再 `dumpsys gfxinfo` 取 janky；**同手势 A/B、不预热**（R6 的坑 1）。

### 6.3 清场

```powershell
& $adb shell 'rm -rf /storage/8348-141F/DCIM/FGSD'
& $adb shell 'content call --uri content://media --method scan_volume --arg 8348-141F'
Start-Sleep -Seconds 8
```

---

## 7. 风险与回滚

| 风险 | 触发信号 | 处理 |
|---|---|---|
| 卡卷 MediaStore 不可用 / 只返回部分 | 段 1 行数远小于直扫 | 自动降级为只走直扫；UI 不显示"空"；日志记覆盖率 |
| `getMediaStoreVolumeName()` 返回 null | API/ROM 差异 | 退 `uuid.lowercase()`；仍失败则只用直扫 |
| 双源重复 | 同目录张数 > find 计数 | 去重键统一为小写全路径；E2E 加断言 |
| Room 迁移失败 | `MIGRATION_3_4` 抛异常 | 迁移里只"建新表、不动旧表"；失败可安全重试；最坏只重建索引表 |
| FAT mtime 精度导致漏检 | 新增文件没进索引 | 目录 `fileCount` 兜底 + 每周全量复核 + 设置页"重建索引" |
| `thumbUri` 失效（重扫后 _id 变） | `loadThumbnail` 抛异常 | catch 后回退文件路径解码，不崩；每次扫描刷新 `thumbUri` |
| 索引与真实文件漂移（卡拔了又插） | 打开目录有空格子 | 打开目录时 `ref` 不存在 → 记 `pending_delete` 式待修，后台小范围重扫该目录 |
| 封面磁盘缓存涨太快 | `cacheDir` 超 600MB | covers 150MB 硬上限 + LRU；`thumbs` 512MB |
| 掉帧回归 | gfxinfo 差于基线 | 立即回滚该轮 tag；只保留有数据支撑的改动 |

**回滚点**：每轮打完 tag（`sd1-perf` … `sd7-release`），任何一轮出问题回到上一 tag，不跨轮混改。

---

## 8. 附：现有代码索引（AI 直接照着改）

| 关注点 | 文件:行 |
|---|---|
| 卡扫描在进目录关键路径 | `data/repo/GridRepository.kt:200-209`（`cardItems`，`CARD_SCAN_TTL_MS = 60_000`） |
| 卡目录数据源 | `data/repo/GridRepository.kt:52-73`（`folderSource` 卡分支 filter 全表） |
| 全卡直扫 | `data/media/DirectScanner.kt:24-80` |
| 扫描阶段 | `data/repo/FolderRepository.kt:288-315`（`refreshVolumeInternal` / `scanVolume`） |
| 冷启动必扫 | `data/repo/FolderRepository.kt:108-124`（`bootstrap`）、`:251-286`（`refreshAll`） |
| 聚合 | `data/repo/FolderAggregator.kt:34-57` |
| 缩略图三级缓存 | `image/ThumbnailLoader.kt:67-170`（并发常量在 `:221-229`） |
| L2 磁盘 | `image/ThumbDiskCache.kt:18-131`（`DEFAULT_MAX_BYTES = 300MB`） |
| 文件夹封面 | `image/CoverLoader.kt:26-127`（无磁盘层、无并发限制） |
| 封面发起 | `ui/folders/FoldersAdapter.kt:167-220` |
| MediaStore 查询 | `data/media/MediaStoreSource.kt:24-90`（只服务主卷） |
| 卷标识 | `data/media/VolumeInfo.kt:14-62`（`mediaStoreName` 是大写 uuid） |
| 分页源 | `data/media/MediaPageSource.kt:11-57`（`MediaCursor(modified, sortId, ref)`） |
| Room 迁移写法 | `data/db/GalleryDatabase.kt:44-84` |

---

## 9. 一句话提醒（给每轮会话的开场）

> 这一轮只做 SD{n}。先量、再改、改完用同一台机同一个手势复测，把数字写进 `docs/reports/SD{n}交接.md`。没有数字的"感觉快了"不算完成。
