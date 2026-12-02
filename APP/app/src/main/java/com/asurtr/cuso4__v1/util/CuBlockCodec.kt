package com.asurtr.cuso4__v1.util

import com.asurtr.cuso4__v1.ble.BLEConstants.CU_COMPRESSED_MAX_AC_LEVEL
import com.asurtr.cuso4__v1.ble.BLEConstants
import java.util.concurrent.Executors
import java.util.concurrent.Future

/**
 * V3（`kind=4`）单帧块编解码器：位流见 DESIGN 文档 §4，算法级规格见 §5.8。
 *
 * ## 位流（逐字节契约）
 * ```
 * [0]        sub_format = 1
 * [1]        flags8：bit0 = IS_I，其余位必须为 0
 * [2..5]     tier_q[4]（u8×4，单调不减，tier0 最细；写 tierTable(qscaleBase) 的实际值）
 * [6..7]     qscale_base（u16 大端，1..255）
 * [8..9]     ref_delta（u16 大端）：I 帧必须 0，P 帧必须 1
 * [10..178]  块掩码 169B（1350 bit，LSB first；未使用位 k=1350、1351 必须 0）
 * [179..]    块记录，按块号 k 升序，只有掩码置位的块才有记录
 * 块记录 = 1B tag + DC(i16 大端) + n_ac × AC(i16 大端)，长度 = 3 + 2·n_ac
 * tag：bit7..6 = q tier，bit5..0 = n_ac
 * ```
 * 记录里存的是**量化电平**（不是反量化后的系数）：解码侧用 `tier_q[tag` >> `6]` 反量化，
 * 因此同一帧内各块的步长由帧头 4B + 每块 2 bit 唯一确定。
 *
 * ## 电平量程（硬约定）
 * * **DC 恒占 2B、写 i16 大端，合法范围即 i16 全域 `−32768..32767`**：实测常量块
 *   `DC 系数 = ±8193`（`v=0` 给 −8193、`v=255` 给 +8129，正变换末次 `+2^24` 舍入带来 +1 ULP），
 *   `qscale = 1` 时亮度 DC 步长为 1 ⇒ 电平可到 ±8193。任何比 i16 更紧的上界（例如 8191）
 *   都会误拒合法帧。校验仍要断言数据在 i16 内、且与编码侧写位宽对称。
 * * **AC 限 `|AC| ≤ 4095`**（实测最大 73，余量充足）。
 * * DC 与 AC **分开处理**：`n_ac` 只数 AC（zigzag 位置 1..63），DC 不参与 `sig`。
 *
 * ## 几何
 * 240×240；Y 240×240，Cb、Cr 各 120×120（4:2:0）。
 * 块 0..899 = 亮度（30×30，`row=k/30`，`col=k%30`，基址 `row*8*240 + col*8`）；
 * 块 900..1349 = 色度（`j=k-900`，`row=j/30`，`col=j%30`，`col<15` ⇒ Cb 否则 Cr，
 * 块内列 `bcol=col%15`，基址 `row*8*120 + bcol*8`）。块行 = 45 块（30 亮度 + 15 色度）。
 *
 * ## 可预测性（§6.5 硬要求）
 * 记录长度只由 `n_ac` 决定，扫描序固定，无熵编码、无位打包 ⇒ 一帧的解码代价是
 * `f(置位块数, AC 总数)` 的确定函数。逐块行预算用 [CuDctOps.inverseBound] 精确累加，
 * **由构造保证**（写位流前先收敛），而不是事后估算。
 */
object CuBlockGeometry {

    /**
     * 帧宽 / 帧高（像素）。
     *
     * ⚠ V4.9.21: 以前这里是**独立的字面量 240**，与 [BLEConstants.CU_FRAME_WIDTH] 是两份定义
     * （V4.9.21 审计发现的重复常量）。现在从单一事实来源派生；`CuBlockGeometryTest` 里那条
     * "几何常量必须与 `BLEConstants` 同值"的断言把它钉住（免得日后只改一边）。
     */
    const val WIDTH = BLEConstants.CU_FRAME_WIDTH

    /** 帧高（像素）。见 [WIDTH] 的说明。 */
    const val HEIGHT = BLEConstants.CU_FRAME_HEIGHT

    /** 网格边长（亮度块数每行，亦为色度块数每行的 2 倍）。 */
    const val BLOCKS_PER_SIDE = 30

    /** 亮度块数。 */
    const val LUMA_BLOCKS = BLOCKS_PER_SIDE * BLOCKS_PER_SIDE

    /** 色度块数（Cb 与 Cr 合计）。 */
    const val CHROMA_BLOCKS = 15 * BLOCKS_PER_SIDE

    /** 总块数。 */
    const val BLOCK_COUNT = LUMA_BLOCKS + CHROMA_BLOCKS

    /** 一个块行的块数（30 亮度 + 15 色度）。 */
    const val BLOCKS_PER_ROW = 45

    /** 块行数。 */
    const val ROW_COUNT = HEIGHT / 8

    /** 帧头字节数（含 [MASK_BYTES] 块掩码）。与 `BLEConstants.CU_COMPRESSED_MIN_PAYLOAD` 同源。 */
    const val HEADER_BYTES = BLEConstants.CU_COMPRESSED_MIN_PAYLOAD

    /** 块掩码字节数。与 `BLEConstants.CU_COMPRESSED_MASK_BYTES` 同源。 */
    const val MASK_BYTES = BLEConstants.CU_COMPRESSED_MASK_BYTES

    /** 掩码末字节允许的位（k=1344..1349；k=1350、1351 必须为 0）。 */
    const val MASK_LAST_BYTE_ALLOWED = 0x3F

    /** 块行固定开销（4:2:0 转 565、参考拷贝、记录解析；方案 §2 表 A）。 */
    const val ROW_FIXED_OPS = 14_600L

    /** 最小可行块行预算（可自证：45 块 `n_ac=0` 的上界 + 行固定开销）。 */
    val ROW_OPS_FLOOR: Long = ROW_FIXED_OPS + BLOCKS_PER_ROW * CuDctOps.inverseBound(0)

    /** 块所属平面：0 = Y，1 = Cb，2 = Cr。 */
    fun planeOf(block: Int): Int =
        if (block < LUMA_BLOCKS) 0
        else if ((block - LUMA_BLOCKS) % BLOCKS_PER_SIDE < 15) 1
        else 2

    /** 平面行跨度（Y 240，色度 120）。 */
    fun strideOf(plane: Int): Int = if (plane == 0) WIDTH else WIDTH / 2

    /** 平面字节数（Y 57600，色度各 14400）。 */
    fun planeBytes(plane: Int): Int =
        if (plane == 0) WIDTH * HEIGHT else (WIDTH / 2) * (HEIGHT / 2)

    /**
     * 块访问窗口的边界断言（可含邻块行、邻块列）。**每个**取平面上像素的路径都先过这里：
     * 万一还有几何漏点，报错会带 `where / k / 平面 / 平面内列 / base / stride / 尺寸`，
     * 而不是一个看不出出处的裸 ArrayIndexOutOfBoundsException。
     */
    fun requireBlockWindow(plane: Int, base: Int, stride: Int, k: Int, where: String, withNeighbours: Boolean) {
        val size = planeBytes(plane)
        val up = withNeighbours && gridRowOf(k) > 0
        val lo = if (up) base - stride else base
        val hi = base + 7 * stride + 7                  // 左邻列的最大下标必小于 hi
        require(lo >= 0 && hi < size) {
            "block window outside plane: where=" + where + " k=" + k + " plane=" + plane +
                " planeCol=" + planeColOf(k) + " base=" + base + " stride=" + stride +
                " lo=" + lo + " hi=" + hi + " size=" + size
        }
    }

    /** 块左上角在所属平面里的线性下标。 */
    fun offsetOf(block: Int): Int {
        if (block < LUMA_BLOCKS) {
            val row = block / BLOCKS_PER_SIDE
            val col = block % BLOCKS_PER_SIDE
            return row * 8 * WIDTH + col * 8
        }
        val j = block - LUMA_BLOCKS
        val row = j / BLOCKS_PER_SIDE
        val col = j % BLOCKS_PER_SIDE
        return row * 8 * strideOf(1) + (col % 15) * 8
    }

    /** 块在块网格里的行号（逐块行预算用；亮度 0..29、色度 0..14）。 */
    fun gridRowOf(block: Int): Int =
        if (block < LUMA_BLOCKS) block / BLOCKS_PER_SIDE
        else (block - LUMA_BLOCKS) / BLOCKS_PER_SIDE

    /**
     * 块在**所属平面内**的列号（0..29 亮度、0..14 色度）。
     * 必须用它判断"左边是否有邻块"：色度块的 Cb 与 Cr 共用同一张 120 宽的平面，
     * 网格列 15..29（Cr）在自己的平面里列号是 0..14 ⇒ 用网格列会把"平面内第 0 列"
     * 误判为"有左邻块"，从而读到**另一个平面**的像素（实测越界下标 57607）。
     */
    fun planeColOf(block: Int): Int =
        if (block < LUMA_BLOCKS) block % BLOCKS_PER_SIDE
        else (block - LUMA_BLOCKS) % 15

    /** 三平面是否满足 4:2:0 布局（尺寸校验，不足即拒收）。 */
    fun planesUsable(y: ByteArray, cb: ByteArray, cr: ByteArray): Boolean {
        val lumaBytes = WIDTH * HEIGHT
        val chromaBytes = (WIDTH / 2) * (HEIGHT / 2)
        return y.size >= lumaBytes && cb.size >= chromaBytes && cr.size >= chromaBytes
    }
}

/**
 * V3 单帧编码器（§5.8 的 11 步）。
 *
 * @param pFrameMaxAbsDiff P 帧"变化"判定的可见阈值（块内单像素最大差，§6.6）。
 * @param pFrameMeanAbsDiff P 帧"变化"判定的可见阈值（块内平均差）。
 * @param refineMinCost 残差低于该值时跳过 DC 与 zigzag[1..3] 微调试探（判据不变，只省算力）。
 *
 * 微调只对 **P 帧** 做（V4.9.7 起写死; 依据见 [encodeFrame] 第 3c 步的实测注释）:
 * P 帧微调收益明确（动画类 MAE −8~12%、块网格度 −6.6~−35%），而 I 帧微调实测收益为零
 * （卡通上从未被采纳; 其它素材 MAE 差 ≤0.4%、粗档体积反而 +2.4%）却要吃掉 ~13% 编码时间。
 */
private val CU_BLOCK_DEFAULT_WORKERS: Int =
    Runtime.getRuntime().availableProcessors().coerceIn(1, 8)

/** 单帧 DCT/能量计算的工作线程池；输出与单线程完全一致。 */
private val CU_BLOCK_EXECUTOR = Executors.newFixedThreadPool(CU_BLOCK_DEFAULT_WORKERS) { r ->
    Thread(r, "cu-block-encoder").apply { isDaemon = true }
}

class CuBlockEncoder(
    private val pFrameMaxAbsDiff: Int = 4,
    private val pFrameMeanAbsDiff: Int = 1,
    private val refineMinCost: Long = 32L,
    /** 0/1 = 单线程；>1 = 指定并行度；默认按开发者设置（默认多线程）。 */
    private val parallelism: Int = if (CuEncoderThreadSettings.isMultiThreadEnabled())
        CU_BLOCK_DEFAULT_WORKERS else 1,
) {
    private val workerCount: Int = when {
        parallelism <= 1 -> 1
        else -> parallelism.coerceAtMost(CU_BLOCK_DEFAULT_WORKERS)
    }

    /** 每块量化步长缓存：按 (档位, 是否亮度) 惰性构造，避免每块重算 64 项。 */
    private val stepCacheLuma = Array(CuV3Quant.TIER_COUNT) { IntArray(64) }
    private val stepCacheChroma = Array(CuV3Quant.TIER_COUNT) { IntArray(64) }

    /** 本帧档位表（[encodeFrame] 入口刷新，[stepsFor] 依赖它）。 */
    private var tierQRef = IntArray(CuV3Quant.TIER_COUNT)

    // ---- 跨帧"实际显示状态"（C 方案，§6.6）：未置位块保持旧值，置位块提交本帧重建 ----
    private val dispY = ByteArray(CuBlockGeometry.WIDTH * CuBlockGeometry.HEIGHT)
    private val dispCb = ByteArray((CuBlockGeometry.WIDTH / 2) * (CuBlockGeometry.HEIGHT / 2))
    private val dispCr = ByteArray((CuBlockGeometry.WIDTH / 2) * (CuBlockGeometry.HEIGHT / 2))

    /** 是否已有可用的显示状态（编过一帧之后才为 true）。 */
    var hasReference: Boolean = false
        private set

    /**
     * 本帧被置位（判为变化）的块数 —— 0..[CuBlockGeometry.BLOCK_COUNT]（1350）。
     *
     * 这个计数是编码器的**既有中间量**：每置位一块就要多发一条块记录（见 [encodeFrame] 第 3d 步
     * 的 `mask[k ushr 3]`），因此读它**零额外代价**，不需要为"内容变化率"再扫一遍整帧。
     *
     * 它同时是 payload 自洽的现成证据: 条数恒等于块掩码的置位数
     * （[CuBlockDecoder.Frame.codedBlocks] 解出来的就是同一个数）。
     *
     * ⚠ I 帧（自包含帧）恒为 [CuBlockGeometry.BLOCK_COUNT]（掩码本来就全置位）
     *    ⇒ 它**不能**直接当作"内容变化"看（诊断里 I 帧的变化率记 -1）。
     *
     * [encodeFrame] 返回 null（该 qscale 装不下/超行预算）或 [resetReference] 之后归 0。
     */
    var lastCodedBlocks: Int = 0
        private set

    /**
     * 本帧**最坏块行的解码操作数**（`Σ inverseBound(n_ac) + ROW_FIXED_OPS`，收窄后的实测值）。
     *
     * 这是固件侧那条红线的**可观测出口**: 设备按每块 `n_ac` 就能在解码前算出同一个数
     * （见 [CuDctOps.inverseBound]），因此 APP 侧报出的这个值就是固件 pre-flight 的对照口径。
     * 编码器保证它 ≤ 传入的 `rowOpsBudget`（[CuFileGenerator.ROW_OPS_BUDGET] = 60,000）——
     * 超了就在第 3b 步收窄该行的 `n_ac`。诊断里 I 帧通常接近上限（掩码全置位），P 帧轻得多。
     *
     * ⚠ **口径 = 行预算的口径**: 按该行全部 45 个块计入（第 3a/3b 步在掩码判定之前算的），
     *   因此对 P 帧是"固件实际要解的那些块"的**上界**（未置位的块不产生记录、固件不解）。
     *   与固件对照时应比的是同一条上界；比固件实测更大属正常，更小才是异常。
     *
     * 零额外代价: 第 3a 步本来就在逐行累加 `rowTotal`，这里只是重算收窄后的值并记最大。
     * [encodeFrame] 失败/未运行时归 0。
     */
    var lastWorstRowOps: Long = 0L
        private set

    /**
     * 丢弃跨帧显示状态（跳播、换片源、首帧必须是自包含帧时调用）。
     * 用同一实例连编 P 帧而不 [resetReference] 时，编码器记得"面板上现在是什么"。
     */
    fun resetReference() {
        hasReference = false
        lastCodedBlocks = 0
        lastWorstRowOps = 0L
        java.util.Arrays.fill(dispY, 0)
        java.util.Arrays.fill(dispCb, 0)
        java.util.Arrays.fill(dispCr, 0)
    }

    private fun refreshSteps(tierQ: IntArray) {
        tierQRef = tierQ
        for (t in 0 until CuV3Quant.TIER_COUNT) {
            val luma = stepCacheLuma[t]
            val chroma = stepCacheChroma[t]
            for (u in 0 until 64) {
                luma[u] = CuV3Quant.stepOf(u, tierQ[t], true)
                chroma[u] = CuV3Quant.stepOf(u, tierQ[t], false)
            }
        }
    }

    private fun stepsFor(tier: Int, isLuma: Boolean): IntArray {
        val t = tier.coerceIn(0, CuV3Quant.TIER_COUNT - 1)
        return if (isLuma) stepCacheLuma[t] else stepCacheChroma[t]
    }

    /** 三平面必须**恰好**是 4:2:0 尺寸（逐块读写与跨帧提交都按该布局定址）。 */
    private fun exactPlaneSizes(y: ByteArray, cb: ByteArray, cr: ByteArray): Boolean {
        val lumaBytes = CuBlockGeometry.WIDTH * CuBlockGeometry.HEIGHT
        val chromaBytes = (CuBlockGeometry.WIDTH / 2) * (CuBlockGeometry.HEIGHT / 2)
        return y.size == lumaBytes && cb.size == chromaBytes && cr.size == chromaBytes
    }

    /**
     * 块访问窗口的边界断言（含可选的邻块行、邻块列）。**每个**取平面上像素的路径都要先过这里，
     * 这样万一还有几何漏点，报错会带 `k / 平面 / 平面内列 / base / stride / 尺寸`，
     * 而不是一个看不出出处的裸 ArrayIndexOutOfBoundsException。
     */
    private fun requireWindow(plane: Int, base: Int, stride: Int, k: Int, where: String, withNeighbours: Boolean) =
        CuBlockGeometry.requireBlockWindow(plane, base, stride, k, where, withNeighbours)

    /**
     * 编码一帧。`planes` 为 4:2:0 三平面。
     * 返回 null 表示该 qscale 下装不下、超 `budgetBytes`、或某块行连 `n_ac=0` 都超
     * `rowOpsBudget`（由调用方抬 qscale_base 重试）。返回 null 时跨帧显示状态**不被改动**，
     * 因此可以直接抬 qscale 重编同一帧。
     */
    fun encodeFrame(
        y: ByteArray, cb: ByteArray, cr: ByteArray,
        isI: Boolean, qscaleBase: Int, budgetBytes: Int,
        rowOpsBudget: Long = 60_000L
    ): ByteArray? {
        // 计数是"本帧的观测结果": 失败路径必须归零, 否则调用方会把上一帧的数字当成本帧的
        lastCodedBlocks = 0
        lastWorstRowOps = 0L
        if (!exactPlaneSizes(y, cb, cr)) return null
        if (qscaleBase < CuV3Quant.QSCALE_MIN || qscaleBase > CuV3Quant.QSCALE_MAX) return null
        if (budgetBytes < CuBlockGeometry.HEADER_BYTES) return null
        if (rowOpsBudget < CuBlockGeometry.ROW_OPS_FLOOR) return null
        val tierQ = CuV3Quant.tierTable(qscaleBase)
        refreshSteps(tierQ)

        // 1) 逐块正变换 + AC 能量 E = Σ_{u∈AC} |C[u]|（zigzag 序前 63 个 AC）。
        //    每块的 extract/forward 互相独立，按块区间并行；写回固定下标 ⇒ 输出确定。
        val coeffs = Array(CuBlockGeometry.BLOCK_COUNT) { IntArray(64) }
        val energies = LongArray(CuBlockGeometry.BLOCK_COUNT)
        if (workerCount <= 1 || CuBlockGeometry.BLOCK_COUNT < 64) {
            val pixels = IntArray(64)
            for (k in 0 until CuBlockGeometry.BLOCK_COUNT) {
                extract(y, cb, cr, k, pixels)
                val c = coeffs[k]
                CuDct.forward(pixels, c)
                var e = 0L
                for (i in 1 until 64) e += abs(c[CuV3Quant.ZIGZAG[i]])
                energies[k] = e
            }
        } else {
            val futures = ArrayList<Future<*>>(workerCount)
            for (w in 0 until workerCount) {
                val start = CuBlockGeometry.BLOCK_COUNT * w / workerCount
                val end = CuBlockGeometry.BLOCK_COUNT * (w + 1) / workerCount
                futures.add(CU_BLOCK_EXECUTOR.submit {
                    val pixels = IntArray(64)
                    for (k in start until end) {
                        extract(y, cb, cr, k, pixels)
                        val c = coeffs[k]
                        CuDct.forward(pixels, c)
                        var e = 0L
                        for (i in 1 until 64) e += abs(c[CuV3Quant.ZIGZAG[i]])
                        energies[k] = e
                    }
                })
            }
            for (future in futures) future.get()
        }

        // 2) 帧内分位分 4 档（tier0 最细给能量最小者）；同能量按块号升序 ⇒ 结果确定。
        val tiers = quantileTiers(energies)

        // 3) 比较基准 = "实际显示状态"：P 帧且已有参考 ⇒ 用上一帧提交的显示状态（未被置位的
        //    块保留旧像素）；否则（I 帧、或全新编码器上的第一帧）本帧自包含 ⇒ 全部块都算变化。
        //    这里只做只读别名，不拷贝 86KB。
        val selfContained = isI || !hasReference
        val shownY = if (selfContained) y else dispY
        val shownCb = if (selfContained) cb else dispCb
        val shownCr = if (selfContained) cr else dispCr

        val mask = ByteArray(CuBlockGeometry.MASK_BYTES)
        val records = ArrayList<ByteArray>(CuBlockGeometry.BLOCK_COUNT)
        var payloadBytes = CuBlockGeometry.HEADER_BYTES
        /** 本帧置位块数: 与 mask 的置位数、records 的条数恒等（零额外代价, 见 [lastCodedBlocks]） */
        var codedBlocks = 0

        for (row in 0 until CuBlockGeometry.ROW_COUNT) {
            // 3a) 逐块量化、截断（先按整帧档位，cap 为 63）。
            val rowBlocks = IntArray(CuBlockGeometry.BLOCKS_PER_ROW)
            val rowRecs = Array(CuBlockGeometry.BLOCKS_PER_ROW) { IntArray(64) }
            val rowSteps = Array(CuBlockGeometry.BLOCKS_PER_ROW) { IntArray(64) }
            val rowNac = IntArray(CuBlockGeometry.BLOCKS_PER_ROW)
            var rowTotal = CuBlockGeometry.ROW_FIXED_OPS
            for (i in 0 until CuBlockGeometry.BLOCKS_PER_ROW) {
                val k = row * CuBlockGeometry.BLOCKS_PER_ROW + i
                val steps = stepsFor(tiers[k], k < CuBlockGeometry.LUMA_BLOCKS)
                val levels = rowRecs[i]
                quantizeInto(coeffs[k], steps, levels)
                val counts = lastScan(levels)
                rowBlocks[i] = k
                System.arraycopy(steps, 0, rowSteps[i], 0, 64)
                rowNac[i] = counts
                rowTotal += CuDctOps.inverseBound(counts)
            }

            // 3b) 逐块行预算：超预算 ⇒ 只收窄本行所有块的 cap（§5.8 第 7 步）。
            if (rowTotal > rowOpsBudget) {
                val cap = fitRowCap(rowNac, rowOpsBudget)
                if (cap < 0) return failFrame()      // 显示状态可能已被前几行覆盖
                for (i in 0 until CuBlockGeometry.BLOCKS_PER_ROW) {
                    if (rowNac[i] <= cap) continue
                    val truncated = truncateLevels(rowRecs[i], cap)
                    System.arraycopy(truncated, 0, rowRecs[i], 0, 64)
                    rowNac[i] = lastScan(rowRecs[i])
                }
            }

            // 3b') 收窄改过本行 `n_ac` ⇒ 3a 累加的 rowTotal 已过期, 重算后记入本帧最坏块行。
            //      第 3c 步的微调按契约不改 `n_ac`（只在 `lastScan(refined) == sig` 时采纳），
            //      第 3d 步只做掩码判定，因此这里的值就是本行终值。
            rowTotal = CuBlockGeometry.ROW_FIXED_OPS
            for (i in 0 until CuBlockGeometry.BLOCKS_PER_ROW) rowTotal += CuDctOps.inverseBound(rowNac[i])
            if (rowTotal > lastWorstRowOps) lastWorstRowOps = rowTotal

            // 3c) **P 帧微调**（DC 与 zigzag[1..3] 各 ±1 电平）：长度与 n_ac 都不变, 行预算不受影响。
            //
            // 为什么只做 P 帧（V4.9.7 实测, 3 类素材 × 3 档 q）:
            //  · **P 帧微调收益明确**: 动画类 MAE −8~12%、块网格度 **−6.6%(q=48) / −35%(卡通 q=48)**,
            //    体积代价 +0.4%(q=1) ~ +3.8%; 照片类纹理内容无收益（MAE +0.7~2.2%）但也不劣化到不可接受;
            //  · **I 帧微调收益为零**: 卡通素材上**一次都没被采纳**（字节逐位相同）; 真实/照片素材上
            //    MAE 差 ≤0.4%、网格差 ≤0.2%（噪声级）, 而 q=48 时体积反而 **+2.4%** ——
            //    而它要吃掉约 13% 的编码时间 ⇒ 删掉。
            if (!isI) {
                for (i in 0 until CuBlockGeometry.BLOCKS_PER_ROW) {
                    val k = rowBlocks[i]
                    val sig = rowNac[i]
                    if (sig <= 0) continue
                    val refined = refineLevels(y, cb, cr, shownY, shownCb, shownCr, k, rowRecs[i], sig, rowSteps[i])
                    if (lastScan(refined) == sig) System.arraycopy(refined, 0, rowRecs[i], 0, 64)
                }
            }

            // 3d) 掩码判定（P 帧用可见阈值）与记录序列化。
            for (i in 0 until CuBlockGeometry.BLOCKS_PER_ROW) {
                val k = rowBlocks[i]
                val level = rowRecs[i]
                val steps = rowSteps[i]
                val nAc = lastScan(level)
                val trial = IntArray(64)
                for (z in 0 until 64) trial[z] = CuV3Quant.dequantize(level[z], steps[z])
                val rec = IntArray(64)
                CuDct.inverse(trial, nAc, rec)

                var changed = true
                if (!selfContained) {
                    val plane = CuBlockGeometry.planeOf(k)
                    val base = CuBlockGeometry.offsetOf(k)
                    val stride = CuBlockGeometry.strideOf(plane)
                    requireWindow(plane, base, stride, k, "changeTest", withNeighbours = false)
                    var maxDiff = 0
                    var sumDiff = 0
                    for (yy in 0 until 8) {
                        val b = base + yy * stride
                        for (xx in 0 until 8) {
                            val d = abs(rec[yy * 8 + xx] - shownPixel(plane, b + xx, shownY, shownCb, shownCr))
                            if (d > maxDiff) maxDiff = d
                            sumDiff += d
                        }
                    }
                    changed = maxDiff > pFrameMaxAbsDiff || sumDiff > pFrameMeanAbsDiff * 64
                }
                if (!changed) continue                       // 不置位、不发记录、显示状态保持旧值
                mask[k ushr 3] = (mask[k ushr 3].toInt() or (1 shl (k and 7))).toByte()
                records.add(serialize(tiers[k], level, nAc))
                codedBlocks++
                payloadBytes += 3 + 2 * nAc
                if (payloadBytes > budgetBytes) return failFrame()   // 显示状态已失效，作废参考
                writeBlock(dispY, dispCb, dispCr, k, rec)            // 提交：面板现在显示这个重建
            }
        }

        hasReference = true
        lastCodedBlocks = codedBlocks
        val payload = ByteArray(payloadBytes)
        payload[0] = 1
        payload[1] = if (isI) 1 else 0
        for (t in 0 until CuV3Quant.TIER_COUNT) payload[2 + t] = tierQ[t].toByte()
        payload[6] = ((qscaleBase shr 8) and 0xFF).toByte()
        payload[7] = (qscaleBase and 0xFF).toByte()
        val refDelta = if (isI) 0 else 1
        payload[8] = ((refDelta shr 8) and 0xFF).toByte()
        payload[9] = (refDelta and 0xFF).toByte()
        System.arraycopy(mask, 0, payload, 10, CuBlockGeometry.MASK_BYTES)
        var pos = CuBlockGeometry.HEADER_BYTES
        for (r in records) {
            System.arraycopy(r, 0, payload, pos, r.size)
            pos += r.size
        }
        return payload
    }

    /** 取"实际显示状态"里某个像素（按平面选择缓冲）。 */
    private fun shownPixel(plane: Int, index: Int, shownY: ByteArray, shownCb: ByteArray, shownCr: ByteArray): Int =
        when (plane) {
            0 -> shownY[index].toInt() and 0xFF
            1 -> shownCb[index].toInt() and 0xFF
            else -> shownCr[index].toInt() and 0xFF
        }

    /**
     * 放弃本帧：显示状态可能已被本帧部分覆盖 ⇒ 作废参考，
     * 下一次 [encodeFrame] 会按"自包含帧"处理（全掩码），解码端画面仍然正确。
     */
    private fun failFrame(): ByteArray? {
        hasReference = false
        return null
    }

    /** 最后一个非零 AC 的 zigzag 位置（无则 0）。 */
    private fun lastScan(level: IntArray): Int {
        var sig = 0
        for (i in 1 until 64) if (level[CuV3Quant.ZIGZAG[i]] != 0) sig = i
        return sig
    }

    /** 只保留 zigzag 前 `cap+1` 个位置，其余 AC 清零（DC 恒保留）。 */
    private fun truncateLevels(level: IntArray, cap: Int): IntArray {
        val out = IntArray(64)
        val lim = if (cap > 63) 63 else cap
        out[0] = level[0]
        for (i in 1..lim) out[CuV3Quant.ZIGZAG[i]] = level[CuV3Quant.ZIGZAG[i]]
        return out
    }

    /**
     * 求本行统一 cap：`cap = max{ c ∈ 1..63 : Σ_blocks inverseBound(min(c, n_ac)) + 行固定开销 ≤ 预算 }`。
     * 返回 -1 表示连 `c = 1` 都装不下（调用方应抬 qscale）。cap = 0 是可装下的，但整块行只剩
     * DC 已属"该 qscale 下不可用"，同样返回 -1，让调用方抬 qscale。
     */
    internal fun fitRowCap(nAc: IntArray, budget: Long): Int {
        var cap = 63
        // ★ V5.0.1：必须允许 cap = 0。旧实现只试到 1 —— 当"只留 DC、把该行所有 AC 截光"
        //   恰好能装进预算、而 cap = 1 仍超时，旧实现返回 -1 ⇒ 整帧编码失败。
        //   长视频压缩救援在多个 q 上都会撞到同一行 ⇒ 三趟落盘全失败，报"超容量"
        //   （真机 50s 素材：每趟 60s × 3 = 3 分钟白跑，最后失败）。
        //   截到 cap=0 只是"这一行只剩 DC"（合法记录），画质代价远小于整份失败。
        while (cap >= 0) {
            var total = CuBlockGeometry.ROW_FIXED_OPS
            var fits = true
            for (i in nAc.indices) {
                val eff = if (cap < nAc[i]) cap else nAc[i]
                val bound = CuDctOps.inverseBound(eff)
                if (bound > budget - total) {
                    fits = false
                    break
                }
                total += bound
            }
            if (fits) return cap
            cap--
        }
        return -1
    }

    /**
     * 量化：DC 进 `level[0]`，AC 进 `level[ZIGZAG[1..63]]`，返回 `sig`（最后一个非零 AC 的扫描位置）。
     *
     * DC 与 AC 分开处理：`sig` 只由 AC 决定（`n_ac` 不数 DC），DC 由恒占 2B 的记录字段单独承载。
     */
    private fun quantizeInto(coeff: IntArray, steps: IntArray, levels: IntArray): Int {
        levels[0] = CuV3Quant.quantize(coeff[0], steps[0])
        var sig = 0
        for (i in 1 until 64) {
            val z = CuV3Quant.ZIGZAG[i]
            val lv = CuV3Quant.quantize(coeff[z], steps[z])
            levels[z] = lv
            if (lv != 0) sig = i
        }
        return sig
    }

    /** 帧内分位分档：排序键为 (能量, 块号)，保证确定性。 */
    private fun quantileTiers(energies: LongArray): IntArray {
        val order = Array(energies.size) { it }
        order.sortWith(compareBy({ energies[it] }, { it }))
        val tiers = IntArray(energies.size)
        for (pos in order.indices) tiers[order[pos]] = (4 * pos) / energies.size
        return tiers
    }

    /**
     * DC 与 zigzag[1..3] 的 ±1 电平微调（§5.5、§5.6）。
     * 判据 `J = Σ边界|(R本−R邻)−(S本−S邻)| + Σ内部|R−S|`，只接受严格下降。
     * DC 恒占 2B ⇒ 长度不变；这里额外要求 `n_ac` 不变，保证逐块行预算不被破坏。
     */
    private fun refineLevels(
        y: ByteArray, cb: ByteArray, cr: ByteArray,
        shownY: ByteArray, shownCb: ByteArray, shownCr: ByteArray,
        k: Int, level: IntArray, sig: Int, steps: IntArray
    ): IntArray {
        val plane = CuBlockGeometry.planeOf(k)
        val src = when (plane) {
            0 -> y
            1 -> cb
            else -> cr
        }
        val shown = when (plane) {
            0 -> shownY
            1 -> shownCb
            else -> shownCr
        }
        val base = CuBlockGeometry.offsetOf(k)
        val stride = CuBlockGeometry.strideOf(plane)
        requireWindow(plane, base, stride, k, "refineLevels", withNeighbours = true)
        val hasUp = CuBlockGeometry.gridRowOf(k) > 0
        // 必须用"平面内列号"：色度块的 Cb 与 Cr 共用 120 宽平面，Cr 的平面内第 0 列
        // 在网格列上是 15，用网格列会把"没有左邻块"误判成有，从而读出平面外像素。
        val hasLeft = CuBlockGeometry.planeColOf(k) > 0
        val pixels = IntArray(64)
        for (yy in 0 until 8) {
            val b = base + yy * stride
            for (xx in 0 until 8) pixels[yy * 8 + xx] = src[b + xx].toInt() and 0xFF
        }
        val trial = IntArray(64)
        val rec = IntArray(64)
        for (z in 0 until 64) trial[z] = CuV3Quant.dequantize(level[z], steps[z])
        val best = level.copyOf()
        var bestCost = costOf(trial, sig, rec, shown, base, stride, hasUp, hasLeft, pixels)
        if (bestCost < refineMinCost) return level

        val candidates = ArrayList<Int>(4)
        candidates.add(0)
        var i = 1
        while (i <= 3 && i <= sig) {
            candidates.add(CuV3Quant.ZIGZAG[i])
            i++
        }
        for (z in candidates) {
            val step = steps[z]
            val old = level[z]
            for (dir in -1..1 step 2) {
                val lv = old + dir
                if (lv > 32767 || lv < -32767) continue
                trial[z] = CuV3Quant.dequantize(lv, step)
                val cost = costOf(trial, sig, rec, shown, base, stride, hasUp, hasLeft, pixels)
                if (cost < bestCost) {
                    bestCost = cost
                    best[z] = lv
                }
            }
            trial[z] = CuV3Quant.dequantize(old, step)
        }
        return best
    }

    /**
     * 判据 `J`：与"实际显示状态"的边界差梯度 + 块内重建误差（§5.5）。
     * `trial`（反量化系数）、`rec`（重建像素）都是**复用缓冲**，由调用方维护。
     *
     * 邻块下标一律从**本行基址 `b`** 出发：上邻 = `b - stride + xx`（仅 yy==0），
     * 左邻 = `b - 1`（仅 xx==0）。**不得**再叠加 `yy * stride`——`b` 里已经含了它，
     * 叠加会让 `base + 2·yy·stride - 1` 冲出平面（这是实测下标 57607 的根因）。
     */
    private fun costOf(
        trial: IntArray, sig: Int, rec: IntArray,
        shown: ByteArray, base: Int, stride: Int, hasUp: Boolean, hasLeft: Boolean,
        pixels: IntArray
    ): Long {
        CuDct.inverse(trial, sig, rec)
        var j = 0L
        for (yy in 0 until 8) {
            val b = base + yy * stride
            for (xx in 0 until 8) {
                val r = rec[yy * 8 + xx]
                if (yy == 0 && hasUp) j += abs(r - (shown[b - stride + xx].toInt() and 0xFF))
                if (xx == 0 && hasLeft) j += abs(r - (shown[b - 1].toInt() and 0xFF))
                j += abs(r - pixels[yy * 8 + xx])
            }
        }
        return j
    }

    /** [FIX] 本次编码中 AC 越界被限幅的次数（>0 表示遇到了极端块，需关注内容）。 */
    var acClampCount: Int = 0
        private set

    fun resetAcClampCount() { acClampCount = 0 }

    /** 序列化一条块记录：1B tag + DC + n_ac × AC（均为大端 i16）。 */
    private fun serialize(tier: Int, level: IntArray, nAc: Int): ByteArray {
        val out = ByteArray(3 + 2 * nAc)
        out[0] = ((tier shl 6) or (nAc and 0x3F)).toByte()
        out[1] = ((level[0] shr 8) and 0xFF).toByte()
        out[2] = (level[0] and 0xFF).toByte()
        for (i in 1..nAc) {
            // [FIX] AC 电平限幅：格式化规范为 |AC| ≤ 4095（BLEConstants.CU_COMPRESSED_MAX_AC_LEVEL）。
            // 极端内容（长中文/emoji 大字块）实测量化后出现 AC=5341，越界会让
            // CuFileValidator 判"文件损坏"、固件解码也越界；这里按规范限幅，
            // 保证生成的文件 100% 通过结构校验（视觉上仅极端块轻微削顶）。
            val raw = level[CuV3Quant.ZIGZAG[i]]
            val v = raw.coerceIn(-CU_COMPRESSED_MAX_AC_LEVEL, CU_COMPRESSED_MAX_AC_LEVEL)
            if (v != raw) {
                acClampCount++
            }
            out[1 + 2 * i] = ((v shr 8) and 0xFF).toByte()
            out[2 + 2 * i] = (v and 0xFF).toByte()
        }
        return out
    }

    private fun extract(y: ByteArray, cb: ByteArray, cr: ByteArray, k: Int, out: IntArray) {
        val plane = CuBlockGeometry.planeOf(k)
        val src = when (plane) {
            0 -> y
            1 -> cb
            else -> cr
        }
        val base = CuBlockGeometry.offsetOf(k)
        val stride = CuBlockGeometry.strideOf(plane)
        requireWindow(plane, base, stride, k, "extract", withNeighbours = false)
        for (yy in 0 until 8) {
            val b = base + yy * stride
            for (xx in 0 until 8) out[yy * 8 + xx] = src[b + xx].toInt() and 0xFF
        }
    }

    private fun writeBlock(y: ByteArray, cb: ByteArray, cr: ByteArray, k: Int, px: IntArray) {
        val plane = CuBlockGeometry.planeOf(k)
        val dst = when (plane) {
            0 -> y
            1 -> cb
            else -> cr
        }
        val base = CuBlockGeometry.offsetOf(k)
        val stride = CuBlockGeometry.strideOf(plane)
        requireWindow(plane, base, stride, k, "writeBlock", withNeighbours = false)
        for (yy in 0 until 8) {
            val b = base + yy * stride
            for (xx in 0 until 8) dst[b + xx] = px[yy * 8 + xx].toByte()
        }
    }

    private fun abs(v: Int): Int = if (v < 0) -v else v
}

// V3 单帧解码器。解码路径只有整数加法、乘法、移位与查表：无浮点，无除法。
object CuBlockDecoder {

    // 解析结果：帧头字段 + 逐块 `n_ac` + 余量统计。
    // ⚠ 这些字段都按**位置**传给 `Frame(...)`（调用处不写参数名）⇒ 用"名字检索"判断
    //   某个字段是否被使用会得到假阴性，别照那个结论删（[opsBound] 就被误删过一次）。
    class Frame(
        val isI: Boolean,
        val tierQ: IntArray,
        val qscaleBase: Int,
        val refDelta: Int,
        val mask: ByteArray,
        val lastScanOf: IntArray,
        val codedBlocks: Int,
        val totalAc: Int,
        // 本帧解码操作数（固件 pre-flight 的对照口径；数由 parse() 里逐块累加得出）。
        // 用行注释而不是 KDoc：CuBlockCodecTest 的"无浮点无除法"只剥 `//`，
        // 块注释里的斜杠会被它当成除法（测试的意图是"代码里不许有除法"，注释不算代码）。
        val opsBound: Long,
    )

    // 结构、合法性校验。以下情况一律返回 null：
    // 长度不足或记录总长与 payload 不符、`sub_format` 非 1、`flags8` 保留位非 0、
    // `qscale_base` 越界、`tier_q` 非单调不减、I 帧 `ref_delta` 非 0、P 帧 `ref_delta` 非 1、
    // I 帧掩码非全置位、掩码未使用位非 0、`n_ac` 超 63、记录被截断。
    // 电平量程：**DC = i16 全域**（常量块实测 ±8193，见文件头 KDoc）；**AC 限 |AC| ≤ 4095**。
    fun parse(payload: ByteArray): Frame? {
        if (payload.size < CuBlockGeometry.HEADER_BYTES) return null
        if ((payload[0].toInt() and 0xFF) != 1) return null
        val flags = payload[1].toInt() and 0xFF
        if ((flags and 0xFE) != 0) return null
        val isI = (flags and 0x01) != 0
        val tierQ = IntArray(CuV3Quant.TIER_COUNT)
        for (t in 0 until CuV3Quant.TIER_COUNT) tierQ[t] = payload[2 + t].toInt() and 0xFF
        for (t in 1 until CuV3Quant.TIER_COUNT) if (tierQ[t] < tierQ[t - 1]) return null
        val qscaleBase = ((payload[6].toInt() and 0xFF) shl 8) or (payload[7].toInt() and 0xFF)
        if (qscaleBase < CuV3Quant.QSCALE_MIN || qscaleBase > CuV3Quant.QSCALE_MAX) return null
        val refDelta = ((payload[8].toInt() and 0xFF) shl 8) or (payload[9].toInt() and 0xFF)
        if (isI && refDelta != 0) return null
        if (!isI && refDelta != 1) return null
        val mask = ByteArray(CuBlockGeometry.MASK_BYTES)
        System.arraycopy(payload, 10, mask, 0, CuBlockGeometry.MASK_BYTES)
        if ((mask[CuBlockGeometry.MASK_BYTES - 1].toInt() and 0xFF and CuBlockGeometry.MASK_LAST_BYTE_ALLOWED.inv() and 0xFF) != 0) return null

        val lastScanOf = IntArray(CuBlockGeometry.BLOCK_COUNT) { -1 }
        var pos = CuBlockGeometry.HEADER_BYTES
        var coded = 0
        var totalAc = 0
        var ops = 0L
        for (k in 0 until CuBlockGeometry.BLOCK_COUNT) {
            if (((mask[k ushr 3].toInt() and 0xFF) ushr (k and 7)) and 1 == 0) {
                if (isI) return null                    // I 帧掩码必须全置位
                continue
            }
            if (pos + 3 > payload.size) return null
            val tag = payload[pos].toInt() and 0xFF
            val nAc = tag and 0x3F
            if (nAc > 63) return null
            pos += 1
            val dc = readI16(payload, pos)
            // DC 合法范围 = i16 全域；readI16 已按 i16 解码，此断言用于与编码侧写位宽对称。
            if (dc > 32767 || dc < -32768) return null
            pos += 2
            var i = 0
            while (i < nAc) {
                if (pos + 2 > payload.size) return null
                val v = readI16(payload, pos)
                if (v > 4095 || v < -4095) return null
                pos += 2
                i++
            }
            lastScanOf[k] = nAc
            coded++
            totalAc += nAc
            ops += CuDctOps.inverseBound(nAc)
        }
        if (pos != payload.size) return null
        return Frame(isI, tierQ, qscaleBase, refDelta, mask, lastScanOf, coded, totalAc, ops)
    }

    // 该帧**最坏块行**的解码操作数（固件 pre-flight 口径）:
    // 逐块行累加 `ROW_FIXED_OPS + Σ inverseBound(该行已编码块的 n_ac)` 取最大。
    // 未置位块不产生记录、固件也不解它 ⇒ 不计入（于是 P 帧上它 ≤ 编码侧那条"全块计入"的上界）。
    fun worstRowOps(frame: Frame): Long {
        var worst = 0L
        for (row in 0 until CuBlockGeometry.ROW_COUNT) {
            var total = CuBlockGeometry.ROW_FIXED_OPS
            val base = row * CuBlockGeometry.BLOCKS_PER_ROW
            for (i in 0 until CuBlockGeometry.BLOCKS_PER_ROW) {
                val n = frame.lastScanOf[base + i]
                if (n < 0) continue
                total += CuDctOps.inverseBound(n)
            }
            if (total > worst) worst = total
        }
        return worst
    }

    // 只解掩码置位的块并写入三平面；未置位块不写（保留旧画面，C 方案）。
    // 返回 false 表示 payload 与帧头不自洽（记录被截断）。
    fun decodeInto(
        frame: Frame, payload: ByteArray,
        y: ByteArray, cb: ByteArray, cr: ByteArray
    ): Boolean {
        if (!CuBlockGeometry.planesUsable(y, cb, cr)) return false
        if (frame.mask.size != CuBlockGeometry.MASK_BYTES) return false
        if (frame.lastScanOf.size != CuBlockGeometry.BLOCK_COUNT) return false
        if (payload.size < CuBlockGeometry.HEADER_BYTES) return false
        var pos = CuBlockGeometry.HEADER_BYTES
        val coeff = IntArray(64)
        val rec = IntArray(64)
        for (k in 0 until CuBlockGeometry.BLOCK_COUNT) {
            if (((frame.mask[k ushr 3].toInt() and 0xFF) ushr (k and 7)) and 1 == 0) continue
            if (pos + 3 > payload.size) return false
            val tag = payload[pos].toInt() and 0xFF
            pos += 1
            val tier = (tag ushr 6) and 0x03
            val nAc = tag and 0x3F
            val isLuma = k < CuBlockGeometry.LUMA_BLOCKS
            val q = frame.tierQ[tier]
            for (z in 0 until 64) coeff[z] = 0
            coeff[0] = CuV3Quant.dequantize(readI16(payload, pos), CuV3Quant.stepOf(0, q, isLuma))
            pos += 2
            var i = 1
            while (i <= nAc) {
                if (pos + 2 > payload.size) return false
                val z = CuV3Quant.ZIGZAG[i]
                coeff[z] = CuV3Quant.dequantize(readI16(payload, pos), CuV3Quant.stepOf(z, q, isLuma))
                pos += 2
                i++
            }
            CuDct.inverse(coeff, nAc, rec)
            writeBlock(y, cb, cr, k, rec)
        }
        return true
    }

    // 大端 i16 读取（只用移位与或，无除法、无浮点）。
    private fun readI16(src: ByteArray, pos: Int): Int {
        val raw = ((src[pos].toInt() and 0xFF) shl 8) or (src[pos + 1].toInt() and 0xFF)
        return if (raw >= 0x8000) raw - 0x10000 else raw
    }

    private fun writeBlock(y: ByteArray, cb: ByteArray, cr: ByteArray, k: Int, px: IntArray) {
        val plane = CuBlockGeometry.planeOf(k)
        val dst = when (plane) {
            0 -> y
            1 -> cb
            else -> cr
        }
        val base = CuBlockGeometry.offsetOf(k)
        val stride = CuBlockGeometry.strideOf(plane)
        CuBlockGeometry.requireBlockWindow(plane, base, stride, k, "decodeWrite", false)
        for (yy in 0 until 8) {
            val b = base + yy * stride
            for (xx in 0 until 8) dst[b + xx] = px[yy * 8 + xx].toByte()
        }
    }
}
