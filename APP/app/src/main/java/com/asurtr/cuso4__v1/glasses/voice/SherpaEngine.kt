package com.asurtr.cuso4__v1.glasses.voice

import android.content.Context
import java.io.Closeable
import java.io.File

/**
 * P5a 引擎门面：模型安装 + 按需创建 ASR/KWS。
 *
 * 不进 `GlassesSessionController`（P5a 与首页改造并行，避免冲突）；
 * P5b 在音频流服务里持有本类，Started 时 `prepare()` 一次，之后复用路径。
 *
 * 线程：`prepare()` 会解压 ~83MiB 模型，必须后台线程；`newAsr/newKws` 只做路径检查。
 */
class SherpaEngine(context: Context) : Closeable {

    private val appContext = context.applicationContext
    private val installer = VoiceAssetInstaller(appContext)
    private val diagnostics = VoiceDiagnostics(appContext)

    @Volatile
    private var installed: VoiceModelPaths? = null

    /**
     * 首次/版本变化时解压模型；已安装则只做 marker+size 检查（毫秒级）。
     * @throws IllegalStateException assets 缺失、体积/sha256 不匹配（构建事故，应尽早暴露）。
     */
    @Synchronized
    fun prepare(progress: ((VoiceInstallProgress) -> Unit)? = null): VoiceModelPaths {
        val existed = installed != null
        val start = System.nanoTime()
        val paths = installer.prepare(progress)
        val elapsedMs = (System.nanoTime() - start) / 1_000_000
        installed = paths
        diagnostics.logInstall(
            firstRun = !existed && elapsedMs > FAST_PATH_MS,
            bytes = VoiceModels.KWS.totalBytes + VoiceModels.ASR.totalBytes,
            elapsedMs = elapsedMs,
        )
        return paths
    }

    @Synchronized
    fun paths(): VoiceModelPaths = installed ?: prepare()

    fun newAsr(
        kind: VoiceAsrKind = VoiceModels.ASR_KIND,
        numThreads: Int = AsrEngine.DEFAULT_THREADS,
    ): AsrEngine {
        val p = paths().requirePresent()
        return AsrEngine(
            asrDir = p.asrDir,
            kind = kind,
            numThreads = numThreads,
            diagnostics = diagnostics,
        )
    }

    fun newKws(
        numThreads: Int = KwsDetector.DEFAULT_THREADS,
    ): KwsDetector {
        val p = paths().requirePresent()
        return KwsDetector(
            kwsDir = p.kwsDir,
            keywordsFile = p.keywordsFile,
            numThreads = numThreads,
            diagnostics = diagnostics,
        )
    }

    fun diagnostics(): VoiceDiagnostics = diagnostics

    /** 诊断报告（开发者模式）；不含音频/识别全文。 */
    fun writeReport(): File? = diagnostics.writeReport()

    /** 本类不缓存 native 引擎；调用方必须自行 close AsrEngine/KwsDetector。 */
    override fun close() {
        installed = null
    }

    companion object {
        private const val FAST_PATH_MS = 1_000
    }
}
