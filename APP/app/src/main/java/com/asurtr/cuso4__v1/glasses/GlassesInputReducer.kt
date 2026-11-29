package com.asurtr.cuso4__v1.glasses

/** AI 键手势（P2 只有两种可做的手势；长按无公开事件，不做）。 */
enum class GlassesGesture { SINGLE, DOUBLE }

/** [GlassesInputReducer] 的一次判定结果。 */
sealed interface GlassesWakeStep {

    /** 没有待判定的按键（或计时器迟到且已无待定）。 */
    data object Idle : GlassesWakeStep

    /** 第一次按键已记录，需要控制器在 [delayMs] 后再问一次（到点签发单击）。 */
    data class Wait(val delayMs: Long) : GlassesWakeStep

    /**
     * 签发手势。
     *
     * [nextDelayMs] 非空 = 同时还有一个“新的第一次按键”在等待（主线程被阻塞导致计时器
     * 错过了窗口时会出现）；控制器应继续调度下一次计时，避免吞掉这次按键。
     */
    data class Emit(
        val gesture: GlassesGesture,
        val nextDelayMs: Long? = null,
    ) : GlassesWakeStep
}

/**
 * 单击/双击判定（V2 §6.2 / P2 要求：**350 ms 判定窗口，双击必须吞掉单击**）。
 *
 * 纯逻辑、无 Android/Handler 依赖，计时由控制器注入：
 *  · 第一次 [onWake] ⇒ [GlassesWakeStep.Wait]（控制器 `postDelayed` 350 ms）；
 *  · 窗口内第二次 [onWake] ⇒ [GlassesWakeStep.Emit]`(DOUBLE)`，控制器取消计时器
 *    ⇒ **绝不会再补发单击**；
 *  · 计时器到点 [onTimer] ⇒ `Emit(SINGLE)`。
 *
 * 边界口径：间隔 **< 350 ms** 算双击；**= 350 ms** 算单击（与“350 ms 判定窗口”
 * 的常见实现一致，测试固定 349/350/351 三点）。
 *
 * 线程：只在主线程调用（控制器在 SDK 回调里先 post 回主线程）。
 */
class GlassesInputReducer(
    val windowMs: Long = DEFAULT_WINDOW_MS,
) {

    init {
        require(windowMs > 0L) { "windowMs 必须 > 0" }
    }

    /** 第一次按键的墙钟时间；null = 当前没有待判定按键。 */
    private var firstWakeAtMs: Long? = null

    /** 第一次 [onWake]：返回 Wait；窗口内第二次：返回 Double 并清空待定。 */
    fun onWake(nowMs: Long): GlassesWakeStep {
        val first = firstWakeAtMs
        if (first == null) {
            firstWakeAtMs = nowMs
            return GlassesWakeStep.Wait(windowMs)
        }
        val elapsed = nowMs - first
        if (elapsed < windowMs) {
            // ★ 双击吞掉单击：清空待定，控制器取消计时器，之后不会再发 SINGLE
            firstWakeAtMs = null
            return GlassesWakeStep.Emit(GlassesGesture.DOUBLE)
        }
        // 计时器没来得及跑（主线程长阻塞）：旧的按单击处理，本次作为新的第一次
        firstWakeAtMs = nowMs
        return GlassesWakeStep.Emit(GlassesGesture.SINGLE, nextDelayMs = windowMs)
    }

    /** 计时器到点：窗口已过 ⇒ Single；还没到（时钟抖动/提前）⇒ 继续等剩余时间。 */
    fun onTimer(nowMs: Long): GlassesWakeStep {
        val first = firstWakeAtMs ?: return GlassesWakeStep.Idle
        val elapsed = nowMs - first
        return if (elapsed >= windowMs) {
            firstWakeAtMs = null
            GlassesWakeStep.Emit(GlassesGesture.SINGLE)
        } else {
            GlassesWakeStep.Wait(windowMs - elapsed)
        }
    }

    /** 当前是否有待判定按键（诊断/测试用）。 */
    fun hasPending(): Boolean = firstWakeAtMs != null

    /** 清空待定（Paused/Closed/打断时不能把上一段会话的单击带到下一屏）。 */
    fun reset() {
        firstWakeAtMs = null
    }

    companion object {
        /** 双击判定窗口（P2 明确要求 350 ms）。 */
        const val DEFAULT_WINDOW_MS = 350L
    }
}
