package com.asurtr.cuso4ext.glasses

/**
 * 眼镜会话五态（E2-D3 迁移自宿主 `GlassesStatus.kt`）。
 *
 * 与 CXR SDK 的 `SessionState` 同名同义，但不直接把 SDK 枚举暴露给界面；
 * 所有迁移都必须经过 [GlassesPhaseMachine]（纯函数、可 JVM 单测）。
 */
enum class GlassesPhase { IDLE, STARTING, STARTED, PAUSED, TERMINATING }
