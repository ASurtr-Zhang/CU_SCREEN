package com.asurtr.cuso4__v1.glasses.voice

import android.content.Context
import android.util.Log
import com.asurtr.cuso4__v1.BuildConfig
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentLinkedDeque

/**
 * 语音链路诊断（P5a，仅开发者模式）。
 *
 * 隐私红线（DESIGN_眼镜集成_V2 附录 E §6）：
 *  - **绝不接收/打印 PCM、WAV、识别全文**；只记录长度、耗时、模型名、命中唤醒词；
 *  - 唤醒词固定为“紫铜紫铜”，不是用户隐私内容；命令文本只记 `textLen`；
 *  - 默认只在 `BuildConfig.DEBUG` 打开；release 需显式打开独立 prefs 开关（开发者模式）。
 *
 * 与 `GlassesDiag` 分开：P5a 不改 `GlassesSessionController`，避免与首页改造冲突。
 */
class VoiceDiagnostics(context: Context) {

    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS_FILE, Context.MODE_PRIVATE)
    private val lines = ConcurrentLinkedDeque<String>()

    /** 开发者模式开关；调试包始终开，release 仅显式开关打开时记。 */
    var enabled: Boolean
        get() = BuildConfig.DEBUG || prefs.getBoolean(KEY_ENABLED, false)
        set(value) {
            prefs.edit().putBoolean(KEY_ENABLED, value).apply()
        }

    fun logAsr(
        kind: VoiceAsrKind,
        textLen: Int,
        audioMs: Long,
        loadMs: Long,
        decodeMs: Long,
    ) {
        log(
            "asr kind=${kind.modelType} textLen=$textLen audioMs=$audioMs " +
                "loadMs=$loadMs decodeMs=$decodeMs",
        )
    }

    fun logKws(keyword: String, totalMs: Long) {
        // 只允许唤醒词本身，避免未来误传命令文本。
        val safe = if (keyword == VoiceModels.WAKE_PHRASE) keyword else "other"
        log("kws hit=$safe totalMs=$totalMs")
    }

    fun logInstall(firstRun: Boolean, bytes: Long, elapsedMs: Long) {
        log("install firstRun=$firstRun bytes=$bytes elapsedMs=$elapsedMs")
    }

    fun logError(stage: String, error: Throwable) {
        log("error stage=$stage type=${error.javaClass.simpleName}")
    }

    fun log(event: String) {
        if (!enabled) return
        val line = "${stamp()} $event"
        lines.addLast(line)
        while (lines.size > CAPACITY) lines.removeFirst()
        runCatching { Log.i(TAG, line) }
    }

    fun dump(): List<String> = lines.toList()

    fun clear() = lines.clear()

    /** 诊断报告落到 app 私有目录；内容同上，绝无音频/识别全文。 */
    fun writeReport(name: String = "voice_report.txt"): File? = runCatching {
        val dir = File(appContext.filesDir, "voice")
        if (!dir.exists() && !dir.mkdirs()) return null
        val file = File(dir, name)
        file.writeText(
            buildString {
                appendLine("time=${stamp()}")
                appendLine("enabled=$enabled")
                appendLine("wake=${VoiceModels.WAKE_PHRASE}")
                appendLine("kws=${VoiceModels.KWS.id}")
                appendLine("asr=${VoiceModels.ASR.id}")
                dump().forEach { appendLine(it) }
            },
            Charsets.UTF_8,
        )
        file
    }.getOrNull()

    private fun stamp(): String =
        SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date())

    companion object {
        const val TAG = "CUSO4_VOICE"
        const val PREFS_FILE = "voice_diag"
        const val KEY_ENABLED = "enabled"
        const val CAPACITY = 200
    }
}
