package com.asurtr.cuso4__v1.glasses.voice

/**
 * 轻量拼音容错（P5c）：只服务**本工程固定词表**，不是通用拼音库。
 *
 * 为什么不用第三方拼音库：
 *  · 命令词表很小（亮度/背光/旋转/拍照/生成/发送/切换/熄屏…），把用到的汉字一次性列表
 *    比引入一个几 MB 的词典更可控，也不会因为多音字把“睡觉”读成“jue”；
 *  · 只做**去声调的音节比较**：ASR 常见的错误是“硫酸同/流酸铜/两度/被光”，
 *    同音或近音替换后音节序列完全相同或只差 1 个音节，正好覆盖这类错字。
 *
 * 口径：日文/生僻字/未登记字按**字本身**参与比较（不会误判成任何拼音）。
 */
internal object VoicePinyin {

    private val syllables: Map<Char, String> = buildMap {
        fun add(vararg pairs: Pair<Char, String>) {
            for ((key, value) in pairs) put(key, value)
        }
        // 产品名 / 设备
        add('硫' to "liu", '酸' to "suan", '铜' to "tong", '同' to "tong", '流' to "liu")
        add('设' to "she", '备' to "bei", '显' to "xian", '示' to "shi", '器' to "qi")
        add('屏' to "ping", '幕' to "mu", '眼' to "yan", '镜' to "jing", '台' to "tai")
        add('个' to "ge", '号' to "hao", '款' to "kuan", '当' to "dang", '前' to "qian")
        add('这' to "zhe", '那' to "na", '上' to "shang", '下' to "xia", '一' to "yi")
        add('二' to "er", '三' to "san", '四' to "si", '五' to "wu", '六' to "liu")
        add('七' to "qi", '八' to "ba", '九' to "jiu", '十' to "shi", '百' to "bai")
        add('零' to "ling", '两' to "liang", '半' to "ban")
        // 亮度 / 背光 / 旋转
        add('亮' to "liang", '度' to "du", '调' to "diao", '高' to "gao", '低' to "di")
        add('升' to "sheng", '降' to "jiang", '提' to "ti", '增' to "zeng", '减' to "jian")
        add('太' to "tai", '最' to "zui", '背' to "bei", '光' to "guang", '被' to "bei")
        add('旋' to "xuan", '转' to "zhuan", '悬' to "xuan", '翻' to "fan", '方' to "fang")
        add('向' to "xiang", '横' to "heng", '竖' to "shu", '角' to "jiao")
        // 播放
        add('暂' to "zan", '停' to "ting", '听' to "ting", '继' to "ji", '计' to "ji")
        add('续' to "xu", '播' to "bo")
        add('放' to "fang", '恢' to "hui", '复' to "fu", '接' to "jie", '着' to "zhe")
        add('别' to "bie", '关' to "guan", '开' to "kai", '启' to "qi", '闭' to "bi")
        add('打' to "da", '灭' to "mie")
        // 拍照 / 生成 / 发送
        add('拍' to "pai", '照' to "zhao", '昭' to "zhao", '相' to "xiang", '机' to "ji")
        add('张' to "zhang")
        add('连' to "lian", '多' to "duo", '少' to "shao", '生' to "sheng", '成' to "cheng")
        add('制' to "zhi", '作' to "zuo", '做' to "zuo", '发' to "fa", '送' to "song")
        add('法' to "fa", '分' to "fen", '给' to "gei", '到' to "dao", '至' to "zhi")
        add('传' to "chuan")
        add('推' to "tui", '投' to "tou", '过' to "guo", '去' to "qu", '手' to "shou")
        // 熄屏 / 唤醒 / 状态
        add('熄' to "xi", '息' to "xi", '黑' to "hei", '休' to "xiu", '眠' to "mian")
        add('睡' to "shui", '觉' to "jiao", '唤' to "huan", '醒' to "xing")
        add('查' to "cha", '询' to "xun", '状' to "zhuang", '态' to "tai", '电' to "dian")
        add('量' to "liang", '情' to "qing", '况' to "kuang", '怎' to "zen", '么' to "me")
        add('样' to "yang", '还' to "hai", '有' to "you")
        // 礼貌/填充词（归一化会删，但窗口匹配可能看到）
        add('请' to "qing", '帮' to "bang", '忙' to "mang", '麻' to "ma", '烦' to "fan")
        add('我' to "wo", '你' to "ni", '把' to "ba", '将' to "jiang")
        add('吧' to "ba", '呢' to "ne", '啊' to "a", '哦' to "o", '嗯' to "en")
        add('的' to "de", '了' to "le", '是' to "shi", '不' to "bu", '要' to "yao")
        add('能' to "neng", '可' to "ke", '以' to "yi", '好' to "hao", '行' to "xing")
        add('确' to "que", '认' to "ren", '人' to "ren", '定' to "ding", '取' to "qu")
        add('消' to "xiao", '销' to "xiao")
        add('算' to "suan", '用' to "yong", '没' to "mei", '问' to "wen", '题' to "ti")
        add('对' to "dui", '错' to "cuo", '重' to "chong", '新' to "xin", '再' to "zai")
        add('说' to "shuo", '遍' to "bian", '稍' to "shao", '等' to "deng", '会' to "hui")
        add('儿' to "er")
    }

    /** 逐字音节（未登记字 = 字本身）。 */
    fun syllables(text: String): List<String> {
        if (text.isEmpty()) return emptyList()
        val out = ArrayList<String>(text.length)
        for (ch in text) {
            if (ch.isWhitespace()) continue
            out += syllables[ch] ?: ch.toString()
        }
        return out
    }

    /** 两个字符串的**音节级**编辑距离；用于同音/近音错字。 */
    fun distance(a: String, b: String): Int = listDistance(syllables(a), syllables(b))

    private fun listDistance(a: List<String>, b: List<String>): Int {
        if (a.isEmpty()) return b.size
        if (b.isEmpty()) return a.size
        var prev = IntArray(b.size + 1) { it }
        var cur = IntArray(b.size + 1)
        for (i in 1..a.size) {
            cur[0] = i
            for (j in 1..b.size) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                cur[j] = minOf(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + cost)
            }
            val swap = prev
            prev = cur
            cur = swap
        }
        return prev[b.size]
    }

    /**
     * 判断 [candidate] 是否与 [canonical] 同音/近音。
     *
     * @param maxDistance 允许的音节编辑距离（默认 1；两字词容错更严，调用方自行收紧）
     */
    fun similar(candidate: String, canonical: String, maxDistance: Int = 1): Boolean {
        if (candidate.isEmpty() || canonical.isEmpty()) return false
        val a = syllables(candidate)
        val b = syllables(canonical)
        // 窗口长度通常等于关键词长度；允许 ±1 字（ASR 多/漏一个“的”）
        if (kotlin.math.abs(a.size - b.size) > 1) return false
        return listDistance(a, b) <= maxDistance
    }
}
