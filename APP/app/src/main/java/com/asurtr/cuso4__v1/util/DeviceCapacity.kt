package com.asurtr.cuso4__v1.util

import com.asurtr.cuso4__v1.ble.BLEConstants

/**
 * **设备容量的显示口径**（`我的设备` 那一行）。
 *
 * 为什么单独抽出来：这段逻辑原本写在 `ui/adapter/BoundDeviceViewHolder` 里，需要
 * `Context`/`RecyclerView` 才跑得起来 ⇒ JVM 单测够不到，于是"把 `model_code` 当成
 * `tier_code` 用"这个缺陷（**32MB 设备显示成 8M 档的 7MB**）编译、打包、跑测试全都不报。
 * 现在它是纯函数，[DeviceCapacityTest] 直接按行为断言三个来源的优先级与两个域的取值。
 *
 * 两条口径：
 *  1. **优先服务器实测 `flash_bytes`**（认领时比对过的那份实测总容量）；
 *  2. 缺失时按 `model_code` 映射 —— 但 `model_code` 是 **SN 首位语义域（0 = 8MB、1 = 32MB）**，
 *     必须走 `GenTier.fromSnFlag`，**不能**走 `fromTierCode`（那是固件 tier_code 的 1/2 域）。
 *  3. 显示的是**整片 Flash 总容量**（8/32MB），与扫描列表的 `flash_total`、服务器 `flash_bytes`
 *     同一个量；**不是**生成预算用的用户区（7/31MB）。
 */
object DeviceCapacity {

    /**
     * 本行要显示的容量字节数；拿不到就返回 null（界面整段隐藏，**不猜**）。
     *
     * @param flashBytes 服务器 `GET /device/mine` 的 `flash_bytes`（总容量；≤0 视为没有）
     * @param modelCode 同一条记录里的 `model_code`（= SN 首位语义：0 = 8MB、1 = 32MB）
     */
    fun displayBytes(flashBytes: Long?, modelCode: Int?): Long? {
        flashBytes?.takeIf { it > 0L }?.let { return it }
        return modelCode?.let { code ->
            BLEConstants.GenTier.fromSnFlag(code)?.flashTotalBytes
        }
    }
}
