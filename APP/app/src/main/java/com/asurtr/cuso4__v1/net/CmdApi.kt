package com.asurtr.cuso4__v1.net

import org.json.JSONArray
import org.json.JSONObject

/**
 * 指令接口（`DESIGN_账号与组管理_V1.md` §9.5~§9.7、§11 表 20~24）。
 *
 * ⚠ **指令 kind 与 `.cu` 记录 kind 是同名不同物**（压缩文档 §4 已写死互指）：
 *  · 本文件的 kind 是**远程控制指令类型**：1 亮度 / 2 暂停 / 3 继续 / 4 旋转 / 5 发 .cu / 6 背光；
 *  · `.cu` 文件里的记录类型是 1/2/3/4（4 = V3 块压缩），与本文件无关。
 *
 * 服务器实现（`Cmd.php`）：
 *  · `POST /cmd` `{kind, sns:[…], params, client_cmd_id}` ⇒ `{code, cmd_id, targets:[{sn,state}]}`
 *    （无在线执行手机 / 没连设备 / 关了开关 ⇒ 该台 `state=6`）
 *  · `GET  /cmd/status?cmd_id=` ⇒ `{code, cmd:{…}, targets:[…]}`（本实现把 cmd 与 targets 平铺）
 *  · `GET  /cmd/pending?client_id=&since=` ⇒ `{code, cmds:[…], next_in_sec}`
 *    **`next_in_sec` 必须照做**（控制者 2 分钟内有动作 ⇒ 1s，否则 ⇒ 10s）
 *  · `POST /cmd/result` `{cmd_id, sn, state, error_code?, error_text?, device_state?}`
 *    —— **`state` 只接受 2/3/4/5**（0/1/6 由服务器管）；重复回报回 `already:true` 且不改状态
 */
object CmdApi {

    /** 指令类型（**唯一出处**；与固件命令码的对应写在注释里） */
    enum class Kind(val code: Int, val firmwareCmd: String) {
        BRIGHTNESS(1, "0x21"),
        PAUSE(2, "0x23"),
        RESUME(3, "0x23"),
        ROTATION(4, "0x2B"),
        SEND_CU(5, "0x20 + 0x01/0x02"),
        BACKLIGHT(6, "0x24");

        companion object {
            fun fromCode(code: Int): Kind? = entries.firstOrNull { it.code == code }
        }
    }

    /** 单台设备的状态（服务器状态机：0 待下发 / 1 已下发 / 2 执行中 / 3 成功 / 4 失败 / 5 过期 / 6 离线） */
    enum class TargetState(val code: Int) {
        PENDING(0),
        DISPATCHED(1),
        RUNNING(2),
        OK(3),
        FAIL(4),
        EXPIRED(5),
        OFFLINE(6);

        val terminal: Boolean get() = this == OK || this == FAIL || this == EXPIRED || this == OFFLINE

        companion object {
            fun fromCode(code: Int): TargetState? = entries.firstOrNull { it.code == code }
        }
    }

    /** 被控端**只能**回报这四种（服务器 `Cmd::result` 的入参校验） */
    enum class ReportState(val code: Int) {
        RUNNING(2),
        OK(3),
        FAIL(4),
        EXPIRED(5)
    }

    data class Target(val sn: Long, val state: TargetState)

    /** `POST /cmd` 的结果 */
    data class CreatedCmd(val cmdId: Long, val targets: List<Target>)

    /** `GET /cmd/status` 的结果 */
    data class CmdStatus(
        val cmdId: Long,
        val kind: Kind?,
        val done: Boolean,
        val targets: List<StatusTarget>
    )

    data class StatusTarget(
        val sn: Long,
        val state: TargetState,
        val errorCode: Int?,
        val errorText: String?,
        val finishedAtSec: Long?
    )

    /** 被控端取到的一条待执行指令 */
    data class PendingCmd(
        val cmdId: Long,
        val sn: Long,
        val kind: Kind?,
        val rawKind: Int,
        val params: JSONObject,
        val expiresAtSec: Long,
        val createdAtSec: Long,
        val fromMasked: String
    ) {
        /** 亮度/背光：`level` 0~100 */
        val level: Int get() = params.optInt("level", 50)

        /** 旋转：`angle` 0/1/2/3（对应 0x2B 的 0/90/180/270） */
        val angle: Int get() = params.optInt("angle", 0)

        /** 发 .cu：`blob_id` */
        val blobId: String? get() = params.optString("blob_id").takeIf { it.isNotEmpty() }

        /**
         * 发 .cu：`size`（控制者上传时的文件字节数）。
         *
         * 2026-10-19（E06）起控制者在 `params` 里**附带**这个键，被控端才能在下载几十 MB
         * 之前就用 `userAreaBytes()` 拦下超容量（回 `4010`）。旧版控制者不带它 ⇒ null，
         * 执行器退化为"下载后按**真实文件长度**复核"，两条路都能在动设备前拦住。
         * 服务器只把 `params` 原样中转（不校验多余键），所以加键是向后兼容的。
         */
        val blobSize: Long? get() = params.optLong("size", 0L).takeIf { it > 0L }
    }

    data class PendingResult(val cmds: List<PendingCmd>, val nextInSec: Int)

    // ── 控制者侧 ──

    /** 下发指令；`clientCmdId` 是 APP 生成的幂等键（同一键**永久**只建一条：服务器 `(from_id, client_cmd_id)` 唯一索引，重复提交回同一条 `cmd_id`） */
    suspend fun create(
        client: ServerClient,
        kind: Kind,
        sns: List<Long>,
        params: JSONObject,
        clientCmdId: String
    ): CreatedCmd {
        val json = client.postJson(
            "cmd",
            JSONObject()
                .put("kind", kind.code)
                .put("sns", JSONArray(sns))
                .put("params", params)
                .put("client_cmd_id", clientCmdId)
        )
        val arr = json.optJSONArray("targets") ?: JSONArray()
        val targets = ArrayList<Target>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            targets.add(
                Target(
                    sn = o.optLong("sn", 0L),
                    state = TargetState.fromCode(o.optInt("state", -1)) ?: TargetState.PENDING
                )
            )
        }
        return CreatedCmd(cmdId = json.optLong("cmd_id", 0L), targets = targets)
    }

    suspend fun status(client: ServerClient, cmdId: Long): CmdStatus {
        val json = client.getJson("cmd/status", mapOf("cmd_id" to cmdId.toString()))
        // ⚠ 顶层 `targets` 是**精简版**（只有 sn + state），`cmd.targets` 才带
        //   `error_code` / `error_text` / 时间戳（服务器 `Cmd.php:219` vs `:225`）。
        //   读错那一份的后果：界面上"失败"后面永远是空括号（失败原因丢了）。
        //   `cmd` 缺失 = 协议违例 —— 本项目一律"结构不符即整条丢弃"，不做静默降级。
        val cmd = json.optJSONObject("cmd")
            ?: throw ApiException(ApiFailure.Malformed("cmd/status 缺 cmd 对象"))
        val arr = cmd.optJSONArray("targets") ?: JSONArray()
        val targets = ArrayList<StatusTarget>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            targets.add(
                StatusTarget(
                    sn = o.optLong("sn", 0L),
                    state = TargetState.fromCode(o.optInt("state", -1)) ?: TargetState.PENDING,
                    errorCode = o.optInt("error_code", 0).takeIf { o.has("error_code") && !o.isNull("error_code") && it != 0 },
                    errorText = o.optString("error_text").takeIf { it.isNotEmpty() },
                    finishedAtSec = o.optLong("finished_at", 0L).takeIf { it > 0 }
                )
            )
        }
        val allTerminal = targets.isNotEmpty() && targets.all { it.state.terminal }
        return CmdStatus(
            cmdId = cmdId,
            kind = cmd.optInt("kind", -1).takeIf { it >= 0 }?.let { Kind.fromCode(it) },
            done = cmd.optBoolean("done", allTerminal),
            targets = targets
        )
    }

    // ── 被控端侧 ──

    /**
     * 取件（**唯一的取件通道**：服务器没有实现 `/rt`）。
     *
     * @param since 上次取到的最大 `cmd_id`（下次只取更新的，避免重复执行）
     * @return 待执行指令 + **必须照做的下一次轮询间隔**
     */
    suspend fun pending(client: ServerClient, clientId: String, since: Long): PendingResult {
        val json = client.getJson(
            "cmd/pending",
            mapOf("client_id" to clientId, "since" to since.toString())
        )
        val arr = json.optJSONArray("cmds") ?: JSONArray()
        val cmds = ArrayList<PendingCmd>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val rawKind = o.optInt("kind", -1)
            cmds.add(
                PendingCmd(
                    cmdId = o.optLong("cmd_id", 0L),
                    sn = o.optLong("sn", 0L),
                    kind = Kind.fromCode(rawKind),
                    rawKind = rawKind,
                    params = o.optJSONObject("params") ?: JSONObject(),
                    expiresAtSec = o.optLong("expires_at", 0L),
                    createdAtSec = o.optLong("created_at", 0L),
                    fromMasked = o.optString("from_masked")
                )
            )
        }
        // 服务器给什么就用什么；万一缺字段，**保守取 10 秒**（省流量优先，绝不写死 1 秒）
        val next = json.optInt("next_in_sec", DEFAULT_NEXT_IN_SEC)
        return PendingResult(
            cmds = cmds,
            nextInSec = next.coerceIn(MIN_NEXT_IN_SEC, MAX_NEXT_IN_SEC)
        )
    }

    /** 回报执行结果（[ReportState] 只允许 2/3/4/5） */
    suspend fun report(
        client: ServerClient,
        cmdId: Long,
        sn: Long,
        state: ReportState,
        errorCode: Int? = null,
        errorText: String? = null,
        deviceState: Int? = null
    ): Boolean {
        val body = JSONObject().put("cmd_id", cmdId).put("sn", sn).put("state", state.code)
        if (errorCode != null) body.put("error_code", errorCode)
        if (!errorText.isNullOrBlank()) body.put("error_text", errorText.take(200))
        if (deviceState != null) body.put("device_state", deviceState)
        val json = client.postJson("cmd/result", body)
        return json.optBoolean("already", false)
    }

    /** 服务器缺 `next_in_sec` 时的保守默认（省流量优先） */
    const val DEFAULT_NEXT_IN_SEC = 10
    const val MIN_NEXT_IN_SEC = 1
    const val MAX_NEXT_IN_SEC = 60
}
