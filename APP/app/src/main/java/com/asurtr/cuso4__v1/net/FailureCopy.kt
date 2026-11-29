package com.asurtr.cuso4__v1.net

import com.asurtr.cuso4__v1.R
import com.asurtr.cuso4__v1.util.DeveloperMode

/**
 * **失败码 → 用户话术的唯一映射表**（B2c / P0-C）。
 *
 * 为什么单独抽出来：`NetText`（账号/组/网络的通用失败）与 [com.asurtr.cuso4__v1.ui.group.RemoteFailureText]
 * （组远控的 4xxx 执行结果）原来各写一份 `when`，同一串码在两条链上可能给出两种说法。
 * 现在两张表都从这里取：**码 → 固定短句**，未知码一律"执行失败，请重试。"。
 *
 * **技术原文**（`error_text`、`code=…`、语义名）只在 [devDetail] 里拼，界面仅在
 * `DeveloperMode.isEnabled()` 为真时显示；普通模式永不出现完整 SN / 枚举 / 异常文本。
 */
object FailureCopy {

    /** 普通模式：执行类错误码（4xxx）→ 固定结论资源；null/未知码 = 通用失败 */
    fun normalRes(code: Int?): Int = when (code) {
        ApiCode.EXEC_DEVICE_OFFLINE -> R.string.remote_fail_offline
        ApiCode.EXEC_DEVICE_BUSY -> R.string.remote_fail_busy
        ApiCode.EXEC_LOW_BATTERY -> R.string.remote_fail_low_battery
        ApiCode.EXEC_ERASE_FAILED -> R.string.remote_fail_storage
        ApiCode.EXEC_TRANSFER_FAILED -> R.string.remote_fail_transfer
        ApiCode.EXEC_BLOB_CHECKSUM -> R.string.remote_fail_check
        ApiCode.EXEC_NO_LOCAL_SPACE -> R.string.remote_fail_no_space
        ApiCode.EXEC_CMD_EXPIRED -> R.string.remote_fail_expired
        ApiCode.EXEC_AGENT_OFF -> R.string.remote_fail_agent_off
        ApiCode.EXEC_BLOB_TOO_BIG -> R.string.remote_fail_too_large
        else -> R.string.remote_fail_generic
    }

    /**
     * 开发者模式：原始原因 + 错误码 + 语义名（可复制排障）。
     *
     * 没有 `error_text` 时也至少留下码/语义名；两样都没有返回空串（调用方兜底）。
     * **只在 [DeveloperMode.isEnabled] 时由界面调用。**
     */
    fun devDetail(errorCode: Int?, errorText: String?): String {
        val raw = errorText?.trim().orEmpty()
        val codePart = errorCode?.let { "code=$it (${ApiCode.nameOf(it)})" }.orEmpty()
        return listOf(raw, codePart).filter { it.isNotBlank() }.joinToString(" · ")
    }

    /** 失败结果行里的设备标识：普通模式不显示完整 SN（行本身已能区分设备），开发者模式保留 */
    fun devicePrefix(sn: Long): String =
        if (DeveloperMode.isEnabled()) "$sn " else ""
}
