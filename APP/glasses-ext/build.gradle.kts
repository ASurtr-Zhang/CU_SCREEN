
plugins {
    alias(libs.plugins.android.application)
}

/**
 * 眼镜扩展 APK（`:glasses-ext`）——E1a 脚手架，**空壳**。
 *
 * 设计依据：`_audit/DESIGN_眼镜扩展APK_V1.md` §2.3/§11/§18。
 * E1a 只做模块/Manifest/签名/构建骨架，不迁任何 glasses/voice 业务代码：
 *  - 独立 applicationId（`com.fllab.cuso4_linker.glasses`）与独立版本线（1.0.0 / 1）；
 *  - 只依赖 `:contract`，**不依赖 :app**（避免循环，禁止 ext 直接 import host 内部类）；
 *  - CXR/Sherpa 依赖与模型留到 E1b 抽取时再加入，本轮不加，保证宿主 APK 不变。
 */
android {
    namespace = "com.asurtr.cuso4ext"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.fllab.cuso4_ext"   // = Contract.EXT_PACKAGE（E1b 对齐）
        minSdk = 31
        targetSdk = 36

        // 独立版本线：从 1 / 1.0.0 起，不复用 host 的 git count/semver。
        versionCode = 9
        versionName = "1.1.7"

        // ext 版本线独立于宿主；握手（E1b-2）用 versionCode 判最低版本。
        buildConfigField("int", "EXT_VERSION_CODE", versionCode.toString())
        buildConfigField("String", "EXT_VERSION_NAME", "\"$versionName\"")

        // 与设计 §2.3 一致：ext 只交付 arm64-v8a（E1b 加 CXR/Sherpa 原生库后生效）。
        ndk {
            abiFilters += "arm64-v8a"
        }
    }

    // E2-D2: 语音模型资产暂按**引用**打包 (宿主 app/src/main/assets/voice),
    // 不复制文件、不撑大 git; E2-D3 切换后改为 ext 自有 assets 并删除宿主副本。
    sourceSets {
        getByName("main") {
            assets.srcDir(rootProject.file("app/src/main/assets/voice"))
        }
    }

    buildFeatures {
        // E1b：ext 侧握手/诊断需要 BuildConfig.EXT_*（版本/包名）——宿主下载后按它校验版本。
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }

    buildTypes {
        release {
            // Open-source artifacts are intentionally NOT signed.
            isMinifyEnabled = false
        }
    }
}

dependencies {
    // host/ext 共享 AIDL/Parcelable/常量；除此外 E1a 不加任何依赖。
    implementation(project(":contract"))
    implementation("androidx.annotation:annotation:1.9.1")
    // E2-D3：Rokid CXR-L（眼镜会话 SDK）；仓库坐标由 settings 的 exclusiveContent 锁定。
    implementation("com.rokid.cxr:client-l:1.1.2")
    // E2-D2：语音引擎（KWS/ASR）与宿主同源 AAR（自带四套 ABI so）。
    implementation("com.github.k2-fsa.sherpa-onnx:sherpa-onnx:v1.13.8@aar")
    // E2-D：纯算法/NLU 单测（与宿主同源，JVM 直接跑）。
}
