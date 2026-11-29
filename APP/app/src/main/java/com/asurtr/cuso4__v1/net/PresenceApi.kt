package com.asurtr.cuso4__v1.net

import org.json.JSONObject

/**
 * 被控端在线状态（`client_presence`）：服务器靠它决定"指令该发给谁"。
 *
 * 服务器实现（`Presence.php` + `Cmd.php`）：
 *  · `POST /agent/presence`
 *    `{client_id, app_ver, channel, agent_enabled, held_sn?, held_user_bytes?, fw_ver?, device_state?}`
 *    ⇒ **只回 `{code, next_in_sec}`**（服务器 `Presence.php:98`；`ttl_sec` 是 `/handshake` 的字段，
 *    两个接口别混。本 APP 读的也是 `next_in_sec`）
 *  · **心跳 20~30 秒**（我们用 25s）；`last_seen` 超过 **45 秒**判离线；`next_in_sec` 25s
 *  · **`channel` 必须是 1 或 2**（1 长连接 / 2 轮询 / 3 仅握手）——
 *    服务器只给 `channel IN (1,2)` 的手机派发指令 ⇒ 我们固定上报 **2（轮询）**，因为 `/rt` 未实现
 *  · **`held_sn` 是硬前提**：没上报（或没连设备）⇒ 指令一律 `state=6`，界面显示"离线"
 *  · `agent_enabled`（"允许被远程控制"开关）由 `/group/join` 与本地开关决定，关闭时服务器回 `4009`
 *
 * 这个类只负责"发一次心跳"，**定时循环在 [CmdChannel] 里**（它同时管轮询间隔）。
 */
object PresenceApi {

    /**
     * 我们上报的通道类型：`2` = **轮询**。
     *
     * 服务器接受的取值（`Presence.php` 的口径，**这些是服务器的枚举值，不是我们的常量**）：
     * ```
     * channel = 1  长连接（/rt，未实现）
     * channel = 2  轮询      ← 本 APP 固定用它
     * channel = 3  仅握手（服务器不给它派发指令）
     * ```
     * 只有 `channel IN (1,2)` 的手机拿得到指令 ⇒ 3 对我们没有意义，1 对应的 `/rt` 没实现。
     * 这三个值**只以注释形式保留**：原先写成 `CHANNEL_LONG_POLL` / `CHANNEL_HANDSHAKE_ONLY`
     * 常量，但全仓零引用（只有 `CHANNEL_POLLING` 真的被 [beat] 用），
     * 留着两个没人用的常量会让人误以为"APP 支持切换通道"。
     */
    const val CHANNEL_POLLING = 2

    /** 建议心跳间隔（秒）：服务器 45s 判离线（`last_seen` 超时），25s 给两次机会 */
    const val HEARTBEAT_SEC = 25

    // 服务器判离线的时间是 **45 秒**（服务器的常量，出处见类注释）。
    // 原先这里有个 `OFFLINE_AFTER_SEC = 45` 常量，但全仓零引用（界面没有一处显示"离线"倒计时）
    // ⇒ 已删除，只把"45s"这个事实留在注释与类注释里，不与服务器各存一份。

    /** 服务器下发的下一次心跳间隔（`next_in_sec`），缺省同 [HEARTBEAT_SEC] */
    const val DEFAULT_NEXT_IN_SEC = 25

    /** 心跳回包：服务器**只回 `next_in_sec`**（没有 `ttl_sec`） */
    data class Ack(val nextInSec: Int)

    /**
     * 发一次心跳。
     *
     * @param heldSn 当前 BLE 连着的设备 SN（没连就传 null ⇒ 服务器不会给它派活）
     * @param heldUserBytes 该设备用户区字节数（服务器用于展示与 `.cu` 容量判断）
     * @param fwVer 设备固件版本（组内"我的设备"列表显示用）
     * @param deviceState 设备播放状态（`0x27` 的 status 字节；没读到就 null）
     * @param agentEnabled "允许被远程控制"开关（关掉后服务器不再派发，指令回 4009）
     */
    suspend fun beat(
        client: ServerClient,
        clientId: String,
        appVer: String,
        heldSn: Long?,
        heldUserBytes: Long? = null,
        fwVer: String? = null,
        deviceState: Int? = null,
        agentEnabled: Boolean = true
    ): Ack {
        val body = JSONObject()
            .put("client_id", clientId)
            .put("app_ver", appVer)
            .put("channel", CHANNEL_POLLING)
            .put("agent_enabled", if (agentEnabled) 1 else 0)
        if (heldSn != null && heldSn > 0) body.put("held_sn", heldSn)
        if (heldUserBytes != null && heldUserBytes > 0) body.put("held_user_bytes", heldUserBytes)
        if (!fwVer.isNullOrBlank()) body.put("fw_ver", fwVer)
        if (deviceState != null) body.put("device_state", deviceState)
        val json = client.postJson("agent/presence", body)
        return Ack(
            nextInSec = json.optInt("next_in_sec", DEFAULT_NEXT_IN_SEC).coerceIn(5, 60)
        )
    }
}
