package com.asurtr.cuso4__v1.ble

/**
 * **配对态广播标记**的纯函数解析（配对模型 V2；契约见 `_audit/DESIGN_配对模型_V2_实现.md` §2.2/§3.1）。
 *
 * 固件在**广播包（advertisement）**里带一条 Service Data AD：
 * ```
 * [len=5][type=0x16][UUID=0xFFE0(LE)][state u8][ver u8]
 * ```
 *  · `state=0x01` = 配对模式（可被发现/认领）；`state=0x00` = 已认领（正常播放）；
 *  · `ver >= 0x01` = 本 APP 认识的配对协议版本（旧固件没有这条 AD ⇒ 不显示在「已发现」）。
 *
 * Android 的 `ScanRecord` 会把**广播包与扫描响应合并**后给 `getServiceData` / `getBytes`，
 * 所以标记放在广播包里不影响 APP 读取；这里只认**原始 AD 字节**（ScanRecord 是 Android 类，
 * JVM 单测里用不了），单测直接喂构造好的字节数组就能钉住
 * "旧版无标记 / ver 不符 / state=0"三种老设备形态。
 *
 * 注意：AD 结构里的长度字节 = **type + data** 的字节数（不含长度字节本身），
 * UUID 是小端（16 位 UUID 的低字节在前），所以 `0xFFE0` 在字节流里是 `E0 FF`。
 */
object PairingAdv {

    /** Service Data AD 的类型值（Bluetooth 规范 `EIR_DATA_TYPE_SERVICE_DATA_16_BIT`） */
    const val AD_TYPE_SERVICE_DATA_16 = 0x16

    /** 本 APP 只认 Service UUID = 0xFFE0 的 Service Data（与 GATT 服务同 UUID） */
    const val SERVICE_UUID_16 = 0xFFE0

    /** 配对协议版本（固件 V7.0.0 起为 1；APP 只要求 `>= 1`，便于向后兼容） */
    const val PROTOCOL_VERSION = 1

    /** `state` 取值：配对模式 */
    const val STATE_PAIRING = 1

    /** Service Data 载荷最小长度（state + ver） */
    const val PAYLOAD_BYTES = 2

    /**
     * 从**原始广播数据**（多个 AD 结构首尾相接）里找出 `Service Data(0x16) + UUID 0xFFE0`
     * 的载荷 `[state, ver]`。
     *
     * @return 载荷（长度 >= [PAYLOAD_BYTES]）；没有这条 AD / 数据被截断时返回 null
     */
    fun extractServiceData(rawAd: ByteArray?): ByteArray? {
        if (rawAd == null || rawAd.size < 3) return null
        var index = 0
        while (index < rawAd.size) {
            val length = rawAd[index].toInt() and 0xFF
            // length=0 是 AD 结构的结束符（或全部补齐 0 的尾部）；越界说明广播被截断
            if (length == 0) break
            val next = index + 1 + length
            if (next > rawAd.size) break
            val type = rawAd[index + 1].toInt() and 0xFF
            // Service Data 的 data = UUID(2B) + 至少 PAYLOAD_BYTES 个业务字节
            if (type == AD_TYPE_SERVICE_DATA_16 && length >= 3 + PAYLOAD_BYTES) {
                val uuid = (rawAd[index + 2].toInt() and 0xFF) or
                        ((rawAd[index + 3].toInt() and 0xFF) shl 8)
                if (uuid == SERVICE_UUID_16) {
                    return rawAd.copyOfRange(index + 4, index + 4 + (length - 3))
                }
            }
            index = next
        }
        return null
    }

    /**
     * Service Data 载荷是否表示"设备处于配对模式"。
     *
     * @param payload `[state, ver]`；null / 不足 2 字节（旧固件）一律 false
     */
    fun isPairingPayload(payload: ByteArray?): Boolean {
        if (payload == null || payload.size < PAYLOAD_BYTES) return false
        val state = payload[0].toInt() and 0xFF
        val version = payload[1].toInt() and 0xFF
        return state == STATE_PAIRING && version >= PROTOCOL_VERSION
    }

    /**
     * 一步到位：原始广播数据 → 是否处于配对模式。
     *
     * 「已发现」只显示它为 true 的设备 —— 无这条 AD 的旧固件设备**不出现在列表里**，
     * 也不做"看到 `CUSO4_` 就当配对模式"的推断。
     */
    fun isPairingMode(rawAd: ByteArray?): Boolean = isPairingPayload(extractServiceData(rawAd))
}
