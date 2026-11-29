package com.asurtr.cuso4__v1.glasses

import android.content.Context
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import com.rokid.cxr.session.CxrSession
import com.rokid.cxr.session.IImageCallback
import com.rokid.cxr.session.SessionErrorCode
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean

/** 一次成功拍照的结果（只描述事实，不含 token）。 */
data class GlassesPhoto(
    val file: File,
    val bytes: Int,
    val width: Int,
    val height: Int,
    val elapsedMs: Long,
    val sha256: String,
)

/** 拍照失败分类；用户文案由控制器映射，技术细节只进诊断。 */
sealed interface GlassesPhotoFailure {
    data class Sdk(val code: SessionErrorCode?) : GlassesPhotoFailure
    data object Timeout : GlassesPhotoFailure
    data object Decode : GlassesPhotoFailure
    data object NotArmed : GlassesPhotoFailure
    data object Busy : GlassesPhotoFailure
    data class Io(val cause: Throwable) : GlassesPhotoFailure
}

/**
 * 眼镜拍照 spike（V2 §7.1 的前半段）。
 *
 * P0 只做：
 *  · `takePhoto(640, 480, 80)` 单飞 + 10 s 看门狗（SDK 的 `takePhotoTimeoutMs` 当前实现未使用）；
 *  · `IImageCallback.onImageReceived(bytes)` → 落盘到 **app 私有目录** `filesDir/glasses/photo_<ts>.webp`；
 *  · `BitmapFactory` 只做 bounds 解码校验（不重编码、不丢原始 WebP）；
 *  · 低层 `IImageStreamCallback/registerImageCallback` 一次性探测（[GlassesLowLevelProbe]）。
 *
 * 不做的：裁切/生成/入队（P2），连续图像流（探测结论：底层仍是单次拍照通道）。
 * 线程：公开方法主线程；IO 在临时线程；结果回主线程。
 */
class GlassesPhotoSource internal constructor(
    private val context: Context,
    private val diag: GlassesDiag,
) : IImageCallback {

    private var session: CxrSession? = null
    private var armed = false
    private val pending = AtomicBoolean(false)

    @Volatile
    private var startedAtMs = 0L

    @Volatile
    private var lastPhotoFile: File? = null

    @Volatile
    private var lastProbe: GlassesLowLevelProbe.Report? = null

    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    private val watchdog = Runnable { onTimeout() }

    private val photoDir: File by lazy {
        File(context.filesDir, "glasses").apply { if (!exists()) mkdirs() }
    }

    var onPhoto: ((GlassesPhoto) -> Unit)? = null
    var onFailure: ((GlassesPhotoFailure) -> Unit)? = null

    fun attach(session: CxrSession) {
        this.session = session
        session.addImageCallback(this)
        diag.log("PHOTO", "image callback registered")
    }

    fun detach() {
        val s = session
        session = null
        runCatching { s?.removeImageCallback(this) }
        cancel("detach")
        armed = false
        diag.log("PHOTO", "image callback removed")
    }

    fun arm() {
        armed = true
        diag.log("PHOTO", "armed")
    }

    fun disarm() {
        armed = false
    }

    /** @return true = takePhoto 已成功下发（真正结果等 [onImageReceived]） */
    fun capture(width: Int = 640, height: Int = 480, quality: Int = 80): Boolean {
        if (!armed) {
            diag.log("PHOTO", "capture ignored: not armed")
            onFailure?.invoke(GlassesPhotoFailure.NotArmed)
            return false
        }
        if (!pending.compareAndSet(false, true)) {
            diag.log("PHOTO", "capture ignored: busy")
            onFailure?.invoke(GlassesPhotoFailure.Busy)
            return false
        }
        val s = session
        if (s == null) {
            pending.set(false)
            onFailure?.invoke(GlassesPhotoFailure.NotArmed)
            return false
        }

        val result = try {
            s.takePhoto(width, height, quality)
        } catch (t: Throwable) {
            diag.log("PHOTO", "takePhoto threw: ${t.javaClass.simpleName}")
            pending.set(false)
            onFailure?.invoke(GlassesPhotoFailure.Sdk(null))
            return false
        }

        if (!result.isSuccess) {
            pending.set(false)
            diag.log("PHOTO", "takePhoto rejected: ${result.code.name}(${result.code.code})")
            onFailure?.invoke(GlassesPhotoFailure.Sdk(result.code))
            return false
        }

        startedAtMs = System.currentTimeMillis()
        mainHandler.postDelayed(watchdog, TIMEOUT_MS)
        diag.log("PHOTO", "takePhoto sent ${width}x${height} q=$quality")
        return true
    }

    override fun onImageReceived(data: ByteArray) {
        if (!pending.compareAndSet(true, false)) {
            diag.log("PHOTO", "unexpected image ignored (no pending request)")
            return
        }
        mainHandler.removeCallbacks(watchdog)
        if (data.isEmpty()) {
            diag.log("PHOTO", "empty image bytes")
            onFailure?.invoke(GlassesPhotoFailure.Decode)
            return
        }
        val elapsed = System.currentTimeMillis() - startedAtMs
        diag.log("PHOTO", "image received ${data.size} bytes in ${elapsed}ms")
        saveAsync(data, elapsed)
    }

    override fun onImageError(errorCode: SessionErrorCode, v1ErrorCode: Int, v1ErrorMessage: String?) {
        if (!pending.compareAndSet(true, false)) {
            diag.log("PHOTO", "late image error ignored")
            return
        }
        mainHandler.removeCallbacks(watchdog)
        // 只记 SDK 错误码，不记 message（可能含链路细节）
        diag.log("PHOTO", "onImageError code=${errorCode.name}(${errorCode.code}) v1=$v1ErrorCode")
        onFailure?.invoke(GlassesPhotoFailure.Sdk(errorCode))
    }

    fun cancel(reason: String) {
        val wasPending = pending.compareAndSet(true, false)
        mainHandler.removeCallbacks(watchdog)
        if (wasPending) diag.log("PHOTO", "cancelled: $reason")
    }

    fun lastPhoto(): File? = lastPhotoFile

    /** P2 拍照前置校验：上一次 `takePhoto` 是否还在飞（单飞）。 */
    fun isBusy(): Boolean = pending.get()

    internal fun lastProbeReport(): GlassesLowLevelProbe.Report? = lastProbe

    /** 低层图像通道 + 屏幕内容探测；**不依赖**其结果，失败也返回报告。 */
    internal fun probeLowLevel(): GlassesLowLevelProbe.Report? {
        val s = session ?: return null
        val report = GlassesLowLevelProbe(diag).run(s)
        lastProbe = report
        diag.log("PROBE", report.summary())
        return report
    }

    private fun onTimeout() {
        if (!pending.compareAndSet(true, false)) return
        diag.log("PHOTO", "watchdog timeout after ${TIMEOUT_MS}ms")
        onFailure?.invoke(GlassesPhotoFailure.Timeout)
    }

    private fun saveAsync(bytes: ByteArray, elapsedMs: Long) {
        Thread({
            val result = runCatching {
                val dir = photoDir
                if (!dir.exists() && !dir.mkdirs()) error("mkdirs failed")
                val file = File(dir, "photo_${System.currentTimeMillis()}.webp")
                file.writeBytes(bytes)

                val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
                if (opts.outWidth <= 0 || opts.outHeight <= 0) {
                    file.delete()
                    error("decode bounds failed")
                }

                val photo = GlassesPhoto(
                    file = file,
                    bytes = bytes.size,
                    width = opts.outWidth,
                    height = opts.outHeight,
                    elapsedMs = elapsedMs,
                    sha256 = sha256(bytes),
                )
                pruneOldPhotos(keep = MAX_KEPT_PHOTOS)
                photo
            }

            result.onSuccess { photo ->
                lastPhotoFile = photo.file
                diag.log(
                    "PHOTO",
                    "saved ${photo.file.name} ${photo.bytes}B ${photo.width}x${photo.height} " +
                        "sha256=${photo.sha256.take(16)}…"
                )
                mainHandler.post { onPhoto?.invoke(photo) }
            }.onFailure { t ->
                diag.log("PHOTO", "save failed: ${t.javaClass.simpleName}")
                mainHandler.post { onFailure?.invoke(GlassesPhotoFailure.Io(t)) }
            }
        }, "glasses-photo-save").start()
    }

    private fun pruneOldPhotos(keep: Int) {
        runCatching {
            val files = photoDir.listFiles { f -> f.isFile && f.name.endsWith(".webp") }
                ?.sortedByDescending { it.lastModified() }
                ?: return
            files.drop(keep).forEach { it.delete() }
        }
    }

    private fun sha256(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString("") { "%02x".format(it) }
    }

    companion object {
        const val TIMEOUT_MS = 10_000L
        const val MAX_KEPT_PHOTOS = 5
    }
}
