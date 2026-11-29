package com.asurtr.cuso4__v1.glasses.voice

import kotlin.math.sqrt

/** VAD 一帧的结论。 */
enum class VadSignal {
    /** 无变化。 */
    NONE,

    /** 由静音进入语音（本句第一帧有声）。 */
    SPEECH_STARTED,

    /** 本句结束（尾静音够长或达到最长句长），[VadFrame.reason] 说明原因。 */
    SPEECH_ENDED,
}

enum class VadEndReason {
    /** 尾部静音达到 [VoiceVad.trailingSilenceMs]。 */
    SILENCE,

    /** 连续有声达到 [VoiceVad.maxUtteranceMs]（强制断开，避免无限累积）。 */
    MAX_DURATION,
}

/** 一帧 VAD 输出；[speech] = 本帧是否算“有声”（用于命令态超时重置）。 */
data class VadFrame(
    val signal: VadSignal = VadSignal.NONE,
    val speech: Boolean = false,
    val reason: VadEndReason? = null,
)

/**
 * 能量门限 VAD（P5b 的“静音断句”）。
 *
 * 为什么不用 Silero：P5a 已定稿“VAD 模型未打包、P5b 评估”；本轮先用**无需模型**的能量门限
 * （每帧 100 ms，去直流后算 RMS），零额外体积/零 native 依赖，且行为可被单测穷举。
 * 真机噪声下门限可能需调（见 `_audit/VOICE_P5B_集成记录.md` 的遗留项），阈值集中在构造参数里。
 *
 * 状态：静音 → 有声（[VadSignal.SPEECH_STARTED]）→ 尾静音够长（[VadSignal.SPEECH_ENDED]）。
 * 判据都是**时长**而不是单帧，避免一次敲击/爆音被当成一句话。
 */
class VoiceVad(
    private val rmsThreshold: Float = DEFAULT_RMS_THRESHOLD,
    val minSpeechMs: Long = DEFAULT_MIN_SPEECH_MS,
    val trailingSilenceMs: Long = DEFAULT_TRAILING_SILENCE_MS,
    val maxUtteranceMs: Long = DEFAULT_MAX_UTTERANCE_MS,
) {

    private var speechAccMs = 0L
    private var silenceAccMs = 0L
    private var started = false
    private var ended = false

    /** 本句累计有声时长（ms）。 */
    val speechMs: Long get() = speechAccMs

    /** 本句有声时长是否达到 [minSpeechMs]（否则当噪声丢弃）。 */
    val longEnough: Boolean get() = speechAccMs >= minSpeechMs

    /** 本句是否还在进行（开始且未结束）。 */
    val speaking: Boolean get() = started && !ended

    fun reset() {
        speechAccMs = 0L
        silenceAccMs = 0L
        started = false
        ended = false
    }

    /**
     * 喂一帧（16k 下 [frameMs] 应为 100）。
     *
     * 句子结束后**不会自动 reset**：调用方拿到 `samples` 时显式 [reset]，
     * 这样“结束帧”与“下一句首帧”之间不会丢判定。
     */
    fun accept(frame: FloatArray, frameMs: Long = DEFAULT_FRAME_MS): VadFrame {
        if (frame.isEmpty()) return VadFrame()
        // 上一句已结束、调用方还没 reset：本帧不再参与任何判定（不重复报结束、不悄悄开新句）
        if (ended) return VadFrame()
        val voiced = rms(frame) >= rmsThreshold

        if (voiced) {
            speechAccMs += frameMs
            silenceAccMs = 0L
            if (!started) {
                started = true
                if (speechAccMs >= maxUtteranceMs) {
                    ended = true
                    return VadFrame(VadSignal.SPEECH_ENDED, speech = true, reason = VadEndReason.MAX_DURATION)
                }
                return VadFrame(VadSignal.SPEECH_STARTED, speech = true)
            }
            if (speechAccMs >= maxUtteranceMs) {
                ended = true
                return VadFrame(VadSignal.SPEECH_ENDED, speech = true, reason = VadEndReason.MAX_DURATION)
            }
            return VadFrame(speech = true)
        }

        silenceAccMs += frameMs
        if (!started) return VadFrame(speech = false)
        if (silenceAccMs >= trailingSilenceMs) {
            ended = true
            return VadFrame(VadSignal.SPEECH_ENDED, speech = true, reason = VadEndReason.SILENCE)
        }
        return VadFrame(speech = true)
    }

    companion object {
        /** 100 ms 帧（16k）。 */
        const val DEFAULT_FRAME_MS = 100L

        /**
         * RMS 门限（≈ -38 dBFS）。定得很低是**故意的**：
         * 眼镜麦在安静房间的底噪远低于此，宁可多攒一点静音也不要把轻声命令切掉；
         * 误触发由 KWS（“紫铜紫铜”）先挡一层，命令态还有 [DEFAULT_MIN_SPEECH_MS] 兜底。
         */
        const val DEFAULT_RMS_THRESHOLD = 0.012f

        /** 一句话至少要有 300 ms 有声，否则判为噪声丢弃（不跑 ASR）。 */
        const val DEFAULT_MIN_SPEECH_MS = 300L

        /** 尾静音 600 ms ⇒ 句子结束（真机可调）。 */
        const val DEFAULT_TRAILING_SILENCE_MS = 600L

        /** 单句上限 15 s：超了强制结束，避免内存/延迟无界。 */
        const val DEFAULT_MAX_UTTERANCE_MS = 15_000L

        /** 去直流后的 RMS。 */
        fun rms(frame: FloatArray): Float {
            if (frame.isEmpty()) return 0f
            var sum = 0.0
            for (v in frame) sum += v
            val mean = sum / frame.size
            var acc = 0.0
            for (v in frame) {
                val d = v - mean
                acc += d * d
            }
            return sqrt(acc / frame.size).toFloat()
        }
    }
}
