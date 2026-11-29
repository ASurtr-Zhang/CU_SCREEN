package com.asurtr.cuso4__v1.util

import com.asurtr.cuso4__v1.ble.BLEConstants

/**
 * 表示法阶梯的**纯决策部分**。
 *
 * 这段判据原先夹在 [CuFileGenerator.generateFromGif] 里，而那里依赖 Android 的
 * `Movie` / `Bitmap` ⇒ 判据本身**无法单测**。抽到这里后：只有算术，不碰 Android、
 * 不碰文件、不碰位图，JVM 单测可以直接断言"哪个帧数给出哪条阶梯"（见 `CuRepresentationTest`）。
 *
 * 真正的生成通路（取帧 → 编码 → 写盘）仍在 [CuFileGenerator]：它拿 [planRepresentation]
 * 给出的**阶梯清单**，从第一档开始**逐档真编一遍、量出实际字节**，第一个装得下
 * [RepPlan.cap] 的即为产物。**容量公式只在这里有一份**（`cap` / `raw565` / `raw420`），
 * 免得"决策"与"报错文案"各算一遍。
 *
 * ## 阶梯的顺序是**产品规则**（用户 2026-10-05 明确）
 * ```
 * ① kind=1  565 全帧（每帧自包含、零帧间依赖; 相邻帧完全相同 ⇒ 只并时长, 不新增记录）
 *                                              ← 体积 ≤ raw565（帧帧都不同时才相等）⇒ **只能实测**
 * ② kind=2  565 行掩码增量（+ 相同帧并时长）    ← 体积由"相邻帧真的变了几行"决定 ⇒ **只能实测**
 * ③ kind=3  YCbCr 4:2:0 全帧                    ← 公式(raw420)是上界 ⇒ 可预筛（保守）
 * ④ kind=4  V3 块压缩（DCT + 逐块档位）         ← 只在 allowCompress 的通路上出现
 * ```
 * "先试 1，装不下再试 2，以此类推，最后才是 4" —— 用**装得下的最省解码那一档**。
 * 但这**不是**"为了兼容旧固件"：固件按"只适配当前 APP"开发，四种 kind 都必须能解，
 * 所以这里没有任何"设备能力回落"分支。
 *
 * ## 为什么阶梯是一张**清单**而不是一个"选定档"
 * 第 ① 与第 ② 档的体积**事前都算不出来**（① 取决于有多少相邻帧完全相同, ② 取决于变了几行）
 * ⇒ 决策不能在这里做完：这里只给出"按顺序要试哪些档"（[RepPlan.ladder]），由生成通路逐档
 * 生成-测量-决定。`mode` 只是"首选档"（清单第一项），**不是**最终产物用的档。
 *
 * ⚠ **"优先 565 全帧"不等于"值得为它牺牲时长合并"**：内容静止的多帧素材必须仍然只占 1 条记录
 * （否则 100 帧静态画面会从 ~115KB 涨到 11.5MB）。所以第 ① 档允许"相邻帧完全相同 ⇒ 并时长"，
 * 代价是它的体积从"公式可算"变成"只能实测" —— 阶梯本来就是逐档生成-测量。
 */
object CuRepresentation {

    /**
     * `kind=1`: 565 **全帧** —— 每帧一条自包含记录, **不做行增量**;
     * 但"与上一条逐字节完全相同"时只把时长并进上一条（不新增记录）。
     *
     * 体积 = `不同内容的帧数 × 115,210 ≤ ` [Budget.raw565] ⇒ 它有多少**只能实测**
     * （合并数由内容决定）, 所以这一档**不做公式预筛**、永远排在阶梯第一位。
     */
    const val MODE_RAW_565 = 0

    /**
     * `kind=2`: 565 **行掩码增量**（变化行少于全屏 ⇒ 只发行掩码 + 变化行; 与上一帧相同 ⇒ 并时长）。
     *
     * 体积 = `Σ(10 + 30 + 480 × 该帧变化行数)`, 而"变化行数"只有真编一遍才知道 ⇒
     * 这一档也**不许任何公式预筛**、永远进清单（生成通路对每一份素材都会走一趟）。
     */
    const val MODE_DELTA = 1

    /** `kind=3`: 4:2:0 全帧 */
    const val MODE_RAW_420 = 2

    /** `kind=4`: V3 块压缩（DCT + 逐块档位） */
    const val MODE_COMPRESSED = 3

    /**
     * 容量三件套（字节）: [cap] = 可用生成预算, [raw565] / [raw420] = 未压缩等效体积。
     *
     * 单独给出来是为了让"装不下"的报错文案不必再抄一遍公式（决策与文案必须同源）。
     */
    class Budget(val cap: Long, val raw565: Long, val raw420: Long)

    /**
     * 一次生成的表示法**阶梯**（纯数据，不碰 Android）。
     *
     * @param ladder **按顺序要试的档位**（恒为 `kind=1 → 2 → 3 → 4` 的子序列; 非空 ⇒
     *   生成通路一定有档可试）。⚠ 清单里的档是"**会真的去试**"的那些: 公式已证明装不下的档
     *   **不在清单里**（省一趟白编）, 而 [MODE_RAW_565] 与 [MODE_DELTA] **永远在**
     *   （它们的体积算不出来, 不许预筛）。
     * @param cap 容量上限（字节）: `userBytes − 16 − 10·N − userBytes / 100`（整除）。
     *   判据是"**实际产出的字节数 ≤ cap**"（生成通路逐档测量, 见 [CuFileGenerator.runTimedMaterial]）
     * @param raw565 `N × (10 + 115,200)` = 565 全帧等效体积（**第 ① 档的上界**: 相邻帧完全相同时
     *   只并时长 ⇒ 实际只会更小; "帧帧都不同"时才相等）
     * @param raw420 `N × (10 + 86,400)` = 4:2:0 原样等效体积（**第 ③ 档的上界**,
     *   也是压缩率的分母）。86,400 = [BLEConstants.CU_YCBCR420_PLANES] = 三个平面原样
     *   （**不含** `payload[0]` 的 `sub_format`）; 与 [CuDecoder.Info.rawFrameBytes]
     *   **逐字节一致**（同一常量, 见 `raw420_matchesTheDecoderEquivalentByteForByte`）。
     * @param ratio `cap / raw420`（**需要的**压缩率）—— 只用于诊断日志与显示，不参与任何决策
     *   （V4.9.6 起帧型恒定，压缩通路不再有"起始间隔"这类按容量自适应的参数）
     */
    class RepPlan(
        val ladder: List<Int>,
        val cap: Long,
        val raw565: Long,
        val raw420: Long,
        val ratio: Double
    ) {
        /**
         * **首选档** = 阶梯第一档（生成通路从它开始; 它装得下就是产物用的档）。
         *
         * ⚠ 它**不是**最终档: 首选档的体积算不出来（见类注释）, 最终用哪一档要等生成通路
         * 实测完才定。界面/日志要"这次真用了哪一档"请看
         * [CuFileGenerator.CuGenerationResult.mode]。
         */
        val mode: Int get() = ladder.first()

        /**
         * **公式已证明装得下的首选档**（现在只有一种可能: `raw565 ≤ cap` ⇒ 第 ① 档必装得下）;
         * 否则 `null` = "要实测才知道"。
         *
         * 只服务**显示**（界面文案可以说"就是 565 原样", 而不必把整条阶梯都列出来）;
         * **不参与任何决策** —— 生成通路永远是逐档实测。
         */
        val guaranteedMode: Int? get() = if (raw565 <= cap) MODE_RAW_565 else null
    }

    /**
     * `cap` 里**与帧数无关**的那部分 = `userBytes − CU_HEADER_SIZE − userBytes / 100`。
     *
     * 单独给出来是因为"帧数上限"要反解它（`TextTimeline.frameBudget` 的压缩分支）：
     * `N ≤ capBase ÷ (10 + 每帧字节)` —— 与 [budgetOf] **同一个公式**, 不能各写一份。
     * 那 1% 是 [budgetOf] 给压缩通路的余量（落盘趟真正用的 cap 就是它减掉 `10·N`）。
     */
    fun capBase(userBytes: Long): Long =
        userBytes - BLEConstants.CU_HEADER_SIZE - userBytes / 100

    /**
     * 容量与未压缩体积（**唯一定义处**）:
     *
     * ```text
     * cap    = userBytes − CU_HEADER_SIZE − CU_RECORD_HEADER_SIZE × N − userBytes / 100   // 整除
     * raw565 = N × (CU_RECORD_HEADER_SIZE + CU_FRAME_BYTES)        = N × 115,210
     * raw420 = N × (CU_RECORD_HEADER_SIZE + CU_YCBCR420_PLANES)    = N ×  86,410
     * ```
     *
     * ⚠ `raw420` 的分子是**三平面** [BLEConstants.CU_YCBCR420_PLANES]（86,400, 不含 `sub_format`）,
     * 而 kind=3 记录的磁盘长度是 [BLEConstants.CU_YCBCR420_PAYLOAD]（86,401, 含 1B 子格式）。
     * 前者是"未压缩 4:2:0 等价值"（决策与压缩率分母）, 后者是格式常量（`data_len` 校验）——
     * 两者**不是**同一口径, 不要互相替换。
     */
    fun budgetOf(frameCount: Int, userBytes: Long): Budget {
        val n = frameCount.toLong()
        val cap = capBase(userBytes) - BLEConstants.CU_RECORD_HEADER_SIZE.toLong() * n
        val raw565 = n * (BLEConstants.CU_RECORD_HEADER_SIZE + BLEConstants.CU_FRAME_BYTES)
        val raw420 = n * (BLEConstants.CU_RECORD_HEADER_SIZE + BLEConstants.CU_YCBCR420_PLANES)
        return Budget(cap, raw565, raw420)
    }

    /**
     * 表示法阶梯的**尝试清单**（顺序 = 用户规定的 `kind=1 → 2 → 3 → 4`）。
     *
     * 预筛规则（**唯一**允许"不试就知道"的一处）:
     *  · [MODE_RAW_420]: `raw420` 是**上界**（与上一帧逐字节相同时并时长, 只会更小）⇒
     *    `raw420 ≤ cap` 成立就一定装得下, 不成立时**可能**仍装得下 —— 但那种情况必然
     *    "相邻帧大量相同", 而第 ① / ② 档（更省解码的形态）已经先把它们吃掉了,
     *    所以这里保守剪掉（少一趟白编, 结果不受影响）。
     *  · [MODE_RAW_565] / [MODE_DELTA]: **一律进清单**（体积都由内容决定, 事前算不出来,
     *    只能真编一遍量 —— 见各自的 KDoc）。
     *
     * 退化输入 `frameCount ≤ 0` ⇒ 空清单（没有帧就没有"阶梯"；调用方在更早处就已按
     * "未渲染出任何帧"报错）。
     */
    fun ladderOf(frameCount: Int, userBytes: Long, allowCompress: Boolean = false): List<Int> {
        if (frameCount <= 0) return emptyList()
        val b = budgetOf(frameCount, userBytes)
        val ladder = ArrayList<Int>(4)
        // ① 565 全帧（相同帧并时长 ⇒ 实际体积 ≤ raw565, 具体多少只能实测）
        ladder.add(MODE_RAW_565)
        // ② 565 行增量（体积取决于变了几行）
        ladder.add(MODE_DELTA)
        // ③ 4:2:0（公式是上界 ⇒ 可以预筛）
        if (b.raw420 <= b.cap) ladder.add(MODE_RAW_420)
        // ④ 压缩（只在允许的通路上）
        if (allowCompress) ladder.add(MODE_COMPRESSED)
        return ladder
    }

    /**
     * 一次生成的表示法阶梯（见 [RepPlan] 与 [ladderOf]）。
     *
     * @param allowCompress 该通路是否允许第 ④ 档（`kind=4`）。默认 `false`:
     *   不允许压缩的通路（图片通路、以及任何"不接压缩"的调用点）**不会偷偷用压缩** ——
     *   前面几档实测都装不下时, 生成通路按"素材超出容量"如实报错。
     * @return `null` ⇔ [frameCount] ≤ 0（其余情况恒给出**非空**清单: [MODE_DELTA] 永远在清单里,
     *   它装不装得下只能靠实测 —— 所以"装不下"这个结论由生成通路给出, 不在这里预判）
     */
    fun planRepresentation(
        frameCount: Int,
        userBytes: Long,
        allowCompress: Boolean = false
    ): RepPlan? {
        val ladder = ladderOf(frameCount, userBytes, allowCompress)
        if (ladder.isEmpty()) return null
        val b = budgetOf(frameCount, userBytes)
        val ratio = b.cap.toDouble() / b.raw420.toDouble()
        return RepPlan(ladder, b.cap, b.raw565, b.raw420, ratio)
    }

    /**
     * 档位的中文短名（**诊断日志与预算文案**用; 界面行文案走 `strings.xml`, 不从这里取）。
     *
     * 与 [ladderOf] 同处一地: 文案里的档位名字必须与阶梯里的档位一一对应, 不许各写一份。
     */
    fun modeName(mode: Int): String = when (mode) {
        MODE_RAW_565 -> "565 原样"
        MODE_DELTA -> "565 增量"
        MODE_RAW_420 -> "4:2:0 原样"
        MODE_COMPRESSED -> "压缩档"
        else -> "未知档($mode)"
    }
}
