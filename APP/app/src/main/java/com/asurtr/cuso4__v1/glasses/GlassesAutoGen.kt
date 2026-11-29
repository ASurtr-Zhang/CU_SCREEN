package com.asurtr.cuso4__v1.glasses

/**
 * autoGen 的触发来源：单张直生 / 多张队列。
 *
 * 两种来源生成结束后的收尾完全不同（单张走 `GLASSES_SINGLE` 槽，多张走图片队列），
 * 所以 pending 必须记住“是谁要生成”，不能只用一个 boolean。
 */
enum class GlassesAutoGenKind {
    SINGLE,
    MULTI,
}

/** 一次拍照后的 autoGen 纯结论。 */
sealed interface GlassesAutoGenAction {
    /** 本机没有生成在跑：立即走单张直生 / 队列生成。 */
    data object GenerateNow : GlassesAutoGenAction

    /** 已有生成在跑：只记“待生成”，等当前生成结束再跑。 */
    data class Pending(val kind: GlassesAutoGenKind) : GlassesAutoGenAction

    /** autoGen 关闭：只入队/替换，不自动生成。 */
    data object Off : GlassesAutoGenAction
}

/**
 * **autoGen 事件驱动串行化**的纯状态（P3c；替代 1.5 s 防抖定时器）。
 *
 * 口径：
 *  1. `autoGen` 开 + 没有生成在跑 ⇒ [GlassesAutoGenAction.GenerateNow]；
 *  2. `autoGen` 开 + 上一次生成未结束 ⇒ 只保留**一条** pending（新请求覆盖旧请求，
 *     “只保留最新一张”）；不排队、不累计次数；
 *  3. 一次生成结束（成功/失败）⇒ [onGenerationFinished] 取出 pending；autoGen 已关则丢弃；
 *  4. 不引入固定延迟：何时再跑完全由“生成结束”这个事件触发。
 *
 * 线程：控制器主线程调用；本类不做同步（与控制器一致，主线程串行）。
 * 纯逻辑：不读 Android、不触发任何定时器，单测可直接穷举。
 */
class GlassesAutoGenPending {

    private var pending: GlassesAutoGenKind? = null

    /** 当前待生成的来源（`null` = 没有 pending）。 */
    fun pending(): GlassesAutoGenKind? = pending

    val hasPending: Boolean get() = pending != null

    /**
     * 拍照成功（单张槽替换 / 多张追加完成）后调用。
     *
     * @param autoGen 当前开关值
     * @param generating 本机是否已有生成在跑（`GenerationController.isRunning()`）
     * @param kind 本次拍照来源
     */
    fun onPhoto(
        autoGen: Boolean,
        generating: Boolean,
        kind: GlassesAutoGenKind,
    ): GlassesAutoGenAction = when {
        !autoGen -> {
            pending = null
            GlassesAutoGenAction.Off
        }

        generating -> {
            // 只保留最新一张：后来的请求覆盖先前的 pending，不累计
            pending = kind
            GlassesAutoGenAction.Pending(kind)
        }

        else -> {
            pending = null
            GlassesAutoGenAction.GenerateNow
        }
    }

    /** 当前生成已结束、autoGen 仍开：取出 pending（调用方负责真正启动）。 */
    fun onGenerationFinished(autoGen: Boolean): GlassesAutoGenKind? {
        val finished = pending
        pending = null
        return if (autoGen) finished else null
    }

    /**
     * 启动时发现仍有生成在跑（事件竞态，如手动生成刚被受理）⇒ 把请求放回 pending。
     *
     * 数量仍为 1：覆盖而不是追加。
     */
    fun defer(kind: GlassesAutoGenKind) {
        pending = kind
    }

    /** 开关关闭 / 切换模式 / 会话结束 / 取消：丢弃 pending。 */
    fun clear() {
        pending = null
    }
}
