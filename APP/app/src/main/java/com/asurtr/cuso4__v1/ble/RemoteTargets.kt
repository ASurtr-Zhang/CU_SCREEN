package com.asurtr.cuso4__v1.ble

import com.asurtr.cuso4__v1.util.DeviceVerifier

/**
 * 组远控指令的 **SN → BLE MAC** 解析（B1b）。
 *
 * 为什么需要这一层：服务器下发的是 `sn`（设备身份），而 `ConnectionArbiter` 连接用的是
 * `mac`（链路地址）。两者不能混用（0x33 实测 SN 与 BLE 地址是两件事），所以必须显式映射。
 *
 * 解析顺序（**只认已知事实，不猜**）：
 *  1. **当前已连接**设备且实测 SN 就是目标 ⇒ 用当前 MAC（省一次重连；仲裁器会直接执行）；
 *  2. 本地配对记录里实测 SN 等于目标 ⇒ 用记录里的 MAC（B1 的权威存储）；
 *  3. 记录里的实测 SN 还没拿到（`sn = 0`）时，用**广播名** `CUSO4_XXXXXXXX` 兜底。
 *     这是固件写死的广播格式（`DeviceVerifier.broadcastSnOf` 与四重校验第 ③ 项同一判据），
 *     不是推断；拿到 0x33 后第 2 条会取代本兜底。
 *
 * 都找不到 ⇒ null。调用方必须**如实回报 `4001 设备离线`**，绝不连一台"猜测的"设备。
 */
object RemoteTargets {

    fun resolveMac(
        records: List<PairedDevice>,
        sn: Long,
        connectedMac: String?,
        connectedSn: Long?
    ): String? {
        if (sn <= 0L) return null

        // ① 当前就连着目标（`heldSn` 来自 0x33 实测，比配对记录更可信）
        if (connectedSn == sn) {
            connectedMac?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
        }

        // ② 配对记录里的实测 SN
        records.firstOrNull { it.sn == sn }
            ?.mac?.trim()?.takeIf { it.isNotEmpty() }
            ?.let { return it }

        // ③ 还没实测到 SN 的记录：广播名 = CUSO4_ + 8 位十进制 SN（同一判据见 DeviceVerifier）
        return records.firstOrNull {
            it.sn <= 0L && DeviceVerifier.broadcastSnOf(it.name) == sn
        }?.mac?.trim()?.takeIf { it.isNotEmpty() }
    }
}
