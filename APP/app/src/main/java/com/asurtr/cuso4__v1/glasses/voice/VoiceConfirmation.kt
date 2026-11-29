package com.asurtr.cuso4__v1.glasses.voice

/** 二次确认态下的一句话判定。 */
enum class VoiceConfirmDecision { CONFIRM, CANCEL, NONE }

/**
 * “发送/分发”二次确认的词判定（P5c；`DESIGN_眼镜集成_V2.md` 附录 E §5）。
 *
 * 为什么单独一层：
 *  · 待确认态里“发送”是**确认**，不是一条新的发送命令；同一个词在两种状态下语义相反；
 *  · “取消/算了/不发”优先于“发送”（“不发”里含“发”，绝不能当成确认）；
 *  · 允许 ASR 同音错字（“确人/取销”），与 [VoicePinyin] 同一套容错。
 *
 * 纯函数，无状态；超时由 `VoiceCommandCenter` 用单调时钟判定。
 */
object VoiceConfirmation {

    private val CONFIRM_WORDS = listOf(
        "确认发送", "确定发送", "确认", "确定", "发送", "发吧", "发",
        "好的", "好", "可以", "行", "是的", "没错", "没问题", "对",
    )

    private val CANCEL_WORDS = listOf(
        "取消发送", "取消", "别发了", "别发", "不发了", "不要发送", "不用发",
        "不发", "算了", "不用了", "不要了", "不了", "否", "不用", "停止发送",
    )

    fun decide(raw: String): VoiceConfirmDecision {
        val text = normalize(raw)
        if (text.isBlank()) return VoiceConfirmDecision.NONE
        // 取消优先：'不发'/'不要发送' 里都含 '发'，顺序绝不能反
        if (contains(CANCEL_WORDS, text)) return VoiceConfirmDecision.CANCEL
        if (contains(CONFIRM_WORDS, text)) return VoiceConfirmDecision.CONFIRM
        return VoiceConfirmDecision.NONE
    }

    fun isConfirm(raw: String): Boolean = decide(raw) == VoiceConfirmDecision.CONFIRM

    fun isCancel(raw: String): Boolean = decide(raw) == VoiceConfirmDecision.CANCEL

    /** 只用于解析器把“确认/取消”单独成句识别出来；不把“发送”当确认（它可能是新命令）。 */
    fun isBareConfirm(raw: String): Boolean {
        val text = normalize(raw)
        return text in setOf("确认", "确定", "确认发送", "确定发送", "好的", "可以")
    }

    fun isBareCancel(raw: String): Boolean {
        val text = normalize(raw)
        return text in setOf("取消", "算了", "不用了", "不要了", "不发了", "别发了", "不发")
    }

    private fun contains(words: List<String>, text: String): Boolean {
        for (word in words) {
            if (text.contains(word)) return true
            // 两字以上做同音容错（“确认”≈“确人”、“取消”≈“取销”）
            if (word.length >= 2 && word.all { it.code in 0x4E00..0x9FFF }) {
                val n = word.length
                for (len in intArrayOf(n, n + 1)) {
                    if (len > text.length) continue
                    var start = 0
                    while (start + len <= text.length) {
                        val window = text.substring(start, start + len)
                        if (window.all { it.code in 0x4E00..0x9FFF } &&
                            VoicePinyin.distance(window, word) == 0
                        ) {
                            return true
                        }
                        start++
                    }
                }
            }
        }
        return false
    }

    private fun normalize(raw: String): String {
        val sb = StringBuilder(raw.length)
        for (ch in raw.trim().lowercase()) {
            when {
                ch == '％' -> Unit
                ch.isLetterOrDigit() -> sb.append(ch)
                ch.code in 0x4E00..0x9FFF -> sb.append(ch)
                else -> Unit
            }
        }
        return sb.toString().replace("紫铜紫铜", "").replace("紫铜", "")
    }
}
