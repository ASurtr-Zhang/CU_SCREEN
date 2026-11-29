package com.asurtr.cuso4__v1.util

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import com.asurtr.cuso4__v1.ble.BLEConstants
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.io.File
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * **文字 → 240×240 位图**的渲染器（本工程里**唯一**的文字排版处；Android 侧）。
 *
 * 它同时是 [CuFileGenerator.FrameSource]：逐帧现渲染、现转成 `kind=4` 需要的 4:2:0 三平面
 * 或 `kind=1/2` 需要的 565 整帧。这样"写文件"那段完全复用既有回路（压缩搜索 / 行增量 /
 * 进度 / 取消 / 预算守卫），文字通路一行都没重写。
 *
 * ## 五条硬约定
 * 1. **不打包任何字库**：只用 `Typeface` 系统字体族 + 系统 emoji 回退 ⇒ 任意语言/符号/emoji
 *    都能画，**字符集无上限**（容量另受档位限制；代价：不同手机字形不同，需上机核对）；
 * 2. **抗锯齿开着**：文字边缘是灰阶，不是硬边 —— 这也是 P0 探针里"故意错开 3px 避开块对齐"
 *    的原因（真实字形永远不与 8×8 块网格对齐）；
 * 3. **超长行分块绘制**：单行最多 1000 簇 × 220px ≈ 22 万像素宽，既不建这么大的位图，
 *    也不每帧把整串丢给 `drawText` —— 按 [CHUNK_CLUSTERS] 个簇切块，每帧只画与视窗相交的块
 *    （[TextTimeline.visibleChunks]），块内整形完整、块间不切簇；
 * 4. **缓冲区复用**：整份位图、`IntArray`、三平面缓冲都只分配一次 —— 8M 档最多 ~800 帧，
 *    逐帧新建 230KB 位图 + 86KB 平面会产生明显 GC 抖动；
 * 5. **预览与设备同源**：预览用的就是这里渲染出来的帧（量化后再显示），不是另画一遍。
 *
 * ## 模式差异
 * | | 单页 | 滚动 |
 * |---|---|---|
 * | 排版 | `StaticLayout(width=240)`：自动换行 + 手动换行 | 单行不换行；换行符→空格 |
 * | 定位 | 整块在 240×240 内居中（可左/右对齐） | 单行垂直/水平居中，沿 [TextSpec.direction] 平移 |
 * | 帧 | 1（或"逐字出现"的簇数） | `i × step` 的位移，无缝时画两份副本 |
 */
internal class TextRenderer(private val spec: TextSpec) : CuFileGenerator.FrameSource, Closeable {

    private val size = BLEConstants.CU_FRAME_WIDTH

    private val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = spec.textColorArgb
        textSize = spec.fontSizePx.toFloat()
        typeface = typefaceOf(spec)
        isFakeBoldText = spec.bold
        textSkewX = if (spec.italic) ITALIC_SKEW else 0f
    }

    /** 复用同一块位图（见约定 4） */
    private val frameBitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
    private val canvas = Canvas(frameBitmap)

    /** 整段文本按**字素簇**切好（逐字出现按它推进；分块边界不许切开簇） */
    private val clusters: List<String> = GraphemeClusters.split(contentOf(spec))

    /** 分块：每块 [CHUNK_CLUSTERS] 个簇 */
    private val chunks: List<String> =
        if (clusters.isEmpty()) emptyList() else clusters.chunked(CHUNK_CLUSTERS) { it.joinToString("") }

    /** 每块宽度（**块宽的累加就是整行宽度** —— 绘制与量测必须用同一套数, 否则滚动会漂） */
    private val chunkWidths: IntArray = IntArray(chunks.size) { ceil(paint.measureText(chunks[it])).toInt() }
    private val chunkOffsets: IntArray = TextTimeline.chunkOffsets(chunkWidths)

    /** 整行宽度（= 所有块宽之和） */
    val lineWidthPx: Int = chunkOffsets.lastOrNull() ?: 0

    /**
     * **竖排**用的数据结构（只有 `UP`/`DOWN` 会用到）：
     * 一个字素簇一行 ⇒ 每"块"就是一簇，块高 = 行高。
     * 复用 [TextTimeline.visibleChunks] 的同一套前缀和/边界口径，不另写一份挑选逻辑。
     */
    private val verticalClusters: List<String> = clusters
    private val verticalOffsets: IntArray = run {
        val fm = paint.fontMetrics
        val lh = ceil(fm.descent - fm.ascent).toInt() + ceil(fm.leading).toInt().coerceAtLeast(0)
        TextTimeline.chunkOffsets(IntArray(verticalClusters.size) { lh })
    }

    /** 竖排整列高度（= 簇数 × 行高）；空文本按 0 处理 */
    val verticalExtentPx: Int = verticalOffsets.lastOrNull() ?: 0

    /** 行高（含行距） */
    val lineHeightPx: Int = run {
        val fm = paint.fontMetrics
        ceil(fm.descent - fm.ascent).toInt() + ceil(fm.leading).toInt().coerceAtLeast(0)
    }

    /** 滚动模式：由 [TextTimeline.scrollPlan] 定的行程/帧数与是否无缝（[render] 用它算位移） */
    private var scrollTravelPx: Int = 1
    private var scrollFrames: Int = 1
    private var seamless: Boolean = spec.seamless

    /** 单页模式下 StaticLayout 的复用（同一规格只建一次；字号不变就一直是同一个） */
    private var cachedLayout: StaticLayout? = null
    private var cachedLayoutText: String? = null

    // ══════════════════════════════════════════════════════════════════════
    // 量测（供 TextTimeline.fitPage 的二分使用）
    // ══════════════════════════════════════════════════════════════════════

    /**
     * **同一个渲染器既是量测器也是绘制器**（这条很重要：二分量出来的"放得下"必须与真正画出来的
     * 一致，否则用户会看到"提示放得下、实际被截半行"）。
     *
     * 每次量测临时改 `Paint.textSize` 再改回来 —— 二分最多 6 次量测，代价可忽略。
     */
    fun measurer(): TextTimeline.PageMeasurer = TextTimeline.PageMeasurer { text, fontSizePx ->
        val restore = paint.textSize
        paint.textSize = fontSizePx.toFloat()
        val layout = buildLayout(text, fontSizePx)
        val metrics = TextTimeline.PageMetrics(
            lines = layout.lineCount,
            heightPx = layout.height,
            maxLineWidthPx = (0 until layout.lineCount).maxOfOrNull { layout.getLineWidth(it).roundToInt() } ?: 0
        )
        paint.textSize = restore
        metrics
    }

    /** 当前字号下的实排结果（生成前"放得下吗"的权威判据） */
    fun measureCurrent(): TextTimeline.PageMetrics =
        measurer().measure(spec.text, spec.fontSizePx)

    /**
     * 沿运动方向的文字长度：
     *  · **左右滚动** = 整行宽度（[lineWidthPx]）；
     *  · **上下滚动** = 竖排整列的高度（[verticalExtentPx]，= 簇数 × 行高）。
     * 与 [TextTimeline.scrollPlan] 的 `extentPx` 一一对应（行程 = 它 + 一个屏宽）。
     */
    fun scrollExtentPx(): Int =
        if (spec.direction.vertical) verticalExtentPx else lineWidthPx

    /**
     * 由计划告知"这一趟走多远、分几帧"（第 i 帧的位移由 [TextTimeline.bresenhamOffset] 算，
     * **不是** `i × 步长` —— 后者在 `步长 ∤ 行程` 时循环点会顿一下）。
     */
    fun configureScroll(travelPx: Int, frames: Int, seamlessLoop: Boolean) {
        scrollTravelPx = travelPx.coerceAtLeast(1)
        scrollFrames = frames.coerceAtLeast(1)
        seamless = seamlessLoop
    }

    // ══════════════════════════════════════════════════════════════════════
    // FrameSource：第 i 帧
    // ══════════════════════════════════════════════════════════════════════

    /**
     * 渲染第 [index] 帧。
     *
     * 单页 + 逐字出现：第 i 帧显示前 i+1 个簇（打字动画）；
     * 滚动：位移 `index × step`（无缝时对"整行宽 + 一个屏宽"取模 ⇒ 循环点接得上）。
     */
    fun render(index: Int) {
        canvas.drawColor(spec.backgroundArgb)
        if (spec.mode == TextTimeline.Mode.PAGE) {
            drawPage(index)
        } else {
            drawScroll(index)
        }
    }

    /**
     * 生成 / 探针用的 4:2:0 三平面缓冲 —— **本渲染器私有**。
     *
     * ⚠ **绝不能走 `CuFileGenerator.toYcbcr420`**：那是 `CuFileGenerator` 的**对象级共享缓冲**，
     * 而文字页的预览准备（`prepare()` → [probeIFrameBytes]）会与后台生成**同时跑**
     * ⇒ 两条线程互相踩同一组字节数组，生成出来的帧会混进预览那一帧的内容
     * （真机表现：在「图片」页生成时划到「文字」页，**生成被打断/失败**）。
     * 预览路径早就按这条规矩走了（见 [previewArgb] 的说明），[planeAt] 这条当时漏了 —— V4.10.5 补上。
     */
    private val genY = ByteArray(BLEConstants.CU_Y_BYTES)
    private val genCb = ByteArray(BLEConstants.CU_CHROMA_BYTES)
    private val genCr = ByteArray(BLEConstants.CU_CHROMA_BYTES)
    private val genPixels = IntArray(BLEConstants.CU_FRAME_WIDTH * BLEConstants.CU_FRAME_HEIGHT)

    // ⚠ 参数名必须与 [CuFileGenerator.FrameSource] 一致（`i`）—— 否则编译器报
    // "corresponding parameter in the supertype is named i"（本工程要求这类告警为零）
    override fun planeAt(i: Int): CuFileGenerator.Ycbcr420Planes {
        render(i)
        return CuFileGenerator.fillYcbcr420(frameBitmap, genY, genCb, genCr, genPixels)
    }

    override fun rasterAt(i: Int): ByteArray {
        render(i)
        return CuFileGenerator.bitmapToRgb565(frameBitmap)
    }

    /** 渲染器的收尾：位图与预览缓冲只此一份，交给 GC 之前显式回收 */
    override fun close() {
        cachedLayout = null
        cachedLayoutText = null
        frameBitmap.recycle()
    }

    // ══════════════════════════════════════════════════════════════════════
    // 界面用的三件事：预估输入 / 所见即所得预览 / 队列缩略图
    // ══════════════════════════════════════════════════════════════════════

    /** "还能放 N 字"的估算（用**本文本**的实测平均字宽，不是拿字号硬折算） */
    fun capacityHint(): TextTimeline.PageCapacity {
        if (clusters.isEmpty()) return TextTimeline.PageCapacity(0, 0, 0)
        val avgAdvance = lineWidthPx.toDouble() / clusters.size
        return TextTimeline.pageCapacity(avgAdvance, lineHeightPx)
    }

    /**
     * **单帧探针**：把当前第 0 帧按最细档（`qscale = 1`）编一遍，量它真实的字节数。约 10ms。
     *
     * V4.10.6 起它**只服务于单页模式的体积估算**（一张图最终会以最细档落盘，用它算最准）；
     * 滚动模式的**帧数上限**改由 [CuFileGenerator.measureCompressedFloorBytes] 的最粗档地板决定
     * （见那里的说明：按最细档折算会把帧数报得偏少，按 4KB 经验值又会报出一个装不下的数）。
     *
     * ⚠ 它用的是**本渲染器私有**的平面缓冲（[planeAt]），所以与后台生成同时跑也不会互相踩。
     * 界面侧仍然会在"生成进行中"时跳过探针（`TextViewFragment`，省一次 10ms 编码 + 大块分配）。
     */
    fun probeIFrameBytes(): Int = CuFileGenerator.probeCompressedFrameBytes(planeAt(0))

    /**
     * **所见即所得预览 / 缩略图**：把第 [index] 帧渲染成 ARGB 像素，写进 [out]。
     *
     * 走的是**量化后的真实像素**：4:2:0 三平面 → `CuDecoder.ycbcr420ToRgb565` → `rgb565ToArgb`，
     * 565 格式直接用 `rasterAt` —— 与设备解码/显示同一条路径（那两条函数也是固件一致性的钉子）。
     *
     * ⚠ 用**自己的**平面缓冲（[previewPlanes]），不碰 `CuFileGenerator.toYcbcr420` 的对象内缓冲：
     * 预览可能与后台生成同时跑，共享缓冲会互相踩。
     */
    fun previewArgb(index: Int, out: IntArray) {
        require(out.size >= BLEConstants.CU_FRAME_WIDTH * BLEConstants.CU_FRAME_HEIGHT)
        if (spec.format == TextFormat.RAW_565) {
            rasterAt(index).copyInto(preview565)
        } else {
            render(index)
            val p = CuFileGenerator.fillYcbcr420(
                frameBitmap, previewPlanes.y, previewPlanes.cb, previewPlanes.cr, previewPixels
            )
            previewPayload[0] = 1
            p.y.copyInto(previewPayload, 1)
            p.cb.copyInto(previewPayload, 1 + p.y.size)
            p.cr.copyInto(previewPayload, 1 + p.y.size + p.cb.size)
            CuDecoder.ycbcr420ToRgb565(previewPayload, preview565)
        }
        CuDecoder.rgb565ToArgb(preview565, out)
    }

    /** 队列列表用的小缩略图（当前字号下渲染第 0 帧，再等比缩到 [maxPx] 见方） */
    fun thumbnailBitmap(maxPx: Int): Bitmap {
        previewArgb(0, previewArgbPixels)
        val full = Bitmap.createBitmap(
            BLEConstants.CU_FRAME_WIDTH, BLEConstants.CU_FRAME_HEIGHT, Bitmap.Config.ARGB_8888
        )
        full.setPixels(
            previewArgbPixels, 0, BLEConstants.CU_FRAME_WIDTH, 0, 0,
            BLEConstants.CU_FRAME_WIDTH, BLEConstants.CU_FRAME_HEIGHT
        )
        val size = maxPx.coerceIn(16, BLEConstants.CU_FRAME_WIDTH)
        val scaled = Bitmap.createScaledBitmap(full, size, size, true)
        full.recycle()
        return scaled
    }

    // 预览专用缓冲（与生成通路的对象内缓冲**分开**，见 previewArgb 的说明）
    private val previewPlanes = CuFileGenerator.Ycbcr420Planes(
        ByteArray(BLEConstants.CU_Y_BYTES),
        ByteArray(BLEConstants.CU_CHROMA_BYTES),
        ByteArray(BLEConstants.CU_CHROMA_BYTES)
    )
    private val previewPixels = IntArray(BLEConstants.CU_FRAME_WIDTH * BLEConstants.CU_FRAME_HEIGHT)
    private val previewArgbPixels = IntArray(BLEConstants.CU_FRAME_WIDTH * BLEConstants.CU_FRAME_HEIGHT)
    private val previewPayload = ByteArray(BLEConstants.CU_YCBCR420_PAYLOAD)
    private val preview565 = ByteArray(BLEConstants.CU_FRAME_BYTES)

    // ══════════════════════════════════════════════════════════════════════
    // 两种画法
    // ══════════════════════════════════════════════════════════════════════

    private fun drawPage(index: Int) {
        val text = if (spec.typing) {
            clusters.take((index + 1).coerceIn(1, clusters.size)).joinToString("")
        } else {
            contentOf(spec)
        }
        val layout = layoutFor(text)
        // 整块垂直居中；放不下时贴顶（不静默截断 —— 放不下由 fitPage/生成前检查负责拦）
        val top = max(0, (size - layout.height) / 2)
        canvas.save()
        canvas.translate(0f, top.toFloat())
        layout.draw(canvas)
        canvas.restore()
    }

    private fun drawScroll(index: Int) {
        // 副本份数由**行程**决定：正向（右/下）是首尾相接的连续带 ⇒ 间隔 = 文字长度，
        // 短文字（< 一屏）要好几份才盖得住视窗；反向带一个屏宽空档 ⇒ 两份足够。
        val copies = if (seamless) TextTimeline.copiesFor(scrollTravelPx, size) else 1
        val fm = paint.fontMetrics
        for (copy in 0 until copies) {
            // 方向只决定**符号**，而符号只在 TextTimeline.scrollShift 一处决定
            // （原来的实现在 LEFT/UP 与 RIGHT/DOWN 上用同一个式子 ⇒ 向右/向下看着像向左/向上）；
            // 位移量由 Bresenham 给（帧率固定 20FPS 之后，"均摊步长"= 行程 ÷ 帧数 才是真的步长）
            val shift = TextTimeline.scrollShift(
                direction = spec.direction,
                frameIndex = index,
                travelPx = scrollTravelPx,
                frames = scrollFrames,
                seamless = seamless,
                copy = copy
            )
            if (spec.direction.vertical) {
                // **竖排**（用户口径: 单字单行、竖向排列，整体沿垂直方向平移）
                drawVerticalColumn(yShift = shift.toFloat())
            } else {
                // 单行水平滚动: 基线把行高在屏内居中
                val baseline = (size - lineHeightPx) / 2f - fm.ascent
                drawChunks(x0 = shift.toFloat(), y0 = baseline)
            }
        }
    }

    /**
     * **竖排绘制**（`UP`/`DOWN`）：一个字素簇一行、水平居中，整列沿 y 平移。
     *
     * 只画与视窗相交的那几簇 —— 1000 字 × 20px 的竖列有 2 万像素高，
     * 既不能建这么大的位图，也不该每帧遍历全部簇（复用 [TextTimeline.visibleChunks]：
     * 把"每簇一行"看成"每块一行"，同一套前缀和/边界口径，不另写一份挑选逻辑）。
     */
    private fun drawVerticalColumn(yShift: Float) {
        val fm = paint.fontMetrics
        val visible = TextTimeline.visibleChunks(verticalOffsets, -yShift.roundToInt(), size)
        canvas.save()
        canvas.clipRect(0, 0, size, size)
        for (c in visible) {
            val glyph = verticalClusters.getOrNull(c.index) ?: continue
            if (glyph.isBlank()) continue
            val advance = verticalOffsets[c.index + 1] - verticalOffsets[c.index]
            // 每簇在自己那一行里水平居中 + 垂直居中（用该簇实测宽度, emoji 也能居中）
            val glyphWidth = paint.measureText(glyph)
            val x = (size - glyphWidth) / 2f
            val baseline = yShift + c.index * lineHeightPx + (advance - lineHeightPx) / 2f +
                (lineHeightPx - (fm.descent - fm.ascent)) / 2f - fm.ascent
            canvas.drawText(glyph, x, baseline, paint)
        }
        canvas.restore()
    }

    /**
     * 分块绘制：只画与视窗相交的块，并 `clipRect` 到 240×240。
     *
     * 左右滚动时块的屏幕 x 随 [x0] 平移（用 [TextTimeline.visibleChunks] 挑块）；
     * 上下滚动时水平不动 —— 但**仍走同一条挑块逻辑**（`offset = -x0`），
     * 这样"行比屏宽"时同样只画可见的那几块，不会把 22 万像素的整串丢给 Skia。
     */
    private fun drawChunks(x0: Float, y0: Float) {
        val visible = TextTimeline.visibleChunks(chunkOffsets, -x0.roundToInt(), size)
        canvas.save()
        canvas.clipRect(0, 0, size, size)
        for (c in visible) {
            val text = chunks[c.index]
            if (text.isEmpty()) continue
            canvas.drawText(text, x0 + chunkOffsets[c.index], y0, paint)
        }
        canvas.restore()
    }

    // ══════════════════════════════════════════════════════════════════════
    // 排版与量测的实现细节
    // ══════════════════════════════════════════════════════════════════════

    private fun layoutFor(text: String): StaticLayout {
        cachedLayout?.let { if (cachedLayoutText == text) return it }
        val layout = buildLayout(text, spec.fontSizePx)
        cachedLayout = layout
        cachedLayoutText = text
        return layout
    }

    private fun buildLayout(text: String, fontSizePx: Int): StaticLayout {
        val restore = paint.textSize
        paint.textSize = fontSizePx.toFloat()
        val layout = StaticLayout.Builder
            .obtain(text, 0, text.length, paint, size)
            .setAlignment(alignmentOf(spec.align))
            .setIncludePad(false)
            .setLineSpacing(0f, LINE_SPACING_MULTIPLIER)
            .build()
        paint.textSize = restore
        return layout
    }

    private companion object {
        /** 每块多少个字素簇（见约定 3：块太大退化成"整串 drawText"，太小则整形/制表受影响） */
        const val CHUNK_CLUSTERS = 48

        /** 行距倍数（1.15 ≈ 常见正文行距；与 [TextTimeline.pageCapacity] 的 `lineHeightPx` 口径一致） */
        const val LINE_SPACING_MULTIPLIER = 1.15f

        const val ITALIC_SKEW = -0.25f

        /** 滚动模式**不换行**：换行符统一换成空格（[TextSpec.scrollTextOf] 的明文约定） */
        fun contentOf(spec: TextSpec): String =
            if (spec.mode == TextTimeline.Mode.SCROLL) TextSpec.scrollTextOf(spec.text) else spec.text

        /** 字体：只有三档（"默认"已删 —— Android 的 `Typeface.DEFAULT` 就是黑体，重复项） */
        fun typefaceOf(spec: TextSpec): Typeface {
            val base = when (spec.fontFamily) {
                FontFamily.SANS -> Typeface.SANS_SERIF
                FontFamily.SERIF -> Typeface.SERIF
                FontFamily.MONO -> Typeface.MONOSPACE
            }
            val style = when {
                spec.bold && spec.italic -> Typeface.BOLD_ITALIC
                spec.bold -> Typeface.BOLD
                spec.italic -> Typeface.ITALIC
                else -> Typeface.NORMAL
            }
            return Typeface.create(base, style)
        }

        fun alignmentOf(align: TextAlign): Layout.Alignment = when (align) {
            TextAlign.LEFT -> Layout.Alignment.ALIGN_NORMAL
            TextAlign.CENTER -> Layout.Alignment.ALIGN_CENTER
            TextAlign.RIGHT -> Layout.Alignment.ALIGN_OPPOSITE
        }
    }
}

// ══════════════════════════════════════════════════════════════════════════
// 帧预算与滚动计划（**界面预览与生成本体的唯一来源**，V4.10.6）
// ══════════════════════════════════════════════════════════════════════════

/**
 * 每帧字节的**格式常量**（只有原样格式用得上；压缩档一律**实测**）。
 *
 * 压缩档那一支是"探针跑不了"时的兜底（[TextTimeline.DEFAULT_COMPRESSED_FLOOR_BYTES]），
 * 不会与实测混用：正式的帧数上限一定来自 [planScroll] / [pageFrameBudget] 的实测。
 */
internal fun perFrameBytesOf(format: TextFormat): Int = when (format) {
    TextFormat.RAW_420 -> BLEConstants.CU_YCBCR420_PLANES
    TextFormat.RAW_565 -> BLEConstants.CU_FRAME_BYTES
    TextFormat.V3_COMPRESSED -> TextTimeline.DEFAULT_COMPRESSED_FLOOR_BYTES
}

/** 滚动模式的一揽子计划：计划 + 它的帧预算 + 实际采用的每帧字节 */
internal class ScrollPlanBundle(
    val plan: TextTimeline.ScrollPlan,
    val budget: TextTimeline.FrameBudget,
    /** 每帧字节：压缩档 = 实测地板（已含安全余量）；原样格式 = 格式常量 */
    val perFrameBytes: Int,
    /**
     * 这次用的**每帧地板原值**（压缩档：`qscale=255` 的实测/缓存值，未加余量）。
     * 非压缩档为 0。诊断与"探针缓存写入"用；**不参与计划计算**（计划只用 `budget`）。
     */
    val floorBytes: Int = 0
)

/**
 * **滚动模式的计划**（行程 → 想要帧数 → 实测每帧地板 → 帧数上限 → 计划）。
 *
 * 抽成一个函数是因为**界面预览与生成本体必须同源**：以前两处各写一遍探针与预算，
 * 一旦口径分叉，"预览报 N 帧、生成按 M 帧写"就成了必然（真机缺陷的温床）。
 *
 * 压缩档的帧数上限按 [CuFileGenerator.measureCompressedFloorBytes]（`qscale=255` 最粗档的地板）
 * 折算 —— 探针要按**乐观帧数**（用户速度想要多少帧、再被档位条数上限压住）配置渲染器的步长，
 * 所以这里会先 `configureScroll` 一次，最后再按**最终计划**配置一次（渲染器状态由本函数收尾）。
 *
 * @param probe false = 跳过实测（生成进行中的预览，见 `TextViewFragment`）⇒ 用兜底地板
 * @param guard 实测的取消判据（切档位/改规格/离开页面时当场停手，别把几十帧白编完）
 * @param floorOverride 已知的实测地板（探针缓存命中 / 两段式刷新的"补测"阶段）——
 *   给了它就不再实测；`null` 时行为与旧版完全一致（这是"预览不阻塞"的关键接缝）
 */
internal fun planScroll(
    renderer: TextRenderer,
    spec: TextSpec,
    tier: BLEConstants.GenTier,
    probe: Boolean = true,
    guard: CuFileGenerator.RunGuard? = null,
    floorOverride: Int? = null
): ScrollPlanBundle {
    val extent = renderer.scrollExtentPx()
    val travel = TextTimeline.scrollTravel(extent, spec.direction)
    val wanted = TextTimeline.wantedFrames(travel, spec.speedPxPerSec)
    val budget = if (spec.format == TextFormat.V3_COMPRESSED) {
        val optimistic = minOf(wanted, tier.capacitySlots)
        renderer.configureScroll(travel, optimistic, spec.seamless)
        val probeStartedNanos = System.nanoTime()
        val floor = TextProbePolicy.resolveFloor(floorOverride, probe) {
            CuFileGenerator.measureCompressedFloorBytes(renderer, optimistic, guard)
        }
        // 诊断：帧数实测（头段+中段各一个 GOP，最粗档）是预览等待的大头，必须单独计时
        TextPerf.log(
            "probe.floor",
            "ms" to ((System.nanoTime() - probeStartedNanos) / 1_000_000L),
            "probed" to (floorOverride == null && probe), "cached" to (floorOverride != null),
            "optimisticFrames" to optimistic,
            "floorBytes" to floor, "travel" to travel, "len" to spec.text.length
        )
        val b = TextTimeline.frameBudget(tier, TextTimeline.floorWithMargin(floor), compressed = true)
        b to floor
    } else {
        TextTimeline.frameBudget(tier, perFrameBytesOf(spec.format), compressed = false) to 0
    }
    val plan = TextTimeline.scrollPlan(
        extentPx = extent,
        speedPxPerSec = spec.speedPxPerSec,
        direction = spec.direction,
        budget = budget.first,
        seamless = spec.seamless
    )
    // 渲染器要的是**行程 + 帧数**（第 i 帧的位移由 Bresenham 现场算 ⇒ 循环点精确闭合）
    renderer.configureScroll(plan.travelPx, plan.frames, spec.seamless)
    return ScrollPlanBundle(plan, budget.first, budget.first.perFrameBytes, budget.second)
}

/** 单页/逐字模式的预算 + 这次用的地板原值（floor 为 0 表示没有实测） */
internal class PageBudgetBundle(
    val budget: TextTimeline.FrameBudget,
    val floorBytes: Int = 0
)

/**
 * **单页 / 逐字模式的帧预算**：帧数由内容定（1 帧或字数），容量只用来判断"装不装得下"。
 *
 * · 单帧（普通单页）⇒ 用**最细档单帧探针**（那一帧最终就是按最细档落盘的，估算最准）；
 * · 逐字（帧数 = 字数）⇒ 用最粗档地板实测（与滚动同一套口径），界面据此在生成前就报出
 *   "本档最多 N 帧，当前 M 帧" —— 而不是等到生成时才报"超出容量"。
 *
 * @param probe false = 跳过实测（生成进行中的预览）⇒ 用兜底地板
 * @param floorOverride 已知实测地板（探针缓存 / 两段式刷新补测）；给了就不再实测
 */
internal fun pageBudget(
    renderer: TextRenderer,
    frames: Int,
    tier: BLEConstants.GenTier,
    format: TextFormat,
    probe: Boolean = true,
    guard: CuFileGenerator.RunGuard? = null,
    floorOverride: Int? = null
): PageBudgetBundle {
    if (format != TextFormat.V3_COMPRESSED) {
        return PageBudgetBundle(TextTimeline.frameBudget(tier, perFrameBytesOf(format), compressed = false))
    }
    if (frames <= 1) {
        // 单帧: 走最细档（产物就该是这个体积）；不去做"最粗档地板"那件事
        val one = TextProbePolicy.resolveFloor(floorOverride, probe, TextTimeline.DEFAULT_I_FRAME_BYTES) {
            renderer.probeIFrameBytes()
        }
        return PageBudgetBundle(TextTimeline.frameBudget(tier, one, compressed = true), one)
    }
    val floor = TextProbePolicy.resolveFloor(floorOverride, probe) {
        CuFileGenerator.measureCompressedFloorBytes(renderer, frames, guard)
    }
    return PageBudgetBundle(
        TextTimeline.frameBudget(tier, TextTimeline.floorWithMargin(floor), compressed = true),
        floor
    )
}

/** 既有调用点（生成入口 / 单测）的薄封装：行为与 V5.0.1 完全一致 */
internal fun pageFrameBudget(
    renderer: TextRenderer,
    frames: Int,
    tier: BLEConstants.GenTier,
    format: TextFormat,
    probe: Boolean = true,
    guard: CuFileGenerator.RunGuard? = null,
    floorOverride: Int? = null
): TextTimeline.FrameBudget = pageBudget(renderer, frames, tier, format, probe, guard, floorOverride).budget

/**
 * **文字 → `.cu` 的生成入口**（Android 侧）。
 *
 * 步骤（每一步都能在日志/诊断里看到）：
 * 1. 规格校验（空文本 / 滚动模式的字数上限）；
 * 2. 建渲染器（含字素簇切分、分块量测）；
 * 3. **定帧数与逐帧时长**：单页 = 1 帧或簇数（逐字模式先按实测容量校验装不装得下）；
 *    滚动 = [planScroll]（**实测每帧地板 → 帧数上限 → 计划**，与界面预览同一份代码）；
 * 4. 交给 [CuFileGenerator.writeTextFrames] 写文件（`kind=4` 走采样定档 + 单趟落盘，
 *    兼容格式走原样通路）。
 *
 * 失败一律不留半成品（由既有回路保证），返回 [CuFileGenerator.CuGenerationResult] 的 `error` 文案供界面直接显示。
 *
 * @param onProgress 生成进度（0..100，见 [CuFileGenerator.Progress]）
 */
internal suspend fun generateTextCuFile(
    spec: TextSpec,
    outputDir: File,
    tier: BLEConstants.GenTier,
    onProgress: ((Int) -> Unit)? = null
): CuFileGenerator.CuGenerationResult = withContext(Dispatchers.IO) {
    // 1) 规格校验
    if (spec.text.isBlank()) return@withContext textFail("请先输入文字")
    if (spec.mode == TextTimeline.Mode.SCROLL) {
        when (TextTimeline.checkScrollText(spec.text)) {
            TextTimeline.Reject.EMPTY -> return@withContext textFail("请先输入文字")
            TextTimeline.Reject.TOO_LONG ->
                // 文字页在输入时就**就地截断**（`text_note_too_long`），这里是生成入口的兜底；
                // 两处说的上限必须是同一个 `MAX_SCROLL_CHARS`（不许各写一个数）
                return@withContext textFail("滚动文字最多 ${TextTimeline.MAX_SCROLL_CHARS} 个字")
            null -> Unit
        }
    }

    val renderer = TextRenderer(spec)
    val guard = CuFileGenerator.currentRunGuard()
    val outputFile = File(outputDir, "animation_${System.currentTimeMillis()}.cu")
    try {
        // 2) 单页模式先确认放得下（与界面同一个量测器）
        if (spec.mode == TextTimeline.Mode.PAGE && !spec.typing) {
            val m = renderer.measureCurrent()
            if (m.heightPx > TextTimeline.SCREEN_PX) {
                return@withContext textFail(
                    "文字放不下：${m.lines} 行共 ${m.heightPx}px，屏幕只有 ${TextTimeline.SCREEN_PX}px。" +
                        "请调小字号或删减文字（可用\"自动缩放\"）"
                )
            }
        }

        // 3) + 4) 帧计划（与界面预览**同一份**代码：`planScroll` / `pageFrameBudget`）
        val stays: LongArray
        if (spec.mode == TextTimeline.Mode.PAGE) {
            val frames = if (spec.typing) GraphemeClusters.count(TextSpec.scrollTextOf(spec.text)) else 1
            // 逐字模式的帧数由**字数**定 ⇒ 先按实测容量校验：装不下就明确报错，
            // 不静默截断文字（界面预览里也有一条同样的提示）
            val budget = pageFrameBudget(renderer, frames, tier, spec.format, guard = guard)
            if (frames > budget.maxFrames) {
                return@withContext textFail(
                    "逐字模式放不下：${tier.label} 档实测最多 ${budget.maxFrames} 帧（每帧约 " +
                        "${TextTimeline.perFrameKbText(budget.perFrameBytes)}KB），当前需要 $frames 帧。" +
                        "请删减文字或切换到 32M 档"
                )
            }
            val stay = CuFileGenerator.imageStayDelayMs(spec.stayDelayMs)
            stays = LongArray(frames) { stay }
        } else {
            // 压缩档：实测每帧地板 → 帧数上限 → 计划（渲染器的行程/帧数也在这里收尾）
            val bundle = planScroll(renderer, spec, tier, guard = guard)
            stays = LongArray(bundle.plan.frames) { bundle.plan.delayMs }
        }

        // 5) 写入
        CuFileGenerator.writeTextFrames(
            source = renderer,
            stays = stays,
            tier = tier,
            outputFile = outputFile,
            format = spec.format,
            onProgress = onProgress,
            guard = guard
        )
    } finally {
        renderer.close()
    }
}

private fun textFail(message: String) = CuFileGenerator.CuGenerationResult(success = false, error = message)
