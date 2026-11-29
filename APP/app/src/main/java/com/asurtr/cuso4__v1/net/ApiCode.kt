package com.asurtr.cuso4__v1.net

/**
 * 服务器业务码字典（**与 `DESIGN_账号与组管理_V1.md` §11 的"code 字典"逐条对齐**）。
 *
 * 三条铁律（写死在实现里，别自己发明）：
 *  1. **业务失败也是 HTTP 200** —— 判定只看回包 body 里的 `code`，不看 HTTP 状态；
 *  2. 只有两处 HTTP 状态与业务码有固定映射：[RATE_LIMITED] ⇒ 429（并带 `Retry-After`）、
 *     [SERVER_ERROR] ⇒ 500；其余非 200 一律当传输层故障；
 *  3. [SERVER_ERROR]（`1000`）是服务器实现时**新增**的一档（规范里没有）——
 *     APP 必须把它当"服务器异常，稍后重试"，**绝不能**当协议错误去改代码。
 *
 * 纯 Kotlin（无 Android 依赖）⇒ 可在 JVM 单测里直接断言。
 */
object ApiCode {

    // ── 1xxx 通用 ──
    const val OK = 0

    /** 服务器内部错误（实现新增；HTTP 500） */
    const val SERVER_ERROR = 1000

    /** 客户端版本过低（**不阻断本地功能**，只提示 + 仍携带 req） */
    const val CLIENT_TOO_OLD = 1001
    const val MAINTENANCE = 1002

    /** 限流（HTTP 429，带 `Retry-After`） */
    const val RATE_LIMITED = 1003

    /** 参数不合法（回包里可能带 `field` 指出是哪个字段） */
    const val BAD_PARAM = 1004

    /** 验证码邮件发送失败 */
    const val MAIL_FAILED = 1005

    // ── 2xxx 账号 ──
    const val TOKEN_INVALID = 2001
    const val BAD_CREDENTIALS = 2002
    const val USERNAME_TAKEN = 2003
    const val EMAIL_TAKEN = 2004
    const val BAD_AUTH_CODE = 2005
    const val AUTH_CODE_EXPIRED = 2006
    const val AUTH_CODE_COOLDOWN = 2007
    const val ACCOUNT_DISABLED = 2008

    /** 登录失败次数过多被**临时锁定**：服务器口径 5 次失败锁 600 秒（`Account.php` 的 `failHit(…, 5, 600)`） */
    const val LOCKED = 2009

    /**
     * 邮箱未验证（服务器 `Code.php:71`）。
     *
     * ⚠ 服务器在那段注释里专门警告过："新增协议码的代价是 **APP 若不认识它，用户只会看到『未知错误』**，
     * 打开 `email_verify_required` 之前先确认 APP 已支持"。开关默认关（没有 SMTP），
     * 但支持必须**提前**做掉 —— 这就是这条常量的意义。
     * 它只出现在登录/注册，属于"这次登录被拒"，**不是**会话失效（见 [isSessionInvalid]）。
     */
    const val EMAIL_NOT_VERIFIED = 2010

    // ── 3xxx 设备与组（**名字逐条对齐服务器 `Code.php`**，别按"听起来像"起名） ──
    /** 该 SN 已被别人绑定（服务器 `DEVICE_TAKEN`） */
    const val DEVICE_TAKEN = 3001

    /** 无权操作（服务器 `NO_PERMISSION`）：不是你的设备、你不是控制者等都归这一档 */
    const val NO_PERMISSION = 3002

    /** 服务器不认识这个 SN（服务器 `SN_UNKNOWN`） */
    const val SN_UNKNOWN = 3003

    /** 容量与档位不符（服务器 `CAPACITY_WRONG`） */
    const val CAPACITY_WRONG = 3004

    /** 这个 SN 不属于你（服务器 `SN_NOT_OWNED`） */
    const val SN_NOT_OWNED = 3005

    const val ALREADY_IN_GROUP = 3010

    /** 设备已在别的组里（服务器 `DEVICE_IN_GROUP`） */
    const val DEVICE_IN_GROUP = 3011

    /** 入组请求已过期（服务器 `REQ_EXPIRED`） */
    const val REQ_EXPIRED = 3012

    /**
     * **权限不足**：机主用 `allow_mask` 收窄了这台设备允许的操作（服务器 `MASK_DENIED`）。
     *
     * ⚠ 曾经这里叫 `NO_PERMISSION = 3013` —— 名字来自猜测，而服务器 `3013` 是 `MASK_DENIED`、
     * `NO_PERMISSION` 是 `3002`。名错位会让"机主禁止了这类操作"被讲成"你不是设备主人"。
     */
    const val MASK_DENIED = 3013

    const val GROUP_GONE = 3014

    /** 组满（服务器上限 16 台） */
    const val GROUP_FULL = 3015

    // ── 4xxx 指令执行（**被控端回报**，服务器只转发/记录） ──
    const val EXEC_DEVICE_OFFLINE = 4001
    const val EXEC_DEVICE_BUSY = 4002
    const val EXEC_LOW_BATTERY = 4003
    const val EXEC_ERASE_FAILED = 4004
    const val EXEC_TRANSFER_FAILED = 4005
    const val EXEC_BLOB_CHECKSUM = 4006
    const val EXEC_NO_LOCAL_SPACE = 4007
    const val EXEC_CMD_EXPIRED = 4008
    const val EXEC_AGENT_OFF = 4009
    const val EXEC_BLOB_TOO_BIG = 4010

    /** 业务码的大类（UI 用它决定"归哪一类提示/要不要重试"） */
    enum class Kind {
        /** `0` */
        OK,

        /** 服务器自己出错（`1000`/`1002`）：等一会儿再试，不是 APP 的问题 */
        SERVER_SIDE,

        /** 网络/协议层（`1003` 限流也算：稍后重试即可） */
        RETRY_LATER,

        /** 版本太低（`1001`）：提示但不阻断 */
        CLIENT_TOO_OLD,

        /** 令牌失效（`2001`）：清本地令牌、要求重新登录 */
        AUTH_EXPIRED,

        /** 账号类（其余 2xxx）：把服务器的 message 直接给用户看 */
        ACCOUNT,

        /** 设备与组（3xxx） */
        DEVICE_GROUP,

        /** 指令执行失败（4xxx，被控端回报的原因） */
        EXEC,

        /** 没见过的码：按"服务器返回错误(code)"处理，绝不猜语义 */
        UNKNOWN
    }

    /** 业务码 → 大类 */
    fun kindOf(code: Int): Kind = when {
        code == OK -> Kind.OK
        code == SERVER_ERROR || code == MAINTENANCE -> Kind.SERVER_SIDE
        code == RATE_LIMITED -> Kind.RETRY_LATER
        code == CLIENT_TOO_OLD -> Kind.CLIENT_TOO_OLD
        code == TOKEN_INVALID -> Kind.AUTH_EXPIRED
        code in 2001..2999 -> Kind.ACCOUNT
        code in 3001..3999 -> Kind.DEVICE_GROUP
        code in 4001..4999 -> Kind.EXEC
        code in 1000..1999 -> Kind.SERVER_SIDE
        else -> Kind.UNKNOWN
    }

    /** 是否值得自动重试（限流/维护/服务器内部错误） */
    fun isRetryable(code: Int): Boolean = when (code) {
        RATE_LIMITED, MAINTENANCE, SERVER_ERROR -> true
        else -> false
    }

    /**
     * 语义名（**只用于日志与诊断**，不直接显示给用户；UI 文案一律走 strings.xml）。
     * 未收录的码返回 `code_<n>`，便于排障时一眼看出是"新码"。
     */
    fun nameOf(code: Int): String = when (code) {
        OK -> "ok"
        SERVER_ERROR -> "server_error"
        CLIENT_TOO_OLD -> "client_too_old"
        MAINTENANCE -> "maintenance"
        RATE_LIMITED -> "rate_limited"
        BAD_PARAM -> "bad_param"
        MAIL_FAILED -> "mail_failed"
        TOKEN_INVALID -> "token_invalid"
        BAD_CREDENTIALS -> "bad_credentials"
        USERNAME_TAKEN -> "username_taken"
        EMAIL_TAKEN -> "email_taken"
        BAD_AUTH_CODE -> "bad_auth_code"
        AUTH_CODE_EXPIRED -> "auth_code_expired"
        AUTH_CODE_COOLDOWN -> "auth_code_cooldown"
        ACCOUNT_DISABLED -> "account_disabled"
        LOCKED -> "locked"
        EMAIL_NOT_VERIFIED -> "email_not_verified"
        DEVICE_TAKEN -> "device_taken"
        NO_PERMISSION -> "no_permission"
        SN_UNKNOWN -> "sn_unknown"
        CAPACITY_WRONG -> "capacity_wrong"
        SN_NOT_OWNED -> "sn_not_owned"
        ALREADY_IN_GROUP -> "already_in_group"
        DEVICE_IN_GROUP -> "device_in_group"
        REQ_EXPIRED -> "req_expired"
        MASK_DENIED -> "mask_denied"
        GROUP_GONE -> "group_gone"
        GROUP_FULL -> "group_full"
        EXEC_DEVICE_OFFLINE -> "exec_device_offline"
        EXEC_DEVICE_BUSY -> "exec_device_busy"
        EXEC_LOW_BATTERY -> "exec_low_battery"
        EXEC_ERASE_FAILED -> "exec_erase_failed"
        EXEC_TRANSFER_FAILED -> "exec_transfer_failed"
        EXEC_BLOB_CHECKSUM -> "exec_blob_checksum"
        EXEC_NO_LOCAL_SPACE -> "exec_no_local_space"
        EXEC_CMD_EXPIRED -> "exec_cmd_expired"
        EXEC_AGENT_OFF -> "exec_agent_off"
        EXEC_BLOB_TOO_BIG -> "exec_blob_too_big"
        else -> "code_$code"
    }
}
