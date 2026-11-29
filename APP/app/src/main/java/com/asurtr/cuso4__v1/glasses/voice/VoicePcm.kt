package com.asurtr.cuso4__v1.glasses.voice

import java.io.File

/** 16-bit PCM 小端 ↔ float 样本（[-1, 1)）转换；纯 JVM，无 Android 依赖。 */
object VoicePcm {

    private const val SHORT_SCALE = 32768.0f

    fun shortsToFloats(samples: ShortArray): FloatArray =
        FloatArray(samples.size) { samples[it] / SHORT_SCALE }

    fun floatsToShorts(samples: FloatArray): ShortArray =
        ShortArray(samples.size) { i ->
            (samples[i] * SHORT_SCALE).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                .toShort()
        }

    /**
     * 眼镜音频流若以 ByteArray 交付（小端 PCM16），先用此函数转 short。
     * [length] 必须为偶数；奇数会忽略末尾 1 字节，避免把半样本喂给识别器。
     */
    fun bytesToShortsLe(bytes: ByteArray, length: Int = bytes.size): ShortArray {
        val n = minOf(length, bytes.size).coerceAtLeast(0) / 2
        return ShortArray(n) { i ->
            val lo = bytes[i * 2].toInt() and 0xFF
            val hi = bytes[i * 2 + 1].toInt()
            ((hi shl 8) or lo).toShort()
        }
    }

    fun shortsLeToBytes(samples: ShortArray): ByteArray {
        val out = ByteArray(samples.size * 2)
        for (i in samples.indices) {
            val v = samples[i].toInt()
            out[i * 2] = (v and 0xFF).toByte()
            out[i * 2 + 1] = ((v shr 8) and 0xFF).toByte()
        }
        return out
    }
}

/**
 * 最小 WAV 读取器（PCM16，单/双声道），用于冒烟测试与离线文件识别。
 * 生产主链路是内存 PCM，不依赖本类；它只解决“模型自带 test_wavs 怎么喂”。
 */
object VoiceWav {

    data class Pcm(
        val samples: FloatArray,
        val sampleRate: Int,
        val channels: Int,
    )

    fun read(file: File): Pcm = read(file.readBytes())

    fun read(bytes: ByteArray): Pcm {
        require(bytes.size >= 44) { "wav too short" }
        require(ascii(bytes, 0, 4) == "RIFF") { "not RIFF" }
        require(ascii(bytes, 8, 4) == "WAVE") { "not WAVE" }

        var format = 0
        var channels = 0
        var sampleRate = 0
        var bitsPerSample = 0
        var data: ByteArray? = null
        var pos = 12
        while (pos + 8 <= bytes.size) {
            val id = ascii(bytes, pos, 4)
            val size = le32(bytes, pos + 4)
            val body = pos + 8
            require(size >= 0 && body + size <= bytes.size) { "wav chunk '$id' overruns file" }
            when (id) {
                "fmt " -> {
                    require(size >= 16) { "fmt chunk too short" }
                    format = le16(bytes, body)
                    channels = le16(bytes, body + 2)
                    sampleRate = le32(bytes, body + 4)
                    bitsPerSample = le16(bytes, body + 14)
                }
                "data" -> data = bytes.copyOfRange(body, body + size)
            }
            pos = body + size + (size and 1) // chunks are word-aligned
        }

        require(format == 1) { "unsupported wav format=$format (only PCM16)" }
        require(channels == 1 || channels == 2) { "unsupported channels=$channels" }
        require(bitsPerSample == 16) { "unsupported bitsPerSample=$bitsPerSample" }
        require(sampleRate > 0) { "invalid sampleRate" }
        val payload = requireNotNull(data) { "no data chunk" }
        val frameBytes = channels * 2
        require(payload.size % frameBytes == 0) { "data chunk is not frame aligned" }
        val frames = payload.size / frameBytes

        val samples = FloatArray(frames)
        for (i in 0 until frames) {
            var acc = 0
            for (c in 0 until channels) {
                acc += le16(payload, i * frameBytes + c * 2)
            }
            val mixed = acc / channels
            samples[i] = mixed.toShort() / 32768.0f
        }
        return Pcm(samples, sampleRate, channels)
    }

    /** 测试/调试写 WAV 用；单声道 PCM16。 */
    fun encodePcm16(samples: FloatArray, sampleRate: Int): ByteArray {
        val pcm = VoicePcm.floatsToShorts(samples)
        val dataBytes = pcm.size * 2
        val out = ByteArray(44 + dataBytes)
        writeAscii(out, 0, "RIFF")
        writeLe32(out, 4, 36 + dataBytes)
        writeAscii(out, 8, "WAVE")
        writeAscii(out, 12, "fmt ")
        writeLe32(out, 16, 16)
        writeLe16(out, 20, 1)
        writeLe16(out, 22, 1)
        writeLe32(out, 24, sampleRate)
        writeLe32(out, 28, sampleRate * 2)
        writeLe16(out, 32, 2)
        writeLe16(out, 34, 16)
        writeAscii(out, 36, "data")
        writeLe32(out, 40, dataBytes)
        for (i in pcm.indices) {
            writeLe16(out, 44 + i * 2, pcm[i].toInt() and 0xFFFF)
        }
        return out
    }

    private fun ascii(bytes: ByteArray, offset: Int, size: Int): String =
        String(bytes, offset, size, Charsets.US_ASCII)

    private fun le16(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xFF) or ((bytes[offset + 1].toInt() and 0xFF) shl 8)

    private fun le32(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xFF) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 3].toInt() and 0xFF) shl 24)

    private fun writeAscii(bytes: ByteArray, offset: Int, text: String) {
        text.toByteArray(Charsets.US_ASCII).copyInto(bytes, offset)
    }

    private fun writeLe16(bytes: ByteArray, offset: Int, value: Int) {
        bytes[offset] = (value and 0xFF).toByte()
        bytes[offset + 1] = ((value shr 8) and 0xFF).toByte()
    }

    private fun writeLe32(bytes: ByteArray, offset: Int, value: Int) {
        bytes[offset] = (value and 0xFF).toByte()
        bytes[offset + 1] = ((value shr 8) and 0xFF).toByte()
        bytes[offset + 2] = ((value shr 16) and 0xFF).toByte()
        bytes[offset + 3] = ((value shr 24) and 0xFF).toByte()
    }
}
