package com.asurtr.cuso4__v1.util

/**
 * 文件头画像（`[10..11] flags`, 位定义见 [CuCodecProfile]）**与记录表**的一致性判据 —— 规范 §8.4。
 *
 * ## 为什么单独一个文件、且是"单一实现"
 * 判据写两份必然漂移: 一处改了位定义、另一处忘了, 结果就是"预览说能放、发送却被拒"。
 * 因此本对象是这条判据的**唯一实现**, 两个调用方共用同一份代码与同一套措辞:
 *   · 发送闸门 [CuFileValidator]（`checkHeaderProfile` 里一行委托）;
 *   · 预览解码器 [CuDecoder.open]（不符即 `OpenResult.Fail`, **禁止播放**）。
 * 两者都只依赖本对象, 谁也不依赖谁 ⇒ 校验器不必为了这条判据去引解码器。
 *
 * ## 只描述"一致性", 不描述位域本身
 * 位定义（`CODEC_*` / `KNOWN_MASK` / 位宽）的唯一出处仍是 [CuCodecProfile];
 * `kind → 应当是什么画像` 的唯一出处是 [CuCodecProfile.expectedCodecFor]（写入侧也调它）;
 * 本对象只回答"这串 `flags` 与这批记录自不自洽"。
 *
 * ## 判据顺序（**不得调整**: 顺序与文案都是既有约定, 有回归测试钉着）
 *   1. `flags == 0` = **画像缺失** ⇒ 不符（本版起画像是强制字段, 没有"没写就放行"的宽容分支）;
 *   2. 含本版未定义的位 ⇒ 不符;
 *   3. 画像 codec 必须等于第 1 条记录自描述推出的画像 ⇒ 不符即报
 *      （原因同时给出"文件头声明"与"记录实际"）;
 *   4. `IFRAME` 位必须置起 —— 位流级不变式: **每个合法文件都至少含一个自包含帧**
 *      （kind=1/3 全自包含; kind=2 的文件打头必是 FULL; kind=4 文件首条必为 I 帧）,
 *      写入侧因此对所有 kind 恒置该位（见 [CuCodecProfile.buildFlags]）⇒ 未置位即"画像与记录不符";
 *   5. `INTER` 位必须与"记录里到底有没有**依赖前帧的记录**"一致 ——
 *      kind=2（DELTA 行增量）与 kind=4 的 P 帧都是帧间记录, kind=1/3 全自包含
 *      ⇒ 声明与事实不符即报（对所有 kind 都判, 不再只对块压缩画像判）。
 */
internal object CuHeaderProfileCheck {

    /**
     * @param firstKind 第 1 条记录的 kind（payload 自描述的帧格式）
     * @param firstSub 第 1 条记录的 sub_format（kind=1/2 传 0, 不参与推断）
     * @param interRecords **依赖前帧的记录**条数（kind=2 的 DELTA + kind=4 的 P 帧）
     * @return `null` = 通过; 否则是**具体**的中文原因 —— 供日志/诊断定位, **不是**用户可见文案
     *   （用户只看到"校验失败, 请重新生成文件", 见 [CuDecoder.MSG_VERIFY_FAILED]）
     */
    fun mismatchReason(flags: Int, firstKind: Int, firstSub: Int, interRecords: Int): String? {
        if (flags == 0) return "文件头缺少编码画像 flags=0 (本版画像是强制字段)"
        val hexFlags = "0x%04X".format(flags)
        if (CuCodecProfile.hasUnknownBits(flags)) {
            val hexKnown = "0x%03X".format(CuCodecProfile.KNOWN_MASK)
            return "文件头画像 flags=$hexFlags 含未定义位 (本版已定义 $hexKnown, 其余位必须 0)"
        }
        val declaredCodec = CuCodecProfile.codecOf(flags)
        val expected = CuCodecProfile.expectedCodecFor(firstKind, firstSub)
        if (expected == null || declaredCodec != expected) {
            val actual = if (expected == null) {
                "第 1 条 kind=$firstKind sub_format=$firstSub 推不出编码画像"
            } else {
                "第 1 条 kind=$firstKind 应为 codec=$expected (${CuCodecProfile.codecName(expected)})"
            }
            return "文件头画像 $hexFlags (codec=$declaredCodec " +
                    "${CuCodecProfile.codecName(declaredCodec)}) 与记录不符: $actual"
        }
        // IFRAME: 位流级不变式 —— 每个合法文件都至少含一个自包含帧（kind 的既有判据已保证:
        // kind=1/3 全自包含、kind=2 打头必是 FULL、kind=4 首条必为 I 帧）⇒ 该位必须置起。
        // 放在 codec 之后: 画像先对上号, 再判帧型位（顺序与既有文案约定一致, 有回归测试钉着）。
        if (!CuCodecProfile.hasIFrame(flags)) {
            return "文件头画像 $hexFlags 未置 IFRAME 位 (记录里必有自包含帧: kind=1/3 全自包含, kind=4 首条为 I 帧)"
        }
        if (CuCodecProfile.hasInter(flags) != (interRecords > 0)) {
            return if (interRecords > 0) {
                "文件头画像 $hexFlags 的 INTER 位未置位, 但记录含 $interRecords 条依赖前帧的记录 (P 帧/行增量)"
            } else {
                "文件头画像 $hexFlags 置了 INTER 位 (声明含 P 帧/行增量), 但记录全是自包含帧"
            }
        }
        return null
    }
}
