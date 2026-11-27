# 狐图快看 FastGallery（原「极速图库」）

纯本地、零联网、零广告的安卓图库，以快图浏览（QuickPic）为行为参照。打开就是"有图的文件夹"，点进去是缩略图墙，滑动跟手，长按多选，删图不转圈，AVIF / 动图 WebP / APNG 直接能看，视频点一下交给系统播放器。

- 版本：`0.12.0-sd`（versionCode 15）—— SD7 目录级 96px 封面（`mini_thumb`，1512 目录 1.27MB）+ 回归补强 + 验收出包（SD1–SD7 性能轮已收口）
- 包名：`com.fastgallery.local`
- 系统：Android 11–16（`minSdk 30` / `targetSdk 36` / `compileSdk 36`）
- 用途：只自用、侧载安装，不上架

## 1. 它做什么、不做什么

做：文件夹视图 / 网格浏览（2–6 列捏合变列）/ 大图查看器（双击、双指、下拉退出、左右翻页）/ 动图播放 / 视频封面 + 外部播放 / 批量删除 + 回收站 / 排序与隐藏 / TF·SD·OTG 卡一并列出。

不做：云同步、账号、**任何网络请求（Manifest 里没有 INTERNET 权限）**、图片编辑、内置视频播放器、AI 分类、多语言。

## 2. 构建环境

| 组件 | 版本 / 位置 |
|---|---|
| JDK | 17（本机 `F:\AndroidDev\tools\jdk-17`） |
| Android SDK | `F:\AndroidDev\sdk`（platform 36、build-tools 36.0.0） |
| 构建 | AGP 8.13.2 + Gradle 8.x + Kotlin 2.2.21 |
| 依赖版本 | 全部集中在 `gradle/libs.versions.toml`，**不要单独升级** |

```powershell
cd F:\AndroidDev\projects\FastGallery
$env:JAVA_HOME="F:\AndroidDev\tools\jdk-17"

# 日常调试（debug 带 x86_64，能在模拟器上跑）
.\gradlew.bat :app:assembleDebug

# 单元测试（42 个，纯 JVM）
.\gradlew.bat :app:testDebugUnitTest
```

> 这台机器没稳定外网，日常构建请加 `--offline`；只有第一次拉新依赖（例如 release 变体的 `-release.aar`）才需要联网。本工程 release 变体已经补拉过一次，现在 `--offline` 也能出 release 包。

## 3. release 打包（三种 ABI 口径）

```powershell
# ① 通用包：arm64-v8a + armeabi-v7a，一个包装所有机器 —— 28.5 MB
.\gradlew.bat :app:assembleRelease

# ② arm64 小包：只留 arm64-v8a（现役 Android 12–16 手机都是 arm64）—— 16.1 MB
.\gradlew.bat :app:assembleRelease -PfgAbi=arm64

# ③ 模拟器验证包：额外带 x86_64，只用来在 AVD 上验 R8 后的功能，不进交付
.\gradlew.bat :app:assembleRelease -PfgAbi=x86
```

产物在 `app\build\outputs\apk\release\`：没配签名时是 `app-release-unsigned.apk`，配好签名后是 `app-release.apk`。

release 已开 `isMinifyEnabled + isShrinkResources`（R8），JNI 相关 keep 规则在 `app\proguard-rules.pro`，**改解码库必须重读这份规则**。

### 已交付的包（指纹）

| 版本 | 包 | 体积 | SHA-256 |
|---|---|---|---|
| `0.11.0-r4`（vc13） | `deliverables\0.11.0-r4\FastGallery-0.11.0-r4-arm64.apk` | 16,143,813 B | `2E061A217F1194C5ED74302364E1B04433985A7EC98A966213AF5E75A09C1A73` |
| `0.11.0-r4`（vc13） | `deliverables\0.11.0-r4\FastGallery-0.11.0-r4-universal.apk` | 28,512,464 B | `759C99D7160E7123A6E357F0321C501343457D5D40D6FD366D50D2F6CC51674A` |
| `0.10.0-r3`（vc12） | `deliverables\0.10.0-r3\FastGallery-0.10.0-r3-arm64.apk` | 16,143,393 B | `499D76C6A68396C10492645DCBE31C640DDC0A4FC8D1FDBFF229595D8CE70E66` |
| `0.10.0-r3`（vc12） | `deliverables\0.10.0-r3\FastGallery-0.10.0-r3-universal.apk` | 28,512,044 B | `BB73038E148A898E37DD1397F6B9C8B32353C2C25AE8705EE2B231DD64BCC308` |
| `0.9.2-r2`（vc11） | `deliverables\0.9.2-r2\FastGallery-0.9.2-r2-arm64.apk` | 16,128,020 B | `96A8976B989E92E9E72388580125219205928B750642FD9FB41DDBD29F997DA0` |

R3 只换外观（`.kt` 一行未改），细节见 `docs/R3-UI交付报告.md`。
R4 改名为「狐图快看」+ 收掉 R3 三处外观债，细节见 `docs/R4交付报告.md`。

## 4. 签名（这一步别马虎）

签名文件丢了就**永远无法覆盖升级**，只能卸载重装、丢数据。请备份两份，其中一份放网盘。

**现状（P9，2026-11-26 已生成，日常不需要再生成）**

| 项 | 值 |
|---|---|
| keystore | `F:\AndroidDev\keystore\fastgallery.jks`（另有同目录 `fastgallery.jks.bak`） |
| alias | `fastgallery` |
| 口令 | `F:\AndroidDev\keystore\签名口令.txt`（**不进 git**，备份 jks 时一起带走） |
| 证书 SHA-256 | `87864a78a226ecd740b528bb8e40991851475c4d2a5c9ccf81ea68298e012910` |
| 证书 SHA-1 | `ea9ada420f695f3180eadee68f6e7e000cd786d0` |

工程根目录已有 `keystore.properties`（被 `.gitignore` 忽略），四项齐全 → `assembleRelease` 直接出签名包。

### 4.1 生成 keystore（**只在换机/重装丢文件时才做；重新生成等于换签名，所有用户必须卸载重装**）

```powershell
$env:JAVA_HOME="F:\AndroidDev\tools\jdk-17"
keytool -genkeypair -v -keystore F:\AndroidDev\keystore\fastgallery.jks `
  -alias fastgallery -keyalg RSA -keysize 2048 -validity 36500 `
  -storepass <自己设的口令> -keypass <同上> `
  -dname "CN=FastGallery, OU=Personal, O=Local, L=Chongqing, ST=Chongqing, C=CN"
```

### 4.2 keystore.properties（在工程根目录，已被 .gitignore 忽略）

```properties
storeFile=F:/AndroidDev/keystore/fastgallery.jks
storePassword=<和上面一致>
keyAlias=fastgallery
keyPassword=<和上面一致>
```

**`storeFile` 必须写绝对路径**：`rootProject.file()` 不是按工程根目录解析的，写 `../keystore/...` 会去找 `F:\AndroidDev\projects\keystore\...` 然后构建失败。
另外这个文件必须存成**无 BOM 的 UTF-8/ASCII**（PowerShell 的 `Set-Content -Encoding UTF8` 会带 BOM，首键名读不到，构建静默退回 unsigned 包）。

四项齐全后，`.\gradlew.bat :app:assembleRelease` 会直接产出已签名的 `app-release.apk`；四项没齐不会报错，只是继续出未签名包。

### 4.3 不想动 Gradle 时，也可以手工签

```powershell
F:\AndroidDev\sdk\build-tools\36.0.0\apksigner.bat sign `
  --ks F:\AndroidDev\keystore\fastgallery.jks --ks-key-alias fastgallery `
  --out FastGallery-0.9.0-p9-universal.apk FastGallery-0.9.0-p9-universal-unsigned.apk
```

校验与取指纹：

```powershell
apksigner.bat verify --print-certs FastGallery-0.9.0-p9-universal.apk
```

## 5. 安装与首次授权

```powershell
F:\AndroidDev\sdk\platform-tools\adb.exe install -r app\build\outputs\apk\release\app-release.apk
```

首次启动按引导给两项权限：

1. **读取图片/视频**（33+ 是 `READ_MEDIA_IMAGES/VIDEO`，32 及以下是 `READ_EXTERNAL_STORAGE`）
2. **所有文件访问**（`MANAGE_EXTERNAL_STORAGE`）—— 不给也能用，但删除会退化成每批一次系统确认框，SD 卡也读不全

部分国产 ROM 的"所有文件访问"入口很深，App 已内置多层 Intent 兜底；仍跳不过去就在系统设置里手动搜"所有文件访问"。

## 6. 改包名 / 换图标 / 改名字

| 要改 | 改哪里 |
|---|---|
| 包名 | `app/build.gradle.kts` 的 `namespace` + `applicationId`（两处一起改，Provider 的 authority 用的是 `${applicationId}`，会自动跟着变） |
| 应用名 | `app/src/main/res/values/strings.xml` 的 `app_name` |
| 图标 | `app/src/main/res/drawable/ic_launcher.*` 直接替换（Manifest 引用的是这个名字）；想上自适应图标就新建 `mipmap-anydpi-v26/ic_launcher.xml` 并改 Manifest 引用 |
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
│  └─ prefs/              排序 / 视频开关 / 删除方式
├─ image/                 缩略图三级缓存、封面拼贴、格式嗅探、动图识别、查看器解码规划
├─ delete/                DeleteEngine（三条删除路径）、TrashStore（回收站）
├─ media/                 视频外部播放
└─ ui/                    folders / grid / viewer / settings / trash / common

docs/                     行为规格表、架构说明、测试报告、各阶段报告、证据截图
（压测素材与 9 类格式样本在工程外的 F:\AndroidDev\testdata\p8formats）
```

## 8. 已知限制

1. **体积 28.5MB（通用包）/ 16.1MB（arm64 包）**，超出计划里"<10MB"的估计。原因：`avif-coder 2.2.1` 自带 aom/x265/heif/de265 编码与解码库，`libcoder.so` 对它们是 DT_NEEDED 硬依赖，裁不掉（详见 `docs/P8-交付报告.md` §3）。
2. **HarmonyOS NEXT（纯血鸿蒙）装不了**，那是 ArkTS，另一套工程。
3. **真机矩阵**：R1（API 30/33/36 模拟器）之外，R2（手感与性能）与 R3（外观 + 回归）在真机 iQOO Z10 Turbo Pro（Android 16 / 1260×2800）上跑过；其它机型仍未覆盖，见 `docs/测试报告.md` §1 与 §10。
4. 模拟器的 MediaProvider 不收 webp/heic，验格式要走**卡内直扫**（推 `/storage/0000-0000/` 下），这是模拟器的坑，不是 App 的问题。
5. `adb shell screencap` 存到 `/sdcard/*.png` 会被索引进"根目录"，张数会抖动，截图请存 `/data/local/tmp`。
6. 单帧静态 GIF 在查看器里也会显示"暂停"按钮（GIF 统一按动画路径处理），属观感小瑕疵。

## 9. 文档索引

| 文档 | 内容 |
|---|---|
| `docs/行为规格表.md` | P0 冻结的行为口径（R1–R20、Q1–Q14、D1–D8）。**改交互先改它** |
| `docs/架构说明.md` | 分层、数据流、三级缓存、删除三路径 |
| `docs/测试报告.md` | 机型矩阵、9 类格式验收、性能数据、欠账 |
| `docs/P8-交付报告.md` | 打包改动、体积构成、SHA-256、验收对照 |
| `docs/P9-签名交付报告.md` | 正式 keystore、证书指纹、三个签名包的体积与 SHA-256、升级注意 |
| `docs/R3-UI交付报告.md` | R3 的图标规格、色板、主题组件、13 个布局改动、实测对照、两包 SHA-256、已知遗留 |
| `docs/R4交付报告.md` | R4 的改名落点、三处外观债的做法与验证、两包 SHA-256、这轮没验的项 |
| `docs/R4交接.md` / `docs/R5交接.md` | 每轮开工/收尾的现状交接 |
| `docs/P1`–`P7-*.md` | 各阶段实施与实测报告 |
| `docs/progress.md` | 逐阶段流水账（做了什么/没做什么/下一步） |