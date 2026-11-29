package com.asurtr.cuso4__v1.glasses

/**
 * 一屏的**完整内容模型**（13 节点里可变的 12 个文本）。
 *
 * 纯数据、无 Android 依赖；渲染器负责：
 *  1. 用 `Context.getString` 把 [GlassesText] 解析成字符串；
 *  2. 按 [GlassesTextBudget] 截断（每行单行、≤预算）；
 *  3. 与上一帧做 diff，只发变化节点（`GlassesViewJson.updates`）。
 *
 * 单测可以完全不碰 Android：用 `strings.xml` 的真实文案作为 resolve 输入，
 * 断言每屏 13 节点、每行 ≤20 字、0 ImageView、无技术词。
 */
data class GlassesUiState(
    val screen: GlassesScreen,
    val title: GlassesText,
    val subtitle: GlassesText? = null,
    val banner: GlassesText? = null,
    val lines: List<GlassesText?> = List(LINE_COUNT) { null },
    val footer: GlassesText,
) {

    init {
        require(lines.size == LINE_COUNT) { "lines 必须是 $LINE_COUNT 行，实际 ${lines.size}" }
    }

    /**
     * 解析成 `id → 文本`（12 个节点，顺序固定），并逐节点套字数预算。
     *
     * 空/缺省节点输出空串（发屏时清空该行，不隐藏节点，V2 §5.9）。
     */
    fun renderedTexts(resolve: (GlassesText) -> String): LinkedHashMap<String, String> {
        val out = LinkedHashMap<String, String>(GlassesViewJson.CONTENT_IDS.size)
        for (id in GlassesViewJson.CONTENT_IDS) {
            val text = when (id) {
                GlassesViewJson.NODE_TITLE -> resolve(title)
                GlassesViewJson.NODE_SUBTITLE -> subtitle?.let(resolve)
                GlassesViewJson.NODE_BANNER -> banner?.let(resolve)
                GlassesViewJson.NODE_FOOTER -> resolve(footer)
                else -> lines[GlassesViewJson.LINE_IDS.indexOf(id)]?.let(resolve)
            }.orEmpty()
            out[id] = GlassesViewCodec.fit(text, GlassesTextBudget.forNode(id))
        }
        return out
    }

    companion object {
        const val LINE_COUNT = 8
    }
}
