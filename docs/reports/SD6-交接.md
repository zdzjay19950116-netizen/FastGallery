# SD6 交接（封面三层缓存 + 限流 + 滚动门控）

版本 `0.11.6-sd6cover` / versionCode 14，tag `sd6-cover`。设备 Lenovo TB128FU / Android 13 / 2000×1200 / 3 列 `cellSize=323`。验收报告：`docs/reports/SD6-封面报告.md`。

## 一、可以直接拿去用的

1. **`image/CoverLoader.kt` 现在是三层**：L1 24MB（`LruCache`）+ L2 `cacheDir/covers`（150MB，复用 `ThumbDiskCache`）+ 解码走 `ThumbSource`。公共入口就 4 个：
   - `suspend load(refs, cellSize, modified, removable)` → 四宫格（L2 里存的就是这张成品）
   - `suspend loadSingle(ref, cellSize, modified, removable)` → 单图铺满整卡（只进 L1）
   - `peek(refs, cellSize, modified)` / `peekSingle(ref, cellSize, modified)` → 同步查 L1，滚动中只吃这个
   - `statsLine()` → `mem/disk/miss/decoded/l1Cnt/l2Kb/l2Files`，`FoldersActivity.onDestroy` 打 `cover.stats`
2. **缓存键**：`模式#列宽#refs哈希#maxModified`（`CoverLoader.coverKey` / `stableHash` / `diskFileName` 都是 `internal` 纯函数，`CoverKeyTest` 钉着）。**换列数、目录换图都会自动失效**；`Card.coverModified` 就是 `FolderIndexEntity.latestModified`，"全部照片"那张卡取所有目录的最大值（`FoldersActivity.latestModifiedOf`）。
3. **`ThumbSource.decode()` 多了两个默认参数**：`coarseEmbedded`（只给"单图铺满整卡"放宽清晰度门槛）、`lastResortFullDecode`（**封面传 false，网格不传**）。网格（`ThumbnailLoader`）的口径一个字没动，SD5 的报告仍然有效。
4. **`FoldersAdapter`** 新增：`attachRecycler(rv)`（滚动门控要遍历现挂的卡片）、`setScrollIdle(idle)`、`flushCovers()`、`onViewRecycled` 撤任务。`FoldersActivity` 的 `coverScrollListener` 负责 `IDLE + 120ms → flushCovers()`（`COVER_IDLE_DELAY_MS`）。
5. **`scripts/sd6-gfx.ps1`**：同手势掉帧 A/B（40 次 220ms 滑动 / 350ms 间隔 / 不预热），`-Label` 区分样本。**改用旋转后的屏尺寸算坐标**——SD1 那个脚本用 `wm size` 的自然竖屏值，在横屏下 y=1640 越界、手势被整段丢弃（本轮实测 0 帧）。

## 二、红线（别踩）

1. **卡上并发 2 / 内置 4**，卡上还要从 `CardIo` 取 `COVER` 牌；写盘是单独一条道（`WRITE_PARALLELISM=1`）。想加并发先看 SD4 的 `CardIo` 总闸（4 张牌）。
2. **滚动中不发解码**是这一轮收益的一半，不要为了"滚动也出图"把它去掉。
3. **四宫格最多 4 张、布局不动**（D1 的设计）。两段式只是"分两步出现"，不是换布局。
4. 封面**不做 ④ BitmapFactory 兜底**（10bit AVIF 会跑满 2 秒并占死名额）。网格相反：网格要兜底。
5. `loadSingle` **不写 L2**。要写就会把 150MB 预算吃掉一半（过渡帧不值得）。

## 三、给 SD7 的输入

1. **SD7 只做 `MiniThumb`（DB 里的 96px 缩略图 blob）+ 出包**，按计划书 §4.7。封面这条链路已经够用，别再往里加东西；`MiniThumb` 若要复用到文件夹页，**必须走新键**（`m#` 前缀），否则和现在的 323px 四宫格互相污染。
2. **DB 版本**：本轮没改任何表（`dir_index` / `media_index` 原样）。SD7 加列时记得 SD2 §9 的"表形状约束"与 SD3 的"只做四件事"。
3. **`pm clear` 可以正常用**（`pm clear --cache-only` 才会卡死 adb）。清完要补 `appops set com.fastgallery.local MANAGE_EXTERNAL_STORAGE allow` + 两条 `READ_MEDIA_*`，否则进不了目录页。清完首扫 ≈ 35s（1512 目录 / 40403 张），期间 `folders.publish` 每 0.6s 一帧。
4. **A/B 基线怎么造**：`git worktree add F:\AndroidDev\tmp\fg-sd5 sd5-thumb`，把 `local.properties` / `keystore.properties` 拷进去再 `assembleRelease`，同签名可直接 `install -r`。本轮就是这么比的（SD5 0.48/0.30% vs SD6 0.22/0.33/0.35%）。
5. **`cover.stats` 只在 `onDestroy` 打**。release 无 root，`cache/covers` 删不掉也 `run-as` 不了；要读统计就**转一次屏**（`settings put system user_rotation 0/1`）触发重建，比按 BACK 靠谱（BACK 在这台机上有时不 finish）。
6. `setprop log.tag.FastGalleryPerf INFO` 是**进程级生效**：改完 prop 必须 `am force-stop` 后重开，已经在跑的进程照样静默（本轮踩过，白等一轮）。
7. 设备还留着 `svc power stayon true` / `screen_off_timeout=1800000` / `accelerometer_rotation=0`；卡 `/storage/8348-141F` 里有 `SD5/SD5C..SD5G`（12MP × 60）与 `FGSD`（1500 目录）两份语料，别删，SD7 的 `MiniThumb` 还要用它们量。

## 四、已知欠账（与报告 §5 一致）

1. 10bit AVIF 仍是底色（SD5 提的"无法解码占位"待拍板）；本轮只把它从 2s 降到 <20ms。
   **2026-11-28 拍板：影响极小，不修。** 依据：本机 40403 张里只有 1 张；表现是"一格底色"而不是白块；失败已降到 <20ms，不再拖累同屏其它卡。占位图（`ic_image_broken`）与"失败负缓存"两项都不做，不要占用 SD7 的出包清单。

2. 6–9 张卡同时冷拼贴时尾部 340ms（>300ms），属"冷 + 满屏"。
3. PSS 196MB 咬线，格式区（12MP）未复测。
4. 换列数不串键、磁盘 trim 仍无真机入口。
