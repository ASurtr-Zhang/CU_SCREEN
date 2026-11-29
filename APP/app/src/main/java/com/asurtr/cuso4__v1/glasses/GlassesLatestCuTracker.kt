package com.asurtr.cuso4__v1.glasses

import java.io.File

/** 最近一份生成物的来源（只用于诊断，不参与用户文案）。 */
enum class CuSource {
    GLASSES_SINGLE,
    PHONE_QUEUE,

    /** 会话启动时按 `CUSO4Application.newestGenerated()` 取的既有文件。 */
    FALLBACK_SCAN,
}

/** 最近一份**可确认存在**的 `.cu`。 */
data class CuRef(
    val file: File,
    val source: CuSource,
    val updatedAtMs: Long,
) {
    val sizeBytes: Long get() = file.length()
}

/**
 * 最近一次**成功生成**的 `.cu` 跟踪（P2 R1 收口）。
 *
 * 与 P1 的差别（P1 见 `GlassesStatusAggregator`）：
 *  · 只在 `result.success == true` 且 **文件存在、大小 > 0** 时更新；
 *  · 失败/取消/`result == null` **保留旧值**（不能把“上次成功”擦成“未生成”）；
 *  · 文件被删/被清成 0 字节时，[snapshot] 自动失效（不返回不存在的路径）。
 *
 * 线程：会话主线程调用；[snapshot] 可能在渲染协程读，故字段 `@Volatile` + `synchronized` 更新。
 */
class GlassesLatestCuTracker(
    private val now: () -> Long = System::currentTimeMillis,
) {

    @Volatile
    private var current: CuRef? = null

    /**
     * 生成成功回调。**文件无效时不更新**并返回旧值（P2 明确：只在成功生成后更新）。
     *
     * @param file 生成结果里的文件；`null` / 不存在 / 0 字节都视为无效
     */
    @Synchronized
    fun onGenerated(file: File?, source: CuSource): CuRef? {
        if (!isValid(file)) return current
        val ref = CuRef(file = file!!, source = source, updatedAtMs = now())
        current = ref
        return ref
    }

    /** 会话启动时的一次性回退扫描；只补空缺，不覆盖本次会话已确认的成功结果。 */
    fun refresh(fallback: File?): CuRef? {
        val existing = snapshot()
        if (existing != null) return existing
        return onGenerated(fallback, CuSource.FALLBACK_SCAN)
    }

    /** 当前最近一份；文件消失/清空即返回 null（不缓存失效路径）。 */
    fun snapshot(): CuRef? {
        val ref = current ?: return null
        if (!isValid(ref.file)) {
            // 不在这里清 current：并发下另一个线程刚写入新文件时，清空会丢新值。
            // 返回 null 已足够让调用方回退到 newestGenerated()。
            return null
        }
        return ref
    }

    /** 诊断/测试用：不管文件是否还在的原始引用。 */
    fun raw(): CuRef? = current

    fun reset() {
        current = null
    }

    private fun isValid(file: File?): Boolean =
        file != null && file.isFile && file.length() > 0L
}
