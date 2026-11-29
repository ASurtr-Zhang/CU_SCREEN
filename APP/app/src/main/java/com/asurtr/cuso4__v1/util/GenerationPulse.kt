package com.asurtr.cuso4__v1.util

import android.util.Log

/**
 * **生成心跳与阶段探针**（V5.0.1）—— 解决"进度停在 57% 却不知道卡在哪个阶段"。
 *
 * ## 为什么需要它
 * 生成进度只有整数百分比，且 `Progress.emit` 会**去重**：当一趟编码跨了几十秒、
 * 百分比还没跨过整数时，界面看起来就是"卡死"。真实案例：565 行增量档每帧都要
 * `MediaMetadataRetriever` 随机 seek + 540 次小写，74 帧要 27s，整段却在 57% 不动。
 *
 * 心跳的口径与进度**解耦**：
 *  · 每编码一帧 / 每解一帧都调 [tick]（毫秒级开销，只写一个 volatile long）；
 *  · 每到新阶段调 [enter]（记录阶段名 + 起始时间，打一行 `CuProgress` 日志）。
 *
 * [com.asurtr.cuso4__v1.service.GenerationController] 的看门狗按"最后一次 [tick]"
 * 判断是否**真的**停滞（而不是"百分比没变"）：`silentMs > 阈值` 才中止。
 * 因此"慢但每帧都在动"的长任务不会被误杀，native 真卡住（seek 不解码、写盘阻塞）
 * 才会触顶。
 *
 * `object` 而非注入：生成器内部有几十处帧循环，逐层传一个心跳对象会污染所有签名；
 * 进程内同一时刻只允许一个生成任务（`GenerationController` 单飞），因此一个全局槽位
 * 就是准确的。JVM 单测通过 [resetForTest] + 可替换的 [clock] 直接断言超时判定。
 */
internal object GenerationPulse {

    private const val TAG = "CuProgress"

    /** 测试可替换的时钟（生产恒为系统墙钟） */
    internal var clock: () -> Long = { System.currentTimeMillis() }

    /** 当前阶段名；空 = 还没开始 */
    @Volatile
    var stage: String = ""
        private set

    /** 当前阶段的开始时刻（ms） */
    @Volatile
    var stageSinceMs: Long = 0L
        private set

    /** 最后一次"真的干了一帧"的时刻（ms） */
    @Volatile
    private var lastTickMs: Long = 0L

    /** 本次生成开始（清空上一次的阶段/心跳） */
    fun reset() {
        val now = clock()
        stage = ""
        stageSinceMs = now
        lastTickMs = now
    }

    /**
     * 进入新阶段。阶段名会进日志（开发者模式/`adb logcat -s CuProgress` 可诊断）。
     *
     * 阶段没变时**不重复打日志**（帧循环里可能每帧调一次），但仍刷新心跳。
     */
    fun enter(name: String) {
        val now = clock()
        if (name != stage) {
            stage = name
            stageSinceMs = now
            // JVM 单测里 android.util.Log 是 "not mocked" 桩 ⇒ 日志失败绝不能影响生成
            try {
                Log.i(TAG, "stage=$name at=$now")
            } catch (_: Throwable) {
                // 日志只是诊断出口
            }
        }
        lastTickMs = now
    }

    /** 干完一帧 / 一小步 —— 只更新心跳，不做 IO、不打日志 */
    fun tick() {
        lastTickMs = clock()
    }

    /** 距离最后一次心跳多久（ms；从未开始 ⇒ 0） */
    fun silentMs(now: Long = clock()): Long =
        if (lastTickMs <= 0L) 0L else (now - lastTickMs).coerceAtLeast(0L)

    /**
     * 看门狗判据：**已经进入某个阶段**且超过 [timeoutMs] 没有任何心跳 ⇒ 判定停滞。
     *
     * 抽成纯函数便于单测（不依赖线程/协程）；真正的取消在 `GenerationController`。
     */
    fun shouldAbort(timeoutMs: Long, now: Long = clock()): Boolean =
        stage.isNotEmpty() && lastTickMs > 0L && silentMs(now) > timeoutMs

    /** 单测隔离：清空阶段与时钟（生产代码不要调用） */
    internal fun resetForTest(now: Long = 0L) {
        stage = ""
        stageSinceMs = now
        lastTickMs = 0L
    }
}
