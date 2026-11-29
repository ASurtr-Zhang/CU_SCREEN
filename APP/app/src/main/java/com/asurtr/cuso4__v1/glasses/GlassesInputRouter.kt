package com.asurtr.cuso4__v1.glasses

import com.rokid.cxr.session.CxrSession
import com.rokid.cxr.session.GlassesInfo
import com.rokid.cxr.session.IGlassesEventListener

/**
 * 眼镜输入事件路由（V2 §2.2 C12）。
 *
 * **只做两件事**：把 SDK 回调转成“主线程上的两个事件”，并记诊断计数。
 *  · `onAiWake()` → [onWake]（控制器负责 350 ms 单击/双击判定，见 [GlassesInputReducer]）；
 *  · `onAiInterruptChanged(true)` → [onInterrupt]（返回上一屏；false 忽略）。
 *
 * 长按不做：CXR-L 公开 API 没有按下/抬起/长按事件（V2 §1.2 / §6.1）。
 * 线程：SDK 回调线程不直接改 UI；控制器在 [onWake]/[onInterrupt] 里统一 post 回主线程。
 */
class GlassesInputRouter internal constructor(
    private val diag: GlassesDiag,
) : IGlassesEventListener {

    private var session: CxrSession? = null

    /**
     * 主线程事件出口。装配后由 `GlassesSessionController.init` 设置；默认空实现，
     * 保证构造路由对象本身没有任何副作用（P0 单测）。
     */
    @Volatile
    var onWake: () -> Unit = {}

    @Volatile
    var onInterrupt: (Boolean) -> Unit = {}

    @Volatile
    var aiWakeCount: Int = 0
        private set

    @Volatile
    var interruptCount: Int = 0
        private set

    fun attach(session: CxrSession) {
        this.session = session
        session.addGlassesEventListener(this)
        diag.log("INPUT", "glasses event listener registered")
    }

    fun detach() {
        val s = session
        session = null
        runCatching { s?.removeGlassesEventListener(this) }
        diag.log("INPUT", "glasses event listener removed")
    }

    override fun onGlassesAppResumed() {
        diag.log("INPUT", "onGlassesAppResumed")
    }

    override fun onGlassesAppPaused() {
        diag.log("INPUT", "onGlassesAppPaused")
    }

    override fun onWearingStatusChanged(wearing: Boolean) {
        diag.log("INPUT", "onWearingStatusChanged=$wearing")
    }

    override fun onDeviceInfoChanged(info: GlassesInfo) {
        // 只记电量/屏幕状态；不记任何标识/token
        diag.log(
            "INPUT",
            "onDeviceInfoChanged battery=${info.batteryPercent} charging=${info.isCharging} " +
                "screen=${info.screenOn} display=${info.displayWidth}x${info.displayHeight}"
        )
    }

    override fun onScreenOff() {
        diag.log("INPUT", "onScreenOff")
    }

    override fun onScreenOn() {
        diag.log("INPUT", "onScreenOn")
    }

    override fun onLauncherResumed() {
        diag.log("INPUT", "onLauncherResumed")
    }

    override fun onAiWake() {
        aiWakeCount += 1
        diag.log("INPUT", "onAiWake #$aiWakeCount")
        runCatching { onWake() }
            .onFailure { diag.log("INPUT", "onWake handler failed: ${it.javaClass.simpleName}") }
    }

    override fun onAiInterruptChanged(active: Boolean) {
        if (active) interruptCount += 1
        diag.log("INPUT", "onAiInterruptChanged=$active")
        runCatching { onInterrupt(active) }
            .onFailure { diag.log("INPUT", "onInterrupt handler failed: ${it.javaClass.simpleName}") }
    }
}
