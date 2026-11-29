package com.asurtr.cuso4__v1.util

import com.asurtr.cuso4__v1.ble.BLEConstants
import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile

/**
 * `.cu` 编码核心 —— **纯 Kotlin, 不依赖任何 Android 类**, 因此可以在普通 JVM 单测里
 * 直接构造字节流验证 (见 CuEncoderTest)。
 *
 * 格式 (与 CH586M 固件逐字节一致):
 * ```
 * 头部 16B 大端:
 *   [0..3] magic 0x43555F03   [4..5] record_count(u16)  [6..7] width  [8..9] height
 *   [10..11] flags — 编码画像 (**强制字段**, 见 CuCodecProfile/[CuHeaderProfileCheck]):
 *            对所有 kind 都写 —— kind=1 ⇒ `0x101`(全自包含) / 含 kind=2 行增量 ⇒ `0x181`
 *            / kind=3 ⇒ `0x102` / kind=4 ⇒ `0x104`(全 I 帧) 或 `0x184`(含 P 帧);
 *            缺失(0) 或与记录不符 ⇒ 该文件被预览与发送两侧同时拒收
 *   [12..15] total_duration_ms(u32; 仅信息)
 * 记录 (顺序, 变长):
 *   [0..3] delay_ms(u32)  [4] kind(1=FULL,2=DELTA,3=YCbCr 4:2:0,4=V3 块压缩)  [5] reserved=0
 *   [6..9] data_len(u32)  [10..] payload
 *   FULL  payload = 240 行 × 480B = 115200B, RGB565 大端, 行优先, 无压缩
 *   DELTA payload = 30B 行掩码(bit n → 第 n 行, LSB=第 0 行) + 变化行按行号升序各 480B
 *   kind=4 payload = 帧头 10B + 块掩码 169B + 块记录(3+2·n_ac), 位流见
 *                    `DESIGN_CU压缩_kind4_v3.md` §4; 本类**只做容器接线**（不解释 payload 内容,
 *                    编解码在 CuBlockCodec, 结构校验在 CuFileValidator）
 *   记录总长 = 10 + data_len ; 下一条地址 = 本条 + 10 + data_len
 *   ⚠ data_len 必须 u32: 整帧 115200B 装不进 u16 (会被截成 49664), 固件记录步进会错位。
 * 约束: 第一条记录必须 **FULL / 自包含的 kind=3(4:2:0 整帧) / 自包含的 kind=4 I 帧**
 *       (三者都能铺满整屏); DELTA 依赖前一帧, 不能打头;
 *       delay_ms ≥ 50 (**全天候格式下限**: 解码操作数按 20FPS 计 ⇒ 50ms, GIF 与图片同口径,
 *       固件仍执行 `max(delay_ms, 50)` 兜底; 超过显示上限的帧由 FramePacer 丢弃,
 *       见 util/FramePacer.kt);
 *       文件总长 ≤ 档位用户区字节数
 * ```
 * 编码策略 (两条入口, 由表示法阶梯选, 见 CuRepresentation):
 *   · [Writer.addFrame] (kind=1/2 一档之内自适应):
 *     与上一帧**逐行比较**, 全同 → 不新增记录, 把该帧时长累加进上一条记录的 delay
 *     (静态图因此只占 1 条记录 ≈115KB, 播放负载≈0);
 *     变化行少于全屏 → DELTA, 固件只读/只写变化行; 否则 FULL。
 *   · [Writer.addFullFrame] (阶梯第 ① 档"565 全帧"): 每帧一条自包含 FULL, **不做行增量**;
 *     "与上一条逐字节相同"时只并时长（内容静止 ⇒ 仍只占 1 条）
 *     ⇒ 体积 = 不同内容的帧数 × 115,210 ≤ 帧数 × 115,210（只能实测）。
 *   · [Writer.addCompressedFrame] (kind=4): 与上一条 payload 逐字节相同 → 只并时长
 *     （静态内容只占一条）; **B2g 起额外有"零掩码 P 帧合并"**——
 *     [isZeroMaskPFrame] 为真的 P 帧不写新记录, 把时长并进上一条
 *     （上一条可以是 I 帧或带变化的 P 帧; 合并后显示状态不变 ⇒ 解码结果不变）。
 *     **I 帧永不合并（保锚点）**; 单条记录的合并时长上限 [MAX_MERGED_RECORD_DELAY_MS]。
 */
object CuEncoder {

    const val HEADER_SIZE = BLEConstants.CU_HEADER_SIZE
    const val RECORD_HEADER_SIZE = BLEConstants.CU_RECORD_HEADER_SIZE
    const val ROW_BYTES = BLEConstants.CU_ROW_BYTES
    const val ROWS = BLEConstants.CU_FRAME_HEIGHT
    const val FRAME_BYTES = BLEConstants.CU_FRAME_BYTES
    const val ROW_MASK_BYTES = BLEConstants.CU_ROW_MASK_BYTES
    const val MIN_DELAY_MS = BLEConstants.CU_MIN_DELAY_MS
    const val KIND_FULL = BLEConstants.CU_KIND_FULL
    const val KIND_DELTA = BLEConstants.CU_KIND_DELTA

    /** kind=4 payload 的 `sub_format`（本版只认 1; 与 CuDecoder 里的同名私有常量同值） */
    private const val KIND4_SUB_FORMAT = 1

    /** kind=4 payload 的帧头长度（sub_format + flags8 + tier_q[4] + qscale_base + ref_delta） */
    private const val KIND4_HEAD = 10

    /** payload[1] flags8 的 bit0 = IS_I（位流定义见 `CuBlockGeometry`） */
    private const val F8_IS_I = 0x01

    /**
     * **零掩码 P 帧合并**的单条记录时长上限（ms）= **60 秒**（参数集 2026-10-21）。
     *
     * 零掩码 P 帧不写新记录、把其 `delay` 并进上一条（见 [Writer.addCompressedFrame]）;
     * 静止素材因此只占"每个 I 帧一条 + 合并段"。上限的用途:
     *  · 记录 `delay_ms` 是 u32 ms（约 49.7 天）—— 合并**不能**让一条记录无限变长;
     *  · 固件播放/进度条按单条记录推进, 一条停太久会让"播到哪"失去分辨率;
     *  · 触到上限只会在后面多写一条 189B 的零掩码记录, 代价可忽略。
     *
     * 只在 `kind=4` 合并时生效; `kind=1/2/3` 的静态合并语义（图片可停 1 小时）**不受影响**。
     */
    const val MAX_MERGED_RECORD_DELAY_MS = 60_000L

    /**
     * **零掩码 P 帧判定** —— 零掩码 P 合并的**唯一判据**（编码/落盘/探针/估算共用这一份，
     * 不允许任何调用点另写一套 `mask.all { it == 0 }`）。
     *
     * 判据（位流契约, 见 `DESIGN_CU压缩_kind4_v3.md` §4.2）:
     *  · `payload[1]` 的 bit0（IS_I）= **0**（必须是 P 帧）;
     *  · 块掩码 `payload[10..178]` 的 **1350 位全 0**（没有任何块被编进这一帧）。
     *
     * 这样的帧对显示状态**零改变** ⇒ 不写记录、只并时长, 解码结果逐字节不变。
     * `payload` 短于 [BLEConstants.CU_COMPRESSED_MIN_PAYLOAD] 时返回 false（长度问题由
     * [Writer.addCompressedFrame] 的 `require` 负责拒绝）。
     */
    fun isZeroMaskPFrame(payload: ByteArray): Boolean {
        if (payload.size < BLEConstants.CU_COMPRESSED_MIN_PAYLOAD) return false
        if ((payload[1].toInt() and F8_IS_I) != 0) return false
        val end = KIND4_HEAD + BLEConstants.CU_COMPRESSED_MASK_BYTES
        for (i in KIND4_HEAD until end) {
            if (payload[i].toInt() != 0) return false
        }
        return true
    }

    /** 追加记录会超出档位预算时抛出 (调用方转成可执行的用户提示) */
    class BudgetExceededException(
        val usedBytes: Long,
        val needBytes: Long,
        val budgetBytes: Long,
        val recordCount: Int
    ) : Exception(
        "超出容量预算: 已用 $usedBytes B, 本记录还需 $needBytes B, 上限 $budgetBytes B (已有 $recordCount 条记录)"
    )

    /** 全 1 掩码 (首帧/无参考帧时视为整屏变化) */
    fun fullMask(): ByteArray = ByteArray(ROW_MASK_BYTES) { 0xFF.toByte() }

    /** 全 0 掩码 */
    fun emptyMask(): ByteArray = ByteArray(ROW_MASK_BYTES)

    /** 第 [row] 行是否被标记为变化 (越界一律返回 false) */
    fun isRowChanged(mask: ByteArray, row: Int): Boolean =
        row in 0 until ROWS && (mask[row / 8].toInt() and (1 shl (row % 8))) != 0

    /** 把第 [row] 行标记为变化 (越界忽略) */
    fun setRowChanged(mask: ByteArray, row: Int) {
        if (row in 0 until ROWS) {
            mask[row / 8] = (mask[row / 8].toInt() or (1 shl (row % 8))).toByte()
        }
    }

    /** 统计掩码里置位的行数 */
    fun countChangedRows(mask: ByteArray): Int {
        var n = 0
        for (b in mask) {
            var v = b.toInt() and 0xFF
            while (v != 0) {
                n += v and 1
                v = v shr 1
            }
        }
        return n
    }

    /**
     * 逐行比较, 返回变化行位掩码。
     *
     * @param prev 上一帧; null 或长度不符 → 返回全 1 (整屏变化)
     * @param cur 当前帧, 长度必须等于 [FRAME_BYTES]
     */
    fun diffRowMask(prev: ByteArray?, cur: ByteArray): ByteArray {
        require(cur.size == FRAME_BYTES) { "帧长度必须是 $FRAME_BYTES, 实际 ${cur.size}" }
        if (prev == null || prev.size != FRAME_BYTES) return fullMask()
        val mask = emptyMask()
        for (row in 0 until ROWS) {
            val off = row * ROW_BYTES
            var i = 0
            while (i < ROW_BYTES) {
                if (prev[off + i] != cur[off + i]) {
                    setRowChanged(mask, row)
                    break
                }
                i++
            }
        }
        return mask
    }

    /**
     * 组装 16B 头部 (便于单测直接校验字节序)。
     *
     * @param recordCount 记录条数 (u16)
     * @param flags 标志位 (u16) —— **强制**的编码画像 (见 [CuCodecProfile]/[CuHeaderProfileCheck]):
     *   由 [Writer.finish] 传 `buildFlags(writtenCodec(), hasInter)`,
     *   对 **kind=1/2/3/4 全部**都写 (kind=1 ⇒ `0x101` / 含 DELTA ⇒ `0x181` / kind=3 ⇒ `0x102`
     *   / kind=4 ⇒ `0x104`/`0x184`); 缺失(0) 或与记录不符的文件会被两侧拒收
     * @param totalDurationMs 总时长 (u32, 仅信息)
     */
    fun buildHeader(recordCount: Int, flags: Int, totalDurationMs: Long): ByteArray {
        val b = ByteArray(HEADER_SIZE)
        putInt(b, 0, BLEConstants.CU_MAGIC)
        b[4] = ((recordCount ushr 8) and 0xFF).toByte()
        b[5] = (recordCount and 0xFF).toByte()
        b[6] = ((BLEConstants.CU_FRAME_WIDTH ushr 8) and 0xFF).toByte()
        b[7] = (BLEConstants.CU_FRAME_WIDTH and 0xFF).toByte()
        b[8] = ((BLEConstants.CU_FRAME_HEIGHT ushr 8) and 0xFF).toByte()
        b[9] = (BLEConstants.CU_FRAME_HEIGHT and 0xFF).toByte()
        b[10] = ((flags ushr 8) and 0xFF).toByte()
        b[11] = (flags and 0xFF).toByte()
        val dur = totalDurationMs.coerceIn(0L, 0xFFFFFFFFL)
        putInt(b, 12, dur.toInt())
        return b
    }

    /** 大端写入 4B */
    private fun putInt(dst: ByteArray, off: Int, v: Int) {
        dst[off] = ((v ushr 24) and 0xFF).toByte()
        dst[off + 1] = ((v ushr 16) and 0xFF).toByte()
        dst[off + 2] = ((v ushr 8) and 0xFF).toByte()
        dst[off + 3] = (v and 0xFF).toByte()
    }

    enum class AddResult { NEW_RECORD, MERGED_INTO_PREVIOUS }

    /**
     * 顺序写入器。**先写 16B 头部占位, [finish] 时回填**, 因此追加过程中可以随时
     * 回写"上一条记录的 delay"(静态帧合并时长就靠它)。
     *
     * @param file 输出文件, 构造时即被清空
     * @param budgetBytes 该档位的用户区字节数, 超过即抛 [BudgetExceededException]
     */
    class Writer(
        private val file: File,
        private val budgetBytes: Long
    ) : Closeable {

        private val raf = RandomAccessFile(file, "rw")
        private var prevFrame: ByteArray? = null
        private var lastDelayOffset: Long = -1L
        private var lastDelayMs: Long = 0L
        private var finished = false

        /** 上一条记录的 kind (0 = 尚无记录); 用于禁止同一文件混用两种帧格式 */
        private var lastKind = 0

        /** kind=3 路径: 上一条 4:2:0 记录的完整 payload (完全相同则合并时长) */
        private var prevYcbcr: ByteArray? = null

        /** 阶梯第 ① 档路径: 上一条 `kind=1` 全帧的快照 (完全相同则合并时长; 不做行增量) */
        private var prevFullFrame: ByteArray? = null

        /** kind=3 的复用缓冲: 避免每帧新建 86KB 数组 */
        private var ycbcrBuf: ByteArray? = null

        /** kind=4 路径: 上一条块压缩记录的完整 payload (完全相同则合并时长) */
        private var prevCompressed: ByteArray? = null

        /**
         * **行增量记录的一次性写缓冲**（[writeDeltaRecord] 用）。
         *
         * 为什么必须缓冲：一条 DELTA 记录由 10B 头 + 68B 掩码 + `changedRows × 480B` 组成。
         * 旧实现逐块调用 `raf.write(...)` —— 一帧变化 200+ 行就是 200+ 次 write syscall。
         * 长视频（1,000+ 帧）在真机上会退化成几十万次小写，表现为"卡在 57% 不动"
         * （`/data` 上的小写每次 ~1ms；实测 565 增量档 74 帧耗时 27s）。
         *
         * 这里把一帧的**头 + 掩码 + 变化行**先拼进同一块缓冲、再一次写出：
         * 文件字节与旧实现**逐字节相同**，只是 syscall 从 O(行数) 降到 O(1)。
         * 尺寸按最坏情况（540 行全变，虽然那种情况走 [writeFullRecord]）预留，复用不分配。
         */
        private var deltaBuffer: ByteArray? = null

        /** 已写入的 kind=4 记录里是否出现过 P 帧 (决定文件头画像的 INTER 位) */
        private var compressedHasInter = false

        /** 已写入的记录条数 (FULL + DELTA + kind=3 + kind=4) */
        var recordCount = 0
            private set

        /** 只读: 已写入的 DELTA 记录条数, 用于判断是否出现行增量 */
        var deltaRecordCount = 0
            private set

        /** 只读: 已写入的 kind=3 (YCbCr 4:2:0) 记录条数 */
        var ycbcrRecordCount = 0
            private set

        /** 只读: 已写入的 kind=4 (V3 块压缩) 记录条数 */
        var compressedRecordCount = 0
            private set

        /** 只读: 因内容与上一帧相同而被并入上一条记录的次数 */
        var mergedCount = 0
            private set

        /** 只读: 累计写入的画面时长 (ms) */
        var totalDurationMs = 0L
            private set

        init {
            raf.setLength(0)
            raf.write(ByteArray(HEADER_SIZE))
        }

        /**
         * 追加一帧。
         *
         * @param frame RGB565 大端整帧, 长度必须等于 [FRAME_BYTES]
         * @param delayMs 该帧显示时长; 会被钳到 ≥50ms（全天候格式下限 = 20FPS 上限）
         * @return 新记录 / 并入上一条
         * @throws BudgetExceededException 超预算 (此时文件保持可用, 由调用方决定中止)
         */
        fun addFrame(frame: ByteArray, delayMs: Long): AddResult {
            require(frame.size == FRAME_BYTES) { "帧长度必须是 $FRAME_BYTES, 实际 ${frame.size}" }
            check(!finished) { "Writer 已 finish" }
            // 一个 .cu 只允许一种帧格式: 动画(GIF)走 565, 图片走 kind=3 的 4:2:0。
            // 混用会让固件的记录校验与增量逻辑失去意义, 所以直接拒绝而不是产出怪文件。
            check(lastKind != BLEConstants.CU_KIND_YCBCR) {
                "同一文件不可混用 565 与 4:2:0 帧 (GIF 走 565, 图片走 4:2:0)"
            }

            val delay = if (delayMs < MIN_DELAY_MS) MIN_DELAY_MS else delayMs

            if (recordCount == 0) {
                writeFullRecord(frame, delay)
                prevFrame = frame.copyOf()
                return AddResult.NEW_RECORD
            }

            val mask = diffRowMask(prevFrame, frame)
            val changed = countChangedRows(mask)

            if (changed == 0) {
                mergeDelayIntoLastRecord(delay)
                return AddResult.MERGED_INTO_PREVIOUS
            }

            if (changed < ROWS) {
                writeDeltaRecord(mask, changed, frame, delay)
            } else {
                writeFullRecord(frame, delay)
            }
            prevFrame = frame.copyOf()
            return AddResult.NEW_RECORD
        }

        /**
         * 追加一帧 **自包含全帧记录**（`kind=1`）—— 表示法阶梯第 ① 档（"565 全帧"）专用。
         *
         * 与 [addFrame] 的差别**只有一处**: 不做**逐行**比较 —— 不写行增量（`kind=2`）。
         * 但"与上一条记录逐字节完全相同"时照旧**只把该帧时长累加进上一条**（不新增记录）,
         * 与 [addYcbcr420Frame] 的静态合并同一条语义。于是：
         *  · 整份文件里**只可能有 `kind=1`**（每条记录自包含 ⇒ 固件解码最省, 零帧间依赖,
         *    文件头画像恒为"无 INTER"）;
         *  · 内容静止的素材**仍然只占 1 条记录**（不会随帧数线性涨 —— 静态画面不该吃掉几 MB）;
         *  · 记录区体积 = `不同内容的帧数 × (10 + 115,200)` ⇒ **≤** [CuRepresentation.Budget.raw565]
         *    （"帧帧都不同"时才相等）⇒ 它有多少只能**实测**（合并数由内容决定）。
         * 这就是"能用最简表示法就用它"这条产品规则在写入侧的落点。
         *
         * ⚠ 本入口只服务"整份文件全是 `kind=1`"的档位: 不要与 [addFrame] 混用
         * （本入口不维护 `addFrame` 的行增量参考帧 —— 混用会让那个参考帧失去意义）。
         *
         * @param frame RGB565 大端整帧, 长度必须等于 [FRAME_BYTES]
         * @param delayMs 该帧显示时长; 会被钳到 ≥50ms（全天候格式下限 = 20FPS 上限）
         * @return [AddResult.NEW_RECORD] = 新增一条全帧记录; [AddResult.MERGED_INTO_PREVIOUS] =
         *   与上一条完全相同, 只把时长并了进去（**帧一帧没丢**, 播放时长照旧是两者之和）
         * @throws BudgetExceededException 超预算 (此时文件保持可用, 由调用方决定中止)
         */
        fun addFullFrame(frame: ByteArray, delayMs: Long): AddResult {
            require(frame.size == FRAME_BYTES) { "帧长度必须是 $FRAME_BYTES, 实际 ${frame.size}" }
            check(!finished) { "Writer 已 finish" }
            check(lastKind == 0 || lastKind == KIND_FULL) {
                "同一文件不可混用 kind=1 与 kind=2/3/4 帧"
            }
            val delay = if (delayMs < MIN_DELAY_MS) MIN_DELAY_MS else delayMs
            val prev = prevFullFrame
            if (prev != null && prev.contentEquals(frame)) {
                mergeDelayIntoLastRecord(delay)
                return AddResult.MERGED_INTO_PREVIOUS
            }
            writeFullRecord(frame, delay)
            // 快照复用同一块缓冲（每帧新建 115KB 数组在满帧素材上是纯粹的浪费）
            if (prev == null) {
                prevFullFrame = frame.copyOf()
            } else {
                System.arraycopy(frame, 0, prev, 0, FRAME_BYTES)
            }
            return AddResult.NEW_RECORD
        }

        /**
         * 追加一帧 YCbCr 4:2:0 (kind=3, V4.5.0 图片路径: 86401B/帧, 比 565 全帧省 25%)。
         *
         * 记录**自包含**, 不参与行增量; 但"与上一条 4:2:0 记录逐字节相同"时仍把时长并进
         * 上一条 —— 静态图片因此只占一条记录, 与 565 路径的行为保持一致。
         *
         * @param y  Y 平面 240×240 (57600B)
         * @param cb Cb 平面 120×120 (14400B)
         * @param cr Cr 平面 120×120 (14400B)
         */
        fun addYcbcr420Frame(y: ByteArray, cb: ByteArray, cr: ByteArray, delayMs: Long): AddResult {
            require(y.size == BLEConstants.CU_Y_BYTES) {
                "Y 平面长度必须是 ${BLEConstants.CU_Y_BYTES}, 实际 ${y.size}"
            }
            require(cb.size == BLEConstants.CU_CHROMA_BYTES) {
                "Cb 平面长度必须是 ${BLEConstants.CU_CHROMA_BYTES}, 实际 ${cb.size}"
            }
            require(cr.size == BLEConstants.CU_CHROMA_BYTES) {
                "Cr 平面长度必须是 ${BLEConstants.CU_CHROMA_BYTES}, 实际 ${cr.size}"
            }
            check(!finished) { "Writer 已 finish" }
            check(lastKind == 0 || lastKind == BLEConstants.CU_KIND_YCBCR) {
                "同一文件不可混用 565 与 4:2:0 帧 (GIF 走 565, 图片走 4:2:0)"
            }

            val delay = if (delayMs < MIN_DELAY_MS) MIN_DELAY_MS else delayMs
            val payloadSize = BLEConstants.CU_YCBCR420_PAYLOAD
            val buf = ycbcrBuf ?: ByteArray(payloadSize).also { ycbcrBuf = it }
            buf[0] = BLEConstants.CU_YCBCR_SUB_420.toByte()
            System.arraycopy(y, 0, buf, 1, BLEConstants.CU_Y_BYTES)
            System.arraycopy(cb, 0, buf, 1 + BLEConstants.CU_Y_BYTES, BLEConstants.CU_CHROMA_BYTES)
            System.arraycopy(
                cr, 0, buf,
                1 + BLEConstants.CU_Y_BYTES + BLEConstants.CU_CHROMA_BYTES,
                BLEConstants.CU_CHROMA_BYTES
            )

            // 与上一条完全相同 → 只延长时长, 不新增记录
            val prev = prevYcbcr
            if (prev != null && prev.size == payloadSize && prev.contentEquals(buf)) {
                mergeDelayIntoLastRecord(delay)
                return AddResult.MERGED_INTO_PREVIOUS
            }

            ensureBudget((RECORD_HEADER_SIZE + payloadSize).toLong())
            lastDelayOffset = writeRecordHeader(delay, BLEConstants.CU_KIND_YCBCR, payloadSize)
            raf.write(buf)
            recordCount++
            lastKind = BLEConstants.CU_KIND_YCBCR
            lastDelayMs = delay
            totalDurationMs += delay
            ycbcrRecordCount++

            val snapshot = prevYcbcr
            if (snapshot == null || snapshot.size != payloadSize) {
                prevYcbcr = buf.copyOf()
            } else {
                System.arraycopy(buf, 0, snapshot, 0, payloadSize)
            }
            return AddResult.NEW_RECORD
        }

        /**
         * 追加一帧 V3 块压缩 payload（`kind=4`, 位流见规范 §4.2/§4.3）。
         *
         * 本层**只做容器接线**: payload 的帧头/块掩码/块记录由块编解码层产出, 这里既不解释
         * 也不改写内容, 只校验"长度下限 + 时长下限 + 不混用 kind"再写 10B 记录头。
         * **唯一的例外**是 [isIFrame] 这一个位: 文件头画像要区分"含 P 帧"（见
         * [CuCodecProfile.buildFlags]）, 而记录头里没有帧型字段 ⇒ 默认按 payload 的
         * `isI` 位（`payload[1]` 的 bit0, 位流定义见 `CuBlockGeometry`）取, 只读 1 字节、
         * 不改写、也不据此决定任何写入行为。
         *
         * ## 合并（**两条, 判据都在编码层之上**）
         *  · **逐字节相同**：与上一条 kind=4 记录 payload 完全相同 ⇒ 只并时长（静态内容只占一条）;
         *  · **零掩码 P 帧**（B2g, [isZeroMaskPFrame]）：P 帧且 1350 位块掩码全 0 ⇒ 显示状态零改变,
         *    不写新记录, 把时长并进上一条（上一条可以是 I 帧 —— I 帧**本身**从不被合并掉,
         *    它只是"承接"后面静止帧的时长, 锚点仍然存在）。
         *  两条都受 [MAX_MERGED_RECORD_DELAY_MS] 约束: 触到上限就新写一条（零掩码 P 帧
         *  只花 189B），保证单条记录的 u32 时长有界。
         *
         * 时长下限是 [BLEConstants.CU_COMPRESSED_MIN_DELAY_MS]（**50ms**,
         * 与全局 [BLEConstants.CU_MIN_DELAY_MS] 同值 —— 全天候只有一个下限）。
         *
         * @param payload 完整 payload（帧头 10B + 块掩码 169B + 块记录）, 长度 ≥ 179
         * @param delayMs 该帧显示时长, 必须 ≥ 50ms
         * @param isIFrame 该帧是否自包含 I 帧（只影响文件头画像位与"能否按零掩码合并"）
         * @return 新记录 / 并入上一条
         * @throws IllegalArgumentException payload 过短或时长过小
         * @throws BudgetExceededException 超预算 (文件保持可用, 由调用方决定中止)
         */
        fun addCompressedFrame(
            payload: ByteArray,
            delayMs: Long,
            isIFrame: Boolean = (payload[1].toInt() and F8_IS_I) != 0
        ): AddResult {
            require(payload.size >= BLEConstants.CU_COMPRESSED_MIN_PAYLOAD) {
                "kind=4 payload 至少 ${BLEConstants.CU_COMPRESSED_MIN_PAYLOAD}B " +
                        "(帧头 10B + 块掩码 169B), 实际 ${payload.size}B"
            }
            require(delayMs >= BLEConstants.CU_COMPRESSED_MIN_DELAY_MS) {
                "kind=4 记录时长必须 ≥ ${BLEConstants.CU_COMPRESSED_MIN_DELAY_MS}ms, 实际 ${delayMs}ms"
            }
            check(!finished) { "Writer 已 finish" }
            check(lastKind == 0 || lastKind == BLEConstants.CU_KIND_COMPRESSED) {
                "同一文件不可混用 kind=4 与 1/2/3 帧"
            }

            // ── 合并（B2g）: 逐字节相同 或 零掩码 P 帧, 且不越过单条时长上限 ──
            if (recordCount > 0 && lastKind == BLEConstants.CU_KIND_COMPRESSED) {
                val prev = prevCompressed
                val identical = prev != null && prev.size == payload.size && prev.contentEquals(payload)
                val mergeable = identical || (!isIFrame && isZeroMaskPFrame(payload))
                if (mergeable && lastDelayMs + delayMs <= MAX_MERGED_RECORD_DELAY_MS) {
                    mergeDelayIntoLastRecord(delayMs)
                    return AddResult.MERGED_INTO_PREVIOUS
                }
            }

            ensureBudget((RECORD_HEADER_SIZE + payload.size).toLong())
            lastDelayOffset = writeRecordHeader(delayMs, BLEConstants.CU_KIND_COMPRESSED, payload.size)
            raf.write(payload)
            recordCount++
            compressedRecordCount++
            if (!isIFrame) compressedHasInter = true
            lastKind = BLEConstants.CU_KIND_COMPRESSED
            lastDelayMs = delayMs
            totalDurationMs += delayMs
            prevYcbcr = null

            val snapshot = prevCompressed
            if (snapshot == null || snapshot.size != payload.size) {
                prevCompressed = payload.copyOf()
            } else {
                System.arraycopy(payload, 0, snapshot, 0, payload.size)
            }
            return AddResult.NEW_RECORD
        }

        /** [addCompressedFrame] 的 Int 重载: 本类时长统一是 Long, 这里只省调用方一次 `.toLong()` */
        fun addCompressedFrame(payload: ByteArray, delayMs: Int): AddResult =
            addCompressedFrame(payload, delayMs.toLong(), (payload[1].toInt() and 0x01) != 0)

        private fun ensureBudget(needBytes: Long) {
            val used = raf.length()
            if (used + needBytes > budgetBytes) {
                throw BudgetExceededException(used, needBytes, budgetBytes, recordCount)
            }
        }

        /** 写 10B 记录头, 返回该头在文件中的偏移 (供后续回写 delay) */
        private fun writeRecordHeader(delayMs: Long, kind: Int, dataLen: Int): Long {
            val off = raf.length()
            val h = ByteArray(RECORD_HEADER_SIZE)          // 10B
            putInt(h, 0, delayMs.coerceIn(0L, 0xFFFFFFFFL).toInt())
            h[4] = kind.toByte()
            h[5] = 0
            putInt(h, 6, dataLen)                          // u32 大端: 115200 装得下
            raf.write(h)
            return off
        }

        private fun writeFullRecord(frame: ByteArray, delay: Long) {
            ensureBudget((RECORD_HEADER_SIZE + FRAME_BYTES).toLong())
            lastDelayOffset = writeRecordHeader(delay, KIND_FULL, FRAME_BYTES)
            raf.write(frame)
            recordCount++
            lastKind = KIND_FULL
            prevYcbcr = null
            lastDelayMs = delay
            totalDurationMs += delay
        }

        private fun writeDeltaRecord(mask: ByteArray, changedRows: Int, frame: ByteArray, delay: Long) {
            val dataLen = ROW_MASK_BYTES + changedRows * ROW_BYTES
            ensureBudget((RECORD_HEADER_SIZE + dataLen).toLong())
            val off = raf.length()
            // 头 + 掩码 + 变化行拼成一块，**一次 write**（见 [deltaBuffer] 的说明）。
            // 布局必须与 writeRecordHeader + 逐行 write 完全一致（固件按字节解析）。
            val buf = deltaBuffer ?: ByteArray(
                RECORD_HEADER_SIZE + ROW_MASK_BYTES + ROWS * ROW_BYTES
            ).also { deltaBuffer = it }
            putInt(buf, 0, delay.coerceIn(0L, 0xFFFFFFFFL).toInt())
            buf[4] = KIND_DELTA.toByte()
            buf[5] = 0
            putInt(buf, 6, dataLen)
            var at = RECORD_HEADER_SIZE
            System.arraycopy(mask, 0, buf, at, ROW_MASK_BYTES)
            at += ROW_MASK_BYTES
            for (row in 0 until ROWS) {
                if (isRowChanged(mask, row)) {
                    System.arraycopy(frame, row * ROW_BYTES, buf, at, ROW_BYTES)
                    at += ROW_BYTES
                }
            }
            check(at == RECORD_HEADER_SIZE + dataLen) {
                "DELTA 记录长度不一致: 实际 $at, 预期 ${RECORD_HEADER_SIZE + dataLen}"
            }
            raf.write(buf, 0, at)
            lastDelayOffset = off
            recordCount++
            deltaRecordCount++
            lastKind = KIND_DELTA
            prevYcbcr = null
            lastDelayMs = delay
            totalDurationMs += delay
        }

        /** 把 [delay] 累加进上一条记录的 delay 字段 (u32 封顶) */
        private fun mergeDelayIntoLastRecord(delay: Long) {
            check(lastDelayOffset >= 0) { "没有可合并的上一条记录" }
            val merged = (lastDelayMs + delay).coerceAtMost(0xFFFFFFFFL)
            val h = ByteArray(4)
            putInt(h, 0, merged.toInt())
            val cur = raf.getFilePointer()
            raf.seek(lastDelayOffset)
            raf.write(h)
            raf.seek(cur)
            lastDelayMs = merged
            totalDurationMs += delay
            mergedCount++
        }

        /**
         * 已写记录的编码画像 —— **复用 [CuCodecProfile.expectedCodecFor]（与校验侧同一张表）**。
         *
         * 这里**不另写** `kind → codec` 的 if/else: 写入侧与读侧各有一套映射,
         * 迟早会漂移成"自己生成的文件被自己拒收"。
         *
         * 一个文件只允许一种帧格式（[addFrame]/[addYcbcr420Frame]/[addCompressedFrame] 已强制）,
         * 所以 [lastKind] 就能代表整份文件的格式; 空文件推不出画像 ⇒ [CuCodecProfile.CODEC_UNSPECIFIED]
         * （该文件本来就会被"记录数为 0"拒收）。
         */
        private fun writtenCodec(): Int = CuCodecProfile.expectedCodecFor(
            lastKind,
            // kind=3 / kind=4 的 payload[0] 都是 sub_format（本版都只认 1）; kind=1/2 不参与推断 ⇒ 0
            when (lastKind) {
                BLEConstants.CU_KIND_YCBCR -> BLEConstants.CU_YCBCR_SUB_420
                BLEConstants.CU_KIND_COMPRESSED -> KIND4_SUB_FORMAT
                else -> 0
            }
        ) ?: CuCodecProfile.CODEC_UNSPECIFIED

        /**
         * 回填 16B 头部并落盘。
         * @return 文件总长度 (字节)
         */
        fun finish(): Long {
            if (finished) return raf.length()
            finished = true
            // flags 是**强制**编码画像（见 CuCodecProfile）:
            //   · 画像值由 writtenCodec() 从已写记录推出（与校验侧同一张映射表）;
            //   · IFRAME 恒置（每个合法文件都至少含一个自包含帧）;
            //   · INTER = 含依赖前帧的记录 —— kind=2 行增量或 kind=4 的 P 帧。
            val hasInter = deltaRecordCount > 0 || compressedHasInter
            val flags = CuCodecProfile.buildFlags(writtenCodec(), hasInter = hasInter)
            val header = buildHeader(recordCount, flags, totalDurationMs)
            val len = raf.length()
            raf.seek(0)
            raf.write(header)
            raf.seek(len)
            raf.fd.sync()
            return len
        }

        override fun close() {
            try {
                raf.close()
            } catch (_: Exception) {
                // 关闭失败无需处理: 文件内容已由 finish() 落盘
            }
        }
    }
}
