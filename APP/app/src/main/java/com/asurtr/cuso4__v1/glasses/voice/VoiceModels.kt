package com.asurtr.cuso4__v1.glasses.voice

/**
 * 语音 P5a：Sherpa-onnx 模型清单（单一事实来源）。
 *
 * 约束（DESIGN_眼镜集成_V2 附录 E）：
 *  - 唤醒词固定为“紫铜紫铜”，KWS 模型按拼音 tokens 构造关键字；
 *  - ASR 准确率优先，模型随 APK 打包，首启解压到私有目录，不联网；
 *  - 音频只在内存处理，诊断不落 PCM/识别全文。
 *
 * 打包选择（P5a 实测见 `_audit/VOICE_P5A_集成记录.md`）：
 *  - KWS：kws-zipformer-wenetspeech-3.3M-2024-01-01-mobile（int8，约 4.5MiB）；
 *  - ASR：paraformer-zh-small-2024-03-09 int8（约 78MiB），
 *    比对见文档 §5：干净/10dB 与 SenseVoice 基本持平，0dB 略逊但体积 1/3；
 *    SenseVoice int8（228MiB）留作可切换候选，因单文件超过 GitHub 100MB 限制未入库。
 */
enum class VoiceAsrKind(val modelType: String, val displayName: String) {
    /** 非流式 Paraformer，中英混说；当前打包型号。 */
    PARAFORMER("paraformer", "paraformer-zh-small int8"),

    /** 非流式 SenseVoice，标点/ITN/抗噪更好；需要另行放入 assets 才能启用。 */
    SENSE_VOICE("sense_voice", "sense-voice int8"),
}

/** 一个随 APK 打包的模型文件。bytes/sha256 用于首启解压后的完整性校验。 */
data class VoiceAsset(
    val assetName: String,
    val bytes: Long,
    val sha256: String,
)

/** 一个模型的完整描述；assetDir 相对 `assets/`。 */
data class VoiceModelSpec(
    val id: String,
    val assetDir: String,
    val files: List<VoiceAsset>,
    val sourceUrl: String,
    val archiveBytes: Long,
    val archiveSha256: String,
    val license: String,
) {
    val totalBytes: Long get() = files.sumOf { it.bytes }

    fun assetPath(assetName: String): String = "$assetDir/$assetName"
}

object VoiceModels {

    /** 设计定稿唤醒词（KWS 关键词 / 屏显文案均以此为准）。 */
    const val WAKE_PHRASE = "紫铜紫铜"

    const val SAMPLE_RATE = 16_000
    const val FEATURE_DIM = 80

    /** 录音/识别推荐分片：100ms（1600 samples @16k）。P5b 音频流直接复用。 */
    const val RECOMMENDED_CHUNK_SAMPLES = 1_600

    const val KWS_ASSET_DIR = "voice/kws"
    const val ASR_ASSET_DIR = "voice/asr"

    /**
     * KWS 模型必须用 zipformer2 解码器；用默认 `zipformer` 会在加载时报
     * `'attention_dims' does not exist in the metadata`（P5a 实测）。
     */
    const val KWS_MODEL_TYPE = "zipformer2"

    private const val KWS_ENCODER = "encoder-epoch-12-avg-2-chunk-16-left-64.int8.onnx"
    private const val KWS_DECODER = "decoder-epoch-12-avg-2-chunk-16-left-64.onnx"
    private const val KWS_JOINER = "joiner-epoch-12-avg-2-chunk-16-left-64.int8.onnx"

    val KWS: VoiceModelSpec = VoiceModelSpec(
        id = "sherpa-onnx-kws-zipformer-wenetspeech-3.3M-2024-01-01-mobile",
        assetDir = KWS_ASSET_DIR,
        files = listOf(
            VoiceAsset(
                KWS_ENCODER,
                3_990_821,
                "4ded45b30961270f2a9a64bede4569b324c36d4f3a772c1b35bb70a244150675",
            ),
            VoiceAsset(
                KWS_DECODER,
                675_349,
                "fb581d6734511676e246e0dff2fea01b31b0913176cb3ca64576dbab0a177774",
            ),
            VoiceAsset(
                KWS_JOINER,
                65_242,
                "f79760052b87239e325f0567c752ad3130b30d92effb847d4307743c20c59a24",
            ),
            VoiceAsset(
                "tokens.txt",
                1_627,
                "72316508d9119696145abc6f1f8cdc46287535c34e5ce7e595f845cb1499cf2e",
            ),
        ),
        sourceUrl = "https://github.com/k2-fsa/sherpa-onnx/releases/download/kws-models/" +
            "sherpa-onnx-kws-zipformer-wenetspeech-3.3M-2024-01-01-mobile.tar.bz2",
        archiveBytes = 15_292_881,
        archiveSha256 = "b812a043aef628a6915f89cb9a94e55f8e87e89ff904b516f822d7e0a3e6de2b",
        license = "Apache-2.0（模型卡）",
    )

    val ASR: VoiceModelSpec = VoiceModelSpec(
        id = "sherpa-onnx-paraformer-zh-small-2024-03-09",
        assetDir = ASR_ASSET_DIR,
        files = listOf(
            VoiceAsset(
                "model.int8.onnx",
                81_828_675,
                "3ef6c19369b912f7caf3cef8e545c5ccd1a33d9d7ec792a46668dc41c4b229ec",
            ),
            VoiceAsset(
                "tokens.txt",
                75_352,
                "4b2d964e18b9cf139b473003b6698fb2ed9a2a5ec55b93daa677b28f578897aa",
            ),
        ),
        sourceUrl = "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/" +
            "sherpa-onnx-paraformer-zh-small-2024-03-09.tar.bz2",
        archiveBytes = 77_920_048,
        archiveSha256 = "da92b3db5218c5be53aad53e57d1b6e63e7fc98a0e054fbdd6dbe18e9c6b1450",
        license = "Apache-2.0（ModelScope crazyant/paraformer，见模型 README）",
    )

    /** 当前打包的 ASR 型号；切换 SenseVoice 只需换 assets 并改这里（见文档 §5）。 */
    val ASR_KIND: VoiceAsrKind = VoiceAsrKind.PARAFORMER

    /** 未打包、仅评估过的候选（报告用，不在 assets）。 */
    object EvaluatedCandidates {
        const val SENSE_VOICE_ID = "sherpa-onnx-sense-voice-zh-en-ja-ko-yue-int8-2024-07-17"
        const val SENSE_VOICE_ARCHIVE_BYTES = 163_002_883L
        const val SENSE_VOICE_ARCHIVE_SHA256 =
            "7d1efa2138a65b0b488df37f8b89e3d91a60676e416f515b952358d83dfd347e"
        const val SENSE_VOICE_MODEL_BYTES = 239_233_841L
        const val STREAMING_14M_ARCHIVE_BYTES = 74_004_050L
        const val STREAMING_14M_ARCHIVE_SHA256 =
            "2cbd71b640d9c37d3784f29367333a4577b0398b62e9deeed418170b081cba8b"
    }

    fun kwsFile(name: String): VoiceAsset = KWS.files.first { it.assetName == name }

    fun asrFile(name: String): VoiceAsset = ASR.files.first { it.assetName == name }
}
