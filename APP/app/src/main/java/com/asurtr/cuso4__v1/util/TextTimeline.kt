package com.asurtr.cuso4__v1.util

import com.asurtr.cuso4__v1.ble.BLEConstants
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * **文字发送的时间轴与容量算术**（纯 Kotlin、零 Android 依赖、JVM 可单测）。
 *
 * 渲染（`Canvas`/`StaticLayout`）与写入器（[CuFileGenerator]）都在别处；这里只回答
 * "要写几帧、每帧跳几个像素、每帧停多久、够不够装"—— 全部是数字，界面只负责翻译成文案。
 *
 * ## 三个参数的定稿口径（2026-09-26）
 * ```
 * 帧率   = 20 FPS 恒定（[FRAME_RATE_FPS]）—— 文字模式不做变帧率
 * 帧时长 = 50ms 恒定（[FRAME_DELAY_MS]）—— 每条记录的 delay_ms 都写它
 * 位移   = 标称 k px/帧（k = 速度 ÷ 20，用户选）＋ [bresenhamOffset] 的逐帧精确分配
 * ```
 * 于是"档位装不下"不再表现为变慢或丢帧，而是**少几帧 ⇒ 每帧多走几像素 + 帧率降到 20FPS 以下，
 * 速度不变**（[Note.SPEED_RAISED] 是历史名称）；循环点由 Bresenham 保证**首尾精确闭合**。
 *
 * ## 帧数上限从哪来（V4.10.6 改口径：**一律实测**）
 * [BLEConstants.GenTier.capacitySlots]（8M 1790 / 32M 7900）是按**压缩档典型密度 4KB/帧**
 * 折算的 **记录条数**上限。文字**到不了那个密度**：V3 一条记录有掩码 + 逐块记录
 * （每块最小 20~40B），单帧地板由**结构**决定，与画质档位几乎无关。实测（合成文字带 / 8M，见
 * `[V4.10.6]` 的探针输出）：
 *
 * | | I 帧 | 整份均摊 |
 * |---|---|---|
 * | `qscale=1`（最细） | 9,429B | 6,607B/帧 |
 * | `qscale=255`（最粗） | 8,443B | **5,377B/帧** |
 *
 * 也就是说：文字想装 1,790 帧，**记录区每帧只能摊到 4,050B**
 * （= `(7,340,032 − 16 − 10×1790 − 73,400) ÷ 1790`，即扣掉 16B 头、10B/条记录头与 1% 余量之后），
 * 而**最粗档**的实测地板是 5,377B/帧 —— 预算比地板还低 **24.7%**，
 * **结构上不可能**（真机报障："帧数 1750 接近上限时报错超出容量"就是这么来的）。
 * 所以现在：
 *
 * ```
 * 压缩档：maxFrames = min( 档位条数上限, floor( capBase ÷ (10 + 每帧地板×1.05) ) )
 *                   └ 每帧地板 = qscale=255 下"头段+中段各一个 GOP"的实测均摊
 * 原样格式：maxFrames = min( 档位条数上限, floor( (userBytes−16) ÷ (10 + 每帧字节) ) )
 * ```
 *
 * 帧数上限从此**跟着内容走**：界面报的 N 就是这一档真能写出的条数，
 * 生成端（`CuFileGenerator.measureCompressedFloorBytes` / `runTextCompressedPass`）用**同一份**
 * 实测与同一个公式。容量不够时照旧**只降帧率**（[Note.FPS_LOWERED]），速度不变。
 *
 * ## 两个实测常量（P0 探针，一行文字横向滚动 1px/帧、q=1）
 * | 笔画/行高 | I 帧 | P 帧 | 均摊 |
 * |---|---|---|---|
 * | 4px / 28px | 8,401B | 4,325B | 4,495B |
 * | 8px / 56px | 9,129B | 6,420B | 6,533B |
 * | 16px / 112px | 9,941B | 7,274B | 7,385B |
 * | 24px / 168px | 9,689B | 7,277B | 7,378B |
 *
 * 真实生成通路实测（**V4.10.6 起是"采样定档 + 单趟落盘"**，见 `CuFileGenerator.runTextCompressedPass`）：
 * **最细档**（`q=1`）整份均摊 ≈6.6KB/帧、**最粗档**（`q=255`）≈5.3KB/帧（5,377B；按 1024 计）；帧数贴上限时选中的档
 * 一般是 `q≈37~46`（实测），产物 ≈ 帧数 × 5.5KB。编码约 6~8ms/帧（PC/JVM 实测）。
 * 单帧与字号的强相关性很小（成本取决于"哪些块非平"，不是笔画多少）。
 */
object TextTimeline {

    // ══════════════════════════════════════════════════════════════════════
    // 口径常量
    // ══════════════════════════════════════════════════════════════════════

    /** 屏宽/屏高（240）：横向滚动的"间隔"与纵向滚动的"行程基数"都用它 */
    const val SCREEN_PX = 240

    /**
     * **文字模式的目标帧率：20 FPS**（每帧 [FRAME_DELAY_MS] = 50ms）—— 这是**上限**，不是恒定值。
     *
     * 口径（2026-09-26 用户定稿，两条合起来看）：
     * ```
     * 帧率   = 20 FPS（容量够时）；容量装不下所需帧数 ⇒ **降帧率**（加大 delay_ms），
     *          但 **速度绝不变** —— 不变快、也不变慢
     * 帧时长 = 容量够 ⇒ 50ms；不够 ⇒ ceil 到"用现有帧数恰好跑出所选速度"的时长
     * 位移   = 每帧 k px（k = 速度 ÷ 20，用户选）⇒ 帧数 n = round(行程 ÷ k)，再被档位上限压
     *          逐帧位移由 [bresenhamOffset] 精确分配（步长在 ⌊行程/n⌋ 与 ⌈行程/n⌉ 间交替,
     *          且 pos(n) = 行程 **精确**）⇒ **循环点首尾闭合，不会顿一下**
     * ```
     * 三条推论（都已写成用例）：
     * · **速度是硬指标**：`实际速度 ≈ 所选速度`（取整误差 ≤1px/s），任何档位都一样；
     * · **档位只决定"顺不顺"**：容量小 ⇒ 帧数少 ⇒ 每帧多走几像素 + 每帧停更久（帧率低于 20FPS）；
     * · **一趟时长与档位无关**（= `行程 ÷ 速度`）—— 换档位不会改变"扫完一遍要多久"。
     *
     * `Note.FPS_LOWERED` 就是"这一趟帧率被降到了 20FPS 以下"的标记，界面会报出实际 FPS。
     */
    const val FRAME_RATE_FPS = 20
    const val FRAME_DELAY_MS = 1000L / FRAME_RATE_FPS          // 50ms（**最快**的一帧）

    /** 全天候延迟下限（50ms = 20FPS 上限）。文字最快就是 50ms（= 下限），这里作**格式下限**与逐字延迟的下限 */
    const val MIN_DELAY_MS = BLEConstants.CU_MIN_DELAY_MS

    /**
     * 逐字模式的延迟区间（用户手填"每字几秒"）。
     *
     * 下限 = 全天候格式下限 50ms；上限 = **1 小时**（与图片项"停留时长"同一口径，
     * `CuFileGenerator.MAX_IMAGE_DELAY_MS`；`TextTimelineTest` 钉住两者同值）。
     * 逐字模式**不受 20FPS 约束** —— 它是"一张图停 N 毫秒"的语义，与图片项完全一致。
     */
    const val MIN_TYPING_DELAY_MS = MIN_DELAY_MS
    const val MAX_TYPING_DELAY_MS = 3_600_000L

    // ⚠ 这里曾经有一个 `ASSUMED_GOP = 24` 常量，唯一用途是被
    //   `TextTimelineTest.压缩档GOP与生产同源` 断言"与 CuFileGenerator.COMPRESSED_GOP 同值"。
    //   但本文件**一处都没用过它**（压缩档的 GOP 由 CuFileGenerator 自己拿），
    //   留着等于同一件事存两份常量 ⇒ 常量与那条断言一并删除。
    //   "两边必须同值"这件事在 CuFileGenerator.COMPRESSED_GOP 的注释里写明即可。

    /** 一帧 I 帧字节的**代表值**（实测 8,401~9,941B 的中上界）；探针可用时以探针为准 */
    const val DEFAULT_I_FRAME_BYTES = 9_400

    /**
     * 压缩档**每帧地板**的兜底值（字节/帧，`qscale = 255` 最粗档的实测代表值）。
     *
     * 依据（V4.10.6 实测：合成文字带 / 8M 档）：最粗档整份均摊 **5,377B/帧**、最细档 6,607B/帧；
     * 真机报障（1,750 帧报超容量）反推地板 **> 4,132B/帧**。只有"探针跑不了"的场合才用它
     * （生成进行中的预览估算）—— **正式生成一定会实测**（见 `CuFileGenerator` 的采样定档）。
     */
    const val DEFAULT_COMPRESSED_FLOOR_BYTES = 5_400

    /**
     * 实测地板的**安全余量**（%）。
     *
     * 采样段（头 + 中，各一个 GOP = 48 帧）与整份的差别有两处：①内容分布（某一段可能更密）；
     * ②步长（帧数被压小后每帧位移变大）。两处实测都在 ±2% 内（V4.10.6 探针），取 5% 留足。
     * 余量只影响"少报几帧"，**不会**让生成的产物与界面报的帧数不一致（两端同一个公式）。
     */
    const val COMPRESSED_FLOOR_MARGIN_PCT = 5

    /**
     * 整份产物的均摊密度 ÷ I 帧字节（实测：600 帧 4,127,782B ÷ 9,129B = 0.754；
     * 480 帧 0.76；96 帧 0.72 —— 取**偏保守**的 0.78，宁可"预计略大"也不要让用户
     * 看到一个比预计大一圈的文件）。
     */
    const val AVG_FRAME_RATIO_OF_I = 0.78

    const val MIN_FONT_PX = 12
    const val MAX_PAGE_FONT_PX = 60
    const val MIN_SCROLL_FONT_PX = 20
    const val MAX_SCROLL_FONT_PX = 220

    /** 滚动模式的字数上限（按**字素簇**数，不是 `String.length`） */
    const val MAX_SCROLL_CHARS = 1000

    /**
     * 速度区间 = **每帧位移 1~12 px × 20FPS**。
     *
     * 帧率固定之后，"速度"与"每帧位移"是同一个旋钮的两种说法：
     * `速度 = 每帧位移 × 20`，所以速度**只能取 20 的整数倍**（滑杆步长就是 [SPEED_STEP_PX_PER_SEC]），
     * 档位装不下时由行程真正的均摊步长决定（见 [scrollPlan]），界面据实显示。
     */
    const val SPEED_STEP_PX_PER_SEC = FRAME_RATE_FPS         // 20 px/s = 1 px/帧
    const val SPEED_MIN_PX_PER_SEC = SPEED_STEP_PX_PER_SEC   // 20 px/s = 1 px/帧
    const val SPEED_MAX_PX_PER_SEC = 12 * FRAME_RATE_FPS     // 240 px/s = 12 px/帧
    const val SPEED_DEFAULT_PX_PER_SEC = 2 * FRAME_RATE_FPS  // 40 px/s = 2 px/帧

    /** 把任意速度**吸附**到"每帧整数像素"的格点上并钳进区间（存档里的旧值也走这里） */
    fun snapSpeed(pxPerSec: Int): Int {
        val snapped = ((pxPerSec + SPEED_STEP_PX_PER_SEC / 2) / SPEED_STEP_PX_PER_SEC) *
            SPEED_STEP_PX_PER_SEC
        return snapped.coerceIn(SPEED_MIN_PX_PER_SEC, SPEED_MAX_PX_PER_SEC)
    }

    /** 速度 ⇒ **标称每帧位移**（px/帧）＝ 速度 ÷ 帧率；1 是地板（0 位移等于不动） */
    fun stepOf(speedPxPerSec: Int): Int =
        (snapSpeed(speedPxPerSec) / FRAME_RATE_FPS).coerceAtLeast(1)

    // ══════════════════════════════════════════════════════════════════════
    // 逐字模式的延迟输入（秒 ⇄ 毫秒，纯函数便于单测）
    // ══════════════════════════════════════════════════════════════════════

    /**
     * 解析用户手填的"每字延迟（秒）" ⇒ 毫秒。
     *
     * 允许整数与小数（`1` / `0.5` / `2.5`）；**非法输入返回 null**（界面据此报错，不静默套默认值）；
     * 合法但超出 `[MIN_TYPING_DELAY_MS, MAX_TYPING_DELAY_MS]` 时**钳位**（并四舍五入到毫秒）。
     */
    fun typingDelayMsFromSeconds(text: String): Long? {
        val seconds = text.trim().replace(',', '.').toDoubleOrNull() ?: return null
        if (seconds.isNaN() || seconds.isInfinite() || seconds <= 0.0) return null
        return (seconds * 1000.0).roundToLong().coerceIn(MIN_TYPING_DELAY_MS, MAX_TYPING_DELAY_MS)
    }

    /** 毫秒 ⇒ 输入框里的"秒"文本（去掉多余的 0：1000→`1`、500→`0.5`、33→`0.033`） */
    fun secondsText(ms: Long): String {
        val clamped = ms.coerceIn(MIN_TYPING_DELAY_MS, MAX_TYPING_DELAY_MS)
        if (clamped % 1000L == 0L) return (clamped / 1000L).toString()
        var s = "%.3f".format(clamped / 1000.0)
        while (s.endsWith("0")) s = s.dropLast(1)
        return s.trimEnd('.')
    }

    /**
     * **每帧密度文案**（`"5.5KB"`）—— 界面与报错文案**唯一**的每帧 KB 格式化处。
     *
     * 为什么必须一位小数：这个量就在 5~6KB 之间（实测地板 5,377B / 含余量 5,646B），
     * 整数截断会把 5.5 说成 5（V4.10.6 的文案就犯过，与文档里的 5.4~5.5KB 对不上）。
     */
    fun perFrameKbText(bytes: Int): String = "%.1f".format(bytes.coerceAtLeast(0) / 1024.0)

    /** 两种模式：单页（满屏排版）与滚动（单行平移） */
    enum class Mode { PAGE, SCROLL }

    /** 滚动方向。`UP/DOWN` 时文字**整行保持水平**、沿垂直方向平移 */
    enum class Direction {
        LEFT, RIGHT, UP, DOWN;

        val vertical: Boolean get() = this == UP || this == DOWN

        /**
         * **正向** = 内容朝右/朝下移动（`RIGHT`/`DOWN`）。
         *
         * 这个标记只有一个用处：决定循环的**行程**（见 [scrollPlan] 的 `travelPx`）——
         * 正向时必须**首尾相接（无空档）**，否则循环回去时会"从最后一个字开始重组"，
         * 看起来像字序反了（真机报障）。原因见 [scrollPlan] 的说明。
         */
        val forward: Boolean get() = this == RIGHT || this == DOWN
    }

    /** 帧数上限是被谁卡住的（界面据此给"换 32M 档"之类的建议） */
    enum class Limit {
        /** **档位条数上限** [BLEConstants.GenTier.capacitySlots]（8M 1790 / 32M 7900）—— 只有极轻的内容才碰得到 */
        CAPACITY_SLOTS,

        /** **原样格式的字节**（565 / 4:2:0 的每条记录是格式常量 ⇒ 上限是死数：84/376 与 63/282） */
        BYTE_BUDGET,

        /**
         * **压缩档的字节**（V4.10.6 新增）：按**实测每帧地板**（`qscale=255` 最粗档）折算出的条数。
         * 文字实际上永远卡在这条 —— 它就是"这一档真能写多少帧"。
         */
        COMPRESSED_BYTES
    }

    /** 计划里的"需要告诉用户的事"（用枚举而不是中文串：本项目中英双语，文案在 `strings.xml`） */
    enum class Note {
        /**
         * **容量装不下所需帧数 ⇒ 帧率被降到 20FPS 以下**（每帧停更久，速度不变）。
         *
         * 口径：速度是硬指标，档位只决定"顺不顺"。界面必须报出**实际 FPS 与每帧时长**，
         * 并说清这一档实测的帧数上限与来由（[Limit.COMPRESSED_BYTES] 或 [Limit.BYTE_BUDGET]）——
         * 换 32M 档是回到 20FPS 的唯一一条路。
         */
        FPS_LOWERED,

        /** 只走单程（不做无缝循环），循环点会有一段空屏 */
        SINGLE_PASS
    }

    /** 滚动文本的拒收原因（`null` = 通过） */
    enum class Reject { EMPTY, TOO_LONG }

    fun fontRange(mode: Mode): IntRange =
        if (mode == Mode.PAGE) MIN_FONT_PX..MAX_PAGE_FONT_PX else MIN_SCROLL_FONT_PX..MAX_SCROLL_FONT_PX

    /** 滚动模式：不换行、单行，所以只校验"非空"与"字数上限" */
    fun checkScrollText(text: String): Reject? = when {
        text.isBlank() -> Reject.EMPTY
        GraphemeClusters.count(text) > MAX_SCROLL_CHARS -> Reject.TOO_LONG
        else -> null
    }

    // ══════════════════════════════════════════════════════════════════════
    // 帧数上限
    // ══════════════════════════════════════════════════════════════════════

    /**
     * @param maxFrames 本次生成**最多写几条记录**
     * @param capBytes 档位可用字节：压缩档 = `userBytes − 16 − userBytes/100`（落盘趟真正的 cap 基数）、
     *   原样格式 = `userBytes − 16`
     * @param perFrameBytes 采用的地板字节（压缩档 = 实测地板 ×[floorWithMargin]；原样 = 格式常量）
     * @param limit 谁卡住了上限
     * @param tierCapacitySlots 档位的**记录条数上限**（[BLEConstants.GenTier.capacitySlots]：
     *   8M 1790 / 32M 7900）。单位是"4KB/帧的压缩档假设"，文字实测到不了 ⇒ 只用于文案对照
     * @param perFrameIsFloor true = [perFrameBytes] 是**实测的内容均摊地板**（压缩档）⇒ 体积估算
     *   直接乘帧数（[estimateBytesFor]）；false = 它是 **I 帧/格式常量**（原样格式、单页探针）
     *   ⇒ 走 [estimateBytes] 的 `AVG_FRAME_RATIO_OF_I` 折算
     */
    data class FrameBudget(
        val maxFrames: Int,
        val capBytes: Long,
        val perFrameBytes: Int,
        val limit: Limit,
        val tierCapacitySlots: Int = 0,
        val perFrameIsFloor: Boolean = false
    )

    /**
     * 帧数上限 —— **两种表示法各自的字节口径 + 档位条数上限**，三者取小。
     *
     * ```
     * 压缩档（kind=4）: cap = CuRepresentation.capBase(userBytes)      // 含那 1% 余量
     *                   maxFrames = min( 条数上限, floor( cap ÷ (10 + 每帧地板) ) )
     * 原样格式         : cap = userBytes − 16                          // Writer 的守卫就是 userBytes
     *                   maxFrames = min( 条数上限, floor( cap ÷ (10 + 每帧字节) ) )
     * ```
     *
     * ⚠ 压缩档的 `perFrameBytes` **必须**是 [measureCompressedFloorBytes] 的实测值
     * （`qscale=255` 最粗档的每帧地板），再过一遍 [floorWithMargin]；拿 I 帧字节或
     * 4KB 的经验值当代价都会报出一个**装不下**的帧数（V4.10.4 的真机缺陷）。
     *
     * @param iFrameBytes 每帧字节：压缩档传**实测地板**（含余量），原样格式传格式常量
     * @param compressed true = 这一趟写 `kind=4`（由 `TextFormat.V3_COMPRESSED` 决定）
     */
    fun frameBudget(
        tier: BLEConstants.GenTier,
        iFrameBytes: Int = DEFAULT_I_FRAME_BYTES,
        compressed: Boolean = false
    ): FrameBudget {
        val perFrame = iFrameBytes.coerceAtLeast(1)
        val cap = if (compressed) {
            CuRepresentation.capBase(tier.userBytes)
        } else {
            tier.userBytes - BLEConstants.CU_HEADER_SIZE
        }
        // 每条记录还要带 10B 记录头, 所以按 (10 + 每帧字节) 折算
        val byBytes = (cap / (BLEConstants.CU_RECORD_HEADER_SIZE + perFrame)).toInt()
        val byteLimited = byBytes < tier.capacitySlots
        val limit = when {
            !byteLimited -> Limit.CAPACITY_SLOTS
            compressed -> Limit.COMPRESSED_BYTES
            else -> Limit.BYTE_BUDGET
        }
        return FrameBudget(
            maxFrames = (if (byteLimited) byBytes else tier.capacitySlots).coerceAtLeast(1),
            capBytes = cap,
            perFrameBytes = perFrame,
            limit = limit,
            tierCapacitySlots = tier.capacitySlots,
            perFrameIsFloor = compressed
        )
    }

    /**
     * 实测地板 + **安全余量**（向上取整）—— 帧数上限一律用它折算。
     *
     * @param bytes 实测的每帧地板（[measureCompressedFloorBytes] 的返回值）
     */
    fun floorWithMargin(bytes: Int, marginPct: Int = COMPRESSED_FLOOR_MARGIN_PCT): Int {
        val b = bytes.coerceAtLeast(1).toLong()
        val pct = marginPct.coerceAtLeast(0).toLong()
        return ((b * (100 + pct) + 99) / 100).toInt()
    }

    /** 整份产物的体积估算（单帧 = 一个 I 帧；多帧按实测密度折算） */
    fun estimateBytes(frames: Int, iFrameBytes: Int = DEFAULT_I_FRAME_BYTES): Long {
        if (frames <= 0) return 0L
        if (frames == 1) return iFrameBytes.toLong()
        return (frames * (iFrameBytes * AVG_FRAME_RATIO_OF_I)).toLong()
    }

    /**
     * **按预算里那份"每帧字节"的语义**做体积估算（界面显示的唯一入口）。
     *
     * · 压缩档（[FrameBudget.perFrameIsFloor]）：那份字节**本身就是实测的内容均摊**
     *   ⇒ `帧数 × 它` 就是产物的量级（再按 [FrameBudget.capBytes] 封顶）。
     *   乘 `AVG_FRAME_RATIO_OF_I`(0.78) 会**少报 20%**（实测：1,284 帧报 5.6MB、实际 7.1MB）；
     * · 原样格式 / 单帧探针：它是 I 帧或格式常量 ⇒ 走 [estimateBytes] 的折算。
     *
     * 估算的方向性口径不变：**宁可报大也不要报小**（用户是按预计体积决定要不要生成的）。
     */
    fun estimateBytesFor(budget: FrameBudget, frames: Int): Long {
        if (frames <= 0) return 0L
        val raw = if (budget.perFrameIsFloor) {
            frames.toLong() * budget.perFrameBytes
        } else {
            estimateBytes(frames, budget.perFrameBytes)
        }
        return minOf(raw, budget.capBytes)
    }

    // ══════════════════════════════════════════════════════════════════════
    // 滚动计划
    // ══════════════════════════════════════════════════════════════════════

    /**
     * @param extentPx 沿运动方向的文字长度（左右 = 行宽；上下 = 行高）
     * @param travelPx 一趟要走的距离 = 文字长度 + 一个屏宽（无缝循环的周期恰好就是它）
     * @param frames 记录条数
     * @param stepPx **标称**每帧位移 = `round(行程 ÷ 帧数)`；逐帧实际位移由 [bresenhamOffset]
     *   在 `⌊行程/帧数⌋` 与 `⌈行程/帧数⌉` 之间交替（差 ≤1px），界面报的就是这个标称值
     * @param delayMs 每帧停留：容量够 ⇒ **恒 [FRAME_DELAY_MS]（50ms / 20FPS）**；
     *   容量不够 ⇒ 加大（帧率随之下降，**速度不变**）
     * @param totalMs 一趟的播放时长 = `frames × delayMs`（**不是估算**：写进 `.cu` 头的就是这个和）。
     *   它在数学上恒等于 `行程 ÷ 速度`（≈），**与档位无关**
     * @param speedPxPerSec 实际生效速度 = `round(1000 × 行程 ÷ (帧数 × 每帧时长))` ≈ 所选速度
     * @param fpsX10 实际帧率 ×10（`delayMs` 的倒数；界面按 `x.y FPS` 显示，不做浮点）
     */
    data class ScrollPlan(
        val direction: Direction,
        val frames: Int,
        val stepPx: Int,
        val delayMs: Long,
        val travelPx: Int,
        val totalMs: Long,
        val requestedSpeedPxPerSec: Int,
        val speedPxPerSec: Int,
        val estimatedBytes: Long,
        val seamless: Boolean,
        val notes: List<Note>,
        val fpsX10: Int
    ) {
        /** 帧率被容量压到 20FPS 以下（界面要报实际 FPS + 每帧时长，并建议换 32M 档） */
        val fpsLowered: Boolean get() = Note.FPS_LOWERED in notes
    }

    /**
     * 滚动模式的时间轴计划 —— **速度是硬指标，档位只决定顺不顺**。
     *
     * ```
     * k      = 速度 ÷ 20                       // 标称每帧位移（px/帧），速度吸附到 20 的整数倍
     * wanted = round(行程 ÷ k)                  // 按所选速度"想要"多少帧
     * frames = min(wanted, 帧数上限)             // 档位装不下 ⇒ 少几帧（步长变大）
     * delay  = max(50ms, round(行程 × 1000 ÷ (frames × 速度)))   // 容量不够 ⇒ **降帧率**
     * 位移_i  = bresenham(i, 行程, frames)       // round(i × 行程 ÷ frames)，首尾精确闭合
     * 实际速度 = round(1000 × 行程 ÷ (frames × delay))  ≈ 所选速度（任何档位）
     * ```
     *
     * 三条推论（都有专门用例）：
     * · **速度照做**：`实际速度 ≈ 所选速度`（取整误差 ≤1px/s），8M / 32M / 任何格式都一样；
     * · **容量不够只降帧率**：`delayMs` 变大（`Note.FPS_LOWERED`），**不变快、不变慢、不丢帧**；
     * · **循环点精确闭合**：`bresenham(frames) = 行程` ⇒ 回到第 0 帧时位移正好差一个周期，
     *   步长只会在相邻两档间交替，**不会出现"最后一帧只挪一点点"**。
     *
     * ## 行程（= 循环周期）随方向不同，这一点很关键（公式只在 [scrollTravel] 一处）
     * ```
     * 向左 / 向上（[Direction.forward] = false）：travel = 文字长度 + 240   // 带一个屏宽的空档
     * 向右 / 向下（forward = true）           ：travel = 文字长度          // **首尾相接的连续带**
     * ```
     * 为什么正向必须没有空档：内容朝右/朝下移动时，**离屏幕最近的那一端是"字尾"**（刚体平移的必然），
     * 所以从左边进来的第一个字是**最后一个字** —— 空档之后看到"界 → 世界 → 好世界 → 你好世界"
     * 这种**倒着重组**的样子（真机报障："向右/向下时最后一个字反倒第一个出现"）。
     * 正向改成首尾相接的连续带后，屏幕上永远是一条**正序**的文字带子在流动
     * （`…你好世界你好世界…`），既看不到空档，也看不到倒序重组；代价是**循环之间没有停顿**
     * （想要间隔就往文字里加空格 —— 间隔从此由内容控制，而不是写死一个屏宽）。
     * 反方向（左/上）本来就是"字头先进"，保留原来"走完一趟 → 空一屏 → 再来"的节奏。
     */
    fun scrollPlan(
        extentPx: Int,
        speedPxPerSec: Int,
        direction: Direction,
        budget: FrameBudget,
        seamless: Boolean = true
    ): ScrollPlan {
        val travel = scrollTravel(extentPx, direction)
        val requested = snapSpeed(speedPxPerSec)
        val wanted = wantedFrames(travel, requested)
        val lowered = wanted > budget.maxFrames
        val frames = wanted.coerceAtMost(budget.maxFrames).coerceAtLeast(1)
        // 每帧时长：用现有帧数"恰好跑出所选速度"（容量够时它就正好是 50ms）
        val exactDelay = travel * 1000.0 / (frames.toDouble() * requested)
        val delay = maxOf(FRAME_DELAY_MS, exactDelay.roundToLong()).coerceAtLeast(MIN_DELAY_MS)
        // 实际速度 = 1000 × 行程 ÷ (帧数 × 帧时长)
        val actualSpeed = (travel * 1000.0 / (frames * delay.toDouble())).roundToInt()
        val fpsX10 = (10_000.0 / delay).roundToInt()
        val notes = ArrayList<Note>(2)
        if (lowered) notes.add(Note.FPS_LOWERED)
        if (!seamless) notes.add(Note.SINGLE_PASS)
        return ScrollPlan(
            direction = direction,
            frames = frames,
            stepPx = ((travel.toLong() + frames / 2) / frames).toInt().coerceAtLeast(1),
            delayMs = delay,
            travelPx = travel,
            totalMs = frames * delay,
            requestedSpeedPxPerSec = requested,
            speedPxPerSec = actualSpeed,
            // 体积估算按"每帧字节"的语义走（压缩档 = 实测均摊 × 帧数，再按容量封顶）
            estimatedBytes = estimateBytesFor(budget, frames),
            seamless = seamless,
            notes = notes,
            fpsX10 = fpsX10
        )
    }

    /**
     * **一趟的行程**（= 无缝循环的周期）。方向决定要不要带一个屏宽的空档：
     * ```
     * 向左 / 向上（[Direction.forward] = false）：travel = 文字长度 + 240
     * 向右 / 向下（forward = true）           ：travel = 文字长度        // 首尾相接的连续带
     * ```
     * 抽成函数是因为**预览、生成、帧数上限实测三处都要它**（行程 → 步长 → 帧数），
     * 三处必须同值（否则"界面报的帧数"与"写出的帧数"会不一样）。
     */
    fun scrollTravel(extentPx: Int, direction: Direction): Int {
        val extent = extentPx.coerceAtLeast(1)
        return if (direction.forward) extent else extent + SCREEN_PX
    }

    /**
     * 按所选速度"**想要**"多少帧 = `round(行程 ÷ 标称步长)`（≥1）。
     *
     * 它是 [scrollPlan] 的输入，也是"压缩档帧数上限实测"要用的**乐观帧数**
     * （探针按这个帧数配置渲染器 ⇒ 步长与实际计划一致）。容量上限另由 [frameBudget] 压。
     */
    fun wantedFrames(travelPx: Int, speedPxPerSec: Int): Int {
        val travel = travelPx.coerceAtLeast(1)
        val step = stepOf(speedPxPerSec)
        return ((travel.toLong() + step / 2) / step).toInt().coerceAtLeast(1)
    }

    /**
     * 无缝循环要画**几份副本**才能盖住视窗。
     *
     * 副本按 [travelPx] 间隔摆放（正向是首尾相接的连续带 ⇒ 间隔 = 文字长度，
     * 视窗 240px 可能要 3~6 份；反向带一个屏宽空档 ⇒ 两份就够）。
     * 公式：`1 + ceil(视窗 ÷ 间隔)`（再 +1 份兜住边界处的半截）。
     */
    fun copiesFor(travelPx: Int, viewportPx: Int = SCREEN_PX): Int {
        if (travelPx <= 0) return 2                     // 退化输入（空文本）：两份，别算成几百份
        val period = travelPx
        return (1 + (viewportPx.coerceAtLeast(1) + period - 1) / period).coerceIn(2, 64)
    }

    /**
     * **Bresenham 位移分配**：第 [frameIndex] 帧沿运动方向已走的距离（px，0..travel）。
     *
     * `pos(i) = round(i × travel ÷ frames)` ⇒ 步长只取两个相邻整数（`⌊travel/frames⌋` 与
     * `⌈travel/frames⌉`，差 1px），且 **`pos(frames) = travel` 精确成立** ——
     * 这正是"循环点首尾闭合、不会顿一下"的全部根据（旧的 `i × step` 写法在
     * `step ∤ travel` 时最后一帧只走 `travel mod step` 像素，循环点会慢一下）。
     *
     * 整数实现（避免浮点）：`round(a/b) = (2a + b) / (2b)`。
     *
     * 退化情形：`frames <= 1` ⇒ **恒返回 0**（一条记录的文件是静止画面，没有"走一趟"这回事；
     * 这也意味着"`pos(frames) = travel`"这条不变式只在 `frames >= 2` 时成立 —— 用例里写明了）。
     * 越界保护：`frameIndex` 超出 `[0, frames]` 时被钳进 `[0, travel]`（单程模式只渲染
     * `0..frames-1`，永远用不到外推；钳住是为了让任何调用都不会画出屏外的怪东西）。
     */
    fun bresenhamOffset(frameIndex: Int, travelPx: Int, frames: Int): Int {
        val t = travelPx.coerceAtLeast(1)
        val n = frames.coerceAtLeast(1)
        if (n == 1) return 0
        val i = frameIndex.coerceAtLeast(0)
        return ((2L * i * t + n) / (2L * n)).toInt().coerceIn(0, t)
    }

    // ══════════════════════════════════════════════════════════════════════
    // 单页模式：放得下吗 / 最大字号是多少 / 还能放几个字
    // ══════════════════════════════════════════════════════════════════════

    /**
     * 一次排版的量测结果（**由 Android 侧供给**：`StaticLayout` 给行数与高度、
     * `Paint` 给最宽行）。纯算术层只吃这三个数字，于是"能不能放下"可以脱离 Android 单测。
     */
    data class PageMetrics(val lines: Int, val heightPx: Int, val maxLineWidthPx: Int)

    fun interface PageMeasurer {
        /** 用 [fontSizePx] 排 [text]（含手动换行符），返回量测结果 */
        fun measure(text: String, fontSizePx: Int): PageMetrics
    }

    data class PageFit(
        val fontSizePx: Int,
        /** [fontSizePx] 下的行数 */
        val lines: Int,
        val heightPx: Int,
        /** false ⇒ **最小字号都放不下**（界面必须明说"放不下"，不许悄悄截断文字） */
        val fits: Boolean
    )

    /**
     * **自动缩放**：在 `[minPx, maxPx]` 里二分找"刚好放得下"的最大字号。
     *
     * 单调性依据：字号越大，行数与行高都不减 ⇒ 总高度随字号单调不减（文字排版的基本性质）。
     * 最大字号都放得下就直接返回它（不做无谓的量测）；最小字号放不下就如实报 `fits = false`。
     */
    fun fitPage(
        text: String,
        measurer: PageMeasurer,
        minPx: Int = MIN_FONT_PX,
        maxPx: Int = MAX_PAGE_FONT_PX
    ): PageFit {
        val lo0 = minOf(minPx, maxPx)
        val hi0 = maxOf(minPx, maxPx)
        val atMax = measurer.measure(text, hi0)
        if (atMax.heightPx <= SCREEN_PX) {
            return PageFit(hi0, atMax.lines, atMax.heightPx, fits = true)
        }
        val atMin = measurer.measure(text, lo0)
        if (atMin.heightPx > SCREEN_PX) {
            return PageFit(lo0, atMin.lines, atMin.heightPx, fits = false)
        }
        var lo = lo0
        var hi = hi0
        var best = atMin
        var bestPx = lo0
        while (lo <= hi) {
            val mid = (lo + hi) / 2
            val m = measurer.measure(text, mid)
            if (m.heightPx <= SCREEN_PX) {
                best = m
                bestPx = mid
                lo = mid + 1
            } else {
                hi = mid - 1
            }
        }
        return PageFit(bestPx, best.lines, best.heightPx, fits = true)
    }

    data class PageCapacity(val charsPerLine: Int, val lines: Int, val approxChars: Int)

    /**
     * "还能放几个字"的**估算**（界面上的即时提示）。权威判据永远是 [fitPage] 的实排结果 ——
     * 换行是按词/字素簇走的，估算只用来给用户一个数量级。
     */
    fun pageCapacity(avgAdvancePx: Double, lineHeightPx: Int): PageCapacity {
        if (avgAdvancePx <= 0.0 || lineHeightPx <= 0) return PageCapacity(0, 0, 0)
        val perLine = (SCREEN_PX / avgAdvancePx).toInt().coerceAtLeast(0)
        val lines = (SCREEN_PX / lineHeightPx).coerceAtLeast(0)
        return PageCapacity(perLine, lines, perLine * lines)
    }

    // ══════════════════════════════════════════════════════════════════════
    // 位移（方向的**唯一**符号处）
    // ══════════════════════════════════════════════════════════════════════

    /**
     * 第 [frameIndex] 帧、第 [copy] 份副本的**内容位移**（像素，正 = 内容朝右/朝下移动）。
     *
     * 抽成纯函数是因为这里出过一个真机缺陷：渲染器里 LEFT/UP 与 RIGHT/DOWN 用了**同一个式子**，
     * 于是"向右/向下"看起来和"向左/向上"一模一样。符号只该在这里决定，且必须有用例钉住：
     *  · `LEFT/UP`：位移**递减**（首帧 0，内容从原位向左/上走）；
     *  · `RIGHT/DOWN`：位移**递增**（首帧 -行程，即先退到屏外，再向右/下走进来）；
     *  · `seamless`：按 `行程` 取模 ⇒ 第 `frames` 帧与第 0 帧**精确重合**（循环点接得上）。
     *
     * **位移量由 [bresenhamOffset] 给**（不是 `i × 步长`）：帧率固定 20FPS 之后，[frames] 是计划的
     * 帧数、`行程 ÷ frames` 才是真正的均摊步长；用 Bresenham 才能让最后一帧正好走完 `行程`，
     * 循环点不出现"只挪一点点"的顿挫。
     *
     * @param travelPx 无缝循环的周期（= 沿运动方向的文字长度 + 一个屏宽，见 [scrollPlan]）
     * @param frames 计划帧数（与写进 `.cu` 的记录条数一致；决定均摊步长）
     */
    fun scrollShift(
        direction: Direction,
        frameIndex: Int,
        travelPx: Int,
        frames: Int,
        seamless: Boolean,
        copy: Int = 0
    ): Int {
        val travel = travelPx.coerceAtLeast(1)
        val raw = bresenhamOffset(frameIndex, travel, frames)
        val pos = if (seamless) raw % travel else raw
        val forward = direction == Direction.RIGHT || direction == Direction.DOWN
        return if (forward) pos - travel + copy * travel else copy * travel - pos
    }

    // ══════════════════════════════════════════════════════════════════════
    // 长行的分块绘制（chunk）
    // ══════════════════════════════════════════════════════════════════════

    /**
     * 一个要绘制的分块：文本坐标系里的**块号**与它在屏幕上的 x（**已含 `-offset`**）。
     *
     * 为什么要分块：滚动模式允许 1000 个字素簇、字号到 220px ⇒ 整行可达 22 万像素宽，
     * 既不能建这么大的位图，也不该每帧把整串丢给 `drawText`。按 32~64 个簇切块后，
     * 每帧只画与视窗相交的那几块（块内的连字/整形保持完整，块间边界由
     * [GraphemeClusters] 保证不切开簇）。
     */
    data class ChunkDraw(val index: Int, val xPx: Int)

    /** 前缀和：`offsets[i]` = 前 i 块宽度之和，`offsets[n]` = 整行宽度 */
    fun chunkOffsets(chunkWidths: IntArray): IntArray {
        val out = IntArray(chunkWidths.size + 1)
        for (i in chunkWidths.indices) out[i + 1] = out[i] + chunkWidths[i].coerceAtLeast(0)
        return out
    }

    /**
     * 视窗 `[offsetPx, offsetPx + viewportPx)` 内**需要绘制**的块。
     *
     * 边界口径（有专门用例）：块的**末端正好落在视窗左边缘**、或**起点正好落在右边缘** ⇒ 都不画
     * （零像素可见）；返回值只负责"一个都不漏、也不多"，真正的裁切交给画布 `clipRect`。
     */
    fun visibleChunks(
        offsets: IntArray,
        offsetPx: Int,
        viewportPx: Int = SCREEN_PX
    ): List<ChunkDraw> {
        if (offsets.size < 2 || viewportPx <= 0) return emptyList()
        val out = ArrayList<ChunkDraw>(4)
        for (i in 0 until offsets.size - 1) {
            val x = offsets[i] - offsetPx
            val end = offsets[i + 1] - offsetPx
            if (end <= 0 || x >= viewportPx) continue
            out.add(ChunkDraw(i, x))
        }
        return out
    }
}
