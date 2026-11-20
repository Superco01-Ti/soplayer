plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "app.quarkcinema"
    compileSdk = 36

    defaultConfig {
        applicationId = "app.quarkcinema"
        minSdk = 26
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0"

        /*
         * 只打真机架构。
         *
         * LibVLC 每个架构一个 ~40MB 的 libvlc.so，四个架构全打就是
         * 220MB 的包 —— 装的时候慢、占空间，而手机只用得上 arm64。
         *
         * 保留 armeabi-v7a 是为了兼容老设备（minSdk 26 还有不少
         * 32 位机）。模拟器要调试时单独加 x86_64。
         */
        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        compose = true
        /*
         * 生成 BuildConfig。
         *
         * AGP 8 起默认关闭。`ConfigChannel` 用 `BuildConfig.DEBUG`
         * 决定要不要开免编译调参通道 —— release 包里这段会被
         * R8 整个摇掉，不留入口。
         */
        buildConfig = true
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.12.01")
    implementation(composeBom)

    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")

    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")

    /*
     * Media3：只留缓存的 SimpleCache
     *
     * 播放器已经换成 LibVLC，之前为 Media3 播放器引入的
     * exoplayer / exoplayer-hls / ui 三个包全部不再需要。
     *
     * 还留这两个，是因为 `PlayCache` 用 `SimpleCache` 做块级落盘
     * （`androidx.media3.datasource.cache.*`）。它是纯文件缓存实现，
     * 和播放器无关，换个播放引擎照样能用。
     *
     * `media3-common` 要显式声明：`unstableApi` 注解定义在它里面，
     * 而 datasource 对它的依赖不是传递可见的。
     */
    implementation("androidx.media3:media3-datasource:1.5.1")
    implementation("androidx.media3:media3-common:1.5.1")

    // 播放底座换成 LibVLC（LGPL-2.1，可闭源商用，需保留声明）
    // 版号 3.7.7 对应 VLC 3.0.x 引擎，与网易爆米花同代
    implementation("org.videolan.android:libvlc-all:3.7.7")

    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
}


