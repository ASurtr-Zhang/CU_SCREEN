package com.asurtr.cuso4__v1.glasses

import androidx.lifecycle.Observer
import com.asurtr.cuso4__v1.ble.BLEClient
import com.asurtr.cuso4__v1.ble.FileTransferManager
import com.asurtr.cuso4__v1.ble.FileTransferManager.TransferState
import com.asurtr.cuso4__v1.ble.ProtocolHelper
import com.asurtr.cuso4__v1.service.GenerationController
import com.asurtr.cuso4__v1.util.PreferenceHelper
import java.io.File

/** 播放状态（0x27 的 ANIM + 暂停位）。**UNKNOWN = 本次连接还没收到过 0x27**，不猜。 */
enum class GlassesPlayState { UNKNOWN, IDLE, PLAYING, PAUSED }

/**
 * 眼镜屏的数据快照（V2 §2.2 C10 `GlassesFacts`）。
 *
 * **全部来自既有事实源**，本对象不持有/不新造任何业务状态：
 *  · 连接/设备名：`BLEClient.connectionState/connectedDeviceName`；
 *  · 电量/温度/充电：`BLEClient.batteryReply` → `ProtocolHelper.parseBatteryReply`（与 ControlViewModel 同一解析）；
 *  · 播放/低电：`BLEClient.statusReply` → `ProtocolHelper.parseStatusReply/parseStatusFlags`（同一解析）；
 *  · 发送：`FileTransferManager.transferState/transferProgress`（COMPLETED 且 `dataMode=NORMAL`
 *    ⇒ 最近一次 `.cu` 分发成功；OTA 完成不算）；
 *  · 生成：`GenerationController.state/result`（应用级单例，不依赖图片页）；
 *  · 亮度：`PreferenceHelper.getBrightness()`（亮度没有设备回报位，仍以本机 prefs 为准，见 R5-E14）；
 *  · 最近文件：`CUSO4Application.newestGenerated()`（既有“最新一份 .cu”定义）。
 */
data class GlassesFacts(
    val connected: Boolean = false,
    val deviceName: String? = null,
    val batteryPercent: Int? = null,
    val charging: Boolean = false,
    val lowBattery: Boolean = false,
    val playState: GlassesPlayState = GlassesPlayState.UNKNOWN,
    val brightnessPercent: Int = 50,
    val temperatureC: Float? = null,
    val generating: Boolean = false,
    val generatePercent: Int = 0,
    val generated: Boolean = false,
    val transferring: Boolean = false,
    val transferPercent: Int = 0,
    val sent: Boolean = false,
    val latestFileAgeSec: Long? = null,
    /** 图片页队列项数（P2；眼镜屏“队列 N 项”）。 */
    val queueSize: Int = 0,
    /** 当前档位/压缩开关下的图片张数上限（P2；0 = 端口未装/容量不可知）。 */
    val queueCapacity: Int = 0,
    /** 队列里有文字/GIF/视频/导入素材（P2 拍照前置校验；true ⇒ 不拍）。 */
    val queueBlocked: Boolean = false,
    /** Activity 侧队列端口是否已安装（P2；false ⇒ 拍完无处入队）。 */
    val queuePortAvailable: Boolean = false,
) {
    /**
     * 状态屏“文件状态”四态（Home 改造）。
     *
     * 只是 [generating]/[generated]/[sent] 三个**既有事实**的只读派生，
     * 不新增来源、不缓存；判定规则集中在 [GlassesFileStatus.resolve]。
     */
    val fileStatus: GlassesFileStatus
        get() = GlassesFileStatus.resolve(generating, generated, sent)
}

/**
 * 1 Hz 刷新的只读聚合器（V2 §2.2 C10 / §3.1）。
 *
 * 线程：`start/stop/snapshot` 全部主线程（控制器在 `Started/Closed` 与 1 Hz tick 里调）；
 * LiveData 用 `observeForever`，值存普通字段，`snapshot()` 时现读 prefs 并把“最近文件年龄”
 * 折成展示用秒数。**不写任何 LiveData、不碰 BLE 指令、不打开生成**。
 */
class GlassesStatusAggregator internal constructor(
    private val ble: BLEClient,
    private val transfer: FileTransferManager,
    private val prefs: PreferenceHelper,
    private val newestGenerated: () -> File?,
    private val tracker: GlassesLatestCuTracker? = null,
    private val now: () -> Long = System::currentTimeMillis,
) {

    private var started = false

    private var connected = false
    private var deviceName: String? = null
    private var batteryPercent: Int? = null
    private var charging = false
    private var lowBattery = false
    private var playState = GlassesPlayState.UNKNOWN
    private var temperature: Float? = null

    private var generating = false
    private var generatePercent = 0

    private var transferState: TransferState = TransferState.IDLE
    private var transferPercent = 0
    private var sent = false

    /** 最近一次生成的 .cu（启动时按既有 `newestGenerated()` 取一次，生成成功/失败后更新）。 */
    private var generatedFile: File? = null

    private val connectionObserver = Observer<BLEClient.ConnectionState> { state ->
        connected = state is BLEClient.ConnectionState.Connected
        if (!connected) {
            // 断开即清“实时值”，避免把上一台设备的电量/播放状态显示在未连接屏
            batteryPercent = null
            temperature = null
            charging = false
            lowBattery = false
            playState = GlassesPlayState.UNKNOWN
        }
    }

    private val nameObserver = Observer<String?> { deviceName = it }

    private val batteryObserver = Observer<ByteArray> { data ->
        val payload = payload(data) ?: return@Observer
        val reply = ProtocolHelper.parseBatteryReply(payload)
        batteryPercent = reply.percentage.coerceIn(0, 100)
        temperature = reply.temperature.takeUnless { it.isNaN() }
        if (reply.chargeStatus >= 0) charging = reply.chargeStatus == 1
    }

    private val statusObserver = Observer<ByteArray> { data ->
        val payload = payload(data) ?: return@Observer
        val status = ProtocolHelper.parseStatusReply(payload) ?: return@Observer
        val flags = ProtocolHelper.parseStatusFlags(payload) ?: return@Observer
        lowBattery = flags.lowBattery
        charging = flags.charging
        playState = when {
            flags.paused -> GlassesPlayState.PAUSED
            status.status == 1 -> GlassesPlayState.PLAYING
            else -> GlassesPlayState.IDLE
        }
    }

    private val transferStateObserver = Observer<TransferState> { state ->
        transferState = state
        when (state) {
            TransferState.SENDING_HEADER,
            TransferState.SENDING_DATA,
            TransferState.WAITING_ERASE_ACK,
            TransferState.WAITING_ERASE_DONE -> sent = false

            // Home 改造：只有既有 `.cu` 发送路径（NORMAL）的 COMPLETED 才算“已发送至设备”。
            // 固件 OTA 复用同一个 FileTransferManager，完成后不能把眼镜屏的文件状态改写成“已发送”。
            TransferState.COMPLETED -> {
                sent = transfer.dataMode == FileTransferManager.DataMode.NORMAL
                transferPercent = 100
            }

            else -> Unit
        }
    }

    private val transferProgressObserver = Observer<Float> { progress ->
        transferPercent = (progress * 100f).toInt().coerceIn(0, 100)
    }

    private val generationStateObserver = Observer<GenerationController.State> { state ->
        generating = state?.running == true
        generatePercent = (state?.percent ?: 0).coerceIn(0, 100)
    }

    private val generationResultObserver = Observer<GenerationController.Outcome?> { outcome ->
        val result = outcome?.result ?: return@Observer
        // P2 R1：只在**成功且文件有效**时更新；失败/取消保留旧值。
        // 手机队列与眼镜任务都写同一个“最近文件”，但归属只用于结果消费，不在这里分家。
        if (!result.success) return@Observer
        val ref = tracker?.onGenerated(result.file, sourceOf(outcome.owner))
            ?: result.file?.takeIf { it.isFile && it.length() > 0L }?.let {
                CuRef(it, sourceOf(outcome.owner), now())
            }
        if (ref != null) {
            generatedFile = ref.file
            // Home 改造：新文件还没发送 ⇒ 四态回到“已生成”，不能沿用上一次的“已发送”。
            sent = false
        }
    }

    fun start() {
        if (started) return
        started = true
        generatedFile = tracker?.refresh(newestGenerated())?.file
            ?: newestGenerated()?.takeIf { it.isFile && it.length() > 0L }
        ble.connectionState.observeForever(connectionObserver)
        ble.connectedDeviceName.observeForever(nameObserver)
        ble.batteryReply.observeForever(batteryObserver)
        ble.statusReply.observeForever(statusObserver)
        transfer.transferState.observeForever(transferStateObserver)
        transfer.transferProgress.observeForever(transferProgressObserver)
        GenerationController.state.observeForever(generationStateObserver)
        GenerationController.result.observeForever(generationResultObserver)

        // 启动时补一次“当前值”（observeForever 会立即回调，但连接态由 LiveData 初始值决定）
        connected = ble.connectionState.value is BLEClient.ConnectionState.Connected
        deviceName = ble.connectedDeviceName.value
        generationStateObserver.onChanged(GenerationController.state.value ?: GenerationController.State())
        transferStateObserver.onChanged(transfer.transferState.value ?: TransferState.IDLE)
    }

    fun stop() {
        if (!started) return
        started = false
        ble.connectionState.removeObserver(connectionObserver)
        ble.connectedDeviceName.removeObserver(nameObserver)
        ble.batteryReply.removeObserver(batteryObserver)
        ble.statusReply.removeObserver(statusObserver)
        transfer.transferState.removeObserver(transferStateObserver)
        transfer.transferProgress.removeObserver(transferProgressObserver)
        GenerationController.state.removeObserver(generationStateObserver)
        GenerationController.result.removeObserver(generationResultObserver)
        generatedFile = null
        sent = false
    }

    /** 当前快照；`snapshot()` 不缓存，1 Hz 调用即最新。 */
    fun snapshot(): GlassesFacts {
        val file = generatedFile?.takeIf { it.isFile && it.length() > 0L }
        val ageSec = file?.let {
            ((now() - it.lastModified()).coerceAtLeast(0L) / 1000L)
        }
        return GlassesFacts(
            connected = connected,
            deviceName = deviceName,
            batteryPercent = batteryPercent,
            charging = charging,
            lowBattery = lowBattery,
            playState = playState,
            brightnessPercent = prefs.getBrightness().coerceIn(0, 100),
            temperatureC = temperature,
            generating = generating,
            generatePercent = generatePercent,
            generated = file != null,
            transferring = FileTransferManager.isActiveTransfer(transferState),
            transferPercent = transferPercent,
            sent = sent,
            latestFileAgeSec = ageSec,
        )
    }

    private fun payload(frame: ByteArray): ByteArray? =
        runCatching { ProtocolHelper.parseFrame(frame)?.second }.getOrNull()

    private fun sourceOf(owner: GenerationController.Owner): CuSource =
        when (owner) {
            GenerationController.Owner.PHONE_QUEUE -> CuSource.PHONE_QUEUE
            GenerationController.Owner.GLASSES_SINGLE -> CuSource.GLASSES_SINGLE
        }
}
