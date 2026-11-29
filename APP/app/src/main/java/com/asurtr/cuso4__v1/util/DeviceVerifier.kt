package com.asurtr.cuso4__v1.util

import com.asurtr.cuso4__v1.ble.BLEConstants
import com.asurtr.cuso4__v1.ble.ProtocolHelper

/**
 * "SN + 存储"的**四重校验** (纯 Kotlin, 无任何 Android 依赖, 可在 JVM 单测里直接断言)。
 *
 * | 判据 | 含义 | 证据来源 |
 * |---|---|---|
 * | ① `snOk` | SN 合法 (已烧录、格式正确) | `CMD=0x33` 的 `sn_ok` |
 * | ② `storeOk` | SN 首位存储语义 == 实测存储档位 | `CMD=0x33` 的 `sn_store_ok` |
 * | ③ `broadcastOk` | BLE 广播码 == 设备上报的 SN | 广播名 `CUSO4_xxxxxxxx` vs `sn` |
 * | ④ `onlineOk` | 联网保修数据库查询结果 | [WarrantyApi] (服务器未接入时为 `null`) |
 *
 * ### 两条不可动摇的产品规则
 * 1. **校验不通过只提示、不拦截**: 本类只产出结论, 不 disable 任何按钮、不中断传输/播放,
 *    也不影响档位与容量的既有判据 (`0x2E` 仍是唯一权威)。
 * 2. **不匹配时 SN 显示 `0`, 存储按实测值显示**: 见 [VerifyResult.displaySn] /
 *    [VerifyResult.displayFlashTotalBytes] —— 宁可不显示 SN, 也不显示一个可能是别人的 SN。
 *
 * ### 联网校验的定位
 * 未联网 (服务器未接入) 与联网失败**都不影响功能**, 只影响提示文案:
 * 前者显示"未校验（服务器未接入）"且不弹提示, 后者才弹"联网校验失败"。
 */
object DeviceVerifier {

    /** 广播名前缀 (与固件/扫描过滤共用同一常量, 不写字面量) */
    private const val PREFIX = BLEConstants.DEVICE_NAME_PREFIX

    /** ④ 联网校验的三态结论 */
    enum class OnlineState {
        /** 服务器未接入（客户端基址为空，见 [WarrantyApi.verify] 的 Skipped 分支）: 不比、不弹提示 */
        NOT_CONFIGURED,

        /** 已接入且**匹配** */
        OK,

        /** 已接入且**不匹配** (服务器明确回答 SN 与存储对不上) */
        MISMATCH,

        /** 已接入但请求失败/超时 (真实的网络问题) */
        FAILED
    }

    /**
     * 四重校验的完整结论。
     *
     * @property snOk ① SN 合法
     * @property storeOk ② SN 首位语义与实测存储一致
     * @property broadcastOk ③ 广播码与上报 SN 一致
     * @property onlineOk ④ 联网校验: `true`=匹配, `false`=不匹配, `null`=未校验 (服务器未接入或请求失败)
     * @property displaySn **UI 应当显示的 SN**: 前三项全通过时为 [ProtocolHelper.DeviceInfo.sn], 否则恒为 `0`
     * @property displayFlashTotalBytes **UI 应当显示的存储大小**: 一律取实测值, 与校验结论无关
     * @property passed 前三项是否全部通过 (联网结论不参与判定)
     * @property onlineChecked 是否真的向服务器问过 (URL 留空 → `false`)
     * @property online 联网三态 (决定提示文案: 未接入不弹、失败才弹)
     * @property onlineFailure 服务器接入但请求失败时的原因; 其余情况为 null
     * @property reason 未通过的原因摘要 (日志/详情页用); 全部通过时为 null (联网失败仍会记原因)
     */
    data class VerifyResult(
        val snOk: Boolean,
        val storeOk: Boolean,
        val broadcastOk: Boolean,
        val onlineOk: Boolean?,
        val displaySn: Long,
        val displayFlashTotalBytes: Long,
        val passed: Boolean,
        val onlineChecked: Boolean,
        val online: OnlineState,
        val onlineFailure: String?,
        val reason: String?
    )

    /**
     * 执行四重校验。
     *
     * 纯逻辑 (不做任何 I/O), 因此**可在本地单测里直接调用**:
     * 联网那一步通过 [onlineVerifier] 注入, 默认走 [WarrantyApi.verify]。
     *
     * @param info `CMD=0x33` 的解析结果; `null` = 未上报/帧非法/版本门禁不过 → ①②直接判失败
     * @param advertisedName BLE 广播名快照 (`CUSO4_00000042`); 缺失或不带前缀 → ③判失败
      * @param flashTotalBytes Flash **总容量**（来自 `CMD=0x33` 的设备信息，与 0x2E 的用户区是两个量）
     *        自带的 `flash_total`, 只有它缺失 (info 为 null) 或为 0 时才回退到这个值
     * @param onlineVerifier 第 ④ 项的实现。**必填、没有默认值**：默认值曾经是"读一个留空的基址常量
     *   ⇒ 永远 [WarrantyApi.Result.Skipped]"，于是服务器上线了也没人发现这一项从没跑过。
     *   现在由调用方（`DeviceViewModel`）把**带令牌的客户端**传进来，漏传就编译不过。
     */
    suspend fun verify(
        info: ProtocolHelper.DeviceInfo?,
        advertisedName: String?,
        flashTotalBytes: Long,
        onlineVerifier: suspend (sn: Long, flashTotal: Long) -> WarrantyApi.Result
    ): VerifyResult {
        // ① SN 合法性: 未上报 (info == null) 与固件判非法 (sn_ok=0) 是同一档处理
        val snOk = info != null && info.snOk
        // ② SN 首位存储语义 vs 实测档位
        val storeOk = info != null && info.snStoreOk
        // ③ BLE 广播码 vs 设备上报 SN (广播名 = CUSO4_ + 8 位十进制 SN, 含前导零)
        val broadcastOk = info != null && broadcastSnOf(advertisedName)?.let { it == info.sn } == true

        // ④ 联网保修数据库: 服务器未接入（客户端基址为空）时 onlineVerifier 直接返回 Skipped, 不发请求
        val onlineResult = try {
            onlineVerifier(info?.sn ?: 0L, info?.flashTotalBytes ?: flashTotalBytes)
        } catch (e: Exception) {
            // 联网校验永远不能把功能带崩: 任何异常都降级成"网络故障"
            WarrantyApi.Result.Failed(e.message ?: "校验请求异常")
        }
        val online = when (onlineResult) {
            is WarrantyApi.Result.Skipped -> OnlineState.NOT_CONFIGURED
            is WarrantyApi.Result.Success -> if (onlineResult.matched) OnlineState.OK else OnlineState.MISMATCH
            is WarrantyApi.Result.Failed -> OnlineState.FAILED
        }

        // 前三项全通过即认为设备可信 —— ⚠ 联网"没做/失败"一律按未校验处理, 不影响功能与显示
        val passed = snOk && storeOk && broadcastOk
        // 显示规则: 不通过 → SN 显示 0; 存储大小一律按实测值显示 (优先 0x33 的 flash_total, 缺失时用 0x2E 的)
        val displayFlashTotal = info?.flashTotalBytes?.takeIf { it > 0L } ?: flashTotalBytes

        return VerifyResult(
            snOk = snOk,
            storeOk = storeOk,
            broadcastOk = broadcastOk,
            onlineOk = when (online) {
                OnlineState.OK -> true
                OnlineState.MISMATCH -> false
                OnlineState.NOT_CONFIGURED, OnlineState.FAILED -> null
            },
            displaySn = if (passed) info?.sn ?: 0L else 0L,
            displayFlashTotalBytes = displayFlashTotal,
            passed = passed,
            onlineChecked = online == OnlineState.OK || online == OnlineState.MISMATCH,
            online = online,
            onlineFailure = (onlineResult as? WarrantyApi.Result.Failed)?.reason,
            reason = buildReason(info, snOk, storeOk, broadcastOk, online, onlineResult)
        )
    }

    /**
     * 从广播名解析 SN 数值: 只认 `CUSO4_` 前缀 + 纯十进制数字 (可带前导零)。
     *
     * @return 解析出的 SN; 前缀不符 / 没有数字 / 非十进制 / 超出 u32 范围时返回 null
     *         (即"广播码不可信", ③判失败而不是当作 0 通过)
     */
    fun broadcastSnOf(advertisedName: String?): Long? {
        val name = advertisedName?.trim().orEmpty()
        if (!name.startsWith(PREFIX)) return null
        val digits = name.removePrefix(PREFIX)
        // 广播名格式由固件决定: ble_gatt.c 用 `"CUSO4_%08lu"` + `sn % 100000000` 拼名,
        // 即**恰好 8 位十进制**。这里曾放宽到 1..10 位以容忍手写调试固件, V4.7.0 已收紧:
        // 长度不对就是设备名不合规, 判失败而不是"尽力解析出一个 SN"。
        if (digits.length != 8 || digits.any { it !in '0'..'9' }) return null
        val value = digits.toLongOrNull() ?: return null
        return value.takeIf { it in 0L..0xFFFFFFFFL }
    }

    /** 未通过原因摘要 (中文, 只进日志/详情页); 全部通过且未联网失败时为 null */
    private fun buildReason(
        info: ProtocolHelper.DeviceInfo?,
        snOk: Boolean,
        storeOk: Boolean,
        broadcastOk: Boolean,
        online: OnlineState,
        onlineResult: WarrantyApi.Result
    ): String? {
        val parts = mutableListOf<String>()
        if (!snOk) parts.add(if (info == null) "未收到设备信息(0x33)" else "SN 未烧录或非法")
        if (!storeOk) {
            parts.add(
                if (info == null) "无 SN↔存储一致性标志"
                else "SN 首位语义与实测档位不一致 (sn_flag=${info.snFlag}, tier_code=${info.tierCode})"
            )
        }
        if (!broadcastOk) parts.add("BLE 广播码与设备上报 SN 不一致")
        when (online) {
            OnlineState.NOT_CONFIGURED -> parts.add("未校验（服务器未接入）")
            OnlineState.FAILED -> parts.add(
                "未校验（联网失败${(onlineResult as? WarrantyApi.Result.Failed)?.reason?.let { ": $it" } ?: ""}）"
            )
            OnlineState.MISMATCH -> parts.add(
                (onlineResult as? WarrantyApi.Result.Success)?.reason ?: "服务器判定 SN 与存储不匹配"
            )
            OnlineState.OK -> Unit
        }
        return parts.takeIf { it.isNotEmpty() }?.joinToString("; ")
    }
}
