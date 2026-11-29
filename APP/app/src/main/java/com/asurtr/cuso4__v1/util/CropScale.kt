package com.asurtr.cuso4__v1.util

import android.graphics.Bitmap

/**
 * "任意源位图 → `target`×`target` 帧"的**执行器**（几何规则在 [FrameGeometry.centerCropRect]）。
 *
 * 单独成一个文件（而不是留在 `ImageProcessor` 里）有两个原因：
 *  · **依赖面要小**：`ImageProcessor` 还要 `BitmapFactory`/`ExifInterface`/`ImageDecoder`，
 *    而 MP4 取帧只需要"裁切+缩放"这一点能力 ⇒ 让它依赖这个只有 `Bitmap` 的小文件，
 *    于是整条 MP4 通路（[VideoSource]）能进 JVM harness 一起编译（见 harness 的 stubsrc）；
 *  · **口径要显眼**：图片入队裁切、UI 缩略图/预览、GIF 取帧、MP4 取帧**都归这一个函数**，
 *    "缩略图 = 预览 = 设备实际播放"这条契约才有单一落点。
 */
internal fun centerCropScale(src: Bitmap, target: Int): Bitmap {
    val rect = FrameGeometry.centerCropRect(src.width, src.height)
    val size = rect[2]
    if (size <= 0) return src
    val x = rect[0]
    val y = rect[1]
    val square = if (x == 0 && y == 0 && size == src.width && size == src.height) {
        src
    } else {
        Bitmap.createBitmap(src, x, y, size, size).also { if (it !== src) src.recycle() }
    }

    if (square.width == target && square.height == target) return square

    val scaled = Bitmap.createScaledBitmap(square, target, target, true)
    if (scaled !== square) square.recycle()
    return scaled
}
