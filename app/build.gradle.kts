import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.io.FileInputStream
import java.util.Properties

// P8 签名：口令不进 git（keystore.properties 已被 .gitignore 覆盖）。
// 文件不存在时不报错，release 出 app-release-unsigned.apk；补齐四项后同一条命令直接出签名包。
val keystorePropsFile = rootProject.file("keystore.properties")
val keystoreProps = Properties().apply {
    if (keystorePropsFile.exists()) {
        FileInputStream(keystorePropsFile).use { load(it) }
    }
}
val hasSigning = listOf("storeFile", "storePassword", "keyAlias", "keyPassword")
    .all { !keystoreProps.getProperty(it).isNullOrBlank() }

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.ksp)
}

android {
    namespace = "com.fastgallery.local"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.fastgallery.local"
        minSdk = 30
        targetSdk = 36
        versionCode = 14
        versionName = "0.11.5-sd5thumb"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildFeatures {
        viewBinding = true
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    signingConfigs {
        if (hasSigning) {
            create("release") {
                storeFile = rootProject.file(keystoreProps.getProperty("storeFile"))
                storePassword = keystoreProps.getProperty("storePassword")
                keyAlias = keystoreProps.getProperty("keyAlias")
                keyPassword = keystoreProps.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        debug {
            // x86_64 只为模拟器调试；真机 release 不带它，省 3~4MB
            ndk {
                abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64")
            }
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            if (hasSigning) {
                signingConfig = signingConfigs.getByName("release")
            }
            // 交付口径：
            //   默认（不带参数）= 通用包 arm64-v8a + armeabi-v7a，一个包装所有机器，约 28MB
            //   -PfgAbi=arm64  = 只出 arm64 小包，约 16.7MB（现役 Android 12–16 手机都是 arm64）
            //   -PfgAbi=x86    = 额外带 x86_64，只给模拟器验 R8/功能用，出的包不进交付
            val fgAbi = (providers.gradleProperty("fgAbi").orNull ?: "both").lowercase()
            ndk {
                when (fgAbi) {
                    "arm64" -> abiFilters += "arm64-v8a"
                    "x86" -> abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64")
                    else -> abiFilters += listOf("arm64-v8a", "armeabi-v7a")
                }
            }
        }
    }

    testOptions {
        // Lg 走 android.util.Log，纯 JVM 单测里让它变成空实现
        unitTests.isReturnDefaultValues = true
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.activity.ktx)
    implementation(libs.androidx.constraintlayout)
    implementation(libs.androidx.recyclerview)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.google.material)

    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.room.ktx)
    ksp(libs.androidx.room.compiler)

    implementation(libs.coil.core)
    implementation(libs.coil.gif)
    implementation(libs.avif.coder.coil)
    implementation(libs.apng4android.apng)
    implementation(libs.apng4android.awebp)
    implementation(libs.apng4android.gif)

    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.test.core)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.ext.junit)
}
