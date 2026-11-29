package com.asurtr.cuso4__v1.glasses

import androidx.annotation.StringRes
import com.asurtr.cuso4__v1.R
import com.asurtr.cuso4__v1.service.GenerationController
import java.io.File

/**
 * 生成后自动发送的**结论**（P3b）。
 *
 * 屏上只显示用户结论，具体枚举只进开发者诊断（`GlassesDiag` 的 `AUTOSEND` 行），
 * 便于真机/日志核对“自动发送：成功 / 跳过原因”。
 */
enum class GlassesAutoSendResult {
    /** 已交给分发链且 `playCu` 回 Ok。 */
    SENT,

    /** `autoSend` 开关关闭：不发起分发。 */
    OFF,

    /** 生成成功但文件已被清理/不可读（极窄窗口）。 */
    NO_FILE,

    /** 仲裁器没有已连接设备（不重试、不发起连接）。 */
    NO_DEVICE,

    /** 本地传输中（不排队、不重试）。 */
    TRANSFER_BUSY,

    /** 组远控执行/排队占用（不排队、不重试）。 */
    REMOTE_BUSY,

    /** 已有眼镜分发在飞（单飞，跳过）。 */
    SENDING,

    /** 设备电量 < 10%。 */
    LOW_BATTERY,

    /** `.cu` 结构校验失败。 */
    FILE_INVALID,

    /** 文件超过设备用户区。 */
    OVER_CAPACITY,

    /** 设备擦除失败。 */
    ERASE_FAILED,

    /** 其他发送/复制/传输失败。 */
    SEND_FAILED,

    /** 生成失败/取消：**不触发**自动发送。 */
    GENERATION_FAILED,

    /** 本进程没有装上生产分发器（单测/极端装配失败）。 */
    NOT_WIRED,

    /** 会话不在 Started（不自动发）。 */
    NOT_READY,
}

/**
 * 自动发送的纯策略（P3b）。
 *
 * 三条硬口径：
 *  1. **只映射结论**：真正的前置判定（仲裁器/文件/容量/电量）仍由 [GlassesDispatchPolicy]
 *     和现有分发器执行，这里不复制第二套口径；
 *  2. **不重试**：分发器回什么就报什么，自动发送不再排第二次；
 *  3. **开关关闭/生成失败都不碰设备**：连分发器都不调用。
 */
object GlassesAutoSendPolicy {

    /** `GlassesDistributor` 的结局 → 自动发送结论。 */
    fun result(outcome: GlassesDispatchOutcome): GlassesAutoSendResult = when (outcome) {
        is GlassesDispatchOutcome.Sent -> GlassesAutoSendResult.SENT
        is GlassesDispatchOutcome.Rejected -> when (outcome.failure) {
            GlassesDispatchFailure.NOT_CONNECTED -> GlassesAutoSendResult.NO_DEVICE
            GlassesDispatchFailure.TRANSFER_BUSY -> GlassesAutoSendResult.TRANSFER_BUSY
            GlassesDispatchFailure.REMOTE_BUSY -> GlassesAutoSendResult.REMOTE_BUSY
            GlassesDispatchFailure.ALREADY_SENDING -> GlassesAutoSendResult.SENDING
            GlassesDispatchFailure.LOW_BATTERY -> GlassesAutoSendResult.LOW_BATTERY
            GlassesDispatchFailure.INVALID_FILE -> GlassesAutoSendResult.FILE_INVALID
            GlassesDispatchFailure.OVER_CAPACITY -> GlassesAutoSendResult.OVER_CAPACITY
            GlassesDispatchFailure.ERASE_FAILED -> GlassesAutoSendResult.ERASE_FAILED
            GlassesDispatchFailure.NO_FILE -> GlassesAutoSendResult.NO_FILE
            GlassesDispatchFailure.DEVICE_BUSY,
            GlassesDispatchFailure.COPY_FAILED,
            GlassesDispatchFailure.TRANSFER_FAILED,
            -> GlassesAutoSendResult.SEND_FAILED
        }
    }

    /**
     * 屏上提示；`null` = 不打扰用户（开关关闭/生成失败/未装配只进日志）。
     *
     * 复用 P3 已有分发文案，避免同一原因两套说法；只有“已自动发送/正在自动发送”
     * 是 P3b 新增。
     */
    @StringRes
    fun noticeRes(result: GlassesAutoSendResult): Int? = when (result) {
        GlassesAutoSendResult.SENT -> R.string.glasses_notice_auto_sent
        GlassesAutoSendResult.NO_DEVICE -> R.string.glasses_notice_not_connected
        GlassesAutoSendResult.TRANSFER_BUSY -> R.string.glasses_notice_transfer_busy
        GlassesAutoSendResult.REMOTE_BUSY -> R.string.glasses_notice_remote_busy
        GlassesAutoSendResult.SENDING -> R.string.glasses_notice_sending_wait
        GlassesAutoSendResult.LOW_BATTERY -> R.string.glasses_notice_low_battery
        GlassesAutoSendResult.FILE_INVALID -> R.string.glasses_notice_file_broken
        GlassesAutoSendResult.OVER_CAPACITY -> R.string.glasses_notice_file_too_big
        GlassesAutoSendResult.ERASE_FAILED -> R.string.glasses_notice_erase_failed
        GlassesAutoSendResult.SEND_FAILED -> R.string.glasses_notice_send_failed
        GlassesAutoSendResult.NO_FILE -> R.string.glasses_notice_no_file
        GlassesAutoSendResult.OFF,
        GlassesAutoSendResult.GENERATION_FAILED,
        GlassesAutoSendResult.NOT_WIRED,
        GlassesAutoSendResult.NOT_READY,
        -> null
    }

    /** 开发者诊断行（中文便于现场核对；不进 strings 门禁）。 */
    fun logText(result: GlassesAutoSendResult): String = when (result) {
        GlassesAutoSendResult.SENT -> "自动发送：成功"
        GlassesAutoSendResult.OFF -> "自动发送：跳过（开关关闭）"
        GlassesAutoSendResult.NO_FILE -> "自动发送：跳过（没有文件）"
        GlassesAutoSendResult.NO_DEVICE -> "自动发送：跳过（未连接设备）"
        GlassesAutoSendResult.TRANSFER_BUSY -> "自动发送：跳过（正在传输）"
        GlassesAutoSendResult.REMOTE_BUSY -> "自动发送：跳过（远控占用）"
        GlassesAutoSendResult.SENDING -> "自动发送：跳过（已在发送）"
        GlassesAutoSendResult.LOW_BATTERY -> "自动发送：跳过（电量低于 10%）"
        GlassesAutoSendResult.FILE_INVALID -> "自动发送：跳过（文件校验失败）"
        GlassesAutoSendResult.OVER_CAPACITY -> "自动发送：跳过（超出设备容量）"
        GlassesAutoSendResult.ERASE_FAILED -> "自动发送：跳过（擦除失败）"
        GlassesAutoSendResult.SEND_FAILED -> "自动发送：跳过（发送失败）"
        GlassesAutoSendResult.GENERATION_FAILED -> "自动发送：不触发（生成失败）"
        GlassesAutoSendResult.NOT_WIRED -> "自动发送：跳过（分发器未装配）"
        GlassesAutoSendResult.NOT_READY -> "自动发送：跳过（会话未就绪）"
    }
}

/**
 * 自动发送的**触发归属**判定（P3b）：只对**眼镜触发**的生成自动发送。
 *
 * 为什么需要：`PHONE_QUEUE` 也是图片页“生成”按钮的 owner；手机用户在图片页手动生成时，
 * 不应因为眼镜卡片开着 autoSend 就被自动发到设备。单张直生有独立 owner，直接认；
 * 多张由控制器/语音入口把受理后的 runId “武装”起来，只有同一个 runId 才发。
 */
object GlassesAutoSendTrigger {

    fun isArmed(
        owner: GenerationController.Owner,
        runId: Int,
        singleOutcome: Boolean,
        armedRunId: Int,
    ): Boolean = singleOutcome ||
        (owner == GenerationController.Owner.PHONE_QUEUE &&
            armedRunId != 0 && runId == armedRunId)
}

/**
 * 自动发送的**纯执行器**：把“生成成功”收敛成一次分发调用，不做重试/排队。
 *
 * 线程：主线程调用；[send] 必须**立即返回**（生产 = `GlassesDistributor.sendLatest`，
 * 真正的传输在应用级协程），结果在主线程回 [onResult]。
 */
class GlassesAutoSendCoordinator(
    private val enabled: () -> Boolean,
    private val send: (onDone: (GlassesDispatchOutcome) -> Unit) -> Unit,
    private val onResult: (GlassesAutoSendResult) -> Unit,
) {

    /**
     * 生成结束：只有 `success == true` 才可能调用 [send]。
     *
     * @param file 本次生成结果的文件（生产先经 tracker 确认存在）
     */
    fun onGenerationFinished(success: Boolean, file: File?) {
        if (!success) {
            onResult(GlassesAutoSendResult.GENERATION_FAILED)
            return
        }
        if (!enabled()) {
            onResult(GlassesAutoSendResult.OFF)
            return
        }
        if (file == null || !file.isFile || file.length() <= 0L) {
            onResult(GlassesAutoSendResult.NO_FILE)
            return
        }
        val safeSend = runCatching {
            send { outcome -> onResult(GlassesAutoSendPolicy.result(outcome)) }
        }
        if (safeSend.isFailure) onResult(GlassesAutoSendResult.SEND_FAILED)
    }
}

/** 生产分发入口（`AppVoiceCommandHost` 实现；与语音“发送”共用同一个分发器）。 */
fun interface GlassesAutoSender {
    fun send(onDone: (GlassesDispatchOutcome) -> Unit)
}
