# SD1 基线报告（度量结果，未改任何业务逻辑）

> 写于 2026-11-27。本轮只做 SD1：加埋点、建语料、采基线。**没有改扫描算法、没有改缩略图、没有改封面并发、没有改 UI。**
> 打点包 `0.11.1-sd1perf` / `versionCode 14`，27.19 MB，SHA-256 `F7952F75F7DE9DC648F2B413FB973DF1C12FF6231AACC0853C6D55810E210D19`。
> 单测：`suite=8 / cases=53 / failed=0`。
> 原始证据全部在 `F:\AndroidDev\logs\sd1\`，采集脚本 `scripts\sd1-baseline.ps1`。

## 0. 一句话结论

**慢的 99% 是"同一张卡被反复全卡扫"，不是解码。**

进 1 万张目录花 18.9s，其中 `grid.cardScan`（全卡扫）18.8s、真正出首屏只占 130ms；60s TTL 内再进同一目录只要 **48–60ms**。首扫 18.7s、二次冷启动 18.7s（还是全扫）。而一旦两条路径同时扫卡，单次扫会从 18.7s 放大到 **103–135s**（5.5–7.2 倍）。

## 1. 环境与语料

| 项 | 值 |
|---|---|
| 设备 | Lenovo TB128FU，Android 13 / SDK 33，序列号 `HA1NTSJX` |
| 屏幕 | 2000×1200 横屏；网格 4 列（`cellPx=498`），文件夹页 3 列（`coverCellSize≈323`） |
| 卡 | `public:179,1` → `/storage/8348-141F`（119G，exFAT/FUSE） |
| 语料 | `/DCIM/FGSD/F0001..F1500`（各 20 张）+ `NM01..NM30`（`.nomedia`）+ `DEEP1..DEEP3/l1..l4` + `/DCIM/FGBIG/BIG10K`（10,000 张）+ `/Movies/FGSD_Video/V01,V02`（各 10 个最小 mp4）+ `/Android/data/com.x/`（应被挡） |
| 规模核对 | `entries=40,035`（40,015 图 + 20 视频）、`folders=1,506`；展示层 `folders=1,504 / images=40,015 / videos=0` |
| 语料脚本 | `F:\AndroidDev\testdata\sd1\sd1_corpus.sh`（设备上 `/data/local/tmp/sd1/`），整套约 46 分钟 |

## 2. 12+1 个打点落点

| 打点 | 落点 |
|---|---|
| `scan.stat` | `DirectScanner.scan`（新增 `ScanStats(total/walk/sniff/dirs/files/sniffed)` + 可选 `onStats`） |
| `scan.walk` / `scan.sniff` / `scan.aggregate` / `scan.persist` / `scan.total` | `FolderRepository.refreshVolumeInternal` |
| `folders.publish` | `FolderRepository.publish` |
| `grid.cardScan` | `GridRepository.cardItems`（hit、ms、items；命中时带 `ageMs`） |
| `grid.firstPage` | `GridViewModel`（原 `P3Perf` 改名） |
| `thumb.decode` / `thumb.l2hit` / `thumb.peak` | `ThumbnailLoader`（≥20ms 才记；L2 每 25 次命中一行；in-flight 峰值） |
| `cover.decode` / `cover.compose` | `CoverLoader`（≥20ms 或每 500 次累计） |
| `cover.requests` | `FoldersAdapter`（1s 窗口节流） |
| `folders.firstScreen` | `FoldersActivity`（原 `P2Perf` 改名） |
| `thumb.firstOnScreen`（第 13 个，§2 T5 需要，已向用户说明） | `GridAdapter` + `GridActivity.trackFirstScreenWhenLaidOut` |

开关：`adb shell setprop log.tag.FastGalleryPerf INFO`；`Perf.enabled == false` 时全部首行 return。

## 3. 8 场景 × 3 次基线

口径：同机、同手势、不预热；除 s1 外每次 `am force-stop`；取中位数。

| 场景 | 关键打点 | run1 | run2 | run3 | 中位 |
|---|---|---|---|---|---|
| **s1 首扫**（`pm clear` + 冷启动） | `scan.total`(卡) | 18,639 | 18,715 | 18,750 | **18,715 ms** |
| | `scan.walk` / `scan.sniff` | 6,464 / 12,024 | 6,592 / 11,974 | 6,611 / 11,989 | 6,592 / 11,989 |
| | `folders.firstScreen` | 255 | 264 | 246 | **255 ms**（`rows=0`，空态） |
| **s2 二次冷启动** | `folders.firstScreen` | 340 | 344 | 318 | **340 ms**（`rows=1506`，命中缓存） |
| | `scan.total`(卡，仍在全扫) | 18,796 | 18,688 | 18,746 | **18,746 ms** |
| **s3 进 1 万张目录（首次）** | `grid.firstPage` | 18,906 | 18,905 | 18,824 | **18,905 ms** |
| | `grid.cardScan`（hit=false） | 18,871 | 18,871 | 18,787 | 18,871 ms |
| | `thumb.firstOnScreen` | 18,963 | 18,961 | 18,882 | 18,961 ms（`cells=8`） |
| **s4 二次进同一目录（60s TTL 内）** | `grid.firstPage` | 58 | 48 | 60 | **58 ms** |
| | `grid.cardScan`（hit=true，`ageMs`） | 22,846 | 22,699 | 22,807 | — |
| **s5 1500 目录连续滑动** | 渲染帧数 | 1,618 | 1,610 | 1,603 | 1,610 |
| | gfxinfo 掉帧 | 98.21% | 0.56% | 0.81% | **0.81%**（run1 冷态异常） |
| | p50 / p99 | 34 / 40 | 27 / 29 | 27 / 29 | 27 / 29 ms |
| | `cover.requests`（累计） | 257 | 254 | 257 | ≈10 次/s（12 次/1.2s 窗口） |
| **s5-full 全量滚动**（220 次滑动，滑到列表末尾，未屏可见 `F0001`） | 渲染帧数 / 掉帧 | 9,046 / **0.20%** | — | — | p50 15 / p99 26 ms |
| | `cover.requests` 累计 | 1,496 | — | — | 每卡 1 次请求 |
| | `cover.decode` 累计 | **≥6,000** | — | — | 1,496×4≈5,984，吻合 |
| **s6 "全部照片"首屏** | `grid.firstPage` | 19,002 | 19,070 | 19,014 | **19,014 ms** |
| | `grid.cardScan`（hit=false） | 18,730 | 18,766 | 18,744 | 18,744 ms |
| **s7 内置卷增量刷新** | `scan.total volume=primary` | 244 | 245 | 219 | **244 ms** |
| | `folders.publish` | 1,504 目录 / 40,015 图 | 同 | 同 | 不变（内置卷 `entries=0`） |
| **s8 插拔卡后** | — | **未测** | | | `MEDIA_UNMOUNTED/MOUNTED` 是保护广播，`adb` 无法发送；只能人手插拔 |

补充单项：

- `dumpsys meminfo` 文件夹页静置 30s：**TOTAL PSS 96,264 KB ≈ 94 MB**（EGL mtrack 47.8MB、Native 15.3MB、Dalvik 8.7MB）。
- 极端并发（单次观测，非 3 次）：冷启动 3 秒内立刻点开 BIG10K —— `grid.cardScan ms=135,596`、`grid.firstPage ms=135,632`；另一例并发扫 `scan.total ms=103,478`（`walkMs=12,649` / `sniffMs=90,766`，sniff 从 12s 涨到 91s）。

## 4. 对照 §2 目标

| 编号 | 目标 | 实测 | 判定 |
|---|---|---|---|
| T1 | 首扫 ≤20s，且 3s 内先出部分目录 | 18.7s ✓；但首扫时首屏只有空态（`rows=0`），3s 内没有任何目录 | **半达标** |
| T2 | 二次冷启动 ≤3s 出全部目录、扫描不阻塞 | 340ms 出全量 ✓；但仍在全卡扫 18.7s，且扫描期间主线程不响应手势（见 §5.6） | **不达标** |
| T3 | 增量扫描 ≤2s | 未测（SD 卷增量未造；`s7` 只覆盖内置卷 244ms） | **待测** |
| T4 | 进 1 万张目录 ≤300ms | 18,905ms（冷）/ 58ms（TTL 命中） | **不达标**（63×） |
| T5 | 缩略图铺满 ≤1.0s、L2 命中 ≤150ms | `thumb.firstOnScreen` 18,961ms（跟在 cardScan 后面）；L2 命中样本未出现 | **不达标** |
| T6 | 封面首帧 ≤100ms、掉帧 ≤1% | `cover.compose` 15–27ms ✓；短滚 0.56%/0.81%、长滚 0.20% ✓（run1 冷态 98.21% ✗） | **基本达标，冷态需复测** |
| T7 | PSS ≤200MB | 94MB | **达标** |
| T8 | "全部照片"首屏 ≤1s | 19,014ms | **不达标** |

> T6 的 `cover.firstCard` 本轮没有单独实现（用 `cover.compose` + `cover.requests` 代替），SD6 若需要精确首帧，应补这个点。
> 红线"掉帧不许比 0.00% / p99 10ms 更差"在新语料下不适用：1500 目录的 p99 是 26–29ms。后续 A/B 一律以本报告的 `s5` 数字为基线。

## 5. 关键发现（SD2–SD6 直接照着做）

1. **首扫 18.7s 的构成**：`walk` 6.6s（1,536 目录）+ `sniff` 12.0s（40,035 个文件，≈0.30ms/个）+ `aggregate/persist` 各 <0.1s。**要压首扫，只能压 sniff（嗅探）**，`walk` 已经接近这张卡的 readdir 极限。
2. **二次冷启动还是全扫**：`lastRefreshAt` 只在内存里，进程一死就归零。目录能 340ms 出全量（有快照缓存），但那只是"先给你看旧数据"，后台照样全卡扫 18.7s。→ SD2 的核心就在这。
3. **进目录 18.9s 里，18.8s 是 `grid.cardScan`**，`grid.firstPage` 只比它多 130ms。也就是说"进目录慢"根本不是缩略图问题，是 `GridRepository` 在 60s TTL 过期后又全卡扫了一遍。→ SD3。
4. **TTL 命中只要 48–60ms**：说明扫完之后的筛选/分页/首屏链路没有瓶颈，全部优化都应该放在"别再重复扫"。
5. **并发是乘法不是加法**：两条路径同时扫同一张卡，18.7s → 103s/135s。所以 SD2–SD4 必须做"同一卷同一时刻只有一次扫"，否则改完 A/B 会互相打架。
6. **主线程会"假死"**：首屏已经画完（截图正常、封面都在），但 `InputDispatcher` 持续报 `not sending touch gesture ... because it is not responsive`，40 次连滑可渲染 **0 帧**；静置 150s 后才恢复。这是"滑动像卡死"的直接证据，也是 s5 一开始采不到样本的原因。**要在 SD2 里查清：扫卡期间到底谁在占主线程**（扫描在后台线程，但 `publish` 的 1,506 条 diff + 封面解码回主线程都可能是嫌疑人）。
7. **封面量确实大，但单张便宜**：全量滚动 1,496 个卡片 → **≥6,000 次解码**（每卡 4 张），热态 1–4ms/张、冷态 20–40ms/张；请求速率 ≈10 次/s（12 次/1.2s）。§1.4 的"6000 次"假设成立，但它不是卡顿主因——主因仍是扫描。
8. **"全部照片"= 卡卷全量**：内置卷扫出来 `entries=0`（0.24s），展示的 40,015 张全在卡上，所以"全部照片"首屏 = 又一次全卡扫（19.0s）。
9. **内置卷增量刷新很快**：push 一张图触发 ContentObserver → 防抖 → `refreshVolumeInternal(primary)` 全程 **219–245ms**，`folders.publish` 不变（primary 本来就 0 条）。
10. **最小 mp4 能被识别**：20 个 64 字节 mp4 全部计入 `entries`（40,035 而不是 40,015），说明嗅探路径对视频头判定正常。

## 6. 复现命令

```powershell
$adb = 'F:\AndroidDev\sdk\platform-tools\adb.exe'
& $adb shell setprop log.tag.FastGalleryPerf INFO

# s1：清数据后首扫（会掉权限，脚本里有重新授权）
& $adb shell pm clear com.fastgallery.local
& $adb shell pm grant com.fastgallery.local android.permission.READ_MEDIA_IMAGES
& $adb shell pm grant com.fastgallery.local android.permission.READ_MEDIA_VIDEO
& $adb shell appops set com.fastgallery.local MANAGE_EXTERNAL_STORAGE allow
& $adb shell am start -W -n com.fastgallery.local/.ui.folders.FoldersActivity
& $adb logcat -d -v time | Select-String 'FastGalleryPerf'

# 其余场景：scripts\sd1-baseline.ps1 -Scenario 's34,s5,s6,s7' -Runs 3 -OutDir F:\AndroidDev\logs\sd1
```

注意：

- `GridActivity` **没有 exported**，`am start` 会被判 `Permission Denial`，进目录只能像用户一样点卡片（脚本用 `uiautomator dump` 找文本中心再 `input tap`）。
- s5 滑动必须在"首扫落定 + 静置 150s 之后"做，否则手势会被 InputDispatcher 整段丢弃（实测 0 帧）。
- `screencap`/`uiautomator dump` 写到 `/sdcard` 会被 MediaStore 收成"内置卷 1 张图"，污染 `volumes`/总数，用完必须删掉并重扫内置卷。

## 7. 证据索引（`F:\AndroidDev\logs\sd1\`）

| 文件 | 内容 |
|---|---|
| `s1-run1..3.txt` | 首扫三例（含 `scan.total` / `firstScreen`） |
| `s2-run1..3.txt` | 二次冷启动三例 |
| `s34-run1..3.txt` | 冷进目录 + TTL 命中各三例（**s3/s4 的权威样本**，同进程连着量、无并发干扰） |
| `s3-run1..3.txt` | 早期 s3 三例（run3 = 68,414ms，并发下的离群值，用于说明放大效应） |
| `s5-run1..3[-gfxinfo].txt` | 40 次滑动三例（run1 冷态 98.21% 掉帧） |
| `s5-full[-gfxinfo].txt` / `s5-full-end.png` | 220 次全量滚动：掉帧 0.20%、`cover.decode ≥6,000`、`cover.requests` 1,496 |
| `s6-run1..3.txt` | 全部照片首屏三例 |
| `s7-run1..3.txt` | 内置卷增量刷新三例 |
| `discard\` | 早期失败样本（打点不输出、手势被丢弃、语料不全），**不要引用** |

## 8. 本轮没做 / 没测

- **s8 插拔卡后**：`MEDIA_UNMOUNTED`/`MEDIA_MOUNTED` 是系统保护广播，`adb shell am broadcast` 发不出去（`Permission Denial`）。只能人手拔插。这不影响 SD2–SD4 的验收口径，但 T5/T8 之后如果要做"插卡恢复"，得补一条人手步骤。
- **T3 增量扫描**：卡卷新增 100 张的 `scan.total` 没采（本轮只覆盖了内置卷增量）。
- **`cover.firstCard`**：未单独打点（T6 的"封面首帧"用 `cover.compose` 近似）。
- **`thumb.l2hit`**：三例样本里没有出现（说明这批场景没走到 L2 命中路径），SD5 需要重新设计场景来测 L2。
