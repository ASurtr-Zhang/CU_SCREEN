package com.asurtr.cuso4__v1.util

/**
 * 最小 GIF 解析器 —— **只提取每帧的显示时长** (Graphic Control Extension 的 delay 字段),
 * 不做任何像素合成/解码 (合成仍交给 `android.graphics.Movie.setTime()`)。
 *
 * 为什么需要它: `Movie` 只暴露总时长, 拿不到逐帧毫秒。而本规格要求
 * "GIF 的每帧时长来自 GIF 自身 ÷ 播放倍速", 因此必须自己读 GCE。
 *
 * 纯 Kotlin, 无 Android 依赖 → 可在 JVM 单测里用自造的最小 GIF 字节流验证。
 *
 * GIF 结构 (与本解析器相关的部分):
 * ```
 * "GIF89a" (6B)
 * Logical Screen Descriptor (7B): width(2) height(2) packed(1) bg(1) aspect(1)
 *   packed & 0x80 → 全局调色板 3 * 2^((packed&7)+1) 字节
 * 之后是块序列:
 *   0x21 0xF9 0x04 <packed> <delayLo> <delayHi> <transparentIdx> 0x00   ← GCE(单位 1/100s)
 *   0x21 <其它label> ... 子块序列 ... 0x00                              ← 其它扩展, 跳过
 *   0x2C <left2><top2><w2><h2><packed> [局部调色板] <LZW最小码长> 子块... ← 图像
 *   0x3B                                                                ← 结束
 * 子块序列: 若干 (长度字节 + 数据) , 以长度 0 结束
 * ```
 * GCE 作用于**紧随其后的那一张图像**; 某张图没有前置 GCE 时用 [DEFAULT_DELAY_MS]。
 */
object GifDelayParser {

    /** GIF 未声明时长时的缺省帧时长 (与常见 GIF 工具一致) */
    const val DEFAULT_DELAY_MS = 100

    /** 解析结果 */
    data class Result(
        /** 按帧序的显示时长 (ms), 长度 = 图像块个数 */
        val delaysMs: List<Int>,
        /** 是否完整解析到结束符 0x3B */
        val complete: Boolean,
        /** 失败/降级原因; 正常解析到结尾时为 null */
        val error: String? = null
    ) {
        /** 解析到的帧数 */
        val frameCount: Int get() = delaysMs.size

        /** GIF 自身声明的总时长 (ms) */
        val totalDurationMs: Long get() = delaysMs.sumOf { it.toLong() }
    }

    /**
     * 解析 GIF 字节流, 抽出逐帧显示时长。
     *
     * 所有越界访问都先做长度判断, 遇到无法识别的块就停止 (返回已收集到的帧),
     * 因此对残缺文件是"尽力解析"而不是抛异常。
     *
     * @param bytes 完整 GIF 文件内容
     * @return 解析结果; 非 GIF/过短时 [Result.delaysMs] 为空并带 [Result.error]
     */
    fun parse(bytes: ByteArray): Result {
        try {
            if (bytes.size < 13) return Result(emptyList(), false, "文件过短")
            if (bytes[0] != 'G'.code.toByte() ||
                bytes[1] != 'I'.code.toByte() ||
                bytes[2] != 'F'.code.toByte()
            ) {
                return Result(emptyList(), false, "不是 GIF (缺少 GIF 头)")
            }

            val delays = mutableListOf<Int>()
            var pos = 6

            val packed = bytes[10].toInt() and 0xFF
            pos = 13
            if ((packed and 0x80) != 0) {
                pos += 3 * (1 shl ((packed and 0x07) + 1))     // 全局调色板
            }

            var pendingDelay = -1
            var complete = false

            while (pos < bytes.size) {
                when (val block = bytes[pos].toInt() and 0xFF) {
                    0x3B -> {                                   // Trailer
                        complete = true
                        break
                    }

                    0x21 -> {                                   // Extension
                        if (pos + 1 >= bytes.size) break
                        val label = bytes[pos + 1].toInt() and 0xFF
                        pos += 2
                        if (label == 0xF9) {                    // Graphic Control Extension
                            if (pos >= bytes.size) break
                            val blockSize = bytes[pos].toInt() and 0xFF
                            if (blockSize >= 4 && pos + blockSize < bytes.size) {
                                val raw = (bytes[pos + 2].toInt() and 0xFF) or
                                        ((bytes[pos + 3].toInt() and 0xFF) shl 8)
                                pendingDelay = raw * 10         // 1/100s → ms
                            }
                            pos += blockSize + 1                // 跳过数据子块
                            pos += 1                            // 跳过终止字节 0x00
                        } else {
                            pos = skipSubBlocks(bytes, pos)
                        }
                    }

                    0x2C -> {                                   // Image Descriptor
                        if (pos + 9 >= bytes.size) break
                        val imgPacked = bytes[pos + 9].toInt() and 0xFF
                        pos += 10
                        if ((imgPacked and 0x80) != 0) {
                            pos += 3 * (1 shl ((imgPacked and 0x07) + 1))   // 局部调色板
                        }
                        pos += 1                                // LZW 最小码长
                        pos = skipSubBlocks(bytes, pos)
                        delays.add(if (pendingDelay >= 0) pendingDelay else DEFAULT_DELAY_MS)
                        pendingDelay = -1
                    }

                    else -> break                               // 未知块: 停止
                }
            }

            if (delays.isEmpty()) {
                return Result(emptyList(), false, "未找到图像帧")
            }
            return Result(delays, complete, if (complete) null else "GIF 尾部不完整")
        } catch (e: Exception) {
            return Result(emptyList(), false, e.message ?: "GIF 解析异常")
        }
    }

    /**
     * 跳过一段子块序列 (若干 "长度+数据", 以长度 0 结束)。
     * @return 越过结束字节后的位置; 数据残缺时返回数组末尾
     */
    private fun skipSubBlocks(bytes: ByteArray, start: Int): Int {
        var p = start
        while (p < bytes.size) {
            val n = bytes[p].toInt() and 0xFF
            p += 1
            if (n == 0) return p
            p += n
        }
        return p
    }
}
