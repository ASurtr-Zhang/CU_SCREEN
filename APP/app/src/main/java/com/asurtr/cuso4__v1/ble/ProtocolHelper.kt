package com.asurtr.cuso4__v1.ble

import com.asurtr.cuso4__v1.ble.BLEConstants.CMD_ACK
import com.asurtr.cuso4__v1.ble.BLEConstants.CMD_BACKLIGHT
import com.asurtr.cuso4__v1.ble.BLEConstants.CMD_DATA_BLOCK
import com.asurtr.cuso4__v1.ble.BLEConstants.CMD_DEVICE_RESET
import com.asurtr.cuso4__v1.ble.BLEConstants.CMD_ERASE_USER_DATA
import com.asurtr.cuso4__v1.ble.BLEConstants.CMD_FILE_HEADER
import com.asurtr.cuso4__v1.ble.BLEConstants.CMD_IMMERSIVE
import com.asurtr.cuso4__v1.ble.BLEConstants.CMD_IMMERSIVE_ERASE
import com.asurtr.cuso4__v1.ble.BLEConstants.CMD_IMMERSIVE_HEADER
import com.asurtr.cuso4__v1.ble.BLEConstants.CMD_GET_BATTERY
import com.asurtr.cuso4__v1.ble.BLEConstants.CMD_NACK
import com.asurtr.cuso4__v1.ble.BLEConstants.CMD_OTA_HEADER
import com.asurtr.cuso4__v1.ble.BLEConstants.CMD_PAIRING
import com.asurtr.cuso4__v1.ble.BLEConstants.CMD_PAIRING_REPLY
import com.asurtr.cuso4__v1.ble.BLEConstants.CMD_PAUSE_RESUME
import com.asurtr.cuso4__v1.ble.BLEConstants.CMD_QUERY_DEVICE_INFO
import com.asurtr.cuso4__v1.ble.BLEConstants.CMD_QUERY_FW_VERSION
import com.asurtr.cuso4__v1.ble.BLEConstants.CMD_QUERY_STATUS
import com.asurtr.cuso4__v1.ble.BLEConstants.CMD_QUERY_STATS
import com.asurtr.cuso4__v1.ble.BLEConstants.CMD_QUERY_STORAGE
import com.asurtr.cuso4__v1.ble.BLEConstants.CMD_SET_BRIGHTNESS
import com.asurtr.cuso4__v1.ble.BLEConstants.CMD_SET_SIGNAL_BOOST
import com.asurtr.cuso4__v1.ble.BLEConstants.CMD_QUERY_SIGNAL_BOOST
import com.asurtr.cuso4__v1.ble.BLEConstants.CMD_SET_ROTATION
import com.asurtr.cuso4__v1.ble.BLEConstants.FLAG_ACK_REQ
import com.asurtr.cuso4__v1.ble.BLEConstants.HEADER_SIZE
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32

/**
 * BLE 帧的打包与解析, 以及各应答 payload 的解码。
 *
 * 全部方法都是纯函数 (只做字节 ↔ 结构体转换), 因此可在 JVM 单测里直接断言;
 * 每个解析入口都先校验 payload 长度, **不足时返回全 0 的默认结构而不是抛异常**,
 * 避免畸形/截断帧让上层崩溃。例外是 [parseStatsReply] / [parseEvent] / [parseDeviceInfo]:
 * 它们没有"合理的默认值", 长度不足或版本门禁不过时返回 null 由调用方整条丢弃。
 */
object ProtocolHelper {

    /**
     * `0x25` 温度的"传感器无效"哨兵 (固件 V4.11.17 起, 见 [parseBatteryReply])。
     * 固件 `ble_protocol.c` 的 `SendBatteryReply()` 在 NTC 读数越界时发 `0x8000`。
     */
    private const val TEMP_SENSOR_INVALID_RAW = 0x8000

    /** 旧固件用 ±999.0°C (= ±9990, 0.1°C 定点) 表示无效; 同样折成"不可用" */
    private const val TEMP_LEGACY_SENTINEL_DC = 9000

    /** CMD=0x25 电量应答 */
    data class BatteryReply(
        val voltage: Int = 0,
        val percentage: Int = 0,
        val chargeStatus: Int = -1,
        val temperature: Float = Float.NaN
    )

    /** CMD=0x27 状态应答: payload[0] = 0=空闲 1=播放中 2=已暂停 */
    data class StatusReply(val status: Int = 0)

    /**
     * CMD=0x27 状态应答 `payload[1]` 的状态位 (V4.1.0: 由"恒 0"改为状态位)。
     *
     * | 位 | 含义 |
     * |---|---|
     * | bit0 | 已暂停 |
     * | bit1 | 正在充电 (CHRG 有效) |
     * | bit2 | 已充满 (DONE 有效) |
     * | bit3 | 低电预警 (V < 3600mV) |
     * | bit4 | 固件已进入关机流程 |
     * | bit5 | 背光用户开关 (**V4.11.17 起**; 0=关 / 1=开) |
     * | bit6-7 | 屏幕方向 0..3 (= `0x2B` 入参域, 与固件 `LCD_Direction_t` 同值) |
     *
     * 固件会在按键暂停/继续、APP 命令、过温自动停播/恢复、充电开始/充满、低电、关机前
     * **主动**发这帧, 所以它是 APP 侧播放/充电状态的唯一权威来源。
     *
     * ⚠ bit5-7 在**旧 APP 解析里是"保留"**, 但固件 V4.11.17 起已把它们定义为
     *   **控制项实际档位**(`PROTOCOL_GetStatusBits()`), 供 APP 连接就绪后回灌 UI/prefs
     *   (R5-E14)。这里按固件当前实现解析; 亮度没有对应位 (0x27 只报"背光开/关"),
     *   亮度仍以本机 prefs 为准。
     */
    data class StatusFlags(
        val paused: Boolean = false,
        val charging: Boolean = false,
        val chargeDone: Boolean = false,
        val lowBattery: Boolean = false,
        val shuttingDown: Boolean = false,
        /** bit5: 背光用户开关 (过温保护关的背光**不改**这一位, 见固件 `config.h`) */
        val backlightOn: Boolean = false,
        /** bit6-7: 屏幕方向 0..3 (0° / 90° / 180° / 270°) */
        val rotation: Int = 0
    )

    /**
     * CMD=0x31 设备主动上报的事件: `payload = [event_code u8][param u8]`。
     *
     * @property code 事件码 (见 `BLEConstants.EVENT_*`)
     * @property param 设备当前百分比 (0~100); 插电/充满/已停止等场景无意义时为 0
     */
    data class DeviceEvent(val code: Int = 0, val param: Int = 0)

    /** CMD=0x29 固件版本应答 */
    data class FwVersionReply(val major: Int = 0, val minor: Int = 0, val patch: Int = 0)

    /**
     * CMD=0x2A 错误上报: 9 个自上次清零以来的累计计数器。
     * 其中 [flashVerify] 在本版固件里是**完整性校验失败次数** (不再是"Flash 校验")。
     */
    data class ErrorReportReply(
        val crc16: Int = 0, val flashWrite: Int = 0, val flashVerify: Int = 0,
        val bleNotify: Int = 0, val otaCrc32: Int = 0, val animLoad: Int = 0,
        val fileSize: Int = 0, val seqGaps: Int = 0, val hardFaults: Int = 0
    )

    /**
     * CMD=0x2E 存储容量应答 (**恰好 10B**, 大端):
     *   [0-3] user_area_bytes  [4-7] flash_total  [8] tier_code(1=8M,2=32M)  [9] reserved
     *
     * [userAreaBytes] 是本 APP**唯一认可**的 .cu 容量判据, [tier] 是唯一的档位来源。
     * 能装多少条记录由 [BLEConstants.GenTier.maxRecordsOf] 按档位与帧格式算 —— 固件
     * 不再上报条数 (两个档位 × 两种帧格式各有一个真值, 单一字段表达不了)。
     *
     * ⚠ 这里**没有**能力位与版本号门禁: 本工程只服务同一版本的固件, 长度不符即协议
     *   不合规 (见 [parseStorageReply] 返回 null), 不存在"尽力解释"或静默降级路径。
     */
    data class StorageReply(
        val userAreaBytes: Long,
        val flashTotalBytes: Long,
        val tier: BLEConstants.GenTier
    )

    /**
     * CMD=0x30 播放统计应答 (12B 大端, 6×u16), 逐字段对齐固件 `SendStatsReply()`:
     *   [0-1] 最近帧周期  [2-3] 平均帧周期  [4-5] 已播记录数
     *   [6-7] 跳过行数    [8-9] 读 Flash    [10-11] 写屏
     *
     * 用于量化"动态刷新省了多少": 跳过行越多、写屏 KB 越少越省。
     * ⚠ 固件侧是 u32 累计量, 但只上传**低 16 位**, 长时间播放后会回绕。
     *
     * @property lastPeriodMs 最近一帧的实际周期 (ms)
     * @property avgPeriodMs 平均帧周期 (ms, 固件按 1/8 指数平均)
     * @property recordsPlayed 自播放开始已播记录数 (条, 低 16 位)
     * @property skippedRows 被跳过的行数 (DELTA 记录里未变化的行, 低 16 位)
     * @property readKb 从外置 Flash 读出的 KB (低 16 位)
     * @property writeKb 实际推给屏幕的 KB (低 16 位)
     */
    data class StatsReply(
        val lastPeriodMs: Int = 0,
        val avgPeriodMs: Int = 0,
        val recordsPlayed: Int = 0,
        val skippedRows: Int = 0,
        val readKb: Int = 0,
        val writeKb: Int = 0
    )

    /** [parseHeader]/[parseFrame] 的结果: 帧头四个字段 */
    data class FrameHeader(
        val cmd: Byte,
        val seq: Int,
        val len: Int,
        val flags: Byte
    )

    /**
     * CMD=0x33 设备信息应答 (16B 大端) 的解析结果 —— "SN + 存储"四重校验的原始证据。
     *
     * 布局见 [BLEConstants.CMD_DEVICE_INFO_REPLY]:
     *   `[0..3] sn` / `[4] sn_flag` / `[5] tier_code` / `[6] sn_ok` / `[7] sn_store_ok`
     *   / `[8..11] flash_total` / `[12..15] reserved`。
     *
     * @property sn SN 数值 (u32 按无符号读入 Long; 未烧录或非法时为 0)
     * @property snFlag SN 首位数字: 0=8MB 语义, 1=32MB 语义
     * @property tierCode 实测档位: 1=8MB(W25Q64), 2=32MB(W25Q256)
     * @property snOk 固件判定 SN 已烧录且合法
     * @property snStoreOk 固件判定"SN 首位语义 == 实测档位"
     * @property flashTotalBytes 外置 Flash 总容量 (字节)
     */
    data class DeviceInfo(
        val sn: Long = 0L,
        val snFlag: Int = 0,
        val tierCode: Int = 0,
        val snOk: Boolean = false,
        val snStoreOk: Boolean = false,
        val flashTotalBytes: Long = 0L
    )

    /**
     * CMD=0x13 配对管理应答 (恰好 3B):
     * `[0] status` / `[1] pairing(0/1)` / `[2] bondCount`。
     *
     * @property status 0=OK, 1=拒绝/未授权, 2=失败（见 `BLEConstants.PAIRING_STATUS_*`）
     * @property pairing 设备是否仍处于配对模式（1=是）
     * @property bondCount 设备端已保存的绑定数量
     */
    data class PairingReply(
        val status: Int = 0,
        val pairing: Boolean = false,
        val bondCount: Int = 0
    )

    /**
     * 组装一帧。
     *
     * @param cmd 命令码
     * @param seq 序列号 (只取低 16 位)
     * @param payload 载荷, 其长度写入 LEN 字段
     * @param flags 标志位, 默认置 ACK_REQ
     * @return 完整帧 = 6B 帧头 + payload
     */
    fun makeFrame(cmd: Byte, seq: Int, payload: ByteArray, flags: Byte = FLAG_ACK_REQ): ByteArray {
        val len = payload.size
        val totalLen = HEADER_SIZE + len
        val buf = ByteBuffer.allocate(totalLen).order(ByteOrder.BIG_ENDIAN)
        buf.put(cmd)
        buf.putShort((seq and 0xFFFF).toShort())
        buf.putShort(len.toShort())
        buf.put(flags)
        buf.put(payload)
        return buf.array()
    }

    /**
     * 只解析 6B 帧头, **不校验 LEN 与实到长度是否匹配**。
     * 需要连 payload 一起拿到时请用 [parseFrame]。
     *
     * @return 头部字段; 不足 6B 时返回 null
     */
    fun parseHeader(data: ByteArray): FrameHeader? {
        if (data.size < HEADER_SIZE) return null
        val buf = ByteBuffer.wrap(data, 0, HEADER_SIZE).order(ByteOrder.BIG_ENDIAN)
        return FrameHeader(
            cmd = buf.get(),
            seq = buf.getShort().toInt() and 0xFFFF,
            len = buf.getShort().toInt() and 0xFFFF,
            flags = buf.get()
        )
    }

    /**
     * 解析并**校验**一帧: 头部完整 且 声明的 LEN 不超过实到字节数。
     *
     * 这是所有收包路径的统一入口: 只调 [parseHeader] 再自行 `copyOfRange(6, 6 + len)`,
     * 遇到畸形帧会抛 ArrayIndexOutOfBounds 直接崩溃。
     *
     * @return Pair(头部, payload); 任一校验失败返回 null
     */
    fun parseFrame(data: ByteArray): Pair<FrameHeader, ByteArray>? {
        val header = parseHeader(data) ?: return null
        if (data.size < HEADER_SIZE + header.len) return null
        return Pair(header, data.copyOfRange(HEADER_SIZE, HEADER_SIZE + header.len))
    }

    /**
     * 组装 CMD=0x01 文件头帧。
     *
     * @param totalSize 文件总字节数
     * @param md5 文件内容的 MD5 (16B), 固件侧据此做完整性校验
     */
    fun makeFileHeader(totalSize: Int, md5: ByteArray): ByteArray {
        val payload = ByteArray(22)
        val buf = ByteBuffer.wrap(payload).order(ByteOrder.BIG_ENDIAN)
        buf.putInt(totalSize)
        buf.put(md5)
        buf.putShort(0)
        return makeFrame(CMD_FILE_HEADER, 0, payload)
    }

    /** [V4.11.30] 0x39 沉浸会话控制: action 1=进入, 0=退出, 2=查询 */
    fun makeImmersive(action: Int, allowFirstProgress: Boolean = true): ByteArray =
        makeFrame(
            CMD_IMMERSIVE, 0,
            byteArrayOf(action.toByte(), if (allowFirstProgress) 1.toByte() else 0.toByte())
        )

    /** [V4.11.30] 0x3C 沉浸擦除 (只擦非活动槽, 与普通 0x20 分离) */
    fun makeImmersiveErase(): ByteArray =
        makeFrame(CMD_IMMERSIVE_ERASE, 0, byteArrayOf())

    /** [V4.11.30] 0x3B 沉浸帧头: totalSize(4) + MD5(16) */
    fun makeImmersiveHeader(totalSize: Int, md5: ByteArray): ByteArray {
        val payload = ByteArray(20)
        val buf = ByteBuffer.wrap(payload).order(ByteOrder.BIG_ENDIAN)
        buf.putInt(totalSize)
        buf.put(md5)
        return makeFrame(CMD_IMMERSIVE_HEADER, 0, payload)
    }

    /**
     * 解析 CMD=0x01 payload。
     * @return Triple(总大小, MD5, 保留字段); 不足 22B 时返回 (0, 16B 零, 0)
     */
    fun parseFileHeader(payload: ByteArray): Triple<Int, ByteArray, Short> {
        if (payload.size < 22) return Triple(0, ByteArray(16), 0)
        val buf = ByteBuffer.wrap(payload).order(ByteOrder.BIG_ENDIAN)
        val totalSize = buf.getInt()
        val md5 = ByteArray(16)
        buf.get(md5)
        val reserved = buf.getShort()
        return Triple(totalSize, md5, reserved)
    }

    /**
     * 组装数据块帧（`.cu` 用 `CMD=0x02`、OTA 用 `CMD=0x11`）：`AppData + CRC16(2B 大端)`。
     *
     * **这是数据块帧格式的唯一实现处**：`.cu` 传输状态机（[FileTransferManager]）曾经
     * 自己内联拼过一份等价的 `appData + CRC16(BE)` + [makeFrame]，同一帧格式两份代码 ——
     * 帧格式是**契约**，只允许一处实现，所以多出下面两个参数把它收进来。
     *
     * @param seq 序列号（只取低 16 位）
     * @param appData 这一块的原始字节（**不含** CRC）
     * @param crc [appData] 的 CRC16（Modbus，见 [calcCrc16]），大端写在末尾
     * @param flags 帧头标志位。默认**沿用 [makeFrame] 的默认值 `FLAG_ACK_REQ`**（不是 0）：
     *   默认值必须是"原来那条路径已经在用的那个值"，否则这个参数一加就**悄悄改了线上帧**。
     *   数据块的实际调用点（[FileTransferManager] 的分片循环）**每次都显式传**：
     *   中帧 `FLAG_ACK_REQ`、末帧 `FLAG_ACK_REQ or FLAG_FIN`（两个值与内联实现逐位相同）。
     * @param cmd 命令码；默认 `0x02`（`.cu` 数据块），OTA 通路传 `BLEConstants.CMD_OTA_DATA`
     */
    fun makeDataBlock(
        seq: Int,
        appData: ByteArray,
        crc: Short,
        flags: Byte = FLAG_ACK_REQ,
        cmd: Byte = CMD_DATA_BLOCK
    ): ByteArray {
        val payload = ByteArray(appData.size + 2)
        val buf = ByteBuffer.wrap(payload).order(ByteOrder.BIG_ENDIAN)
        buf.put(appData)
        buf.putShort(crc)
        return makeFrame(cmd, seq, payload, flags)
    }

    /**
     * 拆出 CMD=0x02 payload 里的 AppData 与 CRC16。
     * @return Pair(AppData, CRC16); 不足 2B 时返回 (空, 0)
     */
    fun parseDataBlock(payload: ByteArray): Pair<ByteArray, Short> {
        if (payload.size < 2) return Pair(byteArrayOf(), 0)
        val appData = payload.copyOf(payload.size - 2)
        val crc = ByteBuffer.wrap(payload, payload.size - 2, 2).order(ByteOrder.BIG_ENDIAN).getShort()
        return Pair(appData, crc)
    }

    /** 组装 CMD=0x10 OTA 头帧: FwSize(4B) + Version(2B) + CRC32(4B) */
    fun makeOtaHeader(fwSize: Int, version: Short, crc32: Int): ByteArray {
        val payload = ByteArray(10)
        val buf = ByteBuffer.wrap(payload).order(ByteOrder.BIG_ENDIAN)
        buf.putInt(fwSize)
        buf.putShort(version)
        buf.putInt(crc32)
        return makeFrame(CMD_OTA_HEADER, 0, payload)
    }

    /**
     * 解析 CMD=0x10 payload。
     * @return Triple(固件大小, 版本, CRC32); 不足 10B 时返回全 0
     */
    fun parseOtaHeader(payload: ByteArray): Triple<Int, Short, Int> {
        if (payload.size < 10) return Triple(0, 0, 0)
        val buf = ByteBuffer.wrap(payload).order(ByteOrder.BIG_ENDIAN)
        return Triple(buf.getInt(), buf.getShort(), buf.getInt())
    }

    /** 组装 CMD=0x20 擦除用户区帧 (无 payload) */
    /**
     * 组装 CMD=0x20 擦除帧。
     *
     * `totalSize` 非空时附带 4B 大端总大小：固件据此只擦文件实际要占的 64KB 块
     * （保护 Flash 寿命、缩短擦除等待）。旧固件会忽略这段 payload（仍整区擦除），
     * 所以对旧固件向下兼容。
     */
    fun makeErase(totalSize: Long? = null): ByteArray {
        val payload = if (totalSize != null && totalSize > 0L) {
            val v = totalSize.coerceAtMost(0xFFFF_FFFFL)
            byteArrayOf(
                (v shr 24 and 0xFF).toByte(),
                (v shr 16 and 0xFF).toByte(),
                (v shr 8 and 0xFF).toByte(),
                (v and 0xFF).toByte()
            )
        } else {
            byteArrayOf()
        }
        return makeFrame(CMD_ERASE_USER_DATA, 0, payload)
    }

    /** 组装 CMD=0x21 设置亮度帧; level 钳到 0~100 */
    fun makeSetBrightness(level: Int): ByteArray =
        makeFrame(CMD_SET_BRIGHTNESS, 0, byteArrayOf(level.coerceIn(0, 100).toByte()))

    /** 组装 CMD=0x22 获取电量帧 (无 payload) */
    fun makeGetBattery(): ByteArray = makeFrame(CMD_GET_BATTERY, 0, byteArrayOf())

    /** 组装 CMD=0x23 暂停/继续帧; action 钳到 0(暂停)~1(继续) */
    fun makePauseResume(action: Int): ByteArray =
        makeFrame(CMD_PAUSE_RESUME, 0, byteArrayOf(action.coerceIn(0, 1).toByte()))

    /** 组装 CMD=0x24 背光开关帧; state 钳到 0(关)~1(开) */
    fun makeBacklight(state: Int): ByteArray =
        makeFrame(CMD_BACKLIGHT, 0, byteArrayOf(state.coerceIn(0, 1).toByte()))

    /** 组装 CMD=0x3D 信号增强帧; on=true → +7dBm, false → 0dBm */
    fun makeSetSignalBoost(on: Boolean): ByteArray =
        makeFrame(CMD_SET_SIGNAL_BOOST, 0, byteArrayOf(if (on) 1 else 0))

    /** 组装 CMD=0x3E 查询信号增强状态帧; 应答 CMD=0x3F */
    fun makeQuerySignalBoost(): ByteArray = makeFrame(CMD_QUERY_SIGNAL_BOOST, 0, byteArrayOf())

    /** 解析 CMD=0x3F 信号增强应答: payload[0] != 0 ⇒ 已开启; 空载荷返回 null */
    fun parseSignalBoostReply(payload: ByteArray): Boolean? =
        if (payload.isEmpty()) null else (payload[0].toInt() != 0)

    /** 组装 CMD=0x2B 屏幕旋转帧; direction 钳到 0~3 (对应 0°/90°/180°/270°) */
    fun makeSetRotation(direction: Int): ByteArray =
        makeFrame(CMD_SET_ROTATION, 0, byteArrayOf(direction.coerceIn(0, 3).toByte()))

    /** 组装 CMD=0x26 查询状态帧 (无 payload) */
    fun makeQueryStatus(): ByteArray = makeFrame(CMD_QUERY_STATUS, 0, byteArrayOf())

    /** 组装 CMD=0x28 查询固件版本帧 (无 payload) */
    fun makeQueryFwVersion(): ByteArray = makeFrame(CMD_QUERY_FW_VERSION, 0, byteArrayOf())

    /** 组装 CMD=0x2D 查询存储容量帧 (无 payload); 应答 CMD=0x2E */
    fun makeQueryStorage(): ByteArray = makeFrame(CMD_QUERY_STORAGE, 0, byteArrayOf())

    /**
     * 解析 CMD=0x2E 应答 (**恰好 10B 大端**)。
     *
     * @return 长度不符 / 用户区为 0 / tier_code 未定义时返回 null (整条丢弃)
     */
    fun parseStorageReply(payload: ByteArray): StorageReply? {
        if (payload.size != BLEConstants.STORAGE_REPLY_BYTES) return null
        // 绝对偏移读取 (与 parseDeviceInfo 同一约定, 避免混用后 position 漂移)
        val buf = ByteBuffer.wrap(payload).order(ByteOrder.BIG_ENDIAN)
        val user = buf.getInt(0).toLong() and 0xFFFFFFFFL
        val total = buf.getInt(4).toLong() and 0xFFFFFFFFL
        if (user <= 0L) return null
        // 0x2E[8] 是**固件 tier_code 域**（1=8M / 2=32M），不是 SN 首位/型号位（0/1）
        val tier = BLEConstants.GenTier.fromTierCode(payload[8].toInt() and 0xFF) ?: return null
        return StorageReply(user, total, tier)
    }

    /** 组装 CMD=0x2F 查询播放统计帧 (无 payload); 应答 CMD=0x30 (12B) */
    fun makeQueryStats(): ByteArray = makeFrame(CMD_QUERY_STATS, 0, byteArrayOf())

    /**
     * 组装 CMD=0x32 查询设备信息帧 (无 payload); 应答 CMD=0x33 (16B)。
     *
     * 连接就绪后自动发一次, 与 0x2D 查询存储容量并列 —— 两者互补:
     * 0x2E 给"用户区容量/档位", 0x33 给"SN 与 SN↔存储一致性"。
     */
    fun makeQueryDeviceInfo(): ByteArray = makeFrame(CMD_QUERY_DEVICE_INFO, 0, byteArrayOf())

    /**
     * 组装 CMD=0x37 设备复位帧 (无 payload)。
     *
     * 设备收到后回 CMD=0x38 再软复位; 传输/擦除进行中会回 NACK (0x02) 拒绝,
     * 因此 APP 只在确认框里由用户显式触发, 不在后台自动发送。
     */
    fun makeDeviceReset(): ByteArray = makeFrame(CMD_DEVICE_RESET, 0, byteArrayOf())

    /**
     * 解析 CMD=0x33 设备信息应答 (16B 大端)。
     *
     * @return 设备信息结构; **长度不是恰好 16B** 时返回 null
     *         (整条丢弃, 不做部分采信 —— 半个 SN 比没有 SN 更危险)
     */
    fun parseDeviceInfo(payload: ByteArray): DeviceInfo? {
        if (payload.size != BLEConstants.DEVICE_INFO_REPLY_BYTES) return null
        val buf = ByteBuffer.wrap(payload).order(ByteOrder.BIG_ENDIAN)
        // ⚠ 全部用**绝对偏移**读取 (buf.getInt(offset))。
        //   这里曾出错: 混用相对读取 buf.getInt() 与绝对下标 payload[n] 时,
        //   相对读取会把 position 往前推, 后续的相对读取就跟着漂移 —— 当时
        //   flash_total 从 [4..7] (4 个 u8 标志位) 读出来, 得到 0x00010101=65793
        //   而不是 0x00800000; 由 ProtocolHelperTest 的 0x33 用例抓出。
        //   大端读入后必须 and 0xFFFFFFFFL: sn/flash_total 是 u32, 高位置 1 时不能被当成负数
        val sn = buf.getInt(0).toLong() and 0xFFFFFFFFL
        val snFlag = payload[4].toInt() and 0xFF
        val tierCode = payload[5].toInt() and 0xFF
        return DeviceInfo(
            sn = sn,
            snFlag = snFlag,
            tierCode = tierCode,
            snOk = (payload[6].toInt() and 0xFF) == 1,
            snStoreOk = (payload[7].toInt() and 0xFF) == 1,
            flashTotalBytes = buf.getInt(8).toLong() and 0xFFFFFFFFL
        )
    }

    /**
     * 组装 CMD=0x12 配对管理命令（payload 恰好 1B: `sub`）。
     *
     * `sub=0x00` 查询配对状态 / `sub=0x01` 忘记设备（清绑定 + 回配对模式）。
     * 复用 [makeFrame] 的 `CMD(1)+SEQ(2)+LEN(2)+FLAGS(1)` 帧格式，不另立协议。
     */
    fun makePairingCommand(sub: Byte): ByteArray = makeFrame(CMD_PAIRING, 0, byteArrayOf(sub))

    /**
     * 解析 CMD=0x13 配对管理应答（**恰好 3B**）：`[status][pairing][bond_count]`。
     *
     * @return 长度不符返回 null（整条丢弃，不做部分采信 —— 半条配对结论比没有更危险）
     */
    fun parsePairingReply(payload: ByteArray): PairingReply? {
        if (payload.size != BLEConstants.PAIRING_REPLY_BYTES) return null
        return PairingReply(
            status = payload[0].toInt() and 0xFF,
            pairing = (payload[1].toInt() and 0xFF) != 0,
            bondCount = payload[2].toInt() and 0xFF
        )
    }

    /**
     * 解析 CMD=0x30 应答 (12B 大端, 6×u16)。
     * @return 统计结构; payload 不足 12B 时返回 null (整条丢弃, 不做部分采信)
     */
    fun parseStatsReply(payload: ByteArray): StatsReply? {
        if (payload.size < 12) return null
        val buf = ByteBuffer.wrap(payload).order(ByteOrder.BIG_ENDIAN)
        return StatsReply(
            lastPeriodMs = buf.getShort().toInt() and 0xFFFF,
            avgPeriodMs = buf.getShort().toInt() and 0xFFFF,
            recordsPlayed = buf.getShort().toInt() and 0xFFFF,
            skippedRows = buf.getShort().toInt() and 0xFFFF,
            readKb = buf.getShort().toInt() and 0xFFFF,
            writeKb = buf.getShort().toInt() and 0xFFFF
        )
    }

    /** 组装 CMD=0x04 ACK 帧: AckSeq(2B) + Offset(4B) */
    fun makeAck(seq: Int, offset: Int): ByteArray {
        val payload = ByteArray(6)
        val buf = ByteBuffer.wrap(payload).order(ByteOrder.BIG_ENDIAN)
        buf.putShort(seq.toShort())
        buf.putInt(offset)
        return makeFrame(CMD_ACK, 0, payload)
    }

    /** 组装 CMD=0x05 NACK 帧: ErrorCode(1B) + RefSeq(2B) */
    fun makeNack(errorCode: Byte, refSeq: Int): ByteArray {
        val payload = ByteArray(3)
        val buf = ByteBuffer.wrap(payload).order(ByteOrder.BIG_ENDIAN)
        buf.put(errorCode)
        buf.putShort(refSeq.toShort())
        return makeFrame(CMD_NACK, 0, payload)
    }

    /**
     * 解析 CMD=0x04 payload。
     * @return Pair(AckSeq, Offset); 不足 6B 时返回 (0, 0)
     */
    fun parseAck(payload: ByteArray): Pair<Int, Int> {
        if (payload.size < 6) return Pair(0, 0)
        val buf = ByteBuffer.wrap(payload).order(ByteOrder.BIG_ENDIAN)
        val ackSeq = buf.getShort().toInt() and 0xFFFF
        val offset = buf.getInt()
        return Pair(ackSeq, offset)
    }

    /**
     * 解析 CMD=0x05 payload。
     * @return Pair(ErrorCode, RefSeq); 不足 3B 时返回 (0, 0)
     */
    fun parseNack(payload: ByteArray): Pair<Byte, Int> {
        if (payload.size < 3) return Pair(0, 0)
        val errorCode = payload[0]
        val refSeq = ((payload[1].toInt() and 0xFF) shl 8) or (payload[2].toInt() and 0xFF)
        return Pair(errorCode, refSeq)
    }

    /**
     * 解析 CMD=0x25 电量应答: Voltage(2B) + Percent(1B) + ChargeStatus(1B) + Temp(2B, 0.1°C 有符号)。
     * 缺 ChargeStatus/Temp 时分别为 -1 / NaN。
     *
     * **温度有效性 (R5-E17)**: 固件 V4.11.17 起 NTC 失效 (未接/短路/饱和) 时发约定哨兵
     * **`0x8000`** (`ble_protocol.c` 的 `SendBatteryReply`: `temp = 0x8000`)。若不识别,
     * 有符号换算会得到 **-3276.8°C** 并当真实温度显示。这里统一折成 `NaN` = "不可用";
     * 旧固件曾直接发 ±999.0°C (定点 ±9990) 表示无效, 一并按 `|raw| ≥ 9000` 折成 NaN
     * (真实 NTC 量程远小于 900°C, 不会误伤)。
     */
    fun parseBatteryReply(payload: ByteArray): BatteryReply {
        if (payload.size < 3) return BatteryReply()
        val buf = ByteBuffer.wrap(payload).order(ByteOrder.BIG_ENDIAN)
        // 绝对偏移读取 (同上, 与后面的 payload[n] 绝对下标保持同一套写法)
        val voltage = buf.getShort(0).toInt() and 0xFFFF
        val percentage = buf.get(2).toInt() and 0xFF
        val chargeStatus = if (payload.size >= 4) payload[3].toInt() and 0xFF else -1
        var temperature = Float.NaN
        if (payload.size >= 6) {
            val tempRaw = ((payload[4].toInt() and 0xFF) shl 8) or (payload[5].toInt() and 0xFF)
            val tempSigned = if (tempRaw > 32767) tempRaw - 65536 else tempRaw
            temperature = if (tempRaw == TEMP_SENSOR_INVALID_RAW ||
                tempSigned <= -TEMP_LEGACY_SENTINEL_DC || tempSigned >= TEMP_LEGACY_SENTINEL_DC
            ) {
                Float.NaN
            } else {
                tempSigned / 10.0f
            }
        }
        return BatteryReply(voltage, percentage, chargeStatus, temperature)
    }

    /**
     * 解析 CMD=0x27 状态应答的 `payload[0]` (ANIM 状态)。
     * @return 状态值; 长度不是恰好 [BLEConstants.STATUS_REPLY_BYTES] 时返回 null
     *         (整条丢弃, 由调用方记日志 —— 这里曾对 1B 短包返回默认值以容忍旧固件)
     */
    fun parseStatusReply(payload: ByteArray): StatusReply? {
        if (payload.size != BLEConstants.STATUS_REPLY_BYTES) return null
        return StatusReply(payload[0].toInt() and 0xFF)
    }

    /**
     * 解析 CMD=0x27 状态应答的 `payload[1]` 状态位。
     *
     * bit5-7 自固件 V4.11.17 起是**控制项实际档位** (不再是保留位), 见 [StatusFlags] 的表。
     * 低 5 位语义不变; 高位是否置位**不影响**低位的判定。
     *
     * @return 状态位; 长度不是恰好 [BLEConstants.STATUS_REPLY_BYTES] 时返回 null
     *         (整条丢弃; 不再有"缺字节就当全未置位"的容忍路径)
     */
    fun parseStatusFlags(payload: ByteArray): StatusFlags? {
        if (payload.size != BLEConstants.STATUS_REPLY_BYTES) return null
        val bits = payload[1].toInt() and 0xFF
        return StatusFlags(
            paused = (bits and 0x01) != 0,
            charging = (bits and 0x02) != 0,
            chargeDone = (bits and 0x04) != 0,
            lowBattery = (bits and 0x08) != 0,
            shuttingDown = (bits and 0x10) != 0,
            backlightOn = (bits and 0x20) != 0,
            rotation = (bits shr 6) and 0x03
        )
    }

    /**
     * 解析 CMD=0x31 事件上报: `payload = [event_code u8][param u8]`。
     *
     * @return 事件结构; payload 不足 2B 时返回 null (整条丢弃, 不做部分采信)。
     *         这里**没有**能力位门禁: 只服务同一版本的固件, 0x31 出现即采信。
     */
    fun parseEvent(payload: ByteArray): DeviceEvent? {
        if (payload.size < 2) return null
        return DeviceEvent(
            code = payload[0].toInt() and 0xFF,
            param = payload[1].toInt() and 0xFF
        )
    }

    /**
     * 解析 CMD=0x29 固件版本应答。
     * @return 版本号; 不足 2B 时返回 0.0.0
     */
    fun parseFwVersionReply(payload: ByteArray): FwVersionReply {
        if (payload.size < 2) return FwVersionReply()
        return FwVersionReply(
            payload[0].toInt() and 0xFF,
            payload[1].toInt() and 0xFF,
            if (payload.size >= 3) payload[2].toInt() and 0xFF else 0
        )
    }

    /**
     * 解析 CMD=0x2A 错误上报 (9 个 1B 计数器)。
     * @return 计数器结构; 不足 9B 时返回全 0
     */
    fun parseErrorReport(payload: ByteArray): ErrorReportReply {
        if (payload.size < 9) return ErrorReportReply()
        return ErrorReportReply(
            crc16 = payload[0].toInt() and 0xFF,
            flashWrite = payload[1].toInt() and 0xFF,
            flashVerify = payload[2].toInt() and 0xFF,
            bleNotify = payload[3].toInt() and 0xFF,
            otaCrc32 = payload[4].toInt() and 0xFF,
            animLoad = payload[5].toInt() and 0xFF,
            fileSize = payload[6].toInt() and 0xFF,
            seqGaps = payload[7].toInt() and 0xFF,
            hardFaults = payload[8].toInt() and 0xFF
        )
    }

    /** 计算 CRC16/Modbus: 多项式 0xA001 (反向), 初值 0xFFFF */
    fun calcCrc16(data: ByteArray): Short {
        var crc: Int = 0xFFFF
        for (b in data) {
            crc = crc xor (b.toInt() and 0xFF)
            for (i in 0 until 8) {
                if ((crc and 0x0001) != 0) {
                    crc = (crc shr 1) xor 0xA001
                } else {
                    crc = crc shr 1
                }
            }
        }
        return crc.toShort()
    }

    /** 计算 MD5 (16B), 用于 CMD=0x01 文件头的完整性校验字段 */
    fun calcMd5(data: ByteArray): ByteArray {
        val md = java.security.MessageDigest.getInstance("MD5")
        return md.digest(data)
    }

    /** 计算 CRC32 (多项式 0xEDB88320), 用于 CMD=0x10 OTA 头 */
    fun calcCrc32(data: ByteArray): Int {
        val crc = CRC32()
        crc.update(data)
        return crc.value.toInt()
    }
}
