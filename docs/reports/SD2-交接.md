# SD2 交接（卡卷快源 + 双源合并 + 同卷串行）

> 对应计划：`docs/plan/极速图库-SD卡性能优化计划书.md` §4.2（SD2）
> 基线：`docs/reports/SD1-基线.md`；上文：`docs/reports/SD1交接.md`
> 测包：`app-release.apk` 27.21 MB，SHA-256 `1BE8D15138D30B73131CDCFEAEC78B5303F0F056D01BB7B9BBF305A56334E7A5`，vc 14 / 0.11.2-sd2fast
> 证据：`F:\AndroidDev\logs\sd2\`

---

## 1. 一句话结论

**代码全做了、单测全绿、进目录和"全部照片"都提速到毫秒级；但"卡卷 MediaStore 快源"在这台机器上一行也读不到**（MediaProvider 对第三方应用隐藏可移动卷），所以 SD2 计划书里那个 "3 秒首屏" 目标**没有达成**，原因不在代码，在这个 ROM。

| 场景 | SD1 | SD2 | 结论 |
|---|---|---|---|
| s1 清数据首扫：首次发布（1504 目录） | 18,639 ms（同脚本原始日志） | 18,947 / 18,967 / 18,980 ms（中位 **18,967**） | 不变 |
| s2 二次冷启动首屏（吃库，1504 目录） | 340 ms | 300 / 372 / 324 ms（中位 **324**） | 不变（本来就快） |
| s2 后台全扫 | 18,746 ms | 18,462 / 18,480 / 18,572（中位 **18,462**） | 不变（SD4 的活） |
| s3 进 BIG10K 首屏 | 18,905 ms | 39 / 46 / 38 ms（中位 **39**） | ✅ **T4（≤300 ms）** |
| s4 TTL 内二次进同目录 | 72 ms | 58 / 67 / 61 ms（中位 **61**） | ✅ |
| 扫卡进行中进 BIG10K | 无数据（会并发再扫 → 103–135s 放大） | 14,941 ms（等锁 + 复用，**没有第二次全扫**） | ✅ 串行生效 |
| s6 全部照片首屏 | 19,014 ms | 323 / 322 / 319 ms（中位 **322**） | ✅ **T8（≤1 s）** |
| s7 内置卷增量刷新 | 244 ms | 237 / 237 ms | 不变（没碰这条路径） |
| PSS | 94–105 MB 量级 | **106.8 MB** | 没有变坏 |
| 单测 | 53 例 | **60 例 / 0 失败**（+7 例合并去重） | ✅ |

进目录与全部照片的提速**不是靠 MediaStore**，是靠把"文件夹页的启动全扫"和"网格页的再次全扫"合并成同一份结果（`VolumeScanGate`）：扫完之后 60 秒内进目录直接复用，所以 18.9 s → 39 ms。

---

## 2. 改了什么

| 文件 | 改动 | 为什么 |
|---|---|---|
| `data/media/VolumeInfo.kt` | 新增 `mediaStoreVolumeName`（小写卷名），由 `StorageVolume.getMediaStoreVolumeName()` 取，取不到退 `uuid.lowercase()` | 拼 MediaStore 集合 URI 必须用小写卷名；大写会抛 `Volume ... not found`（实测） |
| `data/media/MediaEntry.kt` | 新增 `path` / `thumbUri`（默认 null） | 双源合并要"小写全路径"当键；`thumbUri` 留给 SD5 |
| `data/media/MediaItem.kt` | 新增 `thumbUri`（默认 null，本轮无消费方） | 让内容 URI 一路带到网格层，SD5 不用再改构造点 |
| `data/media/MediaStoreSource.kt` | 查询扩到卡卷：projection 加 `DATA`；卡上 `ref` = 绝对路径、`thumbUri` = content URI；视频带 `DURATION`；新增 `ms.query` 打点 | 删除/FileProvider/查看器只认绝对路径，一行不改 |
| `data/media/MediaStoreSource.kt` | `size<=0` 改为"只丢弃**明确为 0**的行"，NULL 放行 | 实测卡卷 40,015 行 `_size` **整列 NULL**，旧规则把整卷滤成 0（见 §3） |
| `data/media/EntryMerger.kt`（新） | 纯函数：快源与直扫按小写全路径合并，MediaStore 行优先 | §4.2 第 3 条，抽纯函数才好单测 |
| `data/media/VolumeScanGate.kt`（新） | 每卷一把 `Mutex` + 最近一次结果（60 s 可复用），锁内二次判断 | SD1 §4.3 要求；实测并发会把 18.7 s 放大到 103–135 s |
| `data/repo/FolderRepository.kt` | `refreshVolumeInternal` 两段式：段 1 卡卷快源 → 聚合 → 立刻 publish（`fromCache=true`，不写库，只挂内存覆盖层）；段 2 直扫（走 gate）→ 与段 1 合并 → 写库 → 摘覆盖层。段 1 为 0 行不发布空态；段 2 也空才走空态；段 2 空但段 1 有行时**不写库**（避免把已显示的目录清空） | §4.2 全部要求 |
| `data/repo/GridRepository.kt` | `cardItems` 改 `suspend`，改走 gate（同卷串行 + 60 s 复用），删掉自带的 `cardScans`；`toMediaItem` 带 `thumbUri` | 两条路径共用一次扫描 |
| `core/ServiceLocator.kt` | 注入**同一个** `VolumeScanGate` 给两个 Repository | 不共享实例串行就不成立 |
| `app/build.gradle.kts` | `versionName = 0.11.2-sd2fast`（vc 仍 14，15 留给 SD7） | |
| `app/src/test/.../EntryMergerTest.kt`（新） | 7 例：大小写去重、快源优先、直扫补 path、空表直通、视频时长、快源内部去重 | |

数据处理顺序（卡卷）：`段1 快源` → 覆盖层立即上屏 → `段2 直扫` → `EntryMerger.merge` → `FolderAggregator` → `persistFolders` → 摘覆盖层 → 再 publish（`fromCache=false`）。

---

## 3. 关键发现：本机卡卷 MediaStore 对第三方不可见（5 组证据）

| # | 实验 | 结果 |
|---|---|---|
| 1 | `adb shell content query --uri content://media/8348-141f/images/media` | **40,015 行** |
| 2 | 应用内同一 URI、只取 `_id`、不带排序（临时探针） | **0 行** |
| 3 | 应用内 `content://media/external_primary/images/media`（同代码同权限） | **1 行**（临时塞一张测试图）→ 查询本身、URI 拼接、权限都对 |
| 4 | 改 appops：`MANAGE_EXTERNAL_STORAGE` allow→ignore、`READ_EXTERNAL_STORAGE` allow | 仍 **0 行** |
| 5 | 重启 `com.google.android.providers.media.module` 进程 | 仍 **0 行** |

结论：这台 ZUI/Lenovo 定制的 MediaProvider **不把可移动卷的行给第三方应用**（且用"返回空"而不是抛权限异常，静默降级）。同型号真机上快源同样空转 —— 所以计划书"卡卷也查 MediaStore"的前提在这台机器上失效。

顺带发现：这 40,015 行的 `_size` **整列是 NULL**（adb 拷进去、由系统扫描入库的文件没填 SIZE）。旧代码 `size<=0 continue` 会把整卷滤空，本轮改成"只丢弃明确为 0 的行"，并把 `nullSize` 打进 `ms.query`。

---

## 4. 没做 / 做不到（说清楚，避免误判）

1. **T1「清数据 + 插卡 3 秒出目录」未达标**：快源 0 行 → 只能等直扫 18.9 s。SD2 只把"首次发布"稳定在 18.97 s，没有更快。
2. **二次冷启动后台仍全扫 18.5 s**、首扫期间没有任何进度提示：这是 SD4（渐进发布 + 增量扫描）的活，本轮刻意不做。
3. **内置卷目视回归没跑**（9 类格式 / 删除 / 回收站）：内置卷当前 0 张图，删链路与查看器代码一行未改；`MediaStoreSource` 的内置卷分支只多了 `DATA`/`path`/NULL-size 三处，靠 60 例单测兜底。建议放 SD7 统一做。
4. **"首扫期间主线程假死"未复现**：`debuggerd -b` 需要 root（被拒）。改用 `dumpsys gfxinfo`：扫卡期间连滑 12 次 → **244 帧 / janky 8.6% / P90 28 ms**，`Number Slow UI thread: 8`。没有复现"40 连滑 0 帧"。另发现：**SD1 表里的 T1=149,523 ms 是 40 次滑动循环本身的耗时（40×3.7 s≈148 s），不是 App 出目录的时间**——SD1 原始日志 `s1-run1.txt` 里同样只有一次 18.64 s 扫描 + 一次发布。这条口径要更正。
5. **s8（插拔卡后）仍无法用 adb 测**，同 SD1。

---

## 5. 风险

- **覆盖层只在内存**：段 2 失败（权限被撤销 / IO 报错）时留着 MediaStore 推出来的目录，进程重启即丢，下次冷启动会回到库里那份（可能为空）。
- **60 s TTL 会显示旧张数**：扫完之后 60 s 内卡上被改（复制/删除），进目录看到的是旧结果，直到下一次刷新或 TTL 过期。
- **NULL-size 放行**：卡卷上真 0 字节的空文件若 `_size` 是 NULL 也会被计数（本机整列 NULL 时无法区分）；只影响张数 ±几张，封面解码会落空占位。
- **进目录会在扫卡期间等锁**：实测等 14.9 s（等同于扫完），比 SD1 的"再扫一趟 18.9 s + 放大到 103 s"好，但 15 秒没有任何提示，观感差 —— SD4 必须补进度。

---

## 6. 下一步（已定：B → A）

- 用户已定：**下一轮先做 SD4**（渐进发布 + 增量 + IO 配额），SD3（文件级索引 + 键集分页）后置。
- 理由：T1「3 秒内先出部分目录」是本轮唯一没打下来的用户可见痛点，而它不依赖 MediaStore（本机快源已确认不可用）。
- 代价要说清：SD4 的**渐进发布**本身不需要新表，但 SD4 的**增量扫描**按计划书 §4.4 依赖 `dir_index` 与 `media_index`（这两张表本来排在 SD3）→ 跳级意味着 SD4 要自己建表，细节见 §8.2 第 1 条。
- 给 SD4 的开工交接见下面 **§8**。

---

## 7. 复现命令

```powershell
cd F:\AndroidDev\projects\FastGallery
.\scripts\sd1-baseline.ps1 -Scenario s1,s2,s34,s6,s7 -Runs 3 -OutDir F:\AndroidDev\logs\sd2
```

（日志里关注：`scan.quick` 行数（本机恒为 0，是"快源空转"的指纹）、`scan.gate waitMs`（串行证据）、`grid.cardScan hit=true`（复用证据）、`scan.merge quick/direct/merged`（去重等式）。）

---

## 8. 交接给 SD4（下一轮开工照这个走）

> 这份是给**下一轮会话**看的：SD2 已经铺了什么、SD4 的六件事落在哪个文件、哪些坑不能踩、数字拿什么当 A/B 基线。

### 8.1 SD2 已经铺好的地基（别重复造）

| 部件 | 位置 | SD4 怎么用 |
|---|---|---|
| `VolumeScanGate` | `data/media/VolumeScanGate.kt`（`scan()` 在 :43） | 卡卷直扫**一律从这里进**（同卷串行 + 60 s 结果复用）；改 `DirectScanner` 时不要绕过它另起一路扫 |
| `quickOverlay` + `applyQuickOverlay()` | `FolderRepository.kt:95`（字段）、`buildSnapshot` 前调用 | **"先发一半、不写库"的现成机制**。渐进发布可以直接套：扫到 N 个目录就更新覆盖层 → `publish(fromCache=true)`；扫完再 `persistFolders` 落库并摘掉覆盖层 |
| `refreshVolumeInternal` 两段式 | `FolderRepository.kt:301` | 渐进发布的 200 ms 节流发布就加在**段 2 直扫循环**里；段 1 快源在本机恒空，不要指望它 |
| `Perf` 打点 `ms.query` / `scan.quick` / `scan.merge` / `scan.gate` | `MediaStoreSource` / `FolderRepository` / `VolumeScanGate` | 改扫描器时**别删** `scan.walk` / `scan.sniff`，A/B 要同一口径；新增点（如 `CardIo.peak`）要写进交接 |
| `MediaEntry.path` / `thumbUri`、`MediaItem.thumbUri` | 已就位 | 写索引时直接带 `path`，不要再加同义字段 |

### 8.2 SD4 六件事的落点

1. **目录级增量（跳级代价，必须自己建两张表）**
   - `dir_index(volumeId, path, mtime, fileCount, dirCount, lastScanAt)`，主键 `(volumeId, path)`；
   - `media_index(volumeId, path, size, modified, mime, folderPath)`，主键 `(volumeId, path)` —— 只存"要不要 sniff"的最小集合；
   - 迁移写进 `data/db/GalleryDatabase.kt`（plan §8 有位置），必须"旧库原地升级、空表现建"两条都测；**不许 drop `folder_index`**。
   - 坑（plan 已注、这台机器同样适用）：exFAT 目录 mtime 精度 2 s、"原地改内容不改 mtime" → 必须**同时**校验 `fileCount` 与 `dirCount`；保留"重建索引"全量复核入口（`lastFullScanAt`）。
2. **`VolumeEntity.lastScanAt` 用起来**：现在这个字段每次刷新都会被写成"刷新时间"，要让"指纹校验通过"也算一次写入，否则 `now - lastScanAt < 10min` 这个窗口永远命中不了。冷启动走"只 readdir 不 stat"时要和全量扫描分开记日志。
3. **渐进发布 + 进度**
   - `FoldersUiState`（`FoldersUiState.kt:21`）加 `scanProgress`；扫描侧每 200 ms 节流发布一次；结束/失败/拔卡立刻清空。
   - UI 只加"顶部一条细进度条 + 正在扫描 SD 卡 · 已发现 N 个文件夹"，**不改版式**（SD4 红线）。
   - 坑：`scripts\sd1-baseline.ps1` 的 s34/s6 是靠卡片文字（`BIG10K`、`全部照片`）定位点击的，进度条别做成能挡点击的全屏层。
4. **`CardIo` 配额**（新建 `data/media/CardIo.kt`）：卡卷"扫描 1 / 缩略图 2 / 封面 2 / 预取 1"，**总 in-flight ≤4**；`ThumbnailLoader` / `CoverLoader` / `DirectScanner` 全部从它取令牌；打 `CardIo.peak` 证明峰值 ≤4。
   - 本轮**只装令牌、不改解码算法**（封面落盘/限流是 SD6 的活，别越界）。
5. **线程优先级 + yield**：`DirectScanner.scan`（`DirectScanner.kt:38`）降到 `Process.THREAD_PRIORITY_BACKGROUND`，每 50 个目录 `yield()`；`shouldStop` 语义（拔卡/取消）不能变。
6. **`FolderAggregator.aggregate`（:34）单遍取 top4**：输出必须与旧实现**逐字段一致**，补一个"新旧实现对照"单测（随机 1000 个目录 × 4 封面）。

### 8.3 不能破坏的东西（SD4 回归红线）

- **删除链路**：`ref` 仍是绝对路径；`DeleteEngine` / `FileProvider` / 查看器一行不改。
- **`VolumeScanGate` 的复用语义**：`GridRepository.cardItems`（:206）靠它"扫完 60 s 内复用"。渐进发布若改变"何时算扫完"，要同步 gate 落结果的时机，否则进目录会拿到半份结果。
- **"段 2 空但段 1 有行 → 不写库"**：SD2 定下的规则，别在增量里改成照写，否则一次权限异常就能把目录清空。
- 60 例单测继续全绿；掉帧红线（同手势 A/B，不许比基线更差）；不出 INTERNET；不加常驻 Service；不改分页键。

### 8.4 采集脚本要同步（不然数字会"看起来变好"）

- s1/s2 的"刷新完成"信号是 `folders.publish fromCache=false`。渐进发布会**多出多次** `fromCache=true`（脚本不会误判）；但如果你扫完时不再发 `fromCache=false`，脚本会等满 420 s。**改发布口径必须同时改脚本**。
- 建议新增两个场景：`s9`（指纹命中的二次冷启动，验 `scan.total ≤5 s`）、`s10`（新增 100 张后增量，验 `≤2 s`）。

### 8.5 SD4 的 A/B 基线（本轮数字，直接拿去比）

| 指标 | 本轮值（中位） |
|---|---|
| `scan.total`（卡卷全扫） | 18.4–19.0 s（walk 6.6–6.7 s / sniff 11.8–12.0 s） |
| 首屏出 1504 目录（吃库） | 324 ms |
| 进 BIG10K 首屏（复用） | 39 ms |
| 全部照片首屏 | 322 ms |
| PSS | 106.8 MB |
| 单测 | 60 例 / 0 失败 |

注意：**"只 walk 就要 6.6 s"** —— 所以 T3「新增 100 张 ≤2 s」不可能靠"扫一遍再算差"，只能靠"只 readdir 少数目录 + 命中 `media_index` 不 sniff"；这条要当成 SD4 的设计前提。

### 8.6 开工第一步（沿用前两轮的协议）

读 plan §4.4 + 本交接 → 出"新建/修改文件清单（每条一句话）"→ 等用户回"可以"→ 再动代码 → 收尾 `commit` + `tag sd4-inc`、更新 `docs/progress.md`、写 `docs/reports/SD4-交接.md`。

---

## 9. 接力：SD4 → SD3（B → A 的第二棒）

用户已确认这个顺序：**先 SD4（渐进发布 + 增量 + IO 配额），完了交给 SD3（文件级索引接分页）**。可以，但 SD4 建表时要按"SD3 能直接续用"的形状建，否则 SD3 还得再做一次数据库迁移。

### 9.1 给 SD4 的表形状约束（照这个建，SD3 就不用迁移）

- `media_index`：主键 `(volumeId, path)`；字段 `folderPath / size / modified / mime / isVideo / durationMs / thumbUri(可空)`。
- 必须建这条索引：`(volumeId, folderPath, modified DESC, path)` —— SD3 的键集分页要 `(modified, path)` 二元组，**path 必须进排序**，否则同一秒内的多张图会漏/重。
- `dir_index`：主键 `(volumeId, path)`；字段 `mtime / fileCount / dirCount / lastScanAt`。
- 不要为了 SD4 的增量顺手改 `MediaCursor` / 分页键 —— 那是 SD3 的活（SD4 红线也这么写）。

### 9.2 SD3 接手时只做这四件

1. `GridRepository` 卡分支从"内存全表 filter + 分页"改成 `media_index` 键集分页（`MediaCursor(modified, sortId, ref)` 形状不变，SD2 没动过它）。
2. 索引未命中的目录（新建目录 / 增量漏扫）→ 只对该目录用 `DirectScanner` 兜底扫一遍并写回 `media_index`，**不是整卷扫**。
3. "全部照片"卡分支同源走索引（保持 T8 ≤1 s，且内存不随卡张数增长）。
4. 验收：进 1 万张目录 `grid.firstPage` 保持 ≤300 ms、PSS 不涨、单测全绿。

### 9.3 一句话分工

SD4 负责"**表里有、更新得快**"；SD3 负责"**查询走表、内存不膨胀**"。SD5/SD6（缩略图/封面）和删除链路两边都别碰。
