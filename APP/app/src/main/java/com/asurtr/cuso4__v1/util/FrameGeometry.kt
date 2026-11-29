package com.asurtr.cuso4__v1.util

/**
 * "任意源位图 → 240×240 帧" 的**几何规则唯一实现**（纯算术, 零 Android 依赖）。
 *
 * 三条素材通路（图片 / GIF / MP4）最后都必须落到同一套几何上，否则会出现
 * "缩略图 ≠ 预览 ≠ 设备实际播放" —— 这个工程的每一处画面都必须满足
 * **所见即所播**（见 `压缩算法思路_kind4_V3.md` 的读者契约）。
 *
 * 因此把两件事从位图操作里**提出来**变成纯函数（可 JVM 单测）:
 *  · [centerCropRect] —— 中心正方裁切的矩形：取短边、居中;
 *  · [rotationToApply] —— 视频方向元数据要不要自己应用（[ImageProcessor] 只负责照着执行）;
 *  · [scaledRequestFor] —— 向系统解码器请求的缩放尺寸：短边 = 目标边长，省内存与 CPU。
 */
object FrameGeometry {

    /**
     * 中心正方裁切（取短边、居中）: 返回 `[x, y, side]`。
     *
     * 与既有 `ImageProcessor.centerCropScale` **逐字同规则**（本函数就是它的几何来源）:
     * `side = min(w, h)`、`x = (w − side) / 2`、`y = (h − side) / 2`（整除 ⇒ 余数落在右侧/下侧）。
     * 尺寸非法（≤0）⇒ `[0, 0, 0]`，调用方据此拒绝而不是裁出一个空图。
     */
    fun centerCropRect(width: Int, height: Int): IntArray {
        if (width <= 0 || height <= 0) return intArrayOf(0, 0, 0)
        val side = minOf(width, height)
        return intArrayOf((width - side) / 2, (height - side) / 2, side)
    }

    /**
     * 向系统解码器请求的缩放尺寸: **短边 = [target]**，长边按原比例（四舍五入，且 ≥ [target]）。
     *
     * 这样做有两个好处（都在 P0 实测里观察）:
     *  · 不把 1080p/4K 的整帧位图拿进内存 —— 只要"短边够 240"这一档;
     *  · 之后的 [centerCropRect] 仍能取到完整的 240×240（长边 ≥ 短边 ⇒ 不会出现要放大才能补满）。
     * 非法尺寸 ⇒ `[0, 0]`（调用方回退到"不请求缩放"）。
     */
    fun scaledRequestFor(width: Int, height: Int, target: Int): IntArray {
        if (width <= 0 || height <= 0 || target <= 0) return intArrayOf(0, 0)
        val short = minOf(width, height)
        val long = maxOf(width, height)
        val scaledLong = ((long.toLong() * target + short / 2) / short).toInt().coerceAtLeast(target)
        return if (width <= height) intArrayOf(target, scaledLong) else intArrayOf(scaledLong, target)
    }

    /**
     * **显示朝向**的尺寸：把方向元数据算进去之后的宽高（不交换像素，只是"观众看到的是哪一边朝上"）。
     *
     * 90/270 ⇒ 交换；0/180/其他 ⇒ 原样。`w`/`h` 非法（≤0）时原样返回，调用方自行判哨兵。
     */
    fun displayDims(width: Int, height: Int, metaRotationDeg: Int): IntArray {
        val meta = ((metaRotationDeg % 360) + 360) % 360
        return if (meta == 90 || meta == 270) intArrayOf(height, width) else intArrayOf(width, height)
    }

    /**
     * **视频方向元数据要不要自己应用**（返回要施加的顺时针角度：0/90/180/270）。
     *
     * 背景：竖着拍的手机视频，MP4 里常常存的是**横向像素 + 一个"请旋转 90°"的元数据**。
     * 这个元数据必须在"MP4 → 240×240 像素"这一步**烧进像素**（只烧一次），否则画面躺倒，
     * 而且中心裁切会**裁错轴**（竖屏该保留上下、实际却砍了上下）。
     *
     * 谁来应用它？`MediaMetadataRetriever` 在**某些**版本/厂商上已经代为旋转，另一些没有 ——
     * Android 没有跨版本保证（这是被反复报告的坑）。因此这里**不假设**，只看**自相矛盾的证据**：
     *
     * | 元数据 | 解出的帧 | 判定 | 动作 |
     * |---|---|---|---|
     * | 90/270 | 横（w > h） | retriever 没帮我们转（自相矛盾） | **我们转** 90/270 |
     * | 90/270 | 竖（w < h） | retriever 已代为旋转 | 0（再转一次就错） |
     * | 90/270 | 正方（w == h） | 无法从尺寸判定 | 0（按"已代为旋转"处理，见下） |
     * | 0 / 180 | 任意 | 尺寸上无从判定 | 0（同上） |
     *
     * **为什么只做"自相矛盾"这一支**：这是唯一"证据充分"的情形 —— 元数据说竖屏、
     * 像素却是横的，那必然是没人转过。其余情形（含 180° 与正方帧）若我们也动手，就会在
     * "retriever 已经转过"的主流行为上**转两次**，把画面弄反。方向元数据是否被系统应用，
     * 在真机上有 `CUVID rotation=…` 诊断行可对表（见 DEBUG-TODO 的上板核对清单）：
     * 若实测发现某支永远不成立，把该支与诊断一起删掉，不留死代码。
     */
    fun rotationToApply(metaRotationDeg: Int, decodedWidth: Int, decodedHeight: Int): Int {
        val meta = ((metaRotationDeg % 360) + 360) % 360
        if (meta != 90 && meta != 270) return 0
        return if (decodedWidth > decodedHeight) meta else 0
    }
}
