# 狐图快看 FastGallery

纯本地、零联网、零广告的安卓图库。打开就是"有图的文件夹"，点进去是缩略图墙，滑动跟手，长按多选，删图不转圈，AVIF / 动图 WebP / APNG 直接能看，视频点一下交给系统播放器。

- 版本：`0.12.0-sd`（versionCode 15）
- 包名：`com.fastgallery.local`
- 系统：Android 11–16（`minSdk 30` / `targetSdk 36` / `compileSdk 36`）
- 许可：**GNU GPL v3.0**，见 [LICENSE](LICENSE) 与 [THIRD-PARTY-NOTICES](THIRD-PARTY-NOTICES)

## 1. 它做什么、不做什么

做：文件夹视图 / 网格浏览（2–6 列捏合变列）/ 大图查看器（双击、双指、下拉退出、左右翻页）/ 动图播放 / 视频封面 + 外部播放 / 批量删除 + 回收站 / 排序与隐藏 / TF·SD·OTG 卡一并列出。

不做：云同步、账号、**任何网络请求（Manifest 里没有 INTERNET 权限）**、图片编辑、内置视频播放器、AI 分类、多语言。

> 没有 INTERNET 权限是设计选择，不是漏配：应用启动后不会产生任何网络流量，在系统层就能验证。

## 2. 构建

前置：JDK 17、Android SDK（platform 36 + build-tools 36），Gradle 由 wrapper 自带。

```bash
# macOS / Linux
./gradlew :app:assembleDebug
# Windows PowerShell
.\gradlew.bat :app:assembleDebug
```

- 依赖版本全部锁定在 `gradle/libs.versions.toml`，**不要单独升级**。
- 首次构建需要联网拉依赖；之后可加 `--offline`。
- 纯 JVM 单测：`./gradlew :app:testDebugUnitTest`（不依赖真机）。

## 3. 打包（三种 ABI 口径）

```bash
# ① 通用包：arm64-v8a + armeabi-v7a，一个包装所有机器 —— 约 27 MB
./gradlew :app:assembleRelease

# ② arm64 小包：只留 arm64-v8a（现役 Android 12–16 手机都是 arm64）—— 约 15.5 MB
./gradlew :app:assembleRelease -PfgAbi=arm64

# ③ 模拟器验证包：额外带 x86_64，只用来在 AVD 上验 R8 后的功能，不进交付
./gradlew :app:assembleRelease -PfgAbi=x86
```

产物在 `app/build/outputs/apk/release/`：没配签名时是 `app-release-unsigned.apk`，配好签名后是 `app-release.apk`。

release 已开 `isMinifyEnabled + isShrinkResources`（R8），JNI 相关 keep 规则在 `app/proguard-rules.pro`，**改解码库必须重读这份规则**。

## 4. 签名

签名文件丢了就**永远无法覆盖升级**，只能卸载重装、丢数据。请自己生成并备份两份：

```bash
keytool -genkeypair -v -keystore fastgallery.jks \
  -alias fastgallery -keyalg RSA -keysize 2048 -validity 36500 \
  -storepass <你的口令> -keypass <同上> \
  -dname "CN=FastGallery, OU=Personal, O=Local, C=CN"
```

工程根目录放一个 `keystore.properties`（**已被 `.gitignore` 忽略，不要提交**）：

```properties
storeFile=/绝对路径/fastgallery.jks
storePassword=<口令>
keyAlias=fastgallery
keyPassword=<同上>
```

四项齐全 → `assembleRelease` 直接出签名包；缺项不报错，只是产出未签名包。

注意两点：

- `storeFile` 必须写**绝对路径**（`rootProject.file()` 不按工程根目录解析）。
- 该文件必须存成**无 BOM 的 UTF-8/ASCII**（PowerShell 的 `Set-Content -Encoding UTF8` 会带 BOM，首键读不到，构建静默退回 unsigned）。

手工签名（不想动 Gradle 时）：

```bash
apksigner sign --ks fastgallery.jks --ks-key-alias fastgallery \
  --out FastGallery-signed.apk app-release-unsigned.apk
apksigner verify --print-certs FastGallery-signed.apk
```

> 本项目早期私有构建使用的密钥不对外提供，所以别人自建的包与本项目历史包**签名不同、不能互相覆盖**，需要先卸载旧包（会丢数据，注意备份）。

## 5. 安装与首次授权

```bash
adb install -r app/build/outputs/apk/release/app-release.apk
```

首次启动按引导给两项权限：

1. **读取图片/视频**（33+ 是 `READ_MEDIA_IMAGES/VIDEO`，32 及以下是 `READ_EXTERNAL_STORAGE`）
2. **所有文件访问**（`MANAGE_EXTERNAL_STORAGE`）—— 不给也能用，但删除会退化成每批一次系统确认框，SD 卡也读不全

部分国产 ROM 的"所有文件访问"入口很深，应用已内置多层 Intent 兜底；仍跳不过去就在系统设置里手动搜"所有文件访问"。

> 上架提醒：`MANAGE_EXTERNAL_STORAGE` 在国内应用商店和 Google Play 都需要额外申报，图库类应用不一定能过审。本项目按**侧载（sideload）**分发，不走上架流程。

## 6. 改包名 / 换图标 / 改名字

| 要改 | 改哪里 |
|---|---|
| 包名 | `app/build.gradle.kts` 的 `namespace` + `applicationId`（两处一起改，Provider 的 authority 用的是 `${applicationId}`，会自动跟着变） |
| 应用名 | `app/src/main/res/values/strings.xml` 的 `app_name` |
| 图标 | `app/src/main/res/mipmap-anydpi-v26/ic_launcher.xml` 与 `mipmap-xxxhdpi/ic_launcher_foreground.*`（前景图为 432×432 WebP，收在中央安全区内） |
| 版本号 | `app/build.gradle.kts` 的 `versionCode` / `versionName` |

## 7. 目录结构

```
app/src/main/java/com/fastgallery/local/
├─ FastGalleryApp.kt      Application：ServiceLocator + Coil 解码器注册 + 退后台放内存
├─ core/                  调度器、日志、权限、系统栏
├─ data/
│  ├─ media/              卷枚举、MediaStore 查询、卡内直扫、分页源
│  ├─ db/                 Room：folder_index / volumes / hidden_folder / trash_meta / pending_delete
│  ├─ repo/               FolderRepository（聚合+刷新）、GridRepository（分页+排序）
│  └─ prefs/              排序 / 视频开关 / 删除方式 / 首屏「全部照片」开关
├─ image/                 缩略图三级缓存、封面拼贴、格式嗅探、动图识别、查看器解码规划
├─ delete/                DeleteEngine（三条删除路径）、TrashStore（回收站）
├─ media/                 视频外部播放
└─ ui/                    folders / grid / viewer / settings / trash / common

docs/                     行为规格、架构说明、各阶段报告、证据截图（jpg，720px 宽）
```

## 8. 已知限制

1. **体积 27 MB（通用包）/ 15.5 MB（arm64 包）**，超出计划里"<10MB"的估计。原因：`avif-coder 2.2.1` 自带 aom/x265/heif/de265 原生库，`libcoder.so` 对它们是 DT_NEEDED 硬依赖，裁不掉（详见 `docs/reports/P8-交付报告.md` §3）。
2. **HarmonyOS NEXT（纯血鸿蒙）装不了**，那是 ArkTS，另一套工程。
3. **真机矩阵**：模拟器覆盖 API 30/33/36；手感与性能、外观与回归在少数真机上验证过，其它机型仍未覆盖，见 `docs/reports/测试报告.md`。
4. 模拟器的 MediaProvider 不收 webp/heic，验格式要走**卡内直扫**（推 `/storage/0000-0000/` 下），这是模拟器的坑，不是应用的问题。
5. `adb shell screencap` 存到 `/sdcard/*.png` 会被索引进"根目录"，张数会抖动，截图请存 `/data/local/tmp`。
6. 单帧静态 GIF 在查看器里也会显示"暂停"按钮（GIF 统一按动画路径处理），属观感小瑕疵。

## 9. 文档索引

| 文档 | 内容 |
|---|---|
| `docs/行为规格表.md` | 冻结的行为口径（R1–R20、Q1–Q14、D1–D8）。**改交互先改它** |
| `docs/架构说明.md` | 分层、数据流、三级缓存、删除三路径 |
| `docs/reports/测试报告.md` | 机型矩阵、9 类格式验收、性能数据、欠账 |
| `docs/reports/P8-交付报告.md` | 打包改动、体积构成、验收对照 |
| `docs/reports/P9-签名交付报告.md` | 正式签名、证书指纹、三个签名包 |
| `docs/reports/R3-UI交付报告.md` | 图标规格、色板、主题组件、13 个布局改动 |
| `docs/reports/R4交付报告.md` | 改名落点、外观债的做法与验证 |
| `docs/reports/*交接.md` | 每轮开工/收尾的现状交接 |
| `docs/reports/P1`–`P7`、`SD1`–`SD7` | 各阶段实施、实测与验收报告 |
| `docs/plan/` | 开发计划、整改计划书、SD 卡性能优化计划书 |
| `docs/progress.md` | 逐阶段流水账 |

## 10. 开源许可与第三方组件

本仓库以 **GNU GPL v3.0** 发布。第三方组件的清单、版本与各自许可见 [THIRD-PARTY-NOTICES](THIRD-PARTY-NOTICES)。

需要特别知道的一件事：APK 里的 `libx265.so` 来自 avif-coder，按 **GPL-2.0-or-later** 或商业许可分发。这就是整仓选 GPL-3.0 的原因 —— 分发二进制时"提供完整对应源码"的义务，由本仓库本身兑现。若打算以 MIT / Apache-2.0 之类的宽松许可再分发，请先处理掉 x265（不发布 APK、购买商业许可，或换成不含 x265 的解码依赖）。

许可证文本同时内置进了 APK：**设置 → 关于 → 开源许可 / 第三方组件与许可**，内容取自 `app/src/main/res/raw/`（与仓库根目录的 `LICENSE`、`THIRD-PARTY-NOTICES` 同一份），满足 GPL-3.0 §4 随二进制提供许可证副本的要求。

## 11. 反馈

Issue 里请带上：机型 / Android 版本 / 复现步骤 / 是否给了「所有文件访问」。涉及删除丢数据的，请先说明删除方式（确认框 / 直接删 / 回收站）。
