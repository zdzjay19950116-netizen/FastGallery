# SD7 交接（给 SD8 / 下一轮）

版本 `0.12.0-sd` / versionCode 15 / tag `sd7-release`。设备 Lenovo TB128FU / Android 13 / 2000×1200 横屏 / 4 列 `cellPx=498`。语料：卡卷 `8348-141F`，`DCIM/FGSD`（1500 目录）+ `DCIM/FGBIG/BIG10K`（9999 张）+ `DCIM/SD5C..SD5G`（60 张/目录，12MP）+ `DCIM/SD5_FMT`（11 个格式样本）。**这些语料别删，下一轮还要量。**

## 1. 本轮落下的事实（别重新推导）

- DB **v6**，新增 `mini_thumb(volumeId, path, bytes, srcRef, srcModified, createdAt)`，主键 `(volumeId, path)`；`MIGRATION_5_6` 只建表。`folder_index` / `dir_index` / `media_index` 一个字没动。
- `MiniThumb` = 目录级 96px WebP(q70)，实测 **0.84KB/张**，1512 目录合计 **1.27MB**（预算 3KB/张、3–5MB）。
- `FolderRepository.scheduleMiniThumbs`：可移动卷 + 非 quickOnly 才跑；**切片 40 个 / 片间 120ms / 单轮上限 600**；`CardIo.PREFETCH`；单轮 600 目录 = 5.7s。**首版 60/轮太小，别再退回去**。
- `CoverLoader` 命中链 `s#` → `m#` → 96px blob → 读卡。blob 只进 6MB `miniCache`，**不进 24MB L1、不落 L2**（SD6 红线）。
- `MiniThumbStore` 键 `"$volumeId|$path"`，`srcModified` 不同即过期；空 `volumeId` 直接 null（内置卷不生成 mini）。

## 2. 数值基线（同机同语料）

| 项 | 值 |
|---|---|
| T1 首扫 | 23.777 / 23.804s（walk 7.37s + sniff 12.97s + index 2.01s + MediaStore 快源 ~1.6s） |
| T2 二次冷启动 | 198 / 97 / 89ms，首屏 275/282/273ms |
| T3 增量 100 张 | 2,200ms（快源 ~1.6s 是大头） |
| T4 进 1 万张目录 | cardIndex 2ms / firstPage 32ms |
| T5 首屏缩略图 | 141/201ms |
| T6 40 次同手势 | 掉帧中位 0.30%（0.24–0.42），p99 22ms |
| T7 PSS | 文件夹页 109/110/141MB；滚动后 122.7MB；**网格 BIG10K 390MB** |
| T8 全部照片 | firstPage 88/89ms，firstOnScreen 158–265ms |
| `mini.gen` | 600 目录 / 5763ms / 506KB |
| `mini.load` | 1512 行 / 1274KB / 32ms（在 publish 之后，不占首帧） |
| 封面首帧（卡卷冷） | `phase=mini` 3–4ms（SD6 是 `phase=single` 15–60ms） |

## 3. 下一轮最该动的地方（按性价比）

1. **MediaStore 快源门槛化**：现在每次 `scan` 都整卷查一遍（`quick=40034`，1.0–1.6s）。改成"目录指纹变了才跑"，T1 的 1.6s 和 T3 的 1.6s 一起省掉，T3 直接进线。
2. **嗅探增量**：T1 里 `sniffed=40416` 全量嗅 12.97s。只对 changedDirs 里的文件嗅（或对未命中 `media_index` 的文件才嗅）。
3. **网格页 PSS 390MB**（进 BIG10K 连滑 10 屏）：本轮零改动，但 SD3 已记 305MB 同口径问题。下手点还是"12MP 整文件解码 + 网格 L1 与封面 L1 双开"。
4. **增量后首次冷启动全目录 walk 一次**（`all-run1`：`walkMs=4896 files=0`，`scan.total 6708ms`，下一次 74ms）：`Σ folder_index ≠ countByVolume` 时"整卷跳过"守卫退化，值得查。

## 4. 环境坑（一字不改）

- 16GB 机器可用 ~2.2GB：**必须** `gradlew --stop` 后统一 `--no-parallel -Dorg.gradle.workers.max=1 "-Dorg.gradle.jvmargs=-Xmx1024m -XX:MaxMetaspaceSize=512m -Dfile.encoding=UTF-8" "-Dkotlin.daemon.jvmargs=-Xmx1024m"`，`-D` 必须带引号；否则 native OOM 崩 JVM（`app/hs_err_pid*.log`）。
- 仪器测试前先 `adb uninstall com.fastgallery.local`（debug/release 签名不同）。
- `setprop log.tag.FastGalleryPerf INFO` 是进程级，改完必须 `am force-stop`。
- `pm clear --cache-only` 会卡死 adb；`pm clear` 后补 `appops ... MANAGE_EXTERNAL_STORAGE` + 两条 `READ_MEDIA_*`。
- 文件夹页**会记住滚动位置**（1500 行），验收/取数前一律先 `am force-stop` 回顶，否则 `uiautomator` 翻不到"全部照片"和"BIG10K"。
- `GridActivity` / `ViewerActivity` 都**未导出**，`am start` 会被拒（`Permission Denial ... not exported`）；要么走界面点，要么把样本临时挪到"内置根目录"这类 1 屏可达的位置。
- `scripts\sd7-accept.ps1` 场景：`first` / `cold` / `incr` / `idx` / `all` / `scroll` / `mem`，输出 `*-runN.txt` + `summary.txt`；`scroll` 按旋转后屏尺寸算手势（x=宽/2，y 0.82H→0.22H，40 次 220ms、间隔 350ms、静置 30s 不预热）。

## 5. 未做（明确留给后面）

- 删除 / 回收站 UI 复测（本轮只在仪器测试里验 `mini_thumb` 行清理不影响 `folder_index`）。
- 拔卡 / 只读卡（没有物理条件）。
- 换列数、磁盘 150MB trim（仍无真机入口）。
- 10bit AVIF 已拍板不修（2026-11-28），别再开单。
