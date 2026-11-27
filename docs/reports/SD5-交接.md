# SD5 交接（缩略图：内嵌快路径 + 两段式）

- 版本：`0.11.5-sd5thumb` / versionCode 14
- APK SHA-256：`200873675B0636D271FA657A7A84B8A35E9FE75A7006618C4CA714AC443ADB29`（27.4 MB，已装机）
- 单测：**90 例 / 0 失败**（新增 `ThumbPhaseTest` 5 例）
- 证据：`F:\AndroidDev\logs\sd5j_cold\`（冷 L2）、`sd5j_warm\`（热 L2）、`sd5j_fmt\`（9 类格式，含截图）
- 设备：Lenovo TB128FU / Android 13 / 2000×1200 横屏 / 4 列 → `cellPx=498`，首屏可见 **8 格**

## 一、四条解码路径的命中率（SD5 语料：60 张 12MP + APP1 内嵌缩略图 240×320）

| 路径 | 何时命中 | 实测占比 |
|---|---|---|
| ① `resolver.loadThumbnail(thumbUri)` | 卡卷行 `thumbUri` 为空 | **0**（卡上不触发，符合 SD3 结论） |
| ② `ExifInterface.getThumbnail()` | JPEG 且短边 ≥ target/1.5 | phase1(px160) **100%**（16/16）；phase2(px498) **0%** |
| ③ `ImageDecoder` 降采样 | ②被拒或非 JPEG | phase2 **100%**（8/8）；格式样本多数走这里 |
| ④ `BitmapFactory inSampleSize` | ③解不动时的兜底 | 格式样本里出现 **2 次**（`bitmapFactory:2`） |
| 视频 | `thumbUri` 失败 → `VideoFrames.cover`（`videoGate` 1 并发、只对可见格） | 本轮无卡上视频，**未取数** |

phase2 为什么 100% 落到 ③：内嵌缩略图短边 240，`240×3 = 720 < 498×2 = 996`，按计划书"短边 ≥ target/1.5"判定"太糊"，转 ③ 整文件降采样。**这不是 bug，是规则命中**；想让平板 4 列也走 ②，只有两条路：把 ② 的阈值放宽（会牺牲清晰度），或让相机/语料的缩略图 ≥ 336 短边。

## 二、首屏与解码耗时

- **冷 L2 首屏（8 格，每次一份新目录，4 次）**：172 / 177 / 191 / 201 ms，中位数 **≈184 ms**（目标 ≤1.0 s）。独立探针复核：221 ms、`shown=8 wrongTag=0`。
- **热 L2（force-stop 后再进同一目录，2 次）**：**324 / 346 ms**，`decode` 条数 0（全 L2 命中），`shown=7/8`；那 1 格是下面第三节的 10bit AVIF。
- **phase1 `decodeMs`（纯解码）**：avg **7–9 ms**、median 8、p90 12–14 —— 目标 <25 ms **达标**。
  同期 `ms`（含等 `CardIo` 牌）avg 87–97 ms：卡仍处退化态（开+首读 ≈20 ms/次），phase1 是大头。
- **phase2 `decodeMs`**：**86 ms**（median 85 / p90 88；`exactGate` 1 并发串行，`ms` avg 431–441 ms）。这是 12MP 整文件降采样到 498 px 的真实成本，不是排队造成的。
- L2 命中率（热 L2 一次进场 24 次查询）：**22 命中 / 2 miss ≈ 92%**。

## 三、缓存体积（`thumb.stats` 快照）

- `cache/thumbs`：**1408 KB / 374 个**（上限 512 MB）
- `cache/thumbs_small`：**599 KB / 358 个**（上限 30 MB）
- `pinned=60~71`（每次进目录把窗口起 200 条钉住；当前目录只有 60~71 条，故全钉）

体积离上限极远，但样本只覆盖 6 个目录；**512 MB/30 MB 的实际淘汰行为没被压到过**。

## 四、未达标 / 待拍板

1. **10bit AVIF 白块**：`static_avif_10bpc.avif` 两段都 `thumb.fail`（`ImageDecoder` 与 `BitmapFactory` 都返回 null），网格上就是一格底色空白 —— 计划书要求"不许白块"。本 ROM 确实解不动 10bit AVIF（查看器同样打不开）。
   8 类格式（jpg / png / 静态 webp / gif / 静态 gif / apng / anim webp / 8bit avif 与 heic 路径）**全部正常**，`bitmapFactory` 兜底被正确用到。
   建议：加一个"无法解码"占位（新增一个 vector + 一条 `strings.xml`），需要你点头（超出原清单）。
2. **PSS 超预算**：首屏 185 MB、热 L2 161 MB（≤200 MB 达标）；但**连翻 10 屏到格式区后 305 MB**。原因待查（12MP 整文件解码 + `ImageDecoder` 中间缓冲 + 两套 L1 叠加最可疑）。
3. **"1 万张目录首屏 35 格"量不出来**：本机横屏 4 列只有 8 格。要么换手机（竖屏 5×7），要么把验收口径改成"每格平均耗时"。
4. **换列数不串键**：单测只验了键不相等；真机没有可靠的改列数入口（`spanPrefs` 在 `/data` 里，无 root 写不了）。

## 五、给 SD6 的输入

- 封面聚合别走扫卡：`FolderRepository` 已经有 `dir_index` + `folder_index` 的"整卷跳过"和 `cover.compose/cover.decode` 打点，SD6 直接换落盘即可。
- `ThumbnailLoader` 的 `pinned` / 双 L2 / 双 L1 都是可复用的范式，`setPinnedFolder` 已按"当前目录 ≤200"设计。
- 取 `thumbUri` 只对内置卷有效；卡卷仍然只能靠 EXIF / 整文件。

## 六、本轮踩到的新坑（下轮别重复）

1. `pm clear --cache-only` 在本 ROM 会挂死 adb（>5 分钟）；无 root、release 不能 `run-as`，**改 cache 只能靠换路径造冷键**（本轮造了 `SD5C/D/E/F/G`，每份 124 MB）。
2. `GridActivity` 没导出，`am start ... --es folder_path` 直接 `SecurityException`；只能点文件夹列表。
3. 文件夹列表记忆滚动位置且 1500+ 行：**先 60 次快速下扫回顶**再逐屏找；`SD5_FMT`（只有 avif/heic/gif）在列表里**不显示**，格式样本只能并进 `SD5`。
4. 热 L2 时首屏格子常早于 `trackFirstScreen` 注册就贴好图，Adapter 回调链路等不到 → 用 `probeFirstScreenFill` 直接扫子 View 的 `drawable + tag`，`thumb.firstOnScreen` 现在带 `shown/wrongTag`。
5. 解码失败在 release 是静默的（`Lg.w` 不给看）→ 新增 `thumb.fail`（带文件名/路径/phase）。
6. Gradle 守护进程会因本机提交内存吃紧而 **native OOM 崩**（`hs_err_pid*.log`）：`-Xmx3g/2g` 都起不来时用 `-Xmx1g -Dorg.gradle.workers.max=1 --no-parallel`。
7. 设备仍处于"常亮 + 30 分钟超时"（`svc power stayon true`、`screen_off_timeout=1800000`），需要还原时记得改回去；卡 `/storage/8348-141F` 还留着 `DCIM/SD5C..SD5G` 五份语料，可随时删。
