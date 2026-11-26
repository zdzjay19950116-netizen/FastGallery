# R3 · 亚麻色圆滑 UI + 小狐狸图标 交付报告

日期：2026-11-26　版本：`0.10.0-r3`（versionCode 12）　tag：`r3-ui`

一句话：**只换外观，不动逻辑**。除 `core/ui/SystemBars.kt` 的图标明暗外，一行 `.kt` 都没有改（`git diff --stat -- "*.kt"` 为空）；性能与功能按 R2 口径复测，掉帧率反而更低。

## 1. 图标

用户从三版抽象稿里选了 **B 版「负形徽章」**：橙色圆角方，米白的耳朵与尾巴以负形留出来，不画五官。

| 项 | 值 |
|---|---|
| 启动图标 | 自适应：`mipmap-anydpi-v26/ic_launcher.xml` + `mipmap-xxxhdpi/ic_launcher_foreground.webp` |
| 前景规格 | 徽章归一为正方形后缩到 **216px**，贴 432×432 透明画布中心 |
| 安全区实测 | 距中心最大半径 **129.5px**（上限 132px = 108dp 画布的 66/108），默认「方圆」遮罩不裁耳朵/尾巴 |
| 底色 | `values/ic_launcher_background.xml` = `#F3EBDF`（亚麻色） |
| WebP | WEBP q90，9,078 字节，透明底 |
| 标题栏徽标 | `drawable/ic_fox.xml`，evenOdd 挖空生成（圆角方外轮廓 + 两耳 + 厚度按 sin 幂函数渐变、两端收细的尾部扇环） |

生成脚本留在 `F:\AndroidDev\logs\r3\make_icon.py`（含 132px 安全区断言）与 `make_fox_vector.py`。

## 2. 色板

浅色 / 深色同名覆盖，全部走 `values/colors.xml` 与 `values-night/colors.xml`，布局与主题只引用语义名。

| 语义名 | 浅色 | 深色 | 用途 |
|---|---|---|---|
| `fg_page` | `#F3EBDF` | `#1C1815` | 页面底（亚麻） |
| `fg_card` | `#FBF6EE` | `#27211C` | 卡片 / 弹窗底 |
| `fg_surface_container` | `#EFE4D2` | `#2E2620` | 操作栏 / 次级容器 |
| `fg_divider` | `#E6DACB` | `#352D27` | 描边、分隔 |
| `fg_primary` | `#E58A4B` | `#F0A06A` | 主色（选中、开关、滑杆） |
| `fg_on_primary` | `#3D322A` | `#1C1815` | 橙底上的字 |
| `fg_primary_text` | `#A85E24` | `#F0A06A` | 浅底上的橙字（4.57:1） |
| `fg_accent` | `#B08D68` | `#D9B98F` | 次要强调 |
| `fg_text` | `#3D322A` | `#EFE6DA` | 主文字 |
| `text_secondary` | `#6F6156` | `#B3A597` | 次要文字 |
| `delete_red` | `#B4402F` | `#E57368` | 删除（浅色由计划书 `#C9503F` 加深，4.08 → 4.66:1） |
| `viewer_danger` / `viewer_accent` | `#E57368` / `#F0A06A` | 同值 | 查看器（黑底不随主题） |

## 3. 主题与组件

- `Theme.FastGallery`：补齐 M3 颜色属性、`android:colorBackground` / `windowBackground`、`forceDarkAllowed=false`、四档 `shapeAppearanceCorner*`（12/16/20/24dp）、`materialAlertDialogTheme`、`snackbarStyle`。
- 新增样式：`Widget.FastGallery.Toolbar`（页面同色底、`navigationIconTint`、elevation 0）、`Widget.FastGallery.Button.Chip` 及 `.Danger`（minWidth 0 / inset 0 / 左右 10dp / 50% 圆角）、`ShapeAppearance.FastGallery.*`、`ThemeOverlay.FastGallery.Dialog`（把 overlay 的 `backgroundTint`、`colorSurface`、`colorSurfaceContainerHigh` 一起钉到 `fg_card`，否则 M3 会把弹窗底叠成灰紫）。
- 新增 drawable：`bg_card_linen`、`bg_chip`、`bg_button`、`bg_media_badge`（深棕胶囊）、`bg_viewer_pill`（全圆角查看器底部条）、`ic_fox`。

## 4. 13 个布局改了什么

| 布局 | 改动要点 |
|---|---|
| `activity_folders` | 亚麻底、工具栏挂 `app:logo="@drawable/ic_fox"`、权限条改胶囊、留白与 padding |
| `activity_grid` | 底色、`deleteBar` 用 `fg_surface_container`、删除钮换 Chip.Danger |
| `activity_settings` | 分组标题 12sp / 字距 0.08 / 次要色，行高 48→52dp，按钮换 Chip |
| `activity_trash` | 底色、空态、内边距 |
| `activity_viewer` | **黑底不动**，删除钮 `viewer_danger`，底部条换 `bg_viewer_pill` |
| `dialog_sort` | 行高 52dp、文字色 `fg_text`，24dp 圆角由主题给 |
| `item_all_photos` / `item_folder` | 卡片圆角 10→20dp、描边换 `fg_divider`、文案取色（内侧四宫格**不加**圆角） |
| `item_media` | **保持直角、不动层级**，角标底换 `bg_media_badge` |
| `item_trash` | 行高与配色、恢复钮 Chip |
| `item_viewer_page` | 角标换 `bg_media_badge`、错误字色 `viewer_accent` |
| `item_volume_header` | 12sp / 字距 / 次要色 / 间距 |
| `view_selection_bar` | `fg_surface_container` 底 + 5 个按钮统一 Chip（保留权重分配） |

## 5. 实测（真机 iQOO Z10 Turbo Pro / Android 16）

| 项 | R3 | R2 基线 |
|---|---|---|
| 冷启动 `am start -W` | 193 / 189 / 184 ms | 166 / 171 / 178 ms |
| 全部照片 4034 张，250ms×10 | 0.00% / 0.00% / 0.00%，p50 6ms、p99 10ms | 0.32 / 0.32 / 0.16，p99≈30ms |
| FG_R2_Big 3799 张 | 0.00% ×3，p99 12ms | 同量级 |
| FG_R2_Small 200 张 | 撞底回弹 3.37–4.09%；不碰边缘 0.00%、p99 11ms | 0.32 / 0.32 / 0.16 |

掉帧、格式、回收站、文件夹、查看器、视频、字体 1.3 倍的逐项结论见 `docs/测试报告.md` §10。

## 6. 出包

| 文件 | 体积 | versionCode | ABI | SHA-256 |
|---|---|---|---|---|
| `FastGallery-0.10.0-r3-arm64.apk` | 16,143,393 B | 12 | `arm64-v8a` | `499D76C6A68396C10492645DCBE31C640DDC0A4FC8D1FDBFF229595D8CE70E66` |
| `FastGallery-0.10.0-r3-universal.apk` | 28,512,044 B | 12 | `arm64-v8a` + `armeabi-v7a` | `BB73038E148A898E37DD1397F6B9C8B32353C2C25AE8705EE2B231DD64BCC308` |

目录：`F:\AndroidDev\deliverables\0.10.0-r3\`。两包同一 keystore 签名，`install -r` 覆盖升级 `versionCode 11 → 12` 已验证；universal 包也在真机装过一遍并冷启动 187ms。

## 7. 与计划书的偏离（两处，都在 §5.3 允许范围）

1. `delete_red` 浅色由 `#C9503F` 加深到 `#B4402F`：原值压在卡片底只有 **4.08:1**，改后 **4.66:1**。
2. 新增 `fg_primary_text=#A85E24`（4.57:1），专供浅色底上的橙字；`fg_primary` 本身只做底色，不再当文字色用。

另外**没有创建 `values-night/themes.xml`**（与最初批准的文件清单有出入）：夜间颜色与圆角全部由 `values-night/colors.xml` + 主题属性覆盖，空壳文件没什么可写的，故省略。

## 8. 已知遗留

1. **弹窗按钮语义色**：删除确认弹窗是「取消橙 / 删除红」（本次结果正确），但排序弹窗的「应用」占的是同一个 positive 位，两者只能同色 —— 想按语义分开得动 `.kt`，本轮红线不允许，暂不做。
2. **网格多选的勾选盘**仍是原来的白色实心圆 + 挖空勾（`ic_check.xml` 写死白色）。换成橙色盘会在浅色照片上降低可读性，评估后维持原样。
3. **捏合变列 / 双指缩放**没在真机复测：本机无 root，`sendevent` 造不出双指；代码一行未改，沿用 R1 的仪器测试结论。
4. **图标三形状**（默认 / 圆形 / 方形）只能在启动器设置里手动切，adb 改不了；已确认默认形态不裁耳朵。
5. 小目录撞底回弹的 3–4% 掉帧是列表边缘动画，不是换皮引入（诊断数据见 `progress.md` 的 R3 段）。
