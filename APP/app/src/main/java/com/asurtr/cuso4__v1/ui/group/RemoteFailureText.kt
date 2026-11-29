package com.asurtr.cuso4__v1.ui.group

import com.asurtr.cuso4__v1.net.FailureCopy

/**
 * **组远控失败 → 用户话术**（B2b / P0-A ⑤；B2c 起统一到 [FailureCopy]）。
 *
 * 背景（UI_COPY 审计 §2.2 #50/#51）：控制者原来直接显示服务器回的 `error_text`，
 * 而那是被控端拼的排障原文 —— 里面可能是 `exec_transfer_failed`、完整 SN、
 * `BLE 连接失败: GATT_ERROR` 这类只有开发/客服看得懂的东西。规范要求：
 *  · **普通模式**：按错误码给固定结论（映射表见 [FailureCopy]），未知码一律"执行失败，请重试。"；
 *  · **开发者模式**：保留原始 `error_text` + 错误码 + 语义名（便于排障）。
 *
 * 为什么还保留这个门面：组远控的调用点与 B2b 单测都按这个对象取文案；
 * 表本体已统一到 `net.FailureCopy`，`NetText` 的 4xxx 分支也走同一张表，避免两套说法。
 *
 * 纯 Kotlin：单测直接断言"码 → 资源"，不需要 Context。
 */
object RemoteFailureText {

    /** 普通模式：错误码 → 固定结论资源；null/未知码 = 通用失败 */
    fun normalRes(code: Int?): Int = FailureCopy.normalRes(code)

    /** 开发者模式：原始原因 + 错误码 + 语义名（只在 [DeveloperMode.isEnabled] 时由界面调用） */
    fun devDetail(errorCode: Int?, errorText: String?): String =
        FailureCopy.devDetail(errorCode, errorText)

    /** 失败结果行里的设备标识：普通模式不显示完整 SN，开发者模式保留 */
    fun devicePrefix(sn: Long): String = FailureCopy.devicePrefix(sn)
}
