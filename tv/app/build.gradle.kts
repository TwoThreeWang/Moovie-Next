plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.moovie.tv"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.moovie.tv"
        minSdk = 23 // Android 6.0
        targetSdk = 34
        // 老盒子几乎都是 ARM；x86 只在模拟器上用得到，不打进包里，省下 Conscrypt 的两份原生库
        ndk { abiFilters += listOf("armeabi-v7a", "arm64-v8a") }
        // 构建时间：盒子时间早于它，说明盒子时间一定不对（证书错误的头号原因）
        buildConfigField("long", "BUILD_TIME", "${System.currentTimeMillis()}L")
        // 连哪个影牛站点：扫码配对、接口都走它。测试别的站点时用 -PtvSiteUrl=... 或环境变量 TV_SITE_URL 覆盖
        val siteUrl = (project.findProperty("tvSiteUrl") as String?) ?: System.getenv("TV_SITE_URL") ?: "https://mooviebox.c2v2.com"
        buildConfigField("String", "SITE_URL", "\"${siteUrl.trimEnd('/')}\"")
        // 开发工具：P0 的测试配置（adb 推 p0.json）、右上角的内存和按键响应、指标 CSV。正式版不带，用 -PtvDevTools=true 打开
        val devTools = ((project.findProperty("tvDevTools") as String?) ?: System.getenv("TV_DEV_TOOLS") ?: "false").toBoolean()
        buildConfigField("boolean", "DEV_TOOLS", devTools.toString())
        // 自动更新按 versionCode 比新旧：CI 用运行编号，每次编译都比上一次大
        versionCode = (System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull() ?: 1)
        // 正式版的版本名来自标签（tv-v0.2.0 → 0.2.0，见 .github/workflows/tv-android.yml）；平时按运行编号
        versionName = System.getenv("TV_VERSION_NAME")?.takeIf { it.isNotBlank() } ?: "0.2.${System.getenv("GITHUB_RUN_NUMBER") ?: "0"}"
    }

    buildFeatures { buildConfig = true }

    // 固定签名：环境变量里有 keystore 就用它（CI 从仓库 Secrets 注入），
    // 这样每次编译的签名一样，盒子上能直接覆盖安装；没有就用调试签名。
    val keystore = System.getenv("TV_KEYSTORE_FILE")?.let { file(it) }?.takeIf { it.exists() }

    signingConfigs {
        getByName("debug") {
            // Android 6 只认 v1 / v2 签名，v3 要到 Android 9
            enableV1Signing = true
            enableV2Signing = true
        }
        if (keystore != null) {
            create("p0") {
                storeFile = keystore
                storePassword = System.getenv("TV_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("TV_KEY_ALIAS")
                keyPassword = System.getenv("TV_KEY_PASSWORD")
                enableV1Signing = true
                enableV2Signing = true
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.getByName(if (keystore != null) "p0" else "debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }

    lint {
        abortOnError = false
        checkReleaseBuilds = false
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.activity:activity-ktx:1.9.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.4")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    // 只用 Leanback 的 HorizontalGridView / VerticalGridView：焦点对齐和每行记住焦点位置
    implementation("androidx.leanback:leanback:1.0.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")

    // 网络：图片、接口、视频分片共用同一个 OkHttp（同一套 TLS 设置）
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.conscrypt:conscrypt-android:2.5.2")
    implementation("com.github.bumptech.glide:glide:4.16.0")
    implementation("com.github.bumptech.glide:okhttp3-integration:4.16.0")

    implementation("androidx.media3:media3-exoplayer:1.4.1")
    implementation("androidx.media3:media3-exoplayer-hls:1.4.1")
    implementation("androidx.media3:media3-datasource-okhttp:1.4.1")
    implementation("androidx.media3:media3-ui:1.4.1")

    // 配对二维码。3.4 起用到 Android 7 才有的 Java 8 接口，老盒子只能用 3.3
    implementation("com.google.zxing:core:3.3.3")

    // 氛围色：从舞台剧照里取一个低饱和的颜色，背景跟着淡淡变
    implementation("androidx.palette:palette-ktx:1.0.0")

    testImplementation("junit:junit:4.13.2")
}

// 按需启用 Android 6 模拟测试；普通构建和正式 APK 不引入 Robolectric。
if (providers.gradleProperty("tvPerfTests").orNull == "true") {
    android.sourceSets.getByName("test").java.srcDir("src/perfTest/java")
    android.testOptions.unitTests.isIncludeAndroidResources = true
    dependencies { testImplementation("org.robolectric:robolectric:4.13") }
    tasks.withType<Test>().configureEach {
        systemProperty("robolectric.dependency.repo.url", "https://repo.maven.apache.org/maven2")
        systemProperty("user.home", gradle.gradleUserHomeDir.absolutePath)
    }
}
