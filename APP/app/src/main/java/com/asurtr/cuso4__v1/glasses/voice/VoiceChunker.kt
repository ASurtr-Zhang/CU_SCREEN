package com.asurtr.cuso4__v1.glasses.voice

/**
 * CXR-L `IAudioCallback.onAudioReceived(ByteArray)` 的**重切片器**（P5b）。
 *
 * 为什么需要它：
 *  · 眼镜音频流按字节回调，**块大小不受我们控制**（可能几百字节，也可能整秒）；
 *  · KWS/ASR 都按 16k/mono 的样本工作，流水线约定 **100 ms = 1600 samples** 一帧
 *    （[VoiceModels.RECOMMENDED_CHUNK_SAMPLES]）；
 *  · 回调块边界与样本边界无关，因此必须缓存**半个样本**（奇数字节）与不满一帧的尾巴。
 *
 * 全部纯 JVM（不碰 Android），输入是 PCM16 **小端**，输出是 [-1,1) 的 float 帧。
 */
class VoiceChunker(
    private val frameSamples: Int = VoiceModels.RECOMMENDED_CHUNK_SAMPLES,
) {

    init {
        require(frameSamples > 0) { "frameSamples must be > 0" }
    }

    private val buffer = ShortArray(frameSamples)
    private var filled = 0

    /** 上一块留下的半个样本（低字节）；-1 = 没有。 */
    private var carryByte = -1

    /** 已产出的完整帧数（诊断/测试用；工作线程写、主线程读）。 */
    @Volatile
    var frames: Long = 0L
        private set

    /** 因入参长度越界被忽略的字节数（防御性计数，正常恒为 0）。 */
    var droppedBytes: Long = 0L
        private set

    fun reset() {
        filled = 0
        carryByte = -1
        frames = 0L
        droppedBytes = 0L
    }

    /**
     * 喂入一块 PCM16 小端字节，返回本次凑满的 100 ms 帧（可能是 0 个或多个）。
     *
     * [length] 允许小于 `bytes.size`（回调复用了缓冲区时按实际长度切）；
     * 奇数长度不会丢样本，最后 1 字节会与下一块的首字节拼成一个样本。
     */
    fun accept(bytes: ByteArray, length: Int = bytes.size): List<FloatArray> {
        val n = minOf(length, bytes.size).coerceAtLeast(0)
        if (length > bytes.size) droppedBytes += (length - bytes.size).toLong()
        if (n == 0) return emptyList()

        val out = ArrayList<FloatArray>(n / (frameSamples * 2) + 1)
        var i = 0

        if (carryByte >= 0) {
            val value = ((bytes[0].toInt() shl 8) or carryByte).toShort()
            carryByte = -1
            push(value, out)
            i = 1
        }

        while (i + 1 < n) {
            val lo = bytes[i].toInt() and 0xFF
            val hi = bytes[i + 1].toInt()
            push(((hi shl 8) or lo).toShort(), out)
            i += 2
        }

        if (i < n) carryByte = bytes[i].toInt() and 0xFF
        return out
    }

    private fun push(sample: Short, out: MutableList<FloatArray>) {
        buffer[filled++] = sample
        if (filled < frameSamples) return
        val frame = VoicePcm.shortsToFloats(buffer)
        filled = 0
        frames += 1
        out += frame
    }
}
