package com.fllab.cuso4.contract.stub

import com.fllab.cuso4.contract.ContractDefaults
import com.fllab.cuso4.contract.GlassesSettings
import com.fllab.cuso4.contract.IGlassesExt
import com.fllab.cuso4.contract.Notice
import com.fllab.cuso4.contract.SessionConfig
import com.fllab.cuso4.contract.SessionState
import com.fllab.cuso4.contract.TransferState
import java.util.concurrent.CopyOnWriteArrayList

/**
 * `IGlassesExt` 的**空实现**（E0 桩，供 ext 在 E1 前独立编译/联调）。
 *
 * 行为保证：
 *  - 所有 oneway 方法立即返回，不建 CXR 会话、不弹 Activity、不碰主线程；
 *  - 只把调用追加到 [calls]、把最后参数存到字段，便于 instrumentation/联调断言；
 *  - `ping` 返回 0（协议版本未知/未实现），不伪装成可用 ext；
 *  - 任何参数为 null 也不崩溃。
 *
 * @see IGlassesExt
 * @see _audit/CONTRACT_AIDL_说明.md “桩实现”一节
 */
class StubGlassesExt : IGlassesExt.Stub() {

    /** 调用轨迹（线程安全；只用于诊断/测试，不参与业务）。 */
    val calls: MutableList<String> = CopyOnWriteArrayList()

    @Volatile
    var lastSessionConfig: SessionConfig? = null
        private set

    @Volatile
    var lastSettings: GlassesSettings? = null
        private set

    @Volatile
    var lastNotice: Notice? = null
        private set

    @Volatile
    var lastTransferState: TransferState? = null
        private set

    @Volatile
    var lastStopReason: Int = 0
        private set

    @Volatile
    var sleepRequests: Int = 0
        private set

    @Volatile
    var lastDebugCommand: String? = null
        private set

    /** 桩返回 0：明确表示“协议版本未知/未实现”。 */
    override fun ping(): Int = 0

    override fun getSessionState(): SessionState = ContractDefaults.emptySessionState()

    override fun onAudio(bytes: ByteArray?) = Unit

    override fun startVoice() = Unit

    override fun stopVoice() = Unit

    override fun setVoiceEnabled(enabled: Boolean) = Unit

    override fun startSession(config: SessionConfig?) {
        lastSessionConfig = config
        calls += "startSession"
    }

    override fun stopSession(reasonCode: Int) {
        lastStopReason = reasonCode
        calls += "stopSession($reasonCode)"
    }

    override fun applySettings(settings: GlassesSettings?) {
        lastSettings = settings
        calls += "applySettings(v=${settings?.settingsVersion ?: -1})"
    }

    override fun showNotice(notice: Notice?) {
        lastNotice = notice
        calls += "showNotice(${notice?.code ?: -1})"
    }

    override fun notifyTransferState(state: TransferState?) {
        lastTransferState = state
        calls += "notifyTransferState(${state?.phase ?: -1})"
    }

    override fun requestSleep() {
        sleepRequests += 1
        calls += "requestSleep"
    }

    override fun debugCommand(command: String?) {
        lastDebugCommand = command
        calls += "debugCommand"
    }
}
