package com.asurtr.cuso4__v1.glasses

import com.asurtr.cuso4__v1.util.CuFileGenerator

/** 队列满时的明确策略（P3 任务书要求二选一并测试）。 */
enum class GlassesQueueFullPolicy {
    /**
     * **拒绝新照片并提示**（不做“丢最旧”）。
     *
     * 不选“丢弃最旧”的原因：那会悄悄删掉用户已经拍好/马上要生成的队列项，
     * 而队列里可能混着用户从相册加入的图片；宁可让用户先清理，也不替用户做删除决定。
     */
    REJECT,
}

/** 多照片追加的结论（纯数据，VM 与单测共用）。 */
sealed interface GlassesPhotoAppendDecision {
    data object Append : GlassesPhotoAppendDecision
    data class Reject(val reason: GlassesAppendReject) : GlassesPhotoAppendDecision
}

/**
 * P3e：一次拍照的落点。
 *
 * 只由**当前拍照模式**决定，与“一次拍几张”无关（一次命令永远只拍 1 张）；
 * 语音“拍照”在两种模式下语义相同，差别仅是替换单张槽还是追加图片队列。
 */
enum class GlassesPhotoLane {
    /** 单张模式：新照片替换旧照片，只留 1 张，不碰图片队列。 */
    SINGLE_SLOT,

    /** 多张模式：追加到既有图片队列末尾（容量/REJECT 策略不变）。 */
    MULTI_QUEUE,
}

/** 拍照模式 → 落点（纯函数，控制器与单测共用同一口径）。 */
fun GlassesCaptureMode.photoLane(): GlassesPhotoLane = when (this) {
    GlassesCaptureMode.SINGLE -> GlassesPhotoLane.SINGLE_SLOT
    GlassesCaptureMode.MULTI -> GlassesPhotoLane.MULTI_QUEUE
}

/**
 * 多照片列表的**入队策略**（P3 §7.3 / P3b 语义收口 / **P3c 删除间隔**）。
 *
 * ## P3c 定稿
 *  · **拍照没有最小间隔**：不再有 `multiIntervalSec`、20 秒/5 秒门控，也不再把“间隔”
 *    写进新追加照片的 `delayMs`（多张的每张默认停留由队列项自己的 1 s 口径决定）；
 *  · **没有生成防抖定时器**：`autoGen` 开时拍完立刻生成；上一次生成未结束只记一条
 *    “待生成”（只保留最新一张），当前生成结束后由事件驱动再跑（见 `GlassesAutoGenPending`）；
 *  · **单张模式**仍是“新照片替换旧照片”，其 `.cu` 用 [SINGLE_PHOTO_STAY_MS] 持久显示
 *    （这是**播放停留**，不是拍照间隔）；
 *  · 队列满 ⇒ **[GlassesQueueFullPolicy.REJECT]**，不追加、不删旧、屏上给“队列已满，请先清理”；
 *  · 队列里有文字/GIF/视频/导入 ⇒ 拒绝（沿用 P2；`addImages` 会清素材，绝不走）。
 *
 * 纯函数/纯状态，不碰 Android、不读 ViewModel。
 */
object GlassesPhotoQueuePolicy {

    /**
     * 单张模式的**播放停留**（ms）：1 h 持久显示（`CuFileGenerator.MAX_IMAGE_DELAY_MS`）。
     *
     * 单张 `.cu` 只有一帧；这个值决定播放器多久后切下一份素材，**不是**拍照/生成间隔。
     */
    const val SINGLE_PHOTO_STAY_MS = CuFileGenerator.MAX_IMAGE_DELAY_MS

    /** 当前生效的队列满策略（只读给诊断/屏文案用）。 */
    val FULL_POLICY: GlassesQueueFullPolicy = GlassesQueueFullPolicy.REJECT

    /**
     * 追加前置校验（VM 在裁切前后各调一次；纯函数保证两处口径一致）。
     *
     * 判定顺序固定：导入模式 → 非图片素材 → 容量未知/已满 → 允许追加。
     */
    fun decide(
        imported: Boolean,
        blocked: Boolean,
        queueSize: Int,
        capacity: Int,
    ): GlassesPhotoAppendDecision = when {
        imported -> GlassesPhotoAppendDecision.Reject(GlassesAppendReject.IMPORTED)
        blocked -> GlassesPhotoAppendDecision.Reject(GlassesAppendReject.OTHER_MATERIAL)
        capacity <= 0 -> GlassesPhotoAppendDecision.Reject(GlassesAppendReject.FULL)
        queueSize >= capacity -> GlassesPhotoAppendDecision.Reject(GlassesAppendReject.FULL)
        else -> GlassesPhotoAppendDecision.Append
    }
}
