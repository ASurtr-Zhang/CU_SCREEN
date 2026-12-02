package com.asurtr.cuso4__v1.glasses

import java.io.File

/** 眼镜照片入队被拒的原因（由 [GlassesQueueBridge] ↔ `ImageQueueViewModel` 传递）。 */
enum class GlassesAppendReject {
    /** 当前队列是导入的 `.cu`（只读）。 */
    IMPORTED,

    /** 队列里有文字/GIF/视频素材；追加图片会破坏“一个 .cu 只能一种素材”。 */
    OTHER_MATERIAL,

    /** 图片张数已到容量上限。 */
    FULL,

    /** 裁切/落盘失败。 */
    IMAGE_FAILED,
}

/** 眼镜照片入队结果。 */
sealed interface GlassesAppendResult {
    /** 已追加到末尾；[index] 0 基，[total] 是追加后的总项数。 */
    data class Ok(val index: Int, val total: Int) : GlassesAppendResult

    data class Rejected(val reason: GlassesAppendReject) : GlassesAppendResult
}

/**
 * 眼镜 → **现有图片页队列**的端口（V2 §2.2 C19/C20，P2 起用）。
 *
 * 实现方必须是 Activity 作用域里的**同一个** `ImageQueueViewModel`（`GlassesQueueBridge`），
 * 不允许另开一套队列。P2 只暴露只读查询 + “追加一张已拍照片”：
 *  · 追加**不取消生成、不清文字/GIF/视频**（非图片素材存在时直接拒绝）；
 *  · 不做 `takePhoto`（拍照由控制器负责），端口只处理“已经落盘的照片”。
 */
interface GlassesQueuePort {

    /** 当前队列项数（图片页看到的同一个数）。 */
    fun queueSize(): Int

    /** 当前档位/压缩开关下的图片张数上限。 */
    fun capacity(): Int

    /** 队列里是否有非图片素材（文字/GIF/视频/导入）。 */
    fun hasBlockingMaterial(): Boolean

    /**
     * 把一张已落盘的 WebP 追加到队列末尾。
     *
     * @param delayMs 这一张在设备上的**播放停留**（ms）；P3c 多张模式不传（默认 1 s），
     *   与“拍照间隔”无关；前面已有照片的 delay 不变。越界由实现钳到生成器合法范围。
     * 回调在主线程；失败时**不改动现有队列**。
     */
    fun appendPhoto(
        file: File,
        delayMs: Long = DEFAULT_PHOTO_DELAY_MS,
        clearQueue: Boolean = false,
        onResult: (GlassesAppendResult) -> Unit,
    )

    /**
     * P5c：用**现有队列**启动一次生成（与图片页“生成”按钮同一条 `generateCuFile`）。
     *
     * @return true = 生成已受理/已启动；false = 队列空、有互斥素材或端口不可用。
     *   异步完成仍由 `GenerationController.result` 通知（不在这里等结果）。
     */
    fun generate(): Boolean = false

    companion object {
        /** 眼镜照片默认**播放停留**（P3c：与拍照间隔无关；单张走 [GlassesPhotoQueuePolicy.SINGLE_PHOTO_STAY_MS]）。 */
        const val DEFAULT_PHOTO_DELAY_MS = 1_000L
    }
}
