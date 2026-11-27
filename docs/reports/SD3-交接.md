# SD3 交接（文件级索引 `media_index` + 键集分页）

日期：2026-11-27　版本 `0.11.4-sd3index`（versionCode 14）　分支 `master`

## 1. 一句话结论

计划书 §4.3 的目标全部达成：**进 1 万张目录首屏 39 / 48 ms（SD1 基线 18,905 ms）、"全部照片"首屏 83 / 87 ms（基线 19,014 ms）、二次冷启动 88 / 101 ms**（SD4 是 803–826 ms，退化态 4,037 ms），且目录入口走的是 `grid.cardIndex scanned=false ms=0–1`——**一条 SQL 出页，一个目录都没扫**。顺带把 SD4 交接欠的 `loadIndex()` 全量读修掉了（命中时读 4 万文件行这条路径不再执行）。

| 指标 | 基线 | SD3 实测 | 目标 | 结论 |
|---|---|---|---|---|
| 1 万张目录首屏（杀进程后首次进） | 18,905 ms（SD1 s3） | **39 / 48 ms** | ≤300 ms | ✅ 约 1/400 |
| 同进程二次进同一目录 | 58 ms（SD2 TTL 命中） | **36 / 38 ms** | ≤300 ms | ✅ |
| 全部照片首屏 | 19,014 ms（SD1 s6） | **83 / 87 ms** | ≤1,000 ms | ✅ 约 1/220 |
| 目录入口查表 | — | `grid.cardIndex ... scanned=false ms=0–1` | 零扫描 | ✅ |
| 二次冷启动 `scan.total`（窗口内） | 803–826 ms（SD4 健康）/ 4,037 ms（退化） | **88 / 101 ms**（`reused=true`） | ≤5,000 ms | ✅ |
| 快速窗口校验 `scan.fast` | 13 ms（SD4） | 25 / 31 ms | — | ✅ |
| 冷启动文件夹页首屏 `folders.firstScreen` | 340 ms（SD1 s2，`fromCache=true`） | **301 / 312 ms** | 不慢 >100 ms | ✅ |
| 索引行数 vs `find -type f` | — | **40,035 = 40,165 jpg − 150（`.nomedia` 目录内）+ 20 mp4** | 一致 | ✅ |
| 单测 | 75 例 | **85 例 / 0 失败** | 全绿 | ✅ |
| 首次全盘扫描 / 掉帧 | 18,715 ms / 0.56–0.81% | **本轮未测** | 不劣化 | ⚠️ 卡仍是退化态，见 §5.1 |
| DB 体积 | — | **未测**（release 包无 root / `run-as` 进不去） | 3–6 MB | ⚠️ 欠账 |

## 2. 改了什么

### 2.1 数据层

| 文件 | 改动 |
|---|---|
| `GalleryDatabase.kt` | **version 4 → 5**，`MIGRATION_4_5` 只 `CREATE INDEX IF NOT EXISTS idx_media_time(volumeId, modified, path)`；迁移成功打 `db.migrate from=4 to=5` |
| `MediaIndexEntity.kt` | 加第二个索引 `idx_media_time`（全卷"全部照片"分页用）；加 `toMediaItem()`（`ref=path`、`sortId=0`、`isRemovable=true`、带 `thumbUri`） |
| `MediaIndexDao.kt` | 新增 `pageByFolder` / `pageByVolume`（键集）、`rowsByFolder`、`countByVolume`、`deleteRefs` |
| `DirIndexDao.kt` | 加 `row(volumeId, path)`（单目录兜底用） |

为什么加 `idx_media_time`：`idx_media_folder` 的列序是 `(volumeId, folderPath, modified, path)`，`folderPath` 夹在中间，"整卷按时间倒序取一页"用不上它——每页都会对 4 万行全排序。v5 只加索引、不改表，老库升级是纯 DDL。

### 2.2 分页源

`data/media/CardIndexPageSource.kt`（新建）：`MediaPageSource` 的卡卷实现，SQL 谓词与 `MediaOrder.compare` 严格等价（`modified DESC, path DESC`，`sortId` 恒 0）。companion 里的 `afterCursor(modified, path, cursor)` 是 SQL 谓词的 Kotlin 镜像，专门给单测随机对照用。

### 2.3 `GridRepository`

- 卡卷三处数据源全改查表：`cardFolderSource()` → `CardIndexPageSource`；`allPhotosSource()` 卡分支 → `pageByVolume`；`collectFolderItems()` → `rowsByFolder`。
- 删掉 SD2 的 `cardItems` 内存缓存、`CARD_SCAN_TTL_MS`、以及为它服务的 `toMediaItem()` 扩展——卡卷不再有"整卷扫描结果"这个东西。
- 兜底：`cardFolderSource()` 先查 `dir_index.row()`；为空（列表里有这个目录但索引没有）才 `scanSingleFolder()`——**只扫这一个目录**（`DirectScanner.scanFolder`，不递归），单事务"先删该目录旧行 → 分块 upsert → 写指纹"，然后照常查表。永远不会退化成全卡扫。
- 打点 `grid.cardIndex volume/folder/scanned/ms/reason`（`scanned=true` 只在兜底路径出现）。

### 2.4 `FolderRepository`（整卷跳过，修掉 `loadIndex`）

`scanCardVolume()` 重排为：读 `dir_index`（~1,500 行）→ `verifyFast`（只 stat 目录）→ **全等则再校验"`folder_index` 张数之和 == `media_index` 行数"（`countByVolume`）→ 一致就直接早退**，发 `scan.total ... fast=true reused=true`，不读文件行、不聚合、不重写 `folder_index`。

- 不一致（或窗口外）才 `loadIndex()` 读 4 万文件行 → 快源 → 增量/全量扫描。
- SD2 的卡卷 MediaStore 快源从"入口无条件调用"挪到该判定**之后**：命中时 `quick=0`，白花的 1.7 s 没有了。
- `CardScan` 增加 `quick / reusedFolderIndex / folderCount / checkedDirs`，`scan.total` 多一个 `reused` 字段。

### 2.5 `DirectScanner`

新增 `FolderScanResult` + `scanFolder(volume, folderPath, shouldStop)`：过滤口径与整盘扫描逐条一致（隐藏项 / 非媒体 / 0 字节 / 假魔数），指纹的 `fileCount / dirCount` 按**原始子项**计数（不是按收下的媒体数），这样"目录里换了文件但媒体数没变"也能被后续增量发现。`verifyFast` 加 `(volume, dirs: Map<String, DirIndexEntity>)` 重载，旧签名委托给它（只读目录行，不再需要文件行）。

### 2.6 删除同步

`DeleteEngine.delete()` 在 `scanFile()` 之后调 `syncMediaIndex()`：按 `volumeId` 分组，对 `removed` 中 `isRemovable` 的项 500 一批 `deleteRefs`，打 `index.delete refs/volumes`。网格批量删、查看器单张删、删整目录都走同一个 `delete()`。

**没动**：`ref` 仍取 DATA 绝对路径、`FileProvider`、回收站机制、`folder_index` 主键、`MediaCursor` 形状、缩略图/封面策略、UI 版式、依赖与 INTERNET 权限。

## 3. 没做 / 没采纳

1. **卡卷 MediaStore 键集分页当主源** —— SD4 §7.3 的建议本轮**不采纳**。理由：① 本机卡卷行 `_size` 整列 NULL（SD2 已记），拿不到 size 就无法与我们自己的过滤口径对齐；② 它只在"系统重建过索引"时可见（SD2 时是 0 行、SD4 时是 40,015 行），可见性不稳；③ 我们的 `media_index` 是权威，MediaStore 最多当快源（保留在 `scan.quick` 位置）。
2. **首扫 / 掉帧没有数字**：开工复测 `cat` 同一张图 100 次 = **2.14 s（≈21 ms/次）**，卡仍是 SD4 §5.1 描述的退化态，按当时约定不再取首扫类数字。
3. **DB 体积没量**：release 包不可 `run-as`，设备未 root，量不到 `gallery.db` 的实际字节数。
4. **`scanFolder` 兜底路径真机上不可达**：`dir_index` 覆盖全部 1,538 个目录，任何出现在文件夹页的目录都已有指纹行。该路径只有单测（`DirectScannerFolderTest`）覆盖。

## 4. 这一轮踩到的坑

### 4.1 release 包里 `Lg.i` 全是静默的

删除同步第一版只有 `Lg.i("SD3 media_index synced refs=…")`，装 release 后 logcat 里什么都看不到（`Lg.i/w` 非 DEBUG 不输出，只有 `Lg.e` 和 `Perf.mark` 可见）。验收必须靠 `Perf.mark`——已补 `index.delete`。**以后凡是"要拿证据"的动作，一律用 `Perf.mark`，不要用 `Lg.i`。**

### 4.2 本 ROM 上从网格按 BACK 会退到桌面

`input keyevent BACK` 在 GridActivity 上不是"回到文件夹页"，而是把整个任务退回桌面；脚本接着 `TapByText 'BIG10K'` 就在桌面上空找、白等 240 s。`scripts/sd1-baseline.ps1` 已加 `EnsureFolders`（每次 BACK 后确认前台是 FoldersActivity，不在就 `am start` 拉起）。

### 4.3 PowerShell 的 `$log += Mark | Select-String` 是假的

`Mark` 若返回"整块日志拼成的一个字符串"，`Select-String` 只会把整块当成一行返回；而 `$log += Mark | Select-String ...` 还会把 Mark 的全部行先塞进 `$log`、过滤结果直接丢掉——结果日志文件 300 KB 全是噪声。新脚本 `scripts/sd3-evidence.ps1` 里改成 `MarkWhere`（逐行过滤、只返回匹配行），并把这个坑写进了注释。

### 4.4 `.nomedia` 目录里的 150 张 jpg 不在索引里，这**不是**丢行

整卡核对：`find` 到 40,165 个 jpg + 20 个 mp4；其中 `DCIM/FGSD/NM01..NM30` 是语料里的 `.nomedia` 目录（每个 5 张 = 150 张）；40,165 − 150 + 20 = **40,035**，与 `media_index` 行数（删除前）逐行对上。验收"索引行数 = `find -type f`"必须先把 `.nomedia` 子树扣掉，否则会以为少了 150 行。

### 4.5 删一张图之后，那个目录还是会重扫一遍

删除会改目录 mtime → 下一次刷新对该目录走"单目录重扫"：`scan.stat dirs=1538 ... rescanned=1 reused=9999`（1,270 ms）+ `scan.index rows=9999`（553 ms）。`index.delete` 只保证"删完立刻一致"（不必等重扫），**不能省掉这次重扫**。1 万张的目录里删一张就付 ~1.8 s，这是目录指纹粒度的固有代价，SD6 若要压需换"目录内增量"。

### 4.6 删除验证误删了一张主存储截图

"全部照片"是跨卷的（内置 3 + 卡 40,014），第一次点删的是列表首项、属于内置存储，`images 40019 → 40018`。之后改在 `BIG10K`（纯卡卷）里复测：`index.delete refs=1 volumes=1`、目录张数 10,000 → 9,999、`find` 也是 9,999。以后做删除验证**只在纯卡卷目录里做**。

## 5. 风险

1. **整卷跳过依赖两个等式**：`dir_index` 指纹全等 **且** `Σ folder_index 张数 == countByVolume`。第二条是为"索引半残"兜底（SD4 §5.5 的 `aborted` 不落库已经挡了一半）。若某天有别的代码路径只改 `media_index` 不改 `folder_index`，跳过会一直命中、目录张数会长期偏差——任何新的索引写入点都必须同事务更新 `folder_index`。
2. **`countByVolume` 每卷一行 SQL 扫全表**：4 万行现在 ~10–20 ms，10 万行级别会变成每卷几十 ms，届时改成 `SELECT COUNT(*)` 走 `idx_media_time` 的覆盖扫描或维护计数表。
3. **`idx_media_time` 让写放大**：每个目录重扫要维护两条索引（folder + time），`scan.index rows=9,999` 只要 553 ms，可接受；但如果将来加更多二级索引，写库会先成为瓶颈。
4. **`syncMediaIndex` 在 IO 线程上串行**：删 50 张是一次 500 批的删除，很快；删 1 万张会是一串批删除，`DeleteEngine` 的进度回调需要跟上（本轮没验证大批量删除）。
5. **`verifyFast` 只认目录指纹**：卡上"只改文件内容不改文件名/大小"的替换（覆盖写入同 size）检测不到——这是 SD4 就有的已知边界，SD3 没有改进也没有恶化。

## 6. 交接给 SD5 / SD6

1. **缩略图可以直接取索引里的行**：`CardIndexPageSource` 出来的 `MediaItem` 已带 `thumbUri`（卡上为空、内置卷有），SD5 做缩略图落盘时不必再回头查 MediaStore。
2. **封面聚合现在是 DB 读不是扫卡**：`folder_index` 的 4 张封面 ref 直接存在库里，SD6 做封面落盘时按 `ref` 取图即可，**别再去扫目录**。
3. **别把"全部照片"再做成全量内存列表**：现在 `allPhotosSource` 是 `pageByVolume` 键集，滚动到 4 万张时是 200 页 SQL；若 SD5/SD6 需要"一次拿全"（比如批量预取封面），请走分页而不是 `rowsByVolume`。
4. **`loadIndex()` 只剩重扫路径用**：不要再在"进目录 / 全部照片"里调用它。

## 7. 复现命令

```powershell
cd F:\AndroidDev\projects\FastGallery
$env:JAVA_HOME='F:\AndroidDev\tools\jdk-17'

# 单测（85 例）
cmd /c "gradlew.bat :app:testDebugUnitTest"
# 打包 + 装机
cmd /c "gradlew.bat :app:assembleRelease"
F:\AndroidDev\sdk\platform-tools\adb.exe install -r app\build\outputs\apk\release\app-release.apk

# 打点开关（release 必须开，否则 Perf 不输出）
F:\AndroidDev\sdk\platform-tools\adb.exe shell setprop log.tag.FastGalleryPerf INFO

# SD3 取证（idx / all / fast 三个场景各 N 次）
.\scripts\sd3-evidence.ps1 -Runs 2 -OutDir F:\AndroidDev\logs\sd3
```

判读口径：

- `grid.cardIndex ... scanned=false ms=0–1` → 目录入口查表命中（**这是 SD3 的核心证据**）；
- `grid.cardIndex ... scanned=true` + `reason=miss` → 走了单目录兜底（真机上正常看不到）；
- `grid.firstPage ms=3x–5x items=200` → 首屏 200 张的耗时（目标 ≤300）；
- `grid.firstPage ... allPhotos=true` 后面**没有**新的 `scan.*` → "全部照片"没触发全卡扫；
- `scan.total ... fast=true reused=true` → 整卷跳过，`entries=0 quick=0` 表示连文件行都没读；
- `index.delete refs=N volumes=M` → 删除同步打到了索引。

证据目录：`F:\AndroidDev\logs\sd3\`（`idx-run1/2.txt`、`all-run1/2.txt`、`fast-run1/2.txt`）。

## 8. 交付状态

- 单测 `cases=85 / failed=0`（14 个 XML；SD4 为 75）；新增 `CardIndexPagingTest`（5 例，含"SQL 谓词 vs `MediaOrder.compare` 随机对照"）与 `DirectScannerFolderTest`（5 例）。
- APK 27.26 MB，SHA-256 `9F482A7B65148ECBFF40EA010AA0C367B282098C9134A9AF3AE6A13C837FAAFC`，已 `install -r` 装机（vc 14 / `0.11.4-sd3index`）。
- 真机已验证：`db.migrate from=4 to=5` 成功；二次冷启动整卷跳过；进入目录查表；删除同步打点；索引行数与 `find` 对账。
- 新增脚本 `scripts/sd3-evidence.ps1`（SD3 验收专用，避开 `sd1-baseline.ps1` 的 BACK/点击坑）。
- 欠账：首扫与掉帧（卡退化态）、DB 体积、`scanFolder` 兜底的真机用例、大批量删除（50 张以上）的端到端。
