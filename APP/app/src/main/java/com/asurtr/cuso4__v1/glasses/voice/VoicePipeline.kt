package com.asurtr.cuso4__v1.glasses.voice

/**
 * 常听管线的两种工作态（P5b）。
 *
 * ```
 * IDLE ──会话 Started + 常听开──► LISTENING ──KWS 命中"紫铜紫铜"──► COMMAND
 *   ▲                                ▲                                  │
 *   └──会话结束/常听关────────────────┴──断句完成 / 10 s 无语音 ◄────────┘
 * ```
 *
 * - LISTENING：每帧都喂 [KwsDetector]；同时维护 1 s 预录环（唤醒前的音频）。
 * - COMMAND：不再喂 KWS，累积整句；[VoiceVad] 断句后交给 [AsrEngine]。
 */
enum class VoicePipelineState { IDLE, LISTENING, COMMAND }

/** 管线事件（纯数据；`CommandReady` 的样本只在内存里流转，不落盘、不进日志）。 */
sealed interface VoiceEvent {

    /** KWS 命中：亮屏（若是熄屏页）+ 进入命令态。 */
    data object Wake : VoiceEvent

    /** 命令态检测到人声开始（诊断用）。 */
    data object SpeechStarted : VoiceEvent

    /** 断句完成，[samples] 交给 ASR（16k mono float）。 */
    data class CommandReady(val samples: FloatArray, val reason: VadEndReason) : VoiceEvent

    /** 命令态 10 s 没有语音 ⇒ 回 KWS 待命。 */
    data object CommandTimeout : VoiceEvent

    /** 有声但太短/纯噪声 ⇒ 丢弃（不跑 ASR、回 KWS 待命）。 */
    data object NoiseDiscarded : VoiceEvent
}

/** 一帧的处置计划：是否喂 KWS + 本帧产生的管线事件。 */
data class VoiceFramePlan(
    val feedKws: Boolean = false,
    val events: List<VoiceEvent> = emptyList(),
)

/**
 * 常听管线的**纯状态机**（无 Android / 无 native，JVM 可穷举单测）。
 *
 * 口径（`_audit/DESIGN_眼镜集成_V2.md` 附录 E / F）：
 *  1. 会话 Started ⇒ 每 100 ms 一帧进 [onAudioFrame]；LISTENING 态全部喂 KWS；
 *  2. KWS 命中 ⇒ [onKwsHit] 进入 COMMAND，把**唤醒前的 1 s 预录**接进命令缓冲，
 *     避免命令第一个字被切掉（ASR 看到的是“紫铜紫铜 + 命令”，唤醒词由 P5c 的 NLU 忽略）；
 *  3. COMMAND 态用 [VoiceVad] 断句：尾静音 600 ms ⇒ [VoiceEvent.CommandReady]；
 *     有声不足 300 ms ⇒ [VoiceEvent.NoiseDiscarded]；两条路都**立即回 LISTENING**，
 *     这样 ASR 解码期间到来的音频不会丢给静音（它们照常喂 KWS）；
 *  4. 命令态 **10 s 无语音** ⇒ [VoiceEvent.CommandTimeout] 回 KWS 待命；
 *  5. [onAudioFrame] 之外的时间推进（例如流一时没有数据）由 [onTick] 补一次超时判定。
 *
 * 线程：本类不做同步，调用方保证串行（生产 = 语音单线程执行器）。
 */
class VoicePipeline(
    private val preRollMs: Long = DEFAULT_PRE_ROLL_MS,
    private val commandTimeoutMs: Long = DEFAULT_COMMAND_TIMEOUT_MS,
    private val frameMs: Long = VoiceVad.DEFAULT_FRAME_MS,
    private val vad: VoiceVad = VoiceVad(),
) {

    @Volatile
    var state: VoicePipelineState = VoicePipelineState.IDLE
        private set

    /** 唤醒前的预录环（最多 [preRollMs]）；命中时整段接进命令缓冲。 */
    private val preRoll = ArrayDeque<FloatArray>()

    private var commandFrames = ArrayList<FloatArray>()

    private var commandStartMs = 0L
    private var lastSpeechMs = 0L

    /** 诊断：累计进入命令态的次数。 */
    var commandEntries: Int = 0
        private set

    /** 诊断：累计超时次数。 */
    var timeouts: Int = 0
        private set

    private val preRollFrames: Int = (preRollMs / frameMs).toInt().coerceAtLeast(1)

    fun onSessionStart() {
        resetAll()
        state = VoicePipelineState.LISTENING
    }

    fun onSessionStop() {
        resetAll()
        state = VoicePipelineState.IDLE
    }

    /**
     * 一帧音频（16k 下 100 ms）。
     *
     * LISTENING：`feedKws = true`；COMMAND：`feedKws = false`，本帧进命令缓冲。
     */
    fun onAudioFrame(frame: FloatArray, nowMs: Long): VoiceFramePlan {
        if (frame.isEmpty()) return VoiceFramePlan()
        when (state) {
            VoicePipelineState.IDLE -> return VoiceFramePlan()

            VoicePipelineState.LISTENING -> {
                preRoll.addLast(frame)
                while (preRoll.size > preRollFrames) preRoll.removeFirst()
                return VoiceFramePlan(feedKws = true)
            }

            VoicePipelineState.COMMAND -> {
                val events = ArrayList<VoiceEvent>(2)
                commandFrames.add(frame)
                val signal = vad.accept(frame, frameMs)
                when (signal.signal) {
                    VadSignal.SPEECH_STARTED -> {
                        lastSpeechMs = nowMs
                        events += VoiceEvent.SpeechStarted
                    }

                    VadSignal.SPEECH_ENDED -> {
                        lastSpeechMs = nowMs
                        events += endCommand(signal.reason ?: VadEndReason.SILENCE)
                        return VoiceFramePlan(feedKws = false, events = events)
                    }

                    VadSignal.NONE -> if (signal.speech) lastSpeechMs = nowMs
                }
                if (isCommandTimedOut(nowMs)) {
                    events += timeout()
                    return VoiceFramePlan(feedKws = false, events = events)
                }
                return VoiceFramePlan(feedKws = false, events = events)
            }
        }
    }

    /**
     * KWS 命中（"紫铜紫铜"）：LISTENING ⇒ COMMAND。
     *
     * @return `[VoiceEvent.Wake]`；重复命中/非待命态返回空。
     */
    fun onKwsHit(nowMs: Long): List<VoiceEvent> {
        if (state != VoicePipelineState.LISTENING) return emptyList()
        state = VoicePipelineState.COMMAND
        commandEntries += 1
        vad.reset()
        commandFrames = ArrayList(preRoll.size)
        // 预录环里已经包含“最近一帧”（命中语通常落在它里面），不再单独补，避免重复一段音频
        for (frame in preRoll) commandFrames.add(frame)
        preRoll.clear()
        commandStartMs = nowMs
        lastSpeechMs = nowMs
        return listOf(VoiceEvent.Wake)
    }

    /** 命令态 10 s 无语音的兜底检查（音频流暂未到达时也能收敛）。 */
    fun onTick(nowMs: Long): List<VoiceEvent> {
        if (state != VoicePipelineState.COMMAND) return emptyList()
        if (!isCommandTimedOut(nowMs)) return emptyList()
        return listOf(timeout())
    }

    /** ASR 完成（诊断/计数用；状态在断句时已回 LISTENING）。 */
    fun onAsrDone(nowMs: Long) {
        if (state == VoicePipelineState.COMMAND) {
            // 理论上到不了：断句/超时都会回 LISTENING。真到了就按超时处理。
            endCommand(VadEndReason.SILENCE)
        }
        vad.reset()
        commandStartMs = nowMs
    }

    private fun isCommandTimedOut(nowMs: Long): Boolean {
        // “10 s 无语音”：从进入命令态或最后一次有声算起；正在说话时不计时。
        if (vad.speaking) return false
        val anchor = if (lastSpeechMs > commandStartMs) lastSpeechMs else commandStartMs
        return nowMs - anchor >= commandTimeoutMs
    }

    private fun timeout(): VoiceEvent {
        timeouts += 1
        commandFrames.clear()
        vad.reset()
        state = VoicePipelineState.LISTENING
        return VoiceEvent.CommandTimeout
    }

    private fun endCommand(reason: VadEndReason): VoiceEvent {
        val speechMs = vad.speechMs
        val samples = concat(commandFrames)
        commandFrames.clear()
        vad.reset()
        state = VoicePipelineState.LISTENING
        return if (speechMs >= vad.minSpeechMs && samples.isNotEmpty()) {
            VoiceEvent.CommandReady(samples, reason)
        } else {
            VoiceEvent.NoiseDiscarded
        }
    }

    private fun concat(frames: List<FloatArray>): FloatArray {
        val total = frames.sumOf { it.size }
        if (total == 0) return FloatArray(0)
        val out = FloatArray(total)
        var offset = 0
        for (frame in frames) {
            frame.copyInto(out, offset)
            offset += frame.size
        }
        return out
    }

    private fun resetAll() {
        preRoll.clear()
        commandFrames = ArrayList()
        vad.reset()
        commandStartMs = 0L
        lastSpeechMs = 0L
    }

    /** 仅供诊断/单测：命令缓冲当前样本数。 */
    val bufferedSamples: Int get() = commandFrames.sumOf { it.size }

    companion object {
        /** 唤醒前保留 1 s 音频（10 帧）。 */
        const val DEFAULT_PRE_ROLL_MS = 1_000L

        /** 命令态 10 s 无语音回 KWS（用户拍板：如 10 s 无语音）。 */
        const val DEFAULT_COMMAND_TIMEOUT_MS = 10_000L
    }
}
