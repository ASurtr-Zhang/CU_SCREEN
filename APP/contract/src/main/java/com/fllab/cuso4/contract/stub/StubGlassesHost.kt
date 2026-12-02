package com.fllab.cuso4.contract.stub

import com.fllab.cuso4.contract.AttachResult
import com.fllab.cuso4.contract.CommandAccept
import com.fllab.cuso4.contract.CommandRequest
import com.fllab.cuso4.contract.Contract
import com.fllab.cuso4.contract.ContractDefaults
import com.fllab.cuso4.contract.CuMeta
import com.fllab.cuso4.contract.DeviceFacts
import com.fllab.cuso4.contract.ErrorCode
import com.fllab.cuso4.contract.IGlassesExt
import com.fllab.cuso4.contract.IGlassesExtCallback
import com.fllab.cuso4.contract.IGlassesHost
import com.fllab.cuso4.contract.IGlassesHostCallback
import com.fllab.cuso4.contract.PhotoHandoff
import com.fllab.cuso4.contract.ProtocolInfo
import com.fllab.cuso4.contract.VoiceIntent
import java.io.IOException

/**
 * `IGlassesHost` 的**空实现**（E0 桩，供 host 在 E1 前独立编译/联调）。
 *
 * 行为保证：
 *  - 不崩溃、不阻塞；同步 getter 立即返回空快照；
 *  - `attach` 明确返回 [ErrorCode.NOT_IMPLEMENTED]（hostInfo 带 version/caps=0）；
 *  - `executeCommand` 不受理，`rejectCode=NOT_IMPLEMENTED`；
 *  - `openPhotoHandoff` 接收后**立即关闭 PFD**，避免 fd 泄漏；只记录 captureId/字节数；
 *  - `deliverVoiceIntent` 只记录 requestId/intent，不执行；
 *  - `getExtCallback` 返回无操作回调，便于 ext 端先接线。
 *
 * 线程：AIDL Stub 默认在 Binder 线程池执行；本桩只做内存赋值，不碰 Android UI。
 * 真机部署时绝不要把本桩装进 host（E1 由 `ExtHostService` 替换）。
 *
 * @see IGlassesHost
 * @see _audit/CONTRACT_AIDL_说明.md “桩实现”一节
 */
class StubGlassesHost(
    versionCode: Int = 0,
    versionName: String? = "stub-host",
) : IGlassesHost.Stub() {

    /** 桩固定声明 0 能力，避免被误当作可用 host。 */
    private val protocolInfo: ProtocolInfo = ContractDefaults.hostProtocolInfo(
        versionCode = versionCode,
        versionName = versionName,
        caps = 0,
    )

    /** 最近一次 attach 的结果（诊断/测试用）。 */
    @Volatile
    var lastAttachResult: AttachResult? = null
        private set

    /** 最近一次照片交接的 captureId。 */
    @Volatile
    var lastPhotoCaptureId: Int = 0
        private set

    /** 最近一次照片交接声明的字节数。 */
    @Volatile
    var lastPhotoBytes: Long = 0L
        private set

    /** 已关闭的 PFD 数量（验证不泄漏）。 */
    @Volatile
    var closedPhotoFdCount: Int = 0
        private set

    /** 最近一次语音意图的 requestId / intent（只记录，不执行）。 */
    @Volatile
    var lastVoiceRequestId: Int = 0
        private set

    @Volatile
    var lastVoiceIntent: Int = 0
        private set

    /** 最近一次 debug 命令（release 不应到达；桩记录用于测试）。 */
    @Volatile
    var lastDebugCommand: String? = null
        private set

    private val noopExtCallback: IGlassesExtCallback = object : IGlassesExtCallback.Stub() {
        override fun onSessionStateChanged(state: com.fllab.cuso4.contract.SessionState?) = Unit
        override fun onPhotoReady(result: com.fllab.cuso4.contract.PhotoResult?) = Unit
        override fun onVoiceIntentResult(result: com.fllab.cuso4.contract.CommandResult?) = Unit
        override fun onVoiceEvent(
            kind: Int,
            text: String?,
            decodeMs: Long,
            kwsHits: Int,
            commands: Int,
            ready: Boolean,
            error: String?,
        ) = Unit
    }

    override fun getProtocolInfo(): ProtocolInfo = protocolInfo

    override fun attach(
        extInfo: ProtocolInfo?,
        ext: IGlassesExt?,
        hostCallback: IGlassesHostCallback?,
    ): AttachResult {
        val result = ContractDefaults.attachResult(
            code = ErrorCode.NOT_IMPLEMENTED,
            hostInfo = protocolInfo,
            negotiatedCaps = 0,
            missingCaps = 0,
            minExtVersionCode = Contract.MIN_EXT_VERSION_CODE,
            maxExtVersionCode = Contract.MAX_EXT_VERSION_CODE,
            attachedAtMs = System.currentTimeMillis(),
        )
        lastAttachResult = result
        return result
    }

    override fun detach(ext: IGlassesExt?) = Unit

    override fun getExtCallback(): IGlassesExtCallback = noopExtCallback

    /** 桩返回 0：明确表示“协议版本未知/未实现”，而不是伪装成 1。 */
    override fun ping(): Int = 0

    override fun requestDeviceFacts(): DeviceFacts = ContractDefaults.emptyDeviceFacts()

    override fun getLatestCu(): CuMeta = ContractDefaults.emptyCuMeta()

    override fun executeCommand(
        command: CommandRequest?,
        callback: IGlassesHostCallback?,
    ): CommandAccept = ContractDefaults.commandAccept(ErrorCode.NOT_IMPLEMENTED)

    override fun openPhotoHandoff(handoff: PhotoHandoff?) {
        if (handoff == null) return
        lastPhotoCaptureId = handoff.captureId
        lastPhotoBytes = handoff.sizeBytes
        // 桩不消费图片，但必须关闭 Binder dup 出来的 fd（否则每次拍照泄漏一个 fd）。
        val fd = handoff.fd
        if (fd != null) {
            try {
                fd.close()
            } catch (ignored: IOException) {
                // 关闭失败不影响桩行为；真实 host 应记录并返回 PHOTO_IO_FAILED。
            }
            closedPhotoFdCount += 1
        }
    }

    override fun deliverVoiceIntent(intent: VoiceIntent?) {
        if (intent == null) return
        lastVoiceRequestId = intent.requestId
        lastVoiceIntent = intent.intent
    }

    override fun debugCommand(command: String?) {
        lastDebugCommand = command
    }
}
