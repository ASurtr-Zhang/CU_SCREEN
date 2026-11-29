package com.asurtr.cuso4__v1.service

import com.asurtr.cuso4__v1.ble.ConnectionArbiter
import com.asurtr.cuso4__v1.net.ApiCode
import com.asurtr.cuso4__v1.net.CmdApi
import com.asurtr.cuso4__v1.util.DeviceGateway
import com.asurtr.cuso4__v1.util.ExecOutcome
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 仲裁器里真正的**远控执行器**（B1b）。
 *
 * 接线关系（唯一一条）：
 * ```
 * AgentService.onPending
 *   → RemoteCommandDispatcher.execute
 *     → ConnectionArbiter.requestRemoteExecute   （排队/连接/异常收敛）
 *       → RemoteExecutor（本类；Application 从 AgentService 装进来）
 *         → CmdExecutor.execute（既有复核 + 4xxx 错误码）
 * ```
 * 本类**不碰 BLE 连接**：连接由仲裁器做，它只在链路就绪后被调用（`notifyConnected` 之后）。
 *
 * ### 为什么先等 `heldSn == sn`
 * 仲裁器在 `ConnectionState.Connected` 就回调执行器，而执行器依赖的 `DeviceGateway.heldSn()`
 * 来自设备对 `0x33` 的应答（连接就绪后 500ms 才查询）。不等这一下会出现两种错误：
 *  · SN 还没回来 ⇒ 执行器误判"设备未连接"（4001）；
 *  · 上一台设备的 SN 快照还没被覆盖 ⇒ 执行器拿错身份复核。
 * 因此这里用**有界等待**（默认 10s，短于 BLE 连接超时的量级）等实测 SN 对上目标；
 * 超时如实回设备异常，绝不跳过复核硬执行。
 */
class RemoteCmdRunner(
    private val gateway: DeviceGateway,
    private val scope: CoroutineScope,
    /** 真正的执行动作（生产 = `CmdExecutor.execute`；单测注入假实现） */
    private val execute: suspend (CmdApi.PendingCmd, agentEnabled: Boolean) -> ExecOutcome,
    private val snWaitTimeoutMs: Long = SN_WAIT_TIMEOUT_MS,
    private val pollMs: Long = POLL_MS,
    private val log: (String) -> Unit = {}
) : ConnectionArbiter.RemoteExecutor {

    /** 仲裁器原样传递的载荷（`RemoteCommand.payload`）；不在 `ble` 层解释。 */
    data class Payload(
        val cmd: CmdApi.PendingCmd,
        /** 取件那一刻的开关快照：用户中途关掉开关也要按"已同意执行"的口径走完并如实回报 */
        val agentEnabled: Boolean
    )

    override fun execute(
        command: ConnectionArbiter.RemoteCommand,
        onResult: (ConnectionArbiter.RemoteResult) -> Unit
    ) {
        val payload = command.payload as? Payload
        if (payload == null) {
            log("cmd ${command.id} 远控载荷缺失，无法执行")
            onResult(
                ConnectionArbiter.RemoteResult.Failed(
                    "远控载荷缺失（期望 RemoteCmdRunner.Payload）",
                    deviceError = true
                )
            )
            return
        }

        // 放到应用级作用域：AgentService 被用户关掉时，正在执行的一条要能收尾
        // （否则仲裁器永远停在 REMOTE_EXECUTING，S6 红标不会消失）。
        scope.launch {
            val cmd = payload.cmd
            if (!awaitTargetSn(cmd.sn)) {
                log("cmd ${cmd.cmdId} 等待设备 SN ${cmd.sn} 超时")
                onResult(
                    ConnectionArbiter.RemoteResult.Failed(
                        "设备未就绪：未确认 SN ${cmd.sn}",
                        deviceError = true
                    )
                )
                return@launch
            }

            val outcome = runCatching { execute(cmd, payload.agentEnabled) }
                .getOrElse { error ->
                    log("cmd ${cmd.cmdId} 执行异常: ${error.message}")
                    ExecOutcome(
                        state = CmdApi.ReportState.FAIL,
                        errorCode = ApiCode.EXEC_TRANSFER_FAILED,
                        errorText = "执行异常: ${error.message ?: error.javaClass.simpleName}"
                    )
                }
            log("cmd ${cmd.cmdId} 执行完成: ${outcome.state} err=${outcome.errorCode ?: "-"}")
            onResult(
                if (outcome.ok) {
                    ConnectionArbiter.RemoteResult.Ok
                } else {
                    ConnectionArbiter.RemoteResult.Failed(
                        reason = outcome.errorText ?: "执行失败",
                        detail = outcome
                    )
                }
            )
        }
    }

    /** 有界等待设备实测 SN = 目标（`withTimeoutOrNull` 在单测里走虚拟时间）。 */
    private suspend fun awaitTargetSn(sn: Long): Boolean {
        if (gateway.heldSn() == sn) return true
        return withTimeoutOrNull(snWaitTimeoutMs) {
            while (gateway.heldSn() != sn) delay(pollMs)
            true
        } ?: false
    }

    companion object {
        /** 0x33 应答通常 <1s；给足 10s 覆盖慢设备/调度抖动，但不拖住远控队列。 */
        const val SN_WAIT_TIMEOUT_MS = 10_000L

        /** 等待 SN 的轮询间隔 */
        const val POLL_MS = 100L
    }
}
