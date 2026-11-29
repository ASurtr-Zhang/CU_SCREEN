package com.asurtr.cuso4__v1.glasses

import android.app.Activity
import android.content.Context
import android.content.Intent
import com.rokid.cxr.session.AuthResult
import com.rokid.cxr.session.CxrSessionManager
import com.rokid.cxr.session.GlassPermission
import com.rokid.cxr.session.RokidAppStatus
import com.rokid.cxr.session.SessionErrorCode

/** 预检结论（还没 create/connect 之前的三条硬门）。 */
sealed interface GlassesPreflight {
    data object Ready : GlassesPreflight
    data object NotInstalled : GlassesPreflight
    data object VersionTooLow : GlassesPreflight
    data class Error(val cause: Throwable) : GlassesPreflight
}

/** 授权结果：**不携带 token**（token 只留在 [GlassesAuthPort] 私有字段里）。 */
sealed interface GlassesAuthOutcome {
    data object Success : GlassesAuthOutcome
    data class Failed(
        val code: SessionErrorCode?,
        val canceled: Boolean,
    ) : GlassesAuthOutcome
}

/**
 * 授权回调去重（V2 §4.5 / `GlassesAuthDedupTest`）。
 *
 * `requestAuthorization` 有两条回传路径（lambda + `onActivityResult`），两路都可能触发；
 * 每次 `request` 生成新 seq，只有**当前 seq 的第一次**结果被接受，之后同 seq 一律丢弃。
 * 纯 Kotlin，可直接单测。
 */
class GlassesAuthDedup {

    private var seq = 0L
    private var pending = 0L
    private var inFlight = false

    @Synchronized
    fun begin(): Long {
        seq += 1
        pending = seq
        inFlight = true
        return pending
    }

    @Synchronized
    fun pendingSeq(): Long = pending

    @Synchronized
    fun isAwaitingResult(): Boolean = inFlight

    /** @return true = 本次结果有效（并结束本次请求）；false = 重复/过期结果 */
    @Synchronized
    fun accept(candidate: Long): Boolean {
        if (!inFlight || candidate != pending) return false
        inFlight = false
        return true
    }

    @Synchronized
    fun cancel() {
        inFlight = false
    }
}

/**
 * `CxrSessionManager` 的懒初始化 + 环境检查 + 授权 + **token 只读私有**（V2 §2.2 C2）。
 *
 * 安全边界（V2 §9.3）：
 *  · token 只在本类 `tokenValue` 内存字段；**没有** `fun token()` 公开 getter；
 *  · 不写 SharedPreferences / 文件 / DB / Intent / Bundle / 日志；
 *  · 不打印 `AuthResult.message` / `AuthResult.toString()`；
 *  · `tokenOrNull()` 仅包内可见，供控制器 `connect()` 使用。
 */
class GlassesAuthPort internal constructor(
    private val context: Context,
    private val diag: GlassesDiag,
    private val managerFactory: (Context) -> CxrSessionManager = { CxrSessionManager.getInstance(it) },
) {

    private val dedup = GlassesAuthDedup()

    @Volatile
    private var managerRef: CxrSessionManager? = null

    @Volatile
    private var tokenValue: String? = null

    private var callback: ((GlassesAuthOutcome) -> Unit)? = null

    /** 懒初始化：**构造/装配阶段绝不碰 SDK**（不影响无眼镜用户启动）。 */
    @Synchronized
    fun manager(): CxrSessionManager =
        managerRef ?: managerFactory(context).also { managerRef = it }

    @Synchronized
    fun currentManagerOrNull(): CxrSessionManager? = managerRef

    /** 三态预检：AI App 未安装 / 版本过低 / 可用。所有 SDK 异常都收敛成 [GlassesPreflight.Error]。 */
    fun preflight(): GlassesPreflight = try {
        val m = manager()
        if (!m.isRokidAppInstalled(context)) {
            GlassesPreflight.NotInstalled
        } else {
            when (val status = m.checkRokidAppCompatibility(context)) {
                is RokidAppStatus.Compatible -> GlassesPreflight.Ready
                is RokidAppStatus.NotInstalled -> GlassesPreflight.NotInstalled
                is RokidAppStatus.VersionTooLow -> GlassesPreflight.VersionTooLow
            }
        }
    } catch (t: Throwable) {
        diag.log("AUTH", "preflight failed: ${t.javaClass.simpleName}")
        GlassesPreflight.Error(t)
    }

    /**
     * 发起授权（只传 `CAMERA + MEDIA`，P0 **不申请麦克风**）。
     *
     * @return true = 请求已发出；false = 已有请求在飞 / SDK 抛异常
     */
    fun request(
        activity: Activity,
        permissions: List<GlassPermission>,
        onOutcome: (GlassesAuthOutcome) -> Unit,
    ): Boolean {
        if (dedup.isAwaitingResult()) {
            diag.log("AUTH", "request ignored: another request is in flight")
            return false
        }
        val seq = dedup.begin()
        callback = onOutcome
        diag.log("AUTH", "requestAuthorization seq=$seq perms=${permissions.joinToString(",")}")
        return try {
            manager().requestAuthorization(activity, permissions) { result ->
                val outcome = acceptAndStore(seq, result, source = "lambda") ?: return@requestAuthorization
                val cb = callback
                callback = null
                cb?.invoke(outcome)
            }
            true
        } catch (t: Throwable) {
            // 不打印异常 message（可能包含 AI App 返回的敏感串）
            dedup.cancel()
            callback = null
            diag.log("AUTH", "requestAuthorization failed: ${t.javaClass.simpleName}")
            onOutcome(GlassesAuthOutcome.Failed(code = null, canceled = false))
            false
        }
    }

    /**
     * `MainActivity.onActivityResult` 路径：解析结果并结束本次请求。
     *
     * @return null = 当前没有等待中的授权（或该结果已被 lambda 先消费）
     */
    fun parse(resultCode: Int, data: Intent?): GlassesAuthOutcome? {
        if (!dedup.isAwaitingResult()) return null
        val seq = dedup.pendingSeq()
        val result = try {
            manager().parseAuthorizationResult(resultCode, data)
        } catch (t: Throwable) {
            diag.log("AUTH", "parseAuthorizationResult failed: ${t.javaClass.simpleName}")
            dedup.cancel()
            callback = null
            return GlassesAuthOutcome.Failed(code = null, canceled = true)
        }
        val outcome = acceptAndStore(seq, result, source = "activityResult") ?: return null
        callback = null
        return outcome
    }

    fun isAwaitingResult(): Boolean = dedup.isAwaitingResult()

    /** 控制器内部使用；**禁止**把返回值交给日志/渲染/持久化。 */
    internal fun tokenOrNull(): String? = tokenValue

    internal fun hasToken(): Boolean = !tokenValue.isNullOrBlank()

    internal fun clearToken(reason: String) {
        if (tokenValue != null) diag.log("AUTH", "token cleared: $reason")
        tokenValue = null
    }

    /** 单测专用：注入假 token，验证它不会出现在任何出口。 */
    internal fun seedTokenForTest(value: String?) {
        tokenValue = value
    }

    /** 单测专用：直接验证双回调去重。 */
    internal fun setAwaitingForTest(): Long = dedup.begin()

    /**
     * 消费一次 SDK 授权结果：双回调去重 → 成功存 token / 失败按策略清 token。
     *
     * **不记录 token、不记录 message**。
     */
    private fun acceptAndStore(seq: Long, result: AuthResult, source: String): GlassesAuthOutcome? {
        if (!dedup.accept(seq)) {
            diag.log("AUTH", "duplicate $source result ignored (seq=$seq)")
            return null
        }
        val token = result.token
        val outcome = if (result.isSuccess && !token.isNullOrBlank()) {
            tokenValue = token
            diag.log("AUTH", "authorization success (token len=${token.length})")
            GlassesAuthOutcome.Success
        } else {
            val code = result.errorCode
            val canceled = code == SessionErrorCode.OPERATION_CANCELLED || code == null
            if (!GlassesTokenPolicy.keepOnError(code)) tokenValue = null
            diag.log(
                "AUTH",
                "authorization failed code=${code?.name ?: "null"} canceled=$canceled"
            )
            GlassesAuthOutcome.Failed(code = code, canceled = canceled)
        }
        return outcome
    }
}
