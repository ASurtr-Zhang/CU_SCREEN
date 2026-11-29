package com.asurtr.cuso4__v1.util

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import android.util.Log
import android.util.LruCache
import com.asurtr.cuso4__v1.CUSO4Application
import com.asurtr.cuso4__v1.ble.BLEConstants.CU_FRAME_WIDTH
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream

/**
 * 图片来源处理: 加入队列时统一"摆正方向 → 中心裁切 → 缩放 240×240 → 缓存为 JPEG",
 * 队列缩略图再从缓存文件读小图, 避免每次绑定时重新解码原图。
 *
 * 与上一版的区别 (真机反馈"添加图片报错处理图片失败"):
 *   1. 失败不再静默返回 null —— 返回 [CropResult.Fail] 并带上**失败步骤 + 可读原因**,
 *      界面直接显示原因, 日志同步可查; 否则用户只能看到"处理图片失败", 无从定位;
 *   2. 解码首选 [ImageDecoder] (minSdk 31 必然可用): 能读 HEIF/AVIF 等 BitmapFactory
 *      认不出的格式, 并且**自动按 EXIF 摆正方向**; [BitmapFactory] 仅作兜底;
 *   3. 下采样系数取 2 的幂 (Android 只保证 2 的幂语义, 非 2 的幂会被向下取整);
 *   4. `compress()` 返回 false 视为失败, 并删掉写坏的半截文件; 中间位图及时回收。
 */
object ImageProcessor {

    private const val TAG = "ImageProcessor"

    /** 缩略图长边上限 (px) */
    private const val THUMBNAIL_MAX_SIZE = 120

    /** 缩略图内存缓存上限 (约 6MB): 队列反复绑定时避免重复解码 |
     *  内存吃紧或队列清空时整体丢弃 (重新解码即可, 不丢数据) */
    private const val THUMBNAIL_CACHE_BYTES = 6 * 1024 * 1024

    /**
     * 缩略图内存缓存。
     *
     * 用 `by lazy` 是刻意的: 纯逻辑单测会通过反射触碰本对象, 若在对象初始化时就构造
     * Android 的 [LruCache], JVM 单测会因"未 mock 的 Android 类"直接失败。
     */
    private val thumbnailCache by lazy { LruCache<String, Bitmap>(THUMBNAIL_CACHE_BYTES) }

    /** 释放缩略图内存缓存 (内存吃紧 / 清空队列时调用) */
    fun clearThumbnailCache() {
        thumbnailCache.evictAll()
    }

    /** 缓存 JPEG 质量 */
    private const val JPEG_QUALITY = 90

    /** 失败原因保留的最长字符数 (界面提示不宜过长) */
    private const val REASON_MAX_LEN = 60

    /** 裁切缓存结果 */
    sealed class CropResult {
        /** 成功 */
        data class Ok(
            /** 缓存文件对应的 file:// Uri (供 ContentResolver 读取) */
            val cachedUri: Uri,
            /** 缓存文件的绝对路径 */
            val cachedPath: String
        ) : CropResult()

        /** 失败: [step] 失败步骤 (解码/裁切/写入), [reason] 具体原因 */
        data class Fail(val step: String, val reason: String) : CropResult()
    }

    /** 解码结果: [bitmap] 为解码所得 (失败为 null), [reason] 为失败原因 (成功为 null) */
    private class Decoded(val bitmap: Bitmap?, val reason: String?)

    /**
     * 读入源图, 中心正方裁切后缩放为 240×240 并缓存为 JPEG。
     *
     * 读流统一 `use{}` 关闭; 中间位图在写完后回收, 失败时删掉半截缓存文件。
     * 成功后会把缓存文件登记为临时文件, 由 Application 统一清理。
     */
    suspend fun cropAndCache(context: Context, uri: Uri): CropResult = withContext(Dispatchers.IO) {
        val decoded = decodeBitmap(context, uri)
        val source = decoded.bitmap
            ?: return@withContext CropResult.Fail("解码", decoded.reason ?: "未知原因")

        val frame = try {
            centerCropScale(source, CU_FRAME_WIDTH)
        } catch (e: Throwable) {
            if (e is CancellationException) throw e
            source.recycleQuietly()
            return@withContext CropResult.Fail("裁切", describe(e))
        }

        val app = context.applicationContext as CUSO4Application
        val outFile = app.generateCropCachePath()
        val writeError = writeJpeg(outFile, frame)
        frame.recycleQuietly()
        source.recycleQuietly()

        if (writeError != null) {
            outFile.delete()
            return@withContext CropResult.Fail("写入", writeError)
        }

        app.registerTempFile(outFile.absolutePath)
        CropResult.Ok(Uri.fromFile(outFile), outFile.absolutePath)
    }

    /**
     * 缩略图: 按目标尺寸下采样解码后**中心正方裁切**再缩放; 失败返回 null (界面显示占位图)。
     *
     * 队列里图片项已经是 240×240 的裁切缓存, GIF 项存的却是原始 content:// ——
     * 两条路都走 [decodeForUi] + [centerCropScale], 才能保证
     * "缩略图 = 预览 = 设备上实际播放的画面" (原来这里直接 createScaledBitmap 拉伸,
     * GIF 会被压扁变形)。
     *
     * 陷阱: 边界探测那一步**不能**写成
     * `openInputStream(x)?.use { decodeStream(it, null, opts) } ?: return null` ——
     * `inJustDecodeBounds = true` 时 decodeStream 必然返回 null, 于是 `?:` 每次成立,
     * 缩略图永远是 null, 队列里所有项都退化成系统占位图标。只能判断"流能否打开"。
     */
    fun loadThumbnail(context: Context, cachedUri: Uri, maxSize: Int = THUMBNAIL_MAX_SIZE): Bitmap? {
        val cacheKey = "$maxSize:$cachedUri"
        thumbnailCache.get(cacheKey)?.let { return it }
        return try {
            val decoded = decodeForUi(context, cachedUri, maxSize) ?: return null
            val scaled = centerCropScale(decoded, maxSize)
            // 只有非空结果才入缓存; 缓存内的位图不再被别处回收, 由 LruCache 统一淘汰
            thumbnailCache.put(cacheKey, scaled)
            scaled
        } catch (e: Throwable) {
            Log.w(TAG, "缩略图读取失败: ${describe(e)}")
            null
        }
    }

    /**
     * 预览位图: 与图片项相同的**中心正方裁切 + 缩放** (默认 240×240, 即设备实际播放的画面);
     * 失败返回 null。
     */
    fun loadCroppedPreview(context: Context, uri: Uri, target: Int = CU_FRAME_WIDTH): Bitmap? {
        return try {
            val decoded = decodeForUi(context, uri, target) ?: return null
            centerCropScale(decoded, target)
        } catch (e: Throwable) {
            Log.w(TAG, "预览读取失败: ${describe(e)}")
            null
        }
    }

    /** UI 取图: 按 [target] 下采样解码 (打不开或不是图片返回 null) */
    private fun decodeForUi(context: Context, uri: Uri, target: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        // 边界模式下 decodeStream 必然返回 null, 这里只能判断"流是否打得开"
        val probe = context.contentResolver.openInputStream(uri) ?: return null
        probe.use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        val decodeOpts = BitmapFactory.Options().apply {
            inSampleSize = calculateSampleSize(bounds.outWidth, bounds.outHeight, target, target)
        }
        val stream = context.contentResolver.openInputStream(uri) ?: return null
        return stream.use { BitmapFactory.decodeStream(it, null, decodeOpts) }
    }

    /**
     * 解码源图。
     *
     * 首选 [ImageDecoder]: 兼容 HEIF/AVIF 等格式, 并自动按 EXIF 摆正方向;
     * 失败再退回 [BitmapFactory] (这条路径需要手工按 EXIF 摆正方向)。
     */
    private fun decodeBitmap(context: Context, uri: Uri): Decoded {
        try {
            val source = ImageDecoder.createSource(context.contentResolver, uri)
            val bitmap = ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                // 默认可能给出硬件位图, 而硬件位图无法 compress, 必须显式要软件位图
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                decoder.setTargetSampleSize(calculateSampleSize(info.size.width, info.size.height))
            }
            if (bitmap.width > 0 && bitmap.height > 0) return Decoded(bitmap, null)
            // 尺寸异常时不要直接失败, 交给 BitmapFactory 再试一次
            bitmap.recycleQuietly()
        } catch (e: Throwable) {
            if (e is CancellationException) throw e
            Log.w(TAG, "ImageDecoder 解码失败: ${describe(e)}")
        }

        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            // 同上: 边界模式下 decodeStream 必然返回 null, 这里只能判断"流是否打得开"
            val probe = context.contentResolver.openInputStream(uri)
                ?: return Decoded(null, "无法打开图片数据流")
            probe.use { BitmapFactory.decodeStream(it, null, bounds) }
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return Decoded(null, "不是可识别的图片文件")

            val decodeOpts = BitmapFactory.Options().apply {
                inSampleSize = calculateSampleSize(bounds.outWidth, bounds.outHeight)
            }
            val stream = context.contentResolver.openInputStream(uri)
                ?: return Decoded(null, "无法打开图片数据流")
            val bitmap = stream.use { BitmapFactory.decodeStream(it, null, decodeOpts) }
                ?: return Decoded(null, "解码返回空(格式不支持或内存不足)")

            Decoded(applyExifOrientation(context, uri, bitmap), null)
        } catch (e: OutOfMemoryError) {
            Decoded(null, "内存不足")
        } catch (e: Throwable) {
            if (e is CancellationException) throw e
            Decoded(null, describe(e))
        }
    }

    /**
     * 按 EXIF 方向摆正位图 ([BitmapFactory] 不会自动处理, 手机竖拍照片不摆正会上传成横的)。
     * 读取失败或方向正常时原样返回。
     */
    private fun applyExifOrientation(context: Context, uri: Uri, bitmap: Bitmap): Bitmap {
        val orientation = try {
            context.contentResolver.openInputStream(uri)?.use { stream ->
                ExifInterface(BufferedInputStream(stream)).getAttributeInt(
                    ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL
                )
            } ?: ExifInterface.ORIENTATION_NORMAL
        } catch (e: Throwable) {
            Log.w(TAG, "EXIF 方向读取失败: ${describe(e)}")
            ExifInterface.ORIENTATION_NORMAL
        }

        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> {
                matrix.postRotate(90f)
                matrix.postScale(-1f, 1f)
            }

            ExifInterface.ORIENTATION_TRANSVERSE -> {
                matrix.postRotate(270f)
                matrix.postScale(-1f, 1f)
            }

            else -> return bitmap
        }

        return try {
            val rotated = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
            if (rotated !== bitmap) bitmap.recycleQuietly()
            rotated
        } catch (e: Throwable) {
            Log.w(TAG, "EXIF 方向应用失败: ${describe(e)}")
            bitmap
        }
    }

    // 中心正方裁切 (取短边) 并缩放为 target×target: 见 CropScale.kt 的 `centerCropScale`。
    // 它被单独放成一个文件（只依赖 Bitmap），好让 MP4 取帧（VideoSource）也用同一个函数，
    // 而本文件不必为了它去迁就 BitmapFactory/ExifInterface 的依赖面。**口径仍是一份。**

    /** 写 JPEG 缓存; 成功返回 null, 失败返回原因 (写坏的半截文件由调用方删除) */
    private fun writeJpeg(file: File, bitmap: Bitmap): String? {
        return try {
            FileOutputStream(file).use { fos ->
                // compress 返回 false 表示编码失败, 必须当失败处理
                if (!bitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, fos)) {
                    return "JPEG 编码失败"
                }
                fos.flush()
            }
            if (file.length() <= 0L) "缓存文件为空" else null
        } catch (e: Throwable) {
            if (e is CancellationException) throw e
            Log.w(TAG, "缓存写入失败: ${describe(e)}")
            describe(e)
        }
    }

    /** 解码前的下采样系数: 以短边为基准 (短边决定中心裁切后的分辨率), 取 2 的幂 */
    private fun calculateSampleSize(origW: Int, origH: Int): Int {
        val shortSide = minOf(origW, origH)
        if (shortSide <= CU_FRAME_WIDTH * 2) return 1
        val raw = (shortSide / CU_FRAME_WIDTH).coerceAtLeast(1)
        return Integer.highestOneBit(raw)
    }

    /** 指定目标尺寸时的 2 的幂下采样系数 */
    private fun calculateSampleSize(w: Int, h: Int, reqW: Int, reqH: Int): Int {
        var sampleSize = 1
        if (h > reqH || w > reqW) {
            val halfH = h / 2
            val halfW = w / 2
            while ((halfH / sampleSize) >= reqH && (halfW / sampleSize) >= reqW) {
                sampleSize *= 2
            }
        }
        return sampleSize
    }

    /**
     * 把异常压成一句可读原因 (界面提示 + 日志用)。
     * 过长时保留头尾: 头部是异常类名, 尾部常带 errno (如 "ENOTDIR (Not a directory)"),
     * 只截头部会把最有用的部分丢掉。
     */
    private fun describe(e: Throwable): String {
        val raw = e.message?.takeIf { it.isNotBlank() }
            ?.let { "${e.javaClass.simpleName}: $it" }
            ?: e.javaClass.simpleName
        if (raw.length <= REASON_MAX_LEN) return raw
        val half = REASON_MAX_LEN / 2
        return raw.take(half) + "…" + raw.takeLast(half)
    }

    /** 回收位图; 空引用与已回收的位图都安全跳过 */
    private fun Bitmap?.recycleQuietly() {
        if (this != null && !this.isRecycled) this.recycle()
    }
}
