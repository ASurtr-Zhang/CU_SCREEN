package com.asurtr.cuso4__v1.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import android.util.Log
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import com.asurtr.cuso4__v1.ble.BLEConstants.CHAR_NOTIFY_UUID
import com.asurtr.cuso4__v1.ble.BLEConstants.CHAR_WRITE_UUID
import com.asurtr.cuso4__v1.ble.BLEConstants.CMD_BATTERY_REPLY
import com.asurtr.cuso4__v1.ble.BLEConstants.CMD_DEVICE_INFO_REPLY
import com.asurtr.cuso4__v1.ble.BLEConstants.CMD_DEVICE_RESET_REPLY
import com.asurtr.cuso4__v1.ble.BLEConstants.CMD_ERROR_REPORT
import com.asurtr.cuso4__v1.ble.BLEConstants.CMD_EVENT_REPORT
import com.asurtr.cuso4__v1.ble.BLEConstants.CMD_FW_VERSION_REPLY
import com.asurtr.cuso4__v1.ble.BLEConstants.CMD_NACK
import com.asurtr.cuso4__v1.ble.BLEConstants.CMD_PAIRING_REPLY
import com.asurtr.cuso4__v1.ble.BLEConstants.CMD_STATUS_REPLY
import com.asurtr.cuso4__v1.ble.BLEConstants.CMD_STATS_REPLY
import com.asurtr.cuso4__v1.ble.BLEConstants.CMD_STORAGE_REPLY
import com.asurtr.cuso4__v1.extension.ExtHostState
import com.asurtr.cuso4__v1.ble.BLEConstants.CMD_SIGNAL_BOOST_REPLY
import com.asurtr.cuso4__v1.ble.BLEConstants.DEVICE_NAME_PREFIX
import com.asurtr.cuso4__v1.ble.BLEConstants.PAIRING_BOND_TIMEOUT_MS
import com.asurtr.cuso4__v1.ble.BLEConstants.RECONNECT_DELAY_MS
import com.asurtr.cuso4__v1.ble.BLEConstants.RECONNECT_MAX_ATTEMPTS
import com.asurtr.cuso4__v1.ble.BLEConstants.SERVICE_UUID
import com.asurtr.cuso4__v1.ble.BLEConstants.TARGET_MTU
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine

/**
 * 单设备的 BLE 连接管理器: 扫描 / 连接 / 收包分发 / 写队列 / 断线重连。
 *
 * 线程约定: 状态类字段 (连接状态、最近一次 0x2E 应答) 都带 `@Volatile`,
 * 因为 GATT 回调不保证在主线程; 而 `_xxx` LiveData 只通过 postValue 更新,
 * **不要把 LiveData 当作同步读取的状态源**, 需要同步判断时用 [isConnected] 等函数。
 */
class BLEClient(private val context: Context) {

    companion object {
        private const val TAG = "BLEClient"
        private const val CONNECT_TIMEOUT_MS = 10_000L
        /** 重连定时器的唯一 token: 用它 removeCallbacksAndMessages 才能保证只有一次待执行的重连 */
        private val RECONNECT_TOKEN = Any()
        /** BLE 规范默认 MTU（未协商成功时本机 ATT 层的实际值） */
        const val DEFAULT_MTU = 23
        /** 协商到的 MTU 再小, 也保证至少能发这么多字节 (BLE 默认 MTU 23 → payload 14) */
        private const val MIN_PAYLOAD_SIZE = 14

        /**
         * **可用连接**的最小 ATT MTU。
         *
         * 文件头帧 = 6B 帧头 + 16B 载荷 = **22B**，ATT 通知/写载荷上限 = MTU − 3
         * ⇒ 至少要 MTU 25 才发得出；`0x33` 的 16B 应答同理。这里取 **27** 是为了再留
         * 2B 余量（也覆盖 `0x2E` 10B + 6B 头等所有既有帧），而不是卡在数学下界上。
         *
         * MTU < 27 时连接**直接判失败**（见 [onMtuChanged]）：继续"连上但发不出文件头"
         * 只会让用户看到传输永远 0%，比明确报错更糟。
         */
        const val MIN_USABLE_MTU = 27

        /**
         * 单次 GATT 写的超时（ms）。
         *
         * 数值理由：连接间隔 10~25ms（固件 `BLE_CONN_MIN_INT/MAX_INT`），一次 ATT 写回调
         * 正常 <100ms；1s ≈ 40~100 个连接事件仍无回调，基本可判"回调丢失/链路僵死"。
         * 不取 300ms：部分机型在连接参数切换或省电调度下回调整体延迟可达数百 ms，
         * 过早判死会把正常写误伤成链路故障。
         */
        private const val WRITE_TIMEOUT_MS = 1_000L

/**
 * [V4.11.27] Write Without Response 流水线深度。
 *
 * 以前是"一次一帧 + 等 onCharacteristicWrite 回调再发下一帧"，实测每个连接事件
 * 只能发 1 包（~15.9KB/s）。WWR 本身允许多帧在途：这里一次投递最多 N 帧，
 * 回调只用来释放槽位；控制器/协议栈队列满时 writeCharacteristic 返回 false，
 * 就把该帧放回队首、等回调再续投。N=6 是台架折中（够吃满 7.5ms 间隔，
 * 又不会把手机控制器队列顶爆导致丢包）。
 */
private const val MAX_IN_FLIGHT_WRITES = 6

/** 吞吐日志窗口（ms）。 */
private const val THROUGHPUT_LOG_WINDOW_MS = 2_000L

        /**
         * 按**实际协商 MTU** 算单帧 payload 上限（纯函数，JVM 单测直接钉住）。
         *
         * 公式 = min(238, MTU − 3(ATT头) − 6(帧头))；`mtu <= 0`（尚未协商）按默认
         * MTU 23 算 ⇒ **14**，绝不回落到 238 —— 否则 MTU 降到 23/185 时整帧会被
         * ATT 层直接拒绝，表现就是"能连不能传"。
         */
        fun payloadSizeForMtu(mtu: Int): Int {
            val effectiveMtu = if (mtu <= 0) DEFAULT_MTU else mtu
            return minOf(
                BLEConstants.MAX_APP_DATA,
                effectiveMtu - 3 - BLEConstants.HEADER_SIZE
            ).coerceAtLeast(MIN_PAYLOAD_SIZE)
        }

        /** MTU 是否足够承载本工程的帧（< 27 一律视为不可用连接） */
        fun isMtuUsable(mtu: Int): Boolean = mtu >= MIN_USABLE_MTU

        /**
         * 已绑定设备重连时"**被对端拒绝**（3s 内被终止/鉴权失败）"的纯判定（配对契约 §3.2 第 4 条）。
         *
         * 场景：设备已被另一台手机认领（bond_count>0 且不是本机）时，本机残留的系统绑定
         * 在链路建立后**无法完成加密** —— 已认领固件连接后会主动发 Security Request 要求加密，
         * 双方密钥对不上 ⇒ 鉴权失败；固件同时在 3s 内 `GAPRole_TerminateLink`。
         * 状态码是 HCI reason（公开 SDK 没有对应常量，取值见 `BLEConstants.GATT_*`）：
         *  · `TERMINATE_PEER_USER`(0x13) = 对端主动终止；
         *  · `0x05 auth failure` / `0x3D MIC failure` = 鉴权/加密失败类的终止。
         *
         * 只在本机**已绑定**、且断链发生在链路建立后 [BLEConstants.PAIRING_REJECT_WINDOW_MS]
         * 内时成立 —— 其它断链（超时/距离/固件复位）仍按普通断链处理，不误导用户去重新配对。
         *
         * @param status GATT 断链状态码
         * @param wasBonded 本次连接开始前 `BluetoothDevice.bondState == BOND_BONDED`
         * @param sinceLinkUpMs 从 GATT 链路建立到断开的毫秒数
         */
        /**
     * 是否应**拒绝发起配对**：广播明确显示"已认领"（pairingMode=false）且本机
     * 没有有效绑定 ⇒ 设备已被其他手机认领，本机不可能再配对成功，直接给提示。
     * （本机仍有 bond 时允许连接尝试——可能是同一台手机的系统绑定残留，由加密结果判定。）
     */
    internal fun shouldRefuseClaimedPairing(
        advertisedPairingMode: Boolean?,
        locallyBonded: Boolean
    ): Boolean = !locallyBonded && advertisedPairingMode == false

    fun looksRejectedByPeer(status: Int, wasBonded: Boolean, sinceLinkUpMs: Long): Boolean {
            if (!wasBonded) return false
            if (sinceLinkUpMs < 0L || sinceLinkUpMs > BLEConstants.PAIRING_REJECT_WINDOW_MS) return false
            return status == BLEConstants.GATT_REASON_TERMINATE_PEER_USER ||
                    status == BLEConstants.GATT_STATUS_AUTH_FAILURE ||
                    status == BLEConstants.GATT_STATUS_TERMINATE_MIC_FAILURE
        }
    }

    /** 连接在**就绪前**失败的原因（UI 据此给一句人话，不再只显示"未连接"） */
    enum class ConnectFailure {
        /** `requestMtu` 回调 status 非 SUCCESS */
        MTU_NEGOTIATION_FAILED,

        /** 协商成功但结果 < [MIN_USABLE_MTU]，发不出 22B 文件头 */
        MTU_TOO_SMALL,

        /**
         * 连接前的 BLE 绑定（SMP Just Works）失败或超时（配对契约 §3.2 第 2 条）。
         * 此时**不进入服务发现**（CCCD 需要加密链路），UI 提示"绑定失败，请重试"。
         */
        BOND_FAILED,

        /**
         * 已绑定设备重连被对端拒绝（3s 内终止/鉴权失败，配对契约 §3.2 第 4 条）。
         * UI 提示"设备已被其他手机绑定，请在设备上连按 5 次按键重新配对"。
         */
        DEVICE_REJECTED_PAIRING
    }

    sealed class ConnectionState {
        object Disconnected : ConnectionState()
        object Connecting : ConnectionState()
        object Connected : ConnectionState()
    }

    data class DeviceInfo(
        val device: BluetoothDevice,
        val name: String,
        val serial: String,
        val rssi: Int,
        /**
         * 广播里的**配对态标记**（Service Data 0x16 / UUID 0xFFE0，见 [PairingAdv]）。
         *
         * true = 设备处于配对模式（可被发现/认领）；旧固件没有这条 AD ⇒ false。
         * 「已发现」只显示 true 的设备（配对契约 §3.1）。
         */
        val pairingMode: Boolean = false
    )

    fun interface FrameHandler {
        fun onFrame(cmd: Byte, data: ByteArray)
    }

    private val bluetoothManager: BluetoothManager =
        context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
    private val bluetoothAdapter: BluetoothAdapter? = bluetoothManager.adapter
    private val bluetoothLeScanner: BluetoothLeScanner? = bluetoothAdapter?.bluetoothLeScanner
    private var bluetoothGatt: BluetoothGatt? = null
    private var writeCharacteristic: BluetoothGattCharacteristic? = null
    private var notifyCharacteristic: BluetoothGattCharacteristic? = null

    private val _scannedDevices = MutableLiveData<MutableList<DeviceInfo>>(mutableListOf())
    val scannedDevices: LiveData<MutableList<DeviceInfo>> = _scannedDevices

    private val _connectionState = MutableLiveData<ConnectionState>(ConnectionState.Disconnected)
    val connectionState: LiveData<ConnectionState> = _connectionState

    private val _connectedDeviceName = MutableLiveData<String?>()
    val connectedDeviceName: LiveData<String?> = _connectedDeviceName

    private val _logMessages = MutableLiveData<String>()
    val logMessages: LiveData<String> = _logMessages

    private val _batteryReply = MutableLiveData<ByteArray>()
    val batteryReply: LiveData<ByteArray> = _batteryReply

    private val _statusReply = MutableLiveData<ByteArray>()
    val statusReply: LiveData<ByteArray> = _statusReply

    /**
     * CMD=0x31 设备主动上报的最近一个事件。
     *
     * 收到即投递 (无能力位门禁): 只服务同一版本的固件, 0x31 出现即说明设备支持它。
     */
    private val _eventReport = MutableLiveData<ProtocolHelper.DeviceEvent?>()
    val eventReport: LiveData<ProtocolHelper.DeviceEvent?> = _eventReport

    private val _fwVersionReply = MutableLiveData<ByteArray>()
    val fwVersionReply: LiveData<ByteArray> = _fwVersionReply

    private val _errorReport = MutableLiveData<ByteArray>()
    val errorReport: LiveData<ByteArray> = _errorReport

    /**
     * 最近一条 `CMD=0x05 NACK` 的完整帧（原样投递）。
     *
     * 传输路径仍由 [FileTransferManager] 从 [frameHandler] 消费；这里额外暴露一份是为了
     * **非传输类写命令**（`0x21`/`0x24`/`0x2B`）：固件过温时会逐条回 `0x07`，
     * 上层必须看得到它，才能不把"设备已拒绝"报成成功（见 `BleDeviceGateway`）。
     */
    private val _nackReport = MutableLiveData<ByteArray>()
    val nackReport: LiveData<ByteArray> = _nackReport

    /**
     * 连接在就绪前失败的原因；UI 消费后调 [consumeConnectFailure] 清掉，避免转屏重弹。
     * null = 没有失败事件。
     */
    private val _connectFailure = MutableLiveData<ConnectFailure?>()
    val connectFailure: LiveData<ConnectFailure?> = _connectFailure

    /**
     * 最近一次 CMD=0x30 播放统计应答的解析结果; null = 尚未查询或应答长度不足 12B。
     * 用于上板量化帧周期余量（现行 50ms/帧 = 20FPS）与动态刷新跳行的收益。
     */
    private val _statsReply = MutableLiveData<ProtocolHelper.StatsReply?>()
    val statsReply: LiveData<ProtocolHelper.StatsReply?> = _statsReply

    /**
     * 最近一次 CMD=0x33 设备信息应答的解析结果 (SN / 实测档位 / 一致性标志 / Flash 总容量)。
     * null = 尚未查询, 或应答长度不足 16B / `info_version` 不是 1 (整条丢弃)。
     *
     * 这是 [DeviceVerifier][com.asurtr.cuso4__v1.util.DeviceVerifier] 四重校验的输入之一;
     * 每次 [queryDeviceInfo] 前先清空, 换设备/重连后必须等新应答。
     */
    private val _deviceInfo = MutableLiveData<ProtocolHelper.DeviceInfo?>()
    val deviceInfo: LiveData<ProtocolHelper.DeviceInfo?> = _deviceInfo

    /**
     * 最近一次 CMD=0x2E 应答的完整解析结果。
     * **这是档位与 .cu 容量判据的唯一权威来源**; 换设备/重连时会先清空, 必须等新应答。
     * 写侧在 GATT 回调线程, 读侧在主线程, 因此标 `@Volatile`。
     */
    @Volatile
    var lastStorageReply: ProtocolHelper.StorageReply? = null
        private set

    /**
     * [lastStorageReply] 的可观察版本: 每收到一条**合规**的 `0x2E` 应答就投递一次。
     *
     * 存在的原因: 上层 (四重校验) 需要"哪一条 0x2E 先到"的时序 —— `0x33` 与 `0x2E` 到达
     * 顺序不定, 光读 [lastStorageReply] 无法知道什么时候该重算。
     */
    private val _storageReply = MutableLiveData<ProtocolHelper.StorageReply?>()
    val storageReply: LiveData<ProtocolHelper.StorageReply?> = _storageReply

    /**
     * 设备已接受复位指令 (CMD=0x38, 无载荷): 值 = 收到时刻 (ms)。
     *
     * 设备在应答后约 150ms 软复位, 随后 BLE 必定断开 —— 上层据此提示
     * "设备正在重启, 稍后自动重连/请手动重连", 不要把这当成异常断连。
     */
    private val _deviceResetAck = MutableLiveData<Long>()
    val deviceResetAck: LiveData<Long> = _deviceResetAck

    /** 最近一次 CMD=0x3F 信号增强应答: true=+7dBm, false=0dBm, null=尚未收到 */
    private val _signalBoostReply = MutableLiveData<Boolean?>()
    val signalBoostReply: LiveData<Boolean?> = _signalBoostReply

    /**
     * 最近一次 CMD=0x13 配对管理应答（配对契约 §3.2 第 5 条）：
     * `[status, pairing, bondCount]`。null = 尚未收到过合规应答。
     *
     * 0x12 命令有两种用法：
     *  · 「删除设备」的 0x01 忘记命令（[sendPairingCommandAndAwaitReply]，同步等 0x13 或 300ms）；
     *  · 后续「查询配对状态」可 observe 本 LiveData（UI 消费后由上层自行去重）。
     */
    private val _pairingReply = MutableLiveData<ProtocolHelper.PairingReply?>()
    val pairingReply: LiveData<ProtocolHelper.PairingReply?> = _pairingReply

    /**
     * 正在**同步等待** 0x13 应答的调用方（`sendPairingCommandAndAwaitReply` 装、应答/超时清）。
     * 只在后台线程被读写；GATT 回调线程通过它唤醒等待者 —— 那里**绝不阻塞**。
     */
    @Volatile
    private var pairingWaiter: PairingWaiter? = null

    var frameHandler: FrameHandler? = null
    var onConnectedReady: (() -> Unit)? = null

    /** 同步的连接状态 (供发数据的后台线程判断, 不依赖 LiveData 投递时机) */
    @Volatile
    private var connected = false

    /** 协商后的实际 MTU; 0 表示尚未协商成功 (此时按默认 MTU 的 payload 处理) */
    @Volatile
    private var negotiatedMtu = 0

    @Volatile
    private var lastConnectedMac: String? = null

    /**
     * 当前/最近一次连接的设备**广播名** (形如 `CUSO4_00000042`)。
     *
     * 四重校验的第三项"BLE 广播码 vs 设备上报 SN"要比对的就是它:
     * `device.name` 只在扫描回调里保证可读, 连接后可能返回缓存值, 所以在扫描命中
     * 与连接就绪两处都记一份, 校验时取这个快照而不是临时读 [currentDevice]。
     */
    @Volatile
    private var lastConnectedName: String? = null

    /**
     * 按 MAC 持久化的"最近一次扫描到的广播名"。
     *
     * [D2] 从「已配对」直接连接（本次没有扫描）时，扫描缓存为空且 `device.name` 可能为
     * null，导致四重校验第③项（广播码 vs 上报 SN）判失败、SN 显示 0、顶部设备名"无"。
     * 扫描回调里按 MAC 记一份，跨进程重启也可用（SharedPreferences）。
     */
    private val namePrefs: SharedPreferences =
        context.getSharedPreferences("ble_device_names", Context.MODE_PRIVATE)

    private val reconnectAttempts = AtomicInteger(0)
    private var isUserDisconnect = false
    private val handler = Handler(Looper.getMainLooper())

    /**
     * 待发帧队列。所有访问都在 [writeLock] 内完成（ArrayDeque 非线程安全）；
     * 写失败时把帧 addFirst 放回队首，等下一次回调/新帧触发续投。
     */
    private val writeQueue = ArrayDeque<ByteArray>()

    /** 在途写帧数：>1 即流水线。回调到达时减 1。 */
    private var inFlight = 0

    /** 连续 writeCharacteristic() 返回 false 的次数（仅日志限频用）。 */
    private var writeRejectCount = 0L

    /** 吞吐统计：窗口起点 / 窗口内成功投递字节 / 累计字节。 */
    private var tpWindowStartMs = 0L
    private var tpWindowBytes = 0L
    private var tpTotalBytes = 0L

    private val writeLock = Any()

    /**
     * 写超时回调（在超时那一刻由看门狗触发，调用线程 = 主线程 Handler）。
     *
     * 上层（`CUSO4Application` → `FileTransferManager`）据此把"回调丢失"收敛成传输失败，
     * 而不是让 UI 永远停在"传输中"。**不允许在这里静默吞掉**：看门狗已经清空队列，
     * 未发送的帧不会再有人发。
     */
    var onWriteTimeout: (() -> Unit)? = null

    private val writeWatchdog = WriteWatchdog(
        timeoutMs = WRITE_TIMEOUT_MS,
        post = { runnable, delayMs -> handler.postDelayed(runnable, delayMs) },
        remove = { runnable -> handler.removeCallbacks(runnable) },
        onTimeout = { onWriteTimedOut() }
    )

    private var currentDevice: BluetoothDevice? = null
    private var connectTimeoutRunnable: Runnable? = null
    private var reconnectRunnable: Runnable? = null
    private var connectContinuation: kotlin.coroutines.Continuation<Boolean>? = null

    @Volatile
    private var connectContinuationResumed = false

    // ── 配对模型 V2：连接前绑定（SMP Just Works，契约 §3.2） ──

    /** GATT 链路建立时刻（elapsedRealtime）；用于"已绑定设备 3s 内被对端断开"判定 */
    @Volatile
    private var linkConnectedAtMs = 0L

    /** 本次连接开始前手机侧是否已与该设备绑定（[looksRejectedByPeer] 的判定前提） */
    @Volatile
    private var bondedAtConnect = false

    /**
     * 最近一次扫描到的配对态标记（MAC -> pairingMode）。
     * 连接前的准入判断用它：已认领设备（false）且本机没有有效绑定时，
     * **不发起配对**——否则会先弹系统配对框、再被设备拒绝（旧手机重连的
     * "PIN 码不正确 + 是否配对" 体验即由此而来）。
     */
    private val lastScanPairingMode =
        java.util.concurrent.ConcurrentHashMap<String, Boolean>()

    /** 绑定流程进行中（createBond 已发起、还没等到 BOND_BONDED / 失败）；防重复发起 */
    @Volatile
    private var bondingInProgress = false

    /** 已绑定设备重连被对端拒绝：**本次连接不再自动重连**（否则会无限重试同一个失败） */
    @Volatile
    private var rejectedPairing = false

    /** 绑定等待 15s 超时定时器（与连接超时分开：绑定期不占用 10s 的"就绪"预算） */
    private var bondTimeoutRunnable: Runnable? = null

    /** 绑定期间注册的系统绑定状态接收器（`ACTION_BOND_STATE_CHANGED`；用完必须注销） */
    private var bondStateReceiver: BroadcastReceiver? = null

    /** 本次连接是否已请求过服务发现（绑定成功后再发现；防重复请求） */
    @Volatile
    private var serviceDiscoveryRequested = false

    fun isBluetoothEnabled(): Boolean = bluetoothAdapter?.isEnabled == true

    /** 同步判断是否已连接 (写队列/传输循环用) */
    fun isConnected(): Boolean = connected

    /**
     * 当前允许的单次写 payload 上限 = `协商MTU - 3(ATT头) - 6(帧头)`。
     * 未协商/协商失败时按**默认 MTU 23** 计算（payload 14），绝不回落到 238:
     * MTU 降到 23/185 时仍按 238 发会被 ATT 层直接拒绝，表现就是"能连不能传"。
     */
    fun negotiatedPayloadSize(): Int = payloadSizeForMtu(negotiatedMtu)

    /** 当前连接的设备 MAC; 未连接过返回 null */
    fun getLastConnectedMac(): String? = lastConnectedMac

    /** 当前/最近一次连接设备的广播名 (校验第三项要比对的广播码); 未知返回 null */
    fun getLastConnectedName(): String? = lastConnectedName

    /**
     * 取某台设备"扫描时看到的那份广播名"。
     *
     * 连接成后 `BluetoothDevice.name` 可能读到缓存值 (甚至为 null), 而广播名是校验第三项
     * 的比对基准, 因此优先用扫描结果里存下来的那份, 只有没扫到过才退回设备自身的名字。
     */
    @SuppressLint("MissingPermission")
    private fun advertisedNameOf(device: BluetoothDevice): String? =
        _scannedDevices.value?.firstOrNull { it.device.address == device.address }?.name
            ?: device.name
            ?: namePrefs.getString(device.address, null)

    /**
     * 查询设备存储容量 (CMD=0x2D)。应答 CMD=0x2E 会更新 [lastStorageReply]。
     *
     * 每次查询前先清空上一次结果: 换设备/重连后必须等新应答, 不能复用旧档位。
     * 设备不应答时保持 null, 发送前会提示重新连接 —— APP 不做任何推断回退。
     */
    fun queryStorageArea() {
        if (!connected) return
        lastStorageReply = null
        write(ProtocolHelper.makeQueryStorage())
        log("已查询设备存储容量")
    }

    /**
     * 查询设备播放统计 (CMD=0x2F)。应答 CMD=0x30 会更新 [statsReply]。
     *
     * 这是验证"帧周期余量（20FPS 口径）/ 动态刷新跳行收益"的唯一手段, 数值由固件累计, 只读不清零。
     */
    /** 查询信号增强状态 (CMD=0x3E); 应答 0x3F 更新 [signalBoostReply] */
    fun querySignalBoost() {
        if (!connected) return
        write(ProtocolHelper.makeQuerySignalBoost())
        log("已查询信号增强状态")
    }

    fun queryStats() {
        if (!connected) return
        write(ProtocolHelper.makeQueryStats())
        log("已查询播放统计")
    }

    /**
     * 查询设备信息 (CMD=0x32: SN / 实测存储档位 / SN↔存储一致性标志 / Flash 总容量)。
     * 应答 CMD=0x33 会更新 [deviceInfo]。
     *
     * 与 [queryStorageArea] 同样在每次查询前清空上一次结果: 换设备/重连后必须等新应答,
     * 否则会把上一台设备的 SN 显示成本次连接的设备。
     */
    fun queryDeviceInfo() {
        if (!connected) return
        _deviceInfo.postValue(null)
        write(ProtocolHelper.makeQueryDeviceInfo())
        log("已查询设备 SN 与存储信息")
    }

    /**
     * 请求设备复位 (CMD=0x37, 无载荷): 语义同按设备复位键。
     *
     * 设备先回 0x38 ([deviceResetAck]), 约 150ms 后软复位并重新开机 ⇒ BLE 必然断开。
     * 传输/擦除进行中固件会回 NACK(0x02) 拒绝, 不会写坏正在传输的数据。
     */
    fun requestDeviceReset() {
        if (!connected) {
            log("设备未连接, 复位指令未发送")
            return
        }
        write(ProtocolHelper.makeDeviceReset())
        log("已请求设备复位 (等待设备确认)")
    }

    @SuppressLint("MissingPermission")
    fun startScan() {
        val scanner = bluetoothLeScanner ?: run {
            log("BLE 扫描器不可用")
            return
        }
        if (!isBluetoothEnabled()) {
            log("蓝牙未开启")
            return
        }
        _scannedDevices.postValue(mutableListOf())

        /* 切换页面时旧扫描可能还没停：先停掉，否则 startScan 会立刻返回
         * SCAN_FAILED_ALREADY_STARTED（错误码 1），表现为「扫描设备」无结果。 */
        try {
            scanner.stopScan(scanCallback)
        } catch (_: Throwable) {
            /* ignore */
        }

        /* 配对模型 V2 / V7.0.0：**不在控制器层做服务 UUID 硬过滤**。
         * Windows/OEM 蓝牙栈在"带 Service Data 的广播 + 硬件 ScanFilter"组合下
         * 曾出现结果不上报（真机：系统蓝牙能扫到、APP 内为 0）。改为全量扫描，
         * 过滤统一放在 onScanResult（名字前缀 + 配对标记），行为等价且更稳。 */
        val scanSettings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()

        try {
            // 空过滤列表 = 不做控制器层过滤（Android 文档语义）
            scanner.startScan(emptyList<ScanFilter>(), scanSettings, scanCallback)
            log("开始扫描设备...")
        } catch (e: SecurityException) {
            log("扫描失败：缺少蓝牙权限")
        }
    }

    @SuppressLint("MissingPermission")
    fun stopScan() {
        try {
            bluetoothLeScanner?.stopScan(scanCallback)
            log("停止扫描")
        } catch (e: SecurityException) {
            log("停止扫描失败：缺少权限")
        }
    }

    /**
     * 连接设备并等到"绑定（如需） + 服务发现 + 通知订阅"全部完成。
     *
     * 配对模型 V2（契约 §3.2）的时序：`STATE_CONNECTED` → 未绑定则先 `createBond()`
     * 并等 `BOND_BONDED`（≤15s）→ **然后**才 `discoverServices` → 使能通知。
     * 顺序不可颠倒：CCCD 写入要求加密链路，未绑定前写必然失败。
     *
     * @return true=已就绪可收发; false=失败/超时 (此时已清理 GATT 资源)
     */
    @SuppressLint("MissingPermission")
    suspend fun connect(device: BluetoothDevice): Boolean {
        isUserDisconnect = false
        lastConnectedMac = device.address
        reconnectAttempts.set(0)

        connected = false
        // 配对模型 V2：每次连接的绑定判定前提都重新取，不沿用上一台/上一次的结果
        rejectedPairing = false
        bondingInProgress = false
        serviceDiscoveryRequested = false
        linkConnectedAtMs = 0L
        bondedAtConnect = isBonded(device)

        _connectionState.postValue(ConnectionState.Connecting)
        val advertised = advertisedNameOf(device)
        lastConnectedName = advertised
        log("正在连接: ${advertised ?: device.address}")

        disconnectExisting()

        return suspendCoroutine { continuation ->
            connectContinuation = continuation
            connectContinuationResumed = false
            try {
                bluetoothGatt = device.connectGatt(context, false, gattCallback)
                currentDevice = device
                armConnectTimeout()
            } catch (e: Exception) {
                log("连接失败：${e.message}")
                failConnect("连接失败")
            }
        }
    }

    /** 手机侧是否已与该设备绑定（Just Works 绑定成功后 `bondState == BOND_BONDED`） */
    @SuppressLint("MissingPermission")
    private fun isBonded(device: BluetoothDevice): Boolean = try {
        device.bondState == BluetoothDevice.BOND_BONDED
    } catch (e: SecurityException) {
        false
    }

    /** 挂上"连接就绪"超时; 超时后复位状态并释放刚建立的 GATT */
    private fun armConnectTimeout() {
        clearConnectTimeout()
        val runnable = Runnable {
            if (!connected && _connectionState.value == ConnectionState.Connecting) {
                log("连接超时")
                failConnect("连接超时")
            }
        }
        connectTimeoutRunnable = runnable
        handler.postDelayed(runnable, CONNECT_TIMEOUT_MS)
    }

    private fun clearConnectTimeout() {
        connectTimeoutRunnable?.let { handler.removeCallbacks(it) }
        connectTimeoutRunnable = null
    }

    /**
     * 统一的"连接失败"出口: 保证连接状态、协程回调、GATT 资源三件事一起收尾,
     * 避免出现"状态还停在 Connecting 但已无人唤醒调用者"的挂死。
     */
    @SuppressLint("MissingPermission")
    private fun failConnect(reason: String, failure: ConnectFailure? = null) {
        connected = false
        _connectionState.postValue(ConnectionState.Disconnected)
        if (failure != null) _connectFailure.postValue(failure)
        resumeConnectContinuation(false)
        releaseGatt()
        if (reason.isNotEmpty()) Log.d(TAG, "连接未就绪: $reason")
    }

    /** UI 弹过一次"连接失败原因"后消费掉，避免转屏重弹 */
    fun consumeConnectFailure() {
        if (_connectFailure.value != null) _connectFailure.value = null
    }

    /** 关闭并释放当前 GATT 连接 (先 disconnect 再 close, 否则底层可能残留) */
    @SuppressLint("MissingPermission")
    private fun releaseGatt() {
        clearConnectTimeout()
        clearBondTimeout()
        unregisterBondStateReceiver()
        bondingInProgress = false
        serviceDiscoveryRequested = false
        bluetoothGatt?.let {
            it.disconnect()
            it.close()
        }
        bluetoothGatt = null
        writeCharacteristic = null
        notifyCharacteristic = null
        negotiatedMtu = 0
        clearWriteQueue()
    }

    /** 清空未发送的写队列: 断连/重连后残留的旧帧绝不能发给新连接 */
    private fun clearWriteQueue() {
        writeWatchdog.disarm()
        synchronized(writeLock) {
            writeQueue.clear()
            inFlight = 0
            writeRejectCount = 0L
            tpWindowStartMs = 0L
            tpWindowBytes = 0L
            tpTotalBytes = 0L
        }
    }

    private val gattCallback = object : BluetoothGattCallback() {

        @SuppressLint("MissingPermission")
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            when (newState) {
                BluetoothProfile.STATE_CONNECTED -> {
                    if (status != BluetoothGatt.GATT_SUCCESS) {
                        log("连接失败，状态码: $status")
                        scheduleReconnect()
                        return
                    }
                    linkConnectedAtMs = android.os.SystemClock.elapsedRealtime()
                    // 绑定流程中系统可能再回报一次 CONNECTED；已请求过服务发现也不能重复请求
                    if (connected || bondingInProgress || serviceDiscoveryRequested) return
                    if (isBonded(gatt.device)) {
                        log("GATT 已连接（已绑定），正在发现服务...")
                        serviceDiscoveryRequested = true
                        gatt.discoverServices()
                    } else {
                        startBonding(gatt)
                    }
                }
                BluetoothProfile.STATE_DISCONNECTED -> {
                    log("设备已断开连接")
                    val rejected = !isUserDisconnect && !connected && looksRejectedByPeer(
                        status = status,
                        wasBonded = bondedAtConnect,
                        sinceLinkUpMs = if (linkConnectedAtMs > 0L) {
                            android.os.SystemClock.elapsedRealtime() - linkConnectedAtMs
                        } else {
                            -1L
                        }
                    )
                    // 服务发现/MTU/绑定阶段的断连也要唤醒 connect() 的调用者, 否则协程挂死
                    when {
                        rejected -> {
                            rejectedPairing = true
                            log(
                                "已绑定设备在 ${BLEConstants.PAIRING_REJECT_WINDOW_MS}ms 内被对端断开" +
                                        "（疑似已被其他手机绑定，status=$status）"
                            )
                            failConnect("被对端拒绝", ConnectFailure.DEVICE_REJECTED_PAIRING)
                        }
                        bondingInProgress -> failConnect("绑定中断", ConnectFailure.BOND_FAILED)
                        else -> failConnect("")
                    }
                    if (!isUserDisconnect && !rejectedPairing) {
                        scheduleReconnect()
                    }
                }
            }
        }

        @SuppressLint("MissingPermission")
        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                log("服务发现失败，状态: $status")
                failConnect("服务发现失败")
                return
            }
            val service = gatt.getService(SERVICE_UUID)
            if (service == null) {
                log("未找到服务 UUID")
                failConnect("未找到服务")
                return
            }
            writeCharacteristic = service.getCharacteristic(CHAR_WRITE_UUID)
            notifyCharacteristic = service.getCharacteristic(CHAR_NOTIFY_UUID)
            if (writeCharacteristic == null || notifyCharacteristic == null) {
                log("未找到所需特征值")
                failConnect("未找到特征值")
                return
            }
            log("服务发现成功")
            gatt.requestMtu(TARGET_MTU)
            requestPreferredPhy(gatt)
        }

        /**
         * [V4.11.27] 链路 PHY 变化回调：确认 2M PHY 是否被对端接受。
         * 厂商常把 2M 请求静默降回 1M，必须在日志里留证据。
         */
        override fun onPhyUpdate(gatt: BluetoothGatt, txPhy: Int, rxPhy: Int, status: Int) {
            log("PHY 更新: tx=${phyName(txPhy)}, rx=${phyName(rxPhy)}, status=$status")
        }

        @SuppressLint("MissingPermission")
        override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
            // E01: 协商失败/过小都必须**当场判连接失败**，不能"降级按 238 继续发" ——
            // 默认 MTU 23 的 ATT 载荷只有 20B，连 22B 的文件头帧都发不出去，继续下去
            // 只会让 UI 永远停在传输 0%（固件侧连第一帧都收不到，无法兜底）。
            if (status != BluetoothGatt.GATT_SUCCESS) {
                negotiatedMtu = 0
                log(
                    "MTU 协商失败: status=$status（默认 MTU $DEFAULT_MTU 发不出 22B 文件头，连接中止）"
                )
                failConnect("MTU 协商失败", ConnectFailure.MTU_NEGOTIATION_FAILED)
                return
            }
            if (!isMtuUsable(mtu)) {
                negotiatedMtu = 0
                log(
                    "MTU 过小: $mtu < $MIN_USABLE_MTU（22B 文件头/0x33 应答至少需要 MTU 25），连接中止"
                )
                failConnect("MTU 过小", ConnectFailure.MTU_TOO_SMALL)
                return
            }
            negotiatedMtu = mtu
            log("MTU 协商成功: $mtu (单片 payload ${negotiatedPayloadSize()}B)")
            val char = notifyCharacteristic ?: run {
                failConnect("通知特征值缺失")
                return
            }
            val cccdUuid = UUID.fromString("00002902-0000-1000-8000-00805F9B34FB")
            gatt.setCharacteristicNotification(char, true)
            val descriptor = char.getDescriptor(cccdUuid)
            if (descriptor == null) {
                onConnectionFullyReady()
                return
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                gatt.writeDescriptor(descriptor, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
            } else {
                @Suppress("DEPRECATION")
                descriptor.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                @Suppress("DEPRECATION")
                gatt.writeDescriptor(descriptor)
            }
        }

        override fun onDescriptorWrite(
            gatt: BluetoothGatt,
            descriptor: BluetoothGattDescriptor,
            status: Int
        ) {
            if (descriptor.characteristic.uuid != CHAR_NOTIFY_UUID) return
            if (status == BluetoothGatt.GATT_SUCCESS) {
                onConnectionFullyReady()
            } else {
                // 订阅失败也要收尾, 否则 connect() 的协程永远等不到结果
                log("通知订阅失败，状态: $status")
                failConnect("通知订阅失败")
            }
        }

        @SuppressLint("MissingPermission")
        private fun onConnectionFullyReady() {
            clearConnectTimeout()
            connected = true
            bluetoothGatt?.let { requestHighPriorityConnection(it) }
            _connectionState.postValue(ConnectionState.Connected)
            _connectedDeviceName.postValue(currentDevice?.name)
            // 广播名快照: 连接后 device.name 可能读到缓存值, 扫描时看到的那份才是广播码
            currentDevice?.let { device -> advertisedNameOf(device)?.let { lastConnectedName = it } }
            log("已连接到: ${currentDevice?.name}")
            resumeConnectContinuation(true)
            onConnectedReady?.invoke()
        }

        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            if (characteristic.uuid == CHAR_NOTIFY_UUID) {
                dispatchFrame(value)
            }
        }

        override fun onCharacteristicWrite(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int
        ) {
            // 回调到达 = 该帧已交给控制器，释放一个在途槽位（流水线）
            noteWriteCallback()
            synchronized(writeLock) {
                if (inFlight > 0) inFlight--
                if (inFlight == 0) writeWatchdog.disarm()
                processWriteQueue(gatt)
            }
        }
    }

    // ══════════════════════════════════════════════════════════════════════
    // 配对模型 V2：连接前 BLE 绑定（SMP Just Works，契约 §3.2 第 2~3 条）
    // ══════════════════════════════════════════════════════════════════════

    /**
     * 设备未绑定 ⇒ 发起系统 BLE 绑定（Just Works，无 PIN 弹窗），最多等
     * [PAIRING_BOND_TIMEOUT_MS] 到 `BOND_BONDED`；**成功后才允许服务发现/使能通知**
     * （CCCD 需要加密链路）。
     *
     * 为什么由 APP 发起：配对模式下固件**不会**主动发 Security Request，只等 central 发起
     * 配对（契约修正：固件侧 report）。已认领模式下固件才会主动要加密 —— 那种情况本机
     * 若没有有效绑定会表现为 3s 内被断开（见 [looksRejectedByPeer]）。
     *
     * 失败路径统一走 [failConnect]：释放 GATT、唤醒 `connect()` 调用者并带
     * [ConnectFailure.BOND_FAILED] 原因。
     */
    @SuppressLint("MissingPermission")
    private fun startBonding(gatt: BluetoothGatt) {
        val device = currentDevice ?: gatt.device

        val advertised = lastScanPairingMode[device.address.uppercase()]
        if (shouldRefuseClaimedPairing(advertised, isBonded(device))) {
            log("设备已认领（广播标记=0）且本机无有效绑定，拒绝发起配对")
            failConnect("设备已被其他手机绑定", ConnectFailure.DEVICE_REJECTED_PAIRING)
            return
        }

        bondingInProgress = true
        // 绑定期用 15s 的专用预算；就绪阶段的 10s 连接超时在 BOND_BONDED 后重新启用
        clearConnectTimeout()
        registerBondStateReceiver()
        armBondTimeout()
        log("设备未绑定，发起绑定（Just Works）...")
        val started = try {
            device.createBond()
        } catch (e: SecurityException) {
            log("发起绑定失败：缺少蓝牙权限")
            false
        } catch (t: Throwable) {
            log("发起绑定异常：${t.javaClass.simpleName}")
            false
        }
        if (!started) {
            log("发起绑定失败（createBond 返回 false）")
            failConnect("绑定失败", ConnectFailure.BOND_FAILED)
        }
    }

    /** 绑定最长等待 [PAIRING_BOND_TIMEOUT_MS]；到点仍未 BOND_BONDED ⇒ 判失败并断开 */
    private fun armBondTimeout() {
        clearBondTimeout()
        val runnable = Runnable {
            if (bondingInProgress) {
                log("绑定超时（${PAIRING_BOND_TIMEOUT_MS / 1000}s 内未完成）")
                failConnect("绑定超时", ConnectFailure.BOND_FAILED)
            }
        }
        bondTimeoutRunnable = runnable
        handler.postDelayed(runnable, PAIRING_BOND_TIMEOUT_MS)
    }

    private fun clearBondTimeout() {
        bondTimeoutRunnable?.let { handler.removeCallbacks(it) }
        bondTimeoutRunnable = null
    }

    /**
     * 注册 `ACTION_BOND_STATE_CHANGED`（**只在绑定期间**；[releaseGatt] 里兜底注销，
     * 连接取消/失败/断开都不会漏）。
     */
    private fun registerBondStateReceiver() {
        if (bondStateReceiver != null) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action != BluetoothDevice.ACTION_BOND_STATE_CHANGED) return
                val device = bondChangedDevice(intent) ?: return
                if (!device.address.equals(currentDevice?.address, ignoreCase = true)) return
                when (intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.ERROR)) {
                    BluetoothDevice.BOND_BONDED -> onBonded()
                    BluetoothDevice.BOND_NONE -> {
                        // 只有"绑定流程进行中"才算失败；用户/系统其它场景取消绑定不打扰
                        if (bondingInProgress) {
                            log("绑定失败（设备拒绝或取消，bond_state=BOND_NONE）")
                            failConnect("绑定失败", ConnectFailure.BOND_FAILED)
                        } else if (!isUserDisconnect && bondedAtConnect) {
                            // 旧 bond 在加密失败后被系统删除：设备很可能已被其他手机认领，
                            // 不再回落到"发起新配对"（那样只会弹系统配对框再失败）。
                            log("旧绑定被系统移除（疑似设备已被其他手机绑定）")
                            rejectedPairing = true
                            failConnect("被对端拒绝", ConnectFailure.DEVICE_REJECTED_PAIRING)
                        }
                    }
                }
            }
        }
        val filter = IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                // 必须是 EXPORTED：蓝牙绑定广播由 com.android.bluetooth 进程发出（不是本 App），
                // NOT_EXPORTED 的接收器收不到（AOSP Bluetooth 侧同样只用 EXPORTED 注册蓝牙动作）。
                context.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                context.registerReceiver(receiver, filter)
            }
            bondStateReceiver = receiver
        } catch (t: Throwable) {
            // 注册失败时绑定状态无从知晓 ⇒ 直接按"绑定失败"收尾比等 15s 超时更诚实
            log("注册绑定状态接收器失败：${t.javaClass.simpleName}")
            failConnect("绑定状态不可观测", ConnectFailure.BOND_FAILED)
        }
    }

    @Suppress("DEPRECATION")
    private fun bondChangedDevice(intent: Intent): BluetoothDevice? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
        } else {
            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
        }

    private fun unregisterBondStateReceiver() {
        val receiver = bondStateReceiver ?: return
        bondStateReceiver = null
        try {
            context.unregisterReceiver(receiver)
        } catch (t: Throwable) {
            // 未注册成功 / 已注销：忽略（清理路径不能抛）
        }
    }

    /**
     * 绑定完成（`BOND_BONDED`）⇒ **现在才是**发现服务/使能通知的时机（契约 §3.2 第 3 条）。
     *
     * 绑定期间把 10s 连接超时让给了 15s 绑定超时，这里重新挂上就绪预算再发现服务。
     */
    @SuppressLint("MissingPermission")
    private fun onBonded() {
        if (!bondingInProgress) return
        val gatt = bluetoothGatt ?: run {
            log("绑定完成但 GATT 已释放，连接判失败")
            failConnect("绑定后连接已释放", ConnectFailure.BOND_FAILED)
            return
        }
        bondingInProgress = false
        clearBondTimeout()
        unregisterBondStateReceiver()
        log("绑定成功，正在发现服务...")
        armConnectTimeout()
        serviceDiscoveryRequested = true
        gatt.discoverServices()
    }

    /**
     * 分发一帧: 先按 CMD 更新对应 LiveData, 再交给上层 [frameHandler]。
     * 畸形帧 (LEN 超出实到长度) 直接丢弃并记日志, 不会越过 [ProtocolHelper.parseFrame]。
     */
    private fun dispatchFrame(data: ByteArray) {
        val (header, payload) = ProtocolHelper.parseFrame(data) ?: run {
            log("丢弃畸形帧 (长度 ${data.size})")
            return
        }

        when (header.cmd) {
            CMD_BATTERY_REPLY -> {
                _batteryReply.postValue(data)
                runCatching {
                    val reply = ProtocolHelper.parseBatteryReply(payload)
                    ExtHostState.updateBattery(
                        percent = reply.percentage,
                        chargeStatus = reply.chargeStatus,
                        tempC = reply.temperature,
                    )
                }
            }
            CMD_STATUS_REPLY -> {
                _statusReply.postValue(data)
                runCatching {
                    val status = ProtocolHelper.parseStatusReply(payload)
                    val flags = ProtocolHelper.parseStatusFlags(payload)
                    if (status != null && flags != null) {
                        ExtHostState.updateStatus(
                            paused = flags.paused,
                            chargingNow = flags.charging,
                            lowNow = flags.lowBattery,
                            animStatus = status.status,
                        )
                    }
                }
            }
            CMD_DEVICE_INFO_REPLY ->
                _deviceInfo.postValue(ProtocolHelper.parseDeviceInfo(payload))
            CMD_DEVICE_RESET_REPLY -> {
                log("设备已接受复位, 正在重启…")
                _deviceResetAck.postValue(System.currentTimeMillis())
            }
            CMD_FW_VERSION_REPLY -> _fwVersionReply.postValue(data)
            CMD_ERROR_REPORT -> _errorReport.postValue(data)
            CMD_NACK -> _nackReport.postValue(data)
            CMD_STATS_REPLY -> _statsReply.postValue(ProtocolHelper.parseStatsReply(payload))
            CMD_STORAGE_REPLY -> handleStorageReply(payload)
            CMD_SIGNAL_BOOST_REPLY -> _signalBoostReply.postValue(ProtocolHelper.parseSignalBoostReply(payload))
            CMD_EVENT_REPORT -> handleEventReport(payload)
            CMD_PAIRING_REPLY -> handlePairingReply(payload)
        }

        frameHandler?.onFrame(header.cmd, data)
    }

    /**
     * 处理 CMD=0x13 配对管理应答：长度严格校验后投 [pairingReply]，并唤醒同步等待者。
     * 不合规（长度不是恰好 3B）整条丢弃并记日志。
     */
    private fun handlePairingReply(payload: ByteArray) {
        val reply = ProtocolHelper.parsePairingReply(payload) ?: run {
            log(
                "配对应答不合规 (payload=${payload.size}B, 期望 ${BLEConstants.PAIRING_REPLY_BYTES}B), 已忽略"
            )
            return
        }
        log("配对应答: status=${reply.status}, pairing=${reply.pairing}, bond_count=${reply.bondCount}")
        _pairingReply.postValue(reply)
        pairingWaiter?.deliver(reply)
    }

    /**
     * 下发 CMD=0x12 配对管理命令（契约 §3.2 第 5 条）。
     *
     * @return false = 未连接/未就绪（**不入队**，避免命令残留到下一次连接后误发）
     */
    fun sendPairingCommand(sub: Byte): Boolean {
        if (!connected) {
            log("设备未就绪，配对命令未发送")
            return false
        }
        write(ProtocolHelper.makePairingCommand(sub))
        return true
    }

    /**
     * 下发 CMD=0x12 并**同步等待** CMD=0x13 应答（最多 [timeoutMs]）。
     *
     * ⚠ 会阻塞调用线程（最长 timeoutMs）—— 只允许在后台线程调用；生产调用方是
     * `BleFirmwarePairingPort`（「删除设备」在 IO 线程执行）。
     *
     * @return 应答；超时/未连接/写失败返回 null（调用方按"设备未受理"如实处理）
     */
    fun sendPairingCommandAndAwaitReply(sub: Byte, timeoutMs: Long): ProtocolHelper.PairingReply? {
        if (!connected) return null
        val waiter = PairingWaiter()
        pairingWaiter = waiter
        return try {
            if (!sendPairingCommand(sub)) return null
            waiter.await(timeoutMs)
        } finally {
            if (pairingWaiter === waiter) pairingWaiter = null
        }
    }

    /** `sendPairingCommandAndAwaitReply` 的一次等待：GATT 回调线程投递、调用线程阻塞等 */
    private class PairingWaiter {
        private val latch = CountDownLatch(1)

        @Volatile
        var reply: ProtocolHelper.PairingReply? = null
            private set

        fun deliver(value: ProtocolHelper.PairingReply) {
            if (latch.count > 0L) {
                reply = value
                latch.countDown()
            }
        }

        /** @return 应答；超时返回 null（此时 [reply] 仍为 null） */
        fun await(timeoutMs: Long): ProtocolHelper.PairingReply? {
            latch.await(timeoutMs, TimeUnit.MILLISECONDS)
            return reply
        }
    }

    /**
     * 处理 CMD=0x31: 解析后直接投递。
     *
     * 这里曾有"caps bit4 门禁"(旧固件不认这帧) —— V4.7.0 已删除: 本工程只服务同一
     * 版本的固件, 能力位协商本身就是兼容性负担。畸形帧 (长度不符) 仍然丢弃并记日志。
     */
    private fun handleEventReport(payload: ByteArray) {
        val event = ProtocolHelper.parseEvent(payload) ?: run {
            log("丢弃畸形事件帧 (payload=${payload.size}B)")
            return
        }
        _eventReport.postValue(event)
    }

    /** 处理 CMD=0x2E: 长度与字段严格校验, 不合规整条丢弃 */
    private fun handleStorageReply(payload: ByteArray) {
        val reply = ProtocolHelper.parseStorageReply(payload)
        if (reply == null) {
            log(
                "存储容量应答不合规 (payload=${payload.size}B, 期望 ${BLEConstants.STORAGE_REPLY_BYTES}B" +
                    " 且 tier_code 已定义), 已忽略"
            )
            return
        }
        lastStorageReply = reply
        _storageReply.postValue(reply)
        log(
            "设备存储: 用户区 ${reply.userAreaBytes / (1024 * 1024)}MB, " +
                    "Flash ${reply.flashTotalBytes / (1024 * 1024)}MB, " +
                    "档位=${reply.tier.label}"
        )
    }

    /**
     * 入队并异步发送一帧。写完由 [onCharacteristicWrite] 驱动下一条, 保证同一时刻只有一次在途写。
     *
     * 未连接时**不入队**（否则会留下一条永远发不出去的帧，等下次连接后误发）。
     */
    /**
     * 请求高优先级连接参数（11.25ms）。
     *
     * 连接间隔由 central（手机）决定，外围只能“请求”；安卓默认 balanced 档
     * （≈30~50ms）下 no-response 写每个连接事件只能走一包，吞吐直接受限于连接间隔。
     */
    @SuppressLint("MissingPermission")
    private fun requestHighPriorityConnection(gatt: BluetoothGatt) {
        val ok = gatt.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH)
        log(
            if (ok) "已请求高优先级连接参数（目标间隔 11.25ms）"
            else "请求高优先级连接参数失败"
        )
    }



    /**
     * [V4.11.27] 请求 LE 2M PHY（Android 8+；对端不支持时协议栈会保持 1M）。
     *
     * 2M PHY 只提升空口速率（灵敏度 -3dB），近距离高速传输才明显；这里只是
     * "请求"，实际结果看 gattCallback 的 onPhyUpdate 日志。失败不影响连接。
     */
    @SuppressLint("MissingPermission")
    private fun requestPreferredPhy(gatt: BluetoothGatt) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            log("系统版本 < Android 8，跳过 2M PHY 请求")
            return
        }
        try {
            gatt.setPreferredPhy(BluetoothDevice.PHY_LE_2M, BluetoothDevice.PHY_LE_2M, 0)
            log("已请求 LE 2M PHY（对端支持时生效）")
        } catch (t: Throwable) {
            log("请求 2M PHY 异常: ${t.javaClass.simpleName}")
        }
    }

    private fun phyName(phy: Int): String = when (phy) {
        BluetoothDevice.PHY_LE_1M -> "LE 1M"
        BluetoothDevice.PHY_LE_2M -> "LE 2M"
        BluetoothDevice.PHY_LE_CODED -> "LE Coded"
        else -> "unknown($phy)"
    }

    @SuppressLint("MissingPermission")
    fun write(data: ByteArray) {
        val gatt = bluetoothGatt
        if (gatt == null) {
            log("未连接设备，发送已丢弃")
            return
        }
        synchronized(writeLock) {
            writeQueue.addLast(data)
        }
        processWriteQueue(gatt)
    }

    // [V4.8.27] 写回调间隔统计（判断剩余的 ~40ms/块 花在手机栈还是设备侧）
    private var lastWriteCbMs = 0L
    private var writeCbCount = 0L
    private var writeCbSumMs = 0L

    private fun noteWriteCallback() {
        val now = android.os.SystemClock.elapsedRealtime()
        val prev = lastWriteCbMs
        lastWriteCbMs = now
        if (prev == 0L) return
        writeCbSumMs += (now - prev)
        writeCbCount++
        if (writeCbCount >= 500L) {
            log("写回调: 平均间隔 ${writeCbSumMs / writeCbCount}ms（$writeCbCount 次）")
            writeCbCount = 0L
            writeCbSumMs = 0L
        }
    }

    /**
     * [V4.11.27] 流水线投递：一次尽量投满 [MAX_IN_FLIGHT_WRITES] 帧在途。
     *
     * - 在途 < N 且队列非空时连续调用 writeCharacteristic(WRITE_TYPE_NO_RESPONSE)；
     * - 某次返回 false（栈/控制器队列满）⇒ 该帧放回队首、停止本轮，等回调再续；
     * - 首帧投递前 arm 写看门狗，在途归零时 disarm（回调丢失仍能报 E02 失败）。
     */
    @SuppressLint("MissingPermission")
    private fun processWriteQueue(gatt: BluetoothGatt) {
        synchronized(writeLock) {
            val char = writeCharacteristic ?: return
            while (inFlight < MAX_IN_FLIGHT_WRITES) {
                val data = writeQueue.removeFirstOrNull() ?: break
                if (inFlight == 0) writeWatchdog.arm()
                val success = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    gatt.writeCharacteristic(
                        char, data, BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                    ) == BluetoothStatusCodes.SUCCESS
                } else {
                    writeCharacteristicLegacy(gatt, char, data)
                }
                if (!success) {
                    writeQueue.addFirst(data)
                    if (inFlight == 0) writeWatchdog.disarm()
                    writeRejectCount++
                    if (writeRejectCount <= 5L || writeRejectCount % 200L == 0L) {
                        log("写入被栈拒绝(在途=$inFlight, 连续=$writeRejectCount)，等回调后续投")
                    }
                    break
                }
                inFlight++
                noteSentLocked(data.size)
            }
        }
    }

    /**
     * 吞吐统计（仅在 [writeLock] 内调用）：每 [THROUGHPUT_LOG_WINDOW_MS] 打一条
     * "BLE 写吞吐: N KB/s"，用于台架/用户反馈里判断瓶颈在链路还是别处。
     */
    private fun noteSentLocked(bytes: Int) {
        val now = android.os.SystemClock.elapsedRealtime()
        if (tpWindowStartMs == 0L) tpWindowStartMs = now
        tpWindowBytes += bytes
        tpTotalBytes += bytes
        val dt = now - tpWindowStartMs
        if (dt >= THROUGHPUT_LOG_WINDOW_MS) {
            val kbps = (tpWindowBytes * 1000L) / (dt * 1024L)
            log(
                "BLE 写吞吐: ${kbps} KB/s（窗口 ${tpWindowBytes}B/${dt}ms, " +
                    "在途=$inFlight, 累计 ${tpTotalBytes / 1024}KB）"
            )
            tpWindowStartMs = now
            tpWindowBytes = 0L
        }
    }

    /**
     * 写看门狗到点：清空未发队列并把"链路写失败"通知上层（E02）。
     *
     * 为什么整队清掉：一次回调丢失后，后续帧会一条条继续超时；留着它们只会在用户
     * 重试时先发一堆过期帧。真正要保的是"必须报失败、不能静默卡死"。
     */
    private fun onWriteTimedOut() {
        val dropped: Int
        synchronized(writeLock) {
            // 回调恰好同时到达时，以回调为准（inFlight 已被 onCharacteristicWrite 释放）
            if (inFlight == 0) return
            inFlight = 0
            dropped = writeQueue.size
            writeQueue.clear()
        }
        log("写超时: ${WRITE_TIMEOUT_MS}ms 内未收到 GATT 写回调，已丢弃 $dropped 个待发帧")
        onWriteTimeout?.invoke()
    }

    @Suppress("DEPRECATION")
    @SuppressLint("MissingPermission")
    private fun writeCharacteristicLegacy(
        gatt: BluetoothGatt,
        char: BluetoothGattCharacteristic,
        data: ByteArray
    ): Boolean {
        char.value = data
        char.writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        return gatt.writeCharacteristic(char)
    }

    /** 用户主动断开: 屏蔽自动重连, 并清掉所有在途定时器 */
    @SuppressLint("MissingPermission")
    fun disconnect() {
        isUserDisconnect = true
        connected = false
        reconnectRunnable?.let { handler.removeCallbacks(it) }
        reconnectRunnable = null
        releaseGatt()
        _connectionState.postValue(ConnectionState.Disconnected)
        log("已断开连接")
    }

    @SuppressLint("MissingPermission")
    private fun disconnectExisting() {
        releaseGatt()
    }

    private fun scheduleReconnect() {
        // 配对模型 V2：已绑定设备被对端拒绝（3s 内终止）时，重试同一个连接只会重复失败
        if (rejectedPairing) return
        // 可能被 GATT 失败与断连两条路径同时触发, 这里合并成一次
        if (reconnectAttempts.get() >= RECONNECT_MAX_ATTEMPTS || isUserDisconnect) return
        handler.removeCallbacksAndMessages(RECONNECT_TOKEN)
        reconnectAttempts.incrementAndGet()
        log("尝试重连 (${reconnectAttempts.get()}/${RECONNECT_MAX_ATTEMPTS})...")

        val runnable = Runnable {
            val mac = lastConnectedMac ?: return@Runnable
            try {
                val device = bluetoothAdapter?.getRemoteDevice(mac) ?: return@Runnable
                _connectionState.postValue(ConnectionState.Connecting)
                bluetoothGatt = device.connectGatt(context, false, gattCallback)
                armConnectTimeout()
            } catch (e: SecurityException) {
                log("重连失败：缺少权限")
            }
        }
        reconnectRunnable = runnable
        handler.postAtTime(runnable, RECONNECT_TOKEN, android.os.SystemClock.uptimeMillis() + RECONNECT_DELAY_MS)
    }

    @SuppressLint("MissingPermission")
    fun getRemoteDevice(address: String): BluetoothDevice? {
        return try {
            bluetoothAdapter?.getRemoteDevice(address)
        } catch (e: IllegalArgumentException) {
            null
        }
    }

    private fun resumeConnectContinuation(result: Boolean) {
        synchronized(this) {
            if (!connectContinuationResumed) {
                connectContinuationResumed = true
                connectContinuation?.resume(result)
                connectContinuation = null
            }
        }
    }

    private val scanLock = Any()

    /**
     * 一台扫描结果的**配对态标记**：广播包里的 Service Data AD（0x16 / UUID 0xFFE0）。
     *
     * 优先读 `ScanRecord.getServiceData`（系统合并广播包 + 扫描响应后解析），
     * 再退回原始 AD 字节（防御不同机型的解析差异）。
     */
    private fun pairingModeOf(result: ScanResult): Boolean =
        try {
            val serviceData = result.scanRecord?.getServiceData(ParcelUuid(SERVICE_UUID))
            PairingAdv.isPairingPayload(serviceData) ||
                    PairingAdv.isPairingMode(result.scanRecord?.bytes)
        } catch (t: Throwable) {
            // 解析广播失败不能影响扫描主流程：按"无配对标记"处理（旧固件同口径）
            false
        }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val device = result.device
            @SuppressLint("MissingPermission")
            val name = device.name
            // 原始结果留痕：真机排障时能区分"扫描没收到 / 收到但被过滤"（V7.0.0）
            Log.d(
                TAG,
                "scan ${device.address} name=$name rssi=${result.rssi} " +
                    "advLen=${result.scanRecord?.bytes?.size ?: 0} " +
                    "pairing=${runCatching { pairingModeOf(result) }.getOrDefault(false)}"
            )
            if (name == null || !name.startsWith(DEVICE_NAME_PREFIX)) return

            val serial = name.removePrefix(DEVICE_NAME_PREFIX)
            // 配对模型 V2：「已发现」只显示广播标记 = 配对模式的设备（旧固件无标记 ⇒ false）
            val pairing = pairingModeOf(result)
            lastScanPairingMode[device.address.uppercase()] = pairing
            val info = DeviceInfo(device, name, serial, result.rssi, pairing)

            // [D2] 按 MAC 记下广播名，供"没有扫描缓存时"的已配对连接做四重校验第③项
            namePrefs.edit().putString(device.address, name).apply()

            val current: MutableList<DeviceInfo>
            synchronized(scanLock) {
                current = _scannedDevices.value?.toMutableList() ?: mutableListOf()
                val existing = current.indexOfFirst { it.device.address == device.address }
                if (existing >= 0) {
                    current[existing] = info
                } else {
                    current.add(info)
                }
            }
            _scannedDevices.postValue(current)
        }

        override fun onScanFailed(errorCode: Int) {
            log("扫描失败，错误码: $errorCode")
        }
    }

    fun log(msg: String) {
        Log.d(TAG, msg)
        _logMessages.postValue(msg)
    }

    /**
     * 释放全部资源。调用后本对象不可再用。
     * 注意: 这是 Application 级别的长生命周期对象, 正常流程不会走到这里。
     */
    fun destroy() {
        isUserDisconnect = true
        connected = false
        stopScan()
        releaseGatt()
        handler.removeCallbacksAndMessages(null)
        _connectionState.postValue(ConnectionState.Disconnected)
    }
}
