package com.asurtr.cuso4__v1.extension

import com.asurtr.cuso4__v1.CUSO4Application
import com.fllab.cuso4.contract.CommandRequest
import com.fllab.cuso4.contract.Contract
import com.fllab.cuso4.contract.ContractDefaults
import com.fllab.cuso4.contract.ErrorCode
import com.fllab.cuso4.contract.IGlassesHostCallback
import com.fllab.cuso4.contract.VoiceIntent

/**
 * 语音意图 → 设备命令的**纯映射**（E2-C，JVM 可测）。
 *
 * 隐私口径：识别全文本就不进宿主（AIDL 只传 intent/槽位/长度）；这里只信结构化意图，
 * 不信任 ext 送来的任何文本；无法表达为宿主命令的（拍照/休眠/唤醒属于 ext 本地动作、
 * 切换设备缺 MAC 槽位）返回 null，由执行器回 `NOT_READY`，不猜。
 */
object VoiceIntentMapper {

    fun toCommand(intent: VoiceIntent?): CommandRequest? {
        if (intent == null) return null
        if (!Contract.isValidIntent(intent.intent)) return null
        val slots = intent.slots ?: return null
        return when (intent.intent) {
            Contract.INTENT_BRIGHTNESS_SET ->
                slots.number.takeIf { it in 0..100 }?.let {
                    command(intent, Contract.COMMAND_SET_BRIGHTNESS, it)
                }
            Contract.INTENT_BRIGHTNESS_UP -> command(intent, Contract.COMMAND_BRIGHTNESS_UP, 0)
            Contract.INTENT_BRIGHTNESS_DOWN -> command(intent, Contract.COMMAND_BRIGHTNESS_DOWN, 0)
            Contract.INTENT_BACKLIGHT_ON -> command(intent, Contract.COMMAND_SET_BACKLIGHT, 1)
            Contract.INTENT_BACKLIGHT_OFF -> command(intent, Contract.COMMAND_SET_BACKLIGHT, 0)
            Contract.INTENT_ROTATION_SET -> rotationFromAngle(slots.angle)?.let {
                command(intent, Contract.COMMAND_SET_ROTATION, it)
            }
            Contract.INTENT_PAUSE -> command(intent, Contract.COMMAND_PAUSE, 0)
            Contract.INTENT_RESUME -> command(intent, Contract.COMMAND_RESUME, 0)
            Contract.INTENT_GENERATE -> command(intent, Contract.COMMAND_GENERATE, 0)
            Contract.INTENT_SEND_LATEST -> command(intent, Contract.COMMAND_SEND_LATEST, 0)
            // 本地意图（拍照/休眠/唤醒）与缺 MAC 的设备切换不转命令。
            else -> null
        }
    }

    /** 角度槽位只接受 0/90/180/270（映射成 0..3）；其他值不猜。 */
    private fun rotationFromAngle(angle: Int): Int? = when (angle) {
        0 -> 0
        90 -> 1
        180 -> 2
        270 -> 3
        else -> null
    }

    private fun command(intent: VoiceIntent, kind: Int, arg0: Int): CommandRequest =
        CommandRequest().apply {
            requestId = intent.requestId
            this.kind = kind
            this.arg0 = arg0
            arg1 = 0
            textArg = null
        }
}

/** 语音意图执行器：映射成功则复用 [HostCommandExecutor]（同一套限流/结果回调）。 */
class HostVoiceIntentExecutor(
    private val app: CUSO4Application,
    private val commands: HostCommandExecutor,
) {

    fun deliver(intent: VoiceIntent?, callback: IGlassesHostCallback?) {
        val command = VoiceIntentMapper.toCommand(intent)
        if (command == null) {
            val id = intent?.requestId ?: 0
            if (id > 0) {
                runCatching {
                    callback?.onCommandResult(
                        ContractDefaults.commandResult(id, ErrorCode.NOT_READY, effective = false)
                    )
                }
            }
            return
        }
        commands.execute(command, callback)
    }
}
