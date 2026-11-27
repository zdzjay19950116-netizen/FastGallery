# SD4 交接（增量扫描 + 渐进发布 + IO 配额）

日期：2026-11-27　版本 `0.11.3-sd4inc`（versionCode 14）　分支 `master`

## 1. 一句话结论

计划书 §4.4 的六件事全部落地（两张自建索引表、目录级增量、快速窗口、渐进发布、扫描进度条、`CardIo` 配额），**T1「二次冷启动 ≤5 s」与 T3「新增 100 张 ≤2 s」都达标且远超目标**；但**首次全盘扫描与掉帧 A/B 这一轮没拿到可信数字**——不是代码慢，是这台机器的卡在这一轮里从"0.4 ms/文件"退化到"~20 ms/文件"（见 §5.1），首扫要十几分钟，任何"首扫 A/B"都失去意义。

| 指标 | 基线（SD2 §8.5） | SD4 实测（健康态 18:54） | SD4 实测（退化态 20:05，见 §5.1） | 目标 | 结论 |
|---|---|---|---|---|---|
| 二次冷启动 `scan.total`（10 min 内、卡没动） | 18,400–19,000 ms | **803 / 826 ms**（`fast=true`） | **4,037 ms**（`fast=true`） | ≤5,000 ms | ✅（退化态也过） |
| 新增 100 张后冷启动 `scan.total` | — | **1,022 / 1,031 ms**（`fast=false`，只重扫 1 个目录） | 4,837 ms（`fast=false`，`walkMs=648`） | ≤2,000 ms | ✅ 健康态 / ⚠️ 退化态 |
| 增量扫描里真正遍历的 `walkMs` | 6,592 ms（全量 walk） | **164 / 168 ms** | 648 ms | — | ✅ 剪枝生效 |
| 快速窗口校验 `scan.fast` | — | 13 ms | 36 ms | — | ✅（1538 个目录 stat） |
| 首次全盘扫描 `scan.total` | 18,715 ms | — | **240,632 ms**（`walkMs=59,253 / sniffMs=174,726`） | 不劣化 | ⚠️ 环境退化，见 §5.1 |
| `CardIo` 峰值 | — | **inFlight=2**（cover） | 2 | ≤4 | ✅ |
| PSS（1500 目录滚动后） | 106.8 MB | **92.6 MB** | — | 不劣化 | ✅ |
| 单测 | 60 例 | **75 例 / 0 失败** | — | 全绿 | ✅ |
| 掉帧（滚动 1500 目录） | 0.56% / 0.81%（SD1 s5） | 3.15 / 3.45 / 3.74%（**非同手势**） | — | ≤基线+1% | ⚠️ 口径不成立，见 §5.2 |

退化态的 4,037 / 4,837 ms 里，**SD4 自己的部分只有 36 ms（verifyFast）+ 648 ms（剪枝 walk）**，其余是两次"读 4 万行"：
`scan.quick 1,789 ms`（SD2 的卡卷 MediaStore 快源，见 §4.3 —— 之前它返回 0 行所以免费，现在要真读 40,015 行）+ `loadIndex ≈ 2 s`（SD4 从 Room 读 1538 + 40,116 行）。
这两刀都是 SD3 的现成优化点（§7）。

## 2. 改了什么

### 2.1 数据层（新建）

| 文件 | 作用 |
|---|---|
| `data/db/DirIndexEntity.kt` / `DirIndexDao.kt` | `dir_index`：一卷一目录一行，存 `mtime / fileCount / dirCount / scannedAt`，主键 `(volumeId, path)` |
| `data/db/MediaIndexEntity.kt` / `MediaIndexDao.kt` | `media_index`：一卷一文件一行（`isVideo / durationMs / mime / thumbUri` 都在），主键 `(volumeId, path)`，索引 `idx_media_folder(volumeId, folderPath, modified, path)`；顶层 `toMediaEntry()` |
| `data/media/ScanDecision.kt` | 两个纯函数判定：目录指纹 `mtime+fileCount+dirCount`、文件复用 `size+modified`；`FAST_WINDOW_MS = 10 min` |
| `data/media/CardIo.kt` | 卡上 IO 配额：`scan=1 / thumb=2 / cover=2 / prefetch=1`，外部总闸 `Semaphore(4)`，`peak()` 打 `CardIo.peak` |

`GalleryDatabase` 升到 **v4**（`MIGRATION_3_4` 建两表 + 索引），`VolumeDao` 新增 `touch(volumeId, scanAt)`。

### 2.2 扫描器（重写 `data/media/DirectScanner.kt`）

- `suspend fun scan(volume, mode, index, shouldStop, pruneTo, onProgress): ScanResult` —— **不碰数据库**，索引快照由调用方从 Room 读好传进来，因此仍是纯 JVM 可测。
- 三条路：`FULL`（不看索引，逐文件嗅探）/ `INCREMENTAL`（目录指纹命中就整目录跳过）/ `pruneTo`（**只走"变了的目录 + 它的祖先链"，其余子树整棵从索引铺回来，一次 readdir 都不做**）。
- `verifyFast()`：10 分钟窗口内只 `stat` 一遍全盘目录（1536 个目录 = **13 ms**），全等即直接用索引出结果。
- 进度：每 200 ms 回吐 `ScanTick(dirs, files, skippedDirs, entries)`（`entries` 是活视图，只许在回调里用）；每 50 个目录 `yield()`。
- 增量收益的两个关键点：① 目录级跳过省掉"每文件 2 次 stat + 1 次 sniff"；② 索引里已知的子目录不再做 `isSymlink` 探测（1500 个子目录的 `Files.isSymbolicLink` 要 1.2 s，见 §5.3）。

### 2.3 聚合（`FolderAggregator.kt`）

`aggregate` 从"每组全排序再取 4 张"改成**单遍 top4**（每组维护 4 个槽）。输出必须与旧实现逐字段一致，`FolderAggregatorTop4Test` 把两套实现对着跑随机语料（含大量 `modified` 并列）。

### 2.4 Repository / UI

- `FolderRepository.refreshAll(forceFull = false)`：读旧 `lastScanAt` → 扫**成功后**才 `volumeDao.touch()`（保证"窗口"只对完整扫描生效）。
- `scanCardVolume()`：快速窗口 → 增量（带 `pruneTo`）→ 全量，三选一；`persistScanIndex()` 单事务先删后插（`PATH_CHUNK=500` / `ROW_CHUNK=1000`）。
- `onScanTick()`：200 ms 更新进度文字、500 ms 用 SD2 的覆盖层机制先上屏（`fromCache=true`，不写库）。
- `rebuildIndex()`：清两表 + 立刻全量重扫；入口在**文件夹页溢出菜单**（二次确认对话框写明"只动索引、不动文件"），不在设置页。
- 删除/拔卡对索引的联动：`onFolderDeleted` 同步删索引（含子目录，防"复活"）；`onVolumeUnmounted` 清两张表。
- UI：`activity_folders.xml` 在 `selectionBar` 与 `deleteProgressWrap` 之间插 `scanProgressWrap`（文字 + 2 dp indeterminate 条，不遮点击）；`FoldersActivity.renderRows()` 用分组引用相等守卫，避免"只改进度"时重建 1500 行。
- 缩略图/封面接配额：`ThumbnailLoader` / `CoverLoader` 走 `CardIo` 的 `THUMB` / `PREFETCH` / `COVER` 牌。

## 3. 表形状（SD3 可直接续用）

```sql
CREATE TABLE dir_index (
  volumeId TEXT NOT NULL, path TEXT NOT NULL, mtime INTEGER NOT NULL,
  fileCount INTEGER NOT NULL, dirCount INTEGER NOT NULL, scannedAt INTEGER NOT NULL,
  PRIMARY KEY (volumeId, path)
);
CREATE TABLE media_index (
  volumeId TEXT NOT NULL, path TEXT NOT NULL, name TEXT NOT NULL, folderPath TEXT NOT NULL,
  modified INTEGER NOT NULL, size INTEGER NOT NULL, isVideo INTEGER NOT NULL,
  durationMs INTEGER NOT NULL, mime TEXT, thumbUri TEXT,
  PRIMARY KEY (volumeId, path)
);
CREATE INDEX idx_media_folder ON media_index (volumeId, folderPath, modified, path);
```

`path` 一律**相对卷根**（根目录 = 空串），`media_index.path` 是绝对路径 —— 和 SD2 的"ref 取 DATA 绝对路径"保持一致。

## 4. 没做 / 做不到（说清楚，避免误判）

1. **首扫性能退化没有归因完成**：退化态一次全量扫 `240.6 s`（walk 59 s / sniff 175 s），SD1 是 18.7 s（walk 6.6 / sniff 12.0）。设备这时的文件读从 0.4 ms 变 4.4 ms（§5.1），但**是不是全怪设备**还没证明：本轮为了压 `walkMs` 加的两处改动（`isSymlink` 只探测新目录、`dir_index` 已知子目录不再探测）在 `FULL` 模式下没有索引可用，等价于"每个子目录都要 `isDirectory` + `isSymlink`"，比 SD1 多一趟 NIO `lstat`。**下一轮第一步就是把 `sniff`/`lstat` 两条分开计时再判**（`ScanStats` 已经拆了 walkMs / sniffMs，但 walkMs 里混着 readdir + stat + lstat）。
2. **掉帧没有同手势 A/B**：见 §5.2。
3. **卡卷 MediaStore 快源在本轮"复活"了**：SD2 的"第三方读不到 0 行"不是 ROM 永久行为，而是"卡还没被 MediaProvider 入库"时的状态。系统重建卡索引后 `ms.query volume=8348-141F rows=40015`、`scan.quick entries=40035 ms=1710`（退化态 1,789 ms）。**SD3 应该把快源重新纳入设计**（详见 `SD2-交接.md` §3 的修正）。
4. 封面没落盘（SD6 的活）；分页键没动（SD3 的活）；不引 WorkManager / 不重写 Coil。
5. 渐进发布每 500 ms 聚合**全量** entries（O(N)），4 万条目级别偏贵 —— 本轮没改成增量累加器，记进 §6 风险。

## 5. 这一轮踩到的坑（下轮别再踩）

### 5.1 设备文件级 IO 在 19:30 之后退化了

同一张卡、同一批文件，同一晚两次测：

| 时间 | 100 次读同一张 jpg（2.8 KB） | `ls -R DCIM`（44,810 条目） | 全量扫 `scan.total`（walk / sniff） |
|---|---|---|---|
| SD1 基线 | ≈0.4 ms/次 | 6.6 s（walk 全量） | 18,715 ms（6,592 / 11,989） |
| 20:00 复测 | **2.1–2.25 s / 100 次**（≈20 ms/次） | **14.3 s** | **240,632 ms**（59,253 / 174,726） |

`find -maxdepth 1 -type d`（1534 个目录）仍只要 0.32 s —— **目录元数据还行，文件内容读慢了 10–50 倍**。同一晚还发生了：`adb reboot` 后 MediaProvider 从零重建卡索引（每秒插入上千行）→ 我们的 300 ms `ContentObserver` 防抖每 ~1 s 重扫一次内置卷并发布（界面持续重建、`InputDispatcher` 报 `ActivityRecordInputSink ... not responsive`、`gfxinfo` 记到 0 帧渲染）。

**下一轮开工先复测这条**：`cat` 同一张图 100 次 < 1 s 才算设备正常；不正常就别拿数字去改代码（本轮首扫/掉帧的数字都是在这个坏状态下取的）。

### 5.2 掉帧口径：非同手势，不算数

SD1 的 s5 是"150 s 静置 + 40 次单向快滑（220 ms 手势 + 350 ms 间隔）"，基线 0.56% / 0.81%。本轮 19:09 用手写的"20 上 + 20 下、260 ms 间隔"跑出 725 帧 3.15% / 3.45% / 3.74%。**手势密度不同，不能直接比**；之后想按基线手势复跑，设备已进 §5.1 的坏状态（两次都拿到"渲染 0 帧"的无效样本）。按红线"掉帧不许比基线差"，本轮**不宣称通过**，欠账到下一轮（同手势、先校准小目录）。

### 5.3 `THREAD_PRIORITY_BACKGROUND` 千万不能用于扫卡

计划书原话是"扫描走低优先级"。实测：Android 把该优先级归进**后台 cgroup（≈5% CPU）**，全盘扫描从 18 s 掉到"**每 3 s 一个目录**"（420 s 走完 134 个）。已撤回，代码里留了注释。要"别和 UI 抢"，用 `CardIo` 配额隔开就够。

### 5.4 已知目录别重复探测

`Files.isSymbolicLink()` 走 NIO `lstat`，在 1500 个子目录上是 1.2 s。改成"`dir_index` 里有这个子目录就不再探测（它上次已经被验过不是隐藏/符号链接/.nomedia/Android-data）"，s10 的 `walkMs` 从 **1,385 ms** 掉到 **165 ms**。

### 5.5 索引中途被打断不能落库

半份 `dir_index` 会让下一次 `verifyFast()` 误判"卡没动"（它只校验库里**有**的目录，缺的目录根本不会被发现），于是把缺的目录当成"不存在"发布出去。已加守卫：`result.aborted` 时不 `persistScanIndex`、也不 `touch`。

### 5.6 `scan.total` 里有 ~800 ms 是读索引

快速窗口命中时 `scan.fast` 只花 13 ms，但 `scan.total` 是 803–826 ms —— 差的那 790 ms 几乎全是 `loadIndex()`：把 1536 行 `dir_index` + 40,116 行 `media_index` 一次读进内存。这是 T1/T3 的**固定成本**，也是 SD3 的现成优化点（见 §7）。

## 6. 风险

1. **渐进发布 O(N)**：每 500 ms 对"已扫到的全部条目"再聚合一次，40k 条目时每次几十毫秒，会拖慢扫描协程本身（它是同步调用）。建议改成增量累加器（缓存 `已消费到的 entries 下标`）。
2. **首次扫描的"进度条"体验**：卡慢时进度会长时间停在同一数字（1 目录/3 s），需要"每 X 秒至少 +1"或显示"正在读 xxx 目录"。
3. **`media_index` 删除用 `IN`**：已按 500/1000 分块，别把 `PATH_CHUNK` 调大（SQLite 999 变量上限）。
4. **`onFolderDeleted` 用前缀匹配**：`path` 里含 `%` 极罕见但会误删（未做 LIKE 转义）。
5. **`verifyFast` 只认 `lastScanAt`**：如果手机时间被改（回拨），窗口判断会异常；`ScanDecision.withinFastWindow` 已挡 `now < lastScanAt`。
6. **发布与扫描共用一条协程**：`publish` 在主线程之外执行但仍同步占扫描线程，量大时要再拆。

## 7. 交接给 SD3（文件级索引 + 键集分页）

1. **表可以直接用**：`media_index` 的 `idx_media_folder(volumeId, folderPath, modified, path)` 就是给"目录内按 modified 倒序 + path 键集续页"准备的；分页键**本轮没动**（`GridRepository` 仍是原来的 `(volumeId, folderPath)` 全量）。
2. **先修 `loadIndex()` 的全量读**：现在它一次读 4 万行进内存（~790 ms）。SD3 应该改成"按目录分页读"或"只读分页需要的列"，这是最便宜的一刀。
3. **快源要重新用起来**：本轮证明卡卷 MediaStore 在入库后会返回 40,015 行（§4.3），SD3 的键集分页可以直接基于 `MediaStore` 游标（`_id` 键集），比自建索引更省。
4. 别碰删除链路、别动 `FileProvider`、别改 `ref` 取法（仍取 DATA 绝对路径）。

## 8. 复现命令

```powershell
# 设备：Lenovo TB128FU / Android 13 / SD 卡 public:179,1 → /storage/8348-141F
cd F:\AndroidDev\projects\FastGallery

# 单测
$env:JAVA_HOME="F:\AndroidDev\tools\jdk-17"; cmd /c "gradlew.bat :app:testDebugUnitTest"

# 首扫（会清数据，慢，见 §5.1）
.\scripts\sd1-baseline.ps1 -Scenario s1 -Runs 1
# 快速窗口：先跑一次把索引写全，再冷启动 → 看 `scan.total ... fast=true` 的 ms
.\scripts\sd1-baseline.ps1 -Scenario s9 -Runs 2
# 增量：往 DCIM/FGSD/F0001 新增 100 张后冷启动 → `fast=false` 但 ms 很小
.\scripts\sd1-baseline.ps1 -Scenario s10 -Runs 2
```

判读口径：
- `scan.total volume=8348-141F ... fast=true` → 快速窗口命中，目标 ≤5 s；
- `scan.fast ... changed=0 missing=0` → 目录指纹全等；
- `scan.total ... fast=false skippedDirs=1535 walkMs≈165` → 只重扫 1 个目录；
- `scan.index ... dirs=1 rows=121` → 只写回 1 个目录；
- `CardIo.peak inFlight=` → 峰值并发（≤4）。

证据目录：`F:\AndroidDev\logs\sd1\`（`s9-run1/2.txt`、`s10-run1/2.txt` 是 §1 那两组数字的原始日志）。

## 9. 交付状态

- 单测 `cases=75 / failed=0`；APK 27.24 MB，SHA-256 `88FFD11BB18029497B29D21DEA14FF8C1CC617B87DC8E3E953E59F192BB81EB8`，已 `install -r` 装机（vc 14）。
- 已提交并打 tag `sd4-inc`。
- 未完成项：首扫 A/B 与归因、同手势掉帧 A/B、`s2`（超窗增量）、真实插拔卡（`s8` 只能人手做）。
