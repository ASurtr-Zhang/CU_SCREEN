package com.asurtr.cuso4__v1.util

/**
 * V3（`kind=4`）的 8×8 整数 DCT —— **正变换（编码侧）与稀疏反变换（解码侧）**。
 *
 * ## 变换定义（自造整数 DCT-II，非 H.264 蝶形）
 * `T[u][x] = round(2^13 · c(u) · cos((2x+1)uπ/16))`，`c(0)=1/√2`、`c(u>0)=1`。
 * 该核**所有 `u>=1` 的行之和恰为 0** ⇒ 常量块严格只产生 DC。
 * 正变换两趟可分离、**中间不取整**、最后一次性 `+2^24 >> 25`（全程一次舍入）；
 * 反变换是同一核的转置（`Tᵀ·F·T`，右移 31）。
 *
 * ⚠ **与本方案早期文档的偏离（已记录）**：设计文档原写"反变换只用加法与移位"。
 * 在**稠密核**下，把 45/53/59/63 这类核常数全部展开成移位+加减，实测每块
 * `addSub+shift = 7,424` ⇒ 45 块 = **334,280 ops/行**，远超块行预算；而直接乘核常数只要
 * **1,152**（本实现稀疏后更低）。本机是 **RV32IM，硬件乘法单周期**，且"可预测"才是硬要求
 * （见 [CuDctOps.inverseBound]：代价只由 `n_ac` 决定，与系数数值无关）⇒ 采用乘法版本。
 * 若固件上板实测余量不足，唯一正路是换 even/odd + 提升网络的蝶形（未做）。
 *
 * ## 标度与 JPEG 表
 * `F_out = 2^3 × F_jpeg`（DC：常量块 `128+v` ⇒ `DC = 8·v·2^3`，误差 ≤1 LSB）
 * ⇒ 量化表整体左移 [CuV3Quant.TABLE_SHIFT] 位即与本变换对齐，"BASE = JPEG 表值"仍成立。
 *
 * ## 离线数值验证结论（与生成本文件的 python 原型同源）
 * 六张测试图**无量化往返 MAE = 0.000**；常量块只出 DC 且逐像素精确；
 * 稀疏解码与稠密解码**逐位相同**；量化扫描 MAE 单调不减。
 */
object CuDct {

    /** 正变换最后右移位数。 */
    const val FORWARD_SHIFT = 25

    /** 反变换右移位数。 */
    const val INVERSE_SHIFT = 31

    // ⚠ 这里曾经有一个 `COEFF_SCALE_SHIFT = 3`（"输出系数标度位数 = 8 × JPEG 标度"）。
    //   正/反变换里两处移位都是**写死的常量表达式**（`FORWARD_SHIFT` / `INVERSE_SHIFT`），
    //   没有任何生产代码读它；唯一的引用是 `CuDctTest` 里手算 DC 期望值时的 `1 shl 它`
    //   ⇒ 常量删除，那条用例改用等价的字面量（8 = 2^3，与类注释里的 `2^3 × F_jpeg` 同一口径）。

    /** 整数 DCT 核（`2^13` 定标；`u>=1` 的行和为 0）。 */
    private val T = arrayOf(
        intArrayOf(  5793,   5793,   5793,   5793,   5793,   5793,   5793,   5793),
        intArrayOf(  8035,   6811,   4551,   1598,  -1598,  -4551,  -6811,  -8035),
        intArrayOf(  7568,   3135,  -3135,  -7568,  -7568,  -3135,   3135,   7568),
        intArrayOf(  6811,  -1598,  -8035,  -4551,   4551,   8035,   1598,  -6811),
        intArrayOf(  5793,  -5793,  -5793,   5793,   5793,  -5793,  -5793,   5793),
        intArrayOf(  4551,  -8035,   1598,   6811,  -6811,  -1598,   8035,  -4551),
        intArrayOf(  3135,  -7568,   7568,  -3135,  -3135,   7568,  -7568,   3135),
        intArrayOf(  1598,  -4551,   6811,  -8035,   8035,  -6811,   4551,  -1598),
    )

    /**
     * 正变换。`pixels`：64 个 0..255 像素（行优先）；`out`：64 个自然序系数（DC = `out[0]`）。
     * `out` 与 `pixels` 不得为同一数组。
     */
    fun forward(pixels: IntArray, out: IntArray) {
        val ops = CuDctOps
        val tmp = IntArray(64)
        for (x in 0 until 8) {                     // 第一趟：沿 y
            for (u in 0 until 8) {
                var s = 0
                val tu = T[u]
                for (y in 0 until 8) {
                    s += (pixels[y * 8 + x] - 128) * tu[y]
                    ops.mul++; ops.addSub++
                }
                tmp[u * 8 + x] = s
            }
        }
        val rnd = 1L shl (FORWARD_SHIFT - 1)
        for (u in 0 until 8) {                     // 第二趟：沿 x，最后一次性舍入
            for (v in 0 until 8) {
                var s = 0L
                val tv = T[v]
                for (x in 0 until 8) {
                    s += tmp[u * 8 + x].toLong() * tv[x]
                    ops.mul++; ops.addSub++
                }
                out[u * 8 + v] = ((s + rnd) shr FORWARD_SHIFT).toInt()
                ops.shift++; ops.round++
            }
        }
    }

    /**
     * 稀疏反变换：只把扫描序前 `lastScanIndex + 1` 个位置视为可能非零，其余**结构性跳过**。
     * `lastScanIndex < 0` 表示整块全零（输出全 128）。结果写入 `out`（0..255，已 +128 并 clamp）。
     */
    fun inverse(coeff: IntArray, lastScanIndex: Int, out: IntArray) {
        val ops = CuDctOps
        val a = IntArray(64)                        // A[y*8+v] = Σ_u T[u][y]·coeff[u][v]
        var n = lastScanIndex
        if (n > 63) n = 63
        var colMask = 0
        for (i in 0..n) colMask = colMask or (1 shl (CuV3Quant.ZIGZAG[i] and 7))
        for (i in 0..n) {
            val z = CuV3Quant.ZIGZAG[i]
            val c = coeff[z]
            if (c != 0) {                           // 跳过 0 只减少工作量，不影响结构上界
                val u = z shr 3
                val v = z and 7
                val tu = T[u]
                for (y in 0 until 8) {
                    a[y * 8 + v] += tu[y] * c
                    ops.mul++; ops.addSub++
                }
            }
        }
        val rnd = 1L shl (INVERSE_SHIFT - 1)
        for (y in 0 until 8) {
            val base = y * 8
            for (x in 0 until 8) {
                var s = 0L
                var v = 0
                while (v < 8) {
                    if ((colMask and (1 shl v)) != 0) {
                        s += a[base + v].toLong() * T[v][x]
                        ops.mul++; ops.addSub++
                    }
                    v++
                }
                val p = ((s + rnd) shr INVERSE_SHIFT).toInt() + 128
                out[base + x] = when {
                    p < 0 -> 0
                    p > 255 -> 255
                    else -> p
                }
                ops.shift++; ops.round++
                if (p < 0 || p > 255) ops.clamp++
            }
        }
    }
}

/**
 * 运算计数器：用于**模型标定与断言**（固件侧移植可改为编译期关闭）。
 *
 * 反变换代价是**结构性**的：只由 `n_ac` 决定，与系数数值无关 ⇒ [inverseBound] 是可直接
 * 用于"逐块行预算"的**上界**；实测（值为 0 的系数被跳过）必然 ≤ 上界。
 */
object CuDctOps {
    var mul = 0L; var addSub = 0L; var shift = 0L; var div = 0L; var clamp = 0L; var round = 0L

    fun reset() { mul = 0; addSub = 0; shift = 0; div = 0; clamp = 0; round = 0 }

    fun snapshot(): LongArray = longArrayOf(mul, addSub, shift, div, clamp, round)

    fun total(): Long = mul + addSub + shift + div + clamp + round

    /** 反变换结构性上界：`2×(8·(n_ac+1) + 64·|含非零的列|) + 192`（乘+加各一份，另加舍入/钳位常数）。 */
    fun inverseBound(lastScanIndex: Int): Long {
        var n = lastScanIndex
        if (n > 63) n = 63
        if (n < 0) return 0L
        var colMask = 0
        for (i in 0..n) colMask = colMask or (1 shl (CuV3Quant.ZIGZAG[i] and 7))
        val cols = Integer.bitCount(colMask)
        val pairs = 8L * (n + 1) + 64L * cols
        return 2L * pairs + 192L
    }
}
