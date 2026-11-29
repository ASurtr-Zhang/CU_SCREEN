package com.asurtr.cuso4__v1.glasses.voice

/**
 * 语音命令协调器（P5c）：解析 → 计划 → （发送类二次确认）→ 顺序执行 → 回显。
 *
 * 状态只有两种：**空闲** 与 **等待确认**（`DESIGN_眼镜集成_V2.md` 附录 E §5）。
 *  · 空闲：解析一句话，需要确认的计划先挂起并返回 [VoiceReply.Confirm]；
 *    其余计划按 `VoiceCommand.steps` 顺序执行，任一步失败即停；
 *  · 等待确认：只认“确认/取消”；其他任何话都视为**放弃这次发送**（先丢掉挂起计划），
 *    再按新命令处理 —— 不会出现“用户改口了，旧发送还偷偷执行”；
 *  · 10 s 超时由 [onTick] 判定（控制器用精确计时器 + 1 Hz tick 双保险）。
 *
 * 线程：主线程。解析/计划是纯函数；执行回调可能同步（假实现）或异步（真实设备）。
 * 隐私：本类不写日志、不保存识别原文；原文只在 [VoiceCommand.raw] 里随对象短暂存在。
 */
class VoiceCommandCenter(
    private val host: VoiceCommandHost,
    private val parser: VoiceIntentParser = VoiceIntentParser(),
    private val now: () -> Long = System::currentTimeMillis,
    private val confirmTimeoutMs: Long = CONFIRM_TIMEOUT_MS,
) {

    private var pending: VoicePlan? = null
    private var pendingDeadlineMs: Long = 0L
    private var executing = false

    /** 是否有等待确认的发送计划（控制器据此排/撤计时器）。 */
    fun hasPendingConfirmation(): Boolean = pending != null

    /** 等待确认的绝对截止时间；没有则 0。 */
    fun pendingDeadlineMs(): Long = if (pending != null) pendingDeadlineMs else 0L

    /** 最近一次挂起/执行计划的诊断短名（不含原文）。 */
    var lastPlanId: String? = null
        private set

    /** 清掉挂起计划（会话暂停/关闭时调用，避免唤醒后执行上一轮的发送）。 */
    fun reset() {
        pending = null
        pendingDeadlineMs = 0L
        executing = false
        lastPlanId = null
    }

    /**
     * 一句话（ASR 文本）。
     *
     * @param onReply 立即或异步回调；**可能同步**（假 host / 缺槽位），调用方不要假设一定异步
     */
    fun onCommand(text: String, onReply: (VoiceReply) -> Unit) {
        if (executing) {
            onReply(VoiceReply.Done(VoiceActionResult(false, VoicePrompt.FAIL_BUSY)))
            return
        }

        val waiting = pending
        if (waiting != null) {
            when {
                now() >= pendingDeadlineMs -> {
                    clearPending()
                    onReply(VoiceReply.Cancelled())
                    return
                }

                VoiceConfirmation.isCancel(text) -> {
                    clearPending()
                    onReply(VoiceReply.Cancelled())
                    return
                }

                VoiceConfirmation.isConfirm(text) -> {
                    clearPending()
                    execute(waiting, onReply)
                    return
                }

                else -> {
                    // 改口：先放弃旧发送，再按新命令处理（安全优先）
                    clearPending()
                }
            }
        }

        when (val parsed = parser.parse(text)) {
            is VoiceParseResult.Clarify -> onReply(VoiceReply.Ask(parsed.prompt))

            is VoiceParseResult.Ok -> {
                val plan = VoicePlanBuilder.build(parsed.command)
                when (plan.command.intent) {
                    VoiceIntent.CONFIRM -> onReply(VoiceReply.Ask(VoicePrompt.ASK_AGAIN))
                    VoiceIntent.CANCEL -> onReply(VoiceReply.Cancelled())
                    else -> {
                        if (plan.needsConfirmation) {
                            pending = plan
                            pendingDeadlineMs = now() + confirmTimeoutMs
                            lastPlanId = plan.command.id()
                            onReply(
                                VoiceReply.Confirm(
                                    VoicePrompt.CONFIRM_SEND,
                                    pendingDeadlineMs,
                                )
                            )
                        } else {
                            execute(plan, onReply)
                        }
                    }
                }
            }
        }
    }

    /**
     * 到点检查（精确计时器 + 1 Hz tick 双保险）。
     *
     * @return 真的超时了才返回 [VoiceReply.Cancelled]；其余情况 null
     */
    fun onTick(nowMs: Long = now()): VoiceReply? {
        val plan = pending ?: return null
        if (nowMs < pendingDeadlineMs) return null
        clearPending()
        return VoiceReply.Cancelled()
    }

    private fun clearPending() {
        pending = null
        pendingDeadlineMs = 0L
    }

    private fun execute(plan: VoicePlan, onReply: (VoiceReply) -> Unit) {
        executing = true
        lastPlanId = plan.command.id()
        runStep(plan, 0) { result ->
            executing = false
            onReply(VoiceReply.Done(result))
        }
    }

    private fun runStep(
        plan: VoicePlan,
        index: Int,
        onDone: (VoiceActionResult) -> Unit,
    ) {
        if (index >= plan.steps.size) {
            onDone(VoiceActionResult(true, VoicePrompt.FAIL_GENERIC))
            return
        }
        host.execute(plan.steps[index]) { result ->
            if (!result.success) {
                // 任一步失败即停（组合命令不会“跳过失败继续发”）
                onDone(result)
            } else if (index == plan.steps.lastIndex) {
                onDone(result)
            } else {
                runStep(plan, index + 1, onDone)
            }
        }
    }

    companion object {
        /** 发送/分发二次确认的等待窗口（附录 E §5：10 s 超时放弃）。 */
        const val CONFIRM_TIMEOUT_MS = 10_000L
    }
}
