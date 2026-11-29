package com.asurtr.cuso4__v1.glasses

/**
 * 一次 AI 键手势（单击/双击）在**当前屏**上的语义（P2 §6.2）。
 *
 * 手势判定（350 ms 窗口）在 [GlassesInputReducer]；屏 → 动作的映射在 [GlassesInputMap]。
 * 两者都是纯逻辑，控制器只负责执行。**打断/返回**不走这里（由 [GlassesIntent.Back] 之外的
 * 事件直接处理），因为它是三键语义里的独立一键，不是单击/双击。
 */
sealed interface GlassesIntent {

    /** 状态屏 → 全览（P2 的导航链起点头）。 */
    data object ShowDevices : GlassesIntent

    /** 全览 → 切换（导航链；翻页是双击的次操作）。 */
    data object ShowSwitch : GlassesIntent

    /** 切换 → 拍照模式（导航链末端）。 */
    data object ShowCamera : GlassesIntent

    /** 全览翻页（循环）。 */
    data object NextPage : GlassesIntent

    /** 拍照屏：拍一张（受 [GlassesPhotoPolicy] 门控）。 */
    data object Capture : GlassesIntent

    /** 状态屏：暂停/继续（经既有 BLE 命令通道）。 */
    data object TogglePause : GlassesIntent

    /** 切换屏：切到高亮设备（受 `allowGlassesSwitch` 开关约束）。 */
    data object SwitchDevice : GlassesIntent

    /** 拍照屏：单张 ↔ 多张。 */
    data object ToggleMode : GlassesIntent

    /** 未连接屏：重算/重渲染（不发起连接）。 */
    data object Retry : GlassesIntent

    /** 提示屏：关闭。 */
    data object DismissNotice : GlassesIntent

    /** 熄屏页：任意手势先亮屏（回熄屏前页面）；熄屏时不做导航。 */
    data object WakeFromSleep : GlassesIntent

    /** 返回上一屏（打断键用；保留在 sealed 里便于统一的日志/测试）。 */
    data object Back : GlassesIntent
}
