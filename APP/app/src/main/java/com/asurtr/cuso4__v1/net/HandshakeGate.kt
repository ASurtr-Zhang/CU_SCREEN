package com.asurtr.cuso4__v1.net

import com.asurtr.cuso4__v1.util.PreferenceHelper
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * 握手所需的**存档接缝**（真实实现是 SharedPreferences；单测用内存 Map）。
 *
 * 把它抽出来，是为了让"记账 + 单飞 + 新鲜度判定"这些**最容易出错**的部分
 * 完全脱离 Android 环境就能测。
 */
interface HandshakeStore {
    fun clientIdOrNull(): String?
    fun setClientId(value: String)
    fun seenIdsRaw(): String?
    fun setSeenIdsRaw(raw: String)
    fun actedRaw(): String?
    fun setActedRaw(raw: String)
    fun lastHandshakeMs(): Long
    fun setLastHandshakeMs(ms: Long)
    fun setServerNotice(text: String)
    /** 有没有可用的登录令牌（**只用于「要不要带认证头」这一个判断，不是令牌本身**） */
    fun hasToken(): Boolean
}

/** [HandshakeStore] 的 SharedPreferences 实现（键名全部来自 [com.asurtr.cuso4__v1.ble.BLEConstants]） */
class PrefsHandshakeStore(
    private val prefs: PreferenceHelper,
    /** 登录态判定（由 Application 注入 `tokenVault.load() != null`，避免这里拿到密文当令牌） */
    private val hasTokenCheck: () -> Boolean = { false }
) : HandshakeStore {
    override fun clientIdOrNull(): String? = prefs.getClientId()
    override fun setClientId(value: String) = prefs.setClientId(value)
    override fun seenIdsRaw(): String? = prefs.getSeenReqIdsRaw()
    override fun setSeenIdsRaw(raw: String) = prefs.setSeenReqIdsRaw(raw)
    override fun actedRaw(): String? = prefs.getReqActedRaw()
    override fun setActedRaw(raw: String) = prefs.setReqActedRaw(raw)
    override fun lastHandshakeMs(): Long = prefs.getLastHandshakeMs()
    override fun setLastHandshakeMs(ms: Long) = prefs.setLastHandshakeMs(ms)
    override fun setServerNotice(text: String) = prefs.setServerNotice(text)
    override fun hasToken(): Boolean = hasTokenCheck()
}

/**
 * 握手闸门（**唯一入口**；`DESIGN_账号与组管理_V1.md` §6）。
 *
 * 职责（一个都不能少）：
 *  1. **单飞**：并发的多个联网操作只跑一次网络握手，其余等同一个结果；
 *  2. **节流**：上一次握手成功距今 < [REUSE_WINDOW_MS] 时直接复用（防连点、防切页抖动）；
 *  3. **记账**：把收到的 `req.id` 记进 `seen_ids`；用户拒绝的记 `acted=0`（服务器永不再发）；
 *  4. **挑新鲜的**：只把**没看过**的 req 交给界面弹窗（服务器会反复重发同一条 `group_join_req`）；
 *  5. **不阻断本地**：未接入/网络失败一律 [`HandshakeOutcome.Failed`]，调用方继续本地功能。
 *
 * 线程模型：`suspend`，网络走 [ServerClient]（内部切 IO）；**永不抛异常**。
 */
class HandshakeGate(
    private val client: ServerClient,
    private val store: HandshakeStore,
    private val appVer: () -> String,
    private val fwVer: () -> String?,
    /** 当前连着设备的 SN（单数）；没连设备返回 null ⇒ 服务器不下发固件更新（不猜） */
    private val sn: () -> Long? = { null },
    /** 本 APP 的型号 code（默认 CUSO4）：服务器按型号取 APP 包，缺了就不下发 */
    private val product: () -> String? = { null },
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val uuid: () -> String = { UUID.randomUUID().toString() }
) {

    private val mutex = Mutex()

    private var cached: HandshakeOutcome? = null
    private var cachedAtMs: Long = 0L
    private var clientIdCache: String? = null

    /**
     * 已完成握手的**代数**：每成功一次 +1。
     *
     * 为什么不用时间戳判断"我排队期间别人是不是跑完了"：时钟可能很粗（单测里是固定值），
     * 同一毫秒内的先后顺序分不出来，会把**顺序调用**误判成"刚有人跑完"从而错误复用。
     */
    @Volatile
    private var generation: Int = 0
    private var cachedGeneration: Int = -1

    /** 本机 `client_id`（进程内只解析/生成一次；生成后立刻落盘） */
    fun clientId(): String {
        clientIdCache?.let { return it }
        val id = ClientId.getOrCreate(store.clientIdOrNull(), store::setClientId, uuid)
        clientIdCache = id
        return id
    }

    /**
     * 跑一次握手（或复用刚跑完的那次）。
     *
     * 复用的三种情形（其余一律真跑网络）：
     *  1. **单飞**：我排队期间别人已经跑完了一次 ⇒ 直接用他的结果（并发联网操作只发一次请求）；
     *  2. **节流**：`force = false` 且距上次成功 < [REUSE_WINDOW_MS]（启动握手后立刻点功能用得上）；
     *  3. `force = false` 且上面两条都不满足 ⇒ 真跑。
     *
     * `force = true`（"点联网功能前先重新握手"）会绕过第 2 条，但**绕不过第 1 条**。
     */
    suspend fun handshake(force: Boolean = false): HandshakeOutcome {
        val startGeneration = generation
        return mutex.withLock {
            val now = clockMs()
            cached?.let { last ->
                if (last.reachable) {
                    val doneWhileWaiting = cachedGeneration != startGeneration
                    val withinWindow = now - cachedAtMs < REUSE_WINDOW_MS
                    if (doneWhileWaiting || (!force && withinWindow)) return last
                }
            }

            val seenBefore = ReqLedger.decodeIds(store.seenIdsRaw())
            val outcome = runCatching { perform(now, seenBefore) }.getOrElse { e ->
                HandshakeOutcome.Failed(
                    (e as? ApiException)?.failure
                        ?: ApiFailure.Malformed(e.message ?: e.javaClass.simpleName)
                )
            }

            // 成功（含 1001）才更新缓存与"上次握手时刻"；失败不记账，下次联网操作会重试
            if (outcome.reachable) {
                cached = outcome
                cachedAtMs = now
                cachedGeneration = ++generation
                store.setLastHandshakeMs(now)
            } else {
                cached = null
            }
            outcome
        }
    }

    private suspend fun perform(now: Long, seenBefore: List<Long>): HandshakeOutcome {
        val body = HandshakeCodec.buildRequest(
            appVer = appVer(),
            fwVer = fwVer(),
            sn = sn(),
            product = product(),
            clientId = clientId(),
            seenIds = seenBefore,
            reqIdsActed = ReqLedger.decodeActed(store.actedRaw()),
            clientTimeSec = now / 1000
        )
        // 1001（版本过低）也接受：服务器照样下发 req，不能把 body 丢掉
        val json = client.postJson(
            path = "handshake",
            body = body,
            auth = store.hasToken(),
            acceptCodes = setOf(ApiCode.OK, ApiCode.CLIENT_TOO_OLD)
        )
        val result = HandshakeCodec.parseResponse(json)
        val freshIds = ReqLedger.freshIds(result.reqs.map { it.id }, seenBefore)
        val freshSet = freshIds.toHashSet()
        val fresh = HandshakeReq.sortForDisplay(result.reqs.filter { it.id in freshSet })

        // 记账：本次收到的全部 id 都算"看过"（界面只弹 fresh 的那些）
        store.setSeenIdsRaw(
            ReqLedger.encodeIds(ReqLedger.mergeIds(seenBefore, result.reqs.map { it.id }))
        )
        result.notice?.let { store.setServerNotice(it) }

        return if (json.optInt("code", ApiCode.OK) == ApiCode.CLIENT_TOO_OLD) {
            HandshakeOutcome.ClientTooOld(result, fresh)
        } else {
            HandshakeOutcome.Ok(result, fresh)
        }
    }

    /**
     * 记下"用户对某条 req 的处置"（[ReqLedger.ACTED_REJECTED] = 拒绝 ⇒ 服务器永不再发；
     * [ReqLedger.ACTED_DONE] = 已处理）。下次握手随 `req_ids_acted` 一起上报。
     */
    fun markActed(reqId: Long, value: Int) {
        val merged = ReqLedger.mergeActed(
            ReqLedger.decodeActed(store.actedRaw()),
            mapOf(reqId to value)
        )
        store.setActedRaw(ReqLedger.encodeActed(merged))
    }

    companion object {
        /** 复用窗口：距上次**成功**握手 < 该值则不再跑网络（防连点；"每次联网操作前握手"仍成立） */
        const val REUSE_WINDOW_MS = 1_000L
    }
}

/** 供日志/诊断用的一行摘要（**不含**敏感信息：只有 kind/id 与公告前 40 字） */
fun HandshakeResult.describe(): String {
    val time = SimpleDateFormat("MM-dd HH:mm:ss", Locale.US).format(Date(serverTime * 1000))
    val kinds = reqs.joinToString(",") { "${it.kindName}#${it.id}" }
    return "handshake ok server_time=$time ttl=${ttlSec}s reqs=[$kinds]" +
        (notice?.let { " notice=${it.take(40)}" } ?: "")
}
