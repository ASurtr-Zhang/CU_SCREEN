package com.asurtr.cuso4__v1.util

/**
 * `.cu` 文件头 `flags`（u16, 偏移 `[10..11]`）的**编码画像**位域。
 *
 * ## 定位：**强制字段**（不是可选装饰）
 * payload 自描述（`kind` + `sub_format`）依旧是解码判据（解码器不得靠 `flags` 决定怎么解码），
 * 但 `flags` 必须写、且必须与记录自洽：
 *   · 生成端对 **所有 kind** 都写画像（见 [buildFlags]）；
 *   · 读侧（[CuHeaderProfileCheck]）做一致性校验 —— **缺失**（`flags == 0`）、
 *     含未定义位、画像与第 1 条记录不符、帧型位与记录矛盾，
 *     四者任一 ⇒ 解码器**禁止播放**、校验器**禁止发送**，
 *     用户可见文案统一为"校验失败, 请重新生成文件"（技术原因只进日志）。
 *
 * ## 位定义
 * `[2:0]` = 编码画像 | `[7]` = INTER（文件含依赖前帧的记录）| `[8]` = IFRAME（恒置）；
 * 其余位出现即"画像不合规"（见 [KNOWN_MASK]）。
 */
object CuCodecProfile {

    // ── [2:0] CODEC ──
    const val CODEC_UNSPECIFIED = 0
    const val CODEC_PLAIN_565 = 1        // kind=1/2
    const val CODEC_YCBCR420 = 2         // kind=3（sub_format=1）

    /**
     * `kind = 4`（V3 块压缩, DCT）的画像值。
     *
     * ⚠ **与 kind 号同为 4, 但语义完全不同**:
     *   · `kind` 是**记录头**里的帧类型（`[4]` 字节, 字节自描述 ⇒ 解码判据）;
     *   · 本常量是**文件头** `flags` 低 3 位的画像取值（仅供显示/交叉校验）。
     * 两者恰好取同一个数, 是巧合: 改一处**不得**顺手改另一处。
     */
    const val CODEC_BLOCK_V3 = 4

    private const val CODEC_MASK = 0x07
    private const val BIT_INTER = 0x080         // [7] 含依赖前帧的记录（kind=2 行增量 / kind=4 P 帧）
    private const val BIT_IFRAME = 0x100        // [8] 含至少一个自包含帧（写入侧恒置）

    /** 本版定义的全部位（画像低 3 位 + INTER + IFRAME）；其余位被置起即"画像不合规" ⇒ 拒收 */
    const val KNOWN_MASK = CODEC_MASK or BIT_INTER or BIT_IFRAME

    /**
     * 按位定义拼出 `flags`（**不要硬编码十六进制**：位表改动时这里跟着改）。
     *
     * **画像对所有 kind 都写**（本版起 `flags` 是强制字段, 缺失即拒收）:
     *   · 低 3 位 = [codec]（画像值由 payload 自描述推出, 见 [expectedCodecFor]）;
     *   · [BIT_IFRAME] **恒置** —— 每个合法文件都至少含一个自包含帧
     *     （kind=1/3 全自包含; kind=2 的文件打头必是 FULL; kind=4 文件首条必为 I 帧）;
     *   · [BIT_INTER] = [hasInter] —— 文件里是否存在**依赖前帧的记录**:
     *     kind=2（DELTA 行增量）是帧间记录 ⇒ 置位; kind=4 含 P 帧 ⇒ 置位;
     *     只有 kind=1 / kind=3（全自包含）⇒ 不置。
     *
     * @param codec [CODEC_PLAIN_565] / [CODEC_YCBCR420] / [CODEC_BLOCK_V3]
     *   （[CODEC_UNSPECIFIED] 只该出现在"尚无记录"的空文件上: 低 3 位为 0,
     *   而该文件本来就会被"记录数为 0"拒收）
     * @param hasInter 文件含依赖前帧的记录（kind=2 的 DELTA 或 kind=4 的 P 帧）
     */
    fun buildFlags(codec: Int, hasInter: Boolean): Int {
        var f = codec and CODEC_MASK
        if (hasInter) f = f or BIT_INTER
        f = f or BIT_IFRAME
        return f
    }

    fun codecOf(flags: Int): Int = flags and CODEC_MASK

    /** 文件声明"含依赖前帧的记录"（kind=2 行增量 / kind=4 P 帧; 所有 kind 都参与判定） */
    fun hasInter(flags: Int): Boolean = (flags and BIT_INTER) != 0

    /** 文件声明"含至少一个自包含帧"（写入侧恒置; 未置位即"画像与记录不符", 见 [CuHeaderProfileCheck]） */
    fun hasIFrame(flags: Int): Boolean = (flags and BIT_IFRAME) != 0

    /** 本版未定义的位是否被置起（画像不合规 ⇒ 两侧都拒收, 见 [CuHeaderProfileCheck]） */
    fun hasUnknownBits(flags: Int): Boolean = (flags and KNOWN_MASK.inv()) != 0

    /** 人类可读画像（中英各自在 UI 层组装；这里给稳定的短标识，供日志/校验用） */
    fun codecName(codec: Int): String = when (codec) {
        CODEC_PLAIN_565 -> "565/DELTA"
        CODEC_YCBCR420 -> "YCbCr 4:2:0"
        CODEC_BLOCK_V3 -> "块压缩 V3（DCT, kind=4）"
        else -> "未指定($codec)"
    }

    /**
     * 由 payload 的自描述信息反推"应当"是什么画像。
     *
     * **写入侧与校验侧共用这一张表**（[CuEncoder.Writer.finish] 写画像、
     * [CuHeaderProfileCheck] 校验画像都调它）, 不允许任何一方另写一套 `kind → codec` 分支。
     * 返回 null 表示 payload 里没有可推断的信息（此时视为"画像必错"）。
     */
    fun expectedCodecFor(kindOfFirstRecord: Int, subFormatOfFirstRecord: Int): Int? =
        when (kindOfFirstRecord) {
            1, 2 -> CODEC_PLAIN_565
            3 -> if (subFormatOfFirstRecord == 1) CODEC_YCBCR420 else null
            4 -> if (subFormatOfFirstRecord == 1) CODEC_BLOCK_V3 else null
            else -> null
        }
}
