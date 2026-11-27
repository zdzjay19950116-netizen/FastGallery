# SD7 · 回归补强 + MiniThumb（目录级 96px）+ 验收出包（验收报告）

版本 `0.12.0-sd` / versionCode 15。设备 Lenovo TB128FU / Android 13 / 2000×1200 横屏 / 4 列 `cellPx=498`，release 包，语料 1512 目录 / 40416 张（卡卷 `8348-141F`，内置 9 张）。

## 0. 一句话结论

`MiniThumb` 按用户拍板做成**目录级**（每目录一张 96px WebP，独立 `mini_thumb` 表）：**1512 张合计 1.27MB（0.84KB/张，预算 3KB/张）**，文件夹页滚动时**封面首帧从 15–60ms 降到 3–4ms**（`cover.firstCard phase=mini`），掉帧 0.30%（SD6 0.33%）、p99 22ms（SD6 23ms）不劣化。八项指标 **6 项达标**：T2/T4/T5/T6/T7/T8 全过；**T1 首扫 23.8s（线 20s）、T3 增量 2.2s（线 2s）两项差线**，根因同一条 —— 每次扫描都要整卷跑一遍 MediaStore 快源（1.0–1.6s）加首扫 12.9s 的 sniff。单测 **102 例 / 0 失败**，仪器测试 **13 例 / 0 失败**。

## 1. 做了什么

### 甲：回归收口（与 MiniThumb 无关，计划书 §4.7 ①②）

| 项 | 落点 |
|---|---|
| 迁移测试可开临时库 | `GalleryDatabase.open(context, name)` 加 `internal @VisibleForTesting` 重载 |
| 3→6 迁移 | 新增 `androidTest/.../MigrationTest.kt`（手工写 v3 五张表 DDL + `raw.version=3`，由 Room 迁到 6 再逐字段校验；不依赖 `MigrationTestHelper`，因为 `exportSchema=false` 没有历史 schema JSON） |
| 分页不重不漏 | 新增 `MediaIndexPagingInstrumentedTest.kt`：`:memory:` 真库 1200 行、每 7 行共享 modified 造同秒桶 |
| 单测边界 | `ScanDecisionTest` 补"同一秒原地改内容，目录级会跳过、文件级靠 size+modified 兜底"；`CardIndexPagingTest` 补"nullCursor 就是首页"；`CoverKeyTest` 补 `miniKey` 两组 |

### 乙：MiniThumb（目录级，用户选 B）

| 层 | 内容 |
|---|---|
| 表 | **DB v6 只加新表** `mini_thumb(volumeId, path, bytes BLOB, srcRef, srcModified, createdAt)`，主键 `(volumeId, path)`。**不挂 `folder_index`** — 那边冷启动是 `SELECT *` 一次 1500 行，blob 挂上去每次冷启动多读 3–5MB，会拖慢 SD3 那 88–101ms |
| 写 | `FolderRepository.scheduleMiniThumbs`：只在**可移动卷且非 quickOnly** 跑，切片 **40 个 / 片间 120ms / 单轮上限 600**；解码走 `CardIo.Kind.PREFETCH` + `ThumbSource.decode(96px, coarseEmbedded=true, lastResortFullDecode=false)`；编码 `MiniThumb.encode`（等比缩长边 96、`WEBP_LOSSY q70`），编完 `recycle()`，逐行 upsert 后 `yield()` |
| 读 | 冷启动 `loadMiniThumbs()` 排在 `publish(snapshot, true)` **之后**（不占首帧）；`MiniThumbStore` 是 6MB `LruCache`，键 `"$volumeId|$path"`，命中要求 `srcModified` 一致 |
| 用 | `CoverLoader.loadSingle` 命中顺序：成品 L1（`s#`）→ 过渡帧（`m#`）→ **96px blob** → 读卡解码。blob 只进 `miniCache`（6MB），**不进 24MB 的 L1、不落 L2 盘** |
| 清 | 删目录、拔卡、重建索引三条路径同步删 `mini_thumb` 行 + 清内存 |

SD6 的红线全部守住：新键走 `m#` 前缀与 `s#` 互不污染；`loadSingle` 不写 L2；卡上并发仍 2、`COVER` 牌优先（mini 生成拿的是 `PREFETCH` 牌）。

## 2. 指标（T1–T8）

| # | 场景 | 目标 | 实测 | 判定 |
|---|---|---|---|---|
| T1 | 首扫（`pm clear` 后） | ≤20s，且 3s 内出部分目录 | `scan.total` **23,777 / 23,804ms**；`scan.stat` 20,341ms（walk 7,371 + sniff 12,970）+ `scan.index` 2,010ms + 快源 ~1.6s；3s 内出目录 ✅（`folders.publish` 启动后 1.2s、`folders.firstScreen` 248ms） | ❌ 差 ~3.8s |
| T2 | 二次冷启动（进程杀掉 3 次） | ≤3s | `scan.total` **198 / 97 / 89ms**（`fast=true reused=true skippedDirs=1545`），`folders.firstScreen` **275 / 282 / 273ms** | ✅ |
| T3 | 卡上新增 100 张后增量 | ≤2s | `scan.total` **2,200ms**（walk 306 + sniff 34 + index 16，其中 MediaStore 快源 ~1.6s，`skippedDirs=1544`） | ❌ 差 200ms |
| T4 | 进 1 万张目录 | ≤300ms | `grid.cardIndex ms=2`、`grid.firstPage ms=32 items=200` | ✅ |
| T5 | 首屏缩略图（L2 冷） | ≤1.0s | `thumb.firstOnScreen` **141 / 201ms**（shown=8、wrongTag=0）；`decode small` 4–16ms、`exact` 6–9ms | ✅ |
| T6 | 同手势 40 次滑动 | 掉帧 ≤1% | 5 例：**0.24 / 0.30 / 0.30 / 0.36 / 0.42%**（中位 0.30），p99 **22ms**（中位） | ✅ |
| T7 | PSS | ≤200MB | 文件夹页静置 20s：**109 / 110 / 141MB**；滚动后 **122.7MB**（EGL 47MB） | ✅（见 §5 网格） |
| T8 | 全部照片首屏 | ≤1s | `grid.firstPage` **88 / 89ms**；`thumb.firstOnScreen` 158–265ms | ✅ |

### 2.1 与 SD6 的同口径对照

| | SD6（`0.11.6-sd6cover`） | SD7（`0.12.0-sd`） |
|---|---|---|
| 掉帧（40 次同手势） | 0.22 / 0.33 / 0.35%（中位 0.33） | 0.24 / 0.30 / 0.30 / 0.36 / 0.42%（中位 0.30） |
| p99 | 23 / 30 / 22ms | 22ms（中位） |
| 文件夹页 PSS（首屏） | 92MB | 109 / 110 / 141MB |
| 封面首帧（卡卷目录，冷） | 15–60ms（`phase=single`） | **3–4ms（`phase=mini`）** |

PSS 比 SD6 多 17MB：`mini_thumb` 存量 1.27MB + 6MB `miniCache` + DB 文件 mmap（DB 已 20.9MB，40k 行 `media_index`）。仍在 ≤200MB 内。

### 2.2 MiniThumb 的账

- `mini.gen`（单轮切片）：`ms=5763 ok=600 failed=0 kb=506 todo=1511` → **0.84KB/张、9.6ms/目录**（切片 40 个、片间 120ms）
- `mini.load`（冷启动加载）：`ms=32 rows=1512 kb=1274` → 1512 行 / 1.27MB，**不占首帧**（在 `publish` 之后）
- 预算对照：计划按 3KB/张、总量 3–5MB 估，实测 0.84KB/张、总量 1.27MB —— 96px WebP q70 比预想省得多

## 3. 真机矩阵（§4.7 ③）

| 项 | 结果 |
|---|---|
| 深色 + 字体 1.3 | 文件夹页 / 网格页均正常，卡片文字未被裁（截图为证：`ui-dark-font1.3-grid.png`） |
| 9 类格式（jpg / png / 静态 webp / 动图 gif / 静态 gif / apng / 动图 avif / 动图 webp / 静态 avif / 10bit avif / heic，11 个样本） | **10/11 出图**；唯独 `static_avif_10bpc.avif` 解码失败（`thumb.fail path=none`），即 SD6 已拍板"影响极小不修"的 10bit AVIF 底色问题，非回归 |
| 查看器 | 网格点图正常进 `ViewerActivity`（截图为证：`ui-dark-font1.3-viewer.png`） |
| 删除 / 回收站 | **未做 UI 复测**：本轮删除路径只在 `FolderRepository.onFolderDeleted` 加了 `mini_thumb` 行清理，由仪器测试 `MiniThumbDaoTest` 覆盖（断言写删 `mini_thumb` 不影响 `folder_index`）；UI 删除会动真语料，没为验收再造样本 |
| 拔卡 / 只读卡 | **物理不可做**（无卡槽操作条件、无只读卡）；只读卡逻辑仍只有单测覆盖 |

格式矩阵拿不到真机入口的原因：`SD5_FMT` 在 1500 个目录之后，文件夹页没有跳转入口，`GridActivity` 未导出也不能 `am start`。做法是**把 11 个样本临时复制到内置存储根目录**，用"根目录"卡（1 屏可达）进网格，验完即删并把 `font_scale / night mode` 复原 —— 语料与系统状态都已还原。

## 4. 测试

| | 数量 | 结果 |
|---|---|---|
| 单测 `:app:testDebugUnitTest` | **102 例** | 0 失败 |
| 仪器 `:app:connectedDebugAndroidTest`（限定 4 类） | **13 例** | 0 失败（`MigrationTest` 2、`MediaIndexPagingInstrumentedTest` 4、`MiniThumbDaoTest` 3、`MiniThumbCodecTest` 4） |

构建环境仍照旧：16GB 机器可用内存 ~2.2GB，必须 `--no-parallel -Dorg.gradle.workers.max=1 -Xmx1024m`，否则 native OOM 崩 JVM。

## 5. 未达标与欠账

1. **T1 首扫 23.8s（线 20s）**：walk 7.4s + sniff 13.0s + `scan.index` 2.0s + 快源 1.6s。下一步只能从两处抠：嗅探改"只对改过的文件嗅"（现在 40,416 张全嗅）、快源从"每次必跑"改成"指纹变了才跑"。
2. **T3 增量 2.2s（线 2s）**：同一根因 —— 1.6s 花在整卷 MediaStore 查询（`quick=40034`），而增量实际只变了 100 张。把快源门槛化（只在目录指纹变化时跑）即可同时解掉 T1/T3 的这一段。
3. **网格页 PSS 390MB**：进 `BIG10K`（9999 张）连滑 10 屏，`TOTAL PSS 390MB` 远超 200MB。该路径本轮零改动（`git diff` 只在 `db/`、`image/CoverLoader`、`FolderRepository` 的 mini 相关），但 SD3 记过"连翻 10 屏到格式区 305MB"，说明这是更早就存在的欠账（12MP 整文件解码 + 两套 L1 叠加），本轮没做 A/B，只记录。
4. **增量后第一次冷启动会全目录 walk 一次**：`all-run1` 里出现 `scan.stat ms=4896 walkMs=4896 files=0 sniffed=0 skippedDirs=1545`（只 stat 目录、不嗅文件），`scan.total 6708ms`；下一次即 `fast=true 74ms`。属 SD4 增量路径的"整卷跳过"守卫在 `Σ folder_index ≠ countByVolume` 时退化成全走，值得下一轮看。
5. 换列数 / 磁盘 trim 仍无真机入口；SD6 的 6–9 卡冷拼贴尾部 340ms 未变。

## 6. 证据

- 验收原始日志：`F:\AndroidDev\logs\sd7b\`（最终包）——`first-run1.txt`、`cold-run1..3.txt`、`incr-run1.txt`、`idx-run1..2.txt`、`all-run1..2.txt`、`scroll-run1..2.txt`、`mem-run1..3.txt`、`summary.txt`；另 `F:\AndroidDev\logs\sd7c\`、`F:\AndroidDev\logs\sd7d\` 两批滚动样本（掉帧 5 例合计）
- 深色 + 字体 1.3 截图：`F:\AndroidDev\logs\sd7b\ui-dark-font1.3-grid.png`、`ui-dark-font1.3-viewer.png`
- 采集脚本：`scripts\sd7-accept.ps1`（7 场景；本轮修了 `find` 口径、`all`/`mem` 的"列表记住滚动位置→先 force-stop 回顶"）
- 包体：`F:\AndroidDev\deliverables\0.12.0-sd\FastGallery-0.12.0-sd-universal.apk`（28,614,028B / SHA-256 `DDB8E64C…BCF824`）、`FastGallery-0.12.0-sd-arm64.apk`（16,245,377B / SHA-256 `08780702…511ECB`），universal 已装机，`dumpsys` 确认 `versionCode=15`、`versionName=0.12.0-sd`
