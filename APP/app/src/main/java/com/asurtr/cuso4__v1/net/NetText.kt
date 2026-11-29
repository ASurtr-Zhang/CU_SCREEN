package com.asurtr.cuso4__v1.net

import android.content.Context
import androidx.annotation.StringRes
import com.asurtr.cuso4__v1.R
import com.asurtr.cuso4__v1.util.DeveloperMode

/**
 * 失败原因 → 用户文案的**唯一映射处**（`DESIGN_账号与组管理_V1.md` §12 的文案口径）。
 *
 * 为什么单独一个文件：文案散落在各处就一定会出现"同一个失败三种说法"。
 * 这里把"选哪条文案 + 带什么参数"做成纯数据（[NetMessage]），
 * 于是**不需要 Context 就能单测**（`NetTextTest` 直接断言选中的是哪个 string 资源），
 * 只有真正要拿字符串时才需要 Context。
 *
 * **B2c / P0-C**：普通模式只显示**自然语言结论**（连接失败/网络不可用/设备忙/稍后重试…）。
 * 服务器 `code`、`message`、`req_id`、HTTP 状态不再上屏；它们只由 [devDetailOf] 拼成诊断串，
 * 界面仅在开发者模式（[DeveloperMode.isEnabled]）才附带显示。
 */
object NetText {

    /** 一条待显示的文案：字符串资源 + 格式化参数 */
    data class NetMessage(@StringRes val resId: Int, val args: List<Any> = emptyList())

    /** 失败原因 → 该显示的普通文案（**穷举**，没有"其它"分支） */
    fun messageOf(failure: ApiFailure): NetMessage = when (failure) {
        is ApiFailure.NotConfigured -> NetMessage(R.string.net_not_configured)
        is ApiFailure.Network -> NetMessage(R.string.net_network_unavailable)
        is ApiFailure.Timeout -> NetMessage(R.string.net_timeout)
        // B2c：HTTP 状态码不上屏，统一成"服务器暂时不可用"
        is ApiFailure.Http -> NetMessage(R.string.net_http_error)
        is ApiFailure.Malformed -> NetMessage(R.string.net_data_unreadable)
        is ApiFailure.Business -> businessMessage(failure)
    }

    /**
     * 业务码文案。
     *
     * 口径（B2c 起）：
     *  · **已知码一律用自己的自然语言话术**（账号/设备/组/执行四类全覆盖）；
     *  · **未知码**退回"操作失败，请稍后重试。"，绝不显示服务器原文或裸码；
     *  · 服务器给人看的 `message` 只进 [devDetailOf]，普通模式不再直接采用
     *    （它可能是 `error_text` 一类排障文本，且不可控）。
     */
    fun businessMessage(failure: ApiFailure.Business): NetMessage = when (failure.code) {
        ApiCode.SERVER_ERROR -> NetMessage(R.string.net_server_error)
        ApiCode.MAINTENANCE -> NetMessage(R.string.net_maintenance)
        ApiCode.RATE_LIMITED -> failure.retryAfterSec?.let {
            NetMessage(R.string.net_rate_limited_fmt, listOf(it))
        } ?: NetMessage(R.string.net_rate_limited)
        ApiCode.CLIENT_TOO_OLD -> NetMessage(R.string.net_client_too_old)
        ApiCode.TOKEN_INVALID -> NetMessage(R.string.net_login_expired)
        ApiCode.ACCOUNT_DISABLED -> NetMessage(R.string.net_account_disabled)
        ApiCode.LOCKED -> NetMessage(R.string.net_account_locked)
        ApiCode.EMAIL_NOT_VERIFIED -> NetMessage(R.string.net_email_unverified)
        ApiCode.BAD_PARAM -> NetMessage(R.string.net_bad_param)
        ApiCode.MAIL_FAILED -> NetMessage(R.string.net_mail_failed)
        ApiCode.BAD_CREDENTIALS -> NetMessage(R.string.net_bad_credentials)
        ApiCode.USERNAME_TAKEN -> NetMessage(R.string.net_username_taken)
        ApiCode.EMAIL_TAKEN -> NetMessage(R.string.net_email_taken)
        ApiCode.BAD_AUTH_CODE -> NetMessage(R.string.net_bad_auth_code)
        ApiCode.AUTH_CODE_EXPIRED -> NetMessage(R.string.net_auth_code_expired)
        ApiCode.AUTH_CODE_COOLDOWN -> NetMessage(R.string.net_auth_code_cooldown)
        ApiCode.DEVICE_TAKEN -> NetMessage(R.string.net_device_taken)
        ApiCode.NO_PERMISSION -> NetMessage(R.string.net_no_permission)
        ApiCode.SN_UNKNOWN -> NetMessage(R.string.net_sn_unknown)
        ApiCode.CAPACITY_WRONG -> NetMessage(R.string.net_capacity_wrong)
        ApiCode.SN_NOT_OWNED -> NetMessage(R.string.net_sn_not_owned)
        ApiCode.ALREADY_IN_GROUP -> NetMessage(R.string.net_already_in_group)
        ApiCode.DEVICE_IN_GROUP -> NetMessage(R.string.net_device_in_group)
        ApiCode.REQ_EXPIRED -> NetMessage(R.string.net_req_expired)
        ApiCode.MASK_DENIED -> NetMessage(R.string.net_mask_denied)
        ApiCode.GROUP_GONE -> NetMessage(R.string.net_group_gone)
        ApiCode.GROUP_FULL -> NetMessage(R.string.net_group_full)
        // 被控端回报的 4xxx：与组远控结果共用同一张表
        in 4001..4999 -> NetMessage(FailureCopy.normalRes(failure.code))
        else -> NetMessage(R.string.net_error_generic)
    }

    /**
     * 开发者模式的**原始诊断串**（HTTP 状态 / 业务码 / 语义名 / 服务器 message / `req_id`）。
     *
     * 纯 Kotlin，方便单测；界面只在 [DeveloperMode.isEnabled] 为真时把它附在普通结论后的
     * 方括号里（`reasonWithDetail`）。没有可展示的诊断信息时返回 `null`。
     */
    fun devDetailOf(failure: ApiFailure): String? = when (failure) {
        is ApiFailure.NotConfigured -> null
        is ApiFailure.Network -> "network" + (failure.detail?.let { "($it)" } ?: "")
        is ApiFailure.Timeout -> "timeout" + (failure.detail?.let { "($it)" } ?: "")
        is ApiFailure.Http -> listOfNotNull(
            "HTTP ${failure.status}",
            failure.reqId?.takeIf { it.isNotBlank() }?.let { "req_id=$it" }
        ).joinToString(" · ")
        is ApiFailure.Malformed -> "malformed(${failure.detail})"
        is ApiFailure.Business -> listOfNotNull(
            "code=${failure.code} (${ApiCode.nameOf(failure.code)})",
            failure.message?.takeIf { it.isNotBlank() }?.let { "message=$it" },
            failure.field?.takeIf { it.isNotBlank() }?.let { "field=$it" },
            failure.retryAfterSec?.let { "retry_after=${it}s" },
            failure.reqId?.takeIf { it.isNotBlank() }?.let { "req_id=$it" }
        ).joinToString(" · ")
    }

    /** 直接取普通文案（UI 层用；开发者模式原文见 [reasonWithDetail]） */
    fun reasonOf(context: Context, failure: ApiFailure): String {
        val msg = messageOf(failure)
        return context.getString(msg.resId, *msg.args.toTypedArray())
    }

    /**
     * 普通文案 + 开发者模式诊断原文（方括号）。
     *
     * 普通模式返回值与 [reasonOf] 完全一致；开发者模式才追加 [devDetailOf]，
     * 便于把用户截图上的码/req_id 与服务器日志对上。
     */
    fun reasonWithDetail(context: Context, failure: ApiFailure): String {
        val normal = reasonOf(context, failure)
        if (!DeveloperMode.isEnabled()) return normal
        val detail = devDetailOf(failure)?.takeIf { it.isNotBlank() } ?: return normal
        return "$normal [$detail]"
    }
}
