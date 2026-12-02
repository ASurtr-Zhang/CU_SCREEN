package com.asurtr.cuso4__v1.ble

/**
 * 协议 / .cu 格式 / 生成档位 / 播放倍速 的唯一定义处。
 *
 * ⚠ 这里的常量与 CH586M 固件逐字节对齐, 改动必须两边同步:
 *   · `.cu` 唯一格式 magic = 0x43555F03
 *   · CMD 0x2D → 0x2E 存储容量应答 **10B**, CMD 0x2F → 0x30 播放统计应答 12B
 *   · CMD 0x32 → 0x33 设备信息应答 16B (SN + 实测档位 + 一致性标志)
 *   · 档位只有 8M / 32M
 *   · **显示上限（全天候统一，参数集 2026-10-21）**: 解码操作数按 **20FPS** 计
 *     ⇒ **50ms/帧是全局下限**, GIF 与图片同口径、
 *     kind=1/2/3/4 同口径（[DISPLAY_CEILING_DELAY_MS]、[DISPLAY_CEILING_DELAY_MS_COMPRESSED]
 *     与 [CU_COMPRESSED_MIN_DELAY_MS] 三者都取 50）;
 *     超过上限时**丢帧**（不再把动画拉慢）, 策略唯一实现在 `util/FramePacer.kt`
 */
object BLEConstants {

    // ── GATT 服务与特征 ──
    val SERVICE_UUID: java.util.UUID = java.util.UUID.fromString("0000FFE0-0000-1000-8000-00805F9B34FB")
    val CHAR_WRITE_UUID: java.util.UUID = java.util.UUID.fromString("0000FFE1-0000-1000-8000-00805F9B34FB")
    val CHAR_NOTIFY_UUID: java.util.UUID = java.util.UUID.fromString("0000FFE2-0000-1000-8000-00805F9B34FB")

    /** 广播名固定前缀: `CUSO4_` + 8 位序列号 */
    const val DEVICE_NAME_PREFIX = "CUSO4_"

    // ── BLE 帧结构 ──
    /** 协商的 ATT MTU; 载荷上限 = MTU - 3 - 帧头 6 */
    const val TARGET_MTU = 517
    /** 单次 write 的 payload 上限 */
    const val MAX_APP_DATA = 238
    /** 帧头 = CMD(1) + SEQ(2) + LEN(2) + FLAGS(1) */
    const val HEADER_SIZE = 6

    // ── 命令码 (与固件一一对应) ──
    const val CMD_FILE_HEADER: Byte = 0x01
    const val CMD_DATA_BLOCK: Byte = 0x02
    const val CMD_ACK: Byte = 0x04
    const val CMD_NACK: Byte = 0x05
    const val CMD_OTA_HEADER: Byte = 0x10
    const val CMD_OTA_DATA: Byte = 0x11
    const val CMD_ERASE_USER_DATA: Byte = 0x20
    const val CMD_SET_BRIGHTNESS: Byte = 0x21
    const val CMD_GET_BATTERY: Byte = 0x22
    /**
     * 暂停 / 继续播放。`Action` 是**单向命令**不是 toggle:
     * `0 = 暂停`, `1 = 继续` (APP 侧由「暂停」「继续」两个按钮分别发 0 / 1, 不再猜当前状态)。
     */
    const val CMD_PAUSE_RESUME: Byte = 0x23
    const val CMD_BACKLIGHT: Byte = 0x24
    const val CMD_BATTERY_REPLY: Byte = 0x25
    const val CMD_QUERY_STATUS: Byte = 0x26
    const val CMD_STATUS_REPLY: Byte = 0x27
    const val CMD_QUERY_FW_VERSION: Byte = 0x28
    const val CMD_FW_VERSION_REPLY: Byte = 0x29
    const val CMD_ERROR_REPORT: Byte = 0x2A
    const val CMD_SET_ROTATION: Byte = 0x2B
    const val CMD_ERASE_DONE: Byte = 0x2C
    const val CMD_QUERY_STORAGE: Byte = 0x2D
    const val CMD_STORAGE_REPLY: Byte = 0x2E
    /** 查询播放统计 (无载荷); 应答 CMD=0x30 */
    const val CMD_QUERY_STATS: Byte = 0x2F
    const val CMD_STATS_REPLY: Byte = 0x30
    /** [V4.11.30] 沉浸对话模式: 0x39 进入/退出/查询, 0x3A 应答, 0x3B 沉浸帧头 */
    const val CMD_IMMERSIVE: Byte = 0x39
    const val CMD_IMMERSIVE_REPLY: Byte = 0x3A
    const val CMD_IMMERSIVE_HEADER: Byte = 0x3B
    const val CMD_IMMERSIVE_ERASE: Byte = 0x3C

/** 信号增强模式: 0x3D 设置 (payload[0]=0/1), 0x3E 查询, 0x3F 应答 (payload[0]=0/1) */
const val CMD_SET_SIGNAL_BOOST: Byte = 0x3D
const val CMD_QUERY_SIGNAL_BOOST: Byte = 0x3E
const val CMD_SIGNAL_BOOST_REPLY: Byte = 0x3F
    /** 沉浸乒乓槽大小 (固件 512KB/槽) */
    const val IMM_SLOT_BYTES = 512 * 1024
    /**
     * 设备主动上报的事件, 设备 → APP, `FLAGS=0`:
     * `payload = [event_code u8][param u8]`, `param` 统一是"设备当前百分比"(无意义时 0)。
     *
     * 本工程只服务同一版本的固件, 因此收到即采信 (无能力位门禁)。
     */
    const val CMD_EVENT_REPORT: Byte = 0x31
    /**
     * 查询设备信息 (SN + 存储), 无载荷; 应答 CMD=0x33。
     *
     * 连接就绪后 APP **自动**发一次: 广播名里的序号只能证明"设备自报的名字",
     * 真正的 SN 与实测存储档位只认这条应答。
     */
    const val CMD_QUERY_DEVICE_INFO: Byte = 0x32
    /**
     * 设备信息应答 (设备 → APP, **16 字节, 大端**):
     * ```
     * [0..3]   sn            u32 BE  SN; 未烧录或非法时为 0
     * [4]      sn_flag       u8       SN 首位数字 (0=8MB 语义, 1=32MB 语义); 未烧录时 0
     * [5]      tier_code     u8       实测档位: 1=8MB(W25Q64), 2=32MB(W25Q256)
     * [6]      sn_ok         u8       0=未烧录/非法, 1=合法
     * [7]      sn_store_ok   u8       0=SN 首位语义与实测档位不一致, 1=一致
     * [8..11]  flash_total   u32 BE   外置 Flash 总容量字节
     * [12..15] reserved      保留, 恒 0
     * ```
     * [4]/[5]/[6]/[7] 四个字段就是 APP 侧四重校验里的前三项原始证据,
     * 第四项 (联网数据库) 需要服务器就绪后才谈得上。
     */
    const val CMD_DEVICE_INFO_REPLY: Byte = 0x33

    /**
     * 设备复位 (固件 V4.29+): APP → 设备, **无载荷**。
     *
     * 语义 = "按一下设备上的复位键": 设备先回 [CMD_DEVICE_RESET_REPLY] (无载荷),
     * 约 150ms 后执行软复位并重新开机; APP 会看到 BLE 断开, 稍后可重连。
     * 传输/擦除进行中固件会拒绝 (NACK 0x02), 不会把正在写的数据弄坏。
     */
    const val CMD_DEVICE_RESET: Byte = 0x37

    /** 设备复位应答 (设备 → APP, 无载荷): 收到即表示"已接受, 马上重启" */
    const val CMD_DEVICE_RESET_REPLY: Byte = 0x38

    // ── CMD=0x12 / 0x13 配对模型 V2（固件 V7.0.0 起；契约见 `_audit/DESIGN_配对模型_V2_实现.md` §2.4） ──
    // ⚠ 不能用 0x34 / 0x35：这两个码是固件**防克隆挑战应答**的保留码（见 `net/DeviceApi.kt` 的
    //   强证明档位注释），配对命令与它无关，占用会破坏后续挑战应答协议。
    /**
     * APP → 设备: 配对管理命令, `payload = [sub u8]`; 设备回 [CMD_PAIRING_REPLY]。
     *
     * `sub=0x00` 查询配对状态 / `sub=0x01` 忘记本机绑定（清 SNV 绑定 + 回配对模式）。
     * 只在**加密链路**上受理（固件 GATT 权限已改为"要求加密写"）。
     */
    const val CMD_PAIRING: Byte = 0x12
    /** 设备 → APP: 配对管理应答, 恰好 3B `[status u8][pairing u8][bond_count u8]` */
    const val CMD_PAIRING_REPLY: Byte = 0x13

    /** 0x12 子命令: 查询配对状态 */
    const val PAIRING_SUB_QUERY: Byte = 0x00
    /** 0x12 子命令: 忘记设备（清绑定 + 回配对模式） */
    const val PAIRING_SUB_FORGET: Byte = 0x01

    /** 0x13 应答长度（3B；长度不符整条丢弃） */
    const val PAIRING_REPLY_BYTES = 3
    /** 0x13 `status`: OK（命令已受理） */
    const val PAIRING_STATUS_OK = 0
    /** 0x13 `status`: 拒绝（未授权 / 链路未加密） */
    const val PAIRING_STATUS_REJECTED = 1
    /** 0x13 `status`: 执行失败 */
    const val PAIRING_STATUS_FAILED = 2

    /**
     * 配对绑定最长等待时间（§3.2「最长等 15s 至 BOND_BONDED」）。
     * 失败/超时 ⇒ 断开并返回"绑定失败"原因，不进入服务发现。
     */
    const val PAIRING_BOND_TIMEOUT_MS = 60_000L

    /**
     * 「删除设备」等 0x13 应答的上限（§3.3「等应答或 300ms」）。
     * 超时未回 = 如实按失败处理（不清设备绑定就别假装成功），随后仍断开并清本地记录。
     */
    const val PAIRING_FORGET_REPLY_TIMEOUT_MS = 300L

    /**
     * 已绑定设备重连时"被对端 3s 内断开"的判定窗口（§3.2 第 4 条）。
     * 3s 是固件对未加密链路执行 `GAPRole_TerminateLink` 的时限。
     */
    const val PAIRING_REJECT_WINDOW_MS = 3_000L

    /** HCI `ERR_AUTH_FAILURE`：绑定/加密鉴权失败（对端不认本机绑定时的断链状态之一） */
    const val GATT_STATUS_AUTH_FAILURE = 0x05
    /** HCI `ERR_CONN_TERMINATE_MIC_FAILURE`：加密完整性校验失败（同上） */
    const val GATT_STATUS_TERMINATE_MIC_FAILURE = 0x3D
    /**
     * HCI `ERR_CONN_TERMINATE_PEER_USER`（GATT 断链 status）：对端主动终止链路。
     * 固件对未加密链路执行 `GAPRole_TerminateLink` 时通常上报这个 reason。
     * （公开 SDK 没有 `BluetoothGatt` 的 GATT_CONN_* 常量，这里按 HCI 值定义一份）
     */
    const val GATT_REASON_TERMINATE_PEER_USER = 0x13

    // ── CMD=0x31 事件码 (event_code, 与固件一一对应) ──
    /** 已暂停 (按键短按 / APP 命令 / 过温自动停播都会被上报) */
    const val EVENT_PAUSED = 1
    /** 已继续 (含过温恢复自动续播) */
    const val EVENT_RESUMED = 2
    /** 开始充电; param 恒为 0 (插电时测到的是充电端电压, 无意义) */
    const val EVENT_CHARGING = 3
    /** 已充满; param 恒为 0 (同上) */
    const val EVENT_CHARGE_DONE = 4
    /** 电量低, 即将关机 (V4.1.0 低电关机点为 3300mV); param = 百分比 */
    const val EVENT_LOW_BATTERY = 5
    /** 已停止播放 (过温等异常); param 恒为 0 */
    const val EVENT_STOPPED = 6
    /** 已拔出充电器; param = 拔电后 800ms 采样的真实百分比 */
    const val EVENT_PLUG_OUT = 7

    // ── 帧标志位 ──
    const val FLAG_FIN: Byte = 0x01
    const val FLAG_ACK_REQ: Byte = 0x02
    /** 中止传输: `CMD_DATA_BLOCK` + 空载荷 + 本标志, 固件收到即复位传输状态 */
    const val FLAG_RST: Byte = 0x04

    // ── 传输参数 ──
    /** 滑动窗口: 未收到 ACK 时可连发多少包 */
    const val WINDOW_SIZE = 30
    /** 断线重连最大次数与间隔 */
    const val RECONNECT_MAX_ATTEMPTS = 10
    const val RECONNECT_DELAY_MS = 2000L
    /** 连接后等待 CMD=0x2E 存储容量应答的超时; 超时视为设备未上报, APP 不做任何推断回退 */
    const val STORAGE_QUERY_TIMEOUT_MS = 1500L

    // ── NACK 错误码 ──
    // 逐条对齐固件 `User/config.h` 的 NACK_ERR_* 与 `ble_protocol.c` 全部 `SendNACK()` 调用点。
    // ⚠ **固件没有 0x08**：低电中止复用 0x04（见下），APP 不新增、也不猜不存在的码。
    const val NACK_ERR_CRC: Byte = 0x01
    const val NACK_ERR_FLASH_WRITE: Byte = 0x02
    const val NACK_ERR_SIZE: Byte = 0x03
    /**
     * 低电：OTA 写入前的 50% 门禁，**也用于**传输/擦除中被低电中止
     * （固件 `PROTOCOL_AbortTransfer()` 对在途会话回本码，随后补 0x31 事件 5）。
     *
     * **R5-E22 核实结论**：固件 `config.h` 只有 `0x01~0x07` 七个 NACK，
     * **不存在 0x08「传输被低电中止」专用码**；`SendNACK` 调用点也只用到这七个常量。
     * 因此 APP **不新增 0x08**（新增也永远收不到，需固件先改协议）。
     * 普通 `.cu` 与 OTA 的文案差异由
     * `FileTransferManager.batteryNackReason(currentMode)` 表达（E21）。
     */
    const val NACK_ERR_BATTERY: Byte = 0x04
    const val NACK_ERR_VERSION: Byte = 0x05
    /** 文件/固件包完整性校验失败: 数据已全部传完, 重传无意义, 只能整个流程重来 */
    const val NACK_ERR_INTEGRITY: Byte = 0x06
    /** 设备过热保护: 固件期间放行 0x22/0x26/0x28/0x2D/0x2F 查询类命令 */
    const val NACK_ERR_OVERHEAT: Byte = 0x07

    // ══════════════════════════════════════════════════════════════════════
    // .cu 格式 — 与固件逐字节一致
    //
    // 头部 16B 大端:
    //   [0..3] magic  [4..5] record_count(u16)  [6..7] width  [8..9] height
    //   [10..11] flags — **强制编码画像**（`CuCodecProfile`, 固件不参与解码）:
    //             **所有 kind 都写**（1⇒0x101 / 含 DELTA⇒0x181 / 3⇒0x102 / 4⇒0x104 或 0x184）;
    //             缺失（flags==0）/ 未定义位 / 与第 1 条记录自描述不符 一律**拒收**（V4.9.21 改正:
    //             此处曾误写"1/2/3 恒 0", 而代码从 V4.9.2 起对所有 kind 都写画像）
    //   [12..15] total_duration_ms(u32, 仅信息)
    // 记录 (顺序, 变长):
    //   [0..3] delay_ms(u32) [4] kind(1=FULL,2=DELTA,3=YCbCr 4:2:0,4=V3 块压缩) [5] reserved=0
    //   [6..9] data_len(u32) [10..] payload
    //   FULL  payload = 240 行 × 480B = 115200B, RGB565 大端, 行优先, 无压缩
    //   DELTA payload = 30B 行掩码(bit n → 第 n 行, LSB=第0行) + 变化行按行号升序各 480B
    //   记录总长 = 10 + data_len
    //   ⚠ data_len 必须是 u32: 整帧 115200B 装不进 u16 (会被截成 49664), 会让固件的
    //     记录步进错位。固件侧 CU_REC_HEADER_SIZE = 10。
    // 约束: 第一条记录必须 FULL / 自包含的 kind=3 / 自包含的 kind=4 I 帧 (都能铺满整屏);
    //       delay_ms ≥ 50 (20FPS 口径 ⇒ 全局记录时长下限, 固件强制); 文件总长 ≤ 档位用户区
    // ══════════════════════════════════════════════════════════════════════
    const val CU_MAGIC: Int = 0x43555F03.toInt()
    const val CU_HEADER_SIZE = 16
    /** 记录头 = delay(4) + kind(1) + reserved(1) + data_len(4, u32) */
    const val CU_RECORD_HEADER_SIZE = 10
    const val CU_KIND_FULL = 1
    const val CU_KIND_DELTA = 2
    // 本版共四个 kind: 1=FULL / 2=DELTA / 3=4:2:0 / 4=V3 块压缩(见下一段)。
    // 帧几何的唯一定义处就是下面这几个常量（生成端、解码器、校验器一律引用它们）:
    const val CU_FRAME_WIDTH = 240
    const val CU_FRAME_HEIGHT = 240
    const val CU_ROW_BYTES = CU_FRAME_WIDTH * 2                     // 480
    const val CU_FRAME_BYTES = CU_FRAME_HEIGHT * CU_ROW_BYTES        // 115200
    const val CU_ROW_MASK_BYTES = (CU_FRAME_HEIGHT + 7) / 8          // 30
    /**
     * 格式规定的记录时长下限 (ms): **解码操作数按 20FPS 计 ⇒ 50ms 是全局下限**
     * （参数集 2026-10-21）, GIF 与图片同口径、`kind=1/2/3/4` 同口径。
     *
     * 取 50 而不是 42/40/33: 整屏 115200B @ SPI 30MHz ≈ 30.7ms、实测整帧搬屏 34.5ms,
     * 50ms 槽位给解码留 ≈15.5ms; 而 50ms 正是"20FPS 整数帧率"的取值。
     * 上一代的 42／40／33（单位 ms）三档已删除（旧下限文件属旧口径, 一律按非法文件处理,
     * 不做兼容——校验/解码只按现行 50ms 判定）。
     *
     * **固件侧仍执行 `max(delay_ms, 下限)` 作为兜底, 不改**。
     */
    const val CU_MIN_DELAY_MS = 50L
    /**
     * 显示上限（`kind=1/2/3`）: **20FPS ⇒ 每帧最少 50ms**, 与压缩档同值。
     *
     * 语义是"**显示**下限", 不是"写入下限": 超过它的部分由
     * [com.asurtr.cuso4__v1.util.FramePacer] **丢帧**消化, 而不是把动画拉慢。
     */
    const val DISPLAY_CEILING_DELAY_MS = 50L

    /**
     * **压缩档（`kind=4`）的显示上限: 20FPS ⇒ 每帧最少 50ms**。
     *
     * 与 [DISPLAY_CEILING_DELAY_MS] **同值**: 显示上限就是 20FPS, GIF 与图片一视同仁,
     * 不再有"未压缩档更宽 / 压缩档更严"的档位差。压缩帧的解码代价由 `CuBlockCodec` 的
     * 逐块行预算 `f(置位块数, AC 总数)` **由构造保证**（写位流前先收敛）, 与这个上限无关。
     *
     * 语义与未压缩档一致: 是**显示**下限, 不是写入下限 —— 超过它的部分由
     * [com.asurtr.cuso4__v1.util.FramePacer] **丢帧**消化。
     */
    const val DISPLAY_CEILING_DELAY_MS_COMPRESSED = 50L

    // ── V4.5.0 新增: kind=3 YCbCr 4:2:0 全帧 (图片路径, 比 565 全帧省 25% 空间) ──
    // payload = [0] sub_format(=1) + Y(240×240) + Cb(120×120) + Cr(120×120), 全 8bit 平面
    // 自包含记录 (不依赖前一帧), 因此第一条记录允许是 kind=3; DELTA 仍要求有前帧。
    // ⚠ 固件侧解码公式必须与 CuDecoder.ycbcr420ToRgb565 **逐位一致** (定标见该函数),
    //   否则"手机预览所见"与"设备所播"会有色差。
    const val CU_KIND_YCBCR = 3
    const val CU_YCBCR_SUB_420 = 1
    const val CU_CHROMA_WIDTH = 120
    const val CU_CHROMA_HEIGHT = 120
    const val CU_Y_BYTES = 57600                                            // 240 × 240
    const val CU_CHROMA_BYTES = 14400                                       // 120 × 120
    /**
     * 4:2:0 **三平面**原样字节数 = Y + Cb + Cr = **86,400**。
     *
     * 这是"未压缩 4:2:0 等价值"的口径（只含三个平面, **不含** payload 首字节 sub_format）:
     * [CuRepresentation.budgetOf] 的 `raw420` 与 [CuDecoder.Info.rawFrameBytes] 都由此常量
     * 加记录头算出 ⇒ 两处**逐字节一致**, 压缩率分母与决策分母不允许各算一遍。
     */
    const val CU_YCBCR420_PLANES = CU_Y_BYTES + 2 * CU_CHROMA_BYTES         // 86400
    /** kind=3 记录的 data_len（含 payload[0] 的 sub_format）= 1 + 57600 + 14400 + 14400 = 86401 */
    const val CU_YCBCR420_PAYLOAD = 1 + CU_YCBCR420_PLANES                  // 86401

    // ── V4.9.0 新增: kind=4 V3 块压缩帧（8×8 整数 DCT） ──
    // 位流契约逐字节见 `DESIGN_CU压缩_kind4_v3.md` §4.2/§4.3（改动必须与解码器/固件两边同步）:
    //   payload[0]        sub_format = 1
    //   payload[1]        flags8: bit0 = IS_I（1=I 帧）, 其余位保留**必须 0**
    //   payload[2..5]     tier_q[4]（u8×4, 单调不减, tier0 最细）
    //   payload[6..7]     qscale_base（u16 BE, 1..255, 仅显示/调试）
    //   payload[8..9]     ref_delta（u16 BE）: I 帧必须 0 / P 帧必须 1
    //   payload[10..178]  块掩码 169B = 1350 bit LSB-first（按块号 k 升序; 未使用位 1350/1351 必须 0）
    //   payload[179..]    块记录: tag(1B) + DC(i16 BE) + n_ac × AC(i16 BE)
    //                     tag: bit7..6 = tier(0..3), bit5..0 = n_ac(0..63); 长度 = 3 + 2·n_ac
    //                     DC 取 **i16 全域**（可达 ±8193, 见 CU_COMPRESSED_MAX_AC_LEVEL 注释）,
    //                     AC 限 **±4095**
    // I 帧自包含（块掩码 1350 位全置位）, 因此**第一条记录允许是 kind=4**; P 帧依赖前一帧。
    const val CU_KIND_COMPRESSED = 4
    /** kind=4 payload 的帧头 + 块掩码长度 = 1 + 1 + 4 + 2 + 2 + 169 */
    const val CU_COMPRESSED_MIN_PAYLOAD = 179
    /** 1350 bit 的块掩码字节数 = (1350 + 7) / 8 = 169（末字节只用低 6 位） */
    const val CU_COMPRESSED_MASK_BYTES = 169
    /** 240 × 240 画布上的 8×8 块数 = 30 × 30 */
    const val CU_COMPRESSED_BLOCKS = 1350
    /** tag bit5..0 的 n_ac 上限（6 bit 位域的自然上限, 也是位流的硬上限） */
    const val CU_COMPRESSED_MAX_AC = 63
    /**
     * **AC** 电平的幅值上限: `|AC| ≤ 4095`（实际 AC 最大约 73, 4095 已远超需要）。
     *
     * ⚠ **DC 不受此限**: 8bit 像素的 DC 系数经 `CuDct.forward` 末次 `(s + 2^24) shr 25`
     * 的 **+1 ULP 偏置**后可达 **±8193**（常量块 `v=0 ⇒ −8193`, `v=255 ⇒ +8129`）
     * ⇒ DC 按 **i16 全域**（−32768..32767）界定, 校验器**不设 |DC| 上限**。
     */
    const val CU_COMPRESSED_MAX_AC_LEVEL = 4095
    /**
     * kind=4 记录的时长下限（ms）= **50ms**, 与全局下限 [CU_MIN_DELAY_MS] 同值。
     *
     * **解码操作数按 20FPS 计 ⇒ 50ms 是全局下限, GIF 与图片同口径**（参数集 2026-10-21）:
     * 上一代实现里"压缩档 40ms / 未压缩档 33ms"的两档差异已删除, 这里保留独立常量
     * 只为让校验/解码的错误文案能点名 kind=4。
     */
    const val CU_COMPRESSED_MIN_DELAY_MS = 50L

    // ── 外置 Flash 档位 (只有 8M / 32M) ──
    // 用户区 = 固件分区表决定的字节数:
    //   8MB  板: 0x100000~0x7FFFFF  = 7MB  (OTA 暂存 1MB 在最低地址; V4.5.0 起回收了原 2MB 保留区)
    //   32MB 板: 0x100000~0x1FFFFFE = 31MB
    // ⚠ 下面两个常量只是**未收到 0x2E 时的界面兜底**; 生成/发送的容量判据一律认
    //   StorageReply.userAreaBytes (见 ImageQueueViewModel.sendCuFile)。
    const val FLASH_SIZE_8MB_USER_BYTES = 7L * 1024 * 1024           // 用户区 7MB
    const val FLASH_SIZE_32MB_USER_BYTES = 31L * 1024 * 1024         // 用户区 31MB

    /**
     * `.cu` 生成档位: 决定生成预算与记录数上限。
     *
     * 档位的**唯一权威来源是固件 CMD=0x2E 的 tier_code**; APP 不做任何推断回退,
     * 未上报时保持用户当前选择 (见 CUSO4Application 的自动切档逻辑)。
     */
    enum class GenTier(
        /** **固件 `tier_code` 域**（0x2E[8] / 0x33[5]）：1 = 8M 档、2 = 32M 档。⚠ 不是 SN 首位/型号位（那是 0/1） */
        val code: Int,
        /** 用户区可用字节数（.cu 文件上限）：7MB / 31MB —— **不是**整片 Flash 的容量 */
        val userBytes: Long,
        val label: String,
        /**
         * **档位容量上限（帧）** —— 一次生成最多写多少条记录（V4.9.18）。
         *
         * 按**压缩档典型密度 4KB/帧**（含 10B 记录头）折算用户区，再**保守取整**：
         * ```
         * 8M : (7,340,032 − 16) ÷ 4096 = 1791 ⇒ 取 1790
         * 32M: (32,505,856 − 16) ÷ 4096 = 7935 ⇒ 取 7900
         * ```
         * 依据:
         *  · **固件侧没有帧数上限** —— `.cu` 头 `record_count` 是 u16（65535），固件**流式**读 flash
         *    播放（`_fw5/User/animation.c`：`cur_rec_addr` 前进 + `current_rec` 计数），不建索引表、
         *    不预分配 ⇒ 这两个数远在安全区内;
         *  · **实测密度** —— 8M 档 1129 帧的产物 4.8MB（≈4.3KB/帧），与 4KB 同量级;
         *  · 上限**不是**"生成时长"或"产品时长"限制: 时间那一面由**实测**的时长预算兜
         *    （见 `VideoTimeline.effectiveSlotCap`），两者取小。
         *
         * ⚠ 32M 的 7900 帧 ≈ 6 分 35 秒动画（50ms/帧），8M 的 1790 帧 ≈ 1 分 30 秒 —— 这就是
         * "这个档位能装多长的动画"，界面会把它换算成时长显示（别让用户自己算）。
         */
        val capacitySlots: Int
    ) {
        TIER_8M(1, FLASH_SIZE_8MB_USER_BYTES, "8M", 1790),
        TIER_32M(2, FLASH_SIZE_32MB_USER_BYTES, "32M", 7900);

        /**
         * **整片外置 Flash 的总容量**（8MB / 32MB）—— 与 [userBytes]（用户区）**不是一个量**。
         *
         * 界面/服务器上的"存储: X MB"说的都是这个数（`0x33` 的 `flash_total`、
         * 服务器 `device.flash_bytes` / `product_variants.flash_bytes`）；
         * 而生成预算用的是 [userBytes]。**别混用**。
         */
        val flashTotalBytes: Long
            get() = if (this == TIER_32M) 32L * 1024 * 1024 else 8L * 1024 * 1024

        /** 全 FULL 记录时的记录数上限 (8M 板 565=63 / 4:2:0=84) */
        val maxRecords: Int
            get() = maxRecordsOf(CU_FRAME_BYTES.toLong())

        /**
         * 按**当前帧格式的字节数**估算记录数上限。
         * 565 全帧 115200B 与 4:2:0 全帧 86401B 的条数差近 1/3, 所以界面必须按模式算,
         * 而不是永远拿 565 的数字。
         */
        fun maxRecordsOf(frameBytes: Long): Int =
            ((userBytes - CU_HEADER_SIZE) / (CU_RECORD_HEADER_SIZE + frameBytes)).toInt().coerceAtLeast(0)

        companion object {
            val DEFAULT: GenTier = TIER_8M

            /** SN 首位"8MB 语义"（= 服务器 `model_code`、固件 `sn_flag`）；**与 [code] 不是同一个域** */
            const val SN_FLAG_8MB = 0
            /** SN 首位"32MB 语义"（= 服务器 `model_code`、固件 `sn_flag`） */
            const val SN_FLAG_32MB = 1

            /**
             * **固件 `tier_code`**（0x2E[8] / 0x33[5]：1 = 8M、2 = 32M）→ 档位；未定义返回 null。
             *
             * ⚠ 本函数只认 **tier_code 域**。SN 首位语义与服务器 `model_code` 是 **0/1 域**
             *   （0 = 8MB、1 = 32MB），要映射就调 [fromSnFlag] —— 把 0/1 喂进来会让
             *   **32MB 设备解析成 8M 档**（V4.11.3 修掉的正是这个：见 `BoundDeviceViewHolder`）。
             */
            fun fromTierCode(code: Int): GenTier? = entries.firstOrNull { it.code == code }

            /**
             * **SN 首位语义**（`sn_flag` / 服务器 `model_code`：0 = 8MB、1 = 32MB）→ 档位。
             *
             * 与 [fromTierCode] 的差别就是"域"：同样传 1，本函数给 **32M 档**，
             * [fromTierCode] 给 **8M 档**。两者**都要有**，但绝不能互相替代
             * （`BLEConstantsTest` 有一条断言专门钉住这个差异）。
             */
            fun fromSnFlag(snFlag: Int): GenTier? = when (snFlag) {
                SN_FLAG_8MB -> TIER_8M
                SN_FLAG_32MB -> TIER_32M
                else -> null
            }
        }
    }

    // ── 应答长度契约 (严格: 长度不符即协议不合规, 整条丢弃并记日志) ──
    //
    // V4.7.0 起不再有任何"能力位 / 扩展版本号"门禁: caps、max_frames、ext_version、
    // info_version 全部删除 —— 它们存在的唯一理由是让新旧版本互相容忍, 而容忍会让
    // 故障表现变得难以判断 (静默降级、按残留字节尽力解释)。长度本身就是契约。
    /** 0x27 状态应答: 2B = [anim_state u8][status_flags u8] */
    const val STATUS_REPLY_BYTES = 2
    /** 0x2E 存储容量应答: 10B (V4.7.0 起; 原 12B 含 caps/max_frames/ext_version) */
    const val STORAGE_REPLY_BYTES = 10
    /** 0x33 设备信息应答: 16B */
    const val DEVICE_INFO_REPLY_BYTES = 16

    // ── 播放倍速 (GIF) ──
    const val SPEED_MIN_PCT = 10            // 0.10X（慢放; 慢放时一帧不丢）
    const val SPEED_MAX_PCT = 200           // 2.00X（超过显示上限的部分由 FramePacer 丢帧）
    const val SPEED_DEFAULT_PCT = 100       // 1.00X

    /** 倍速统一钳位到 0.10X~2.00X (存 ×100) */
    fun clampSpeedPct(pct: Int): Int = pct.coerceIn(SPEED_MIN_PCT, SPEED_MAX_PCT)

    /** 倍速 ×100 → 浮点倍速, 供 UI 显示 */
    fun speedFromPct(pct: Int): Float = clampSpeedPct(pct) / 100f

    /** 浮点倍速 → ×100 整数, 供滑杆回填 */
    fun pctFromSpeed(speed: Float): Int = clampSpeedPct(Math.round(speed * 100f))

    /**
     * 生成时是否发生了丢帧、丢了多少 —— 唯一实现是 [com.asurtr.cuso4__v1.util.FramePacer]。
     *
     * 这里保留一个薄封装只是为了让调用方少写一次 import; **不要**在此重新实现策略。
     */
    fun pacePlan(
        srcDelaysMs: List<Long>,
        speedPct: Int,
        ceilingDelayMs: Long = DISPLAY_CEILING_DELAY_MS
    ): com.asurtr.cuso4__v1.util.FramePacer.Plan =
        com.asurtr.cuso4__v1.util.FramePacer.plan(srcDelaysMs, speedPct, ceilingDelayMs)

    // ── SharedPreferences 键 ──
    const val PREFS_NAME = "cuso4_prefs"
    // ⚠ 这里曾经有 `PREF_LAST_MAC = "last_mac"`（配合 PreferenceHelper.getLastMac/setLastMac，
    //   连接成功时写、**从来没人读**）。"自动重连上次设备"是未实现的功能 ⇒ 键与读写一并删除。
    //   若将来要做自动重连，从这里重新引入（键名沿用 "last_mac"，旧存档里的值仍然在）。
    const val PREF_IMAGE_QUEUE = "image_queue_json"
    const val PREF_BRIGHTNESS = "brightness"
    const val PREF_BACKLIGHT = "backlight"
    const val PREF_ROTATION = "rotation"
    const val PREF_THEME_MODE = "theme_mode"

    /**
     * 开发者模式（B2b）：**默认关闭**；版本号 7 连击切换。
     *
     * 普通用户界面不得出现 SN/容量/校验/错误码/日志/文件信息等调试内容（UI_COPY 规范 §3）。
     */
    const val PREF_DEVELOPER_MODE = "developer_mode"
    /** 开发者设置：编码是否多线程；默认 true。 */
    const val PREF_ENCODER_MULTI_THREAD = "encoder_multi_thread"

    /** 生成档位 (GenTier.code: 1=8M, 2=32M) */
    const val PREF_GEN_TIER = "gen_tier"
    /** GIF 播放倍速 ×100 (10..200) */
    const val PREF_GIF_SPEED_PCT = "gif_speed_pct"
    /**
     * **图片模式是否允许压缩档（`kind=4`）**（界面开关, 默认 false = 不允许）。
     *
     * ⚠ 它**只影响图片通路**: 图片走阶梯 `kind=1 → 2 → 3`（+ 本开关允许时 `→ 4`）;
     * 定时素材（GIF/MP4）与文字通路的压缩与否**各有自己的口径**, 不受这个键影响。
     */
    const val PREF_IMAGE_COMPRESS = "image_compress"
    /** 上次"自动切档"时的设备 MAC: 同一台设备再次连接不再自动覆盖用户手选 */
    const val PREF_LAST_AUTO_TIER_MAC = "last_auto_tier_mac"
    /** 界面语言 (zh / en) */
    const val PREF_LANGUAGE = "app_language"

    /**
     * **已配对设备记录**（B1，设备页「已配对」栏；`PairedDevice.encode` 的多行字符串）。
     *
     * 手机侧仍是「已配对」列表的权威存储；V7.0.0 起「删除设备」会先经
     * `ble/BleFirmwarePairingPort.kt` 下发固件忘记命令（0x12/0x13）再清这里。
     */
    const val PREF_PAIRED_DEVICES = "paired_devices"

    // ── 文字页（V4.10.1）：最近一次规格 + 用户自定义预设 ──
    /** 最近一次的文字规格（`TextSpec.encode` 的一行字符串） */
    const val PREF_TEXT_SPEC = "text_spec"

    /** 用户自定义预设（换行分隔的原文列表） */
    const val PREF_TEXT_PRESETS = "text_presets"

    // ══════════════════════════════════════════════════════════════════════
    // 账号 / 服务器接入（V4.11.0；口径见 DESIGN_账号与组管理_V1.md §10）
    // ══════════════════════════════════════════════════════════════════════

    /**
     * 本机 `client_id`（一台手机一个、装上生成后永不变；卸载重装才换）。
     * 服务器拿它做 `client_presence` 主键 / 限流维度 / 指令投递目标。
     */
    const val PREF_CLIENT_ID = "net_client_id"

    /** 账号令牌（**加密后**的密文串；P1 起用 Android Keystore AES-GCM 封装） */
    const val PREF_ACCOUNT_TOKEN = "net_account_token"

    /** 令牌到期时间（epoch 秒；服务器 30 天滚动续期，客户端只做展示与提前提醒） */
    const val PREF_ACCOUNT_TOKEN_EXPIRES = "net_account_token_expires"

    /** 个人资料缓存（`profile` 回包的 JSON 串；登录后写入，断网时用于显示） */
    const val PREF_ACCOUNT_PROFILE = "net_account_profile"

    /** 已看过的握手 `req.id`（逗号分隔，最多 [PREF_SEEN_REQ_IDS_MAX] 个） */
    const val PREF_SEEN_REQ_IDS = "net_seen_req_ids"

    /** 已处置的握手 `req.id → 值`（逗号分隔的 `id:value`；0 = 用户拒绝，服务器永不再发） */
    const val PREF_REQ_ACTED = "net_req_acted"

    /** 服务器维护公告（握手回包里的 `notice`；显示在个人中心顶部，不弹窗） */
    const val PREF_SERVER_NOTICE = "net_server_notice"

    /** 上次握手成功的时刻（毫秒；用于"每次联网操作前重新握手"的节流判断） */
    const val PREF_LAST_HANDSHAKE_MS = "net_last_handshake_ms"

    /** 已看过的 `req.id` 上限（服务器一次最多发 5 条，留 256 条足够且不会无限长） */
    const val PREF_SEEN_REQ_IDS_MAX = 256

    /** "允许被远程控制"开关（加入组时自动开、退出组时自动关；用户可手动关） */
    const val PREF_AGENT_ENABLED = "net_agent_enabled"

    /** 已执行过的指令 id（逗号分隔，最近 200 条）—— 断线重连后防重复执行 */
    const val PREF_EXECUTED_CMD_IDS = "net_executed_cmd_ids"

    /** 组信息缓存（`/group/mine` 回包原文；断网时用于显示） */
    const val PREF_GROUP_CACHE = "net_group_cache"

    /**
     * "我的设备 → allow_mask"快照（`sn:mask,…`）。
     *
     * 与 [PREF_GROUP_CACHE] 分开存是刻意的：执行器只需要这一小块（谁、允许什么），
     * 不该为了复核去解析整个组缓存 JSON（那是界面渲染用的）。
     */
    const val PREF_GROUP_ALLOW = "net_group_allow"

    /**
     * 本地头像（一个表情字符；空 = 没选）。
     *
     * **只存在本机**：服务器 `/auth/profile` 没有头像字段（也没有上传端点），
     * 所以这是"这台手机上我的样子"，不是"账号的头像"。跨设备同步要等服务器加字段。
     */
    const val PREF_AVATAR = "ui_avatar"

    /** 我的设备缓存（`/device/mine` 回包原文；断网时用于显示） */
    const val PREF_DEVICES_CACHE = "net_devices_cache"

    /** 轮询游标（已取到的最大 `cmd_id`；重连后接着取，避免重复执行） */
    const val PREF_CMD_SINCE = "net_cmd_since"
}
