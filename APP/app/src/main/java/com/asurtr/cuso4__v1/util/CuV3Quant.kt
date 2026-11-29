package com.asurtr.cuso4__v1.util

/**
 * V3（`kind=4`）量化基表与扫描序。
 *
 * ## 为什么可以直接用 JPEG 标准表
 * V3 的 8×8 整数 DCT 输出**自然 DCT 序**系数（`[0]` = DC），而 JPEG 标准量化表（Annex K）
 * 本身就是按自然序排列的 8×8 矩阵 ⇒ **直接照搬，无需重排**。
 * （对照：已删除的 WHT 版本必须"按序率重排"，因为 Hadamard 自然序里 index 1 是最高频；
 * 换 DCT 之后那个坑自然消失。）
 *
 * ## 增益约定
 * [BASE_L]/[BASE_C] 是 JPEG 的表值本身，语义为"`qscale = QSCALE_UNIT(16)` 时该系数的量化步长"。
 * 这要求 DCT 的增益与 JPEG 约定一致（中心化后常数块的 DC = `8 × 均值`）。
 * 若实测增益不一致，只允许通过 [TABLE_SHIFT] 做**整体**缩放修正，不得逐项乱调。
 */
object CuV3Quant {

    /** 亮度基表 = JPEG 亮度表（自然序，8×8 矩阵按行展开）。 */
    val BASE_L = intArrayOf(16, 11, 10, 16, 24, 40, 51, 61, 12, 12, 14, 19, 26, 58, 60, 55, 14, 13, 16, 24, 40, 57, 69, 56, 14, 17, 22, 29, 51, 87, 80, 62, 18, 22, 37, 56, 68, 109, 103, 77, 24, 35, 55, 64, 81, 104, 113, 92, 49, 64, 78, 87, 103, 121, 120, 101, 72, 92, 95, 98, 112, 100, 103, 99)

    /** 色度基表 = JPEG 色度表（自然序）：低频细、高频粗。 */
    val BASE_C = intArrayOf(
        17, 18, 24, 47, 99, 99, 99, 99,
        18, 21, 26, 66, 99, 99, 99, 99,
        24, 26, 56, 99, 99, 99, 99, 99,
        47, 66, 99, 99, 99, 99, 99, 99,
        99, 99, 99, 99, 99, 99, 99, 99,
        99, 99, 99, 99, 99, 99, 99, 99,
        99, 99, 99, 99, 99, 99, 99, 99,
        99, 99, 99, 99, 99, 99, 99, 99,
    )

    /**
     * 标准 JPEG zigzag：`ZIGZAG[i]` = 第 i 个被扫描的**自然序**系数下标。
     * DC（自然序 0）恒为 `ZIGZAG[0]`；AC 截断 `n_ac` 表示"只保留前 n_ac 个 AC"。
     */
    val ZIGZAG = intArrayOf(
        0, 1, 8, 16, 9, 2, 3, 10,
        17, 24, 32, 25, 18, 11, 4, 5,
        12, 19, 26, 33, 40, 48, 41, 34,
        27, 20, 13, 6, 7, 14, 21, 28,
        35, 42, 49, 56, 57, 50, 43, 36,
        29, 22, 15, 23, 30, 37, 44, 51,
        58, 59, 52, 45, 38, 31, 39, 46,
        53, 60, 61, 54, 47, 55, 62, 63,
    )

    /** `step = max(1, (BASE[u] × qscale + 8) >> 4)` 里的单位值。 */
    const val QSCALE_UNIT = 16
    const val QSCALE_MIN = 1
    const val QSCALE_MAX = 255

    /** 逐块档位数（tier0 最细 … tier3 最粗）。 */
    const val TIER_COUNT = 4

    /**
     * 基表整体缩放修正（左移位）。初值 0 = "DCT 增益与 JPEG 约定一致"。
     * 该值必须由 CuDct 的增益实测决定，改动需同时更新 DESIGN 文档与模型常量。
     */
    const val TABLE_SHIFT = 0

    /** 量化步长：`u` 为**自然序**系数下标。 */
    fun stepOf(u: Int, qscale: Int, isLuma: Boolean): Int {
        val base = (if (isLuma) BASE_L[u] else BASE_C[u]) shl TABLE_SHIFT
        val s = (base * qscale + QSCALE_UNIT / 2) shr 4
        return if (s < 1) 1 else s
    }

    /** 前向量化：死区 `step/4`，向零截断。 */
    fun quantize(c: Int, step: Int): Int {
        val dz = step shr 2
        return when {
            c > dz -> (c - dz) / step
            c < -dz -> (c + dz) / step
            else -> 0
        }
    }

    /** 反量化：`level × step`（解码侧唯一的乘法来源）。 */
    fun dequantize(level: Int, step: Int): Int = level * step

    /**
     * 档位表：`tier_q[t] = clamp(round(qscaleBase × 2^(t-1)), 1, 255)`（t = 0..3）。
     * 只让**一个标量** `qscaleBase` 控制码率，档位只是它的倍数 ⇒ 速率搜索仍是 1 维。
     *
     * ⚠ **不要再加"档位软化"这类自由度**: 2026-09-23 用**真实素材**实测过
     * （`tier_q` 从 `(1,1,2,4)` 软化到 `(1,1,1,2)` / `(1,1,1,1)`，即复杂块也用最细步长）——
     * 文件体积只变 **-0.5% ~ +0.1%**（3.58MB → 3.56MB / 4.740MB → 4.746MB）。
     * 原因: 体积由「多少块被判定为变化 × 每块多少系数」决定, 而这两者主要由**内容**而非步长决定;
     * 步长变细只是把同样的系数记得更准, 不产生新的记录。见规范 §5.2.2 结尾。
     */
    fun tierTable(qscaleBase: Int): IntArray {
        val out = IntArray(TIER_COUNT)
        for (t in 0 until TIER_COUNT) {
            val shift = t - 1
            val v = if (shift >= 0) qscaleBase shl shift else (qscaleBase + (1 shl (-shift - 1))) shr (-shift)
            out[t] = v.coerceIn(QSCALE_MIN, QSCALE_MAX)
        }
        return out
    }
}