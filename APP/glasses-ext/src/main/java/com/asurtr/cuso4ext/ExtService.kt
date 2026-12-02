package com.asurtr.cuso4ext

import android.app.Notification
import android.app.Service
import android.util.Log
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import com.fllab.cuso4.contract.Contract
import com.fllab.cuso4.contract.GlassesSettings
import com.fllab.cuso4.contract.IGlassesExt
import com.fllab.cuso4.contract.IGlassesExtCallback
import com.fllab.cuso4.contract.IGlassesHost
import com.fllab.cuso4.contract.IGlassesHostCallback
import com.fllab.cuso4.contract.Notice
import com.fllab.cuso4.contract.ProtocolInfo
import com.fllab.cuso4.contract.SessionConfig
import com.fllab.cuso4.contract.TransferState
import com.asurtr.cuso4ext.glasses.GlassesVoicePort
import com.asurtr.cuso4ext.glasses.GlassesVoiceStatus
import com.asurtr.cuso4ext.glasses.VoiceCommandFailure
import com.asurtr.cuso4ext.voice.GlassesVoiceInput
import com.fllab.cuso4.contract.CommandRequest
import com.fllab.cuso4.contract.CommandResult
import com.fllab.cuso4.contract.ContractDefaults
import com.fllab.cuso4.contract.DeviceFacts
import com.fllab.cuso4.contract.PhotoResult
import com.fllab.cuso4.contract.SessionState

/**
 * 眼镜扩展 FGS（E1b-2）：`connectedDevice` 前台服务，反向绑定宿主 [Contract.HOST_SERVICE_ACTION]。
 *
 * 握手顺序（设计 §4.6）：
 *   bind host → `IGlassesHost.getProtocolInfo()` 预检 → `attach(extProtocolInfo, IGlassesExt, hostCallback)`
 *   → 成功后 `getExtCallback()` 缓存宿主推送回调；死亡/断连自动重连（指数退避上限 15s）。
 *
 * 业务能力仍在 E2 迁移；本服务当前只保证"安装态包可被宿主发现/启用/握手"，
 * 不伪造会话/命令成功。
 */
class ExtService : Service() {

    private val handler = Handler(Looper.getMainLooper())
    private var host: IGlassesHost? = null
    private var extCallback: IGlassesExtCallback? = null
    private var retry = 0
    private var bound = false
    private var lastFactsLog = ""
    private var commandSmokeSent = false
    private var nextRequestId = 1000

    /** E2：语音识别在 ext 进程执行；host 只转发 CXR 音频并把识别文本交回控制器。 */
    @Volatile private var sessionActive = false
    @Volatile private var lastSettings: GlassesSettings? = null
    private val voice: GlassesVoiceInput by lazy { GlassesVoiceInput(this) }
    private val voiceListener = object : GlassesVoicePort.Listener {
        override fun onWake() = sendVoiceEvent(Contract.VOICE_EVENT_WAKE, null, 0L)

        override fun onCommand(text: String, decodeMs: Long) =
            sendVoiceEvent(Contract.VOICE_EVENT_COMMAND, text, decodeMs)

        override fun onCommandFailed(failure: VoiceCommandFailure) =
            sendVoiceEvent(Contract.VOICE_EVENT_FAILED, failure.name, 0L)

        override fun onStateChanged(status: GlassesVoiceStatus) {
            val err = status.lastError
            sendVoiceEvent(
                Contract.VOICE_EVENT_STATUS,
                err,
                status.lastDecodeMs,
                status.kwsHits,
                status.commands,
                status.engineReady,
                err,
            )
        }
    }

    private val factsPoll = object : Runnable {
        override fun run() {
            pollFacts()
            handler.postDelayed(this, FACTS_POLL_MS)
        }
    }

    private val extBinder = object : IGlassesExt.Stub() {
        override fun ping(): Int = Contract.PROTOCOL_VERSION
        override fun getSessionState(): SessionState = ContractDefaults.emptySessionState()
        override fun onAudio(bytes: ByteArray?) {
            if (bytes != null && sessionActive) voice.onAudio(bytes)
        }
        override fun startVoice() {
            sessionActive = true
            voice.setListener(voiceListener)
            voice.setEnabled(true)
            voice.start()
        }
        override fun stopVoice() {
            voice.stop()
        }
        override fun setVoiceEnabled(enabled: Boolean) {
            voice.setEnabled(enabled)
            if (!enabled) voice.stop()
        }
        override fun startSession(config: SessionConfig?) {
            sessionActive = true
            lastSettings = config?.settings
            val listen = config?.settings?.listenEnabled == true
            voice.setEnabled(listen)
            if (listen) {
                voice.setListener(voiceListener)
                voice.start()
            }
        }
        override fun stopSession(reasonCode: Int) {
            sessionActive = false
            voice.stop()
        }
        override fun applySettings(settings: GlassesSettings?) {
            lastSettings = settings
            val listen = settings?.listenEnabled == true
            voice.setEnabled(listen)
            if (listen && sessionActive) {
                voice.setListener(voiceListener)
                voice.start()
            } else {
                voice.stop()
            }
        }
        override fun showNotice(notice: Notice?) = Unit
        override fun notifyTransferState(state: TransferState?) = Unit
        override fun requestSleep() = Unit
        override fun debugCommand(command: String?) = Unit
    }

    private val hostCallback = object : IGlassesHostCallback.Stub() {
        override fun onDeviceFactsChanged(facts: DeviceFacts?) = Unit
        override fun onCommandResult(result: CommandResult?) {
            Log.d(
                TAG,
                "commandResult id=${result?.requestId} code=${result?.code} effective=${result?.effective}"
            )
        }
        override fun onTransferStateChanged(state: TransferState?) = Unit
        override fun onNotice(notice: Notice?) = Unit
        override fun onPhotoResult(result: PhotoResult?) = Unit
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val h = IGlassesHost.Stub.asInterface(binder) ?: return
            host = h
            retry = 0
            val result = runCatching {
                h.attach(extProtocolInfo(), extBinder, hostCallback)
            }.getOrNull()
            Log.d(TAG, "attach code=${result?.code}")
            if (result != null && result.code == 0) {
                extCallback = runCatching { h.extCallback }.getOrNull()
                updateNotification("connected")
                handler.removeCallbacks(factsPoll)
                handler.post(factsPoll)
            } else {
                // 版本/能力不匹配：不重试，避免死循环；用户更新宿主后可再启用。
                stopSelf()
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            bound = false
            host = null
            extCallback = null
            handler.removeCallbacks(factsPoll)
            updateNotification("reconnecting")
            scheduleRebind()
        }

        override fun onBindingDied(name: ComponentName?) {
            bound = false
            host = null
            extCallback = null
            handler.removeCallbacks(factsPoll)
            updateNotification("reconnecting")
            scheduleRebind()
        }

        override fun onNullBinding(name: ComponentName?) {
            bound = false
            host = null
            extCallback = null
            updateNotification("reconnecting")
            scheduleRebind()
        }
    }

    override fun onCreate() {
        super.onCreate()
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(NOTIFICATION_ID, buildNotification("starting"))
        bindHost()
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder = extBinder

    override fun onDestroy() {
        sessionActive = false
        runCatching { voice.stop() }
        runCatching { voice.close() }
        handler.removeCallbacks(factsPoll)
        handler.removeCallbacksAndMessages(null)
        runCatching { if (bound) unbindService(connection) }
        bound = false
        super.onDestroy()
    }

    private fun bindHost() {
        if (bound) return
        val intent = Intent(Contract.HOST_SERVICE_ACTION).setPackage(Contract.HOST_PACKAGE)
        bound = runCatching {
            bindService(intent, connection, Context.BIND_AUTO_CREATE or Context.BIND_IMPORTANT)
        }.getOrDefault(false)
        if (!bound) scheduleRebind()
    }

    private fun scheduleRebind() {
        if (retry >= MAX_RETRY) return
        val delay = (RETRY_BASE_MS shl retry.coerceAtMost(3)).coerceAtMost(RETRY_MAX_MS)
        retry++
        handler.postDelayed({ bindHost() }, delay)
    }

    /**
     * E2-D4-a：周期读取宿主事实（真实 AIDL 业务面）。
     *
     * - `requestDeviceFacts()`：设备连接/电量/温度/播放/队列/最新 `.cu` 的只读快照；
     * - 首次/变化时打日志并更新通知文案，供真机验证（不伪造状态：host 没连设备就是 false）。
     */
    private fun pollFacts() {
        val h = host ?: return
        val facts = runCatching { h.requestDeviceFacts() }.getOrNull() ?: return
        val line = "connected=${facts.connected} name=${facts.currentName ?: "-"} " +
            "bat=${facts.batteryPercent}% temp=${facts.temperatureC} play=${facts.playState} " +
            "bright=${facts.brightnessPercent} queue=${facts.queueSize}/${facts.queueCapacity} " +
            "latest=${facts.latestCu?.present}"
        if (line != lastFactsLog) {
            lastFactsLog = line
            Log.d(TAG, "facts $line")
        }
        val cu = runCatching { h.latestCu }.getOrNull()
        if (cu != null && cu.present) {
            Log.d(TAG, "latestCu name=${cu.displayName} size=${cu.sizeBytes} ageSec=${facts.latestFileAgeSec}")
        }
        if (facts.connected && !commandSmokeSent) {
            commandSmokeSent = true
            sendSmokeCommand(h, facts.brightnessPercent)
        }
        val text = buildString {
            append("connected")
            append(" · dev=")
            append(facts.currentName ?: "-")
            append(" · bat=")
            append(facts.batteryPercent)
            append("%")
        }
        updateNotification(text)
    }

    /**
     * E2-D4-c：命令面冒烟 —— 用**当前亮度原值**下发 `SET_BRIGHTNESS`（不改变可见状态），
     * 验证 ext→host→BLE 写链路与 `onCommandResult` 回调；结果只进日志。
     */
    private fun sendSmokeCommand(host: IGlassesHost, brightness: Int) {
        val request = CommandRequest().apply {
            requestId = nextRequestId++
            kind = Contract.COMMAND_SET_BRIGHTNESS
            arg0 = brightness.coerceIn(0, 100)
            arg1 = 0
            textArg = null
        }
        val accept = runCatching { host.executeCommand(request, hostCallback) }.getOrNull()
        Log.d(TAG, "commandSmoke sent brightness=${request.arg0} accepted=${accept?.accepted} reject=${accept?.rejectCode}")
    }

    private fun extProtocolInfo(): ProtocolInfo = ProtocolInfo().apply {
        protocolVersion = Contract.PROTOCOL_VERSION
        role = Contract.ROLE_EXT
        versionCode = BuildConfig.EXT_VERSION_CODE
        versionName = BuildConfig.EXT_VERSION_NAME
        caps = Contract.REQUIRED_EXT_CAPS
        packageName = packageName
        minPeerVersionCode = 0
        maxPeerVersionCode = 0
    }

    private fun createChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            CHANNEL_ID, "Glasses extension", NotificationManager.IMPORTANCE_LOW
        )
        nm.createNotificationChannel(channel)
    }

    private fun buildNotification(state: String): Notification {
        val hostIntent = packageManager.getLaunchIntentForPackage(Contract.HOST_PACKAGE)
            ?: Intent(Intent.ACTION_MAIN)
        val pi = PendingIntent.getActivity(
            this, 0, hostIntent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle("Glasses extension")
            .setContentText(state)
            .setContentIntent(pi)
            .setOngoing(true)
            .build()
    }

    private fun updateNotification(state: String) {
        runCatching {
            getSystemService(NotificationManager::class.java)
                .notify(NOTIFICATION_ID, buildNotification(state))
        }
    }

    private fun sendVoiceEvent(
        kind: Int,
        text: String?,
        decodeMs: Long,
        kwsHits: Int = 0,
        commands: Int = 0,
        ready: Boolean = false,
        error: String? = null,
    ) {
        runCatching {
            extCallback?.onVoiceEvent(kind, text, decodeMs, kwsHits, commands, ready, error)
        }
    }

    private companion object {
        const val TAG = "ExtService"
        const val CHANNEL_ID = "glasses_ext"
        const val NOTIFICATION_ID = 0x4558
        const val MAX_RETRY = 6
        const val RETRY_BASE_MS = 1_000L
        const val RETRY_MAX_MS = 15_000L
        const val FACTS_POLL_MS = 5_000L
    }
}
