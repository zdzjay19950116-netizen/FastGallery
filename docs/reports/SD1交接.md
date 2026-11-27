# SD1 交接单（下次开工先读这份）

> 写于 2026-11-27 17:10。SD1「度量与基线」已完成：埋点落地、测包出包装机、完整版语料（1500×20=3 万文件）已在卡上、8 场景基线已采（s8 客观不可测，原因见下）。
> **本轮到此为止，没有动 SD2。** 下次开工第一件事：读 `docs/reports/SD1-基线.md` 的 §5「关键发现」，然后只做 SD2。

## 0. 一句话现状

`0.11.1-sd1perf` / `versionCode 14`（临时测包）已装在 Lenovo TB128FU 上；**没有任何业务逻辑改动，只加了 13 个打点**；单测 `suite=8 / cases=53 / failed=0`。
基线结论：**进目录 18.9s 里有 18.8s 是全卡扫，TTL 命中只要 58ms**——后面几轮的目标就是把"重复全卡扫"干掉。

## 1. 本轮改了什么（全量清单）

| 文件 | 一句话 |
|---|---|
| `core/perf/Perf.kt` | 新建：`enabled` / `span` / `mark` / `nowMs`，关掉时首行 return 零成本 |
| `data/media/DirectScanner.kt` | 新增 `ScanStats` + 可选 `onStats` 回调（默认空，老调用不受影响），打 `scan.stat` |
| `data/repo/FolderRepository.kt` | `refreshVolumeInternal` 打 `scan.walk/sniff/aggregate/persist/total`，`publish` 打 `folders.publish` |
| `data/repo/GridRepository.kt` | `cardItems` 打 `grid.cardScan`（hit/ms/items/ageMs） |
| `ui/grid/GridViewModel.kt` | `P3Perf gridFirstPage` → `grid.firstPage` |
| `ui/grid/GridActivity.kt` | 新增 `gridOpenAtMs` + `trackFirstScreenWhenLaidOut`（post + 重试 3 次） |
| `ui/grid/GridAdapter.kt` | 新增 `thumb.firstOnScreen`（按 ref 集合判铺满） |
| `image/ThumbnailLoader.kt` | `thumb.decode`（≥20ms）/ `thumb.l2hit`（每 25 次）/ `thumb.peak` |
| `image/CoverLoader.kt` | `cover.decode`（≥20ms 或每 500 次）/ `cover.compose`，加 `decodeCount/decodedCount()` |
| `ui/folders/FoldersAdapter.kt` | `cover.requests`（1s 窗口节流） |
| `ui/folders/FoldersActivity.kt` | `P2Perf firstFrameDrawn` → `folders.firstScreen` |
| `app/build.gradle.kts` | `versionCode 14` / `versionName "0.11.1-sd1perf"` |
| `scripts/sd1-baseline.ps1` | 新建：s1/s2/s3/s4/s34/s5/s6/s7 采集脚本（s8 只打印说明） |
| `docs/reports/SD1-基线.md` | 新建：8×3 数据表 + T1–T8 对照 + 10 条发现 |

测包：`app/build/outputs/apk/release/app-release.apk`，27.19 MB，SHA-256 `F7952F75F7DE9DC648F2B413FB973DF1C12FF6231AACC0853C6D55810E210D19`，签名沿用 `keystore.properties`。

**代码尚未提交、未打 tag**（本轮是纯埋点，是否单独提一个 commit 由你定；建议 `sd1-perf` 一个 commit，方便 SD2 出问题时 `git diff` 对照）。

## 2. 卡上现在是什么状态（别重造语料，46 分钟）

```
/storage/8348-141F/
├── DCIM/FGSD/F0001..F1500/        各 20 张 2.8KB jpg（模板 tpl20）
├── DCIM/FGSD/NM01..NM30/          各含 .nomedia + 5 张（应整目录跳过）
├── DCIM/FGSD/DEEP1..DEEP3/l1/l2/l3/l4/   4 层嵌套，各 5 张
├── DCIM/FGBIG/BIG10K/             10,000 张 I00001.jpg…
├── Movies/FGSD_Video/V01,V02/     各 10 个 64 字节最小 mp4（能计数，不能播放）
├── Android/data/com.x/            5 张（应被 isBlockedDir 挡住）
└── .fgseed/seed.jpg               隐藏目录，不进扫描
```

核对数字：`entries=40,035`（40,015 图 + 20 视频）、`folders=1,506`、展示层 `folders=1,504 / images=40,015 / videos=0`。
语料脚本 `F:\AndroidDev\testdata\sd1\sd1_corpus.sh`（设备上 `/data/local/tmp/sd1/sd1_corpus.sh`），模板在 `F:\AndroidDev\testdata\sd1\{tpl20,tpl5,clip.mp4}`。

**要清语料**：`rm -rf /storage/8348-141F/DCIM/FGSD /storage/8348-141F/DCIM/FGBIG /storage/8348-141F/Movies/FGSD_Video`，然后 `content call --uri content://media` 让系统重扫（App 侧再点一次刷新）。

## 3. 基线数字（复测时对这张表）

| 场景 | 中位 |
|---|---|
| s1 首扫 | 18,715 ms（walk 6,592 / sniff 11,989） |
| s2 二次冷启动 | 首屏 340 ms，但仍在全扫 18,746 ms |
| s3 进 1 万张目录（冷） | 18,905 ms（cardScan 18,871） |
| s4 同目录 TTL 命中 | **58 ms** |
| s5 1500 目录滚动 | 掉帧 0.81%（0.56/0.81/98.21 三例），p99 29ms；全量滚动 0.20%、p99 26ms |
| s6 全部照片首屏 | 19,014 ms |
| s7 内置卷增量刷新 | 244 ms |
| s8 插拔卡 | 未测（保护广播） |
| PSS | 94 MB |

**红线更新**：老基线"0.00% / p99 10ms"是 iQOO 上 4000 张的库，不适用当前 1500 目录 × 3 万文件。SD2 之后的 A/B 一律拿本表 s5 的数字比，比"0.81%"更好才算没退步。

## 4. 下一轮（SD2）起点建议

SD2「卡卷快源：先出目录，再后台补齐」要解决的三个事实：

1. 二次冷启动 `folders.firstScreen` 340ms 其实已经"够快"，但它靠的是内存快照缓存；**真正的问题是后台还在全扫 18.7s**，而且扫的时候主线程会假死（`InputDispatcher` 丢手势，实测 40 连滑 0 帧）。
2. 首扫时首屏只有空态（`rows=0`），3s 内一个目录都不出 → T1 的"3s 内先出部分目录"要靠"边扫边发"。
3. 并发扫同一张卡会把 18.7s 放大到 103–135s，**SD2 必须加"同卷串行"约束**，否则 A/B 数据会自相矛盾。

建议 SD2 第一件事：先确认"扫描期间谁在占主线程"（`publish` 的 1,506 条 diff？封面解码回主线程？），这条不查清，SD2 只把目录变快，卡顿感依旧。

## 5. 踩过的坑（照着避，别再交学费）

1. **`GridActivity` 没 exported**：`am start` 必被判 `Permission Denial: not exported from uid`，进目录只能 `uiautomator dump` 找文本 + `input tap`（多卷分组会把 SD 分组推到屏外，脚本里加了"找不到就上滑一屏"）。
2. **`logcat -c` 之后必须核验真的空了**，否则 `WaitForLog` 会命中上一轮残留的同一行，整段计时全错（脚本里 `ClearLog` 会重试 5 次直到 ≤2 行）。
3. **`pm grant POST_NOTIFICATIONS` 会抛 SecurityException**（App 没声明该权限），脚本已删掉这一步。
4. **`pm clear` 后要重授权**：`READ_MEDIA_IMAGES` + `READ_MEDIA_VIDEO` + `appops set ... MANAGE_EXTERNAL_STORAGE allow`。
5. **首扫期间主线程不响应手势**，`input swipe` 会被整段丢弃（40 次连滑渲染 0 帧）。s5 的正确做法是"首扫落定 → 静置 150s → 再滑"，且**滑动期间不要反复 `logcat -d`**（几 MB 的 dump 会把 adbd/设备压住，反而更滑不动）。
6. **`screencap` / `uiautomator dump` 存 `/sdcard`** 会被 MediaStore 收成"内置卷 1 张图"，`volumes` 变 2、总数变 40,016，污染基线；用完立刻删并重扫。
7. **旧进程会"打点突然不输出"**：force-stop 重启后的新进程正常。所有被测量场景都先 `am force-stop`；s4 依赖同进程热缓存，所以 s4 必须紧接 s3（脚本里合并成 `s34` 一次跑完）。
8. **最小 mp4 头别写错**：必须是 `[00 00 00 1C]['ftyp']['isom'][minor]['isomiso2mp41']`，第一版把 size 写到 offset 0 覆盖了 `ftyp`，20 个视频全被嗅探成 UNKNOWN。
9. **`ffmpeg` 本机/设备都没有**，视频语料是手工 64 字节 mp4（能计数、不能播）。
10. **`logcat` 里 `not responsive` 是判断"能不能滑"的直接信号**，比看帧数可靠；但不要用它做高频轮询（会加重负担）。

## 6. 复测流程（5 条命令）

```powershell
cd F:\AndroidDev\projects\FastGallery
.\gradlew.bat :app:testDebugUnitTest        # 先确认 53 例绿
.\gradlew.bat :app:assembleRelease          # 出包
& 'F:\AndroidDev\sdk\platform-tools\adb.exe' install -r app\build\outputs\apk\release\app-release.apk
& 'F:\AndroidDev\sdk\platform-tools\adb.exe' shell setprop log.tag.FastGalleryPerf INFO
.\scripts\sd1-baseline.ps1 -Scenario 's34,s5,s6,s7' -Runs 3 -OutDir F:\AndroidDev\logs\sd2
```

（脚本对 SD2 也适用：它是"关掉打点时零成本"的埋点，改完只要数字变好，点还在。）
