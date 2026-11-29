package com.asurtr.cuso4__v1.glasses.voice

/**
 * 语音意图/槽位解析器（P5c，**纯 Kotlin**，JVM 可穷举单测）。
 *
 * 能力（`_audit/DESIGN_眼镜集成_V2.md` 附录 C/E）：
 *  · 意图：切设备/上一台/下一台、暂停/继续、亮度（升/降/设定 0–100）、背光开/关、
 *    旋转 90/180/270、拍照（**一次只拍一张**）、切换拍照模式（单张/多张，**只切模式不拍照**）、
 *    生成、分发/发送、熄屏/亮屏、查询状态；
 *  · 槽位：数值（“五十”/“50”/“百分之五十”/“一半”）、设备（“第 2 台”/“当前”/
 *    “硫酸铜”/“这台”）、目标（“显示器/屏幕/设备” ⇒ CUSO4 设备屏幕）、
 *    拍照模式（`SINGLE`/`MULTI`）；
 *  · 同义词组 + **拼音容错**（ASR 错字“硫酸同/流酸铜/两度/被光”）；
 *  · 上下文默认：未说设备 = 当前设备；未说分发目标 = 当前 CUSO4 屏幕；
 *  · 缺槽位/低置信 ⇒ 澄清短问句（≤20 字，文案在 UI 层）；
 *  · 组合命令：拍照 → 生成 → 分发（有序步骤；任一步失败由执行协调器停住）。
 *
 * P3e 语义收口：
 *  · “拍多张/连拍/拍几张”等连拍式说法**不再命中任何意图**（一律澄清，不改拍照行为）；
 *  · 模式只能由“切换到单张模式/多张模式”这类**独立命令**切换，不跟着拍照走；
 *  · “拍照”在两种模式下都只拍 1 张（单张=替换槽，多张=追加队列由执行层按当前模式决定）。
 *
 * 记录两个产品假设（见 `_audit/DESIGN_眼镜集成_V2.md` 附录 C 遗留项）：
 *  1. **“显示器/屏幕/设备” = CUSO4 设备屏幕**（眼镜只是显示端，不存 `.cu`）；
 *  2. **“硫酸铜” = 当前连接的 CUSO4 设备**（同型号多台只能靠“第 N 台”区分）。
 *
 * 线程：无状态、无 Android 依赖；同一实例可并发调用（只读）。
 */
class VoiceIntentParser {

    fun parse(raw: String): VoiceParseResult {
        val normalized = normalize(raw)
        if (normalized.isBlank()) return VoiceParseResult.Clarify(VoicePrompt.ASK_AGAIN)

        // 单说的“确认/取消”：只在解析层识别成意图，是否真的有待确认计划由协调器判断。
        // 注意：不把“发送”当确认——它在待确认态之外仍是一条发送命令。
        if (VoiceConfirmation.isBareCancel(raw)) {
            return ok(raw, normalized, VoiceIntent.CANCEL, VoiceSlots(), emptyList(), 0.99)
        }
        if (VoiceConfirmation.isBareConfirm(raw)) {
            return ok(raw, normalized, VoiceIntent.CONFIRM, VoiceSlots(), emptyList(), 0.99)
        }

        // P3e：已删除的多拍说法（“拍多张/连拍/拍几张/拍 N 张，N>1”）不再命中任何意图。
        // 必须挡在所有槽位/组合判断之前：否则“连拍并发送”会退化成一条纯 SEND。
        if (isRemovedMultiShotCommand(normalized)) {
            return VoiceParseResult.Clarify(VoicePrompt.ASK_AGAIN)
        }

        // ── 1. 先处理互斥的“整句语义”，避免“关屏”被当成背光关 ──────────────
        val sleep = best(normalized, SLEEP_TERMS)
        if (sleep != null && sleep.score >= MIN_ACCEPT) {
            return ok(
                raw, normalized, VoiceIntent.SLEEP,
                VoiceSlots(), listOf(VoiceStep(VoiceIntent.SLEEP)), sleep.score,
            )
        }

        val wake = best(normalized, WAKE_TERMS)
        val brightnessAny = best(normalized, BRIGHTNESS_TERMS)
        if (wake != null && wake.score >= MIN_ACCEPT &&
            !(brightnessAny != null && wake.start == brightnessAny.start)
        ) {
            return ok(
                raw, normalized, VoiceIntent.WAKE,
                VoiceSlots(), listOf(VoiceStep(VoiceIntent.WAKE)), wake.score,
            )
        }

        val status = best(normalized, STATUS_TERMS)
        if (status != null && status.score >= MIN_ACCEPT) {
            return ok(
                raw, normalized, VoiceIntent.STATUS,
                VoiceSlots(), listOf(VoiceStep(VoiceIntent.STATUS)), status.score,
            )
        }

        // ── 1b. P3e：拍照模式切换（只切模式、不拍照；不要求必须带“模式”二字，
        //        “切到多张/切回单张”这类带切换动词的说法也认）──
        val captureMode = extractCaptureMode(normalized)
        if (captureMode != null) {
            return ok(
                raw, normalized, VoiceIntent.CAPTURE_MODE,
                VoiceSlots(captureMode = captureMode),
                listOf(VoiceStep(VoiceIntent.CAPTURE_MODE, captureMode = captureMode)),
                0.95,
            )
        }

        // ── 2. 槽位（设备/目标/数字/角度/开关） ──────────────────────────────
        val device = extractDevice(normalized)
        val send = best(normalized, SEND_TERMS)
        val photo = best(normalized, PHOTO_TERMS)
        val generate = best(normalized, GENERATE_TERMS)
        val switch = best(normalized, SWITCH_TERMS)
        val hasSend = send != null && send.score >= MIN_ACCEPT
        // P3e：“拍照”等拍照说法命中即可，**没有**“拍三张/拍多张”的多张语义。
        val hasPhoto = photo != null && photo.score >= MIN_ACCEPT
        val hasGenerate = generate != null && generate.score >= MIN_ACCEPT

        val target = if (hasSend) extractTarget(normalized) else null
        if (hasSend && target == TargetRef.Phone) {
            return VoiceParseResult.Clarify(
                VoicePrompt.ASK_TARGET, VoiceIntent.SEND, slot = "target",
            )
        }

        // ── 3. 切换设备（“切换/上一台/下一台”或裸“第 N 台”） ────────────────
        val switchVerb = switch != null && switch.score >= MIN_ACCEPT
        // “第 2 台/上一台”本身就能独立成切换命令；“硫酸铜/这台”只是设备指代，
        // 必须搭配“切换/切到/换到”才算（否则“硫酸铜的亮度调到 50”会被误判成切换）。
        val impliedSwitch = when (device.ref) {
            is DeviceRef.Index, DeviceRef.Prev, DeviceRef.Next -> true
            else -> false
        }
        if (switchVerb) {
            if (!device.explicit) {
                return VoiceParseResult.Clarify(
                    VoicePrompt.ASK_DEVICE, VoiceIntent.SWITCH_CURRENT, slot = "device",
                )
            }
            return switchCommand(raw, normalized, device.ref, maxOf(switch!!.score, device.score))
        }

        // ── 4. 组合命令（拍照/生成/发送） ────────────────────────────────────
        // P3e：一次拍照命令固定 1 张；张数不再参与意图/槽位。
        val count = if (hasPhoto) 1 else null
        val targetRef = target ?: TargetRef.Cuso4Device
        if (hasPhoto && hasSend) {
            val slots = VoiceSlots(
                device = device.ref,
                deviceExplicit = device.explicit,
                target = TargetRef.Cuso4Device,
                count = count,
            )
            val steps = listOf(
                VoiceStep(VoiceIntent.PHOTO, count = count),
                VoiceStep(VoiceIntent.GENERATE),
                VoiceStep(VoiceIntent.SEND, target = TargetRef.Cuso4Device),
            )
            return ok(
                raw, normalized, VoiceIntent.PHOTO_SEND, slots, steps,
                minOf(photo?.score ?: 0.9, send!!.score),
            )
        }
        if (hasPhoto && hasGenerate) {
            val slots = VoiceSlots(
                device = device.ref,
                deviceExplicit = device.explicit,
                count = count,
            )
            val steps = listOf(
                VoiceStep(VoiceIntent.PHOTO, count = count),
                VoiceStep(VoiceIntent.GENERATE),
            )
            return ok(
                raw, normalized, VoiceIntent.PHOTO_GENERATE, slots, steps,
                minOf(photo?.score ?: 0.9, generate!!.score),
            )
        }
        if (hasGenerate && hasSend) {
            val slots = VoiceSlots(
                device = device.ref,
                deviceExplicit = device.explicit,
                target = TargetRef.Cuso4Device,
            )
            val steps = listOf(
                VoiceStep(VoiceIntent.GENERATE),
                VoiceStep(VoiceIntent.SEND, target = TargetRef.Cuso4Device),
            )
            return ok(
                raw, normalized, VoiceIntent.GENERATE_SEND, slots, steps,
                minOf(generate!!.score, send!!.score),
            )
        }
        if (hasPhoto) {
            val slots = VoiceSlots(
                device = device.ref,
                deviceExplicit = device.explicit,
                count = count,
            )
            return ok(
                raw, normalized, VoiceIntent.PHOTO, slots,
                listOf(VoiceStep(VoiceIntent.PHOTO, count = count)), photo?.score ?: 0.9,
            )
        }
        if (hasGenerate) {
            val slots = VoiceSlots(device = device.ref, deviceExplicit = device.explicit)
            return ok(
                raw, normalized, VoiceIntent.GENERATE, slots,
                listOf(VoiceStep(VoiceIntent.GENERATE)), generate!!.score,
            )
        }
        if (hasSend) {
            val slots = VoiceSlots(
                device = device.ref,
                deviceExplicit = device.explicit,
                target = targetRef,
            )
            return ok(
                raw, normalized, VoiceIntent.SEND, slots,
                listOf(VoiceStep(VoiceIntent.SEND, target = targetRef)), send!!.score,
            )
        }

        // ── 5. 亮度 / 背光 / 旋转 / 暂停继续 ────────────────────────────────
        // 先看“背光”：'背光调亮' 里的 '调亮' 是背光开关，不是屏幕亮度升降。
        val backlight = best(normalized, BACKLIGHT_TERMS)
        val brightness = brightnessAny
        if (brightness != null && brightness.score >= MIN_ACCEPT && backlight == null) {
            val number = extractBrightnessNumber(normalized, device.range)
            when {
                number != null -> {
                    if (number.value !in 0..100) {
                        return VoiceParseResult.Clarify(
                            VoicePrompt.ASK_BRIGHTNESS, VoiceIntent.BRIGHTNESS_SET, slot = "number",
                        )
                    }
                    val steps = buildList {
                        if (device.explicit && device.ref is DeviceRef.Index) {
                            add(VoiceStep(VoiceIntent.SWITCH_INDEX, device = device.ref))
                        }
                        add(VoiceStep(VoiceIntent.BRIGHTNESS_SET, number = number.value))
                    }
                    val slots = VoiceSlots(
                        number = number.value,
                        numberRaw = number.raw,
                        device = device.ref,
                        deviceExplicit = device.explicit,
                    )
                    return ok(
                        raw, normalized, VoiceIntent.BRIGHTNESS_SET, slots, steps,
                        maxOf(brightness.score, number.score),
                    )
                }

                hasWord(normalized, BRIGHTNESS_MAX_TERMS) -> {
                    val steps = listOf(VoiceStep(VoiceIntent.BRIGHTNESS_SET, number = 100))
                    return ok(
                        raw, normalized, VoiceIntent.BRIGHTNESS_SET,
                        VoiceSlots(
                            number = 100, numberRaw = "最亮", device = device.ref,
                            deviceExplicit = device.explicit,
                        ),
                        steps, brightness.score,
                    )
                }

                hasWord(normalized, BRIGHTNESS_MIN_TERMS) -> {
                    val steps = listOf(VoiceStep(VoiceIntent.BRIGHTNESS_SET, number = 0))
                    return ok(
                        raw, normalized, VoiceIntent.BRIGHTNESS_SET,
                        VoiceSlots(
                            number = 0, numberRaw = "最暗", device = device.ref,
                            deviceExplicit = device.explicit,
                        ),
                        steps, brightness.score,
                    )
                }

                hasWord(normalized, BRIGHTNESS_UP_TERMS) -> {
                    return ok(
                        raw, normalized, VoiceIntent.BRIGHTNESS_UP,
                        VoiceSlots(device = device.ref, deviceExplicit = device.explicit),
                        listOf(VoiceStep(VoiceIntent.BRIGHTNESS_UP)), brightness.score,
                    )
                }

                hasWord(normalized, BRIGHTNESS_DOWN_TERMS) -> {
                    return ok(
                        raw, normalized, VoiceIntent.BRIGHTNESS_DOWN,
                        VoiceSlots(device = device.ref, deviceExplicit = device.explicit),
                        listOf(VoiceStep(VoiceIntent.BRIGHTNESS_DOWN)), brightness.score,
                    )
                }

                else -> return VoiceParseResult.Clarify(
                    VoicePrompt.ASK_BRIGHTNESS, VoiceIntent.BRIGHTNESS_SET, slot = "number",
                )
            }
        }

        if (backlight != null && backlight.score >= MIN_ACCEPT) {
            val on = resolveOnOff(normalized, backlight)
                ?: return VoiceParseResult.Clarify(
                    VoicePrompt.ASK_BACKLIGHT, VoiceIntent.BACKLIGHT_ON, slot = "on",
                )
            val intent = if (on) VoiceIntent.BACKLIGHT_ON else VoiceIntent.BACKLIGHT_OFF
            return ok(
                raw, normalized, intent,
                VoiceSlots(device = device.ref, deviceExplicit = device.explicit, on = on),
                listOf(VoiceStep(intent, on = on)), backlight.score,
            )
        }

        val rotation = best(normalized, ROTATION_TERMS)
        if (rotation != null && rotation.score >= MIN_ACCEPT) {
            val angle = extractAngle(normalized)
                ?: return VoiceParseResult.Clarify(
                    VoicePrompt.ASK_ROTATION, VoiceIntent.ROTATE, slot = "angle",
                )
            if (angle !in setOf(0, 90, 180, 270)) {
                return VoiceParseResult.Clarify(
                    VoicePrompt.ASK_ROTATION, VoiceIntent.ROTATE, slot = "angle",
                )
            }
            return ok(
                raw, normalized, VoiceIntent.ROTATE,
                VoiceSlots(device = device.ref, deviceExplicit = device.explicit, angle = angle),
                listOf(VoiceStep(VoiceIntent.ROTATE, angle = angle)), rotation.score,
            )
        }

        val pause = best(normalized, PAUSE_TERMS)
        val resume = best(normalized, RESUME_TERMS)
        val pauseOk = pause != null && pause.score >= MIN_ACCEPT
        val resumeOk = resume != null && resume.score >= MIN_ACCEPT
        if (pauseOk && resumeOk && !overlaps(pause!!, resume!!)) {
            return VoiceParseResult.Clarify(
                VoicePrompt.ASK_PLAY_STATE, VoiceIntent.PAUSE, slot = "play",
            )
        }
        if (pauseOk) {
            return ok(
                raw, normalized, VoiceIntent.PAUSE,
                VoiceSlots(device = device.ref, deviceExplicit = device.explicit),
                listOf(VoiceStep(VoiceIntent.PAUSE)), pause!!.score,
            )
        }
        if (resumeOk) {
            return ok(
                raw, normalized, VoiceIntent.RESUME,
                VoiceSlots(device = device.ref, deviceExplicit = device.explicit),
                listOf(VoiceStep(VoiceIntent.RESUME)), resume!!.score,
            )
        }

        // 裸“第 2 台 / 上一台 / 下一台”：没有别的动作词时才当独立切换命令。
        // （“第 2 台亮度调到 50”已在亮度分支里变成“先切换、再设亮度”。）
        if (!hasSend && !hasPhoto && !hasGenerate && device.explicit && impliedSwitch) {
            return switchCommand(raw, normalized, device.ref, device.score)
        }

        // ── 6. 没听懂：澄清（绝不猜一个动作去执行） ───────────────────────────
        return VoiceParseResult.Clarify(VoicePrompt.ASK_AGAIN)
    }

    private fun switchCommand(
        raw: String,
        normalized: String,
        ref: DeviceRef,
        score: Double,
    ): VoiceParseResult.Ok {
        val intent = when (ref) {
            DeviceRef.Prev -> VoiceIntent.SWITCH_PREV
            DeviceRef.Next -> VoiceIntent.SWITCH_NEXT
            is DeviceRef.Index -> VoiceIntent.SWITCH_INDEX
            else -> VoiceIntent.SWITCH_CURRENT
        }
        return ok(
            raw, normalized, intent,
            VoiceSlots(device = ref, deviceExplicit = true),
            listOf(VoiceStep(intent, device = ref)), score,
        )
    }

    // ══════════════════════════════════════════════════════════════════════
    // 归一化 / 词表匹配
    // ══════════════════════════════════════════════════════════════════════

    /** 归一化：全角→半角、去标点/空白、去掉唤醒词与礼貌填充词。 */
    internal fun normalize(raw: String): String {
        if (raw.isBlank()) return ""
        val sb = StringBuilder(raw.length)
        for (ch in raw.trim().lowercase()) {
            when {
                ch in '０'..'９' -> sb.append('0' + (ch - '０'))
                ch in 'Ａ'..'Ｚ' -> sb.append('a' + (ch - 'Ａ'))
                ch in 'ａ'..'ｚ' -> sb.append('a' + (ch - 'ａ'))
                ch == '％' -> sb.append('%')
                ch.isLetterOrDigit() || ch == '%' -> sb.append(ch)
                ch.code in 0x4E00..0x9FFF -> sb.append(ch)
                else -> Unit
            }
        }
        var text = sb.toString()
        // 唤醒词（KWS 本身只负责触发；ASR 有时把“紫铜紫铜”也识别出来）
        text = text.replace("紫铜紫铜", "").replace("紫铜", "")
        repeat(2) {
            for (filler in FILLERS) text = text.replace(filler, "")
        }
        return text
    }

    private fun ok(
        raw: String,
        normalized: String,
        intent: VoiceIntent,
        slots: VoiceSlots,
        steps: List<VoiceStep>,
        confidence: Double,
    ): VoiceParseResult.Ok = VoiceParseResult.Ok(
        VoiceCommand(
            raw = raw,
            normalized = normalized,
            intent = intent,
            slots = slots,
            steps = steps,
            confidence = confidence,
        )
    )

    private data class Match(
        val key: String,
        val start: Int,
        val end: Int,
        val score: Double,
        val word: String,
    )

    private data class Term(val key: String, val words: List<String>)

    /** 在文本里找一组词的最佳匹配（字面优先，其次拼音同音/近音）。 */
    private fun best(text: String, terms: List<Term>): Match? {
        var best: Match? = null
        for (term in terms) {
            for (word in term.words) {
                val literal = text.indexOf(word)
                if (literal >= 0) {
                    val match = Match(term.key, literal, literal + word.length, 0.97, word)
                    if (better(match, best)) best = match
                }
                // 单字词不做拼音容错（会把整句都匹配上）
                if (word.length < 2) continue
                val cjk = word.all { it.code in 0x4E00..0x9FFF }
                if (!cjk) continue
                val n = word.length
                for (len in intArrayOf(n - 1, n, n + 1)) {
                    if (len < 2 || len > text.length) continue
                    var start = 0
                    while (start + len <= text.length) {
                        val window = text.substring(start, start + len)
                        if (window.any { it.code !in 0x4E00..0x9FFF }) {
                            start++
                            continue
                        }
                        val distance = VoicePinyin.distance(window, word)
                        // 只接受**完全同音**（去声调）的窗口：ASR 错字（流酸铜/硫酸同/两度/被光）
                        // 都是同音替换；允许 1 个音节不同会把“的亮≈电量”这类噪声也放进来。
                        val score = if (distance == 0) 0.90 else 0.0
                        if (score > 0.0) {
                            val match = Match(term.key, start, start + len, score, window)
                            if (better(match, best)) best = match
                        }
                        start++
                    }
                }
            }
        }
        return best
    }

    private fun better(candidate: Match, current: Match?): Boolean {
        if (current == null) return true
        if (candidate.score != current.score) return candidate.score > current.score
        val candidateLen = candidate.end - candidate.start
        val currentLen = current.end - current.start
        if (candidateLen != currentLen) return candidateLen > currentLen
        return candidate.start < current.start
    }

    private fun overlaps(a: Match, b: Match): Boolean =
        a.start < b.end && b.start < a.end

    private fun hasWord(text: String, words: List<String>): Boolean =
        words.any { text.contains(it) }

    // ══════════════════════════════════════════════════════════════════════
    // 槽位解析
    // ══════════════════════════════════════════════════════════════════════

    private data class DeviceSlot(
        val ref: DeviceRef,
        val explicit: Boolean,
        val score: Double,
        val range: IntRange?,
    )

    private val deviceIndexRegex = Regex("第([0-9零一二三四五六七八九十百两]+)(台|个|号|款)")

    /**
     * P3e：拍照模式槽位（SINGLE/MULTI）。
     *
     * 判定规则（只认模式，不拍照）：
     *  · 句子里出现 `单张/单拍/单图` ⇒ SINGLE，`多张/多拍/多图` ⇒ MULTI；
     *  · **必须**有“模式”二字，或带切换动词（`切到/切回/换到/改成/调到` …）；
     *  · 含“拍/照”的句子一律不算模式命令 —— “拍多张/连拍/拍几张”已由
     *    [isRemovedMultiShotCommand] 拦成澄清，绝不能借“多张”二字切模式。
     */
    private fun extractCaptureMode(text: String): CaptureModeSlot? {
        if (text.contains("拍") || text.contains("照")) return null
        val hasModeWord = text.contains("模式")
        val hasSwitchVerb = hasWord(
            text,
            listOf(
                "切换", "切到", "切回", "切至", "换到", "换回", "换成",
                "改成", "改为", "改回", "调到", "调成", "设成", "设为",
                "回到", "采用", "开启", "打开", "使用",
            ),
        )
        if (!hasModeWord && !hasSwitchVerb) return null
        return when {
            hasWord(text, listOf("多张", "多拍", "多图")) -> CaptureModeSlot.MULTI
            hasWord(text, listOf("单张", "单拍", "单图")) -> CaptureModeSlot.SINGLE
            else -> null
        }
    }

    /**
     * P3e：已删除的“一次拍多张”说法。命中即澄清（不拍照、不切模式、也不退化成发送）。
     *
     *  · “拍多张/连拍/拍几张/连拍几张/多张连拍”；
     *  · “拍 N 张”且 N > 1（一次语音命令只拍 1 张；“拍一张”仍正常拍照）。
     */
    private fun isRemovedMultiShotCommand(text: String): Boolean {
        if (hasWord(text, listOf("连拍", "拍多张", "拍几张", "连拍几张", "多张连拍"))) {
            return true
        }
        if (!text.contains("拍") && !text.contains("照")) return false
        val count = PHOTO_COUNT_REGEX.find(text) ?: return false
        val n = parseChineseNumber(count.groupValues[1]) ?: return false
        return n > 1
    }

    private fun extractDevice(text: String): DeviceSlot {
        deviceIndexRegex.find(text)?.let { m ->
            val n = parseChineseNumber(m.groupValues[1])
            if (n != null && n >= 1) {
                return DeviceSlot(DeviceRef.Index(n), true, 0.95, m.range)
            }
        }
        for (word in listOf("上一台", "前一台", "上一个", "上款", "上一部")) {
            val i = text.indexOf(word)
            if (i >= 0) return DeviceSlot(DeviceRef.Prev, true, 0.96, i until i + word.length)
        }
        for (word in listOf("下一台", "后一台", "下一个", "下款", "下一部")) {
            val i = text.indexOf(word)
            if (i >= 0) return DeviceSlot(DeviceRef.Next, true, 0.96, i until i + word.length)
        }
        val product = best(text, PRODUCT_TERMS)
        if (product != null && product.score >= MIN_ACCEPT) {
            return DeviceSlot(
                DeviceRef.Product, true, product.score, product.start until product.end,
            )
        }
        for (word in CURRENT_DEVICE_TERMS) {
            val i = text.indexOf(word)
            if (i >= 0) return DeviceSlot(DeviceRef.Current, true, 0.96, i until i + word.length)
        }
        return DeviceSlot(DeviceRef.Current, false, 1.0, null)
    }

    private fun extractTarget(text: String): TargetRef =
        if (text.contains("手机")) TargetRef.Phone else TargetRef.Cuso4Device

    private data class NumberSlot(val value: Int, val raw: String, val score: Double)

    private fun extractBrightnessNumber(text: String, deviceRange: IntRange?): NumberSlot? {
        val half = text.indexOf("一半")
        if (half >= 0 && !inside(half, deviceRange)) {
            return NumberSlot(50, "一半", 0.95)
        }
        val percent = Regex("百分之([0-9零一二三四五六七八九十百两]+)").find(text)
        if (percent != null && !inside(percent.range.first, deviceRange)) {
            val n = parseChineseNumber(percent.groupValues[1]) ?: return null
            return NumberSlot(n, percent.value, 0.98)
        }
        val arabic = Regex("[0-9]{1,3}").findAll(text)
        for (m in arabic) {
            if (inside(m.range.first, deviceRange)) continue
            if (followedByUnit(text, m.range.last + 1)) continue
            return NumberSlot(m.value.toInt(), m.value, 0.97)
        }
        val chinese = Regex("[零一二三四五六七八九十百两]+").findAll(text)
        for (m in chinese) {
            if (inside(m.range.first, deviceRange)) continue
            if (insideNoisePhrase(text, m.range.first)) continue
            if (followedByUnit(text, m.range.last + 1)) continue
            val n = parseChineseNumber(m.value) ?: continue
            return NumberSlot(n, m.value, 0.92)
        }
        return null
    }

    /** “亮一点/调一下/一些”里的“一”是语气词，不是亮度数值。 */
    private fun insideNoisePhrase(text: String, index: Int): Boolean =
        NUMBER_NOISE_PHRASES.any { phrase ->
            val start = text.indexOf(phrase)
            start >= 0 && index in start until (start + phrase.length)
        }

    private fun extractAngle(text: String): Int? {
        val arabic = Regex("[0-9]{1,3}").findAll(text)
        for (m in arabic) {
            val n = m.value.toInt()
            if (n in setOf(0, 90, 180, 270)) return n
        }
        val chinese = Regex("[零一二三四五六七八九十百两]+度").findAll(text)
        for (m in chinese) {
            val raw = m.value.removeSuffix("度")
            val n = parseChineseNumber(raw) ?: continue
            if (n in setOf(0, 90, 180, 270)) return n
        }
        return null
    }

    private fun resolveOnOff(text: String, backlight: Match): Boolean? {
        var bestOn: Int? = null
        var bestOff: Int? = null
        for (word in ON_TERMS) {
            val i = text.lastIndexOf(word)
            if (i >= 0) bestOn = maxOf(bestOn ?: -1, i)
        }
        for (word in OFF_TERMS) {
            val i = text.lastIndexOf(word)
            if (i >= 0) bestOff = maxOf(bestOff ?: -1, i)
        }
        if (bestOn == null && bestOff == null) return null
        if (bestOn != null && bestOff != null) {
            // 谁离“背光”更近听谁的；“关背光”里“关”在背光前，“背光关掉”在后
            val onDist = distanceToRange(bestOn!!, backlight)
            val offDist = distanceToRange(bestOff!!, backlight)
            if (onDist == offDist) return bestOn!! > bestOff!!
            return onDist < offDist
        }
        return bestOn != null
    }

    private fun distanceToRange(pos: Int, match: Match): Int =
        when {
            pos < match.start -> match.start - pos
            pos >= match.end -> pos - match.end + 1
            else -> 0
        }

    private fun followedByUnit(text: String, index: Int): Boolean {
        if (index !in text.indices) return false
        return text[index] in "台个号款张度点分号"
    }

    private fun inside(index: Int, range: IntRange?): Boolean =
        range != null && index in range

    /**
     * 中文数字（0..999）解析；也接受“五零”这种逐位读法。
     *
     * 支持：零/一/两/二/…/十/百，例如 五十=50、一百零五=105、五零=50。
     */
    internal fun parseChineseNumber(raw: String): Int? {
        val s = raw.trim()
        if (s.isEmpty()) return null
        if (s.all { it.isDigit() }) return s.toIntOrNull()
        val value = mapOf(
            '零' to 0, '一' to 1, '二' to 2, '两' to 2, '三' to 3, '四' to 4,
            '五' to 5, '六' to 6, '七' to 7, '八' to 8, '九' to 9,
        )
        if (s.any { it == '十' || it == '百' }) {
            var total = 0
            var number = 0
            var seen = false
            for (ch in s) {
                when {
                    ch == '百' -> {
                        total += (if (number == 0) 1 else number) * 100
                        number = 0
                        seen = true
                    }
                    ch == '十' -> {
                        total += (if (number == 0) 1 else number) * 10
                        number = 0
                        seen = true
                    }
                    value.containsKey(ch) -> {
                        number = value.getValue(ch)
                        seen = true
                    }
                    else -> return null
                }
            }
            if (!seen) return null
            return total + number
        }
        // 无单位：逐位拼接（“五零”→50、“一二”→12）
        val digits = s.map { value[it] ?: return null }
        var result = 0
        for (d in digits) result = result * 10 + d
        return result
    }

    // ══════════════════════════════════════════════════════════════════════
    // 词表
    // ══════════════════════════════════════════════════════════════════════

    private companion object {
        const val MIN_ACCEPT = 0.60

        /** 中文数字噪声：这些短语里的“一”不是数值。 */
        val NUMBER_NOISE_PHRASES = listOf("一些", "一下", "一点", "一起", "一样", "一直", "一会儿")

        /** 拍照张数：P3e 只用于**拦截**“拍 N 张（N>1）”；命中即澄清。 */
        val PHOTO_COUNT_REGEX = Regex("([0-9一二三四五六七八九十两]+)张")

        val FILLERS = listOf(
            "请问", "麻烦", "帮我", "帮忙", "给我", "我想", "我要", "想要",
            "能不能", "可不可以", "可以", "请", "把", "将",
        )

        val SLEEP_TERMS = listOf(
            Term("sleep", listOf("熄屏", "息屏", "关屏", "黑屏", "休眠", "睡觉", "睡眠")),
        )
        val WAKE_TERMS = listOf(
            Term("wake", listOf("亮屏", "开屏", "唤醒", "唤醒屏幕", "打开屏幕", "显示屏幕")),
        )
        val STATUS_TERMS = listOf(
            Term("status", listOf(
                "状态", "查状态", "查询状态", "设备状态", "眼镜状态",
                "电量", "多少电", "还有多少电", "剩余电量",
            )),
        )
        val PRODUCT_TERMS = listOf(
            Term("product", listOf("硫酸铜")),
        )
        val CURRENT_DEVICE_TERMS = listOf(
            "当前设备", "当前", "这台", "这个设备", "本台", "现在这台", "这设备",
        )
        val SWITCH_TERMS = listOf(
            Term("switch", listOf(
                "切换设备", "切换", "切到", "换到", "换一台", "切设备", "换设备", "换一个",
            )),
        )
        val PHOTO_TERMS = listOf(
            Term("photo", listOf(
                "拍照", "拍一张", "拍张", "拍个照", "拍照片", "照相", "拍摄", "拍一下",
            )),
        )
        val GENERATE_TERMS = listOf(
            Term("generate", listOf("生成", "制作", "做一个", "做成", "生成cu")),
        )
        val SEND_TERMS = listOf(
            Term("send", listOf(
                "发送", "分发", "发给", "发到", "传到", "传给", "推到", "推送", "投到",
                "发过去", "传过去",
            )),
        )
        val BRIGHTNESS_TERMS = listOf(
            Term("brightness", listOf(
                "亮度", "亮一点", "亮些", "亮一点吧", "暗一点", "暗些", "调亮", "调暗",
                "太亮", "太暗", "最亮", "最暗", "屏幕亮度",
            )),
        )
        val BRIGHTNESS_UP_TERMS = listOf(
            "调亮", "调高", "亮一点", "亮些", "提高亮度", "亮度提高", "太暗",
            "升亮度", "升高", "增加亮度", "亮度升高",
        )
        val BRIGHTNESS_DOWN_TERMS = listOf(
            "调暗", "调低", "暗一点", "暗些", "降低亮度", "亮度降低", "太亮",
            "降亮度", "降低", "减少亮度",
        )
        val BRIGHTNESS_MAX_TERMS = listOf("最亮", "最高", "亮度最高", "亮度最大", "全亮")
        val BRIGHTNESS_MIN_TERMS = listOf("最暗", "最低", "亮度最低", "亮度最小", "全暗")
        val BACKLIGHT_TERMS = listOf(
            Term("backlight", listOf("背光", "背光灯", "补光")),
        )
        val ROTATION_TERMS = listOf(
            Term(
                "rotate",
                listOf("旋转", "转屏", "转一下", "翻转", "屏幕方向", "角度", "横屏", "竖屏", "转"),
            ),
        )
        val PAUSE_TERMS = listOf(
            Term(
                "pause",
                listOf("暂停", "暂停播放", "停止播放", "停一下", "别放了", "停播", "停下"),
            ),
        )
        val RESUME_TERMS = listOf(
            Term(
                "resume",
                listOf("继续", "继续播放", "接着放", "恢复播放", "播放", "开始播放"),
            ),
        )
        val ON_TERMS = listOf("打开", "开启", "亮起", "调亮", "开")
        val OFF_TERMS = listOf("关闭", "关掉", "熄灭", "调暗", "关")
    }
}
