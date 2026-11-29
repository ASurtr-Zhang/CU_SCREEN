package com.asurtr.cuso4__v1.util

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * **合并连续改动 + 取消过期任务**（V5.0.2）。
 *
 * 拖动滑杆/连续打字会在很短时间内触发很多次刷新。每次刷新都要"建渲染器 + 重排 + 铺图"，
 * 连续跑既浪费又会让**旧结果乱序盖上新结果**。这里把它收成一条：
 *
 * ```
 * submit A ──(debounce)──▶ 执行 A
 * submit B（A 还没到点）──▶ 取消 A，只留 B
 * 执行中的 A ──(新 submit)──▶ 协程被 cancel ⇒ 内部挂起点/实测守卫立刻收手
 * ```
 *
 * 与直接在 Fragment 里写 `job?.cancel(); launch { delay(); ... }` 的区别：
 *  · 取消/代际判断只有这一处 ⇒ 可单测（`CoalescingRunnerTest` 用虚拟时钟钉住"只跑最后一次"）；
 *  · [isCurrent] 给"从 IO 回来后先验代际"这一步一个明确的口径（过期的结果连渲染器一起丢掉）。
 *
 * 线程模型：只允许在**同一个线程**（主线程）调用 [submit]/[isCurrent]/[cancel]；
 * `block` 在 [scope] 的上下文里执行（生产上是 `lifecycleScope` ⇒ 主线程，内部再 `withContext(IO)`）。
 */
internal class CoalescingRunner(
    private val scope: CoroutineScope,
    private val debounceMs: Long
) {

    private var job: Job? = null
    private var generation = 0

    /** 最近一次 [submit] 的代际（日志/诊断用） */
    val currentGeneration: Int get() = generation

    /**
     * 提交一次刷新：取消上一个、等 [debounceMs] 后执行 [block]。
     *
     * @return 本次代际号；调用方从挂起点回来后用 [isCurrent] 判断"自己还算不算数"
     */
    fun submit(block: suspend (Int) -> Unit): Int {
        job?.cancel()
        val gen = ++generation
        job = scope.launch {
            delay(debounceMs)
            // 取消是协作式的：若调度器没来得及处理 cancel，这里再挡一道
            if (gen != generation) return@launch
            block(gen)
        }
        return gen
    }

    /** 本次代际是否仍是最新（过期结果必须丢弃，否则会乱序铺旧预览） */
    fun isCurrent(gen: Int): Boolean = gen == generation

    /** 取消挂起任务（`onDestroyView` 用）；代际 +1 让"从 IO 回来"的旧代码也判为过期 */
    fun cancel() {
        job?.cancel()
        job = null
        generation++
    }
}
