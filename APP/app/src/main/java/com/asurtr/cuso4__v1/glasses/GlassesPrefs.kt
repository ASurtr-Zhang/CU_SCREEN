package com.asurtr.cuso4__v1.glasses

import android.content.Context

/** 拍照模式（V2 §7）：单张直生 / 多张入既有图片队列。P1 只显示、不执行。 */
enum class GlassesCaptureMode(val id: String) {
    SINGLE("single"),
    MULTI("multi");

    companion object {
        fun fromId(raw: String?): GlassesCaptureMode? = when (raw?.trim()?.lowercase()) {
            "single", "单张" -> SINGLE
            "multi", "多张" -> MULTI
            else -> null
        }
    }
}

/** 屏内容需要的最小偏好快照（纯数据，便于单测）。 */
data class GlassesPrefsSnapshot(
    val mode: GlassesCaptureMode = GlassesCaptureMode.SINGLE,
    /** P3c：拍完是否立刻生成（默认开，与旧“多张自动生成”行为一致）。 */
    val autoGen: Boolean = true,
)

/**
 * 眼镜自己的偏好（V2 §2.2 C25 `GlassesPrefs`）。
 *
 * 口径：
 *  · **独立 SharedPreferences 文件**，不与手机主设置混在一起；**绝不存 token**；
 *  · `autoGen` 默认 true（拍完立刻生成）、`autoSend` 默认 true（生成成功才发送）、
 *    `allowGlassesSwitch` 默认 false（设备切换只归设备页，REQ §15）；
 *  · P3c 起**没有拍照间隔/生成防抖**预置：拍照无最小间隔，生成由事件串行化。
 */
class GlassesPrefs(context: Context) {

    private val prefs = context.applicationContext
        .getSharedPreferences(FILE_NAME, Context.MODE_PRIVATE)

    var captureMode: GlassesCaptureMode
        get() = GlassesCaptureMode.fromId(prefs.getString(KEY_MODE, null))
            ?: GlassesCaptureMode.SINGLE
        set(value) = prefs.edit().putString(KEY_MODE, value.id).apply()

    /** 允许在眼镜上确认切换设备（默认关；P1 只读，P2 才用）。 */
    var allowGlassesSwitch: Boolean
        get() = prefs.getBoolean(KEY_ALLOW_SWITCH, false)
        set(value) = prefs.edit().putBoolean(KEY_ALLOW_SWITCH, value).apply()

    /**
     * P3c：拍完是否**立刻自动生成**（默认开）。
     *
     *  · 开 ⇒ 单张/多张拍完都立刻生成（多张忙时只保留一条“待生成”，见控制器）；
     *  · 关 ⇒ 只入队/替换，不自动生成；等语音“生成”或图片页手动生成。
     *  · 与 [autoSend] 独立组合；autoSend 仍只对**眼镜触发**且生成成功的结果生效。
     */
    var autoGen: Boolean
        get() = prefs.getBoolean(KEY_AUTO_GEN, true)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_GEN, value).apply()

    /** 自动分发开关（默认开；P3 才用）。 */
    var autoSend: Boolean
        get() = prefs.getBoolean(KEY_AUTO_SEND, true)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_SEND, value).apply()

    // ── P5b：常听 / 熄屏 / 保活 ───────────────────────────────────────────

    /**
     * **常听总开关**（隐私开关，默认开）。
     *
     * 关掉 = 立即 `stopAudioStream` + 释放 KWS/ASR 引擎（用户可在手机卡片一键关闭）；
     * 音频只在本进程内存里处理（不落盘、不进日志），见 `VOICE_P5B_集成记录.md`。
     */
    var listenEnabled: Boolean
        get() = prefs.getBoolean(KEY_LISTEN_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_LISTEN_ENABLED, value).apply()

    /** 自动熄屏开关（默认开；手机端控制，10 s 空闲进熄屏页）。 */
    var autoSleep: Boolean
        get() = prefs.getBoolean(KEY_AUTO_SLEEP, true)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_SLEEP, value).apply()

    /**
     * 熄屏时把眼镜亮度调到最低；这里存**恢复值**（眼镜端没有亮度回报，只能记我们上次看到的）。
     *
     * 首次使用默认 50（CXR-L 文档：室内 30~50 即可）；用户从没在 APP 里调过亮度时，
     * 恢复值就是 50，属于已知取舍（记录在 P5b 文档“遗留”里）。
     */
    var glassesBrightness: Int
        get() = prefs.getInt(KEY_GLASSES_BRIGHTNESS, DEFAULT_GLASSES_BRIGHTNESS)
            .coerceIn(0, 100)
        set(value) = prefs.edit()
            .putInt(KEY_GLASSES_BRIGHTNESS, value.coerceIn(0, 100))
            .apply()

    /**
     * “亮度已被熄屏调低”的**脏标记**：进程在熄屏期间被杀，下次 `Started` 也要把亮度恢复，
     * 否则用户会一直面对一块黑屏（眼镜端亮度是持久设置）。
     */
    var brightnessDimmed: Boolean
        get() = prefs.getBoolean(KEY_BRIGHTNESS_DIMMED, false)
        set(value) = prefs.edit().putBoolean(KEY_BRIGHTNESS_DIMMED, value).apply()

    /** 用户已在设置页确认过“厂商额外设置（自启动/后台运行/锁屏清理）”。 */
    var keepAliveOemAck: Boolean
        get() = prefs.getBoolean(KEY_OEM_ACK, false)
        set(value) = prefs.edit().putBoolean(KEY_OEM_ACK, value).apply()

    /** 首启保活引导只弹一次（避免每次进控制页都打扰）。 */
    var keepAliveGuideShown: Boolean
        get() = prefs.getBoolean(KEY_GUIDE_SHOWN, false)
        set(value) = prefs.edit().putBoolean(KEY_GUIDE_SHOWN, value).apply()

    fun snapshot(): GlassesPrefsSnapshot =
        GlassesPrefsSnapshot(mode = captureMode, autoGen = autoGen)

    companion object {
        const val FILE_NAME = "glasses_prefs"
        const val KEY_MODE = "capture_mode"
        const val KEY_ALLOW_SWITCH = "allow_glasses_switch"
        const val KEY_AUTO_GEN = "auto_gen"
        const val KEY_AUTO_SEND = "auto_send"

        const val KEY_LISTEN_ENABLED = "listen_enabled"
        const val KEY_AUTO_SLEEP = "auto_sleep"
        const val KEY_GLASSES_BRIGHTNESS = "glasses_brightness"
        const val KEY_BRIGHTNESS_DIMMED = "glasses_brightness_dimmed"
        const val KEY_OEM_ACK = "keepalive_oem_ack"
        const val KEY_GUIDE_SHOWN = "keepalive_guide_shown"

        /** 熄屏恢复到该亮度（眼镜端无回报，见 [glassesBrightness]）。 */
        const val DEFAULT_GLASSES_BRIGHTNESS = 50
    }
}
