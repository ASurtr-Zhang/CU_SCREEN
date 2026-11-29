package com.asurtr.cuso4__v1.glasses

/**
 * 眼镜的 7 屏（V2 §5.3–§5.8 + 附录 F 第 7 屏）。
 *
 * 屏幕**不是**会话状态：会话五态（[GlassesPhase]）决定有没有画面通道；
 * 只要 `Started`，屏上永远显示这 7 屏之一。选屏规则见 [GlassesScreenSelector]。
 *
 * P1 里 `Devices` 的页码、`Switch` 的高亮都由 P2 的输入驱动；P1 通过
 * `GlassesSessionController.showScreen(...)` / debug extra 直接指定，便于逐屏验收。
 */
sealed interface GlassesScreen {

    /** 稳定 id（诊断/发屏日志/debug extra 用；不是用户文案）。 */
    val id: String

    /** 屏 1：单设备状态（自动屏）。 */
    data object Status : GlassesScreen {
        override val id: String get() = "status"
    }

    /** 屏 2：全览列表（只读，最多 4 台/页，每台 2 行）。 */
    data class Devices(val page: Int = 0) : GlassesScreen {
        override val id: String get() = "devices"

        /** 页码归一化（debug/输入只给非负值；越界由目录再钳一次）。 */
        fun normalizedPage(): Int = page.coerceAtLeast(0)
    }

    /** 屏 3：切换设备（高亮一台；P1 只显示，不执行切换）。 */
    data class Switch(val highlight: Int = 0) : GlassesScreen {
        override val id: String get() = "switch"

        fun normalizedHighlight(): Int = highlight.coerceAtLeast(0)
    }

    /** 屏 4：拍照（模式/张数/生成/发送；真正拍照由 P2 输入触发）。 */
    data object Camera : GlassesScreen {
        override val id: String get() = "camera"
    }

    /** 屏 5：提示（低电量/错误/已生成可分发…，正文由 [GlassesNotice] 提供）。 */
    data class Notice(val text: GlassesText) : GlassesScreen {
        override val id: String get() = "notice"
    }

    /** 屏 6：未连接（CUSO4 设备未连接；引导去 APP 设备页）。 */
    data object NoDevice : GlassesScreen {
        override val id: String get() = "no_device"
    }

    /**
     * 屏 7：熄屏页（附录 F 最终定稿）。
     *
     * **纯黑 + 亮度最低**：13 个节点文本全部清空（根节点本来就是黑底），
     * 不退出会话、KWS 常听；熄屏期间 1 Hz 刷新暂停。
     * 它只是“当前显示的屏”，进入/退出由 [SleepMachine] 决定（见 `GlassesSleep.kt`）。
     */
    data object Sleep : GlassesScreen {
        override val id: String get() = "sleep"
    }

    companion object {
        /**
         * debug extra / API 字符串 → 屏幕；`auto` 返回 null（交给自动选择）。
         * 未识别的值同样返回 null（不崩、不猜）。
         */
        fun fromId(raw: String?, notice: GlassesText = GlassesText(0)): GlassesScreen? =
            when (raw?.trim()?.lowercase()) {
                "status" -> Status
                "devices" -> Devices(0)
                "switch" -> Switch(0)
                "camera" -> Camera
                "notice" -> Notice(notice)
                "nodevice", "no_device" -> NoDevice
                "sleep" -> Sleep
                else -> null
            }
    }
}
