package com.asurtr.cuso4__v1.glasses.voice

import android.content.Context
import com.asurtr.cuso4__v1.glasses.GlassesVoicePort
import com.asurtr.cuso4__v1.glasses.GlassesVoiceStatus
import com.asurtr.cuso4__v1.glasses.VoiceCommandFailure
import java.io.Closeable
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * 常听管线的**生产实现**（P5b）：把 CXR-L 的音频字节变成 KWS/ASR 事件。
 *
 * 线程模型（只有一条工作线程，天然串行，无需锁）：
 * ```
 * CXR-L 回调线程 ──onAudio(拷贝字节)──► glasses-voice 单线程
 *    → VoiceChunker（100 ms 帧）→ VoicePipeline → KwsDetector / AsrEngine
 *    → Listener（控制器再 post 回主线程）
 * ```
 * 为什么不在回调线程里直接跑 KWS：`onAudioReceived` 是 SDK 的实时线程，阻塞它会拖慢整条链路
 * （甚至丢帧）；ASR 一次解码几十到几百 ms，必须离开回调线程。
 *
 * 隐私（附录 E §6，硬约束）：
 *  · 音频只在 `byte[]`/`float[]` 里流转，**不落盘、不写日志、不进诊断**；
 *  · 诊断只记字节数、帧数、命中次数、文本长度与耗时；
 *  · 常听总开关关闭 ⇒ [stop] + `close()` native 引擎，之后 [start] 直接返回。
 */
class GlassesVoiceInput(
    context: Context,
    private val diagnostics: VoiceDiagnostics = VoiceDiagnostics(context.applicationContext),
    private val engineFactory: () -> SherpaEngine = { SherpaEngine(context.applicationContext) },
) : GlassesVoicePort, Closeable {

    private val chunker = VoiceChunker()
    private val pipeline = VoicePipeline()

    private val executor: ExecutorService =
        Executors.newSingleThreadExecutor { runnable -> Thread(runnable, THREAD_NAME) }

    @Volatile
    private var listener: GlassesVoicePort.Listener? = null

    @Volatile
    private var enabled = true

    @Volatile
    private var running = false

    @Volatile
    private var closed = false

    // 以下字段只在工作线程写、任意线程读（只读快照）
    @Volatile
    private var engineReady = false

    @Volatile
    private var lastError: String? = null

    @Volatile
    private var lastTextLen = 0

    @Volatile
    private var lastDecodeMs = 0L

    @Volatile
    private var kwsHits = 0

    @Volatile
    private var commands = 0

    private val audioBytes = AtomicLong()
    private val started = AtomicBoolean(false)

    private var engine: SherpaEngine? = null
    private var kws: KwsDetector? = null
    private var asr: AsrEngine? = null

    override fun setListener(listener: GlassesVoicePort.Listener?) {
        this.listener = listener
    }

    override fun isEnabled(): Boolean = enabled

    override fun setEnabled(enabled: Boolean) {
        this.enabled = enabled
        if (!enabled) stop()
        publish()
    }

    override fun start() {
        if (closed || !enabled) return
        if (running) return
        running = true
        started.set(true)
        executor.execute { startInternal() }
    }

    override fun stop() {
        if (!running && !started.get()) return
        running = false
        started.set(false)
        executor.execute { stopInternal() }
    }

    override fun onAudio(bytes: ByteArray) {
        if (!running || !enabled || bytes.isEmpty()) return
        audioBytes.addAndGet(bytes.size.toLong())
        // SDK 可能复用回调缓冲区 ⇒ 必须拷贝后再异步处理
        val copy = bytes.copyOf()
        executor.execute { processAudio(copy) }
    }

    override fun status(): GlassesVoiceStatus = GlassesVoiceStatus(
        enabled = enabled,
        state = pipeline.state,
        audioBytes = audioBytes.get(),
        frames = chunker.frames,
        kwsHits = kwsHits,
        commands = commands,
        timeouts = pipeline.timeouts,
        lastTextLen = lastTextLen,
        lastDecodeMs = lastDecodeMs,
        engineReady = engineReady,
        lastError = lastError,
    )

    override fun close() {
        if (closed) return
        running = false
        started.set(false)
        closed = true
        // 先让已排队的 stopInternal 跑完（释放 native），再关线程池
        runCatching { executor.execute { stopInternal() } }
        runCatching { executor.shutdown() }
    }

    // ── 工作线程 ──────────────────────────────────────────────────────────

    private fun startInternal() {
        if (!running) return
        val startNs = System.nanoTime()
        try {
            val e = engine ?: engineFactory().also { engine = it }
            e.prepare()
            kws = e.newKws().also { it.ensureLoaded() }
            asr = e.newAsr()
            pipeline.onSessionStart()
            chunker.reset()
            engineReady = true
            lastError = null
            diagnostics.log("pipeline start prepareMs=${(System.nanoTime() - startNs) / 1_000_000}")
        } catch (t: Throwable) {
            engineReady = false
            lastError = "prepare:${t.javaClass.simpleName}"
            diagnostics.logError("pipeline_start", t)
            publish()
            return
        }
        publish()
        // ASR 预热放在 KWS 就绪之后：音频在队列里等，不会丢；首句命令不再付加载时间。
        runCatching {
            val warmStart = System.nanoTime()
            asr?.ensureLoaded()
            diagnostics.log("asr warmupMs=${(System.nanoTime() - warmStart) / 1_000_000}")
        }.onFailure { recordError("asr_warmup", it) }
        publish()
    }

    private fun stopInternal() {
        pipeline.onSessionStop()
        engineReady = false
        runCatching { kws?.close() }
        runCatching { asr?.close() }
        kws = null
        asr = null
        chunker.reset()
        diagnostics.log("pipeline stop")
        publish()
    }

    private fun processAudio(bytes: ByteArray) {
        if (!running || !enabled) return
        val frames = runCatching { chunker.accept(bytes) }
            .onFailure { recordError("chunk", it) }
            .getOrDefault(emptyList())
        for (frame in frames) {
            val plan = pipeline.onAudioFrame(frame, System.currentTimeMillis())
            if (plan.feedKws) {
                val detector = kws ?: continue
                val hits = runCatching { detector.accept(frame) }
                    .onFailure { recordError("kws", it) }
                    .getOrDefault(emptyList())
                if (hits.isNotEmpty()) handleKwsHit(hits.first())
            }
            plan.events.forEach { handleEvent(it) }
        }
        // 不在这里 publish：100 ms 一帧，推 LiveData 太吵；卡片刷新由控制器的 1 Hz tick 拉取。
    }

    private fun handleKwsHit(hit: KwsHit) {
        val events = pipeline.onKwsHit(System.currentTimeMillis())
        if (events.isEmpty()) return
        kwsHits += 1
        diagnostics.log("wake hit=${hit.keyword}")
        notifyListener { it.onWake() }
        publish()
    }

    private fun handleEvent(event: VoiceEvent) {
        when (event) {
            VoiceEvent.Wake -> Unit // 已在 handleKwsHit 里通知

            VoiceEvent.SpeechStarted -> diagnostics.log("command speech started")

            is VoiceEvent.CommandReady -> {
                val decodeStart = System.nanoTime()
                val result = runCatching {
                    val recognizer = asr ?: error("asr not ready")
                    recognizer.recognize(event.samples, VoiceModels.SAMPLE_RATE)
                }.onFailure { recordError("asr", it) }.getOrNull()
                val decodeMs = (System.nanoTime() - decodeStart) / 1_000_000
                pipeline.onAsrDone(System.currentTimeMillis())
                if (result == null) {
                    diagnostics.log("command error decodeMs=$decodeMs reason=${event.reason.name}")
                    notifyListener { it.onCommandFailed(VoiceCommandFailure.ERROR) }
                    publish()
                    return
                }
                if (result.text.isBlank()) {
                    diagnostics.log("command empty decodeMs=$decodeMs reason=${event.reason.name}")
                    notifyListener { it.onCommandFailed(VoiceCommandFailure.NO_TEXT) }
                    publish()
                    return
                }
                commands += 1
                lastTextLen = result.text.length
                lastDecodeMs = decodeMs
                // 只把文本交给内存回调（P5c），日志里永远只有长度
                diagnostics.log(
                    "command textLen=${result.text.length} decodeMs=$decodeMs " +
                        "audioMs=${result.audioMs} reason=${event.reason.name}",
                )
                notifyListener { it.onCommand(result.text, decodeMs) }
                publish()
            }

            VoiceEvent.CommandTimeout -> {
                diagnostics.log("command timeout -> listening")
                // 唤醒后 10 s 没说话：屏上/手机都要给“识别失败，请重试”
                notifyListener { it.onCommandFailed(VoiceCommandFailure.TIMEOUT) }
                publish()
            }

            VoiceEvent.NoiseDiscarded -> {
                diagnostics.log("command noise discarded -> listening")
                publish()
            }
        }
    }

    private fun recordError(stage: String, error: Throwable) {
        lastError = "$stage:${error.javaClass.simpleName}"
        diagnostics.logError(stage, error)
    }

    private fun publish() {
        val snapshot = status()
        listener?.onStateChanged(snapshot)
    }

    private inline fun notifyListener(crossinline block: (GlassesVoicePort.Listener) -> Unit) {
        val target = listener ?: return
        runCatching { block(target) }.onFailure { recordError("listener", it) }
    }

    companion object {
        private const val THREAD_NAME = "glasses-voice"
    }
}
