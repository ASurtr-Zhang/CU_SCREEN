package com.asurtr.cuso4__v1.extension

import com.asurtr.cuso4__v1.glasses.GlassesVoicePort
import com.asurtr.cuso4__v1.glasses.GlassesVoiceStatus
import com.asurtr.cuso4__v1.glasses.VoiceCommandFailure
import com.fllab.cuso4.contract.Contract
import com.fllab.cuso4.contract.IGlassesExt

/**
 * E2 host↔ext 语音桥：
 *  - host 的 [GlassesVoicePort] 实现把 CXR 音频通过 AIDL 转发给 ext；
 *  - ext 在本进程跑 Sherpa/KWS/ASR，把唤醒/识别/失败/状态通过
 *    `IGlassesExtCallback.onVoiceEvent` 回传；
 *  - 本对象只做线程安全的内存转发，不碰 UI、不落盘。
 */
object ExtVoiceBridge {

    @Volatile
    var ext: IGlassesExt? = null

    @Volatile
    private var listener: GlassesVoicePort.Listener? = null

    @Volatile
    private var status: GlassesVoiceStatus = GlassesVoiceStatus()

    fun attach(binder: IGlassesExt?) {
        ext = binder
    }

    fun detach() {
        ext = null
    }

    fun setListener(l: GlassesVoicePort.Listener?) {
        listener = l
    }

    fun currentStatus(): GlassesVoiceStatus = status

    fun updateEnabled(enabled: Boolean) {
        status = status.copy(enabled = enabled)
        listener?.onStateChanged(status)
    }

    fun onEvent(
        kind: Int,
        text: String?,
        decodeMs: Long,
        kwsHits: Int,
        commands: Int,
        ready: Boolean,
        error: String?,
    ) {
        when (kind) {
            Contract.VOICE_EVENT_WAKE -> listener?.onWake()
            Contract.VOICE_EVENT_COMMAND -> {
                if (text != null) listener?.onCommand(text, decodeMs)
            }
            Contract.VOICE_EVENT_FAILED -> {
                val failure = when (text) {
                    "TIMEOUT" -> VoiceCommandFailure.TIMEOUT
                    "NO_TEXT" -> VoiceCommandFailure.NO_TEXT
                    else -> VoiceCommandFailure.ERROR
                }
                listener?.onCommandFailed(failure)
            }
            Contract.VOICE_EVENT_STATUS -> {
                status = status.copy(
                    kwsHits = kwsHits,
                    commands = commands,
                    engineReady = ready,
                    lastError = error,
                )
                listener?.onStateChanged(status)
            }
        }
    }
}
