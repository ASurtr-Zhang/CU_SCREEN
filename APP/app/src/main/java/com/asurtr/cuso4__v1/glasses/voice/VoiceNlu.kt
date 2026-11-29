package com.asurtr.cuso4__v1.glasses.voice

/**
 * 语音 NLU 的**意图**（P5c；口径见 `_audit/DESIGN_眼镜集成_V2.md` 附录 C/E）。
 *
 * 只描述“用户想干什么”，不携带任何 Android / BLE / 文件对象 —— 这样解析器与执行计划
 * 都能在 JVM 单测里穷举。真正的设备动作由 `VoiceCommandHost` 的生产实现落到现有通道。
 */
enum class VoiceIntent {
    /** 切到**当前设备**（“这台/当前/硫酸铜”）：通常是幂等确认。 */
    SWITCH_CURRENT,

    /** 切到第 N 台（“第 2 台”）。 */
    SWITCH_INDEX,

    /** 上一台（“上一台/前一台”）。 */
    SWITCH_PREV,

    /** 下一台（“下一台/后一台”）。 */
    SWITCH_NEXT,

    PAUSE,
    RESUME,

    /** 亮度设定 0..100（“调到 50/百分之五十/一半”）。 */
    BRIGHTNESS_SET,

    /** 亮度相对调高（“亮一点/调亮/太暗”）。 */
    BRIGHTNESS_UP,

    /** 亮度相对调低（“暗一点/调暗/太亮”）。 */
    BRIGHTNESS_DOWN,

    BACKLIGHT_ON,
    BACKLIGHT_OFF,

    /** 旋转到指定角度（90/180/270；0 也接受）。 */
    ROTATE,

    /**
     * 拍一张（P3e）：**一次口令只拍一张**；落到单张槽还是多张队列由当前拍照模式决定。
     *
     * 不再接受“拍多张/连拍/拍几张”这类连拍式说法（P3e 删除），模式只能由
     * [CAPTURE_MODE] 显式切换。
     */
    PHOTO,

    /**
     * P3e：切换拍照模式（单张/多张）——**只切模式、不拍照**。
     *
     * 槽位 [VoiceSlots.captureMode]：`SINGLE`/`MULTI`；屏上回显“已切换到…模式”。
     */
    CAPTURE_MODE,

    /** 生成当前队列。 */
    GENERATE,

    /** 发送/分发最近一份 .cu 到 CUSO4 设备。 */
    SEND,

    /** 组合：拍照 → 生成 → 发送。 */
    PHOTO_SEND,

    /** 组合：拍照 → 生成。 */
    PHOTO_GENERATE,

    /** 组合：生成 → 发送。 */
    GENERATE_SEND,

    /** 熄屏（纯黑页 + 最低亮度，不退出会话）。 */
    SLEEP,

    /** 亮屏（从熄屏页回到熄灭前页面）。 */
    WAKE,

    /** 查询状态（连接/电量/播放）。 */
    STATUS,

    /** 二次确认态里的“确认/确定/发送”。 */
    CONFIRM,

    /** 二次确认态里的“取消/算了/不发”。 */
    CANCEL,

    UNKNOWN,
}

/**
 * P3e：拍照模式槽位（**纯枚举**，不依赖 Android 的 `GlassesCaptureMode`）。
 *
 * 语音层只说“用户要切到哪种模式”；映射到 `GlassesCaptureMode` 由执行层做。
 */
enum class CaptureModeSlot {
    SINGLE,
    MULTI,
}

/**
 * 设备槽位。
 *
 * **假设（记录）**：产品名“硫酸铜”指**当前连接的 CUSO4 设备**；APP 没有“按产品名选设备”
 * 的通道（同型号多台只能按第 N 台区分）。“当前/这台”语义相同，但保留类型便于测试区分“用户说了”
 * 还是“上下文默认”。
 */
sealed interface DeviceRef {
    data object Current : DeviceRef
    data object Product : DeviceRef
    data class Index(val oneBased: Int) : DeviceRef
    data object Prev : DeviceRef
    data object Next : DeviceRef
}

/**
 * 分发目标槽位。
 *
 * **假设（记录）**：用户说“显示器/屏幕/设备”＝ **CUSO4 设备的屏幕**（眼镜只负责显示我们下发的
 * 画面，不是 .cu 的存放端）。`Phone` 只用于识别“发给手机”这类当前不支持的明确目标。
 */
sealed interface TargetRef {
    data object Cuso4Device : TargetRef
    data object Phone : TargetRef
}

/** 一句话里的全部槽位（缺省值 = 上下文默认：当前设备、当前 CUSO4 屏幕）。 */
data class VoiceSlots(
    val number: Int? = null,
    val numberRaw: String? = null,
    val device: DeviceRef = DeviceRef.Current,
    val deviceExplicit: Boolean = false,
    val target: TargetRef? = null,
    val count: Int? = null,
    val angle: Int? = null,
    val on: Boolean? = null,
    /** P3e：切换拍照模式时的目标模式（`CAPTURE_MODE` 专用）。 */
    val captureMode: CaptureModeSlot? = null,
)

/**
 * 执行计划里的一步（语义动作，不是 BLE 帧）。
 *
 * 组合命令按 [VoiceCommand.steps] 顺序执行，任一步失败即停（由 `VoiceCommandCenter` 保证）。
 */
data class VoiceStep(
    val intent: VoiceIntent,
    val number: Int? = null,
    val device: DeviceRef = DeviceRef.Current,
    val target: TargetRef? = null,
    val count: Int? = null,
    val angle: Int? = null,
    val on: Boolean? = null,
    val captureMode: CaptureModeSlot? = null,
) {
    /** 诊断用短名（不含用户原文）。 */
    fun id(): String = buildString {
        append(intent.name)
        if (number != null) append(":n=").append(number)
        if (count != null) append(":c=").append(count)
        if (angle != null) append(":a=").append(angle)
        if (on != null) append(":on=").append(on)
        if (captureMode != null) append(":mode=").append(captureMode.name.lowercase())
        when (val d = device) {
            DeviceRef.Current -> Unit
            DeviceRef.Product -> append(":dev=product")
            is DeviceRef.Index -> append(":dev=").append(d.oneBased)
            DeviceRef.Prev -> append(":dev=prev")
            DeviceRef.Next -> append(":dev=next")
        }
        when (target) {
            null -> Unit
            TargetRef.Cuso4Device -> append(":to=display")
            TargetRef.Phone -> append(":to=phone")
        }
    }
}

/** 解析结果：意图 + 槽位 + 有序执行步骤 + 置信度。 */
data class VoiceCommand(
    val raw: String,
    val normalized: String,
    val intent: VoiceIntent,
    val slots: VoiceSlots,
    val steps: List<VoiceStep>,
    val confidence: Double,
) {
    /** 诊断短名（只含意图/槽位/步骤，不含原文）。 */
    fun id(): String = "$intent/${steps.joinToString(">") { it.id() }}"
}

/** 执行计划（解析后按“是否需要二次确认”再包一层）。 */
data class VoicePlan(
    val command: VoiceCommand,
    val steps: List<VoiceStep> = command.steps,
    /** 发送/分发类必须二次确认（附录 E §5）。 */
    val needsConfirmation: Boolean = steps.any { it.intent == VoiceIntent.SEND },
)

/**
 * 用户可见短句（≤20 字；文案在 `GlassesVoiceFeedback` 映射到 `R.string.*`）。
 *
 * 问题类（ASK_…）与确认类（CONFIRM_…）必须能单独成句；结果类（DONE_… / FAIL_…）是一条回显。
 */
enum class VoicePrompt {
    ASK_BRIGHTNESS,
    ASK_DEVICE,
    ASK_ROTATION,
    ASK_PLAY_STATE,
    ASK_BACKLIGHT,
    ASK_TARGET,
    ASK_AGAIN,

    CONFIRM_SEND,

    CANCELLED,

    DONE_BRIGHTNESS,
    DONE_BRIGHTNESS_UP,
    DONE_BRIGHTNESS_DOWN,
    DONE_BACKLIGHT_ON,
    DONE_BACKLIGHT_OFF,
    DONE_ROTATION,
    DONE_PAUSE,
    DONE_RESUME,
    DONE_SWITCHING,
    DONE_ALREADY_CURRENT,
    DONE_PHOTO,
    DONE_MODE_SINGLE,
    DONE_MODE_MULTI,
    DONE_GENERATE,
    DONE_SENDING,
    DONE_SENT,
    DONE_SLEEP,
    DONE_WAKE,

    STATUS_ONLINE_PLAYING,
    STATUS_ONLINE_PAUSED,
    STATUS_OFFLINE,
    STATUS_CONNECTED,

    FAIL_NOT_CONNECTED,
    FAIL_BUSY,
    FAIL_GENERIC,
    FAIL_NO_FILE,
    FAIL_NO_QUEUE,
    FAIL_SEND,
    FAIL_NOT_READY,
    FAIL_CAPTURE,
    FAIL_ALREADY_RUNNING,
    FAIL_NO_PHOTO,
    FAIL_GENERATE,
    FAIL_ERASE,
    FAIL_FILE,
    FAIL_SIZE,
    FAIL_LOW_BATTERY,
    FAIL_TRANSFER_BUSY,
    FAIL_REMOTE_BUSY,
    FAIL_SENDING,
}

/**
 * 一步（或整条计划最后一步）的执行结果。
 *
 * @param success 动作是否完成/已如实启动；失败时 [prompt] 是失败回显
 * @param effective true = 已经实际生效（同步可验证的动作）；false = 已开始但结果异步
 * @param silent true = 不显示提示（熄屏：显示提示会把刚黑掉的屏又点亮）
 */
data class VoiceActionResult(
    val success: Boolean,
    val prompt: VoicePrompt,
    val args: List<Any> = emptyList(),
    val effective: Boolean = false,
    val silent: Boolean = false,
)

/** 协调器对一句话的立即/异步回应。 */
sealed interface VoiceReply {
    /** 执行完成（成功/失败都走这里；用 [VoiceActionResult.success] 区分）。 */
    data class Done(val result: VoiceActionResult) : VoiceReply

    /** 缺槽位/低置信：澄清短问句。 */
    data class Ask(val prompt: VoicePrompt) : VoiceReply

    /** 发送类：先确认，[deadlineMs] 后超时放弃。 */
    data class Confirm(val prompt: VoicePrompt, val deadlineMs: Long) : VoiceReply

    /** 用户取消或确认超时。 */
    data class Cancelled(val prompt: VoicePrompt = VoicePrompt.CANCELLED) : VoiceReply
}

/** 解析器的三种结论。 */
sealed interface VoiceParseResult {
    data class Ok(val command: VoiceCommand) : VoiceParseResult

    /** 缺槽位/低置信 ⇒ 澄清（例如“第几台？”）。 */
    data class Clarify(
        val prompt: VoicePrompt,
        val intent: VoiceIntent = VoiceIntent.UNKNOWN,
        val slot: String? = null,
    ) : VoiceParseResult
}

/** 计划构建：纯函数，测试直接钉“意图 → 有序步骤 + 是否确认”。 */
object VoicePlanBuilder {
    fun build(command: VoiceCommand): VoicePlan = VoicePlan(command)
}
