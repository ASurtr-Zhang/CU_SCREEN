package com.asurtr.cuso4__v1.net

import org.json.JSONArray
import org.json.JSONObject

/**
 * 归属变动的 6 种 `action`（服务器 `Group.php` / `Handshake.php` 实际会发的全部取值）。
 *
 * ⚠ 规范里只写了 3 种（bound/released/moved），实现多了 3 种（member_joined/member_left/
 * group_dissolved）—— [UNKNOWN] 兜底，**文案必须覆盖全部 6 种**，
 * 不许出现"看不懂的英文塞给用户"。
 */
enum class OwnerAction(val wire: String) {
    BOUND("bound"),
    RELEASED("released"),
    MOVED("moved"),
    MEMBER_JOINED("member_joined"),
    MEMBER_LEFT("member_left"),
    GROUP_DISSOLVED("group_dissolved"),
    UNKNOWN("");

    companion object {
        fun fromWire(raw: String?): OwnerAction =
            entries.firstOrNull { it.wire == raw } ?: UNKNOWN
    }
}

/**
 * 握手回包 `req[]` 里的一条（**四类**，服务器 `Handshake::KIND_NAME`）。
 *
 * 顺序由服务器保证（归属变动 → 组请求 → 固件 → 软件，一次 ≤5 条）；
 * APP 侧**按收到的顺序逐条处理**，不重排（[sortForDisplay] 只用于本地兜底）。
 */
sealed class HandshakeReq {
    abstract val id: Long
    abstract val kindName: String

    /** `sn_owner_changed`：设备的归属关系变了 —— 只读通知 + 刷新缓存 */
    data class SnOwnerChanged(
        override val id: Long,
        val sn: Long,
        val action: OwnerAction,
        val by: String?,
        val at: Long?
    ) : HandshakeReq() {
        override val kindName: String get() = HandshakeReq.KIND_SN_OWNER
    }

    /** `group_join_req`：有人请求加入我的设备所在组 ⇒ **弹批准弹窗** */
    data class GroupJoinReq(
        override val id: Long,
        val requestId: Long,
        val sn: Long,
        val fromMasked: String?,
        val expiresAt: Long
    ) : HandshakeReq() {
        override val kindName: String get() = HandshakeReq.KIND_GROUP_JOIN
    }

    /** `fw_update`：固件升级（走既有 OTA 流程） */
    data class FwUpdate(
        override val id: Long,
        val ver: String,
        val url: String,
        val md5: String?,
        val notesUrl: String?
    ) : HandshakeReq() {
        override val kindName: String get() = HandshakeReq.KIND_FW
    }

    /** `app_update`：软件升级（走既有 `UpdateChecker`） */
    data class AppUpdate(
        override val id: Long,
        val ver: String,
        val url: String,
        val size: Long?,
        val sha256: String?,
        val notesUrl: String?
    ) : HandshakeReq() {
        override val kindName: String get() = HandshakeReq.KIND_APP
    }

    /** 服务器将来新增的 kind：**不猜语义**，只记 id（进 seen_ids，避免反复下发） */
    data class Unknown(
        override val id: Long,
        override val kindName: String
    ) : HandshakeReq()

    companion object {
        const val KIND_SN_OWNER = "sn_owner_changed"
        const val KIND_GROUP_JOIN = "group_join_req"
        const val KIND_FW = "fw_update"
        const val KIND_APP = "app_update"

        /** 服务器下发顺序（与 `Handshake::ORDER` 一致；本地兜底排序用） */
        private val ORDER = listOf(KIND_SN_OWNER, KIND_GROUP_JOIN, KIND_FW, KIND_APP)

        fun sortForDisplay(reqs: List<HandshakeReq>): List<HandshakeReq> =
            reqs.sortedWith(compareBy({ ORDER.indexOf(it.kindName).let { i -> if (i < 0) ORDER.size else i } }, { it.id }))
    }
}

/** `POST /handshake` 的回包（`code == 0` 那一份；`1001` 也带 req，见 [HandshakeOutcome]） */
data class HandshakeResult(
    val serverTime: Long,
    val ttlSec: Int,
    val reqs: List<HandshakeReq>,
    val notice: String?
)

/**
 * 握手结果：**成功 / 版本过低（仍带 req）/ 失败** 三态。
 *
 * `1001`（版本过低）**不阻断本地**：服务器仍会带上 `req[]`，我们照常处理，
 * 只是额外提示"建议升级 APP"（`DESIGN_账号与组管理_V1.md` §6.2）。
 *
 * [Ok.fresh] / [ClientTooOld.fresh] = **本次真正要弹给用户的**那些 req：
 * 服务器对同一条 `group_join_req` 会每次握手都重发（`pushOnce` 命中 7 天缓存后仍 `emit`），
 * 所以"同一个弹窗只弹一次"必须靠本地 `seen_ids` 记账过滤（见 [ReqLedger.freshIds]）。
 */
sealed class HandshakeOutcome {
    /** [fresh] 之外的 req 只是"服务器又发了一遍"，已经看过，不再打扰用户 */
    data class Ok(val result: HandshakeResult, val fresh: List<HandshakeReq>) : HandshakeOutcome()
    data class ClientTooOld(val result: HandshakeResult, val fresh: List<HandshakeReq>) : HandshakeOutcome()
    data class Failed(val failure: ApiFailure) : HandshakeOutcome()

    /** 成功（含"版本过低但拿到了 req"）时为 true */
    val reachable: Boolean get() = this !is Failed

    val freshOrEmpty: List<HandshakeReq>
        get() = when (this) {
            is Ok -> fresh
            is ClientTooOld -> fresh
            is Failed -> emptyList()
        }
}

/**
 * 握手的**请求组装**与**回包解析**（唯一实现处；纯逻辑 + org.json，JVM 可测）。
 */
object HandshakeCodec {

    /** `ttl_sec` 服务器固定给 300（`Handshake.php` 里写死） */
    const val DEFAULT_TTL_SEC = 300

    /** `seen_ids` 一次最多带 64 个（服务器 `intList(..., 64)` 会截断） */
    const val MAX_SEEN_IDS = 64

    /** 组装请求体（字段名与服务器 `Handshake::run` 逐个对应） */
    fun buildRequest(
        appVer: String,
        fwVer: String?,
        /** 当前连着的那台设备的 SN（**单数**：服务器据此推变体；没连就 null） */
        sn: Long?,
        /** 本 APP 对应的**型号 code**（服务器按型号取 APP 包；缺了就不下发更新） */
        product: String?,
        clientId: String,
        seenIds: Collection<Long>,
        reqIdsActed: Map<Long, Int>,
        clientTimeSec: Long
    ): JSONObject {
        val json = JSONObject()
        json.put("app_ver", appVer.take(16))
        if (!fwVer.isNullOrBlank()) json.put("fw_ver", fwVer.trim().take(16))
        // ★ P32 起这两个字段**决定服务器发不发更新**（少了它们 ⇒ `app_update` / `fw_update` 都不下发）：
        //   · `sn`（**单数**）：服务器读 `input('sn')`，据此推出厂库里的变体 ⇒ 固件按变体取包；
        //   · `product`：APP 包按型号取包（本 APP = CUSO4）。
        //   ⚠ 旧写法 `sn_list`（数组）服务器**从来不读** ⇒ 已删除，别再发（一个概念只留一个名字）。
        if (sn != null && sn > 0) json.put("sn", sn)
        if (!product.isNullOrBlank()) json.put("product", product.trim())
        json.put("client_id", clientId)
        json.put("seen_ids", JSONArray(seenIds.toList().takeLast(MAX_SEEN_IDS)))
        if (reqIdsActed.isNotEmpty()) {
            val acted = JSONObject()
            for ((id, v) in reqIdsActed) acted.put(id.toString(), v)
            json.put("req_ids_acted", acted)
        }
        json.put("client_time", clientTimeSec)
        return json
    }

    /** 解析回包（`code` 已由 [ApiEnvelope] 判定为 `0`；这里只管字段） */
    fun parseResponse(json: JSONObject): HandshakeResult {
        val arr = json.optJSONArray("req") ?: JSONArray()
        val reqs = ArrayList<HandshakeReq>(arr.length())
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            parseReq(item)?.let { reqs.add(it) }
        }
        return HandshakeResult(
            serverTime = json.optLong("server_time", 0L),
            ttlSec = json.optInt("ttl_sec", DEFAULT_TTL_SEC),
            reqs = reqs,
            notice = json.optString("notice").takeIf { it.isNotEmpty() }
        )
    }

    /** 单条 `req`：`kind` 认不出/缺 `id` ⇒ null（当没收到，不进 seen_ids 也不弹窗） */
    fun parseReq(item: JSONObject): HandshakeReq? {
        val id = item.optLong("id", -1L)
        if (id < 0) return null
        return when (val kind = item.optString("kind")) {
            HandshakeReq.KIND_SN_OWNER -> HandshakeReq.SnOwnerChanged(
                id = id,
                sn = item.optLong("sn", 0L),
                action = OwnerAction.fromWire(item.optString("action")),
                by = item.optString("by").takeIf { it.isNotEmpty() },
                at = item.optLong("at", 0L).takeIf { it > 0 }
            )

            HandshakeReq.KIND_GROUP_JOIN -> HandshakeReq.GroupJoinReq(
                id = id,
                requestId = item.optLong("request_id", 0L),
                sn = item.optLong("sn", 0L),
                fromMasked = item.optString("from_masked").takeIf { it.isNotEmpty() },
                expiresAt = item.optLong("expires_at", 0L)
            )

            HandshakeReq.KIND_FW -> HandshakeReq.FwUpdate(
                id = id,
                ver = item.optString("ver"),
                url = item.optString("url"),
                md5 = item.optString("md5").takeIf { it.isNotEmpty() },
                notesUrl = item.optString("notes_url").takeIf { it.isNotEmpty() }
            )

            HandshakeReq.KIND_APP -> HandshakeReq.AppUpdate(
                id = id,
                ver = item.optString("ver"),
                url = item.optString("url"),
                size = item.optLong("size", 0L).takeIf { it > 0 },
                sha256 = item.optString("sha256").takeIf { it.isNotEmpty() },
                notesUrl = item.optString("notes_url").takeIf { it.isNotEmpty() }
            )

            else -> HandshakeReq.Unknown(id = id, kindName = kind)
        }
    }
}
