package com.asurtr.cuso4__v1.net

import org.json.JSONObject

/**
 * 回包信封的**唯一判定处**（`DESIGN_服务器端需求_V1.md` §0.1）。
 *
 * 实现口径（服务器代码即真相）：
 *  · 业务失败也是 **HTTP 200**：判定只看 body 里的 `code`；
 *  · 仅两处 HTTP 状态与业务码有映射：[ApiCode.RATE_LIMITED] ⇒ 429（`Retry-After`）、
 *    [ApiCode.SERVER_ERROR] ⇒ 500；
 *  · 其余非 2xx（含 404/502 等反代错误）一律 [ApiFailure.Http]，当传输层问题；
 *  · body 不是 JSON 或缺 `code` ⇒ [ApiFailure.Malformed]（服务器挂了或中间有东西）。
 *
 * 纯逻辑（只依赖 org.json）⇒ JVM 单测里直接喂字符串断言。
 */
object ApiEnvelope {

    /**
     * @param status HTTP 状态码
     * @param body 响应体原文（可为空）
     * @param retryAfterSec `Retry-After` 头（秒；没有则 null）
     * @param requestId 响应头 `X-Request-Id`（可选；失败时写进 [ApiFailure] 供日志对账）
     * @param acceptCodes 视为"调用成功"的业务码。默认只有 `0`；
     *        握手要额外接受 `1001`（版本过低时服务器**仍然下发 req**，不能当失败丢掉 body）。
     * @return 解析后的 JSON（含 `code` 字段本身）
     * @throws ApiException 只要 `code` 不在 [acceptCodes] 里就抛，调用方取 [ApiException.failure] 分派
     */
    fun decide(
        status: Int,
        body: String?,
        retryAfterSec: Int? = null,
        acceptCodes: Set<Int> = setOf(ApiCode.OK),
        requestId: String? = null
    ): JSONObject {
        // ① 限流：HTTP 429 ⇒ 业务码 1003（这一条不解析 body，`req_id` 取响应头）
        if (status == 429 && ApiCode.RATE_LIMITED !in acceptCodes) {
            throw ApiException(
                ApiFailure.Business(ApiCode.RATE_LIMITED, retryAfterSec = retryAfterSec, reqId = requestId)
            )
        }
        // ② 服务器内部错误：HTTP 500 ⇒ 业务码 1000
        if (status == 500 && ApiCode.SERVER_ERROR !in acceptCodes) {
            throw ApiException(ApiFailure.Business(ApiCode.SERVER_ERROR, reqId = requestId))
        }
        // ③ 其它非 2xx：传输层故障（不是业务码，别去猜）——头里若有 req_id 也带上，便于对账
        if (status !in 200..299) {
            throw ApiException(ApiFailure.Http(status, reqId = requestId))
        }
        // ④ 2xx：解析 body，只认 code
        val text = body?.trim().orEmpty()
        if (text.isEmpty()) throw ApiException(ApiFailure.Malformed("empty body"))
        val json = try {
            JSONObject(text)
        } catch (e: Exception) {
            throw ApiException(ApiFailure.Malformed("not json: ${e.message}"))
        }
        if (!json.has("code")) throw ApiException(ApiFailure.Malformed("no code field"))
        val code = json.optInt("code", -1)
        // `req_id` **只从失败体里读**（业务失败走这一条）；429/500/非 2xx 那三条不解析 body，
        // 用的是响应头 `X-Request-Id`。两条路各取一处、**不交叉兜底** —— 同值的东西留两份来源，
        // 将来只改一处就会得到"有时有、有时没有"的日志。只进日志，不给用户看。
        val reqId = json.optString("req_id").takeIf { it.isNotBlank() }
        if (code in acceptCodes) return json
        throw ApiException(
            ApiFailure.Business(
                code = code,
                message = json.optString("message").takeIf { it.isNotEmpty() },
                field = json.optString("field").takeIf { it.isNotEmpty() },
                retryAfterSec = retryAfterSec
                    ?: json.optInt("retry_after_sec", 0).takeIf { it > 0 },
                reqId = reqId
            )
        )
    }
}
