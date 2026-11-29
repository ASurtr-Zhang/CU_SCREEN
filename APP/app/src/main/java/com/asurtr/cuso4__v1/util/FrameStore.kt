package com.asurtr.cuso4__v1.util

import com.asurtr.cuso4__v1.ble.BLEConstants
import java.io.File
import java.io.RandomAccessFile

/**
 * **帧缓存**（P2 的落点）—— 把"要用的那些帧"解一次存起来，之后每一趟编码都从这里读。
 *
 * ## 为什么需要它
 * 生成一份 `.cu` 的代价曾经是"**趟数 × 槽位**次解码"：速率搜索每试一个 `q` 就把整套槽位
 * 从视频里解一遍（4K 单帧几百毫秒 ⇒ 十几分钟）。可帧的内容在**同一份素材同一次生成**里
 * 是固定的 —— 解第二遍纯属浪费。这个类就是那份"解一次"的仓库。
 *
 * ## 存什么：**与表示法一一对应**，不做二次转换
 *  - [Form.PLANES_420]：`kind=3` / `kind=4` 要的 4:2:0 三平面（Y 57,600 + Cb/Cr 各 14,400 = 86,400B/帧）；
 *  - [Form.RASTER_565]：`kind=1/2` 要的 RGB565 大端整帧（115,200B/帧）。
 *
 * ⚠ **不能只存一种再现场转另一种**：`RGB → YUV420` 是有损的，从平面反推 565 得不到原来的
 * 565 字节 ⇒ 产物会变。所以形态在抽取前就定好（阶梯通路用 [FrameStore.formForLadder]：
 * 阶梯里还有 4:2:0/压缩档就存三平面, 否则存 565 整帧），抽取段做的转换与逐趟解码时
 * **逐字节一致**（产物逐字节不变的硬约束）。
 * 阶梯退到"形态不符"的档时（例如缓存存的是三平面、这一档要 565）那一档**不走缓存**、
 * 回退逐趟解码 —— 缓存是纯优化，绝不改变产物。
 *
 * ## 放哪里：内存优先，超预算落临时文件
 *  - `frames × 每帧字节 ≤ ramBudget`（默认 `maxMemory/4`，上限 [RAM_BUDGET_CAP]）⇒ 全内存；
 *  - 否则看 `cacheDir` 余量（要留 [DISK_MARGIN] 余量）⇒ 落 `cuso4_frames_*.bin`（顺序写、按下标 seek 读）；
 *  - 两边都不够 ⇒ **不缓存**（[Decision.store] 为 null）⇒ 调用方退回"逐趟解码"，
 *    只是慢，**不会失败**，也**不影响产物**（缓存是纯优化）。
 *
 * 这个类**零 Android 依赖**（只用 `java.io`）⇒ JVM 单测可直接验证"内存/文件两条路的读写一致"。
 */
internal class FrameStore private constructor(
    /** 缓存的形态（决定抽取段做哪种转换） */
    val form: Form,
    /** 缓存的帧数（= 槽位数） */
    val frames: Int,
    /** 落盘文件；null = 纯内存 */
    private val scratch: File?
) {

    /** 每帧的字节数（与表示法一一对应） */
    enum class Form(val bytesPerFrame: Int) {
        /** 4:2:0 三平面（`kind=3` / `kind=4` 用） */
        PLANES_420(BLEConstants.CU_Y_BYTES + 2 * BLEConstants.CU_CHROMA_BYTES),

        /** RGB565 大端整帧（`kind=1/2` 用） */
        RASTER_565(BLEConstants.CU_FRAME_BYTES),

        /**
         * **两种形态都存** —— 抽帧那一次解码同时产出两份，整条阶梯谁都不必再解一遍。
         *
         * 只给**图片通路**用: 它的"解码"是一次图片解码（`BitmapFactory`，贵），而 RGB565 与
         * 4:2:0 **同出于那一张位图** ⇒ 一次解码就能喂满 `kind=1/2`（565）与 `kind=3/4`（三平面）。
         * 定时素材通路**不能**用它: 那里的 565 只能由 `MediaMetadataRetriever` 的位图路径产出，
         * 而三平面来自 P3 顺序硬解 —— 两条不同的解码管线, 强行"都存"会白跑一趟贵的
         * （见 [FrameStore.formForLadder] 的说明）。
         *
         * ⚠ **写入方必须两种都写**（[putPlanes] + [putRaster]）: 只写一半就是"半可用仓",
         * 读另一半会当场报"第 i 帧还没抽取"（宁可明确报错, 也不给零值）。
         */
        BOTH(BLEConstants.CU_Y_BYTES + 2 * BLEConstants.CU_CHROMA_BYTES + BLEConstants.CU_FRAME_BYTES)
    }

    /** 本仓的**三平面**区在每帧块里的偏移（只有 [Form.BOTH] 才有偏移; 其余形态从 0 起） */
    private val planesBytes: Int
        get() = BLEConstants.CU_Y_BYTES + 2 * BLEConstants.CU_CHROMA_BYTES

    private fun hasPlanes(): Boolean = form == Form.PLANES_420 || form == Form.BOTH

    private fun hasRaster(): Boolean = form == Form.RASTER_565 || form == Form.BOTH

    /**
     * 这个仓**能不能直接喂** [wanted] 那一档（[Form.BOTH] 两种都能喂）。
     *
     * 生成通路用它挑"这一档走缓存还是走直取源" —— 判据只有这一处, 免得两处各写一遍 `when`。
     */
    fun serves(wanted: Form): Boolean = form == wanted || form == Form.BOTH

    private val ramPlanes: Array<CuFileGenerator.Ycbcr420Planes?>? =
        if (scratch == null && hasPlanes()) arrayOfNulls(frames) else null

    private val ramRaster: Array<ByteArray?>? =
        if (scratch == null && hasRaster()) arrayOfNulls(frames) else null

    private var file: RandomAccessFile? = if (scratch != null) RandomAccessFile(scratch, "rw") else null

    /** true = 全内存；false = 落盘（UI/日志用） */
    val usesRam: Boolean get() = scratch == null

    /** 缓存占用的字节数（UI/日志用） */
    val bytes: Long get() = frames.toLong() * form.bytesPerFrame

    /** 落盘文件（调用方据此登记"生成期间别被缓存清理删掉"）；内存模式为 null */
    val scratchFile: File? get() = scratch

    private fun offsetOf(i: Int): Long = i.toLong() * form.bytesPerFrame

    private fun checkIndex(i: Int) {
        require(i in 0 until frames) { "帧下标越界: $i (共 $frames)" }
    }

    /**
     * 写入第 [i] 帧的 4:2:0 三平面。
     *
     * ⚠ **必须传副本语义**：转换器（`toYcbcr420`）复用同一组缓冲，直接把它的返回值存进来会
     * 让所有帧指向同一块内存 ⇒ 这里**自己拷一份**（内存模式拷进本仓库的数组，落盘模式写文件）。
     */
    fun putPlanes(i: Int, planes: CuFileGenerator.Ycbcr420Planes) {
        checkIndex(i)
        require(hasPlanes()) { "形态不符: $form" }
        val raf = file
        if (raf != null) {
            raf.seek(offsetOf(i))
            raf.write(planes.y)
            raf.write(planes.cb)
            raf.write(planes.cr)
        } else {
            ramPlanes!![i] = CuFileGenerator.Ycbcr420Planes(
                planes.y.copyOf(), planes.cb.copyOf(), planes.cr.copyOf()
            )
        }
    }

    /**
     * 写入第 [i] 帧的 RGB565 整帧。
     *
     * 这里**接管**传入数组的所有权（`bitmapToRgb565` 每次都新建一个 ⇒ 不存在别名问题），
     * 内存模式下不再拷第二份。
     */
    fun putRaster(i: Int, raster: ByteArray) {
        checkIndex(i)
        require(hasRaster()) { "形态不符: $form" }
        require(raster.size == BLEConstants.CU_FRAME_BYTES) {
            "整帧长度不符: ${raster.size} != ${BLEConstants.CU_FRAME_BYTES}"
        }
        val raf = file
        if (raf != null) {
            // BOTH: 565 排在每帧块的三平面之后（偏移固定, 读写同一处算法）
            raf.seek(offsetOf(i) + if (form == Form.BOTH) planesBytes.toLong() else 0L)
            raf.write(raster)
        } else {
            ramRaster!![i] = raster
        }
    }

    /** 读第 [i] 帧的 4:2:0 三平面（每次返回**新的**数组：调用方可能跨趟持有） */
    fun planes(i: Int): CuFileGenerator.Ycbcr420Planes {
        checkIndex(i)
        require(hasPlanes()) { "形态不符: $form" }
        val raf = file
        if (raf == null) {
            return ramPlanes!![i] ?: error("第 $i 帧还没抽取")
        }
        raf.seek(offsetOf(i))
        val y = ByteArray(BLEConstants.CU_Y_BYTES)
        val cb = ByteArray(BLEConstants.CU_CHROMA_BYTES)
        val cr = ByteArray(BLEConstants.CU_CHROMA_BYTES)
        raf.readFully(y)
        raf.readFully(cb)
        raf.readFully(cr)
        return CuFileGenerator.Ycbcr420Planes(y, cb, cr)
    }

    /** 读第 [i] 帧的 RGB565 整帧（每次返回**新的**数组） */
    fun raster(i: Int): ByteArray {
        checkIndex(i)
        require(hasRaster()) { "形态不符: $form" }
        val raf = file
        if (raf == null) {
            return ramRaster!![i] ?: error("第 $i 帧还没抽取")
        }
        val out = ByteArray(BLEConstants.CU_FRAME_BYTES)
        raf.seek(offsetOf(i) + if (form == Form.BOTH) planesBytes.toLong() else 0L)
        raf.readFully(out)
        return out
    }

    /**
     * 关闭并**删掉落盘文件**（内存模式只是把引用放掉）。可重复调用。
     *
     * 生成结束（成功 / 失败 / 取消）都必须走到这里 —— 一份 4:2:0 的 1200 槽缓存是 104MB，
     * 留在 `cacheDir` 里就是空间黑洞。（万一进程被杀：文件名是 `cuso4_` 前缀，
     * `CachePolicy.isSweepableTopLevel` 会在下次清理时回收。）
     */
    fun close() {
        runCatching { file?.close() }
        file = null
        ramPlanes?.fill(null)
        ramRaster?.fill(null)
        scratch?.let { runCatching { it.delete() } }
    }

    /** 建仓决策：`store == null` 时 [note] 说明为什么没缓存（日志/诊断用，纯字符串） */
    internal class Decision(val store: FrameStore?, val note: String)

    companion object {

        /** 内存缓存的**硬上限**：再大就宁可走磁盘，别把 App 推到 OOM 边缘 */
        const val RAM_BUDGET_CAP = 64L * 1024 * 1024

        /** 落盘前必须留出的磁盘余量（快满的设备不要让生成把它撑爆） */
        const val DISK_MARGIN = 32L * 1024 * 1024

        /**
         * 表示法 ⇒ 缓存形态（唯一映射处）。
         *
         * 565 的两档（[CuRepresentation.MODE_RAW_565] / [CuRepresentation.MODE_DELTA]）存 565 整帧,
         * 4:2:0 的两档（[CuRepresentation.MODE_RAW_420] / [CuRepresentation.MODE_COMPRESSED]）存三平面。
         */
        fun formFor(mode: Int): Form = when (mode) {
            CuRepresentation.MODE_RAW_565, CuRepresentation.MODE_DELTA -> Form.RASTER_565
            else -> Form.PLANES_420
        }

        /**
         * **定时素材（GIF/MP4）**的形态选择: 阶梯里只要还有 4:2:0 / 压缩档（都读三平面）, 就存三平面。
         *
         * 为什么不按"首选档"选: 阶梯的首选档恒为 565（第一位）, 而它名义上只占**一趟**、
         * 还可能因超 cap **当场中断**（只解几十帧）; 真正会跑很多趟的是压缩档的速率搜索。
         * 把缓存押在"后面那几档吃得上"的形态上, 最坏也只是 565 各档回退**逐趟解码**。
         * **只影响解码次数与耗时, 一个字节都不影响产物**（形态不符的档本来就不走缓存）。
         *
         * 阶梯里只剩 565 两档时（不允许压缩且 4:2:0 也装不下）反正读 565 ⇒ 存 565。
         *
         * ⚠ **这里不用 [Form.BOTH]**: 定时素材的两条解码管线不同 —— 三平面来自 P3 顺序硬解
         * （十三毫秒级, 便宜）, 而 565 只能走 `MediaMetadataRetriever` 的位图路径（贵一个量级）。
         * "都存"意味着**每一帧**都要跑一遍贵的那条; 而 565 两档在装不下时**当场中断**
         * （实测 278 帧的素材各只读 63 帧）⇒ 按需解码反而更省。图片通路不存在这个问题,
         * 它的两种形态同出于**一次**图片解码（见 [Form.BOTH]）。
         */
        fun formForLadder(ladder: List<Int>): Form =
            if (ladder.any { formFor(it) == Form.PLANES_420 }) Form.PLANES_420 else Form.RASTER_565

        /** 内存预算：`maxMemory/4`，上限 [RAM_BUDGET_CAP] */
        fun ramBudget(maxMemoryBytes: Long = Runtime.getRuntime().maxMemory()): Long =
            minOf(maxMemoryBytes / 4, RAM_BUDGET_CAP)

        /**
         * 决定"这份素材的帧往哪放"。**永不抛异常、永不返回"半可用"的仓**：
         * 任何一步失败都退回"不缓存"（调用方照旧逐趟解码）。
         */
        fun decide(
            frames: Int,
            form: Form,
            cacheDir: File,
            ramBudgetBytes: Long = ramBudget()
        ): Decision {
            if (frames <= 0) return Decision(null, "没有帧, 不需要缓存")
            val need = frames.toLong() * form.bytesPerFrame
            val mb = { v: Long -> String.format(java.util.Locale.US, "%.1fMB", v / 1048576.0) }
            if (need <= ramBudgetBytes) {
                return Decision(FrameStore(form, frames, null), "内存缓存 ${mb(need)} (预算 ${mb(ramBudgetBytes)})")
            }
            val free = runCatching { cacheDir.usableSpace }.getOrDefault(0L)
            if (free < need + DISK_MARGIN) {
                return Decision(
                    null,
                    "需 ${mb(need)} > 内存预算 ${mb(ramBudgetBytes)}, 磁盘余量 ${mb(free)} 不足" +
                            "(要留 ${mb(DISK_MARGIN)}) ⇒ 不缓存"
                )
            }
            val scratch = File(cacheDir, "$FILE_PREFIX${System.currentTimeMillis()}.bin")
            return try {
                val store = FrameStore(form, frames, scratch)
                store.file?.setLength(need)
                Decision(store, "文件缓存 ${mb(need)} -> ${scratch.name} (磁盘余量 ${mb(free)})")
            } catch (e: Exception) {
                scratch.delete()
                Decision(null, "建缓存文件失败(${e.javaClass.simpleName}) ⇒ 不缓存")
            }
        }

        /** 落盘缓存的文件名前缀（[CachePolicy.isSweepableTopLevel] 也认 `cuso4_` 前缀） */
        const val FILE_PREFIX = "cuso4_frames_"

        /**
         * **清掉上次留下的帧缓存**（V4.9.13）。
         *
         * 为什么需要：进程被杀 / 用户强退时 `runTimedMaterial` 的 `finally` 跑不到，
         * 一份 49~65MB 的 `cuso4_frames_*.bin` 就留在 `cacheDir` 里。危害有两个：
         *  ① 白占几十 MB；
         *  ② 更实际的是 —— 下一次生成的 [decide] 会看到"磁盘余量不足"而**放弃缓存**（退化成逐趟解码）。
         * 所以每次生成开跑前先清一遍（只删自己的前缀, 不碰别人的文件）。
         *
         * @return 删掉的字节数（日志/自查用）
         */
        fun purgeStale(cacheDir: File): Long {
            val files = cacheDir.listFiles { f -> f.isFile && f.name.startsWith(FILE_PREFIX) } ?: return 0L
            var freed = 0L
            for (f in files) {
                val size = f.length()
                if (runCatching { f.delete() }.getOrDefault(false)) freed += size
            }
            return freed
        }
    }
}
