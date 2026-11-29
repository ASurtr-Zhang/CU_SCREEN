package com.asurtr.cuso4__v1.util

import com.asurtr.cuso4__v1.ble.BLEConstants

/**
 * 时间轴重采样器 —— "显示上限 + 丢帧"策略的唯一实现（纯函数, 无 Android 依赖）。
 *
 * ## 为什么需要它
 * 屏幕的**最坏情况刷新**要 30.7ms（整屏 115200B @ SPI 30MHz）、实测整帧 34.5ms，
 * 再叠加解压解码的时间；解码操作数按 **20FPS** 计算（参数集 2026-10-21）⇒ 显示上限统一定为
 * **50ms/帧（20FPS）, GIF 与图片同口径**（见 [BLEConstants.DISPLAY_CEILING_DELAY_MS]）。
 * 当用户选的倍速让源帧率超过上限时, 有两种应对：
 *
 *   · **拉伸（旧逻辑）**：把每帧时长钳到上限 ⇒ 动画整体变慢（30fps 源变成 0.83X）;
 *   · **丢帧（本策略）**：保持时间轴真实速度, 丢弃来不及显示的帧, 并**明确告知用户**。
 *
 * 本工程采用后者。关键在于"丢帧"不能变成"擅自改速度", 也不能把慢速内容也一起丢。
 *
 * ## 算法（槽位步长自适应）
 * 逐个"显示槽位"推进, 每个槽位显示**当前时刻所处的源帧**, 步长取
 * `max(上限, 该帧时长 ÷ 倍速)`：
 *
 * | 源 | 倍速 | 单帧时长÷倍速 | 步长 | 结果 |
 * |---|---|---|---|---|
 * | 10fps | 1.0X | 100ms | 100ms | **一帧不丢, 时间精确** |
 * | 30fps | 0.1X | 333ms | 333ms | 慢放, **一帧不丢** |
 * | 30fps | 1.0X | 33.3ms | **50ms** | 每 3 帧丢 1 帧 ⇒ 显示 20fps, 时间轴仍是原速 |
 * | 30fps | 2.0X | 16.7ms | **50ms** | 每 2 帧丢 1 帧 ⇒ 显示 20fps, 时间轴 2 倍速 |
 *
 * 也就是说：**只有"源帧率 × 倍速 > 上限"时才丢帧**；慢放与慢速内容一帧不丢。
 * 丢帧只影响"哪些帧被显示", 不影响总时长（末尾允许 ≤1 个槽位的取整误差）。
 *
 * ## 两个消费方
 * 1. **生成时**（[CuFileGenerator]）：按 plan 只渲染被保留的帧, 写入其 delay;
 * 2. **预览播放时**（[com.asurtr.cuso4__v1.ui.fragment.PreviewFragment]）：用户临时
 *    调整预览倍速时, 用同一个函数算出该显示哪些帧 —— 保证"预览所见 = 设备所播"。
 */
object FramePacer {

    /** 一个显示槽位：[srcIndex] 号源帧显示 [delayMs] 毫秒 */
    data class Slot(val srcIndex: Int, val delayMs: Long)

    /**
     * 重采样结果。
     *
     * @property slots 按顺序要显示的槽位
     * @property sourceFrames 源帧总数（GIF 声明的帧数）
     * @property speedPct 播放倍速 ×100
     * @property ceilingDelayMs 本计划使用的显示上限（ms/帧）
     * @property sourceTotalMs 源总时长（未缩放, ms）
     * @property scaledTotalMs 源总时长 ÷ 倍速（目标播放时长, ms）
     */
    data class Plan(
        val slots: List<Slot>,
        val sourceFrames: Int,
        val speedPct: Int,
        val ceilingDelayMs: Long,
        val sourceTotalMs: Long,
        val scaledTotalMs: Long
    ) {
        /** 实际显示的帧数（槽位数） */
        val shownFrames: Int get() = slots.size

        /** 从未被显示过的源帧数（被上限挤掉的帧） */
        val droppedFrames: Int get() = sourceFrames - slots.asSequence().map { it.srcIndex }.distinct().count()

        /** 是否发生了丢帧（UI 必须据此提示"已到帧率上限, 开始丢帧"） */
        val dropsFrames: Boolean get() = droppedFrames > 0

        /** 计划的总时长（各槽位 delay 之和, ms） */
        val plannedTotalMs: Long get() = slots.sumOf { it.delayMs }

        /** 实际显示帧率（帧/秒） */
        val displayFps: Double
            get() = if (plannedTotalMs <= 0L) 0.0 else slots.size * 1000.0 / plannedTotalMs
    }

    /**
     * **恒等排布**（一张图一槽, 一帧不丢）—— 图片通路专用。
     *
     * 图片没有"帧率/倍速/丢帧"这回事: 一张图 = 一条记录, 停留时长由用户在队列里设定
     * （下限 50ms, 见 `CuFileGenerator.imageStayDelayMs`）。但阶梯下半程（逐档生成-测量、
     * 帧缓存、进度、收尾）与定时素材**完全同源** ⇒ 图片那边造一个恒等计划复用它,
     * 而不是另写一份阶梯（判据只有一处）。
     *
     * `speedPct` 只是 [Plan] 的必填字段（填 [BLEConstants.SPEED_DEFAULT_PCT] = 1.0X 占位）——
     * **图片通路不读它**, 也没有任何按倍速缩放的语义。
     */
    fun identity(delaysMs: List<Long>): Plan {
        val total = delaysMs.sumOf { if (it > 0L) it else 1L }
        return Plan(
            slots = List(delaysMs.size) { Slot(it, if (delaysMs[it] > 0L) delaysMs[it] else 1L) },
            sourceFrames = delaysMs.size,
            speedPct = BLEConstants.SPEED_DEFAULT_PCT,
            ceilingDelayMs = BLEConstants.DISPLAY_CEILING_DELAY_MS,
            sourceTotalMs = total,
            scaledTotalMs = total
        )
    }

    /**
     * 生成重采样计划。
     *
     * @param srcDelaysMs 源每帧时长（GIF 的 GCE 延迟）; 非正值按 1ms 计
     * @param speedPct 倍速 ×100, 会先钳到 [BLEConstants.SPEED_MIN_PCT]..[BLEConstants.SPEED_MAX_PCT]
     * @param ceilingDelayMs 显示上限（ms/帧）, 默认 [BLEConstants.DISPLAY_CEILING_DELAY_MS] = 50ms
     */
    fun plan(
        srcDelaysMs: List<Long>,
        speedPct: Int,
        ceilingDelayMs: Long = BLEConstants.DISPLAY_CEILING_DELAY_MS
    ): Plan {
        val pct = BLEConstants.clampSpeedPct(speedPct)
        val ceiling = if (ceilingDelayMs < 1L) 1L else ceilingDelayMs
        if (srcDelaysMs.isEmpty()) {
            return Plan(emptyList(), 0, pct, ceiling, 0L, 0L)
        }

        // 源时间轴（已按倍速缩放）: cum[i] = 第 i 帧开始的时刻, cum[n] = 总时长
        val speed = pct / 100.0
        val cum = DoubleArray(srcDelaysMs.size + 1)
        for (i in srcDelaysMs.indices) {
            cum[i + 1] = cum[i] + (if (srcDelaysMs[i] > 0L) srcDelaysMs[i] else 1L) / speed
        }
        val total = cum[srcDelaysMs.size]

        val slots = ArrayList<Slot>(srcDelaysMs.size)
        var t = 0.0
        var cursor = 0
        while (t < total) {
            // 当前时刻落在哪一源帧上（cum 单调递增, 游标只前进）
            while (cursor + 1 < srcDelaysMs.size && cum[cursor + 1] <= t) cursor++
            val frameLen = cum[cursor + 1] - cum[cursor]
            val delay = if (frameLen > ceiling) frameLen else ceiling.toDouble()
            val rounded = Math.round(delay)
            slots.add(Slot(cursor, if (rounded < 1L) 1L else rounded))
            t += delay
        }

        return Plan(
            slots = slots,
            sourceFrames = srcDelaysMs.size,
            speedPct = pct,
            ceilingDelayMs = ceiling,
            sourceTotalMs = srcDelaysMs.sumOf { if (it > 0L) it else 1L },
            scaledTotalMs = Math.round(total)
        )
    }

    /** 一次 tick 最多推进多少槽位；超过即视为「严重落后」，直接重锚到当前时刻。 */
    const val MAX_SKIP_SLOTS = 120

    /**
     * 播放时钟推进一步的结果（**纯数据**；渲染由调用方在需要时做一次）。
     *
     * @property slotPos 推进后应显示的槽位
     * @property deadlineMs 该槽位的显示截止时刻（uptimeMillis 口径）
     * @property moved 是否发生了槽位推进（false = 还没到切换时刻）
     * @property wrapped 是否跨过了循环点
     * @property stopped 非循环模式播到尾帧（调用方应暂停）
     * @property skippedSlots 本次推进跨过了几个槽位（含 1；0 = 没动）
     * @property reanchored 严重落后被重锚（此时 [deadlineMs] 直接对齐到 now + 当前槽时长）
     */
    data class Tick(
        val slotPos: Int,
        val deadlineMs: Long,
        val moved: Boolean,
        val wrapped: Boolean,
        val stopped: Boolean,
        val skippedSlots: Int,
        val reanchored: Boolean
    )

    /**
     * 播放时钟「跳一格」——**只推进槽位，不逐槽渲染**（预览 ticker 的唯一时钟逻辑）。
     *
     * ## 为什么不是"欠多少槽就渲染多少帧"
     * 旧预览实现是 `while (now >= deadline) stepForward()`（每步都解码+渲染，上限 240 步）。
     * 预览 2X 时槽位被显示上限压到 50ms，而单个 kind=4 帧的实际成本可能超预算（丢帧跳变还会
     * 触发解码器重组）——于是主线程在**同一条 tick 消息**里连续补渲染几百帧，卡死数秒/ANR
     * （2026-11-11 用户报障：预览 2.0X 巨卡甚至崩溃）。
     *
     * 本函数采用与「丢帧不拉慢」一致的语义：时间轴照常走，**欠的槽位只推进不渲染**，
     * 调用方在每个 tick 最多画"当前时刻应显示的那一帧"；严重落后（> [maxSkip] 槽）则
     * 重锚到 now（避免把系统暂停/主线程卡顿之后的补帧风暴带回）。
     *
     * @param slotPos 当前显示槽位
     * @param deadlineMs 当前槽位的显示截止时刻
     * @param slotDelaysMs 计划里每个槽位的时长（下标 = 槽位号）
     * @param nowMs 当前时刻（uptimeMillis）
     * @param loop 是否循环播放
     * @param maxSkip 一次最多推进多少槽位（默认 [MAX_SKIP_SLOTS]）
     */
    fun nextSlot(
        slotPos: Int,
        deadlineMs: Long,
        slotDelaysMs: LongArray,
        nowMs: Long,
        loop: Boolean,
        maxSkip: Int = MAX_SKIP_SLOTS
    ): Tick {
        require(slotDelaysMs.isNotEmpty()) { "slotDelaysMs 不能为空" }
        require(slotPos in slotDelaysMs.indices) { "slotPos=$slotPos 越界 (${slotDelaysMs.size} 槽)" }
        val last = slotDelaysMs.size - 1
        if (nowMs < deadlineMs) {
            return Tick(slotPos, deadlineMs, moved = false, wrapped = false,
                stopped = false, skippedSlots = 0, reanchored = false)
        }
        var pos = slotPos
        var dl = deadlineMs
        var skipped = 0
        var wrapped = false
        while (nowMs >= dl && skipped < maxSkip) {
            dl += slotDelaysMs[pos]                 // 当前槽位这一段走完
            if (pos >= last) {
                if (!loop) {
                    return Tick(pos, dl, moved = true, wrapped = wrapped,
                        stopped = true, skippedSlots = skipped + 1, reanchored = false)
                }
                pos = 0
                wrapped = true
            } else {
                pos++
            }
            skipped++
        }
        // 严重落后：不再逐槽补时间，直接对齐到「现在」；调用方渲染一帧后继续正常走。
        if (skipped >= maxSkip && nowMs >= dl) {
            return Tick(pos, nowMs + slotDelaysMs[pos], moved = true, wrapped = wrapped,
                stopped = false, skippedSlots = skipped, reanchored = true)
        }
        return Tick(pos, dl, moved = skipped > 0, wrapped = wrapped,
            stopped = false, skippedSlots = skipped, reanchored = false)
    }
}
