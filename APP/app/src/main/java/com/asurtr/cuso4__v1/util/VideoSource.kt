package com.asurtr.cuso4__v1.util

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.util.Log
import com.asurtr.cuso4__v1.ble.BLEConstants

/**
 * **MP4（以及任何"带真实时间戳的视频容器"）的唯一接触点**。
 *
 * 这个工程里只有这一个文件 import `android.media.*`：上层（[CuFileGenerator]、ViewModel、UI）
 * 只看到 [VideoInfo] 与"给我第 N 个时间点的 240×240 位图"，因此
 *  · 换解码实现（例如将来改 `MediaCodec` 顺序解码）**不动上层**；
 *  · 纯算术（时序 [VideoTiming] / 几何 [FrameGeometry]）留在无 Android 依赖的文件里，可 JVM 单测。
 *
 * ## 分工（职责边界写死，避免两处口径）
 *  · **时序**用 `MediaExtractor` 只读**样本 PTS**（不解码）：精确、支持变帧率、与"能不能取到帧"解耦；
 *  · **画面**用 `MediaMetadataRetriever` 按 PTS 取一帧，并**只请求"短边 = 目标"的缩放盒**（省内存/CPU）；
 *  · **方向**：要不要自己旋转由 [FrameGeometry.rotationToApply] 决定，且**每份视频只判定一次**
 *    （见 [probeRotationDeg]）——判定结果对整份视频一致，不会出现"前几帧转了、后几帧没转"。
 *
 * ## 为什么方向要"探一次"
 * `MediaMetadataRetriever` 会不会**代为应用**方向元数据，Android 没有跨版本/跨厂商保证。
 * 更麻烦的是: [MediaMetadataRetriever.getScaledFrameAtTime] 返回的位图尺寸**就是我们请求的尺寸**
 * （宽高比不符时会拉伸）⇒ 拿"解出来的宽高"当场判断已经太晚（它必然等于我们请求的值）。
 * 所以在 [readInfo] 里用**未缩放**的一帧做探针：
 *  · 元数据说 90/270、探针帧却是横的 ⇒ 它**没有**代为旋转 ⇒ 我们自己转，且请求盒按**原始**朝向算；
 *  · 其余 ⇒ 按"已代为旋转"处理（主流行为），请求盒按**显示**朝向算，我们不转。
 * 两条分支的取值都由纯函数给出（[FrameGeometry.displayDims] / [rotationToApply]），可单测；
 * 真机上有 `CUVID` 诊断行可对表（见 DEBUG-TODO 的上板核对清单）。
 */
object VideoSource {

    private const val TAG = "VideoSource"

    /** 样本时间戳的收集上限（≈55 分钟 @30fps）：防病态容器把内存吃光。 */
    private const val MAX_SAMPLES = 100_000

    /**
     * 一份视频的**只读元信息**（不含任何位图）。
     *
     * @param width/height 编码分辨率（容器里记的，**未**考虑方向元数据）
     * @param rotationDeg 容器里的方向元数据（0/90/180/270；缺失记 0）
     * @param durationMs 容器时长（µs → ms，向上取整）
     * @param sampleTimesUs 视频轨**全部样本**的 PTS，升序（µs）
     * @param containerFpsX1000 容器声明的帧率（×1000）；缺失/为 0 记 0
     * @param selfRotateDeg 我们要自己施加的旋转（0/90/270），由探针定下（见 [probeRotationDeg]）
     * @param requestWidth/requestHeight 向解码器请求的缩放盒（与解码器实际吐出的朝向一致）
     */
    class VideoInfo(
        val width: Int,
        val height: Int,
        val rotationDeg: Int,
        val durationMs: Long,
        val sampleTimesUs: LongArray,
        val containerFpsX1000: Int,
        val selfRotateDeg: Int,
        val requestWidth: Int,
        val requestHeight: Int
    ) {
        val frameCount: Int get() = sampleTimesUs.size

        /** 显示朝向的尺寸（把方向元数据算进去）—— 只用于显示与预估。 */
        val displayWidth: Int get() = FrameGeometry.displayDims(width, height, rotationDeg)[0]
        val displayHeight: Int get() = FrameGeometry.displayDims(width, height, rotationDeg)[1]

        /** 源帧率（×1000）：容器给了就用它，否则样本间隔中位数反推，都不行记 0。 */
        val fpsX1000: Int get() = VideoTiming.fpsX1000Of(sampleTimesUs, containerFpsX1000)
    }

    /**
     * 读元信息（**不解码画面**，只做一次"未缩放探针帧"来定方向）。
     *
     * 失败（无视频轨 / 容器读不出 / 时长非正）返回 null，调用方给用户可执行的提示。
     * 时长与分辨率缺失（0）同样算失败 —— 后面每一步都要用到它们。
     */
    fun readInfo(context: Context, uri: Uri): VideoInfo? {
        val extractor = MediaExtractor()
        var trackIndex = -1
        var width = 0
        var height = 0
        var rotation = 0
        var durationUs = 0L
        var fpsX1000 = 0
        val times = ArrayList<Long>(1024)
        try {
            extractor.setDataSource(context, uri, null)
            for (i in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
                if (!mime.startsWith("video/")) continue
                trackIndex = i
                width = format.intOrZero(MediaFormat.KEY_WIDTH)
                height = format.intOrZero(MediaFormat.KEY_HEIGHT)
                rotation = format.intOrZero(MediaFormat.KEY_ROTATION)
                durationUs = format.longOrZero(MediaFormat.KEY_DURATION)
                fpsX1000 = format.floatX1000(MediaFormat.KEY_FRAME_RATE)
                break
            }
            if (trackIndex < 0) {
                logW("没有视频轨")
                return null
            }
            extractor.selectTrack(trackIndex)
            // 逐样本读时间戳（只 demux、**不读样本数据**）。
            //
            // ⚠ 这里**不要**用 `readSampleData` 判边界: 那会把每个样本的数据都拷进内存
            // —— 一遍等于把整份视频读一遍（150MB 素材上是十几秒的磁盘 IO, 而这段代码
            // 过去还被缩略图路径反复调用 ⇒ UI 直接卡死）。`advance()` 走样本表就够:
            // 样本时间戳与"读没读数据"无关（`sampleTime` 在 `advance()` 之后即为下一帧的时刻）。
            while (times.size < MAX_SAMPLES) {
                val t = extractor.sampleTime
                if (t < 0L) break                       // EOS: 时间戳为 -1
                times.add(t)
                if (!extractor.advance()) break
            }
        } catch (e: Exception) {
            logW("读视频元信息失败: ${e.javaClass.simpleName}: ${e.message}")
            return null
        } finally {
            runCatching { extractor.release() }
        }

        if (width <= 0 || height <= 0 || durationUs <= 0L) {
            logW("视频分辨率/时长不可用: ${width}x$height durationUs=$durationUs")
            return null
        }
        times.sort()

        val durationMs = (durationUs + 999L) / 1000L
        val selfRotate = probeRotationDeg(context, uri, width, height, rotation)
        // 请求盒朝向：自己会转 ⇒ 解码器吐的是**原始**朝向；否则按**显示**朝向
        val request = if (selfRotate != 0) {
            intArrayOf(width, height)
        } else {
            FrameGeometry.displayDims(width, height, rotation)
        }
        val scaled = FrameGeometry.scaledRequestFor(request[0], request[1], BLEConstants.CU_FRAME_WIDTH)
        val info = VideoInfo(
            width = width, height = height, rotationDeg = rotation, durationMs = durationMs,
            sampleTimesUs = times.toLongArray(), containerFpsX1000 = fpsX1000,
            selfRotateDeg = selfRotate, requestWidth = scaled[0], requestHeight = scaled[1]
        )
        logD(
            diagLine(info) + " samples=${info.frameCount} durationMs=${info.durationMs} " +
                    "fpsX1000=${info.fpsX1000} samplesTruncated=${times.size >= MAX_SAMPLES}"
        )
        return info
    }

    /**
     * **方向探针**：取一帧（未缩放、只要关键帧 ⇒ 便宜）看看它到底是横的还是竖的，据此决定：
     *  · 元数据说 90/270、而帧是横的 ⇒ 解码器没代为旋转 ⇒ 返回**元数据角度**（我们自己转）；
     *  · 其余 ⇒ 返回 0（按"已代为旋转"处理，见 [FrameGeometry.rotationToApply] 的完整表）。
     *
     * 探针失败（取不到帧）时按 0 返回 —— 不因为一个诊断性的判断把整份素材拒掉；
     * 真机上用 `CUVID` 行核对（`decoded=WxH` 与 `applied=` 都在里面）。
     */
    private fun probeRotationDeg(
        context: Context,
        uri: Uri,
        width: Int,
        height: Int,
        metaRotationDeg: Int
    ): Int {
        val r = open(context, uri) ?: return 0
        return try {
            val probe = r.getFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
            if (probe == null) {
                logW("方向探针取帧失败（按\"无需自行旋转\"处理）")
                0
            } else {
                val deg = FrameGeometry.rotationToApply(metaRotationDeg, probe.width, probe.height)
                logD(
                    "CUVID probe meta=$metaRotationDeg encoded=${width}x$height " +
                            "decoded=${probe.width}x${probe.height} applied=$deg"
                )
                probe.recycle()
                deg
            }
        } catch (e: Exception) {
            logW("方向探针异常（按\"无需自行旋转\"处理）: ${e.javaClass.simpleName}")
            0
        } finally {
            releaseQuietly(r)
        }
    }

    /** 打开一个解码器（**顺序使用、用完必须 [releaseQuietly]**；它非线程安全）。 */
    fun open(context: Context, uri: Uri): MediaMetadataRetriever? = try {
        MediaMetadataRetriever().apply { setDataSource(context, uri) }
    } catch (e: Exception) {
        logW("打开视频失败: ${e.javaClass.simpleName}: ${e.message}")
        null
    }

    fun releaseQuietly(retriever: MediaMetadataRetriever?) {
        if (retriever == null) return
        runCatching { retriever.close() }.onFailure { runCatching { retriever.release() } }
    }

    /**
     * 取**某个时间点**的一帧并变成 `.cu` 要的 240×240（黑底外的部分由中心裁切负责）。
     *
     * 顺序是固定的（每一步都有理由）：
     *  ① 请求"短边 = 240"的缩放盒 ⇒ 不把 1080p/4K 整帧拿进内存；
     *  ② 需要时自己旋转（[VideoInfo.selfRotateDeg]，整份视频同一个值）；
     *  ③ 中心正方裁切并缩放到 240×240（[ImageProcessor.centerCropScale]，与图片/GIF 同一规则）。
     *
     * 解码失败返回 null（调用方按"这一帧取不到"处理：整份生成失败并给出带帧号的提示）。
     */
    fun frameAt(
        retriever: MediaMetadataRetriever,
        info: VideoInfo,
        ptsUs: Long,
        target: Int = BLEConstants.CU_FRAME_WIDTH
    ): Bitmap? {
        val raw = try {
            retriever.getScaledFrameAtTime(
                ptsUs, MediaMetadataRetriever.OPTION_CLOSEST, info.requestWidth, info.requestHeight
            )
        } catch (e: Exception) {
            logW("取帧异常 pts=${ptsUs}µs: ${e.javaClass.simpleName}: ${e.message}")
            null
        } ?: return null
        val rotated = rotateIfNeeded(raw, info.selfRotateDeg)
        return centerCropScale(rotated, target)
    }

    /** 按 [deg] 顺时针旋转（0 ⇒ 原样返回，不复制位图）。 */
    private fun rotateIfNeeded(src: Bitmap, deg: Int): Bitmap {
        if (deg % 360 == 0) return src
        return try {
            val m = Matrix().apply { postRotate(deg.toFloat()) }
            val out = Bitmap.createBitmap(src, 0, 0, src.width, src.height, m, true)
            if (out !== src) src.recycle()
            out
        } catch (e: Exception) {
            logW("旋转失败（按未旋转处理）: ${e.javaClass.simpleName}")
            src
        }
    }

    /**
     * 队列/预览用的**首帧缩略图**（240×240，走与生成完全相同的那条链：解码 → 必要时旋转 → 中心裁切）。
     *
     * 单独开一个 [MediaMetadataRetriever] 再关掉：`readInfo` 里那个探针帧只用来判方向，
     * 不复用位图可以避免"谁负责回收"的歧义（缩略图归调用方所有）。
     *
     * @param info 调用方**已经读过**的元信息（上层缓存着它）—— 传进来可以省掉
     *   一次"扫全部样本 + 解一帧判方向"。⚠ 只对**同一个 uri** 的 info 有效;
     *   不确定就传 null, 这里会自己读一遍。
     */
    fun thumbnail(
        context: Context,
        uri: Uri,
        target: Int = BLEConstants.CU_FRAME_WIDTH,
        info: VideoInfo? = null
    ): Bitmap? {
        val known = info ?: readInfo(context, uri) ?: return null
        val retriever = open(context, uri) ?: return null
        return try {
            frameAt(retriever, known, known.sampleTimesUs.firstOrNull() ?: 0L, target)
        } finally {
            releaseQuietly(retriever)
        }
    }

    /**
     * 一行诊断（真机核对用；字段与 [readInfo] 的日志一致，便于 `adb logcat | grep CUVID`）。
     */
    fun diagLine(info: VideoInfo): String =
        "CUVID meta=${info.rotationDeg} encoded=${info.width}x${info.height} " +
                "display=${info.displayWidth}x${info.displayHeight} applied=${info.selfRotateDeg} " +
                "request=${info.requestWidth}x${info.requestHeight}"

    private fun MediaFormat.intOrZero(key: String): Int =
        if (containsKey(key)) runCatching { getInteger(key) }.getOrDefault(0) else 0

    private fun MediaFormat.longOrZero(key: String): Long =
        if (containsKey(key)) runCatching { getLong(key) }.getOrDefault(0L) else 0L

    /** 容器帧率可能是 Integer 也可能是 Float（不同封装/厂商不一致）⇒ 两种都试，统一成 ×1000。 */
    private fun MediaFormat.floatX1000(key: String): Int {
        if (!containsKey(key)) return 0
        runCatching { return (getInteger(key) * 1000) }.onFailure { }
        runCatching { return (getFloat(key) * 1000f).toInt() }.onFailure { }
        return 0
    }

    private fun logD(message: String) = safeLog { Log.d(TAG, message) }
    private fun logW(message: String) = safeLog { Log.w(TAG, message) }

    /** 与 [CuFileGenerator]/[CuDecoder] 同一约定：日志桩抛异常不得影响业务结果。 */
    private inline fun safeLog(block: () -> Unit) {
        try {
            block()
        } catch (_: Throwable) {
            // 纯 JVM 环境下 Log 是"一调用就抛"的桩；这里没有可打印的上下文，直接吞掉
        }
    }
}
