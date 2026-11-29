package com.asurtr.cuso4__v1.service

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.asurtr.cuso4__v1.CUSO4Application
import com.asurtr.cuso4__v1.MainActivity
import com.asurtr.cuso4__v1.R
import com.asurtr.cuso4__v1.ble.ConnectionArbiter
import com.asurtr.cuso4__v1.ble.RemoteTargets
import com.asurtr.cuso4__v1.net.ApiCode
import com.asurtr.cuso4__v1.net.CmdApi
import com.asurtr.cuso4__v1.net.isSessionInvalid
import com.asurtr.cuso4__v1.net.CmdChannel
import com.asurtr.cuso4__v1.util.CmdExecutor
import com.asurtr.cuso4__v1.util.ExecOutcome
import com.asurtr.cuso4__v1.util.ExecutedLedger
import com.asurtr.cuso4__v1.util.PreferenceHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * 被控端前台服务（"允许被远程控制"开启期间常驻）。
 *
 * 职责（`DESIGN_账号与组管理_V1.md` §9.6）：
 *  1. **维持取件通道**：[CmdChannel] 按服务器给的 `next_in_sec` 轮询 + 25s 心跳；
 *  2. **执行指令**：[CmdExecutor] 复核后调硬件，然后 `POST /cmd/result` 如实回报；
 *  3. **可见性**：常驻通知"正在允许「a\*\*\*n」控制我的设备" + [暂停接收]（用户随时能掐断）；
 *  4. **生命周期跟随开关**：加入组时自动启动、退出组时自动停止（用户可手动关）。
 *
 * 三条边界：
 *  · 服务**只做被控**，不负责控制别人（控制者不需要常驻服务）；
 *  · 开关关掉 ⇒ 立刻停轮询并上报 `agent_enabled=0`（服务器不再派发）；
 *  · 任何网络失败都**静默重试**，绝不弹窗打扰用户（前台服务不是提示渠道）。
 */
class AgentService : Service() {

    /** 主线程 Handler：`observeForever` 与 LiveData 读取都必须在主线程 */
    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())

    /**
     * 设备态观察者（`Observer<Any?>` 可同时挂到 `connectionState`/`deviceInfo`/`statusReply` 上
     * —— `Observer` 的参数是逆变位，`Any?` 覆盖三者）。销毁时注销，避免服务销毁后仍被 LiveData 持有。
     */
    private val deviceObserver = androidx.lifecycle.Observer<Any?> { pushDeviceState() }

    /**
     * 把当前 BLE 设备态喂进心跳（`held_sn`/用户区/固件版本/播放状态）。
     *
     * 为什么必须有它：`CmdChannel.updateDevice` 以前**只有测试调用** ⇒ `held_sn` 恒为 null ⇒
     * 服务器收不到"现在守着哪台设备"，presence 归不到设备、远程控制链形同虚设。
     */
    private fun pushDeviceState() {
        runCatching {
            val gw = app.deviceGateway
            channel.updateDevice(
                heldSn = gw.heldSn(),
                heldUserBytes = gw.userAreaBytes(),
                fwVer = app.lastFwVersionOrNull,
                deviceState = gw.deviceState()
            )
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var loopJob: Job? = null

    private lateinit var app: CUSO4Application
    private lateinit var prefs: PreferenceHelper
    private lateinit var channel: CmdChannel
    private lateinit var executor: CmdExecutor

    /**
     * 仲裁器的远控执行器（B1b）。执行本身在 [RemoteCmdRunner] 里，本服务只负责：
     * 把服务器指令交给仲裁器（`onPending`）、并在存活期间把执行器装到 Application 上。
     */
    private lateinit var remoteRunner: RemoteCmdRunner

    /** 正在控制的对方（遮罩名，仅用于通知文案） */
    @Volatile
    private var controllerMasked: String = ""

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        app = application as CUSO4Application
        prefs = app.preferenceHelper

        channel = CmdChannel(
            client = app.serverClient,
            clientId = app.handshakeGate.clientId(),
            appVer = com.asurtr.cuso4__v1.BuildConfig.APP_VERSION,
            polled = { result -> onPending(result) },
            onError = { failure ->
                // 静默是刻意的（前台服务不打扰用户），但**会话失效不能静默**：
                // 令牌无效（2001）/账号被停用（2008）时继续轮询只会一直空转，
                // 且用户会以为"远控还开着"。这里清掉会话并停止取件。
                if (failure.isSessionInvalid()) {
                    app.sessionGate.onSessionInvalid()
                    stopLoop()
                    android.util.Log.w(TAG, "会话失效，已停止取件")
                }
            }
        )
        executor = CmdExecutor(
            // 执行前本地复核用的"我的设备 → allow_mask"快照（`/group/mine` 落盘，见 GroupAllow）
            groupAllowRaw = { prefs.getGroupAllowRaw() },
            gateway = app.deviceGateway,
            downloader = app.cuDownloader,
            cacheDir = cacheDir.absolutePath,
            ledger = ExecutedLedger(
                store = { prefs.getExecutedCmdIdsRaw() },
                persist = { prefs.setExecutedCmdIdsRaw(it) }
            )
        )
        // ── B1b：远控执行器接入仲裁器（唯一执行入口） ──
        // 执行器只在链路就绪后被仲裁器调用；本服务不再在 onPending 里直接调 CmdExecutor。
        remoteRunner = RemoteCmdRunner(
            gateway = app.deviceGateway,
            scope = app.appScope,
            execute = { cmd, enabled -> executor.execute(cmd, enabled) },
            log = { android.util.Log.i(TAG, it) }
        )
        app.remoteCommandExec = remoteRunner
        // 从存档恢复轮询游标：重连/重启后接着取，不重复执行老指令
        // ★ 把 BLE 设备态**喂进心跳**（V4.11.16 修）：`CmdChannel.updateDevice` 以前只有测试调用，
        //   于是 `held_sn` 恒为 null ⇒ 服务器收不到"现在守着哪台设备"，presence 归不到设备、
        //   远程控制链形同虚设（`CmdChannel.kt` 顶部注释讲的正是这件事）。
        //   这里按 BLE 状态变化推送；`updateDevice` 自身在"设备变了"时会立刻补发心跳。
        //   `observeForever` 必须在主线程（与 `BleDeviceGateway` 同一手法）。
        mainHandler.post {
            app.bleClient.connectionState.observeForever(deviceObserver)
            app.bleClient.deviceInfo.observeForever(deviceObserver)
            // E15: 0x27 的 ANIM 三态（播放/暂停/空闲）也决定上报的 device_state，
            //      只看 connectionState/deviceInfo 会让联控界面一直停在连接时刻的值。
            app.bleClient.statusReply.observeForever(deviceObserver)
            pushDeviceState()
        }

        channel.restoreSince(prefs.getCmdSince())
        channel.setAgentEnabled(prefs.isAgentEnabled())
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_PAUSE) {
            // 用户点通知里的 [暂停接收]：关开关并停服务（等于手动关掉"允许被远程控制"）
            prefs.setAgentEnabled(false)
            channel.setAgentEnabled(false)
            app.onAgentEnabledChanged(false)
            stopSelf()
            return START_NOT_STICKY
        }

        controllerMasked = intent?.getStringExtra(EXTRA_CONTROLLER).orEmpty()
        startForegroundSafely()
        startLoop()
        // START_STICKY：被系统杀掉后尽量自己回来（开关还开着就应继续待命）
        return START_STICKY
    }

    /** 停止取件轮询（会话失效时调用；服务本身由用户开关决定是否停） */
    private fun stopLoop() {
        loopJob?.cancel()
        loopJob = null
    }

    private fun startLoop() {
        if (loopJob?.isActive == true) return
        loopJob = scope.launch {
            try {
                channel.run { prefs.isAgentEnabled() }
            } catch (e: Exception) {
                android.util.Log.w(TAG, "取件循环退出: ${e.message}")
            }
        }
    }

    /**
     * 取到指令：**逐条经仲裁器**执行并回报（串行：BLE 只有一条链路，并发执行会互相打断）。
     *
     * B1b 起这里不再直接 `executor.execute` —— 仲裁器要负责"连接组设备 → 执行 → 断开并回
     * 第一个本地设备"，以及"本地传输中排队 / BLE 异常回报"。直接执行会绕开这层（旁路）。
     */
    private suspend fun onPending(result: CmdApi.PendingResult) {
        for (cmd in result.cmds) {
            val outcome = executeViaArbiter(cmd)
            val already = runCatching {
                CmdApi.report(
                    client = app.serverClient,
                    cmdId = cmd.cmdId,
                    sn = cmd.sn,
                    state = outcome.state,
                    errorCode = outcome.errorCode,
                    errorText = outcome.errorText,
                    deviceState = app.deviceGateway.deviceState()
                )
            }.getOrDefault(false)
            android.util.Log.i(
                TAG,
                "cmd ${cmd.cmdId} kind=${cmd.rawKind} ⇒ ${outcome.state} " +
                    "err=${outcome.errorCode ?: "-"} already=$already"
            )
        }
        // 游标落盘：进程被杀后重启不重复执行
        prefs.setCmdSince(channel.currentSince())
    }

    /**
     * 把一条服务器指令交给仲裁器（B1b）。
     *
     * SN → MAC 的映射只认本地事实（当前连接实测 SN / 配对记录实测 SN / 广播名兜底）；
     * 找不到就按既有失败路径回 `4001 设备离线`，**不发一条连不上设备的请求**。
     *
     * 返回的 [ExecOutcome] 保留执行器给的具体 `4xxx`（4004/4005/4010…）；
     * 只有仲裁器自己收敛出的 BLE 异常才折成 4001（见 `RemoteCommandDispatcher`）。
     */
    private suspend fun executeViaArbiter(cmd: CmdApi.PendingCmd): ExecOutcome {
        val targetMac = RemoteTargets.resolveMac(
            records = prefs.loadPairedDevices(),
            sn = cmd.sn,
            connectedMac = app.connectionArbiter.currentMac(),
            connectedSn = app.deviceGateway.heldSn()
        )
        if (targetMac.isNullOrBlank()) {
            android.util.Log.w(TAG, "cmd ${cmd.cmdId}: 本地配对记录里找不到 SN ${cmd.sn}")
            return RemoteCommandDispatcher.localFailure("未找到组设备（SN ${cmd.sn} 未配对）")
        }
        val command = ConnectionArbiter.RemoteCommand(
            targetMac = targetMac,
            id = cmd.cmdId,
            payload = RemoteCmdRunner.Payload(cmd, agentEnabled = prefs.isAgentEnabled())
        )
        return RemoteCommandDispatcher.execute(app.connectionArbiter, command)
    }

    private fun startForegroundSafely() {
        val nm = getSystemService(NotificationManager::class.java)
        runCatching {
            ensureChannel(nm)
            startForeground(NOTIFICATION_ID, buildNotification())
        }.onFailure {
            // 13+ 没给通知权限时 startForeground 会抛；此时服务仍在跑（功能不受影响）
            android.util.Log.w(TAG, "前台通知失败（继续运行）: ${it.message}")
        }
    }

    private fun buildNotification() = NotificationCompat.Builder(this, CHANNEL_ID)
        .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
        .setContentTitle(getString(R.string.agent_notification_title))
        .setContentText(
            if (controllerMasked.isBlank()) {
                getString(R.string.agent_notification_text_idle)
            } else {
                getString(R.string.agent_notification_text_fmt, controllerMasked)
            }
        )
        .setOngoing(true)
        .setOnlyAlertOnce(true)
        .setContentIntent(
            PendingIntent.getActivity(
                this, 0, Intent(this, MainActivity::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        )
        .addAction(
            0, getString(R.string.agent_notification_pause),
            PendingIntent.getService(
                this, 1,
                Intent(this, AgentService::class.java).setAction(ACTION_PAUSE),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        )
        .build()

    private fun ensureChannel(nm: NotificationManager) {
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return
        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                getString(R.string.agent_notification_channel),
                NotificationManager.IMPORTANCE_LOW
            ).apply { description = getString(R.string.agent_notification_text_idle) }
        )
    }

    override fun onDestroy() {
        // 服务停了 ⇒ 仲裁器不能再拿这个执行器（否则会调到一个已销毁服务的引用）。
        // 正在执行的那一条由 RemoteCmdRunner 在应用级作用域里收尾（onResult 仍会回到仲裁器）。
        if (app.remoteCommandExec === remoteRunner) app.remoteCommandExec = null
        // 注销设备态观察者（服务销毁后不该再被 LiveData 持有）
        runCatching {
            app.bleClient.connectionState.removeObserver(deviceObserver)
            app.bleClient.deviceInfo.removeObserver(deviceObserver)
            app.bleClient.statusReply.removeObserver(deviceObserver)
        }

        loopJob?.cancel()
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "AgentService"
        private const val CHANNEL_ID = "cu_agent"
        private const val NOTIFICATION_ID = 0x6167      // "ag"
        private const val ACTION_PAUSE = "com.asurtr.cuso4__v1.action.AGENT_PAUSE"
        private const val EXTRA_CONTROLLER = "controller_masked"

        /**
         * 加入组 / 用户打开开关时调用（前台服务必须由前台时机启动）。
         * @param controllerMasked 控制者遮罩名（通知里要显示"正在允许谁控制我"）
         */
        fun start(context: Context, controllerMasked: String = "") {
            val intent = Intent(context, AgentService::class.java)
                .putExtra(EXTRA_CONTROLLER, controllerMasked)
            runCatching { context.startForegroundService(intent) }
                .onFailure { android.util.Log.w(TAG, "启动被控服务失败: ${it.message}") }
        }

        fun stop(context: Context) {
            runCatching { context.stopService(Intent(context, AgentService::class.java)) }
        }
    }
}
