package com.asurtr.cuso4__v1.util

import com.asurtr.cuso4__v1.ble.BLEConstants

/**
 * MP4（以及将来任何"带真实时间戳的素材"）→ **逐帧显示时长** 的纯算术。
 *
 * 零 Android 依赖（与 [GifDelayParser] 同性质）⇒ JVM 单测可直接断言：
 * `sampleTimesUs` + 容器时长 + 裁剪窗口进去，`每个源帧的时长（ms）` 出来。
 *
 * ## 为什么用**样本 PTS**而不是"帧率 × 帧号"
 *  · MP4 允许**变帧率**（VFR）与不规则的样本间隔 —— 用平均帧率乘出来的时间轴会系统性漂移；
 *  · 容器里的样本时间戳（`MediaExtractor.getSampleTime()`）是**精确**的，且**不需要解码**就能拿到
 *    ⇒ 时序模型与"能不能取到帧"完全解耦（取帧失败只影响那一帧的画面，不影响时间轴）。
 *
 * ## 与 GIF 通路的接缝
 * 输出 `LongArray`（每帧时长, ms）的语义与 `GifDelayParser.delaysMs` **完全一致**：
 * 之后一律走同一条 [FramePacer.plan] → 表示法阶梯 → 编码落盘，没有任何 MP4 专属分支。
 *
 * ## 裁剪窗口（"只取前 N 秒 / 起止时间"）
 * 裁剪**先于**倍速与显示上限：窗口 `[startMs, endMs)` 内的样本才算源帧；
 * 窗口内最后一帧的时长截到 `endMs`；窗口外的样本一律不参与（也不参与预估的帧数）。
 *
 * 失败/退化输入一律有确定结果（不抛异常、不留 NaN）：空样本 ⇒ 空数组；
 * 单帧 ⇒ 该帧承载整个窗口；时长未知 ⇒ 由调用方走 [uniformDelays] 的等间隔兜底。
 */
object VideoTiming {

    /** 单帧时长下限（ms）: 重复时间戳被去重后理论上不会出现 0，这里只是不让 0 流到下游。 */
    const val MIN_FRAME_MS = 1L

    /**
     * 裁剪窗口的最小长度（ms）。
     * 100ms ≈ 2 帧（20FPS 的槽位是 50ms）—— 比这更短的窗口没有显示意义，UI 侧按它钳位。
     */
    const val MIN_TRIM_WINDOW_MS = 100L

    /**
     * 拿不到任何时间戳时的**等间隔兜底**（ms）: 与 [GifDelayParser.DEFAULT_DELAY_MS] **同值同语义**
     * （`VideoTimingTest` 有一条断言把两者钉在一起, 免得日后只改一边）。
     */
    const val DEFAULT_FRAME_DELAY_MS = 100L

    /** 帧率的合理区间（×1000）: 1fps ~ 240fps; 越界说明元数据不可信 ⇒ 由调用方按兜底处理。 */
    const val MIN_FPS_X1000 = 1_000
    const val MAX_FPS_X1000 = 240_000

    /**
     * 槽位上限的**来源**（界面要能说清"为什么只能到 N 帧"）
     */
    enum class SlotCapReason {
        /** 档位容量（[BLEConstants.GenTier.capacitySlots]：8M 1790 / 32M 7900） */
        CAPACITY,

        /** 本机实测每帧耗时推出来的时长预算 */
        TIME,

        /**
         * **实测每帧字节**推出来的字节预算（B2f）—— 视频的唯一有效容量口径。
         *
         * `maxFrames = frameBudget(tier, floorWithMargin(perFrameBytes), compressed = true)`。
         * `bytesMeasured=false` ⇒ 没测到，按 [VideoCapacity.CONSERVATIVE_PER_FRAME_BYTES] 估算。
         */
        BYTES
    }

    /**
     * 生效的槽位上限 + 它的来源。
     *
     * @param slots 上限（帧）= `min(档位容量, 时长预算, 字节预算)` ——
     *   时长那条**只在有过成功实测时**参与；字节那条只在视频通路参与（见
     *   [VideoTimeline.videoSlotCap]）
     * @param reason 三者中**最小**的那一条 —— 界面据此解释原因（换 32M 档 vs 提倍速/裁短）
     * @param perFrameBytes BYTES 来源时：含余量的每帧字节；其余来源为 0
     * @param bytesMeasured BYTES 来源时：true = 实测，false = 保守估算（25KB/帧）
     */
    data class SlotCap(
        val slots: Int,
        val reason: SlotCapReason,
        val perFrameBytes: Int = 0,
        val bytesMeasured: Boolean = true
    )

    /** 裁剪窗口（ms）: `[startMs, endMs)`; 恒满足 `0 ≤ start < end ≤ duration`。 */
    data class Trim(val startMs: Long, val endMs: Long)

    /**
     * 把用户输入的裁剪窗口钳到合法范围:
     *  · 时长未知（≤0）⇒ 返回 `[0, 0)`（调用方据此判定"没有可用的窗口"）;
     *  · `start` 钳到 `[0, duration − MIN_TRIM_WINDOW]`、`end` 钳到 `[start + MIN_TRIM_WINDOW, duration]`;
     *  · 时长本身短于最小窗口 ⇒ 整段（`[0, duration]`）。
     */
    fun clampTrim(startMs: Long, endMs: Long, durationMs: Long): Trim {
        if (durationMs <= 0L) return Trim(0L, 0L)
        if (durationMs <= MIN_TRIM_WINDOW_MS) return Trim(0L, durationMs)
        val maxStart = durationMs - MIN_TRIM_WINDOW_MS
        val s = startMs.coerceIn(0L, maxStart)
        val e = endMs.coerceIn(s + MIN_TRIM_WINDOW_MS, durationMs)
        return Trim(s, e)
    }

    /**
     * **UI 与生成通路共用的裁剪约定**：`endMs ≤ 0`（未填/0）= 取到片尾；随后按 [clampTrim] 钳位。
     *
     * 两处（预估行与实际生成）必须走同一个函数，否则会出现"显示 288 帧、实际生成 300 帧"
     * 这类对不上的现象 —— 而这正是这个工程最忌讳的"两个数各说各话"。
     */
    fun trimOf(startMs: Long, endMs: Long, durationMs: Long): Trim =
        clampTrim(startMs, if (endMs > 0L) endMs else durationMs, durationMs)

    /**
     * 窗口内的**样本时间戳**（µs）: 升序、**去重**、只留落在 `[trim.startMs, trim.endMs)` 的。
     *
     * 去重是必要的: 某些容器会给出相同 PTS 的重复样本，若不去重会得到 0ms 的帧
     * （下游虽会钳到 [MIN_FRAME_MS]，但那等于凭空插了一帧）。
     */
    fun samplesIn(sampleTimesUs: LongArray, trim: Trim): LongArray {
        if (sampleTimesUs.isEmpty() || trim.endMs <= trim.startMs) return LongArray(0)
        val startUs = trim.startMs * 1000L
        val endUs = trim.endMs * 1000L
        val out = ArrayList<Long>(sampleTimesUs.size)
        var last = Long.MIN_VALUE
        for (us in sampleTimesUs) {
            if (us < startUs || us >= endUs) continue
            if (us == last) continue
            out.add(us)
            last = us
        }
        return out.toLongArray()
    }

    /**
     * 每个源帧的显示时长（ms）: `delay[i] = next(i) − pts[i]`，
     * 其中 `next(i)` = 窗口内下一帧的 PTS，末帧 = `trim.endMs`。
     *
     * 恒 ≥ [MIN_FRAME_MS]；空样本 ⇒ 空数组（调用方改用 [uniformDelays]）。
     */
    fun frameDelays(samplesUs: LongArray, trim: Trim): LongArray {
        if (samplesUs.isEmpty()) return LongArray(0)
        val out = LongArray(samplesUs.size)
        for (i in samplesUs.indices) {
            val nextUs = if (i + 1 < samplesUs.size) samplesUs[i + 1] else trim.endMs * 1000L
            val delayMs = (nextUs - samplesUs[i] + 500L) / 1000L      // µs → ms（四舍五入）
            out[i] = if (delayMs < MIN_FRAME_MS) MIN_FRAME_MS else delayMs
        }
        return out
    }

    /**
     * **兜底**：拿不到样本时间戳时，按固定间隔在窗口内均匀铺帧（与 GIF 缺 GCE 时的降级同语义）。
     *
     * 与 GIF 那条路径**逐字一致**的取舍: 帧数 = `max(1, 窗口长度 / 间隔)`（向下取整），
     * 末帧不额外吸收余数 —— 时间轴因此可能比窗口略短一点点，但它确定、可复现，且只发生在
     * "容器里读不出任何时间戳"这种罕见情况下。
     */
    fun uniformDelays(trim: Trim, stepMs: Long = DEFAULT_FRAME_DELAY_MS): LongArray {
        if (trim.endMs <= trim.startMs) return LongArray(0)
        val step = if (stepMs < MIN_FRAME_MS) MIN_FRAME_MS else stepMs
        val n = maxOf(1L, (trim.endMs - trim.startMs) / step)
        return LongArray(n.toInt()) { step }
    }

    /**
     * 源帧率估算（×1000，即 30fps ⇒ 30_000）:
     * ① 容器给了帧率（`MediaFormat.KEY_FRAME_RATE`，可能缺失/为 0）⇒ **优先采信**（它是元数据）；
     * ② 否则用**样本间隔的中位数**反推（中位数对个别重复/跳变样本稳健）；
     * ③ 都不成立 ⇒ 0（调用方按"未知"显示，不影响生成：时间轴一律来自 PTS）。
     */
    fun fpsX1000Of(samplesUs: LongArray, containerFpsX1000: Int = 0): Int {
        if (containerFpsX1000 in MIN_FPS_X1000..MAX_FPS_X1000) return containerFpsX1000
        if (samplesUs.size < 2) return 0
        val deltas = ArrayList<Long>(samplesUs.size - 1)
        for (i in 1 until samplesUs.size) {
            val d = samplesUs[i] - samplesUs[i - 1]
            if (d > 0L) deltas.add(d)
        }
        if (deltas.isEmpty()) return 0
        deltas.sort()
        val medianUs = deltas[deltas.size / 2]
        if (medianUs <= 0L) return 0
        // fps×1000 = 1000 × (1e6 µs / 间隔) / 1000 = 1e9 / 间隔µs
        val fps = (1_000_000_000L / medianUs).toInt()
        return fps.coerceIn(MIN_FPS_X1000, MAX_FPS_X1000)
    }
}
