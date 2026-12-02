package com.asurtr.cuso4__v1.extension

import android.content.Context
import com.asurtr.cuso4__v1.glasses.GlassesVoicePort
import com.asurtr.cuso4__v1.glasses.GlassesVoiceStatus

/**
 * E2：[GlassesVoicePort] 的 host 侧代理。
 *
 * 音频仍从 host 的 CXR 会话来（host 保留 CXR/SessionController）；
 * 识别移到 ext 进程，避免宿主再打包 82MB 语音模型与 Sherpa/ONNX 原生库。
 */
class ExtGlassesVoicePort(@Suppress("UNUSED_PARAMETER") context: Context) : GlassesVoicePort {

    @Volatile
    private var enabled = true

    override fun setListener(listener: GlassesVoicePort.Listener?) {
        ExtVoiceBridge.setListener(listener)
    }

    override fun setEnabled(enabled: Boolean) {
        this.enabled = enabled
        runCatching { ExtVoiceBridge.ext?.setVoiceEnabled(enabled) }
        ExtVoiceBridge.updateEnabled(enabled)
    }

    override fun isEnabled(): Boolean = enabled

    override fun start() {
        if (!enabled) return
        runCatching { ExtVoiceBridge.ext?.startVoice() }
        ExtVoiceBridge.updateEnabled(true)
    }

    override fun stop() {
        runCatching { ExtVoiceBridge.ext?.stopVoice() }
    }

    override fun onAudio(bytes: ByteArray) {
        if (!enabled || bytes.isEmpty()) return
        runCatching { ExtVoiceBridge.ext?.onAudio(bytes) }
    }

    override fun status(): GlassesVoiceStatus = ExtVoiceBridge.currentStatus()
}
