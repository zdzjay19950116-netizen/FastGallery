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

## 6. 下一步（要你定，不建议我自作主张跳轮）

- **A 按计划走 SD3**（`media_index` 文件级索引 + 键集分页）：索引建好后首屏吃库，卡卷快源能不能用不再关键；但**第一次扫卡仍是 19 s**，T1 一样不达标。
- **B 先插 SD4 的"渐进发布"**：直扫走到一半就把已扫出的目录发上屏（依赖现有 `folder_index` 即可，不需要新表），第 1–2 秒就能看到目录，直接解决 T1 体验；SD3 再补文件级索引与整页分页。

我倾向 **B → A**：T1 是本轮唯一没打下来的用户可见痛点，而它不依赖 MediaStore，也不依赖新表。

---

## 7. 复现命令

```powershell
cd F:\AndroidDev\projects\FastGallery
.\scripts\sd1-baseline.ps1 -Scenario s1,s2,s34,s6,s7 -Runs 3 -OutDir F:\AndroidDev\logs\sd2
```

（日志里关注：`scan.quick` 行数（本机恒为 0，是"快源空转"的指纹）、`scan.gate waitMs`（串行证据）、`grid.cardScan hit=true`（复用证据）、`scan.merge quick/direct/merged`（去重等式）。）
