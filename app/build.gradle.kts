import java.time.LocalDate
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

val localProps = Properties().apply {
    val file = rootProject.file("local.properties")
    if (file.isFile) file.inputStream().use(::load)
}

fun signingValue(key: String, vararg envKeys: String): String? =
    providers.gradleProperty(key).orNull?.takeIf { it.isNotBlank() }
        ?: envKeys.firstNotNullOfOrNull { envKey ->
            System.getenv(envKey)?.takeIf { it.isNotBlank() }
        }
        ?: localProps.getProperty(key)?.takeIf { it.isNotBlank() }

val releaseStoreFile = signingValue("releaseStoreFile", "KEYSTORE_FILE", "RELEASE_STORE_FILE")
val releaseStorePassword = signingValue("releaseStorePassword", "KEYSTORE_PASSWORD", "RELEASE_STORE_PASSWORD")
val releaseKeyAlias = signingValue("releaseKeyAlias", "KEY_ALIAS", "RELEASE_KEY_ALIAS")
val releaseKeyPassword = signingValue("releaseKeyPassword", "KEY_PASSWORD", "RELEASE_KEY_PASSWORD")
val hasReleaseSigning = !releaseStoreFile.isNullOrBlank() &&
    !releaseStorePassword.isNullOrEmpty() &&
    !releaseKeyAlias.isNullOrBlank() &&
    !releaseKeyPassword.isNullOrEmpty()
val buildDate = LocalDate.now().toString().replace('-', '.')

android {
    namespace = "btm.m.auraplayer"
    compileSdk {
        version = release(37) { minorApiLevel = 2 }
    }
    localProps.getProperty("ndk.dir")?.takeIf { it.isNotBlank() }?.let { dir ->
        val srcProps = file("$dir/source.properties")
        if (srcProps.isFile) {
            val props = Properties().apply { srcProps.inputStream().use(::load) }
            props.getProperty("Pkg.Revision")?.takeIf { it.isNotBlank() }?.let { ndkVersion = it }
        }
    }
    defaultConfig {
        minSdk = 33
        targetSdk = 37
        versionCode = 3000206
        versionName = "V3.9.6"
        buildConfigField("String", "BUILD_DATE", "\"$buildDate\"")
        ndk {
            abiFilters += listOf("arm64-v8a")
        }
        externalNativeBuild {
            cmake {
                cppFlags += ""
            }
        }
    }
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
        }
    }
    flavorDimensions += "edition"
    productFlavors {
        create("standard") {
            dimension = "edition"
            applicationId = "btm.m.alivesmusic"
            manifestPlaceholders["appLabel"] = "AliveSmusic"
        }
        // 实验支线：伪装成小米音乐包名，用于测试 HyperOS 背屏原生音乐卡片识别。
        create("mi") {
            dimension = "edition"
            applicationId = "com.miui.player"
            versionNameSuffix = "-mi"
            manifestPlaceholders["appLabel"] = "小米音乐"
        }
        // 实验支线：伪装成 Apple Music 包名与名称，测试 vivo OriginOS 原子岛/原子随身听识别。
        create("vivo") {
            dimension = "edition"
            applicationId = "com.apple.android.music"
            versionNameSuffix = "-vivo"
            manifestPlaceholders["appLabel"] = "Apple Music"
        }
        // 实验支线：伪装成 QQ 音乐包名与名称，测试 ColorOS 等系统对 QQ 音乐的锁屏歌词/媒体卡片识别。
        create("qq") {
            dimension = "edition"
            applicationId = "com.tencent.qqmusic"
            versionNameSuffix = "-qq"
            manifestPlaceholders["appLabel"] = "QQ音乐"
        }
    }
    buildFeatures { compose = true; buildConfig = true }
    testOptions { unitTests.isReturnDefaultValues = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    if (hasReleaseSigning) {
        signingConfigs {
            create("release") {
                storeFile = file(releaseStoreFile!!)
                storePassword = releaseStorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
            }
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = true
            // R8 代码压缩后继续剔除未引用的 drawable/layout/raw 资源，安装包资源审计阶段启用。
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            // 没有正式 keystore 时回落到 debug 签名：assembleRelease 产出的包可直接安装验证，
            // 只是不能上架。与 /Volumes/szy/YJappV6 的做法保持一致。
            signingConfig = if (hasReleaseSigning) {
                signingConfigs.getByName("release")
            } else {
                signingConfigs.getByName("debug")
            }
        }
    }
    packaging {
        jniLibs {
            excludes += listOf(
                "**/libonnxruntime.so",
                "**/libonnxruntime4j_jni.so",
            )
        }
        resources {
            // exFAT/外部卷拷贝产生的 macOS 元数据不进入安装包。
            excludes += listOf("**/._*", "**/.DS_Store", "**/__MACOSX/**")
        }
    }
}
dependencies {
    implementation("io.github.proify.lyricon:provider:0.1.85")
    implementation("com.github.Adonai:jaudiotagger:2.3.15")
    implementation("com.google.zxing:core:3.5.3")
    implementation("androidx.work:work-runtime-ktx:2.11.0")
    implementation("com.mocharealm.accompanist:lyrics-core:0.4.7")
    implementation("com.materialkolor:material-color-utilities:6.1.0")
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.31.0")
    val miuixVersion = "0.9.5-rc03"
    implementation("top.yukonga.miuix.kmp:miuix-ui-android:$miuixVersion")
    implementation("top.yukonga.miuix.kmp:miuix-preference-android:$miuixVersion")
    implementation("top.yukonga.miuix.kmp:miuix-icons-symbol-android:$miuixVersion")
    implementation("top.yukonga.miuix.kmp:miuix-blur-android:$miuixVersion")
    implementation("top.yukonga.miuix.kmp:miuix-material-android:$miuixVersion")
    implementation("top.yukonga.miuix.kmp:miuix-glass-android:$miuixVersion")
    implementation("io.github.itoseo:coui:17.0.0")
    implementation("io.github.kyant0:backdrop:2.0.0")
    implementation("com.github.HaoZai000.SoftGlass:softglass:0.1.7")
    implementation("io.github.feice11:mochi-compose:0.3.0") {
        exclude(group = "io.github.kyant0", module = "backdrop")
    }
    implementation("io.github.kyant0:shapes:1.2.0")
    implementation("io.github.itoseo:coui:0.0.1-alpha9")
    implementation("org.jetbrains.compose.ui:ui:1.13.0-rc01")
    implementation("org.jetbrains.compose.foundation:foundation:1.13.0-rc01")
    implementation("org.jetbrains.compose.animation:animation:1.13.0-rc01")
    implementation("androidx.activity:activity-compose:1.12.3")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.10.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.10.0")
    implementation("androidx.core:core-ktx:1.17.0")
    implementation("androidx.media3:media3-exoplayer:1.9.0")
    implementation("androidx.media3:media3-session:1.9.0")
    implementation("androidx.media3:media3-datasource-okhttp:1.9.0")
    implementation("org.jellyfin.media3:media3-ffmpeg-decoder:1.9.0+1")
    implementation("io.coil-kt.coil3:coil-compose:3.3.0")
    implementation("io.coil-kt.coil3:coil-network-okhttp:3.3.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20250517")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
}
