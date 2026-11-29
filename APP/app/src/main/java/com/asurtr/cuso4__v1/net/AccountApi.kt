package com.asurtr.cuso4__v1.net

import org.json.JSONObject

/**
 * 账号接口的薄壳（`DESIGN_账号与组管理_V1.md` §11 表 1~8）。
 *
 * 字段名**逐个对齐服务器实现**（`routes/app-p2.php` + `Account.php` + `Profile.php`）：
 *  · `/auth/email_code`  `{email, purpose:int}` ⇒ `{cooldown_sec}`
 *  · `/auth/register`    `{username, password, email, code, client_id}` ⇒ `{token, expires_in, profile}`
 *  · `/auth/login`       `{id, password, client_id}` ⇒ `{token, expires_in, profile}`
 *  · `/auth/password`    `{mode:"change"|"reset", new_password, code, email?}`（change 需登录）
 *  · `/auth/email`       `{new_email, code}`（需登录）
 *  · `/auth/profile`     GET ⇒ `{profile}` / POST `{nickname}`
 *
 * `profile` 的形状是固定的四项：`username / nickname / email_masked / created_at`
 * —— 注意邮箱回的是**打码**的（`a***@example.com`），服务器从不回完整邮箱。
 */
object AccountApi {

    /** 服务器 `Profile::of` 的四个字段 */
    data class Profile(
        val username: String,
        val nickname: String,
        val emailMasked: String,
        val createdAtSec: Long
    ) {
        /** 显示名：昵称为空时用用户名兜底（服务器刻意回空串，让 APP 决定） */
        val displayName: String get() = nickname.ifBlank { username }

        companion object {
            fun parse(json: JSONObject?): Profile? {
                if (json == null) return null
                val username = json.optString("username")
                if (username.isEmpty()) return null
                return Profile(
                    username = username,
                    nickname = json.optString("nickname"),
                    emailMasked = json.optString("email_masked"),
                    createdAtSec = json.optLong("created_at", 0L)
                )
            }
        }
    }

    /** 注册/登录成功后服务器给的会话 */
    data class AuthSession(val token: String, val expiresInSec: Long, val profile: Profile?)

    /** 发验证码，返回冷却秒数（服务器固定 60s；用于按钮倒计时） */
    suspend fun emailCode(client: ServerClient, email: String, purpose: Int): Int {
        val json = client.postJson(
            path = "auth/email_code",
            body = JSONObject().put("email", email.trim()).put("purpose", purpose),
            auth = false
        )
        return json.optInt("cooldown_sec", 60)
    }

    suspend fun register(
        client: ServerClient,
        username: String,
        password: String,
        email: String,
        code: String,
        clientId: String
    ): AuthSession = sessionOf(
        client.postJson(
            path = "auth/register",
            body = JSONObject()
                .put("username", username.trim())
                .put("password", password)
                .put("email", email.trim())
                .put("code", code.trim())
                .put("client_id", clientId),
            auth = false
        )
    )

    suspend fun login(client: ServerClient, id: String, password: String, clientId: String): AuthSession =
        sessionOf(
            client.postJson(
                path = "auth/login",
                body = JSONObject()
                    .put("id", id.trim())
                    .put("password", password)
                    .put("client_id", clientId),
                auth = false
            )
        )

    /** 退出登录（只作废当前令牌，其它手机不受影响） */
    suspend fun logout(client: ServerClient) {
        client.postJson("auth/logout", JSONObject())
    }

    /**
     * 改密码 / 找回密码（同一个入口）。
     *
     * @param mode `"change"`（需登录，验证码发到当前邮箱）或 `"reset"`（未登录，需 `email`）
     */
    suspend fun changePassword(
        client: ServerClient,
        mode: String,
        newPassword: String,
        code: String,
        email: String? = null,
        loggedIn: Boolean = true
    ) {
        val body = JSONObject()
            .put("mode", mode)
            .put("new_password", newPassword)
            .put("code", code.trim())
        if (!email.isNullOrBlank()) body.put("email", email.trim())
        client.postJson("auth/password", body, auth = loggedIn)
    }

    /** 改邮箱（验证码发到**新**邮箱） */
    suspend fun changeEmail(client: ServerClient, newEmail: String, code: String) {
        client.postJson(
            "auth/email",
            JSONObject().put("new_email", newEmail.trim()).put("code", code.trim())
        )
    }

    suspend fun profile(client: ServerClient): Profile? =
        Profile.parse(client.getJson("auth/profile").optJSONObject("profile"))

    /** 改昵称（空串 = 清掉昵称，界面显示用户名） */
    suspend fun setNickname(client: ServerClient, nickname: String) {
        client.postJson("auth/profile", JSONObject().put("nickname", nickname.trim()))
    }

    /** 改昵称后服务器只回 `{code}`，本地把新昵称合进缓存（免得再跑一次 GET） */
    fun withNickname(profile: Profile?, nickname: String): Profile? =
        profile?.copy(nickname = nickname.trim())

    private fun sessionOf(json: JSONObject): AuthSession = AuthSession(
        token = json.optString("token"),
        expiresInSec = json.optLong("expires_in", 0L),
        profile = Profile.parse(json.optJSONObject("profile"))
    )
}
