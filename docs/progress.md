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
