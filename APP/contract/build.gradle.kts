plugins {
    alias(libs.plugins.android.library)
}

/**
 * 眼镜扩展 APK 共享契约模块（E0）。
 *
 * 设计依据：`_audit/DESIGN_眼镜扩展APK_V1.md` §3/§4/§5，落地说明见
 * `_audit/CONTRACT_AIDL_说明.md`。
 *
 * 刻意保持最小：
 *  - 只有 AIDL + Kotlin 常量/纯校验/桩，不依赖 :app / :ext；
 *  - 不引第三方库、不引 CXR / Sherpa / BLE / UI；
 *  - 不用 kotlin-parcelize：数据结构用 AIDL structured parcelable，
 *    字段顺序即 wire 顺序（AGP 自带 aidl 编译器生成 Java 类）。
 */
android {
    namespace = "com.fllab.cuso4.contract"
    compileSdk = 36

    defaultConfig {
        minSdk = 31

    }

    buildFeatures {
        aidl = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    /**
     * 与 :app 相同的低内存单测口径（见 app/build.gradle.kts 的同名注释）：
     * 本机系统提交上限紧张时，G1 的虚拟空间申请会先失败。
     */
}

dependencies {

    // 只用于 androidTest（AIDL/Parcel 需要真机或模拟器）；main 无第三方依赖。
}
