package com.asurtr.cuso4__v1.glasses

/**
 * 每个节点的**上屏字数预算**（V2 §5.1 / §13）。
 *
 * 口径：title ≤12、subtitle ≤18、banner ≤20、line ≤20、footer ≤20（标点算 1 字）。
 * 640×480 下 8 行正文不溢出；超长由 [GlassesViewCodec.fit] 按字素簇截断并补 `…`。
 *
 * 这是纯常量，单测直接断言；不随开发者模式放宽（开发者模式只影响“是否显示完整 SN”，
 * 不影响行预算，避免把屏撑破）。
 */
object GlassesTextBudget {

    const val TITLE = 12
    const val SUBTITLE = 18
    const val BANNER = 20
    const val LINE = 20
    const val FOOTER = 20

    fun forNode(id: String): Int = when (id) {
        GlassesViewJson.NODE_TITLE -> TITLE
        GlassesViewJson.NODE_SUBTITLE -> SUBTITLE
        GlassesViewJson.NODE_BANNER -> BANNER
        GlassesViewJson.NODE_FOOTER -> FOOTER
        else -> LINE
    }
}
