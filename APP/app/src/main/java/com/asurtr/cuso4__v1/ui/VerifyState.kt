package com.asurtr.cuso4__v1.ui

import android.content.Context
import com.asurtr.cuso4__v1.R
import com.asurtr.cuso4__v1.util.DeviceVerifier

/**
 * 四重校验结论 → **显示文案**的唯一映射处 (设备列表 / 已连接设备行 / 控制页共用一套口径)。
 *
 * 只管状态行, 不管 Toast: Toast 文案由 `DeviceViewModel.VerifyNotice` 决定 ——
 * "服务器未接入"只显示不弹窗 (没服务器 ≠ 用户网络故障), 只有真正的联网失败才弹
 * [R.string.verify_offline]。
 */
object VerifyState {

    /**
     * 校验状态文案资源。
     *
     * @param result 当前连接设备的校验结论; `null` = 未连接或尚未收到 `0x33`
     * @return [R.string.verify_pass] / [R.string.verify_attention] /
     *         [R.string.verify_skipped] / [R.string.verify_net_failed]
     */
    fun textRes(result: DeviceVerifier.VerifyResult?): Int = when {
        // [D8] 没有实测结论（未连接 / 0x33 未到）≠ "服务器未接入"：服务器其实是配置好的，
        // 旧映射会把已发现列表里所有未连接设备都标成"服务器未接入"，误导现场排查。
        result == null -> R.string.verify_pending
        !result.passed -> R.string.verify_attention
        result.online == DeviceVerifier.OnlineState.FAILED -> R.string.verify_net_failed
        result.online == DeviceVerifier.OnlineState.NOT_CONFIGURED -> R.string.verify_skipped
        else -> R.string.verify_pass
    }

    /**
     * 存储大小文案: **一律用实测值**, 与校验是否通过无关。
     *
     * @param flashTotalBytes 实测 Flash 总容量 (0 = 尚无实测数据 → 显示占位符, 不猜档位)
     */
    fun flashText(context: Context, flashTotalBytes: Long): String =
        if (flashTotalBytes > 0L) {
            context.getString(R.string.device_flash_fmt, flashTotalBytes / (1024.0 * 1024.0))
        } else {
            context.getString(R.string.budget_placeholder)
        }
}
