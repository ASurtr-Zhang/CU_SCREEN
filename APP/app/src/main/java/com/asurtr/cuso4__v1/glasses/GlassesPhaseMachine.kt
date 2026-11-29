package com.asurtr.cuso4__v1.glasses

import com.rokid.cxr.session.CloseReason
import com.rokid.cxr.session.PausedReason
import com.rokid.cxr.session.SessionErrorCode
import com.rokid.cxr.session.TerminatingReason

/**
 * 会话五态迁移的**纯函数**（V2 §4.2；无 Android 依赖，JVM 可穷举单测）。
 *
 * 设计约束：
 *  · 控制器只把 SDK 回调翻译成 [GlassesEvent]；
 *  · 迁移结果 = 下一态 + **副作用清单**（停渲染/取消拍照/清 token/发布状态）；
 *  · 非法事件不抛异常、不悄悄改变状态 —— 原态返回，只发布一次状态（便于诊断）。
 *
 * `AuthSucceeded` 由控制器在“预检通过 + 拿到 token”后发出（此时才允许进入 Starting）；
 * `ConnectAccepted` 只表示 `onConnectResult(true)`，**不等于 Started**（V2 §3.8）。
 */
sealed interface GlassesEvent {
    data object AuthSucceeded : GlassesEvent
    data class AuthFailed(val canceled: Boolean) : GlassesEvent
    data object ConnectAccepted : GlassesEvent
    data class ConnectFailed(val code: SessionErrorCode?) : GlassesEvent
    data object SessionStarted : GlassesEvent
    data class SessionPaused(val reason: PausedReason) : GlassesEvent
    data object SessionResumed : GlassesEvent
    data class SessionTerminating(val reason: TerminatingReason) : GlassesEvent
    data class SessionClosed(val reason: CloseReason) : GlassesEvent
    data object DisconnectRequested : GlassesEvent
    data class Fail(val code: SessionErrorCode?) : GlassesEvent
}

/** 迁移要控制器执行的副作用（顺序按列表）。 */
enum class GlassesEffect {
    STOP_RENDERING,
    CANCEL_PHOTO,
    CLEAR_TOKEN,
    PUBLISH_STATUS,
}

data class GlassesTransition(
    val phase: GlassesPhase,
    val effects: List<GlassesEffect> = emptyList(),
)

/**
 * token 生命周期（V2 §4.5）。**只内存**；这里的纯函数决定什么时候清除。
 *
 * 保留：USER_CLOSED / CONNECT_FAILED / GLASSES_EXIT；
 * 清除：LINK_LOST / CHAIN_TORN / FATAL_ERROR / 未授权 / token 过期。
 */
object GlassesTokenPolicy {

    /** 关闭原因为这些时保留 token（可重建会话/重试）。 */
    fun keepOnClose(reason: CloseReason): Boolean = when (reason) {
        CloseReason.USER_CLOSED,
        CloseReason.CONNECT_FAILED,
        CloseReason.GLASSES_EXIT -> true

        CloseReason.LINK_LOST,
        CloseReason.CHAIN_TORN,
        CloseReason.FATAL_ERROR -> false
    }

    /** 错误码为这些时必须丢掉旧 token（否则下一次 connect 必然再失败）。 */
    fun keepOnError(code: SessionErrorCode?): Boolean = when (code) {
        SessionErrorCode.NOT_AUTHENTICATED,
        SessionErrorCode.TOKEN_EXPIRED -> false

        else -> true
    }
}

object GlassesPhaseMachine {

    fun reduce(state: GlassesPhase, event: GlassesEvent): GlassesTransition = when (event) {
        GlassesEvent.AuthSucceeded ->
            if (state == GlassesPhase.IDLE) {
                GlassesTransition(GlassesPhase.STARTING, publish())
            } else {
                invalid(state)
            }

        is GlassesEvent.AuthFailed -> invalid(state)

        GlassesEvent.ConnectAccepted ->
            if (state == GlassesPhase.STARTING) {
                GlassesTransition(GlassesPhase.STARTING, publish())
            } else {
                invalid(state)
            }

        is GlassesEvent.ConnectFailed ->
            if (state == GlassesPhase.STARTING) {
                GlassesTransition(
                    GlassesPhase.IDLE,
                    stopAndPublish(clearToken = !GlassesTokenPolicy.keepOnError(event.code))
                )
            } else {
                invalid(state)
            }

        GlassesEvent.SessionStarted ->
            if (state == GlassesPhase.STARTING) {
                GlassesTransition(GlassesPhase.STARTED, publish())
            } else {
                invalid(state)
            }

        is GlassesEvent.SessionPaused ->
            if (state == GlassesPhase.STARTED) {
                GlassesTransition(
                    GlassesPhase.PAUSED,
                    listOf(
                        GlassesEffect.STOP_RENDERING,
                        GlassesEffect.CANCEL_PHOTO,
                        GlassesEffect.PUBLISH_STATUS,
                    )
                )
            } else if (state == GlassesPhase.PAUSED) {
                // 重复 Paused（BT 反复抖动）不叠加副作用，只发布
                GlassesTransition(GlassesPhase.PAUSED, publish())
            } else {
                invalid(state)
            }

        GlassesEvent.SessionResumed ->
            if (state == GlassesPhase.PAUSED) {
                GlassesTransition(GlassesPhase.STARTED, publish())
            } else if (state == GlassesPhase.STARTED) {
                GlassesTransition(GlassesPhase.STARTED, publish())
            } else {
                invalid(state)
            }

        is GlassesEvent.SessionTerminating ->
            if (state == GlassesPhase.STARTED ||
                state == GlassesPhase.PAUSED ||
                state == GlassesPhase.STARTING
            ) {
                GlassesTransition(
                    GlassesPhase.TERMINATING,
                    listOf(
                        GlassesEffect.STOP_RENDERING,
                        GlassesEffect.CANCEL_PHOTO,
                        GlassesEffect.PUBLISH_STATUS,
                    )
                )
            } else if (state == GlassesPhase.TERMINATING) {
                GlassesTransition(GlassesPhase.TERMINATING, publish())
            } else {
                invalid(state)
            }

        GlassesEvent.DisconnectRequested ->
            if (state == GlassesPhase.STARTED ||
                state == GlassesPhase.PAUSED ||
                state == GlassesPhase.STARTING
            ) {
                GlassesTransition(
                    GlassesPhase.TERMINATING,
                    listOf(
                        GlassesEffect.STOP_RENDERING,
                        GlassesEffect.CANCEL_PHOTO,
                        GlassesEffect.PUBLISH_STATUS,
                    )
                )
            } else {
                invalid(state)
            }

        is GlassesEvent.SessionClosed -> when (state) {
            GlassesPhase.IDLE -> invalid(state)
            else -> GlassesTransition(
                GlassesPhase.IDLE,
                stopAndPublish(clearToken = !GlassesTokenPolicy.keepOnClose(event.reason))
            )
        }

        is GlassesEvent.Fail -> when (state) {
            GlassesPhase.IDLE -> GlassesTransition(
                GlassesPhase.IDLE,
                if (GlassesTokenPolicy.keepOnError(event.code)) publish()
                else listOf(GlassesEffect.CLEAR_TOKEN, GlassesEffect.PUBLISH_STATUS)
            )

            else -> GlassesTransition(
                GlassesPhase.IDLE,
                stopAndPublish(clearToken = !GlassesTokenPolicy.keepOnError(event.code))
            )
        }
    }

    private fun publish(): List<GlassesEffect> = listOf(GlassesEffect.PUBLISH_STATUS)

    private fun stopAndPublish(clearToken: Boolean): List<GlassesEffect> {
        val effects = mutableListOf(
            GlassesEffect.STOP_RENDERING,
            GlassesEffect.CANCEL_PHOTO,
        )
        if (clearToken) effects += GlassesEffect.CLEAR_TOKEN
        effects += GlassesEffect.PUBLISH_STATUS
        return effects
    }

    private fun invalid(state: GlassesPhase): GlassesTransition =
        GlassesTransition(state, publish())
}
