package com.asurtr.cuso4__v1.glasses

/** 语音管线状态（E2 后由 ext 进程上报；host 仅显示）。 */
enum class VoicePipelineState { IDLE, LISTENING, COMMAND }

/**
 * 手机卡片/诊断用的**常听只读快照**（P5b）。
 *
 * 隐私红线：这里**没有**音频、没有识别文本 —— 只有计数、耗时、状态与错误类型；
 * 识别文本只经 [GlassesVoicePort.Listener.onCommand] 在内存里交给 P5c。
 */
data class GlassesVoiceStatus(
    val enabled: Boolean = false,
    val state: VoicePipelineState = VoicePipelineState.IDLE,
    /** 本次会话累计收到的音频字节（只计数，不含内容）。 */
    val audioBytes: Long = 0L,
    /** 已切出的 100 ms 帧数。 */
    val frames: Long = 0L,
    val kwsHits: Int = 0,
    val commands: Int = 0,
    val timeouts: Int = 0,
    /** 最近一次识别文本长度（字符数），用于诊断“有没有出字”。 */
    val lastTextLen: Int = 0,
    val lastDecodeMs: Long = 0L,
    /** KWS/ASR 引擎是否已就绪。 */
    val engineReady: Boolean = false,
    /** 最近错误（只存异常类名/阶段名，绝不存音频或识别全文）。 */
    val lastError: String? = null,
)

/**
 * 一句话**没识别出来**的原因（P5b 追加）：只用于屏上/手机提示，不进日志细节。
 *
 * - [TIMEOUT]：唤醒后 10 s 没有语音（用户没说/太小声）；
 * - [NO_TEXT]：断句后 ASR 出空文本（噪声/太短）；
 * - [ERROR]：ASR 抛异常/引擎未就绪。
 */
enum class VoiceCommandFailure { TIMEOUT, NO_TEXT, ERROR }

/**
 * 常听管线的**控制器侧接缝**（P5b）。
 *
 * 生产实现 = `glasses/voice/GlassesVoiceInput`（Sherpa + 音频流）；单测用假实现，
 * 这样会话控制器不必加载 native 就能验证“Started 起流 / 隐私关停流 / 唤醒亮屏”。
 */
interface GlassesVoicePort {

    /** 管线回调（生产里由控制器实现，全部回主线程处理）。 */
    interface Listener {
        /** KWS 命中“紫铜紫铜” ⇒ 亮屏 + 进入命令态（屏上提示“正在识别中”）。 */
        fun onWake()

        /**
         * 一句话识别完成（P5c 的入口）。
         *
         * P5b **不执行命令**：控制器只记长度并提示；文本本身不落盘、不进日志。
         */
        fun onCommand(text: String, decodeMs: Long)

        /**
         * 一句话没识别出来 ⇒ 屏上/手机提示“识别失败，请重试”。
         *
         * 与 [onCommand] 互斥：每次唤醒只会收到其中一个。
         */
        fun onCommandFailed(failure: VoiceCommandFailure)

        /** 管线状态/计数变化（手机卡片刷新用）。 */
        fun onStateChanged(status: GlassesVoiceStatus)
    }

    fun setListener(listener: Listener?)

    /** 隐私总开关：`false` ⇒ 立即停流并释放引擎；之后 [start] 一律无效。 */
    fun setEnabled(enabled: Boolean)

    fun isEnabled(): Boolean

    /** 会话 Started 且常听开：准备引擎并进入 KWS 待命。 */
    fun start()

    /** 会话暂停/终止/常听关：停管线并释放 native 引擎（不释放模型文件）。 */
    fun stop()

    /** 音频流回调（任意线程；实现内部串行化）。 */
    fun onAudio(bytes: ByteArray)

    fun status(): GlassesVoiceStatus
}
