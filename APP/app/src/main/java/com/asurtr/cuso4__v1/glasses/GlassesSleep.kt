package com.asurtr.cuso4__v1.glasses

/**
 * 熄屏页（第 7 屏）的**纯状态机**（附录 F 最终定稿）。
 *
 * ```
 * AWAKE ──10 s 无用户相关事件(自动熄屏开)──► ASLEEP
 *   ▲                                          │
 *   │◄──唤醒(KWS/按键/语音命令) / 关自动熄屏─────┘
 *   │
 *   └──ASLEEP ──关键通知到达──► NOTICE_INTERRUPT ──10 s 到期或用户关闭──►
 *                                （亮屏显示提示）        自动熄屏开 ⇒ ASLEEP
 *                                                       自动熄屏关 ⇒ AWAKE
 * ```
 *
 * 与 ``GlassesPhase``（会话五态）**平行**：它只回答“眼镜上现在该是黑屏还是内容屏”，
 * 不参与会话生命周期；熄屏不退出会话，音频流/KWS 照常。
 *
 * 纯逻辑：计时/副作用判定都可 JVM 穷举；控制器只负责执行 [SleepEffect]。
 */
enum class SleepPhase {
    /** 正常内容屏（可显示任一 [GlassesScreen]）。 */
    AWAKE,

    /** 熄屏页（纯黑 + 亮度最低）；1 Hz 刷新暂停。 */
    ASLEEP,

    /** 熄屏被关键通知打断：亮屏显示提示，10 s 后按开关决定回哪里。 */
    NOTICE_INTERRUPT,
}

/** 熄屏状态机的输入事件。 */
sealed interface SleepEvent {

    /** 用户相关事件（手势/语音唤醒/命令/通知），重置空闲计时。 */
    data object Activity : SleepEvent

    /** 1 Hz 推进（只在 AWAKE 有意义：其它两态由窄定时器驱动）。 */
    data object Tick : SleepEvent

    /** 主动熄屏（手机按钮 / P5c 的 SLEEP 意图 / debug）。 */
    data object Enter : SleepEvent

    /** 唤醒（KWS 命中 / 眼镜按键）。 */
    data object Wake : SleepEvent

    /** 关键通知到达（熄屏中 ⇒ 打断亮屏）。 */
    data object NoticeShown : SleepEvent

    /** 提示页 10 s 到期。 */
    data object NoticeExpired : SleepEvent

    /** 用户主动关掉提示页。 */
    data object NoticeDismissed : SleepEvent

    /** 会话结束/释放：回到 AWAKE、清掉返回屏（不执行熄屏副作用）。 */
    data object SessionReset : SleepEvent
}

/** 控制器要执行的副作用。 */
enum class SleepEffect {
    /** 切到熄屏页：`manualScreen = Sleep`、停 1 Hz、亮度降到最低。 */
    ENTER_SLEEP,

    /** 回到熄屏前页面：恢复 `manualScreen`、起 1 Hz、恢复亮度。 */
    EXIT_SLEEP,

    /** 提示打断：亮屏显示提示（恢复亮度、起 1 Hz），但**记住**熄屏前页面。 */
    NOTICE_INTERRUPT,
}

/** 熄屏状态快照。[returnScreen] = null 表示熄屏前是“自动屏”（状态屏/未连接屏）。 */
data class SleepState(
    val phase: SleepPhase = SleepPhase.AWAKE,
    val returnScreen: GlassesScreen? = null,
    val lastActivityMs: Long = 0L,
    /** 提示打断的截止时刻（仅 [SleepPhase.NOTICE_INTERRUPT] 有意义）。 */
    val noticeUntilMs: Long = 0L,
) {
    val asleep: Boolean get() = phase == SleepPhase.ASLEEP
    val noticeInterrupt: Boolean get() = phase == SleepPhase.NOTICE_INTERRUPT
}

data class SleepTransition(
    val state: SleepState,
    val effects: List<SleepEffect> = emptyList(),
)

object SleepMachine {

    /** 10 s 无“用户相关事件” ⇒ 自动熄屏（用户拍板）。 */
    const val IDLE_TO_SLEEP_MS = 10_000L

    /** 通知打断后显示 10 s 再关闭（用户拍板）。 */
    const val NOTICE_DISPLAY_MS = 10_000L

    /**
     * @param autoSleep 自动熄屏开关（默认开；手机端可关）
     * @param currentScreen 事件发生时的屏（进入熄屏时记为“熄屏前页面”）
     */
    fun reduce(
        state: SleepState,
        event: SleepEvent,
        nowMs: Long,
        autoSleep: Boolean,
        currentScreen: GlassesScreen? = state.returnScreen,
    ): SleepTransition = when (event) {

        SleepEvent.Activity -> SleepTransition(
            state.copy(lastActivityMs = nowMs),
        )

        SleepEvent.Tick -> when (state.phase) {
            // 提示打断：到 10 s 由这里收敛回熄屏/亮屏（1 Hz 恢复后每个 tick 都判定一次）
            SleepPhase.NOTICE_INTERRUPT ->
                if (nowMs >= state.noticeUntilMs) finishNotice(state, nowMs, autoSleep)
                else SleepTransition(state)

            SleepPhase.ASLEEP -> SleepTransition(state)
            SleepPhase.AWAKE -> when {
                !autoSleep -> SleepTransition(state.copy(lastActivityMs = nowMs))
                nowMs - state.lastActivityMs >= IDLE_TO_SLEEP_MS -> enterSleep(state, currentScreen, nowMs)
                else -> SleepTransition(state)
            }
        }

        SleepEvent.Enter -> when (state.phase) {
            SleepPhase.AWAKE -> enterSleep(state, currentScreen, nowMs)
            // 熄屏中再要求熄屏、或提示打断中主动熄屏：直接回熄屏页
            SleepPhase.ASLEEP -> SleepTransition(state)
            SleepPhase.NOTICE_INTERRUPT -> enterSleep(state, state.returnScreen, nowMs)
        }

        SleepEvent.Wake -> when (state.phase) {
            SleepPhase.AWAKE -> SleepTransition(state.copy(lastActivityMs = nowMs))
            SleepPhase.ASLEEP,
            SleepPhase.NOTICE_INTERRUPT -> SleepTransition(
                state.copy(
                    phase = SleepPhase.AWAKE,
                    returnScreen = null,
                    noticeUntilMs = 0L,
                    lastActivityMs = nowMs,
                ),
                listOf(SleepEffect.EXIT_SLEEP),
            )
        }

        SleepEvent.NoticeShown -> when (state.phase) {
            // 亮屏时通知就是普通提示：不影响熄屏计时口径
            SleepPhase.AWAKE -> SleepTransition(state.copy(lastActivityMs = nowMs))
            SleepPhase.ASLEEP,
            SleepPhase.NOTICE_INTERRUPT -> SleepTransition(
                state.copy(
                    phase = SleepPhase.NOTICE_INTERRUPT,
                    noticeUntilMs = nowMs + NOTICE_DISPLAY_MS,
                    lastActivityMs = nowMs,
                ),
                listOf(SleepEffect.NOTICE_INTERRUPT),
            )
        }

        SleepEvent.NoticeExpired -> finishNotice(state, nowMs, autoSleep)

        SleepEvent.NoticeDismissed -> finishNotice(state, nowMs, autoSleep)

        SleepEvent.SessionReset -> SleepTransition(
            SleepState(phase = SleepPhase.AWAKE, lastActivityMs = nowMs),
            if (state.phase == SleepPhase.AWAKE) emptyList() else listOf(SleepEffect.EXIT_SLEEP),
        )
    }

    private fun finishNotice(state: SleepState, nowMs: Long, autoSleep: Boolean): SleepTransition {
        if (state.phase != SleepPhase.NOTICE_INTERRUPT) return SleepTransition(state)
        // 关掉自动熄屏 ⇒ 停在亮屏（提示页自己关闭），否则回熄屏页
        return if (autoSleep) {
            enterSleep(state, state.returnScreen, nowMs)
        } else {
            SleepTransition(
                state.copy(
                    phase = SleepPhase.AWAKE,
                    returnScreen = null,
                    noticeUntilMs = 0L,
                    lastActivityMs = nowMs,
                ),
                listOf(SleepEffect.EXIT_SLEEP),
            )
        }
    }

    private fun enterSleep(
        state: SleepState,
        currentScreen: GlassesScreen?,
        nowMs: Long,
    ): SleepTransition = SleepTransition(
        state.copy(
            phase = SleepPhase.ASLEEP,
            // 从提示打断回熄屏时沿用原“熄屏前页面”，不要把它覆盖成提示屏
            returnScreen = if (state.phase == SleepPhase.NOTICE_INTERRUPT) {
                state.returnScreen
            } else {
                currentScreen
            },
            noticeUntilMs = 0L,
            lastActivityMs = nowMs,
        ),
        listOf(SleepEffect.ENTER_SLEEP),
    )
}
