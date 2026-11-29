package com.asurtr.cuso4__v1.extension

import android.app.Application
import android.graphics.BitmapFactory
import android.os.ParcelFileDescriptor
import com.asurtr.cuso4__v1.CUSO4Application
import com.asurtr.cuso4__v1.glasses.GlassesAppendReject
import com.asurtr.cuso4__v1.glasses.GlassesAppendResult
import com.asurtr.cuso4__v1.glasses.GlassesPhotoQueuePolicy
import com.fllab.cuso4.contract.Contract
import com.fllab.cuso4.contract.ContractDefaults
import com.fllab.cuso4.contract.Notice
import com.fllab.cuso4.contract.NoticeCode
import com.fllab.cuso4.contract.PhotoHandoff
import com.fllab.cuso4.contract.PhotoResultCode
import java.io.File
import java.util.concurrent.Executors

/**
 * 照片 handoff 静态校验（纯函数，JVM 可测）：
 * 契约只允许 jpeg/png/webp；大小/尺寸上限取自 [Contract]；尺寸仍由接收端解码确认。
 */
object HostPhotoPolicy {

    val allowedMime: Set<String> = setOf("image/jpeg", "image/jpg", "image/png", "image/webp")

    /** 返回 null=可接收；否则返回应反馈的结果码。 */
    fun validate(sizeBytes: Long, mime: String?, width: Int, height: Int): PhotoResultCode? {
        if (sizeBytes <= 0L || sizeBytes > Contract.MAX_PHOTO_BYTES) return PhotoResultCode.PHOTO_INVALID
        if (mime != null && mime.isNotBlank() && mime.lowercase() !in allowedMime) {
            return PhotoResultCode.PHOTO_INVALID
        }
        if (width > Contract.MAX_PHOTO_DIMENSION || height > Contract.MAX_PHOTO_DIMENSION) {
            return PhotoResultCode.PHOTO_INVALID
        }
        return null
    }
}

/**
 * 照片跨进程交接（E2-C）：ext 交只读 PFD，host 复制/校验/入队。
 *
 * - fd 在 finally 关闭（所有权在 host）；
 * - 字节落到 `filesDir/glasses/photo_ext_<ts>.webp`（与宿主自拍同一目录，生成器按 Uri 处理）；
 * - 入队复用 [CUSO4Application.glassesQueuePort]（唯一队列端口，不另起队列）；
 * - 结果通过 `IGlassesHostCallback.onNotice` 回 ext（NoticeCode 已定义 PHOTO_*；
 *   `PhotoResult` 结构化结果通道待 E2-C2 与契约方向一起收敛）。
 *
 * 线程：Binder 线程只投递，复制/解码/入队在单线程 executor 上执行。
 */
class HostPhotoReceiver(
    private val app: CUSO4Application,
    private val feedback: (Notice) -> Unit,
) {

    private val io = Executors.newSingleThreadExecutor { r ->
        Thread(r, "ext-photo").apply { isDaemon = true }
    }

    fun receive(handoff: PhotoHandoff?) {
        if (handoff == null) {
            feedback(notice(NoticeCode.PHOTO_BAD))
            return
        }
        io.execute { process(handoff) }
    }

    private fun process(handoff: PhotoHandoff) {
        val size = handoff.sizeBytes
        val pre = HostPhotoPolicy.validate(size, handoff.mime, handoff.width, handoff.height)
        if (pre != null) {
            feedback(notice(NoticeCode.PHOTO_BAD))
            closeQuietly(handoff.fd)
            return
        }
        val bytes = try {
            readAll(handoff.fd)
        } catch (_: Throwable) {
            feedback(notice(NoticeCode.PHOTO_BAD))
            closeQuietly(handoff.fd)
            return
        } finally {
            closeQuietly(handoff.fd)
        }
        if (bytes == null || bytes.isEmpty() || bytes.size.toLong() > Contract.MAX_PHOTO_BYTES) {
            feedback(notice(NoticeCode.PHOTO_BAD))
            return
        }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            feedback(notice(NoticeCode.PHOTO_BAD))
            return
        }
        if (HostPhotoPolicy.validate(bytes.size.toLong(), handoff.mime, bounds.outWidth, bounds.outHeight) != null) {
            feedback(notice(NoticeCode.PHOTO_BAD))
            return
        }
        val dir = File(app.filesDir, "glasses").apply { if (!exists()) mkdirs() }
        val file = File(dir, "photo_ext_${System.currentTimeMillis()}.webp")
        val saved = runCatching { file.writeBytes(bytes); true }.getOrDefault(false)
        if (!saved) {
            feedback(notice(NoticeCode.PHOTO_BAD))
            return
        }
        val port = app.glassesQueuePort
        if (port == null) {
            file.delete()
            feedback(notice(NoticeCode.QUEUE_PORT_UNAVAILABLE))
            return
        }
        runCatching {
            port.appendPhoto(
                file = file,
                delayMs = GlassesPhotoQueuePolicy.SINGLE_PHOTO_STAY_MS,
            ) { result ->
                when (result) {
                    is GlassesAppendResult.Ok ->
                        feedback(notice(NoticeCode.PHOTO_ADDED, index = result.index))
                    is GlassesAppendResult.Rejected -> feedback(
                        when (result.reason) {
                            GlassesAppendReject.FULL -> notice(NoticeCode.QUEUE_FULL)
                            GlassesAppendReject.OTHER_MATERIAL -> notice(NoticeCode.OTHER_MATERIAL)
                            GlassesAppendReject.IMPORTED -> notice(NoticeCode.IMPORTED_READ_ONLY)
                            GlassesAppendReject.IMAGE_FAILED -> notice(NoticeCode.PHOTO_BAD)
                        }
                    )
                }
            }
        }.onFailure { feedback(notice(NoticeCode.PHOTO_BAD)) }
    }

    private fun readAll(fd: ParcelFileDescriptor?): ByteArray? {
        if (fd == null) return null
        val max = (Contract.MAX_PHOTO_BYTES + 1).toInt()
        val buf = ByteArray(max)
        var off = 0
        java.io.FileInputStream(fd.fileDescriptor).use { input ->
            while (off < max) {
                val n = input.read(buf, off, max - off)
                if (n <= 0) break
                off += n
            }
        }
        if (off <= 0) return null
        return buf.copyOf(off)
    }

    private fun closeQuietly(fd: ParcelFileDescriptor?) {
        runCatching { fd?.close() }
    }

    private fun notice(code: NoticeCode, index: Int = 0): Notice =
        ContractDefaults.notice(code, arg0 = index + 1)
}
