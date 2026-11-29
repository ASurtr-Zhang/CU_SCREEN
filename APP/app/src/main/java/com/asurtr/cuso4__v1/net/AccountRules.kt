package com.asurtr.cuso4__v1.net

/**
 * 注册/登录表单的**本地校验规则**（唯一出处：服务器 `Verify.php`）。
 *
 * 为什么要在本地再写一遍：服务器当然会校验，但"填错格式还发一次网络、等 3 秒再报错"
 * 是纯浪费；而且注册页的五条规则要能**就地比对**（密码两次不一致 ⇒ 连请求都不发）。
 *
 * ⚠ 规则必须与服务器**逐字一致**（正则逐字抄的），否则会出现"本地放行、服务器拒绝"。
 * 纯 Kotlin ⇒ JVM 单测直接穷举。
 */
object AccountRules {

    /** 用户名长度（字符）——**唯一来源**：校验文案、正则、界面提示都读它 */
    const val USERNAME_MIN = 3
    const val USERNAME_MAX = 20

    /** 验证码位数——同上，单一来源 */
    const val CODE_LENGTH = 6

    /** 用户名：3~20 位，字母/数字/下划线/汉字（服务器 `Verify::username`） */
    private val USERNAME = Regex("^[A-Za-z0-9_\\u4e00-\\u9fa5]{$USERNAME_MIN,$USERNAME_MAX}$")

    /** 邮箱：`Verify::email`（长度 ≤254 另判） */
    private val EMAIL = Regex("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$")

    /** 验证码：6 位数字（服务器 `Verify::code`） */
    private val CODE = Regex("^[0-9]{$CODE_LENGTH}$")

    const val PASSWORD_MIN = 8
    const val PASSWORD_MAX = 64
    const val NICKNAME_MAX = 20
    const val EMAIL_MAX = 254

    /** 验证码用途（服务器 `Verify::purpose`：1 注册 2 改密码 3 改邮箱 4 找回） */
    object Purpose {
        const val REGISTER = 1
        const val CHANGE_PASSWORD = 2
        const val CHANGE_EMAIL = 3
        const val RESET_PASSWORD = 4
    }

    fun usernameError(raw: String): String? {
        val v = raw.trim()
        return when {
            v.isEmpty() -> "empty"
            !USERNAME.matches(v) -> "format"
            else -> null
        }
    }

    /** 密码：8~64 位且**至少含一个字母与一个数字**（服务器两侧都判） */
    fun passwordError(raw: String): String? {
        val v = raw
        return when {
            v.length < PASSWORD_MIN -> "short"
            v.length > PASSWORD_MAX -> "long"
            !v.any { it in 'A'..'Z' || it in 'a'..'z' } -> "no_letter"
            !v.any { it in '0'..'9' } -> "no_digit"
            else -> null
        }
    }

    fun emailError(raw: String): String? {
        val v = raw.trim()
        return when {
            v.isEmpty() -> "empty"
            v.length > EMAIL_MAX -> "long"
            !EMAIL.matches(v) -> "format"
            else -> null
        }
    }

    fun codeError(raw: String): String? {
        val v = raw.trim()
        return when {
            v.isEmpty() -> "empty"
            !CODE.matches(v) -> "format"
            else -> null
        }
    }

    fun nicknameError(raw: String): String? {
        // 昵称可空（空 ⇒ 界面显示用户名兜底，与服务器一致）
        val v = raw.trim()
        return if (v.length > NICKNAME_MAX) "long" else null
    }

    /** 两次密码是否一致（不一致**不发请求**） */
    fun passwordConfirmMismatch(password: String, confirm: String): Boolean = password != confirm

    /**
     * 登录标识：用户名或邮箱同框（服务器看有没有 `@`）。
     * 这里只判空 —— 具体是用户名还是邮箱交给服务器，避免"猜"。
     */
    fun loginIdError(raw: String): String? = if (raw.trim().isEmpty()) "empty" else null
}
