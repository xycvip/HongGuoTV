import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Properties
plugins {
    id("com.android.application")
    kotlin("android")
    id("org.jetbrains.kotlin.plugin.compose")
}
val signingProperties = Properties().apply { val config = rootProject.file("keystore.properties"); if (config.exists()) config.inputStream().use { load(it) } }
val appVersionProperties = Properties().apply { val config = rootProject.file("version.properties"); if (config.exists()) config.inputStream().use { load(it) } }
fun signingValue(env: String, key: String): String? = System.getenv(env) ?: signingProperties.getProperty(key)

// 侧载 TV 应用只有 arm 设备；libquickjs.so 的 x86/x86_64 副本（约 1.8MB）不打进包。
// 开发机要用 x86 模拟器时：HONGGUOTV_ABIS=armeabi-v7a,arm64-v8a,x86,x86_64 ./gradlew assembleDebug
val targetAbis: List<String> = (System.getenv("HONGGUOTV_ABIS") ?: "armeabi-v7a,arm64-v8a")
    .split(",").map { it.trim() }.filter { it.isNotEmpty() }

android {
    namespace = "com.hongguotv.nativeapp"
    compileSdk = 36
    defaultConfig {
        applicationId = System.getenv("HONGGUOTV_APPLICATION_ID") ?: "com.x.hongguotv"
        manifestPlaceholders["appLabel"] = System.getenv("HONGGUOTV_APP_LABEL") ?: "红果TV"
        // 正式版默认 i 图标；测试版由构建参数切换到另一套已备好的图标。
        val appIcon = System.getenv("HONGGUOTV_APP_ICON") ?: "@mipmap/ic_launcher_i"
        manifestPlaceholders["appIcon"] = appIcon
        manifestPlaceholders["appBanner"] = System.getenv("HONGGUOTV_APP_BANNER") ?: "@drawable/tv_banner_i"
        // 应用内手绘/合成图标（首次拉脚本动画、播放器加载占位）跟随启动器图标切换。
        buildConfigField("boolean", "USE_K_APP_ICON", (appIcon == "@mipmap/ic_launcher_k").toString())
        minSdk = 23 // Android 6.0；API 26+ 的 API 已通过 Desugaring + 版本判断兼容
        // targetSdk 34：兼容 Play 2024 起的最低要求。本项目没有 Service/通知，
        // 主要适配点是 Scoped Storage（备份目录已迁到应用专属存储）与导出组件声明。
        targetSdk = 34
        versionCode = System.getenv("HONGGUOTV_VERSION_CODE")?.toInt() ?: 41
        versionName = System.getenv("HONGGUOTV_VERSION_NAME") ?: appVersionProperties.getProperty("APP_VERSION", "1.1.8")
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        // 过滤 AAR 里携带的原生库（实测 0.0.101 发布包把 x86/x86_64 的 libquickjs.so 也打了进去）
        ndk { abiFilters += targetAbis }
    }
    buildFeatures { buildConfig = true; compose = true }
    signingConfigs {
        create("delivery") {
            storeType = "PKCS12"
            storeFile = signingValue("HONGGUOTV_KEYSTORE", "storeFile")?.let { file(it) }
            storePassword = signingValue("HONGGUOTV_STORE_PASSWORD", "storePassword")
            keyAlias = signingValue("HONGGUOTV_KEY_ALIAS", "keyAlias")
            keyPassword = signingValue("HONGGUOTV_KEY_PASSWORD", "keyPassword")
        }
    }
    buildTypes { getByName("release") { signingConfig = signingConfigs.getByName("delivery"); isMinifyEnabled = true; isShrinkResources = true; proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro") } }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17; isCoreLibraryDesugaringEnabled = true }
    kotlin {
        compilerOptions {
            jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17
        }
    }
    // 侧载 TV 应用；targetSdk 与 Play 商店要求保持一致。
    lint { disable += "ExpiredTargetSdkVersion" }
    // bcprov 只用到 SM3Digest，PQC/X509 的附属资源文件（约 1.2MB）用不到，打包时排除
    packaging {
        resources.excludes += setOf("META-INF/versions/**", "META-INF/*.kotlin_module", "org/bouncycastle/pqc/**", "org/bouncycastle/x509/**")
        // 原生库按传统方式压缩打包（安装时解压到 lib 目录）：
        // 1) 避免 minSdk 23 的 Android 6 老式 v1 校验在「未压缩 + 页对齐扩展字段」的 .so 上误报摘要不符；
        // 2) libquickjs.so 压缩后 APK 更小，安装器提取原生库的兼容性也更稳。
        jniLibs { useLegacyPackaging = true }
    }
    testOptions {
        unitTests {
            isIncludeAndroidResources = true
            all {
                it.systemProperty("robolectric.dependency.repo.url", "https://maven.aliyun.com/repository/public")
                it.systemProperty("robolectric.dependency.repo.id", "aliyun")
                it.systemProperty("robolectric.logging.enabled", "true")
                // 每个测试类独立 JVM：防止 Robolectric/Compose 状态与图片缓存跨测试累积，
                // 并隔离进程级异常处理器、静态单例等全局初始化；不提高堆上限。
                it.maxHeapSize = "1536m"
                it.forkEvery = 1
                it.maxParallelForks = 1
            }
        }
    }

    // 保持 release 默认产物名：app/build/outputs/apk/release/app-release.apk
    // 版本名、版本码由 APK 内部 BuildConfig 和发布清单记录，不依赖文件名。
}

// 本地 debug 构建：产物名、版本名都带构建时间；versionCode 每次构建自动 +1（当天首次构建
// 从「日期×100+1」起算，沿用正式版 YYYYMMDDXX 口径），计数写在项目根目录不入库的
// local-debug-version.properties 里。CI 显式传入 HONGGUOTV_VERSION_NAME/CODE 时仍以 CI 为准。
// release 产物名保持不变。
val debugBuildTime: LocalDateTime = LocalDateTime.now()
val debugApkTimestamp: String = debugBuildTime.format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"))
val envVersionCode: String? = System.getenv("HONGGUOTV_VERSION_CODE")?.trim()?.takeIf { it.isNotEmpty() }
val envVersionName: String? = System.getenv("HONGGUOTV_VERSION_NAME")?.trim()?.takeIf { it.isNotEmpty() }
val debugLocalVersionFile = rootProject.file("local-debug-version.properties")
fun localDebugVersionCode(now: LocalDateTime, advance: Boolean): Int {
    val props = Properties()
    if (debugLocalVersionFile.exists()) debugLocalVersionFile.inputStream().use { props.load(it) }
    val previous = props.getProperty("DEBUG_VERSION_CODE")?.toIntOrNull() ?: 0
    val todayBase = now.format(DateTimeFormatter.ofPattern("yyyyMMdd")).toInt() * 100 + 1
    val next = maxOf(previous + 1, todayBase)
    if (advance) {
        props.setProperty("DEBUG_VERSION_CODE", next.toString())
        debugLocalVersionFile.outputStream().use { props.store(it, "local debug build version counter (gitignored)") }
    }
    return if (advance) next else maxOf(previous, todayBase)
}
val buildingDebugApk: Boolean = gradle.startParameter.taskNames.any { task ->
    val name = task.substringAfterLast(':').lowercase()
    name.startsWith("assemble") && name.endsWith("debug") || name == "installdebug"
}
val debugVersionCode: Int =
    if (envVersionCode == null) localDebugVersionCode(debugBuildTime, buildingDebugApk) else 41
val debugVersionName: String =
    "${appVersionProperties.getProperty("APP_VERSION", "1.1.8")}-debug.$debugApkTimestamp"
androidComponents {
    onVariants { variant ->
        if (variant.buildType == "debug") {
            variant.outputs.forEach { output ->
                (output as? com.android.build.api.variant.impl.VariantOutputImpl)
                    ?.outputFileName
                    ?.set("HongGuoTV-debug-$debugApkTimestamp.apk")
                if (envVersionCode == null) output.versionCode.set(debugVersionCode)
                if (envVersionName == null) output.versionName.set(debugVersionName)
            }
        }
    }
}
dependencies {
    // Use Android's built-in emoji font; do not bundle Emoji2's large font assets.
    implementation("androidx.core:core:1.16.0")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("com.google.zxing:core:3.5.3")

    // Jetpack Compose 全新界面层
    val composeBom = platform("androidx.compose:compose-bom:2025.06.01")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.animation:animation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.9.1")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.9.1")
    implementation("io.coil-kt:coil-compose:2.7.0")
    debugImplementation("androidx.compose.ui:ui-tooling")
    debugImplementation("androidx.compose.ui:ui-test-manifest")

    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs_nio:2.1.5")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    // 正式 ADB 直连通道（未装红果TV 的 Android TV 遥控与安装），纯 Kotlin 无 native，minSdk 23。
    implementation("com.flyfishxu:kadb:2.1.1")
    implementation(project(":core")) { exclude(group = "org.json") }
    implementation(project(":playback-js"))
    implementation(project(":playback-api"))
    implementation(project(":playback-media"))
    // Media3 统一使用 1.11.1，避免 ExoPlayer / HLS / UI 模块版本不一致。
    implementation("androidx.media3:media3-exoplayer:1.11.1")
    implementation("androidx.media3:media3-exoplayer-hls:1.11.1")
    implementation("androidx.media3:media3-ui:1.11.1")
    // 本地单测：CMS 解析跑在 JVM，需要真实 org.json 实现（Android 平台 stub 未 mock）
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    // Robolectric：JVM 上运行真实 Android 框架 + Compose 渲染，用于界面截图与布局校验。
    testImplementation("org.robolectric:robolectric:4.16")
    testImplementation("androidx.test:core:1.6.1")
    testImplementation("androidx.test.ext:junit:1.2.1")
    testImplementation(composeBom)
    testImplementation("androidx.compose.ui:ui-test-junit4")
    testImplementation("androidx.compose.ui:ui-test-manifest")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
}