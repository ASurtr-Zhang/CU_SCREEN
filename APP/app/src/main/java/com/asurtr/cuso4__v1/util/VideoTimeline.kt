package com.asurtr.cuso4__v1.util

import com.asurtr.cuso4__v1.ble.BLEConstants

/**
 * **视频的"预测表"** —— 把"这份视频在每一个倍速档位上会变成什么"提前算好，供界面**查表**。
 *
 * ## 它解决什么问题
 * 拖动倍速滑杆时，界面需要立刻回答"显示几帧、丢几帧、走哪一档、每帧多少字节、要解多少帧"。
 * 这些**本来**是纯算术（[CuFileGenerator.planTimedMaterial] 的输入只有"逐帧时长 + 倍速 + 档位容量"），
 * 但过去它们与"读视频元信息 / 解一帧缩略图"混在同一条路径上 ⇒ 拖一次滑杆就要扫一遍视频文件，
 * 界面当然卡。现在：
 *
 *  · **表只在"视频或裁剪或档位"变化时重算一次**（20 个倍速档 × 一次 O(帧数) 排布，微秒级）；
 *  · 拖动倍速只是 [Table.rowFor] 的一次查表（O(档位数)）；
 *  · 表里**没有任何媒体 IO**（纯算术、零 Android 依赖 ⇒ JVM 单测可直接断言）。
 *
 * ## 为什么能保证"预估 == 实际生成"
 * 每一行都是**调用生成端那同一个函数**（[CuFileGenerator.planTimedMaterial]）算出来的，
 * 不是另写一份公式。所以只要生成端换了判据，这里自动跟着变 —— 这也是本工程对"两个数各说各话"
 * 的一贯处置（判据只留一份）。
 *
 * ⚠ **唯一的例外是"最终用哪一档表示法"**：生成端走的是**阶梯**（`kind=1 → 2 → 3 → 4`，
 * 逐档真编一遍量实际字节才定档），而第 ② 档（565 增量）的体积事前算不出来 ⇒ 表里给的是
 * [Row.ladder]（会依次试哪些档）与**首选档** [Row.mode]，不是"最终档"。
 * 帧数/丢帧/时长/预算这些**算得出来的**数与生成端逐项一致（那才是这一层存在的意义）。
 *
 * ## 与"至少两趟"的关系
 * [Row.decodes] 的口径见 [DECODES_PER_SLOT]：**每槽解码一次**（有帧缓存时）。
 * 真实的解码次数 = 槽位数 × 真实编码趟数（容量偏紧时趟数更多），因此界面上写的是
 * "预计解码 N 帧次"，不是精确值。
 */
object VideoTimeline {

    /**
     * **每个槽位要解码几次**（V4.9.11 起 = 1）。
     *
     * V4.9.9~V4.9.10：解码发生在**每一趟**编码里 ⇒ 解码帧次 = 槽位 × 至少两趟；
     * V4.9.11 起有了帧缓存（[FrameStore]）：解码只在**抽取段**发生, 每槽一次,
     * 编码趟数再也不会带来新的解码。界面那句"预计解码 N 帧次"因此改成"= 槽位数"才与实际相符。
     *
     * ⚠ 前提是缓存**建起来了**：内存与磁盘都不够时 [FrameStore.decide] 返回 null，
     * 生成会退回逐趟解码（慢、但不会失败、产物不变），此时实际解码次数大于这里显示的数字；
     * 那种情况会打一行 `CUVID store …不缓存` 的日志，日志里也有实测的 `CUVID extract … perFrameMs=`。
     */
    const val DECODES_PER_SLOT = 1

    /**
     * 滑杆的离散档位（×100）。与 `fragment_image_queue.xml` 里 `sliderSpeed` 的
     * `valueFrom=0.1 / valueTo=2.0 / stepSize=0.1` 一一对应；改滑杆步长要同时改这里。
     */
    val SPEED_STEPS: IntArray = IntArray(20) { (it + 1) * 10 }

    /**
     * **生成时长预算**（ms）—— P4 起用它把"固定槽位上限"改成"按实测耗时反推的槽位上限"。
     *
     * 3 分钟的依据：4K@30fps 素材在 P2（帧缓存）+ P3（顺序硬解）之后每帧成本已降到十几毫秒量级，
     * 3 分钟足够生成 ~60s 的成品（20FPS 下 1,790 帧 = 89.5s；参数集 2026-10-21）；
     * 再长就该让用户**主动决定**要不要等，而不是默默等 10 分钟。
     * 只在**有实测耗时时**才生效（没测过 ⇒ 只按档位容量 [BLEConstants.GenTier.capacitySlots]）——
     * 拿一个拍脑袋的数字去限制用户是不可接受的。
     * （V4.9.17 曾短暂存在过一道"产品硬上限 2400"，**V4.9.18 已删除**：它把 32M 档的容量砍掉 2/3。）
     */
    const val TIME_BUDGET_MS = 3L * 60_000L

    /**
     * **生效的槽位上限**（V4.9.18 起只有两条）：
     * ```
     * min( 档位容量上限,                   // 8M 1790 / 32M 7900（见 BLEConstants.GenTier.capacitySlots）
     *      时长预算 ÷ 每帧实测耗时 )        // 3 分钟; 没测过 ⇒ 不参与
     * ```
     *
     * ⚠ **视频通路不要调这个函数**（B2f 起）：它不含"实测每帧字节"那一条，正是
     * "预测能生成、生成却装不下"的旧根因。视频一律走 [videoSlotCap]（= 本函数 +
     * [VideoCapacity.Criterion.maxFrames] 三者取小）。本函数保留给**没有逐帧字节概念**的
     * 通路（GIF 的时长预算/条数上限）与历史单测。
     *
     * ## 为什么不再有"固定硬上限"（V4.9.17 的 2400 是错的）
     * 2400 那道**产品级**上限把 32M 档卡死了：32M 的用户区按典型密度能装 **7900 帧**
     * （≈6 分 35 秒动画 @50ms/帧），却被 2400 砍到只有 ~100 秒 —— 档位买来的容量用不上。
     * 现在上限**由容量决定**（8M 1790 / 32M 7900），"不要等太久"那一面交给**实测**的时长预算，
     * 两者取小即可 —— 不需要一个拍出来的中间值。
     *
     * ⚠ 界面预估与生成端必须用**同一个值**（`ImageQueueViewModel.slotCap()` 是唯一计算处，
     * 生成时把这个数传进 `generateFromVideo`/`generateFromGif`）。
     *
     * @param tier 生成档位（容量上限就从它取）
     * @param msPerFrame 上次实测的每帧总耗时（ms；≤0 = 没测过 ⇒ 不按时长收紧）
     * @return 上限 + **来源**（界面要能解释"为什么只能到 N 帧"）
     */
    fun effectiveSlotCap(
        tier: BLEConstants.GenTier,
        msPerFrame: Long = 0L,
        timeBudgetMs: Long = TIME_BUDGET_MS
    ): VideoTiming.SlotCap {
        val byCapacity = tier.capacitySlots
        val byTime = timeSlots(msPerFrame, timeBudgetMs)
        return if (byTime < byCapacity) {
            VideoTiming.SlotCap(byTime, VideoTiming.SlotCapReason.TIME)
        } else {
            VideoTiming.SlotCap(byCapacity, VideoTiming.SlotCapReason.CAPACITY)
        }
    }

    /**
     * **视频的生效槽位上限（B2f 的唯一计算处）**：档位容量 / 时长预算 / **实测字节**三者取小。
     *
     * ```
     * maxFrames = VideoCapacity.criterion(tier, 实测每帧地板).maxFrames
     *           = frameBudget(tier, floorWithMargin(地板), compressed = true).maxFrames
     * ```
     *
     * 预测表、预算显示、一键调整、生成预处理**全部**经这里（见 `ImageQueueViewModel.slotCap`）——
     * 与生成端容量闸门的 `capacityGateText` 同一个公式，不再有"按 4KB/帧 估计"的第二套口径。
     *
     * @param measuredFloorBytes 导入实测的每帧地板（未加余量）；`null`/≤0 = 没测到
     *   ⇒ 按 25KB/帧保守估算，且返回的 `bytesMeasured=false`（上层据此**不许**标"可生成"）
     * @param msPerFrame 本机实测的每帧耗时（ms；≤0 = 没测过，不参与）
     */
    fun videoSlotCap(
        tier: BLEConstants.GenTier,
        measuredFloorBytes: Int?,
        msPerFrame: Long = 0L,
        timeBudgetMs: Long = TIME_BUDGET_MS
    ): VideoTiming.SlotCap {
        val byCapacity = tier.capacitySlots
        val byTime = timeSlots(msPerFrame, timeBudgetMs)
        val criterion = VideoCapacity.criterion(tier, measuredFloorBytes)
        val byBytes = criterion.maxFrames
        // 谁**严格**最小谁解释；并列时优先报"记录条数/时长"那条（字节那条只是前者的复述时，
        // 说"按每帧 100B 折算"会误导 —— 那个上限其实是记录条数）。
        return when {
            byBytes < byTime && byBytes < byCapacity -> VideoTiming.SlotCap(
                byBytes, VideoTiming.SlotCapReason.BYTES,
                perFrameBytes = criterion.perFrameBytes,
                bytesMeasured = criterion.measured
            )

            byTime < byCapacity -> VideoTiming.SlotCap(byTime, VideoTiming.SlotCapReason.TIME)
            else -> VideoTiming.SlotCap(byCapacity, VideoTiming.SlotCapReason.CAPACITY)
        }
    }

    /** 时长预算那一条（没测过 ⇒ 不参与 = [Int.MAX_VALUE]） */
    private fun timeSlots(msPerFrame: Long, timeBudgetMs: Long): Int =
        if (msPerFrame > 0L && timeBudgetMs > 0L) {
            (timeBudgetMs / msPerFrame).coerceAtLeast(1L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        } else {
            Int.MAX_VALUE
        }

    /**
     * **播放时长文案**（"这个帧数在设备上会播多久"）—— 纯算术, 界面直接用。
     *
     * 时长是**完全可预测**的: 生成端逐槽写的就是 `delayMs`（[FramePacer.Slot.delayMs]），
     * `.cu` 头的 `total_ms` 就是它们的和 ⇒ 显示的就是设备上真实会播的时长,
     * **不是估算**（用户口径: "帧数 × 单帧间隔就能算出来"）。
     *
     * 少于 1 分钟只报秒（`42秒`），超过 1 分钟报分秒（`5分32秒`）——
     * 32M 档满帧是 5 分多钟, 只报秒会很难读。
     */
    fun formatPlayback(ms: Long): String {
        val totalSec = ((ms.coerceAtLeast(0L)) + 500L) / 1000L
        val m = totalSec / 60
        val s = totalSec % 60
        return if (m > 0) "${m}分${s}秒" else "${s}秒"
    }


    /** 一个倍速档位的预估结果（全是数字；文案由界面拼）。 */
    class Row(
        val speedPct: Int,
        /** 裁剪窗口内的源帧数 */
        val sourceFrames: Int,
        /** 显示槽位数（= 会写出去的帧数） */
        val slots: Int,
        val droppedFrames: Int,
        /** 显示上限（ms/帧）—— 恒 50ms，列在这里是为了让界面不必再问一次 */
        val ceilingMs: Long,
        /** [CuRepresentation.MODE_RAW_565] / [CuRepresentation.MODE_DELTA] / [CuRepresentation.MODE_RAW_420] / [CuRepresentation.MODE_COMPRESSED] */
        val mode: Int,
        /**
         * 该表示法下**每帧**占的记录区字节数:
         *  · 565 全帧 / 4:2:0 = 格式常量（10 + 115,200 / 10 + 86,410）;
         *  · **565 增量 / 压缩档 = 预算摊平值** `cap / slots` —— 这两档的单帧字节由内容决定
         *    （增量取决于变了几行, 压缩取决于编码器压到多少）⇒ 只有一个可报的数。
         */
        val perFrameBytes: Long,
        /**
         * **这次会依次尝试的档位**（阶梯, 见 [CuRepresentation.RepPlan.ladder]）。
         *
         * [mode] 只是**首选档**; 首选是 `565 增量` 时最终落到哪一档要等生成通路实测
         * （它算不出体积）⇒ 界面要如实把阶梯说出来, 别把没量的事说成结论。
         */
        val ladder: List<Int> = listOf(mode),
        /**
         * **公式已证明装得下的首选档**（[CuRepresentation.RepPlan.guaranteedMode]；`null` = "要实测才知道"）。
         *
         * 只服务界面文案: 非空 ⇒ 可以直说"就是 565 原样"; 空 ⇒ 必须把**整条阶梯**列出来。
         * ⚠ 不能用 `mode == MODE_RAW_565` 代替它: ①档允许"相同帧并时长"⇒ 体积由内容决定,
         * `raw565 > cap` 时它照样可能装得下（也可能装不下）—— 那种情况必须实测,
         * 界面不许把没量的事说成结论。
         */
        val guaranteedMode: Int? = null,
        /** 该行的容量口径（记录区预算 / 未压缩等价值）—— 超容量文案直接用它，不另算 */
        val budget: CuRepresentation.Budget,
        /** 预计解码帧次（见 [DECODES_PER_SLOT]：有帧缓存时 = 槽位数） */
        val decodes: Int,
        /**
         * **预计总耗时**（ms；0 = 还不知道 —— 还没成功生成过同类素材）。
         *
         * 由调用方把"上次实测的每帧耗时"（[Table.msPerFrame]）乘上槽位数得来。
         * 它**只用于提示与建议**, 不参与任何判据 —— 估错最多是文案不准, 不会影响产物。
         */
        val estimatedMs: Long,
        /**
         * **设备上的播放时长**（ms）—— 各槽位 `delayMs` 之和, **不是估算**（V4.9.18）。
         *
         * 生成端逐槽写的就是 `delayMs`、`.cu` 头的 `total_ms` 也是它们的和 ⇒ 这个数就是
         * 设备上真实会播的时长。用户口径: "帧数 × 单帧间隔就能算出来, 完全是可预测的"。
         * 文案由 [formatPlayback] 给（`42秒` / `5分32秒`）。
         */
        val playbackMs: Long,
        /** 槽位数超过上限（生成会直接拒绝并给文案） */
        val tooManySlots: Boolean,
        /** 连压缩档都装不下（构造上不可达，见 `CuFileGenerator.TimedPlanResult.OverCapacity`） */
        val overCapacity: Boolean,
        /**
         * **容量是否已被实测确认**（B2f）：false = 没有实测数据，这一行是**保守估算**。
         *
         * 用户口径：没测到时**不得标"可生成"**。所以 [usable] 会连它一起判 ——
         * 界面据此显示"按保守值估算，可能生成失败"，而不是给一个假的承诺。
         */
        val bytesVerified: Boolean = true
    ) {
        /** 记录区总预算（cap） */
        val capBytes: Long get() = budget.cap

        /** 这个档位能不能生成（不能的话界面显示提示而不是帧数） */
        val usable: Boolean get() = !tooManySlots && !overCapacity && bytesVerified

        val raw565: Boolean get() = mode == CuRepresentation.MODE_RAW_565
        val raw420: Boolean get() = mode == CuRepresentation.MODE_RAW_420
        val compressed: Boolean get() = mode == CuRepresentation.MODE_COMPRESSED
    }

    /**
     * 一份（视频 + 裁剪窗口 + 档位容量）的预测表。
     *
     * @property trimStartMs / trimEndMs 这张表对应的裁剪窗口（界面据此判断"表过期了没有"）
     * @property sourceFrames 裁剪窗口内的源帧数（与倍速无关）
     * @property maxSlots 生成端的槽位上限（[VideoTimeline.videoSlotCap] 算出来的那个值）
     * @property rows 按倍速从低到高，一行一个档（[SPEED_STEPS]）
     * @property msPerFrame 建表时用的"每帧实测耗时"（ms；0 = 没测过, 于是所有 `estimatedMs` 都是 0）
     * @property measuredFloorBytes 导入实测的每帧地板（B2f；0 = 没测到/没测）
     * @property bytesVerified 容量是否由实测确认（false ⇒ 所有行都不可用，界面显示保守估算）
     */
    class Table(
        val trimStartMs: Long,
        val trimEndMs: Long,
        val sourceFrames: Int,
        val maxSlots: Int,
        val rows: List<Row>,
        /** 建表时用的"每帧实测耗时"（ms；0 = 没测过, 于是所有 `estimatedMs` 都是 0） */
        val msPerFrame: Long = 0L,
        /** 导入实测的每帧地板（未加余量；0 = 没有实测数据） */
        val measuredFloorBytes: Int = 0,
        /** 容量是否由实测确认（false = 按 25KB/帧保守估算） */
        val bytesVerified: Boolean = true
    ) {
        /** 裁剪后的时长（ms） */
        val durationMs: Long get() = trimEndMs - trimStartMs

        /**
         * **满足"槽位数 ≤ [cap]"的最慢倍速**（P4 的"一键提高倍速"建议）。
         *
         * 从**低到高**找第一个可用的档: 倍速越低帧数越多、画质越"完整", 所以给出"刚好够用"的那个,
         * 而不是一把拉到 2X。没有可用档 ⇒ null（那就只能裁员/裁短/换 32M 档）。
         */
        fun suggestedRowForCap(cap: Int): Row? = rows.firstOrNull { it.usable && it.slots <= cap }

        /**
         * 取最接近 [speedPct] 的那一行（滑杆是离散档，但倍速也可能来自存档/别处）。
         * **等距时取较小的倍速**（帧数更多的那一侧 —— 宁可把话说满一点，也不低估要生成的帧数）。
         * 没有任何行（源帧为 0）⇒ null。
         */
        fun rowFor(speedPct: Int): Row? {
            if (rows.isEmpty()) return null
            val target = BLEConstants.clampSpeedPct(speedPct)
            return rows.minByOrNull { kotlin.math.abs(it.speedPct - target) }
        }

        /** 与当前裁剪窗口是否一致（不一致 ⇒ 界面要重建表） */
        fun coversTrim(startMs: Long, endMs: Long): Boolean =
            trimStartMs == startMs && trimEndMs == endMs
    }

    /**
     * 建表（纯算术，可在主线程调用：20 档 × 每档一次 O(帧数) 排布）。
     *
     * @param srcDelaysMs 裁剪窗口内**每个源帧**的时长（ms）—— 来自 [VideoTiming.frameDelays]
     *   （拿不到样本时间戳时是 [VideoTiming.uniformDelays]）
     * @param trim 裁剪窗口（`0/0` 已由 [VideoTiming.trimOf] 折算过）
     * @param tierUserBytes 档位用户区字节数（8M / 32M）
     * @param maxSlots 槽位上限（生产上是 [videoSlotCap] 的结果；单测会传小值）
     * @param speedSteps 要算的倍速档（默认 [SPEED_STEPS]）
     * @param msPerFrame 上次实测的**每帧总耗时**（ms；0 = 不知道）。只用来填 [Row.estimatedMs],
     *   让界面能写"预计约 x 分 y 秒"（P4）。
     * @param measuredFloorBytes 导入实测的每帧地板（B2f；0 = 没测到）。原样带进 [Table]，
     *   供界面/预算行报"按实测/按保守估算"。
     * @param bytesVerified 容量是否由实测确认；false ⇒ 每一行的 [Row.usable] 都是 false
     *   （用户口径：没实测就**不得标"可生成"**）
     */
    fun build(
        srcDelaysMs: List<Long>,
        trim: VideoTiming.Trim,
        tierUserBytes: Long,
        maxSlots: Int,
        speedSteps: IntArray = SPEED_STEPS,
        /**
         * 上次实测的**每帧总耗时**（ms；0 = 不知道）。只用来填 [Row.estimatedMs],
         * 让界面能写"预计约 x 分 y 秒"（P4）。
         */
        msPerFrame: Long = 0L,
        measuredFloorBytes: Int = 0,
        bytesVerified: Boolean = true
    ): Table {
        val rows = ArrayList<Row>(speedSteps.size)
        for (pct in speedSteps) {
            rows.add(
                when (val r = CuFileGenerator.planTimedMaterial(srcDelaysMs, pct, tierUserBytes, maxSlots)) {
                    is CuFileGenerator.TimedPlanResult.Ok -> {
                        val m = r.material
                        val slots = m.slots.size
                        val rep = m.rep
                        Row(
                            speedPct = BLEConstants.clampSpeedPct(pct),
                            sourceFrames = m.plan.sourceFrames,
                            slots = slots,
                            droppedFrames = m.plan.droppedFrames,
                            ceilingMs = m.plan.ceilingDelayMs,
                            mode = rep.mode,
                            ladder = rep.ladder,
                            guaranteedMode = rep.guaranteedMode,
                            perFrameBytes = when (rep.mode) {
                                CuRepresentation.MODE_RAW_565 -> rep.raw565 / slots
                                CuRepresentation.MODE_RAW_420 -> rep.raw420 / slots
                                // 565 增量 / 压缩档: 单帧字节由内容决定 ⇒ 报预算摊平值
                                else -> rep.cap / slots
                            },
                            budget = CuRepresentation.budgetOf(slots, tierUserBytes),
                            decodes = slots * DECODES_PER_SLOT,
                            estimatedMs = if (msPerFrame > 0L) slots * msPerFrame else 0L,
                            // 播放时长 = 各槽 delay 之和（= 设备上真实会播的时长, 见 Row.playbackMs）
                            playbackMs = m.plan.plannedTotalMs,
                            tooManySlots = false,
                            overCapacity = false,
                            bytesVerified = bytesVerified
                        )
                    }

                    // 超上限: 槽位数是"如果生成会需要多少帧", 界面据此提示"再裁短/提倍速"
                    is CuFileGenerator.TimedPlanResult.TooManySlots -> Row(
                        speedPct = BLEConstants.clampSpeedPct(pct),
                        sourceFrames = srcDelaysMs.size,
                        slots = r.slots,
                        droppedFrames = 0,
                        ceilingMs = BLEConstants.DISPLAY_CEILING_DELAY_MS,
                        mode = CuRepresentation.MODE_COMPRESSED,
                        perFrameBytes = 0L,
                        budget = CuRepresentation.budgetOf(r.slots, tierUserBytes),
                        decodes = 0,
                        estimatedMs = 0L,
                        playbackMs = 0L,
                        tooManySlots = true,
                        overCapacity = false
                    )

                    // 构造上不可达（allowCompress = true 且 n ≥ 1 ⇒ 恒有档可走）:
                    // 真出现了就按"不可用"显示, 不在这里编数字
                    is CuFileGenerator.TimedPlanResult.OverCapacity -> Row(
                        speedPct = BLEConstants.clampSpeedPct(pct),
                        sourceFrames = srcDelaysMs.size,
                        slots = 0,
                        droppedFrames = 0,
                        ceilingMs = BLEConstants.DISPLAY_CEILING_DELAY_MS,
                        mode = CuRepresentation.MODE_COMPRESSED,
                        perFrameBytes = 0L,
                        budget = r.budget,
                        decodes = 0,
                        estimatedMs = 0L,
                        playbackMs = 0L,
                        tooManySlots = false,
                        overCapacity = true
                    )

                    // 源帧为 0: 表里放一行"不可用", 界面显示"没有可用的帧"
                    is CuFileGenerator.TimedPlanResult.NoFrames -> Row(
                        speedPct = BLEConstants.clampSpeedPct(pct),
                        sourceFrames = 0,
                        slots = 0,
                        droppedFrames = 0,
                        ceilingMs = BLEConstants.DISPLAY_CEILING_DELAY_MS,
                        mode = CuRepresentation.MODE_RAW_565,
                        perFrameBytes = 0L,
                        budget = CuRepresentation.budgetOf(0, tierUserBytes),
                        decodes = 0,
                        estimatedMs = 0L,
                        playbackMs = 0L,
                        tooManySlots = false,
                        overCapacity = true
                    )
                }
            )
        }
        return Table(
            trimStartMs = trim.startMs,
            trimEndMs = trim.endMs,
            sourceFrames = srcDelaysMs.size,
            maxSlots = maxSlots,
            rows = rows,
            msPerFrame = msPerFrame,
            measuredFloorBytes = measuredFloorBytes,
            bytesVerified = bytesVerified
        )
    }
}
