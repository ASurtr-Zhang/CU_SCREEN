package com.asurtr.cuso4__v1.extension

import com.asurtr.cuso4__v1.CUSO4Application
import com.asurtr.cuso4__v1.ble.ProtocolHelper
import com.asurtr.cuso4__v1.glasses.AppGlassesDeviceActions
import com.fllab.cuso4.contract.CommandAccept
import com.fllab.cuso4.contract.CommandRequest
import com.fllab.cuso4.contract.Contract
import com.fllab.cuso4.contract.ContractDefaults
import com.fllab.cuso4.contract.ErrorCode
import com.fllab.cuso4.contract.IGlassesHostCallback

/**
 * 命令执行器（E2-B）：把 ext 的设备动作落到宿主既有通道（不新增 BLE 帧/状态机）。
 *
 * - 亮度/背光/方向：复用 `ProtocolHelper.make*` + `BLEClient.write`（与控制页同一入口）；
 * - 暂停/继续、切换设备：复用 `AppGlassesDeviceActions`（0x23 / 仲裁器唯一入口）；
 * - 执行结果按 `requestId` 通过回调回一次（`Contract` 约定）。
 *
 * 线程：Binder 线程调用；只做快速入队/写，不等待设备确认。
 */
class HostCommandExecutor(private val app: CUSO4Application) {

    private val actions = AppGlassesDeviceActions(app)
    private val distributor by lazy { HostDistributor(app) }

    fun execute(command: CommandRequest?, callback: IGlassesHostCallback?): CommandAccept {
        val code = HostCommandPolicy.check(command)
        if (code != ErrorCode.OK) return ContractDefaults.commandAccept(code)
        val cmd = command!!
        if (cmd.kind == Contract.COMMAND_GENERATE && app.glassesQueuePort == null) {
            return ContractDefaults.commandAccept(ErrorCode.NOT_READY)
        }
        if (cmd.kind == Contract.COMMAND_SEND_LATEST) {
            val cb = callback ?: return ContractDefaults.commandAccept(ErrorCode.NOT_READY)
            distributor.sendLatest { outcome ->
                runCatching {
                    cb.onCommandResult(
                        ContractDefaults.commandResult(
                            requestId = cmd.requestId,
                            code = HostDispatchMapping.codeOf(outcome),
                            effective = outcome is com.asurtr.cuso4__v1.glasses.GlassesDispatchOutcome.Sent,
                        )
                    )
                }
            }
            return ContractDefaults.commandAccept(ErrorCode.OK)
        }
        val ok = runCatching { dispatch(cmd) }.getOrDefault(false)
        val result = ContractDefaults.commandResult(
            requestId = cmd.requestId,
            code = if (ok) ErrorCode.OK else ErrorCode.INTERNAL,
            effective = ok,
        )
        runCatching { callback?.onCommandResult(result) }
        return ContractDefaults.commandAccept(ErrorCode.OK)
    }

    private fun dispatch(command: CommandRequest): Boolean = when (command.kind) {
        Contract.COMMAND_SET_BRIGHTNESS -> write(ProtocolHelper.makeSetBrightness(command.arg0))
        Contract.COMMAND_BRIGHTNESS_UP -> stepBrightness(+STEP_PERCENT)
        Contract.COMMAND_BRIGHTNESS_DOWN -> stepBrightness(-STEP_PERCENT)
        Contract.COMMAND_SET_BACKLIGHT -> write(ProtocolHelper.makeBacklight(command.arg0))
        Contract.COMMAND_SET_ROTATION -> write(ProtocolHelper.makeSetRotation(command.arg0))
        Contract.COMMAND_PAUSE -> actions.pauseResume(true)
        Contract.COMMAND_RESUME -> actions.pauseResume(false)
        Contract.COMMAND_SWITCH_DEVICE -> command.textArg?.let { actions.switchDevice(it) } ?: false
        Contract.COMMAND_GENERATE -> runCatching { app.glassesQueuePort?.generate() == true }.getOrDefault(false)
        else -> false
    }

    private fun stepBrightness(delta: Int): Boolean {
        val current = ExtHostState.brightnessPercent
        if (current < 0) return false
        val next = (current + delta).coerceIn(0, 100)
        val ok = write(ProtocolHelper.makeSetBrightness(next))
        if (ok) ExtHostState.updateBrightness(next)
        return ok
    }

    private fun write(frame: ByteArray): Boolean {
        if (!app.bleClient.isConnected()) return false
        return runCatching {
            app.bleClient.write(frame)
            true
        }.getOrDefault(false)
    }

    private companion object {
        const val STEP_PERCENT = 10
    }
}
