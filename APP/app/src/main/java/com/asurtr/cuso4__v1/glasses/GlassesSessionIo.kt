package com.asurtr.cuso4__v1.glasses

import com.rokid.cxr.session.CxrSession
import com.rokid.cxr.session.IAudioCallback

/**
 * 会话能力接缝（P5b）：**音频流 + 眼镜显示器亮度**。
 *
 * 为什么单独抽一层：
 *  · `CxrSession` 是 SDK 接口，JVM 单测里没法构造；控制器只依赖本接口，
 *    单测用假实现即可验证“Started 起流 / Paused 停流 / 隐私关停流”的调用时序；
 *  · 音频回调线程是 SDK 的实时线程，本层只做**转发**（不解析、不识别），
 *    解析/识别在 `voice/GlassesVoiceInput` 的单线程执行器里。
 *
 * CXR-L 事实（`_audit/CXRL_SDK_REPORT.md` §3.3）：
 *  · `startAudioStream()` / `stopAudioStream()` 无参，返回 `SessionResult<Unit>`；
 *    同步返回只代表**指令已下发**，真正的流状态看 `onAudioStreamStateChanged`；
 *  · PCM = **16 kHz / mono / 16 bit**（不可配），`onAudioReceived(ByteArray)` 可能在非主线程；
 *  · Paused 时流会暂停、恢复后需重新 `startAudioStream()`；不要同时开多个流；
 *  · 没有手机麦克风参与 ⇒ 本 APP **不申请 `RECORD_AUDIO`**。
 *
 * 亮度：`setGlassBrightness(0..100)`（P5b 熄屏页“亮度最低”用它；下发成功 ≠ 立即生效）。
 */
interface GlassesSessionIo {

    /** 会话创建后（`connect` 之前）登记；之后 `startAudio`/`setBrightness` 才可用。 */
    fun attach(session: CxrSession)

    /** 会话关闭/释放：摘回调并清空引用（不调用 SDK，调用方负责 close）。 */
    fun detach()

    /** 注册回调并 `startAudioStream()`；`false` = SDK 拒绝/无会话（此时没有音频数据）。 */
    fun startAudio(onPcm: (ByteArray) -> Unit): Boolean

    /** `stopAudioStream()` + 摘回调（幂等）。 */
    fun stopAudio()

    /** 眼镜显示亮度 0..100；返回 false = 无会话或 SDK 拒绝。 */
    fun setBrightness(level: Int): Boolean
}

/** 生产实现：薄封装 CXR-L 会话，只做转发与错误码记录。 */
class CxrSessionIo(private val diag: GlassesDiag) : GlassesSessionIo {

    private var session: CxrSession? = null

    @Volatile
    private var onPcm: ((ByteArray) -> Unit)? = null

    @Volatile
    private var streaming = false

    private var callbackAdded = false

    private val audioCallback = object : IAudioCallback {
        override fun onAudioReceived(data: ByteArray) {
            // 停流后 SDK 仍可能补一两包：以 streaming 为准，避免把尾巴送进管线
            if (!streaming) return
            onPcm?.invoke(data)
        }

        override fun onAudioError(code: Int, message: String?) {
            // 只记错误码：SDK message 可能含内部细节（V2 §9.3 同一口径）
            diag.log("AUDIO", "error code=$code streaming=$streaming")
        }

        override fun onAudioStreamStateChanged(active: Boolean) {
            streaming = active
            diag.log("AUDIO", "stream active=$active")
        }
    }

    override fun attach(session: CxrSession) {
        this.session = session
    }

    override fun detach() {
        stopAudio()
        session = null
    }

    override fun startAudio(onPcm: (ByteArray) -> Unit): Boolean {
        val s = session ?: run {
            diag.log("AUDIO", "start ignored: no session")
            return false
        }
        this.onPcm = onPcm
        if (!callbackAdded) {
            runCatching { s.addAudioCallback(audioCallback) }
                .onFailure { diag.log("AUDIO", "addAudioCallback threw: ${it.javaClass.simpleName}") }
            callbackAdded = true
        }
        val result = runCatching { s.startAudioStream() }
            .getOrElse { t ->
                diag.log("AUDIO", "startAudioStream threw: ${t.javaClass.simpleName}")
                return false
            }
        if (result.isSuccess) {
            streaming = true
            diag.log("AUDIO", "startAudioStream sent")
        } else {
            streaming = false
            diag.log("AUDIO", "startAudioStream failed: ${result.code.name}(${result.code.code})")
        }
        return result.isSuccess
    }

    override fun stopAudio() {
        onPcm = null
        streaming = false
        val s = session
        if (s != null) {
            runCatching { s.stopAudioStream() }
                .onFailure { diag.log("AUDIO", "stopAudioStream threw: ${it.javaClass.simpleName}") }
                .onSuccess { if (!it.isSuccess) diag.log("AUDIO", "stopAudioStream code=${it.code.name}") }
            if (callbackAdded) {
                runCatching { s.removeAudioCallback(audioCallback) }
                callbackAdded = false
            }
        }
    }

    override fun setBrightness(level: Int): Boolean {
        val s = session ?: return false
        val clamped = level.coerceIn(0, 100)
        val result = runCatching { s.setGlassBrightness(clamped) }
            .getOrElse { t ->
                diag.log("DISPLAY", "setGlassBrightness threw: ${t.javaClass.simpleName}")
                return false
            }
        if (!result.isSuccess) {
            diag.log("DISPLAY", "setGlassBrightness($clamped) failed: ${result.code.name}(${result.code.code})")
            return false
        }
        diag.log("DISPLAY", "setGlassBrightness($clamped) sent")
        return true
    }
}
