package com.asurtr.cuso4__v1.util

import com.asurtr.cuso4__v1.ble.BLEConstants
import java.io.RandomAccessFile

/**
 * `.cu` 结构自洽校验器 —— **纯 Kotlin, 无 Android 依赖**。
 *
 * 用途在"发送前":
 *   1. 头部记录数 ↔ 实际记录条数 ↔ 文件大小 三者必须完全对得上, 避免把被截断/被改坏的
 *      .cu 传给设备 (固件会回 NACK, 白等一次传输);
 *   2. 逐条检查 delay ≥ 50ms（**全天候统一下限: 解码操作数按 20FPS 计 ⇒ 50ms, GIF 与图片同口径,
 *      kind=1/2/3/4 同口径**; 参数集 2026-10-21, 旧下限（42）文件一律按非法文件处理, 不做兼容）、
 *      kind 合法、data_len 与行掩码自洽
 *      (DELTA 的变化行数 ×480B)、kind=4 的帧头字段/块掩码/块记录长度自洽;
 *   3. 文件头 `flags`（`[10..11]`, 编码画像见 [CuCodecProfile]）**是强制字段, 且必须与记录自洽**:
 *      缺失（`flags == 0`）/ 含未定义位 / 画像与第 1 条记录的自描述不符 /
 *      `INTER` 位与"记录里到底有没有依赖前帧的记录"矛盾 ⇒ 拒收（规范 §8.4）。
 *      判据实体与预览解码器**共用同一份实现**（[CuHeaderProfileCheck]）⇒ 两侧要么都放行、
 *      要么都拒收, 不会出现"预览能放、发送被拒"。解码器侧的用户可见文案统一为
 *      "校验失败, 请重新生成文件"（具体判据只进日志）。
 *
 * 用 RandomAccessFile **顺序跳跃读取**, 不把整个文件读进内存 (32M 档文件可达 28MB)。
 * 「读取器」把"文件"与"内存字节"两种来源统一成同一个 `read(offset, len)` 语义,
 * 因此结构校验逻辑只有一份。
 */
object CuFileValidator {

    /** 校验结论 */
    data class Result(
        val valid: Boolean,
        val reason: String? = null,
        val recordCount: Int = 0,
        val declaredRecords: Int = 0,
        val fileSize: Long = 0,
        /** 记录从头走到尾累加出的应有长度 (valid 时必须 == fileSize) */
        val walkedBytes: Long = 0,
        val totalDurationMs: Long = 0,
        val fullRecords: Int = 0,
        val deltaRecords: Int = 0,
        /** kind=3 (YCbCr 4:2:0) 记录条数 */
        val ycbcrRecords: Int = 0,
        /** kind=4 (V3 块压缩) 记录条数; >0 表示该文件依赖 V3 解码器 (V4.9.0) */
        val compressedRecords: Int = 0,
        /**
         * 观测到的**最短**记录时长（ms）—— 格式下限（50ms）校验的证据，
         * 单测据此断言"校验器真的看到 50ms 而不是 0"。
         */
        val minDelayMs: Long = 0
    )

    private const val HDR = BLEConstants.CU_HEADER_SIZE
    private const val REC = BLEConstants.CU_RECORD_HEADER_SIZE
    private const val ROW = BLEConstants.CU_ROW_BYTES
    private const val MASK = BLEConstants.CU_ROW_MASK_BYTES
    private const val FRAME = BLEConstants.CU_FRAME_BYTES

    // ── kind=4 (V3 块压缩) 的位流常量: 唯一定义处在 BLEConstants, 这里只取短名 ──
    /** 帧头 10B + 块掩码 169B */
    private const val CU_MIN_PAYLOAD = BLEConstants.CU_COMPRESSED_MIN_PAYLOAD
    /** 块掩码起点 = 帧头长度 */
    private const val CU_HEAD = 10
    private const val CU_MASK = BLEConstants.CU_COMPRESSED_MASK_BYTES
    private const val CU_BLOCKS = BLEConstants.CU_COMPRESSED_BLOCKS
    private const val CU_MAX_AC = BLEConstants.CU_COMPRESSED_MAX_AC
    private const val CU_MAX_AC_LEVEL = BLEConstants.CU_COMPRESSED_MAX_AC_LEVEL
    private const val CU_MIN_DELAY = BLEConstants.CU_COMPRESSED_MIN_DELAY_MS
    /** 块掩码末字节的 bit6/bit7 = 块号 1350/1351, 属未使用位 ⇒ 必须 0 */
    private const val CU_MASK_UNUSED = 0xC0
    private const val CU_TIER_COUNT = 4
    /** payload[0] sub_format: 本版只认 1 */
    private const val CU_SUB = 1
    /** payload[1] flags8: bit0 = IS_I, 其余保留 */
    private const val F8_IS_I = 0x01
    private const val F8_RESERVED = 0xFE
    /** 文件头 `[10..11]` 的编码画像 `flags`（u16 大端, 位定义见 [CuCodecProfile]） */
    private const val HDR_FLAGS_OFF = 10
    /** kind=4 记录 payload 里 flags8 的偏移（payload[1], bit0 = IS_I） */
    private const val CU_F8_OFF = 1

    /** 统一读取语义: 从 [off] 起读 [len] 字节 */
    private fun interface Reader {
        fun read(off: Long, len: Int): ByteArray
    }

    /**
     * 校验磁盘上的 .cu。
     *
     * @param file 待校验文件
     * @return 校验结论; 文件不存在或读取失败时 [Result.valid] = false 并带上原因
     */
    fun validate(file: java.io.File): Result {
        if (!file.exists()) return Result(false, "文件不存在", fileSize = 0)
        return try {
            // V4.9.20: 走 64KB 预读窗口 —— 校验是"逐条读记录头"的前向扫描, 直接 seek+read 会产生
            // 上万次系统调用（大文件上几百毫秒）。判据与结论一字未改, 只换读取实现。
            BufferedFileReader(file).use { reader ->
                validateWith(reader.size) { off, len -> reader.readAt(off, len) }
            }
        } catch (e: Exception) {
            Result(false, "读取失败: ${e.message}", fileSize = file.length())
        }
    }

    private fun validateWith(size: Long, readAt: Reader): Result {
        if (size < HDR) return Result(false, "文件过短 ($size B)", fileSize = size)

        val head = readAt.read(0, HDR)
        val magic = beInt(head, 0)
        if (magic != BLEConstants.CU_MAGIC) {
            return Result(
                false,
                "magic 0x%08X 不是当前 .cu 格式 (期望 0x%08X)".format(magic, BLEConstants.CU_MAGIC),
                fileSize = size
            )
        }
        val declared = beShort(head, 4)
        val width = beShort(head, 6)
        val height = beShort(head, 8)
        // 文件头画像 (规范 §8.4): 这里**只读取**, 判据放到记录表解析完成之后 ——
        // 那时才知道第 1 条的 kind/sub_format 与"记录里到底有没有 P 帧"。
        val flags = beShort(head, HDR_FLAGS_OFF)
        if (width != BLEConstants.CU_FRAME_WIDTH || height != BLEConstants.CU_FRAME_HEIGHT) {
            return Result(false, "帧尺寸 $width x $height != 240 x 240", fileSize = size)
        }
        if (declared <= 0) return Result(false, "记录数为 0", fileSize = size)

        var off = HDR.toLong()
        var count = 0
        var duration = 0L
        var full = 0
        var delta = 0
        var ycbcr = 0
        var compressed = 0
        var minDelay = Long.MAX_VALUE
        // ── 文件头画像校验用的记录侧证据 (规范 §8.4) ──
        // 第 1 条的 kind / sub_format: 由 payload 自描述反推"应当"是什么画像
        var firstKind = 0
        var firstSub = 0
        // **依赖前帧的记录**条数 ⇒ INTER 位的一致性判据:
        // kind=2（DELTA 行掩码）本身就是帧间记录, kind=4 的 P 帧（payload[1] bit0 = IS_I 为 0）同理;
        // kind=1/3 全自包含。两者都计入 ⇒ 这条判据对所有 kind 成立, 不再只对块压缩画像成立。
        var interRecords = 0

        while (off < size) {
            if (off + REC > size) {
                return Result(false, "第 ${count + 1} 条记录头越界 (offset=$off)", count, declared, size, off)
            }
            val rh = readAt.read(off, REC)
            val delay = beInt(rh, 0).toLong() and 0xFFFFFFFFL
            val kind = rh[4].toInt() and 0xFF
            val dataLen = beInt(rh, 6).toLong() and 0xFFFFFFFFL      // u32 (10B 记录头)

            // 记录时长下限**全天候只有一个**: 解码操作数按 20FPS 计 ⇒ 50ms（kind=1/2/3/4 同口径,
            // GIF 与图片同口径; 参数集 2026-10-21）。kind=4 用同值的独立常量只是为了错误文案能点名 kind=4。
            // 旧下限（42）文件属旧口径 ⇒ 按**通用非法文件**处理（不新增旧版专用文案/分支）。
            if (kind == BLEConstants.CU_KIND_COMPRESSED) {
                if (delay < CU_MIN_DELAY) {
                    return Result(
                        false,
                        "第 ${count + 1} 条 kind=4 记录 delay=${delay}ms < ${CU_MIN_DELAY}ms",
                        count, declared, size, off
                    )
                }
            } else if (delay < BLEConstants.CU_MIN_DELAY_MS) {
                return Result(
                    false,
                    "第 ${count + 1} 条记录 delay=${delay}ms < ${BLEConstants.CU_MIN_DELAY_MS}ms",
                    count, declared, size, off
                )
            }
            if (count == 0 && kind != BLEConstants.CU_KIND_FULL &&
                kind != BLEConstants.CU_KIND_YCBCR &&
                kind != BLEConstants.CU_KIND_COMPRESSED
            ) {
                return Result(
                    false,
                    "第一条记录必须是 FULL / kind=3 / kind=4 (kind=$kind)",
                    count, declared, size, off
                )
            }
            // 一个文件只允许一种帧格式: kind=4（压缩）不得与 1/2/3 混用。
            // 1/2/3 之间的既有规则不变（FULL+DELTA 仍是正常文件）, 所以只在"跨界"时拒收。
            if (kind == BLEConstants.CU_KIND_COMPRESSED && (full > 0 || delta > 0 || ycbcr > 0)) {
                return Result(
                    false,
                    "第 ${count + 1} 条 kind=4 记录与前面的 1/2/3 记录混用 (一个文件只能一种帧格式)",
                    count, declared, size, off
                )
            }
            if (kind != BLEConstants.CU_KIND_COMPRESSED && compressed > 0) {
                return Result(
                    false,
                    "第 ${count + 1} 条 kind=$kind 记录与前面的 kind=4 记录混用 (一个文件只能一种帧格式)",
                    count, declared, size, off
                )
            }
            // 记录体必须完整落在文件内, 否则后续 readFully 会越界
            if (off + REC + dataLen > size) {
                return Result(
                    false,
                    "第 ${count + 1} 条记录体越界 (offset=$off, data_len=$dataLen, 文件 $size B)",
                    count, declared, size, off
                )
            }

            when (kind) {
                BLEConstants.CU_KIND_FULL -> {
                    if (dataLen != FRAME.toLong()) {
                        return Result(false, "第 ${count + 1} 条 FULL 记录长度 $dataLen != $FRAME", count, declared, size, off)
                    }
                    full++
                }
                BLEConstants.CU_KIND_DELTA -> {
                    if (dataLen < MASK.toLong() || (dataLen - MASK) % ROW != 0L) {
                        return Result(false, "第 ${count + 1} 条 DELTA 长度 $dataLen 非法", count, declared, size, off)
                    }
                    val rowsInPayload = ((dataLen - MASK) / ROW).toInt()
                    if (rowsInPayload <= 0) {
                        return Result(false, "第 ${count + 1} 条 DELTA 不含变化行", count, declared, size, off)
                    }
                    val mask = readAt.read(off + REC, MASK)
                    val rowsInMask = CuEncoder.countChangedRows(mask)
                    if (rowsInMask != rowsInPayload) {
                        return Result(
                            false,
                            "第 ${count + 1} 条 DELTA 掩码有 $rowsInMask 行, 数据含 $rowsInPayload 行",
                            count, declared, size, off
                        )
                    }
                    delta++
                    interRecords++                                  // 行增量依赖前一帧
                }
                BLEConstants.CU_KIND_YCBCR -> {
                    // V4.5.0: YCbCr 4:2:0 全帧 —— 定长 payload, 且子格式必须是 4:2:0
                    if (dataLen != BLEConstants.CU_YCBCR420_PAYLOAD.toLong()) {
                        return Result(
                            false,
                            "第 ${count + 1} 条 4:2:0 记录长度 $dataLen != ${BLEConstants.CU_YCBCR420_PAYLOAD}",
                            count, declared, size, off
                        )
                    }
                    val sub = readAt.read(off + REC, 1)[0].toInt() and 0xFF
                    if (sub != BLEConstants.CU_YCBCR_SUB_420) {
                        return Result(
                            false,
                            "第 ${count + 1} 条 4:2:0 记录的 sub_format=$sub 本版本不支持",
                            count, declared, size, off
                        )
                    }
                    ycbcr++
                }
                BLEConstants.CU_KIND_COMPRESSED -> {
                    // V4.9.0: V3 块压缩（DCT）—— 只做**结构**校验: 帧头字段范围 + 块掩码 +
                    // 逐块记录的长度/电平。位流解码在块编解码层, 本校验器不需要解码器。
                    val reason = checkCompressedPayload(readAt, off + REC, dataLen, count + 1)
                    if (reason != null) return Result(false, reason, count, declared, size, off)
                    compressed++
                    // P 帧 (payload[1] 的 bit0 = IS_I 为 0) 也依赖前一帧 ⇒ 计入 INTER 判据。
                    // 该字节已被 checkCompressedPayload 校验过 (dataLen ≥ 帧头+块掩码), 重读安全。
                    if (isInterFrame(readAt, off + REC)) interRecords++
                }
                // 其余 kind（含历史版本用过的压缩格式）一律按"非法记录"整份拒收
                else -> return Result(false, "第 ${count + 1} 条记录 kind=$kind 非法", count, declared, size, off)
            }

            // 第 1 条记录的 payload 自描述是"文件头画像"的交叉校验依据 (规范 §8.4):
            // 只有 kind=3/4 的 payload[0] 是 sub_format（kind=1/2 的 payload[0] 是像素, 不参与推断）。
            // 放在 when 之后 ⇒ 该记录的 payload 长度/sub_format 已经过既有判据把关, 重读安全。
            if (count == 0) {
                firstKind = kind
                firstSub = if (kind == BLEConstants.CU_KIND_YCBCR || kind == BLEConstants.CU_KIND_COMPRESSED) {
                    readAt.read(off + REC, 1)[0].toInt() and 0xFF
                } else {
                    0
                }
            }

            if (delay < minDelay) minDelay = delay
            duration += delay
            off += REC + dataLen
            count++
        }

        if (off != size) {
            return Result(false, "记录累加长度 $off != 文件大小 $size (文件被截断或多余字节)", count, declared, size, off)
        }
        if (count != declared) {
            return Result(false, "实际 $count 条记录 != 头部声明 $declared 条", count, declared, size, off)
        }
        val profileReason = checkHeaderProfile(flags, firstKind, firstSub, interRecords)
        if (profileReason != null) {
            return Result(false, profileReason, count, declared, size, off)
        }

        return Result(
            valid = true,
            recordCount = count,
            declaredRecords = declared,
            fileSize = size,
            walkedBytes = off,
            totalDurationMs = duration,
            fullRecords = full,
            deltaRecords = delta,
            ycbcrRecords = ycbcr,
            compressedRecords = compressed,
            minDelayMs = if (minDelay == Long.MAX_VALUE) 0 else minDelay
        )
    }

    /**
     * 文件头画像（`[10..11] flags`, 见 [CuCodecProfile]）与记录的一致性判据 —— 规范 §8.4。
     *
     * 判据实体在 [CuHeaderProfileCheck]（**与预览解码器同一份实现**）: 这里只做一行委托,
     * 因此"发送被拒、预览能放"这类分歧不可能再出现。
     *   1. `flags == 0` = 画像缺失（本版为强制字段）⇒ 拒收;
     *   2. 含本版未定义的位 ⇒ 拒收;
     *   3. 画像 codec 必须等于第 1 条记录自描述推出的画像 ⇒ 不符即拒收;
     *   4. `IFRAME` 位必须置起（每个合法文件都至少含一个自包含帧）⇒ 未置位即拒收;
     *   5. `INTER` 位必须与"记录里有没有依赖前帧的记录"一致（kind=2 行增量 / kind=4 P 帧,
     *      对所有 kind 都判）⇒ 矛盾即拒收。
     *
     * @param firstKind 第 1 条记录的 kind（payload 自描述的帧格式）
     * @param firstSub 第 1 条记录的 sub_format（kind=1/2 传 0, 不参与推断）
     * @param interRecords 依赖前帧的记录条数（kind=2 的 DELTA + kind=4 的 P 帧）
     * @return `null` = 通过; 否则是**具体**的中文原因（发送闸门的报错文案仍逐字保留）
     */
    private fun checkHeaderProfile(flags: Int, firstKind: Int, firstSub: Int, interRecords: Int): String? =
        CuHeaderProfileCheck.mismatchReason(flags, firstKind, firstSub, interRecords)

    /** kind=4 记录是否为 P 帧: payload[1] 的 bit0 = IS_I, 为 0 即依赖前一帧 */
    private fun isInterFrame(readAt: Reader, payloadOff: Long): Boolean =
        (readAt.read(payloadOff + CU_F8_OFF, 1)[0].toInt() and F8_IS_I) == 0

    /**
     * kind=4（V3 块压缩）payload 的**结构**校验 —— 只看帧头字段、块掩码与块记录的长度/电平,
     * 不需要解码器（位流布局见 `DESIGN_CU压缩_kind4_v3.md` §4.2/§4.3）。
     *
     * @param payloadOff payload 在文件里的起始偏移
     * @param recordNo 第几条记录（1 起, 用于报错定位）
     * @return `null` = 通过; 否则是**具体**的中文原因（含第几条记录 / 哪一块 / 哪个字段）
     */
    private fun checkCompressedPayload(
        readAt: Reader,
        payloadOff: Long,
        dataLen: Long,
        recordNo: Int
    ): String? {
        if (dataLen < CU_MIN_PAYLOAD.toLong()) {
            return "第 $recordNo 条 kind=4 记录长度 $dataLen < 帧头+块掩码 ($CU_MIN_PAYLOAD)"
        }
        // 一次读满帧头 + 块掩码（179B）, 后面的块记录再按需分段读
        val head = readAt.read(payloadOff, CU_MIN_PAYLOAD)

        val sub = head[0].toInt() and 0xFF
        if (sub != CU_SUB) {
            return "第 $recordNo 条 kind=4 记录的 sub_format=$sub 本版本不支持 (只认 $CU_SUB)"
        }

        val f8 = head[1].toInt() and 0xFF
        val isI = (f8 and F8_IS_I) != 0
        if ((f8 and F8_RESERVED) != 0) {
            return "第 $recordNo 条 kind=4 帧头 flags8=0x%02X 含保留位 (只允许 bit0=IS_I)".format(f8)
        }
        if (recordNo == 1 && !isI) {
            return "kind=4 文件的第一条记录必须是 I 帧 (flags8=0x%02X 缺 IS_I)".format(f8)
        }

        var prevTier = 0
        for (t in 0 until CU_TIER_COUNT) {
            val q = head[2 + t].toInt() and 0xFF
            if (q < 1) {
                return "第 $recordNo 条 kind=4 记录的 tier_q[$t]=$q 越界 (必须 1..255)"
            }
            if (t > 0 && q < prevTier) {
                return "第 $recordNo 条 kind=4 记录的 tier_q 非单调不减 " +
                        "(tier_q[$t]=$q < tier_q[${t - 1}]=$prevTier)"
            }
            prevTier = q
        }

        val qBase = beShort(head, 6)
        if (qBase < 1) {
            return "第 $recordNo 条 kind=4 记录的 qscale_base=$qBase 越界 (必须 1..255)"
        }

        val refDelta = beShort(head, 8)
        val wantRefDelta = if (isI) 0 else 1
        if (refDelta != wantRefDelta) {
            return "第 $recordNo 条 kind=4 记录 ref_delta=$refDelta 与帧型不符 (" +
                    (if (isI) "I 帧必须 0" else "P 帧必须 1") + ")"
        }

        val mask = head.copyOfRange(CU_HEAD, CU_MIN_PAYLOAD)                 // 169B
        val lastMaskByte = mask[CU_MASK - 1].toInt() and 0xFF
        if ((lastMaskByte and CU_MASK_UNUSED) != 0) {
            return "第 $recordNo 条 kind=4 块掩码未使用位 1350/1351 必须 0 " +
                    "(末字节=0x%02X)".format(lastMaskByte)
        }
        val setBlocks = countMaskBits(mask)
        if (isI && setBlocks != CU_BLOCKS) {
            return "第 $recordNo 条 kind=4 I 帧块掩码必须 $CU_BLOCKS 位全置位 (实际 $setBlocks 位)"
        }

        // 块记录: 按块号升序, tag + DC + n_ac×AC, 长度 = 3 + 2·n_ac;
        // 并且**恰好**用完 payload 的剩余字节（多一个残字节 / 少一个字节都是畸形）
        var p = payloadOff + CU_MIN_PAYLOAD
        val end = payloadOff + dataLen
        var blocks = 0
        while (p + 3 <= end) {
            val tag = readAt.read(p, 1)[0].toInt() and 0xFF
            val nAc = tag and CU_MAX_AC
            if (nAc > CU_MAX_AC) {
                // ⚠ 位域上 n_ac 恒 ≤ 63（bit5..0）⇒ 这条是**防御**: 若将来 tag 布局改了,
                // 必须先在这里拦住, 而不是让越界长度悄悄过关
                return "第 $recordNo 条 kind=4 记录块 $blocks 的 n_ac=$nAc 超过 $CU_MAX_AC"
            }
            val need = 3 + 2 * nAc
            if (p + need > end) {
                return "第 $recordNo 条 kind=4 记录的块记录区越界 " +
                        "(块 $blocks: tag=0x%02X n_ac=$nAc ⇒ 需 ${need}B, 只剩 ${end - p}B)".format(tag)
            }
            val rec = readAt.read(p, need)
            // ⚠ **DC 不设上限**: 8bit 像素的 DC 系数经 `CuDct.forward` 末次 `(s + 2^24) shr 25`
            // 的 +1 ULP 偏置后可达 ±8193（常量块 v=0 ⇒ −8193, v=255 ⇒ +8129）
            // ⇒ DC 按 **i16 全域**（−32768..32767）界定; `signed16` 读出来天然就在该区间,
            // 故这里**没有** DC 检查（早期按 ±4095 判会误拒合法帧）。
            // **AC 限 ±4095**（实测 AC 最大约 73）。
            for (i in 0 until nAc) {
                val ac = signed16(rec, 3 + 2 * i)
                if (ac > CU_MAX_AC_LEVEL || ac < -CU_MAX_AC_LEVEL) {
                    return "第 $recordNo 条 kind=4 记录块 $blocks 的第 ${i + 1} 个 AC=$ac 超出 ±$CU_MAX_AC_LEVEL"
                }
            }
            p += need
            blocks++
        }
        if (p != end) {
            return "第 $recordNo 条 kind=4 记录块记录总长不符 " +
                    "(已解析 $blocks 条, 还剩 ${end - p}B 凑不成一条块记录)"
        }
        return null
    }

    /** 数块掩码里置位的块数（169B = 1350 bit, 末字节只用低 6 位） */
    private fun countMaskBits(mask: ByteArray): Int {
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

    /** 大端读 2B 的**有符号**值（i16 系数电平） */
    private fun signed16(b: ByteArray, off: Int): Int =
        (((b[off].toInt() and 0xFF) shl 8) or (b[off + 1].toInt() and 0xFF)).toShort().toInt()

    /** 大端读 4B (无符号语义由调用方处理) */
    private fun beInt(b: ByteArray, off: Int): Int =
        ((b[off].toInt() and 0xFF) shl 24) or ((b[off + 1].toInt() and 0xFF) shl 16) or
                ((b[off + 2].toInt() and 0xFF) shl 8) or (b[off + 3].toInt() and 0xFF)

    /** 大端读 2B */
    private fun beShort(b: ByteArray, off: Int): Int =
        ((b[off].toInt() and 0xFF) shl 8) or (b[off + 1].toInt() and 0xFF)
}
