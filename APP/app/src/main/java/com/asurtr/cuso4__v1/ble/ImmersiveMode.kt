package com.asurtr.cuso4__v1.ble

/**
 * [V4.11.30] 沉浸对话模式运行态（跨 Fragment 共享，无持久化）。
 * - enabled: 用户手动开启，离开有效条件/手动关闭/进程退出即失效；
 * - framesSent: 本次会话已发送帧数（首帧允许进度 UI, 之后隐藏）。
 */
object ImmersiveMode {
    @Volatile var enabled: Boolean = false
    @Volatile var framesSent: Int = 0

    fun reset() {
        enabled = false
        framesSent = 0
    }

    /** 沉浸会话的第 2 帧起隐藏 APP 进度/擦除 UI */
    fun hideProgress(): Boolean = enabled && framesSent > 0
}
