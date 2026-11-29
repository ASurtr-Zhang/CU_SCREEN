package com.asurtr.cuso4__v1.util

import com.asurtr.cuso4__v1.ble.BLEConstants

/**
 * **预览探针的缓存键与调度策略**（V5.0.2，纯逻辑 / 无 Android 依赖 ⇒ JVM 单测直接覆盖）。
 *
 * ## 背景
 * 滚动模式的帧数上限由"每帧地板"实测（`qscale=255` 的头段 + 中段各一个 GOP ≈ 120 帧）决定，
 * 真机一次约 **5~6 秒**。这个数**不影响预览第一帧的像素**（只影响帧数/每帧时长与提示文案），
 * ⇒ 预览必须先出图，实测**延后到用户停手之后**在后台补上（见 `TextViewFragment` 的两段式刷新）。
 *
 * ## 这个文件里的三件事
 * 1. [needsDeferredProbe]：这次改动是否值得"先出图、后实测"；
 * 2. [resolveFloor]：**有缓存用缓存、没缓存且允许实测才实测**，否则用兜底值 ——
 *    保证两段式刷新中"快速路径"绝不会偷偷跑 6 秒实测；
 * 3. [textProbeKey]：缓存键。**只收会改变渲染像素/探针采样位置的字段**，
 *    所以"改逐字延迟/停留时长"这类纯时间参数能直接命中缓存（不必再测一遍）。
 */
internal object TextProbePolicy {

    /** 缓存容量：文字页一次编辑只会产生个位数规格，8 条足够覆盖"改回去"的场景 */
    const val CACHE_CAPACITY = 8

    /**
     * 这次规格是否**需要延后实测**（= 先出预览、再做重活）。
     *
     * 只有"多帧 + 压缩档"才需要：单页普通模式只编 1 帧（约 10ms，同步做掉更简单）；
     * 生成进行中不实测（与既有约定一致：预览不与生成抢 CPU/缓冲）；
     * 已有缓存 ⇒ 直接用缓存，不必再测。
     */
    fun needsDeferredProbe(
        format: TextFormat,
        mode: TextTimeline.Mode,
        typing: Boolean,
        cachedFloorBytes: Int?,
        generating: Boolean
    ): Boolean {
        if (format != TextFormat.V3_COMPRESSED) return false
        if (cachedFloorBytes != null) return false
        if (generating) return false
        return mode == TextTimeline.Mode.SCROLL || typing
    }

    /**
     * 解析"这次用哪个每帧地板"：**缓存 > 实测（仅当 probe=true）> 兜底**。
     *
     * 顺序不能反：缓存命中的意义就是"不要再测一次"；而 `probe=false` 的快速路径必须走兜底，
     * 否则两段式刷新就退化成原来的 6 秒同步等待（这正是要修的缺陷）。
     */
    fun resolveFloor(
        cachedFloorBytes: Int?,
        probe: Boolean,
        fallbackBytes: Int = TextTimeline.DEFAULT_COMPRESSED_FLOOR_BYTES,
        measure: () -> Int
    ): Int = cachedFloorBytes ?: if (probe) measure() else fallbackBytes
}

/**
 * 探针缓存的键。
 *
 * ⚠ **只放"会改变像素或采样位置"的字段**：文字、字体族/字号/加粗/斜体、文字色/背景色、
 * 模式、对齐；滚动模式再加方向/无缝/速度（它们决定探针采样的那 120 帧长什么样），
 * 外加档位（决定探针按多少帧配置渲染器）。
 *
 * 明确**不放**：`stayDelayMs`（只写进 `.cu` 的 delay，与像素/采样无关）。
 * 这条让"改每字延迟"不触发实测。
 *
 * 用 `长度:值` 前缀编码而不是 `|` 分隔 —— 文本里可以有任意字符，朴素分隔会撞键。
 */
internal fun textProbeKey(spec: TextSpec, tier: BLEConstants.GenTier): String = buildString(96) {
    fun field(label: String, value: Any?) {
        val text = value.toString()
        append(label).append('=').append(text.length).append(':').append(text).append(';')
    }
    field("text", spec.text)
    field("mode", spec.mode.name)
    field("size", spec.fontSizePx)
    field("bold", spec.bold)
    field("italic", spec.italic)
    field("family", spec.fontFamily.name)
    field("fg", spec.textColorArgb)
    field("bg", spec.backgroundArgb)
    field("align", spec.align.name)
    field("typing", spec.typing)
    if (spec.mode == TextTimeline.Mode.SCROLL) {
        field("dir", spec.direction.name)
        field("seamless", spec.seamless)
        field("speed", spec.speedPxPerSec)
    }
    field("tier", tier.code)
}

/**
 * **每帧地板的 LRU 缓存**（线程安全：写入在 IO 协程，读取在主线程）。
 *
 * 命中时预览直接用上次实测值 ⇒ 不再触发 6 秒探针，且与"重新测一遍"结果一致
 * （键里包含了所有会改变被测帧的字段）。
 */
internal class TextProbeCache(private val capacity: Int = TextProbePolicy.CACHE_CAPACITY) {

    // accessOrder = true ⇒ get 也刷新顺序，淘汰最久未用的
    private val entries = object : LinkedHashMap<String, Int>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Int>?): Boolean =
            size > capacity
    }

    @Synchronized
    fun get(key: String): Int? = entries[key]

    /** 只接受正的地板值（0/负数代表测量失败，不进缓存） */
    @Synchronized
    fun put(key: String, floorBytes: Int) {
        if (floorBytes > 0) entries[key] = floorBytes
    }

    @Synchronized
    fun clear() = entries.clear()

    @Synchronized
    fun size(): Int = entries.size

    companion object {
        /** 进程内唯一缓存（文字页只有一个实例；单测各自 new 一个，互不污染） */
        val shared = TextProbeCache()
    }
}
