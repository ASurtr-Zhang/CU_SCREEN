package com.asurtr.cuso4__v1.util

import com.asurtr.cuso4__v1.net.ApiCode
import com.asurtr.cuso4__v1.net.ApiException
import com.asurtr.cuso4__v1.net.ApiFailure
import com.asurtr.cuso4__v1.net.ServerClient
import org.json.JSONObject

/**
 * 联网保修数据库校验（第 ④ 项校验）。
 *
 * **服务器已实现**（2026-10-03 上线并实测）：
 * `POST /api/app/v1/warranty` · `{cmd:"verify", sn, flash_total}` ⇒ 顶层 `{code, match, reason}`。
 *
 * ## 为什么走 [ServerClient] 而不是自己开 HTTP
 *
 * 这个接口**要求登录**（服务器 `routes/app-p2.php:172` 先 `Guard::auth()`，不带令牌回 `2001`）——
 * 理由也写在服务器那边："'我的设备'的查询，匿名可用等于对外开一个 SN 查询器"。
 * 而令牌由 [ServerClient] 统一注入 ⇒ 这里**只发相对路径**，不持有基址、不自己拼头。
 * 曾经的写法是裸 `HttpURLConnection` + 一个留空的 `BASE_URL` 常量：既不带令牌（必然 2001），
 * 又让基址在两处各有一份。现在基址只有 [ServerClient.BASE_URL] 一处。
 *
 * ## 五档判定（服务器给结论，APP 只显示）
 *
 * ① 格式不对 ⇒ "序列号格式不对"；② 查不到 ⇒ "该序列号未登记"；
 * ③ 容量不符 ⇒ "容量与出厂记录不符"；④ 已作废 ⇒ "该序列号已作废"；⑤ 相符 ⇒ `match=true`。
 * ⚠ 服务器**没有能力**判定"假货"，`reason` 也刻意不出现那类字眼 —— 界面照抄即可，不要自己加戏。
 *
 * 限流：IP 维度 + SN 桶；超限回 `1003`（带 `retry_after_sec`）⇒ 这里如实说"查询过于频繁"。
 * 任何失败都**不影响任何功能**：它只是四重校验里的第四项，前两项本地校验才是硬判据。
 */
object WarrantyApi {

    /** 接口路径（相对 [ServerClient.BASE_URL]；基址只有那一处） */
    private const val PATH = "warranty"

    /** 校验结论 */
    sealed class Result {
        /** 服务器没接入（基址留空）：不发请求、不弹提示，界面显示"未校验" */
        object Skipped : Result()

        /** 服务器已接入且给出了结论；[matched] = SN 与存储是否匹配 */
        data class Success(val matched: Boolean, val reason: String? = null) : Result()

        /** 问不到结论（网络/限流/协议错）：[reason] 是人话，界面显示"联网失败: …" */
        data class Failed(val reason: String) : Result()
    }

    /**
     * 查询 "SN + 存储大小" 是否与出厂记录相符。
     *
     * @param sn 设备上报的 SN（0 表示未烧录/非法，仍然照发，由服务器判定格式）
     * @param flashTotal 设备上报的外置 Flash 总容量（实测值，字节）
     */
    suspend fun verify(client: ServerClient, sn: Long, flashTotal: Long): Result {
        // 服务器未接入：连请求都不构造（「没服务器」≠「用户网络故障」）。
        // 判据用**这个客户端自己的基址**，不读那个写死的常量 —— 否则这个分支永远不会走。
        if (client.baseUrl.isBlank()) return Result.Skipped
        return try {
            val json = client.postJson(
                PATH,
                JSONObject().put("cmd", "verify").put("sn", sn).put("flash_total", flashTotal)
            )
            Result.Success(
                matched = json.optBoolean("match", false),
                reason = json.optString("reason").takeIf { it.isNotEmpty() }
            )
        } catch (e: ApiException) {
            Result.Failed(failureText(e.failure))
        } catch (e: Exception) {
            // 这项校验永远不能把功能带崩：任何异常都降级成"问不到结论"
            Result.Failed(e.message ?: "校验请求异常")
        }
    }

    /**
     * 失败原因 → 人话。
     *
     * 为什么不用 `NetText`：那个要 `Context`，而这里是纯 `util`（不可测的依赖不引进来）。
     * 文案只覆盖"用户能看懂且能行动"的几档，其余用服务器给的原话。
     */
    private fun failureText(f: ApiFailure): String = when {
        f is ApiFailure.Business && f.code == ApiCode.RATE_LIMITED -> "查询过于频繁，请稍后再试"
        f is ApiFailure.Business && f.code == ApiCode.TOKEN_INVALID -> "登录已过期，请重新登录后再校验"
        f is ApiFailure.Business && !f.message.isNullOrBlank() -> f.message
        f is ApiFailure.Network -> "网络不可用"
        f is ApiFailure.Timeout -> "网络超时"
        f is ApiFailure.NotConfigured -> "服务器未接入"
        f is ApiFailure.Http -> "服务器错误: HTTP ${f.status}"
        else -> "校验请求异常"
    }
}
