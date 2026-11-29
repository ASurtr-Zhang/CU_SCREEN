package com.asurtr.cuso4__v1.util

import com.asurtr.cuso4__v1.ble.BLEConstants

/**
 * **视频容量的单一事实来源**（B2f）—— "这份视频在这个档位上最多能生成多少帧/多长"。
 *
 * ## 它替换掉的是什么
 * 旧口径 [BLEConstants.GenTier.capacitySlots]（8M 1790 / 32M 7900）是按**压缩后 4KB/帧**
 * 折算出来的**记录条数**假设。实拍素材在压缩档最粗档下实测仍有 **12~25KB/帧**，
 * 于是"预测说能生成、生成说装不下"（`_audit/BUG_视频一键调整_诊断.md` 的 R1/R2）。
 * B2f 起视频的容量判据只认**实测每帧字节**：
 *
 * ```
 * maxFrames = TextTimeline.frameBudget(tier, floorWithMargin(实测每帧地板), compressed = true).maxFrames
 * ```
 *
 * 与生成端压缩档的容量闸门（`CuFileGenerator.runTimedMaterial` 的 `capacityGateText`）
 * **逐字同一个公式**。预测表、预算显示、一键调整、生成预处理全部经
 * [VideoTimeline.videoSlotCap] → 本函数，因此"界面说装得下、生成却失败"在结构上不再可能
 * （除非素材后段的真实密度比前 1s 的实测值更高 —— 那由 5% 余量 + 生成端的容量闸门兜底）。
 *
 * ## 没有实测数据时
 * 用户口径（2026-10-21）：**不得标"可生成"**。此时按 [CONSERVATIVE_PER_FRAME_BYTES]
 * （25KB/帧，实拍运动素材的上界）保守估算，并让上层明确提示"这是保守估算"。
 * 本函数仍然给出一个 maxFrames（让界面能报"大约多少"），但 [Criterion.measured] = false，
 * 预测表据此把行标成不可用（见 `VideoTimeline.Row.usable`）。
 *
 * 纯算术、零 Android 依赖 ⇒ JVM 单测直接断言。
 */
object VideoCapacity {

    /**
     * **没有实测时的保守每帧字节**（25KB）。
     *
     * 依据：真机实拍 12~25KB/帧（整幅噪声平移约 24.1KB、4K 样本约 12KB），
     * 25KB 是已观测的上界 ⇒ 用它算出的帧数只少不多。代价是**没测过时宁可少报**，
     * 绝不出现"报得比实际装得下的还多"。
     */
    const val CONSERVATIVE_PER_FRAME_BYTES = 25 * 1024

    /**
     * 导入即测的**采样窗口**（前 **3 秒**，B2g 由 1 秒改）。
     *
     * 为什么必须是 3 秒：GOP = [CuFileGenerator.COMPRESSED_GOP] = **60 帧**，
     * 20FPS 下正好 **3.0 秒**（[CuFileGenerator.GOP_WINDOW_MS]）。
     *
     * 探针**按生产的显示时间轴**重采样（`FramePacer.plan`）后取**前 60 个显示槽位**
     * （一个完整 GOP）编码；1 秒窗口只有 20 槽（1 个 I + 19 个 P），I 帧摊销比例与整份不一致
     * ⇒ 每帧字节会高报约 3 倍。3 秒 = 60 槽与整份同相，且 `perFrameBytes` 是"每显示槽位"
     * 的字节（与记录数一一对应，与容量闸门同口径）。
     *
     * 成本：高帧率素材（60fps）在 3 秒内有 180 个源帧，重采样后只编 60 槽 ⇒ 取帧次数
     * 从 120 降到 60（真机 67s → ~34s）；20~30fps 素材约 10~20s。
     */
    /**
     * **旧的导入实测窗口**（3 秒，B2g）。**V5.0.1 起生产探针不再用它** ——
     * 前 3 秒不能代表中段内容（真机：开头 3,483B/帧 vs 中段 4,574B/帧）。
     *
     * 保留常量只为兼容旧调用点/诊断文案；新代码请用
     * `CuFileGenerator.measureVideoFloorBytes` 的"头段 + 中段各半 GOP"口径。
     */
    @Deprecated("V5.0.1: 导入实测已改为头段+中段各半 GOP（见 sampleCompressedGopBytes）")
    const val MEASURE_WINDOW_MS = 3_000L

    /**
     * **一键调整的容量留白**（V5.0.1，百分比）：裁剪目标只用到实测上限的 85%。
     *
     * 真机缺陷（用户报"生成失败/卡在 57%"）：导入实测只采样**前 3 秒**（一个 GOP），
     * 而生成端的容量闸门采样**头段 + 中段**。这份素材前 3 秒较静（3,483B/帧），
     * 中段是运动画面（闸门实测 4,574B/帧）⇒ 一键调整按 3,483B 算出的 1,765 帧
     * 在生成时被闸门判"8M 最多 1,509 帧"，在 57%（565 增量档跑完）直接失败。
     *
     * V5.0.1 已把导入实测改成"头段+中段各半 GOP + I/P 归一化"（[CuFileGenerator]），
     * 探针与闸门同量纲；85% 是**第二道保险**：吸收中段之后内容继续变密、
     * 采样段与整份的随机差异。真机算例：探针 4,574B/帧 ⇒ 上限 1,506 帧，
     * 85% = 1,280 帧（约 64s），闸门预测 6.15MB ≤ 7.25MB，留 15% 余量。
     *
     * **代价**是比理论最长稍短（89.5s 素材裁到约 64s）—— 换来"一次点击必定生成成功"，
     * 符合用户口径"宁可短一点，也不要跑两分钟再报失败"。
     *
     * ⚠ 只作用于**一键调整**；生成端的容量闸门仍按真实实测判，不放松。
     */
    const val AUTO_ADJUST_HEADROOM_PERCENT = 85

    /** 一键调整实际使用的帧数上限（纯函数，单测直接断言） */
    fun autoAdjustFrameCap(capSlots: Int): Int =
        (capSlots.toLong() * AUTO_ADJUST_HEADROOM_PERCENT / 100L)
            .coerceAtLeast(1L)
            .coerceAtMost(Int.MAX_VALUE.toLong())
            .toInt()

    /**
     * 一次容量判定的结果。
     *
     * @param perFrameBytes **含余量**的每帧字节（`floorWithMargin` 之后；生成端按
     *   `10 + perFrameBytes` 折算帧数）
     * @param measured true = [perFrameBytes] 来自导入实测；false = 没测到，按
     *   [CONSERVATIVE_PER_FRAME_BYTES] 保守估算
     * @param maxFrames 本档最大可行帧数（= 压缩档的 `frameBudget.maxFrames`）
     * @param maxPlaybackMs 按显示上限 50ms/帧折算的**最长播放时长**（不是源时长：源 30fps
     *   在 1X 下会被 50ms 的显示格重新采样，见 [FramePacer]）
     * @param capBytes 本档压缩档的可用字节（含 1% 余量）
     */
    class Criterion(
        val tier: BLEConstants.GenTier,
        val perFrameBytes: Int,
        val measured: Boolean,
        val maxFrames: Int,
        val maxPlaybackMs: Long,
        val capBytes: Long,
        val limit: TextTimeline.Limit
    ) {
        /** 最长播放时长（秒，向下取整）—— 文案用，**不参与判定** */
        val maxSeconds: Int get() = (maxPlaybackMs / 1000L).toInt()

        /** 每帧 KB（一位小数，与预算/预估行同一个格式化器） */
        val perFrameKbText: String get() = TextTimeline.perFrameKbText(perFrameBytes)

        /** 按这档的实测字节，多少帧会超出预算（向上取整；只用于解释文案） */
        fun bytesFor(frames: Int): Long =
            if (frames <= 0) 0L else frames.toLong() * perFrameBytes
    }

    /**
     * **容量判据的唯一入口**。
     *
     * @param measuredFloorBytes 导入实测的每帧地板（**未**加余量；`null`/≤0 = 没测到）
     */
    fun criterion(
        tier: BLEConstants.GenTier,
        measuredFloorBytes: Int?
    ): Criterion {
        val measured = measuredFloorBytes != null && measuredFloorBytes > 0
        val floor = if (measured) measuredFloorBytes!! else CONSERVATIVE_PER_FRAME_BYTES
        val perFrame = TextTimeline.floorWithMargin(floor)
        // ★ 与生成端 capacityGateText 同一个公式、同一个 compressed 分支 —— 不许另写一份。
        val budget = TextTimeline.frameBudget(tier, perFrame, compressed = true)
        return Criterion(
            tier = tier,
            perFrameBytes = perFrame,
            measured = measured,
            maxFrames = budget.maxFrames,
            maxPlaybackMs = budget.maxFrames.toLong() * BLEConstants.DISPLAY_CEILING_DELAY_MS,
            capBytes = budget.capBytes,
            limit = budget.limit
        )
    }

    /**
     * **一次导入实测的结果**（缓存在队列项里，见 `ImageQueueViewModel.QueueItem.probe`）。
     *
     * @param perFrameBytes **未加余量**的实测地板（0 = 测量失败）
     * @param frames 参与实测的帧数（前 1s 窗口内实际编码的帧数）
     * @param bytes 实测总字节
     * @param elapsedMs 实测总耗时（ms；同时给"每帧耗时"的预估用）
     * @param windowMs 采样窗口长度（ms）
     */
    data class Probe(
        val perFrameBytes: Int,
        val frames: Int,
        val bytes: Long,
        val elapsedMs: Long,
        val windowMs: Long
    ) {
        /** true = 真的测到了（[perFrameBytes] > 0） */
        val measured: Boolean get() = perFrameBytes > 0

        /** 每帧耗时（ms；0 = 没测到） */
        val msPerFrame: Long
            get() = if (measured && frames > 0) (elapsedMs / frames).coerceAtLeast(1L) else 0L

        /**
         * **档位相关结果缓存**：两个档位的 [Criterion] 在实测完成时一次算好。
         *
         * 为什么缓存：预测行、预算行、一键建议、生成预处理都会问"这档最多多少帧"，
         * 每次都重算虽然便宜，但一旦某处传了不同的每帧字节就会重新出现"两个数各说各话"。
         * 缓存在**实测结果**这一层，任何调用方拿到的都是同一份。
         */
        val criteria: Map<Int, Criterion> by lazy {
            val floor = perFrameBytes.takeIf { measured }
            BLEConstants.GenTier.entries.associate { it.code to VideoCapacity.criterion(it, floor) }
        }

        /** 某档的判定（实测失败 ⇒ 退回保守估算，且 measured=false） */
        fun criterion(tier: BLEConstants.GenTier): Criterion =
            criteria[tier.code] ?: VideoCapacity.criterion(tier, perFrameBytes.takeIf { measured })

        companion object {
            /** 测量失败：记下窗口/耗时，让上层能如实说明"没测到"而不是当作"还没测" */
            fun failed(frames: Int, bytes: Long, elapsedMs: Long, windowMs: Long): Probe =
                Probe(0, frames, bytes, elapsedMs, windowMs)
        }
    }

    /**
     * **"保留开头最多 [maxFrames] 帧"的裁剪终点**（1X 口径；纯算术）。
     *
     * 做法：用生成端同一个 [FramePacer.plan] 按 1X 排一遍，取**第一个超出预算的槽位**
     * 对应的源帧起点作为终点。这样裁剪后的窗口 `[start, end)` 恰好包含
     * `≤ maxFrames` 个槽位 —— 预测与生成的 `planTimedMaterial(...,100,...)` 会得到同一个数。
     *
     * 为什么不能简单地 `maxFrames × 50ms`：源帧率可能低于 20FPS（一帧占多个 50ms 格）或
     * 长短帧混杂（VFR）。按真实逐帧时长模拟才是可复现的。
     *
     * @param srcDelaysMs 当前裁剪窗口内**每个源帧**的时长（ms）
     * @param trimStartMs 当前裁剪起点（终点是相对它的偏移）
     * @return 新的裁剪终点（绝对 ms）；`null` = 没有可用帧（调用方报"视频太短"）
     */
    fun trimEndMsForFrames(
        srcDelaysMs: List<Long>,
        trimStartMs: Long,
        maxFrames: Int
    ): Long? {
        if (srcDelaysMs.isEmpty() || maxFrames <= 0) return null
        val delays = srcDelaysMs.map { if (it > 0L) it else 1L }
        val plan = FramePacer.plan(delays, BLEConstants.SPEED_DEFAULT_PCT)
        if (plan.slots.isEmpty()) return null
        if (plan.slots.size <= maxFrames) {
            // 本来就装得下 ⇒ 整段（一键调整据此"不动"）
            return trimStartMs + delays.sum()
        }
        // 第一个超出预算的槽位落在源帧 k 上 ⇒ 终点取第 k 帧的**起点**
        // （窗口是 [start, end)，第 k 帧不进窗口）。
        // ⚠ **必须回验**（B2g 真机缺陷）：`FramePacer.plan` 的槽位推进是 Double 累加，
        //   高帧率素材（60fps）× `ceil(total/50)` 的整数效应会让"按 k 截断后的窗口"
        //   仍排到 `maxFrames + 1` 个槽位（真机 60fps/8M：一键裁到 30.5s 后仍报"视频太长"，
        //   610 → 611）。所以这里逐帧回退到"同一函数算出来确实 ≤ maxFrames"为止；
        //   最多回退几帧（一个槽位 ≈ 3 个 60fps 源帧），不会把视频裁得过短。
        var k = plan.slots[maxFrames].srcIndex
        while (k > 0) {
            val p = FramePacer.plan(delays.take(k), BLEConstants.SPEED_DEFAULT_PCT)
            if (p.slots.size <= maxFrames) {
                val prefixMs = delays.take(k).sum()
                if (prefixMs > 0L) return trimStartMs + prefixMs
                break
            }
            k--
        }
        return trimStartMs + delays[0]
    }
}
