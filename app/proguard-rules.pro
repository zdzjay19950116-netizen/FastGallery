# ============================================================
# FastGallery R8 规则（P8 打开 minify 后必须保住这几块）
# ============================================================

# 1) avif-coder 的 Kotlin 外壳 + libcoder.so / libdav1d.so 的 JNI 入口。
#    包名已按本地 aar 核对：avif-coder-3.0.0 -> com.radzivon.bartoshyk.avif.coder
-keep class com.radzivon.bartoshyk.avif.coder.** { *; }
-keepclasseswithmembernames class com.radzivon.bartoshyk.avif.coder.** {
    native <methods>;
}

# 2) avif-coder-coil 的 Coil 解码器（HeifDecoder / AnimatedAvifDecoder）。
#    avif-coder-coil-3.0.0 -> com.github.awxkee.avifcoil
-keep class com.github.awxkee.avifcoil.** { *; }

# 3) APNG4Android（APNG / 动图 WebP / GIF）。
#    apng / awebp / gif / frameanimation 3.0.5 -> com.github.penfeizhou.animation
#    该库内部按类名判断 Drawable 类型并回调 native 帧解码，整包保留最稳。
-keep class com.github.penfeizhou.animation.** { *; }
-keepclasseswithmembernames class com.github.penfeizhou.animation.** {
    native <methods>;
}

# 4) Coil 3：ImageLoader 组件在运行时按接口分发，Decoder/Factory 实现类被裁掉时
#    症状是 AVIF/HEIC 静默退化成系统解码（个别机型直接白块）。保留解码相关包。
-keep class coil3.gif.** { *; }
-keep class coil3.decode.** { *; }
-dontwarn coil3.**

# 5) 保留注解与泛型签名：Room 生成的实现类、Kotlin 反射元数据依赖它们。
-keepattributes *Annotation*, Signature, InnerClasses, EnclosingMethod

# 6) 调试可读性：release 保留行号，崩溃栈才指得到源码行。
-keepattributes SourceFile, LineNumberTable
-renamesourcefileattribute SourceFile

# 7) 不影响功能的第三方告警，避免构建噪音
-dontwarn org.jetbrains.annotations.**