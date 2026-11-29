package com.asurtr.cuso4__v1.glasses.voice

import java.io.File

/**
 * KWS 关键字文件生成器（纯逻辑，JVM 单测覆盖）。
 *
 * kws-zipformer-wenetspeech 的建模单元是**拼音（声母+韵母分 token）**，
 * 因此不能直接写汉字；`keywords.txt` 每行格式（模型自带示例）：
 *
 * ```
 * z ǐ t óng z ǐ t óng @紫铜紫铜
 * ```
 *
 * 末尾 `@汉字` 是展示文本，命中后 `KeywordSpotterResult.keyword` 返回它。
 * P5a 真机/JVM 冒烟已验证该行可命中。
 */
object VoiceKeywordSpec {

    data class Keyword(
        val display: String,
        val tokens: List<String>,
    ) {
        init {
            require(display.isNotBlank()) { "keyword display must not be blank" }
            require(tokens.isNotEmpty()) { "keyword tokens must not be empty" }
        }
    }

    /**
     * 只收录当前唤醒词所需的字音。后续要做“硫酸铜”等别名时在这里补映射，
     * 新增字必须同时存在于模型的 `tokens.txt`，否则 KWS 初始化会失败。
     */
    private val PINYIN: Map<Char, List<String>> = mapOf(
        '紫' to listOf("z", "ǐ"),
        '铜' to listOf("t", "óng"),
    )

    /** 设计定稿唤醒词“紫铜紫铜”。 */
    val WAKE: Keyword = fromChinese(VoiceModels.WAKE_PHRASE)
        ?: error("wake phrase pinyin mapping is incomplete")

    /**
     * 汉字 → 拼音 token 序列；任一字符没有映射时返回 null（由调用方决定降级策略）。
     * 不引入拼音库：模型 tokens 固定，显式映射比运行时转换更可控。
     */
    fun fromChinese(display: String): Keyword? {
        val text = display.trim()
        if (text.isEmpty()) return null
        val tokens = ArrayList<String>(text.length * 2)
        for (ch in text) {
            val parts = PINYIN[ch] ?: return null
            tokens += parts
        }
        return Keyword(text, tokens)
    }

    /** 单行关键字文本（含 `@展示文本`，行尾无空格）。 */
    fun line(keyword: Keyword): String =
        keyword.tokens.joinToString(separator = " ") + " @" + keyword.display

    /** 整个 keywords 文件内容；末尾保留换行，便于人工检查。 */
    fun fileText(vararg keywords: Keyword): String =
        keywords.joinToString(separator = "\n", postfix = "\n") { line(it) }

    fun writeKeywordsFile(file: File, keyword: Keyword = WAKE) {
        file.parentFile?.mkdirs()
        file.writeText(fileText(keyword), Charsets.UTF_8)
    }

    /**
     * 校验关键字用到的 token 都在模型 `tokens.txt` 中。
     * 返回缺失 token（空 = 可用）；用于启动前自检/单测，不抛异常。
     */
    fun missingTokens(tokensText: String, keyword: Keyword = WAKE): List<String> {
        val available = parseTokenNames(tokensText)
        return keyword.tokens.filterNot { available.contains(it) }.distinct()
    }

    /** tokens.txt 每行形如 `<token> <id>`；token 本身不含空格（拼音/汉字/BPE 前缀）。 */
    fun parseTokenNames(tokensText: String): Set<String> =
        tokensText.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .mapNotNull { line ->
                val name = line.substringBeforeLast(' ', missingDelimiterValue = "").trim()
                name.ifEmpty { null }
            }
            .toSet()
}
