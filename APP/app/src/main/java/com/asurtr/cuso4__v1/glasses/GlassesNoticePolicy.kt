package com.asurtr.cuso4__v1.glasses

import androidx.annotation.StringRes
import com.asurtr.cuso4__v1.R

/**
 * 哪些提示值得**整屏**显示（V2 §5.7：critical/需要用户知道 的结论，3 s 后回上一屏）。
 *
 * 其余（已连接/已恢复/忙/拍照成功…）只走横幅，不打断拍照/列表。
 * 纯映射，便于单测；新增提示时只改这一张表。
 */
object GlassesNoticePolicy {

    /**
     * 整屏提示：低电、生成完成/失败、拍照/链路失败，以及 P3b 自动发送的**失败/跳过结论**
     * （“没连设备/传输中/远控中/文件坏/太大/发送失败”都必须让用户看见，而不只是 3 s 横幅）。
     */
    private val SCREEN_WORTHY: Set<Int> = setOf(
        R.string.glasses_notice_low_battery,
        R.string.glasses_notice_generated_ready,
        R.string.glasses_notice_generate_failed,
        R.string.glasses_photo_failed,
        R.string.glasses_photo_timeout,
        R.string.glasses_error_generic,
        R.string.glasses_connect_failed,
        R.string.glasses_no_response,
        // P3b：自动发送成功/跳过/失败原因
        R.string.glasses_notice_auto_sent,
        R.string.glasses_notice_not_connected,
        R.string.glasses_notice_transfer_busy,
        R.string.glasses_notice_remote_busy,
        R.string.glasses_notice_sending_wait,
        R.string.glasses_notice_no_file,
        R.string.glasses_notice_file_broken,
        R.string.glasses_notice_file_too_big,
        R.string.glasses_notice_send_failed,
        R.string.glasses_notice_erase_failed,
    )

    fun demandsScreen(@StringRes res: Int): Boolean = res in SCREEN_WORTHY
}
