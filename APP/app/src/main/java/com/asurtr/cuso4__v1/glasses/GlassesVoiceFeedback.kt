package com.asurtr.cuso4__v1.glasses

import androidx.annotation.StringRes
import com.asurtr.cuso4__v1.R
import com.asurtr.cuso4__v1.glasses.voice.VoiceActionResult
import com.asurtr.cuso4__v1.glasses.voice.VoicePrompt

/**
 * 语音链路的**三段状态提示**（P5b 追加，2026-10-21 用户要求）：
 *
 * ```
 * KWS 命中 ──►“正在识别中”（提示页保留到命令态超时，约 11 s）
 *                 ├─ ASR 出字且 P5c 执行成功 ──►“识别成功，已生效”（3 s 后回原屏）
 *                 ├─ ASR 出字但 P5c 未接线   ──►“已识别，下一版执行”
 *                 └─ 超时 / 空文本 / 异常     ──►“识别失败，请重试”
 * ```
 *
 * P5c 追加：真正执行后不再只说一句笼统的“已生效”，而是按动作回显一行
 * （“亮度 50 已生效 / 已暂停 / 正在切换设备 / 确认发送？说确认 …”），
 * 全部来自 `R.string.*`（zh/en 成对、≤20 字、无技术词）。
 *
 * 纯映射（无 Android 依赖），文案都来自 `R.string.*`。
 */
object GlassesVoiceFeedback {

    /**
     * “正在识别中”在提示页上的保留时长。
     *
     * 命令态本身 10 s 无语音就超时；这里多留 1 s，保证“超时”那次提示（识别失败）总能
     * 接上，不会出现“提示先消失、结果页又冒出来”的闪断。
     */
    const val RECOGNIZING_TTL_MS = 11_000L

    /** 一句话回显（资源 + 占位符参数）。 */
    data class Line(@StringRes val res: Int, val args: List<Any> = emptyList())

    /** 唤醒：正在识别中。 */
    @StringRes
    fun recognizingRes(): Int = R.string.glasses_notice_recognizing

    /**
     * 识别完成：`executed=true`（P5c 已执行）⇒“识别成功，已生效”；
     * 否则（P5b 本批）⇒“已识别，下一版执行”。
     */
    @StringRes
    fun successRes(executed: Boolean): Int = if (executed) {
        R.string.glasses_notice_recognized
    } else {
        R.string.glasses_notice_recognized_pending
    }

    /** 超时 / 空文本 / 异常：识别失败，请重试。 */
    @StringRes
    fun failureRes(): Int = R.string.glasses_notice_recognize_failed

    /** P5c：执行结果的**一行回显**（成功/失败都走这里；参数按资源占位符给）。 */
    fun resultLine(result: VoiceActionResult): Line =
        Line(promptRes(result.prompt), result.args)

    /** P5c：澄清/确认/取消/结果共用的文案映射。 */
    fun promptLine(prompt: VoicePrompt): Line = Line(promptRes(prompt))

    @StringRes
    private fun promptRes(prompt: VoicePrompt): Int = when (prompt) {
        VoicePrompt.ASK_BRIGHTNESS -> R.string.glasses_voice_ask_brightness
        VoicePrompt.ASK_DEVICE -> R.string.glasses_voice_ask_device
        VoicePrompt.ASK_ROTATION -> R.string.glasses_voice_ask_rotation
        VoicePrompt.ASK_PLAY_STATE -> R.string.glasses_voice_ask_play_state
        VoicePrompt.ASK_BACKLIGHT -> R.string.glasses_voice_ask_backlight
        VoicePrompt.ASK_TARGET -> R.string.glasses_voice_ask_target
        VoicePrompt.ASK_AGAIN -> R.string.glasses_voice_ask_again

        VoicePrompt.CONFIRM_SEND -> R.string.glasses_voice_confirm_send
        VoicePrompt.CANCELLED -> R.string.glasses_voice_cancelled

        VoicePrompt.DONE_BRIGHTNESS -> R.string.glasses_voice_done_brightness_fmt
        VoicePrompt.DONE_BRIGHTNESS_UP -> R.string.glasses_voice_done_brightness_up
        VoicePrompt.DONE_BRIGHTNESS_DOWN -> R.string.glasses_voice_done_brightness_down
        VoicePrompt.DONE_BACKLIGHT_ON -> R.string.glasses_voice_done_backlight_on
        VoicePrompt.DONE_BACKLIGHT_OFF -> R.string.glasses_voice_done_backlight_off
        VoicePrompt.DONE_ROTATION -> R.string.glasses_voice_done_rotation_fmt
        VoicePrompt.DONE_PAUSE -> R.string.glasses_notice_pause_sent
        VoicePrompt.DONE_RESUME -> R.string.glasses_notice_resume_sent
        VoicePrompt.DONE_SWITCHING -> R.string.glasses_notice_switching
        VoicePrompt.DONE_ALREADY_CURRENT -> R.string.glasses_notice_already_current
        VoicePrompt.DONE_PHOTO -> R.string.glasses_voice_done_photo
        VoicePrompt.DONE_MODE_SINGLE -> R.string.glasses_voice_done_mode_single
        VoicePrompt.DONE_MODE_MULTI -> R.string.glasses_voice_done_mode_multi
        VoicePrompt.DONE_GENERATE -> R.string.glasses_voice_done_generate
        VoicePrompt.DONE_SENDING -> R.string.glasses_voice_done_sending
        VoicePrompt.DONE_SENT -> R.string.glasses_voice_done_sent
        VoicePrompt.DONE_SLEEP -> R.string.glasses_voice_done_sleep
        VoicePrompt.DONE_WAKE -> R.string.glasses_voice_done_wake

        VoicePrompt.STATUS_ONLINE_PLAYING -> R.string.glasses_voice_status_playing_fmt
        VoicePrompt.STATUS_ONLINE_PAUSED -> R.string.glasses_voice_status_paused_fmt
        VoicePrompt.STATUS_OFFLINE -> R.string.glasses_notice_not_connected
        VoicePrompt.STATUS_CONNECTED -> R.string.glasses_voice_status_connected

        VoicePrompt.FAIL_NOT_CONNECTED -> R.string.glasses_notice_not_connected
        VoicePrompt.FAIL_BUSY -> R.string.glasses_voice_fail_busy
        VoicePrompt.FAIL_GENERIC -> R.string.glasses_notice_action_failed
        VoicePrompt.FAIL_NO_FILE -> R.string.glasses_notice_no_file
        VoicePrompt.FAIL_NO_QUEUE -> R.string.glasses_voice_fail_no_queue
        VoicePrompt.FAIL_SEND -> R.string.glasses_voice_fail_send
        VoicePrompt.FAIL_NOT_READY -> R.string.glasses_voice_fail_not_ready
        VoicePrompt.FAIL_CAPTURE -> R.string.glasses_voice_fail_capture
        VoicePrompt.FAIL_ALREADY_RUNNING -> R.string.glasses_voice_fail_already_running
        VoicePrompt.FAIL_NO_PHOTO -> R.string.glasses_voice_fail_no_photo
        VoicePrompt.FAIL_GENERATE -> R.string.glasses_voice_fail_generate
        VoicePrompt.FAIL_ERASE -> R.string.glasses_voice_fail_erase
        VoicePrompt.FAIL_FILE -> R.string.glasses_voice_fail_file
        VoicePrompt.FAIL_SIZE -> R.string.glasses_voice_fail_size
        VoicePrompt.FAIL_LOW_BATTERY -> R.string.glasses_notice_low_battery
        VoicePrompt.FAIL_TRANSFER_BUSY -> R.string.glasses_notice_transfer_busy
        VoicePrompt.FAIL_REMOTE_BUSY -> R.string.glasses_notice_remote_busy
        VoicePrompt.FAIL_SENDING -> R.string.glasses_notice_sending_wait
    }
}
