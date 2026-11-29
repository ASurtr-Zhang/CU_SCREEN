package com.asurtr.cuso4__v1.glasses

import com.asurtr.cuso4__v1.R
import com.rokid.cxr.session.CloseReason
import com.rokid.cxr.session.SessionErrorCode

/**
 * SDK 错误码/关闭原因 → 用户短提示 + 诊断阻断原因（V2 §4.4）。
 *
 * 口径：
 *  · 用户文案一律走 `R.string.glasses_*`，中 ≤20 字、无技术词；
 *  · 错误码/原因只进 [GlassesNotice.devDetail]（开发者模式才显示）；
 *  · 这里不拼任何 SDK `message`（可能含账号/链路细节）。
 */
object GlassesErrorMapper {

    fun blockerFor(code: SessionErrorCode?): GlassesBlocker = when (code) {
        SessionErrorCode.NOT_AUTHENTICATED,
        SessionErrorCode.TOKEN_EXPIRED -> GlassesBlocker.NeedAuthorization

        SessionErrorCode.ROKID_APP_NOT_INSTALLED -> GlassesBlocker.NotInstalled
        SessionErrorCode.ROKID_APP_VERSION_LOW -> GlassesBlocker.VersionTooLow

        SessionErrorCode.LINK_NOT_READY,
        SessionErrorCode.BT_NOT_CONNECTED -> GlassesBlocker.AiAppNotConnected

        SessionErrorCode.LINK_LOST,
        SessionErrorCode.LINK_TIMEOUT -> GlassesBlocker.LinkNotReady

        else -> GlassesBlocker.Failed(code)
    }

    fun blockerFor(reason: CloseReason): GlassesBlocker = when (reason) {
        CloseReason.CHAIN_TORN,
        CloseReason.LINK_LOST,
        CloseReason.FATAL_ERROR -> GlassesBlocker.LinkNotReady

        CloseReason.CONNECT_FAILED -> GlassesBlocker.Failed(null)
        CloseReason.USER_CLOSED,
        CloseReason.GLASSES_EXIT -> GlassesBlocker.Failed(null)
    }

    fun noticeFor(code: SessionErrorCode?): GlassesNotice = GlassesNotice(
        textRes = when (code) {
            SessionErrorCode.NOT_AUTHENTICATED,
            SessionErrorCode.TOKEN_EXPIRED -> R.string.glasses_link_lost

            SessionErrorCode.ROKID_APP_NOT_INSTALLED -> R.string.glasses_ai_missing
            SessionErrorCode.ROKID_APP_VERSION_LOW -> R.string.glasses_ai_outdated

            SessionErrorCode.LINK_NOT_READY,
            SessionErrorCode.BT_NOT_CONNECTED -> R.string.glasses_ai_not_connected

            SessionErrorCode.LINK_LOST,
            SessionErrorCode.LINK_TIMEOUT -> R.string.glasses_link_lost

            SessionErrorCode.SESSION_NOT_STARTED,
            SessionErrorCode.SESSION_TERMINATING,
            SessionErrorCode.DATA_NOT_READY -> R.string.glasses_not_ready

            SessionErrorCode.SESSION_ALREADY_EXISTS,
            SessionErrorCode.OPERATION_IN_PROGRESS,
            SessionErrorCode.GLASSES_MEMORY_PRESSURE -> R.string.glasses_busy

            SessionErrorCode.SESSION_PAUSED,
            SessionErrorCode.OPERATION_CANCELLED -> R.string.glasses_paused

            SessionErrorCode.CONNECT_FAILED,
            SessionErrorCode.SCENE_OPEN_FAILED,
            SessionErrorCode.RESOURCE_PREPARE_FAILED -> R.string.glasses_connect_failed

            SessionErrorCode.GLASSES_SIGNAL_TIMEOUT -> R.string.glasses_no_response
            SessionErrorCode.GLASSES_CAMERA_ERROR -> R.string.glasses_photo_failed

            else -> R.string.glasses_error_generic
        },
        devDetail = code?.let { "code=${it.name}(${it.code})" },
    )

    fun noticeFor(reason: CloseReason): GlassesNotice = GlassesNotice(
        textRes = when (reason) {
            CloseReason.USER_CLOSED,
            CloseReason.GLASSES_EXIT -> R.string.glasses_disconnected

            CloseReason.CONNECT_FAILED -> R.string.glasses_connect_failed
            CloseReason.LINK_LOST,
            CloseReason.CHAIN_TORN -> R.string.glasses_link_lost
            CloseReason.FATAL_ERROR -> R.string.glasses_error_generic
        },
        devDetail = "close=${reason.name}",
    )

    fun noticeFor(blocker: GlassesBlocker?): GlassesNotice? = when (blocker) {
        null -> null
        GlassesBlocker.NotInstalled -> GlassesNotice(R.string.glasses_ai_missing)
        GlassesBlocker.VersionTooLow -> GlassesNotice(R.string.glasses_ai_outdated)
        GlassesBlocker.NeedBtPermission -> GlassesNotice(R.string.glasses_need_bluetooth)
        GlassesBlocker.BluetoothOff -> GlassesNotice(R.string.glasses_bt_off)
        GlassesBlocker.NeedAuthorization -> GlassesNotice(R.string.glasses_need_auth)
        is GlassesBlocker.AuthDenied -> GlassesNotice(
            if (blocker.canceled) R.string.glasses_auth_canceled else R.string.glasses_need_auth,
            devDetail = "authDenied canceled=${blocker.canceled}",
        )
        GlassesBlocker.AiAppNotConnected -> GlassesNotice(R.string.glasses_ai_not_connected)
        GlassesBlocker.LinkNotReady -> GlassesNotice(R.string.glasses_link_lost)
        is GlassesBlocker.Failed -> noticeFor(blocker.code)
    }
}
