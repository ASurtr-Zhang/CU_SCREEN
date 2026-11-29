package com.asurtr.cuso4__v1.ui.control

/**
 * **控制页控件的可用性**（REQ §15「控制页职责收敛」）。
 *
 * 控制页不提供设备选择/切换，只操作**当前生效设备**；未连接时所有设备命令一律禁用，
 * 并显示「未连接设备 + 去设备页」的引导（不就地弹设备列表）。
 *
 * 纯函数、无 Android 依赖 ⇒ JVM 单测可以直接断言"未连接时全部命令禁用"这条规则，
 * 不需要起 Activity/Fragment。界面只负责把结果逐项写到控件上。
 */
object ControlAvailability {

    /**
     * 一次渲染所需的全部可用性。
     *
     * [showConnectGuide] 与所有 `*Enabled` 互斥：未连接 ⇒ 引导可见、命令全关；
     * 已连接 ⇒ 引导隐藏、命令按状态开放（暂停/继续互斥，刷新期间刷新按钮禁用）。
     */
    data class State(
        val brightnessEnabled: Boolean,
        val backlightEnabled: Boolean,
        val rotationEnabled: Boolean,
        val pauseEnabled: Boolean,
        val resumeEnabled: Boolean,
        val getBatteryEnabled: Boolean,
        val refreshStatusEnabled: Boolean,
        val queryStatsEnabled: Boolean,
        val firmwareUpdateEnabled: Boolean,
        val showConnectGuide: Boolean,
    )

    fun resolve(
        connected: Boolean,
        paused: Boolean,
        refreshing: Boolean = false,
    ): State = State(
        brightnessEnabled = connected,
        backlightEnabled = connected,
        rotationEnabled = connected,
        pauseEnabled = connected && !paused,
        resumeEnabled = connected && paused,
        getBatteryEnabled = connected,
        refreshStatusEnabled = connected && !refreshing,
        queryStatsEnabled = connected,
        firmwareUpdateEnabled = connected,
        showConnectGuide = !connected,
    )
}
