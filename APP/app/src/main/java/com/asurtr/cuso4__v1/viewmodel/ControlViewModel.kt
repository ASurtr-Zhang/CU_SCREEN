package com.asurtr.cuso4__v1.viewmodel

import android.app.Application
import android.os.Handler
import android.os.Looper
import androidx.lifecycle.AndroidViewModel
import com.asurtr.cuso4__v1.CUSO4Application
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.Observer
import androidx.lifecycle.viewModelScope
import com.asurtr.cuso4__v1.BuildConfig
import com.asurtr.cuso4__v1.R
import com.asurtr.cuso4__v1.ble.BLEClient
import com.asurtr.cuso4__v1.ble.BLEConstants
import com.asurtr.cuso4__v1.ble.ProtocolHelper
import com.asurtr.cuso4__v1.extension.ExtHostState
import com.asurtr.cuso4__v1.util.DeveloperMode
import com.asurtr.cuso4__v1.util.PreferenceHelper
import com.asurtr.cuso4__v1.util.UpdateChecker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 控制 Tab 的状态中枢: 亮度/背光/旋转/暂停继续、电量与温度、固件版本、错误计数、播放统计、日志、更新检查。
 *
 * V4.1.0 起播放/充电状态以 **CMD=0x27 状态位**为唯一权威来源 (按键、APP 命令、过温、充电、
 * 低电、关机前固件都会主动上报), CMD=0x31 事件另走 [deviceEvent] 给 UI 弹提示。
 *
 * 所有来自设备的应答都通过 [BLEClient] 的 LiveData 以 observeForever 订阅,
 * 由 [setBleClient] 统一注册、[onCleared] 统一注销。
 */
class ControlViewModel(application: Application) : AndroidViewModel(application) {

    /** 进程级容器（服务器客户端 / 型号 code / 设备网关都在这里） */
    private val app = application as CUSO4Application

    /** CMD=0x2A 的 9 个错误计数器; flashVerify 语义为"完整性校验失败" */
    data class ErrorReport(
        val crc16: Int = 0, val flashWrite: Int = 0, val flashVerify: Int = 0,
        val bleNotify: Int = 0, val otaCrc32: Int = 0, val animLoad: Int = 0,
        val fileSize: Int = 0, val seqGaps: Int = 0, val hardFaults: Int = 0
    )

    private val prefs = PreferenceHelper(application)

    private val _brightness = MutableLiveData(prefs.getBrightness())
    val brightness: LiveData<Int> = _brightness

    private val _backlightOn = MutableLiveData(prefs.getBacklight())
    val backlightOn: LiveData<Boolean> = _backlightOn

    private val _rotation = MutableLiveData(prefs.getRotation())

    /** 信号增强模式: false=0dBm (默认), true=+7dBm; 以设备 0x3F 应答为准 */
    private val _signalBoost = MutableLiveData(false)
    val signalBoost: LiveData<Boolean> = _signalBoost
    val rotation: LiveData<Int> = _rotation

    private val _isPaused = MutableLiveData(false)
    val isPaused: LiveData<Boolean> = _isPaused

    /** V4.1.0 0x27 bit1: 正在充电 (CHRG 有效) */
    private val _isCharging = MutableLiveData(false)
    val isCharging: LiveData<Boolean> = _isCharging

    /** V4.1.0 0x27 bit2: 已充满 (DONE 有效) */
    private val _isChargeDone = MutableLiveData(false)
    val isChargeDone: LiveData<Boolean> = _isChargeDone

    /** V4.1.0 0x27 bit3: 低电预警 (V < 3600mV, 尚未关机) */
    private val _isLowBattery = MutableLiveData(false)
    val isLowBattery: LiveData<Boolean> = _isLowBattery

    /**
     * 最近一次 0x31 事件的可直接显示文案 (已按事件码取好中英文案, 拔电带百分比);
     * null = 本次连接尚未收到过事件。UI 弹完 Toast/横幅后应调用 [consumeDeviceEvent] 复位,
     * 否则进程内换设备重连后旧文案会被再次投递。
     */
    private val _deviceEvent = MutableLiveData<String?>(null)
    val deviceEvent: LiveData<String?> = _deviceEvent

    /** 电量与电压: null = 尚未收到过 CMD=0x25 应答 (OTA 门禁靠它区分"未查询"与"真的 0%") */
    private val _batteryVoltage = MutableLiveData<Int?>(null)
    val batteryVoltage: LiveData<Int?> = _batteryVoltage

    private val _batteryPercentage = MutableLiveData<Int?>(null)
    val batteryPercentage: LiveData<Int?> = _batteryPercentage

    private val _chargeStatus = MutableLiveData(-1)
    val chargeStatus: LiveData<Int> = _chargeStatus

    /**
     * 设备温度 (°C); **null = 不可用** (传感器无效 / 尚未读到)。
     *
     * 固件 `0x25` 在 NTC 失效时发 `0x8000` 哨兵 (`ble_protocol.c` 的 `SendBatteryReply`),
     * 解析层已折成 NaN; 这里再折成 null, 让 UI 显示"温度不可用", 而不是 -3276.8°C
     * 或沿用上一次的旧读数 (R5-E17)。
     */
    private val _temperature = MutableLiveData<Float?>(null)
    val temperature: LiveData<Float?> = _temperature

    private val _fwVersion = MutableLiveData("")
    val fwVersion: LiveData<String> = _fwVersion

    /**
     * 最近一次 0x27 的 ANIM 状态 (0=空闲 1=播放中 2=已暂停)。
     * **只用于日志摘要** ([statusText]), 不给 UI: 控制页的状态文本由 [isPaused] /
     * [isCharging] 等状态位拼出来 (可本地化), 避免两套状态各说各话。
     */
    private var animStatus = 0

    private val _errorReport = MutableLiveData(ErrorReport())
    val errorReport: LiveData<ErrorReport> = _errorReport

    /**
     * CMD=0x30 播放统计; null = 尚未查询或应答不合法。
     * 用于验证帧周期余量（现行 50ms/帧 = 20FPS）与动态刷新跳行的实际收益。
     */
    private val _stats = MutableLiveData<ProtocolHelper.StatsReply?>(null)
    val stats: LiveData<ProtocolHelper.StatsReply?> = _stats

    private val _logMessages = MutableLiveData("")
    val logMessages: LiveData<String> = _logMessages

    private val _isRefreshing = MutableLiveData(false)
    val isRefreshing: LiveData<Boolean> = _isRefreshing

    private var bleClient: BLEClient? = null

    private var batteryObserver: Observer<ByteArray>? = null
    private var statusObserver: Observer<ByteArray>? = null
    private var fwVersionObserver: Observer<ByteArray>? = null
    private var errorReportObserver: Observer<ByteArray>? = null
    private var statsObserver: Observer<ProtocolHelper.StatsReply?>? = null
    private var eventReportObserver: Observer<ProtocolHelper.DeviceEvent?>? = null
    private var deviceResetAckObserver: Observer<Long>? = null
    private var signalBoostObserver: Observer<Boolean?>? = null

    /** 设备已接受复位的时间戳 (CMD=0x38); null = 还没收到过 */
    private val _deviceResetAck = MutableLiveData<Long?>()
    val deviceResetAck: LiveData<Long?> = _deviceResetAck

    private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
    private val mainHandler = Handler(Looper.getMainLooper())

    /** 刷新按钮的禁用时长 (等设备应答就够了) */
    private val refreshResetRunnable = Runnable { _isRefreshing.value = false }

    /** 换绑 BLE 客户端: 先注销旧观察者再注册新的, 可重复调用 */
    fun setBleClient(client: BLEClient?) {
        removeBleObservers()
        bleClient = client
        client ?: return

        // 显式写出泛型参数: 赋值目标是可空类型 (Observer<T>?), 裸 SAM 构造器
        // `Observer { }` 在可空期望类型下推不出 T, Kotlin 会报 "Not enough information
        // to infer type argument for 'T'" (ImageQueueViewModel 同样用显式写法)
        batteryObserver = Observer<ByteArray> { processBatteryReply(it) }.also { client.batteryReply.observeForever(it) }
        statusObserver = Observer<ByteArray> { processStatusReply(it) }.also { client.statusReply.observeForever(it) }
        fwVersionObserver = Observer<ByteArray> { processFwVersionReply(it) }.also { client.fwVersionReply.observeForever(it) }
        errorReportObserver = Observer<ByteArray> { processErrorReport(it) }.also { client.errorReport.observeForever(it) }
        statsObserver = Observer<ProtocolHelper.StatsReply?> { processStatsReply(it) }.also { client.statsReply.observeForever(it) }
        eventReportObserver = Observer<ProtocolHelper.DeviceEvent?> { processEventReport(it) }
            .also { client.eventReport.observeForever(it) }
        deviceResetAckObserver = Observer<Long> { _deviceResetAck.value = it }
            .also { client.deviceResetAck.observeForever(it) }
        signalBoostObserver = Observer<Boolean?> { on -> if (on != null) _signalBoost.value = on }
            .also { client.signalBoostReply.observeForever(it) }
    }

    private fun removeBleObservers() {
        bleClient?.let { c ->
            batteryObserver?.let { c.batteryReply.removeObserver(it) }
            statusObserver?.let { c.statusReply.removeObserver(it) }
            fwVersionObserver?.let { c.fwVersionReply.removeObserver(it) }
            errorReportObserver?.let { c.errorReport.removeObserver(it) }
            statsObserver?.let { c.statsReply.removeObserver(it) }
            eventReportObserver?.let { c.eventReport.removeObserver(it) }
            deviceResetAckObserver?.let { c.deviceResetAck.removeObserver(it) }
            signalBoostObserver?.let { c.signalBoostReply.removeObserver(it) }
        }
        batteryObserver = null
        statusObserver = null
        fwVersionObserver = null
        errorReportObserver = null
        statsObserver = null
        eventReportObserver = null
        deviceResetAckObserver = null
        signalBoostObserver = null
    }

    // ── 下行控制指令 ──
    //
    // REQ §15：控制页不再提供设备选择/切换（设备选择只归设备页）；这里的命令一律作用于
    // 当前生效设备，未连接时由控制页禁用入口，不再暴露设备切换接口。

    fun setBrightness(value: Int) {
        val level = value.coerceIn(0, 100)
        _brightness.value = level
        ExtHostState.updateBrightness(level)
        prefs.setBrightness(level)
        bleClient?.let {
            it.write(ProtocolHelper.makeSetBrightness(level))
            appendLog("设置亮度: $level%")
        }
    }

    fun toggleBacklight() {
        val newState = !(_backlightOn.value ?: true)
        _backlightOn.value = newState
        prefs.setBacklight(newState)
        bleClient?.let {
            it.write(ProtocolHelper.makeBacklight(if (newState) 1 else 0))
            // [D7] 开背光时固件会按自己的"保存亮度"恢复 duty（可能是 100%），
            // 与本机滑杆不一致；开背光后立即把当前亮度重发一次，保证两边一致。
            if (newState) {
                val level = (_brightness.value ?: 50).coerceIn(0, 100)
                it.write(ProtocolHelper.makeSetBrightness(level))
            }
            appendLog("背光: ${if (newState) "开" else "关"}")
        }
    }

    /**
     * [D7] 连接建立后把本机保存的控制项**主动下发一次**。
     *
     * 设备断电重启/换手机后会回到自己的默认值（背光 100%、方向 0°），而 `0x27` 只回报
     * 背光开关与方向、**没有亮度字段**，所以亮度必须由 APP 在连接后主动同步，否则会出现
     * "APP 显示 0% / 设备满亮"的不一致。方向与背光也一并下发，避免设备旧档位覆盖。
     */
    fun syncControlItemsToDevice() {
        val client = bleClient ?: return
        if (!client.isConnected()) return
        val level = (_brightness.value ?: 50).coerceIn(0, 100)
        val backlight = _backlightOn.value ?: true
        val rotation = (_rotation.value ?: 0).coerceIn(0, 3)
        ExtHostState.updateBrightness(level)
        client.write(ProtocolHelper.makeSetBrightness(level))
        client.write(ProtocolHelper.makeBacklight(if (backlight) 1 else 0))
        client.write(ProtocolHelper.makeSetRotation(rotation))
        client.write(ProtocolHelper.makeQuerySignalBoost())
        appendLog(
            "已同步控制项: 亮度 $level%, 背光 ${if (backlight) "开" else "关"}, 旋转 ${rotation * 90}°"
        )
    }

    /** 信号增强开关: true → +7dBm, false → 0dBm (设备侧落盘, 重连后查询回灌) */
    fun setSignalBoost(on: Boolean) {
        _signalBoost.value = on
        bleClient?.let {
            it.write(ProtocolHelper.makeSetSignalBoost(on))
            appendLog("信号增强: ${if (on) "开 (+7dBm)" else "关 (0dBm)"}")
        }
    }

    /** 查询设备当前信号增强状态 (0x3E → 0x3F) */
    fun querySignalBoost() {
        bleClient?.querySignalBoost()
    }

    fun setRotation(direction: Int) {
        val dir = direction.coerceIn(0, 3)
        _rotation.value = dir
        prefs.setRotation(dir)
        bleClient?.let {
            it.write(ProtocolHelper.makeSetRotation(dir))
            appendLog("屏幕旋转: ${dir * 90}°")
        }
    }

    /**
     * 暂停播放 (CMD=0x23 action=0)。
     *
     * V4.1.0 起发的是**单向命令**: 不再用"取反当前状态"猜 action —— 按钮语义完全由
     * UI 状态 ([isPaused]) 决定, 因此即使 APP 侧状态是旧的也不会发出方向相反的指令
     * (设备那边有画面, 一切以设备为准)。
     */
    fun pausePlayback() {
        bleClient?.write(ProtocolHelper.makePauseResume(0))
        appendLog("已发送: 暂停播放")
    }

    /** 继续播放 (CMD=0x23 action=1); 实际状态等设备 0x27/0x31 回报再更新 */
    fun resumePlayback() {
        bleClient?.write(ProtocolHelper.makePauseResume(1))
        appendLog("已发送: 继续播放")
    }

    fun requestBattery() {
        bleClient?.let {
            it.write(ProtocolHelper.makeGetBattery())
            appendLog("请求电量信息")
        }
    }

    /** 主动刷新状态与固件版本; 1 秒内禁用按钮防连点 */
    fun refreshStatus() {
        _isRefreshing.value = true
        bleClient?.let {
            it.write(ProtocolHelper.makeQueryStatus())
            it.write(ProtocolHelper.makeQueryFwVersion())
            appendLog("刷新设备状态...")
        }
        mainHandler.removeCallbacks(refreshResetRunnable)
        mainHandler.postDelayed(refreshResetRunnable, 1000)
    }

    /** 查询播放统计 (CMD=0x2F → 0x30); 结果经 [stats] 暴露给 UI */
    fun queryStats() {
        bleClient?.queryStats()
    }

    /**
     * 设备复位 (CMD=0x37): 语义等同按一下设备的复位键。
     *
     * 设备先回 0x38 ([deviceResetAck]), 随后软复位并重新开机 ⇒ BLE 会断开;
     * 传输/擦除中固件回 NACK(0x02) 拒绝 (不会写坏在传数据)。
     * APP 只在用户确认后调用 —— 绝不能做成"点一下就悄悄重启"。
     */
    fun resetDevice() {
        bleClient?.let {
            it.requestDeviceReset()
            appendLog("已请求设备复位 (设备将重启)")
        }
    }

    // ── 设备应答 ──

    /**
     * CMD=0x25: 电压 / 百分比 / 充电状态 / 温度 (缺字段时保留原值)。
     *
     * 顺带把 ChargeStatus(0=未充电 1=充电中 2=已充满) 同步到 [isCharging] / [isChargeDone]:
     * 控制页的状态文本与"⚡ 充电中"标签来自两处数据 (0x25 / 0x27), 不同步就会出现
     * "一边说充电中、一边说未充电"的自相矛盾。
     */
    fun processBatteryReply(data: ByteArray) {
        val payload = payloadOf(data) ?: return
        val reply = ProtocolHelper.parseBatteryReply(payload)
        _batteryVoltage.value = reply.voltage
        _batteryPercentage.value = reply.percentage
        _chargeStatus.value = reply.chargeStatus
        if (reply.chargeStatus >= 0) {
            _isCharging.value = reply.chargeStatus == 1
            _isChargeDone.value = reply.chargeStatus == 2
        }
        // E17: NaN / 0x8000 哨兵 ⇒ null ⇒ UI 显示"温度不可用"; 不保留过期读数
        ExtHostState.updateBattery(
            percent = reply.percentage,
            chargeStatus = reply.chargeStatus,
            tempC = reply.temperature,
        )
        val temp = reply.temperature.takeUnless { it.isNaN() }
        if (_temperature.value != temp) {
            _temperature.value = temp
            appendLog(if (temp == null) "温度: 传感器无效, 显示不可用" else "温度: ${temp}°C")
        }
        appendLog("电量: ${reply.voltage}mV, ${reply.percentage}%")
    }

    /**
     * CMD=0x27: `payload[0]` = ANIM 状态 (0=空闲 1=播放中 2=已暂停),
     * `payload[1]` = V4.1.0 状态位 (已暂停/充电中/已充满/低电/关机流程中)。
     *
     * 固件在按键暂停继续、APP 命令、过温自动停播恢复、充电开始充满、低电、关机前
     * 都会主动发这帧, 因此这里是播放/充电状态**唯一**的权威来源。
     */
    fun processStatusReply(data: ByteArray) {
        val payload = payloadOf(data) ?: return
        val status = ProtocolHelper.parseStatusReply(payload)
        val flags = ProtocolHelper.parseStatusFlags(payload)
        if (status == null || flags == null) {
            appendLog(
                "状态帧长度不合规 (payload=${payload.size}B, " +
                    "期望 ${BLEConstants.STATUS_REPLY_BYTES}B), 已忽略"
            )
            return
        }

        _isPaused.value = flags.paused
        _isCharging.value = flags.charging
        _isChargeDone.value = flags.chargeDone
        _isLowBattery.value = flags.lowBattery
        // E14: bit5 / bit6-7 = 设备实际背光开关与屏幕方向 ⇒ 回灌 UI/prefs
        syncControlItems(flags)
        animStatus = status.status
        ExtHostState.updateStatus(
            paused = flags.paused,
            chargingNow = flags.charging,
            lowNow = flags.lowBattery,
            animStatus = status.status,
        )
        appendLog("设备状态: ${statusText(status.status, flags)}")
    }

    /**
     * **E14 — 控制项以设备为准回灌**：`0x27` 的 bit5 = 背光用户开关、bit6-7 = 屏幕方向。
     *
     * 为什么必须回灌：换手机 / 设备断电重连后，本机 prefs 可能与设备实际档位不一致
     * (设备侧这三项 V4.11.17 起已落盘并回报)。连接就绪时 APP 自动发一次 `0x26`，
     * 设备回的那帧 `0x27` 会走到这里 ⇒ 界面与 prefs 立刻对齐，用户不会看到
     * "APP 显示背光开、设备其实是关"。
     *
     * 口径与限制：
     *  · **以设备为准**（R5 审计 §7 建议）：只在值不一致时写 prefs，不反向发送指令；
     *  · **亮度没有对应位**（0x27 只报"背光开/关"），亮度仍以本机 prefs 为准；
     *  · 无设备 / 旧固件不置 bit5-7 ⇒ 解析结果恰好等于默认值 (背光关/方向 0)，
     *    这里会把它当成设备事实回灌 —— 这是当前唯一固件版本的协议语义 (本工程
     *    只服务同版固件，不做跨版本兼容猜测)。
     */
    private fun syncControlItems(flags: ProtocolHelper.StatusFlags) {
        if (_backlightOn.value != flags.backlightOn) {
            _backlightOn.value = flags.backlightOn
            prefs.setBacklight(flags.backlightOn)
            appendLog("背光(设备实际): ${if (flags.backlightOn) "开" else "关"}")
        }
        if (_rotation.value != flags.rotation) {
            _rotation.value = flags.rotation
            prefs.setRotation(flags.rotation)
            appendLog("屏幕方向(设备实际): ${flags.rotation * 90}°")
        }
    }

    /**
     * CMD=0x31: 设备主动上报事件 (V4.1.0)。
     *
     * [BLEClient] 已做过长度校验; 这里只负责转成可显示文案、
     * 写日志, 并存进 deviceEvent 让 UI 弹 Toast/横幅。
     *
     * @param event null = 帧无效 (长度不足 2B), 只记日志不弹提示
     */
    fun processEventReport(event: ProtocolHelper.DeviceEvent?) {
        if (event == null) {
            appendLog("事件帧无效 (长度不足 2B), 已忽略")
            return
        }
        val text = eventText(event)
        appendLog("设备事件: $text")
        _deviceEvent.value = text
    }

    /** UI 提示过之后复位 [deviceEvent], 避免同一条提示被重复投递 */
    fun consumeDeviceEvent() {
        _deviceEvent.value = null
    }

    /** CMD=0x29: 主版本.次版本 */
    fun processFwVersionReply(data: ByteArray) {
        val payload = payloadOf(data) ?: return
        val reply = ProtocolHelper.parseFwVersionReply(payload)
        val version = "${reply.major}.${reply.minor}.${reply.patch}"
        _fwVersion.value = version
        appendLog("固件版本: $version")
    }

    /** CMD=0x2A: 9 个累计错误计数器 */
    fun processErrorReport(data: ByteArray) {
        val payload = payloadOf(data) ?: return
        val reply = ProtocolHelper.parseErrorReport(payload)
        _errorReport.value = ErrorReport(
            crc16 = reply.crc16,
            flashWrite = reply.flashWrite,
            flashVerify = reply.flashVerify,
            bleNotify = reply.bleNotify,
            otaCrc32 = reply.otaCrc32,
            animLoad = reply.animLoad,
            fileSize = reply.fileSize,
            seqGaps = reply.seqGaps,
            hardFaults = reply.hardFaults
        )
    }

    /**
     * CMD=0x30: 播放统计 (最近/平均帧周期、已播记录、跳过行、读 Flash / 写屏 KB)。
     * 应答已在 [BLEClient] 侧解析, 长度不足 12B 时为 null, 此时保留上一次的值。
     */
    fun processStatsReply(reply: ProtocolHelper.StatsReply?) {
        if (reply == null) {
            appendLog("播放统计应答异常 (长度不足 12B), 已忽略")
            return
        }
        _stats.value = reply
        appendLog(
            "播放统计: 帧周期 ${reply.lastPeriodMs}/${reply.avgPeriodMs}ms(最近/平均), " +
                    "已播 ${reply.recordsPlayed} 条, 跳过 ${reply.skippedRows} 行, " +
                    "读 ${reply.readKb}KB, 写屏 ${reply.writeKb}KB"
        )
    }

    /**
     * 拆出完整帧的 payload; 畸形帧记一条日志并返回 null。
     * 所有 processXxx 共用这一处边界校验。
     */
    private fun payloadOf(data: ByteArray): ByteArray? {
        val parsed = ProtocolHelper.parseFrame(data)
        if (parsed == null) {
            appendLog("丢弃畸形应答帧")
            return null
        }
        return parsed.second
    }

    // ── 状态 / 事件文案 ──

    /**
     * 0x27 状态位 → 一行中文摘要 (只写日志, 不产生资源引用)。
     * 文案顺序按"用户最需要先知道的事"排: 关机流程 > 低电 > 充满 > 充电 > 暂停 > 播放。
     */
    private fun statusText(anim: Int, flags: ProtocolHelper.StatusFlags): String {
        val parts = mutableListOf<String>()
        if (flags.shuttingDown) parts.add("固件正在关机")
        if (flags.lowBattery) parts.add("电量低")
        if (flags.chargeDone) parts.add("已充满")
        if (flags.charging) parts.add("充电中")
        if (flags.paused) parts.add("已暂停")
        if (parts.isEmpty()) parts.add(if (anim == 1) "播放中" else "待机")
        return parts.joinToString(", ")
    }

    /** 0x31 事件码 → 可显示文案 (中英文案都在 strings.xml 里, 拔电事件带百分比) */
    private fun eventText(event: ProtocolHelper.DeviceEvent): String {
        val ctx = getApplication<Application>()
        return when (event.code) {
            BLEConstants.EVENT_PAUSED -> ctx.getString(R.string.event_paused)
            BLEConstants.EVENT_RESUMED -> ctx.getString(R.string.event_resumed)
            BLEConstants.EVENT_CHARGING -> ctx.getString(R.string.device_charging)
            BLEConstants.EVENT_CHARGE_DONE -> ctx.getString(R.string.device_charge_done)
            BLEConstants.EVENT_LOW_BATTERY -> ctx.getString(R.string.device_low_battery)
            BLEConstants.EVENT_STOPPED -> ctx.getString(R.string.device_stopped)
            BLEConstants.EVENT_PLUG_OUT ->
                ctx.getString(R.string.device_plug_out_with_pct, event.param.coerceIn(0, 100))
            else -> if (DeveloperMode.isEnabled()) {
                // B2c：事件码只在开发者模式显示；普通模式只给"状态异常"结论
                ctx.getString(R.string.device_event_unknown_dev, event.code)
            } else {
                ctx.getString(R.string.device_event_unknown_short)
            }
        }
    }

    /** 追加一行带时间戳的日志; 只在主线程调用, 因此用 setValue 保证不丢行 */
    @Synchronized
    private fun appendLog(msg: String) {
        val timestamp = timeFormat.format(Date())
        _logMessages.value = (_logMessages.value ?: "") + "[$timestamp] $msg\n"
    }

    // ── 更新检查 ──

    /**
     * 检查 APP 更新（**唯一更新源 = 我们自己的服务器**，V4.11.2 起）。
     *
     * 必须带 `product`（型号 code）：服务器按型号取包，缺了它就不下发
     * —— "说不清就不发"是服务器刻意的口径（见 `DESIGN_发布渠道_服务器分发_V1.md` §0.1）。
     */
    fun checkSoftwareUpdate(onResult: (UpdateChecker.CheckResult) -> Unit) {
        viewModelScope.launch(Dispatchers.IO) {
            val app = app
            onResult(
                UpdateChecker.checkSoftwareUpdate(
                    client = app.serverClient,
                    product = app.productCode,
                    localVersion = BuildConfig.VERSION_NAME
                )
            )
        }
    }

    /**
     * 检查固件更新。
     *
     * 必须带设备的 **SN（单数）**：P32 起固件**按变体**分发（8MB/32MB 的包不同），
     * 服务器据 SN 推出厂库里的变体；没连设备时不下发 —— 宁可不说，也不给错包。
     */
    fun checkFirmwareUpdate(currentVersion: String, onResult: (UpdateChecker.CheckResult) -> Unit) {
        viewModelScope.launch(Dispatchers.IO) {
            val app = app
            val sn = runCatching { app.deviceGateway.heldSn() }.getOrNull()
            onResult(
                UpdateChecker.checkFirmwareUpdate(
                    client = app.serverClient,
                    sn = sn,
                    localVersion = currentVersion
                )
            )
        }
    }

    override fun onCleared() {
        super.onCleared()
        mainHandler.removeCallbacks(refreshResetRunnable)
        removeBleObservers()
    }
}
