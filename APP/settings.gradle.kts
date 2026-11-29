pluginManagement {
    repositories {
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        mavenCentral()
        gradlePluginPortal()
    }
}
plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
        // 语音 P5a：Sherpa-onnx Android AAR 由 JitPack 发布（官方 release 二进制再发布；
        // 官方 Maven Central 无坐标）。坐标见 app/build.gradle.kts。
        // 若离线/内网 CI 无法访问 JitPack，可改用 app/libs/<aar> + files(...)，
        // 见 _audit/VOICE_P5A_集成记录.md §2。
        maven("https://jitpack.io")
        // 眼镜 P0（DESIGN_眼镜集成_V2 §9.4）：Rokid CXR-L 只在官方仓库发布。
        // 用 exclusiveContent 把 com.rokid.cxr 锁定到该仓库，避免影响现有依赖解析。
        // 内部环境可换 https://maven.rokid-inc.com/repository/maven-public/（无需凭据）。
        exclusiveContent {
            forRepository {
                maven("https://maven.rokid.com/repository/maven-public/")
            }
            filter {
                includeGroup("com.rokid.cxr")
            }
        }
    }
}

rootProject.name = "CUSO4__v1"
include(":app")
// 眼镜扩展 APK E0：host/ext 共享 AIDL 契约（_audit/DESIGN_眼镜扩展APK_V1.md §3）。
include(":contract")
// 眼镜扩展 APK E1a：ext 空壳（独立 applicationId，只依赖 :contract，不依赖 :app）。
include(":glasses-ext")
// 眼镜扩展 APK E1a：host 侧桥接接口占位（只定义 HostBridge，E1b 才在 app 实现/接线）。
include(":glasses-host-bridge")
