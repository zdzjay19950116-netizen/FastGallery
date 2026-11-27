# FastGallery 进度记录

> 每阶段收尾追加一段：做了什么 / 没做什么 / 遗留问题 / 下一步。新会话开工前先读这份文件。
>
> **状态勘误（2026-11-26）**：P0 已补做，产物 `docs/行为规格表.md`（冻结版）。P1–P6 段落里"P0 仍为空 / 等回填"的说法一律作废，以文末「P0 补做」那段为准。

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
3. 真机上补一次：插卡/拔卡 + 卡上 AVIF/HEIC 能否显示（P2 直扫 + P3 解码一起验）

---

## P3 缩略图三级缓存 + 网格页 + 多选（2026-11-26）

### 做了什么

- 缩略图管线（`image/ThumbKeys` / `ThumbRequest` / `ThumbDiskCache` / `ThumbnailLoader`）
  - L1 内存 LRU（`ref:边长:modified` 做键）、L2 `cacheDir/thumbs` 300MB LRU（WebP 80）、L3 系统 `loadThumbnail` / 卡上 `ImageDecoder` → `BitmapFactory` 降采样
  - 解码尺寸永远等于网格列宽；并发内置卷 4 / 可移动卷 2；同键请求 in-flight 合并；`loadThumbnail` 的 HARDWARE 位图先转软件位图再写盘
- 网格数据（`MediaItem` / `MediaPageSource` / `MediaStorePageSource` / `FilePageSource` / `MergedPageSource` / `GridRepository`）
  - 内置卷走 `DATE_MODIFIED DESC, _ID DESC` 键集分页（每页 200，不用 LIMIT/OFFSET）
  - 卡上走直扫结果内存分页（60s TTL）；"全部照片" = 内置 + 各卡 k 路归并
- 网格 UI（`ui/grid/*` + `ui/common/SquareImageView`）
  - 2–6 列，捏合实时变列（只改 `spanCount` + 重绑可见项，不重建 Adapter），列数记忆
  - SETTLING 期间只画占位，停手 150ms 重绑；前后各一屏预取；`onViewRecycled` 取消并清图，绑定前校验 `tag`
  - 长按进多选、点击切换、滑动选择（边缘自动滚动）、全选/取消全选
  - 距底 20 项取下一页；空态 / 失败态
- 入口联动：文件夹卡片点击进网格页（`FoldersActivity` + `FolderListItem` 带 volumeId/path）
- 测试：JVM 7 例（缩略图键 3 + 分页/归并/角标 4，累计 20 例全过）；仪器测试 1 例（UiAutomation 注入双指，验证捏合变列）

### 与计划书的偏差（P3 定版，后续不再改）

| 偏差 | 原因 |
|---|---|
| 缩略图自建 `ThumbnailLoader`，没接 Coil Fetcher | Coil 3.4 已锁定制品里没有 ImageView 的 `load` 扩展，接自定义 Fetcher 要自己拼 Target；自建版把尺寸/并发/取消捏在一处，少一个不确定环节。P4 查看器继续用 Coil |
| `media_index` 表没建 | 计划里标注"可选"；键集分页首屏 200 条最慢 501ms，够用，省一次 Room 迁移 |
| "全选"只选已加载的 item | 分页未加载的不在内，P6 删除前必须定稿口径 |
| 网格无删除入口 / 无查看器 / 不播动图 | 分别归 P6 / P4，按任务卡不做 |

### 没做什么 / 遗留

- **掉帧率欠账**：模拟器（swiftshader、debug、60Hz）实测 27.6%–35.6%，帧时间 50th 32ms，不能代表真机；P7 用 release + 真机 120Hz 复测。
- **卡上网格没在真机验**：`ImageDecoder` 解 AVIF/HEIC、EXIF 方向、只读卡、拔卡瞬间取消，都留给真机。
- **网格滚动位置未持久化**（P4 从查看器返回时要一起做"不重载、不回顶"）。
- P0《行为规格表》仍为空：P3 按计划书默认值实现（4 列 / 捏合 2–6 / 长按进多选），回填后按行号改。

### 运行验证结果（M3 功能达成，性能部分达标）

- `DCIM/Camera` 5012 张：首屏 200 条 221/293/501ms；连续下滚 30 屏跨 3 个分页，无重复、无空白、无崩溃
- `全部照片` 15744 张：合并源首屏 106ms
- 多选：长按 + 滑动累计 13 项、全选 200 项、标题/按钮状态正确
- 捏合：仪器测试通过，列数 4→6 并持久化
- PSS 171.9MB / 150.8MB（红线 <200MB 达标）；L2 落盘 1160 个文件 / 10MB，会话内 L1 命中 94、L2 命中 160
- logcat 无 FATAL / OOM / ANR

明细见 `docs/P3-缩略图与网格报告.md`，截图 `docs/screen/p3-api36-*.jpg`。

### 下一步

1. P4 查看器：复用 `ThumbnailLoader` 做前后各 1 张预加载，顺手解决"返回网格不重载、位置不动"。
2. 真机上补：卡上网格 + AVIF/HEIC + 拔卡（与 P2 欠账合并一次验完）。
3. 全选口径与删除入口等 P6 一起定，不在 P4 预埋。

## P4 查看器 + 手势 + 动图 + 大图保护（2026-11-26）

### 做了什么

- 查看器（`ui/viewer/*`）
  - `ViewerActivity`：半透明窗口 + 黑 scrim（下拉时露出网格）、RecyclerView + PagerSnapHelper 定页、工具栏淡入淡出、insets、`onSaveInstanceState` 存页；进页即清 L1 缩略图缓存让网格图退场
  - `ZoomImageView`：自定义 Matrix 手势，双击 1x↔2.5x、双指 1–4x 以焦点为锚、放大后单指平移并夹边、未放大不抢横向手势、单击回调
  - `DragDismissLayout`：只在「未放大 + 竖向为主（dy > |dx|*1.5）+ 超 touchSlop」接管，超屏高 25% 退出否则回弹，`onProgress` 驱动 scrim/工具栏淡出
  - `ViewerAdapter` / `ViewerViewModel`：当前页 2.0×、相邻页 1.0× 预取
- 解码与加载（`image/*`）
  - `ViewerDecodePlan`：先按屏宽×scale 装框（不放大）再压 8MP 像素预算；>1 亿像素或单边 >8000 标 `guarded`；OOM 减半重试最多 3 次
  - `IsoBmff.findImageSize`：`BitmapFactory` 读不出尺寸时解析 `meta/iprp/ipco/ispe`（AVIF/HEIC 兜底）
  - `ViewerImageLoader`：关三层缓存、`allowHardware(false)`、`precision(INEXACT)`、48MB LRU 按 byteCount、同键 in-flight 合并
  - `AnimatedSource`：按扩展名 + 文件头判定动图（GIF / WEBP `ANIM` / AVIF `avis` / PNG `acTL`→APNG），APNG 走 `APNGDrawable` + 自建 `StreamLoader`
- 网格联动：`GridActivity` 存首个可见项 + offset、`reopenedFromViewer` 时只重绑可见项（L2 秒回、不重载不回顶）；`GridViewModel.ensureLoadedUntil`
- 测试：JVM 9 例（解码计划、含 `ispe` 解析边界，累计 29 例全过）；仪器测试 3 例（`ViewerGestureTest`：双击 2.5x、双指 ≤4x、下拉退出），累计 4 例全过

### 本轮修掉的坑（真机必踩）

1. **双击完全没反应**：`animator?.cancel()` 排在手势检测器之后，把 `onDoubleTap` 刚启动的动画掐掉；`ACTION_UP` 的「未放大就复位」又把动画 cancel。改为手势前先 cancel、`ACTION_UP` 仅在没播动画时复位。
2. **双指被翻页抢走**：对称捏合在 x 轴上是"横拖"，横向 RecyclerView 第一段 MOVE 就 intercept + CANCEL，`onScaleBegin` 等不到。改为 `ACTION_POINTER_DOWN` 立刻 `requestDisallowInterceptTouchEvent(true)`。
3. **APNG 整页黑屏**：`java.io.IOException: mark/reset not supported`，APNG 逐帧回读的 content 流不支持 mark。改为 `getInputStream()` 整块读进 `ByteArrayInputStream`。

### 与计划书的偏差（P4 定版，后续不再改）

| 偏差 | 原因 |
|---|---|
| 翻页用 RecyclerView + PagerSnapHelper，不引 ViewPager2 | 守 §12.1「中途不加库」 |
| 单击切工具栏，动图暂停挪到工具栏按钮 | §17.4 与 §11.4 冲突，取前者 |
| 工具栏只有返回 / 文件名 / 页码 | 分享、详情不做，删除归 P6，不预埋按钮 |
| §7.3「原图查看」不做 | 永远看 8MP 预算内的降采样版 |

### 没做什么 / 遗留

- **GIF 样图是现场生成的**（3 帧 / 200ms，Java ImageIO）：查看器正常播放；**帧延时为 0 的 GIF 会表现为静止首帧**，属畸形文件，不为它改代码。
- **真机 / SD 卡 / 拔卡仍未验**：与 P2/P3 欠账合并，P7 前补（EXIF 方向、只读卡、拔卡取消）。
- **手感/性能不能在模拟器上定论**：swiftshader + debug 下 9000×9000 降采样 527ms，真机数据留 P7。
- **测试跑法**：`connectedAndroidTest` 会卸载重装、清掉 `READ_MEDIA_*`，导致查看器读到 0 张（本轮踩过一次，测试被 Assume 跳过）。改用 `installDebug installDebugAndroidTest` + `pm grant` + `am instrument` 手动跑。

### 运行验证结果（M4 达成）

- 大图：9000×9000 → 2160×2160，`guarded=true`，无 OOM
- 翻页：1/6 → 2/6 → 3/6 → 2/6，页码/文件名同步；翻 100 页到 101/15750 无白屏
- 动图：动图 AVIF（FRAME 02→20/24）、动图 WebP（14/24）、APNG（09/24）、GIF（3/3→2/3）均自动播放；「暂停」冻结、「继续」恢复
- 双击 2.5x、双指 1→1.68（上限 4x）、下拉退出（Activity DESTROYED）均通过仪器测试
- PSS：翻 100 页 133.4 → 135.7MB；动图连看 20 次 149.6 → 176.8 → 175.7MB（平台期）
- 返回网格：滚动位置与偏移完全一致，缩略图立即显示（前后截图差异 0.2%）
- logcat 无 FATAL / OOM / ANR

明细见 `docs/P4-查看器报告.md`，截图 `docs/screen/p4-api36-*.png`。

### 下一步

1. P5 按计划书推进（原图查看是否要做、动图角标是否进网格等口径到时再定，不在 P4 预埋）。
2. 启动器有两个 LAUNCHER 入口（`FoldersActivity` + `FormatLabActivity`），系统会弹选择框；发布前把 FormatLab 只留 debug 变体。
3. 真机一次补齐：卡上网格 + AVIF/HEIC + 拔卡 + 查看器手感（P7 前）。

## P5 视频展示 + 外部播放（2026-11-26）

### 做了什么

- 索引：`MediaStoreSource.queryVideos` + `MediaStorePageSource(video=true)` 接 `MediaStore.Video`（带 `DURATION`）；`DirectScanner` + `FormatSniffer` 加 mp4/m4v/mov/3gp/3g2/mkv/webm/avi/ts/m2ts（扩展名初筛 + 魔数复核：`ftyp` 家族 / EBML / `RIFF…AVI ` / TS 同步字节）
- 目录：`FolderAggregator` 输出图片数 + 视频数，`FolderIndexEntity.videoCount` 落库；只有视频的目录默认不出卡，开关打开才出；封面优先图片，纯视频目录用视频封面
- 网格：`GridRepository` 把图片源与视频源 k 路合并（`MergedPageSource`），视频格带播放图标 + 时长角标（`mm:ss`，≥1h 为 `h:mm:ss`，未知不标"视频"）
- 封面：`VideoFrames`（`content://` → `ContentResolver.loadThumbnail`；卡上文件 → `MediaMetadataRetriever.getScaledFrameAtTime(1s, CLOSEST_SYNC)`，`finally` 里 release，失败返回 null）
- 播放：`VideoLauncher`（`content://` 直通 / 卡上路径过 `FileProvider`（authority `${applicationId}.video`）/ chooser + `FLAG_GRANT_READ_URI_PERMISSION` + clipData / 无处理器 toast）；返回 `onResume` 重载当前目录并还原首个可见项
- 查看器：视频页 = 大封面 + 中央播放按钮 + 时长角标；不参与动图解码、邻页预取、双击缩放；播放回来只重绑当前页（视频进同一条位置序列，页码才不会错位）
- 开关：`ViewPrefs`（SharedPreferences）`showVideos` 默认开、`showVideoFolders` 默认关；网格页与文件夹页各一个可勾选溢出菜单项（P6 做设置页时挪过去）
- 测试：JVM 36 例全过（补 `FolderAggregatorTest` 视频计数/纯视频目录封面、`FormatSnifferTest` 5 种视频魔数、`MediaPagingTest` 混排与时长短文案）；新增仪器 `VideoLauncherTest` 3 例（content 透传 / 卡上路径 → FileProvider 可读 / 根目录外拒绝）

### 与计划书的偏差（P5 定版）

| 偏差 | 原因 |
|---|---|
| 卡上视频不读时长，角标显示"视频" | 直扫万张时每文件开一次 retriever 会把扫卡拖慢几倍 |
| 开关先用溢出菜单，不建设置页 | 设置页是 P6/P7 的事，这里只为兑现"设置可关" |
| 卡上文件走新增的 `FileProvider` | `file://` 在 Android 7+ 直接 `FileUriExposedException`，没有别的合规路径 |

### 没做什么 / 遗留

- **同秒撞页**：图片与视频落在同一秒且跨集合时 `_ID` 不可比，极端情况可能漏边界一条（重复已按 ref 去重挡住），彻底修要等 P6 做删除时的二次排序
- **真机未验**；SD 卡分支已在 API 36 用 `mksdcard` 虚拟卷补验通过（见下一节），实体卡插拔/换卡时序留 P7
- 视频封面清晰度受系统缩略图限制（约 540×304），大屏放大偏糊，不做自解码抽帧
- `VideoLauncherTest` 里"授权给第三方播放器"只验到 URI 与可读，跨进程 grant 的兼容性留 P7

### 运行验证结果（M5 达成）

- 单测：`gradlew :app:testDebugUnitTest --rerun-tasks` → 36 例，0 失败
- API 36（最终代码）：文件夹页 `15754 张 · 9 视频` / `Camera 5012 张 · 4 视频` / `Movies`、`Trip` 纯视频目录；关"显示只有视频的文件夹"后两个目录消失、顶部变 `15754 张 · 4 视频`；网格视频格显示 `00:08 · 00:02 · 视频`；点视频 → chooser（logcat `clip={video/mp4 {U(content)}}`）→ Photos；禁用 Photos 后点视频 → toast「没有可用的视频播放器…」；返回 `P3Perf gridFirstPage ms=374` 且位置不变；菜单关"显示视频"后视频消失、副标题回 `5012 张`；查看器 `3 / 5016` 视频页 = 封面 + 播放按钮 + `00:08`
- API 33：`Camera 0 张 · 1 视频` 纯视频目录、单视频格（`播放视频` + `视频`）、点开进 chooser → Photos 播放、返回 `P3Perf gridFirstPage ms=27`
- API 30：同批次截图在 `docs/screen/p5-api30-*.png`
- logcat 无 FATAL / OOM / ANR

明细见 `docs/P5-视频报告.md`，截图 `docs/screen/p5-*.png|jpg`。

### SD 卡（可移动卷）补验（2026-11-26）

做法：`mksdcard -l FGTEST 512M` 造镜像，`emulator -avd fg36 -sdcard …` 重启，`sm list-volumes all` 得到 `public:253,80 mounted 0000-0000`；卡上造 `DCIM/Camera`（120 jpg + 4s mp4）、`Pictures/SDAlbum`（60 jpg）、`Movies/OnlyVideo`（7s mp4），`scan_volume --arg 0000-0000` 后入索引。

- 文件夹页出现 `SD 卡 · 0000-0000 · 180 张 · 1 视频`，内部 `Camera 120 张 · 1 视频`、`SDAlbum 60 张`，卡上 4 图拼贴封面正常
- 卡上网格：`120 张 · 1 视频`，首格视频带播放图标 + "视频"角标，`P3Perf gridFirstPage ms=159 items=121`
- 点卡上视频 → logcat `START … dat=content://com.fastgallery.local.video/... typ=video/mp4 … photos/.pager.HostPhotoPagerActivity`，Photos 内 `c2.goldfish.h264.decoder` 持续出帧 → 跨进程经 FileProvider 真读到了卡上字节
- 返回 `P3Perf gridFirstPage ms=2`，位置保持
- 开"显示只有视频的文件夹" → SD 分组头变 `180 张 · 2 视频`，出现 `OnlyVideo 0 张 · 1 视频`，其封面是卡上文件抽帧
- 截图：`p5-sd-bottom.jpg`、`p5-sd-scroll.jpg`、`p5-sd-grid.jpg`、`p5-sd-videofolder.jpg`

遗留：卡上视频仍不显示时长（角标"视频"）；实体卡热插拔、拔卡后目录刷新留 P7。

### 下一步

1. P6 删除闭环：长按多选 → `MediaStore.createDeleteRequest`（Android 11+）/ 卡上直删 → 删完刷新当前目录与文件夹计数；视频与图片同一套。
2. 两个视频开关在 P6 设置页落地后，从溢出菜单挪进设置页。

## P6 删除闭环（2026-11-26）

**目标**：删除三条路径（回收站 / 全盘直删 / 系统确认框）、回收站页、设置页、权限矩阵；里程碑 M6 = 500 张批量删除达标。

### 做了什么

- 新增 `delete/DeleteEngine.kt`（唯一删除入口，分支顺序写死）、`DeleteContract.kt`（`DeleteMode` / `DeleteItem` / 8 种失败原因 / `DeleteOutcome`）、`DeleteBatching.kt`（collection 切分、id 解析、`_id IN` 拼装，纯函数可单测）、`TrashStore.kt`（`filesDir/trash/<yyyyMMdd>`、rename 优先、流拷贝兜底、同名加序号、7 天过期）、`MediaPaths.kt`（`content://` → 真实路径，DATA 列 + RELATIVE_PATH 重建两条退路）
- Room v1 → v2：`trash_meta`、`pending_delete` 两张表，手写 `MIGRATION_1_2`，`folder_index` 不动；真机旧库升级通过（`db migrated 1 -> 2`）
- 权限统一收 `core/permission/PermissionHelper.kt`：读权限 / 全盘访问 / `SYSTEM_DELETE_CHUNK=200`，UI 里不再出现 SDK_INT
- 设置页 `SettingsActivity`：删除方式三选一（确认一次 / 直接删 / 移入回收站）、卡上不进回收站开关、最近删除入口（带条数）、权限状态与跳转
- 最近删除页 `TrashActivity` + `TrashAdapter`：缩略图、名称、时间、大小、恢复、长按彻底删除、清空、空态
- 网格：底部红色删除条、只弹一次确认框、系统确认框逐批 `ActivityResultLauncher<IntentSenderRequest>`、删完局部 `notifyItemRangeRemoved` + `dropRefs` 同步 + 立刻 `repository.refresh()`
- 文件夹页溢出菜单加「设置」，说明条按优先级复用（部分授权 > 缺全盘权限）
- 版本 `0.6.0-p6`；`p5-video` tag 补打（P6 回滚点）

### 性能

删除从"逐条 delete"改成"`_id IN (...)` 每 100 条 + 4 路并发"：800 张 7114ms → 500 张 1144ms、200 张 571ms、4 张 34ms、卡上 2 张 22ms。

**偏差**：计划写 500 张 ≤1s，模拟器实测 1144ms 未达标。对照实验 —— 自己 `File.delete` 500 个文件要 2465ms，之后清库只要 5ms —— 说明瓶颈是虚拟 SD 的 unlink，不是我们的分批策略。真机待验；仪器测试断言放 1300ms 抓回归。

### 跑过的验证

- JVM：42 例 0 失败（新增 `DeleteBatchingTest` 6 例）
- 仪器：`DeleteEngineBatchTest#delete500_batchedAndParallel` OK（500 张全删、`confirm=0 fail=0`）
- 设备：删 5 项 134ms、副标题 5012→5007；回收站模式删 2 项 92ms、`trash moved` 两条、最近删除页恢复成功（文件回原路径、大小一致）、长按彻底删除清空；撤全盘权限后删 3 项 → 只弹 1 次系统框 `Allow 极速图库 to delete 3 photos?` → 允许后全删；删掉已加载的 200 张后自动补页（`left=0` 但网格重新铺满、副标题 4203→4003）；卡上 `SDAlbum` 删 2 项，目录 60→58 且 `folder_index` 同步

### 顺手修的 bug

- 没全盘权限 + 回收站模式时直接判 `NO_SOURCE`（"找不到原文件"）→ 现在降级成系统确认框
- 删光已加载项后显示"空文件夹"→ 自动补页
- 系统删除框按钮坐标按截图估算会点偏 60px，改 `uiautomator dump` 取真实 bounds

### 遗留

只读卡 / 拔卡删除只走了代码分支未构造实测；回收站 7 天过期只验逻辑；跨卷恢复未验；P5 两个视频开关仍留溢出菜单（P7 搬）。

明细见 `docs/P6-删除与权限报告.md`，截图 `docs/screen/p6-*.png|jpg`。

### 下一步

P7：P5 两个视频开关搬进设置页、真机性能验证（含 500 张删除复测）、只读卡/拔卡异常路径实测。

---

## P0 补做：行为规格表冻结（2026-11-26，P6 之后回填）

**为什么现在补**：P1–P6 全按计划书 §2.2 的预填值做，表一直空着。补做时发现两处预填本身就是错的（原版不是四宫格、也没有"全部照片"首项），以及 F7 排序/隐藏、F5 整文件夹删除、查看器单张删除这几条一直没有入口。

### 做了什么

- `docs/行为规格表.md`（冻结版 v1）：20 行主表 + Q1–Q14 逐项答案 + 现状差异 + 8 条修正决定（D1–D8）+ 补救清单（R-01~R-09）+ 变更单
- **把原版真跑起来了**（不是照抄网上截图）：
  - 参考包只有 `armeabi` + `x86` 32 位库，现有 API 30/33/36 镜像全是 x86_64-only，`INSTALL_FAILED_NO_MATCHING_ABIS`
  - 新装 `system-images;android-29;google_apis;x86`（3.1GB）+ 新建 AVD `fgref`，安装成功、中文界面、逐屏截图
  - 证据截图 10 张：`docs/screen/p0-01..p0-11`
- 素材盘点：`testdata\stress` 5722 张、`format-samples` 6 个、`big9000.jpg` 1 张 → §14.1 规模已满足；超长图/透明 PNG 缺，P7 补样 10 分钟

### 结论（会影响后面怎么改）

| 决定 | 内容 |
|---|---|
| D1 | 文件夹卡片四宫格 = **改进**，不是照搬（原版是单封面铺满 + 名称叠底 + 张数） |
| D2 | 首屏"全部照片" = **改进**（原版没有，聚合视图在抽屉"活动"里） |
| D3 | 文件夹点击**不做过渡**，原计划的 220ms 共享元素取消 |
| D4 | 删除按钮放底部 = 改进（原版自己也有"分行控制栏"设置） |
| D8 | 500 张删除：目标 <1s、达标线 <3s（调和 F5 与 §17.6 的冲突） |

### 挖出来的问题（都要在 P7 修）

1. **S1 全选语义错**：只选已加载的 200 条，5012 张的目录点全选显示"已选 200 项"
2. **S1 文件夹长按无监听**：隐藏文件夹（F7）、置顶、删除整个文件夹（F5）三个入口全缺；`hidden_folder` 表也还没建
3. **S1 查看器没有删除**：F5 的单张删除只能回网格长按
4. **S1 没有任何排序**：固定最新修改倒序（F7 未做）
5. S2 设置页缺浏览/排序/隐藏三组（原版 7 组，我们只截取了删除+权限）
6. S2/S3 手感与角标：删除后无 200ms 渐隐；静态 WebP/AVIF/HEIC 也打格式角标
7. S3 日期分组开关未做（可选）

### P7 排期修正

原 P7 = 2d，补做后 **S1 2.2d + S2 1.0d + S3 0.6d**，建议排 4d；或砍 R-05/R-09 到 P8。

### 下一步

1. P7 顺序建议：R-01 全选 → R-02 隐藏/整目录删除 → R-04 排序 → R-03 查看器删除 → R-07 设置页 → R-08 补录 C 级行
2. R-08 补录时优先换 API 28 x86 或真机：API 29 上原版每次启动弹"专为旧版 Android 打造"、打开相册偶发 ANR（`assets/daemon` 起不来）
3. `fgref` AVD 和 API 29 x86 镜像留着补录用，用完可删

---

## P0 补救实施：R-01~R-07 落地（2026-11-26）

**口径**：用户决定 **P7 本次不做**（不跑 ROM 兼容矩阵、不接 4 台真机、不做性能收口），只把 P0 规格表第 6 节标 S1/S2 的补救项直接改到代码里。R-08（补录 C 级行）、R-09（日期分组开关）留空。

### 改了什么

| 项 | 落地内容 |
|---|---|
| R-01 全选=整目录 | `GridViewModel.loadAll()` 循环 `loadNextPage` 到 `endReached`（200 页安全阀）；`GridActivity.toggleSelectAll()` 未到底时按钮显示"正在加载全部…"并禁用，拉完再选；`GridAdapter.selectAllLoaded()` |
| R-02 文件夹长按菜单 | 长按弹 `PopupMenu`：隐藏/取消隐藏、置顶/取消置顶、删除整个文件夹；Room v3 新增 `hidden_folder(volumeId,path,createdAt)` + `MIGRATION_2_3`；`FolderRepository.setFolderHidden/setShowHidden/setPinned`，标题加"· 已隐藏/· 已置顶"后缀，隐藏项排到列表末尾；删整目录 = 取全目录项走 P6 系统确认框队列 |
| R-03 查看器删除 | 查看器顶栏加删除按钮 → 自家确认框"删除这张？" → 系统 MediaStore 确认 → 回网格带 `EXTRA_DELETED_REFS`，走 P6 同一套删除管线 |
| R-04 排序 | 新 `SortPrefs`（folder/grid 的 key+升降序、show_hidden、pinned_folders）；网格支持 时间/名称/大小，非默认组合走 `drain()` 全量 + `SnapshotPageSource` 内存排序；文件夹支持 时间/名称/张数；`dialog_sort.xml` 复用同一个排序对话框 |
| R-05 删除渐隐 | 可见目标项先 200ms alpha 1→0 再真正移除，`MAX_FADE_VIEWS=60` 超量跳过，`onBind` 复位 alpha，渐隐期间屏蔽点击 |
| R-06 角标只标动图 | `MediaBadges.of` 只认 GIF；新增 `AnimatedBadges` 读 webp/avif/png 文件头（复用 `AnimatedSource.kindOf`，512 条缓存）异步补角标 |
| R-07 设置页扩组 | 新增"浏览"组（默认列数 2–6、显示视频、只显示视频文件夹、文件夹/网格排序）与"隐藏文件夹"组（显示隐藏开关、已隐藏数量、说明文案） |

顺带修的单元测试：`badge_onlyForKnownFormats` 断言旧行为，改名 `badge_onlyForAnimatedFormats` 并按 R20 改成"只有 GIF 有角标"。

### 验证（emulator-5554 / API 36，DB 2→3 迁移日志正常）

- 首屏正常，DB 迁移 `db migrated 2 -> 3 (hidden_folder)`；新增截图 `docs/screen/fix-01..fix-11`
- 文件夹长按 → 三项菜单（fix-02）；置顶 → 卡片上移 + "根目录 · 已置顶"（fix-03）；隐藏 → 卡片消失、总视频数 7→5（fix-05）；⋮"显示隐藏文件夹" → "Trip · 已隐藏"排到末位（fix-06）
- 排序对话框（时间/名称/大小/升序/取消/应用，fix-08）；选"名称"后 `sort_prefs` 落库 `grid_sort=NAME`、`grid_asc=false`，4003 张整目录重排 ~4s（含 UI 与截图开销）
- 全选：Camera 4003 张点全选 → "已选 4003 项 / 取消全选"，约 3.2s 拉完（fix-10）
- 查看器删除：确认框 → 系统放行 → 回网格 4003→4002，日志 `P6 delete ms=171 removed=1` + `grid dropRefs left=4002`，两者间隔 309ms ≈ 200ms 渐隐 + 收尾，说明渐隐路径确实跑了（fix-11）

### 没验到的

- R-06 只在单测层面验了规则（GIF 有角标、静态 webp/avif/heic 无角标）。设备上没验到异步补角标：往 `/sdcard/DCIM/ZZBadge` 推了 `anim_webp.webp`/`anim_apng.png`/`static_heic.heic` 并 `scan_file`，MediaStore 没收录，文件夹页没出现这个目录。
- R-04 的"全部照片"万级目录在名称/大小排序时是整表 drain 后内存排序，首次切换有秒级等待（`DRAIN_CAP=40000` 安全阀），未做性能收口（P7 范围，按用户要求跳过）。

### 下一步

1. R-08 / R-09 仍是未闭合项（`docs/行为规格表.md` §8 有记）
2. P7 的 ROM 兼容、真机矩阵、性能收口本次不做；真要用起来前至少在一台真机上过一遍上述 7 项


---

## P7 兼容 + 性能 + 内存治理（2026-11-26）

**口径**：照 `docs/P7交接.md` 走，只做兼容/性能/收尾，不新加功能、不改交互语义，不碰 P8（release 打包）。
**环境**：`emulator-5554`（API 36 x86_64，1080×2400，span 6）。**全程没有真机**，所以"必须真机"的项一律记欠账，不冒充通过。
报告：`docs/P7-兼容与性能报告.md`（含性能表、九场景状态、欠账清单、6 条新踩坑）。

### 做了什么

| 项 | 落地 |
|---|---|
| 系统栏遮挡 | 新增 `core/ui/SystemBars.kt`（edge-to-edge + insets + 状态栏图标明暗），首屏/网格/设置/最近删除四个页面接入 |
| 深色模式 | 新增 `res/values-night/colors.xml`（占位/横幅/次文字/选中遮罩/删除红）；主题里写死的 `windowLightStatusBar` 删掉，改由代码按模式设置 |
| 字体 1.3x | 四个页面的工具栏改 `wrap_content` + `minHeight=?attr/actionBarSize`（网格页"标题+副标题"原高度会裁字） |
| 排序性能 | `GridRepository.drain()` 由"每 1000 条一次游标"改为"一次查询取满"+`P7Perf sortDrain` 打点；**不改成 SQL 键集分页**（COLLATE NOCASE 与内存比较器无法逐字节一致，漏图风险 vs 150ms 收益，见报告 §1.1） |
| 滚动掉帧 | 预取改走独立 1 并发慢车道（`ThumbnailLoader.prefetchDispatcher`），不再挤占可见项 |
| 内存治理 | L1 上限 128MB → 64MB（`maxMemory/6`）；`FastGalleryApp.onTrimMemory(UI_HIDDEN)` 释放 L1 + 封面缓存 |
| 版本 | `versionCode 7` / `versionName 0.7.0-p7` |

### 实测（模拟器，全部可复现）

- **PSS**：276MB → **120.7MB**（4002 张目录上下各滑 4 趟后停在网格页），达标 §6.5 的 <200MB
- **排序**：全部照片 14954 张切名称排序 597ms → **236ms**（整表读入+排序 188ms）；4002 张目录 88ms；默认时间排序 39ms
- **冷启动**：`am start -W` 1178→1280ms，`cacheFirstScreen` 745→863ms，后台全量同步 1886→2184ms（模拟器冷启动开销占大头，<800ms 目标未达，真机待测）
- **掉帧**：冷缓存第一趟 53.49% → 预热后 17.07%（50th 57ms→21ms）；连续滑 8.64%→7.22%；**校准行：7 张的小目录也是 2.87% / 50th 23ms**，说明这台模拟器帧底线就是 23ms，<5% 判不了
- **R-06 角标（设备级）**：卡内目录 `ZZBadge` 放 6 个样例，**只有 3 个动图带角标**（APNG/AVIF/WEBP），静态 AVIF 10bit / 静态 AVIF / HEIC 无角标 —— 交接单 S1 第 2 条闭合
- 深色与 1.3x：四个页面截图逐张看过，无白块、无裁字（`docs/screen/p7-*.jpg` 共 10 张）

### 没做的（都在报告 §5/§6 逐条记了）

1. **真机走查 R-01~R-07**、500 张删除计时、真机冷启动、真机 120Hz 掉帧、真实热插拔 SD 卡、息屏/微信索引 —— 没有真机，全部欠账
2. **R-08 补录 4 行 C 级** —— `sdk\system-images` 只有 API 29 x86（原版在上面不稳），无 API 28 镜像，且本机不能稳定联网
3. **ROM 兼容矩阵**（HyperOS/ColorOS/OriginOS）—— 无真机
4. **R-09 日期分组开关** —— 规格表 §8 仍未闭合
5. **release 打包** —— P8 的事，按要求"不做之后的事"

### 下一步

1. 插上一台 Android 12–16 真机，按 `docs/P7交接.md` §3 的 8 条把 R-01~R-07 走完，同时收 500 张删除 / 冷启动 / 掉帧 / 热插拔四个数字
2. 再找一台国产 ROM 补权限入口与删除授权
3. R-08 需要 API 28 x86 镜像或一台能装 32 位包的旧真机；R-09 与 release 留给 P8 前统一处理

---

## P8 打包 + 签名配置 + 交付文档（2026-11-26）

**口径**：照 §17.8 任务卡 + §16 交付物清单走，只做 release 打包、R8/keep、文档；不新加功能、不改交互语义、不升级依赖。
**环境**：`emulator-5554`（API 36 x86_64）。**仍无真机**。
报告：`docs/P8-交付报告.md`（体积构成、验收对照）、`docs/测试报告.md`（机型矩阵/9 格式/性能）、`docs/架构说明.md`（新增）。

### 做了什么

| 项 | 落地 |
|---|---|
| 签名配置 | `app/build.gradle.kts` 读根目录 `keystore.properties` 生成 `signingConfigs.release`；文件缺失不报错，继续出 unsigned 包。**jks 按约定留给用户自己生成**（README §4 有现成 keytool 命令） |
| R8 | release 开 `isMinifyEnabled + isShrinkResources`；dex 约 1.86MB |
| Proguard | `app/proguard-rules.pro` 按本地 aar 实际包名重写：`com.radzivon.bartoshyk.avif.coder` / `com.github.awxkee.avifcoil` / `com.github.penfeizhou.animation`，另加 Coil 解码包 keep 与注解/签名属性 |
| ABI | 默认 `arm64-v8a + armeabi-v7a`（通用包 28.47MB）；`-PfgAbi=arm64` 出小包（16.10MB）；`-PfgAbi=x86` 只给模拟器验 R8 |
| 版本 | `versionCode 8` / `versionName 0.8.0-p8` |
| 文档 | 新增 `README.md`、`docs/架构说明.md`、`docs/测试报告.md`、`docs/P8-交付报告.md`；证据图 6 张进 `docs/screen/p8-*` |
| 产物 | `F:\AndroidDev\deliverables\0.8.0-p8\`：universal 28,466,087B（sha256 `0f949e96…54a5`）、arm64 16,097,436B（sha256 `0b743e2d…d7a1`） |

### 实测

- **9 类格式（R8 release 包）**：JPG/PNG/静态 WebP/动图 WebP/GIF/HEIC/静态 AVIF/动图 AVIF/APNG 全部显示正常，三种动图在播（动图 AVIF 19/24→11/24、动图 WebP 07/24→10/24、APNG 1/24→3/24），附带静态 AVIF 10bit 也能解；角标只在动图出现
- **删除**：卡内 `P8Fmt` 11→10 张，文件夹页 195→194，`logcat -b crash` 无记录
- **冷启动**：release 包 `am start -W` 首次 503ms（COLD）/ force-stop 后 299ms，达标 <800ms（debug 包同机 1280ms）
- **单测**：42 个全绿
- **包体**：`aapt2` 核对 versionCode/Name、minSdk 30 / targetSdk 36、native-code 只有 arm64、**无 INTERNET 权限**

### 没做的 / 卡点

1. **正式签名包**：keystore 由用户生成，本轮只出 unsigned；补 `keystore.properties` 后 `assembleRelease` 一条命令即出签名包，需重新取 SHA-256
2. **体积 <10MB 未达标**：通用包 28.47MB / arm64 包 16.10MB。查了 `libcoder.so` 的 ELF DT_NEEDED，硬依赖 aom/x265/heif/de265/dav1d，裁不掉；avif-coder 无 decoder-only 变体。可选方向见 `docs/P8-交付报告.md` §3
3. **真机矩阵 / 500 张删除 / 真机冷启动 / 120Hz 掉帧 / 真实热插拔 / 国产 ROM**：沿用 P7 欠账，一条没清
4. **API 30/33/35 回归**：本轮只在 API 36 跑
5. **R-08 / R-09**：规格表 4 行 C 级与日期分组开关仍未闭合

### 下一步

1. 生成 `F:\AndroidDev\keystore\fastgallery.jks` + 填 `keystore.properties` → 出正式签名包 → 回填 SHA-256（**keystore 务必备份两份**）
2. 插一台 Android 12–16 真机，按 `docs/P7交接.md` §3 清 R-01~R-07 与四个性能数字
3. 若确实要小包：另开一轮做 decoder-only 方案（P9），必须重验 9 格式
---

## P9 正式签名包（2026-11-26）

**口径**：把 P8 留下的"只有 unsigned 包、keystore 待用户生成"这条尾巴闭合。只做签名与打包验证，**不改任何业务代码**（除 versionCode/versionName）。
报告：`docs/P9-签名交付报告.md`；测试报告新增 §9 复验结论。

### 做了什么

| 项 | 落地 |
|---|---|
| keystore | `F:\AndroidDev\keystore\fastgallery.jks`（PKCS12 / RSA 2048 / alias `fastgallery` / 36500 天），副本 `fastgallery.jks.bak`；口令留档 `keystore\签名口令.txt`（均不进 git） |
| 签名配置 | 工程根 `keystore.properties`（`storeFile` 写**绝对路径** `F:/AndroidDev/keystore/fastgallery.jks`），复用 P8 的 `hasSigning` 逻辑 |
| 版本 | `versionCode 9` / `versionName 0.9.0-p9` |
| 产物 | `F:\AndroidDev\deliverables\0.9.0-p9\`：universal 28,474,279B（`2736cc45…040cf`）、arm64 16,105,628B（`e62b42fa…3d88`）、x86-test 45,602,991B（只给模拟器） |
| 证书指纹 | SHA-256 `87864a78a226ecd740b528bb8e40991851475c4d2a5c9ccf81ea68298e012910`（三个包一致），APK 签名方案 v2 |

### 实测（emulator-5554 / API 36）

- `apksigner verify --print-certs`：universal / arm64 / x86 三个包全部 `Verifies`，证书指纹一致
- 先卸载旧的 debug 签名包再装签名包：成功，`versionName=0.9.0-p9`、`signatures version:2`；再次 `install -r` 走正常覆盖升级
- 首屏：全部照片 14958 张 · 1 视频；根目录 20 / Camera 4002 / P4Test 7 / Album_11 60 张，四宫格封面正常（`docs/screen/p9-signed-home.png`）
- 格式角标（验 R8 没误删解码器）：P4Test 7 张里 GIF / 动图 AVIF / APNG / 动图 WEBP 带角标，静态 AVIF（含 10bit）与 HEIC 无角标（`docs/screen/p9-signed-formats.png`）
- `logcat -b crash` 无 `com.fastgallery.local` 记录

### 踩坑（两条新的）

1. `keystore.properties` 里 `../keystore/...` 被 `rootProject.file()` 解析到 `F:\AndroidDev\projects\keystore\`，构建 `validateSigningRelease FAILED`；改绝对路径才通
2. PowerShell `Set-Content -Encoding UTF8` 会写 BOM，Java `Properties` 把首键名读成 `\uFEFFstoreFile` → `hasSigning=false`、**静默出 unsigned 包**；改用 `[IO.File]::WriteAllText(..., UTF8Encoding($false))`

（另：过程中模拟器的 permission controller 与 system 进程各 ANR 一次，重启模拟器后全部复验通过，与本 App 无关。）

### 没做的 / 卡点

1. 真机矩阵、500 张删除计时、真机冷启动、120Hz 掉帧、真实热插拔、国产 ROM —— 沿用 P7/P8 欠账，一条没清
2. 包体仍 15.36MB（arm64）/ 27.15MB（universal），P9 不碰解码器
3. R-08 / R-09 仍未闭合
4. 签名方案只有 v2（minSdk 30 够用；要 v3 需在 Gradle 打开 v3 开关重签）

### 下一步

1. 把 `fastgallery.jks` + `签名口令.txt` 备份到网盘（**丢了就永远无法覆盖升级**）
2. 用 `FastGallery-0.9.0-p9-arm64.apk` 装到真机，按 `docs/P7交接.md` §3 清 R-01~R-07 与四个性能数字
3. 要压到 <10MB 再单开一轮 decoder-only（原计划里的 P9-alt，需重验 9 格式）

---

## R1 整改：删除文件夹闪退 + 文件夹多选批量删除 + 删除即时消失（2026-11-26）

**口径**：整改三轮（R1–R3）的第一轮，对应《整改计划书》B3 → B1 → B2。只做这三件，不碰网格页、不做 UI 改版。
起点 tag `p9-signed`。**真机验收未做**（用户决定先停），所以**没有 commit、没有 tag `r1-delete`**。接力棒见 `docs/R1交接.md`。

### 做了什么

| 项 | 落地 |
|---|---|
| B3 根因 | `MediaStorePageSource.loadPage` 里 `ArrayList<MediaItem>(limit)`，删整个文件夹时 `limit = Int.MAX_VALUE`，一次申请 8589934600 字节 → 真机 256MB 堆上 OOM。新增 `preallocCapacity()`（上限 1024），`MergedPageSource` 两处同类写法一并改掉 |
| 两道保险 | `deleteFolder` 的协程从 `lifecycleScope` 挪到 `ServiceLocator.appScope`；整轮删除 try/catch，失败走 Snackbar，不让异常冒到顶层 |
| 文件夹多选 | 长按进入多选；操作栏（`view_selection_bar.xml`）：全选 / 隐藏 / 置顶 / 删除 / 完成；返回键或「完成」退出；「全部照片」不可选；状态在 `FoldersUiState.selectedKeys` |
| 批量删除 | 二次确认（N 个文件夹 / X 张图片 / Y 个视频，回收站提示只在"开了回收站且全在内置存储"时出现）→ `markDeleting` 立刻移出渲染 → `DeleteEngine.delete` 新增进度回调（默认空实现）→ 删净一个删一个索引行 → 最后普通刷新 |
| 删除即时消失 | `FoldersAdapter.submit` 按 key 增量刷新，被删卡片走 remove 动画（文件夹页 `itemAnimator` 从 `null` 改为 `DefaultItemAnimator`，200ms）；`deletingKeys` 在删除结束前挡住后台刷新 |
| 失败处理 | 没删掉的文件夹回到列表，Snackbar 给原因 +「重试」；没有全盘权限时转交系统确认框，用户拒绝则卡片已在列表里 |
| 版本 | `versionCode 10` / `versionName 0.9.1-r1` |
| 单测 | 42 → 53（新增 `FolderSelectionTest` 9 个 + `MediaPagingTest` 2 个），全过 |

### 实测（emulator-5554 / API 36，正式签名包覆盖升级）

- 覆盖升级 P9 → R1 成功，首屏正常
- 长按进入多选、点选第二个、确认弹窗文案正确（"将删除 2 个文件夹，共 67 张图片、0 个视频。此操作无法撤销。"）
- 删 60 张的目录：卡片立刻消失，总数 14763 → 14703，进度条出现，结束提示"已删除 60 项"
- 关掉「所有文件访问」再删：系统确认框弹出，卡片先回到列表；**拒绝**后 60 个文件原封不动、不崩；**允许**后删净、不崩
- 返回键退出多选、不离开页面
- 冷启动 1.5s 后截图无已删文件夹
- `logcat -b crash` 全程无记录

### 真机（iQOO Z10 Turbo Pro / Android 16）

只做了一件事：抓到 B3 的崩溃日志（`F:\AndroidDev\logs\crash-r1.txt`），据此定位根因。**修复后的包没有装到手机上验证过**，手机上仍是 `0.9.0-p9`。

### 没做的 / 卡点

1. **§3.5 的 8 条真机验收一条没做**；渐隐动画本身只确认了"卡片消失"，没确认 200ms 的过渡
2. **「移入回收站」模式下的文件夹删除没跑过**（模拟器和真机都是直接删模式）
3. **多个文件夹实际删除**只有单测覆盖（模拟器上实际只删了 1 个）；**失败 → 重试**分支没被执行过
4. **R1 的改动未提交**：16 个改动文件（含本文件）+ 6 个新文件停在工作区

### 下一步

1. 手机连上后装 `F:\AndroidDev\deliverables\0.9.1-r1\FastGallery-0.9.1-r1-arm64.apk`，按 §3.5 逐条过；过了再 commit + 打 tag `r1-delete`
2. 开 R2 之前先把 R1 提交掉，否则 `FoldersActivity` / `FoldersAdapter` 的改动会和 R2 混在一起
3. R2 的 gfxinfo 必须用 release 包在真机上采

---

## R1 真机验收（2026-11-26 补做，验收后已 commit + tag `r1-delete`）

**设备**：iQOO Z10 Turbo Pro（V2453A），Android 16 / OriginOS，adb `10CFC8156J0035Y`，屏幕 1260×2800 / 560dpi。
手机原本装的是 `0.9.0-p9`（不是交接单里以为的 r1），本次用 `FastGallery-0.9.1-r1-arm64.apk` 覆盖升级到 `0.9.1-r1`（versionCode 10）。

**数据安全**：§3.5 的删除全部只删本轮用 adb 推上去的合成目录（`Pictures/FG_R1_*`、`Pictures/FG_R2_*`），用户真实相册（WeiXin / QQ / Bilibili / Screenshots 等）一张没碰。

### 结果：7 条过，1 条不过（已当场修掉）

| §3.5 | 项 | 结果 | 证据 |
|---|---|---|---|
| 1 | 原必现闪退场景连做 10 次不崩 | 过 | 10 个 60 张的目录（FG_R1_A…J）逐个删净，`logcat -b crash` 全程 0 行 |
| 2 | 关「所有文件访问」再删 → 系统框 → 点取消卡片恢复 | 过 | 系统框「要允许极速图库删除这 30 张照片吗？」→ 拒绝 → 30 张原封不动、卡片回列表、不崩 |
| 3 | 多选 5 个 → 确认 → 卡片立刻开始渐隐 | 过（有保留） | 5 个文件夹（300 张）确认后卡片立刻从列表消失；屏幕录制只有 ~6fps 可变帧率，只抓到 1–2 帧过渡，**200ms 曲线本身没法逐帧确认** |
| 4 | 删 500 张以上：期间能滑动/返回/进别的文件夹，进度数字在走 | **先不过，后修好** | 见下节 |
| 5 | 删除中途退出 App 再打开：不复活、无残留 | 过 | 删 1500 张，1.2s 时剩 823 张 → Home → 2s 后 0 张（后台删完）→ 重开无卡片、目录空、不崩 |
| 6 | 回收站能看到并恢复，恢复后文件夹页重现 | 过（有瑕疵） | 移入回收站模式删 30 张 → 「最近删除（30）」逐项可见带缩略图 → 逐项恢复 → 文件夹页回「30 张」且点进去 30 格都在 |
| 7 | 冷启动不闪出已删文件夹 | 过 | `am start -W` COLD 177ms，首屏无已删卡片 |
| 8 | 单测全绿 | 过 | `gradlew test` 106/106（53 用例 × debug/release 两变体） |

第 6 条的瑕疵：恢复回 30 张之后「全部照片」的合计张数没跟着涨（一直是 74），文件夹卡上是 30 张、点进去也正常。**合计口径没同步，待查**（不影响恢复本身）。

### 第 4 条的根因与补丁（`DeleteEngine.deleteInBatches`）

- **现象**：3000 张的目录，确认后 2.2s / 4.5s / 6.8s / 9.0s 四次采样全是「正在删除 0 / 3000」，10s 后直接跳「已删除 3000 项」；期间滑动、返回、重开 App 都正常。
- **根因**：原来把同一 collection 的所有 chunk 一次性 `async` 出去，`awaitAll()` 之后才逐个 `settle()`。内置存储只有一个 collection，等于「全删完才结算一次」，进度只会在最后跳满。`PROGRESS_STEP = 8` 的节流不是原因。
- **补丁**：改成「谁回来谁结算」——每个 chunk 删完就在 `synchronized(lock)` 里 `removed.addAll` / `batched++` / `repeat(chunk.size){ settle() }`，仍保留 `Semaphore(BATCH_PARALLELISM)` 的滚动并发，不引入窗口屏障。
- **实测**：3000 张删到一半时进度条显示「正在删除 2728 / 3000」且进度条已填充（截图 `logs/r1-phone-37-progress-fix.png`）；500 张从确认到目录清空 7.64s。

### 遗留（写进 R2 交接）

1. **最终包没装到手机上**：改完编译时手机锁屏，vivo 安装确认框过不去（`INSTALL_FAILED_ABORTED: User rejected permissions`）。手机上现在装的是中间版（窗口屏障版，进度正常但 3000 张要 48.6s）。最终版（滚动 + 谁回来谁结算）没在真机上计过时，**下次开工第一件事就是装它并在 3000 张上复测进度与耗时**。
2. 渐隐 200ms 的曲线没有逐帧证据（设备屏幕录制只有 ~6fps）。
3. 回收站恢复后「全部照片」合计不同步（见上）。

---

## R1 收尾补测：最终包真机复测（2026-11-26 晚）

**为什么补**：R1 交接单遗留第 1 条 —— 最终版（`deleteInBatches` 改「谁回来谁结算」）当时因手机锁屏、vivo 安装框过不去，没装上手机；手机上跑的是中间版（窗口屏障版，进度正常但 3000 张 48.6s）。

### 装包与确认

- `adb install -r FastGallery-0.9.1-r1-arm64.apk` → `Success`（覆盖升级，versionCode 10）
- `adb pull` 回来的 `base.apk` SHA-256 `19B11BC6…53DBD3`，与交付包**逐字节一致**，确认跑的是最终版
- 冷启动 `am start -W` COLD **189ms**（交接基线 177ms，偏差 12ms）

### 进度条：已闭合

回收站模式删 `FG_R1_Time4`（3000 张），逐帧采样（`logs/r1-final-seq-*.png`）：

- 8.3s 屏显「正在删除 **568 / 3000**」
- 27.4s 屏显「正在删除 **1800 / 3000**」

不再是「0 / 3000 挂到最后一刻跳满」。R1 交接单遗留第 1 条的**核心问题已闭合**。

### 耗时：慢在回收站路径，不在批量参数

| 删除方式 | 3000 张 | 速率 |
|---|---|---|
| 移入回收站（手机原配置） | 约 36–41s（34.8s 时还剩 731） | ~75–85 张/s |
| 直接删除（对照） | **8.32s** | ~360 张/s |

根因（读 `DeleteEngine.delete()` + `TrashStore.move()` 确认）：回收站分支是**串行 for 循环**，每个文件依次做「`MediaPaths.absolutePath` 查询 → `renameTo` → 每文件一次 `MediaScannerConnection.scanFile` → 每文件一条 Room `insert` → `settle()`」。`BATCH_PARALLELISM=4` / `CHUNK=100` 只作用于直删分支，对这条路径完全无效。

**结论**：交接单「如果是 45s 以上，先查 `BATCH_PARALLELISM` 和 `CHUNK`」这个怀疑可以排除。直删 3000 张 8.3s 与 R1 记录的 500 张 1.1s 外推一致，说明批量策略本身没问题；36–41s 是回收站实现的固有成本，不是回归。要提速必须改 `TrashStore`（批量 insert、scanFile 延后合并、rename 并行），属新工作量，建议单列，不要在 R2 里顺手做。

### 顺手发现（待定）

「直接删除（不确认）」模式下，文件夹批量删除**仍然弹自家确认框**（文案「此操作无法撤销」，与回收站的「可在最近删除中恢复」不同）。设置项语义与行为不完全一致，需确认是 R1 有意让二次确认始终生效，还是漏了分支。

### 收尾状态

- 手机删除方式已还原为「移入回收站」，测试壳 `FG_R1_Time5/6` 已删除
- 回收站现有 **12500 条**待清（几乎全是 2.8KB 合成图，约 35MB），等用户确认后清空
- `FG_R2_Big`（4000）/ `FG_R2_Small`（200）基线完好，未动
- 本次只改本文件，未动业务代码；R2 一行未写

---

## R2：触摸与滚动手感（2026-11-26，tag `r2-touch`，版本 0.9.2-r2 / versionCode 11）

按 `docs/R2交接.md` §4 文件清单动手，范围没扩。

### 改了什么

| 文件 | 改动 |
|---|---|
| `ui/common/SwipeSelectController.kt`（新） | 长按进多选 + 滑动区间选中 + 边缘自动滚动，网格页与文件夹页共用；页面差异全走回调 |
| `ui/grid/GridTouchController.kt` | 变薄封装，只留双指捏合（`ScaleGestureDetector` 原样搬过来），选择逻辑整体委托给上面那个 |
| `ui/grid/GridAdapter.kt` | 加只读 `refAt(position)`；`prefetchAround` 加 `direction` 参数（默认 0 = R1 行为） |
| `ui/grid/GridActivity.kt` | 视图缓存放大到一屏（上限 24）、预取沿滚动方向多取一屏 |
| `ui/folders/FoldersAdapter.kt` | 加 `keyAt` / `selectRange`，长按从 `OnLongClickListener` 交给控制器；勾选样式仍走 `PAYLOAD_SELECTION` 局部刷新 |
| `ui/folders/FoldersActivity.kt` | 接上控制器；拖选把整段 key 写回状态，顶栏计数立即刷新 |
| `ui/folders/FoldersViewModel.kt` | 加 `setSelectedKeys(keys)` 一行转发 |

边缘滚动参数：**触发区 1/8 → 1/6 屏**，速度从「恒定 0.5 屏/秒」改成 **0.3–2.5 屏/秒按深度线性加速**（`SwipeSelectController.edgeStepPx` 是纯函数，可直接算）。

### B5 性能：A/B 实测，撤掉了 `setHasFixedSize(true)`

同一台机、同一目录（`全部照片`，本次 4299 张）、同一个脚本手势（`input swipe` 250ms 快滑，10 次为一段）：

| 配置 | 总帧 | 抖动帧 | 抖动率 |
|---|---|---|---|
| 三项全关（改前） | 617 | 2 | **0.33%** |
| 三项全开（含 `setHasFixedSize`） | 660 | 10 | **1.50%** |
| 只留 `setHasFixedSize` | — | — | **1.65%** |
| 缓存 + 预取，去掉 `setHasFixedSize` | — | 3 | **0.49%** |
| 最终包（三次采样） | — | 2 / 2 / 1 | **0.32% / 0.32% / 0.16%** |

- p99 在各配置下都是 30ms 左右，**多出来的抖动是"一次滑动一抖"**，跟 p99 尾巴无关
- 结论：**`setHasFixedSize(true)` 在这台机上是负优化**，实测 0.33% → 1.65%，已撤掉并在代码里留了注释防回改；剩下两项（一屏视图缓存、方向预取）与改前持平或略好
- **校准行**（`FG_R2_Small` 200 张，最终包）：0.32% / 0.32% / 0.16%，与 4299 张**完全一致** —— 说明抖动率是手势/设备底线，不是内容量，§5 的「达到帧底线」条款可用这条作证
- 归档基线（R1 包、人工滑动、4274 张）是 0.43% / p99 14ms；人工滑比脚本 250ms 快滑温和，两者不能直接比，所以本轮所有结论只取「同一天同一手势」的 A/B 对
- 冷启动 `am start -W`：166 / 171 / 178ms（基线 177ms），无回归

### B4 真机手感（网格 + 文件夹）

RecyclerView 实测范围 `[0,357]–[1260,2618]`（高 2261），触发区 377px。

| 场景 | 手指位置 | 保持 2s 的选中量 |
|---|---|---|
| 网格·触发区外 | y=2160 | 16 项（只按划线选中，不滚） |
| 网格·1/3 深度 | y=2366 | **106 项** |
| 网格·贴边 | y=2700 | **291 项**（约 2.5 屏/秒，符合曲线） |
| 文件夹·半深 | y=2450 | 9 个文件夹 |
| 文件夹·贴边 5s | y=2600 | **37 个文件夹**（连续，无漏选） |

- 上边缘那次只选到 16/17 项：因为列表本来就在顶部，往上滚不动 —— 不是 bug，换到底边两档后曲线正常
- 文件夹页顶行卡片勾选看着像没选上，放大后确认是**勾选徽标被工具栏裁掉**，滚下来看仍是选中态
- 松手即停：201 项选中后连拍三帧，计数与首行内容不变（差异来自缩略图补齐）
- **R1 衔接**：滑动选中 201 项 → 删除 → 4000 张变 **3799 张**，`logcat -b crash` 0 条
- 单击进查看器再返回，前后两帧像素差异 **0.02%**（位置保持）
- 快速滑动 10 次后满屏缩略图，无占位格、无空白
- **捏合没在真机复测**：本机无 root，`sendevent /dev/input/event5` 直接 Permission denied，adb 造不出双指。代码路径原样保留（`ScaleGestureDetector` 段未改一字），R1 的仪器测试仍覆盖这条，风险记为低

### 取舍与已知成本

- 文件夹页边缘滚动实际速度约为理论值一半（每个 tick 要重绑全屏卡片 + 4 张封面），但「越靠边越快」成立
- 视图缓存上限 24 个（约一屏格子数），是 P7 把 L1 收到 64MB 之后的折中，没敢按「一屏」硬算到 32
- §4 明确不做的没做：长按菜单、轻扫选择、拖到边缘再加速度、多选态拖拽重排
- 53 个单测全过（`gradlew test`），无新增用例（控制器逻辑是触摸分流，JVM 里没有可断言的输入）

### 收尾状态

- APK：`F:\AndroidDev\deliverables\0.9.2-r2\FastGallery-0.9.2-r2-arm64.apk`（16,128,020 字节，SHA-256 `96A8976B989E92E9E72388580125219205928B750642FD9FB41DDBD29F997DA0`），已装真机（覆盖升级 versionCode 11）
- 测试壳：`FG_R2_Folders`（30 个 × 3 张）是这轮临时建的，测完删了
- `FG_R2_Big` 原有 4000 张**本轮开头发现是空的**（上一轮被清过），按原规模重建，删掉 201 后现为 3799；`FG_R2_Small` 200 张保留 —— 两者都给 R3 复测留着，要清随时说
- 上一轮的 12500 条回收站仍是老样子，没动

---

## R3 亚麻色圆滑 UI + 小狐狸图标（2026-11-26）

### 做了什么

- **图标**：用户从三版抽象稿里选了「B 负形徽章」（橙圆角方 + 米白耳/尾缺口）。落地为自适应图标：`ic_launcher_foreground.webp`（216px 徽章贴 432×432 透明画布，实测最大半径 **129.5px ≤ 132px** 的 66/108 安全区，WEBP q90、9078 字节），`values/ic_launcher_background.xml` = `#F3EBDF`，Manifest 的 `icon`/`roundIcon` 一起改指 `@mipmap/ic_launcher`。标题栏徽标 `drawable/ic_fox.xml` 用 evenOdd 挖空生成（外轮廓 + 两耳 + 尾部按 sin 幂函数收细的扇环），三轮调参后成型。
- **配色**：`values/colors.xml` 新建 21 个语义色（页面底/卡片/次级容器/分隔线/主色/文字/危险/查看器/占位/遮罩/横幅），`values-night/colors.xml` 同名深色覆盖。**两处按计划书 §5.3「不够就加深」处理**：`delete_red` 由 `#C9503F` 加深到 `#B4402F`（4.08 → 4.66:1）；新增 `fg_primary_text=#A85E24`（4.57:1）专供浅底橙字。
- **主题**：`Theme.FastGallery` 补齐 M3 颜色属性、`colorBackground`/`windowBackground`、`forceDarkAllowed=false`、四档 `shapeAppearanceCorner*`（12/16/20/24dp）、`materialAlertDialogTheme`、`snackbarStyle`；新增 `Widget.FastGallery.Toolbar`、`Widget.FastGallery.Button.Chip`（+`.Danger`）、`ShapeAppearance.FastGallery.*`、`ThemeOverlay.FastGallery.Dialog`。弹窗第一版被 M3 叠成灰紫（按钮对比度 2.2:1），改成同时钉 `backgroundTint`/`colorSurface`/`colorSurfaceContainerHigh` 到 `fg_card`、overlay 的 `colorPrimary` 换 `fg_primary_text` 后正常。
- **13 个布局重写**：文件夹页（亚麻底 + 狐狸 logo + 胶囊权限条）、网格页（次级容器操作栏 + Chip.Danger 删除钮）、设置页（分组标题 12sp/字距 0.08、行高 52dp、按钮换 Chip）、回收站、查看器（黑底不动，删除钮 `viewer_danger`、底部条换全圆角 pill）、排序弹窗、`item_all_photos`/`item_folder`（卡片圆角 10→20dp、描边换 `fg_divider`）、`item_media`（保持直角，角标换深棕胶囊）、`item_trash`、`item_viewer_page`、`item_volume_header`、`view_selection_bar`。
- **红线**：除 `core/ui/SystemBars.kt` 的图标明暗外，**一行 `.kt` 未改** —— `git diff --stat -- "*.kt"` 为空。
- **有意的偏差**：没有新建 `values-night/themes.xml`（夜间颜色与 shape 全由 `colors-night` + 主题属性覆盖，空壳文件没必要），与原批准清单的出入在交付说明里点明。

### 实测数据（真机 iQOO Z10 Turbo Pro / Android 16 / 1260×2800）

- 冷启动 `am start -W` ×3：**193 / 189 / 184 ms**（R2 基线 166 / 171 / 178，慢 6–11ms，远小于 +150ms 门槛）。
- gfxinfo（250ms 快滑 ×10，同一手势）：**全部照片 4034 张 0.00% / 0.00% / 0.00%，p50 6ms、p99 10ms**（R2 基线 0.32 / 0.32 / 0.16、p99≈30ms）→ 不但没退，还更好；`FG_R2_Big` 3799 张 0.00% ×3、p99 12ms。
- `FG_R2_Small` 200 张：手势撞到列表底部回弹时 3.37–4.09%（p99 29ms，与基线 p99≈30ms 持平）。诊断：先滑到底再 reset，往回滑 5 次（全程不碰边缘）→ **0.00%、p99 11ms**。结论：抖动来自边缘回弹动画，不是换皮引入；**R2 包无法降级安装（`INSTALL_FAILED_VERSION_DOWNGRADE`，11 < 12）**，所以没做严格 A/B，用同手势 + 诊断实验作证。
- 浅色逐页：文件夹 / 网格 / 多选态 / 删除确认 / 排序弹窗 / 设置 / 回收站空态 / 查看器；深色逐页：文件夹 / 网格多选 / 设置 / 排序弹窗 / 回收站空态 / 查看器 —— 无白块、无看不清的字。
- 系统字体 **1.3 倍**下文件夹、网格、设置、查看器四页均未裁字未崩，测完还原 1.0。
- 9 类格式（JPG/PNG/静态 WebP/动图 WebP/GIF/APNG/静态 AVIF/动图 AVIF/HEIC）全部通过；四种动图在查看器连拍两帧比对（3.39–4.24% 像素变化）证明在播。

### §6 功能回归（R3 包上重跑）

| 项 | 结果 |
|---|---|
| 网格多选 → 删除（回收站模式） | ✅ 3799→3796，Snackbar「已移入回收站3项」+ 撤销 |
| 回收站 恢复 / 彻底删除 / 清空 | ✅ 恢复 1 项、彻底删除 1 项、清空后空态「回收站是空的」 |
| 文件夹 置顶 / 取消置顶 | ✅ 卡片带「· 已置顶」并排到首位，菜单同步变「取消置顶」 |
| 文件夹 隐藏 / 取消隐藏 | ✅ 隐藏后从常规列表消失，打开「显示隐藏的文件夹」后在**列表末尾**以「· 已置顶 · 已隐藏」出现，可长按取消 |
| 删除前确认 | ✅ 弹窗「删除 1 项？/删除后无法恢复」，取消=橙、删除=红 |
| 查看器 双击缩放 | ✅ 图片由留黑边变为满屏 |
| 查看器 翻页 | ✅ 1/3796 → 2/3796 |
| 查看器 下拉退出 | ✅ 回到网格，位置不变 |
| 视频 封面 / 时长 / 外部播放 / 返回 | ✅ 封面 + 00:13 角标；点击出「用其他应用打开」→ 进系统播放器播放；返回后目录、计数、角标均正常 |
| crash | ✅ 无退出记录（`dumpsys activity exitinfo` 查不到 com.fastgallery.local；本机 logcat 被 ROM 屏蔽） |
| 捏合变列 / 双指缩放 | ⚠️ 未在真机复测：无 root，`sendevent` 造不出双指，代码原样未改 |

### 出包

| 包 | 体积 | SHA-256 |
|---|---|---|
| `FastGallery-0.10.0-r3-arm64.apk` | 16,143,393 B | `499D76C6A68396C10492645DCBE31C640DDC0A4FC8D1FDBFF229595D8CE70E66` |
| `FastGallery-0.10.0-r3-universal.apk` | 28,512,044 B | `BB73038E148A898E37DD1397F6B9C8B32353C2C25AE8705EE2B231DD64BCC308` |

两包 `versionCode=12` / `versionName=0.10.0-r3`，`aapt2` 确认 ABI 分别为 `arm64-v8a` 与 `arm64-v8a,armeabi-v7a`。universal 包已在真机 `install -r` 成功并冷启动 187ms，证明交付物可用。

### 收尾状态

- 手机设置已还原：字体 1.0、删除方式「删除前确认」、「显示隐藏的文件夹」开、已隐藏 0 个、网格 5 列、时间/降序、名称为降序。
- 测试壳已按用户确认**全部清场**：`FG_R2_Big` / `FG_R2_Small` / `FG_R3_Formats` 连图带目录删除，另清掉本轮误存到 `/sdcard` 根目录的 18 张测试截图（`f1–f7 / g1–g3 / h1,h2 / p1 / s1–s4 / z1.png`）与两个录屏 `fgvid*.mp4`，随后 `content call --method scan_volume` 重扫。App 内「全部照片」从 4032 → **8 张**（WeiXin 1 / Screenshots 3 / QQ 3 / manuscript 1），真实相册一张未动。
- `FG_R2_Big` 本轮为验回收站删了 3 张，恢复了 1 张、彻底删 1 张、清空 1 张，清场前为 3797 张。

## R4 改名「狐图快看」+ 三处外观品质债（2026-11-27，tag `r4-polish`，版本 0.11.0-r4 / versionCode 13）

本轮范围由用户当面拍板：**A + B + C 全做**，其中 B1（双指手势）明确跳过，且用户当场取消了三项重活 —— **真机全量回归、gfxinfo 对照、重建 4000 张压测目录**，所以这一轮只做"改完 + 抓够证据"，不做 R3 那种逐条验收。

### 做了什么

**C：应用名改「狐图快看」**（只改显示名，包名不动）

- `strings.xml` 三处：`app_name`、`folders_title`（文件夹页标题）、`all_files_manual_hint`（设置路径里那句"系统设置 → 应用 → 极速图库 → 权限"）。
- `AndroidManifest.xml` 的 `android:label` 引用 `@string/app_name`，不用改；`aapt2 dump badging` 复核 `application-label:'狐图快看'`。
- **`applicationId` 仍是 `com.fastgallery.local`**：改包名等于换应用，原来的数据、回收站、签名覆盖升级全断，不属于"改名"范畴。

**A1：删除类弹窗按钮统一红**

- 根因不是"某处写错"，是 `ThemeOverlay.FastGallery.Dialog` 只有**一个** positive 位（浅底橙字 `fg_primary_text`），排序弹窗的「应用」和删除弹窗的「删除」共用它。
- 新建 `ui/common/DangerDialog.kt` 的 `AlertDialog.tintDangerPositive(context)`，在 `show()` 之后把 positive 按钮染 `delete_red`；`MaterialAlertDialogBuilder` 的按钮 View 是 show 时才挂上来的，show 之前 `getButton()` 返回 null —— 这条写进了注释。
- 6 个删除类弹窗全部改用它：`GridActivity.confirmDelete`、`FoldersActivity` 批量删文件夹、`ViewerActivity` 删除、`TrashActivity` 彻底删除 + 清空。排序弹窗（`GridActivity` / `SettingsActivity` / `FoldersActivity`）保持橙，不动。
- 顺手把 4 处原来手抄的 `getButton(...).setTextColor(...)` 收进这个方法，`AlertDialog` / `ContextCompat` 两个 import 一起删掉。

**A2：多选勾选盘改成"橙盘 + 深色勾"**

- `ic_check.xml` 原来是"白色实心圆 + 勾"，`fillColor="#FFFFFF"` 写死在 vector 里，压在浅色照片上整块看不见。
- 改成**只画勾号**，盘面交给使用方：网格 `item_media.xml` 的 `selectionCheck` 加 `background=@drawable/bg_check_selected`（`?attr/colorPrimary` 的橙盘）+ `padding 4dp`，颜色靠 `android:tint="?attr/colorOnPrimary"` 跟随主题（浅色 `#3D322A` on `#E58A4B` = 4.75:1，深色 `#1C1815` on `#F0A06A` = 8.5:1，两边都过非文本 3:1）。尺寸 22dp / 24dp 一个没动。
- 文件夹页 `FoldersAdapter.bindSelection` 同步：选中才 `setImageResource(ic_check)`，未选中 `0`。原来未选中态会被那张白色实心盘把空心圈整个盖成白块，跟 `bg_check_ring` 注释写的"半透明深底 + 白描边"对不上 —— 现在未选中是干净的空心圈。两页终于一套。

**A3：清空回收站的按钮文案**

- 新增 `trash_clear_ok`＝「清空」，`TrashActivity.confirmClear` 从复用的 `delete_confirm_ok`（「删除」）换过去；正文是"清空回收站里 N 项？"，按钮终于是「清空」。

**版本**：`versionCode 12 → 13`，`versionName 0.10.0-r3 → 0.11.0-r4`。

### 验证（用户取消了全量回归，这里只留实际做过的）

| 项 | 结果 |
|---|---|
| 单测 | ✅ `--offline test`：**8 suite / 53 例全绿**（本轮无新增用例） |
| 构建 | ✅ arm64 与 universal 两包 `assembleRelease` 成功，R8 / lintVital 均通过 |
| 应用名 | ✅ `aapt2 dump badging`：`application-label:'狐图快看'`；文件夹页标题实测「狐图快看」 |
| A1 浅色 | ✅ 删除确认「取消橙 / 删除红」、排序「取消橙 / 应用橙」互不串色 |
| A1 深色 | ✅ 删除确认「取消橙 / 删除红」；排序弹窗仍是双橙 |
| A2 浅/深 | ✅ 浅色：橙盘 + 深棕勾压在白底示意图上也清楚；深色：橙盘 + 近黑勾同样可辨 |
| A3 | ✅ 回收站有 3 项时点溢出菜单「清空回收站」→ 弹窗「清空回收站里 3 项？」按钮是**红色的「清空」** |
| 回收站链路（顺带） | ✅ 移入 3 张测试图 → 彻底删除 1 项（「删除」红）→ 清空剩 2 项 → 空态「回收站是空的」 |
| 字体 1.3 | ✅ 文件夹页、网格页未裁字（设置 / 查看器两页这轮没补） |
| crash | ✅ `dumpsys activity exitinfo` 查不到 `com.fastgallery.local` |
| 冷启动 | ⚠️ 只在装机后量大一次 `am start -W`：**190ms**（COLD），没做 ×3 |
| gfxinfo | ⛔ 本轮未测（用户指定不做），**R4 没有可比的帧率数字**，0.00% 基线沿用 R3 |
| 双指手势 / 图标遮罩 / 回弹定性 | ⛔ 未做（B1 用户跳过；B2 需在启动器里手切遮罩；B3 依赖 gfx） |

证据目录：`F:\AndroidDev\logs\r4\`（`r4-folders-light/dark`、`r4-grid-light/dark`、`r4-grid-select-light/dark`、`r4-dialog-delete-light/dark`、`r4-dialog-sort-light/dark`、`r4-settings-light/dark`、`r4-trash-empty-light/dark`、`r4-viewer-dark`、`r4-dialog-trashclear-light`、`r4-dialog-trashpurge-light`、`r4-font13-folders/grid`、`r4-settings-restored`）。

### 出包

| 包 | 体积 | SHA-256 |
|---|---|---|
| `FastGallery-0.11.0-r4-arm64.apk` | 16,143,813 B | `2E061A217F1194C5ED74302364E1B04433985A7EC98A966213AF5E75A09C1A73` |
| `FastGallery-0.11.0-r4-universal.apk` | 28,512,464 B | `759C99D7160E7123A6E357F0321C501343457D5D40D6FD366D50D2F6CC51674A` |

`aapt2` 复核：两包 `versionCode=13` / `versionName=0.11.0-r4`，ABI 分别 `arm64-v8a` 与 `arm64-v8a,armeabi-v7a`。universal 包已在真机 `install -r` 成功（12→13 覆盖升级）。

### 收尾状态

- 手机装着 `0.11.0-r4`（universal，`versionCode 13`）。
- 设置已还原：字体 1.0、浅色、删除方式「删除前确认」、「显示视频」开、「显示只有视频的文件夹」开、「显示隐藏的文件夹」开、已隐藏 0 个、网格 5 列 / 时间降序。
- 回收站空；测试图 `Pictures/FG_R4_Trash`（3 张 base.jpg）连目录已删，`scan_volume` 重扫后「全部照片」回到 6 张（WeiXin 1 / Screenshots 1 / QQ 3 / manuscript 1）—— 与 R3 交接单写的 8 张差 2 张，本轮开工时就只有 6 张（Screenshots 3→1 的差异不是本轮造成的，真实相册一张没动）。

## R5 验收补齐（2026-11-27，代码零改动、未出新包，版本仍是 0.11.0-r4 / versionCode 13）

**范围**：R4 交接单 §3 的 V1–V6。用户本轮要求"全量验收 + 单测回归 + 现状截图留档"。

### V1 gfxinfo 对照（重建 4000 张压测目录后）

按 §6 重建 `Pictures/FG_R4_Big`：`seq -w 2 4000` 复制耗时 102s，`scan_volume` 后图片 6 → 4006。

| 场景 | 帧数 | Janky | p50 | p99 | GPU p99 | 对照结论 |
|---|---|---|---|---|---|---|
| 全部照片 4006 张 | 469 | 0（0.00%） | 5ms | 10ms | 4ms | 与 R3 的 472 帧 / 0.00% / p99 10ms 持平 |
| FG_R4_Big 首测 | 471 | 0（0.00%） | 5ms | 9ms | 4ms | 优于 R2 大目录的 p99 12ms |
| FG_R4_Big 复测 | 471 | 0（0.00%） | 6ms | 11ms | 4ms | 持平 |
| FG_R4_Big 连续三段 | 235×3 | 0 / 0 / 1（0.43%） | 6ms | 10–11ms | 4ms | 第三段单帧，成因见 V4 |

`Slow UI thread / Slow bitmap uploads / Slow issue draw commands` 全为 0。

### V4 小目录撞底回弹——**R4 的 3–4% 复现不出，且与 overscroll 无关**

建 `Pictures/FG_R5_Small`（200 张，与 R2/R3 同形态）。干净手势（0.55s 间隔、单向 5 次、单次 1300px）：

| 段 | Janky | p99 | GPU p99 |
|---|---|---|---|
| C 顶部不碰边缘 | 0（0.00%） | 10ms | 4ms |
| A1 / A2 / A3 撞底回弹 | 0 / 0 / 1（0.43%） | 10ms | 4ms |

**撞不撞底边没有差别。** 关键对照：同目录换成"每 0.3s 一次、36 次来回拖"的高密度手势，立刻变成 0.85–2.15% / p99 15–19ms / GPU p99 12–14ms；把 4000 张目录放进同一时间窗也是 1.29–1.70%（说明**目录大小不是变量**）；熄屏静置 4 分钟 CPU 89→35°C 后重测仍 0.85–2.15%（说明**温度不是变量**）。唯一变量是**手势密度** → GPU 时钟状态。

`dumpsys SurfaceFlinger --latency <layer>` 在这台 ROM 返回 0 条记录，SF 帧对照做不了，改用"同手势不同滚动位置"A/B 替代。

结论：R4 交接单里"回弹动画导致掉帧"的假设不成立，按红线**不改代码**。

### V5 字体 1.3

设置页：长标签「文件夹排序 · 名称 / 降序」「网格排序 · 时间 / 降序」单行不省略；三行说明文案完整换行；底部「移入回收站（可恢复）」「SD 卡 / U 盘删除不进回收站」「版本 0.11.0-r4」全在屏内（版本行 y 2629–2702 / 屏高 2800）。
查看器页：标题 `mmexport1…24444.jpg` 单行中部省略，计数 `1 / 1` 与删除按钮不重叠。

### V6 九类格式

`Pictures/FG_R5_Fmt`：8 个自造样本 + R3 的 `t-heic.heic` + `t-video.mp4`，网格显示「9 张 · 1 视频」。

- 静态：jpg / png / webp / avif / heic 全部正常渲染，帧间像素差 0.00（heic 显示 10/10 真实秋景图）。
- 动图：webp-anim 7.71 / gif 10.31 / avif-anim 7.99 / apng 9.30（裁中心区像素差，静态对照 0.00）。
- mp4 进播放器正常播放。
- 坑：查看器工具栏会自动淡出，**整屏连拍对比不可用**，必须裁掉工具栏区再比。

### 单测

`--offline test --rerun-tasks`（强制重跑）：**suite=8 / cases=53 / failed=0 / skipped=0**。

### V2 / V3 仍未验

无 root 造不出第二根指，图标遮罩只能在启动器手切 —— 这两项留给用户手动，步骤写在 `docs/R5验收报告.md` §7。

### 收尾状态

- 三个测试目录（FG_R4_Big / FG_R5_Small / FG_R5_Fmt）连目录已删并 `scan_volume` 重扫：图片 **6**、视频 **1**。
- 字体 1.0；`screen_off_timeout` 由测试期的 1800000 还原成 300000。
- 设置项与 R4 交接单一致（5 列 / 时间降序 / 名称降序 / 显示视频开 / 只有视频的文件夹开 / 显示隐藏开 / 已隐藏 0 / 删除前确认），回收站空，浅色主题。
- 应用未重装，仍是 `0.11.0-r4` / 13。

证据 `F:\AndroidDev\logs\r5\`（截图 `v1-big-grid`/`v5-font13-*`/`v6-grid`/`v6-open-01..10`/`anim-*`/`r5-final-*`，原始 gfx `gfx-*`/`seq-*`/`edge-*`/`cool-*`/`ab-*`）。报告见 `docs/R5验收报告.md`。

## SD1 度量与基线（2026-11-27，纯埋点、零业务逻辑改动，测包 0.11.1-sd1perf / versionCode 14）

按《极速图库-SD卡性能优化计划书》§4.1 只做 SD1：加 13 个打点、建完整版语料（1500×20 = 3 万文件）、真机采 8 场景基线。**没有动扫描算法、缩略图、封面并发和 UI。**

### 埋点

新建 `core/perf/Perf.kt`（`enabled = BuildConfig.DEBUG || Log.isLoggable("FastGalleryPerf", INFO)`，关闭时首行 return）。12 个约定点全部落地：`scan.stat` / `scan.walk` / `scan.sniff` / `scan.aggregate` / `scan.persist` / `scan.total` / `folders.publish` / `grid.cardScan` / `grid.firstPage` / `thumb.decode` / `thumb.l2hit` / `thumb.peak` / `cover.decode` / `cover.compose` / `cover.requests` / `folders.firstScreen`（`P2Perf`/`P3Perf` 两处旧名统一成本轮名）。第 13 个 `thumb.firstOnScreen` 是清单外补的（§2 T5 需要），已在开工前向用户说明并获认可。

`DirectScanner.scan` 加了 `ScanStats(total/walk/sniff/dirs/files/sniffed)` + 可选 `onStats` 回调（默认空实现，旧调用与 `DirectScannerTest` 不受影响）。

### 语料

`/storage/8348-141F/`：`DCIM/FGSD/F0001..F1500`（各 20 张）、`NM01..NM30`（`.nomedia`）、`DEEP1..DEEP3/l1..l4`、`DCIM/FGBIG/BIG10K`（10,000 张）、`Movies/FGSD_Video/V01,V02`（各 10 个 64 字节最小 mp4）。核对：`entries=40,035` / `folders=1,506` / 展示层 `1,504 目录 / 40,015 图`。生成脚本 `F:\AndroidDev\testdata\sd1\sd1_corpus.sh`，整套约 46 分钟（10k 大目录受 exFAT 目录膨胀拖慢，约 178 文件/分钟）。

### 基线（每场景 3 次取中位，详见 `docs/reports/SD1-基线.md`）

- 首扫 18,715 ms（walk 6,592 / sniff 11,989）；二次冷启动首屏 340 ms，但**仍全扫 18,746 ms**。
- 进 1 万张目录 18,905 ms，其中 `grid.cardScan` 18,871 ms；**60s TTL 内再进同一目录只要 58 ms**。
- "全部照片"首屏 19,014 ms；内置卷增量刷新 244 ms；PSS 94 MB。
- 1500 目录滚动：短滚 0.56% / 0.81%（另一例冷态 98.21%），全量滚动 0.20% / p99 26 ms；`cover.requests` 累计 1,496、`cover.decode` **≥6,000**（1,496 卡 × 4 张，印证 §1.4 的 6000 次假设）。
- 并发实证：启动扫 + 进目录扫同时打卡，单次扫从 18.7s 放大到 **103s / 135s**。

### 结论（SD2 照着做）

1. 进目录 18.9s 里 18.8s 是全卡扫，不是解码；扫完只差 130ms 就出首屏 → 瓶颈 100% 是"重复全卡扫"。
2. 二次冷启动的 340ms 只是"先看旧快照"，后台照样全扫 18.7s。
3. 首扫期间主线程会"假死"（`InputDispatcher` 报 `not responsive`、40 连滑渲染 0 帧），SD2 必须先查清谁在占主线程，否则目录变快、卡顿感依旧。
4. 同一卷必须串行扫，否则 A/B 数据会互相打架。

### 收尾状态

- 单测 `suite=8 / cases=53 / failed=0`；测包 27.19 MB，SHA-256 `F7952F75F7DE9DC648F2B413FB973DF1C12FF6231AACC0853C6D55810E210D19`，已 `install -r` 装机（vc 14）。
- **s8（插拔卡后）未测**：`MEDIA_UNMOUNTED/MOUNTED` 是系统保护广播，`adb` 发不出去，只能人手拔插。
- 代码未提交、未打 tag（纯埋点，是否单独 commit 由用户定）。
- 证据 `F:\AndroidDev\logs\sd1\`，采集脚本 `scripts\sd1-baseline.ps1`，报告 `docs/reports/SD1-基线.md` + `docs/reports/SD1交接.md`。**本轮结束，未动 SD2。**

## SD2 卡卷快源 + 双源合并 + 同卷串行（2026-11-27，tag `sd2-fast`，版本 0.11.2-sd2fast / versionCode 14）

### 判断
计划书 §4.2 的四件事（快源、两段式发布、双源合并去重、同卷串行）代码全落地，60 例单测全绿；但**"卡卷 MediaStore 快源"在这台机器上一行也读不到**，所以 T1「3 秒出目录」没达成——原因是 ROM，不是代码。真正拿到的收益是"文件夹页与网格页共用同一次扫描"。

### 做法
- `VolumeInfo` 加 `mediaStoreVolumeName`（`StorageVolume.getMediaStoreVolumeName()`，取不到退 `uuid.lowercase()`；大写卷名会 `Volume not found`，实测）。
- `MediaStoreSource` 扩到卡卷：`ref` 仍取 `DATA` 绝对路径（删除/FileProvider/查看器一行不改），`thumbUri` 存 content URI；视频带 `DURATION`；新增 `ms.query` 打点。
- 新增 `EntryMerger`（小写全路径合并，MediaStore 行优先）+ `VolumeScanGate`（每卷一把 Mutex，结果留 60 s 可复用，锁内二次判断）。
- `FolderRepository.refreshVolumeInternal` 两段式：段 1 快源聚合后**立刻 publish**（`fromCache=true`、不写库、挂内存覆盖层），段 2 直扫合并后写库并摘覆盖层；段 1 为 0 行不发布空态，段 2 空但段 1 有行时**不写库**（避免清空已显示目录）。
- `GridRepository.cardItems` 改 `suspend` 走 gate，删掉自带缓存；`ServiceLocator` 注入同一实例。

### 数字（同机同语料，中位）
- 进 BIG10K：18,905 ms → **39 ms**（✅ T4 300 ms）；TTL 二次 61 ms。
- 全部照片：19,014 ms → **322 ms**（✅ T8 1 s）。
- 扫卡中进目录：**14,941 ms**（等锁 + 复用同一份结果，不再出现 103–135 s 并发放大）。
- 清数据首扫：18,967 ms（SD1 原始日志 18,639 ms，同量级）；二次冷启动首屏 324 ms、后台仍全扫 18,462 ms（SD4 的活）。
- 内置卷增量 237 ms（未改）；PSS 106.8 MB；单测 60 例 / 0 失败。

### 阻塞发现：卡卷 MediaStore 对第三方不可见
shell 侧同 URI 40,015 行、应用内只取 `_id` 0 行；同一段代码查 primary 有 1 行（临时塞图）；改 `MANAGE_EXTERNAL_STORAGE`/`READ_EXTERNAL_STORAGE` appop、重启 MediaProvider 进程均无效 → ZUI 定制 MediaProvider 静默返回空。另发现卡卷 40,015 行 `_size` 整列 NULL，旧 `size<=0` 过滤会把整卷滤空，已改为"只丢明确为 0 的行"。

### 顺带更正
SD1 表里 T1=149,523 ms 是 40 次滑动循环本身的耗时（40×3.7 s），不是 App 出目录时间；SD1 原始日志里同样是一次 18.6 s 扫描 + 一次发布。主线程假死本轮未复现（`debuggerd` 需 root 被拒，`gfxinfo` 扫卡期连滑 12 次出 244 帧 / janky 8.6% / P90 28 ms）。

### 收尾状态
单测 `cases=60 / failed=0`；测包 27.21 MB，SHA-256 `1BE8D15138D30B73131CDCFEAEC78B5303F0F056D01BB7B9BBF305A56334E7A5`，已装机（vc 14）。证据 `F:\AndroidDev\logs\sd2\`，交接 `docs/reports/SD2-交接.md`（**§8 是给 SD4 的开工交接**）。

### 下一步（已定）
用户选定 **B → A**：下一轮先做 **SD4**（渐进发布 + 增量 + IO 配额），SD3 后置。跳级代价：SD4 要自己建 `dir_index` / `media_index` 两张表（详见 `docs/reports/SD2-交接.md` §8.2）。SD4 的 A/B 基线（18.4–19.0 s / 324 ms / 39 ms / 322 ms / 106.8 MB / 60 例）见 §8.5。

## SD4 增量扫描 + 渐进发布 + IO 配额（2026-11-27，版本 0.11.3-sd4inc / versionCode 14）

### 判断
计划书 §4.4 六件事全部落地，**T1（二次冷启动 ≤5 s）与 T3（新增 100 张 ≤2 s）都达标**：803–826 ms / 1,022–1,031 ms。首次全盘扫描和掉帧 A/B **这轮没拿到可信数字**——不是代码慢，是设备在这轮中途文件级 IO 退化了 50 倍（见"环境异常"）。

### 做法
- 自建两张表（跳级代价）：`dir_index`（卷+相对目录 → `mtime/fileCount/dirCount/scannedAt`）、`media_index`（卷+绝对路径 → `size/modified/isVideo/durationMs/mime/thumbUri`）+ `idx_media_folder(volumeId, folderPath, modified, path)`（留给 SD3 的键集分页）。`GalleryDatabase` 升 v4，`MIGRATION_3_4` 建表。
- `DirectScanner` 重写成"**不碰数据库**"的 suspend 扫描器：`FULL` / `INCREMENTAL`（目录指纹全等就整目录跳过）/ `pruneTo`（只走"变了的目录 + 祖先链"，其余子树整棵从索引铺回来，一次 readdir 都不做）。`verifyFast` 在 10 分钟窗口内只 stat 目录（1536 个 = 13 ms）。
- `CardIo` 配额：`scan1 / thumb2 / cover2 / prefetch1` + 外部总闸 4，`CardIo.peak` 打点；缩略图/封面都接上了。
- `FolderRepository`：`refreshAll(forceFull)` 只在扫完整后才 `touch(lastScanAt)`；`persistScanIndex` 单事务先删后插（500/1000 分块）；`onScanTick` 200 ms 进度 + 500 ms 覆盖层渐进发布；`rebuildIndex` 入口在文件夹页溢出菜单（二次确认）；删目录/拔卡同步清索引；中途被打断（`aborted`）**不落库**（半份索引会让 `verifyFast` 误判"卡没动"）。
- 聚合：`FolderAggregator.aggregate` 改**单遍 top4**，与旧实现逐字段一致（新增随机语料对照测试）。
- UI：文件夹页新增 2 dp 进度条 + "正在扫描 · 已发现 N 个文件夹"；`renderRows` 用分组引用相等守卫，避免只改进度时重建 1500 行。

### 数字（同机同语料）
- 二次冷启动（窗口内、卡没动）：`scan.total` **803 / 826 ms**（`fast=true`，`scan.fast` 13 ms）；基线 18.4–19.0 s → **T1 达标**。
- 新增 100 张后：`scan.total` **1,022 / 1,031 ms**（`fast=false`，`walkMs` 164/168、`skippedDirs=1535`、`reusedFiles=20`、`sniffed=101`、`scan.index` 15 ms 只写 1 个目录）→ **T3 达标**。
- `CardIo` 峰值 **inFlight=2**；PSS **92.6 MB**（SD2 106.8 MB）；单测 **75 例 / 0 失败**。

### 环境异常（下轮开工先复测）
19:30 之后这台机的卡**文件内容读从 0.4 ms 退化到 ~20 ms**（100 次 `cat` 一张 2.8 KB jpg：2.1–2.25 s；`ls -R DCIM` 44,810 条目 14.3 s，SD1 时是 6.6 s），而目录 stat 仍快（1534 个目录 0.32 s）。后果：40k 文件的首扫要十几分钟，`s1` 420 s 只走完 134 个目录。同期 MediaProvider 在重建卡索引（每秒上千行 insert），我们的 300 ms 防抖每 ~1 s 重扫一次内置卷并发布，界面持续重建、`InputDispatcher` 报 `not responsive`、`gfxinfo` 记 0 帧。**所以首扫与掉帧本轮只能记欠账**；掉帧另有一条"非同手势"数据（20 上+20 下、260 ms）3.15/3.45/3.74%，与基线 0.56/0.81% 不可比。

### 两个必须记住的结论
1. **`THREAD_PRIORITY_BACKGROUND` 不能用于扫卡**：Android 把它归进后台 cgroup（≈5% CPU），全盘扫描从 18 s 掉到"3 s 一个目录"，已撤回（代码留注释）。
2. **SD2 的"卡卷 MediaStore 第三方不可见"要修正**：系统重建卡索引后，`ms.query volume=8348-141F rows=40015`、`scan.quick entries=40035 ms=1710` —— 之前的 0 行是"卡还没入库"。**SD3 应把快源重新纳入设计。**

### 收尾状态
单测 `cases=75 / failed=0`；APK 27.24 MB，SHA-256 `88FFD11BB18029497B29D21DEA14FF8C1CC617B87DC8E3E953E59F192BB81EB8`，已装机（vc 14）。证据 `F:\AndroidDev\logs\sd1\`，交接 `docs/reports/SD4-交接.md`。已提交 `fb05921` 并打 tag `sd4-inc`（含原先未跟踪的 `docs/refs/`）。欠账：首扫 A/B、同手势掉帧、`s2`（超窗增量）、真实插拔卡。

## SD3 文件级索引 + 键集分页（2026-11-27，版本 0.11.4-sd3index / versionCode 14）

### 判断
计划书 §4.3 的目标全部达成：**进 1 万张目录首屏 39 / 48 ms（基线 18,905 ms）、"全部照片"首屏 83 / 87 ms（基线 19,014 ms）、二次冷启动 88 / 101 ms（SD4 803–826 ms）**，且目录入口是 `grid.cardIndex scanned=false ms=0–1`——一条 SQL 出页、一个目录都没扫。SD4 交接欠的 `loadIndex()` 全量读同时修掉（整卷跳过时连 4 万文件行都不读）。

### 做法
- DB 升 **v5**，`MIGRATION_4_5` 只加一条索引 `idx_media_time(volumeId, modified, path)`（`idx_media_folder` 的 `folderPath` 夹在中间，全卷分页用不上）。
- 新建 `CardIndexPageSource`（键集分页，谓词与 `MediaOrder.compare` 等价）；`GridRepository` 的卡卷三处数据源（`cardFolderSource` / `allPhotosSource` / `collectFolderItems`）全改查表，删掉 SD2 的 `cardItems` 内存缓存与 `CARD_SCAN_TTL_MS`。
- `DirectScanner.scanFolder(volume, folderPath)`：只扫一个目录（不递归）写 `dir_index` 指纹 + `media_index` 行；`dir_index` 已有该目录指纹就视为"没有媒体"。`GridRepository` 在 `dir_index.row()` 为空时才走它——**永不退化成全卡扫**。
- `FolderRepository.scanCardVolume` 重排：读 `dir_index` → `verifyFast`（只 stat 目录）→ **全等且 `Σ folder_index 张数 == countByVolume` 就整卷跳过**（`scan.total ... reused=true`，不读文件行、不聚合、不重写 `folder_index`）；SD2 的卡卷 MediaStore 快源从入口挪到该判定之后（命中时 `quick=0`，省掉 1.7 s）。
- `DeleteEngine`：`scanFile` 之后 `syncMediaIndex()`（按卷分组、500 一批 `deleteRefs`，打 `index.delete`），网格批量删/查看器单张删/删整目录共用。
- 未采纳 SD4 §7.3 的"卡卷 MediaStore 键集分页当主源"：本机卡卷行 `_size` 整列 NULL、且只在系统重建索引后可见；`media_index` 才是权威。旧 `grid.cardScan` 打点已不存在（脚本判据改成 `grid.cardIndex scanned=false`）。

### 数字（同机同语料，release 包）
- 1 万张目录：首次 39 / 48 ms（`scan` 零次，`cardIndex ms=1`），同进程二次 36 / 38 ms；SD1 是 18,905 ms / TTL 命中 58 ms。
- 全部照片：83 / 87 ms（`allPhotos=true`，之后无任何 `scan.*`）。
- 二次冷启动（窗口内）：`scan.fast` 25 / 31 ms + `scan.total` **88 / 101 ms**（`fast=true reused=true`）。
- 文件夹页首屏 `folders.firstScreen` **301 / 312 ms**（SD1 基线 340 ms）。
- 索引对账：40,035 行 = 40,165 jpg − 150（`NM01..NM30` 是 `.nomedia` 目录）+ 20 mp4；`BIG10K` 删一张后 10,000 → 9,999，`find` 也是 9,999。
- 单测 **85 例 / 0 失败**（新增 `CardIndexPagingTest` 5 例 + `DirectScannerFolderTest` 5 例）。

### 坑
1. release 包 `Lg.i` 静默，"要拿证据"的动作必须用 `Perf.mark`（本轮补了 `index.delete`）。
2. 本 ROM 上从网格按 BACK 直接退桌面 → `sd1-baseline.ps1` 加 `EnsureFolders`；新增 `scripts/sd3-evidence.ps1`（每次点击后校验"真的进了网格"）。
3. PowerShell `$log += Mark | Select-String` 会先塞全量日志再丢过滤结果，日志文件 300 KB 全是噪声 → 改成 `MarkWhere` 逐行过滤。
4. `.nomedia` 目录里的 150 张 jpg 不进索引（与既有语义一致），核对索引行数时必须先扣掉，否则误判丢行。
5. 删一张图仍会触发该目录"单目录重扫"（`reused=9999`，1,270 ms + 553 ms 写库）——目录指纹粒度的固有代价。
6. 删除验证误删了内置存储 1 张截图（"全部照片"跨卷，首项属于内置卷）；以后删除验证只在纯卡卷目录里做。

### 收尾状态
APK 27.26 MB，SHA-256 `9F482A7B65148ECBFF40EA010AA0C367B282098C9134A9AF3AE6A13C837FAAFC`，已装机（vc 14）。证据 `F:\AndroidDev\logs\sd3\`，交接 `docs/reports/SD3-交接.md`。欠账：首扫与掉帧（卡仍是退化态，`cat` 100 次 2.14 s）、DB 体积（release 无法 `run-as`）、`scanFolder` 兜底真机用例、大批量删除端到端。下一步按计划进 SD5（缩略图落盘）/ SD6（封面落盘），两者现在都可以直接从索引行取 `ref` / `thumbUri`，不要再扫目录。

## SD5 缩略图快路径 + 两段式（2026-11-27，版本 0.11.5-sd5thumb / versionCode 14）

### 判断
计划书 §4.5 的主链路已经跑通：`①thumbUri → ②EXIF 内嵌 → ③ImageDecoder → ④BitmapFactory` 四级顺序落在 `ThumbSource`，**phase1 走 EXIF 内嵌缩略图，纯解码 8 ms（目标 <25 ms，达标）**；phase1 铺满 8 格首屏 **172 / 177 / 191 / 201 ms**（一次冷 L2 一份新目录，中位数 ≈184 ms，远低于 1.0 s，但本机是横屏平板 4 列、首屏只有 8 格而不是验收里的 35 格）；热 L2 **324 / 346 ms**（8 格 7 格有图，唯一空格是 ROM 解不出来的 10bit AVIF）。phase2（列宽精解）在本语料上一律退到 ③：内嵌缩略图短边 240，`240*3=720 < 498*2=996`，按计划书"短边 ≥ target/1.5"被拒，所以 **exact 段 decodeMs 86 ms、总耗时 431 ms**（`exactGate` 1 并发串行）。

### 做法
- 新建 `image/ThumbSource.kt`：`decode(request, targetPx)` 里顺序固定 ①②③④，视频 `thumbUri` 失败后退 `VideoFrames.cover`；`acceptsEmbedded()` / `looksLikeJpeg()` 做成 companion 纯函数（可单测）。
- `ThumbKeys` 加 `Phase(EXACT/SMALL)` 维度，`EXACT` 键与 P3 老格式逐字节一致（老 L2 不废）；`ThumbDiskCache` 300MB → **512MB**，加 `pinned`（保留集，trim 跳过）+ `entryCount()`。
- `ThumbnailLoader` 两套 L1（精解 64MB / 小图 16MB）+ 两套 L2（`cache/thumbs` 512MB / `cache/thumbs_small` 30MB）；`loadSmall/prefetchSmall/new setPinnedFolder(≤200)`；线程道 primary4 / removable2 / small2 / exact1 / prefetch1，另加 `exactGate`、`videoGate` 各 1 并发；`thumb.decode` 每张都打（`ms` 含排队、`decodeMs` 纯解码），`thumb.path` 每 25 次汇总路径占比。
- `GridAdapter`：`bind` 改两段式（先 `loadSmall` 铺格 → `delay(150ms)` → 停手才 `loadExact` 换图），`prefetchAround` 跳过视频，新增 `warmAround`（进目录预热前 2 屏 phase1）。
- `GridActivity`：首屏落地时 `warmAround` + `pinVisibleWindow`；`onDestroy` 打 `thumb.stats`。

### 数字（Lenovo TB128FU / Android 13，2000×1200，4 列 `cellPx=498`，release 包）
- 冷 L2 首屏：`thumb.firstOnScreen` **172 / 177 / 191 / 201 ms**（cells=8）；探针复核 221 ms、`shown=8 wrongTag=0`。
- phase1（px=160）：`decodeMs` **avg 7–9 ms / median 8 / p90 12–14**；`ms`（含等 `CardIo` 牌）avg 87–97 ms；路径 100% `exif`。
- phase2（px=498）：`decodeMs` **86 ms**（median 85 / p90 88），路径 100% `imageDecoder`（内嵌图被"太糊"规则拒掉）；`ms` avg 431–441 ms（单并发串行）。
- 热 L2（冷启后再进同一目录）：**324 / 346 ms**，`decode` 条数 0（`l2hit` 命中），`shown=7/8`。
- L2 体积：`l2Kb=1408 / l2Files=374`，`smallKb=599 / smallFiles=358` —— 距 512MB / 30MB 上限极远。
- PSS：首屏进目录 **185 MB**、热 L2 **161 MB**（≤200 MB）；但"翻到格式区连翻 10 屏"后 **305 MB**（超预算，见欠账）。
- 9 类格式：**8 类正常**（jpg/png/webp/静态 webp/gif/apng/anim-webp/8bit avif），`bitmapFactory` 兜底被用到 2 次；**`static_avif_10bpc.avif` 两段都是 `thumb.fail`**（ImageDecoder 与 BitmapFactory 都返回 null），网格上就是一格白底。
- 单测 **90 例 / 0 失败**（新增 `ThumbPhaseTest` 5 例）。

### 坑
1. 本 ROM 无 root、release 包不能 `run-as`，`cache/thumbs*` 删不掉；`pm clear --cache-only` 会让 adb 进程卡死 5 分钟以上（已强杀）。冷 L2 只能靠"同一批文件复制到新路径"（路径进键 → 天然全 miss），本轮造了 `SD5C/D/E/F/G`。
2. `am start -n .../.ui.grid.GridActivity --es folder_path ...` 直接被拒：GridActivity 没导出（`SecurityException: not exported from uid`），只能回退到点文件夹列表。
3. 文件夹列表会记住上次滚动位置且有 1500+ 行，12 屏快扫回不到顶 → 改成**先 60 次快速下扫回顶**再逐屏找；另外 `SD5_FMT` 这种"只有 avif/heic/gif"的目录在列表里根本不显示，格式样本只能并进 `SD5` 验证。
4. 热 L2 时格子常在 `trackFirstScreen` 注册之前就贴好图，Adapter 那条回调链路等不到 → 另加 `probeFirstScreenFill` 直接看子 View 的 drawable/tag（`thumb.firstOnScreen` 同时带 `shown/wrongTag`）。
5. `Lg.w` 在 release 静默，解码失败看不见 → 新增 `thumb.fail` 打点（带文件名与路径），一眼看出是哪个文件白块。
6. Gradle 守护进程连续 OOM 崩（`hs_err` 是 native malloc 失败）：本机提交内存只剩几百 MB 时，`-Xmx3g/2g` 都起不来，最后用 `-Xmx1g -Dorg.gradle.workers.max=1 --no-parallel` 才过。

### 收尾状态
APK 27.4 MB，SHA-256 `200873675B0636D271FA657A7A84B8A35E9FE75A7006618C4CA714AC443ADB29`，已装机（vc 14 / `0.11.5-sd5thumb`）。证据 `F:\AndroidDev\logs\sd5j_cold`、`sd5j_warm`、`sd5j_fmt`（另有 `sd5f`/`sd5g1-3` 中间轮）。交接 `docs/reports/SD5-交接.md`。欠亏：①10bit AVIF 白块（要不要加"无法解码"占位**待拍板**）；②翻屏后 PSS 305 MB 超 200 MB；③计划书"1 万张目录首屏 35 格"在本机（4 列 8 格）量不出 35 格，需要换手机或改验收口径；④换列数不串键没在真机上验（单测只验键不相等）。下一步按计划进 SD6（封面聚合）。

## SD6 封面三层缓存 + 限流 + 滚动门控（2026-11-27，版本 0.11.6-sd6cover / versionCode 14）

### 判断
封面这笔账终于算清了：**同手势 A/B 掉帧 0.33%（SD5 代码 0.39%）、p99 23ms（SD5 27ms）**，二次启动进文件夹页 **0.5s 内全部封面到屏**，停手后当前屏四宫格 **197–260ms 补齐**，封面首帧中位数 **22ms**、最大 87ms。PSS 首屏 92MB（SD5 139MB），同手势滑完 196MB（SD5 185MB），都在 ≤200MB 内但咬线（同手势滑完 196MB）。单测 98 例全绿。

### 做法
- `image/CoverLoader.kt` 重做成三层：L1 `LruCache` 24MB + L2 `cacheDir/covers`（复用 `ThumbDiskCache`，150MB 硬上限）+ 解码走 `ThumbSource`（**卡上不再 `decodeFile()` 解整图**）。键 `模式#列宽#refs哈希#maxModified`（`coverKey`/`stableHash`/`diskFileName` 是 `internal` 纯函数）。
- 两段式：`loadSingle(refs[0])` 目标 2×格子宽先铺满整卡（只进 L1）→ `load(refs)` 四宫格替换（成品进 L2）。卡 2 / 内置 4（`limitedParallelism` + `CardIo.Kind.COVER`），写盘单独 1 条道。
- `FoldersAdapter`：滚动门控（`DRAGGING/SETTLING` 一个解码都不发，只吃 L1）、`IDLE + 120ms` 两波批量（先整屏单图 → 再统一四宫格）、`Job` + tag 双保险、`onViewRecycled` 撤任务、同卡重绑不重取；`FoldersActivity` 接 `coverScrollListener`、`onDestroy` 打 `cover.stats`。`compose()` 复用 `Paint`，`Canvas` 4 个小池。
- `ThumbSource.decode()` 加两个默认参数：`coarseEmbedded`（只给单图档放宽清晰度门槛）、`lastResortFullDecode`（**封面传 false，网格不传**，网格口径一个字没动）。
- 新增 `scripts/sd6-gfx.ps1`（同手势 A/B），**按旋转后的屏尺寸算坐标**（SD1 那个脚本用自然竖屏值，横屏下 y 越界、手势被整段丢弃，实测 0 帧）。

### 数字（release 包，3 列 cellSize=323）
- 掉帧 A/B（40 次 220ms 滑动 / 350ms 间隔 / 不预热）：SD6 **0.22 / 0.33 / 0.35%**（中位 0.33，p99 23/30/22ms）；SD5 代码（tag `sd5-thumb` 另建）**0.48 / 0.30%**（中位 0.39，p99 28/27ms）。
- `cover.firstCard`：首屏 15/24ms；卡卷目录 15–60ms；12MP 目录 84–87ms；中位 22–33ms。
- 停手→全屏四宫格：冷拼贴 197/204/212/220/260ms（3–6 卡各 4 次真解码）；全 L2 命中 ≈145ms。
- 二次启动（进程杀掉、L2 暖）：`folders.firstScreen 283ms`，0.5s 截图封面全到屏。
- `cover.paths`（FGSD 段）：`system=2 exif=0 imageDecoder=197` —— 本机语料没有可用的 IFD1 内嵌缩略图，封面主路是 ③ 目标尺寸解码（5–90ms/张），不是 ④ 全图解码。
- L1 顶到 24MB（23.4MB）；L2 223KB / 51 文件（语料封面压完 4KB 级，离 150MB 极远）。

### 坑
1. **同一张卡被发起两次**：`bind` 自己发一次、停手批量又发一次 → `cover.requests` 翻倍，且批量把在飞的四宫格取消重来（compose 呈 125ms 规律间隔）。改成批量只挑"没任务在跑"的槽。
2. **写盘占着解码道**：646px 压 webp ~100ms 写在 `cardLane` 里 → 下一批拼贴被推迟，"停手→补齐"从 200ms 拉到 370ms。改独立写盘道。
3. **10bit AVIF 的 ④ 兜底跑满 2 秒**：`static_avif_10bpc.avif` 在 ③ 后落 `BitmapFactory` 要 2019ms 才返回 null，占死 2 个封面名额（`cover.compose ms=2134`）。封面关掉 ④，网格保留。
4. **`setprop log.tag.FastGalleryPerf` 是进程级**：改完必须 `am force-stop` 重开，已在跑的进程照旧静默（白等一轮）。
5. **`cover.stats` 只在 `onDestroy`**：BACK 在这台机上有时不 finish，**转一次屏**（`user_rotation 0/1`）最稳。
6. `pm clear` 可正常用（`--cache-only` 才会卡死 adb），清完要补 `appops ... MANAGE_EXTERNAL_STORAGE` + 两条 `READ_MEDIA_*`。

### 收尾状态
APK 27.27 MB，SHA-256 `CE774731283EC7552D796A18A1E0A562E6884A13ADC6C202250E61C6541F7A85`，已装机（vc 14 / `0.11.6-sd6cover`）。证据 `F:\AndroidDev\logs\sd6\`（`cold1`、`scroll1`、`fill*`、`coldclear/coldfill`、`warm2/warm3`、`paths`、`sd5base-*`、`sd6-v2-*`）。交接 `docs/reports/SD6-交接.md`，验收 `docs/reports/SD6-封面报告.md`。欠账：①10bit AVIF 仍是底色 —— **2026-11-28 按"影响极小"决定不修**（本机 40403 张里 1 张、底色而非白块、失败 <20ms 不拖累同屏；占位与负缓存都不做，本轮已把它从 2s 降到 <20ms）；②6–9 卡同时冷拼贴尾部 340ms（>300ms）；③PSS 196MB 咬线、格式区未复测；④换列数/磁盘 trim 仍无真机入口；⑤"1 万张首屏 35 格"在本机仍量不出（3 列 9 格）。下一步按计划进 SD7（`MiniThumb` + 出包）。


## SD7 回归补强 + MiniThumb（目录级）+ 验收出包（2026-11-28，版本 0.12.0-sd / versionCode 15）

### 判断
MiniThumb 按拍板的 B（目录级）落地：**1512 张合计 1.27MB（0.84KB/张，预算 3KB/张）**，文件夹页滚动时 **封面首帧从 15–60ms 降到 3–4ms**（`cover.firstCard phase=mini`），掉帧 0.30%（SD6 0.33%）、p99 22ms（SD6 23ms）不劣化，PSS 首屏 109–141MB（SD6 92MB）、滚动后 122.7MB。八项指标 6 项达标（T2/T4/T5/T6/T7/T8），**T1 首扫 23.8s（线 20s）、T3 增量 2.2s（线 2s）差线**。单测 102 全绿，仪器 13 全绿。

### 做法
- **DB v6 只加新表** `mini_thumb(volumeId, path, bytes BLOB, srcRef, srcModified, createdAt)`（主键 `(volumeId, path)`），**不挂 `folder_index`**：那边冷启动是 `SELECT *` 一次 1500 行，blob 挂上去每次冷启动多读 3–5MB，会拖慢 SD3 的 88–101ms。
- 写：`FolderRepository.scheduleMiniThumbs`，只在可移动卷且非 quickOnly；切片 40 个 / 片间 120ms / 单轮上限 600；`CardIo.PREFETCH` + `ThumbSource.decode(96, coarseEmbedded=true, lastResortFullDecode=false)`，`MiniThumb.encode` 96px WebP q70，编完 `recycle()` 逐行 upsert + `yield()`。
- 读：冷启动 `loadMiniThumbs()` 排在 `publish(snapshot, true)` 之后（不占首帧）；`MiniThumbStore` 6MB `LruCache`，键 `"$volumeId|$path"`，`srcModified` 不一致即判过期。
- 用：`CoverLoader.loadSingle` 命中链 成品 L1(`s#`) → 过渡帧(`m#`) → **96px blob** → 读卡；blob 只进 6MB `miniCache`，不进 24MB L1、不落 L2。`peekSingle` 双查，`statsLine` 加 `mini=`/`miniFail=`。
- 清：删目录 / 拔卡 / 重建索引三条路径同步删行 + 清内存。
- 回归收口：`GalleryDatabase.open(ctx, name)` 测试重载；新增 `MigrationTest`（手工 v3 DDL，Room 迁到 6）、`MediaIndexPagingInstrumentedTest`（`:memory:` 1200 行、同秒桶、删后同步）、`MiniThumbDaoTest`、`MiniThumbCodecTest`；单测补 4 例边界。

### 数字（release 包，4 列 cellPx=498，语料 1512 目录 / 40416 张）
- T1 首扫：`scan.total` **23,777 / 23,804ms**（walk 7,371 + sniff 12,970 + index 2,010 + 快源 ~1.6s）；3s 内出部分目录（1.2s publish、248ms 首屏）。❌
- T2 二次冷启动：**198 / 97 / 89ms**，`folders.firstScreen` 275/282/273ms。✅
- T3 增量 100 张：**2,200ms**（walk 306 + sniff 34，快源 ~1.6s）。❌
- T4 进 1 万张目录：`grid.cardIndex 2ms`、`grid.firstPage 32ms`。✅
- T5 首屏缩略图：`thumb.firstOnScreen` 141/201ms，`small` 4–16ms、`exact` 6–9ms。✅
- T6 同手势 40 次滑动：掉帧 0.24/0.30/0.30/0.36/0.42%（中位 0.30），p99 22ms（中位）。✅
- T7 PSS：文件夹页静置 109/110/141MB；滚动后 122.7MB。✅（网格 BIG10K 390MB 见欠账）
- T8 全部照片：`grid.firstPage` 88/89ms，`thumb.firstOnScreen` 158–265ms。✅
- `mini.gen`：`ms=5763 ok=600 failed=0 kb=506`（0.84KB/张、9.6ms/目录）；`mini.load`：`ms=32 rows=1512 kb=1274`。

### 坑
1. 列表会记住上次滚动位置（1500 行）→ 验收脚本里 `all`/`mem` 必须**先 force-stop 回顶**，否则 `uiautomator` 12 屏也翻不到"全部照片"和 `BIG10K`。
2. `GridActivity` 未导出、`am start` 被系统拒（`not exported from uid`）→ 格式矩阵只能走界面可达路径，见报告 §3 的"复制到内置根目录"绕法。
3. `SD5_FMT` 里 11 个样本进 MediaStore 要等：新拷文件不会立刻进索引，需 `am broadcast MEDIA_SCANNER_SCAN_FILE` 逐个触发后 `content query` 确认。
4. 首版 `MINI_BATCH=60`（单轮只补 60 个目录）实测太小，改切片 40/120ms/上限 600 后 600 目录/5.7s。

### 收尾状态
包：`FastGallery-0.12.0-sd-universal.apk`（28,614,028B / `DDB8E64C…BCF824`，已装机）、`FastGallery-0.12.0-sd-arm64.apk`（16,245,377B / `08780702…511ECB`）。证据 `F:\AndroidDev\logs\sd7b\`（+ `sd7c`/`sd7d` 两批滚动样本）。验收 `docs/reports/SD7-验收报告.md`。欠账：①T1 首扫 23.8s（嗅探全量 13s + 快源 1.6s 是下手处，快源该"指纹变了才跑"）；②T3 增量 2.2s（同一根因）；③网格页 BIG10K 连滑 10 屏 PSS 390MB（本轮零改动，SD3 已记 305MB，需单独开一轮）；④增量后首次冷启动会全目录 walk 一次（`Σ folder_index ≠ countByVolume` 时守卫退化，6.7s）；⑤删除/回收站 UI、拔卡、只读卡本轮未复测（物理/语料成本）。
