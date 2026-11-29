package com.asurtr.cuso4__v1.glasses.voice

import android.content.Context
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest

/** 安装进度（字节级，供首启引导/诊断用；不含音频内容）。 */
data class VoiceInstallProgress(
    val copiedBytes: Long,
    val totalBytes: Long,
    val file: String,
) {
    val percent: Int
        get() = if (totalBytes <= 0) 0 else ((copiedBytes * 100) / totalBytes).toInt().coerceIn(0, 100)
}

/** 解压后的模型路径；引擎只接受这些绝对路径。 */
data class VoiceModelPaths(
    val kwsDir: File,
    val asrDir: File,
    val keywordsFile: File,
) {
    fun kws(name: String): File = File(kwsDir, name)
    fun asr(name: String): File = File(asrDir, name)

    fun requirePresent(): VoiceModelPaths {
        for (spec in listOf(VoiceModels.KWS, VoiceModels.ASR)) {
            val dir = if (spec.assetDir == VoiceModels.KWS_ASSET_DIR) kwsDir else asrDir
            for (asset in spec.files) {
                val f = File(dir, asset.assetName)
                require(f.isFile && f.length() == asset.bytes) {
                    "voice model missing/size mismatch: ${f.absolutePath}"
                }
            }
        }
        require(keywordsFile.isFile) { "keywords file missing: ${keywordsFile.absolutePath}" }
        return this
    }
}

/**
 * 把 `assets/voice/` 下的模型解压到 `filesDir/voice/`（仅首次/版本变化时）。
 *
 * 为什么不在 assets 里直接读：Sherpa-onnx/onnxruntime 需要**文件路径**；
 * APK 内 asset 是压缩的，且无法稳定取得可随机读的文件描述符。
 *
 * 代价：首启一次性写 ~83MiB（真机实测见集成记录），之后按 marker+文件大小跳过；
 * 因此 [prepare] 必须在后台线程调用，不要阻塞主线程。
 */
class VoiceAssetInstaller(private val context: Context) {

    private val root: File = File(context.filesDir, ROOT_DIR)
    private val kwsDir: File = File(root, "kws")
    private val asrDir: File = File(root, "asr")
    private val keywordsFile: File = File(kwsDir, KEYWORDS_FILE)

    /**
     * @param progress 可选进度回调；回调线程 = 调用线程。
     */
    @Synchronized
    fun prepare(progress: ((VoiceInstallProgress) -> Unit)? = null): VoiceModelPaths {
        val total = VoiceModels.KWS.totalBytes + VoiceModels.ASR.totalBytes
        var copied = 0L

        fun onCopied(name: String, size: Long) {
            copied += size
            progress?.invoke(VoiceInstallProgress(copied, total, name))
        }

        installModel(VoiceModels.KWS, kwsDir) { name, size -> onCopied(name, size) }
        installModel(VoiceModels.ASR, asrDir) { name, size -> onCopied(name, size) }

        // 关键字文件是生成物（不是模型），每次覆盖写，成本可忽略。
        VoiceKeywordSpec.writeKeywordsFile(keywordsFile)
        return VoiceModelPaths(kwsDir, asrDir, keywordsFile).requirePresent()
    }

    private fun installModel(
        spec: VoiceModelSpec,
        destDir: File,
        onCopied: (String, Long) -> Unit,
    ) {
        val marker = File(destDir, MARKER_FILE)
        val expectedMarker = markerText(spec)
        if (isUpToDate(destDir, marker, expectedMarker, spec.files)) return

        if (!destDir.exists() && !destDir.mkdirs()) {
            throw IllegalStateException("cannot create ${destDir.absolutePath}")
        }
        // 版本变化/半途失败：清掉本模型自己的文件再重装（不触碰其他目录）。
        for (asset in spec.files) {
            File(destDir, asset.assetName).delete()
            File(destDir, asset.assetName + PART_SUFFIX).delete()
        }
        marker.delete()

        for (asset in spec.files) {
            val assetPath = "${spec.assetDir}/${asset.assetName}"
            val target = File(destDir, asset.assetName)
            val part = File(destDir, asset.assetName + PART_SUFFIX)
            copyAsset(assetPath, part, asset.bytes)
            verifySha256(part, asset.sha256, assetPath)
            if (target.exists() && !target.delete()) {
                throw IllegalStateException("cannot replace ${target.absolutePath}")
            }
            if (!part.renameTo(target)) {
                throw IllegalStateException("cannot rename ${part.absolutePath}")
            }
            onCopied(asset.assetName, asset.bytes)
        }
        marker.writeText(expectedMarker, Charsets.UTF_8)
    }

    private fun copyAsset(assetPath: String, target: File, expectedBytes: Long) {
        context.assets.open(assetPath).use { input ->
            FileOutputStream(target).use { output ->
                val buf = ByteArray(COPY_BUFFER)
                var written = 0L
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    output.write(buf, 0, n)
                    written += n
                }
                output.fd.sync()
                if (written != expectedBytes) {
                    target.delete()
                    throw IllegalStateException(
                        "asset $assetPath size mismatch: $written != $expectedBytes",
                    )
                }
            }
        }
    }

    companion object {
        const val ROOT_DIR = "voice"
        const val KEYWORDS_FILE = "keywords.txt"
        const val MARKER_FILE = ".installed"
        const val PART_SUFFIX = ".part"
        const val INSTALLER_VERSION = 1
        private const val COPY_BUFFER = 256 * 1024

        /** marker 文本；模型/版本/总字节任一变化都会触发重装。 */
        fun markerText(spec: VoiceModelSpec): String = buildString {
            appendLine("installer=$INSTALLER_VERSION")
            appendLine("model=${spec.id}")
            appendLine("bytes=${spec.totalBytes}")
            appendLine("files=${spec.files.size}")
            spec.files.forEach { appendLine("${it.assetName}=${it.bytes}") }
        }

        /**
         * 纯函数（单测覆盖）：marker 完全匹配，且每个文件大小正确、无残留 .part。
         * 不在每次启动重算 sha256（82MB 太贵）；sha256 只在首次拷贝后校验一次。
         */
        fun isUpToDate(
            dir: File,
            marker: File,
            expectedMarker: String,
            assets: List<VoiceAsset>,
        ): Boolean {
            if (!dir.isDirectory || !marker.isFile) return false
            if (marker.readText(Charsets.UTF_8) != expectedMarker) return false
            for (asset in assets) {
                val f = File(dir, asset.assetName)
                if (!f.isFile || f.length() != asset.bytes) return false
                if (File(dir, asset.assetName + PART_SUFFIX).exists()) return false
            }
            return true
        }

        fun sha256(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buf = ByteArray(COPY_BUFFER)
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    digest.update(buf, 0, n)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }

        fun verifySha256(file: File, expected: String, label: String) {
            val actual = sha256(file)
            if (!actual.equals(expected, ignoreCase = true)) {
                file.delete()
                throw IllegalStateException("$label sha256 mismatch: $actual != $expected")
            }
        }
    }
}
