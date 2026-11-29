import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
}

// Open-source builds use a fixed version stamp so they do not depend on the
// clone's git history. Keep version.properties at the repository root.
val versionProperties = Properties().apply {
    val f = rootProject.file("version.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}
val ossVersionName = versionProperties.getProperty("VERSION_NAME", "0.0.0")
val ossVersionCode = versionProperties.getProperty("VERSION_CODE", "1").toIntOrNull() ?: 1
val ossGitHash = versionProperties.getProperty("GIT_COMMIT_HASH", "opensource")
val ossGitCount = versionProperties.getProperty("GIT_COMMIT_COUNT", ossVersionCode.toString())
val ossAppVersion = versionProperties.getProperty("APP_VERSION", ossVersionName)


android {
    namespace = "com.asurtr.cuso4__v1"
    compileSdk = 36

    defaultConfig {
        // 安装身份（包名）：CUSO4_LINKER。Android 要求至少两段（带点）⇒ 用 com.fllab. 前缀（用户指定）。
    // ⚠ 与 namespace 不同是**刻意**的：namespace 是代码包名（改动要动 100+ 文件、零收益）。
    // ⚠ 改包名 = 换了一个应用：旧包名的版本**不会**被本包覆盖升级，两者会并存。
    applicationId = "com.fllab.cuso4_linker"
        minSdk = 31
        targetSdk = 36
        versionCode = ossVersionCode
        versionName = ossVersionName


        // 语音 P5a：Sherpa-onnx AAR 自带 arm64-v8a / armeabi-v7a / x86 / x86_64 四套 so。
        // 真机测试机型与 minSdk 31 机型为 arm64；只留 arm64-v8a，
        // 少打 armv7/x86/x86_64 三套 so，APK 少约 16MB（压缩后）。
        ndk {
            abiFilters += "arm64-v8a"
        }

        buildConfigField("String", "GIT_COMMIT_HASH", "\"$ossGitHash\"")
        buildConfigField("String", "GIT_COMMIT_COUNT", "\"$ossGitCount\"")
        buildConfigField("String", "APP_VERSION", "\"$ossAppVersion\"")
        // [dev] 台架 OTA 服务器基址覆盖（-PdevServerBaseUrl=...；空 = 生产基址）。
        val devServerBaseUrlField =
            "\"" + (project.findProperty("devServerBaseUrl") as String?).orEmpty().trim() + "\""
        // 仅台架联调使用；正式构建不传该属性时 DEV_SERVER_BASE_URL 为空串。
        buildConfigField(
            "String",
            "DEV_SERVER_BASE_URL",
            devServerBaseUrlField,
        )
    }

    buildFeatures {
        buildConfig = true
        viewBinding = true
    }

    /**
     * 单测 JVM 显式限堆 + SerialGC（V4.10.5）。
     *
     * 这台机器（以及不少 CI 容器）上，"**系统提交上限**"经常被别的进程占满 —— 症状是
     * `Native memory allocation (mmap) failed … G1 virtual space` / `os::commit_memory … 页面文件太小`。
     * AGP 的测试 worker 默认用 G1 且会保留几百 MB 虚拟空间，正好在这种时刻崩掉；显式换成
     * SerialGC + 512MB 堆后，同一份代码可以稳定跑完（`_rel\gradle_lowmem.bat` 里 Gradle/Kotlin
     * 那两级也做了同样的事）。
     */

    buildTypes {
        release {
            // Open-source artifacts are intentionally NOT signed.
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
}

dependencies {
    // 眼镜扩展 APK E0：跨进程契约（AIDL + Parcelable + 常量/纯校验）。
    // 只新增依赖，不改现有代码路径；E1 起 host 侧的 ExtHostService 才消费它。
    implementation(project(":contract"))

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.material)
    implementation(libs.androidx.constraintlayout)
    implementation(libs.androidx.recyclerview)
    implementation(libs.androidx.viewpager2)
    implementation(libs.androidx.activity.ktx)
    implementation(libs.androidx.fragment.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.viewmodel.ktx)
    implementation(libs.androidx.lifecycle.livedata.ktx)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.coroutines.core)

    // 眼镜 P0（DESIGN_眼镜集成_V2 §9.4）：CXR-L 1.1.2。AAR 字节码为 Java 8
    // （class major 52），现有 Java 11 target 可直接消费，不升级 AGP/Gradle/Kotlin 栈。
    implementation("com.rokid.cxr:client-l:1.1.2")

    // 语音 P5a：Sherpa-onnx v1.13.8 Android AAR（JitPack 再发布官方 release 二进制）。
    // - 内含 Kotlin API（com.k2fsa.sherpa.onnx）+ 4 ABI 的 JNI/onnxruntime so；
    // - @aar 关闭传递依赖，避免把桌面 JVM/native 包带进 APK；
    // - 需要 JitPack 仓库（settings.gradle.kts）。
    implementation("com.github.k2-fsa.sherpa-onnx:sherpa-onnx:v1.13.8@aar")

    // V4.11.0: android.jar 里的 org.json 是抛 Stub! 的桩, net/ 包的握手/信封测试需要真的解析器
}
