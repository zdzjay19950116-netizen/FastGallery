# FastGallery 进度记录

> 每阶段收尾追加一段：做了什么 / 没做什么 / 遗留问题 / 下一步。新会话开工前先读这份文件。

## P1 环境 + 工程骨架 + 格式验证（2026-11-26）

### 做了什么

- 开发环境部署到 `F:\AndroidDev`（便携式，不污染系统）：
  - JDK 17：`F:\AndroidDev\tools\jdk-17`（Microsoft OpenJDK 17.0.21.1）
  - Gradle 8.14.3：`F:\AndroidDev\tools\gradle-8.14.3`（wrapper 的 distributionUrl 已改为腾讯镜像，GitHub 直连不通）
  - Android SDK：`F:\AndroidDev\sdk`（platform-tools 37.0.3、platforms;android-36、build-tools;36.0.0、emulator、system-images;android-36;google_apis;x86_64）
- 工程：`F:\AndroidDev\projects\FastGallery`，单 module，包名 `com.fastgallery.local`
- 骨架内容：
  - `FastGalleryApp`（实现 `SingletonImageLoader.Factory`，全局唯一 ImageLoader）
  - `image/FastImageLoader.kt`（解码器注册顺序写死：AnimatedAvifDecoder → HeifDecoder → GifDecoder → AnimatedImageDecoder）
  - `src/debug/formatlab/FormatLabActivity.kt`（仅 debug 的格式验证页，6 个样本，动图可点暂停/继续）
  - `src/main/AndroidManifest.xml`：**没有 INTERNET 权限**，读取权限按 API 30/33/34 分档，另有 `MANAGE_EXTERNAL_STORAGE`（P6 才用）
- 样图：`F:\AndroidDev\testdata\format-samples`（同一份拷进 `app/src/debug/assets/samples`）
  - `static_avif.avif`（720×540，1 帧）
  - `static_avif_10bpc.avif`（1204×800，10bit，取自真实样本，专门压 libheif 高位深路径）
  - `anim_webp.webp`（480×360，24 帧）
  - `anim_avif.avif`（480×360，24 帧，brand=`ftypavis`）
  - `anim_apng.png`（480×360，24 帧）
  - `static_heic.heic`（720×540，HEVC）
- 构建通过：`assembleDebug` → `app-debug.apk` 57.34MB（debug、3 个 ABI、带 symbol 的状态）

### 与计划书的偏差（P1 定版，后续不再改）

2026 年的库生态已经抬到 `compileSdk 37`，而 SDK Manager 里没有 `platforms;android-37`（只有 37.2），所以**坚持 compileSdk/targetSdk 36**，把依赖压到匹配 36 的版本：

| 依赖 | 计划书写的 | 实际定版 | 原因 |
|---|---|---|---|
| AGP | 8.x | 8.13.2 | 与本机 Gradle 8.14.3 匹配 |
| Kotlin | 2.x | 2.2.21 | K2 稳定版 |
| Coil | 3.x | **3.4.0** | 3.5.0 起要 compileSdk 36 尚可，3.6.x 已要 37；取 3.4.0 与 AVIF 库自身依赖一致 |
| AVIF 解码 | avif-coder-coil 2.x | **avif-coder-coil 2.2.1** | 这是 Coil 3 版（3.0.0 要 compileSdk 37，用不了） |
| APNG4Android | 3.x | 3.0.5 | apng/awebp/gif 三件套都在 Maven Central（不用 JitPack，GitHub 直连被墙） |

`avif-coder-coil 2.2.1` 里同时有 `HeifDecoder`（静态 AVIF/HEIC）和 `AnimatedAvifDecoder`（动图 AVIF，brand `ftypavis`），**动图 AVIF 不需要另外找库**——计划书 §15 担心的"动图 AVIF 生态不成熟"这一条风险可以先降级。

### 没做什么 / 遗留

- 真机（国产 ROM）上的同样验证还没做：模拟器是原生 AOSP，ROM 的系统解码/权限差异只有真机能暴露。**这一项不阻塞 P2，但 P7 之前必须补。**
- 网格/索引/缩略图一律没动（属于 P2/P3）。
- release 签名、R8 没动（P8）。

### 运行验证结果（M1 已达成）

API 30 / 33 / 36 三台 AVD 上，6 个样本全部解码成功，三类动图都在播（截图里帧号在推进）。明细见 `docs/P1-格式验证报告.md`，截图在 `docs/screen/`。

顺带确认的结论：
- `avif-coder-coil 2.2.1` 一个库覆盖静态 AVIF / 10bit AVIF / 动图 AVIF / HEIC
- 动图 WebP 在 API 30 就能靠系统 `ImageDecoder` 播，不需要 awebp 兜底
- APNG 只能用 APNG4Android 直连（Coil3 侧要自己写 Fetcher，留给 P3）

### 下一步

1. 进 P2 前，先用真机把 `app-debug.apk` 装一次，确认 FormatLab 6 个样本同样全 ✅。
2. P0 的《行为规格表》Q1–Q14 仍是空的——只影响 UI 细节，P2 数据层不受影响，但 **P3 做网格前必须填完**。
3. P2 开工时新开会话，带上本文件 + `docs/P1-格式验证报告.md` + 仓库路径 + §17.2 任务卡。

---

## P2 卷枚举 + MediaStore 索引 + SD 直扫 + Room 缓存 + 文件夹页（2026-11-26）

### 做了什么

- 数据层
  - `data/media/VolumeEnumerator`：`StorageManager` 枚举卷，uuid 做稳定 key（内置卷固定 `primary`），只保留已挂载且目录存在的卷，内置卷排最前
  - `data/media/MediaStoreSource`：逐卷查 Images（`RELATIVE_PATH` 分组，不用 BUCKET_ID），排序 `DATE_MODIFIED DESC`；**0 字节行过滤**（模拟器上实测系统会把 `zero.jpg` 入库）
  - `data/media/DirectScanner`：可移动卷递归直扫，跳过 `.nomedia`/隐藏目录/`Android/data`/`Android/obb`/0 字节；扩展名初筛 + 魔数复核；深度上限 12；不跟随符号链接
  - `image/FormatSniffer`：JPEG/PNG/GIF/WEBP/BMP/AVIF/HEIC 魔数判定（含 `ftypavis` 动图 AVIF、`ftypheic`）
  - Room v1：`folder_index`（主键 `volumeId+path`，含 `coverRefs`/`videoCount` 预留）+ `volumes`
  - `data/repo/FolderRepository`：冷启动先读缓存渲染 → 后台全量 → 只 diff 变化项写库；ContentObserver 300ms 防抖只重扫内置卷；`onResume` 轻量校验（卷集合变了或 >5 分钟才扫）；插拔卡广播（卸载即取消扫描、删该卷两表行、清封面缓存）
  - `data/repo/FolderAggregator`：纯函数聚合（分组/计数/最新 4 张封面/最新时间倒序）
- UI
  - `ui/folders/*`：2 列（≥600dp 自动 3 列）、四宫格拼贴封面、"全部照片"整行卡片、按卷分组标题、名称 + 张数、空态/权限引导、全盘权限说明条
  - `image/CoverLoader`：只做内存 LRU 拼贴（**不是** P3 的三级缓存）；内置卷 `loadThumbnail`，卡上文件降采样解码
  - 性能打点 `P2Perf`：`cacheFirstScreen` / `cacheReadMs` / `firstFrameDrawn` / 每卷耗时 / diff 条数
- 工程
  - 新增 KSP `2.2.21-2.0.5` + Room `2.7.2` + coroutines `1.10.2` + junit `4.13.2`（P1 定版条目没动）
  - `FoldersActivity` 注册为 LAUNCHER；**仍未申请 INTERNET**（aapt 已核对）
  - 13 个 JVM 单测（聚合 6 / 魔数 4 / 直扫 3）全过

### 没做什么 / 遗留

- **真机 SD / TF / OTG 插拔没验证**：模拟器只有一个内置卷，直扫与广播只有 JVM 单测覆盖。这条验收（插卡 3 秒出目录、拔卡不崩）留给真机，P7 前必须补。
- 视频聚合没做（P5）：`videoCount` 恒为 0，只有视频的目录因此天然不显示。
- 网格页、缩略图三级缓存、删除、查看器、设置页一律没碰（P3 之后）；`media_index` 表也没建。
- 排序 / 隐藏文件夹（F7）没做，首屏顺序固定"最新修改倒序"。
- **性能欠账：1 万张缓存命中首屏 434–484ms，未进 400ms 红线**（debug 包 + swiftshader 模拟器；缓存读取本身只有 32–43ms，吞吐大头是进程启动）。P7 用 release + 真机复测，仍超标就按顺序做：① 缓存渲染前不枚举卷 ② Room 预热挪到 Application 后台 ③ 封面加载推迟到首帧后。

### 运行验证结果（M2 功能达成，性能部分达标）

- 31 张样本树（含空目录 / 只有视频 / `.hidden` / `.nomedia` / 0 字节干扰项）：只出现 4 个有图文件夹，计数 12/5/8/6，全部照片 31
- 增量：加 1 张 → `upsert=1`、总数 32；删掉整个 Screenshots → `delete=1`、目录消失；回前台无刷新（轻量校验生效）
- 1 万张 / 103 文件夹：MediaStore 聚合 265ms；后台全量写库 1.0s；缓存读 32–43ms；首屏 434–484ms；PSS 83MB

明细见 `docs/P2-索引与文件夹页报告.md`，截图 `docs/screen/p2-api36-folders.png`。

### 下一步

1. P3 前把 P0《行为规格表》Q1–Q14 填完（网格列数/长按菜单/删除确认都靠它）。
2. P3 只做缩略图三级缓存 + 网格页 + 多选，不要顺手改文件夹页。
3. 真机上补一次：插卡/拔卡 + 卡上 AVIF/HEIC 能否显示（P2 直扫 + P3 解码一起验）。
