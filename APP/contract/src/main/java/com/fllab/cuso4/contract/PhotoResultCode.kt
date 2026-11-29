package com.fllab.cuso4.contract

/**
 * 照片处理结果码（`PhotoResult.code` 的权威定义，0..9）。
 *
 * 与 [ErrorCode] 分开：照片有“队列满/导入只读/端口不可用”等专有分支，
 * 不能复用命令结果码，否则 ext 无法给出准确屏显。
 *
 * 设计依据：`_audit/DESIGN_眼镜扩展APK_V1.md` §5.4。
 *
 * @see PhotoResult
 */
enum class PhotoResultCode(val code: Int) {
    /** 单张已保存并直生。 */
    SAVED_SINGLE(0),

    /** 已加入多张队列（`queueIndex/queueTotal` 有效）。 */
    QUEUED(1),

    /** 队列已满（拒绝，不丢旧项）。 */
    QUEUE_FULL(2),

    /** 队列里有非图片素材（文字/GIF/视频/导入）。 */
    NON_IMAGE_MATERIAL(3),

    /** 导入模式只读。 */
    IMPORT_READ_ONLY(4),

    /** 队列端口不可用（host Activity 不在）。 */
    PORT_UNAVAILABLE(5),

    /** 图片过大/解码失败。 */
    PHOTO_INVALID(6),

    /** 落盘/裁切/复制失败。 */
    PHOTO_IO_FAILED(7),

    /** 忙（分发/生成中）。 */
    BUSY(8),

    /** 重复照片（captureId/内容去重）。 */
    DUPLICATE(9);

    companion object {
        private val BY_CODE = entries.associateBy { it.code }

        @JvmStatic
        fun fromCode(code: Int): PhotoResultCode? = BY_CODE[code]

        @JvmStatic
        fun isKnown(code: Int): Boolean = BY_CODE.containsKey(code)
    }
}
