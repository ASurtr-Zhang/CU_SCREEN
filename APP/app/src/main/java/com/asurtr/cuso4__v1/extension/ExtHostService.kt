package com.asurtr.cuso4__v1.extension

import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Binder
import android.util.Log
import android.os.IBinder
import com.asurtr.cuso4__v1.BuildConfig
import com.asurtr.cuso4__v1.CUSO4Application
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

/**
 * 宿主侧扩展接入服务（E1b-2）：ext 增量包绑定本服务后完成握手。
 *
 * - exported + `BIND_EXT_HOST` 权限 + [ExtCallerPolicy] 二次校验（uid 包集合 + 证书 pin）；
 * - `getProtocolInfo()` 返回宿主能力/版本，`attach()` 用 [Contract.negotiate] 做双向协商；
 * - 成功后保存 `IGlassesExt` 句柄 + `linkToDeath`，把状态回灌 [ExtManager] 供 UI 展示；
 * - 业务面（facts/命令/照片/语音）本轮只做**安全空实现**：facts 返回空快照、命令一律
 *   `NOT_READY` 拒绝——真实接线在 E2 迁移业务后补，不假报成功。
 */
class ExtHostService : Service() {

    @Volatile private var ext: IGlassesExt? = null
    private val factsProvider by lazy { HostFactsProvider(application as CUSO4Application) }
    private val commandExecutor by lazy { HostCommandExecutor(application as CUSO4Application) }
    private val photoReceiver by lazy {
        HostPhotoReceiver(application as CUSO4Application) { notice -> hostCallbackRef?.onNotice(notice) }
    }
    private val voiceExecutor by lazy {
        HostVoiceIntentExecutor(application as CUSO4Application, commandExecutor)
    }
    @Volatile private var hostCallbackRef: IGlassesHostCallback? = null
    private var deathRecipient: IBinder.DeathRecipient? = null

    private val hostCallback = object : IGlassesExtCallback.Stub() {
        override fun onSessionStateChanged(state: com.fllab.cuso4.contract.SessionState) = Unit
        override fun onPhotoReady(result: com.fllab.cuso4.contract.PhotoResult) = Unit
        override fun onVoiceIntentResult(result: com.fllab.cuso4.contract.CommandResult) = Unit
        override fun onVoiceEvent(
            kind: Int,
            text: String?,
            decodeMs: Long,
            kwsHits: Int,
            commands: Int,
            ready: Boolean,
            error: String?,
        ) {
            ExtVoiceBridge.onEvent(kind, text, decodeMs, kwsHits, commands, ready, error)
        }
    }

    private val binder = object : IGlassesHost.Stub() {

        override fun getProtocolInfo(): ProtocolInfo = hostProtocolInfo()

        override fun attach(
            extInfo: ProtocolInfo?,
            extBinder: IGlassesExt?,
            hostCallback: IGlassesHostCallback?,
        ): AttachResult {
            val denied = verifyCaller()
            if (denied != null) return deny(denied)
            if (extBinder == null || extInfo == null) return deny(ErrorCode.INVALID_ARGUMENT)
            val neg = Contract.negotiate(
                hostProtocolInfo(), extInfo,
                Contract.MIN_EXT_VERSION_CODE, Contract.MAX_EXT_VERSION_CODE,
            )
            if (!neg.ok) {
                return ContractDefaults.attachResult(
                    code = neg.code,
                    hostInfo = hostProtocolInfo(),
                    negotiatedCaps = neg.negotiatedCaps,
                    missingCaps = neg.missingCaps,
                )
            }
            detachLocked()
            ext = extBinder
            ExtVoiceBridge.attach(extBinder)
            hostCallbackRef = hostCallback
            runCatching {
                val recipient = IBinder.DeathRecipient {
                    if (ext === extBinder) {
                        detachLocked()
                        (application as? CUSO4Application)?.extManager?.onExtDetached()
                    }
                }
                extBinder.asBinder().linkToDeath(recipient, 0)
                deathRecipient = recipient
            }
            Log.d(TAG, "attach ok ext=${extInfo.versionName} vc=${extInfo.versionCode} caps=${neg.negotiatedCaps}")
            (application as? CUSO4Application)?.extManager?.onExtAttached(extInfo)
            return ContractDefaults.attachResult(
                code = ErrorCode.OK,
                hostInfo = hostProtocolInfo(),
                negotiatedCaps = neg.negotiatedCaps,
                minExtVersionCode = Contract.MIN_EXT_VERSION_CODE,
                maxExtVersionCode = Contract.MAX_EXT_VERSION_CODE,
            )
        }

        override fun detach(extBinder: IGlassesExt?) {
            if (extBinder == null || ext === extBinder) {
                detachLocked()
                (application as? CUSO4Application)?.extManager?.onExtDetached()
            }
        }

        override fun getExtCallback(): IGlassesExtCallback? = if (ext != null) hostCallback else null

        override fun ping(): Int = Contract.PROTOCOL_VERSION

        override fun requestDeviceFacts(): DeviceFacts = factsProvider.build()

        override fun getLatestCu(): CuMeta = factsProvider.latestCu()

        override fun executeCommand(command: CommandRequest?, callback: IGlassesHostCallback?): CommandAccept =
            commandExecutor.execute(command, callback ?: hostCallbackRef)

        override fun openPhotoHandoff(handoff: PhotoHandoff?) {
            photoReceiver.receive(handoff)
        }

        override fun deliverVoiceIntent(intent: VoiceIntent?) {
            voiceExecutor.deliver(intent, hostCallbackRef)
        }

        override fun debugCommand(command: String?) = Unit
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onDestroy() {
        detachLocked()
        (application as? CUSO4Application)?.extManager?.onExtDetached()
        super.onDestroy()
    }

    private fun detachLocked() {
        deathRecipient?.let { runCatching { ext?.asBinder()?.unlinkToDeath(it, 0) } }
        deathRecipient = null
        ext = null
        ExtVoiceBridge.detach()
        hostCallbackRef = null
    }

    /** 返回 null=可信；否则返回应回给 ext 的错误码。 */
    private fun verifyCaller(): ErrorCode? {
        val uid = Binder.getCallingUid()
        if (uid == android.os.Process.myUid()) return null // 同进程（非 ext）直接可信
        val packages = runCatching { packageManager.getPackagesForUid(uid)?.toList() }.getOrNull()
        val cert = runCatching {
            val info = packageManager.getPackageInfo(
                Contract.EXT_PACKAGE,
                PackageManager.GET_SIGNING_CERTIFICATES
            )
            val signers = info.signingInfo?.apkContentsSigners
            ExtCallerPolicy.certSha256(signers?.firstOrNull()?.toByteArray())
        }.getOrNull()
        return if (ExtCallerPolicy.isTrusted(packages, cert)) null else ErrorCode.INVALID_ARGUMENT
    }

    private fun deny(code: ErrorCode): AttachResult {
        Log.w(TAG, "attach denied code=${code.code}")
        return ContractDefaults.attachResult(
            code = code,
            hostInfo = hostProtocolInfo(),
            minExtVersionCode = Contract.MIN_EXT_VERSION_CODE,
            maxExtVersionCode = Contract.MAX_EXT_VERSION_CODE,
        )
    }

    private fun hostProtocolInfo(): ProtocolInfo = ContractDefaults.hostProtocolInfo(
        versionCode = BuildConfig.VERSION_CODE,
        versionName = BuildConfig.VERSION_NAME,
        caps = Contract.HOST_ALL,
        minExtVersionCode = Contract.MIN_EXT_VERSION_CODE,
        maxExtVersionCode = Contract.MAX_EXT_VERSION_CODE,
    )

    private companion object {
        const val TAG = "ExtHost"
    }
}
