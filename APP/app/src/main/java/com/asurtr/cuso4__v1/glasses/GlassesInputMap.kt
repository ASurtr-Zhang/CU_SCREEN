package com.asurtr.cuso4__v1.glasses

/**
 * 屏 + 手势 → [GlassesIntent] 的**唯一映射表**（P2 交付口径）。
 *
 * 导航链（单击主操作）：
 * ```
 * 状态 --单击--> 全览 --单击--> 切换 --单击--> 拍照
 * 状态 <--打断-- 全览 <--打断-- 切换 <--打断-- 拍照
 * ```
 * 双击是**次操作**，按屏给动作：
 * ```
 * 状态：暂停/继续    全览：翻页     切换：切换当前设备    拍照：单张/多张
 * ```
 * 因此“双击吞掉单击”不会让双击同时触发导航（例如状态屏双击不会被当成一次进全览）。
 *
 * 无设备屏：单击重试（只重渲染，不发起连接）；双击仍进全览（只读列表）。
 * 提示屏：单击/双击都关闭（提示屏是临时覆盖层，不参与屏栈推进）。
 * 熄屏屏：任何手势都只做“亮屏”（熄屏时用户看不到画面，不该要求盲按特定手势）。
 *
 * 长按：CXR-L 公开 API 没有按下/抬起事件（V2 §1.2 / §6.1），**不做**。
 */
object GlassesInputMap {

    fun intentOf(screen: GlassesScreen, gesture: GlassesGesture): GlassesIntent =
        when (screen) {
            GlassesScreen.Status -> when (gesture) {
                GlassesGesture.SINGLE -> GlassesIntent.ShowDevices
                GlassesGesture.DOUBLE -> GlassesIntent.TogglePause
            }

            is GlassesScreen.Devices -> when (gesture) {
                GlassesGesture.SINGLE -> GlassesIntent.ShowSwitch
                GlassesGesture.DOUBLE -> GlassesIntent.NextPage
            }

            is GlassesScreen.Switch -> when (gesture) {
                GlassesGesture.SINGLE -> GlassesIntent.ShowCamera
                GlassesGesture.DOUBLE -> GlassesIntent.SwitchDevice
            }

            GlassesScreen.Camera -> when (gesture) {
                GlassesGesture.SINGLE -> GlassesIntent.Capture
                GlassesGesture.DOUBLE -> GlassesIntent.ToggleMode
            }

            is GlassesScreen.Notice -> GlassesIntent.DismissNotice

            GlassesScreen.NoDevice -> when (gesture) {
                GlassesGesture.SINGLE -> GlassesIntent.Retry
                GlassesGesture.DOUBLE -> GlassesIntent.ShowDevices
            }

            GlassesScreen.Sleep -> GlassesIntent.WakeFromSleep
        }
}
