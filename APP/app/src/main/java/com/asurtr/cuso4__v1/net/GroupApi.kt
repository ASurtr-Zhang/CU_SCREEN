package com.asurtr.cuso4__v1.net

import org.json.JSONArray
import org.json.JSONObject

/**
 * 组管理接口（`DESIGN_账号与组管理_V1.md` §9、§11 表 13~19）。
 *
 * 服务器实现（`Group.php`）的真实回包形状 —— 注意 **`members` / `requests` 是顶层数组**，
 * 不在 `group` 里面（规范里的写法是嵌在 group 里，实现是平铺；以实现为准）：
 * ```
 * GET /group/mine ⇒ { code, role:"controller"|"member"|"none",
 *                     group:{id,name,created_at,member_count,max_devices} | null,
 *                     members:[{sn,owner_name,owner_masked,allow_mask,online,agent_enabled,
 *                               device_state,fw_ver,last_seen_at,mine,joined_at,last_cmd}],
 *                     requests:[{request_id,sn,group_id,group_name,from_masked,created_at,expires_at}] }
 * ```
 */
object GroupApi {

    /** 我在组里的角色 */
    enum class Role(val wire: String) {
        CONTROLLER("controller"),
        MEMBER("member"),
        NONE("none");

        companion object {
            fun fromWire(raw: String?): Role = entries.firstOrNull { it.wire == raw } ?: NONE
        }
    }

    /** `allow_mask` 的四个位（与服务器 `KIND_BIT` 一致） */
    object Permission {
        const val BRIGHTNESS = 1 shl 0   // 亮度（含背光 kind=6）
        const val CU = 1 shl 1           // 发 .cu（kind=5）
        const val ROTATION = 1 shl 2     // 旋转（kind=4）
        const val PAUSE = 1 shl 3        // 暂停/继续（kind=2、3）
        const val ALL = 0b1111

        /** 某个指令 kind 需要哪一位（服务器 `KIND_BIT` 的同一张表） */
        fun bitOf(kind: Int): Int = when (kind) {
            1, 6 -> BRIGHTNESS
            5 -> CU
            4 -> ROTATION
            2, 3 -> PAUSE
            else -> 0
        }

        fun allows(mask: Int, kind: Int): Boolean {
            val bit = bitOf(kind)
            return bit != 0 && (mask and bit) != 0
        }

        /** 人话描述（用于"允许后对方可以…"的批准弹窗与权限设置页） */
        fun describe(mask: Int): List<String> = buildList {
            if (mask and BRIGHTNESS != 0) add("亮度")
            if (mask and CU != 0) add(".CU 文件")
            if (mask and ROTATION != 0) add("旋转方向")
            if (mask and PAUSE != 0) add("暂停/继续")
        }
    }

    /** 组内一台设备（＝一个被控方账号的一台设备） */
    data class Member(
        val sn: Long,
        val ownerName: String,
        val ownerMasked: String,
        val allowMask: Int,
        val online: Boolean,
        val agentEnabled: Boolean,
        val deviceState: Int?,
        val fwVer: String?,
        val lastSeenAtSec: Long?,
        val mine: Boolean,
        val joinedAtSec: Long,
        /**
         * 这台设备用户区的字节数（服务器 `user_area_bytes`）。
         *
         * 服务器**已回**这个字段（`Group.php:106` ⇒ `'user_area_bytes' => $area > 0 ? $area : null`）。
         * 仍可能为 null（服务器拿不到那台设备的容量时）；`.cu` 体积预判只在"确实知道容量"时才本地拦
         * （见 [GroupAllow.cuSizeCheck]）—— 未知时不预判，最终由服务器的 `4010` 兜底。
         */
        val userAreaBytes: Long?,
        val lastCmdId: Long?,
        val lastCmdKind: Int?,
        val lastCmdState: Int?,
        val lastCmdAtSec: Long?
    )

    /** 待我批准的入组请求（被控方视角） */
    data class JoinRequest(
        val requestId: Long,
        val sn: Long,
        val groupId: Long,
        val groupName: String,
        val fromMasked: String,
        val createdAtSec: Long,
        val expiresAtSec: Long
    )

    data class GroupInfo(
        val id: Long,
        val name: String,
        val createdAtSec: Long,
        val memberCount: Int,
        val maxDevices: Int
    )

    /** `/group/mine` 的完整结果 */
    data class MineState(
        val role: Role,
        val group: GroupInfo?,
        val members: List<Member>,
        val requests: List<JoinRequest>
    ) {
        /** 已入组（不管我是控制者还是被控方） */
        val inGroup: Boolean get() = role != Role.NONE && group != null
    }

    /** 搜索 SN 的结果（发起请求前的确认框用） */
    data class SearchResult(
        val sn: Long,
        val ownerMasked: String,
        val owned: Boolean,
        val inGroup: Boolean,
        val mine: Boolean
    )

    suspend fun mine(client: ServerClient): MineState {
        val json = client.getJson("group/mine")
        return MineState(
            role = Role.fromWire(json.optString("role")),
            group = json.optJSONObject("group")?.let {
                GroupInfo(
                    id = it.optLong("id", 0L),
                    name = it.optString("name"),
                    createdAtSec = it.optLong("created_at", 0L),
                    memberCount = it.optInt("member_count", 0),
                    maxDevices = it.optInt("max_devices", 16)
                )
            },
            members = parseMembers(json.optJSONArray("members")),
            requests = parseRequests(json.optJSONArray("requests"))
        )
    }

    suspend fun searchSn(client: ServerClient, sn: Long): SearchResult {
        val json = client.getJson("group/search_sn", mapOf("sn" to sn.toString()))
        return SearchResult(
            sn = sn,
            ownerMasked = json.optString("owner_masked"),
            owned = json.optBoolean("owned", false),
            inGroup = json.optBoolean("in_group", false),
            mine = json.optBoolean("mine", false)
        )
    }

    /**
     * `/group/join_request` 的结果。
     *
     * 服务器有两种成功形态（P51 / `Group.php:233-276`）：
     *  · 普通情况：`{request_id: 55, auto_joined:false, expires_at: ...}` —— 写一条待批请求，等对方批准；
     *  · **控制者添加自己的设备**：直接入组，回 `{request_id: <已 answered 的 join_req 行 id>,
     *    auto_joined: true, group_id: 123}`（P51 起 `request_id` 不再为 null）。
     * 旧实现只取 `request_id/expires_at`，会把"已加入"误报成"申请已发送"，并丢掉 `group_id`。
     */
    data class JoinResult(
        val requestId: Long,
        val expiresAtSec: Long,
        val autoJoined: Boolean,
        val groupId: Long
    )

    /** 发起入组请求；普通情况返回待批 `request_id` 与过期时刻（24h），自己的设备则直接 `autoJoined` */
    suspend fun joinRequest(client: ServerClient, sn: Long): JoinResult {
        val json = client.postJson("group/join_request", JSONObject().put("sn", sn))
        return JoinResult(
            // 普通情况回 request_id + expires_at；自动入组回 request_id（该 join_req 行 id）+ group_id
            requestId = json.optLong("request_id", 0L),
            expiresAtSec = json.optLong("expires_at", 0L),
            autoJoined = json.optBoolean("auto_joined", false),
            groupId = json.optLong("group_id", 0L)
        )
    }

    /** 批准 / 拒绝别人的入组请求 */
    suspend fun answerRequest(client: ServerClient, requestId: Long, allow: Boolean, reason: String? = null) {
        val body = JSONObject().put("request_id", requestId).put("allow", allow)
        if (!reason.isNullOrBlank()) body.put("reason", reason)
        client.postJson("group/requests/answer", body)
    }

    /**
     * 退出组（控制者退出＝解散组）。
     *
     * 服务器**没有独立的"删除组"接口**：控制者调这个接口即解散（`Group.php:379-399`），
     * 被控用户调它是自己退出（`Group.php:401-418`）。产品文案按角色分派，
     * 见 [com.asurtr.cuso4__v1.ui.group.GroupRoleUi]。
     */
    suspend fun leave(client: ServerClient) {
        client.postJson("group/leave", JSONObject())
    }

    /**
     * 删除（解散）组 —— [leave] 的语义别名。
     *
     * 刻意**不新造路径**：服务器唯一的解散入口就是 `/group/leave` 的控制者分支，
     * 这里只是让控制者的调用点读起来是"删除组"，而不是把解散写成"退出组"。
     */
    suspend fun deleteGroup(client: ServerClient) = leave(client)

    /** 收窄/放开某台设备的权限（归属方操作；`allow_mask` 0~15） */
    suspend fun setMemberPerm(client: ServerClient, sn: Long, allowMask: Int): Int {
        val json = client.postJson(
            "group/member_perm",
            JSONObject().put("sn", sn).put("allow_mask", allowMask.coerceIn(0, Permission.ALL))
        )
        return json.optInt("allow_mask", allowMask)
    }

    // ── 解析 ──

    fun parseMembers(arr: JSONArray?): List<Member> {
        if (arr == null) return emptyList()
        val out = ArrayList<Member>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val last = o.optJSONObject("last_cmd")
            out.add(
                Member(
                    sn = o.optLong("sn", 0L),
                    ownerName = o.optString("owner_name"),
                    ownerMasked = o.optString("owner_masked"),
                    allowMask = o.optInt("allow_mask", Permission.ALL),
                    online = o.optBoolean("online", false),
                    agentEnabled = o.optBoolean("agent_enabled", false),
                    deviceState = o.optInt("device_state", -1).takeIf { o.has("device_state") && !o.isNull("device_state") },
                    fwVer = o.optString("fw_ver").takeIf { it.isNotEmpty() },
                    lastSeenAtSec = o.optLong("last_seen_at", 0L).takeIf { it > 0 },
                    mine = o.optBoolean("mine", false),
                    joinedAtSec = o.optLong("joined_at", 0L),
                    userAreaBytes = o.optLong("user_area_bytes", 0L).takeIf { v -> v > 0L },
                    lastCmdId = last?.optLong("id", 0L)?.takeIf { it > 0 },
                    lastCmdKind = last?.optInt("kind", 0)?.takeIf { last.has("kind") },
                    lastCmdState = last?.optInt("state", 0)?.takeIf { last.has("state") },
                    lastCmdAtSec = last?.optLong("at", 0L)?.takeIf { it > 0 }
                )
            )
        }
        return out
    }

    fun parseRequests(arr: JSONArray?): List<JoinRequest> {
        if (arr == null) return emptyList()
        val out = ArrayList<JoinRequest>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            out.add(
                JoinRequest(
                    requestId = o.optLong("request_id", 0L),
                    sn = o.optLong("sn", 0L),
                    groupId = o.optLong("group_id", 0L),
                    groupName = o.optString("group_name"),
                    fromMasked = o.optString("from_masked"),
                    createdAtSec = o.optLong("created_at", 0L),
                    expiresAtSec = o.optLong("expires_at", 0L)
                )
            )
        }
        return out
    }
}
