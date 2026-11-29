package com.asurtr.cuso4__v1.glasses

import com.asurtr.cuso4__v1.util.GraphemeClusters

/**
 * 屏幕文本的**纯逻辑**：设备短名、预算截断、单行化。
 *
 * P0 只有 1 行文本时定的口径（每行 ≤20、按字素簇截断、超长加 …）在 P1 继续沿用；
 * 每一屏的内容模板在 [GlassesScreenContent]，这里只保留与“怎么截断/怎么缩写”有关的部分。
 */
object GlassesViewCodec {

    /** 每行预算（V2 §5.1）；与 [GlassesTextBudget.LINE] 同值。 */
    const val LINE_BUDGET = 20

    /** 未连接时的“当前设备”占位（用户文案，非技术词）。 */
    const val NO_DEVICE = "未连接"

    /**
     * 设备展示名。
     *
     * · 普通模式：`CUSO4_00000042` → `CUSO4_0042`（V2 附录 C `GlassesDeviceLabelTest`）；
     * · 开发者模式：保留原始广播名（**完整 SN 只在开发者模式出现**，任务文案口径），
     *   仍按 [LINE_BUDGET] 截断，避免异常长名把屏撑破。
     * · 异常名（非 CUSO4 前缀/空）在普通模式按 [LINE_BUDGET] 截断，空名回退 [NO_DEVICE]。
     */
    fun deviceLabel(raw: String?, devMode: Boolean = false): String {
        val name = raw?.trim().orEmpty()
        if (name.isEmpty()) return NO_DEVICE
        return if (devMode) fit(name, LINE_BUDGET) else shortLabel(name)
    }

    /**
     * 设备短名：`CUSO4_00000042` → `CUSO4_0042`（V2 §附录 C `GlassesDeviceLabelTest`）。
     *
     * 异常名（非 CUSO4 前缀/空）按 [LINE_BUDGET] 截断，**绝不拼接毫秒/路径等不稳定内容**。
     */
    fun shortLabel(raw: String?): String {
        val name = raw?.trim().orEmpty()
        if (name.isEmpty()) return NO_DEVICE
        val match = Regex("^CUSO4_0*(\\d+)$").find(name)
        if (match != null) {
            val digits = match.groupValues[1]
            // 4 位足够展示 0~9999；更大的号原样保留，不截断成会撞号的短名
            return "CUSO4_" + if (digits.length <= 4) digits.padStart(4, '0') else digits
        }
        return fit(name, LINE_BUDGET)
    }

    /**
     * 按**字素簇**截断到 [max] 个字，超长时把最后一个字换成 `…`。
     *
     * 不用 `String.length`：代理对/组合 emoji 会被切成半个字。
     */
    fun fit(text: String, max: Int = LINE_BUDGET): String {
        if (max <= 0) return ""
        val clusters = GraphemeClusters.split(text)
        if (clusters.size <= max) return text
        if (max == 1) return "…"
        return clusters.take(max - 1).joinToString("") + "…"
    }

    /** 诊断用：把多行文本压成单行（不改变发屏内容）。 */
    fun oneLine(text: String): String = text.replace('\n', ' ')
}
