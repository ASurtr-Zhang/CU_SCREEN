package com.asurtr.cuso4__v1.util

import android.content.Context
import android.media.Image
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.util.Log
import com.asurtr.cuso4__v1.ble.BLEConstants
import java.nio.ByteBuffer

/**
 * **顺序硬件解码**（P3）：一次线性过完裁剪窗口，把需要的帧直接写成 240×240 的三平面。
 *
 * ## 为什么快
 * 旧路径 `MediaMetadataRetriever.getScaledFrameAtTime` **每帧**都要"seek 到前一个关键帧 →
 * 从那里解到目标帧"；4K 素材上单帧几百毫秒, 几百帧就是十几分钟。
 * 这里改成 **`MediaCodec` 线性解码**：整段只过一遍码流, 每个样本只解一次,
 * 中间不需要的帧直接丢掉（不做颜色转换/缩放）, 因此 4K 素材的量级从"分钟"降到"秒"。
 *
 * ## 边界（都由调用方判断后再决定是否走这条路）
 *  · 只处理**三平面**形态（`kind=3` / `kind=4`）：565 档仍走既有取帧路径（短素材, ≤63 帧）;
 *  · 需要**方向自校正为 0**：要自己转 90° 的情况仍走既有路径（旋转与裁切/下采样叠加容易出错,
 *    而那种素材占比很低 —— 元数据 90/270 且解码器没代为旋转时才发生）;
 *  · 需要**真实样本 PTS**（容器读不出时间戳时无法按 PTS 对齐, 走既有路径）。
 *
 * 任何一步不成立就抛 [UnsupportedException]，由调用方**无缝回退**到既有路径 ——
 * 宁可用慢的路子, 也不能因为解码器差异让生成失败。
 *
 * ## 这一层的职责边界
 * 解码器/缓冲/格式协商/时间戳对齐都在这里（薄薄一层样板）;
 * "中心裁切 + 下采样"的数学在 [YuvScale]（纯 Kotlin、可单测）。
 */
internal object VideoDecoder {

    private const val TAG = "VideoDecoder"

    /** 解不出来时抛这个 ⇒ 调用方回退（不是"生成失败"） */
    class UnsupportedException(message: String, cause: Throwable? = null) : Exception(message, cause)

    /** PTS 对齐容差（µs）：样本时间戳本来就是从同一个容器读的, 正常应当精确相等 */
    private const val PTS_TOLERANCE_US = 2_000L

    /** 单次 dequeue 的等待上限（µs）：够长到不空转, 够短到能及时响应取消 */
    private const val DEQUEUE_TIMEOUT_US = 10_000L

    private const val MAX_INPUT_RETRY = 200

    /**
     * 顺序解码 [neededPtsUs] 这些时刻的帧, 按 [store] 的形态写进去（**只支持 `PLANES_420`**）。
     *
     * @param neededPtsUs 需要的源帧 PTS（µs, **升序**, 与 `store` 下标一一对应）
     * @param onProgress 已写入 [done] / 共 [total]
     * @param guard 取消判据（每个输出帧检查一次）
     * @return 实际写入的帧数（正常等于 `neededPtsUs.size`）
     * @throws UnsupportedException 解码管线不可用 / 颜色格式不是 flexible YUV / 容器无视频轨
     * @throws kotlinx.coroutines.CancellationException 被取消
     */
    fun decodeInto(
        context: Context,
        uri: Uri,
        neededPtsUs: LongArray,
        store: FrameStore,
        guard: CuFileGenerator.RunGuard?,
        onProgress: ((Int, Int) -> Unit)?
    ): Int {
        require(store.form == FrameStore.Form.PLANES_420) {
            "顺序硬解只产出三平面（实际形态 ${store.form}）"
        }
        if (neededPtsUs.isEmpty()) return 0

        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        var image: Image? = null
        try {
            extractor.setDataSource(context, uri, null)
            val track = selectVideoTrack(extractor)
                ?: throw UnsupportedException("容器里没有视频轨")
            val format = extractor.getTrackFormat(track)
            val mime = format.getString(MediaFormat.KEY_MIME)
                ?: throw UnsupportedException("视频轨没有 mime")
            extractor.selectTrack(track)
            // 从"第一个需要的帧"往前找最近的同步帧: 顺序解码的起点
            extractor.seekTo(neededPtsUs[0], MediaExtractor.SEEK_TO_PREVIOUS_SYNC)

            codec = try {
                MediaCodec.createDecoderByType(mime)
            } catch (e: Exception) {
                throw UnsupportedException("没有 ${mime} 的解码器", e)
            }
            try {
                codec.configure(format, null, null, 0)
                codec.start()
            } catch (e: Exception) {
                throw UnsupportedException("解码器配置失败（$mime）", e)
            }

            val info = MediaCodec.BufferInfo()
            var written = 0
            var next = 0                       // 下一个要找的目标下标
            var inputDone = false
            var outputDone = false
            var retry = 0
            val total = neededPtsUs.size

            while (!outputDone) {
                if (guard != null && !guard.isActive()) throw kotlinx.coroutines.CancellationException("生成已取消")

                // ── 喂输入 ──
                if (!inputDone) {
                    val inIndex = codec.dequeueInputBuffer(DEQUEUE_TIMEOUT_US)
                    if (inIndex >= 0) {
                        val buf = codec.getInputBuffer(inIndex)
                        val size = if (buf == null) -1 else extractor.readSampleData(buf, 0)
                        if (size < 0) {
                            codec.queueInputBuffer(
                                inIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM
                            )
                            inputDone = true
                        } else {
                            codec.queueInputBuffer(inIndex, 0, size, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }

                // ── 取输出 ──
                val outIndex = codec.dequeueOutputBuffer(info, DEQUEUE_TIMEOUT_US)
                when {
                    outIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                        // 输入已送完却还没吐帧 ⇒ 最多再等 MAX_INPUT_RETRY 轮, 防死循环
                        if (inputDone && ++retry > MAX_INPUT_RETRY) outputDone = true
                    }

                    outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        retry = 0
                    }

                    outIndex >= 0 -> {
                        retry = 0
                        val eos = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                        val pts = info.presentationTimeUs
                        if (info.size > 0 && next < total) {
                            // 只处理"正好是我们要的那一帧"：解码器按显示序吐帧, 目标 PTS 升序
                            if (pts >= neededPtsUs[next] - PTS_TOLERANCE_US) {
                                image = codec.getOutputImage(outIndex)
                                    ?: throw UnsupportedException("解码器没给出 YUV_420_888 图像（颜色格式不兼容）")
                                try {
                                    writeImage(image, store, next)
                                } finally {
                                    image.close()
                                    image = null
                                }
                                written++
                                next++
                                onProgress?.invoke(written, total)
                            }
                        }
                        codec.releaseOutputBuffer(outIndex, false)
                        if (eos || next >= total) outputDone = true
                    }
                }
            }
            if (written < total) {
                throw UnsupportedException("顺序解码只拿到 $written/$total 帧")
            }
            logD("CUVID decode mime=$mime frames=$written")
            return written
        } catch (e: UnsupportedException) {
            throw e
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            throw UnsupportedException("顺序解码失败: ${e.javaClass.simpleName}: ${e.message}", e)
        } finally {
            runCatching { image?.close() }
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { extractor.release() }
        }
    }

    private fun selectVideoTrack(extractor: MediaExtractor): Int? {
        for (i in 0 until extractor.trackCount) {
            val mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME) ?: continue
            if (mime.startsWith("video/")) return i
        }
        return null
    }

    /**
     * 把一帧 `YUV_420_888` 写进 [store] 的第 [slotIndex] 格。
     *
     * 只做"取三平面视图 → 交给 [YuvScale]"两件事：stride/pixelStride 差异、奇数尺寸、
     * 半平面的色度布局都在 [YuvScale] 里处理（那边可单测）。
     */
    private fun writeImage(image: Image, store: FrameStore, slotIndex: Int) {
        val w = image.width
        val h = image.height
        if (w <= 0 || h <= 0) throw UnsupportedException("解码帧尺寸非法: ${w}x$h")
        if (w < BLEConstants.CU_FRAME_WIDTH || h < BLEConstants.CU_FRAME_HEIGHT) {
            // 比目标还小: 中心裁切 + 下采样会变成"上采样", 几何含义变了 ⇒ 回退到既有路径
            throw UnsupportedException("解码帧太小（${w}x$h）")
        }
        val planes = image.planes
        if (planes.size < 3) throw UnsupportedException("解码帧不是三平面（planes=${planes.size}）")
        val y = view(planes[0], w, h)
        val cb = view(planes[1], w / 2, h / 2)
        val cr = view(planes[2], w / 2, h / 2)
        val out = CuFileGenerator.Ycbcr420Planes(
            ByteArray(BLEConstants.CU_Y_BYTES),
            ByteArray(BLEConstants.CU_CHROMA_BYTES),
            ByteArray(BLEConstants.CU_CHROMA_BYTES)
        )
        YuvScale.centerScale(y, cb, cr, w, h, out)
        store.putPlanes(slotIndex, out)
    }

    /** `Image.Plane` → [YuvScale.PlaneView]（拷成 `ByteArray`：`ByteBuffer` 随 image 关闭失效） */
    private fun view(plane: Image.Plane, width: Int, height: Int): YuvScale.PlaneView {
        val buf: ByteBuffer = plane.buffer
        val data = ByteArray(buf.remaining())
        buf.get(data)
        return YuvScale.PlaneView(data, plane.rowStride, plane.pixelStride, width, height)
    }

    private fun logD(message: String) = safeLog { Log.d(TAG, message) }

    /** 与工程其它日志出口同一约定：日志桩抛异常不得影响业务结果 */
    private inline fun safeLog(block: () -> Unit) {
        try {
            block()
        } catch (_: Throwable) {
            // 纯 JVM 环境下 Log 是"一调用就抛"的桩
        }
    }
}
