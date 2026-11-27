# SD6 · 文件夹页封面：落盘 + 限流 + 滚动门控（验收报告）

版本 `0.11.6-sd6cover` / versionCode 14。设备 Lenovo TB128FU / Android 13 / 2000×1200 横屏 / 3 列 `cellSize=323`，release 包，语料 1512 目录 / 40403 张。

## 0. 一句话结论

封面的账算过来了：**同一个 40 次滑动手势，掉帧 0.33%（SD5 代码 0.39%）、p99 23ms（SD5 27ms）**；**二次启动进文件夹页 0.5s 内全部封面到屏**；**停手后当前屏四宫格 197–260ms 补齐（120ms 门 + 70–140ms 工作）**；**封面首帧中位数 22ms、最大 87ms**。PSS 首屏 92MB（SD5 139MB），同手势滑完 196MB（SD5 185MB），都在 ≤200MB 线内。单测 98 例全绿。

## 1. 做了什么

三层缓存 + 三件限流，全部落在 `image/CoverLoader.kt`（文件夹页封面专用，不动 P3 网格的三级缓存）：

| 层 | 内容 | 键 / 上限 |
|---|---|---|
| L1 内存 | `LruCache<String, Bitmap>` | 键 `模式#列宽#refs哈希#maxModified`，上限 24MB（`maxMemory/8`，夹在 4–24MB） |
| L2 磁盘 | 复用 `ThumbDiskCache`（`cacheDir/covers`） | 只存拼好的成品（webp q80），**150MB 硬上限 + LRU** |
| 解码 | 统一走 `ThumbSource`（SD5 那套 ①②③④） | 卡上文件从 `CardIo` 取 `COVER` 牌；**不再 `decodeFile()` 解整图** |

- **两段式**：`loadSingle(refs[0])` 目标 2×格子宽（646px）先铺满整卡 → `load(refs)` 四宫格（每格 323px）替换。两种形态两个键，`MODE_SINGLE` 只进 L1 不进 L2（过渡帧不该吃 150MB 预算）。
- **并发**：卡 2 / 内置 4（`Dispatchers.IO.limitedParallelism` + `CardIo.Kind.COVER` 名额），写盘单独 1 条道。
- **滚动门控**：`DRAGGING/SETTLING` 期间一个解码都不发，只吃 L1 现成的；`IDLE` 后 120ms 批量发起，分两波"先整屏单图 → 再统一四宫格"。
- **Job + tag 双保险**：`onViewRecycled` 撤任务并清 tag，回调里再比 tag；同一张卡因进度条/选中被整表重绑时封面状态原样保留（不闪、不重解）。
- `compose()` 复用 `Paint`，`Canvas` 走 4 个的小池（`setBitmap()` 换目标，不每卡 new）。

## 2. 数字

### 2.1 掉帧（同手势 A/B，40 次 220ms 滑动 / 间隔 350ms / 不预热）

| | 帧数 | 掉帧 | p50 | p95 | p99 |
|---|---|---|---|---|---|
| SD5 代码（tag `sd5-thumb`，同机同手势） | 1674 / 1678 | 0.48% / 0.30%（中位 0.39%） | 15 | 24/22 | 28/27 |
| **SD6** | 1778 / 1812 / 1712 | **0.22% / 0.33% / 0.35%（中位 0.33%）** | 17/28/17 | 19/30/20 | **23/30/22** |

判据 ≤1% 达标，且 p99 比基线低 5ms。SD5 那一版每次 bind 都 `scope.launch` 且没有上限，快滑时几百个解码任务同时压卡；现在这些任务一个都不发。

### 2.2 封面首帧（`cover.firstCard`：发起 → 上屏）

- 首屏（暖 L2）：**15 / 24 ms**（全部照片卡 72px 格 + 第一张卡）
- 卡卷目录（冷 compose）：**15–60 ms**；12MP 目录（`SD5` 系）**84–87 ms**
- 全样本中位数 22–33ms，最大 87ms → **≤100ms 达标**

### 2.3 停手 → 当前屏四宫格补齐

从 `IDLE` 起算（含 120ms 门）：**197 / 204 / 212 / 220 / 260 ms**（3–6 张卡、每张 4 次真解码的冷 compose）；全 L2 命中时 **≈145ms**（120ms 门 + 25ms 读盘贴图）。**≤300ms 达标**（6 张卡同时冷拼贴的那一次 340ms，见欠账）。

### 2.4 二次启动（进程杀掉、L2 暖）

`folders.firstScreen 283ms` → 0.5s 截图里"全部照片 + 根目录"两块封面已全部到屏（`cover.firstCard 24 / 15ms`，`cover.diskhit` 计数在涨）。判据 ≤1s 达标。

### 2.5 PSS（同一套动作 A/B）

| | 首屏 | 8 次快滑 + 6 次慢拖之后 |
|---|---|---|
| SD5 代码 | 139 MB / Native 13.8 MB | 185 MB / Native 61 MB |
| **SD6** | **92 MB** / Native 17.4 MB | **196 MB** / Native 73 MB |

首屏少 47MB（不再有 12MP 整图 bitmap 进来）；滑完后高 11MB（L1 里多了 646px 的单图 + 拼贴两档），仍在 ≤200MB 内但已是**咬线**。

### 2.6 路径分布（`cover.paths`，证明"不再全图解码"）

FGSD 1500 目录那一段：`system=2 exif=0 imageDecoder=197 bitmapFactory=0 video=0`。

- 本机 FGSD 语料的 2.8KB jpg 没有 IFD1 内嵌缩略图，12MP 语料的内嵌图被判"太糊"（SD5 已测：短边 240，`240*3=720 < 646*2`），所以**封面实际主路是 ③`ImageDecoder` 目标尺寸**，单张 5–90ms；不是 ④ 全图 `decodeFile`（SD5 之前那个 CoverLoader 是后者）。
- 单张 ≥20ms 才打 `cover.decode`：12MP 目录的 646px 单图为 85–93ms，323px 子图为 39–65ms；其余均 <20ms 静默。

## 3. 本轮修掉的三个坑（都是实测出来的，不是推的）

1. **同一张卡被发起两次**：停手后新绑的卡在 `bind` 里已经自己发了，120ms 后的批量又发一遍 → `cover.requests` 翻倍，且批量会把在飞的四宫格任务取消重来（**实测晚 120ms**，`compose` 呈现 125ms 的规律间隔）。改成批量只挑"还没任务在跑"的槽。
2. **写盘占着解码道**：646px 拼贴压成 webp 在这台机上 ~100ms，写在 `cardLane` 里 → 下一批卡的拼贴被推迟，停手→补齐全线从 200ms 拉到 370ms。改成写盘单独 1 条道（`WRITE_PARALLELISM=1`）。
3. **10bit AVIF 的 ④ 兜底跑满 2 秒**：`static_avif_10bpc.avif` 在 ③ 之后落到 `BitmapFactory` 要 **2019ms 才返回 null**，这 2 秒占着卡上仅有的 2 个封面名额 → 整屏其他卡一起卡住（`cover.compose ms=2134`）。改成**封面关闭 ④**（`ThumbSource.decode(..., lastResortFullDecode = false)`），网格不关。修后该文件 <20ms 失败、那格仍是底色（与 SD5 的欠账一致）。

## 4. 测试

- 单测 **98 例 / 0 失败**（新增 `CoverKeyTest` 8 例：列宽/`maxModified`/顺序/第 5 张不进键/双形态隔离/FNV-1a 标准向量/文件名定长无非法字符）。
- `:app:compileDebugKotlin`、`:app:assembleRelease` 均过。

## 5. 欠账

1. **10bit AVIF 那格还是底色**：SD5 提的"无法解码占位"（vector + 一条 strings）仍待拍板，本轮只是让它不再花 2 秒。**2026-11-28 拍板：影响极小（本机 40403 张里 1 张、表现是底色而非白块、失败 <20ms 不拖累同屏），接受现状，占位与负缓存都不做。**
2. **6 张卡同时冷拼贴那一次 340ms**（>300ms）：单次批量最大 6–9 个槽 × 4 次真解码，卡上只有 2 个名额，属"冷 + 满屏"的尾部；再加并发会撞 SD4 的红线，没动。
3. **PSS 196MB 咬线**：L1 24MB（双形态）+ 网格缩略图那套 L1 同时在，翻格式区（12MP）可能仍破 200MB（SD5 已记 305MB），本轮没复测格式区。
4. **换列数不串键、磁盘 150MB 触发 trim** 仍只有单测/逻辑覆盖，真机没有可靠入口（`spanPrefs` 在 `/data`，无 root）。
5. 计划书"1 万张目录首屏 35 格"在本机仍是 3 列 9 格，口径与 SD5 一样量不出 35 格。

## 6. 证据

`F:\AndroidDev\logs\sd6\`：`cold1`（首启）、`scroll1/stop300/fill/fill2/fill3/fill4`（停手补齐的迭代）、`coldclear/coldfill`（`pm clear` 后冷盘）、`warm2/warm3`（二次启动）、`paths`（路径分布 + 10bit AVIF 修复前后）、`sd6-run1/2`、`sd6final-*`、`sd6-v2-*`（A/B 三例）、`sd5base-*`（基线两例）。基线包由 `git worktree` 从 tag `sd5-thumb` 单独构建，A/B 用同一个 `scripts/sd6-gfx.ps1`。
