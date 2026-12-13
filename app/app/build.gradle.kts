import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

/*
 * 发布签名从 local.properties 读，密钥本身不进仓库。
 *
 * ## 为什么必须在 `android {}` 之前读
 *
 * signingConfigs 要用它，而 signingConfigs 在 android 块里。
 * 用 keystoreFile() 这种函数在块内惰性求值更省事，但这里为了
 * 让缺配置时的失败信息清楚，先在块外读出来。
 *
 * 拿不到就跑 debug 签名（本地开发 / 开源者自己构建都能过），
 * 只是打出来的包不能用于正式分发。
 */
val keystoreProps = Properties().apply {
    val f = rootProject.file("local.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}
val hasReleaseKey = !keystoreProps.getProperty("RELEASE_STORE_FILE").isNullOrBlank() &&
    !keystoreProps.getProperty("RELEASE_STORE_PASSWORD").isNullOrBlank() &&
    !keystoreProps.getProperty("RELEASE_KEY_ALIAS").isNullOrBlank() &&
    !keystoreProps.getProperty("RELEASE_KEY_PASSWORD").isNullOrBlank()

android {
    namespace = "app.soplayer"
    compileSdk = 36

    defaultConfig {
        applicationId = "app.soplayer"
        minSdk = 26
        targetSdk = 36
        versionCode = 46
        versionName = "0.2.44"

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

    signingConfigs {
        if (hasReleaseKey) {
            create("release") {
                storeFile = file(keystoreProps.getProperty("RELEASE_STORE_FILE"))
                storePassword = keystoreProps.getProperty("RELEASE_STORE_PASSWORD")
                keyAlias = keystoreProps.getProperty("RELEASE_KEY_ALIAS")
                keyPassword = keystoreProps.getProperty("RELEASE_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            /*
             * 有正式 keystore 就用它，没有退回 debug 签名。
             *
             * debug 签名的包能装能用，但 debug key 是公开的 ——
             * 任何人都能签出同签名包冒充更新。只适合自己测试，
             * 正式分发必须配 RELEASE_* 到 local.properties。
             */
            signingConfig = if (hasReleaseKey) {
                signingConfigs.getByName("release")
            } else {
                signingConfigs.getByName("debug")
            }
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

    sourceSets.named("main") {
        // 设计台目录是 UI 的唯一源码，打包时由 syncDesignUi 同步到 build/generated/uiAssets/ui，
        // 避免仓库里维护两份 HTML 拷贝而失配。
        assets.srcDir(layout.buildDirectory.dir("generated/uiAssets"))
    }
}

val designUiDir = rootProject.layout.projectDirectory.dir("../design/ui-templates")
val generatedUiAssetsDir = layout.buildDirectory.dir("generated/uiAssets")

val syncDesignUi by tasks.registering(Sync::class) {
    from(designUiDir) {
        exclude("drafts/**", "handoff/**", "_shots/**", "_*", ".gitignore", "shot.ps1")
    }
    into(generatedUiAssetsDir.map { it.dir("ui") })
}

tasks.configureEach {
    if (name == "preBuild" || (name.startsWith("merge") && name.endsWith("Assets"))) {
        dependsOn(syncDesignUi)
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

    /*
     * MediaSessionCompat + MediaStyle 通知。
     *
     * ## 为什么用 media 而不是 media3-session
     *
     * media3-session 要求把播放器实现成 `Player` 接口，
     * 而播放器是 LibVLC（不是 ExoPlayer），要包一整层适配。
     *
     * 这里只需要「媒体会话 + 媒体通知」，compat 库正好够：
     * 它不要求 Player 抽象，且被国产 OS 的岛统一识别
     * （小米官方文档：已接入媒体通知的应用自动上超级岛）。
     */
    implementation("androidx.media:media:1.7.0")

    // 播放底座：自编译的 LibVLC（LGPL-2.1，可闭源商用，需保留声明）
    //
    // ## 为什么不用 Maven 上的 libvlc-all:3.7.7（重要）
    //
    // 官方版**不支持杜比视界**：它的 mediacodec 模块里没有
    // `video/dolby-vision` 这个 MIME，于是 VLC 只拿 `video/hevc`
    // 去查解码器，命中的是通用 HEVC 解码器，不处理 DV 的 RPU
    // 元数据 —— 表现为画面发粉/发绿。
    //
    // VLC 4.0.0-eap29 也一样没有（实测查过 .so 的字符串表），
    // 所以升级版本解决不了。
    //
    // 这里用的是自己编译的 libvlc.so，打了 vlc-fel-android 的
    // 58 个补丁（关键两个）：
    //   · mediacodec: Dolby Vision decoder（换 MIME 到 video/dolby-vision）
    //   · mediacodec: the Dolby Vision decoder told the stream's profile
    //     （把 DV profile 传进 MediaFormat，否则 Codec2 默认当 Profile 5）
    //
    // 编译方式见 docs/杜比视界编译.md，产物在 libs/libvlc-dv-3.7.7.aar
    //
    // ## 注意
    //
    // AAR 里只保留 arm64-v8a（本机是纯 64 位系统，abilist32 为空）。
    // 若要支持 32 位老设备，需另编一份 armeabi-v7a 并加回来。
    implementation(files("libs/libvlc-dv-3.7.7.aar"))

    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")

    /*
     * 加密 SharedPreferences —— 外部资源源（WebDAV/SMB）的账号密码
     * 不能像 CookieStore 那样明文存。security-crypto 用 Android Keystore
     * 生成的主密钥加密，minSdk 23+ 支持（我们是 26）。
     */
    implementation("androidx.security:security-crypto:1.1.0-alpha06")

    /*
     * smbj —— SMB 列目录。播放不靠它（smb:// URL 直接交给 LibVLC 的
     * smb2 access 模块），只在浏览目录时用 smbj 的 DiskShare.list()。
     *
     * 排除 slf4j-android：Android 自带 android.util.Log，不需要
     * slf4j 的 android 绑定（会冲突）。
     */
    implementation("com.hierynomus:smbj:0.13.0") {
        exclude(group = "org.slf4j", module = "slf4j-simple")
    }

    /*
     * Coil —— 网络图片加载。
     *
     * ## 为什么现在才加
     *
     * 之前没有任何地方需要显示网络图片（海报墙是第一个）。
     * 不是「忘了加」，是没需求。
     *
     * ## 为什么选 Coil 而不是 Glide / Picasso
     *
     * Compose 原生支持（`AsyncImage`），不需要 `AndroidView` 包装；
     * 而且它基于 OkHttp，和项目已有的网络栈一致 —— 不会多引一套
     * 图片下载引擎。
     *
     * 体积也小：glide 约 1.2MB，coil-compose 约 250KB。
     */
    implementation("io.coil-kt:coil-compose:2.7.0")

    /*
     * 单元测试。
     *
     * ## 为什么现在才加
     *
     * 之前所有验证都靠「装到手机上点一遍」—— 那对播放器、UI 是合理的
     * （本来就得看画面），但对**纯字符串处理**是不划算的：
     * 解析规则改一行要重新编译 + 装机 + 手动点，一轮好几分钟，
     * 而且没法覆盖边界情况。
     *
     * `NameParser` 是纯 Kotlin、零 Android 依赖，正好适合用 JVM 单测
     * 秒级验证。文档里那 4 个真实样本可以直接变成回归用例。
     */
    testImplementation("junit:junit:4.13.2")

    /*
     * org.json 的 JVM 实现。
     *
     * ## 为什么必须有这一行（踩过）
     *
     * Android SDK 里的 `org.json` 只是个**桩**：所有方法在 JVM 单测里
     * 都抛 `RuntimeException: Method ... not mocked`。它只在真机/模拟器
     * 上有真正实现。
     *
     * 于是 `TmdbClient` 的 JSON 解析单测全部失败，而代码本身没错 ——
     * 报错信息是「not mocked」，不是逻辑错误。
     *
     * 加这个依赖后，JVM 单测用的是真正的 JSON 实现，
     * 和手机上行为一致。这是 AGP 官方推荐的做法（`unitTests.returnDefaultValues`
     * 那个开关只是把异常变成静默返回 null，更糟 —— 测试会假通过）。
     */
    testImplementation("org.json:json:20240303")
}

