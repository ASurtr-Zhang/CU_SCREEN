package com.asurtr.cuso4__v1.service

import com.asurtr.cuso4__v1.ble.ConnectionArbiter
import com.asurtr.cuso4__v1.net.ApiCode
import com.asurtr.cuso4__v1.net.CmdApi
import com.asurtr.cuso4__v1.util.ExecOutcome
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/**
 * 被控端**远控指令 → 仲裁器**的桥（B1b，需求 §5 "禁止旁路"）。
 *
 * `AgentService` 取到服务器指令后不再直接调 `CmdExecutor`，而是：
 *  1. `RemoteTargets` 把 SN 解析成 MAC；
 *  2. [ConnectionArbiter.requestRemoteExecute] 排队/连接/执行（IDLE/CONNECTED 立即、
 *     TRANSFERRING 等待、BLE 异常由仲裁器收敛成 [ConnectionArbiter.RemoteResult.Failed]）；
 *  3. 这里把仲裁器的结果折回 [ExecOutcome]，交给既有 `POST /cmd/result` 上报路径。
 *
 * **为什么是 suspend**：`onPending` 要按顺序逐条执行（BLE 单链路），必须等这一条
 * 真正结束再取下一条；否则下一条会在 `REMOTE_EXECUTING` 期间被仲裁器判 `REMOTE_BUSY`。
 */
object RemoteCommandDispatcher {

    /**
     * 走仲裁器执行一条远控指令。
     *
     * @param command [ConnectionArbiter.RemoteCommand.payload] 由 [RemoteCmdRunner.Payload] 承载
     *   （真实执行发生在 Application 安装的 `RemoteCmdRunner` 里）。
     */
    suspend fun execute(
        arbiter: ConnectionArbiter,
        command: ConnectionArbiter.RemoteCommand
    ): ExecOutcome = suspendCancellableCoroutine { continuation ->
        arbiter.requestRemoteExecute(command) { result ->
            // 被拒时仲裁器会**同步**回调（effects 在 request 返回前执行），这里仍要判 isActive：
            // 服务被销毁导致协程取消时不要 resume 一个已取消的 continuation。
            if (continuation.isActive) continuation.resume(result.toExecOutcome())
        }
    }

    /** 仲裁器结果 → 执行结果（沿用既有 `4xxx` 上报口径）。 */
    fun ConnectionArbiter.RemoteResult.toExecOutcome(): ExecOutcome = when (this) {
        is ConnectionArbiter.RemoteResult.Ok -> ExecOutcome(CmdApi.ReportState.OK)

        is ConnectionArbiter.RemoteResult.Failed -> {
            // 执行器给过结构化结果 ⇒ 保留它的 4004/4005/4010 等具体码；
            // 仲裁器自己的 BLE 异常（deviceError）⇒ 4001，沿用"设备离线"上报路径。
            (detail as? ExecOutcome)
                ?: ExecOutcome(
                    state = CmdApi.ReportState.FAIL,
                    errorCode = if (deviceError) ApiCode.EXEC_DEVICE_OFFLINE else ApiCode.EXEC_TRANSFER_FAILED,
                    errorText = reason.ifBlank { "远程执行失败" }
                )
        }

        is ConnectionArbiter.RemoteResult.Rejected -> ExecOutcome(
            state = CmdApi.ReportState.FAIL,
            errorCode = if (reason == ConnectionArbiter.RejectReason.REMOTE_BUSY) {
                ApiCode.EXEC_DEVICE_BUSY
            } else {
                ApiCode.EXEC_DEVICE_OFFLINE
            },
            errorText = "远控未执行（${reason.name}）"
        )
    }

    /** 本地就能判定的失败（例如配对记录里找不到目标 SN）：不发请求，直接按既有失败路径回报。 */
    fun localFailure(reason: String, deviceError: Boolean = true): ExecOutcome = ExecOutcome(
        state = CmdApi.ReportState.FAIL,
        errorCode = if (deviceError) ApiCode.EXEC_DEVICE_OFFLINE else ApiCode.EXEC_TRANSFER_FAILED,
        errorText = reason
    )
}
