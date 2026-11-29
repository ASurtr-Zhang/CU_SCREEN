package com.asurtr.cuso4__v1.util

import android.os.Handler
import android.os.Looper
import com.asurtr.cuso4__v1.ble.BLEClient
import com.asurtr.cuso4__v1.ble.FileTransferManager
import com.asurtr.cuso4__v1.ble.OverheatTracker
import com.asurtr.cuso4__v1.ble.ProtocolHelper
import kotlinx.coroutines.delay

/**
 * 服务器 `device_state` 的取值：**0 = 播放中**（`Presence.php::stateJson()` 只认 0/1）。
 */
const val DEVICE_STATE_PLAYING = 0

/** 服务器 `device_state` 的取值：**1 = 已暂停**。 */
const val DEVICE_STATE_PAUSED = 1

/**
 * 固件 `0x27` 的 `payload[0]`（ANIM 三态）→ 服务器 `device_state`（只收 int 0/1 或 null）。
 *
 * **映射依据（R5-E15，跨端核对后定稿）**：
 *  · 固件 `ble_protocol.c` 的 `SendStatusReply()`：`payload[0]` = `0 IDLE / 1 PLAYING / 2 PAUSED`
 *    （ANIM 未就绪时按 IDLE 上报）；
 *  · 服务器 `app/lib/AppApi/Presence.php::stateJson()`：**只接受 int 0 / 1**（0=播放中、
 *    1=已暂停），其它值一律按"没上报"存 null；`Group.php` 的 `device_state` 同样只透传 0/1/null
 *    （读侧 `stateInt()` 再归一，`GroupApi.kt` 用 `optInt`）。
 *
 * ⇒ **`PLAYING → 0`、`PAUSED → 1`、`IDLE/未知 → null`**。
 * 不能把 IDLE 归成 0：旧实现只看 `bit0 已暂停`，空闲/传输窗口也会被服务器显示成"播放中"。
 */
fun deviceStateForAnim(animStatus: Int?): Int? = when (animStatus) {
    1 -> DEVICE_STATE_PLAYING   // PLAYING ⇒ 播放中
    2 -> DEVICE_STATE_PAUSED    // PAUSED  ⇒ 已暂停
    else -> null                // IDLE(0) / 未知 ⇒ 不猜，服务器按"没上报"处理
}

/**
 * [DeviceGateway] 的**真机实现**：把执行器的请求翻译成既有的 BLE 回路
 * （`ProtocolHelper.make*` + `BLEClient.write` + `FileTransferManager`）。
 *
 * 两个刻意的设计：
 *  1. **写下去要确认，不能写完就报成功**。远程控制最伤用户的一种失败是
 *     "控制者界面显示成功、设备其实没动"（真机上 BLE 写失败/丢包都可能发生），
 *     所以能观测的指令都等一次状态变化（`0x27` 的暂停位等），超时如实回失败；
 *  2. **快照字段而不是直接读 LiveData**。项目里写死了"不要把 LiveData 当同步状态源"，
 *     所以这里在主线程 `observeForever` 把最新值抄进 `@Volatile` 快照，执行器只读快照。
 *
 * `.cu` 走既有 `FileTransferManager`（擦除 → 等 0x2C → 传输，含重传与 CRC），
 * 顺序与图片页发送时的完全一致，避免出现两套传输口径。
 */
class BleDeviceGateway(
    private val ble: BLEClient,
    private val transfer: FileTransferManager,
    private val confirmTimeoutMs: Long = CONFIRM_TIMEOUT_MS,
    private val transferTimeoutMs: Long = TRANSFER_TIMEOUT_MS
) : DeviceGateway {

    private val main = Handler(Looper.getMainLooper())

    // ── 快照（主线程写、执行器线程读） ──
    @Volatile private var snapSn: Long? = null
    @Volatile private var snapPaused: Boolean? = null
    /** `0x27 payload[0]` 的 ANIM 三态 (0 IDLE / 1 PLAYING / 2 PAUSED); null = 还没收到过 */
    @Volatile private var snapAnimStatus: Int? = null
    @Volatile private var snapBattery: Int? = null
    @Volatile private var snapTransfer: FileTransferManager.TransferState = FileTransferManager.TransferState.IDLE
    @Volatile private var snapEraseDone: Boolean = false
    @Volatile private var snapUserArea: Long? = null

    /** 过温信号代数（NACK 0x07 / 事件 6 都会 +1；见 [OverheatTracker]） */
    private val overheat = OverheatTracker()

    /** 最近一次 0x21/0x24/0x2B 是否被设备以"过温"拒绝 */
    @Volatile private var lastWriteRejectedByOverheat = false

    init {
        // observeForever 必须在主线程调用；网关是在 Service.onCreate 里创建的（主线程）
        runCatching {
            main.post {
                ble.deviceInfo.observeForever { info ->
                    snapSn = info?.sn?.takeIf { it > 0 }
                }
                ble.statusReply.observeForever { data ->
                    // 0x27: payload[0]=ANIM 三态, payload[1]=状态位（6B 帧头之后）
                    val payload = framePayload(data)
                    if (payload != null) {
                        snapAnimStatus = ProtocolHelper.parseStatusReply(payload)?.status
                        snapPaused = ProtocolHelper.parseStatusFlags(payload)?.paused
                    }
                }
                ble.batteryReply.observeForever { data ->
                    snapBattery = parseBattery(data)
                }
                ble.storageReply.observeForever { reply ->
                    snapUserArea = reply?.userAreaBytes?.takeIf { it > 0 }
                }
                // E03: 0x21/0x24/0x2B 被过温拒绝时，固件逐条回 NACK 0x07；
                //      另有 0x31 事件 6 作为独立证据（每个过温周期补发一次）
                ble.nackReport.observeForever { data ->
                    val payload = framePayload(data) ?: return@observeForever
                    val (code, _) = ProtocolHelper.parseNack(payload)
                    if (overheat.onNack(code)) logOverheatReject()
                }
                ble.eventReport.observeForever { event ->
                    if (event != null && overheat.onEvent(event.code)) logOverheatReject()
                }
                transfer.transferState.observeForever { snapTransfer = it }
                transfer.eraseCompleted.observeForever { snapEraseDone = it }
            }
        }
    }

    private fun logOverheatReject() {
        ble.log("设备过温保护中：本次写指令已被拒绝（NACK 0x07 / 事件 6）")
    }

    override fun heldSn(): Long? = snapSn ?: ble.deviceInfo.value?.sn?.takeIf { it > 0 }

    /**
     * 设备播放状态 (服务器 `device_state` 口径: 0=播放中, 1=已暂停, null=空闲/未知)。
     *
     * **R5-E15**：固件 `0x27 payload[0]` 是**三态** (0 IDLE / 1 PLAYING / 2 PAUSED)，
     * 旧实现只看 `payload[1]` 的暂停位并归一成 0/1 ⇒ 空闲/传输窗口也被报成"播放中"。
     * 现在按 [deviceStateForAnim] 明确映射：PLAYING→0 / PAUSED→1 / IDLE→null；
     * 还没收到过 `0x27` 也是 null（服务器只接受 int 0/1，其它存 null，不猜）。
     */
    override fun deviceState(): Int? = deviceStateForAnim(snapAnimStatus)

    override fun batteryPercent(): Int? = snapBattery

    override fun transferBusy(): Boolean = snapTransfer in BUSY_STATES

    override fun userAreaBytes(): Long? = snapUserArea ?: ble.lastStorageReply?.userAreaBytes?.takeIf { it > 0 }

    /**
     * 0x21/0x24/0x2B：写下去之后**必须再看一眼设备回包**，不能"写完 + 链路还在"就报成功。
     *
     * 固件过温时对**每一条**被拒的写命令回 `NACK 0x07`（帧默认带 `FLAG_ACK_REQ`），
     * 并在该过温周期补发一次 `0x31 事件 6`。所以判据是：
     *  · 写失败 / 链路断开 ⇒ false；
     *  · 写后 [WRITE_CONFIRM_MS] 内过温代数变了（收到 0x07 或事件 6）⇒ false + 记"过温拒绝"；
     *  · 代数没变且链路仍在 ⇒ true（这三条命令本身没有专用成功回包）。
     */
    override suspend fun setBrightness(level: Int): Boolean =
        writeAndConfirm(ProtocolHelper.makeSetBrightness(level))

    override suspend fun setBacklight(on: Boolean): Boolean =
        writeAndConfirm(ProtocolHelper.makeBacklight(if (on) 1 else 0))

    override suspend fun setRotation(angle: Int): Boolean =
        writeAndConfirm(ProtocolHelper.makeSetRotation(angle))

    override suspend fun pauseResume(pause: Boolean): Boolean {
        if (!write(ProtocolHelper.makePauseResume(if (pause) 0 else 1))) return false
        // 暂停/继续在 0x27 的 bit0 里看得见 ⇒ 等它变成期望值（这是唯一真正可验证的指令）
        return awaitCondition { snapPaused != null && snapPaused == pause }
    }

    /**
     * E07：失败后再给 `0x27` 一点到达时间（3s 确认窗口刚过就到的回包不能当成失败）。
     *
     * 只在"还没有任何状态快照"时等；已有快照就立刻给结论（设备长时间未回状态时
     * 不把一个已知状态拖成半秒等待）。
     */
    override suspend fun pauseStateMatches(pause: Boolean): Boolean? {
        if (snapPaused != null) return snapPaused == pause
        repeat((PAUSE_STATE_GRACE_MS / POLL_MS).toInt()) {
            delay(POLL_MS)
            snapPaused?.let { return it == pause }
        }
        return snapPaused?.let { it == pause }
    }

    /**
     * `.cu`：**擦除 → 等 0x2C → 传输**（与图片页发送时同一顺序、同一状态机）。
     *
     * 擦除与传输的失败要分开报：擦除失败（4004）通常是设备侧问题，
     * 传输失败（4005）多为链路问题，两者的排查方向完全不同。
     */
    override suspend fun playCu(path: String): CuPlayResult {
        // E08：真正动设备前重新确认一次。执行器在下载**前**判过一次，但下载可能要好几分钟，
        //      期间用户完全可能在本机开始另一轮传输；远控与本地发送之间没有共享锁，
        //      0x20 一发就会把本地那轮整区擦掉（设备侧 0x02 只是最后一道兜底）。
        if (transferBusy()) {
            ble.log("设备忙（本机正在擦除/传输），拒绝远控播放")
            return CuPlayResult.DeviceBusy
        }
        snapEraseDone = false
        transfer.prepareErase(java.io.File(path).length())
        transfer.startEraseSequence()

        val erased = awaitCondition(timeoutMs = transferTimeoutMs) {
            snapEraseDone || snapTransfer == FileTransferManager.TransferState.ERROR
        }
        if (snapTransfer == FileTransferManager.TransferState.ERROR) return CuPlayResult.EraseFailed
        if (!erased) return CuPlayResult.EraseFailed

        transfer.startNormalTransfer(path)
        val finished = awaitCondition(timeoutMs = transferTimeoutMs) {
            snapTransfer == FileTransferManager.TransferState.COMPLETED ||
                snapTransfer == FileTransferManager.TransferState.ERROR
        }
        if (!finished) {
            runCatching { transfer.cancelTransfer() }
            return CuPlayResult.TransferFailed
        }
        return if (snapTransfer == FileTransferManager.TransferState.COMPLETED) {
            CuPlayResult.Ok
        } else {
            CuPlayResult.TransferFailed
        }
    }

    /** 写一帧（`BLEClient.write` 返回 Unit，抛异常才算失败） */
    private fun write(frame: ByteArray): Boolean = runCatching { ble.write(frame) }.isSuccess

    /**
     * 写一条"没有专用成功回包、但过温会被 0x07 拒绝"的命令，并在确认窗口内观察过温信号。
     *
     * @return true = 没被过温拒绝且链路仍在；false = 写失败/链路断/被过温拒绝
     */
    private suspend fun writeAndConfirm(frame: ByteArray): Boolean {
        val generationBefore = overheat.generation
        lastWriteRejectedByOverheat = false
        if (!write(frame)) return false
        val deadline = System.currentTimeMillis() + WRITE_CONFIRM_MS
        while (System.currentTimeMillis() < deadline) {
            if (!ble.isConnected()) return false
            if (overheat.generation != generationBefore) {
                lastWriteRejectedByOverheat = true
                return false
            }
            delay(POLL_MS)
        }
        return ble.isConnected()
    }

    override fun lastWriteRejectedByOverheat(): Boolean = lastWriteRejectedByOverheat

    /** 轮询等待条件成立（设备回帧是异步的，`LiveData` 快照只能这样观察） */
    private suspend fun awaitCondition(
        timeoutMs: Long = confirmTimeoutMs,
        predicate: () -> Boolean
    ): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (predicate()) return true
            // 链路断了就别等了：如实回失败，让控制者看到真实结果
            if (!ble.isConnected()) return false
            delay(POLL_MS)
        }
        return false
    }

    /** 取 6B 帧头之后的 payload（长度不够返回 null，绝不瞎解析） */
    private fun framePayload(frame: ByteArray?): ByteArray? {
        val data = frame ?: return null
        if (data.size <= FRAME_HEADER) return null
        return data.copyOfRange(FRAME_HEADER, data.size)
    }

    private fun parseBattery(frame: ByteArray?): Int? {
        val payload = framePayload(frame) ?: return null
        return runCatching {
            ProtocolHelper.parseBatteryReply(payload).percentage
        }.getOrNull()?.takeIf { it in 0..100 }
    }

    companion object {
        /** 简单指令的确认超时（BLE 往返通常 <200ms） */
        const val CONFIRM_TIMEOUT_MS = 3_000L

        /**
         * 擦除 + 传输的整体超时（32M 档慢；超时即失败，不无限等）。
         *
         * **E09**：旧值 4 分钟比 32MB 整区擦除的**最坏**值（496 块 × 2s = 992s）还小
         * ⇒ 远控播放在擦除阶段就会被这个总超时先判失败（`FileTransferManager` 自己的
         * 1162s 兜底根本轮不到）。取 **20 分钟**覆盖最坏擦除（992s）并留余量；
         * 传输本身另有 6s/36s 的 ACK 停滞看门狗兜底，不会因为这里放宽而无限挂。
         */
        const val TRANSFER_TIMEOUT_MS = 20 * 60_000L

        private const val POLL_MS = 50L

        /**
         * 写后确认窗口（ms）：给设备回 `NACK 0x07` / `0x31 事件 6` 的时间。
         *
         * 取 500ms：BLE 连接间隔 10~25ms，固件收到写命令当场回 NACK；500ms ≈ 20~50 个
         * 连接事件，足够覆盖重传与系统调度抖动。旧实现只 delay 80ms 且从不读回包 ——
         * 正是 E03"报成功"的根因，80ms 对一次通知往返太紧。
         */
        private const val WRITE_CONFIRM_MS = 500L

        /** E07：确认窗口之后，再给迟到的 `0x27` 半秒（只在还没有任何状态快照时等） */
        private const val PAUSE_STATE_GRACE_MS = 500L

        private const val FRAME_HEADER = 6

        private val BUSY_STATES = setOf(
            FileTransferManager.TransferState.SENDING_HEADER,
            FileTransferManager.TransferState.SENDING_DATA,
            FileTransferManager.TransferState.WAITING_ERASE_ACK,
            FileTransferManager.TransferState.WAITING_ERASE_DONE
        )
    }
}
