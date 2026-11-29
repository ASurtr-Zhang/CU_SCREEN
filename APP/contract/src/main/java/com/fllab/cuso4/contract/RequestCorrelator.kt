package com.fllab.cuso4.contract

import java.util.LinkedHashMap

/**
 * requestId 去重窗口（纯 JVM，可单测）。
 *
 * host 保留最近 [capacity] 个**已处理** requestId：重复请求不执行，返回/记录
 * [ErrorCode.DUPLICATE_REQUEST]。窗口按插入顺序淘汰最旧项（设计 §4.4）。
 *
 * 线程安全：所有方法 `@Synchronized`；host 可在 Binder 线程与主线程共享。
 *
 * @see PendingRequestRegistry 在途请求/超时关联
 */
class RequestIdWindow(private val capacity: Int = Contract.REQUEST_ID_HISTORY) {

    init {
        require(capacity > 0) { "capacity must be > 0" }
    }

    private val seen = object : LinkedHashMap<Int, Boolean>(capacity, 0.75f, false) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, Boolean>?): Boolean =
            size > capacity
    }

    /**
     * 首次出现返回 true 并登记；重复返回 false。
     *
     * 注意：只有**真正要处理**的请求才调用；受理被拒（未连接/参数非法）不应登记，
     * 否则用户修正后重试会被当成重复。
     */
    @Synchronized
    fun acceptIfNew(requestId: Int): Boolean {
        if (seen.containsKey(requestId)) return false
        seen[requestId] = true
        return true
    }

    /** 是否已处理过（不登记）。 */
    @Synchronized
    fun contains(requestId: Int): Boolean = seen.containsKey(requestId)

    /** 已登记数量（≤ capacity）。 */
    @get:Synchronized
    val size: Int
        get() = seen.size

    @Synchronized
    fun clear() = seen.clear()

    @Synchronized
    fun snapshot(): List<Int> = seen.keys.toList()
}

/**
 * 在途请求登记表 + 超时（纯 JVM，可单测）。
 *
 * 用途：ext 侧发命令后按 requestId 等待结果；宿主侧可选用同一实现登记长任务。
 *  - [begin]：登记在途请求；重复/超过容量/非正 requestId 返回 false；
 *  - [complete]：收到结果时移除；返回 true 表示这次结果有效（第一次）；
 *  - [expire]：把 `now >= deadline` 的请求移除并返回，调用方回 [ErrorCode.TIMEOUT]；
 *  - 时钟可注入，单测不 sleep。
 *
 * 设计依据：设计 §4.4（每 requestId 只回一次、超时表）。
 */
class PendingRequestRegistry(
    private val maxPending: Int = Contract.MAX_PENDING_REQUESTS,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {

    init {
        require(maxPending > 0) { "maxPending must be > 0" }
    }

    /** 在途项：[deadlineMs] 绝对时刻（epoch ms）。 */
    data class Pending(val requestId: Int, val deadlineMs: Long)

    private val pending = LinkedHashMap<Int, Pending>()

    /**
     * 登记 requestId；[timeoutMs] 必须 > 0。
     *
     * @return true=登记成功；false=请求非法/已存在/在途过多
     */
    @Synchronized
    fun begin(requestId: Int, timeoutMs: Long, nowMs: Long = clock()): Boolean {
        if (requestId <= 0 || timeoutMs <= 0) return false
        if (pending.containsKey(requestId)) return false
        if (pending.size >= maxPending) return false
        pending[requestId] = Pending(requestId, nowMs + timeoutMs)
        return true
    }

    /** 完成请求；第一次返回 true，重复/未知返回 false。 */
    @Synchronized
    fun complete(requestId: Int): Boolean = pending.remove(requestId) != null

    /** 取出所有已超时项（按登记顺序），并从在途表移除。 */
    @Synchronized
    fun expire(nowMs: Long = clock()): List<Int> {
        if (pending.isEmpty()) return emptyList()
        val expired = ArrayList<Int>()
        val it = pending.entries.iterator()
        while (it.hasNext()) {
            val entry = it.next()
            if (nowMs >= entry.value.deadlineMs) {
                expired += entry.key
                it.remove()
            }
        }
        return expired
    }

    @get:Synchronized
    val pendingCount: Int
        get() = pending.size

    @Synchronized
    fun deadlineOf(requestId: Int): Long? = pending[requestId]?.deadlineMs

    @Synchronized
    fun isPending(requestId: Int): Boolean = pending.containsKey(requestId)

    @Synchronized
    fun clear() = pending.clear()

    @Synchronized
    fun snapshot(): List<Pending> = pending.values.toList()
}
