package com.asurtr.cuso4__v1.util

/**
 * **字素簇（extended grapheme cluster）切分** —— 纯 Kotlin、零 Android 依赖、JVM 可直接单测。
 *
 * ## 为什么需要它
 * 文字功能有两处必须按"一个字"推进：
 *   · **逐字出现**动画（每帧多画一个簇）；
 *   · 超长单行的**分块绘制**（chunk 边界不能把簇切开，否则那一帧的连字/emoji 会画坏）。
 * 而 `String.length` 数的是 **UTF-16 码元**：`"👨‍👩‍👧‍👦".length` 是 11，取 `[0]` 得到的是半个代理对。
 *
 * ## 覆盖范围（UAX #29 的**实用子集**——明确写出来，免得被当成完整实现）
 *
 * | 情形 | 例子 | 处理 |
 * |---|---|---|
 * | 代理对 | `😀`（U+1F600） | 一个码点 = 一簇（`codePointAt` + `charCount` 走位） |
 * | 组合记号 | `e` + U+0301 | 与前一码点同簇（Unicode 类别 Mn/Mc/Me） |
 * | 变体选择符 | U+FE0F、U+E0100..E01EF | 同簇 |
 * | ZWJ 序列 | `👨‍👩‍👧‍👦` | ZWJ 本身与其后**一个**码点都并入当前簇 |
 * | 肤色修饰 | `👍🏽` | 同簇 |
 * | 区域指示符（旗帜） | `🇨🇳` | **成对**：只有"当前簇里已吃进奇数个"时才并入 |
 * | 标签序列 | 🏴 + tag 字符（U+E0020..E007F） | 同簇 |
 * | 键帽 | `1️⃣` | U+20E3 同簇 |
 * | 谚文 jamo | L+V+T | V 并入 L、T 并入 V |
 * | CRLF | `\r\n` | 同簇 |
 *
 * **已知不覆盖**（差异后果只是"逐字出现"的节奏、不影响排版与位流）：
 * 印地语等**跨簇元音符号**的复杂连写、以及 UAX #29 里少数冷门规则。
 * 需要完整实现时把本对象换成 `android.icu.text.BreakIterator` 即可 ——
 * 调用方只依赖 [split] 的签名（见 [TextTimeline] 的用法）。
 */
object GraphemeClusters {

    private const val ZWJ = 0x200D
    private const val KEYCAP = 0x20E3
    private const val CR = 0x0D
    private const val LF = 0x0A

    /**
     * 切成一簇一个字符串，**顺序拼接必然等于原串**（这条不变式有专门用例守着）。
     *
     * 空串 ⇒ 空列表（不是 `[""]`：调用方按"有几个字"用，空串就是 0 个字）。
     */
    fun split(text: String): List<String> {
        if (text.isEmpty()) return emptyList()
        val out = ArrayList<String>(text.length)
        var clusterStart = 0
        var i = 0
        var prev = -1
        /** 前一个码点是 ZWJ ⇒ 下一个码点无条件并入（emoji 序列 / 连写） */
        var prevZwj = false
        /** 当前簇里连续吃进的区域指示符个数（奇数才允许再并入一个 ⇒ 两两成对） */
        var regionalRun = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            val extends = prev >= 0 && extendsPrevious(prev, cp, regionalRun, prevZwj)
            if (extends) {
                regionalRun = if (isRegionalIndicator(cp)) regionalRun + 1 else 0
            } else {
                if (i > clusterStart) out.add(text.substring(clusterStart, i))
                clusterStart = i
                regionalRun = if (isRegionalIndicator(cp)) 1 else 0
            }
            prev = cp
            prevZwj = cp == ZWJ
            i += Character.charCount(cp)
        }
        if (clusterStart < text.length) out.add(text.substring(clusterStart))
        return out
    }

    /** "有几个字"（= 簇数）。逐字出现与 1000 字上限都用它，不用 `String.length`。 */
    fun count(text: String): Int = split(text).size

    private fun extendsPrevious(prev: Int, cp: Int, regionalRun: Int, prevZwj: Boolean): Boolean {
        if (prevZwj) return true
        if (cp == ZWJ) return true
        if (prev == CR && cp == LF) return true
        if (isCombiningMark(cp)) return true
        if (isVariationSelector(cp)) return true
        if (isEmojiModifier(cp)) return true
        if (isTagChar(cp)) return true
        if (cp == KEYCAP) return true
        if (isRegionalIndicator(cp) && isRegionalIndicator(prev) && regionalRun % 2 == 1) return true
        if (isHangulV(cp) && isHangulL(prev)) return true
        if (isHangulT(cp) && isHangulV(prev)) return true
        return false
    }

    private fun isCombiningMark(cp: Int): Boolean = when (Character.getType(cp)) {
        Character.NON_SPACING_MARK.toInt(),
        Character.COMBINING_SPACING_MARK.toInt(),
        Character.ENCLOSING_MARK.toInt() -> true
        else -> false
    }

    private fun isVariationSelector(cp: Int): Boolean =
        cp in 0xFE00..0xFE0F || cp in 0xE0100..0xE01EF

    private fun isEmojiModifier(cp: Int): Boolean = cp in 0x1F3FB..0x1F3FF

    private fun isTagChar(cp: Int): Boolean = cp in 0xE0020..0xE007F

    private fun isRegionalIndicator(cp: Int): Boolean = cp in 0x1F1E6..0x1F1FF

    private fun isHangulL(cp: Int): Boolean = cp in 0x1100..0x115F || cp in 0xA960..0xA97C

    private fun isHangulV(cp: Int): Boolean = cp in 0x1160..0x11A7 || cp in 0xD7B0..0xD7C6

    private fun isHangulT(cp: Int): Boolean = cp in 0x11A8..0x11FF || cp in 0xD7CB..0xD7FB
}
