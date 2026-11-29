plugins {
    alias(libs.plugins.android.library)
}

/**
 * host 侧桥接接口（E1a 占位，无实现、无业务）。
 *
 * 放置原则：`HostBridge` 只描述“host 内部哪些能力暴露给 ext Binder 层”，
 * 不引用 `:app` 的 BLE/生成/队列/UI 类型，也不复制契约数据类：
 *  - 数据一律用 `:contract` 的 AIDL parcelable（DeviceFacts / CuMeta / ...）；
 *  - 本模块只依赖 `:contract`，`api` 暴露给 E1b 的 `:app` 适配器；
 *  - E1a **不把 `:app` 接到本模块**（保持宿主零改动），E1b 才在 app 中
 *    `implementation(project(":glasses-host-bridge"))` 并实现 `HostBridge`。
 *
 * 依赖方向：`:app ──► :glasses-host-bridge ──► :contract`、`:glasses-ext ──► :contract`；
 * `:glasses-ext` 永不依赖 `:app`。
 */
android {
    namespace = "com.fllab.cuso4.hostbridge"
    compileSdk = 36

    defaultConfig {
        minSdk = 31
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
}

dependencies {
    // HostBridge 的方法签名直接使用契约 parcelable，故用 api 而不是 implementation。
    api(project(":contract"))
}
