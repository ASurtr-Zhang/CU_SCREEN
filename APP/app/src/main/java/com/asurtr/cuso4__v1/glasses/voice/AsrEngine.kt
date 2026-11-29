package com.asurtr.cuso4__v1.glasses.voice

import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineParaformerModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineSenseVoiceModelConfig
import java.io.Closeable
import java.io.File

/** 整句识别结果；不把识别文本写日志（Engine 只把 textLen 交给诊断）。 */
data class AsrResult(
    val text: String,
    val language: String?,
    val emotion: String?,
    val event: String?,
    val audioMs: Long,
    val decodeMs: Long,
)

/**
 * 非流式整句识别（P5a：唤醒后一句命令）。
 *
 * - PCM 固定 16k/mono/float（CXR-L 原始流直接对应）；
 * - 模型来自 [VoiceModelPaths]（首启由 [VoiceAssetInstaller] 解压）；
 * - 模型以**绝对路径**加载，必须给 Sherpa 构造函数传 `null` AssetManager，
 *   否则 native 会拒绝绝对路径并直接 abort（P5a 真机首跑踩到，见集成记录 §7）；
 * - 一个实例内部串行调用（`@Synchronized`），不要跨线程并发识别；
 * - [close] 必须调用（native 内存较大）。
 */
class AsrEngine(
    private val asrDir: File,
    private val kind: VoiceAsrKind = VoiceModels.ASR_KIND,
    private val numThreads: Int = DEFAULT_THREADS,
    private val diagnostics: VoiceDiagnostics? = null,
) : Closeable {

    @Volatile
    private var recognizer: OfflineRecognizer? = null

    /** 显式预热（首句不再包含模型加载耗时）。 */
    @Synchronized
    fun ensureLoaded() {
        if (recognizer == null) {
            val cfg = buildConfig(kind, asrDir, numThreads)
            recognizer = OfflineRecognizer(null, cfg)
        }
    }

    /** @throws IllegalArgumentException 非 16k 或空音频。 */
    @Synchronized
    fun recognize(samples: FloatArray, sampleRate: Int = VoiceModels.SAMPLE_RATE): AsrResult {
        require(sampleRate == VoiceModels.SAMPLE_RATE) {
            "AsrEngine expects 16k PCM, got $sampleRate"
        }
        require(samples.isNotEmpty()) { "empty audio" }
        val loadStart = System.nanoTime()
        ensureLoaded()
        val loaded = requireNotNull(recognizer)
        val loadMs = (System.nanoTime() - loadStart) / 1_000_000

        val audioMs = samples.size * 1000L / sampleRate
        val start = System.nanoTime()
        val stream = loaded.createStream()
        try {
            stream.acceptWaveform(samples, sampleRate)
            loaded.decode(stream)
            val result = loaded.getResult(stream)
            val decodeMs = (System.nanoTime() - start) / 1_000_000
            val out = AsrResult(
                text = result.text,
                language = result.lang,
                emotion = result.emotion,
                event = result.event,
                audioMs = audioMs,
                decodeMs = decodeMs,
            )
            diagnostics?.logAsr(kind, out.text.length, audioMs, loadMs, decodeMs)
            return out
        } finally {
            stream.release()
        }
    }

    fun recognizeWav(file: File): AsrResult {
        val wav = VoiceWav.read(file)
        return recognize(wav.samples, wav.sampleRate)
    }

    fun recognizePcm16(samples: ShortArray): AsrResult =
        recognize(VoicePcm.shortsToFloats(samples), VoiceModels.SAMPLE_RATE)

    @Synchronized
    override fun close() {
        runCatching { recognizer?.release() }
        recognizer = null
    }

    companion object {
        /** 2 线程：手机 CPU 足够，兼顾发热/功耗；P5b 压测后可调。 */
        const val DEFAULT_THREADS = 2

        /** 纯配置构造（Kotlin API）；单测可在 JVM 侧检查映射，不触发 native。 */
        fun buildConfig(
            kind: VoiceAsrKind,
            asrDir: File,
            numThreads: Int = DEFAULT_THREADS,
        ): OfflineRecognizerConfig {
            val tokens = File(asrDir, "tokens.txt").absolutePath
            val model = File(asrDir, "model.int8.onnx").absolutePath
            val modelConfig = when (kind) {
                VoiceAsrKind.PARAFORMER -> OfflineModelConfig(
                    paraformer = OfflineParaformerModelConfig(model = model),
                    tokens = tokens,
                    numThreads = numThreads,
                    debug = false,
                    provider = "cpu",
                    modelType = kind.modelType,
                )
                VoiceAsrKind.SENSE_VOICE -> OfflineModelConfig(
                    senseVoice = OfflineSenseVoiceModelConfig(
                        model = model,
                        language = "zh",
                        useInverseTextNormalization = true,
                    ),
                    tokens = tokens,
                    numThreads = numThreads,
                    debug = false,
                    provider = "cpu",
                    modelType = kind.modelType,
                )
            }
            return OfflineRecognizerConfig(
                featConfig = FeatureConfig(
                    sampleRate = VoiceModels.SAMPLE_RATE,
                    featureDim = VoiceModels.FEATURE_DIM,
                ),
                modelConfig = modelConfig,
                decodingMethod = "greedy_search",
            )
        }
    }
}
