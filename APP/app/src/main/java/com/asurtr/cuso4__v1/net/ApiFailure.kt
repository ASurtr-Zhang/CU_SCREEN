package com.asurtr.cuso4__v1.net

/**
 * 一次联网调用的**失败原因**（成功时不出现）。
 *
 * 为什么要把失败分成这么多档：用户看到的文案必须严格区分
 * "服务器未接入 / 网络不可用 / 服务器返回错误(code) / 登录已过期 / 对方手机离线 / 设备未连接"
 * （`DESIGN_账号与组管理_V1.md` §12），糊成一句"请求失败"就没法排障也没法给用户正确指引。
 *
 * 纯 Kotlin ⇒ JVM 单测可直接构造与断言。
 */
sealed class ApiFailure {

    /** 服务器未接入（基址留空）：**不是**用户网络故障，UI 显示"未接入"，且一个请求都不发 */
    object NotConfigured : ApiFailure()

    /** 连不上（DNS/无网/被墙）：与"未接入"严格分开 */
    data class Network(val detail: String? = null) : ApiFailure()

    /** 连上了但超时 */
    data class Timeout(val detail: String? = null) : ApiFailure()

    /** 传输层 HTTP 状态异常（非 200；429/500 会被翻译成 [Business]） */
    data class Http(val status: Int, val reqId: String? = null) : ApiFailure()

    /**
     * 服务器正常应答、但业务 `code != 0`。
     *
     * @param code 业务码（见 [ApiCode]）
     * @param message 服务器给的人话（可能为空；UI 优先用自己的文案）
     * @param field 参数不合法时指出字段名（`1004`）
     * @param retryAfterSec 限流时服务器给的等待秒数（来自 `Retry-After` 或 body）
     */
    data class Business(
        val code: Int,
        val message: String? = null,
        val field: String? = null,
        val retryAfterSec: Int? = null,
        /**
         * 服务器给的 `req_id`（响应头 `X-Request-Id` 或失败体同名字段）。
         *
         * **只用于日志与错误上报**（客服拿用户截图上的 id 去服务器日志里对同一行），
         * 不要显示给用户：那是一串内部 id，对用户没有意义。
         */
        val reqId: String? = null
    ) : ApiFailure()

    /** 回包不是预期的 JSON（服务器挂了/MITM/版本不匹配） */
    data class Malformed(val detail: String) : ApiFailure()

    // ⚠ 这里刻意**没有** `kind` / `retryable` 两个派生属性（已删除）：
    //   生产代码里零读取 —— 文案分派走 `NetText.messageOf/reasonOf`，而"要不要重试"的
    //   唯一生产判据是 `ApiCode.isRetryable`（`CuRelay.isEndOfStream` 在用）。
    //   留两个没人读的派生属性只会多一份"语义映射"的维护面。

    /** 日志/诊断用的一行描述（**不是**给用户看的文案） */
    fun describe(): String = when (this) {
        is NotConfigured -> "not_configured"
        is Network -> "network" + (detail?.let { "($it)" } ?: "")
        is Timeout -> "timeout" + (detail?.let { "($it)" } ?: "")
        is Http -> "http_$status"
        is Business -> "code_$code(${ApiCode.nameOf(code)})" +
            (field?.let { " field=$it" } ?: "") +
            (retryAfterSec?.let { " retry_after=${it}s" } ?: "")
        is Malformed -> "malformed($detail)"
    }
}

/** [ApiFailure] 的异常外壳：`ServerClient` 内部统一抛它，调用方 `catch` 后取 [failure] 分派文案 */
class ApiException(val failure: ApiFailure) : Exception(failure.describe())

/**
 * **会话失效**（= 必须清令牌并回登录页）—— 唯一判定处。
 *
 * 两个码都算：
 *  · `2001 TOKEN_INVALID` —— 令牌不存在/过期/被吊销；
 *  · `2008 ACCOUNT_DISABLED` —— 令牌本身有效，但账号已被停用（控制台"禁用/黑名单"）。
 *    服务器 `Guard::auth()` 每条请求都会查 `account.disabled_at` ⇒ 停用**立刻生效**。
 *
 * ⚠ 别在这两处各写一份 `code == 2001`：个人中心与组管理曾经各写一份，于是 2008
 *   两边都不认 —— 被停用的账号拿着旧令牌照样进得去、还看得到缓存。
 */
fun ApiFailure.isSessionInvalid(): Boolean =
    this is ApiFailure.Business &&
        (code == ApiCode.TOKEN_INVALID || code == ApiCode.ACCOUNT_DISABLED)

/**
 * 一次**挂起**调用的结果。用 [ApiFailure] 而不是裸异常，是为了让 UI 层能穷举所有失败档位。
 *
 * ⚠ 这里曾经还有一份 `inline fun apiCall(block: () -> T): ApiResult<T>`（**非** suspend），
 *   它全仓零引用（`AccountViewModel` 的注释明说"不能用它，套在挂起调用外面会丢掉挂起语义"）
 *   ⇒ 已删除，位置换成下面这一个**唯一的**挂起版实现。
 */
sealed class ApiResult<out T> {
    data class Ok<T>(val value: T) : ApiResult<T>()
    data class Err(val failure: ApiFailure) : ApiResult<Nothing>()

    fun getOrNull(): T? = (this as? Ok)?.value
}

/**
 * 调一次可能抛 [ApiException] 的挂起函数，折成"值 or 失败原因"。
 *
 * **唯一的实现处**：`AccountViewModel` 与 `GroupViewModel` 曾经各自私有 `Result` + `call(...)`
 * 各写一份 8 行的等价物（同一件事两份实现，改一处就会两家口径不一致）⇒ 统一到这里。
 *
 * 分档口径：`ApiException` ⇒ 原样取它的 [ApiFailure]（"服务器说了什么"），
 * 其它异常一律当 [ApiFailure.Malformed]（"回包/实现不对"），**绝不静默吞掉**。
 */
suspend fun <T> apiCallSuspend(block: suspend () -> T): ApiResult<T> = try {
    ApiResult.Ok(block())
} catch (e: ApiException) {
    ApiResult.Err(e.failure)
} catch (e: Exception) {
    ApiResult.Err(ApiFailure.Malformed(e.message ?: e.javaClass.simpleName))
}
