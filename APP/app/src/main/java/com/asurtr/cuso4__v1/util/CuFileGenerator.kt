package com.asurtr.cuso4__v1.util

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Movie
import android.net.Uri
import android.util.Log
import com.asurtr.cuso4__v1.ble.BLEConstants
import com.asurtr.cuso4__v1.ble.BLEConstants.GenTier
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import java.io.File

/**
 * `.cu` 生成器 —— **两条彼此独立的通路**, 只共享"时长下限 50ms"这一条口径:
 *
 * | 通路 | 入口 | 表示的帧格式 | 容量策略 |
 * |---|---|---|---|
 * | GIF / MP4 | [generateFromGif] / [generateFromVideo] | 阶梯逐档试: 565 全帧(`kind=1`) → 565 行增量(`kind=2`) → 4:2:0(`kind=3`) → V3 压缩(`kind=4`) | 走 [CuRepresentation] 的阶梯, **逐档真编一遍量实际字节**, 第一个装得下的即为产物 |
 * | 图片 | [generateFromUris] | **同一条阶梯**（`kind=1 → 2 → 3`, 开关允许时 `→ 4`） | 同上; **开关只决定是否允许 `kind=4`** —— 关时前三档装不下就如实报"超出容量" |
 *
 * ```
 * 源帧序列(位图 + 该帧显示时长)  →  RGB565 大端  →  CuEncoder.Writer
 *        GIF: 逐帧时长 = GIF 自身 GCE 延迟 ÷ 播放倍速
 *        图片: 时长 = 该张图的停留时间
 * ```
 * 编码策略(增量 + 时长合并)与格式定义见 [CuEncoder]; 结构自洽校验见 [CuFileValidator]。
 *
 * 帧率规则（**参数集 2026-10-21**）: **全天候统一 20FPS（50ms/帧）** —— GIF 与图片同口径、
 * `kind=1/2/3/4` 同口径
 * （[BLEConstants.DISPLAY_CEILING_DELAY_MS] = [BLEConstants.DISPLAY_CEILING_DELAY_MS_COMPRESSED]
 * = [BLEConstants.CU_COMPRESSED_MIN_DELAY_MS] = 50, 即**两条通路唯一共享的口径**）——
 * 源帧率 × 倍速超过上限时按 [FramePacer] 丢帧（时间轴仍按所选倍速推进, 不拉慢动画）,
 * 并把丢帧数写进结果; 慢放（0.1X）与慢速 GIF **一帧不丢**。图片的每张停留时长同样以 50ms
 * 为下限（可以更长, 由用户在队列里设定）。
 *
 * 表示法阶梯（**用户规定的产品规则**: 先试 `kind=1`, 装不下再试 `kind=2`, 以此类推,
 * 最后才是 `kind=4`）见 [CuRepresentation]; **唯一算不出体积的一档是 `kind=2`**
 * （取决于相邻帧真的变了几行）⇒ 生成通路对它一律"先编一遍再量"（[runTimedMaterial]）。
 * 阶梯**不是**"兼容旧固件"的回落: 固件按"只适配当前 APP"开发, 四种 kind 都必须能解。
 *
 * 压缩通路（阶梯最后一档）的码率由**速率回环**（抬 `qscale_base` 重编）收敛到容量内;
 * 帧型是**恒定 GOP**（[COMPRESSED_GOP] = 60 帧 = 3.0 秒, 首帧恒 I）—— V4.9.6 删除了"内容自适应间隔"
 * （实测它在画质上只有 ≤0.1 灰度级/≤0.4% 的差异, 却稳定多花 2.5%~2× 的体积, 见 [COMPRESSED_GOP]）。
 *
 * ## 确定性契约
 * 压缩产物 = **f(内容, 设置)** —— 与"搜索跑了几趟""同一进程里之前生成过什么"**无关**。
 * 由两条保证（都是结构性的, 不靠约定）:
 *  1. **无跨次状态**: 不存在任何进程级记忆（旧实现的 `lastChosenQscale` 已删除）;
 *  2. **编码配置与搜索路径无关**: 帧型恒为 [COMPRESSED_GOP]（GOP 恒定, 不再按内容/容量自适应,
 *     也不再逐趟重算）⇒ 每趟试算之间只差一个 `qscale`, 是纯一维的 `bytes(q)`。
 * 回归用例: `CuCompressedGenerationTest.压缩_同一输入连续两次必须逐字节一致`（**不**调任何 reset）。
 */
object CuFileGenerator {

    private const val TAG = "CuFileGenerator"

    /**
     * 单条图片的停留时长上限 (1 小时), 与 UI 侧钳位保持一致。
     *
     * ⚠ **公开**（V4.10.3 起）是为了让 `TextTimelineTest` 钉住"逐字模式的延迟上限与它同值"
     * （`TextTimeline.MAX_TYPING_DELAY_MS`）—— 逐字模式与图片项是同一套 `.cu` 行为
     * （一张停 N 毫秒），上限自然必须一致；`TextTimeline` 是纯算术层，不能反向引用本类。
     */
    const val MAX_IMAGE_DELAY_MS = 3_600_000L

    /**
     * 图片通路的**每张停留时长** (ms) = **50ms** = 20FPS（参数集 2026-10-21）。
     *
     * 与 GIF 的每帧时长**同一下限、同一个常量来源**（[BLEConstants.DISPLAY_CEILING_DELAY_MS]）:
     * 全天候统一 50ms, 不再有"图片可以更慢/更快"的第二套口径。用户可以把它调大（轮播语义）,
     * 但不能低于它 —— 见 [imageStayDelayMs]。
     *
     * ⚠ V4.9.21: 以前这里写的是一个**独立的字面量 42**（KDoc 说"同一个来源"却没真引用）——
     * 两处一旦各自改动就会静默分叉。现在**从单一事实来源派生**（与 `CuEncoder`/`CuFileValidator` 同做法）。
     */
    const val IMAGE_STAY_DELAY_MS = BLEConstants.DISPLAY_CEILING_DELAY_MS

    /**
     * 压缩通路的 **GOP 长度**（帧）: **恒定 60**（20FPS × 60 = **锚点间隔 3.0 秒**；
     * 参数集 2026-10-21，B2g 由 24 改为 60）。
     *
     * ## 为什么是恒定的（V4.9.6 删除了"内容自适应间隔"）
     * 实测（6 类素材 × 5 种映射, 同一 q 下对照, 见规范 §5.2.5）:
     *  · **画质**: "密集 I 帧"相对"长 GOP"的差异只有 ≤0.4%（合成素材）或 ≤0.1 灰度级
     *    （真实素材; 远小于一个量化步长 ⇒ 不可见）;
     *  · **体积**: 密集 I 帧稳定多花 2.5% ~ **2×** —— I 帧要把 1350 个块塞进同一份每帧预算,
     *    逐行收窄更狠（实测 ~14.7 AC/块 vs P 帧的一倍余量）, 同样的字节换来**更差**的重建;
     *  · 省下的字节由速率搜索换成**更细的 q**（V4.9.4 起）⇒ 长 GOP 在画质与体积上同时更优。
     *
     * ## 为什么是 60（而不是 24）
     * 20FPS 下 60 帧 = **3.0 秒**一个自包含 I 帧（B2g 用户拍板）。GOP 24 在 20FPS 下只有
     * 1.2 秒, 锚点过密: 每个 I 帧都要为 1350 块发记录, 是**记录区字节的最大单项**。
     * 60 帧的代价是"拖动进度条随机定位后最多解 60 条记录"（3 秒）—— 对 240×240 @20FPS
     * 的显示端可以接受; 而**零掩码 P 帧合并**（[CuEncoder] 的
     * [CuEncoder.isZeroMaskPFrame]）把静止帧的 `delay` 并进上一条记录,
     * 于是"3 秒锚点 + 静态段只占 1~2 条记录"同时成立。
     *
     * ## 与采样窗口的关系（B2g 重新设计）
     * 采样/探针窗口必须**覆盖一个完整 GOP**（≥ [GOP_WINDOW_MS] = 60 × 50ms = 3,000ms）,
     * 否则采样里的 I 帧摊销比例与整份不一致（1 秒窗口只有 1 个 I + 19 个 P, 会把每帧字节
     * 高报约 3 倍）。见 [compressedSampleOffsets] 与 [VideoCapacity.MEASURE_WINDOW_MS]。
     *
     * 位流层没有"间隔"这个字段（只有逐帧的 I/P 标志）⇒ 改这个常量**不动格式**。
     */
    const val COMPRESSED_GOP = 60

    /** 一个 GOP 的**显示时长**（ms）= [COMPRESSED_GOP] × 50ms = **3,000ms**（采样窗口的最小长度） */
    const val GOP_WINDOW_MS = COMPRESSED_GOP * 50L

    /**
     * 逐块行解码预算（操作数口径, 与 `CuDctOps`/`CuBlockGeometry` 一致）:
     * **1024µs × 120MHz × 0.5 ≈ 61,440**, 取 60,000 留余量。
     *
     * `internal` 而非 `private`: 它是**固件那条红线的唯一常量** —— 单测直接拿它做断言
     * （`CuDecoderTest.kind4_worstRowOpsIsRecomputedFromTheFile_andStaysWithinBudget`）、
     * 预览页拿它显示"最坏块行 / 行预算"。改成别的值时, 两侧必须同时跟着走。
     */
    internal const val ROW_OPS_BUDGET = 60_000L

    /**
     * `CUPGOP` 诊断里 I 帧的**变化率占位值**: I 帧的掩码本来就全置位（1350 块）,
     * 那是**帧型**而不是"内容在变" ⇒ 记 -1 以免被误读成"整屏都在动"。
     */
    private const val RATE_NOT_APPLICABLE = -1

    /**
     * 码率预测的**经验指数** α（规范 §5.2）: `bytes(q) ≈ bytes(qRef) · (qRef/q)^α`。
     *
     * 0.8 是经验值 —— 压缩通路的实测体积随 `qscale` 的增长**慢于**线性
     * （`qscale` 翻倍只让 `bytes` 涨约 `2^0.8 ≈ 1.74` 倍）: 每块记录长度只由 `n_ac` 决定,
     * 抬 `qscale` 先让高频 AC 逐个归零（记录变短）, 而不是让"块数"线性减少; 加上逐块行
     * 预算截断与 I/P 帧掩码的共同作用, 整条 `bytes(q)` 曲线是"先慢后快"的幂律。
     * 它只用于**选起点**, 不准也不影响正确性: 反解出的 `q0` 无论偏粗偏细,
     * 后面的二分与单调性修补都会把它拉回真值附近（见 [searchQscale]）。
     */
    private const val QSCALE_ALPHA = 0.8

    /**
     * 速率搜索的**参考趟档位** = **最细档**（`qscale = 1`）—— 画质优先的起点。
     *
     * 搜索的目标是"**最细的可行档**"（规范 §5.2 ③）: 先从最细档试起,
     * 装得下就当场定案（一趟跑完）; 装不下才从 [QSCALE_WALK_START] 起 ×2 往粗抬、再在括号内二分。
     */
    private const val QSCALE_SEARCH_START = CuV3Quant.QSCALE_MIN

    /**
     * 参考趟"首帧就装不下"（`bytesRef = 0`，拿不到任何码率信息）时, 第一个候选档取 **8**。
     *
     * 纯粹是**省趟数**的确定性启发式: 从 1 一路 ×2 到 8 要 3 趟, 而这三趟在"首帧就超预算"的内容上
     * 每次都在第 0 帧中断、提供不了任何新信息。取 8 之后照旧 ×2 上抬（16→32→…→255）。
     * 它**不影响结果**: 可行/不可行仍由实测决定。
     */
    private const val QSCALE_WALK_START = 8

    /**
     * 一次速率搜索的**总趟数上界**（= 硬上界, 搜索的每一趟都从这里领号）。
     *
     * 搜索是"**夹逼出最细的可行档**"（见 [searchQscale] ③）; 最坏算路:
     * ```
     * 趟 1        参考趟（最细档 1）
     * 趟 2..12    夹逼: 最细档装得下 ⇒ 直接定案; 装不下 ⇒ 从 [QSCALE_WALK_START] 起 ×2 上抬
     *             （8→16→…→255 共 5 步）、命中后在括号内二分（≤7 步）—— 一段算路只走其中一种
     * 趟 13       不变式保险: 判失败前必须**实测过 255**（正常算路走不到）
     * 趟 14..16   末次重跑失败的向上兜底（≤ [QSCALE_FALLBACK_STEPS] = 3 步）
     * ```
     * 夹逼循环自己留出 [QSCALE_FALLBACK_STEPS] 个号的余量, 因此兜底一定有号可用;
     * 每一处都检查"号取完了没有" ⇒ 总趟数**不可能**超过 16。
     *
     * 常见路径: **最细档装得下 ⇒ 只走 1 趟**（8M 档的动画基本都如此）;
     * 容量紧的素材走"上抬 + 二分", 通常 5～9 趟。
     */
    internal const val QSCALE_PASS_LIMIT_TOTAL = 16

    /**
     * 预测起点的**目标容量**留白 = `cap - cap / 100`（即 `cap` 的 99%）。
     *
     * 为什么不直接拿 `cap` 当目标: `bytes(q)` 在 `cap` 附近会抖（掩码/截断的整数效应）,
     * 若预测起点正压在这条线上, "这一档到底装不装得下"就靠运气 —— 而二分的价值恰恰在于
     * 用**实测**把这条线夹出来。留 1% 的余量让起点落在"肯定装得下"的一侧,
     * 于是二分从"往细试"开始, 找的是**能装下的最细档**（画质优先）。
     */
    private const val QSCALE_TARGET_MARGIN_DIVISOR = 100

    /**
     * 末次重跑失败后的**兜底步数上限**: 从选定档起向上线性找 [QSCALE_FALLBACK_STEPS] 步
     * （规范 §5.2 的"≤3 步"）。步数用尽仍未成功 ⇒ 抛 [CuEncoder.BudgetExceededException]。
     *
     * 实际能走到的步数受**剩余趟号**约束（夹逼循环已为它预留 [QSCALE_FALLBACK_STEPS] 个号,
     * 见 [QSCALE_PASS_LIMIT_TOTAL]）: 这个常量是**规则上的上界**, 不是"每次都一定多跑 3 趟"。
     */
    internal const val QSCALE_FALLBACK_STEPS = 3

    /**
     * 搜索试算阶段的**进度终点**（V4.9.16）: 试算最多 [QSCALE_PASS_LIMIT_TOTAL] 趟走到这里,
     * 之后的"末次重跑"与"救援"在剩下的窗口里走完（见 [Progress]）。
     *
     * 为什么留 20%: 尾巴恰恰是最贵的部分 —— 末次重跑是**一整趟**（还要落盘）,
     * 救援更是**十整趟**（自然总量 1 + 二分 ≤8 + 落盘 1）。长视频上一趟几十秒,
     * 不给它们留位置就会出现"卡在 99%"（V4.9.15 及以前的几何份额正是如此）。
     */
    private const val SEARCH_PHASE_TO = 0.80

    /**
     * 表示法阶梯里**原样各档**（565 全帧 / 565 增量 / 4:2:0）在进度条上的终点。
     *
     * 为什么要留出后面那段: 原样各档每档**只需一趟**（几秒）, 而压缩档是"多趟搜索 + 落盘"
     * （长视频上几十秒到几分钟）⇒ 原样档只占 `50%→65%`, 剩下的窗口留给压缩搜索
     * （它自己用 [SEARCH_PHASE_TO] 与救援阶段分段, 见 [Progress]）。
     * 阶梯里**没有**压缩档时（不允许压缩的通路）原样各档直接走到 100%。
     */
    private const val RAW_TIER_PHASE_TO = 0.65

    /**
     * **单档原样试跑的墙钟上限**（V5.0.1）。
     *
     * 为什么需要：565 两档在"帧缓存形态是 4:2:0"时**只能逐帧随机取帧**
     * （[FrameStore.formForLadder] 的注释解释了为什么不为定时素材存两种形态）——
     * 真机上 `MediaMetadataRetriever.getScaledFrameAtTime` 每帧要重建解码器/seek，
     * 实测 0.5~1.2s/帧。1765 帧的视频在 57%（= 第二档 565 增量）会停 10+ 分钟，
     * 而它**本来就装不下**（预算超限只是晚点发生）。
     *
     * 上限只作用在**单档**：超时 ⇒ 放弃这一档、退下一档（压缩档），不是整个生成失败。
     * 120s 足以让短素材跑完 565 档；长素材则被降级到压缩档，用户仍拿到产物。
     */
    internal const val RAW_TIER_TIME_BUDGET_MS = 120_000L

    /**
     * 文字压缩通路里**采样定档阶段**的进度终点（V4.10.6）。
     *
     * 文字这条路的成本结构与素材通路不同：定档只编几十帧（几百毫秒），
     * 而落盘是**一整趟**全部帧（1,000+ 帧 ⇒ 几秒到几十秒）⇒ 采样只占一小截窗口。
     */
    private const val TEXT_SAMPLE_PHASE_TO = 0.30

    /**
     * **压缩档"实测容量闸门"的最小帧数**（V4.10.7）。
     *
     * 闸门（[runTimedMaterial]）只在帧数够多时才量：实测最坏内容（整幅噪声平移）在 `q=255` 下
     * 每帧约 **28KB**，而 8M 档的 cap 是 7.27MB ⇒ 任何内容在 **200 帧以内都装得下**
     * （200 × 28KB = 5.6MB < 7.27MB）⇒ 短素材不必花那 48 帧的采样代价。
     */
    private const val CAPACITY_GATE_MIN_SLOTS = 200

    /**
     * 闸门的**余地分母**：预测总量超过 cap 的 `1 + 1/32`（≈3%）才当场判"装不下"。
     *
     * 为什么留余地：闸门用的是采样段（头段+中段各一个 GOP）的**预测**，而编码器用的是整份的
     * **实测**。预测偏悲观时把本来装得下的素材判死就是**回归**，所以边界情形一律交给编码器
     * （它会给出同样带实测数字的文案）。
     */
    private const val CAPACITY_GATE_SLACK_DIVISOR = 32

    /**
     * 救援阶段的**步数上界**（只用于把剩余进度窗口均分, 不参与任何判据）。
     *
     * B2g 把救援从"整份自然总量 1 + 二分 8 + 落盘 1 = 十整趟"改成
     * **采样定档（≤ [RESCUE_SAMPLE_PASS_LIMIT] 趟, 每趟只编头段+中段各一个 GOP）+ 落盘 1 趟 +
     * 有界重试 [RESCUE_WRITE_RETRIES] 趟**。同样的素材从"每趟 1000+ 帧 × 10"降到
     * "每趟 ≤120 帧 × ≤8 + 1000+ 帧 × ≤3"。
     */
    private val RESCUE_PASS_STEPS = RESCUE_SAMPLE_PASS_LIMIT + 1 + RESCUE_WRITE_RETRIES

    /** 救援"采样定档"最多走几趟（快速路径只编 255 与一个预测档；保留常量给进度步数） */
    private const val RESCUE_SAMPLE_PASS_LIMIT = 4

    /** 救援落盘最多重试几次（预测偏乐观 ⇒ 实测超 cap ⇒ 抬 q 再落一趟; 最后一趟直接跳到 255） */
    private const val RESCUE_WRITE_RETRIES = 2

    /**
     * 救援落盘失败后每次把 q 抬多少（`1.6^0.8 ≈ 1.46` 倍字节余量）。
     *
     * V5.0.1 由 1.35 提到 1.6：真机 50s 高运动素材的采样预测偏乐观约 20%，
     * 1.35 两跳（51→68→91）仍全部超 cap，救援白跑 3 分钟后判失败。
     * 1.6 一跳即可越过真实边界；最后一跳直接到 [CuV3Quant.QSCALE_MAX]（255）保证有界收尾。
     */
    private const val RESCUE_COARSEN_FACTOR = 1.6

    /**
     * 救援"采样定档"的**目标容量**（cap 的百分比，V5.0.1）。
     *
     * 用 85% 而不是 99%：采样窗口（头段+中段 120 帧）对整份的预测会偏乐观
     * （真机整份比预测高 20%+）⇒ 按 99% 选出的 q 落盘时必超 cap。留 15% 余量后
     * 第一趟落盘通常就能成功；即使仍偏乐观，还有两跳兜底。
     */
    private const val RESCUE_TARGET_PERCENT = 85

    /**
     * 救援落盘"容量兜底"最多裁几次尾巴（V5.0.1）。
     *
     * 每次按实测字节比例裁到 cap 的 95%，正常情况下 1 次就够；上限 3 次是为了
     * 防止"帧内字节变异"导致的抖动，绝不无限循环（每次都会让帧数严格减少）。
     */
    private const val MAX_CAPACITY_TRIMS = 3

    /**
     * 救援落盘的**帧数前置留白**（百分比，V5.0.1）。
     *
     * 救援本身已经说明"等份额判不下"，而采样预测对整份会偏乐观（真机 993 帧预测
     * 4.7MB、实测 7.26MB）。直接按全量落盘通常要多跑一趟 60s 才发现超 cap；
     * 先按 95% 帧数落盘（少 5% ≈ 2~3s 播放），绝大多数情况一趟就成功。
     * 仍有 [MAX_CAPACITY_TRIMS] 次按实测字节裁剪的兜底。
     */
    private const val RESCUE_FRAME_HEADROOM_PERCENT = 95

    /** 生成结果 */
    data class CuGenerationResult(
        val success: Boolean,
        val file: File? = null,
        /** 实际写入的记录数 (增量/合并后) */
        val recordCount: Int = 0,
        val fileSize: Long = 0,
        val durationMs: Long = 0,
        val error: String? = null,
        /** **源**帧数 (GIF 自身声明的帧数 / 图片张数) —— 丢帧前的数量 */
        val sourceFrames: Int = 0,
        /** **实际显示**的帧数: 受显示上限丢帧后的数量; 无丢帧时等于 [sourceFrames] */
        val shownFrames: Int = 0,
        /** 因**显示上限**（[ceilingDelayMs]）被丢弃的源帧数 (0 = 一帧未丢) */
        val droppedFrames: Int = 0,
        /**
         * **被合并进上一条记录**的帧数（B2g）—— 含"逐字节相同"与"零掩码 P 帧"两条合并规则。
         *
         * 统计口径: `记录数 = shownFrames − mergedCount`（近似; 触到单条时长上限会多写记录）。
         * **只在开发者模式显示**（普通模式只报"生成成功", UI_COPY 规范 §3）。
         */
        val mergedCount: Int = 0,
        /** 本次使用的显示上限 (ms/帧): 恒 50 = 20FPS（全天候统一, GIF 与图片同口径） */
        val ceilingDelayMs: Long = BLEConstants.DISPLAY_CEILING_DELAY_MS,
        /** 编码族画像（[CuCodecProfile.CODEC_*]）: 565 增量 / 4:2:0 原样 / V3 块压缩 */
        val codec: Int = 0,
        /**
         * **本次生成实际用的表示法档位**（[CuRepresentation.MODE_*]）。
         *
         * 为什么必须随结果带回来: 阶梯是**逐档真编一遍量出来**才定的（`kind=2` 的体积事前算不出）,
         * 所以"这次到底用了哪一档"只有生成结束才知道 —— 界面/日志要报"实际表示法"、单测要钉
         * "产物是 kind=N"都看它。`null` = 未知（失败路径 / 图片通路以外的历史调用点）。
         */
        val mode: Int? = null,
        /**
         * **本次生成用的档位**（[GenTier.code]，tier_code 域）。
         *
         * 为什么要随结果带回来：档位是在**生成启动时**捕获的，而结果提示（"X 档生成成功"）与
         * "需重新生成"的记录都在**完成时**才发生 —— 生成期间用户切档（视频要跑几分钟）时，
         * 旧实现按"当前档位"报告，于是 Toast 报错档、`generatedTierCode` 记错档，
         * "档位变更需重新生成"这条护栏永远不会为这次错配报警。`null` = 未知（按当前档位兜底）。
         */
        val tierCode: Int? = null,
        /**
         * 压缩通路的**逐帧诊断行**（每帧一行, 格式见 [gopDiagLine]）:
         * `CUPGOP idx=… isI=… interval=… changeRate_x1000=… codedBlocks=… worstRowOps=…`
         * （`interval` 恒为 [COMPRESSED_GOP]; 其余字段是末次重跑实测的真值）。
         *
         * 非压缩通路为空列表。
         */
        val frameDiagnostics: List<String> = emptyList()
    ) {
        /** 是否发生了丢帧 (UI 必须据此提示"已到帧率上限, 开始丢帧") */
        val dropsFrames: Boolean get() = droppedFrames > 0
    }

    /** 一帧图片及其停留时长 */
    data class FrameInfo(
        val uri: Uri,
        val displayName: String,
        /**
         * 该张图片的停留时长 (ms)。**默认 [IMAGE_STAY_DELAY_MS] = 50ms**（= 20FPS 下限,
         * 与 GIF 的每帧时长同一下限）, 可以更长（照片轮播语义）, 上限 [MAX_IMAGE_DELAY_MS];
         * 写入前由 [imageStayDelayMs] 钳位。
         */
        val delayMs: Long = IMAGE_STAY_DELAY_MS
    )

    /** GIF 逐帧时长提取结果 */
    data class GifTiming(
        val delaysMs: List<Int>,
        /** true = 时长来自 GIF 自身的 GCE 块; false = 走了缺省值降级 */
        val fromGif: Boolean,
        /** 降级原因等补充说明, 无异常时为 null */
        val note: String? = null
    )

    // ══════════════════════════════════════════════════════════════════════
    // 档位预算文案 (UI 直接用)
    // ══════════════════════════════════════════════════════════════════════

    /**
     * 该档位的一句话预算说明, 显示在档位开关旁。
     *
     * **口径 = 这条通路真正会走的表示法阶梯**（唯一权威判据是
     * [CuRepresentation.planRepresentation], 与生成通路同一份决策）:
     *  · **定时素材（`allowCompress = true`）**: 报**阶梯本身**（`565 原样 → 565 增量 → 4:2:0 原样
     *    → 压缩档` 里这次会依次试的那几档）。逐档的"怎么算"必须说清:
     *    **565 原样**（相同帧并时长）/ **565 增量**（按变了多少行）/ **压缩档**（编码器压到预算内）
     *    这三档的体积**都由内容决定** ⇒ 只能标"按内容实测 / 摊到每帧多少";
     *    只有 **4:2:0 原样**的记录字节数是**格式常量**（`10 + 86,401`）⇒ 报"最多几帧"。
     *    ⚠ 以前这里只报**一个**"选定档", 而阶梯是"逐档真编一遍才知道选哪档"（`kind=1/2` 都算不出来）
     *    ⇒ 那句话把还没量的事说成了结论（V4.11.17 随阶梯改造修正）。
     *  · **两条通路都报同一条阶梯**: 图片自 V4.11.17 起也走 `kind=1 → 2 → 3`（+ 开关允许时 `→ 4`）
     *    ⇒ 这里不再有"图片固定 kind=3"的特例（[allowCompress] 只决定末尾那一档在不在）。
     *  · 帧数未知（0）⇒ 只报档位容量。
     *
     * @param frames 当前素材**真正会写出去**的帧数（图片 = 队列张数; GIF = 按倍速与显示上限
     *   排布后的槽位数）; ≤0 ⇒ 视为未知
     * @param allowCompress 该通路是否允许压缩档（GIF / MP4 通路恒 true; 图片通路 = 界面开关）
     * @param slotCap 生效的槽位上限（[VideoTimeline.effectiveSlotCap] 的结果）; 给了就追加一句
     *   "· 上限 N 帧（来源）" —— 帧数上限**随档位与实测耗时变**, 必须显示出来,
     *   否则用户切换 8M/32M 时看不出任何变化（V4.9.17 的报障）
     */
    fun budgetText(
        tier: GenTier,
        frames: Int = 0,
        allowCompress: Boolean = false,
        /** V4.9.17: 生效的槽位上限（带来源）—— 追加一句"本档上限 N 帧", 让切档位看得出来 */
        slotCap: VideoTiming.SlotCap? = null
    ): String {
        val label = "${tier.label} 档"
        // 上限那一句只对**允许压缩**的通路有意义（它才是"按 4KB/帧折算的记录条数上限"的适用对象）。
        // V4.10.7 修：以前不分通路一律追加 —— 固定 kind=3 的图片通路会显示成
        // "最多 84 帧（4:2:0 原样） · 上限 1790 帧 ≈ 1分15秒"，同一句话里两个互相矛盾的上限
        // （1790 条记录要压缩档才可能，那条通路当时根本不压缩）。
        val capNote = slotCap?.takeIf { allowCompress || frames <= 0 }?.let { cap ->
            val why = when (cap.reason) {
                // "4KB/帧"是**假设**不是结论：实拍素材实测 12~25KB/帧 ⇒ 实际能装的更少，
                // 生成时按实测判定（[runTimedMaterial] 的容量闸门会报出实测条数）。
                VideoTiming.SlotCapReason.CAPACITY -> "按本档记录条数上限（压缩档按 4KB/帧估，实拍素材更贵）"
                VideoTiming.SlotCapReason.TIME -> "按本机实测耗时（约 ${VIDEO_TIME_BUDGET_MINUTES} 分钟）"
                // B2f: 视频的真实口径 —— 实测（或保守估算）每帧字节反解出的帧数
                VideoTiming.SlotCapReason.BYTES -> {
                    val kb = TextTimeline.perFrameKbText(
                        if (cap.perFrameBytes > 0) cap.perFrameBytes
                        else VideoCapacity.CONSERVATIVE_PER_FRAME_BYTES
                    )
                    if (cap.bytesMeasured) "按实测每帧 ${kb}KB" else "未实测, 按每帧 ${kb}KB 保守估算"
                }
            }
            // 帧数上限换算成**动画时长**（用户口径: 完整可预测, 别让人自己乘）。
            // ⚠ 这是"按显示上限 50ms/帧折算的**上限时长**"，与预估行的"播放约 x"（= 各槽时长之和）不是同一个量。
            " · 上限 ${cap.slots} 帧 ≈ ${VideoTimeline.formatPlayback(cap.slots * BLEConstants.DISPLAY_CEILING_DELAY_MS)}（$why）"
        }.orEmpty()
        if (frames <= 0) {
            return "$label: 预算 ${userAreaMb(tier)}MB$capNote"
        }
        val plan = CuRepresentation.planRepresentation(frames, tier.userBytes, allowCompress)
            ?: return "$label: $frames 帧超出容量$capNote"
        val perFrameKb = TextTimeline.perFrameKbText((plan.cap / frames).toInt())
        // 4:2:0 那一档是链上唯一"每帧字节 = 格式常量"的档 ⇒ 报它的条数上限（每张/每帧都不同时）
        val p420 = tier.maxRecordsOf(BLEConstants.CU_YCBCR420_PAYLOAD.toLong())
        val ladderText = plan.ladder.joinToString(" / ") { mode ->
            when (mode) {
                CuRepresentation.MODE_RAW_565 -> "565 原样（相同帧并时长）"

                CuRepresentation.MODE_DELTA -> "565 增量（按内容实测）"

                CuRepresentation.MODE_RAW_420 -> "4:2:0 原样（最多 $p420 帧）"

                else -> "压缩档（$frames 帧摊到每帧 ${perFrameKb}KB）"
            }
        }
        return "$label: $frames 帧依次试 $ladderText$capNote"
    }

    /** 档位用户区（MB，一位小数）—— 预算文案的**唯一**算法（别再各写一份整数截断） */
    internal fun userAreaMb(tier: GenTier): String =
        "%.1f".format(tier.userBytes / 1048576.0)

    /**
     * 图片模式的**张数口径**（三个数, 全部现算 —— 界面文案不许写死任何一个）。
     *
     * @param full565 链条第一档（`kind=1` 565 全帧）口径: `maxRecordsOf(10 + 115,200)`。
     *   相同图片会并时长 ⇒ 实际能装**不少于**这个数
     * @param raw420 链条最后一档"不压缩"的档（`kind=3` 4:2:0）口径:
     *   `maxRecordsOf(10 + 86,401)` ⇒ 这是**关掉压缩**时的张数上限（每张都不同时）
     * @param compressed 允许压缩时的上限 = 本档**记录条数上限** [GenTier.capacitySlots]
     *   （实际还受实测每帧字节约束 —— 生成时按实测判定, 见 [measuredCapacityMessage]）
     */
    internal class ImageCapacity(val full565: Int, val raw420: Int, val compressed: Int)

    /**
     * 图片模式的张数口径（**唯一算法处**）: 三种"每张多少字节"的口径都走
     * [GenTier.maxRecordsOf] / [GenTier.capacitySlots] 这一条既有换算, 不另写公式。
     */
    internal fun imageCapacity(tier: GenTier): ImageCapacity = ImageCapacity(
        full565 = tier.maxRecordsOf(BLEConstants.CU_FRAME_BYTES.toLong()),
        raw420 = tier.maxRecordsOf(BLEConstants.CU_YCBCR420_PAYLOAD.toLong()),
        compressed = tier.capacitySlots
    )

    /** 生成时长预算的分钟数（文案里的"约 N 分钟"必须由它来，不许写死） */
    internal val VIDEO_TIME_BUDGET_MINUTES: Long get() = VideoTimeline.TIME_BUDGET_MS / 60_000L

    // ══════════════════════════════════════════════════════════════════════
    // 显示上限的定点规则 (生成端 / 倍速提示 / 预览页 共用这一处)
    // ══════════════════════════════════════════════════════════════════════

    /**
     * 显示上限（ms/帧）—— **恒 50ms（20FPS）, 全天候统一**（参数集 2026-10-21）。
     *
     * 上一代实现里这里是一轮"试探": 先按 40（ms）走表示法阶梯, 阶梯给出压缩档才换 42（ms）,
     * 因为两个上限会互相把对方选出来。现在硬件口径收敛成**一个上限**（50ms, GIF 与图片
     * 一视同仁）, 试探随之删除 —— 上限与帧格式、素材、倍速、档位都无关。
     *
     * 三个参数保留只是为了**不静默改变调用方的语义**（它们仍决定槽数与表示法, 见
     * [CuRepresentation.planRepresentation]）; 上限本身与它们无关。
     */
    fun displayCeilingFor(
        @Suppress("UNUSED_PARAMETER") srcDelaysMs: List<Long>,
        @Suppress("UNUSED_PARAMETER") speedPct: Int,
        @Suppress("UNUSED_PARAMETER") userBytes: Long
    ): Long = BLEConstants.DISPLAY_CEILING_DELAY_MS

    /**
     * 图片的每张停留时长（ms）: 钳到 `[IMAGE_STAY_DELAY_MS(50), MAX_IMAGE_DELAY_MS]`。
     *
     * 下限就是**全天候的 50ms**（与 GIF 一致, 与固件的 `max(delay_ms, 50)` 兜底一致）,
     * 上限是 1 小时的轮播语义。纯算术, 便于单测（见 `CuFileGeneratorTest`）。
     */
    fun imageStayDelayMs(requestedMs: Long): Long =
        requestedMs.coerceIn(IMAGE_STAY_DELAY_MS, MAX_IMAGE_DELAY_MS)

    // ══════════════════════════════════════════════════════════════════════
    // 帧型：**恒定 GOP**（规范 §5.4；V4.9.6 起不再做内容自适应）
    // ══════════════════════════════════════════════════════════════════════

    /**
     * 由 GOP 长度算出**哪些帧是 I 帧**：首帧恒为 I 帧，之后每 [gop] 帧一个。
     *
     * 间隔恒定 ⇒ `i % gop == 0` 与"按绝对位置推进"（`nextI = i + gop`）完全等价;
     * 后者是间隔会中途变化时才需要的写法, 已随自适应一起删除（V4.9.6）。
     *
     * 纯函数、只影响 `isI` 判定, **不碰位流结构**（位流里没有"间隔"字段, 只有逐帧的 I/P 标志）。
     *
     * @param gop GOP 长度（帧）; ≤0 会被钳到 1（每帧都是 I 帧 —— 只有调试才这么用）
     */
    fun gopIFlags(gop: Int, frameCount: Int): BooleanArray {
        if (frameCount <= 0) return BooleanArray(0)
        val g = gop.coerceAtLeast(1)
        return BooleanArray(frameCount) { it % g == 0 }
    }

    /**
     * 把一次压缩通路的逐帧诊断行追加进 [CuFileGenerator.CuGenerationResult.frameDiagnostics]。
     *
     * 每帧一行, 字段固定（便于 `adb logcat | grep CUPGOP` 直接对账）:
     * ```
     * CUPGOP idx=%d isI=%b interval=%d changeRate_x1000=%d codedBlocks=%d worstRowOps=%d
     * ```
     * `interval=` 恒为 [COMPRESSED_GOP]（V4.9.6 起 GOP 恒定）;
     * `changeRate_x1000` / `codedBlocks` / `worstRowOps` 是该帧编码后由编码器零代价暴露的实测值
     * （I 帧的 `changeRate_x1000=-1`, 因为它的掩码本来就全置位 —— 那是**帧型**不是内容变化）。
     * 格式与字段语义见 [gopDiagLine]。
     */
    private fun appendFrameDiagnostics(line: String, into: MutableList<String>) {
        into.add(line)
        logD(line)
    }

    /**
     * **安全日志出口** —— 本文件里**唯一**的 `android.util.Log` 接触点。
     *
     * 为什么必须隔离: 本模块没有开 `testOptions.unitTests.returnDefaultValues`, 因此单测里
     * `android.util.Log` 是"一调用就抛"的桩（`RuntimeException: Method d in android.util.Log not mocked`）,
     * 而压缩通路**每帧**都要写一行 `CUPGOP` 诊断（[appendFrameDiagnostics]）。日志一旦把异常抛给
     * 调用方, "通过内部接缝跑生产压缩通路"的 JVM 单测就会被日志炸掉 —— 而日志与
     * "能不能生成、能不能落盘"没有任何关系。失败退回 `System.err`（消息照打, 便于单测排查）,
     * 与 [CuDecoder] 的 `logW` **同一约定**: 设备上写 Logcat, 两条路都不影响业务结果。
     *
     * 四个级别各一行是让**调用点**一眼看出级别; 真正的 try/catch 与 `Log` 分发只有 [safeLog] 一份。
     */
    private fun logD(message: String) = safeLog(message) { Log.d(TAG, message) }
    private fun logI(message: String) = safeLog(message) { Log.i(TAG, message) }
    private fun logW(message: String) = safeLog(message) { Log.w(TAG, message) }
    private fun logE(message: String, t: Throwable? = null) =
        safeLog(message) { if (t == null) Log.e(TAG, message) else Log.e(TAG, message, t) }

    /**
     * [logD] / [logI] / [logW] / [logE] 的**唯一**实现（`inline` ⇒ 每次日志不多分配一个 lambda）。
     *
     * @param message 失败时原样打到 stderr 的那句话（与 [CuDecoder] 的 `logW` 一致）
     * @param block 真正的 `Log` 调用; 抛任何 [Throwable] 都被吞掉, **不得**影响调用方
     */
    private inline fun safeLog(message: String, block: () -> Unit) {
        try {
            block()
        } catch (_: Throwable) {
            System.err.println("$TAG: $message")
        }
    }

    /**
     * 组装一行诊断（**格式的唯一实现处**: 生产日志与 [CuGenerationResult.frameDiagnostics]
     * 都由它产出, 免得文案各自漂移）。
     *
     * ⚠ 单测**不调这个函数**, 而是按同一份格式解析 `frameDiagnostics` 里的文本
     * （`CuCompressedGenerationTest` 的 `诊断…` 断言、`diagnosticInt(..., """CUQ …""")`）——
     * 所以改这里的字段顺序/名字时, **测试里的正则也要一起改**。
     *
     * 字段语义见 [appendFrameDiagnostics]: 非 P 帧的 `rateX1000` 传 -1
     * （[RATE_NOT_APPLICABLE]）。
     *
     * `codedBlocks` / `worstRowOps` 都是**末次重跑实测**的真值（与落盘内容同源）:
     *  · `codedBlocks` = 该帧置位块数（= 掩码置位数 = 记录条数; I 帧恒 [CuBlockGeometry.BLOCK_COUNT]）,
     *    是 [rateX1000] 的未取整原值（两者不再互相推导）;
     *  · `worstRowOps` = 该帧最坏块行的解码操作数上界（口径见 [CuBlockEncoder.lastWorstRowOps]），
     *    即固件那条行预算红线在 APP 侧的对照数。
     */
    fun gopDiagLine(
        idx: Int,
        isI: Boolean,
        interval: Int,
        rateX1000: Int,
        codedBlocks: Int,
        worstRowOps: Long
    ): String =
        "CUPGOP idx=$idx isI=$isI interval=$interval " +
                "changeRate_x1000=$rateX1000 codedBlocks=$codedBlocks worstRowOps=$worstRowOps"

    // ══════════════════════════════════════════════════════════════════════
    // 一、图片队列 → .cu (每条记录 = 一张图 + 停留时长)
    // ══════════════════════════════════════════════════════════════════════

    /**
     * 按队列顺序生成 .cu: 每张图一帧, 时长取 [FrameInfo.delayMs] 经 [imageStayDelayMs] 钳位
     * （**下限 50ms = 20FPS, 与 GIF 同口径**）。
     * 源图统一中心裁切缩放为 240×240 (由 [loadAndResizeBitmap] 完成)。
     *
     * ## 表示法: **图片也走阶梯**（用户 2026-10-05 明确）
     * `kind=1`（565 全帧, 相同图并时长）→ `kind=2`（行增量）→ `kind=3`（4:2:0）
     * [→ `kind=4`（V3 压缩, 仅在 [allowCompress] 时）] —— **逐档真编一遍量实际字节**,
     * 第一个装得下 cap 的即为产物（引擎与 GIF/MP4 同一条, 见 [runImageLadder]）。
     *
     * ⚠ 变化说明: V4.11.17 之前图片通路是**固定 `kind=3`**（4:2:0, 86,401B/张）。
     * 现在它参与阶梯 ⇒ "一张图一条 4:2:0 记录"不再是唯一形态。**这不是回归**,
     * 是用户口径"图片也做阶梯"的直接结果; [allowCompress]（界面开关）只决定
     * **是否允许落到 `kind=4`** —— 关时前三档装不下就**如实报"超出容量"**, 绝不偷偷压缩。
     *
     * 失败时（装不下 / 解码失败）会删除半成品文件并返回 [CuGenerationResult.success] = false。
     *
     * @param allowCompress 图片模式是否允许压缩档（`kind=4`）; 界面开关, **只影响这条通路**
     * @param onProgress 生成进度（0..100, 见 [Progress]）; `null` ⇒ 不算进度
     * @param onTempFile 生成期间产生的、需要"别被缓存清理删掉"的临时路径（输出文件、落盘帧缓存）
     */
    suspend fun generateFromUris(
        context: Context,
        frames: List<FrameInfo>,
        outputDir: File,
        tier: GenTier,
        allowCompress: Boolean = false,
        onProgress: ((Int) -> Unit)? = null,
        onTempFile: ((File) -> Unit)? = null
    ): CuGenerationResult = withContext(Dispatchers.IO) {
        if (frames.isEmpty()) return@withContext fail("没有可用的帧")
        if (frames.size > 0xFFFF) return@withContext fail("帧数超出格式上限 0xFFFF（65535）")

        // 图片侧唯一与 Android 有关的东西就是"把 Uri 解成 Bitmap" ⇒ 收进一个解码器,
        // 阶梯本体（[runImageLadder]）因此与定时素材同源、且可以在 JVM 单测里跑（喂合成解码器）。
        val decoder = object : ImageFrameDecoder {
            override fun decode(i: Int): ImageFrameDecoder.DecodedImage =
                withBitmap(frames, i, context) { bitmap ->
                    // ★ **一次解码产出两种形态**: ①/② 档读 565、③/④ 档读三平面, 两者同出于这一张位图
                    //   ⇒ 整条阶梯只解一遍（缓存形态 = [FrameStore.Form.BOTH]）。
                    ImageFrameDecoder.DecodedImage(
                        planes = toYcbcr420(bitmap),
                        raster = bitmapToRgb565(bitmap)
                    )
                }
        }
        return@withContext try {
            runImageLadder(
                names = frames.map { it.displayName },
                stays = LongArray(frames.size) { imageStayDelayMs(frames[it].delayMs) },
                outputDir = outputDir,
                tier = tier,
                allowCompress = allowCompress,
                decoder = decoder,
                onProgress = onProgress,
                onTempFile = onTempFile,
                guard = currentRunGuard()
            )
        } catch (e: CancellationException) {
            throw e                                  // 取消就是取消（不被下面的兜底翻译成"失败"）
        } catch (e: Exception) {
            logE("图片生成失败", e)
            fail(e.message ?: "未知错误")
        }
    }

    /** 解一张图 → 交给 [block]（两种形态各自的转换） → **无论成败都回收位图** */
    private inline fun <T> withBitmap(
        frames: List<FrameInfo>,
        i: Int,
        context: Context,
        block: (Bitmap) -> T
    ): T {
        val bitmap = loadAndResizeBitmap(context, frames[i].uri)
            ?: throw FrameUnavailableException(i, "无法加载图片: ${frames[i].displayName}")
        return try {
            block(bitmap)
        } finally {
            bitmap.recycle()
        }
    }

    /**
     * 图片解码接缝: **第 i 张图的两种形态, 一次解码产出**
     * （`kind=1/2` 要 565 整帧, `kind=3/4` 要 4:2:0 三平面）。
     *
     * 为什么接口是"一次给两种"而不是两个方法: 图片解码（`BitmapFactory`）是这条通路上**最贵**的
     * 一步, 而两种形态同出于那一张位图。分成两个方法就会被调用方解两遍 —— 阶梯有四个档,
     * 那正是"白解一遍"的来源。这里是**唯一**能保证"每张图只解一次"的写法。
     *
     * 抽出来还为了让**图片通路的阶梯本体**（[runImageLadder]）与 Android 解耦:
     * 生产上由 `Bitmap` 实现, JVM 单测喂一个合成实现就能跑完整的阶梯（见 `CuImageLadderTest`）。
     * 取不到那一张图时抛 [FrameUnavailableException]（带图片名）, 由生成器翻译成用户文案。
     */
    internal interface ImageFrameDecoder {
        /** 解一次第 [i] 张图, 同时给出两种形态 */
        fun decode(i: Int): DecodedImage

        /** 第 [i] 张图的两种形态 */
        class DecodedImage(val planes: Ycbcr420Planes, val raster: ByteArray)
    }

    /**
     * **图片通路的阶梯本体**（Android-free）: 逐档生成-测量, 第一个装得下 cap 的档即为产物。
     *
     * 复用定时素材那条下半程（[runTimedMaterial]）—— 图片与它只差"没有排布这一步":
     * 一张图一条记录、停留时长由用户设定（[FramePacer.identity] 造一个恒等的 pacing 计划）。
     * 于是三条通路（GIF / MP4 / 图片）的阶梯、帧缓存、进度契约、失败收尾**只有一份实现**。
     *
     * ## 帧缓存: **每张图只解一次**（[FrameStore.Form.BOTH]）
     * 抽取段对每张图调**一次** [ImageFrameDecoder.decode] 并把两种形态都写进仓 ⇒ 不管阶梯最后落在
     * ①/②（读 565）还是 ③/④（读三平面）, **都不必再解第二遍**。"抽了用不上"这种浪费在结构上不存在。
     * 代价是仓占 `115,200 + 86,400` 字节/张（[FrameStore.decide] 照旧按内存/磁盘余量决定放哪或干脆不缓存 ——
     * 不缓存时退回逐趟解码, 产物不变）。
     *
     * @param allowCompress 是否允许第 ④ 档（`kind=4`）—— 图片模式的界面开关; 关时前三档
     *   装不下就如实报"超出容量"（**不偷偷压缩**）
     * @param names 逐张图片的显示名（失败文案里点名"是哪一张"）
     */
    internal fun runImageLadder(
        names: List<String>,
        stays: LongArray,
        outputDir: File,
        tier: GenTier,
        allowCompress: Boolean,
        decoder: ImageFrameDecoder,
        onProgress: ((Int) -> Unit)? = null,
        onTempFile: ((File) -> Unit)? = null,
        guard: RunGuard? = null
    ): CuGenerationResult {
        val n = stays.size
        if (n == 0) return fail("没有可用的帧")
        val rep = CuRepresentation.planRepresentation(n, tier.userBytes, allowCompress)
            ?: return fail("没有可用的帧")
        val slots = List(n) { FramePacer.Slot(it, stays[it]) }
        val pacerPlan = FramePacer.identity(stays.toList())
        val outputFile = File(outputDir, "animation_${System.currentTimeMillis()}.cu")
        onTempFile?.invoke(outputFile)

        // 直取源（缓存不可用/未命中时的退路）: 每次调用解一次图 —— 与缓存路径**逐字节同源**
        val source = object : FrameSource {
            override fun planeAt(i: Int): Ycbcr420Planes = decoder.decode(i).planes
            override fun rasterAt(i: Int): ByteArray = decoder.decode(i).raster
        }
        // 抽取段: 每张图**只解一次**, 两种形态一起入仓（见 runImageLadder 的 KDoc）
        val materializer = FrameMaterializer { _, slotIndex, store ->
            val decoded = decoder.decode(slotIndex)
            when (store.form) {
                FrameStore.Form.PLANES_420 -> store.putPlanes(slotIndex, decoded.planes)
                FrameStore.Form.RASTER_565 -> store.putRaster(slotIndex, decoded.raster)
                FrameStore.Form.BOTH -> {
                    store.putPlanes(slotIndex, decoded.planes)
                    store.putRaster(slotIndex, decoded.raster)
                }
            }
            true
        }
        val decision = FrameStore.decide(n, FrameStore.Form.BOTH, outputDir)
        decision.store?.scratchFile?.let { f -> onTempFile?.invoke(f) }
        logI(
            "CUIMG frames=$n allowCompress=$allowCompress " +
                    "ladder=${rep.ladder.map { CuRepresentation.modeName(it) }} ${decision.note}"
        )
        return runTimedMaterial(
            TimedMaterial(
                outputFile, tier, TimedMaterialPlan(slots, stays, pacerPlan, rep),
                source, "图片转换失败",
                materializer = materializer,
                frameStore = decision.store,
                guard = guard
            ),
            onProgress
        )
    }

    // ══════════════════════════════════════════════════════════════════════
    // 二、GIF → .cu (逐帧时长来自 GIF 自身 ÷ 播放倍速)
    // ══════════════════════════════════════════════════════════════════════

    /**
     * 只读 GIF 的逐帧时长, 不生成文件 (供 UI 预览与倍速提示)。
     * 读不到 GCE 时返回单元素列表 + [GifTiming.fromGif] = false。
     */
    fun readGifTiming(context: Context, gifUri: Uri): GifTiming {
        return try {
            val bytes = context.contentResolver.openInputStream(gifUri)?.use { it.readBytes() }
                ?: return GifTiming(listOf(GifDelayParser.DEFAULT_DELAY_MS), false, "无法打开 GIF")
            val parsed = GifDelayParser.parse(bytes)
            if (parsed.delaysMs.isEmpty()) {
                GifTiming(listOf(GifDelayParser.DEFAULT_DELAY_MS), false, parsed.error ?: "未读到帧时长")
            } else {
                GifTiming(parsed.delaysMs, true, parsed.error)
            }
        } catch (e: Exception) {
            GifTiming(listOf(GifDelayParser.DEFAULT_DELAY_MS), false, e.message)
        }
    }

    // ══════════════════════════════════════════════════════════════════════
    // 生成：**定时素材**（GIF / MP4）的公共下半程
    // ══════════════════════════════════════════════════════════════════════
    //
    // 素材前端的差异只有两件事：①"逐帧时长从哪来"（GIF 的 GCE / MP4 的样本 PTS）
    // ②"第 i 帧的画面怎么取"（`Movie.draw` / `MediaMetadataRetriever`）。
    // 其余全部——显示上限与丢帧、表示法阶梯、速率搜索、落盘、进度、结果与失败文案——
    // **只有这一份实现**：两条前端都必须经 [planTimedMaterial] + [runTimedMaterial]，
    // 于是"MP4 与 GIF 走同一条编解码通路"是**结构性**保证，而不是靠两份代码同步维护。

    /** 取帧供给函数：给**源帧序号**，要一张 240×240 位图；取不到返回 null。 */
    internal fun interface TimedFrameSupplier {
        fun frameAt(srcIndex: Int): Bitmap?
    }

    /** [planTimedMaterial] 的产物：槽位表 + 逐槽时长 + 表示法**阶梯**（见 [CuRepresentation.RepPlan]）。 */
    internal class TimedMaterialPlan(
        val slots: List<FramePacer.Slot>,
        val stays: LongArray,
        val plan: FramePacer.Plan,
        val rep: CuRepresentation.RepPlan
    )

    /** 规划结果：要么可用，要么三种明确失败（文案由调用方按素材类型给出）。 */
    internal sealed class TimedPlanResult {
        class Ok(val material: TimedMaterialPlan) : TimedPlanResult()

        /** 槽位数为 0（源帧全被裁掉/时长不可用） */
        object NoFrames : TimedPlanResult()

        /**
         * 槽位数超过 `maxSlots`（**定时素材的帧数上限**：硬上限 / 档位容量 / 实测时长三者取小，
         * 见 [VideoTimeline.effectiveSlotCap]）。
         * GIF 不传上限 ⇒ 永远走不到这一支。
         */
        class TooManySlots(val slots: Int, val maxSlots: Int) : TimedPlanResult()

        /**
         * 阶梯清单为空 —— **构造上不可达**：`planRepresentation` 对 `n ≥ 1` 恒给出非空清单
         * （`kind=2` 那一档永远在清单里, 它装不装得下只能实测）。
         * "全档都装不下"这个结论因此由生成通路在**实测之后**给出（走既有的预算超限/超容量文案）。
         */
        class OverCapacity(val budget: CuRepresentation.Budget) : TimedPlanResult()
    }

    /**
     * **定时素材的公共规划**（纯算术：显示上限 → 丢帧 → 表示法**阶梯清单**）。
     *
     * ⚠ 这里**只给清单, 不定档**: 阶梯第 ② 档（565 行增量）的体积取决于内容, 事前算不出
     * ⇒ 真正用哪一档由 [runTimedMaterial] 逐档"生成-测量"决定。
     *
     * `internal` 而非 `private`: JVM 单测直接断言"给定源帧时长 + 倍速 + 档位 ⇒ 槽位/丢帧/阶梯",
     * 不需要 Android（见 `CuTimedMaterialTest`）。
     *
     * @param srcDelaysMs 每个**源帧**的显示时长（ms）—— GIF 来自 GCE、MP4 来自样本 PTS 差
     * @param speedPct 播放倍速（×100，0.1X~2.0X）
     * @param userBytes 档位用户区字节数
     * @param maxSlots 槽位数上限（**必须由调用方传** `ImageQueueViewModel.slotCap().slots`；
     *   V4.9.17 起 GIF 与视频共用同一条上限；默认值 = 本档容量上限, 只是"没传时的兜底"）
     */
    internal fun planTimedMaterial(
        srcDelaysMs: List<Long>,
        speedPct: Int,
        userBytes: Long,
        maxSlots: Int = Int.MAX_VALUE
    ): TimedPlanResult {
        val ceiling = displayCeilingFor(srcDelaysMs, speedPct, userBytes)   // 恒 50ms，见其 KDoc
        val plan = FramePacer.plan(srcDelaysMs, speedPct, ceiling)
        val n = plan.slots.size
        if (n == 0) return TimedPlanResult.NoFrames
        if (n > maxSlots) return TimedPlanResult.TooManySlots(n, maxSlots)
        // 按**最终槽数**出阶梯: cap / ratio 都与将要写入的文件同源; 定时素材通路允许走到压缩档
        val rep = CuRepresentation.planRepresentation(n, userBytes, allowCompress = true)
            ?: return TimedPlanResult.OverCapacity(CuRepresentation.budgetOf(n, userBytes))
        return TimedPlanResult.Ok(
            TimedMaterialPlan(plan.slots, LongArray(n) { plan.slots[it].delayMs }, plan, rep)
        )
    }

    /**
     * 槽位超上限的**唯一文案处**（生成前检查与 UI 预估共用，免得两处口径不同）。
     *
     * V4.9.17: 带上**"上限是从哪来的"**；V4.9.18 起只剩两种来源（档位容量 / 实测时长）——
     * 只说"上限 N 帧"用户没法判断该怎么办: 是换 32M 档（容量那条）还是提高倍速（时长那条）。
     *
     * @param noun 素材类型（"视频" / "动画" / "素材"）
     * @param reason 上限来源；`null` ⇒ 只报数字（个别调用点拿不到来源）
     */
    internal fun slotCapMessage(
        slots: Int,
        maxSlots: Int,
        noun: String = "素材",
        reason: VideoTiming.SlotCapReason? = null,
        /**
         * 当前生成档位 —— **只用来决定"要不要建议换档"**。
         *
         * ⚠ 曾经无条件写死"换 32M 档可放宽到 7900 帧"，于是在 **32M 档**下这句话变成
         *   "本档上限 7900 帧 … 换 32M 档可放宽到 7900 帧"（自己跟自己比）。
         *   `null` = 调用方不知道档位（保持旧文案，不猜）。
         */
        tier: GenTier? = null,
        /**
         * [VideoTiming.SlotCapReason.BYTES] 时的**含余量每帧字节**与"是否实测"
         * （B2f：文案必须说清这个上限是量出来的还是按 25KB/帧保守估的）。
         */
        perFrameBytes: Int = 0,
        bytesMeasured: Boolean = true
    ): String {
        val upgrade = if (tier == GenTier.TIER_32M) {
            ""                                            // 已是最大档：没有"换更大档"这条路
        } else {
            "；换 32M 档可放宽到 ${GenTier.TIER_32M.capacitySlots} 帧"
        }
        val why = when (reason) {
            VideoTiming.SlotCapReason.CAPACITY ->
                "（$maxSlots 帧 = 本档**记录条数**上限 ≈ ${VideoTimeline.formatPlayback(maxSlots * BLEConstants.DISPLAY_CEILING_DELAY_MS)} 动画" +
                        "$upgrade。⚠ 那是按" +
                        "**压缩后 4KB/帧**估的条数，实拍素材实测 12~25KB/帧 ⇒ 实际装得下的更少，" +
                        "生成时会按实测报出「本档最多 N 帧」）"

            VideoTiming.SlotCapReason.TIME ->
                "（$maxSlots 帧 = 本机实测每帧耗时算出的时长预算，约 $VIDEO_TIME_BUDGET_MINUTES 分钟）"

            // B2f: 视频的真实容量口径 —— 实测（或保守估算）的每帧字节反解出来的帧数。
            // 与生成端 capacityGateText 同一个 frameBudget 公式，不再出现"界面按 4KB 估"的第二个数。
            VideoTiming.SlotCapReason.BYTES -> {
                val kb = TextTimeline.perFrameKbText(
                    if (perFrameBytes > 0) perFrameBytes else VideoCapacity.CONSERVATIVE_PER_FRAME_BYTES
                )
                val src = if (bytesMeasured) "实测" else "未实测, 按保守值"
                "（$maxSlots 帧 = 按${src}每帧 ${kb}KB 折算的**字节上限**" +
                        (if (bytesMeasured) "" else "，可能生成失败") +
                        "；换 32M 档可放宽到 ${GenTier.TIER_32M.capacitySlots} 帧的记录条数上限）"
            }

            null -> ""
        }
        return "${noun}过长：按当前裁剪与倍速仍需 $slots 帧（上限 $maxSlots 帧）$why。" +
                "请用「裁剪」再截短一段，或提高播放倍速"
    }

    /**
     * 把取帧供给函数包成 [FrameSource]（两条取帧路径都从**同一个源帧**取）：
     * 压缩/4:2:0 走三平面, 565 走整帧字节。
     *
     * 取不到帧 ⇒ 抛 [FrameUnavailableException]（**不**静默给一张黑帧）：
     * 宁可整份失败并带帧号, 也不要产出一个"某几帧是黑的"的文件。
     */
    internal fun timedFrameSource(
        slots: List<FramePacer.Slot>,
        supplier: TimedFrameSupplier
    ): FrameSource = object : FrameSource {
        override fun planeAt(i: Int): Ycbcr420Planes {
            val bitmap = supplier.frameAt(slots[i].srcIndex) ?: throw FrameUnavailableException(i)
            return try {
                toYcbcr420(bitmap)
            } finally {
                bitmap.recycle()
            }
        }

        override fun rasterAt(i: Int): ByteArray {
            val bitmap = supplier.frameAt(slots[i].srcIndex) ?: throw FrameUnavailableException(i)
            return try {
                bitmapToRgb565(bitmap)
            } finally {
                bitmap.recycle()
            }
        }
    }

    /**
     * 某一槽位取不到帧（携带槽位号, 便于把错误定位到具体时间点）。
     *
     * @param message 默认按"第 N 个显示槽位"说（定时素材）; 图片通路传自己的那句话
     *   （"无法加载图片: xxx.jpg" —— 那里"第 N 个显示槽位"不如文件名有用）
     */
    internal class FrameUnavailableException(
        val slotIndex: Int,
        message: String = "第 ${slotIndex + 1} 个显示槽位取不到画面"
    ) : Exception(message)

    /**
     * 把**已经缓存好的帧**当成取帧源（P2）。
     *
     * 与 [timedFrameSource] 的关系: 后者是"每次要帧就现解码", 这个是"从仓库里拿"。
     * 两者的 `planeAt`/`rasterAt` 语义**完全一致**（同一批帧、同一形态），
     * 所以编码器根本不知道自己在读哪一种 —— 这也是"缓存路径 vs 直取路径产物逐字节相同"
     * 这条契约能成立的原因。
     */
    internal fun storedFrameSource(store: FrameStore): FrameSource = object : FrameSource {
        override fun planeAt(i: Int): Ycbcr420Planes = store.planes(i)
        override fun rasterAt(i: Int): ByteArray = store.raster(i)
    }

    /**
     * **生成期的"还能不能继续"**（V4.9.13）。
     *
     * 为什么需要它：生成是一件"几十秒到几分钟、还往磁盘写文件"的长活。用户随时可能
     * 清空队列、导入 `.cu`、换素材，或者干脆退出 App —— 这些情况下**旧任务必须立刻停手**，
     * 否则它会继续占着共享的转换缓冲、继续往 `cacheDir` 写、跑完还会按"只保留最新一份"
     * 把**新任务的产物删掉**（用户报障的"重新生成就失败"就是这么来的）。
     *
     * 判据由调用方给（生产上是协程 `Job.isActive`），实现方在**每个编帧/抽帧的边界**检查；
     * 不成立就抛 [kotlinx.coroutines.CancellationException]（协程标准取消信号，
     * 不会被"预算超限/取帧失败"那两条错误分支吞掉，也不会给用户弹错误提示）。
     */
    internal fun interface RunGuard {
        fun isActive(): Boolean
    }

    /**
     * 检查一次"还能不能继续"；不成立就抛取消信号。
     *
     * 放在每帧边界（而不是每趟）: 一帧的编码是毫秒级, 这点开销可以忽略,
     * 换来的是"用户一清空队列, 生成立刻停".
     */
    private fun requireActive(guard: RunGuard?) {
        if (guard != null && !guard.isActive()) {
            throw CancellationException("生成已取消")
        }
    }

    /**
     * 取**当前协程**的取消状态做成 [RunGuard]（三个生产入口共用: 定时素材 / 图片 / 文字）。
     *
     * `job?.isActive != false`: 拿不到 Job（例如在没有协程上下文的环境里被调用）时按"仍可继续"处理,
     * 不能因为"问不到"就把生成直接掐掉。
     */
    internal suspend fun currentRunGuard(): RunGuard {
        val job = currentCoroutineContext()[Job]
        return RunGuard { job?.isActive != false }
    }

    // ══════════════════════════════════════════════════════════════════════
    // 生成：文字（kind=4 压缩 / 兼容原样两种）
    // ══════════════════════════════════════════════════════════════════════

    /**
     * **单帧探针**：把一帧按最细档（`qscale = 1`、不限每帧预算）编出来，量它真实的字节数。
     *
     * 成本：一次渲染 + 一次编码（约 10ms）。失败 ⇒ 退回 [TextTimeline.DEFAULT_I_FRAME_BYTES]
     * （实测代表值，宁可保守）。
     *
     * ⚠ **它不再是帧数上限的依据**（V4.10.6 改口径）：帧数上限按 [measureCompressedFloorBytes]
     * 的**最粗档地板**折算（见那里的说明）。这里留下的用途是诊断/对照 ——
     * "最细档 vs 最粗档差多少"是判断内容难易的观测出口（`TextGenerationTest` 钉住两者的关系）。
     */
    internal fun probeCompressedFrameBytes(planes: Ycbcr420Planes): Int {
        val payload = CuBlockEncoder().encodeFrame(
            planes.y, planes.cb, planes.cr,
            isI = true,
            qscaleBase = CuV3Quant.QSCALE_MIN,
            budgetBytes = Int.MAX_VALUE,
            rowOpsBudget = ROW_OPS_BUDGET
        )
        return payload?.size ?: TextTimeline.DEFAULT_I_FRAME_BYTES
    }

    // ── 压缩档的**采样定档**（V4.10.6）────────────────────────────────────
    //
    // 为什么要采样、而不是"整份试算一遍"：定档要在几个 qscale 之间挑，每趟都是
    // "渲染 + 编码全部帧"，8M 档满帧（1,200+ 帧）一趟就是十几秒（真机口径："很容易卡 99%"）。
    // 而单帧体积只与**内容密度**有关、与"第几帧"无关 ⇒ 头段 + 中段各一个 GOP（48 帧）
    // 就能把整份体积预测到 ±1% 以内（V4.10.6 实测偏差 −0.02%~−0.22%）。
    // 于是：定档只花几百毫秒（采样趟），**落盘只跑一趟**（[runTextCompressedPass]）。

    /**
     * **采样段起点**：`0` 与 `frames/2`（对齐 [COMPRESSED_GOP] ⇒ 两段的第 0 帧都是 I 帧，
     * 与生产上的 `i % GOP == 0` 同相）。
     *
     * 帧数不足两段时只采头段；连一个 GOP 都不到时采整份（`[0]`，采样器自己会按帧数截断）。
     */
    internal fun compressedSampleOffsets(frames: Int, span: Int = COMPRESSED_GOP): IntArray {
        val s = span.coerceAtLeast(1)
        if (frames <= 0) return IntArray(0)
        if (frames <= s) return intArrayOf(0)
        val mid = (frames / 2) / s * s
        return if (mid >= s && mid + s <= frames) intArrayOf(0, mid) else intArrayOf(0)
    }

    /** 一次采样的结果：字节数 **与帧数**（两者一起才谈得上"每帧地板"） */
    internal class SampleBytes(val bytes: Long, val frames: Int) {
        /** 每帧均摊（**向上取整** —— 宁可高估，不要报出一个装不下的帧数） */
        fun perFrameBytes(): Int =
            if (frames <= 0) 0 else ((bytes + frames - 1) / frames).toInt()
    }

    /**
     * 在 [offsets] 指定的各段上按 [qscale] 编一遍（**不限每帧预算** = [BudgetPolicy.NATURAL]，
     * `cap = Long.MAX_VALUE` ⇒ 采样趟不会因超容量中断），返回采样总字节数与总帧数。
     *
     * 采样段是**源的一个窗口**：把采样内的第 j 帧映到 `off + j`（渲染器按帧号现渲染，
     * 所以"配置好行程与帧数"是调用方的责任 —— 见 `TextRenderer` 与 [measureCompressedFloorBytes]）。
     */
    internal fun sampleCompressedBytes(
        source: FrameSource,
        frames: Int,
        offsets: IntArray,
        qscale: Int,
        guard: RunGuard? = null
    ): SampleBytes {
        var bytes = 0L
        var count = 0
        for (off in offsets) {
            val n = minOf(COMPRESSED_GOP, frames - off)
            if (n <= 0) continue
            val view = object : FrameSource {
                override fun planeAt(i: Int): Ycbcr420Planes = source.planeAt(off + i)
                override fun rasterAt(i: Int): ByteArray = source.rasterAt(off + i)
            }
            val stays = LongArray(n) { BLEConstants.DISPLAY_CEILING_DELAY_MS }
            val attempt = encodeCompressedFrames(
                cursor = FrameCursor(n, view),
                stays = stays,
                gop = COMPRESSED_GOP,
                cap = Long.MAX_VALUE,
                qscale = qscale,
                onPayload = null,
                onFrame = null,
                policy = BudgetPolicy.NATURAL,
                guard = guard
            )
            // 取不到帧等异常: 这一段不计入（帧数也如实不加），最终由调用方退回兜底值
            if (!attempt.fits) continue
            bytes += attempt.bytes
            count += n
        }
        return SampleBytes(bytes, count)
    }

    /**
     * **半 GOP 采样 + 归一化成整 GOP**（V5.0.1，修"前 3 秒探针低估中段"）。
     *
     * ## 要解决的问题
     * 导入实测原来只编**前 3 秒的一个 GOP（60 槽）**。用户素材前 3 秒较静
     * （实测 3,483B/帧），中段是运动画面，生成端容量闸门（头段+中段各 60 槽）实测
     * **4,574B/帧** ⇒ 界面按 3,483 报"1,790 帧能装下"，生成到 57% 被闸门拒掉。
     *
     * 但直接把探针改成"头段+中段各 60 槽"会让导入实测从 60 帧涨到 120 帧
     * （真机约 +18s）。这里用 **30 槽/段**（仍 60 帧总量），再按 GOP 结构归一化：
     *
     * ```
     * 30 槽窗口 = 1 个 I + 29 个 P
     * 整 GOP 预测 = I + (GOP-1) × mean(P)      // GOP = 60
     * ```
     *
     * I 帧按整 GOP 平摊后，`perFrameBytes` 与生成闸门的 60 槽口径**同一量纲**。
     * 实测同一素材：头段 30 槽归一化 ≈ 3.5KB、中段 ≈ 5.6KB、两段平均 ≈ 4.6KB，
     * 与闸门 4.574KB 吻合（不归一化则约 5.2KB，会过裁 13%）。
     *
     * @param span 每个采样窗口的槽位数（默认半 GOP = 30）；短素材不足一个窗口时按实际帧数
     *   **退回** [sampleCompressedBytes]（不做 I/P 归一化）
     */
    internal fun sampleCompressedGopBytes(
        source: FrameSource,
        frames: Int,
        offsets: IntArray,
        qscale: Int,
        span: Int = COMPRESSED_GOP / 2,
        guard: RunGuard? = null
    ): SampleBytes {
        if (span <= 0) return SampleBytes(0, 0)
        // 短素材：连半 GOP 都不到 ⇒ 直接按实际帧数编（与旧口径一致；长视频才需要归一化）
        if (frames <= span) {
            return sampleCompressedBytes(source, frames, offsets, qscale, guard)
        }
        var bytes = 0.0
        var count = 0
        for (off in offsets) {
            val n = minOf(span, frames - off)
            if (n <= 0) continue
            val view = object : FrameSource {
                override fun planeAt(i: Int): Ycbcr420Planes = source.planeAt(off + i)
                override fun rasterAt(i: Int): ByteArray = source.rasterAt(off + i)
            }
            val stays = LongArray(n) { BLEConstants.DISPLAY_CEILING_DELAY_MS }
            var iBytes = 0L
            var pBytes = 0L
            var pCount = 0
            val attempt = encodeCompressedFrames(
                cursor = FrameCursor(n, view),
                stays = stays,
                gop = COMPRESSED_GOP,
                cap = Long.MAX_VALUE,
                qscale = qscale,
                onPayload = { payload, _, _, isI, _, _ ->
                    if (isI) {
                        iBytes += payload.size
                    } else {
                        pBytes += payload.size
                        pCount++
                    }
                },
                onFrame = null,
                policy = BudgetPolicy.NATURAL,
                guard = guard
            )
            if (!attempt.fits) continue
            // 窗口内没有 I 帧（理论上不会：GOP 首帧恒为 I）⇒ 按实测均值，不做归一化
            val normalized = if (iBytes > 0L && pCount > 0) {
                iBytes + (COMPRESSED_GOP - 1).toDouble() * pBytes / pCount
            } else {
                attempt.bytes.toDouble() * COMPRESSED_GOP / n
            }
            bytes += normalized
            count += COMPRESSED_GOP
        }
        return SampleBytes(
            if (count <= 0) 0L else Math.round(bytes).coerceAtLeast(0L),
            count
        )
    }

    /**
     * **压缩档的每帧地板实测**（`qscale = 255` 最粗档，头段 + 中段各一个 GOP）。
     *
     * 这是**帧数上限的唯一依据**：`上限 = capBase ÷ (10 + 地板×余量)`
     * （界面侧 `TextTimeline.frameBudget(..., compressed = true)` 用同一个公式）。
     *
     * 为什么用最粗档：它给出的是"这一档**无论如何**都装得下多少帧"——上限必须是可达的，
     * 否则界面报的帧数会在生成时变成"超出容量"（V4.10.4 的真机缺陷：1,790 帧那个数按
     * 4KB/帧折算，而文字在**最粗档**下每帧仍要 ~5.3KB）。
     *
     * 采样失败（取不到帧）⇒ 退回 [TextTimeline.DEFAULT_COMPRESSED_FLOOR_BYTES]（宁可少报几帧）。
     *
     * @param frames **整份**的帧数（决定采样段位置与段长截断）；调用方必须已经把 [source]
     *   配置成"这一份"（滚动模式 = 行程 + 帧数）
     */
    internal fun measureCompressedFloorBytes(
        source: FrameSource,
        frames: Int,
        guard: RunGuard? = null
    ): Int {
        val offsets = compressedSampleOffsets(frames)
        if (offsets.isEmpty()) return TextTimeline.DEFAULT_COMPRESSED_FLOOR_BYTES
        val sample = sampleCompressedBytes(source, frames, offsets, CuV3Quant.QSCALE_MAX, guard)
        val per = sample.perFrameBytes()
        return if (sample.frames <= 0 || per <= 0) TextTimeline.DEFAULT_COMPRESSED_FLOOR_BYTES else per
    }

    /** 采样 ⇒ **整份体积预测**（向上取整；采样为空 ⇒ 0） */
    internal fun predictTotalBytes(sample: SampleBytes, totalFrames: Int): Long =
        if (sample.frames <= 0) {
            0L
        } else {
            (sample.bytes * totalFrames + sample.frames - 1) / sample.frames
        }

    /**
     * **导入即测**（B2f 引入；V5.0.1 起采样点改为**整份视频的头段 + 中段**）：
     * 按真实生成通路编码，量出每帧地板字节。
     *
     * ## 为什么必须是"真实生成路径"
     * 判据只能和生成端同源：这里用的是压缩档容量闸门 [sampleCompressedBytes]（`qscale` 最粗档
     * [CuV3Quant.QSCALE_MAX]、同一套 `encodeCompressedFrames`、同一个 [COMPRESSED_GOP]、同一个
     * 显示上限 [BLEConstants.DISPLAY_CEILING_DELAY_MS]）。换句话说，**它就是生成时"这一档至少
     * 要花多少"的那次测量**，只是提前到导入时做。
     *
     * ## 为什么不能只测前 3 秒（V5.0.1 真机缺陷）
     * B2g 用"前 3 秒 = 一个完整 GOP"控制成本，但**前 3 秒不代表整份**：
     * 用户素材开头静止（3,483B/帧），中段运动（闸门实测 4,574B/帧）⇒ 界面按 1,790 帧报
     * "8M 能装下"，生成到 57%（565 增量档跑完、进容量闸门）才失败。
     *
     * 现在取**整份显示时间轴的头段 + 中段各半 GOP（30 槽）**，共 60 帧（与旧成本相同），
     * 再用 [sampleCompressedGopBytes] 的 I/P 归一化换算成"整 GOP 每帧字节"
     * （1 个 I + 59 个 P），与生成闸门的 60 槽口径同量纲。
     *
     * ## 采到的是什么
     * [VideoCapacity.Probe.perFrameBytes] = 归一化后的每帧字节（未加余量）——
     * 上层经 [VideoCapacity.criterion] 加 5% 余量后反解帧数，与生成端
     * `capacityGateText` 的 `frameBudget(tier, floorWithMargin(floor), compressed = true)` 同一个公式。
     *
     * ## 取帧
     * 与 [generateFromVideo] **同一套** PTS 映射（容器样本时间戳 → 窗口内逐帧时长 → 按序取帧）；
     * 拿不到时间戳时同样走 [VideoTiming.uniformDelays] 兜底。
     *
     * @return `null` = 测量失败（取不到帧/解码器不可用等）—— 上层**不得**据此说"可生成"，
     *   必须按保守值估算（见 [VideoCapacity.CONSERVATIVE_PER_FRAME_BYTES]）
     */
    suspend fun measureVideoFloorBytes(
        context: Context,
        videoUri: Uri,
        info: VideoSource.VideoInfo
    ): VideoCapacity.Probe? = withContext(Dispatchers.IO) {
        val started = System.currentTimeMillis()
        // V5.0.1：采样窗口从"前 3 秒"改为**整份视频的头段 + 中段**（见 sampleCompressedGopBytes）。
        // 前 3 秒只代表开头：用户素材开头较静、中段是运动画面，旧口径把 4,574B/帧
        // 低估成 3,483B ⇒ 界面说能装下、生成到 57% 被闸门拒掉。
        val trim = VideoTiming.trimOf(0L, info.durationMs, info.durationMs)
        if (info.durationMs <= 0L || trim.endMs <= trim.startMs) return@withContext null
        val samples = VideoTiming.samplesIn(info.sampleTimesUs, trim)
        val delays: List<Long> = if (samples.isNotEmpty()) {
            VideoTiming.frameDelays(samples, trim).toList()
        } else {
            logW("视频实测: 没有可用的样本时间戳，按 ${VideoTiming.DEFAULT_FRAME_DELAY_MS}ms 等间隔兜底")
            VideoTiming.uniformDelays(trim).toList()
        }
        if (delays.isEmpty()) return@withContext null
        val retriever = VideoSource.open(context, videoUri) ?: return@withContext null
        try {
            val guard = currentRunGuard()
            val supplier = TimedFrameSupplier { srcIndex: Int ->
                val ptsUs = if (samples.isNotEmpty()) {
                    samples[srcIndex.coerceIn(0, samples.size - 1)]
                } else {
                    (trim.startMs + srcIndex * VideoTiming.DEFAULT_FRAME_DELAY_MS) * 1000L
                }
                VideoSource.frameAt(retriever, info, ptsUs)
            }
            // ★ 按生产显示时间轴重采样（B2g 的口径），得到**整份**的显示槽位；
            //   采样点取"头段 + 中段"各半 GOP（见 sampleCompressedGopBytes），
            //   不再只取前 3 秒 —— 否则中段内容密度完全没进判据。
            val plan = FramePacer.plan(delays, BLEConstants.SPEED_DEFAULT_PCT)
            if (plan.slots.isEmpty()) return@withContext null
            val slots = plan.slots
            val source = timedFrameSource(slots, supplier)
            val sampleFrames = slots.size
            val span = COMPRESSED_GOP / 2
            val mid = (sampleFrames / 2) / span * span
            val offsets = if (sampleFrames > span && mid >= span && mid + span <= sampleFrames) {
                intArrayOf(0, mid)
            } else {
                intArrayOf(0)
            }
            val sample = sampleCompressedGopBytes(
                source, sampleFrames, offsets, CuV3Quant.QSCALE_MAX, span, guard
            )
            val elapsed = System.currentTimeMillis() - started
            val floor = sample.perFrameBytes()
            if (sample.frames <= 0 || floor <= 0) {
                logW("视频实测: 没有编出任何帧（frames=${sample.frames}）")
                return@withContext VideoCapacity.Probe.failed(
                    sample.frames, sample.bytes, elapsed, trim.endMs - trim.startMs
                )
            }
            val probe = VideoCapacity.Probe(
                perFrameBytes = floor,
                frames = sample.frames,
                bytes = sample.bytes,
                elapsedMs = elapsed,
                windowMs = trim.endMs - trim.startMs
            )
            val c8 = probe.criterion(BLEConstants.GenTier.TIER_8M)
            val c32 = probe.criterion(BLEConstants.GenTier.TIER_32M)
            logI(
                "CUVID probe window=${trim.endMs - trim.startMs}ms frames=${sample.frames} " +
                        "bytes=${sample.bytes} perFrame=${floor}B margin=${c8.perFrameBytes}B " +
                        "ms=$elapsed maxFrames8M=${c8.maxFrames} maxFrames32M=${c32.maxFrames}"
            )
            probe
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logW("视频实测失败（按保守值估算，不标可生成）: ${e.javaClass.simpleName}: ${e.message}")
            VideoCapacity.Probe.failed(delays.size, 0L, System.currentTimeMillis() - started,
                trim.endMs - trim.startMs)
        } finally {
            VideoSource.releaseQuietly(retriever)
        }
    }

    /**
     * **文字产物的写入**：帧由 [source] 现渲染现给（Android 侧是 `TextRenderer`），
     * 表示法由 [format] 决定。三条 pass 全是既有的（这里只做选择与收尾），
     * 所以"生成中断不留半成品 / 进度契约 / 预算守卫"与 GIF、图片通路完全同源。
     *
     * @param stays 逐帧停留时长（ms），长度就是记录条数；调用方按计划算好
     * @param format [TextFormat.V3_COMPRESSED] ⇒ [runTextCompressedPass]（`kind=4`，**采样定档 + 单趟落盘**）;
     *   兼容格式 ⇒ [runRawPass]（`kind=3` 或 `kind=1/2`）
     */
    internal fun writeTextFrames(
        source: FrameSource,
        stays: LongArray,
        tier: GenTier,
        outputFile: File,
        format: TextFormat,
        onProgress: ((Int) -> Unit)? = null,
        guard: RunGuard? = null
    ): CuGenerationResult {
        if (stays.isEmpty()) return fail("没有可用的帧")
        if (stays.size > 0xFFFF) return fail("帧数超出格式上限 0xFFFF（65535）")
        var activeWriter: CuEncoder.Writer? = null
        try {
            val pass: PassResult = when (format) {
                // V4.10.6: 文字不再走 `runCompressedPass`（等份额搜索 + 救援共 ~10 趟）。
                // 文字帧的 I 帧体积必然大于"平坦份额" ⇒ 等份额每趟都在第 0 帧被拒 ⇒
                // 主搜索 7 趟全废、只能靠救援（实测 8M/1,286 帧 51s）。新路：采样定档 + **单趟**落盘。
                TextFormat.V3_COMPRESSED -> runTextCompressedPass(
                    source, stays, tier, outputFile, onProgress = onProgress, guard = guard
                )

                TextFormat.RAW_420 -> runRawPass(
                    source, stays, tier, outputFile, ycbcr = true, onProgress = onProgress, guard = guard
                )

                TextFormat.RAW_565 -> runRawPass(
                    source, stays, tier, outputFile, ycbcr = false, onProgress = onProgress, guard = guard
                )
            }
            activeWriter = pass.writer
            pass.writer.finish()
            // 与定时素材同款空产物守卫: 宁可明确报错, 也不要静默产出 0.00MB / 预览空白
            if (outputFile.length() <= BLEConstants.CU_HEADER_SIZE) {
                logE("文字产物为空: format=$format, bytes=${pass.bytes}")
                outputFile.delete()
                return fail("生成的 .cu 为空（内部错误：format=$format，请重试）")
            }
            return result(
                writer = pass.writer,
                file = outputFile,
                shownFrames = stays.size,
                codec = pass.codec,
                frameDiagnostics = pass.frameDiagnostics,
                // 文字通路同样不走阶梯: 帧格式由 [format] 直接定死
                mode = when (format) {
                    TextFormat.V3_COMPRESSED -> CuRepresentation.MODE_COMPRESSED
                    TextFormat.RAW_420 -> CuRepresentation.MODE_RAW_420
                    TextFormat.RAW_565 -> CuRepresentation.MODE_RAW_565
                }
            )
        } catch (e: CancellationException) {
            // ⚠ **取消不许被下面的 `catch (Exception)` 吞掉**: `CancellationException` 继承
            // `IllegalStateException ⇒ RuntimeException ⇒ Exception`, 少了这一条, "用户取消"会被
            // 翻译成"生成失败"（V4.9.13 的口径: 取消就是取消, 一路抛回给调用方）。
            throw e
        } catch (e: CuEncoder.BudgetExceededException) {
            return abort(activeWriter, outputFile, budgetMessage(tier, e, frameCount = stays.size))
        } catch (e: Exception) {
            logE("文字生成失败", e)
            return abort(activeWriter, outputFile, e.message ?: "未知错误")
        } finally {
            activeWriter?.close()
        }
    }

    /**
     * **把"第 srcIndex 帧"抽进缓存**（P2 抽取段的接缝）。
     *
     * 抽出来当接口有两个理由：
     *  ① **可测**：JVM 单测可以直接给一个合成实现（不碰 `Bitmap`，AGP 单测里 `Bitmap` 是"一调用就抛"的桩）；
     *  ② **可换**：P3 的 `MediaCodec` 顺序解码会**直接产出 YUV 平面**（不再经过 `Bitmap`），
     *     那时只需要换一个实现，`runTimedMaterial` 一行都不用动。
     *
     * @return false = 这一帧取不到（整份生成失败，与逐趟解码时的语义一致）
     */
    internal fun interface FrameMaterializer {
        fun materialize(srcIndex: Int, slotIndex: Int, store: FrameStore): Boolean
    }

    /**
     * **一次性抽完整段**的抽帧实现（P3 顺序硬解要用）。
     *
     * 为什么需要第二个接缝：顺序解码必须**线性**过一遍码流，不能按"第 i 帧"随机要
     * （一随机就得重新 seek 到关键帧 —— 那正是旧路径慢的原因）。所以给它一个"整段一次抽完"的口子；
     * 逐帧那条口子留给按需 seek 的既有路径（GIF 的 `Movie`、MP4 的 retriever 回退）。
     *
     * @return false = 有帧取不到（**不是**"这条路不可用"；不可用请抛
     *   [VideoDecoder.UnsupportedException] 让调用方回退）
     */
    internal fun interface BulkFrameMaterializer {
        fun materializeAll(
            slots: List<FramePacer.Slot>,
            store: FrameStore,
            guard: RunGuard?,
            onProgress: ((Int, Int) -> Unit)?
        ): Boolean
    }

    /**
     * **抽取段**（P2 的核心）: 把整套槽位要用的帧解**一次**写进 [store]。
     *
     * 与逐趟解码相比, 这里做的事**完全相同**（同一个取帧函数、同一个转换），
     * 只是把结果留下来复用 ⇒ 编码趟数从此与"解码次数"解耦。
     *
     * @throws FrameUnavailableException 某一槽位取不到帧（与逐趟解码时的语义一致: 整份失败）
     * @throws CancellationException [guard] 判为"已取消"（清空队列 / 退出页面 / 新任务顶掉旧任务）
     */
    internal fun materializeFrames(
        slots: List<FramePacer.Slot>,
        store: FrameStore,
        materializer: FrameMaterializer,
        /** 已抽 [done] / 共 [total] 帧 */
        onProgress: ((Int, Int) -> Unit)? = null,
        guard: RunGuard? = null
    ) {
        for (i in slots.indices) {
            requireActive(guard)
            if (!materializer.materialize(slots[i].srcIndex, i, store)) {
                throw FrameUnavailableException(i)
            }
            GenerationPulse.tick()
            onProgress?.invoke(i + 1, slots.size)
        }
    }

    /**
     * 解一帧并按缓存形态转换后写进仓库（MP4 前端的抽取实现）。
     *
     * @return false = 这一帧取不到（调用方按 [FrameUnavailableException] 处理）
     */
    private fun materializeOne(
        supplier: TimedFrameSupplier,
        srcIndex: Int,
        slotIndex: Int,
        store: FrameStore
    ): Boolean {
        val bitmap = supplier.frameAt(srcIndex) ?: return false
        return try {
            when (store.form) {
                // ⚠ 形态由表示法决定（见 FrameStore 的说明）: 565 档必须存 565,
                // 否则"从平面反推 565"会改变产物字节
                FrameStore.Form.PLANES_420 -> store.putPlanes(slotIndex, toYcbcr420(bitmap))
                FrameStore.Form.RASTER_565 -> store.putRaster(slotIndex, bitmapToRgb565(bitmap))
                // [FrameStore.Form.BOTH]（两种都存）: 同一次位图解码就能喂满两边。
                // 定时素材通路当前**不**用它（理由见 FrameStore.formForLadder）——
                // 这里保留分支只为让"形态"这个枚举的语义完整（`when` 必须穷尽）。
                FrameStore.Form.BOTH -> {
                    store.putPlanes(slotIndex, toYcbcr420(bitmap))
                    store.putRaster(slotIndex, bitmapToRgb565(bitmap))
                }
            }
            true
        } finally {
            bitmap.recycle()
        }
    }

    /** 一次定时素材生成的全部输入（前端各自准备：源时长 + 取帧方式 + 落盘路径）。 */
    internal class TimedMaterial(
        val outputFile: File,
        val tier: GenTier,
        val plan: TimedMaterialPlan,
        val source: FrameSource,
        /** 失败日志用的一句话（例如 "GIF 转换失败" / "MP4 转换失败"） */
        val failureLabel: String,
        /**
         * 可选：**抽帧实现**。与 [frameStore] 同时给出时才会启用"一次性抽取"；
         * 缺一个就直接用 [source] 逐趟解码。
         */
        val materializer: FrameMaterializer? = null,
        /**
         * 可选：**帧缓存**（P2）。由调用方按 [FrameStore.decide] 决定放内存还是落盘；
         * `null` ⇒ 不缓存（[runTimedMaterial] 会逐趟解码, 只是慢）。
         *
         * **所有权**：交给 [runTimedMaterial] —— 它在 `finally` 里 [FrameStore.close]（删临时文件）。
         * 调用方**不要**自己再关一次（`close()` 幂等, 但两份收尾容易漏掉其中一份）。
         */
        val frameStore: FrameStore? = null,
        /**
         * 可选：**一次性抽完整段**（P3 顺序硬解）。给了它就走它，否则走 [materializer] 的逐帧路径。
         */
        val bulkMaterializer: BulkFrameMaterializer? = null,
        /**
         * 可选：**取消判据**（见 [RunGuard]）。为 null ⇒ 不检查（JVM 单测里的短任务不需要）。
         * 生产上由 ViewModel 传协程 `Job.isActive`：用户清空队列 / 换素材 / 退出页面时立刻停手。
         */
        val guard: RunGuard? = null
    )

    /**
     * **公共下半程**：按**表示法阶梯**逐档"生成-测量" → `finish` → 空产物守卫 → 组装结果。
     *
     * ## 阶梯（用户规定的产品规则）
     * `kind=1`（565 全帧）→ `kind=2`（565 行增量）→ `kind=3`（4:2:0）→ `kind=4`（V3 压缩），
     * **第一个"实际产出的字节数 ≤ cap"的档就是产物**。清单由
     * [CuRepresentation.planRepresentation] 给出（`kind=1/2` 一律在清单里, 只有 4:2:0 会被
     * 公式上界预筛掉）。
     *
     * 为什么必须真的编一遍: 第 ① 档的体积 = `不同内容的帧数 × 115,210`（相同帧只并时长）,
     * 第 ② 档的体积 = `Σ(10 + 30 + 480 × 该帧变化的行数)`, 两者的"帧数/行数"都取决于内容
     * ⇒ **事前算不出来**。所以每一档都写进输出文件,
     * 由写入器自己的预算（`cap + 16`, 见下）当场判"装不下", 装不下就删掉半成品退下一档。
     *
     * ## 写入器预算 = `cap + 16`（不是档位用户区）
     * 判据是"装得下**用户区预算 cap**"（cap 已含 1% 余量）, 所以阶梯档位的写入器预算就取
     * `cap + CU_HEADER_SIZE`（写入器把 16B 头部也计入 `raf.length()`）⇒ 一旦这一档要超 cap,
     * 它**当场中断**（不必白编完整趟）, 产出的文件也**永远不超过 cap**。
     *
     * ## 与 Android 无关（只用到 [FrameSource] 与写入器）⇒ JVM 单测可以用合成素材直接跑
     * （见 `CuTimedMaterialTest` / `CuLadderGenerationTest`：证明"换了素材前端，这一段逐字节不变"）。
     *
     * **P2 帧缓存**：`material.frameStore` 与 `materializer`/`bulkMaterializer` 之一同时给出时，
     * 先跑一遍**抽取段**（[materializeFrames]，每槽解码一次），之后**形态一致的档**都从缓存读
     * （[storedFrameSource]）⇒ 解码次数从"趟数 × 槽位"降到"槽位"。
     * 缓存的形态只与**阶梯首选档**一致（565 两档存 565、4:2:0 两档存三平面）; 退到形态不符的档时
     * **那一档回退逐趟解码**（缓存是纯优化, 绝不改变产物 —— 也不能把 565 的仓当三平面读）。
     * 抽取**失败不影响正确性**：任何非"取不到帧"的异常都退回逐趟解码（缓存只是优化）。
     */
    internal fun runTimedMaterial(
        material: TimedMaterial,
        onProgress: ((Int) -> Unit)?
    ): CuGenerationResult = runTimedMaterial(material, onProgress, RAW_TIER_TIME_BUDGET_MS)

    /**
     * 同 [runTimedMaterial]，但可指定**单档原样试跑的墙钟上限**（V5.0.1）。
     *
     * 生产恒用 [RAW_TIER_TIME_BUDGET_MS]；JVM 单测传小值验证
     * "超时 ⇒ 放弃该档 ⇒ 压缩档兜底"（见 `GenerationGuardTest`）。
     */
    internal fun runTimedMaterial(
        material: TimedMaterial,
        onProgress: ((Int) -> Unit)?,
        rawTierTimeBudgetMs: Long
    ): CuGenerationResult {
        val plan = material.plan
        val progress = Progress(onProgress)
        var activeWriter: CuEncoder.Writer? = null
        // 缓存收尾归这里（见 TimedMaterial.frameStore 的所有权约定）
        var store: FrameStore? = material.frameStore
        GenerationPulse.enter("准备")
        try {
            // ⚠ 这里**不能**像单档时代那样把 `source` 换成"缓存源": 阶梯逐档试时,
            //    每一档只在**形态与它一致**时才走缓存（形态不符的档必须逐趟解码 —— 缓存是纯优化,
            //    绝不允许改变产物字节, 更不允许把 565 的仓当三平面读）。
            val source = material.source
            val materializer = material.materializer
            // 防御: 缓存形态必须**至少有一档用得上**（565 两档要 565 整帧, 4:2:0/压缩要三平面,
            // [FrameStore.Form.BOTH] 两种都能喂）; 一档都用不上的形态（调用方算错了）⇒ 弃用缓存。
            store?.let { s ->
                if (plan.rep.ladder.none { s.serves(FrameStore.formFor(it)) }) {
                    logE("帧缓存形态与整条阶梯都不符: ${s.form} ladder=${plan.rep.ladder} ⇒ 弃用缓存")
                    s.close()
                    store = null
                }
            }
            val usable = store
            /**
             * 缓存是不是**真的抽满了**。只有抽满的仓才能给阶梯各档当取帧源 ——
             * 只给了 [TimedMaterial.frameStore] 而没给抽帧实现（[TimedMaterial.materializer] /
             * [TimedMaterial.bulkMaterializer]）时那一仓里一帧都没有, 读它会当场炸
             * （`第 i 帧还没抽取`）。抽帧失败退回逐趟解码时也保持 false。
             */
            var storeReady = false
            if (usable != null && (material.bulkMaterializer != null || materializer != null)) {
                val started = System.currentTimeMillis()
                GenerationPulse.enter("抽取帧")
                progress.extractionStarted(plan.slots.size)
                try {
                    val onExtract: (Int, Int) -> Unit = { done, _ ->
                        GenerationPulse.tick()
                        progress.extractionFrameDone(done)
                    }
                    // P3: 有"整段一次抽完"的实现就走它（顺序硬解不能按帧随机要）; 否则逐帧取
                    val bulk = material.bulkMaterializer
                    val ok = if (bulk != null) {
                        bulk.materializeAll(plan.slots, usable, material.guard, onExtract)
                    } else {
                        materializeFrames(plan.slots, usable, materializer!!, onExtract, material.guard)
                        true
                    }
                    if (!ok) throw FrameUnavailableException(0)
                    progress.extractionFinished()
                    storeReady = true
                    val ms = System.currentTimeMillis() - started
                    logI(
                        "CUVID extract frames=${plan.slots.size} ms=$ms " +
                                "perFrameMs=${if (plan.slots.isEmpty()) 0 else ms / plan.slots.size} " +
                                "store=${if (usable.usesRam) "ram" else "file"} bytes=${usable.bytes}"
                    )
                } catch (e: FrameUnavailableException) {
                    throw e                      // 取不到帧是硬失败（与逐趟解码时的语义一致）
                } catch (e: Throwable) {
                    // 缓存建的/写的失败（含低内存 OOM）**不该让生成失败**: 关掉它, 用原来的逐趟解码。
                    // 这条兜底就是为了"优化不能把功能搞坏"。
                    logW("帧缓存不可用, 退回逐趟解码: ${e.javaClass.simpleName}: ${e.message}")
                    usable.close()
                    store = null
                }
            }

            // ══════════════════════════════════════════════════════════════════
            // 表示法阶梯: kind=1 → 2 → 3 → 4, **逐档生成-测量**, 第一个装得下的即为产物
            // ══════════════════════════════════════════════════════════════════
            val ladder = plan.rep.ladder
            val rawSteps = ladder.count { it != CuRepresentation.MODE_COMPRESSED }.coerceAtLeast(1)
            // 进度: 原样各档分掉 [当前位置 → RAW_TIER_PHASE_TO], 压缩档自己带阶段（它是最贵的一段）
            progress.phaseStarted(
                if (ladder.contains(CuRepresentation.MODE_COMPRESSED)) RAW_TIER_PHASE_TO else 1.0,
                rawSteps
            )
            /** 本次实际用的档位（`-1` = 一档都没装下） */
            var chosen = -1
            var pass: PassResult? = null
            /** 第 ② 档实测出来的真实体积 —— 全部档都装不下时, 它是文案里唯一"编出来才知道"的数 */
            var deltaBytes = -1L

            /**
             * 压缩档的**实测容量闸门**（V4.10.7）—— 只在这一档真的要被试之前才量。
             *
             * 背景：`GenTier.capacitySlots`（8M 1790 / 32M 7900）是"压缩后 **4KB/帧**"折算出来的
             * **记录条数**上限。实拍素材实测每帧 **12~25KB**（整幅噪声平移 25.1KB、4K 样本 12KB）
             * ⇒ 8M 实际只装得下 **~280~600 帧**。以前"装不下"要等编码器跑完几趟才报（文案虽带实测
             * 数字，但只报"需要 X MB"），这里在**帧已经在手**（抽取段之后，缓存命中时几乎免费）时
             * 量一遍真实地板，明确报出"本档实测最多 N 帧"，让用户知道该裁到多短。
             * 判据留 3% 余地 ⇒ 边界情形仍交给编码器实测（避免把本来装得下的素材判死）。
             *
             * @return 非 null = 当场判"装不下"的文案（调用方直接 abort）
             */
            fun capacityGateText(tierSource: FrameSource): String? {
                if (plan.slots.size < CAPACITY_GATE_MIN_SLOTS) return null
                val sample = sampleCompressedBytes(
                    tierSource, plan.slots.size,
                    compressedSampleOffsets(plan.slots.size), CuV3Quant.QSCALE_MAX, material.guard
                )
                val floor = sample.perFrameBytes()
                if (floor <= 0) return null
                val predicted = predictTotalBytes(sample, plan.slots.size)
                val maxFrames = TextTimeline.frameBudget(
                    material.tier, TextTimeline.floorWithMargin(floor), compressed = true
                ).maxFrames
                logI(
                    "CUVID 实测容量: 每帧地板=${floor}B ⇒ ${material.tier.label} 档最多 $maxFrames 帧" +
                            "（本次 ${plan.slots.size} 帧, 预测 ${predicted}B / cap ${plan.rep.cap}B）"
                )
                return if (predicted > plan.rep.cap + plan.rep.cap / CAPACITY_GATE_SLACK_DIVISOR) {
                    measuredCapacityMessage(material.tier, floor, maxFrames, plan.slots.size)
                } else {
                    null
                }
            }

            for (tier in ladder) {
                requireActive(material.guard)
                // 缓存形态与这一档一致**且缓存真的抽满了**才走缓存, 否则回退逐趟解码（缓存是纯优化）
                val tierSource =
                    if (storeReady && usable != null && usable.serves(FrameStore.formFor(tier))) {
                        storedFrameSource(usable)
                    } else {
                        source
                    }
                val attempt: PassResult? = when (tier) {
                    CuRepresentation.MODE_COMPRESSED -> {
                        GenerationPulse.enter("压缩档容量闸门")
                        val gate = capacityGateText(tierSource)
                        if (gate != null) return abort(null, material.outputFile, gate)
                        logI("CUVID 阶梯: 退到 ${CuRepresentation.modeName(tier)}（帧数 ${plan.slots.size}）")
                        GenerationPulse.enter("压缩搜索")
                        runCompressedPass(
                            tierSource, plan.stays, material.tier, material.outputFile,
                            cap = plan.rep.cap, ratio = plan.rep.ratio, onProgress = onProgress,
                            sharedProgress = progress, guard = material.guard
                        )
                    }

                    else -> {
                        GenerationPulse.enter(CuRepresentation.modeName(tier))
                        progress.passStarted()
                        try {
                            runRawPass(
                                tierSource, plan.stays, material.tier, material.outputFile,
                                ycbcr = tier == CuRepresentation.MODE_RAW_420,
                                sharedProgress = progress, guard = material.guard,
                                // 第 ① 档 = 只写自包含全帧（相同帧并时长; 体积 ≤ raw565, 只能实测）;
                                // 第 ② 档 = 允许行增量（体积取决于变了几行, 也只能实测）
                                fullFramesOnly = tier == CuRepresentation.MODE_RAW_565,
                                // 判据 = 装得下 cap ⇒ 写入器预算就取 cap + 16B 头部（超了当场中断）
                                budgetBytes = plan.rep.cap + BLEConstants.CU_HEADER_SIZE,
                                ladderStep = true,
                                // ★ 看门狗：单档最多试 [RAW_TIER_TIME_BUDGET_MS]。
                                //   565 两档在长视频上要走逐帧随机 seek（真机 0.5~1.2s/帧）,
                                //   而它们**本来就装不下** —— 不设上限就会在 57% 停几分钟。
                                //   超时只**放弃这一档**（降级到下一档）, 不是整个生成失败。
                                timeBudgetMs = rawTierTimeBudgetMs
                            )
                        } catch (e: CuEncoder.BudgetExceededException) {
                            // 这一档**实测装不下 cap** ⇒ 半成品已由 runRawPass 删掉, 退下一档（不是失败）
                            if (tier == CuRepresentation.MODE_DELTA) deltaBytes = e.usedBytes
                            logI(
                                "CUVID 阶梯: ${CuRepresentation.modeName(tier)} 实测 ${e.usedBytes}B " +
                                        "装不下 cap ${plan.rep.cap}B（${e.recordCount} 条记录）⇒ 退下一档"
                            )
                            null
                        } catch (e: RawTierTimeoutException) {
                            // 不是"装不下", 而是"这一档跑不完": 已经证明继续跑只会拖住界面。
                            // 与预算超限同样处理 —— 退下一档, **不**把生成判失败。
                            logW(
                                "CUVID 阶梯: ${CuRepresentation.modeName(tier)} 超时" +
                                        "（${e.elapsedMs}ms / ${e.frames}/${plan.slots.size} 帧）" +
                                        "⇒ 放弃该档, 退下一档"
                            )
                            null
                        }
                    }
                }
                if (attempt != null) {
                    chosen = tier
                    pass = attempt
                    logI(
                        "CUVID 阶梯选定: ${CuRepresentation.modeName(tier)} " +
                                "bytes=${attempt.bytes} cap=${plan.rep.cap} ladder=$ladder"
                    )
                    break
                }
            }
            if (pass == null) {
                // 阶梯走完仍装不下 —— 只有**不允许压缩**的规划走得到这里
                // （定时素材通路的末档恒为压缩档, 它装不下会抛预算超限, 走既有文案）。
                // 这里如实报"装不下", **不偷偷改用 kind=4**（见 planRepresentation 的 allowCompress）。
                logW(
                    "CUVID 阶梯走完仍装不下: ladder=$ladder cap=${plan.rep.cap} " +
                            "565增量实测=${deltaBytes}B frames=${plan.slots.size}"
                )
                return abort(
                    null, material.outputFile,
                    overCapacityMessage(
                        material.tier,
                        CuRepresentation.budgetOf(plan.slots.size, material.tier.userBytes),
                        "素材", deltaBytes
                    )
                )
            }

            progress.done()
            activeWriter = pass.writer
            pass.writer.finish()
            // 守卫：产物为空说明内部状态坏了。
            // 宁可明确报错，也不要静默产出 0.00MB / 预览空白的文件。
            val written = material.outputFile.length()
            if (written <= BLEConstants.CU_HEADER_SIZE) {
                logE("生成产物为空: mode=${plan.rep.mode}, bytes=${pass.bytes}, written=$written")
                material.outputFile.delete()
                return fail("生成的 .cu 为空（内部错误：mode=${plan.rep.mode}，请重试或换素材）")
            }
            return result(
                pass.writer, material.outputFile,
                if (pass.shownFrames > 0) pass.shownFrames else plan.plan.shownFrames,
                sourceFrames = plan.plan.sourceFrames,
                droppedFrames = plan.plan.droppedFrames,
                ceilingDelayMs = plan.plan.ceilingDelayMs,
                codec = pass.codec,
                frameDiagnostics = pass.frameDiagnostics,
                mode = chosen
            )
        } catch (e: FrameUnavailableException) {
            return abort(activeWriter, material.outputFile, "${material.failureLabel}：${e.message}")
        } catch (e: CuEncoder.BudgetExceededException) {
            return abort(
                activeWriter, material.outputFile,
                budgetMessage(material.tier, e, frameCount = plan.slots.size)
            )
        } finally {
            activeWriter?.close()
            store?.close()          // 落盘缓存一定要删掉（一份 1200 槽的 4:2:0 缓存是 104MB）
        }
    }

    /**
     * "素材超出容量"的统一文案（两条前端共用；数字与 [CuRepresentation] 的决策同源）。
     *
     * @param measuredDeltaBytes **实测**的 565 行增量体积（阶梯第 ② 档真编一遍量出来的）。
     *   它是这份素材里唯一"算不出来、只能量"的数, 所以报"装不下"时必须带上它
     *   （否则用户无法判断"离装得下还差多少"）; ≤0 = 没量过（例如图片通路不查阶梯）。
     */
    internal fun overCapacityMessage(
        tier: GenTier,
        budget: CuRepresentation.Budget,
        noun: String,
        measuredDeltaBytes: Long = -1L
    ): String {
        val delta = if (measuredDeltaBytes > 0L) {
            "，实测 565 行增量需 ${measuredDeltaBytes / 1048576}MB"
        } else {
            ""
        }
        return "$noun 超出 ${tier.label} 档容量：未压缩需 ${budget.raw565 / 1048576}MB（565）或 " +
                "${budget.raw420 / 1048576}MB（4:2:0）$delta，可用 ${budget.cap / 1048576}MB。" +
                "请缩短时长、提高倍速，或换 32M 档"
    }

    /**
     * **实测容量**不足的文案（V4.10.7，[runTimedMaterial] 的闸门与文字通路同一套口径）。
     *
     * 与 [budgetMessage] 的分工：那条是"编码器试完了说装不下"，报的是**需要多少 MB**；
     * 这条是"按实测每帧字节算，这个档位最多几条" —— 用户要的是后者（知道该裁到多短）。
     * 两个数字都来自同一次采样（`measureCompressedFloorBytes` 同源）。
     */
    internal fun measuredCapacityMessage(
        tier: GenTier,
        perFrameBytes: Int,
        maxFrames: Int,
        frames: Int
    ): String =
        "素材超出 ${tier.label} 档容量：实测每帧约 ${TextTimeline.perFrameKbText(perFrameBytes)}KB ⇒ " +
                "本档最多 $maxFrames 帧（压缩档的记录条数上限 ${tier.capacitySlots} 帧是按 4KB/帧估的，" +
                "实拍素材更贵；当前 $frames 帧）。请裁短一段、提高播放倍速，或切换到 32M 档"

    /**
     * GIF 转 .cu。
     *
     * 逐帧时长 = GIF 自身 GCE 延迟 ÷ [speedPct] 对应的倍速, 但**受显示上限约束**
     * （**20FPS ⇒ 50ms/帧**; 定点规则见 [displayCeilingFor]）：
     * 当"源帧率 × 倍速"超过上限时, 超出部分**丢帧**（时间轴仍按所选倍速推进,
     * 不会把动画拉慢）, 由 [FramePacer] 统一决定丢哪些帧。
     * 慢放（0.1X）与慢速 GIF 一帧不丢。
     *
     * 表示法走**阶梯**（[CuRepresentation]）: 565 全帧(`kind=1`) → 565 行增量(`kind=2`) →
     * 4:2:0(`kind=3`) → **V3 块压缩(`kind=4`)** —— 逐档真编一遍量实际字节, 第一个装得下的即为产物;
     * 压缩档走 [runCompressedPass] 的速率回环, 帧型是**恒定 GOP**（见 [COMPRESSED_GOP]）。
     *
     * 拿不到 GCE 时按 [GifDelayParser.DEFAULT_DELAY_MS] 均匀采样降级。
     *
     * @param maxSlots 槽位上限（**必须**由调用方传 `ImageQueueViewModel.slotCap().slots` ——
     *   界面预估与生成端共用同一个值, 见 [VideoTimeline.effectiveSlotCap]）
     * @param onProgress 生成进度（0..100, 见 [Progress]）; `null` ⇒ 不算进度
     * @param onTempFile 生成期间产生的、需要"别被缓存清理删掉"的临时路径（见 [generateFromVideo]）
     */
    suspend fun generateFromGif(
        context: Context,
        gifUri: Uri,
        outputDir: File,
        tier: GenTier,
        speedPct: Int,
        onProgress: ((Int) -> Unit)? = null,
        onTempFile: ((File) -> Unit)? = null,
        maxSlots: Int = tier.capacitySlots
    ): CuGenerationResult = withContext(Dispatchers.IO) {
        val guard = currentRunGuard()
        try {
            val bytes = context.contentResolver.openInputStream(gifUri)?.use { it.readBytes() }
                ?: return@withContext fail("无法打开 GIF")

            val movie: Movie? = Movie.decodeByteArray(bytes, 0, bytes.size)
                ?: context.contentResolver.openInputStream(gifUri)?.use { Movie.decodeStream(it) }
            if (movie == null) return@withContext fail("GIF 解码失败")

            val parsed = GifDelayParser.parse(bytes)
            val gifDelays: List<Int> = parsed.delaysMs.ifEmpty {
                // 拿不到 GCE 时的降级: 按固定步长均匀采样
                val total = movie.duration()
                val step = GifDelayParser.DEFAULT_DELAY_MS
                if (total <= 0) listOf(step) else List(maxOf(1, total / step)) { step }
            }

            val outputFile = File(outputDir, "animation_${System.currentTimeMillis()}.cu")
            onTempFile?.invoke(outputFile)          // 生成期间也要保护它（见 generateFromVideo 的说明）

            // ── 公共下半程：显示上限/丢帧 + 表示法阶梯（与 MP4 同一份实现）──
            // 每个源帧的起始时刻（ms）, 供 Movie.setTime 精确定位
            val srcStarts = LongArray(gifDelays.size + 1)
            for (i in gifDelays.indices) srcStarts[i + 1] = srcStarts[i] + gifDelays[i].toLong()

            val prepared = when (
                val r = planTimedMaterial(gifDelays.map { it.toLong() }, speedPct, tier.userBytes, maxSlots)
            ) {
                is TimedPlanResult.NoFrames -> return@withContext fail("GIF 未渲染出任何帧")
                // V4.9.17 起 GIF 也有槽位上限 ⇒ 这一支**到得了**（历史注释说"走不到"已过期）
                is TimedPlanResult.TooManySlots ->
                    return@withContext fail(slotCapMessage(r.slots, r.maxSlots, "动画", tier = tier))

                is TimedPlanResult.OverCapacity -> return@withContext fail(overCapacityMessage(tier, r.budget, "素材"))
                is TimedPlanResult.Ok -> r.material
            }

            val source = timedFrameSource(prepared.slots) { srcIndex ->
                renderMovieFrame(movie, srcStarts[srcIndex])
            }
            // ⚠ **GIF 不启用帧缓存**（P2 的口径）: 它的解码是 240×240 的 `Movie` 渲染（毫秒级）,
            // 而帧数可能上千 ⇒ 缓存换来的提速远小于写几十~上百 MB 临时文件的代价。
            // MP4（[generateFromVideo]）才开 —— 那里 4K 单帧是几百毫秒。
            return@withContext runTimedMaterial(
                TimedMaterial(
                    outputFile, tier, prepared, source, "GIF 转换失败", guard = guard
                ), onProgress
            )
        } catch (e: CancellationException) {
            logI("GIF 生成被取消（清空队列/换素材/退出）")
            throw e
        } catch (e: Exception) {
            logE("GIF 转换失败", e)
            fail(e.message ?: "未知错误")
        }
    }

    // ══════════════════════════════════════════════════════════════════════
    // 二之二、MP4 → .cu（素材前端不同, 下半程与 GIF **完全同一条**）
    // ══════════════════════════════════════════════════════════════════════

    /**
     * MP4 转 .cu。
     *
     * 与 [generateFromGif] 的差别**只有两处**（其余全部共用 [planTimedMaterial] + [runTimedMaterial]）：
     *  ① **逐帧时长**来自视频轨的**样本 PTS**（`MediaExtractor`，不解码）—— 精确、支持变帧率；
     *     读不出时间戳时退回 [VideoTiming.uniformDelays] 的等间隔兜底（与 GIF 缺 GCE 时同语义）；
     *  ② **取帧**由 `MediaMetadataRetriever` 按 PTS 完成（含方向元数据的自校正与中心裁切，
     *     见 [VideoSource.frameAt]）。
     *
     * 时间轴口径与 GIF **逐字一致**：显示上限恒 50ms（20FPS）、倍速 0.1X–2.0X、**丢帧不拉慢**。
     * 裁剪（`[trimStartMs, trimEndMs)`）**先于**倍速生效：窗口外的样本不参与源帧。
     *
     * 产物与 GIF/图片通路**结构相同**：记录类型仍是 `kind=1/2/3/4`（压缩档 = `kind=4`），
     * 容器、画像位、校验判据一字未改 ⇒ 固件侧无新要求（`kind=4` 的发送守卫照旧）。
     *
     * @param onProgress 生成进度（0..100, 见 [Progress]）; `null` ⇒ 不算进度
     * @param onTempFile 生成期间产生的、**需要"别被缓存清理删掉"**的临时路径（输出文件本身、
     *   落盘帧缓存）。由调用方登记（例如 `CUSO4Application.registerTempFile`）——
     *   生成动辄几分钟，用户中途切走会触发 `TRIM_MEMORY_UI_HIDDEN` 的缓存清理，
     *   不登记的话正在写的文件会被扫掉。`util` 层刻意不依赖 `CUSO4Application`，
     *   所以这里只给回调（也顺带让 JVM harness 不用为它造桩）。
     * @param maxSlots 槽位上限（**必须**由调用方传 `ImageQueueViewModel.slotCap().slots` ——
     *   界面预估与生成端共用同一个值, 见 [VideoTimeline.effectiveSlotCap]: 档位容量
     *   （8M 1790 / 32M 7900）与实测时长预算取小）
     */
    suspend fun generateFromVideo(
        context: Context,
        videoUri: Uri,
        outputDir: File,
        tier: GenTier,
        speedPct: Int,
        trimStartMs: Long = 0L,
        trimEndMs: Long = 0L,
        onProgress: ((Int) -> Unit)? = null,
        onTempFile: ((File) -> Unit)? = null,
        maxSlots: Int = tier.capacitySlots
    ): CuGenerationResult = withContext(Dispatchers.IO) {
        // 取消判据: 用户清空队列 / 换素材 / 退出页面时, 旧任务必须立刻停手（见 [RunGuard]）
        val guard = currentRunGuard()
        try {
            val info = VideoSource.readInfo(context, videoUri)
                ?: return@withContext fail("无法读取视频信息（可能不是可解码的视频文件）")

            // ── 裁剪窗口（先于倍速）: 0/0 表示整段; 钳位规则是 [VideoTiming.trimOf]（UI 预估同一处）──
            val trim = VideoTiming.trimOf(trimStartMs, trimEndMs, info.durationMs)
            val samples = VideoTiming.samplesIn(info.sampleTimesUs, trim)
            val srcDelays: List<Long> = if (samples.isNotEmpty()) {
                VideoTiming.frameDelays(samples, trim).toList()
            } else {
                // 容器读不出任何样本时间戳（罕见）⇒ 等间隔兜底，并明确记一条日志
                logW("视频轨没有可用的样本时间戳，按 ${VideoTiming.DEFAULT_FRAME_DELAY_MS}ms 等间隔兜底")
                VideoTiming.uniformDelays(trim).toList()
            }
            val srcCount = srcDelays.size
            if (srcCount <= 0) return@withContext fail("裁剪后的时长太短（没有可用的帧）")

            val outputFile = File(outputDir, "animation_${System.currentTimeMillis()}.cu")
            onTempFile?.invoke(outputFile)          // 生成期间也要保护它（见 @param onTempFile）
            // 上次被中断（退出 / 杀进程）时可能留下一份 49~65MB 的帧缓存：开跑前清掉 ——
            // 它既占磁盘, 又会让这次的 decide() 误判"磁盘余量不足 ⇒ 不缓存"
            FrameStore.purgeStale(outputDir)

            val prepared = when (
                val r = planTimedMaterial(srcDelays, speedPct, tier.userBytes, maxSlots)
            ) {
                is TimedPlanResult.NoFrames -> return@withContext fail("视频未渲染出任何帧")
                is TimedPlanResult.TooManySlots ->
                    return@withContext fail(slotCapMessage(r.slots, r.maxSlots, "视频", tier = tier))

                is TimedPlanResult.OverCapacity ->
                    return@withContext fail(overCapacityMessage(tier, r.budget, "视频"))

                is TimedPlanResult.Ok -> r.material
            }
            logI(
                "CUVID info frames=$srcCount slots=${prepared.slots.size} " +
                        "dropped=${prepared.plan.droppedFrames} " +
                        "ladder=${prepared.rep.ladder.map { CuRepresentation.modeName(it) }} " +
                        "trim=${trim.startMs}..${trim.endMs} speed=$speedPct"
            )

            // 取帧器: 一份视频一个实例, 顺序使用; **无论成败都必须释放**（`finally`）
            val retriever = VideoSource.open(context, videoUri)
                ?: return@withContext fail("视频打开失败（解码器不可用）")
            // 抽帧供给: 兜底路径的 srcIndex 落在"均匀铺帧"的时间轴上 ⇒ 用窗口起点 + 序号折算时刻;
            // 精确路径直接用该样本的真实 PTS（`samples` 与 `srcDelays` 一一对应）
            val supplier = TimedFrameSupplier { srcIndex: Int ->
                val ptsUs = if (samples.isNotEmpty()) {
                    samples[srcIndex.coerceIn(0, samples.size - 1)]
                } else {
                    (trim.startMs + srcIndex * VideoTiming.DEFAULT_FRAME_DELAY_MS) * 1000L
                }
                VideoSource.frameAt(retriever, info, ptsUs)
            }
            // ── 帧缓存（P2）: 把要用的帧解一次, 让"速率搜索的趟数"不再乘上解码成本 ──
            // 形态由表示法决定（565 档必须存 565, 否则从平面反推会改变产物字节）。
            // ⚠ 阶梯是"逐档实测"才定档的, 抽取前只知道**首选档** ⇒ 形态按首选档选;
            //    退到形态不符的档时那一档回退逐趟解码（缓存是纯优化, 产物不受影响）。
            // 缓存目录就用 outputDir（调用方传的就是 cacheDir）: 名字带 `cuso4_` 前缀,
            // 万一进程被杀, 下次启动的缓存清理会回收它。
            val decision = FrameStore.decide(
                frames = prepared.slots.size,
                form = FrameStore.formForLadder(prepared.rep.ladder),
                cacheDir = outputDir
            )
            logI(
                "CUVID store form=${FrameStore.formForLadder(prepared.rep.ladder)}" +
                        "（阶梯 ${prepared.rep.ladder.map { CuRepresentation.modeName(it) }}） ${decision.note}"
            )
            // 落盘缓存要登记, 免得生成期间被缓存清理删掉（收尾由 runTimedMaterial 负责）
            decision.store?.scratchFile?.let { f -> onTempFile?.invoke(f) }
            val source = timedFrameSource(prepared.slots, supplier)
            // ── P3 顺序硬解（只走"三平面 + 无自校正旋转 + 有真实 PTS"的常见情况）──
            // 不满足或解码管线报 UnsupportedException ⇒ **原地回退**到逐帧取帧（慢, 但一定能出结果）
            val bulk: BulkFrameMaterializer? = if (
                samples.isNotEmpty() &&
                info.selfRotateDeg == 0 &&
                decision.store?.form == FrameStore.Form.PLANES_420
            ) {
                val neededPtsUs = LongArray(prepared.slots.size) { samples[prepared.slots[it].srcIndex] }
                BulkFrameMaterializer { slots, store, guard, onExtract ->
                    try {
                        VideoDecoder.decodeInto(
                            context, videoUri, neededPtsUs, store, guard, onExtract
                        ) == slots.size
                    } catch (e: VideoDecoder.UnsupportedException) {
                        logW("顺序硬解不可用, 回退逐帧取帧（会慢很多）: ${e.message}")
                        slots.forEachIndexed { i, slot ->
                            if (guard != null && !guard.isActive()) {
                                throw kotlinx.coroutines.CancellationException("生成已取消")
                            }
                            if (!materializeOne(supplier, slot.srcIndex, i, store)) {
                                return@BulkFrameMaterializer false
                            }
                            onExtract?.invoke(i + 1, slots.size)
                        }
                        true
                    }
                }
            } else {
                null
            }
            try {
                return@withContext runTimedMaterial(
                    TimedMaterial(
                        outputFile, tier, prepared, source, "MP4 转换失败",
                        materializer = { srcIndex, slotIndex, store ->
                            materializeOne(supplier, srcIndex, slotIndex, store)
                        },
                        bulkMaterializer = bulk,
                        frameStore = decision.store,
                        guard = guard
                    ),
                    onProgress
                )
            } finally {
                VideoSource.releaseQuietly(retriever)
            }
        } catch (e: CancellationException) {
            // 取消是"用户要求停"而不是失败: 半成品与缓存的收尾在各自的 finally 里已经做完,
            // 这里只把取消信号原样传出去（ViewModel 会静默收尾, 不弹错误提示）
            logI("MP4 生成被取消（清空队列/换素材/退出）")
            throw e
        } catch (e: Exception) {
            logE("MP4 转换失败", e)
            fail(e.message ?: "未知错误")
        }
    }

    // ══════════════════════════════════════════════════════════════════════
    // 生成：原样档（565 全帧+行增量 / 4:2:0 全帧）
    // ══════════════════════════════════════════════════════════════════════

    /**
     * **单档试跑超时**（V5.0.1，见 [RAW_TIER_TIME_BUDGET_MS]）。
     *
     * 与 [CuEncoder.BudgetExceededException] 的区别：后者是"这一档装不下"，本异常是
     * "这一档跑不完"。调用方对两者的处置相同（删半成品、退下一档），但日志/诊断必须分开，
     * 否则"卡在 57%"会被误诊成容量问题。
     */
    internal class RawTierTimeoutException(
        val elapsedMs: Long,
        val frames: Int
    ) : Exception("原样档超时: ${elapsedMs}ms / $frames 帧")

    /**
     * 一趟生成的结果。
     *
     * `internal` 而非 `private`: 压缩通路的**生产入口** [runCompressedPass] 是 JVM 单测的接缝
     * （`CuCompressedGenerationTest` 用合成的 [FrameSource] 直接跑生产通路, 见那里的说明）。
     */
    internal class PassResult(
        val writer: CuEncoder.Writer,
        val bytes: Long,
        val codec: Int,
        /** 压缩通路的逐帧诊断行; 原样通路恒为空 */
        val frameDiagnostics: List<String> = emptyList(),
        /**
         * 实际写出的显示帧数。压缩档的**容量兜底**可能把尾巴裁掉几帧（V5.0.1），
         * 此时它小于计划帧数；-1 = 未声明（调用方按计划值）。
         */
        val shownFrames: Int = -1
    )

    /**
     * 压缩通路"一个 qscale"的编码结果: [fits] = 全部帧都在预算内编完; [bytes] = 已编码字节数。
     *
     * `internal` 而非 `private`: 速率搜索回路（[runCompressedSearchPass]）的**测试接缝**
     * （见 `CuCompressedGenerationTest`）。
     */
    internal class CompressedAttempt(val fits: Boolean, val bytes: Long)

    /**
     * 压缩通路的**帧读取游标**: 按槽位号顺序取 4:2:0 三平面。
     *
     * 试算趟只读一次; 落盘趟 [reset] 后再读一次 ⇒ **每帧只渲染一遍/趟, 且两趟顺序完全一致**。
     * 三平面缓冲由 [toYcbcr420] 在生成器内复用, 因此这里不额外持有像素。
     *
     * `internal` 而非 `private`: 速率搜索回路（[runCompressedSearchPass]）的**测试接缝**
     * （见 `CuCompressedGenerationTest`）。
     */
    internal class FrameCursor(
        private val frames: Int,
        private val source: FrameSource
    ) {
        private var at = 0

        /** 读第 [i] 帧; `i != at` 说明调用顺序坏了 ⇒ 明确拒绝而不是错位取值 */
        fun read(i: Int): Ycbcr420Planes {
            require(i == at) { "FrameCursor 必须顺序读取: 期望 $at, 实际 $i" }
            require(i in 0 until frames) { "帧号越界: $i" }
            at++
            return source.planeAt(i)
        }

        /** 回到第 0 帧（落盘趟重跑前调用） */
        fun reset() {
            at = 0
        }
    }

    // ══════════════════════════════════════════════════════════════════════
    // 生成：原样档（565 全帧+行增量 / 4:2:0 全帧）
    // ══════════════════════════════════════════════════════════════════════

    /**
     * **生成进度（0..100）的唯一算法处** —— 三条通路（图片 / 原样素材 / 压缩素材）共用。
     *
     * ## 契约（JVM 单测直接跑生产通路钉住）
     *  · **单调不减**（只在整数百分比真的变大时才回调, 重复值不发）;
     *  · **永不越过 100%**;
     *  · **以 100 收尾**（收尾发生在写盘完成之后）。
     *
     * ## 为什么不再是"每趟吃掉剩余一半"的几何份额（V4.9.7~V4.9.15 的做法）
     * 几何份额单调、收敛、恒 < 1, 但它有个致命表现: **最后几趟几乎不动** ——
     * 第 8 趟只占剩余窗口的 1/256。而压缩通路的尾巴**全是最贵的趟**:
     *  · **末次重跑**（选定档真跑落盘, 一整趟）;
     *  · **救援**（等份额预算判不下时: 自然总量实测 1 趟 + 二分 ≤8 趟 + 落盘 1 趟 = **十整趟**）。
     * 长视频（1200 帧）上一趟就是几十秒 ⇒ 十几分钟都停在"99%"。用户报障原话:
     * **"很容易卡 99%，尤其比较长的视频"**。
     *
     * ## 现在的模型: 阶段（phase）+ 步（pass）
     * 每一段工作**先声明**"从当前位置走到哪、大约几步"（[phaseStarted]）, 每走一步就把
     * **剩余窗口按剩余步数均分**（[passStarted]）⇒ 每一趟都在动, 没有"看不见的趟"。
     * ```
     * 抽取（P2 帧缓存）   0 → 50%    1 步（每帧线性）
     * 搜索试算           → 80%      ≤16 步（实际趟数少 ⇒ 后面的趟走得更快, 不会停住）
     * 末次重跑（落盘）    → 100%     1 步（这一趟自己走完剩余窗口）
     * 救援（10 趟）       → 100%     10 步
     * ```
     * 步数是**估计值**: 估多了只是"每步走得快一点", 估少了只是"最后一趟吃得少一点" ——
     * 两者都不会倒退或越界（每一步只从当前位置往外分, 且走完就把自己那一段结清）。
     *
     * @param onProgress `null` ⇒ 全程零开销（不装帧回调也不用算百分比）
     *
     * `internal` 而非 `private`: 进度契约由 JVM 单测跑**生产通路**断言
     * （`CuCompressedGenerationTest` / `CuTimedMaterialTest`）, 不另写一份算术。
     */
    internal class Progress(private val onProgress: ((Int) -> Unit)?) {

        /** 已经走到哪（0..1）; 每趟结清后前进（见 [settle]） */
        private var cursor = 0.0

        /** 当前阶段的终点（0..1） */
        private var phaseTo = 1.0

        /** 当前阶段还剩几步（含正在走的这一步） */
        private var stepsLeft = 1

        /** 本步（本趟）的起点与宽度 */
        private var base = 0.0
        private var stepSpan = 1.0

        /** 是否正在走某一步（决定 [passStarted] 要不要先结清上一趟） */
        private var inStep = false

        /** 抽取段的总帧数（0 = 本次生成没有抽取段） */
        private var extractTotal = 0

        /** 上一次发出去的整数百分比（去重 + 单调守门） */
        private var last = -1

        /**
         * 开一个阶段: 从**当前位置**走到 [to]（0..1 的绝对份额）, 分 [steps] 步。
         *
         * [to] 早于当前位置（重复调用 / 已经走到底）⇒ 这一步宽度为 0, 只保证不倒退。
         */
        fun phaseStarted(to: Double, steps: Int = 1) {
            if (onProgress == null) return
            settle()
            phaseTo = to.coerceIn(cursor, 1.0)
            stepsLeft = maxOf(1, steps)
            emit(cursor)
        }

        /** 当前阶段里的**下一趟**开始（一趟 = 把全部槽位编一遍） */
        fun passStarted() {
            if (onProgress == null) return
            settle()
            inStep = true
            base = cursor
            stepSpan = (phaseTo - cursor).coerceAtLeast(0.0) / stepsLeft.toDouble()
            stepsLeft = maxOf(1, stepsLeft - 1)          // 这一趟走完就少一步
            emit(base)
        }

        /** 本趟已编完 [done] / [total] 帧 */
        fun frameDone(done: Int, total: Int) {
            if (onProgress == null || total <= 0) return
            val frac = done.toDouble().coerceIn(0.0, total.toDouble()) / total.toDouble()
            emit(base + stepSpan * frac)
        }

        /** 抽取段开始（帧缓存: 0 → [EXTRACT_SHARE] 这段窗口, 一趟） */
        fun extractionStarted(total: Int) {
            if (onProgress == null || total <= 0) return
            extractTotal = total
            phaseStarted(EXTRACT_SHARE, 1)
            passStarted()
        }

        /** 抽取段已完成 [done] 帧 */
        fun extractionFrameDone(done: Int) {
            if (onProgress == null || extractTotal <= 0) return
            frameDone(done, extractTotal)
        }

        /** 抽取段结束: 结清这一步, 编码各阶段接着从当前位置走 */
        fun extractionFinished() {
            if (onProgress == null || extractTotal <= 0) return
            settle()
            emit(cursor)
        }

        /** 全部写完（含落盘收尾） */
        fun done() {
            cursor = 1.0
            inStep = false
            emit(1.0)
        }

        /**
         * 结清正在走的那一步: 无论它是否跑完（被预算提前中断也算）——
         * 那一趟的**时间已经花掉了**, 进度就该前进到自己那一段的终点。
         */
        private fun settle() {
            if (!inStep) return
            cursor = maxOf(cursor, base + stepSpan)
            inStep = false
        }

        /** [fraction] 是 **0..1 的份额**, 这里换算成界面要的整数百分比 */
        private fun emit(fraction: Double) {
            val p = (fraction * 100.0).toInt().coerceIn(0, 100)
            if (p <= last) return
            last = p
            onProgress?.invoke(p)
        }

        private companion object {
            /**
             * 抽取段在进度条里占的份额（剩下 `1-EXTRACT_SHARE` 给编码各阶段）。
             * 取一半的依据: 抽取是"每槽一次解码", 编码是"多趟纯 CPU" —— 谁占时间多取决于素材,
             * 但两个阶段都**必须**在同一根单调进度条上有位置（否则用户看到进度倒退）。
             */
            const val EXTRACT_SHARE = 0.5
        }
    }

    /**
     * 原样档的**一趟**：不压缩，直接把这一档的记录写出去（阶梯的第 ①②③ 档共用这一趟）。
     *
     * @param source 逐槽取帧（[FrameSource]）
     * @param stays 逐槽的显示时长（ms）, 与 [source] 的下标一一对应
     * @param ycbcr true ⇒ `kind=3`（4:2:0 全帧）/ false ⇒ `kind=1/2`（565）
     * @param onProgress 逐帧进度（0..100, 见 [Progress]）; `null` ⇒ 不算进度
     * @param fullFramesOnly 565 档的**两种写法**（只在 `ycbcr = false` 时有意义）:
     *   true = 阶梯第 ① 档"565 全帧"（只写自包含 `kind=1`, **不做行增量**;
     *     但"与上一条逐字节相同"时只并时长 ⇒ 体积 = 不同内容的帧数 × 115,210 **≤ `raw565`**,
     *     具体多少**只能实测** —— 见 [CuEncoder.Writer.addFullFrame]）;
     *   false = 阶梯第 ② 档"565 行增量"（允许 `kind=2` 与时长合并 —— 体积也只能实测）
     * @param budgetBytes 写入器的预算（**默认 = 档位用户区**）; 阶梯档位传 `cap + 16`,
     *   于是"装不下 cap"在写入器里**当场**成立（超了抛 [CuEncoder.BudgetExceededException],
     *   由调用方判"这一档不行、退下一档"）
     * @param ladderStep true = 本趟是阶梯里的一档: 进度由调用方发放（本趟不
     *   `phaseStarted`/`passStarted`/`done` —— 后面可能还有别的档要试）
     */
    private fun runRawPass(
        source: FrameSource,
        stays: LongArray,
        tier: GenTier,
        outputFile: File,
        ycbcr: Boolean,
        onProgress: ((Int) -> Unit)? = null,
        /** 与抽取段共用的进度器（P2 帧缓存）; null ⇒ 自己新建一个（只有这一趟） */
        sharedProgress: Progress? = null,
        /** 取消判据（V4.9.13）: 每帧检查一次 */
        guard: RunGuard? = null,
        fullFramesOnly: Boolean = false,
        budgetBytes: Long = tier.userBytes,
        ladderStep: Boolean = false,
        /** 单档墙钟上限（ms；≤0 = 不限）。见 [RAW_TIER_TIME_BUDGET_MS] */
        timeBudgetMs: Long = 0L
    ): PassResult {
        // 原样通路只有一趟 ⇒ 这一趟自己走完剩余窗口（有抽取段时就是 50%→100% 的一条直线;
        // 图片通路没有抽取段, 就是 0→100）
        val progress = sharedProgress ?: Progress(onProgress)
        if (!ladderStep) {
            progress.phaseStarted(1.0, steps = 1)
            progress.passStarted()
        }
        val startedAt = System.currentTimeMillis()
        outputFile.delete()
        val writer = CuEncoder.Writer(outputFile, budgetBytes)
        var handedOff = false
        try {
            for (i in stays.indices) {
                requireActive(guard)
                GenerationPulse.tick()
                // 看门狗：单档超过墙钟上限 ⇒ 放弃这一档（半成品由 finally 删除）。
                // 每 16 帧检查一次（约 1~20s 粒度）即可，避免每帧取时钟。
                if (timeBudgetMs > 0L && (i and 0x0F) == 0 &&
                    System.currentTimeMillis() - startedAt > timeBudgetMs
                ) {
                    throw RawTierTimeoutException(
                        System.currentTimeMillis() - startedAt, i
                    )
                }
                when {
                    ycbcr -> {
                        val p = source.planeAt(i)
                        writer.addYcbcr420Frame(p.y, p.cb, p.cr, stays[i])
                    }
                    // 阶梯第 ① 档: 每帧自包含全帧（不做行增量; 与上一条相同则只并时长
                    // ⇒ 体积 ≤ raw565, 具体多少只能实测 —— 所以这一档也要真编一遍）
                    fullFramesOnly -> writer.addFullFrame(source.rasterAt(i), stays[i])
                    // 阶梯第 ② 档: 逐行比较（全同并时长 / 部分变化发行增量 / 否则全帧）
                    else -> writer.addFrame(source.rasterAt(i), stays[i])
                }
                progress.frameDone(i + 1, stays.size)
            }
            val written = outputFile.length()
            if (!ladderStep) progress.done()
            handedOff = true
            return PassResult(
                writer, written,
                if (ycbcr) CuCodecProfile.CODEC_YCBCR420 else CuCodecProfile.CODEC_PLAIN_565
            )
        } finally {
            // 取帧中途抛异常（MP4 解码失败等）时**必须**在这里收尾:
            // 写入器不关 ⇒ 文件被占用删不掉, 磁盘上就留一个半成品（Windows 上 `delete()` 只是失败不报错）。
            // 成功路径把写入器交给调用方（它负责 `finish()` + `close()`）, 这里不动。
            if (!handedOff) {
                runCatching { writer.close() }
                outputFile.delete()
            }
        }
    }

    // ══════════════════════════════════════════════════════════════════════
    // 生成：V3 块压缩（kind=4, 速率搜索 + 内容自适应 I 帧间隔）
    // ══════════════════════════════════════════════════════════════════════

    /**
     * 压缩档：`kind=4`（8×8 DCT 块压缩）—— 位流由 [CuBlockEncoder] 产出, 本层只做
     * "取帧 → 摊预算 → 速率搜索 → 落盘"。
     *
     * ## 速率搜索（规范 §5.2: 预测起点 + 区间二分 + 单调性修补 + 末次重跑 + 兜底）
     * 全在 [searchQscale] 里, 本函数只负责"把锚点档（`qRef`）与摊平预算喂进去,
     * 再把选定档**完整重跑一遍**落盘":
     * 参考趟 → 按 `bytes(q) ≈ bytes(qRef)·(qRef/q)^0.8` 反解起点 → 区间二分
     * （装得下就往细试、装不下就往粗走, 后者同时是**单调性修补**）→ 窗口内一个都没装下时
     * **夹逼出最细的可行档**（§5.2 ③: 无可行档则 ×2 上抬直到 [CuV3Quant.QSCALE_MAX]）→ 末次重跑
     * （既有不变式: 磁盘上的文件只来自这次重跑）→ 兜底从选定档向上线性找。
     * 趟数由 [QSCALE_PASS_LIMIT_TOTAL] 统一分配; 只有**连 `qscale = 255` 都装不下**才抛
     * [CuEncoder.BudgetExceededException], 由调用方走既有的预算超限文案。
     *
     * ## 每趟试算都是"干净状态"（不变式）
     * [encodeCompressedFrames] 的预算累加器 `used` 是**该趟的局部变量**（每调用一次从 0 起）,
     * 帧游标 [FrameCursor.reset] 回到第 0 帧, 编码器每趟新建 ⇒ 试算趟之间不共享任何状态:
     * 预算计数器、显示参考都不跨趟残留。**这里没有跨次（跨调用）状态** —— 产物只由入参决定。
     *
     * ## 跨帧参考
     * **一趟一个 [CuBlockEncoder] 实例**：P 帧只发变化块, 参考必须在前一帧提交的
     * 显示状态上延续。
     *
     * ## 帧型：恒定 GOP（规范 §5.4）
     * 首帧恒为 I 帧, 之后每 [COMPRESSED_GOP]（= 24）帧一个 I 帧（[gopIFlags]）。
     * 位流里**没有"间隔"字段**（只有逐帧的 I/P 标志）⇒ 帧型只是编码器的选择, 不动格式。
     * V4.9.6 删除了"按内容变化率自适应间隔"（含 `ratio ≥ 0.5 ⇒ 全 I` 与逐趟重算）:
     * 实测它的画质收益 ≤0.1 灰度级（不可见）却稳定多花 2.5%~2× 体积, 见 [COMPRESSED_GOP]。
     * 顺带的好处: 每趟试算的编码配置完全相同 ⇒ 搜索是纯一维的 `bytes(q)`, 产物与搜索路径无关。
     *
     * ## 落盘写入器（[CuEncoder.Writer]）的生命周期
     * 写入器**在末次重跑里才创建**（先 `delete` 再新建, 构造即清空）:
     *   · 磁盘上的产物只可能来自这次重跑（既有不变式由此**逐字节**成立）;
     *   · 绝不在"文件已打开"的状态下删除路径 —— Linux/Android 上 `delete` 对已打开文件是
     *     "成功但只是 unlink", 后续写入进的是**已经不在目录里的 inode**, 路径上会留下 0 字节文件
     *     （表现是"生成成功却报产物为空"）。
     *
     * @param cap 该档位留给 payload 的字节预算（= [CuRepresentation.RepPlan.cap]）
     * @param ratio `cap / raw420`（容量比）—— **只用于诊断日志**, 不再参与任何决策
     * @param onProgress 生成进度（0..100, 见 [Progress]）; `null` ⇒ 不算进度
     */
    internal fun runCompressedPass(
        source: FrameSource,
        stays: LongArray,
        tier: GenTier,
        outputFile: File,
        cap: Long,
        ratio: Double,
        onProgress: ((Int) -> Unit)? = null,
        /** 与抽取段共用的进度器（P2 帧缓存）; null ⇒ 自己新建一个 */
        sharedProgress: Progress? = null,
        /** 取消判据（V4.9.13）: 每帧检查一次（试算趟与落盘趟都查） */
        guard: RunGuard? = null
    ): PassResult {
        val cursor = FrameCursor(stays.size, source)
        val progress = sharedProgress ?: Progress(onProgress)
        // ★ V5.0.1：压缩档的**容量兜底**可能把尾巴裁掉几帧（见救援循环）。搜索/试算始终按
        //   全量 `stays`；只有落盘趟使用 `writeStays`，所以"搜索判定"不被裁剪影响。
        var writeStays = stays
        // 进度分阶段（见 Progress 的说明）: 试算 ≤[QSCALE_PASS_LIMIT_TOTAL] 趟走到 SEARCH_PHASE_TO,
        // 之后的"末次重跑"（1 趟）或"救援"（≤10 趟）在剩余窗口里走完 —— 这两段是全流程最贵的部分,
        // 必须各自在进度条上有位置（否则就是用户报障的"卡 99%"）。
        progress.phaseStarted(SEARCH_PHASE_TO, QSCALE_PASS_LIMIT_TOTAL)
        /** 每趟的逐帧进度（试算趟与落盘趟共用; 一趟 = 把所有槽位编一遍） */
        val onFrame: (Int) -> Unit = { i -> progress.frameDone(i + 1, writeStays.size) }
        val diagnostics = ArrayList<String>(stays.size + QSCALE_PASS_LIMIT_TOTAL + 1)
        // 末次重跑（= search 的 emit, 它才是"选定档真跑落盘"）自己实测的逐帧观测量
        val emitRates = IntArray(stays.size)
        val emitIsI = BooleanArray(stays.size)
        /** 末次重跑实测的置位块数与最坏块行操作数（`codedBlocks` / `worstRowOps` 诊断字段的真值） */
        val emitCoded = IntArray(stays.size)
        val emitRowOps = LongArray(stays.size)
        var emitFits = false
        var emitBytes = 0L
        /** 落盘写入器: 只在 [runCompressedSearchPass] 的 emit 回调里创建（见上面的生命周期说明） */
        var writer: CuEncoder.Writer? = null

        // ── 试算: 每趟**新建 [CuBlockEncoder]**（跨帧显示状态 ⇒ 每趟必须从干净状态起编）,
        //    帧型恒为 [COMPRESSED_GOP]（GOP 恒定 ⇒ 每趟的编码配置完全相同, 搜索是纯一维的 `bytes(q)`）;
        //    预算累加器在 [encodeCompressedFrames] 内部是局部量 ⇒ 试算之间不残留
        fun probeAt(qstep: Int): ProbeRun {
            GenerationPulse.enter("压缩试算 q=$qstep")
            cursor.reset()
            progress.passStarted()
            val attempt = encodeCompressedFrames(
                cursor, stays, COMPRESSED_GOP, cap, qstep, null, onFrame,
                BudgetPolicy.EQUAL_SHARE, guard
            )
            return ProbeRun(attempt.bytes, attempt.fits)
        }

        /**
         * **落盘趟**（选定档完整重跑）—— 搜索的 `emit` 与救援趟共用同一份实现。
         *
         * 不变式：磁盘上的文件**只来自一次完整的落盘趟**（不落盘试算的中间产物一律丢弃）。
         */
        fun writePass(
            qstep: Int,
            policy: BudgetPolicy,
            onPayload: ((ByteArray, Long, Int, Boolean, Int, Long) -> Unit)?
        ): CompressedAttempt {
            GenerationPulse.enter("压缩落盘 q=$qstep")
            cursor.reset()
            writer?.close()
            val sink = CuEncoder.Writer(outputFile, tier.userBytes)
            writer = sink
            progress.passStarted()
            val attempt = encodeCompressedFrames(cursor, writeStays, COMPRESSED_GOP, cap, qstep, { payload, delay, i, isI, coded, rowOps ->
                // ★ 落盘: 选定档的 payload 真的写进文件（既有不变式）
                sink.addCompressedFrame(payload, delay)
                onPayload?.invoke(payload, delay, i, isI, coded, rowOps)
                // 变化率只为诊断: I 帧的掩码本来就全置位 ⇒ 记 -1（"帧型"不是"内容在变"）
                emitRates[i] = if (isI) RATE_NOT_APPLICABLE else coded * 1000 / CuBlockGeometry.BLOCK_COUNT
                emitCoded[i] = coded
                emitRowOps[i] = rowOps
                emitIsI[i] = isI
            }, onFrame, policy, guard)
            emitFits = attempt.fits
            emitBytes = attempt.bytes
            return attempt
        }

        /**
         * **自然总量**（[BudgetPolicy.NATURAL] 下的一趟实测）: 不设每帧预算时的真实体积。
         *
         * 超 `cap` 会当场中断 ⇒ 通常比一整趟便宜。这就是"到底装不装得下"的真判据。
         */
        fun naturalTotal(qstep: Int): Long {
            GenerationPulse.enter("压缩救援试算 q=$qstep")
            cursor.reset()
            progress.passStarted()
            return encodeCompressedFrames(
                cursor, stays, COMPRESSED_GOP, cap, qstep, null, onFrame, BudgetPolicy.NATURAL, guard
            ).bytes
        }

        val search = try {
            runCompressedSearchPass(
                cap = cap,
                qRef = QSCALE_SEARCH_START,
                probe = { qstep -> probeAt(qstep) },
                emit = { qstep, onPayload ->
                    // **末次重跑**（选定档真跑落盘, 一整趟）: 让它自己走完剩余窗口（1 步）——
                    // 这一趟在长视频上是几十秒, 用几何份额的话它会全部落在"99%"里。
                    progress.phaseStarted(1.0, steps = 1)
                    writePass(qstep, BudgetPolicy.EQUAL_SHARE, onPayload)
                }
            )
        } catch (e: Throwable) {
            // 取帧/编码中途抛异常（MP4 解码失败、内部断言等）:
            // **必须**在这里关掉写入器再删文件 —— 写入器不关 ⇒ 文件被占用, `delete()` 在 Windows 上
            // 只是返回 false（不抛）, 磁盘上就留下一个半成品, 而调用方此时还拿不到 writer 引用。
            runCatching { writer?.close() }
            outputFile.delete()
            throw e
        }
        diagnostics.addAll(search.diagnostics)

        // ── 救援（V4.9.12；**B2g 改为"采样定档 + 单趟自然落盘"**）──
        // 只在**原搜索穷尽**时才会走到（因此对原来能成功的素材: 产物逐字节不变）。
        //
        // 为什么改：等份额预算在"每帧份额 < I 帧体积"时每一档都在 I 帧被拒, 主搜索必然穷尽;
        // 旧的救援要对**整份**做 1 趟自然总量 + 8 趟二分 + 1 趟落盘 = **十整趟全帧编码**
        // （真机 8M/1,057 帧实测 12m46s ≈ 724ms/帧, 其中绝大部分就是这十趟）。
        // 新算路: 定档只用**采样窗口**（头段+中段各一个 GOP, 与探针/容量闸门同一个
        // [compressedSampleOffsets]）, 判据仍是"预测 ≤ cap 的 99%"; 落盘只跑**一趟**
        // NATURAL（每帧不限预算, 总量仍受 cap 约束）, 万一预测偏乐观就按幂律抬 q 有界重试。
        // 产物的"装得下"最终仍由编码器本体的 `Σ(10+payload) ≤ cap` 决定（判据没变）。
        var chosenQ = search.qscale
        var rescueNatural = 0L
        if (chosenQ < 0) {
            progress.phaseStarted(1.0, steps = RESCUE_PASS_STEPS)
            val sampleOffsets = compressedSampleOffsets(stays.size)
            val predictedMemo = HashMap<Int, Long>()
            // ★ V5.0.1：采样预测按 85% cap 定档（见 RESCUE_TARGET_PERCENT）
            val target = (cap * RESCUE_TARGET_PERCENT / 100L).coerceAtLeast(1L)

            /** 整份体积的**采样预测**（0 = 采样失败; 调用方据此判失败, 与旧路径同结局） */
            fun predictedTotal(qstep: Int): Long {
                predictedMemo[qstep]?.let { return it }
                val sample = sampleCompressedBytes(source, stays.size, sampleOffsets, qstep, guard)
                val predicted = if (sample.frames <= 0) 0L else predictTotalBytes(sample, stays.size)
                predictedMemo[qstep] = predicted
                return predicted
            }

            var hiFit = 0
            val pMax = predictedTotal(CuV3Quant.QSCALE_MAX)
            if (pMax in 1..target) {
                // 最粗档预测装得下。**V5.0.1 快速路径**：不跑 8 趟夹逼 ——
                // 高运动素材的 V3 体积主要由"变化块数"决定，q 从 62 抬到 99 只差 24B/帧
                // （真机实测），夹逼多跑 2 分钟也选不出明显更好的档。
                // 只试**一个**幂律预测档；它装不下就直接用 255（仍留 5% 帧数余量 + 容量裁剪）。
                hiFit = CuV3Quant.QSCALE_MAX
                val q0 = predictQscale(CuV3Quant.QSCALE_MAX, pMax, target)
                if (q0 in CuV3Quant.QSCALE_MIN until CuV3Quant.QSCALE_MAX) {
                    val p = predictedTotal(q0)
                    if (p in 1..target) hiFit = q0
                }
                logI(
                    "CUQ 救援快速定档: pMax=$pMax target=$target q0=$q0 hiFit=$hiFit" +
                            "（采样趟 ${predictedMemo.size}, 不做 8 趟夹逼）"
                )
            } else {
                // 预测就超 cap（或采样失败）⇒ **整份**实测一次最粗档, 这是"报超容量"的前提条件
                // （覆盖不变式: 只有实测过 255 且它装不下才允许判失败）。
                val actual = naturalTotal(CuV3Quant.QSCALE_MAX)
                if (actual in 1..cap) {
                    // 预测偏悲观（采样段比整份难）⇒ 最粗档实测可行, 直接用它落盘
                    hiFit = CuV3Quant.QSCALE_MAX
                } else {
                    rescueNatural = actual
                }
            }

            if (hiFit > 0) {
                // ── 落盘: NATURAL 一趟（磁盘上的文件仍然只来自一次完整重跑）──
                // 进度: 采样趟已经各自走过一小步; 落盘这一整趟必须**独占剩余窗口**
                //（否则长视频上它会整段挤在"99%"里 —— V4.9.15 的老缺陷）。
                progress.phaseStarted(1.0, steps = 1)
                // ★ V5.0.1：救援落盘先留 5% 帧数余量（采样预测对整份偏乐观，见常量注释）。
                //   只在**救援**路径生效 —— 正常搜索选出的 q 不裁帧。
                if (writeStays.size > 20) {
                    val keep = (writeStays.size.toLong() * RESCUE_FRAME_HEADROOM_PERCENT / 100L)
                        .toInt().coerceAtLeast(1)
                    if (keep < writeStays.size) {
                        logW(
                            "CUQ 救援: 采样定档 q=$hiFit ⇒ 落盘先留 5% 余量，" +
                                    "帧数 ${writeStays.size} → $keep"
                        )
                        writeStays = writeStays.copyOf(keep)
                    }
                }
                var qTry = hiFit
                var attempt = writePass(qTry, BudgetPolicy.NATURAL, null)
                var retries = 0
                var trims = 0
                while (!attempt.fits && qTry < CuV3Quant.QSCALE_MAX) {
                    logW(
                        "CUQ 救援落盘失败: q=$qTry bytes=${attempt.bytes}B cap=$cap " +
                                "frames=${writeStays.size} ⇒ 处理"
                    )
                    // ★ V5.0.1 **容量兜底（降级）**：V3 压缩的体积主要由"多少块被判为变化"
                    //   决定，qscale 抬到很高也可能**几乎不降体积**（真机 q=62→99 只差 24B/帧，
                    //   两趟都恰好超 cap 3~7KB）。这时再抬 q 是白跑 60s/趟；正确做法是
                    //   **按实测字节把尾巴裁掉几帧**（≤5%），再按同一 q 落一趟。
                    //   产物仍是 full 的合法 .cu（只是比请求的裁剪短一点），日志/结果如实记录。
                    if (attempt.bytes > cap && writeStays.size > 1 && trims < MAX_CAPACITY_TRIMS) {
                        val keep = (writeStays.size.toLong() * cap * 95L / 100L / attempt.bytes)
                            .toInt().coerceIn(1, writeStays.size - 1)
                        if (keep < writeStays.size) {
                            logW(
                                "CUQ 救援容量兜底: ${attempt.bytes}B > cap ${cap}B ⇒ " +
                                        "裁到 $keep 帧（原 ${writeStays.size}）"
                            )
                            writeStays = writeStays.copyOf(keep)
                            trims++
                            attempt = writePass(qTry, BudgetPolicy.NATURAL, null)
                            continue
                        }
                    }
                    if (retries >= RESCUE_WRITE_RETRIES) break
                    retries++
                    qTry = if (retries >= RESCUE_WRITE_RETRIES) {
                        // 最后一跳直接到最粗档：保证"有界收尾"——要么 255 装得下（成功），
                        // 要么连 255 都装不下（明确失败）。不在这里线性蹭 3 分钟。
                        CuV3Quant.QSCALE_MAX
                    } else {
                        (qTry * RESCUE_COARSEN_FACTOR).toInt()
                            .coerceIn(qTry + 1, CuV3Quant.QSCALE_MAX)
                    }
                    attempt = writePass(qTry, BudgetPolicy.NATURAL, null)
                }
                if (attempt.fits) {
                    chosenQ = qTry
                    rescueNatural = attempt.bytes
                    diagnostics.add(
                        "CUQ rescue q=$qTry naturalBytes=$rescueNatural cap=$cap " +
                                "frames=${writeStays.size} (plan=${stays.size}, trims=$trims) " +
                                "equalSharePerFrame=${cap / writeStays.size} " +
                                "samplePasses=${predictedMemo.size} writeRetries=$retries"
                    )
                    logI(
                        "CUQ 救援: 等份额判不下 ⇒ 采样定档 q=$qTry 落盘 ${attempt.bytes}B " +
                                "≤ cap $cap（帧 ${writeStays.size}/${stays.size}, 容量裁剪 $trims, " +
                                "采样趟 ${predictedMemo.size}, 落盘重试 $retries）"
                    )
                } else {
                    rescueNatural = attempt.bytes
                }
            }
        }
        if (chosenQ < 0) {
            // 连 q=255 都没找到装得下的档（覆盖不变式: 到这个分支时 255 一定已经实测过）:
            // 关掉写入器、删掉半成品, 走既有的预算超限异常与文案。
            // ⚠ 一条记录都没写出去 ⇒ usedBytes 传 0（不是 cap）, 免得文案把"可用容量"说成"已用容量";
            //   needBytes 传**实测的自然总量**（q=255 且不限每帧预算时的真实需要）——
            //   文案里的"实测最小 x MB"必须是真的量出来的, 不能拿等份额下的中断字节数冒充。
            writer?.close()
            outputFile.delete()
            throw CuEncoder.BudgetExceededException(
                0L,
                if (rescueNatural > 0L) rescueNatural else search.bytes,
                tier.userBytes,
                0
            )
        }
        if (!emitFits) {
            // 搜索的末次重跑判定"装得下", 而这里同参同序却失败 ⇒ 内部状态坏了。
            // 按预算超限报错, 不产出半个文件
            writer?.close()
            outputFile.delete()
            throw CuEncoder.BudgetExceededException(0L, emitBytes, tier.userBytes, 0)
        }
        // qscale ≥ 0 ⇒ 搜索一定调用过 emit（且判定装得下）⇒ 写入器必然已创建
        val sink = writer ?: error("压缩通路内部状态坏了: 选定 q=$chosenQ 却没有落盘写入器")
        for (i in writeStays.indices) {
            appendFrameDiagnostics(
                gopDiagLine(
                    idx = i, isI = emitIsI[i], interval = COMPRESSED_GOP,
                    rateX1000 = emitRates[i], codedBlocks = emitCoded[i],
                    worstRowOps = emitRowOps[i]
                ),
                diagnostics
            )
        }
        logI(
            "CUPGOP 汇总: frames=${writeStays.size} records=${sink.recordCount} " +
                    "merged=${sink.mergedCount} qscale=$chosenQ ratio=%.3f gop=%d I帧数=%d"
                        .format(ratio, COMPRESSED_GOP, emitIsI.take(writeStays.size).count { it })
        )
        progress.done()
        return PassResult(
            sink, outputFile.length(), CuCodecProfile.CODEC_BLOCK_V3, diagnostics,
            shownFrames = writeStays.size
        )
    }

    /**
     * **文字压缩通路：采样定档 + 单趟落盘**（V4.10.6）。
     *
     * ## 为什么文字不再用 [runCompressedPass]（等份额搜索 + 救援）
     * [BudgetPolicy.EQUAL_SHARE] 的每帧预算 = `(cap − 已用) ÷ 剩余帧数`，**首帧的份额就是
     * `cap ÷ 帧数`**。文字帧的 I 帧（掩码全置位、每块都要发记录）体积**必然**大于这个平坦份额
     * ⇒ 每一趟试算都在**第 0 帧**被拒（诊断口径：`bytes=0 fit=false`），主搜索 7 趟全废，
     * 最终只能靠[救援][RESCUE_PASS_STEPS]：自然总量 1 趟 + 二分 ≤8 趟 + 落盘 1 趟 = **十整趟**。
     * 实测（8M / 1,286 帧 / 合成文字带）：**51s**，其中绝大部分是那十趟"渲染 + 编码全部帧"。
     * 而产物其实由**一趟**就能定：体积只取决于内容密度，而密度用几十帧就能量准。
     *
     * ## 现在的算路（两段，都是"趟数少、可预测"）
     * ```
     * ① 定档（采样，几百毫秒）: 对候选 qscale 只编**头段 + 中段**各一个 GOP（48 帧），
     *    预测整份 = 采样字节 × 总帧数 ÷ 采样帧数  ⇒ 交给 [runCompressedSearchPass] 夹逼
     *    （它对"预测值"跑同一套"找最细可行档"的算路, 判据 = 预测 ≤ cap 的 99%）
     * ② 落盘（**一趟**）: 用选定的 qscale + [BudgetPolicy.NATURAL] 完整重跑并写盘
     *    （唯一判据仍是编码器自己的 `Σ(10+payload) ≤ cap`；万一预测偏乐观, 搜索的向上兜底
     *    会换更粗的档再落一趟 —— 正常算路走不到）
     * ```
     * 实测同口径：1,286 帧从 51s 降到 **~8s**，且选到的档与救援那次**同一个**（q=37）。
     *
     * ## 与 [runCompressedPass] 的关系
     * 后者一字未改（GIF / MP4 / 兼容格式的产物字节不受影响）；两条路共用
     * [runCompressedSearchPass] 的搜索本体、[Progress] 的进度契约与预算超限文案。
     *
     * @param sampleOffsets 采样段起点（默认 = [compressedSampleOffsets]：头段 + 中段）
     */
    internal fun runTextCompressedPass(
        source: FrameSource,
        stays: LongArray,
        tier: GenTier,
        outputFile: File,
        sampleOffsets: IntArray = compressedSampleOffsets(stays.size),
        onProgress: ((Int) -> Unit)? = null,
        guard: RunGuard? = null
    ): PassResult {
        val frames = stays.size
        // cap 与生产同一处公式；落盘趟真正用的就是它（含那 1% 余量）
        val realCap = CuRepresentation.budgetOf(frames, tier.userBytes).cap
        // 搜索的判据留 1% 余量：采样预测有千分之几的抖动，选档宁可保守（多留一点装得下的余地）
        val searchCap = qscaleTargetBytes(realCap)
        val cursor = FrameCursor(frames, source)
        val progress = Progress(onProgress)
        progress.phaseStarted(TEXT_SAMPLE_PHASE_TO, QSCALE_PASS_LIMIT_TOTAL)
        val diagnostics = ArrayList<String>(frames + QSCALE_PASS_LIMIT_TOTAL + 1)
        val emitRates = IntArray(frames)
        val emitIsI = BooleanArray(frames)
        val emitCoded = IntArray(frames)
        val emitRowOps = LongArray(frames)
        var writer: CuEncoder.Writer? = null
        var emitFits = false
        var emitBytes = 0L
        /** 同一档只采一次（搜索会在夹逼里反复问到同一档） */
        val sampleMemo = HashMap<Int, SampleBytes>()

        fun sampleAt(qscale: Int): SampleBytes {
            val cached = sampleMemo[qscale]
            if (cached != null) return cached
            progress.passStarted()
            val measured = sampleCompressedBytes(source, frames, sampleOffsets, qscale, guard)
            sampleMemo[qscale] = measured
            return measured
        }

        fun predicted(qscale: Int): Long = predictTotalBytes(sampleAt(qscale), frames)

        /** 落盘趟（选定档完整重跑）—— 与 [runCompressedPass.writePass] 同款, 策略固定 NATURAL */
        fun writePass(qscale: Int): CompressedAttempt {
            cursor.reset()
            writer?.close()
            val sink = CuEncoder.Writer(outputFile, tier.userBytes)
            writer = sink
            progress.passStarted()
            val attempt = encodeCompressedFrames(
                cursor, stays, COMPRESSED_GOP, realCap, qscale,
                { payload, delay, i, isI, coded, rowOps ->
                    sink.addCompressedFrame(payload, delay)
                    emitRates[i] = if (isI) RATE_NOT_APPLICABLE else coded * 1000 / CuBlockGeometry.BLOCK_COUNT
                    emitCoded[i] = coded
                    emitRowOps[i] = rowOps
                    emitIsI[i] = isI
                },
                // 逐帧进度（这一趟是文字通路最贵的一段: 1,000+ 帧）
                { i -> progress.frameDone(i + 1, frames) },
                BudgetPolicy.NATURAL, guard
            )
            emitFits = attempt.fits
            emitBytes = attempt.bytes
            return attempt
        }

        val search = try {
            runCompressedSearchPass(
                cap = searchCap,
                qRef = CuV3Quant.QSCALE_MIN,
                // 探针 = **采样预测**：`bytes` 是整份预测体积, `fits` = 它在容量内
                probe = { qscale ->
                    val total = predicted(qscale)
                    ProbeRun(total, total in 1..searchCap)
                },
                emit = { qscale, _ ->
                    // 末次重跑（落盘）: 让它自己走完剩余窗口（1 步）
                    progress.phaseStarted(1.0, steps = 1)
                    writePass(qscale)
                }
            )
        } catch (e: Throwable) {
            // 取帧/编码中途抛异常: 关掉写入器再删半成品（Windows 上"文件仍被占用"时 delete 只是返回 false）
            runCatching { writer?.close() }
            outputFile.delete()
            throw e
        }
        diagnostics.addAll(search.diagnostics)

        if (search.qscale < 0 || !emitFits) {
            // 连"预测装得下"的档都没有（或末次重跑与预测不符 —— 内部状态坏了）:
            // 走既有的预算超限文案。`needBytes` = 最粗档的**预测整份体积**（比"写出去多少"有意义）
            writer?.close()
            outputFile.delete()
            throw CuEncoder.BudgetExceededException(
                0L, maxOf(search.bytes, emitBytes), tier.userBytes, 0
            )
        }
        val sink = writer ?: error("文字压缩通路内部状态坏了: 选定 q=${search.qscale} 却没有落盘写入器")
        for (i in 0 until frames) {
            appendFrameDiagnostics(
                gopDiagLine(
                    idx = i, isI = emitIsI[i], interval = COMPRESSED_GOP,
                    rateX1000 = emitRates[i], codedBlocks = emitCoded[i],
                    worstRowOps = emitRowOps[i]
                ),
                diagnostics
            )
        }
        val sample = sampleMemo[search.qscale]
        logI(
            "CUTX 采样定档: frames=$frames records=${sink.recordCount} merged=${sink.mergedCount} " +
                "q=${search.qscale} " +
                "采样帧=${sample?.frames ?: 0} 每帧地板=${sample?.perFrameBytes() ?: 0}B " +
                "预测=${search.bytes}B 实测=${emitBytes}B cap=$realCap " +
                "填充=%.1f%% 采样趟=${sampleMemo.size}".format(emitBytes * 100.0 / realCap)
        )
        progress.done()
        return PassResult(sink, outputFile.length(), CuCodecProfile.CODEC_BLOCK_V3, diagnostics)
    }

    /**
     * 压缩通路的**搜索接线**（规范 §5.2）—— 与 Android 无关, 因此 JVM 单测可以直接
     * 跑**同一条回路**（`CuCompressedGenerationTest` 传自己的 `FrameSource` 与落盘回调）。
     *
     * 两个回调的口径:
     *  · [probe]: 跑一趟**不落盘**的完整编码, 返回 [ProbeRun]（实测字节数 + 编码器**自己**给出的
     *    "装得下"判定）;
     *  · [emit]: 用选定档**完整重跑并落盘**（既有不变式: 磁盘上的文件只来自这次重跑）。
     *
     * 帧型不由这里决定（GOP 恒定, 见 [COMPRESSED_GOP]）⇒ 每趟的编码配置只差一个 `qscale`,
     * 搜索是纯一维的 `bytes(q)`。
     *
     * 趟号在**这里**发放（内部计数器搬进来）, 上界 [QSCALE_PASS_LIMIT_TOTAL] 只有一处执行。
     *
     * ⚠ [ProbeRun.fits] **必须**来自编码器本体（生产上是 [encodeCompressedFrames] 的
     * [CompressedAttempt.fits]）: 单看 `bytes ≤ cap` 会把"首帧连每帧预算都装不下"的那种失败
     * 误判成"装得下"（那种失败的中断字节数是 0）, 整个搜索会因此往细档跑偏 ⇒ 明明装得下也报超容量。
     *
     * @return `qscale < 0` = 连 `qscale = 255` 都没找到装得下的档（调用方按预算超限报错）
     */
    internal fun runCompressedSearchPass(
        cap: Long,
        qRef: Int,
        probe: (Int) -> ProbeRun,
        emit: (Int, ((ByteArray, Long, Int, Boolean, Int, Long) -> Unit)?) -> CompressedAttempt
    ): QscaleSearchResult {
        var passNo = 0
        return searchQscale(
            qRef = qRef,
            cap = cap,
            nextPass = { ++passNo },
            probe = probe,
            emit = emit
        )
    }

    // ══════════════════════════════════════════════════════════════════════
    // 速率搜索（规范 §5.2）: 夹逼最细可行档 + 末次重跑 + 向上兜底
    // ══════════════════════════════════════════════════════════════════════

    /**
     * 速率搜索的可观测输出: [qscale] = 选定档（-1 = 连 `qscale = 255` 都没找到）,
     * [diagnostics] = `CUQ` 诊断行（每档一行 + 末行的 `CUQ 选定` 汇总）,
     * [passes] = 走过的趟数（≤ [QSCALE_PASS_LIMIT_TOTAL]）,
     * [bytes] = 选定档落盘的字节数（失败时是实测最小体积）。
     */
    internal class QscaleSearchResult(
        val qscale: Int,
        val passes: Int,
        val bytes: Long,
        val diagnostics: List<String>
    )

    /**
     * 一趟速率搜索的**诊断行**（格式的唯一实现处, 生产日志与 [QscaleSearchResult.diagnostics]
     * 都由它产出）。单测按同一份格式解析文本断言（改字段时测试里的正则要一起改）。
     *
     * ```
     * CUQ q=%d bytes=%d fit=%b pass=%d/16
     * ```
     *
     * `pass=` 是**第几趟**（分母恒为 [QSCALE_PASS_LIMIT_TOTAL]）,
     * `q=` 是这一趟实际用的 `qscale`, `bytes=` 是这一趟实测的编码字节数
     * （`fit=false` 时是中断处的字节数, 中断在首帧时是 0）。
     */
    internal fun qscaleDiagLine(qscale: Int, bytes: Long, fits: Boolean, passNo: Int): String =
        "CUQ q=$qscale bytes=$bytes fit=$fits pass=$passNo/$QSCALE_PASS_LIMIT_TOTAL"

    /**
     * 搜索结束的**汇总行**: `CUQ 选定 q=%d 趟数=%d bytes=%d cap=%d 填充=%.1f%% floor=%b`。
     *
     * `cap` / `填充` / `floor` 是 V4.9.4 加的**可观测出口**（单测与 logcat 都看得到）:
     *  · `填充` = 落盘字节数 / `cap`（记录区口径）——"预算用掉了多少"直接可见;
     *  · `floor=true` ⇒ 选定档已经是最细的 [CuV3Quant.QSCALE_MIN]（== 1）
     *    ⇒ **再往下没有更细的档了**, 此时填充率仍低的话, 缺的不是"更细的量化",
     *    而是这份素材在该表示法下的**信息量下界**（要花掉预算只能换表示法, 属下一代的活）。
     *    没有这个标记时, 看到"填充率低"要按"搜索没找细"去查 —— 两者的处置完全不同。
     *
     * @param bytes 末次重跑落盘的字节数
     * @param cap 本次搜索的容量预算（记录区口径）
     */
    internal fun qscaleFinalLine(qscale: Int, passes: Int, bytes: Long, cap: Long = 0L): String {
        val fill = if (cap > 0L) "%.1f".format(bytes.toDouble() * 100.0 / cap.toDouble()) else "n/a"
        return "CUQ 选定 q=$qscale 趟数=$passes bytes=$bytes cap=$cap 填充=$fill% " +
                "floor=${qscale <= CuV3Quant.QSCALE_MIN}"
    }

    /**
     * 一趟试算的实测结果。
     *
     * @param bytes 该趟实测的编码字节数（`fits=false` 时是中断处的字节数, 中断在首帧时为 0）
     * @param fits **编码器本体**给出的"全部槽位都在预算内编完"判定（[CompressedAttempt.fits]）。
     *   ⚠ 这是**唯一**的"装得下"判据 —— 搜索不得改用它算 `bytes <= cap`:
     *   `budgetBytes < [BLEConstants.CU_COMPRESSED_MIN_PAYLOAD]` 与 `payload == null`
     *   两条失败路径都会给出 `bytes` 很小（首帧就失败时是 **0**）却**不装得下**的实测值,
     *   用 `bytes <= cap` 反推就会把它们当成"装得下", 于是搜索往细档跑偏、
     *   明明 q=255 装得下却报"超出容量"。
     *
     * `internal` 而非 `private`: 速率搜索回路（[runCompressedSearchPass]）的**测试接缝**,
     * JVM 单测用自己的 `FrameSource` 与落盘回调喂进同一条回路（见 `CuCompressedGenerationTest`）。
     */
    internal class ProbeRun(val bytes: Long, val fits: Boolean)

    /**
     * **速率搜索本体**（规范 §5.2）—— 与 Android 完全无关, 因此可以在 JVM 单测里直接跑
     * （见 `CuCompressedGenerationTest`）; 取帧/落盘全部由 [probe] / [emit] 两个回调注入。
     *
     * ## 五步（V4.9.4 起: 夹逼出**最细的可行档**）
     * ① **参考趟**: 在 [qRef] 跑一趟拿到 `bytesRef`（生产上传 [QSCALE_SEARCH_START] = 最细档 1;
     *    单测可传别的档来构造特定算路）;
     * ② **预测起点**: 由 `bytes(q) ≈ bytesRef·(qRef/q)^α`（α = [QSCALE_ALPHA]）反解出
     *    `q0 = qRef·(bytesRef/target)^(1/α)`, 钳到 `[1,255]` 取整（见 [predictQscale]）——
     *    它只是**首选探测点**（省趟数用）, 不是判据;
     * ③ **夹逼**: 维护"已知装不下的最大档 [loFail]"与"已知装得下的最小档 [hiFit]"两个**实测**边界,
     *    每趟把括号收紧一格（无可行档 ⇒ ×2 往粗抬, 无失败档 ⇒ ÷2 往细压, 两侧都有 ⇒ 括号内二分）,
     *    直到括号相邻（`hiFit == loFail + 1`）或趟号用尽。判据只用"这一档**实测**装不装得下"
     *    （[ProbeRun.fits]）, 不从邻档外推 ⇒ 顺带就是非单调性（掩码/截断抖动）的修补。
     *    ⚠ **目标是最细可行档（画质优先）**, 不是"随便一个装得下的档": 少往下探一格,
     *    文件就白白小一截、细节被多量化一层（V4.9.3 及更早的实现就栽在这里, 见 [searchQscale] ③）;
     * ③b **失败前提**（不变式）: 报"素材超容量"之前**必须实测过 [CuV3Quant.QSCALE_MAX] 且它装不下**;
     * ④ **末次重跑**: 选定档跑一趟**带落盘回调**的完整生成（既有不变式: 磁盘上的文件
     *    只来自这次重跑; 帧型恒定 ⇒ 落盘趟与试算趟同输入同参数 ⇒ 逐字节一致）;
     * ⑤ **兜底**: 末次重跑仍失败 ⇒ 从选定档 **向上线性**找第一个成功档（至多
     *    [QSCALE_FALLBACK_STEPS] 步, 且受趟数余量约束）, 全失败才返回 `qscale = -1`
     *    （调用方抛 [CuEncoder.BudgetExceededException], 走既有的预算超限文案）。
     *
     * ## 趟数上界（≤ [QSCALE_PASS_LIMIT_TOTAL] = 16）
     * [nextPass] 是**唯一**的趟号来源; 夹逼循环、失败前提保险、末次兜底三处**各自**检查
     * "号取完了没有", 且夹逼自己留出 [QSCALE_FALLBACK_STEPS] 个号给兜底, 因此:
     * ```
     * ─────────────────────────────────────────────────────────────────────
     * 趟 1        参考趟（调用方传 [QSCALE_SEARCH_START] = 1）
     * 趟 2        （可选）预测档 q0 —— 预测退化时跳过
     * 趟 3..12    夹逼（收紧 loFail/hiFit 括号; 三种走向各自 ≤9 步）
     * 趟 13       失败前提保险: 必须实测过 255（正常算路走不到）
     * （末次重跑: 选定档已量过, 不额外占号）
     * 趟 14..16   末次重跑失败后的向上兜底（≤3 步）
     * ```
     * 正常路径: 参考趟（最细档）装得下 ⇒ **只走 1 趟**; 装不下 ⇒ 从
     * [QSCALE_WALK_START] 起 ×2 上抬再二分, 通常 5～9 趟。
     *
     * ## 确定性
     * 同一 `(qRef, cap, 内容)` ⇒ 同一 `q0` ⇒ 同一探测顺序 ⇒ 同一选定档。
     * 全程无随机、无时间、**无跨调用状态**: 帧型恒定（[COMPRESSED_GOP]）⇒ 每趟的编码配置只差
     * 一个 `qscale`, 搜索跑几趟都不会改变任何一趟的编码配置 ⇒ **相同输入两次生成逐字节相同**
     * （回归用例 `CuCompressedGenerationTest.压缩_同一输入连续两次必须逐字节一致`）。
     *
     * @param qRef 参考趟的档位（调用方保证在 `1..255`, 这里再钳一次）
     * @param cap 该档位留给 payload 的字节预算; 与 [probe]/[emit] 里逐帧摊预算用的是**同一个** cap
     * @param nextPass 领一个趟号（1 起递增; 各阶段自己判上界）
     * @param probe 试算一趟: 完整编码**全部**槽位但**不落盘**, 返回 [ProbeRun]
     * @param emit 用选定档**完整重跑并落盘**
     * @return `qscale = -1` ⇒ 实测过 `qscale = 255` 且它装不下
     */
    private fun searchQscale(
        qRef: Int,
        cap: Long,
        nextPass: () -> Int,
        probe: (Int) -> ProbeRun,
        emit: (Int, ((ByteArray, Long, Int, Boolean, Int, Long) -> Unit)?) -> CompressedAttempt
    ): QscaleSearchResult {
        val ref = qRef.coerceIn(CuV3Quant.QSCALE_MIN, CuV3Quant.QSCALE_MAX)
        val diagnostics = ArrayList<String>(QSCALE_PASS_LIMIT_TOTAL + 1)
        val memo = ProbeMemo()
        // 目标容量: 留 [QSCALE_TARGET_MARGIN_DIVISOR] 分之一的余量, 免得预测起点正好压在
        // "边界附近 fits 会抖"的那条线上 —— 抖动的另一侧交给夹逼去实测
        val target = qscaleTargetBytes(cap)

        /**
         * 试算一趟（不落盘）并记一行诊断; 同一档只试一次（命中台账直接复用）。
         *
         * 「装得下」一律取 [ProbeRun.fits]（= 编码器 **[CompressedAttempt.fits]** 的实测判定）,
         * **不用** `bytes <= cap` 反推: 首帧就失败的那类试算中断字节数是 0, 反推会得到
         * "0 ≤ cap ⇒ 装得下"的错误结论（见 [ProbeRun.fits]）。
         */
        fun probeAt(qstep: Int, passNo: Int): ProbeRun {
            val run: ProbeRun
            val known = memo.fits(qstep)
            if (known != null) {
                run = ProbeRun(memo.bytes(qstep) ?: 0L, known)
            } else {
                val attempt = probe(qstep)
                run = ProbeRun(attempt.bytes, attempt.fits)
                memo.record(qstep, run.bytes, run.fits)
            }
            diagnostics.add(qscaleDiagLine(qstep, run.bytes, run.fits, passNo))
            return run
        }

        var smallest = Long.MAX_VALUE
        /** 记下这一趟的实测体积（失败文案里报"实测最小"用） */
        fun noteSmallest(run: ProbeRun) {
            if (run.bytes < smallest) smallest = run.bytes
        }

        // ── ① 参考趟: 拿 bytesRef ──
        val refRun = probeAt(ref, nextPass())
        noteSmallest(refRun)

        // ── ② 预测起点: 反解出"bytes(q) ≈ target"的 q ──
        //    它只当**首选探测点**, 不再是"窗口中心": 预测偏粗/偏细都只是多跑一两趟,
        //    真正的判据是下面**实测**夹出来的"最细的可行档"（画质优先, 见 §5.2）。
        val q0 = predictQscale(ref, refRun.bytes, target)

        // ── ③ 夹逼: 只信实测, 目标 = **最细的可行档**（= 画质优先, 不是"随便一个装得下的档"）──
        //    不变量: [loFail] = 已知"装不下"的**最大**档（0 = 还没有）,
        //            [hiFit]  = 已知"装得下"的**最小**档（0 = 还没有）。
        //    每趟只做一件事: 把括号收紧一格 ——
        //      · 还没有可行档 ⇒ 往**粗**抬（×2, 末步恒为 255）;
        //      · 还没有失败档 ⇒ 往**细**压（÷2, 下限 1）;
        //      · 两侧都有     ⇒ 在括号内取中点。
        //    结束条件: 括号相邻（`hiFit == loFail + 1` ⇒ [hiFit] 就是最细可行档）或趟号用尽。
        //
        //    ⚠ 这一段是 V4.9.4 的**修复本体**: 旧实现把预测值 q0 当窗口中心, 只在
        //      `[q0/2, q0·2]` 里二分、且循环在区间还剩 ≤3 个候选时就退出 ⇒
        //      ① q ∈ {1,2,3} **永远不可达**（窗口下界 ≥ q0/2 ≥ 1 且覆盖阶段只会往上抬）;
        //      ② 预测偏粗时, 比 q0/2 更细的可行档根本没机会被测到。
        //      两者的后果都是"明明还有预算, 却选了更粗的档" —— 线上表现就是
        //      "15MB 素材只压出 3.9MB, 7MB 预算用不掉"（细节被白白量化掉）。
        var loFail = 0
        var hiFit = 0

        fun consider(qstep: Int, run: ProbeRun) {
            if (run.fits) {
                if (hiFit == 0 || qstep < hiFit) hiFit = qstep
            } else if (qstep > loFail) {
                loFail = qstep
            }
        }

        consider(ref, refRun)
        var passNo = 0

        // ③a 预测档作为首个候选（与参考档重合就跳过 —— 那一档已经量过, 不占趟号）
        if (q0 != ref) {
            val n = nextPass()
            if (n <= QSCALE_PASS_LIMIT_TOTAL) {
                passNo = n
                val run = probeAt(q0, passNo)
                noteSmallest(run)
                consider(q0, run)
            }
        }

        // ③b 夹逼循环（给末次重跑的向上兜底留 [QSCALE_FALLBACK_STEPS] 个号）
        while (true) {
            if (hiFit > 0 && hiFit - loFail <= 1) break                    // 括号相邻 ⇒ hiFit 已是最细可行档
            if (hiFit == 0 && loFail >= CuV3Quant.QSCALE_MAX) break        // 255 实测装不下 ⇒ 真的装不下
            val q = when {
                // 还没有可行档 ⇒ 往粗抬。锚点在最细档（1）而首帧就装不下时, 从 1 一路 ×2 到 8 的
                // 三趟全都会在第 0 帧中断、提供不了任何信息 ⇒ 直接取 [QSCALE_WALK_START] 起跳
                // （确定性启发式: 只影响跑几趟, 不影响结果）
                hiFit == 0 -> minOf(
                    CuV3Quant.QSCALE_MAX,
                    maxOf(CuV3Quant.QSCALE_MIN, maxOf(loFail * 2, if (loFail < QSCALE_WALK_START) QSCALE_WALK_START else 0))
                )
                loFail == 0 -> maxOf(CuV3Quant.QSCALE_MIN, hiFit / 2)
                else -> (loFail + hiFit) / 2
            }
            if (memo.fits(q) != null) break                                // 防御: 候选已量过 ⇒ 括号不会再收紧
            val n = nextPass()
            if (n > QSCALE_PASS_LIMIT_TOTAL - QSCALE_FALLBACK_STEPS) break
            passNo = n
            val run = probeAt(q, passNo)
            noteSmallest(run)
            consider(q, run)
        }

        // 不变式保险: "报超容量"的前提是**实测过 255 且它装不下**（V4.9.3 的覆盖不变式）——
        // 夹逼若因趟号用尽停在半路, 这里补上最后一趟（正常算路下走不到这里: 从 ≤128 ×2 一步即 255）
        if (hiFit == 0 && memo.fits(CuV3Quant.QSCALE_MAX) == null) {
            val n = nextPass()
            if (n <= QSCALE_PASS_LIMIT_TOTAL) {
                passNo = n
                val run = probeAt(CuV3Quant.QSCALE_MAX, passNo)
                noteSmallest(run)
                consider(CuV3Quant.QSCALE_MAX, run)
            }
        }

        // ── ④ 末次重跑: 选定档**真跑一遍**落盘（既有不变式）。
        //    [hiFit] > 0 ⇒ 它一定在台账里量过（每一次 consider 都对应一次真实试算）。
        //    [hiFit] == 0 ⇒ 连 255 都装不下 ⇒ 直接判失败（不进末次重跑, 不产出半个文件）。
        if (hiFit == 0) {
            logW(
                "CUQ 速率搜索失败（连 q=${CuV3Quant.QSCALE_MAX} 都装不下）: qRef=$ref q0=$q0 " +
                        "实测最小=$smallest cap=$cap"
            )
            val needBytes = if (smallest == Long.MAX_VALUE) cap else smallest
            return QscaleSearchResult(-1, diagnostics.size, needBytes, diagnostics)
        }
        val chosen = hiFit
        var written = emit(chosen, null)
        var finalQ = chosen
        if (!written.fits) {
            // 这一档的趟号来自 ①/预测/夹逼: 补一行诊断, 让"它试算过、且失败了"留痕
            diagnostics.add(qscaleDiagLine(chosen, written.bytes, written.fits, passNo))
        }
        var up = 1

        // ── ⑤ 兜底: 末次重跑仍失败 ⇒ 从选定档起**向上线性**找第一个成功档
        //    （至多 [QSCALE_FALLBACK_STEPS] 步, 且每步都要还有趟号可用）──
        while (!written.fits && up <= QSCALE_FALLBACK_STEPS && chosen + up <= CuV3Quant.QSCALE_MAX) {
            val q = chosen + up
            passNo = nextPass()
            if (passNo > QSCALE_PASS_LIMIT_TOTAL) break
            val run = probeAt(q, passNo)
            noteSmallest(run)
            written = emit(q, null)
            diagnostics.add(qscaleDiagLine(q, written.bytes, written.fits, passNo))
            if (written.fits) finalQ = q
            up++
        }
        val passes = diagnostics.size
        // `smallest` 只统计**试算趟**的实测体积; 一帧都没编出去时它仍是 MAX_VALUE ⇒ 用 cap 代替,
        // 免得报错文案里出现一个荒谬的"需要 9.2e18 字节"
        val needBytes = if (smallest == Long.MAX_VALUE) cap else smallest
        if (!written.fits) {
            // 连兜底都没过: qscale = -1 ⇒ 调用方抛 [CuEncoder.BudgetExceededException]
            // （走既有的预算超限文案）。走到这里 ⇒ `qscale = 255` **一定已经实测过**（覆盖不变式）,
            // 所以"报超容量"是真结论, 不是括号太窄导致的假失败
            logW(
                "CUQ 速率搜索失败（q=$chosen 与覆盖最高档均装不下）: qRef=$ref q0=$q0 " +
                        "括号=[$loFail,$hiFit] 实测最小=$needBytes cap=$cap"
            )
            return QscaleSearchResult(-1, passes, needBytes, diagnostics)
        }
        diagnostics.add(qscaleFinalLine(finalQ, passes, written.bytes, cap))
        return QscaleSearchResult(finalQ, passes, written.bytes, diagnostics)
    }

    /**
     * 一趟试算的**台账**: 档位 → 该档实测的字节数与**装得下判定**。
     *
     * 两件事都要它:
     *  · 同一档在一次搜索里**只试算一次**（参考档 / 预测档 / 夹逼端点撞档时直接查台账）,
     *    省下的趟数正好留给夹逼与兜底;
     *  · `fits` 一并记账 ⇒ 命中台账的那一趟与真实试算**完全等价**（不靠 `bytes <= cap` 反推）。
     */
    private class ProbeMemo {
        private val bytesByQ = HashMap<Int, Long>()
        private val fitsByQ = HashMap<Int, Boolean>()

        fun record(qstep: Int, bytes: Long, fits: Boolean) {
            bytesByQ[qstep] = bytes
            fitsByQ[qstep] = fits
        }

        fun bytes(qstep: Int): Long? = bytesByQ[qstep]

        fun fits(qstep: Int): Boolean? = fitsByQ[qstep]
    }

    /**
     * 试算的**目标容量** = `cap - cap / [QSCALE_TARGET_MARGIN_DIVISOR]`（`cap` 的 99%）;
     * 退化输入（`cap ≤ 0` / 除数非正 / 商为 0）时退回 `cap` 本身。
     *
     * 为什么不直接拿 `cap` 当目标: `bytes(q)` 在 `cap` 附近会抖（掩码与逐块行截断的整数效应）,
     * 预测起点若正压在这条线上, "这一档到底装不装得下"就靠运气 —— 而二分的价值恰恰在于
     * 用**实测**把这条线夹出来。留 1% 余量让起点落在"肯定装得下"的一侧, 于是二分从
     * "往细试"开始, 找的是**能装下的最细档**（画质优先）。
     */
    internal fun qscaleTargetBytes(cap: Long): Long {
        if (cap <= 0L || QSCALE_TARGET_MARGIN_DIVISOR <= 0) return cap
        val margin = cap / QSCALE_TARGET_MARGIN_DIVISOR
        return if (margin <= 0L) cap else cap - margin
    }

    /**
     * 预测起点（规范 §5.2 的 `q0`）: `q0 = qRef · (bytesRef / target)^(1/α)`, 钳到
     * `[1,255]` 并取整。
     *
     * 推导: 由 `bytes(q) ≈ bytesRef·(qRef/q)^α` 令 `bytes = target` 即得。
     * `bytesRef ≤ 0`（参考趟一帧都没编出去）时**不做外推**、直接沿用 [qRef] —— 除以 0 会得到
     * `NaN/∞`, 那种情况下"参考档"本身就是最好的起点; `target ≤ 0` 同理（容量公式不会给出
     * 非正的 cap, 这里只是不让退化的夹具把搜索带进 `NaN`）。
     *
     * 纯算术（只有一次 `Math.pow`）、无状态 ⇒ 同一入参恒得同一 `q0`, 这是"相同输入两次生成
     * 逐字节相同"的第一环。
     *
     * @param alpha 幂律指数（默认 = 规范的经验值 [QSCALE_ALPHA]）; 显式传参只为让单测能把 α 钉死
     */
    internal fun predictQscale(
        qRef: Int,
        bytesRef: Long,
        target: Long,
        alpha: Double = QSCALE_ALPHA
    ): Int {
        val ref = qRef.coerceIn(CuV3Quant.QSCALE_MIN, CuV3Quant.QSCALE_MAX)
        if (bytesRef <= 0L || target <= 0L || alpha <= 0.0) return ref
        val ratio = bytesRef.toDouble() / target.toDouble()
        val q = ref * Math.pow(ratio, 1.0 / alpha)
        if (q.isNaN()) return ref
        return Math.round(q).coerceIn(
            CuV3Quant.QSCALE_MIN.toLong(), CuV3Quant.QSCALE_MAX.toLong()
        ).toInt()
    }

    /**
     * **每帧字节预算策略**（V4.9.12 新增 `NATURAL`）。
     *
     * 背景：编码器给出的单帧 payload **与预算无关**（预算只决定"接不接受这一帧"，
     * 见 `CuBlockCodec.encodeFrame` 的 `payloadBytes > budgetBytes ⇒ failFrame`）。
     * 于是：
     *  · [EQUAL_SHARE]（现行、默认）：每帧预算 = `(cap − used) / 剩余帧数`。
     *    它把总量摊平、天然保证总量不超，但**在"极限满帧 + 单帧偏重"时会误判**：
     *    某些帧的自然体积就是大于平均值（I 帧最典型），于是没有任何 `qscale` 能让它过关
     *    ⇒ 明明整份文件装得下，却报"最粗档也装不下"（用户报障的缺陷）。
     *  · [NATURAL]：不限每帧预算，只受总量 `cap` 与逐块行运算量约束。
     *    `Σ(10 + payload_i) ≤ cap` 才是"装得下"的**真判据**；这条策略用来量这个真判据
     *    （超了会当场中断，因此"量一把"通常很便宜），也是**救援趟**落盘时用的策略。
     */
    internal enum class BudgetPolicy {
        EQUAL_SHARE,
        NATURAL
    }

    /**
     * 按 [qscale] 串行取帧并编码**全部**槽位。
     *
     * 每帧字节预算 = `剩余预算 / 剩余帧数`（把 [cap] 摊平到每一帧, 整除）,
     * 逐块行预算恒为 [ROW_OPS_BUDGET]。
     *
     * @param gop **GOP 长度**（帧）: 首帧恒为 I 帧, 之后每 [gop] 帧一个（[gopIFlags]）。
     *   生产恒传 [COMPRESSED_GOP]
     * @param onPayload `null` ⇒ 只试算（不落盘）; 非 null ⇒ 把
     *   `(payload, delay, 帧号, isI, 置位块数, 最坏块行操作数)` 交给它落盘/记诊断
     * @param onFrame 每编完一帧回调一次（帧号从 0 起）—— 只给**进度**用（见 [Progress]）;
     *   与 [onPayload] 分开是因为试算趟没有 payload 回调, 但同样要报进度
     * @param policy 每帧预算策略, 见 [BudgetPolicy]（默认 = 生产现行的等份额）
     * @return [CompressedAttempt]; `fits = false` 时 [CompressedAttempt.bytes] 是中断处的字节数
     *
     * ## 零掩码 P 帧合并的**记账口径**（B2g，与落盘逐字节同判据）
     * 判据只有一处: [CuEncoder.isZeroMaskPFrame]（外加与落盘相同的"逐字节相同"合并与
     * [CuEncoder.MAX_MERGED_RECORD_DELAY_MS] 上限）。命中且上一条记录还能再容纳时:
     *  · **不累加** `10 + payload.size`（它不占记录区）;
     *  · 上一条记录的时长 += 本帧 `delay`（累计值用于时长上限判定）。
     * 于是"试算/采样/落盘"三处的字节数**同源**——探针乐观或悲观都会让上限算错。
     *
     * ⚠ 这里必须**同时**复现"逐字节相同 payload 合并": 静态素材的 I 帧也逐字节相同,
     * 那一条同样不占新记录。少复现一条就会让试算把字节数算**少**（= 可能产出超 cap 的文件）。
     * 复现方式是持有"开启当前记录的那个 payload"的引用（编码器每帧新建数组, 不会被改写）,
     * 与 `CuEncoder.Writer.prevCompressed` 的语义逐字一致。
     *
     * `internal` 而非 `private`: 速率搜索回路（[runCompressedSearchPass]）的**测试接缝**
     * （见 `CuCompressedGenerationTest`）。
     */
    internal fun encodeCompressedFrames(
        cursor: FrameCursor,
        stays: LongArray,
        gop: Int,
        cap: Long,
        qscale: Int,
        onPayload: ((ByteArray, Long, Int, Boolean, Int, Long) -> Unit)?,
        onFrame: ((Int) -> Unit)? = null,
        policy: BudgetPolicy = BudgetPolicy.EQUAL_SHARE,
        /** 取消判据（V4.9.13）: 每帧检查一次 */
        guard: RunGuard? = null
    ): CompressedAttempt {
        val encoder = CuBlockEncoder()
        val isIFrame = gopIFlags(gop, stays.size)
        var used = 0L
        /** 上一条记录已累计的时长（含后续并入的零掩码 P 帧 / 相同 payload）; 0 = 还没有记录 */
        var lastRecordDelayMs = 0L
        /** 开启当前记录的那个 payload（与 `Writer.prevCompressed` 同语义; 块编码每帧新建数组） */
        var lastRecordPayload: ByteArray? = null
        for (i in stays.indices) {
            requireActive(guard)
            GenerationPulse.tick()
            val budget = when (policy) {
                BudgetPolicy.EQUAL_SHARE -> (cap - used) / (stays.size - i)
                BudgetPolicy.NATURAL -> Long.MAX_VALUE
            }
            if (policy == BudgetPolicy.EQUAL_SHARE && budget < BLEConstants.CU_COMPRESSED_MIN_PAYLOAD) {
                return CompressedAttempt(false, used)
            }

            val isI = isIFrame[i]
            val planes = cursor.read(i)
            val payload = encoder.encodeFrame(
                planes.y, planes.cb, planes.cr,
                isI = isI,
                qscaleBase = qscale,
                // NATURAL 只表示"不设每帧上限": 接口仍是 Int, 传 Int.MAX_VALUE
                // （`Long.MAX_VALUE.toInt()` = -1 会被编码器当成"预算不足"直接拒帧）
                budgetBytes = if (policy == BudgetPolicy.NATURAL) Int.MAX_VALUE else budget.toInt(),
                rowOpsBudget = ROW_OPS_BUDGET
            )
            if (payload == null) return CompressedAttempt(false, used)

            val coded = encoder.lastCodedBlocks
            val rowOps = encoder.lastWorstRowOps

            // 槽位恒 ≥ 全局下限 50ms（显示上限）⇒ 这里的钳位只是不依赖调用方自觉
            val slotDelay = stays[i]
            val delay = if (slotDelay < BLEConstants.CU_COMPRESSED_MIN_DELAY_MS) {
                BLEConstants.CU_COMPRESSED_MIN_DELAY_MS
            } else {
                slotDelay
            }
            // ★ 与 Writer.addCompressedFrame 的两条合并规则逐字一致（判据/上限都是同一处）
            val zeroMaskP = !isI && CuEncoder.isZeroMaskPFrame(payload)
            val identical = lastRecordPayload != null &&
                    lastRecordPayload!!.size == payload.size && lastRecordPayload!!.contentEquals(payload)
            val merged = (zeroMaskP || identical) && lastRecordDelayMs > 0L &&
                    lastRecordDelayMs + delay <= CuEncoder.MAX_MERGED_RECORD_DELAY_MS
            onPayload?.invoke(payload, delay, i, isI, coded, rowOps)
            onFrame?.invoke(i)
            if (merged) {
                lastRecordDelayMs += delay
            } else {
                used += CuEncoder.RECORD_HEADER_SIZE + payload.size
                lastRecordDelayMs = delay
                lastRecordPayload = payload
            }
            if (used > cap) return CompressedAttempt(false, used)
        }
        return CompressedAttempt(true, used)
    }

    /**
     * 预算超限的**用户可见文案**（两条通路的唯一实现处）。
     *
     * 两种成因必须分开说, 否则文案会自相矛盾地把用户带偏:
     *  · **压缩搜索穷尽**（[CuEncoder.BudgetExceededException.usedBytes] = 0 且
     *    `recordCount` = 0）: 一条记录都没写出去, 不是"写满了", 而是**连最粗档
     *    `qscale = [CuV3Quant.QSCALE_MAX]` 都装不下**（覆盖不变式保证它真被实测过）。
     *    此时不许把 `cap` 说成"已用" —— 那会显示成"6.93MB/7MB, 已写入 0 条记录"这种
     *    自相矛盾的数字（V4.9.3 修复前用户看到的就是这句）。
     *    V4.9.12 起还会给出**实测的自然总量**与**每帧摊到的预算**: 极限满帧（8M 档 1200 帧
     *    ⇒ 每帧约 6KB）时报"最粗档也装不下"是没用的, 用户需要知道"是帧数太多"还是"内容太难"。
     *  · **写入途中超预算**（原样通路的第一条就装不下 / 逐帧摊预算用尽）: 沿用既有文案,
     *    它报的 `usedBytes` 是**真的已写入字节数**（原样通路至少含 16B 头部 ⇒ 恒 > 0）。
     *
     * `internal` 而非 `private`: JVM 单测直接断言这两条文案（`CuCompressedGenerationTest`）。
     */
    internal fun budgetMessage(
        tier: GenTier,
        e: CuEncoder.BudgetExceededException,
        /** 当前模式的单帧字节数 (565=115200 / 4:2:0=86401), 决定"上限约多少条" */
        frameBytes: Long = BLEConstants.CU_FRAME_BYTES.toLong(),
        /**
         * 本次要写的帧数（0 = 不知道）。只用于把"帧数太多 ⇒ 每帧预算太小"这件事说清楚：
         * 极限满帧（如 8M 档 1200 帧）时每帧只有 6KB 左右，压缩档也可能装不下，
         * 而"最粗档也装不下"这句话本身没有可操作性（用户报障 V4.9.11）。
         */
        frameCount: Int = 0
    ): String {
        val capMb = e.budgetBytes / (1024.0 * 1024.0)
        if (e.recordCount == 0 && e.usedBytes <= 0L) {
            // `needBytes` 是**实测的自然总量**（q=255 且不限每帧预算时的真实体积）
            val measured = if (e.needBytes > 0L) {
                "，最粗档实测需要 %.2fMB".format(e.needBytes / (1024.0 * 1024.0))
            } else {
                ""
            }
            val perFrame = if (frameCount > 0) {
                "；%d 帧时每帧只剩约 %sKB".format(frameCount, TextTimeline.perFrameKbText((e.budgetBytes / frameCount).toInt()))
            } else {
                ""
            }
            return "素材超出 ${tier.label} 档容量：连最粗档 qscale=${CuV3Quant.QSCALE_MAX} 都装不下" +
                    "（可用 %.2fMB%s%s）。".format(capMb, measured, perFrame) +
                    "请提高播放倍速、裁短一段，或切换到 32M 档。"
        }
        val usedMb = e.usedBytes / (1024.0 * 1024.0)
        return "超出 ${tier.label} 档容量 (%.2fMB/%.0fMB, 已写入 %d 条记录, 上限约 %d 条)。"
            .format(usedMb, capMb, e.recordCount, tier.maxRecordsOf(frameBytes)) +
                "请减少帧数、提高播放倍速(减少重复帧)，或切换到 32M 档。"
    }

    /**
     * 组装成功结果。
     *
     * @param shownFrames **实际显示**的帧数（= 写出的槽位数）
     * @param sourceFrames **源**帧数; 不传 ⇒ 无丢帧（等于 [shownFrames]）
     * @param mode 本次实际用的表示法档位（[CuRepresentation.MODE_*]）——
     *   阶梯通路传实测选定的那一档, 定档通路（图片 / 文字）传它写死的档
     */
    private fun result(
        writer: CuEncoder.Writer,
        file: File,
        shownFrames: Int,
        sourceFrames: Int = shownFrames,
        droppedFrames: Int = 0,
        ceilingDelayMs: Long = BLEConstants.DISPLAY_CEILING_DELAY_MS,
        codec: Int = 0,
        frameDiagnostics: List<String> = emptyList(),
        mode: Int? = null
    ): CuGenerationResult = CuGenerationResult(
        success = true,
        file = file,
        recordCount = writer.recordCount,
        fileSize = file.length(),
        durationMs = writer.totalDurationMs,
        error = null,
        sourceFrames = sourceFrames,
        shownFrames = shownFrames,
        droppedFrames = droppedFrames,
        mergedCount = writer.mergedCount,
        ceilingDelayMs = ceilingDelayMs,
        codec = codec,
        mode = mode,
        frameDiagnostics = frameDiagnostics
    )

    /** 组装失败结果 */
    private fun fail(message: String) = CuGenerationResult(success = false, error = message)

    /** 中止: 关闭写入器(若已创建)并删除半成品文件 */
    private fun abort(writer: CuEncoder.Writer?, file: File, message: String): CuGenerationResult {
        writer?.close()
        file.delete()
        return CuGenerationResult(success = false, error = message)
    }

    /**
     * 渲染 GIF 在 [timeMs] 时刻的画面到 240×240 黑底位图。
     *
     * 与图片走完全相同的裁切规则: 取短边中心正方区域, 再缩放填满整帧。
     * 原来直接 `movie.draw(canvas, 0f, 0f)` 按原始尺寸画在左上角 ——
     * 大图右下被截、小图四周留黑边, 与图片项的"中心裁切缩放"不一致。
     */
    /**
     * 把 GIF 的某一**源帧时刻**画成 240×240（黑底、取短边居中）。
     *
     * 几何来自 [FrameGeometry.centerCropRect]（与 `ImageProcessor.centerCropScale` **同一条规则**）。
     * 这里保留 Canvas 而不是"先取整幅位图再裁"有两个原因，都不是随手写的：
     *  ① `Movie` **只能**画到 Canvas 上（没有"取出这一帧位图"的 API）；
     *  ② 现在这条路径是**缩放绘制**（画布上一次性缩小），改成"1:1 画大图再裁缩"会改变重采样
     *     ⇒ **生成的 .cu 字节会变**，而这不是本功能要动的东西。
     * 连续坐标（Canvas）与整数像素（Bitmap 裁切）的差别最多半像素，属两条执行路径的固有差异。
     */
    private fun renderMovieFrame(movie: Movie, timeMs: Long): Bitmap {
        val bitmap = Bitmap.createBitmap(
            BLEConstants.CU_FRAME_WIDTH, BLEConstants.CU_FRAME_HEIGHT, Bitmap.Config.ARGB_8888
        )
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.BLACK)
        movie.setTime((timeMs % maxOf(1L, movie.duration().toLong())).toInt())

        val w = movie.width().toFloat()
        val h = movie.height().toFloat()
        if (w <= 0f || h <= 0f) return bitmap

        val rect = FrameGeometry.centerCropRect(movie.width(), movie.height())   // [x, y, side]
        val side = rect[2].toFloat()
        if (side <= 0f) return bitmap
        canvas.save()
        canvas.scale(BLEConstants.CU_FRAME_WIDTH / side, BLEConstants.CU_FRAME_HEIGHT / side)
        // 居中：Canvas 是连续坐标，这里保留 `(w − side) / 2` 的浮点除法（与位图路径最多差半像素）
        canvas.translate(-(w - side) / 2f, -(h - side) / 2f)
        movie.draw(canvas, 0f, 0f)
        canvas.restore()
        return bitmap
    }

    /**
     * 读入源图 → 按需下采样 → 拉伸到 240×240 ARGB_8888。
     * 读流统一用 `use{}` 关闭, 解码失败返回 null。
     *
     * 陷阱: 边界探测那一步**不能**写成
     * `openInputStream(x)?.use { decodeStream(it, null, opts) } ?: return null` ——
     * `inJustDecodeBounds = true` 时 decodeStream 必然返回 null, `?:` 每次成立,
     * 于是**每一张图都会被判为加载失败**, 生成 .cu 直接报"无法加载图片"。
     */
    private fun loadAndResizeBitmap(context: Context, uri: Uri): Bitmap? {
        return try {
            val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            val probe = context.contentResolver.openInputStream(uri) ?: return null
            probe.use { BitmapFactory.decodeStream(it, null, options) }
            if (options.outWidth <= 0 || options.outHeight <= 0) return null

            val sampleSize = calculateInSampleSize(
                options.outWidth, options.outHeight,
                BLEConstants.CU_FRAME_WIDTH, BLEConstants.CU_FRAME_HEIGHT
            )

            val decodeOptions = BitmapFactory.Options().apply { inSampleSize = sampleSize }
            val stream = context.contentResolver.openInputStream(uri) ?: return null
            val bitmap = stream.use { BitmapFactory.decodeStream(it, null, decodeOptions) } ?: return null

            val scaled = Bitmap.createScaledBitmap(
                bitmap, BLEConstants.CU_FRAME_WIDTH, BLEConstants.CU_FRAME_HEIGHT, true
            )
            if (scaled != bitmap) bitmap.recycle()
            scaled
        } catch (e: Exception) {
            logE("加载图片失败", e)
            null
        }
    }

    /** 一次 4:2:0 转换的三个平面 (缓冲在 [planesY] 等里复用, 不每帧新建 86KB 数组) */
    internal class Ycbcr420Planes(val y: ByteArray, val cb: ByteArray, val cr: ByteArray)

    /**
     * 逐帧取"源"的通道（4:2:0 三平面 / RGB565 大端整帧）。
     *
     * 抽出来是为了让**两个通路各自的取帧方式**（GIF 逐帧渲染 / 图片逐张解码）与
     * "编码 + 落盘"解耦; 实现方保证 [planeAt] 读第 i 帧时把三平面填进返回的对象。
     */
    internal interface FrameSource {
        /** 第 [i] 帧的 4:2:0 三平面（`kind=3` 与 `kind=4` 用） */
        fun planeAt(i: Int): Ycbcr420Planes

        /** 第 [i] 帧的 RGB565 大端整帧（`kind=1/2` 用） */
        fun rasterAt(i: Int): ByteArray
    }

    /** 4:2:0 转换的复用缓冲 (生成是串行的: ViewModel 用 isGenerating 挡住并发) */
    private var planesY: ByteArray? = null
    private var planesCb: ByteArray? = null
    private var planesCr: ByteArray? = null
    private var ycbcrPixels: IntArray? = null

    /**
     * RGB565 → YCbCr 4:2:0 (BT.601 full range, JFIF 整数系数)。
     *
     * 色度取 2×2 平均 (比点采样稳, 与 JPEG 的 box 降采样一致); 逆变换在
     * [CuDecoder.ycbcr420ToRgb565] 与固件 `animation.c` 里, 三处定点必须一致。
     *
     * `internal`（而非 private）: 文字通路（`TextRender.TextRenderer`）也走这一条转换 ——
     * 不许有第二份实现。**但它用的是对象内的复用缓冲**（生成是串行的: 单飞 + 前台服务），
     * 所以**文字页预览不能调它**（预览可能与后台生成同时跑）—— 预览走 [fillYcbcr420]
     * 并自带一份缓冲。
     */
    internal fun toYcbcr420(bitmap: Bitmap): Ycbcr420Planes {
        val w = BLEConstants.CU_FRAME_WIDTH
        val h = BLEConstants.CU_FRAME_HEIGHT
        val pixels = ycbcrPixels?.takeIf { it.size == w * h }
            ?: IntArray(w * h).also { ycbcrPixels = it }
        val y = planesY ?: ByteArray(BLEConstants.CU_Y_BYTES).also { planesY = it }
        val cb = planesCb ?: ByteArray(BLEConstants.CU_CHROMA_BYTES).also { planesCb = it }
        val cr = planesCr ?: ByteArray(BLEConstants.CU_CHROMA_BYTES).also { planesCr = it }
        return fillYcbcr420(bitmap, y, cb, cr, pixels)
    }

    /**
     * 转换**核心**（缓冲由调用方提供）—— 与 [toYcbcr420] 是同一条实现，只是把"用谁的缓冲"
     * 交给调用方：生成通路复用对象内缓冲（零分配），文字预览自带一份（与后台生成互不干扰）。
     */
    internal fun fillYcbcr420(
        bitmap: Bitmap,
        y: ByteArray,
        cb: ByteArray,
        cr: ByteArray,
        pixels: IntArray
    ): Ycbcr420Planes {
        val w = BLEConstants.CU_FRAME_WIDTH
        val h = BLEConstants.CU_FRAME_HEIGHT
        val cw = BLEConstants.CU_CHROMA_WIDTH
        val ch = BLEConstants.CU_CHROMA_HEIGHT
        bitmap.getPixels(pixels, 0, w, 0, 0, w, h)

        for (i in 0 until w * h) {
            val p = pixels[i]
            val r = (p shr 16) and 0xFF
            val g = (p shr 8) and 0xFF
            val b = p and 0xFF
            y[i] = ((77 * r + 150 * g + 29 * b + 128) shr 8).coerceIn(0, 255).toByte()
        }
        for (cy in 0 until ch) {
            for (cx in 0 until cw) {
                var sr = 0
                var sg = 0
                var sb = 0
                for (dy in 0 until 2) {
                    for (dx in 0 until 2) {
                        val p = pixels[(cy * 2 + dy) * w + (cx * 2 + dx)]
                        sr += (p shr 16) and 0xFF
                        sg += (p shr 8) and 0xFF
                        sb += p and 0xFF
                    }
                }
                val r = sr / 4
                val g = sg / 4
                val b = sb / 4
                cb[cy * cw + cx] =
                    (((-43 * r - 85 * g + 128 * b + 128) shr 8) + 128).coerceIn(0, 255).toByte()
                cr[cy * cw + cx] =
                    (((128 * r - 107 * g - 21 * b + 128) shr 8) + 128).coerceIn(0, 255).toByte()
            }
        }
        return Ycbcr420Planes(y, cb, cr)
    }

    /** 计算 2 的幂下采样系数, 保证结果不小于目标尺寸 */
    private fun calculateInSampleSize(rawWidth: Int, rawHeight: Int, reqWidth: Int, reqHeight: Int): Int {
        var inSampleSize = 1
        if (rawHeight > reqHeight || rawWidth > reqWidth) {
            val halfHeight = rawHeight / 2
            val halfWidth = rawWidth / 2
            while ((halfHeight / inSampleSize) >= reqHeight && (halfWidth / inSampleSize) >= reqWidth) {
                inSampleSize *= 2
            }
        }
        return inSampleSize
    }

    /**
     * 位图 → 240×240 RGB565 **大端** 行优先字节流 (115200B), 与固件解码格式一致。
     * 不足/超出部分按黑底居中绘制。
     *
     * @return 长度恒为 [BLEConstants.CU_FRAME_BYTES]
     */
    fun bitmapToRgb565(bitmap: Bitmap): ByteArray {
        val out = ByteArray(BLEConstants.CU_FRAME_BYTES)
        val canvasBitmap = Bitmap.createBitmap(
            BLEConstants.CU_FRAME_WIDTH, BLEConstants.CU_FRAME_HEIGHT, Bitmap.Config.ARGB_8888
        )
        val canvas = Canvas(canvasBitmap)
        canvas.drawColor(Color.BLACK)
        canvas.drawBitmap(bitmap, 0f, 0f, null)

        val pixels = IntArray(BLEConstants.CU_FRAME_WIDTH * BLEConstants.CU_FRAME_HEIGHT)
        canvasBitmap.getPixels(
            pixels, 0, BLEConstants.CU_FRAME_WIDTH, 0, 0,
            BLEConstants.CU_FRAME_WIDTH, BLEConstants.CU_FRAME_HEIGHT
        )
        canvasBitmap.recycle()

        var o = 0
        for (pixel in pixels) {
            val r = ((pixel shr 16) and 0xFF) shr 3
            val g = ((pixel shr 8) and 0xFF) shr 2
            val b = (pixel and 0xFF) shr 3
            val rgb565 = (r shl 11) or (g shl 5) or b
            out[o++] = ((rgb565 shr 8) and 0xFF).toByte()
            out[o++] = (rgb565 and 0xFF).toByte()
        }
        return out
    }
}