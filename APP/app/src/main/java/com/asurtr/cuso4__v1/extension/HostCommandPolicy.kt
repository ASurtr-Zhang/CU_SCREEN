package com.asurtr.cuso4__v1.extension

import com.fllab.cuso4.contract.CommandRequest
import com.fllab.cuso4.contract.Contract
import com.fllab.cuso4.contract.ErrorCode

/**
 * 命令受理策略（纯函数，E2-B）：Binder 线程只做校验/限流，执行由 [HostCommandExecutor]。
 *
 * 本轮可执行：亮度设置/增减、背光、方向、暂停/继续、切换设备；
 * 生成/分发/拍照（需队列与生成器上下文）先明确回 `NOT_READY`，不假报 accepted。
 */
object HostCommandPolicy {

    /** 返回 [ErrorCode.OK] 表示可执行；否则返回应回给 ext 的拒绝码。 */
    fun check(command: CommandRequest?): ErrorCode {
        if (command == null) return ErrorCode.INVALID_ARGUMENT
        if (command.requestId <= 0) return ErrorCode.INVALID_ARGUMENT
        return when (command.kind) {
            Contract.COMMAND_SET_BRIGHTNESS ->
                if (command.arg0 in 0..100) ErrorCode.OK else ErrorCode.INVALID_ARGUMENT
            Contract.COMMAND_BRIGHTNESS_UP,
            Contract.COMMAND_BRIGHTNESS_DOWN,
            Contract.COMMAND_PAUSE,
            Contract.COMMAND_RESUME -> ErrorCode.OK
            Contract.COMMAND_SET_BACKLIGHT ->
                if (command.arg0 == 0 || command.arg0 == 1) ErrorCode.OK else ErrorCode.INVALID_ARGUMENT
            Contract.COMMAND_SET_ROTATION ->
                if (command.arg0 in 0..3) ErrorCode.OK else ErrorCode.INVALID_ARGUMENT
            Contract.COMMAND_SWITCH_DEVICE ->
                if (!command.textArg.isNullOrBlank() && command.textArg.length <= Contract.MAX_TEXT_ARG) {
                    ErrorCode.OK
                } else {
                    ErrorCode.INVALID_ARGUMENT
                }
            // 生成走队列端口（Activity 端存在才可执行）；分发走 GlassesDistributor（单飞/仲裁器）。
            Contract.COMMAND_GENERATE,
            Contract.COMMAND_SEND_LATEST -> ErrorCode.OK
            else -> if (Contract.isValidCommand(command.kind)) ErrorCode.NOT_READY else ErrorCode.INVALID_ARGUMENT
        }
    }
}
