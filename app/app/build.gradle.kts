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

    // 播放：Media3 / ExoPlayer（Apache-2.0，可闭源商用）
    implementation("androidx.media3:media3-exoplayer:1.5.1")
    implementation("androidx.media3:media3-exoplayer-hls:1.5.1")
    implementation("androidx.media3:media3-ui:1.5.1")
    implementation("androidx.media3:media3-datasource-okhttp:1.5.1")

    // 播放底座换成 LibVLC（LGPL-2.1，可闭源商用，需保留声明）
    // 版号 3.7.7 对应 VLC 3.0.x 引擎，与网易爆米花同代
    implementation("org.videolan.android:libvlc-all:3.7.7")

    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
}


