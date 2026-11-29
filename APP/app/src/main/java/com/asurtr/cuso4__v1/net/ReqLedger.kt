package com.asurtr.cuso4__v1.net

import com.asurtr.cuso4__v1.ble.BLEConstants

/**
 * 握手记账的**编解码唯一实现**：`seen_ids`（看过哪些 `req.id`）与
 * `req_ids_acted`（处置结果：0 = 用户拒绝 ⇒ 服务器永不再发）。
 *
 * 为什么要落到纯 Kotlin：这两份记账直接决定"用户会不会被同一个弹窗反复打扰"
 * 与"拒绝过的升级会不会又冒出来"，必须能在 JVM 单测里穷举（存档损坏、超长、乱序、重复）。
 *
 * 存档格式（有意选最土的两种，避免 org.json 进单测环境）：
 *  · seen_ids  : `9,10,11`（逗号分隔的十进制 id）
 *  · req_acted : `10:0,11:1`（逗号分隔的 `id:value`）
 *
 * ## 第三份逗号账本：`executed_cmd_ids`
 *
 * 被控端执行器的幂等记账（[com.asurtr.cuso4__v1.util.ExecutedLedger]）是**同一个形状**的
 * 逗号分隔 id 列表，所以它的编解码也在这里（[decodeExecutedIds] / [encodeExecutedIds]）。
 * ⚠ 这里曾经在 `util/CmdExecutor.kt` 里另有一个 `ReqLedgerCodec`，同一件事两份实现、
 *   而且两边的过滤口径还不一样（它滤 `> 0`、本对象滤 `>= 0`）—— 已合并到本对象。
 *
 * ### 统一后的过滤口径：**一律 `> 0`**（选它，理由三条）
 *  1. 本工程把"0 = 无/未知"当作**哨兵**（`since` 游标 0 = 从头取、`sn`/容量用 `> 0` 判有效），
 *     把 0 当有效 id 记账就等于承认一条不存在的记录；
 *  2. 生产上真的会读到 0：`ExecutedLedger` 的存档就是"服务器 `cmd_id` 列"的副本，
 *     一旦某次写了 0 进去，`contains(0)` 会让**连协议都不认的 id**被当成"已执行过"而静默跳过；
 *  3. 服务器侧的 id 都是 `AUTO_INCREMENT`（`req.id` / `cmd.id` / `cmd_id`），**从 1 开始**，
 *     永远不会下发 0 ⇒ 统一成 `> 0` 对既有数据零影响，也不会漏掉任何真 id。
 *
 * 于是"id 0 算不算有效"这件事**只有这一处**回答，不再有第二个口径。
 */
object ReqLedger {

    /** 与 `BLEConstants.PREF_SEEN_REQ_IDS_MAX` 同值；超出后丢**最旧**的（保序） */
    const val MAX_SEEN: Int = BLEConstants.PREF_SEEN_REQ_IDS_MAX

    /** 服务器 `acted` 列是 TINYINT；我们只用 0（拒绝）/ 1（已处理） */
    const val ACTED_REJECTED = 0
    const val ACTED_DONE = 1

    // ── seen_ids ──

    /** 解码：忽略坏项（非数字/≤0），保序去重 */
    fun decodeIds(raw: String?): List<Long> = decodeCommaIds(raw)

    /** 编码：保序、去重、只保留**最后** [MAX_SEEN] 个（最新的最有用） */
    fun encodeIds(ids: Collection<Long>): String = encodeCommaIds(ids, MAX_SEEN)

    /** 合并新旧记账（旧的在前，新的在后；自动去重 + 截断） */
    fun mergeIds(existing: Collection<Long>, incoming: Collection<Long>): List<Long> {
        val ordered = LinkedHashSet<Long>()
        for (id in existing) if (id > 0) ordered.add(id)
        for (id in incoming) if (id > 0) ordered.add(id)
        return ordered.toList().takeLast(MAX_SEEN)
    }

    // ── executed_cmd_ids（被控端幂等记账，见类注释） ──

    /**
     * 解码 [com.asurtr.cuso4__v1.util.ExecutedLedger] 的存档（逗号分隔的 `cmd_id`）。
     * 与 [decodeIds] 同一套宽容口径（坏项忽略、保序去重、滤 `> 0`）。
     */
    fun decodeExecutedIds(raw: String?): List<Long> = decodeCommaIds(raw)

    /** 编码 [com.asurtr.cuso4__v1.util.ExecutedLedger] 的存档（保序、滤 `> 0`，不截断） */
    fun encodeExecutedIds(ids: Collection<Long>): String = encodeCommaIds(ids, limit = Int.MAX_VALUE)

    // ── 内部：逗号账本的共同实现（**只有这一份**） ──

    /** 逗号分隔 id 列表 → 保序去重的正 id（非数字、≤0 的项一律丢弃） */
    private fun decodeCommaIds(raw: String?): List<Long> {
        if (raw.isNullOrBlank()) return emptyList()
        val out = LinkedHashSet<Long>()
        for (part in raw.split(',')) {
            val v = part.trim().toLongOrNull() ?: continue
            if (v > 0) out.add(v)
        }
        return out.toList()
    }

    /** 正 id 集合 → 逗号分隔原文（保序、去重、只留最后 [limit] 个） */
    private fun encodeCommaIds(ids: Collection<Long>, limit: Int): String {
        val ordered = LinkedHashSet<Long>()
        for (id in ids) if (id > 0) ordered.add(id)
        return ordered.toList().takeLast(limit).joinToString(",")
    }

    // ── req_ids_acted ──

    /** 解码：坏项忽略；值不是 0/1 的按 0（拒绝）处理不了就丢，宁可再问一次也别擅自"已处理" */
    fun decodeActed(raw: String?): Map<Long, Int> {
        if (raw.isNullOrBlank()) return emptyMap()
        val out = LinkedHashMap<Long, Int>()
        for (part in raw.split(',')) {
            val kv = part.split(':')
            if (kv.size != 2) continue
            val id = kv[0].trim().toLongOrNull() ?: continue
            val v = kv[1].trim().toIntOrNull() ?: continue
            if (id < 0 || (v != ACTED_REJECTED && v != ACTED_DONE)) continue
            out[id] = v
        }
        return out
    }

    /** 编码：按 id 升序（便于人读与 diff），只保留 [MAX_SEEN] 条 */
    fun encodeActed(map: Map<Long, Int>): String =
        map.entries
            .filter { it.key >= 0 && (it.value == ACTED_REJECTED || it.value == ACTED_DONE) }
            .sortedBy { it.key }
            .takeLast(MAX_SEEN)
            .joinToString(",") { "${it.key}:${it.value}" }

    /** 合并处置结果（新的覆盖旧的） */
    fun mergeActed(existing: Map<Long, Int>, updates: Map<Long, Int>): Map<Long, Int> {
        val out = LinkedHashMap(existing)
        out.putAll(updates)
        return out
    }

    /**
     * 挑出**本次要真正处理**的 req：id 不在已看记账里的。
     *
     * 服务器对 `group_join_req` 会**每次握手都重发同一条**（因为 `pushOnce` 命中 7 天缓存后
     * 仍然 `emit`），所以"弹过一次就不再弹"只能靠这份本地记账，不能指望服务器只发一次。
     */
    fun freshIds(all: Collection<Long>, seen: Collection<Long>): List<Long> {
        val seenSet = seen.toHashSet()
        return all.filter { it !in seenSet }
    }
}
