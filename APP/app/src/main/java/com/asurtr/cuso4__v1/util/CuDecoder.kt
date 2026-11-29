package com.asurtr.cuso4__v1.util

import android.util.Log
import com.asurtr.cuso4__v1.ble.BLEConstants
import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile

/**
 * 顺序播放时允许用「从上一帧顺序叠加」走过的最多跳帧数（见 [CuDecoder.forwardSkipRange]）。
 *
 * 预览 2X 会被显示上限丢帧 ⇒ 源帧索引一次跳 1~2 帧；而 [CuDecoder.composeFromNearestFull]
 * 要从最近的 I 帧重解（kind=4 实测每 60 帧一个 I ⇒ 最多 60 次解码）。跳帧走顺序叠加只需
 * 1~2 次解码；跨度超过本阈值（随机定位/大跳）时才重组，那里重组反而更便宜。
 */
internal const val MAX_SEQUENTIAL_SKIP = 16

/**
 * `.cu` 解码器 —— **纯 Kotlin**, 因此能在普通 JVM 单测里
 * 与 [CuEncoder] 做往返验证 (见 CuDecoderTest)。
 *
 * 与 [CuFileValidator] 的关系: 校验器只回答"这份文件能不能发给设备";
 * 解码器要额外把记录表留下来、按需把每一帧**合成**出来, 让"预览"页播放
 * **真正将要发给设备的内容**(含裁切与逐帧时长)。两者的格式判据与报错措辞完全一致,
 * 不重复定义"什么算合法" —— 文件头画像这一条更是**同一份实现**（[CuHeaderProfileCheck]）,
 * 于是"预览能放、发送被拒"这一类分歧在结构上不可能再出现。
 *
 * ⚠ 唯一的 Android 接触点是 [logW] 的日志出口（带兜底: 纯 JVM 环境下 `android.util.Log`
 *   是"调用即抛"的桩, 那里退回 stderr）; 其余全部是纯 Kotlin/Java, 单测不需要 Android 运行时。
 *
 * 解码要点:
 *   · 头部 16B 大端 + 顺序记录, 记录 = 10B 头 + payload;
 *   · DELTA 记录只带**变化行**(30B 掩码 + 变化行各 480B), 必须叠加到前一帧上,
 *     所以随机定位要从最近的**自包含记录**(FULL / kind=3 / kind=4 的 I 帧)一路合成到目标帧
 *     (第一条必为自包含记录 —— 自 `kind=3`/`kind=4` 起都允许打头, 必然收敛);
 *   · kind=4 记录由块编解码层 [CuBlockDecoder] 解到内部 4:2:0 三平面, 再走
 *     [ycbcr420ToRgb565] **同一条**渲染路径 —— 于是缩略图/预览/565→ARGB 与 1/2/3 完全一致;
 *   · 文件头画像缺失或与记录不符 ⇒ **禁止打开/播放**（[OpenResult.Fail] + 统一文案,
 *     判据与发送闸门同源, 见 [CuHeaderProfileCheck]）;
 *   · 顺序播放/小步快进（差 1..[MAX_SEQUENTIAL_SKIP] 帧, 预览 2X 丢帧的形态）只按记录顺序
 *     叠加对应记录（O(变化行), 每帧 1~2 条）; 只有向后跳/大跨度随机定位才从最近自包含帧重组;
 *   · 32M 档文件可达 31MB: 超过 [IN_MEMORY_MAX_BYTES] 用 RandomAccessFile 按需读,
 *     不把整份文件读进内存; 小文件整体读入, 播放期间零 I/O 且零临时分配。
 */
class CuDecoder private constructor(
    private val source: Source,
    val info: Info
) : Closeable {

    /** 记录表条目 (只存元信息, 帧数据播放时按需读) */
    class Record(
        val index: Int,
        /** 记录头在文件中的偏移 */
        val offset: Long,
        val delayMs: Long,
        /** [BLEConstants.CU_KIND_FULL] / [BLEConstants.CU_KIND_DELTA] / [BLEConstants.CU_KIND_YCBCR] / [BLEConstants.CU_KIND_COMPRESSED] */
        val kind: Int,
        val dataLen: Long,
        /**
         * kind=4 且帧头 `flags8` 的 IS_I 位置起（自包含 I 帧 ⇒ 可作随机访问锚点）;
         * 其余 kind 恒 false（自包含性由 kind 本身决定）。
         */
        val isIFrame: Boolean = false
    )

    /** 解码所得的文件信息 (记录表 + 时间轴, 不含帧数据) */
    class Info(
        val width: Int,
        val height: Int,
        val fileSize: Long,
        val records: List<Record>,
        /** 每帧起始时间 (ms); 长度 = 帧数 + 1, 末位即总时长, 供进度条与拖动定位 */
        val startMs: LongArray,
        val fullRecords: Int,
        val deltaRecords: Int,
        /** kind=3 (YCbCr 4:2:0) 记录条数 */
        val ycbcrRecords: Int,
        /** kind=4 (V3 块压缩) 记录条数; >0 表示该文件走块解码通路 */
        val compressedRecords: Int = 0,
        /**
         * 文件头 `flags` 的**编码画像**（[CuCodecProfile]）—— 强制字段, 恒非 0:
         * kind=1 ⇒ `0x101` / 含 kind=2 行增量 ⇒ `0x181` / kind=3 ⇒ `0x102` /
         * kind=4 ⇒ `0x104`(全 I) 或 `0x184`(含 P 帧)。
         * 缺失或与记录不符的文件在 [open] 就被拒收, 不会走到这里。
         */
        val profileFlags: Int = 0,
        /** 非致命提示 (头部时长与逐帧累加不一致等), 不影响播放 */
        val warnings: List<String>,
        /**
         * 按需扫描整份文件求 [maxRowOps] 的**唯一实现入口**（由 [open] 提供: 只有它拿得到
         * 记录表与文件源）。默认 `{ 0 }` ⇒ 非 kind=4 的文件与单测构造的 Info 都不用付这个代价。
         */
        private val rowOpsScan: () -> Long = { 0L }
    ) {
        /**
         * 画像: 编码族。
         *
         * 打开时已由 [CuHeaderProfileCheck] 与记录自描述交叉校验 ⇒ 这里读出来的 `flags`
         * 与 payload 自描述**必然一致**（不符的文件根本走不到 [Ok][OpenResult.Ok]）。
         */
        val codec: Int get() = CuCodecProfile.codecOf(profileFlags)

        /**
         * **未压缩 4:2:0 的等价值**（字节）: `frameCount × (10 + 86,400)` = `frameCount × 86,410`,
         * 供预览显示压缩率。
         *
         * `86,400` = [BLEConstants.CU_YCBCR420_PLANES] = Y(240×240) + Cb(120×120) + Cr(120×120)
         * 即三平面原样（**不含** `payload[0]` 的 `sub_format` 字节）; 加上 10B 记录头 ⇒ 每帧 86,410B。
         * 与 [CuRepresentation.budgetOf] 的 `raw420` **逐字节一致**（同一常量、同一公式）:
         * 压缩率的分母与表示法决策的分母必须同源。
         */
        val rawFrameBytes: Long
            get() = frameCount.toLong() * (BLEConstants.CU_RECORD_HEADER_SIZE +
                    BLEConstants.CU_YCBCR420_PLANES)

        val frameCount: Int get() = records.size

        val totalDurationMs: Long get() = startMs[frameCount]

        /**
         * 整份文件里**最坏块行的解码操作数**（kind=4 专有; 固件 pre-flight 的同一口径）。
         *
         * 固件在解一帧之前, 只看 `mask + 每块的 n_ac` 就能算出"这一帧最重的那条块行要多少操作",
         * 并与 60,000 的行预算（[CuFileGenerator.ROW_OPS_BUDGET]）对照。这里把**同一把尺子**
         * 架在文件本身上: 逐条 kind=4 记录取最坏块行, 再取全片最大 ⇒ 预览页报出的就是
         * 设备将会算出的数,**不依赖生成端自报**。
         *
         * 口径细节（与编码侧 `CuBlockEncoder.lastWorstRowOps` 的差别在这里）:
         *  · 只计**掩码置位、真有记录**的块 —— 未置位块固件根本不碰它;
         *  · 于是 P 帧上这个值 ≤ 编码侧那条"45 块全计入"的上界（I 帧两者相等, 掩码全置位）;
         *  · 比编码侧的上界大 ⇒ 位流与固件口径不符, 该查的是编码器, 不是固件。
         *
         * **按需计算**（[rowOpsScan]）: 要读遍所有 kind=4 payload 并解析块表 —— 代价与"发之前
         * 跑一遍校验器"同量级, 因此只在**真正要显示它的地方**（预览页信息区）付这一次。
         *
         * 0 = 没有可算的 kind=4 记录（非 kind=4 文件, 或位流连解析都过不去 ——
         * 后者的合法性由 [CuFileValidator] 判定, 不在这里下结论）。
         */
        val maxRowOps: Long by lazy(LazyThreadSafetyMode.NONE, rowOpsScan)

        /** 时间 → 帧号 (二分查找, 越界自动钳到首/末帧) */
        fun frameIndexAt(timeMs: Long): Int {
            if (timeMs <= 0L) return 0
            var lo = 0
            var hi = frameCount - 1
            var ans = 0
            while (lo <= hi) {
                val mid = (lo + hi) / 2
                if (startMs[mid] <= timeMs) {
                    ans = mid
                    lo = mid + 1
                } else {
                    hi = mid - 1
                }
            }
            return ans
        }
    }

    /** 复用的合成缓存: 顺序播放时它就是"当前帧" */
    private val cache = ByteArray(BLEConstants.CU_FRAME_BYTES)
    private var cachedIndex = -1

    // kind=4 (V3 块压缩) 的跨帧显示状态: P 帧只解掩码置位的块, 未置位块保留旧画面,
    // 因此这三平面必须与 [cache] **同步演进**。延迟分配: 1/2/3 的文件不需要这 86KB。
    private val planeY: ByteArray by lazy { ByteArray(BLEConstants.CU_Y_BYTES) }
    private val planeCb: ByteArray by lazy { ByteArray(BLEConstants.CU_CHROMA_BYTES) }
    private val planeCr: ByteArray by lazy { ByteArray(BLEConstants.CU_CHROMA_BYTES) }

    /**
     * 合成第 [index] 帧到 [dst] (长度必须等于 [BLEConstants.CU_FRAME_BYTES])。
     * 顺序播放时只叠加一条记录; 跳帧时从最近的 FULL 重组。
     */
    fun renderFrame(index: Int, dst: ByteArray) {
        require(dst.size == BLEConstants.CU_FRAME_BYTES) {
            "帧缓冲长度必须是 ${BLEConstants.CU_FRAME_BYTES}, 实际 ${dst.size}"
        }
        require(index in 0 until info.frameCount) { "帧号越界: $index (共 ${info.frameCount} 帧)" }

        if (index != cachedIndex) {
            // 顺序播放（含 2X 丢帧跳变）→ 从上一帧起按记录顺序叠加即可；
            // 只有向后跳 / 跨度太大（随机定位）才从最近的 I 帧重组。
            val forward = if (cachedIndex >= 0) forwardSkipRange(cachedIndex, index) else null
            if (forward != null) {
                for (i in forward) applyRecord(info.records[i], cache)
            } else {
                composeFromNearestFull(index)
            }
            cachedIndex = index
        }
        System.arraycopy(cache, 0, dst, 0, cache.size)
    }

    /**
     * 顺序播放的「跳帧快进」区间：从 [from] 之后一路叠加到 [to]。
     *
     * 返回 null 的两类情况一律走 [composeFromNearestFull]：
     *  · 向后跳（seek 往回，缓存已失效）；
     *  · 向前跨度 > [MAX_SEQUENTIAL_SKIP]（随机定位，从最近的 I 帧重组更便宜）。
     *
     * 纯逻辑，单测直接钉（[CuDecoderTest] 的 `forwardSkipRange_*`）。
     */
    internal fun forwardSkipRange(from: Int, to: Int): IntRange? {
        if (from < 0) return null                  // 还没渲染过任何帧 ⇒ 交给重组
        val gap = to - from
        if (gap <= 0 || gap > MAX_SEQUENTIAL_SKIP) return null
        return (from + 1)..to
    }

    /**
     * 从 index 之前最近的**自包含**记录开始, 一路合成到 index。
     *
     * kind=4 的 P 帧依赖前一帧的显示状态, 但**不需要**在这里清空三平面: 锚点必然是自包含记录
     * (kind=4 文件的第一条必须是 I 帧, 位流保证 I 帧块掩码 1350 位全置位) ⇒ 锚点会把三平面
     * 逐块全量重写, 旧内容不可能残留。
     */
    private fun composeFromNearestFull(index: Int) {
        var start = index
        while (start > 0 && !isSelfContained(info.records[start])) start--
        java.util.Arrays.fill(cache, 0)
        for (i in start..index) applyRecord(info.records[i], cache)
    }

    /** 该记录是否自包含（可作随机访问锚点）: FULL / kind=3 / kind=4 的 I 帧 */
    private fun isSelfContained(rec: Record): Boolean = when (rec.kind) {
        BLEConstants.CU_KIND_FULL, BLEConstants.CU_KIND_YCBCR -> true
        BLEConstants.CU_KIND_COMPRESSED -> rec.isIFrame
        else -> false
    }

    /**
     * 把一条记录叠加到 [dst]: FULL 覆盖整帧, 4:2:0 / V3 块压缩解成整帧,
     * DELTA 只覆盖掩码置位的行。
     *
     * 三种自包含记录都**就地解成"大端 RGB565 整帧"**, 于是缩略图/预览/RGB565→ARGB
     * 整条后续管线与 FULL 完全一致。
     */
    private fun applyRecord(rec: Record, dst: ByteArray) {
        val payloadOff = rec.offset + REC
        if (rec.kind == BLEConstants.CU_KIND_FULL) {
            source.copyTo(payloadOff, BLEConstants.CU_FRAME_BYTES, dst, 0)
            return
        }
        if (rec.kind == BLEConstants.CU_KIND_YCBCR) {
            ycbcr420ToRgb565(source.readAt(payloadOff, rec.dataLen.toInt()), dst)
            return
        }
        if (rec.kind == BLEConstants.CU_KIND_COMPRESSED) {
            val payload = source.readAt(payloadOff, rec.dataLen.toInt())
            val frame = CuBlockDecoder.parse(payload)
                ?: throw IllegalStateException("第 ${rec.index + 1} 条 kind=4 记录位流不合法")
            if (!CuBlockDecoder.decodeInto(frame, payload, planeY, planeCb, planeCr)) {
                throw IllegalStateException("第 ${rec.index + 1} 条 kind=4 记录解码失败")
            }
            planesToRgb565(planeY, 0, planeCb, 0, planeCr, 0, dst)
            return
        }

        val mask = source.readAt(payloadOff, MASK)
        var rowOff = payloadOff + MASK
        for (row in 0 until ROWS) {
            if ((mask[row / 8].toInt() and (1 shl (row % 8))) != 0) {
                source.copyTo(rowOff, ROW, dst, row * ROW)
                rowOff += ROW
            }
        }
    }

    override fun close() {
        source.close()
    }

    /** 打开结果: 成功给出解码器, 失败给出可读原因 (措辞与 [CuFileValidator] 一致) */
    sealed class OpenResult {
        class Ok(val decoder: CuDecoder) : OpenResult()

        /**
         * @param reason **用户可见**原因（唯一允许出现在界面上的文本）
         * @param detail 可选的**技术**详情（哪条判据、哪个字段不符）; **只进日志与诊断,
         *   不得拼进 [reason]** —— 用户需要的是"怎么办", 不是位域偏移
         * @param reasonIsFinal [reason] 是否已是**完整**文案: `true` ⇒ 界面**只显示它**,
         *   不得再套 `preview_validation_fail` / `preview_load_failed` 之类的前后缀;
         *   界面若要按语言取文案, 用 `R.string.verify_failed_regenerate`（与
         *   [CuDecoder.MSG_VERIFY_FAILED] 同文）
         */
        class Fail(
            val reason: String,
            val detail: String? = null,
            val reasonIsFinal: Boolean = false
        ) : OpenResult()
    }

    /** 读取语义: 从 [off] 读/拷 [len] 字节 */
    private interface Source : Closeable {
        val size: Long
        fun readAt(off: Long, len: Int): ByteArray
        fun copyTo(off: Long, len: Int, dst: ByteArray, dstOff: Int)
    }

    /** 内存源: 零拷贝直达帧缓冲, 播放期间不产生临时数组 */
    private class ByteArraySource(private val bytes: ByteArray) : Source {
        override val size: Long get() = bytes.size.toLong()

        override fun readAt(off: Long, len: Int): ByteArray {
            check(off >= 0 && off + len <= bytes.size) { "越界读取 off=$off len=$len size=${bytes.size}" }
            return bytes.copyOfRange(off.toInt(), off.toInt() + len)
        }

        override fun copyTo(off: Long, len: Int, dst: ByteArray, dstOff: Int) {
            check(off >= 0 && off + len <= bytes.size) { "越界读取 off=$off len=$len size=${bytes.size}" }
            System.arraycopy(bytes, off.toInt(), dst, dstOff, len)
        }

        override fun close() = Unit
    }

    /**
     * 文件源: 走 [BufferedFileReader]（64KB 预读窗口），只适合大文件（小文件整体进内存）。
     *
     * 为什么不是"每次 seek+read"：解析是逐条读 10B 记录头的模式，7900 条记录 = 近万次系统调用
     * （`maxRowOps` 扫描与发送前校验又是两趟同样的模式）。加窗口后顺序访问几乎零系统调用
     * —— 切页时用户等的就是这段（V4.9.20）。
     */
    private class FileSource(file: File) : Source {
        private val reader = BufferedFileReader(file)
        override val size: Long get() = reader.size

        override fun readAt(off: Long, len: Int): ByteArray = reader.readAt(off, len)

        override fun copyTo(off: Long, len: Int, dst: ByteArray, dstOff: Int) =
            reader.copyTo(off, len, dst, dstOff)

        override fun close() = reader.close()
    }

    companion object {

        /**
         * 超过这个体积就不整体读入内存（V4.9.21 起 **1MB**，原 8MB）。
         *
         * ## 两条读取路径
         * ```
         * ≤ 本阈值 : ByteArraySource —— 整份读进 Java 堆, 之后全是 arraycopy（零系统调用）
         * >  本阈值 : FileSource      —— 按需读, 走 64KB 自适应预读窗口（BufferedFileReader）
         * ```
         *
         * ## 为什么从 8MB 降到 1MB
         *  · **8MB 的来由是"手上没有靠得住的文件读取实现"**：那时超过阈值就直接 `seek+read`，
         *    所以要让 8M 档的产物（≤7.34MB）整体进内存才够快 —— 代价是**每次打开都分配一份
         *    与文件等大的堆内存**（7MB 文件的 open = 7MB 分配 + 7MB memcpy），而预览页
         *    **每次切页都会重新 open 一次**（`onPause` 释放解码器、回来重建）；
         *  · V4.9.20 有了 [BufferedFileReader]（64KB 自适应窗口）之后这条理由不成立了：实测
         *    1200 条记录的 5MB 文件解析 **7.25ms → 2.84ms（2.55×）**，且播放侧读整帧 payload
         *    走"大块绕开窗口直读"，每帧一次 `readFully`（20FPS 下 ~20 次/秒，page cache 拷贝
         *    是微秒级）；
         *  · 降下来之后**只有真正的小文件**才整体进内存，大文件的常态占用从"文件大小"降到 64KB。
         *
         * ⚠ **等价性**由测试钉住（`BufferedFileReaderTest.解码器_内存源与预读文件源解析结果逐项一致`）：
         * 两条源必须逐字节等价 —— 这是纯粹的**内存/CPU 取舍**，与判据、产物无关。
         */
        const val IN_MEMORY_MAX_BYTES = 1L * 1024 * 1024

        /**
         * 文件头画像与记录不符时的**用户可见**文案 —— 与 `values/strings.xml` /
         * `values-en/strings.xml` 的 `verify_failed_regenerate` 同文（中英各一条）。
         *
         * 只告诉用户"怎么办"（重新生成）: 具体哪一条判据不符属于**技术**细节,
         * 见 [logW] 日志与 [OpenResult.Fail.detail]。
         */
        const val MSG_VERIFY_FAILED = "校验失败，请重新生成文件"

        /** 日志 TAG（诊断输出; 见 [logW]） */
        private const val TAG = "CuDecoder"

        /**
         * 把**技术**原因写进日志。
         *
         * ⚠ 为什么要兜底: 本类必须在**纯 JVM 单测**里跑（判据全靠单测守着）, 而本模块没有开
         * `testOptions.unitTests.returnDefaultValues` ⇒ 单测里 `android.util.Log` 是
         * "一调用就抛"的桩（`RuntimeException: Method w in android.util.Log not mocked`）。
         * 所以这里失败就退回 stderr, 设备上则正常写 Logcat —— 两条路都**不影响解码结果**,
         * 也不需要为了日志去改全局测试行为（那会掩盖别的"Android API 未 mock"问题）。
         */
        private fun logW(message: String) {
            try {
                Log.w(TAG, message)
            } catch (_: Throwable) {
                System.err.println("$TAG: $message")
            }
        }

        private const val HDR = BLEConstants.CU_HEADER_SIZE
        private const val REC = BLEConstants.CU_RECORD_HEADER_SIZE
        private const val ROW = BLEConstants.CU_ROW_BYTES
        private const val MASK = BLEConstants.CU_ROW_MASK_BYTES
        private const val ROWS = BLEConstants.CU_FRAME_HEIGHT

        /** kind=4 payload 的 `sub_format`（本版只认 1） */
        private const val CU_SUB_FORMAT_BLOCK = 1

        /** 打开磁盘上的 .cu */
        fun open(file: File): OpenResult = open(file, IN_MEMORY_MAX_BYTES)

        /**
         * 打开磁盘上的 .cu（**带测试接缝**）。
         *
         * @param inMemoryMaxBytes 文件不超过它就整体读进内存（见 [IN_MEMORY_MAX_BYTES]）。
         *   单测传 **-1** ⇒ 强制走 [FileSource]（预读缓冲那条路）—— 小文件默认永远走内存源,
         *   文件源就永远没人测, 而"两条源必须逐字节等价"正是这一层最该钉住的性质。
         */
        internal fun open(file: File, inMemoryMaxBytes: Long): OpenResult {
            if (!file.exists()) return OpenResult.Fail("文件不存在")
            return try {
                val src = if (file.length() <= inMemoryMaxBytes) {
                    ByteArraySource(file.readBytes())
                } else {
                    FileSource(file)
                }
                parse(src)
            } catch (e: Exception) {
                OpenResult.Fail("读取失败: ${e.message}")
            }
        }

        /** 直接从字节打开 (单测与小文件用) */
        fun open(bytes: ByteArray): OpenResult = try {
            parse(ByteArraySource(bytes))
        } catch (e: Exception) {
            OpenResult.Fail("读取失败: ${e.message}")
        }

        /** 解析; 失败时保证关闭数据源 */
        private fun parse(source: Source): OpenResult {
            var ok = false
            try {
                val result = parseOrFail(source)
                ok = result is OpenResult.Ok
                return result
            } finally {
                if (!ok) source.close()
            }
        }

        private fun parseOrFail(source: Source): OpenResult {
            val size = source.size
            if (size < HDR) return OpenResult.Fail("文件过短 ($size B)")

            val head = source.readAt(0, HDR)
            val magic = beInt(head, 0)
            if (magic != BLEConstants.CU_MAGIC) {
                return OpenResult.Fail(
                    "magic 0x%08X 不是当前 .cu 格式 (期望 0x%08X)".format(magic, BLEConstants.CU_MAGIC)
                )
            }
            val declared = beShort(head, 4)
            val width = beShort(head, 6)
            val height = beShort(head, 8)
            if (width != BLEConstants.CU_FRAME_WIDTH || height != BLEConstants.CU_FRAME_HEIGHT) {
                return OpenResult.Fail("帧尺寸 $width x $height != 240 x 240")
            }
            if (declared <= 0) return OpenResult.Fail("记录数为 0")

            val flags = beShort(head, 10)
            val headerDuration = beInt(head, 12).toLong() and 0xFFFFFFFFL

            val records = ArrayList<Record>(declared)
            var off = HDR.toLong()
            var duration = 0L
            var full = 0
            var delta = 0
            var ycbcr = 0
            var compressed = 0
            /**
             * **依赖前帧的记录**条数（kind=2 行增量 + kind=4 的 P 帧）—— 画像 INTER 位的一致性判据。
             * 这两类记录都必须叠加到前一帧上, kind=1/3 全自包含。
             */
            var interRecords = 0
            /** 首条记录 payload 的 sub_format（供画像交叉校验） */
            var firstSubFormat = 0

            while (off < size) {
                val n = records.size + 1
                if (off + REC > size) return OpenResult.Fail("第 $n 条记录头越界 (offset=$off)")

                val rh = source.readAt(off, REC)
                val delay = beInt(rh, 0).toLong() and 0xFFFFFFFFL
                val kind = rh[4].toInt() and 0xFF
                // data_len 是 u32: 整帧 115200B 装不进 u16 (会被截成 49664, 记录步进错位)
                val dataLen = beInt(rh, 6).toLong() and 0xFFFFFFFFL

                // 记录时长下限**全天候只有一个**: 20FPS 口径 ⇒ 50ms（与校验器同判据同措辞;
                // 旧下限（42）文件按通用非法文件处理, 不做兼容）
                if (kind == BLEConstants.CU_KIND_COMPRESSED) {
                    if (delay < BLEConstants.CU_COMPRESSED_MIN_DELAY_MS) {
                        return OpenResult.Fail(
                            "第 $n 条 kind=4 记录 delay=${delay}ms < " +
                                    "${BLEConstants.CU_COMPRESSED_MIN_DELAY_MS}ms"
                        )
                    }
                } else if (delay < BLEConstants.CU_MIN_DELAY_MS) {
                    return OpenResult.Fail("第 $n 条记录 delay=${delay}ms < ${BLEConstants.CU_MIN_DELAY_MS}ms")
                }
                if (records.isEmpty() && kind != BLEConstants.CU_KIND_FULL &&
                    kind != BLEConstants.CU_KIND_YCBCR &&
                    kind != BLEConstants.CU_KIND_COMPRESSED
                ) {
                    return OpenResult.Fail("第一条记录必须是 FULL / kind=3 / kind=4 (kind=$kind)")
                }
                // 一个文件只允许一种帧格式（与校验器同一判据）: kind=4 不得与 1/2/3 混用
                if (kind == BLEConstants.CU_KIND_COMPRESSED && (full > 0 || delta > 0 || ycbcr > 0)) {
                    return OpenResult.Fail(
                        "第 $n 条 kind=4 记录与前面的 1/2/3 记录混用 (一个文件只能一种帧格式)"
                    )
                }
                if (kind != BLEConstants.CU_KIND_COMPRESSED && compressed > 0) {
                    return OpenResult.Fail(
                        "第 $n 条 kind=$kind 记录与前面的 kind=4 记录混用 (一个文件只能一种帧格式)"
                    )
                }
                if (off + REC + dataLen > size) {
                    return OpenResult.Fail(
                        "第 $n 条记录体越界 (offset=$off, data_len=$dataLen, 文件 $size B)"
                    )
                }

                var recordIsIFrame = false
                when (kind) {
                    BLEConstants.CU_KIND_FULL -> {
                        if (dataLen != BLEConstants.CU_FRAME_BYTES.toLong()) {
                            return OpenResult.Fail(
                                "第 $n 条 FULL 记录长度 $dataLen != ${BLEConstants.CU_FRAME_BYTES}"
                            )
                        }
                        full++
                    }

                    BLEConstants.CU_KIND_DELTA -> {
                        if (dataLen < MASK.toLong() || (dataLen - MASK) % ROW != 0L) {
                            return OpenResult.Fail("第 $n 条 DELTA 长度 $dataLen 非法")
                        }
                        val rowsInPayload = ((dataLen - MASK) / ROW).toInt()
                        if (rowsInPayload <= 0) {
                            return OpenResult.Fail("第 $n 条 DELTA 不含变化行")
                        }
                        // 掩码置位数必须与随后的行数一致, 否则固件/解码都会错位
                        val rowsInMask = CuEncoder.countChangedRows(source.readAt(off + REC, MASK))
                        if (rowsInMask != rowsInPayload) {
                            return OpenResult.Fail(
                                "第 $n 条 DELTA 掩码有 $rowsInMask 行, 数据含 $rowsInPayload 行"
                            )
                        }
                        delta++
                        interRecords++                          // 行增量依赖前一帧
                    }

                    BLEConstants.CU_KIND_YCBCR -> {
                        if (dataLen != BLEConstants.CU_YCBCR420_PAYLOAD.toLong()) {
                            return OpenResult.Fail(
                                "第 $n 条 4:2:0 记录长度 $dataLen != ${BLEConstants.CU_YCBCR420_PAYLOAD}"
                            )
                        }
                        // 子格式必须认识: 宁可整份拒收, 也不要按 4:2:0 硬解出花屏
                        // (kind=3 只有 sub_format=1)
                        val sub = source.readAt(off + REC, 1)[0].toInt() and 0xFF
                        if (sub != BLEConstants.CU_YCBCR_SUB_420) {
                            return OpenResult.Fail("第 $n 条 4:2:0 记录的 sub_format=$sub 本版本不支持")
                        }
                        if (records.isEmpty()) firstSubFormat = sub
                        ycbcr++
                    }

                    BLEConstants.CU_KIND_COMPRESSED -> {
                        // V3 块压缩: 打开阶段只读**帧头 2B**（sub_format + flags8）——
                        // 深结构校验在 CuFileValidator（发送前）与 CuBlockDecoder.parse（渲染时）,
                        // 这里只取"能不能解、是不是 I 帧（可作随机访问锚点）"。
                        if (dataLen < BLEConstants.CU_COMPRESSED_MIN_PAYLOAD.toLong()) {
                            return OpenResult.Fail(
                                "第 $n 条 kind=4 记录长度 $dataLen < 帧头+块掩码 " +
                                        "(${BLEConstants.CU_COMPRESSED_MIN_PAYLOAD})"
                            )
                        }
                        val head = source.readAt(off + REC, 2)
                        val sub = head[0].toInt() and 0xFF
                        if (sub != CU_SUB_FORMAT_BLOCK) {
                            return OpenResult.Fail(
                                "第 $n 条 kind=4 记录的 sub_format=$sub 本版本不支持 " +
                                        "(只认 $CU_SUB_FORMAT_BLOCK)"
                            )
                        }
                        recordIsIFrame = (head[1].toInt() and 0x01) != 0
                        if (records.isEmpty() && !recordIsIFrame) {
                            return OpenResult.Fail(
                                "kind=4 文件的第一条记录必须是 I 帧 (flags8=0x%02X 缺 IS_I)"
                                    .format(head[1].toInt() and 0xFF)
                            )
                        }
                        if (records.isEmpty()) firstSubFormat = sub
                        if (!recordIsIFrame) interRecords++     // P 帧依赖前一帧
                        compressed++
                    }

                    // 其余 kind（含历史版本用过的压缩格式）一律按"非法记录"整份拒收：
                    // 本版没有对应的解码通路, 硬猜只会产出花屏
                    else -> return OpenResult.Fail("第 $n 条记录 kind=$kind 非法")
                }

                records.add(Record(records.size, off, delay, kind, dataLen, recordIsIFrame))
                duration += delay
                off += REC + dataLen
            }

            if (off != size) {
                return OpenResult.Fail("记录累加长度 $off != 文件大小 $size (文件被截断或多余字节)")
            }
            if (records.size != declared) {
                return OpenResult.Fail("实际 ${records.size} 条记录 != 头部声明 $declared 条")
            }

            // ── 文件头画像 (规范 §8.4): 与发送闸门**同一份判据**, 不符即**禁止播放** ──
            // 上一代实现只把这里当**非致命提示**（"以记录为准"继续播）, 于是"预览能放、
            // 发送却被校验器拒收"——同一份文件两套结论。现在两侧共用 CuHeaderProfileCheck:
            // 要么都放行, 要么都拒收, 且用户看到的都是"校验失败, 请重新生成文件"。
            val profileReason = CuHeaderProfileCheck.mismatchReason(
                flags = flags,
                firstKind = records.first().kind,
                firstSub = firstSubFormat,
                interRecords = interRecords
            )
            if (profileReason != null) {
                // 技术原因只进日志与 Fail.detail: 用户需要的是"重新生成", 不是位域偏移
                logW("禁止播放: $profileReason (flags=0x%04X)".format(flags))
                return OpenResult.Fail(MSG_VERIFY_FAILED, profileReason, reasonIsFinal = true)
            }

            // 以下只影响展示, 不影响能否播放
            val warnings = ArrayList<String>(1)
            if (headerDuration != duration) {
                warnings.add("头部时长 ${headerDuration}ms 与逐帧累加 ${duration}ms 不一致")
            }

            val startMs = LongArray(records.size + 1)
            for (i in records.indices) startMs[i + 1] = startMs[i] + records[i].delayMs

            // 最坏块行操作数（行预算红线的文件侧口径）: 只在**第一次有人读** Info.maxRowOps 时才跑,
            // 因此播放/缩略图这类不显示它的路径一分钱不花（见 Info.maxRowOps 的口径说明）。
            val kind4 = records.filter { it.kind == BLEConstants.CU_KIND_COMPRESSED }
            val rowOpsScan: () -> Long = scan@{
                if (kind4.isEmpty()) return@scan 0L
                var worst = 0L
                for (rec in kind4) {
                    val payload = source.readAt(rec.offset + REC, rec.dataLen.toInt())
                    val frame = CuBlockDecoder.parse(payload) ?: continue
                    val ops = CuBlockDecoder.worstRowOps(frame)
                    if (ops > worst) worst = ops
                }
                worst
            }

            val decoder = CuDecoder(
                source,
                Info(
                    width = width,
                    height = height,
                    fileSize = size,
                    records = records,
                    startMs = startMs,
                    fullRecords = full,
                    deltaRecords = delta,
                    ycbcrRecords = ycbcr,
                    compressedRecords = compressed,
                    profileFlags = flags,
                    warnings = warnings,
                    rowOpsScan = rowOpsScan
                )
            )


            return OpenResult.Ok(decoder)
        }

        /**
         * YCbCr 4:2:0 (kind=3 payload) → **大端 RGB565 整帧** 写进 [dst]。
         *
         * ⚠ 必须与固件 `animation.c` 的 `YCbCr_ToRgb565` **逐位一致** (同样的定点系数、
         *   同样的截断方式、同样的钳位顺序), 否则"手机预览所见"与"设备所播"会有色差 ——
         *   而这一页的全部价值就在于所见即所播。
         *
         * 定点: BT.601 full range, 系数 ×65536 后算术右移 16
         *       (Kotlin 的 `shr` 与 C 的 `>>` 对负数同为算术移位, 故两边结果相同)。
         * 色度按 4:2:0 规则: 两行亮度共用一行色度, 横向最近邻 2 倍重复。
         */
        internal fun ycbcr420ToRgb565(payload: ByteArray, dst: ByteArray) {
            require(payload.size >= BLEConstants.CU_YCBCR420_PAYLOAD) {
                "4:2:0 payload 过短: ${payload.size}"
            }
            val yOff = 1
            val cbOff = yOff + BLEConstants.CU_Y_BYTES
            val crOff = cbOff + BLEConstants.CU_CHROMA_BYTES
            planesToRgb565(payload, yOff, payload, cbOff, payload, crOff, dst)
        }

        /**
         * 三平面（可以各自位于不同数组, 也可以同在一个 payload 里）→ **大端 RGB565 整帧**。
         *
         * kind=3 走"一个 payload 三个偏移", kind=4 走"三个独立平面（偏移 0）":
         * **同一条转换路径**保证两种压缩格式在预览里的色彩处理完全一致。
         */
        internal fun planesToRgb565(
            y: ByteArray, yOff: Int,
            cb: ByteArray, cbOff: Int,
            cr: ByteArray, crOff: Int,
            dst: ByteArray
        ) {
            require(dst.size >= BLEConstants.CU_FRAME_BYTES) { "帧缓冲过短: ${dst.size}" }
            var o = 0

            for (row in 0 until BLEConstants.CU_FRAME_HEIGHT) {
                val yRow = yOff + row * BLEConstants.CU_FRAME_WIDTH
                val cRow = (row / 2) * BLEConstants.CU_CHROMA_WIDTH
                for (x in 0 until BLEConstants.CU_FRAME_WIDTH) {
                    val yv = y[yRow + x].toInt() and 0xFF
                    val d = (cb[cbOff + cRow + (x / 2)].toInt() and 0xFF) - 128
                    val e = (cr[crOff + cRow + (x / 2)].toInt() and 0xFF) - 128

                    val r = (yv + ((91881 * e) shr 16)).coerceIn(0, 255)
                    val g = (yv - ((22554 * d + 46802 * e) shr 16)).coerceIn(0, 255)
                    val b = (yv + ((116130 * d) shr 16)).coerceIn(0, 255)

                    val c = ((r shr 3) shl 11) or ((g shr 2) shl 5) or (b shr 3)
                    dst[o++] = ((c shr 8) and 0xFF).toByte()
                    dst[o++] = (c and 0xFF).toByte()
                }
            }
        }

        /**
         * RGB565 大端字节 → ARGB8888。
         * 位宽用"位复制"扩张 (5→8 位: `x shl 3 or x shr 2`), 保证 0xFFFF 恰好是纯白。
         */
        fun rgb565ToArgb(src: ByteArray, dst: IntArray) {
            val pixels = BLEConstants.CU_FRAME_WIDTH * BLEConstants.CU_FRAME_HEIGHT
            require(src.size >= pixels * 2) { "565 缓冲过短: ${src.size}" }
            require(dst.size >= pixels) { "ARGB 缓冲过短: ${dst.size}" }
            var s = 0
            for (i in 0 until pixels) {
                val v = ((src[s].toInt() and 0xFF) shl 8) or (src[s + 1].toInt() and 0xFF)
                s += 2
                val r = (v shr 11) and 0x1F
                val g = (v shr 5) and 0x3F
                val b = v and 0x1F
                dst[i] = (0xFF shl 24) or
                        (((r shl 3) or (r shr 2)) shl 16) or
                        (((g shl 2) or (g shr 4)) shl 8) or
                        ((b shl 3) or (b shr 2))
            }
        }

        /** 大端读 4B (无符号语义由调用方处理) */
        private fun beInt(b: ByteArray, off: Int): Int =
            ((b[off].toInt() and 0xFF) shl 24) or ((b[off + 1].toInt() and 0xFF) shl 16) or
                    ((b[off + 2].toInt() and 0xFF) shl 8) or (b[off + 3].toInt() and 0xFF)

        /** 大端读 2B */
        private fun beShort(b: ByteArray, off: Int): Int =
            ((b[off].toInt() and 0xFF) shl 8) or (b[off + 1].toInt() and 0xFF)
    }
}
