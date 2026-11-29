package com.asurtr.cuso4__v1.glasses

/**
 * 常听的**保活档位**（附录 E 第 3 条：用户拒绝保活时降级为“仅前台可用”）。
 *
 * - [OFF]：隐私总开关关闭（音频流已停，不录音）。
 * - [BACKGROUND]：前台服务已在跑 ⇒ APP 退到后台/锁屏后仍常听。
 * - [FOREGROUND_ONLY]：系统不允许启动前台服务（或启动失败）⇒ 只有 APP 在前台时常听，
 *   屏上/APP 都要如实说明，**不假装后台可用**。
 */
enum class GlassesListenMode { OFF, BACKGROUND, FOREGROUND_ONLY }

/** 保活/权限现状（只读快照；不写任何系统设置）。 */
data class GlassesKeepAliveStatus(
    /** Android 13+ 的通知权限（拒绝时前台服务通知不显示，但服务仍可运行）。 */
    val notificationsGranted: Boolean = false,
    /** 电池优化豁免（[android.os.PowerManager.isIgnoringBatteryOptimizations]）。 */
    val batteryUnrestricted: Boolean = false,
    /** 前台服务是否在跑（[GlassesVoiceService.running] 的只读镜像）。 */
    val serviceRunning: Boolean = false,
)

/** 权限引导页要提示的**待办项**（顺序即优先级；空 = 都齐了）。 */
enum class GlassesKeepAliveStep {
    /** 通知权限：没有它，常驻通知不显示（部分 ROM 还会限制前台服务）。 */
    NOTIFICATION,

    /** 电池优化豁免：不豁免时 MIUI/ColorOS 等可能冻结或杀掉后台进程。 */
    BATTERY,

    /** 厂商额外设置（自启动/后台运行/锁屏清理）：只能引导用户手动开。 */
    OEM,
}

/**
 * 保活策略（纯逻辑，可 JVM 穷举单测）。
 *
 * 口径：
 *  1. **档位只由两件事决定**：常听开关 + 前台服务是否真的在跑；不看电池优化状态，
 *     因为“没豁免 ≠ 不能跑”，把它混进档位会让界面说谎；
 *  2. 未满足的引导项按 [GlassesKeepAliveStep] 顺序给出，界面逐条提供入口；
 *  3. 通知权限/电池优化由系统 API 实读，绝不猜测或缓存过期值。
 */
object GlassesKeepAlivePolicy {

    fun listenMode(listenEnabled: Boolean, serviceRunning: Boolean): GlassesListenMode = when {
        !listenEnabled -> GlassesListenMode.OFF
        serviceRunning -> GlassesListenMode.BACKGROUND
        else -> GlassesListenMode.FOREGROUND_ONLY
    }

    /** 是否降级（常听开着但后台保不住）。 */
    fun degraded(listenEnabled: Boolean, serviceRunning: Boolean): Boolean =
        listenEnabled && !serviceRunning

    /**
     * 还缺哪些引导项。
     *
     * @param oemReminderAcknowledged 用户是否已在设置页确认过“厂商额外设置”
     */
    fun steps(
        status: GlassesKeepAliveStatus,
        oemReminderAcknowledged: Boolean,
    ): List<GlassesKeepAliveStep> = buildList {
        if (!status.notificationsGranted) add(GlassesKeepAliveStep.NOTIFICATION)
        if (!status.batteryUnrestricted) add(GlassesKeepAliveStep.BATTERY)
        if (!oemReminderAcknowledged) add(GlassesKeepAliveStep.OEM)
    }

    /** 首次进入常听前是否值得弹一次引导（缺任一硬性条件）。 */
    fun needsGuide(status: GlassesKeepAliveStatus): Boolean =
        !status.notificationsGranted || !status.batteryUnrestricted
}
