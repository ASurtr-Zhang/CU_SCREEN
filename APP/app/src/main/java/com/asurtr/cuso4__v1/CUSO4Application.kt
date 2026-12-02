package com.asurtr.cuso4__v1

import android.app.Activity
import android.app.Application
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import com.asurtr.cuso4__v1.ble.BLEClient
import com.asurtr.cuso4__v1.ble.BLEConstants
import com.asurtr.cuso4__v1.ble.BLEConstants.CMD_ACK
import com.asurtr.cuso4__v1.ble.BLEConstants.CMD_ERASE_DONE
import com.asurtr.cuso4__v1.ble.BLEConstants.CMD_NACK
import com.asurtr.cuso4__v1.ble.BleFirmwarePairingPort
import com.asurtr.cuso4__v1.ble.ConnectionArbiter
import com.asurtr.cuso4__v1.ble.FileTransferManager
import com.asurtr.cuso4__v1.ble.FirmwarePairingPort
import com.asurtr.cuso4__v1.ble.ProtocolHelper
import com.asurtr.cuso4__v1.glasses.GlassesLatestCuTracker
import com.asurtr.cuso4__v1.glasses.GlassesQueuePort
import com.asurtr.cuso4__v1.glasses.GlassesSessionController
import com.asurtr.cuso4__v1.net.HandshakeGate
import com.asurtr.cuso4__v1.net.KeystoreAeadBox
import com.asurtr.cuso4__v1.net.HandshakeOutcome
import com.asurtr.cuso4__v1.net.PrefsHandshakeStore
import com.asurtr.cuso4__v1.net.PrefsTokenKv
import com.asurtr.cuso4__v1.net.ReleaseApi
import com.asurtr.cuso4__v1.net.ServerClient
import com.asurtr.cuso4__v1.net.SessionGuard
import com.asurtr.cuso4__v1.net.TokenVault
import com.asurtr.cuso4__v1.ui.activity.FeedbackActivity
import com.asurtr.cuso4__v1.util.BleDeviceGateway
import com.asurtr.cuso4__v1.util.CachePolicy
import com.asurtr.cuso4__v1.util.CuDownloader
import com.asurtr.cuso4__v1.util.CuEncoderThreadSettings
import com.asurtr.cuso4__v1.util.CuRelayDownloader
import com.asurtr.cuso4__v1.util.DeveloperMode
import com.asurtr.cuso4__v1.util.DeviceGateway
import com.asurtr.cuso4__v1.util.ImageProcessor
import com.asurtr.cuso4__v1.util.LocaleHelper
import com.asurtr.cuso4__v1.util.PreferenceHelper
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * 进程级单例容器: BLE 客户端、传输管理器、偏好设置, 以及缓存文件的登记与清理。
 *
 * 连接就绪后统一发起"状态 / 版本 / 存储容量 / 设备信息 (SN)"查询, 并按固件 0x2E 上报的档位做
 * **每台设备仅一次**的自动切档。
 *
 * V4.11.0 起还持有**服务器接入**的两个单例（[serverClient] / [handshakeGate]）并在启动时
 * 后台握手一次（**不挡启动**；失败只通知，本地功能一律照常）。
 */
class CUSO4Application : Application() {

    lateinit var bleClient: BLEClient
        private set
    lateinit var fileTransferManager: FileTransferManager
        private set

    /**
     * BLE 单连接槽的**统一仲裁器**（设备页重构 B0；需求 §5）。
     *
     * B0 只接状态回调（连接 / 断开 / 错误 / 传输会话开始结束），**不接 UI**（B1 再做）；
     * 组远控执行器也留到 B1（`AgentService` / `CmdExecutor` 接入），未接线时如实失败。
     */
    lateinit var connectionArbiter: ConnectionArbiter
        private set

    /**
     * **远控执行器**（B1b）：由 `AgentService` 在"允许被远程控制"服务存活时装入，
     * 服务销毁后置空。仲裁器只认这一个接缝 —— 服务没开时如实回
     * [ConnectionArbiter.RemoteResult.Failed]（设备异常），**绝不假装执行成功**。
     *
     * 为什么放在 Application：仲裁器是进程级单例，而执行器依赖前台服务才存在的 `CmdExecutor`
     * （幂等记账、组权限快照、下载器）。用可替换的进程级入口，比让仲裁器反向依赖 Service 干净。
     */
    @Volatile
    var remoteCommandExec: ConnectionArbiter.RemoteExecutor? = null

    /**
     * **配对/绑定操作端口**（配对模型 V2，固件 V7.0.0 起；契约 §3.3）。
     *
     * 生产实现 [BleFirmwarePairingPort] 依赖 [bleClient]，而它在 `onCreate` 里才创建，
     * 因此用 `by lazy`：首次「删除设备」时才装配，启动路径不多做事。
     * 「删除设备」= 先下发 0x12 sub=0x01（等 0x13 或 300ms）→ 断开 → 移除系统绑定 → 清本地记录。
     */
    val firmwarePairing: FirmwarePairingPort by lazy { BleFirmwarePairingPort(bleClient) }

    lateinit var preferenceHelper: PreferenceHelper
        private set

    /** APP 唯一的 HTTP 出口（基址留空 = 未接入，一个请求都不发） */
    lateinit var serverClient: ServerClient
        private set

    /**
     * **眼镜扩展"增量包"管理器**（E1b-1）：检测/下载/安装/更新/启用/卸载。
     * `by lazy`：不进控制页、不碰眼镜的用户完全不初始化（不注册广播、不发请求）。
     */
    val extManager: com.asurtr.cuso4__v1.extension.ExtManager by lazy {
        com.asurtr.cuso4__v1.extension.ExtManager(this)
    }

    /** 握手闸门（单飞 + 节流 + req 记账） */
    lateinit var handshakeGate: HandshakeGate
        private set

    /**
     * **登录门禁**（唯一判定"算不算正常登录"的地方）。
     *
     * 个人中心 / 组管理进页面前必须过它：未登录、令牌无效（`2001`）、账号被停用
     * （`2008`，含黑名单）都过不去；网络不可用时**不放行也不清会话**，如实提示"无法校验"。
     */
    lateinit var sessionGate: SessionGuard
        private set

    /**
     * 账号令牌的**唯一**加解密入口（进程内单例）。
     *
     * ⚠ 必须只有一份：`ServerClient` 发请求要用**解密后的明文**，
     * 而 SharedPreferences 里存的是 `v1:`+密文。曾经这里各建一份、并且把
     * `preferenceHelper.getAccountToken()`（密文）直接当令牌发出去 ⇒ 服务器一律回 `2001`
     * ⇒ 用户看到"登录刚成功就又过期"。**任何取令牌的地方都走 [TokenVault.load]。**
     */
    lateinit var tokenVault: TokenVault
        private set

    /** 应用级协程作用域（只在进程存活期内使用；启动握手、心跳等后台任务挂这里） */
    val appScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /**
     * **眼镜会话单例（P0）**：`by lazy`，构造只创建内存对象，不初始化 CXR-L SDK。
     *
     * 为什么必须懒加载：
     *  · 绝大多数用户没有 Rokid 眼镜；`CxrSessionManager.getInstance()` 会 bind AI App，
     *    不该放进 `onCreate`（V2 §14 D10）；
     *  · 首次访问发生在“眼镜”入口/开发者流程，而不是启动路径。
     *
     * 这里用显式 `lazy` 委托 + [glassesOrNull]：`MainActivity` 只有确实发起过眼镜流程
     * （P0 的 debug 入口 / P1 的卡片）才触碰它，正常启动不会创建。
     */
    private val glassesLazy = lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        GlassesSessionController.create(this)
    }

    val glasses: GlassesSessionController by glassesLazy

    /** 已经装配过眼镜会话才返回，**不会触发懒初始化**（供授权回传/权限回传转发）。 */
    internal fun glassesOrNull(): GlassesSessionController? =
        if (glassesLazy.isInitialized()) glassesLazy.value else null

    /**
     * P2：眼镜 → 现有图片页队列的端口（`MainActivity` 装入/清空）。
     *
     * 用 `@Volatile` 而不是 final 字段：端口依赖 Activity 作用域的 `ImageQueueViewModel`，
     * Activity 销毁即置空（眼镜拍照会提示“请打开 APP 后再拍照”，不会把照片丢进废队列）。
     */
    @Volatile
    var glassesQueuePort: GlassesQueuePort? = null

    /**
     * P5c：**语音分发进行中**（置 true 时图片页的 `eraseCompleted` 自动发送观察者让路）。
     *
     * 为什么需要：语音分发走 `BleDeviceGateway.playCu`（擦除 → 0x2C → 传输），
     * 而图片页若恰好存在，它的 `eraseCompleted` 观察者也会在同一帧启动一次发送 ——
     * 同一次擦除会发两份文件。这个进程级标记只让图片页那条**自动**路径跳过本次；
     * 用户手动点“发送”不受影响。
     */
    @Volatile
    var voiceDispatchActive: Boolean = false

    /**
     * P2 R1：最近一次**成功生成**的 `.cu`（文件存在 + 大小 > 0 才更新）。
     *
     * 懒加载：与 [glasses] 一样，没有眼镜用户不会创建。
     */
    private val glassesLatestCuLazy = lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        GlassesLatestCuTracker()
    }

    val glassesLatestCu: GlassesLatestCuTracker by glassesLatestCuLazy

    /**
     * 握手事件（一次性）：界面 observe 它来弹"连不上服务器（原因），本地功能不受影响"。
     * 用 [onHandshakeShown] 消费，避免界面重建时重复弹（与 `autoTierEvent` 同因同治）。
     */
    private val _handshakeEvent = MutableLiveData<HandshakeOutcome?>()
    val handshakeEvent: LiveData<HandshakeOutcome?> = _handshakeEvent

    fun onHandshakeShown() {
        if (_handshakeEvent.value != null) _handshakeEvent.value = null
    }

    /**
     * 握手 / 更新查询要上报的设备 **SN（单数）**：服务器据此推出厂库里的变体，
     * 决定"该给这台设备发哪个变体的固件"（P32 起 `fw_update` 按变体分发）。
     *
     * 没连设备 ⇒ null ⇒ **服务器不下发固件更新**（两个变体的包不同，宁可不说也不给错包）。
     */
    var handshakeSnProvider: () -> Long? = { runCatching { deviceGateway.heldSn() }.getOrNull() }

    /**
     * 本 APP 的**型号 code**（服务器 `products.code`）。
     *
     * 服务器 P32 起：APP 包**按型号**取（`class=app` 要 `product`），缺了它握手与
     * "检查更新"都拿不到 `app_update` —— 这是"说不清就不发"的口径，不是缺陷。
     */
    val productCode: String = ReleaseApi.PRODUCT_CUSO4

    /**
     * 被控端执行器要用的**设备能力接缝**（真机实现 = 既有 BLE 回路）。
     * 抽成接口是为了让"错误码映射"能在 JVM 单测里穷举（见 `CmdExecutorTest`）。
     */
    lateinit var deviceGateway: DeviceGateway
        private set

    /**
     * `.cu` 云端下载器（P4 接上；为 null 时执行器对 `kind=5` 如实回失败，
     * **绝不假装成功**）。
     */
    var cuDownloader: CuDownloader? = null

    /** 最近一次从设备读到的固件版本（`major.minor`；没读到就是 null ⇒ 握手不带 `fw_ver`） */
    @Volatile
    private var lastFwVersion: String? = null

    /** 固件版本（只读给界面用：帮助与反馈的设备信息里要带上它） */
    val lastFwVersionOrNull: String? get() = lastFwVersion

    /**
     * 最近日志的环形缓冲（**只在本机内存里**，最多 [LOG_RING_CAPACITY] 行）。
     *
     * 为什么要有它：`BLEClient.logMessages` 只有"最后一条"（LiveData 不是缓冲区），
     * 而"帮助与反馈"要附上**最近一段**日志。这里抄一份环形缓冲，
     * 且**只在用户主动提交反馈时**才会被读出去（见 `FeedbackActivity.logLinesProvider`）。
     */
    private val logRing = java.util.concurrent.ConcurrentLinkedDeque<String>()

    val logBuffer: List<String> get() = logRing.toList()

    private fun appendLog(line: String) {
        logRing.addLast(line)
        while (logRing.size > LOG_RING_CAPACITY) logRing.removeFirst()
    }


    // ── 崩溃留证据（V4.11.12） ──

    /** 上次崩溃的留存文件（进程一死，日志环就没了，只有文件能活到下一次启动） */
    private val crashFile: java.io.File get() = java.io.File(filesDir, CRASH_FILE_NAME)

    /**
     * 装上"未捕获异常 → 留下栈"的处理器。
     *
     * 为什么必须有它：用户报"闪退"时我们手里**什么都没有** —— logcat 过后就清，
     * 日志环随进程一起消失；没有栈就只能猜着改，那是最贵的修法。
     *
     * 规则：先写日志环（同进程内后续提交的反馈会带上它）→ 再落文件（跨进程，下次启动读回）
     * → 最后**照旧交给系统默认处理器**（系统弹窗、tombstone 一个不少，我们只是多留一份证据）。
     * 处理器内部全程 `runCatching` —— 它自己绝不能再抛。
     */
    private fun installCrashLogger() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching {
                val trace = android.util.Log.getStackTraceString(error)
                appendLog("★崩溃 ${error.javaClass.name}: ${error.message}\n$trace")
                crashFile.writeText(
                    "time=${System.currentTimeMillis()}\nthread=${thread.name}\n$trace"
                )
            }
            previous?.uncaughtException(thread, error)
        }
    }

    /**
     * 上次崩溃的栈读回日志环：让用户**事后**提交"帮助与反馈"（勾选"附带日志"）时，
     * 那份日志里带着上次的崩溃栈 —— 否则"闪退"类反馈永远只有一句"它闪退了"。
     */
    private fun restoreLastCrashLog() {
        runCatching {
            if (!crashFile.isFile) return@runCatching
            val text = crashFile.readText()
            if (text.isBlank()) return@runCatching
            appendLog("以下为**上次运行时的崩溃**记录（本次启动已恢复，便于随反馈提交）：")
            text.lineSequence().forEach { appendLog(it) }
        }
    }

    /**
     * 已登记但未导出的临时文件 (裁剪缓存 / 生成的 .cu)。
     *
     * **必须线程安全**（V4.9.13）：生成任务在 IO 线程上登记它自己的输出文件与落盘帧缓存
     * （`CuFileGenerator` 的 `onTempFile` 回调），而缓存清理在主线程读它 ——
     * 普通 `HashSet` 在这种并发读写下的行为是未定义的。
     */
    val tempFiles: MutableSet<String> = java.util.Collections.synchronizedSet(mutableSetOf<String>())

    /** 已导出给用户、不再随缓存清理删除的文件（同样可能跨线程读写） */
    val exportedFiles: MutableSet<String> = java.util.Collections.synchronizedSet(mutableSetOf<String>())

    /**
     * "新设备连接 → 自动切换生成档位" 事件。
     *
     * 规则:
     *   · 连接就绪后发 CMD=0x2D, 等 CMD=0x2E, 超时 [BLEConstants.STORAGE_QUERY_TIMEOUT_MS];
     *   · 档位**只认 0x2E 的 tier_code**, 不做 Flash 容量或序列号推断;
     *   · 超时未上报 → 保持用户当前选择, 不改动任何东西;
     *   · **仅当"本次连接 MAC ≠ lastAutoTierMac"时切换一次**: 同一台设备再次连接不覆盖
     *     用户手选; 用户手动改档会清空该记录 (见 ImageQueueViewModel.setGenTier)。
     * UI 侧 observe 本 LiveData, 调用 ViewModel.applyAutoTier() 并提示用户。
     */
    private val _autoTierEvent = MutableLiveData<BLEConstants.GenTier?>()
    val autoTierEvent: LiveData<BLEConstants.GenTier?> = _autoTierEvent

    /**
     * 消费掉"自动切档"事件（一次性）。
     *
     * 与 `ImageQueueViewModel.onMessageShown()` 同因同治：`MutableLiveData` 会在界面重新观察
     * （切 Tab / 转屏 / Fragment 重建）时把最后一个值再投递一次，不消费就会**反复弹同一个 Toast**。
     */
    fun onAutoTierShown() {
        if (_autoTierEvent.value != null) _autoTierEvent.value = null
    }

    private var activityCount = 0

    override fun onCreate() {
        super.onCreate()
        instance = this
        LocaleHelper.applyLocale(this)
        bleClient = BLEClient(this)
        fileTransferManager = FileTransferManager(bleClient)
        preferenceHelper = PreferenceHelper(this)
        // B2b：开发者模式（默认关闭，版本号 7 连击切换）；全局可观察状态在进程启动时载入
        DeveloperMode.init(this)
        CuEncoderThreadSettings.init(PreferenceHelper(this).isEncoderMultiThread())

        // ── B0 连接仲裁：所有 BLE 使用者共用一条链路（UI 接线留 B1） ──
        connectionArbiter = ConnectionArbiter(
            connectAction = ::connectBleForArbiter,
            disconnectAction = { bleClient.disconnect() },
            // B1：远控结束"回到第一个本地设备"用本地配对记录（最近使用在前）。
            // provider 在仲裁器锁内被读，只做内存缓存读 + map（SharedPreferences 已常驻内存）。
            localDeviceMacs = { preferenceHelper.loadPairedDevices().map { it.mac } },
            // 远控执行链路：`AgentService` 创建 CmdExecutor 后把 RemoteCmdRunner 装到这里
            // （B1b）。服务未开启/已销毁 ⇒ 如实回报设备异常，绝不假装成功。
            remoteExecutor = ConnectionArbiter.RemoteExecutor { command, onResult ->
                val runner = remoteCommandExec
                if (runner == null) {
                    onResult(
                        ConnectionArbiter.RemoteResult.Failed(
                            "被控服务未开启：远控执行器未接线（B1b）",
                            deviceError = true
                        )
                    )
                } else {
                    runner.execute(command, onResult)
                }
            }
        )
        // 传输会话（擦除 → 0x2C → 文件头 → 数据 → 终态）是仲裁器唯一的"传输中"信号源
        fileTransferManager.onTransferSessionChanged = { active ->
            if (active) connectionArbiter.notifyTransferStarted()
            else connectionArbiter.notifyTransferFinished()
        }

        // 启动清理: 旧升级包 / 上一轮遗留的裁剪缓存 / 旧生成文件 / 预览副本
        cleanupOnStartup()

        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
                activityCount++
            }

            override fun onActivityDestroyed(activity: Activity) {
                activityCount--
                if (activityCount <= 0) cleanupTempFiles()
            }

            override fun onActivityStarted(activity: Activity) {}
            override fun onActivityResumed(activity: Activity) {}
            override fun onActivityPaused(activity: Activity) {}
            override fun onActivityStopped(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
        })

        bleClient.frameHandler = BLEClient.FrameHandler { cmd, data ->
            when (cmd) {
                CMD_ACK, CMD_NACK, CMD_ERASE_DONE -> fileTransferManager.processFrame(cmd, data)
            }
        }

        // E02: GATT 写回调丢失 ⇒ 传输必须收敛为失败，而不是永远停在"传输中"
        bleClient.onWriteTimeout = {
            // 先通知仲裁器（远控执行中要立刻回"异常"；本地传输中等 FileTransferManager 收敛）
            connectionArbiter.notifyError("BLE 写入超时")
            fileTransferManager.onLinkWriteTimeout()
        }

        // E12: 设备断链 ⇒ 传输同样必须收敛为 ERROR（否则擦除等待会一直挂到 1162s 兜底超时）
        // B0: 同时把连接/断开交给仲裁器（UI 不接线，B1 直接 observe 仲裁器状态）
        bleClient.connectionState.observeForever { state ->
            when (state) {
                BLEClient.ConnectionState.Connected ->
                    connectionArbiter.notifyConnected(bleClient.getLastConnectedMac())

                BLEClient.ConnectionState.Disconnected -> {
                    fileTransferManager.onLinkDisconnected()
                    connectionArbiter.notifyDisconnected()
                }

                BLEClient.ConnectionState.Connecting -> Unit
            }
        }

        // BLE 异常：就绪前失败（MTU 协商失败/过小、连接超时）要能收敛远控，不能只停在日志
        bleClient.connectFailure.observeForever { failure ->
            if (failure != null) connectionArbiter.notifyError("BLE 连接失败: ${failure.name}")
        }

        setupServer()

        // 启动握手：后台跑，**不挡启动**；失败只投到 handshakeEvent（界面弹一次后继续本地功能）
        appScope.launch {
            runCatching { ensureHandshake(force = false) }
                .onFailure { Log.w(TAG, "启动握手异常（已忽略，本地功能不受影响）", it) }
        }

        bleClient.onConnectedReady = {
            handler.postDelayed({
                if (!bleClient.isConnected()) return@postDelayed
                // 查询顺序: 状态 → 版本 → 容量 → SN/存储信息 (0x33 用于四重校验与显示)
                bleClient.write(ProtocolHelper.makeQueryStatus())
                bleClient.write(ProtocolHelper.makeQueryFwVersion())
                bleClient.queryStorageArea()
                bleClient.queryDeviceInfo()
                bleClient.log("已自动查询设备状态、固件版本、存储容量和 SN 信息")
                scheduleAutoTierSwitch()
            }, CONNECT_READY_DELAY_MS)
        }
    }

    /**
     * 仲裁器 → `BLEClient` 的连接动作（B0 唯一新增的 BLE 动作入口，UI 不接线）。
     *
     * 失败必须回报仲裁器，否则远控会停在 `CONNECTING`：`BLEClient.connect()` 返回 false
     * 只表示"没就绪"，它自己会 post 断连；这里补一条异常让远控**立刻**回"设备异常"，
     * 而不是等一个可能不会来的状态变化。
     */
    private fun connectBleForArbiter(mac: String) {
        val device = bleClient.getRemoteDevice(mac)
        if (device == null) {
            bleClient.log("连接失败：无效设备地址 $mac")
            connectionArbiter.notifyError("无效设备地址")
            return
        }
        appScope.launch(Dispatchers.IO) {
            val ok = runCatching { bleClient.connect(device) }
                .onFailure { connectionArbiter.notifyError("BLE 连接异常: ${it.message ?: "未知错误"}") }
                .getOrDefault(false)
            if (!ok) connectionArbiter.notifyError("BLE 连接未就绪")
        }
    }

    // ══════════════════════════════════════════════════════════════════════
    // 服务器接入（V4.11.0；口径见 DESIGN_账号与组管理_V1.md §6 / §10）
    // ══════════════════════════════════════════════════════════════════════

    /**
     * 装好 [serverClient] 与 [handshakeGate]，并**后台**跑一次启动握手。
     *
     * 三条口径：
     *  1. **不挡启动** —— 握手在 [appScope] 里跑，界面立即可用；
     *  2. **失败只通知** —— 结果投到 [handshakeEvent]，界面弹一次提示后继续本地功能；
     *  3. **未接入 ≠ 网络故障** —— 基址留空时连请求都不发，文案是"服务器未接入"。
     */
    private fun setupServer() {
        // 令牌必须先解密再发（存档里是 v1:密文；直接发密文 = 每个认证请求都被判 2001）
        tokenVault = TokenVault(KeystoreAeadBox(), PrefsTokenKv(preferenceHelper))
        // 崩溃记录要**最早**装上：晚一步就可能漏掉启动期的崩溃
        installCrashLogger()
        restoreLastCrashLog()

        serverClient = ServerClient(
            // [dev] 台架 OTA 联调：debug 构建可用 -PdevServerBaseUrl 指向本机 mock 服务器。
            baseUrl = ServerClient.resolveBaseUrl(BuildConfig.DEV_SERVER_BASE_URL),
            tokenProvider = { tokenVault.load() },
            clientIdProvider = { preferenceHelper.getClientId() },
            // 唯一 HTTP 出口的日志：**同时**写 Logcat 与环形缓冲。
            // 后者就是"帮助与反馈"附带给我们的那份日志（FeedbackActivity.logLinesProvider 读它），
            // 失败日志里的 `req_id` 靠它才能把用户截图对到服务器日志的同一行。
            debugLog = { msg -> appendLog(msg) }
        )
        // 登录门禁：个人中心 / 组管理必须先过它（口径见 `DESIGN_账号与组管理_V1.md` §4.2）。
        // ⚠ 这一段的赋值**绝不能丢**：`lateinit` 不赋值编译期不报错，只会在用户点进个人中心时
        //   抛 UninitializedPropertyAccessException（V4.11.12 就栽在这里，见台账）。
        //   守卫测试 `AppWiringTest` 会盯着"每个 lateinit 都有赋值点"。
        sessionGate = SessionGuard(
            client = serverClient,
            vault = tokenVault,
            onInvalidate = {
                // 只清"联网缓存"：资料 / 我的设备 / 组。本地队列、预设、文本规格一件不动。
                preferenceHelper.setProfileJson(null)
                preferenceHelper.setDevicesCacheJson(null)
                preferenceHelper.setGroupCacheJson(null)
            }
        )
        handshakeGate = HandshakeGate(
            client = serverClient,
            store = PrefsHandshakeStore(preferenceHelper) { tokenVault.load() != null },
            appVer = { BuildConfig.APP_VERSION },
            fwVer = { lastFwVersion },
            sn = { handshakeSnProvider() },
            product = { productCode }
        )
        // 固件版本用于握手的 fw_ver（服务器据此判断要不要推固件升级）；读到就记下来
        bleClient.fwVersionReply.observeForever { data ->
            runCatching {
                val payload = if (data.size > FRAME_HEADER_SIZE) {
                    data.copyOfRange(FRAME_HEADER_SIZE, data.size)
                } else {
                    return@runCatching
                }
                val reply = ProtocolHelper.parseFwVersionReply(payload)
                lastFwVersion = "${reply.major}.${reply.minor}"
            }
        }

        // 被控端执行器的设备能力（真机实现 = 既有 BLE 回路；单测用假实现）
        deviceGateway = BleDeviceGateway(bleClient, fileTransferManager)

        // `.cu` 云端下载（P4）：被控端收到 kind=5 时从这里取文件，再走既有传输回路
        cuDownloader = CuRelayDownloader(serverClient)

        // 日志环形缓冲（供"帮助与反馈"附带最近日志；只有用户主动提交时才被读走）
        bleClient.logMessages.observeForever { line -> runCatching { appendLog(line) } }
        // 接线点唯一：把"日志从哪来"告诉反馈页（它自己只负责把行交给 Diagnostics 脱敏）
        FeedbackActivity.logLinesProvider = { logBuffer }
    }

    /**
     * 跑一次握手（`force = true` 用于"点任何联网功能前先重新握手"）。
     * 结果同时投给 [handshakeEvent]（仅失败时弹提示）。
     */
    suspend fun ensureHandshake(force: Boolean = true): HandshakeOutcome {
        val outcome = handshakeGate.handshake(force)
        // 投递条件：**有东西要给用户看就投**。
        //  · Failed：弹一次失败原因（本地功能照常）；
        //  · ClientTooOld：提示建议升级；
        //  · Ok：`fresh` 里有设备归属变动 / 入组请求 / 更新提示时必须派发
        //    —— 以前只在"连不上"时投，于是 Ok 带回来的 `group_join_req`、
        //    `fw_update`、`app_update` 三条**永远到不了用户**（服务器还一直重发）。
        if (!outcome.reachable ||
            outcome is HandshakeOutcome.ClientTooOld ||
            outcome.freshOrEmpty.isNotEmpty()
        ) {
            _handshakeEvent.postValue(outcome)
        }
        return outcome
    }

    /**
     * "允许被远程控制"开关变化时的统一处理（服务里的 [暂停接收] 会回调它）。
     *
     * 口径（已裁决）：**加入组时自动开、退出组时自动关**；用户手动关 = 停服务。
     * 关了之后服务器不再派发（指令回 `4009`），本地也立刻停止取件。
     *
     * ⚠ 这里曾经还往一条 `agentEnabledEvent` LiveData `postValue(enabled)` 投递过
     *   （"界面据此更新开关与说明文案"）。那条 LiveData **只有 post、全仓没有任何 observe**
     *   ⇒ 投出去的值永远没人看，是一份"看起来在通知界面"的假接线。已删除：
     *   开关的唯一状态源是 `PreferenceHelper.isAgentEnabled()`，
     *   界面改动自己知道、`GroupViewModel` 改完也会刷新，不需要第三条通路。
     */
    fun onAgentEnabledChanged(enabled: Boolean) {
        preferenceHelper.setAgentEnabled(enabled)
    }

    // ══════════════════════════════════════════════════════════════════════
    // 自动切档 (仅一次 / 设备)
    // ══════════════════════════════════════════════════════════════════════

    /** 轮询等待 0x2E; 断开连接或超时即停止 (不会无限自旋) */
    private fun scheduleAutoTierSwitch() {
        autoTierRunnable?.let { handler.removeCallbacks(it) }
        val mac = bleClient.getLastConnectedMac()
        val startMs = System.currentTimeMillis()

        val poller = object : Runnable {
            override fun run() {
                if (!bleClient.isConnected()) return

                // 档位唯一来源: 固件 0x2E 实测上报的 tier_code (严格校验后已解析成 GenTier)
                val reply = bleClient.lastStorageReply
                val tier = reply?.tier
                if (tier == null) {
                    if (System.currentTimeMillis() - startMs < BLEConstants.STORAGE_QUERY_TIMEOUT_MS) {
                        handler.postDelayed(this, AUTO_TIER_POLL_MS)
                    } else {
                        bleClient.log("未收到设备档位应答，保持当前生成档位")
                    }
                    return
                }

                if (mac != null && mac == preferenceHelper.getLastAutoTierMac()) {
                    bleClient.log("本设备已自动切过档，保持当前选择 (${preferenceHelper.getGenTier().label})")
                    return
                }

                preferenceHelper.setGenTier(tier)
                preferenceHelper.setLastAutoTierMac(mac)
                bleClient.log("已按新设备自动切换生成档位: ${tier.label} (固件上报)")
                _autoTierEvent.postValue(tier)
            }
        }
        autoTierRunnable = poller
        handler.postDelayed(poller, AUTO_TIER_POLL_MS)
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= TRIM_MEMORY_UI_HIDDEN) cleanupTempFiles()
        // 内存吃紧时把缩略图内存缓存也放掉 (重新从缓存文件解码即可, 不丢数据)
        if (level >= TRIM_MEMORY_RUNNING_LOW) ImageProcessor.clearThumbnailCache()
    }

    /** 用户点"清理缓存"时调用: 清理并返回释放的字节数 */
    fun clearAllCache(): Long = sweepCache(countBytes = true)

    /** 当前缓存占用 (供界面显示"清理前共 xx") */
    fun cacheSizeBytes(): Long = cacheDir.walkTopDown().filter { it.isFile }.sumOf { it.length() }

    /** 清理可回收的临时产物 (退出界面 / 内存吃紧时调用) */
    private fun cleanupTempFiles() {
        sweepCache(countBytes = false)
    }

    /** 主动回收一次可回收的缓存 (队列清空 / 生成文件被替换后调用, 不等系统触发) */
    fun sweepUnusedCache() {
        sweepCache(countBytes = false)
    }

    /**
     * 缓存清理的**唯一实现** (启动 / 内存吃紧 / 退出界面 / 用户点"清理缓存"都走这里)。
     *
     * 保护名单 (绝不删):
     *   · 会话内登记的临时文件与已导出文件 (tempFiles / exportedFiles);
     *   · **当前队列引用的裁剪缓存** —— 重启后 tempFiles 是空的, 只能从持久化的队列反推,
     *     否则会把队列缩略图的源文件删掉 (缩略图全变占位图);
     *   · **最新一份生成的 .cu** —— 预览页与"发送"随时可能用到。
     * 清理对象: 根目录下 `cuso4_*` / `crop_*` / `*.cu`、`crops/` 里没被引用的裁剪、`apks/` 里的升级包。
     * 旧版本升级包与"反复重新生成"堆积的 .cu 是这里释放空间的大头。
     *
     * @param countBytes true 时累加被删除文件的大小 (供"清理缓存"提示)
     */
    private fun sweepCache(countBytes: Boolean): Long {
        val protectedPaths = protectedCachePaths()
        var freed = 0L

        cacheDir.listFiles()?.forEach { file ->
            if (file.isDirectory) {
                freed += sweepSubDir(file, protectedPaths, countBytes)
            } else if (CachePolicy.isSweepableTopLevel(file.name) &&
                !protectedPaths.contains(file.absolutePath)
            ) {
                if (countBytes) freed += file.length()
                file.delete()
            }
        }

        // 登记表只留仍存在的路径, 避免会话内越攒越多的死路径
        tempFiles.removeAll { !File(it).exists() }
        exportedFiles.removeAll { !File(it).exists() }
        return freed
    }

    /** 子目录清理: `crops/` 只删没被引用的裁剪; `apks/` 全清 (升级包只在安装那一刻需要) */
    private fun sweepSubDir(dir: File, protectedPaths: Set<String>, countBytes: Boolean): Long {
        val sweepable: (String) -> Boolean = when (dir.name) {
            CachePolicy.CROP_DIR -> CachePolicy::isSweepableCrop
            CachePolicy.APK_DIR -> { _ -> true }
            else -> return 0L
        }
        var freed = 0L
        dir.listFiles()?.forEach { file ->
            if (!file.isFile || !sweepable(file.name)) return@forEach
            if (protectedPaths.contains(file.absolutePath)) return@forEach
            if (countBytes) freed += file.length()
            file.delete()
        }
        return freed
    }

    /** 受保护的缓存路径: 队列引用 + 已登记 / 已导出 + 最新一份生成文件 */
    private fun protectedCachePaths(): Set<String> {
        val protected = mutableSetOf<String>()
        protected.addAll(tempFiles)
        protected.addAll(exportedFiles)
        protected.addAll(
            CachePolicy.queueReferencedPaths(
                preferenceHelper.loadImageQueue().map { it.uri.toString() }
            )
        )
        newestGenerated()?.let { protected.add(it.absolutePath) }
        return protected
    }

    /** 最新一份生成的 .cu (没有则 null) —— 预览页与缓存保护都以它为准 */
    fun newestGenerated(): File? =
        cacheDir.listFiles { f -> f.isFile && CachePolicy.isGenerated(f.name) }
            ?.maxByOrNull { it.lastModified() }

    /**
     * [D27] 候选生成文件（新 → 旧）。
     *
     * 「取消生成」/写盘中断会留下**半截 .cu**（magic 还是 0），它按修改时间会成为
     * "最新一份"，预览页"载入最新生成"就会报「文件打不开 / magic 0x00000000」。
     * 预览页改为在这份候选里取第一份 magic 合法的文件，并把残片删掉。
     */
    fun generatedCandidatesNewestFirst(): List<File> =
        cacheDir.listFiles { f -> f.isFile && CachePolicy.isGenerated(f.name) }
            ?.sortedByDescending { it.lastModified() } ?: emptyList()

    /**
     * 生成成功后立刻淘汰旧的生成文件, 只保留 [keep]。
     *
     * 反复改档位 / 倍速重新生成时, 每次都会留下一份 115KB~31MB 的文件;
     * 只等缓存清理的话中途可能已经堆了几百 MB。
     */
    fun keepOnlyGenerated(keep: File?) {
        val candidates = cacheDir.listFiles { f -> f.isFile && CachePolicy.isGenerated(f.name) }
            ?.map { it.absolutePath } ?: return
        CachePolicy.selectStaleGenerated(candidates, keep?.absolutePath).forEach { path ->
            File(path).delete()
            tempFiles.remove(path)
            exportedFiles.remove(path)
        }
    }

    /** 启动清理: 放在后台线程, 目录遍历与删除不该卡住首帧 */
    private fun cleanupOnStartup() {
        Thread {
            try {
                File(cacheDir, CachePolicy.PREVIEW_OPENED).delete()
                sweepCache(countBytes = false)
            } catch (e: Exception) {
                Log.w(TAG, "启动缓存清理失败", e)
            }
        }.start()
    }

    /** 登记一个临时文件 (由缓存清理统一回收) */
    fun registerTempFile(path: String) {
        if (path.isNotEmpty()) tempFiles.add(path)
    }

    /** 标记为已导出: 从临时集合移出, 之后不再被缓存清理删除 */
    fun markExported(path: String) {
        tempFiles.remove(path)
        exportedFiles.add(path)
    }

    /** 为裁剪缓存生成一个不会重名的输出路径 */
    fun generateCropCachePath(): File {
        val dir = File(cacheDir, "crops")
        // 同名文件会顶掉目录, 使 mkdirs 静默失败, 之后每次写入都报 "Not a directory" —— 先清掉
        if (dir.exists() && !dir.isDirectory) dir.delete()
        dir.mkdirs()
        return File(dir, "crop_${System.currentTimeMillis()}_${(Math.random() * 10000).toInt()}.jpg")
    }

    companion object {
        private const val TAG = "CUSO4Application"

        lateinit var instance: CUSO4Application
            private set

        /** 连接就绪到发起查询之间的缓冲 (等 GATT 稳定) */
        private const val CONNECT_READY_DELAY_MS = 500L
        /** 等待 0x2E 的轮询间隔 */
        private const val AUTO_TIER_POLL_MS = 200L
        /** 协议帧头长度 (payload 从第 6 字节开始) */
        private const val FRAME_HEADER_SIZE = 6

        /** 日志环形缓冲的容量（最近 500 行足够定位问题，且不会把内存撑起来） */
        private const val LOG_RING_CAPACITY = 500

        /** 上次崩溃的留存文件名（内容会被下一次启动读回日志环） */
        private const val CRASH_FILE_NAME = "crash-last.txt"

        private val handler = Handler(Looper.getMainLooper())

        /** 自动切档轮询任务 (重连时先移除上一次的, 避免多轮轮询叠加) */
        private var autoTierRunnable: Runnable? = null
    }
}
