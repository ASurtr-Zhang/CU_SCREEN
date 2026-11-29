package com.asurtr.cuso4__v1.net

/**
 * **登录门禁**（V4.11.5）：回答"现在这个人算不算正常登录"。
 *
 * ## 为什么需要它
 *
 * 之前"能不能进个人中心 / 组管理"只看**本地有没有令牌**（`TokenVault.load() != null`）：
 *  · 令牌**过期/被吊销**时页面照样打开，还会把缓存里的资料与设备列表渲染出来；
 *  · 账号被**停用/拉黑**（服务器 `2008`）时也一样 —— 因为那两个页面只认 `2001`。
 * 用户口径："只有正常登录（黑名单等也不算）才能使用个人中心与组管理"
 * ⇒ 判定必须来自**服务器**，而不是本地有没有那串字符。
 *
 * ## 三个状态
 *
 * ```
 * NO_TOKEN    本地没有令牌            ⇒ 直接去登录页
 * UNVERIFIED  有令牌但本次进程还没验过 ⇒ 发一次 GET /auth/profile 验一下
 * VERIFIED    验过了（令牌被服务器接受）⇒ 放行
 * ```
 *
 * ## 校验失败的两种含义（**必须分开**）
 *
 * * `2001 / 2008` ⇒ **清令牌 + 清联网缓存**（`onInvalidate`），回登录页；
 * * 网络不可用 / 服务器异常 ⇒ **不清令牌**、也不放行 —— 如实告诉用户"无法校验登录状态"。
 *   刻意**不**"离线也放行"：那正是本次要修的行为（未校验就能看到账号内容）。
 *
 * ## 谁负责清什么
 *
 * 本类只清**会话与联网缓存**（令牌、资料/设备/组的缓存）—— 本地队列、用户预设、
 * 文本规格一律不动（与 `AccountViewModel.logout()` 同一口径）。
 */
class SessionGuard(
    private val client: ServerClient,
    private val vault: TokenVault,
    /** 清"联网缓存"（资料 / 我的设备 / 组）—— 键在 App 侧，本类不碰 PreferenceHelper（便于单测） */
    private val onInvalidate: () -> Unit = {}
) {

    enum class Verdict {
        /** 校验通过（或本次进程已验证过） */
        VERIFIED,

        /** 没有令牌 / 令牌无效 / 账号被停用 ⇒ 已清会话，调用方应去登录页 */
        NO_SESSION,

        /** 网络或服务器不可用 ⇒ **无法判断**，既不放行也不清会话 */
        OFFLINE
    }

    /** 校验专用的一次调用（抽成字段便于单测注入；默认就是最小的一次带鉴权请求） */
    internal var probe: suspend (ServerClient) -> Unit = { AccountApi.profile(it) }

    /** 本次进程内是否已经验证过令牌（进程重启即失效 ⇒ 下次进页面会重新验一次） */
    @Volatile
    private var verifiedInProcess = false

    /** 本地有没有令牌（**注意：这不等于登录有效**，只用来决定"要不要去验"） */
    fun hasToken(): Boolean = vault.load() != null

    // ⚠ 这里曾经有一个 `isVerified(): Boolean = verifiedInProcess && hasToken()`（"界面用它决定
    //   要不要渲染缓存"）。生产代码零调用：两个页面的放行判据都是 [ensureVerified] 的
    //   [Verdict]（`ProfileActivity` / `DeviceGroupFragment` 各 `when` 一次，穷举三态）。
    //   留着它等于多一条"绕开门禁直接看 verifiedInProcess"的旁路 ⇒ 已删除。

    /** 登录/注册成功、或任何一次带鉴权的成功请求之后调用 */
    fun markVerified() {
        if (hasToken()) verifiedInProcess = true
    }

    /**
     * 确保"正常登录"。**幂等**：本次进程已验证过就直接返回 [Verdict.VERIFIED]（不再发请求）。
     *
     * 调用点只该是"要进入登录后才能用的页面"那一刻（个人中心、组管理），
     * 不要塞进每个请求（那是 `ServerClient` 与各 VM 失败分支的事）。
     */
    suspend fun ensureVerified(): Verdict {
        if (!hasToken()) {
            verifiedInProcess = false
            return Verdict.NO_SESSION
        }
        if (verifiedInProcess) return Verdict.VERIFIED

        return try {
            probe(client)
            verifiedInProcess = true
            Verdict.VERIFIED
        } catch (e: ApiException) {
            if (e.failure.isSessionInvalid()) {
                onSessionInvalid()
                Verdict.NO_SESSION
            } else {
                // 网络/超时/服务器异常：**说不清**就不是"已登录"，但也不该清掉用户的令牌
                Verdict.OFFLINE
            }
        } catch (e: Throwable) {
            Verdict.OFFLINE
        }
    }

    /**
     * 会话失效（任何地方拿到 `2001/2008` 都调它）：清令牌 + 清联网缓存。
     *
     * 幂等，可重复调用（多个请求可能同时回 2001）。
     */
    fun onSessionInvalid() {
        verifiedInProcess = false
        vault.clear()
        onInvalidate()
    }
}
