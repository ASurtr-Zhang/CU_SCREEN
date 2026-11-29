package com.asurtr.cuso4__v1.util

import com.asurtr.cuso4__v1.ble.BLEConstants

/**
 * **YUV 平面的"中心裁切 + 下采样到 240×240"**（P3 的数学部分，纯 Kotlin、零 Android 依赖）。
 *
 * ## 为什么单独一个文件
 * P3 把取帧从 `MediaMetadataRetriever.getScaledFrameAtTime`（每帧重新 seek 到关键帧再解到目标帧）
 * 换成 `MediaCodec` **顺序解码**。解码出来的是一整张 `YUV_420_888` 图（4K 就是 8.3MB 的 Y 平面），
 * 要自己裁成中心正方、再降到 240×240。**这一段最容易错**（stride / pixelStride / 奇数尺寸 /
 * 半分辨率色度），而且它**完全可以离线单测** —— 所以把它从 `MediaCodec` 那堆样板里抽出来，
 * 放进这个只用 `ByteArray` 的纯函数里（见 `YuvScaleTest`）。
 *
 * ## 与既有几何规则的关系
 * 裁切窗口来自 [FrameGeometry.centerCropRect]（**同一个函数**：图片/GIF/MP4 共用一条裁切规则），
 * 目标是 [BLEConstants.CU_FRAME_WIDTH]×[BLEConstants.CU_FRAME_HEIGHT] 与
 * [BLEConstants.CU_CHROMA_WIDTH]×[BLEConstants.CU_CHROMA_HEIGHT] —— 与 `kind=3/4` 的平面尺寸一致。
 *
 * ## 采样方式：每格 K×K 网格平均（`grid`）
 * 4K → 240 是 **1:9 抽取**。逐点取样（最近邻）会有明显锯齿，而"整格全平均"的代价是
 * 每帧 810 万次读取（566 帧 ⇒ 46 亿次，ART 上要几分钟）⇒ 取中间：
 * **每个输出像素在其对应的源格子里均匀取 `grid×grid` 个点求平均**。
 * `grid=2` 时每帧约 34 万次读取（4K 566 帧 ≈ 2 亿次，秒级），锯齿也远小于最近邻。
 *
 * ⚠ 与旧路径（Android 的 `Bitmap.createScaledBitmap`）**不是逐像素相同**：重采样核不同。
 * 几何完全一致（同一个中心正方窗口、同一个目标尺寸），差异只在重采样细节。
 */
internal object YuvScale {

    /**
     * 一个平面（Y 或 Cb/Cr）的**只读视图**：带 stride 与 pixelStride。
     *
     * `rowStride` 可能大于 `width`（解码器按 16/32/64 对齐），半平面（NV12/NV21 风格）里
     * 色度的 `pixelStride` 常是 2 ⇒ 取像素必须按这两个 stride 算下标, 不能当紧凑数组。
     */
    internal class PlaneView(
        private val data: ByteArray,
        val rowStride: Int,
        val pixelStride: Int,
        val width: Int,
        val height: Int
    ) {
        fun at(x: Int, y: Int): Int {
            val xx = x.coerceIn(0, width - 1)
            val yy = y.coerceIn(0, height - 1)
            return data[yy * rowStride + xx * pixelStride].toInt() and 0xFF
        }
    }

    /** 默认采样网格（见文件头说明：代价与锯齿的折中） */
    const val DEFAULT_GRID = 2

    /**
     * 中心正方裁切 + 下采样，写出 240×240 的 Y 与 120×120 的 Cb/Cr。
     *
     * @param y 亮度平面（尺寸应为 `w×h`）
     * @param cb / @param cr 色度平面（尺寸应为 `w/2 × h/2`；不是也按"半分辨率"处理，越界会被钳位）
     * @param w / @param h 解码出来的**真实**尺寸（不是请求尺寸）
     * @param grid 每格采样网格（≥1）；1 = 最近邻
     * @param out 目标三平面缓冲（必须已是 240×240 / 120×120 的尺寸）
     */
    fun centerScale(
        y: PlaneView,
        cb: PlaneView,
        cr: PlaneView,
        w: Int,
        h: Int,
        out: CuFileGenerator.Ycbcr420Planes,
        grid: Int = DEFAULT_GRID
    ) {
        val crop = FrameGeometry.centerCropRect(w, h)     // [x, y, side]
        val x0 = crop[0]
        val y0 = crop[1]
        val side = crop[2]
        val tw = BLEConstants.CU_FRAME_WIDTH
        val th = BLEConstants.CU_FRAME_HEIGHT
        val cw = BLEConstants.CU_CHROMA_WIDTH
        val ch = BLEConstants.CU_CHROMA_HEIGHT
        val k = if (grid < 1) 1 else grid

        // ── 亮度：每个输出像素在源格子里取 k×k 个点平均 ──
        for (oy in 0 until th) {
            val ya = y0 + oy * side / th
            val yb = maxOf(ya + 1, y0 + (oy + 1) * side / th)
            for (ox in 0 until tw) {
                val xa = x0 + ox * side / tw
                val xb = maxOf(xa + 1, x0 + (ox + 1) * side / tw)
                out.y[oy * tw + ox] = average(y, xa, ya, xb, yb, k).toByte()
            }
        }
        // ── 色度：源色度已经是半分辨率 ⇒ 裁切窗口也折半 ──
        val cx0 = x0 / 2
        val cy0 = y0 / 2
        val cside = side / 2
        for (oy in 0 until ch) {
            val ya = cy0 + oy * cside / ch
            val yb = maxOf(ya + 1, cy0 + (oy + 1) * cside / ch)
            for (ox in 0 until cw) {
                val xa = cx0 + ox * cside / cw
                val xb = maxOf(xa + 1, cx0 + (ox + 1) * cside / cw)
                out.cb[oy * cw + ox] = average(cb, xa, ya, xb, yb, k).toByte()
                out.cr[oy * cw + ox] = average(cr, xa, ya, xb, yb, k).toByte()
            }
        }
    }

    /** 在 `[xa,xb) × [ya,yb)` 里均匀取 `k×k` 个点求平均（越界由 [PlaneView.at] 钳位） */
    private fun average(p: PlaneView, xa: Int, ya: Int, xb: Int, yb: Int, k: Int): Int {
        val w = xb - xa
        val h = yb - ya
        if (w <= 1 && h <= 1) return p.at(xa, ya)
        var sum = 0
        var n = 0
        val sx = if (w <= k) 1 else w / k
        val sy = if (h <= k) 1 else h / k
        var dy = 0
        while (dy < h) {
            var dx = 0
            while (dx < w) {
                sum += p.at(xa + dx, ya + dy)
                n++
                dx += sx
            }
            dy += sy
        }
        return if (n == 0) p.at(xa, ya) else (sum + n / 2) / n
    }
}
