package com.asurtr.cuso4__v1.util

import android.util.Log
import com.asurtr.cuso4__v1.BuildConfig

/**
 * **文字页预览的耗时探针**（V5.0.2 诊断项）。
 *
 * 为什么需要它：用户报障"滚动模式下切换参数/改文字会卡几秒才看到预览"。
 * 这类问题必须先量再改 —— 端到端延迟 = 防抖等待 + 渲染器构建 + 帧数实测（探针）
 * + 主线程铺图，四段里到底哪一段吃掉了时间，光看代码是猜不准的。
 *
 * ## 口径
 *  · 只在 **debug 构建**打日志（[BuildConfig.DEBUG]）⇒ 发布版零开销；
 *  · 每行都是 `TextPreviewPerf event=xxx k=v k=v`，`adb logcat -s TextPreviewPerf` 直接可读；
 *  · 时间一律毫秒/纳秒整数，不用浮点（便于脚本比对与单测）。
 *
 * ⚠ JVM 单测里 `android.util.Log` 是 "not mocked" 桩 ⇒ 所有写入都包在 try/catch 里：
 * 日志只许是诊断出口，**绝不允许**影响预览/生成（与 `GenerationPulse` 同一约定）。
 */
internal object TextPerf {

    const val TAG = "TextPreviewPerf"

    /** 关闭后所有 [log] 调用立即返回；默认只在 debug 构建打开 */
    @Volatile
    var enabled: Boolean = BuildConfig.DEBUG

    /** 测试替身（App 里为 null ⇒ 走 `Log.d`）；单测可直接收行 */
    @Volatile
    var sink: ((String) -> Unit)? = null

    /** 逐帧 tick 日志的采样间隔（每 N 帧打一行，避免刷爆 logcat） */
    var tickLogEvery: Int = 40

    fun log(event: String, vararg fields: Pair<String, Any?>) {
        if (!enabled) return
        val line = buildString(64) {
            append(event)
            for ((k, v) in fields) append(' ').append(k).append('=').append(v)
        }
        sink?.invoke(line)
        try {
            Log.d(TAG, line)
        } catch (_: Throwable) {
            // 单测里的 android.jar 桩会抛 "not mocked" —— 吞掉
        }
    }
}
