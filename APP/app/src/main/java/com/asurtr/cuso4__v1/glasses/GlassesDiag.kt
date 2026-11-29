package com.asurtr.cuso4__v1.glasses

import android.content.Context
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentLinkedDeque

/**
 * 眼镜链路的**开发者诊断环**（V2 §2.2 C26 / §9.3）。
 *
 * 规则：
 *  · 只记状态迁移、耗时、`SessionErrorCode`、`CloseReason`、回调事件、探测结果；
 *  · **绝不接收/打印 token**（`GlassesAuthPort` 不把 token 传进来）；
 *  · 环容量 200 行，`dump()` 只给开发者模式/诊断文件；
 *  · 落盘前再跑一次 [sanitize]（防御性：即使将来误传了 `token=...` 也会被替换）。
 *
 * P0 还没有“眼镜”卡片，因此诊断环同时写 logcat（tag [TAG]）并可由
 * `filesDir/glasses/p0_report.txt` 取出；P1 再接 `dev_` 界面。
 */
class GlassesDiag {

    private val lines = ConcurrentLinkedDeque<String>()

    fun log(tag: String, message: String) {
        val line = "${stamp()} [$tag] $message"
        lines.addLast(line)
        while (lines.size > CAPACITY) lines.removeFirst()
        // JVM 单测里 android.util.Log 是抛 Stub! 的桩；诊断不能因为“没有 logcat”而中断。
        runCatching { Log.i(TAG, line) }
    }

    fun dump(): List<String> = lines.toList()

    fun clear() = lines.clear()

    /** 诊断文件写到 app 私有目录：`filesDir/glasses/p0_report.txt`（可 `run-as` 取出）。 */
    fun writeReport(context: Context, title: String, body: String) {
        runCatching {
            val dir = File(context.filesDir, "glasses")
            if (!dir.exists() && !dir.mkdirs()) return@runCatching
            val text = buildString {
                appendLine("time=${SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date())}")
                appendLine("title=$title")
                appendLine("== diag ==")
                dump().forEach { appendLine(sanitize(it)) }
                appendLine("== body ==")
                appendLine(sanitize(body))
            }
            File(dir, REPORT_NAME).writeText(text)
            runCatching { Log.i(TAG, "report written: ${File(dir, REPORT_NAME).absolutePath}") }
        }.onFailure { runCatching { Log.w(TAG, "report write failed: ${it.javaClass.simpleName}") } }
    }

    /**
     * P1 逐屏验收：把一屏的 `getCurrentCustomViewData()` 追加到
     * `filesDir/glasses/p1_screens.txt`（可 `run-as` 取出）。
     *
     * 与 [writeReport] 的区别：报告每次覆盖，这里**追加**多屏块；同样走 [sanitize]。
     */
    fun appendScreenDump(context: Context, screen: String, body: String) {
        runCatching {
            val dir = File(context.filesDir, "glasses")
            if (!dir.exists() && !dir.mkdirs()) return@runCatching
            val file = File(dir, SCREEN_DUMP_NAME)
            file.appendText(
                buildString {
                    appendLine("===== screen=$screen time=${stamp()} =====")
                    appendLine(sanitize(body))
                }
            )
        }.onFailure { runCatching { Log.w(TAG, "screen dump failed: ${it.javaClass.simpleName}") } }
    }

    private fun stamp(): String =
        SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date())

    companion object {
        const val TAG = "CUSO4_GLASSES"
        const val CAPACITY = 200
        const val REPORT_NAME = "p0_report.txt"

        /** P1 逐屏 dump（追加写；每屏一块，含 getCurrentCustomViewData 原文）。 */
        const val SCREEN_DUMP_NAME = "p1_screens.txt"

        private val TOKEN_PATTERNS = listOf(
            Regex("(?i)(token\\s*[=:]\\s*)\\S+"),
            Regex("(?i)(bearer\\s+)\\S+"),
            Regex("(?i)(auth_token\\s*[=:]\\s*)\\S+"),
        )

        /**
         * 防御性脱敏：诊断/报告里出现 `token=...`、`Bearer ...` 时替换值。
         *
         * 这不是“允许记 token”的接口 —— 只是最后一道保险（V2 §9.3）。
         */
        fun sanitize(text: String): String {
            var out = text
            for (pattern in TOKEN_PATTERNS) {
                out = pattern.replace(out) { match ->
                    match.groupValues[1] + "<redacted>"
                }
            }
            return out
        }
    }
}
