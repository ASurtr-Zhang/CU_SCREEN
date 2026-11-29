package com.asurtr.cuso4__v1.glasses

import android.content.Context
import com.asurtr.cuso4__v1.R
import com.rokid.cxr.session.CxrSession

/**
 * CUSTOM_VIEW 渲染器（P1：13 节点、6 屏、1 Hz 增量）。
 *
 * 约束（V2 §5.1/§5.9）：
 *  · 视图**只在 `connect()` 时**由 `SessionConfig.viewData` 打开一次；公开 API 没有
 *    `customViewOpen/Close`，所以 [open] 只是“允许推送 + 立即补一帧”，[close] 是
 *    “尽力清空 + 停止推送”，真正关屏由 `session.close()` 完成；
 *  · 运行时只发 `customViewUpdate` **已有 id**，不增删节点；
 *  · 内容不变**不发**（1 Hz tick / 设备事实变化都走 [render] 的 diff）；
 *  · 切屏 / `Resumed` 用 `full=true` 整屏重发；
 *  · `Paused` 停发；失败只记 `SessionErrorCode`（不记 SDK message、不重试风暴）。
 *
 * 线程：全部主线程调用。
 */
class GlassesScreenRenderer internal constructor(
    private val diag: GlassesDiag,
    private val context: Context,
) {

    private var session: CxrSession? = null
    private var opened = false
    private var suspended = false
    private var lastTexts: Map<String, String> = emptyMap()

    /** `connect()` 前取一次：13 节点固定树 + “正在连接/请稍候”。 */
    fun initialViewData(): String = GlassesViewJson.initialViewData(
        mapOf(
            GlassesViewJson.NODE_TITLE to context.getString(R.string.glasses_title_connecting),
            GlassesViewJson.NODE_SUBTITLE to context.getString(R.string.glasses_subtitle_press),
            GlassesViewJson.NODE_FOOTER to context.getString(R.string.glasses_footer_connecting),
        )
    )

    fun attach(session: CxrSession) {
        this.session = session
    }

    /** 会话 Started：允许推送；首帧由控制器随后 [render]（`full=true`）。 */
    fun open() {
        opened = true
        suspended = false
        lastTexts = emptyMap()
    }

    /** Paused/Terminating：停发（不丢上次内容；恢复时整屏重发）。 */
    fun suspend() {
        suspended = true
    }

    /** Resumed：允许推送并把 diff 基线清空（下一帧整屏重发）。 */
    fun resume() {
        if (!opened) return
        suspended = false
        lastTexts = emptyMap()
    }

    /**
     * 渲染一帧。
     *
     * @param full true = 整屏 12 个文本节点都发（切屏/恢复/验收）；false = 只发变化行
     */
    fun render(state: GlassesUiState, full: Boolean = false) {
        val s = session ?: return
        if (!opened || suspended) return
        val next = state.renderedTexts { it.resolve(context) }
        val json = GlassesViewJson.updates(lastTexts, next, full) ?: return
        val result = runCatching { s.customViewUpdate(json) }
            .getOrElse { t ->
                diag.log("RENDER", "customViewUpdate threw: ${t.javaClass.simpleName}")
                return
            }
        if (result.isSuccess) {
            lastTexts = next
            diag.log(
                "RENDER",
                "screen=${state.screen.id} nodes=${GlassesViewJson.CONTENT_IDS.size} " +
                    "bytes=${json.length} full=$full"
            )
        } else {
            // 只记错误码，不记 SDK message；3007/3002 由控制器状态收敛，不在这里重试
            diag.log("RENDER", "customViewUpdate failed: ${result.code.name}(${result.code.code})")
        }
    }

    /** 尽力清空后停止推送（只在 Started 调 `customViewUpdate`）。 */
    fun close() {
        val s = session
        if (s != null && opened) {
            val empty = GlassesViewJson.updates(lastTexts, emptyMap(), full = true)
            if (empty != null) {
                runCatching { s.customViewUpdate(empty) }
                    .onFailure { diag.log("RENDER", "clear failed: ${it.javaClass.simpleName}") }
            }
        }
        opened = false
        suspended = false
        lastTexts = emptyMap()
    }

    fun detach() {
        session = null
        opened = false
        suspended = false
        lastTexts = emptyMap()
    }

    /** 诊断用：最近一次成功发屏的文本（不含 token）。 */
    fun lastRenderedText(): String? =
        if (lastTexts.isEmpty()) null else lastTexts.entries.joinToString(" | ") { "${it.key}=${it.value}" }
}
