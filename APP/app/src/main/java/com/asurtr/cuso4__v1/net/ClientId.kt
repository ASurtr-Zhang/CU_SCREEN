package com.asurtr.cuso4__v1.net

import java.util.UUID

/**
 * 本机 `client_id`：**一台手机一个、装上就生成、之后永不变**（卸载重装才换）。
 *
 * 服务器拿它做三件事（`DESIGN_服务器端需求_V1.md` §0.1 / `Cmd.php`）：
 *  1. `client_presence` 的主键 —— "指令该发给哪台手机"就靠它；
 *  2. 限流与登录锁定的维度；
 *  3. `group_join_req` / 指令结果的归属确认。
 *
 * 服务器校验规则（`Verify::clientId`）：**必填**、去首尾空格后长度 1~40、字符集 `[A-Za-z0-9._:-]`。
 * 本地 [isValid] **刻意更严**（只接受 8~40 与 `[A-Za-z0-9_-]`，不接受 `.`/`:`）—— APP 只会写入
 * `UUID.randomUUID()`（36 字符带连字符）⇒ 天然满足两边；更严的本地校验只用来挡住存档损坏。
 *
 * 纯逻辑（uuid 由调用方注入）⇒ JVM 单测可断言"持久化 / 复用 / 非法值重建"。
 */
object ClientId {

    /** 服务器允许的长度区间（含端点） */
    const val MIN_LEN = 8
    const val MAX_LEN = 40

    private val ALLOWED = Regex("^[A-Za-z0-9_-]+$")

    /** 服务器侧 `Verify::clientId` 的同口径校验（本地先挡一道，免得白跑一趟网络） */
    fun isValid(value: String?): Boolean {
        val v = value?.trim().orEmpty()
        if (v.length !in MIN_LEN..MAX_LEN) return false
        return ALLOWED.matches(v)
    }

    /**
     * 取出本机 `client_id`；没有或存档损坏 ⇒ 生成一个新的并回调 [persist] 落盘。
     *
     * @param stored 存档里的值（可能是坏值：被清过、被别的版本写过）
     * @param persist 落盘回调（真实实现写 SharedPreferences）
     * @param generator 生成器（单测注入固定值）
     */
    fun getOrCreate(
        stored: String?,
        persist: (String) -> Unit,
        generator: () -> String = { UUID.randomUUID().toString() }
    ): String {
        val existing = stored?.trim()
        if (isValid(existing)) return existing!!
        val fresh = generator()
        persist(fresh)
        return fresh
    }
}
