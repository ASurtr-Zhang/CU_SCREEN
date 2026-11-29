package com.asurtr.cuso4__v1.glasses.voice

import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.KeywordSpotter
import com.k2fsa.sherpa.onnx.KeywordSpotterConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineStream
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import java.io.Closeable
import java.io.File

/** 一次 KWS 命中。 */
data class KwsHit(
    val keyword: String,
    val tokens: List<String>,
    val timestampSec: Float,
)

/**
 * 流式关键词检测（“紫铜紫铜”）。
 *
 * 用法（P5b）：
 * ```
 * val kws = engine.newKws()
 * while (listening) {
 *   val pcm: FloatArray = ... // 100ms @16k
 *   kws.accept(pcm).forEach { hit -> enterCommandMode(hit.keyword) }
 * }
 * ```
 *
 * 注意：
 *  - 模型必须用 `zipformer2`，否则加载报
 *    `'attention_dims' does not exist in the metadata`；
 *  - 模型用绝对路径加载，Sherpa 构造函数必须传 `null` AssetManager；
 *  - 命中后本类会 reset，之后不要把同一块 PCM 再喂第二次
 *    （P5b 命中即切到 ASR，KWS 暂停）。
 */
class KwsDetector(
    private val kwsDir: File,
    private val keywordsFile: File,
    private val numThreads: Int = DEFAULT_THREADS,
    private val diagnostics: VoiceDiagnostics? = null,
) : Closeable {

    @Volatile
    private var spotter: KeywordSpotter? = null

    private var stream: OnlineStream? = null
    private var fedSamples: Long = 0

    @Synchronized
    fun ensureLoaded() {
        if (spotter != null) return
        val k = KeywordSpotter(null, buildConfig(kwsDir, keywordsFile, numThreads))
        spotter = k
        stream = k.createStream()
    }

    /** 喂 16k mono float PCM（建议 100ms=1600 samples）；返回本块命中的关键词。 */
    @Synchronized
    fun accept(
        samples: FloatArray,
        sampleRate: Int = VoiceModels.SAMPLE_RATE,
    ): List<KwsHit> {
        require(sampleRate == VoiceModels.SAMPLE_RATE) {
            "KwsDetector expects 16k PCM, got $sampleRate"
        }
        if (samples.isEmpty()) return emptyList()
        ensureLoaded()
        val k = requireNotNull(spotter)
        val s = requireNotNull(stream)

        s.acceptWaveform(samples, sampleRate)
        while (k.isReady(s)) k.decode(s)
        val result = k.getResult(s)
        fedSamples += samples.size
        val keyword = result.keyword
        if (keyword.isNullOrEmpty()) return emptyList()

        val hit = KwsHit(
            keyword = keyword,
            tokens = result.tokens?.toList() ?: emptyList(),
            timestampSec = result.timestamps?.firstOrNull()
                ?: (fedSamples.toFloat() / sampleRate),
        )
        diagnostics?.logKws(hit.keyword, (fedSamples * 1000L) / sampleRate)
        // 命中即复位，避免同一段音频重复触发；P5b 随后切到整句 ASR。
        k.reset(s)
        fedSamples = 0
        return listOf(hit)
    }

    fun acceptPcm16(samples: ShortArray): List<KwsHit> =
        accept(VoicePcm.shortsToFloats(samples), VoiceModels.SAMPLE_RATE)

    @Synchronized
    fun reset() {
        val k = spotter ?: return
        val s = stream ?: return
        k.reset(s)
        fedSamples = 0
    }

    @Synchronized
    override fun close() {
        runCatching { stream?.release() }
        stream = null
        runCatching { spotter?.release() }
        spotter = null
        fedSamples = 0
    }

    companion object {
        const val DEFAULT_THREADS = 2
        const val MAX_ACTIVE_PATHS = 4
        const val KEYWORDS_SCORE = 1.0f
        const val KEYWORDS_THRESHOLD = 0.25f
        const val NUM_TRAILING_BLANKS = 2

        /** 与模型自带 mobile 包的 int8 文件名保持一致（assets 内同名）。 */
        const val KWS_ENCODER = "encoder-epoch-12-avg-2-chunk-16-left-64.int8.onnx"
        const val KWS_DECODER = "decoder-epoch-12-avg-2-chunk-16-left-64.onnx"
        const val KWS_JOINER = "joiner-epoch-12-avg-2-chunk-16-left-64.int8.onnx"

        /** 纯配置构造（JVM 单测可断言 modelType=zipformer2，避免退回旧 zipformer）。 */
        fun buildConfig(
            kwsDir: File,
            keywordsFile: File,
            numThreads: Int = DEFAULT_THREADS,
        ): KeywordSpotterConfig = KeywordSpotterConfig(
            featConfig = FeatureConfig(
                sampleRate = VoiceModels.SAMPLE_RATE,
                featureDim = VoiceModels.FEATURE_DIM,
            ),
            modelConfig = OnlineModelConfig(
                transducer = OnlineTransducerModelConfig(
                    encoder = File(kwsDir, KWS_ENCODER).absolutePath,
                    decoder = File(kwsDir, KWS_DECODER).absolutePath,
                    joiner = File(kwsDir, KWS_JOINER).absolutePath,
                ),
                tokens = File(kwsDir, "tokens.txt").absolutePath,
                numThreads = numThreads,
                debug = false,
                provider = "cpu",
                modelType = VoiceModels.KWS_MODEL_TYPE,
            ),
            maxActivePaths = MAX_ACTIVE_PATHS,
            keywordsFile = keywordsFile.absolutePath,
            keywordsScore = KEYWORDS_SCORE,
            keywordsThreshold = KEYWORDS_THRESHOLD,
            numTrailingBlanks = NUM_TRAILING_BLANKS,
        )
    }
}
