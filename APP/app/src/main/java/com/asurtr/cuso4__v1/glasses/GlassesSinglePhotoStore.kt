package com.asurtr.cuso4__v1.glasses

import java.io.File

/**
 * 单张模式的“只留一张”照片槽（P3 §7.2）。
 *
 * 口径：
 *  · **新照片替换旧照片**：`replace()` 只保留最新一张，旧的源 WebP 与它上次生成用的裁切图
 *    立即删除（只删本模式自己的文件，不碰图片队列/用户相册）；
 *  · 生成成功 ⇒ [consume]：`.cu` 才是产物，源图/裁切都可以删；
 *  · 生成失败 ⇒ [discard]：本次源图/裁切删掉，用户需要重拍（与设计“失败删本次源图”一致）；
 *  · 进程重启后槽为空（照片文件还在 `filesDir/glasses/`，但不再参与单张直生）。
 *
 * 纯文件逻辑、不依赖 Android，可直接在 JVM 单测里用临时目录穷举。
 *
 * 线程：控制器主线程调用；`@Synchronized` 只是防止未来被 IO 线程误用。
 */
class GlassesSinglePhotoStore(
    /** 删除失败不抛异常（下次缓存清理还会扫到）；单测注入记录器。 */
    private val delete: (File) -> Boolean = { file -> !file.exists() || file.delete() },
) {

    private var source: File? = null
    private var crop: File? = null

    /**
     * 用刚拍到的源 WebP 替换当前单张照片。
     *
     * @return 被替换掉的旧源图（诊断用；没有则 null）
     */
    @Synchronized
    fun replace(photo: File): File? {
        val oldSource = source
        val oldCrop = crop
        source = photo
        crop = null
        deleteQuietly(oldSource, keep = photo)
        deleteQuietly(oldCrop, keep = photo)
        return oldSource
    }

    /** 当前待生成源图；文件不存在/0 字节视为没有。 */
    @Synchronized
    fun current(): File? = source?.takeIf { it.isFile && it.length() > 0L }

    @Synchronized
    fun hasPhoto(): Boolean = current() != null

    /** 记下本次生成用的 240×240 裁切图（下一张照片/成功/失败时清掉）。 */
    @Synchronized
    fun attachCrop(file: File) {
        val old = crop
        crop = file
        deleteQuietly(old, keep = file)
    }

    @Synchronized
    fun crop(): File? = crop

    /**
     * 生成成功：本次裁切图不再需要，删掉；**源图保留**（手机卡片“最近照片”与再次生成还能用）。
     *
     * 旧 `.cu` 由 `CUSO4Application.keepOnlyGenerated()` 删；旧源图在 [replace] 时已经删。
     */
    @Synchronized
    fun markGenerated() {
        val oldCrop = crop
        crop = null
        deleteQuietly(oldCrop, keep = null)
    }

    /** 生成成功且确认不再需要源图时使用（会话结束/用户清理）。 */
    @Synchronized
    fun consume() {
        val oldSource = source
        val oldCrop = crop
        source = null
        crop = null
        deleteQuietly(oldSource, keep = null)
        deleteQuietly(oldCrop, keep = null)
    }

    /** 生成失败：本次源图作废（用户重拍）。 */
    fun discard() = consume()

    fun reset() = consume()

    private fun deleteQuietly(file: File?, keep: File?) {
        if (file == null) return
        if (keep != null && file.absolutePath == keep.absolutePath) return
        runCatching { delete(file) }
    }
}
