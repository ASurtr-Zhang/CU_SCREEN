package com.asurtr.cuso4__v1.util

/**
 * **文字项的输入契约**（纯数据、零 Android 依赖 ⇒ JVM 可测、可直接放进队列项与持久化）。
 *
 * 颜色是 **ARGB Int 字面量**而不是 `android.graphics.Color` 常量：这个类要能被
 * JVM harness 编译（`android.graphics.Color` 在 harness 里只是空桩），也让"文字项"
 * 保持成一个可序列化的纯数据对象。真机渲染时才由 [TextRenderer] 交给 `Paint`。
 *
 * ## 两种模式
 * | | [TextTimeline.Mode.PAGE] 单页 | [TextTimeline.Mode.SCROLL] 滚动 |
 * |---|---|---|
 * | 字号 | 12~60px | 20~220px |
 * | 换行 | 自动（碰边）+ 手动 `<Enter>` | **不换行**（换行符被替换成空格） |
 * | 上限 | 由字号与实排结果决定（[TextTimeline.fitPage]） | 1000 个字素簇 |
 * | 帧数 | 1（或"逐字出现"的簇数） | [TextTimeline.scrollPlan] 算出来 |
 */
data class TextSpec(
    val text: String = "",
    val mode: TextTimeline.Mode = TextTimeline.Mode.PAGE,
    val fontSizePx: Int = DEFAULT_PAGE_FONT_PX,
    val textColorArgb: Int = WHITE,
    val backgroundArgb: Int = BLACK,
    val bold: Boolean = false,
    val italic: Boolean = false,
    /**
     * 字体。**没有"默认"这一档**（V4.10.5，用户口径："默认就是黑体，按钮无意义"）——
     * Android 的 `Typeface.DEFAULT` 就是 `SANS_SERIF`，留着只是让用户多按一次同一个字体。
     */
    val fontFamily: FontFamily = FontFamily.SANS,
    /** 单页模式的行对齐（滚动模式是单行居中，本字段不参与） */
    val align: TextAlign = TextAlign.CENTER,
    /** 滚动方向；`UP/DOWN` 时文字**整行保持水平**、沿垂直方向平移 */
    val direction: TextTimeline.Direction = TextTimeline.Direction.LEFT,
    /**
     * 滚动速度（px/s）。**帧率固定 20FPS** ⇒ 速度只能是 20 的整数倍（= 每帧位移 × 20）——
     * 界面滑杆的区间/步长与 [TextTimeline.snapSpeed] 一起保证这一点；存档里的旧值在恢复时被吸附。
     */
    val speedPxPerSec: Int = TextTimeline.SPEED_DEFAULT_PX_PER_SEC,
    /** 无缝循环（画两份副本 + 一个屏宽的间隔）；关掉则单程、循环点有一段空屏 */
    val seamless: Boolean = true,
    /** 逐字出现（打字动画）。**默认关**：设备侧是循环播放，打字动画会反复重播 */
    val typing: Boolean = false,
    /** 单页模式的停留时长（ms）；与图片项同一口径，写入前由 `imageStayDelayMs` 钳位 */
    val stayDelayMs: Long = DEFAULT_STAY_DELAY_MS,
    /** 表示法。默认 V3 压缩（`kind=4`）；"兼容格式"用于发给只认 `kind=1/2/3` 的固件 */
    val format: TextFormat = TextFormat.V3_COMPRESSED
) {
    companion object {
        /** `0xFFFFFFFF`（白）—— 用 `-0x1` 是因为 `0xFFFFFFFF` 不是合法 Int 字面量 */
        const val WHITE = -0x1
        const val BLACK = -0x1000000
        const val DEFAULT_PAGE_FONT_PX = 32
        const val DEFAULT_SCROLL_FONT_PX = 48

        /** 与图片项同一个默认停留时长区间（50ms ~ 1 小时，见 `CuFileGenerator.imageStayDelayMs`） */
        const val DEFAULT_STAY_DELAY_MS = 1000L

        /** 滚动模式的排版输入：换行符统一换成空格（单行不换行，这是**明文约定**） */
        fun scrollTextOf(raw: String): String =
            raw.replace("\r\n", " ").replace('\n', ' ').replace('\r', ' ')

        /**
         * **表示法由系统决定，不暴露给用户**（用户口径：格式是技术细节，不该让人选）。
         *
         * 自动规则只有一条、只有一个开关：
         * ```
         * true  ⇒ kind=4（V3 块压缩：帧数最多、实测近无损、能真正把档位容量吃满）
         * false ⇒ 原样 4:2:0（发给只认 kind=1/2/3 的固件）
         * ```
         * [FIRMWARE_DECODES_V3_KIND4] 是**唯一**需要改的地方。
         *
         * **V4.10.4 起 = `true`**（用户口径："先把 APP 完整实现，不考虑固件；启用 V3 压缩机制，
         * 让可用容量能真正压缩吃满到 1790 帧"）⇒ 文字默认生成 `kind=4`，且**发送守卫不再拦 kind=4**
         * （`send_blocked_compressed` 与那条守卫一并删除）。
         * ⚠ 固件侧（`CUSO4 V4.7.0`）尚未实现 V3 解码器 ⇒ 现在把 `kind=4` 文件发给设备，
         * 设备会按"未知 kind"停播并计数；固件补齐解码器是**下一批固件改动**的事（APP 侧已就绪）。
         */
        fun autoFormat(): TextFormat =
            if (FIRMWARE_DECODES_V3_KIND4) TextFormat.V3_COMPRESSED else TextFormat.RAW_420

        /** 见 [autoFormat]：V4.10.4 起为 `true`（APP 先完整实现，固件随后） */
        const val FIRMWARE_DECODES_V3_KIND4 = true

        /** 最多存几条用户预设（够用且不让预设行无限长） */
        const val MAX_TEXT_PRESETS = 8

        /**
         * 预设的清洗（**纯函数，可单测**）：把内部换行折成空格、去空白、去重、最多 [MAX_TEXT_PRESETS] 条。
         * 保存与读取都走它 ⇒ 手改过的存档也不会把界面搞乱。
         */
        fun sanitizePresets(presets: List<String>): List<String> =
            presets.map { it.replace('\n', ' ').replace('\r', ' ').trim() }
                .filter { it.isNotEmpty() }
                .distinct()
                .take(MAX_TEXT_PRESETS)

        // ══════════════════════════════════════════════════════════════════
        // 序列化（纯 Kotlin, 便于单测; 存进 SharedPreferences 用）
        // ══════════════════════════════════════════════════════════════════

        private const val SEP = '\u0001'          // 字段分隔符（正文里不可能出现）
        private const val ESC = '\u0002'          // 换行/分隔符的转义前缀
        private const val VERSION = 1

        /**
         * 编码成一行字符串（**纯函数, 可单测**）。
         *
         * 文本里的 `\n` 与分隔符先转义，因此多行文本与任意符号都能原样往返。
         */
        fun encode(spec: TextSpec): String {
            fun esc(s: String): String = s
                .replace(ESC.toString(), ESC.toString() + "e")
                .replace(SEP.toString(), ESC.toString() + "s")
                .replace("\n", ESC.toString() + "n")
                .replace("\r", ESC.toString() + "r")

            return listOf(
                VERSION.toString(),
                esc(spec.text),
                spec.mode.name,
                spec.fontSizePx.toString(),
                spec.textColorArgb.toString(),
                spec.backgroundArgb.toString(),
                if (spec.bold) "1" else "0",
                if (spec.italic) "1" else "0",
                spec.fontFamily.name,
                spec.align.name,
                spec.direction.name,
                spec.speedPxPerSec.toString(),
                if (spec.seamless) "1" else "0",
                if (spec.typing) "1" else "0",
                spec.stayDelayMs.toString(),
                spec.format.name
            ).joinToString(SEP.toString())
        }

        /** 解码；损坏/版本不符/枚举非法 ⇒ `null`（调用方退回默认规格，不抛异常） */
        fun decode(encoded: String?): TextSpec? {
            if (encoded.isNullOrEmpty()) return null
            val parts = encoded.split(SEP)
            if (parts.size < 16 || parts[0].toIntOrNull() != VERSION) return null
            fun unesc(s: String): String {
                val sb = StringBuilder(s.length)
                var i = 0
                while (i < s.length) {
                    val c = s[i]
                    if (c == ESC && i + 1 < s.length) {
                        when (s[i + 1]) {
                            'e' -> sb.append(ESC)
                            's' -> sb.append(SEP)
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            else -> sb.append(s[i + 1])
                        }
                        i += 2
                    } else {
                        sb.append(c)
                        i++
                    }
                }
                return sb.toString()
            }

            return try {
                TextSpec(
                    text = unesc(parts[1]),
                    mode = TextTimeline.Mode.valueOf(parts[2]),
                    fontSizePx = parts[3].toInt(),
                    textColorArgb = parts[4].toInt(),
                    backgroundArgb = parts[5].toInt(),
                    bold = parts[6] == "1",
                    italic = parts[7] == "1",
                    // 字体名失效（例如旧存档里的 `DEFAULT`，该档已在 V4.10.5 删除）**只退字体**，
                    // 不让整份规格作废 —— 那条 catch 是给"手改坏的存档"兜底的，不该顺手把用户的文字一起丢掉
                    fontFamily = runCatching { FontFamily.valueOf(parts[8]) }
                        .getOrDefault(FontFamily.SANS),
                    align = TextAlign.valueOf(parts[9]),
                    direction = TextTimeline.Direction.valueOf(parts[10]),
                    speedPxPerSec = parts[11].toInt(),
                    seamless = parts[12] == "1",
                    typing = parts[13] == "1",
                    stayDelayMs = parts[14].toLong(),
                    format = TextFormat.valueOf(parts[15])
                )
            } catch (e: Exception) {
                null
            }
        }
    }
}

/** 只用系统字体（不打包任何字库 ⇒ 任意语言/emoji/艺术字，**字符集无上限**；容量另受档位限制） */
enum class FontFamily { SANS, SERIF, MONO }

enum class TextAlign { LEFT, CENTER, RIGHT }

/**
 * 文字的表示法（文字通路**刻意不走** [CuRepresentation] 的阶梯）。
 *
 * 阶梯的判据是"画质优先、装不下才降级"，而文字的诉求相反：**要帧数**（滚动要顺滑），
 * 而文字在 `kind=4` 下本来就几乎无失真（P0 实测 q=1 时笔画丢失 0.0~1.2%）。所以
 * 纯文字默认直接上 [V3_COMPRESSED]，另给两种**兼容格式**：
 *
 * | 值 | 位流 | 8M 可装帧数 | 用途 |
 * |---|---|---|---|
 * | [V3_COMPRESSED] | `kind=4` | **档位记录数上限 1790**（编码器按每帧预算压进容量） | **默认**（V4.10.4 起） |
 * | [RAW_420] | `kind=3` | 84 | 只认 kind=1/2/3 的老固件（体积大、帧少） |
 * | [RAW_565] | `kind=1/2` | 63（全帧口径） | 同上，行增量会省很多，但帧数按**最坏情况**折算 |
 */
enum class TextFormat { V3_COMPRESSED, RAW_420, RAW_565 }
