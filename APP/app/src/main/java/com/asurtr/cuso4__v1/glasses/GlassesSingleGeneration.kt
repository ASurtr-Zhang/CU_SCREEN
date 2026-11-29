package com.asurtr.cuso4__v1.glasses

import com.asurtr.cuso4__v1.glasses.voice.VoicePrompt

/** 单张直生（语音“生成”）的启动结论。 */
sealed interface GlassesSingleStart {
    /** 已交给 `GenerationController.tryStart(owner=GLASSES_SINGLE)`；[runId] 用于过滤结果。 */
    data class Started(val runId: Int) : GlassesSingleStart

    /** 没启动，[prompt] 是给语音执行层的准确原因（≤20 字）。 */
    data class Denied(val prompt: VoicePrompt) : GlassesSingleStart
}

/** 单张直生前置判定的纯结论。 */
sealed interface GlassesSingleDecision {
    data object Start : GlassesSingleDecision
    data object NotReady : GlassesSingleDecision
    data object NoPhoto : GlassesSingleDecision
    data object Busy : GlassesSingleDecision
}

/**
 * 单张直生的前置策略（P3 §7.2 / 任务书 ②）。
 *
 * 触发者只有语音“生成”；真正启动前要同时满足：
 *  1. 会话 `Started`（没有画面通道时没有拍照/生成语义）；
 *  2. 单张槽里有一张**当前会话拍到的**照片（替换语义由 [GlassesSinglePhotoStore] 保证）；
 *  3. 本机没有生成在跑（`GenerationController.isRunning()`）——
 *     `tryStart` 只拒绝**别的 owner**；同一 owner 重复触发仍会顶替，
 *     所以语音层先拒绝，避免“说两遍生成把第一遍取消”。
 *
 * 通过后由控制器调用 `tryStart(owner=GLASSES_SINGLE)`，**不碰手机队列、不抢占用户任务**；
 * 成功结果由既有的 `generationResultObserver` 更新 `GlassesLatestCuTracker`。
 */
object GlassesSingleGenerationPolicy {

    fun decide(
        started: Boolean,
        hasPhoto: Boolean,
        generating: Boolean,
    ): GlassesSingleDecision = when {
        !started -> GlassesSingleDecision.NotReady
        !hasPhoto -> GlassesSingleDecision.NoPhoto
        generating -> GlassesSingleDecision.Busy
        else -> GlassesSingleDecision.Start
    }

    /** 结论 → 语音回显原因（文案在 `GlassesVoiceFeedback`，≤20 字、无技术词）。 */
    fun denyPrompt(decision: GlassesSingleDecision): VoicePrompt = when (decision) {
        GlassesSingleDecision.NotReady -> VoicePrompt.FAIL_NOT_READY
        GlassesSingleDecision.NoPhoto -> VoicePrompt.FAIL_NO_PHOTO
        GlassesSingleDecision.Busy -> VoicePrompt.FAIL_ALREADY_RUNNING
        GlassesSingleDecision.Start -> VoicePrompt.FAIL_GENERIC
    }
}
