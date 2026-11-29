package com.asurtr.cuso4__v1.glasses

import org.json.JSONArray
import org.json.JSONObject

/**
 * CUSTOM_VIEW 的 JSON 编码（P1：固定 13 节点树）。
 *
 * 硬约束（V2 §5.1/§5.2）：
 *  · **13 个固定节点** = `LinearLayout(root)` + 12 个 `TextView`
 *    （`title` / `subtitle` / `banner` / `line1..line8` / `footer`），**0 个 ImageView、0 图标**；
 *  · `viewData` 只在 `connect()` 时上传一次；运行时只 `customViewUpdate` **已有 id**，不增删节点；
 *  · **compact 单行 JSON**（多行缩进曾导致 `customView_open` 静默失败）；
 *  · `id` 放在 `props` 内（与 Sample 一致）；颜色 `#AARRGGBB`，黑底；不传 `viewIconData`；
 *  · `updates()` 只发**内容变化**的 id（切屏/重发传 `full=true`），一次一个数组。
 *
 * 这里用 `org.json` 生成而不是手拼字符串：转义（引号/反斜杠/换行）由库负责；
 * JVM 单测用 `testImplementation(libs.org.json)` 的真解析器验证。
 */
object GlassesViewJson {

    const val NODE_TITLE = "title"
    const val NODE_SUBTITLE = "subtitle"
    const val NODE_BANNER = "banner"
    const val NODE_FOOTER = "footer"

    /** 8 行正文的固定 id（顺序即布局位，V2 §5.2）。 */
    val LINE_IDS: List<String> = (1..8).map { "line$it" }

    /** 运行时可更新的 12 个文本节点（根节点不可更新）。 */
    val CONTENT_IDS: List<String> =
        listOf(NODE_TITLE, NODE_SUBTITLE, NODE_BANNER) + LINE_IDS + listOf(NODE_FOOTER)

    /** 全树 13 个节点（含根）。 */
    val ALL_NODE_IDS: List<String> = listOf(ROOT_ID) + CONTENT_IDS

    private const val ROOT_ID = "root"
    private const val BG_BLACK = "#FF000000"
    private const val GREEN = "#FF00FF00"
    private const val WHITE = "#FFFFFFFF"

    /**
     * `connect()` 时上传一次的初始 `viewData`。
     *
     * 文本来自 [texts]（id → 已解析文案）；缺省为空串。初始屏固定为：
     * title=正在连接 / subtitle=请稍候 / footer=请稍候（由控制器传入）。
     */
    fun initialViewData(texts: Map<String, String> = emptyMap()): String {
        val rootProps = JSONObject()
            .put("id", ROOT_ID)
            .put("layout_width", "match_parent")
            .put("layout_height", "match_parent")
            .put("orientation", "vertical")
            .put("backgroundColor", BG_BLACK)
            .put("padding", "10")

        val children = JSONArray()
        children.put(textNode(NODE_TITLE, texts, "20sp", GREEN, bold = true, line = false))
        children.put(textNode(NODE_SUBTITLE, texts, "14sp", WHITE, bold = false, line = false))
        children.put(textNode(NODE_BANNER, texts, "15sp", WHITE, bold = true, line = false))
        LINE_IDS.forEach { id ->
            children.put(textNode(id, texts, "16sp", GREEN, bold = false, line = true))
        }
        children.put(textNode(NODE_FOOTER, texts, "13sp", WHITE, bold = false, line = false))

        return JSONObject()
            .put("type", "LinearLayout")
            .put("props", rootProps)
            .put("children", children)
            .toString()
    }

    /**
     * 增量更新数组；无变化返回 `null`（调用方据此**不发** `customViewUpdate`）。
     *
     * @param previous 上次成功发屏的 12 个文本
     * @param next 本次应显示的 12 个文本
     * @param full true = 整屏重发（切屏 / Resumed / 手工验收），false = 只发变化行
     */
    fun updates(
        previous: Map<String, String>,
        next: Map<String, String>,
        full: Boolean = false,
    ): String? {
        val changed = CONTENT_IDS.filter { id ->
            full || previous[id].orEmpty() != next[id].orEmpty()
        }
        if (changed.isEmpty()) return null
        val array = JSONArray()
        for (id in changed) {
            array.put(
                JSONObject()
                    .put("action", "update")
                    .put("id", id)
                    .put(
                        "props",
                        JSONObject().put("text", next[id].orEmpty())
                    )
            )
        }
        return array.toString()
    }

    /** 诊断/单测用：节点总数（根 + 12 个文本；P1 恒为 13）。 */
    fun nodeCount(viewDataJson: String): Int =
        runCatching {
            1 + JSONObject(viewDataJson).getJSONArray("children").length()
        }.getOrDefault(-1)

    /** 诊断/单测用：子节点 id 顺序（不含根）。 */
    fun childIds(viewDataJson: String): List<String> = runCatching {
        val array = JSONObject(viewDataJson).getJSONArray("children")
        (0 until array.length()).map { index ->
            array.getJSONObject(index).getJSONObject("props").getString("id")
        }
    }.getOrDefault(emptyList())

    private fun textNode(
        id: String,
        texts: Map<String, String>,
        textSize: String,
        color: String,
        bold: Boolean,
        line: Boolean,
    ): JSONObject {
        val props = JSONObject()
            .put("id", id)
            .put("layout_width", "match_parent")
            .put("layout_height", "wrap_content")
            .put("text", texts[id].orEmpty())
            .put("textSize", textSize)
            .put("textColor", color)
        if (bold) props.put("textStyle", "bold")
        if (line) props.put("marginBottom", "1dp")
        return JSONObject().put("type", "TextView").put("props", props)
    }
}
