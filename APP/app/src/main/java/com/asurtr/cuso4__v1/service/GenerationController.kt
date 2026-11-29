package com.asurtr.cuso4__v1.service

import android.app.Application
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import com.asurtr.cuso4__v1.util.CuFileGenerator
import com.asurtr.cuso4__v1.util.GenerationPulse
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * **生成的宿主**（P4）—— 让"生成"这件事**不绑在界面上**。
 *
 * ## 为什么要有它
 * 生成一份 `.cu` 是几十秒到几分钟的长活。以前它跑在 `viewModelScope` 里：
 *  · 用户切页/转屏能活（ViewModel 还在），但**划掉后台、Activity 被销毁**就跟着没了；
 *  · 期间系统一紧张就可能把后台进程连同生成一起杀掉；
 *  · 界面也没法在"重新进入页面"后接着显示进度（状态在死掉的 ViewModel 里）。
 *
 * 现在生成跑在**应用级作用域**（[scope]）里，界面只是"观察者"：
 * 离开页面、重建 Activity、甚至划掉任务再进来，都能看到同一个任务的进度与结果。
 * 同时由 [GenerationService] 挂一个前台通知把进程保住（并允许从通知栏取消）。
 *
 * ## 职责边界
 *  · **这里**只负责：单飞（同一时刻只有一个任务）、状态发布、取消、通知联动、耗时统计;
 *  · **业务**（用哪个通路、参数、落盘后的收尾）仍由调用方通过 [start] 传进来的
 *    [Work] 完成 —— ViewModel 把自己的生成体包成 lambda 交给它即可, 不重复任何口径。
 */
object GenerationController {

    /**
     * 生成任务的**归属**（P2 R1 / V2 §0-7）。
     *
     * 为什么必须分家：生成控制器是应用级单飞，结果只带 `runId`。手机图片队列与眼镜
     * （P3 单张直生）都会观察同一个 `result`；没有 owner 时，眼镜任务的成功结果会被
     * `ImageQueueViewModel` 当成自己的结果消费，反过来队列换素材也会取消眼镜任务。
     */
    enum class Owner {
        /** 图片页队列（`ImageQueueViewModel.generateCuFile()`）。 */
        PHONE_QUEUE,

        /** 眼镜触发的单张直生（P3；P2 只把通道和测试准备好）。 */
        GLASSES_SINGLE,
    }

    /**
     * 归属判定的**纯函数**（单测直接钉边界；控制器/ViewModel 都调它，避免两处各写一套）。
     */
    object Ownership {
        /** 已有任务在跑时，只有**同一归属**才能顶替；别的归属必须等（返回 false）。 */
        fun mayStart(running: Boolean, activeOwner: Owner, requested: Owner): Boolean =
            !running || activeOwner == requested

        /** 结果消费者只接受自己归属的结局。 */
        fun accepts(outcomeOwner: Owner, consumer: Owner): Boolean =
            outcomeOwner == consumer
    }

    /** 一次生成要干的事：给"进度回调"，返回生成结果。取消请抛 [CancellationException]。 */
    fun interface Work {
        suspend fun run(onProgress: (Int) -> Unit): CuFileGenerator.CuGenerationResult
    }

    /** 界面要显示的任务状态（`running=false` 时其余字段无意义） */
    data class State(
        val running: Boolean = false,
        /** 0..100（口径见 `CuFileGenerator.Progress`） */
        val percent: Int = 0,
        /** 通知栏与界面共用的一句话（例如 "正在生成视频 .cu"） */
        val label: String = "",
        /** 本次任务的编号（界面据此忽略旧任务的滞后回调） */
        val runId: Int = 0,
        /** 已开始多久（ms；`running=false` 时为 0） */
        val elapsedMs: Long = 0L,
        /** P2：这次任务属于谁（旧调用点默认手机队列，行为不变） */
        val owner: Owner = Owner.PHONE_QUEUE,
        /** 当前阶段名（V5.0.1；开发者模式/诊断用，见 `GenerationPulse`） */
        val stage: String = "",
    )

    /**
     * 一次任务的结局（带任务号）。
     *
     * **为什么必须带任务号**：`LiveData` 的投递与"任务被顶替"不同步 —— 旧任务的结局可能在
     * 新任务开跑之后才送到界面。界面按 [currentRunId] 一比就能丢掉它；否则旧结局会以
     * "生成成功"的名义去 `keepOnlyGenerated`，把**新任务正在写的产物删掉**（V4.9.13 报障的同一类根因，
     * 那时靠 ViewModel 自己的任务号挡，P4 起任务号在控制器这里，必须一起带出来）。
     */
    data class Outcome(
        val runId: Int,
        val result: CuFileGenerator.CuGenerationResult?,
        /** P2：结局的归属（消费者必须先按它过滤，再按 runId 过滤）。 */
        val owner: Owner = Owner.PHONE_QUEUE,
    )

    /** 应用级作用域：**不随界面销毁**（这是"退后台继续"的关键） */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /**
     * ⚠ **所有 LiveData 写入一律走 `postValue`**：生成体跑在 [scope]（后台线程）,
     * 而 `MutableLiveData.setValue` 只能在主线程调用（后台调用直接抛
     * `IllegalStateException: Cannot invoke setValue on a background thread`）。
     * 收尾恰恰发生在后台线程 ⇒ 若这里图省事用 `setValue`, **每次生成结束都会崩**。
     */
    private val _state = MutableLiveData(State())
    val state: LiveData<State> = _state

    private val _result = MutableLiveData<Outcome?>(null)

    /** 完成事件（成功/失败都从这里出；界面按任务号过滤后调 [consumeResult]） */
    val result: LiveData<Outcome?> = _result

    /** 当前任务句柄（主线程 start/cancel 写、后台收尾写、主线程 isRunning 读 ⇒ volatile） */
    @Volatile
    private var job: Job? = null

    @Volatile
    private var runId = 0

    @Volatile
    private var startedAt = 0L

    /** 看门狗协程（每次任务一个；收尾/取消时关掉） */
    @Volatile
    private var watchdog: Job? = null

    /** 当前（或最近一次）任务的归属；`job == null` 时保留最后一次值，便于诊断/测试。 */
    @Volatile
    private var ownerNow: Owner = Owner.PHONE_QUEUE

    /** 当前任务的编号（界面用它判断"这条状态/结局还算不算数"） */
    fun currentRunId(): Int = runId

    /** 当前任务的归属（没跑任务时 = 最近一次任务的归属）。 */
    fun activeOwner(): Owner = ownerNow

    /**
     * 上一次任务的实测"每帧耗时"（ms；0 = 还没测过）。
     *
     * ⚠ **B2f 起不要再用它做"这份素材还要多久"的预估**：它是**全局**的，任何素材/任何档位
     * 生成成功都会覆盖它（诊断报告 R3）。视频请用按素材/档位/编码参数记录的 [costOf]。
     * 保留这个值只是为了兼容旧调用点与诊断日志（内部仍会更新）。
     */
    @Volatile
    @Deprecated("全局值会被别的素材覆盖；请用 costOf(materialKey, tierCode)")
    var lastMsPerFrame: Long = 0L
        private set

    /**
     * **按素材 / 档位 / 编码参数**记录的实测成本（B2f）。
     *
     * 键 = `素材指纹#档位`（[costOf] 的入参）。编码参数（实际表示法 [CuFileGenerator.CuGenerationResult.mode]）
     * 一起存进记录里，供诊断对账 —— 但**查询**只按"素材+档位"：同素材同档位换了编码档，
     * 每帧成本的差异主要在解码/落盘，仍比"别的素材的数字"可信。
     */
    data class CostRecord(
        val materialKey: String,
        val tierCode: Int,
        /** 实际用的表示法（[CuFileGenerator.CuGenerationResult.mode]；-1 = 未知） */
        val codec: Int,
        val msPerFrame: Long,
        val frames: Int,
        val totalMs: Long
    )

    private val costs = java.util.concurrent.ConcurrentHashMap<String, CostRecord>()

    private fun costKey(materialKey: String, tierCode: Int): String = "$materialKey#$tierCode"

    /**
     * 查某份素材在某档的实测每帧耗时（ms；**没测过返回 0**，不回退到别的素材的数字）。
     *
     * @param materialKey 素材指纹（视频 = `video|uri|时长`；图片/GIF/文字 = 对应通路的指纹）
     * @param tierCode [com.asurtr.cuso4__v1.ble.BLEConstants.GenTier.code]
     */
    fun costOf(materialKey: String, tierCode: Int): Long =
        costs[costKey(materialKey, tierCode)]?.msPerFrame ?: 0L

    /** 诊断用：取整条成本记录（没有则 null） */
    fun costRecordOf(materialKey: String, tierCode: Int): CostRecord? =
        costs[costKey(materialKey, tierCode)]

    fun isRunning(): Boolean = job?.isActive == true

    /**
     * 启动一次生成（**单飞**：已有任务在跑时先取消它）。
     *
     * @param label 通知栏与界面显示的一句话
     * @param costKey 本次生成的**素材指纹**（B2f：实测成本按它归属，见 [costOf]）；
     *   `null` = 调用方不提供（仍更新全局 [lastMsPerFrame]，但视频通路都会传）
     * @param owner 任务归属（P2 R1）；旧调用点不传 = 手机队列，行为不变
     */
    fun start(
        appContext: Application,
        label: String,
        costKey: String? = null,
        owner: Owner = Owner.PHONE_QUEUE,
        work: Work
    ) {
        cancel("新的生成任务顶替")          // 单飞：同一时刻只留一个
        ownerNow = owner
        val myRun = ++runId
        startedAt = System.currentTimeMillis()
        GenerationPulse.reset()
        GenerationPulse.enter("准备")
        _result.postValue(null)
        _state.postValue(
            State(
                running = true, percent = 0, label = label, runId = myRun,
                owner = owner, stage = GenerationPulse.stage
            )
        )
        GenerationService.start(appContext, label)

        job = scope.launch {
            val res: CuFileGenerator.CuGenerationResult = try {
                work.run { pct ->
                    if (myRun == runId) {
                        _state.postValue(
                            State(
                                running = true, percent = pct, label = label,
                                runId = myRun, elapsedMs = System.currentTimeMillis() - startedAt,
                                owner = owner, stage = GenerationPulse.stage,
                            )
                        )
                        GenerationService.update(appContext, pct)
                    }
                }
            } catch (e: CancellationException) {
                // 取消：不当失败（界面提示"已取消生成"）
                if (myRun == runId) finish(myRun, null)
                throw e
            } catch (e: Exception) {
                // 2026-11-11：失败原因必须落日志 —— 旧实现只把 message 塞进结果，一旦用户报
                // "生成失败"（如 GIF 素材 183ms 即失败）事后无从定位。异常类型/栈与 runId 一起留痕。
                android.util.Log.e(
                    TAG,
                    "生成失败 runId=$myRun owner=$ownerNow: ${e.javaClass.simpleName}: ${e.message}",
                    e
                )
                CuFileGenerator.CuGenerationResult(success = false, error = e.message)
            }
            if (myRun == runId) {
                recordCost(costKey, res)
                finish(myRun, res)
            }
        }
        startWatchdog(myRun)
    }

    /**
     * **生成看门狗**（V5.0.1）：按"帧心跳"而不是"百分比变化"判停滞。
     *
     * 背景：进度是整数且去重，57% 那一档编码 27s 时界面完全不动；反过来，native
     * `getScaledFrameAtTime` 真卡死（解码器不返回）时也长这样。没有心跳就分不清。
     *
     * [GenerationPulse] 每编一帧/解一帧刷新一次时间戳；这里每 1s 检查一次，
     * 超过 [STALL_TIMEOUT_MS] 没有任何心跳 ⇒ **立刻**收尾成失败结果（不等协程自己醒）。
     *
     * 为什么要"立刻"：`MediaMetadataRetriever` 是 native 阻塞，协程取消打断不了它。
     * 如果只 `job.cancel()` 就等，界面会一直停在"生成中"——正是用户报的"死界面"。
     * 这里先把 runId 推进（旧任务的进度/结局全部失效）、发失败结局、停前台服务，
     * 后台线程即使晚些返回，也只会被 guard 拦下、不会写回任何状态。
     */
    private fun startWatchdog(myRun: Int) {
        watchdog?.cancel()
        watchdog = scope.launch {
            while (isActive && myRun == runId) {
                delay(WATCHDOG_TICK_MS)
                if (myRun != runId) break
                if (GenerationPulse.shouldAbort(STALL_TIMEOUT_MS)) {
                    val stage = GenerationPulse.stage.ifEmpty { "生成" }
                    val silent = GenerationPulse.silentMs()
                    abortStalled(myRun, stage, silent)
                    break
                }
            }
        }
    }

    /**
     * 停滞中止：发一条**失败**结局（不是"用户取消"），并把界面状态立即复位。
     * 后台协程的取消是协作式的，所以这里不依赖它返回。
     */
    @Synchronized
    private fun abortStalled(myRun: Int, stage: String, silentMs: Long) {
        if (myRun != runId) return
        val running = job
        val seconds = (silentMs / 1000L).coerceAtLeast(1L)
        val reason = "生成停滞在「$stage」达 ${seconds}s（无任何帧进展），已中止。" +
                "请重试；若反复出现请缩短视频/换素材"
        android.util.Log.e(
            TAG, "生成停滞中止 runId=$myRun stage=$stage silent=${silentMs}ms"
        )
        // 先推进任务号：旧协程的进度/结局回调（含 catch/finally）全部失效
        runId++
        job = null
        watchdog?.cancel()
        watchdog = null
        running?.cancel(CancellationException(reason))
        _state.postValue(State(runId = runId, owner = ownerNow))
        _result.postValue(
            Outcome(
                myRun,
                CuFileGenerator.CuGenerationResult(success = false, error = reason),
                ownerNow
            )
        )
        GenerationService.stop()
    }

    /**
     * P2 R1：**带归属的启动**。已有任务在跑且归属不同 ⇒ 返回 false（不抢占、不取消）。
     *
     * 眼镜（P3 单张直生）用这个入口：手机队列在生成时，眼镜不能把用户视频顶掉；
     * 同一归属则按原单飞语义顶替（重新生成）。
     */
    @Synchronized
    fun tryStart(
        appContext: Application,
        label: String,
        costKey: String? = null,
        owner: Owner = Owner.GLASSES_SINGLE,
        work: Work,
    ): Boolean {
        if (!Ownership.mayStart(isRunning(), ownerNow, owner)) {
            android.util.Log.i(TAG, "tryStart rejected: activeOwner=$ownerNow requested=$owner")
            return false
        }
        start(appContext, label, costKey, owner, work)
        return true
    }

    /** 请当前任务停手（幂等）。取消是协作式的，见 `CuFileGenerator.RunGuard`。 */
    fun cancel(reason: String) {
        val running = job ?: return
        if (!running.isActive) {
            job = null
            return
        }
        runId++                              // 任务号前进 ⇒ 旧任务的进度/结局立刻失效
        job = null
        watchdog?.cancel()
        watchdog = null
        running.cancel(CancellationException(reason))
        _state.postValue(State(runId = runId, owner = ownerNow))
        GenerationService.stop()
    }

    /**
     * 只取消**指定归属**的任务（P2 R1）。队列换素材/清空不能杀掉眼镜任务，反之亦然。
     *
     * @return true = 确实取消了；false = 当前没有任务或归属不匹配
     */
    @Synchronized
    fun cancelIfOwner(owner: Owner, reason: String): Boolean {
        if (ownerNow != owner) return false
        if (!isRunning()) return false
        cancel(reason)
        return true
    }

    /** 界面消费完成事件后清空，避免"重新进入页面又弹一次结果" */
    fun consumeResult() {
        _result.postValue(null)
    }

    private fun finish(myRun: Int, res: CuFileGenerator.CuGenerationResult?) {
        watchdog?.cancel()
        watchdog = null
        _state.postValue(State(runId = runId, owner = ownerNow))
        _result.postValue(Outcome(myRun, res, ownerNow))
        GenerationService.stop()
        job = null
        if (res == null) return
        android.util.Log.i(TAG, "生成结束 runId=$myRun owner=$ownerNow success=${res.success} 耗时=${System.currentTimeMillis() - startedAt}ms")
    }

    /**
     * 记录"每帧实测耗时"（P4 的时长预估与时长上限都靠它）。
     *
     * 用**整次任务**的墙钟时间除以显示帧数：它包含了取帧/编码/落盘的全部成本,
     * 正是用户关心的"还要等多久"。取不到帧数或时间太短就不更新（噪声大）。
     *
     * B2f：**按素材指纹 + 档位 + 实际编码档**记录（见 [CostRecord]），修掉"全局值被别的素材
     * 覆盖"（诊断报告 R3）。`costKey` 为 null（历史调用点）时只更新全局 [lastMsPerFrame]。
     */
    private fun recordCost(costKey: String?, res: CuFileGenerator.CuGenerationResult) {
        val frames = res.shownFrames
        val ms = System.currentTimeMillis() - startedAt
        if (!res.success || frames <= 0 || ms < 500L) return
        val perFrame = (ms / frames).coerceIn(1L, 10_000L)
        // 全局值保留（兼容旧调用点/日志），但带素材的调用点请查 costOf
        @Suppress("DEPRECATION")
        lastMsPerFrame = perFrame
        val tierCode = res.tierCode
        if (costKey != null && tierCode != null) {
            val codec = res.mode ?: -1
            costs[costKey(costKey, tierCode)] = CostRecord(
                materialKey = costKey,
                tierCode = tierCode,
                codec = codec,
                msPerFrame = perFrame,
                frames = frames,
                totalMs = ms
            )
        }
        android.util.Log.i(
            TAG,
            "CUVID cost frames=$frames totalMs=$ms perFrameMs=$perFrame " +
                    "tier=${tierCode ?: -1} codec=${res.mode ?: -1} material=${costKey ?: "-"}"
        )
    }

    private const val TAG = "GenerationController"

    /** 看门狗检查间隔（ms） */
    private const val WATCHDOG_TICK_MS = 1_000L

    /**
     * **停滞阈值**（ms）：超过这么久没有任何"帧心跳"才判定真卡死。
     *
     * 取 45s 的依据：真机上单帧随机 seek 最坏约 1.2s，批量解码 60 帧的容量闸门约 8~20s；
     * 45s 足够覆盖"慢但没死"的合法阶段，又能让 native 阻塞在 1 分钟内变成明确失败。
     * 注意它**不看百分比**：57% 那一档每帧都在动 ⇒ 不会误杀（该档的慢由
     * `CuFileGenerator.RAW_TIER_TIME_BUDGET_MS` 按档兜底）。
     */
    private const val STALL_TIMEOUT_MS = 45_000L
}
