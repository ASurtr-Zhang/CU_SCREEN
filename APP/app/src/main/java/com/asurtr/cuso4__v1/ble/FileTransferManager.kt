package com.asurtr.cuso4__v1.ble

import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import com.asurtr.cuso4__v1.ble.BLEConstants.CMD_DATA_BLOCK
import com.asurtr.cuso4__v1.ble.BLEConstants.CMD_ERASE_DONE
import com.asurtr.cuso4__v1.ble.BLEConstants.CMD_GET_BATTERY
import com.asurtr.cuso4__v1.ble.BLEConstants.CMD_OTA_DATA
import com.asurtr.cuso4__v1.ble.BLEConstants.FLAG_ACK_REQ
import com.asurtr.cuso4__v1.ble.BLEConstants.FLAG_FIN
import com.asurtr.cuso4__v1.ble.BLEConstants.FLAG_RST
import com.asurtr.cuso4__v1.ble.BLEConstants.MAX_APP_DATA
import com.asurtr.cuso4__v1.ble.BLEConstants.HEADER_SIZE
import com.asurtr.cuso4__v1.ble.BLEConstants.NACK_ERR_BATTERY
import com.asurtr.cuso4__v1.ble.BLEConstants.NACK_ERR_CRC
import com.asurtr.cuso4__v1.ble.BLEConstants.NACK_ERR_FLASH_WRITE
import com.asurtr.cuso4__v1.ble.BLEConstants.NACK_ERR_INTEGRITY
import com.asurtr.cuso4__v1.ble.BLEConstants.NACK_ERR_OVERHEAT
import com.asurtr.cuso4__v1.ble.BLEConstants.NACK_ERR_SIZE
import com.asurtr.cuso4__v1.ble.BLEConstants.NACK_ERR_VERSION
import com.asurtr.cuso4__v1.ble.BLEConstants.WINDOW_SIZE
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File

/**
 * `.cu` / OTA 文件传输状态机: 擦除 → 文件头 → 滑动窗口数据块 → 累积 ACK 收尾。
 *
 * 状态迁移:
 * ```
 * IDLE ──startNormalTransfer/startOtaTransfer──> SENDING_HEADER ──> SENDING_DATA
 *  startEraseSequence: IDLE ──> WAITING_ERASE_ACK ──ACK──> WAITING_ERASE_DONE ──0x2C──> IDLE
 *                                              (回调 eraseCompleted 触发真正的数据传输)
 * 任意状态 ──致命 NACK / 重试超限 / 擦除超时──> ERROR ──cancelTransfer──> IDLE
 * ```
 *
 * 两个关键约定:
 *   · **进度只认设备回报的字节偏移**, 序列号一律由偏移反推 (`offset / 分片大小`)。
 *     32M 档文件会超过 65536 个分片, SEQ 必然回绕, 用 `maxOf` 比较序列号会全错。
 *   · 同一时刻最多只有一个 [sendDataBlocks] 循环在跑 (由 [isSending] 保证)。
 */
class FileTransferManager(private val bleClient: BLEClient) {

    companion object {
        private const val TAG = "FileTransferManager"
        /** 未收到 ACK 的重传超时 */
        // [V4.11.18] 300ms 太紧：设备每 10 块才回一次 ACK，窗口 10 块 × ~30ms/块
        // 就接近 300ms，实测每个窗口都会“ACK 超时→整窗重发”，一半空口时间浪费在重复块上。
        // 1500ms 覆盖最坏情况（连接间隔 30ms × 10 块 × 2 + 余量），仍能兜底真丢包。
        private const val ACK_TIMEOUT_MS = 1_500L
        /**
         * 连续 ACK 超时的上限（E01 兜底）：20 × 300ms = **6s 完全没有进度**即判失败。
         *
         * 为什么需要整体兜底：ACK 超时原本只"重发、不判失败"，一旦 MTU 协商异常/写回调丢失，
         * 数据帧根本到不了设备，UI 会永远停在 0%。6s 内一个 ACK 都没有，在 BLE
         * （连接间隔 10~25ms）下只可能是链路/协商坏了，继续重发没有意义。
         * 取 6s 而不是 1~2s：给擦除后首帧、连接参数切换留足余量，避免误杀正常传输。
         */
        private const val MAX_CONSECUTIVE_ACK_TIMEOUTS = 20
        /**
         * **OTA** 专用的 ACK 停滞上限：120 × 300ms = **36s**。
         *
         * OTA 的 0x10 头会在固件后台擦 256KB 暂存区（`ble_protocol.c` 注释：typ 0.6s、
         * 单块手册最坏 2s×4=8s、带重试 24s），期间固件只回**一帧** `NACK 0x02` 然后静默，
         * 等擦完才开始回真正的 ACK。若沿用 6s，会把一次正常的"后台擦除"误判成设备无响应。
         * 36s ≈ 最坏 24s + 余量，仍远小于网关 4 分钟的整体超时。
         */
        private const val MAX_OTA_ACK_TIMEOUTS = 120
        /** 擦除指令未回 ACK 的重试间隔 */
        private const val ERASE_ACK_RETRY_MS = 5000L
        /** 可重试 NACK (CRC / Flash 写) 连续出现的上限, 超过即判定失败 */
        private const val MAX_CONSECUTIVE_RETRY_NACKS = 3
        /** 擦除完成通知的兜底超时基数 (不含按容量折算的部分) */
        private const val ERASE_DONE_BASE_MS = 120_000L
        /**
         * 擦除完成通知的兜底超时斜率: 每 64KB 扇区块折算的时间。
         *
         * **E09**：旧值 1000ms 只覆盖 W25Q256 `tBE2` 的**典型**值（0.6~1s），
         * 而 64KB 块擦除的**最坏**值是 **2000ms/块**（手册 tBE2 max）——
         * 31MB 用户区 496 块 ⇒ 最坏 992s，比旧折算值（120s + 496×1s = 616s）还大
         * ⇒ 真机会把一次正常擦除误报成"擦除超时"。取 **2100ms**（最坏值 + 5% 余量），
         * 31MB 折算 **1162s**，8MB 折算 **355s**；固件协议不需要改。
         */
        private const val ERASE_MS_PER_BLOCK = 2100L
        /** 按容量折算擦除超时的块大小（[ERASE_DONE_FALLBACK_MS] 要用它 ⇒ 必须声明在它之前） */
        private const val ERASE_BLOCK_BYTES = 65_536L
        /**
         * **未知设备容量**（固件还没上报 `0x2E`）时的擦除超时 —— 取**最大档（32M）**的折算值。
         *
         * ⚠ 历史值是写死的 200s，比 8M 档自己的折算值（120s + ⌈7MB/64KB⌉×2.1s = **355s**）还小，
         *   更远低于 32M 的 **1162s** ⇒ 一台正在擦除的机器会被提前判成"擦除超时"。
         *   "宁可不早知道容量，也不要误判超时"：这里按 31MB 用户区 + 1 块折算（1164s）。
         */
        private const val ERASE_DONE_FALLBACK_MS = ERASE_DONE_BASE_MS +
                (BLEConstants.FLASH_SIZE_32MB_USER_BYTES / ERASE_BLOCK_BYTES + 1) * ERASE_MS_PER_BLOCK

        /**
         * E09：按设备实测用户区折算"等 0x2C"的超时（**纯函数**，JVM 单测直接钉住）。
         *
         * `null`/非正数（固件还没上报 `0x2E`）⇒ [ERASE_DONE_FALLBACK_MS]（按最大档算），
         * 宁可多等也不误判。块数向上取整，与固件擦除步进（64KB 块优先）同口径。
         */
        internal fun eraseDoneTimeoutMsFor(userAreaBytes: Long?): Long {
            if (userAreaBytes == null || userAreaBytes <= 0L) return ERASE_DONE_FALLBACK_MS
            val blocks = (userAreaBytes + ERASE_BLOCK_BYTES - 1) / ERASE_BLOCK_BYTES
            return ERASE_DONE_BASE_MS + blocks * ERASE_MS_PER_BLOCK
        }

        /**
         * E12：这个状态算不算"有传输正在进行"（断连/写超时都只对这种状态报失败）。
         *
         * IDLE / COMPLETED / ERROR 都是静止态：链路抖动不该把一次已经结束的传输改写成失败。
         */
        internal fun isActiveTransfer(state: TransferState?): Boolean = when (state) {
            null, TransferState.IDLE, TransferState.COMPLETED, TransferState.ERROR -> false
            TransferState.SENDING_HEADER,
            TransferState.SENDING_DATA,
            TransferState.WAITING_ERASE_ACK,
            TransferState.WAITING_ERASE_DONE -> true
        }

        /**
         * E10 / E11：擦除窗口收到 `0x02` 时的**立即失败**文案；null = 不是这两种情况。
         *
         * 固件当前实现（`ble_protocol.c`）：
         *  · `0x20` 在**另一轮擦除/传输仍在跑**时回 `NACK(0x02)`（并发互锁）⇒ 这里的
         *    `WAITING_ERASE_ACK` 分支应当立刻说"设备忙"，而不是按"可重试写错误"累计 3 次
         *    再报"设备写入异常"（还会白等 5s 重发）；
         *  · 用户区**擦除失败**时不发 `0x2C`，改回 `NACK(0x02)` ⇒ `WAITING_ERASE_DONE`
         *    分支必须立刻报"擦除失败"，不能等 1162s 的兜底超时。
         */
        internal fun eraseNackReason(state: TransferState?, errorCode: Byte): String? {
            if (errorCode != NACK_ERR_FLASH_WRITE) return null
            return when (state) {
                TransferState.WAITING_ERASE_ACK -> "设备忙，擦除未开始，请稍后重试"
                TransferState.WAITING_ERASE_DONE -> "设备擦除失败，请重试或重启设备后再发送"
                else -> null
            }
        }

        /**
         * E21：`NACK 0x04`（低电）的文案 —— **按传输类型分开**。
         *
         * 固件 `PROTOCOL_AbortTransfer()` 对**任何在途会话**（普通 `.cu` 也一样）都回 0x04，
         * 用于低电关机前让 APP 立刻停止重传；只有 OTA 收尾门禁才是"电量低于 50%"。
         * 把普通传输也说成"OTA 被拒"会让用户找不到方向。
         */
        internal fun batteryNackReason(mode: DataMode): String =
            if (mode == DataMode.OTA) "OTA 被拒：设备电量低于 50%"
            else "传输被低电中止：设备电量过低，请充电后重试"
    }

    enum class TransferState {
        IDLE, SENDING_HEADER, SENDING_DATA, WAITING_ERASE_ACK, WAITING_ERASE_DONE, COMPLETED, ERROR
    }

    enum class DataMode { NORMAL, OTA }

    /**
     * 最近一次/本次传输的类型（**只读**，不改状态机）。
     *
     * 眼镜屏用它区分“把 `.cu` 发送到设备”（[DataMode.NORMAL]）与固件升级（[DataMode.OTA]）：
     * 只有 NORMAL 的 `COMPLETED` 才算“已发送至设备”，OTA 完成不能改写文件状态。
     */
    val dataMode: DataMode
        get() = currentMode

    private val _transferState = MutableLiveData(TransferState.IDLE)
    val transferState: LiveData<TransferState> = _transferState

    private val _transferProgress = MutableLiveData(0f)
    val transferProgress: LiveData<Float> = _transferProgress

    // ⚠ 这里曾经还有一条 `transferLog` LiveData（每次 log() 都 postValue 一份原文），
    //   它**只有 post、全仓没有任何 observe**（`ImageQueueViewModel` 观察的是
    //   `transferProgress` / `transferState` / `eraseCompleted` 三条）⇒ 已删除。
    //   传输日志照旧走 `Log.d` 与 `bleClient.log(msg)`（后者进"帮助与反馈"的日志环）。

    /** 传输失败的原因文案 (已本地化), 由 UI 直接展示; null 表示当前没有失败 */
    private val _failureReason = MutableLiveData<String?>(null)
    val failureReason: LiveData<String?> = _failureReason

    /**
     * 擦除完成事件 (CMD=0x2C 已收到)。
     * 用 LiveData 而不是回调字段: 回调字段会被 ViewModel/Fragment 重复注册相互覆盖。
     */
    private val _eraseCompleted = MutableLiveData(false)
    val eraseCompleted: LiveData<Boolean> = _eraseCompleted

    /**
     * 传输**会话**开始/结束回调（B0 连接仲裁器的唯一传输信号源）。
     *
     * 与 [transferState] 的区别：擦除完成后状态会短暂回 `IDLE` 再发文件头（见
     * [handleEraseDone]），只看状态会把它误判成"传输结束"。这里按**会话**算：
     * `startEraseSequence()` / `startTransferInternal()` 开始，`COMPLETED` / `ERROR` / 取消结束；
     * 擦除 → 等 0x2C → 文件头之间**不结束**（这段空窗不能把远控提前放进来）。
     *
     * 回调在锁外触发，参数 true = 开始、false = 结束。
     */
    var onTransferSessionChanged: ((Boolean) -> Unit)? = null

    private val sessionLock = Any()

    @Volatile
    private var transferSessionActive = false

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val handler = Handler(Looper.getMainLooper())
    private var eraseRetryJob: Job? = null

    private var currentMode = DataMode.NORMAL
    private var currentFwVersion: Short = 0x0100
    private var currentOffset = 0L
    private var currentSeq = 0
    private var lastAckedOffset = 0L
    private var windowBase = 0
    private var eraseSizeHint: Long? = null

    /** [V4.11.30] 沉浸对话模式: 每次发送前进入会话, 文件头走 0x3B, 设备写乒乓槽 */
    @Volatile var immersiveMode: Boolean = false
    /** 本机是否已向设备建立沉浸会话 (普通发送前需显式退出以回收 1MB) */
    private var immersiveSessionActive: Boolean = false
    private var staleAcksSinceProgress = 0
    private var currentFileData: ByteArray? = null
    private var totalSize = 0L
    private var running = false
    private var cancelRequested = false
    private var consecutiveRetryNacks = 0

    private var ackTimeoutRunnable: Runnable? = null
    /** 自上次收到 ACK 以来连续超时的次数（收到任何 ACK 即清零） */
    private var ackTimeoutsSinceProgress = 0
    private var eraseDoneRunnable: Runnable? = null
    private var isSending = false

    /** 发送循环 (Dispatchers.IO) 与 ACK 回调 (BLE 线程) 共用的游标锁。 */
    private val txLock = Any()

    /** 正常文件传输入口 */
    fun startNormalTransfer(filePath: String) {
        val file = File(filePath)
        if (!file.exists()) {
            log("文件不存在: $filePath")
            return
        }
        currentMode = DataMode.NORMAL
        currentFileData = file.readBytes()
        totalSize = currentFileData!!.size.toLong()
        startTransferInternal()
    }

    /** OTA 固件传输入口; CRC32 与 MD5 由 [sendFileHeader] 现场计算 */
    fun startOtaTransfer(filePath: String, version: Short) {
        val file = File(filePath)
        if (!file.exists()) {
            log("固件文件不存在: $filePath")
            return
        }
        currentMode = DataMode.OTA
        currentFwVersion = version
        currentFileData = file.readBytes()
        totalSize = currentFileData!!.size.toLong()
        log("OTA 传输: 大小=$totalSize, 版本=$version")
        startTransferInternal()
    }

    /**
     * 用户取消: 停止发送循环、通知设备复位传输状态、清掉所有在途定时器并回到空闲。
     * 中帧用 `CMD_DATA_BLOCK + FLAG_RST + 空载荷`, 固件收到即 ResetTransferState()。
     */
    fun cancelTransfer() {
        cancelRequested = true
        running = false
        clearTimers()
        if (bleClient.isConnected()) {
            bleClient.write(ProtocolHelper.makeFrame(CMD_DATA_BLOCK, currentSeq, byteArrayOf(), FLAG_RST))
        }
        _transferState.postValue(TransferState.IDLE)
        _transferProgress.postValue(0f)
        log("传输已取消")
        endTransferSession()
    }

    /**
     * 启动"擦除 → 等 ACK → 等 0x2C"流程。
     * 擦除完成后由 [eraseCompleted] 通知上层开始真正的文件传输。
     */
    /** 擦除大小提示（文件总字节数）：只影响 0x20 帧的可选 payload。 */
    fun prepareErase(totalSizeBytes: Long?) {
        eraseSizeHint = totalSizeBytes
    }

    fun startEraseSequence() {
        beginTransferSession()
        cancelRequested = false
        consecutiveRetryNacks = 0
        _failureReason.postValue(null)
        _eraseCompleted.postValue(false)
        _transferState.postValue(TransferState.WAITING_ERASE_ACK)

        log("擦除请求: immersive=$immersiveMode, sessionActive=$immersiveSessionActive")
        val eraseFrame = if (immersiveMode) {
            // 仅"本机新会话"允许首帧进度页; 会话因 idle/断链退出后再进入 => 不再显示
            val allowFirstProgress = !immersiveSessionActive
            bleClient.write(ProtocolHelper.makeImmersive(1, allowFirstProgress))
            immersiveSessionActive = true
            log("沉浸会话: 请求进入 (0x39 action=1, firstProgress=$allowFirstProgress)")
            ProtocolHelper.makeImmersiveErase()
        } else {
            if (immersiveSessionActive) {
                bleClient.write(ProtocolHelper.makeImmersive(0))
                immersiveSessionActive = false
                log("沉浸会话: 退出并回收 1MB (0x39 action=0)")
            }
            ProtocolHelper.makeErase(eraseSizeHint)
        }
        eraseSizeHint = null
        bleClient.write(eraseFrame)
        log("已发送擦除指令，等待 ACK...")

        eraseRetryJob?.cancel()
        eraseRetryJob = scope.launch {
            delay(ERASE_ACK_RETRY_MS)
            if (_transferState.value == TransferState.WAITING_ERASE_ACK &&
                !cancelRequested && bleClient.isConnected()
            ) {
                log("擦除指令超时，重试...")
                bleClient.write(eraseFrame)
            }
        }
    }

    /**
     * 处理设备侧控制帧 (CMD 0x04/0x05/0x2C), 由 [BLEClient.frameHandler] 转发。
     *
     * @param cmd 命令码
     * @param data 完整帧; 内部统一用 [ProtocolHelper.parseFrame] 做边界校验
     */
    fun processFrame(cmd: Byte, data: ByteArray) {
        when (cmd) {
            BLEConstants.CMD_ACK -> handleAck(data)
            CMD_ERASE_DONE -> handleEraseDone()
            BLEConstants.CMD_NACK -> handleNack(data)
        }
    }

    private fun handleAck(data: ByteArray) {
        val (_, payload) = ProtocolHelper.parseFrame(data) ?: run {
            log("丢弃畸形 ACK 帧")
            return
        }
        val (ackSeq, offset) = ProtocolHelper.parseAck(payload)

        if (_transferState.value == TransferState.WAITING_ERASE_ACK) {
            eraseRetryJob?.cancel()
            _transferState.postValue(TransferState.WAITING_ERASE_DONE)
            log("擦除ACK已收到，等待擦除完成通知...")
            armEraseDoneTimeout()
            return
        }

        // 只认设备回报的字节偏移, 序列号由偏移反推 —— SEQ 回绕后依然正确
        // [V4.11.18] 不推进偏移的 ACK 属于重复/过期回报: 旧实现会把
        // currentSeq 拉回 windowBase 并重置超时, 从而反复重发同一窗口
        // (实测过单个 offset 重复 1400+ 次 ACK 导致的空转)。
        if (offset.toLong() <= lastAckedOffset) {
            // [V4.8.27] 连续重复 ACK 说明真的丢块：回退窗口基址重发一次；
            // 只忽略单次重复（避免旧版“每个 ACK 都回退重发”的抖动）。
            staleAcksSinceProgress++
            if (staleAcksSinceProgress >= 6) {
                log("ACK 停滞 6 次，从偏移 $lastAckedOffset 重发")
                synchronized(txLock) {
                    currentSeq = windowBase
                    currentOffset = lastAckedOffset   /* data cursor follows too */
                }
                staleAcksSinceProgress = 0
                startAckTimeout()
            }
            return
        }
        staleAcksSinceProgress = 0
        // [V4.11.19/20] Go-Back-N: both cursors follow the ACKed offset, and
        // they are only touched under txLock (the send loop runs on IO while
        // this callback runs on the BLE thread).
        synchronized(txLock) {
            lastAckedOffset = offset.toLong()
            windowBase = (lastAckedOffset / chunkSize()).toInt()
            currentSeq = windowBase
            // [V4.11.21] normal advance只回退序号游标：设备按 ACK_WINDOW_SIZE=20
            // 整窗回报时 currentOffset 恰好等于 windowBase*chunk，无需回卷；
            // 无条件回卷会让"逐块 ACK"的链路每收一条 ACK 就重发整段（实测 4KB/s）。
            if (currentOffset < lastAckedOffset) {
                currentOffset = lastAckedOffset   /* 只在落后时补齐 */
            }
        }
        consecutiveRetryNacks = 0
        ackTimeoutsSinceProgress = 0

        ackTimeoutRunnable?.let { handler.removeCallbacks(it) }

        log("ACK: seq=$ackSeq, offset=$offset/$totalSize")
        if (totalSize > 0) {
            _transferProgress.postValue(offset.toFloat() / totalSize.toFloat())
        }

        if (offset >= totalSize) {
            finishTransfer()
        } else {
            startAckTimeout()
        }
    }

    private fun handleEraseDone() {
        // 已超时判错/已取消后到达的 0x2C 必须忽略, 否则会"刚提示超时就突然开始传输"
        if (_transferState.value != TransferState.WAITING_ERASE_DONE) {
            log("忽略迟到的擦除完成通知 (当前状态 ${_transferState.value})")
            return
        }
        eraseDoneRunnable?.let { handler.removeCallbacks(it) }
        eraseDoneRunnable = null
        _transferState.postValue(TransferState.IDLE)
        log("擦除完成，开始传输")
        _eraseCompleted.postValue(true)
    }

    private fun handleNack(data: ByteArray) {
        val (_, payload) = ProtocolHelper.parseFrame(data) ?: run {
            log("丢弃畸形 NACK 帧")
            return
        }
        val (errorCode, _) = ProtocolHelper.parseNack(payload)

        // E10/E11：擦除窗口里的 0x02 不是"数据块写失败可重试"，而是设备侧明确拒绝
        // （0x20 撞上在途传输）或擦除失败（不再发 0x2C，改回 0x02）⇒ 立即失败。
        eraseNackReason(_transferState.value, errorCode)?.let { reason ->
            failTransfer(reason)
            return
        }

        when (errorCode) {
            NACK_ERR_BATTERY -> {
                // E21: 0x04 既用于 OTA 的 50% 门禁，也用于**普通 .cu** 传输中的低电中止
                failTransfer(batteryNackReason(currentMode))
                return
            }
            NACK_ERR_OVERHEAT -> {
                failTransfer("设备过热保护中，请降温后重试")
                // 过温期间固件刻意放行查询类命令, 主动读一次温度给用户看
                if (bleClient.isConnected()) {
                    bleClient.write(ProtocolHelper.makeFrame(CMD_GET_BATTERY, 0, byteArrayOf()))
                }
                return
            }
            NACK_ERR_SIZE -> {
                failTransfer("文件超过设备容量，请改档或减少帧数后重新生成")
                return
            }
            NACK_ERR_VERSION -> {
                failTransfer("OTA 被拒: 固件版本不允许降级")
                return
            }
            NACK_ERR_INTEGRITY -> {
                // FIN 阶段数据已全部 ACK, 从 lastAckedOffset 重传只会空转卡死
                failTransfer(
                    if (currentMode == DataMode.OTA) "固件包完整性校验失败，请重试升级"
                    else "数据传输校验失败，请重试发送"
                )
                return
            }
            NACK_ERR_CRC, NACK_ERR_FLASH_WRITE -> {
                consecutiveRetryNacks++
                log(
                    "收到可重试 NACK(0x%02X)，第 %d/%d 次, 重传从偏移 $lastAckedOffset"
                        .format(errorCode, consecutiveRetryNacks, MAX_CONSECUTIVE_RETRY_NACKS)
                )
                if (consecutiveRetryNacks >= MAX_CONSECUTIVE_RETRY_NACKS) {
                    failTransfer(
                        if (errorCode == NACK_ERR_FLASH_WRITE) "设备写入异常，请重试或重启设备后再发送"
                        else "数据校验反复出错，请重新发送"
                    )
                    return
                }
            }
            else -> log("收到未知 NACK(0x%02X)，从偏移 $lastAckedOffset 重传".format(errorCode))
        }

        // 可重试路径: 退回最后确认的偏移重传 (不使用 maxOf, 避免 SEQ 回绕后比较失效)
        currentOffset = lastAckedOffset
        currentSeq = windowBase
    }

    /**
     * 按设备容量折算擦除完成通知的超时。
     * 32MB 器件最坏擦除可达 ~992s，固定 300s 会被顶穿。
     * 固件尚未上报容量时用最大档的保守值。
     */
    private fun eraseDoneTimeoutMs(): Long =
        eraseDoneTimeoutMsFor(bleClient.lastStorageReply?.userAreaBytes)

    private fun armEraseDoneTimeout() {
        eraseDoneRunnable?.let { handler.removeCallbacks(it) }
        val timeoutMs = eraseDoneTimeoutMs()
        val runnable = Runnable {
            if (_transferState.value == TransferState.WAITING_ERASE_DONE) {
                failTransfer("擦除超时，请重试或重启设备")
            }
        }
        eraseDoneRunnable = runnable
        log("等待擦除完成，超时上限 ${timeoutMs / 1000}s")
        handler.postDelayed(runnable, timeoutMs)
    }

    /** 一次传输正常收尾: 停止循环、取消定时器 */
    private fun finishTransfer() {
        running = false
        clearTimers()
        _transferState.postValue(TransferState.COMPLETED)
        log(if (immersiveMode) "传输完成! (沉浸帧已切显示)" else "传输完成!")
        endTransferSession()
    }

    /**
     * 一次传输失败收尾: 中止循环、复位状态机, 并把原因抛给 UI。
     * 状态进 ERROR 后 UI 需给出"重试/取消"出口, 不会停在"传输中"。
     */
    private fun failTransfer(reason: String) {
        running = false
        cancelRequested = true
        clearTimers()
        _transferState.postValue(TransferState.ERROR)
        _failureReason.postValue(reason)
        log("传输失败: $reason")
        currentOffset = lastAckedOffset
        currentSeq = windowBase
        endTransferSession()
    }

    private fun clearTimers() {
        eraseRetryJob?.cancel()
        eraseRetryJob = null
        ackTimeoutRunnable?.let { handler.removeCallbacks(it) }
        ackTimeoutRunnable = null
        eraseDoneRunnable?.let { handler.removeCallbacks(it) }
        eraseDoneRunnable = null
    }

    private fun startAckTimeout() {
        ackTimeoutRunnable?.let { handler.removeCallbacks(it) }
        val runnable = Runnable {
            if (_transferState.value == TransferState.SENDING_DATA && running) {
                ackTimeoutsSinceProgress++
                val maxAckTimeouts = if (currentMode == DataMode.OTA) MAX_OTA_ACK_TIMEOUTS
                else MAX_CONSECUTIVE_ACK_TIMEOUTS
                if (ackTimeoutsSinceProgress >= maxAckTimeouts) {
                    // E01: 不再无限重发 —— 没有 ACK 的链路必须收敛成失败，UI 才给得出出口
                    failTransfer("设备无响应，传输已中止（请检查蓝牙连接后重试）")
                    return@Runnable
                }
                log("ACK 超时 (${ACK_TIMEOUT_MS}ms)，重传从偏移 $lastAckedOffset")
                currentOffset = lastAckedOffset
                currentSeq = windowBase
                scope.launch { sendDataBlocks() }
                // 之前只重发不重新定时 ⇒ 第二次之后就没有超时兜底了；这里补上
                startAckTimeout()
            }
        }
        ackTimeoutRunnable = runnable
        handler.postDelayed(runnable, ACK_TIMEOUT_MS)
    }

    private fun startTransferInternal() {
        beginTransferSession()
        cancelRequested = false
        running = true
        currentOffset = 0
        currentSeq = 0
        lastAckedOffset = 0
        windowBase = 0
        consecutiveRetryNacks = 0
        ackTimeoutsSinceProgress = 0
        _failureReason.postValue(null)
        _transferState.postValue(TransferState.SENDING_HEADER)

        scope.launch {
            delay(200)
            sendFileHeader()
            _transferState.postValue(TransferState.SENDING_DATA)
            startAckTimeout()

            delay(300)
            sendDataBlocks()
        }
    }

    private fun sendFileHeader() {
        // 开始真正的数据阶段前再提一次高优先级
        val data = currentFileData ?: return
        val header = when (currentMode) {
            DataMode.NORMAL -> if (immersiveMode)
                ProtocolHelper.makeImmersiveHeader(totalSize.toInt(), ProtocolHelper.calcMd5(data))
            else
                ProtocolHelper.makeFileHeader(totalSize.toInt(), ProtocolHelper.calcMd5(data))
            DataMode.OTA -> ProtocolHelper.makeOtaHeader(
                totalSize.toInt(), currentFwVersion, ProtocolHelper.calcCrc32(data)
            )
        }
        bleClient.write(header)
        log("已发送文件头: 总大小=$totalSize, immersive=$immersiveMode, mode=$currentMode")
    }

    /**
     * 当前实际可用的分片大小: MTU 协商成功时按 `MTU - 3(ATT头) - 6(帧头)` 取,
     * 否则回落到 [MAX_APP_DATA]; 永不写死 238, 否则 MTU 降级后会被 ATT 层拒绝。
     */
    private fun chunkSize(): Int = minOf(MAX_APP_DATA, bleClient.negotiatedPayloadSize())

    /** 串行化入口: 保证同一时刻只有一个发送循环 */
    private suspend fun sendDataBlocks() {
        if (isSending) return
        isSending = true
        try {
            sendDataBlocksInternal()
        } finally {
            isSending = false
        }
    }

    /** [V4.11.29] 单次 GATT 写最多打包几帧 (MTU>=512 时可 2 帧; 低 MTU 自动降为 1)。 */
    private val multiFramesPerWrite: Int get() =
        if (bleClient.negotiatedPayloadSize() + HEADER_SIZE >= 2 * FRAME_MAX_SIZE) 2 else 1

    /** 单帧最大长度 = 帧头 + appData + CRC16(2) + flags(1)。 */
    private val FRAME_MAX_SIZE: Int get() = HEADER_SIZE + MAX_APP_DATA + 3

    /**
     * [V4.11.29] 取下一块并生成数据帧（在 txLock 内推进游标）。
     * 窗口满 / 数据发完返回 null。
     */
    private fun buildNextBlockFrame(): ByteArray? {
        var sendBytes: Int = 0
        var seqNow: Int = 0
        var isFin: Boolean = false
        var appData: ByteArray = ByteArray(0)
        synchronized(txLock) {
            val data = currentFileData ?: return null
            val maxChunk = chunkSize()
            if (currentSeq - windowBase >= WINDOW_SIZE || currentOffset >= totalSize) return null
            sendBytes = minOf(maxChunk, (totalSize - currentOffset).toInt())
            seqNow = currentSeq
            isFin = currentOffset + sendBytes >= totalSize
            appData = data.copyOfRange(currentOffset.toInt(), currentOffset.toInt() + sendBytes)
            currentOffset += sendBytes
            currentSeq++
        }
        val crc = ProtocolHelper.calcCrc16(appData)
        val flags: Byte = if (isFin) {
            (FLAG_ACK_REQ.toInt() or FLAG_FIN.toInt()).toByte()
        } else {
            FLAG_ACK_REQ
        }
        return ProtocolHelper.makeDataBlock(
            seq = seqNow,
            appData = appData,
            crc = crc,
            flags = flags,
            cmd = when (currentMode) {
                DataMode.NORMAL -> CMD_DATA_BLOCK
                DataMode.OTA -> CMD_OTA_DATA
            }
        )
    }

    private suspend fun sendDataBlocksInternal() {
        val data = currentFileData ?: return
        while (running && !cancelRequested && bleClient.isConnected()) {
            val state = _transferState.value ?: break
            if (state != TransferState.SENDING_DATA) {
                delay(100)
                continue
            }

            // 窗口已满或数据已发完: 等 ACK 推进窗口
            // [V4.11.20] 读窗口/切片/推进游标必须在 txLock 内完成，否则会与
            // ACK 回调（另一个线程）交错，发出"序号与数据错位"的块。
            // [V4.11.29] 一次 GATT 写最多打包 multiFramesPerWrite 帧:
            // MTU 512 时 2×247B=494B 一个 ATT 值, 由 L2CAP 拆成 2 个 LL 包
            // 一次性交给控制器, 绕开“1 次 GATT 操作/连接事件”的主机节奏。
            val pack = java.io.ByteArrayOutputStream(1024)
            var packed = 0
            while (packed < multiFramesPerWrite) {
                val cap = bleClient.negotiatedPayloadSize() + HEADER_SIZE
                if (packed > 0 && pack.size() + FRAME_MAX_SIZE > cap) break
                val f = buildNextBlockFrame() ?: break
                pack.write(f)
                packed++
            }
            if (packed == 0) {
                delay(50)
                continue
            }
            bleClient.write(pack.toByteArray())
            // [V4.11.22] 游标已在 txLock 内推进；这里不能再自增一次
            // （重复自增会让序号跳号、设备每块回一次 ACK，吞吐掉到 4KB/s）。
        }

        if (!cancelRequested && running && _transferState.value == TransferState.SENDING_DATA) {
            // E12: 循环是因为断链退出的 ⇒ 必须收敛成 ERROR，不能只记一句"等最终 ACK"
            if (!bleClient.isConnected()) {
                failTransfer("设备已断开，传输已中止（请重连后重试）")
                return
            }
            log("所有数据包已发送，等待最终 ACK...")
        }
    }

    /**
     * 链路层写超时（E02）：`BLEClient` 的写回调丢失时会清空队列并回调这里。
     *
     * 传输中 ⇒ 立刻进 ERROR 并给出原因（不能让 UI 停在"传输中"等一个永远不会来的 ACK）；
     * 空闲时只记日志 —— 不把"一次写超时"扩大成"设备坏了"。
     */
    fun onLinkWriteTimeout() {
        if (!isActiveTransfer(_transferState.value)) {
            log("链路写超时（当前无传输）")
            // 擦除完成到文件头之间状态是 IDLE，但会话仍算进行中：必须在仲裁器侧收敛
            endTransferSession()
            return
        }
        failTransfer("设备写入无响应，传输已中止（请检查蓝牙连接后重试）")
    }

    /**
     * 设备断链（E12）：连接状态变 Disconnected 时由 `CUSO4Application` 回调。
     *
     * 为什么必须有：传输循环的 `while (bleClient.isConnected())` 退出后只结束循环、
     * 不改状态，UI 会永远停在"传输中"（擦除等待更是要等满 1162s 兜底超时）。
     * 断链是**确定的失败**，立即进 ERROR 给出原因；重连后由用户重新发起（本版不续传）。
     */
    fun onLinkDisconnected() {
        if (!isActiveTransfer(_transferState.value)) {
            log("设备已断开（当前无传输）")
            // 擦除完成到文件头之间状态是 IDLE，但会话仍算进行中：不结束的话仲裁器会一直等
            endTransferSession()
            return
        }
        failTransfer("设备已断开，传输已中止（请重连后重试）")
    }

    /** 释放资源; 正常流程由 Application 持有到进程结束 */
    fun destroy() {
        cancelTransfer()
        handler.removeCallbacksAndMessages(null)
        scope.cancel()
    }

    /**
     * 传输会话开始（幂等）：擦除与真正传输是同一场会话，中间的状态空窗不能算结束。
     * 回调在锁外触发，避免上层（仲裁器）重入时死锁。
     */
    private fun beginTransferSession() {
        val notify = synchronized(sessionLock) {
            if (transferSessionActive) {
                false
            } else {
                transferSessionActive = true
                true
            }
        }
        if (notify) onTransferSessionChanged?.invoke(true)
    }

    /** 传输会话结束（幂等：完成 / 失败 / 取消 / 断链都走这里）。回调在锁外触发。 */
    private fun endTransferSession() {
        val notify = synchronized(sessionLock) {
            if (transferSessionActive) {
                transferSessionActive = false
                true
            } else {
                false
            }
        }
        if (notify) onTransferSessionChanged?.invoke(false)
    }

    /** 当前是否处于一次传输会话中（B0 接线自检 / 单测用） */
    internal fun isTransferSessionActive(): Boolean = transferSessionActive

    private fun log(msg: String) {
        Log.d(TAG, msg)
        bleClient.log(msg)
    }
}
