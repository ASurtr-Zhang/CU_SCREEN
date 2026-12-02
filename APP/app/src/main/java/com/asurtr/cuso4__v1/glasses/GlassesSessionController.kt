package com.asurtr.cuso4__v1.glasses

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.annotation.StringRes
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.Observer
import com.asurtr.cuso4__v1.CUSO4Application
import com.asurtr.cuso4__v1.R
import com.asurtr.cuso4__v1.glasses.voice.AppVoiceCommandHost
import com.asurtr.cuso4__v1.glasses.voice.DeviceRef
import com.asurtr.cuso4__v1.extension.ExtGlassesVoicePort
import com.asurtr.cuso4__v1.glasses.voice.VoiceActionResult
import com.asurtr.cuso4__v1.glasses.voice.VoiceCommandCenter
import com.asurtr.cuso4__v1.glasses.voice.VoiceIntent
import com.asurtr.cuso4__v1.glasses.voice.VoicePrompt
import com.asurtr.cuso4__v1.glasses.voice.VoiceReply
import com.asurtr.cuso4__v1.service.GenerationController
import com.asurtr.cuso4__v1.ui.device.PairedState
import com.asurtr.cuso4__v1.util.CuFileGenerator
import com.asurtr.cuso4__v1.util.DeveloperMode
import com.asurtr.cuso4__v1.util.ImageProcessor
import com.rokid.cxr.session.AiInterceptMode
import com.rokid.cxr.session.CloseReason
import com.rokid.cxr.session.CxrSession
import com.rokid.cxr.session.GlassPermission
import com.rokid.cxr.session.ISessionLifecycleCbk
import com.rokid.cxr.session.PausedReason
import com.rokid.cxr.session.SessionConfig
import com.rokid.cxr.session.SessionErrorCode
import com.rokid.cxr.session.SessionTimeouts
import com.rokid.cxr.session.SessionType
import com.rokid.cxr.session.TerminatingReason
import java.io.File

/** 蓝牙运行时权限/开关的接缝（生产 = Android 实现；单测 = 假实现，避免 Looper/Context 依赖）。 */
interface GlassesPermissions {
    fun missingBluetoothPermissions(): List<String>
    fun isBluetoothEnabled(): Boolean
    fun requestBluetoothPermissions(activity: Activity, requestCode: Int, permissions: Array<String>)
}

class AndroidGlassesPermissions(private val context: Context) : GlassesPermissions {

    override fun missingBluetoothPermissions(): List<String> = buildList {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_SCAN) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            add(Manifest.permission.BLUETOOTH_SCAN)
        }
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            add(Manifest.permission.BLUETOOTH_CONNECT)
        }
    }

    override fun isBluetoothEnabled(): Boolean = runCatching {
        val manager = context.getSystemService(Context.BLUETOOTH_SERVICE)
            as? android.bluetooth.BluetoothManager
        manager?.adapter?.isEnabled == true
    }.getOrDefault(false)

    override fun requestBluetoothPermissions(
        activity: Activity,
        requestCode: Int,
        permissions: Array<String>,
    ) {
        ActivityCompat.requestPermissions(activity, permissions, requestCode)
    }
}

/**
 * P1 验收用的**提示类型**（debug extra 指定；不参与正式业务逻辑）。
 * 正文来自 strings.xml，与真实低电/错误/生成完成走同一套资源。
 */
internal enum class GlassesDebugNotice(val id: String, @StringRes val textRes: Int) {
    LOW_BATTERY("low_battery", R.string.glasses_notice_low_battery),
    GENERATED("generated", R.string.glasses_notice_generated_ready),
    ERROR("error", R.string.glasses_error_generic),
    PHOTO("photo", R.string.glasses_photo_saved),
    ;

    companion object {
        fun fromId(raw: String?): GlassesDebugNotice? =
            entries.firstOrNull { it.id == raw?.trim()?.lowercase() }
    }
}

/**
 * 眼镜会话控制器（P0 最小闭环 + P1 六屏；V2 §2.2 C1 / §4 / §5）。
 *
 * 负责：
 *  · 五态迁移（全部经纯函数 [GlassesPhaseMachine]）；
 *  · 预检 → 授权（`CAMERA + MEDIA`）→ `create` → `connect` → `Started`；
 *  · token 只留 [GlassesAuthPort] 内存；
 *  · 把生命周期/眼镜事件/图像回调接到渲染、输入、拍照三个子模块；
 *  · **P1**：1 Hz 把 [GlassesStatusAggregator] 的只读快照 + [GlassesDeviceFacts] 镜像
 *    构建成 6 屏之一（[GlassesScreenContent]），由 [GlassesScreenRenderer] 增量下发；
 *  · 把错误收敛成用户短提示 + 开发者诊断（不把 SDK message 抛给界面）。
 *
 * 线程：公开方法主线程；SDK 回调统一 `post` 回主线程。
 * 装配：由 `CUSO4Application.glasses` **懒加载**；构造本类不会调用任何 SDK 静态方法。
 */
class GlassesSessionController internal constructor(
    private val context: Context,
    internal val auth: GlassesAuthPort,
    internal val diag: GlassesDiag,
    private val permissions: GlassesPermissions,
    internal val renderer: GlassesScreenRenderer = GlassesScreenRenderer(diag, context),
    internal val input: GlassesInputRouter = GlassesInputRouter(diag),
    internal val photos: GlassesPhotoSource = GlassesPhotoSource(context, diag),
    private val aggregator: GlassesStatusAggregator? = null,
    private val prefs: GlassesPrefs = GlassesPrefs(context),
    /** P2：设备动作（暂停/继续、切换设备）；单测不传 = 不可用。 */
    private val actions: GlassesDeviceActions? = null,
    /** P5b：常听管线（KWS→命令态→ASR）；单测不传 = 不加载 native。 */
    internal val voice: GlassesVoicePort? = null,
    /** P5b：会话能力（音频流 + 亮度）；单测不传 = 不碰 SDK。 */
    internal val sessionIo: GlassesSessionIo? = null,
    /** P5b：后台常驻（前台服务）；单测不传 = 降级为仅前台。 */
    internal val keepAlive: GlassesKeepAlivePort? = null,
    private val nowMs: () -> Long = System::currentTimeMillis,
) {

    private val _status = MutableLiveData(GlassesStatus(sinceMs = nowMs()))
    val status: LiveData<GlassesStatus> = _status

    private val _notice = MutableLiveData<GlassesNotice?>()
    val notice: LiveData<GlassesNotice?> = _notice

    /** P5b：常听只读快照（手机卡片显示“在听/未听、已识别几条、超时几次”）。 */
    private val _voice = MutableLiveData(GlassesVoiceStatus())
    val voiceStatus: LiveData<GlassesVoiceStatus> = _voice

    /** P5b：保活/权限现状（通知、电池优化、前台服务是否在跑）。 */
    private val _keepAlive = MutableLiveData(GlassesKeepAliveStatus())
    val keepAliveStatus: LiveData<GlassesKeepAliveStatus> = _keepAlive

    /** P5b：熄屏状态机（纯逻辑；副作用在 [applySleepEffects] 里执行）。 */
    private var sleep = SleepState(lastActivityMs = nowMs())

    /** P5b：本次会话是否已提示过“后台可能被系统停止”（只提示一次，避免刷屏）。 */
    private var bgHintShown = false

    @Volatile
    private var phase: GlassesPhase = GlassesPhase.IDLE

    private var blocker: GlassesBlocker? = null
    private var closeReason: CloseReason? = null
    private var lastError: SessionErrorCode? = null
    private var lastPausedReason: PausedReason? = null
    private var sinceMs = nowMs()

    private var session: CxrSession? = null

    /** 开发者入口：连上后自动拍一张，用于 P0 真机 spike。 */
    private var autoCaptureOnStart = false
    private var devFlow = false
    private var probeScheduled = false

    // ── P1：屏幕状态 / 数据快照 ─────────────────────────────────────────────

    private val directory = GlassesDeviceDirectory()

    /** null = 自动选屏（[GlassesScreenSelector]）；非 null = P2 输入或 P1 debug 指定的屏。 */
    private var manualScreen: GlassesScreen? = null

    /**
     * 屏栈（P2 返回逐级回退）：元素 `null` 表示“回到自动选屏”。
     *
     * 只记录**手动推入**的屏；自动屏（状态/未连接）不占栈。这样从自动状态屏进全览，
     * 返回时回到自动状态（设备掉线就显示未连接），不会把旧状态冻结成手动屏。
     */
    private val screenHistory = ArrayDeque<GlassesScreen?>()

    /** 上次用户输入时间（8 s 无操作回根，V2 §6.2）。 */
    private var lastUserInputMs = 0L

    /** 进入切换屏的次数：用来轮流高亮“当前设备之外”的下一台。 */
    private var switchEntryCount = 0

    /** P2 debug：临时放开眼镜切换（不写 [GlassesPrefs]，验收后自然失效）。 */
    private var debugSwitchAllowed: Boolean? = null

    /** 350 ms 单击/双击判定（纯逻辑；计时器在控制器里）。 */
    private val wakeReducer = GlassesInputReducer()

    private val wakeTimer = Runnable { onWakeTimer() }

    /** P5b：10 s 空闲熄屏 / 通知打断 10 s 的精确计时（不依赖 1 Hz 渲染节拍）。 */
    private val sleepTimer = Runnable { onSleepTimer() }
    private val noticeTimer = Runnable { onNoticeTimer() }

    /** 最近一次手势（诊断用）。 */
    private var lastGesture: String? = null

    private var lastNotice: GlassesNotice? = null
    private var noticeUntilMs = 0L
    private var lowBatteryNotified = false

    /** 整屏提示（V2 §5.7）：3 s 后回上一屏；debug 指定提示屏时不自动返回。 */
    private var autoNoticeScreen = false
    private var noticeScreenShownAtMs = 0L
    private var noticeReturnScreen: GlassesScreen? = null

    /**
     * 当前整屏提示的停留时长。
     *
     * 普通提示 = [NOTICE_SCREEN_TTL_MS]（3 s）；**语音状态**“正在识别中”要覆盖命令态
     * 10 s 超时窗口（[GlassesVoiceFeedback.RECOGNIZING_TTL_MS]），所以做成可变值。
     */
    private var noticeScreenTtlMs = NOTICE_SCREEN_TTL_MS

    /** 本次 Started 期间的拍照次数（只用于拍照屏“已拍 N 张”，P1 不写业务状态）。 */
    private var shotCount = 0
    private var lastShotIndex = 0

    private var lastScreenId: String? = null

    private var pendingDump = false
    private var dumpScheduled = false

    /** P1 验收：无 CUSO4 设备时用 debug-only 样例事实渲染 6 屏（不写回生产事实源）。 */
    private var debugFacts: GlassesFacts? = null
    private var debugSummary: GlassesDeviceSummary? = null
    private var debugModeOverride: GlassesCaptureMode? = null

    /**
     * Home 验收：临时覆盖状态屏“文件状态”四态（只进渲染入参，不写任何事实源）。
     *
     * `null` = 用真实聚合结果；只有 `MainActivity` 的 debug extra 会设置它。
     */
    private var debugFileStatus: GlassesFileStatus? = null

    private var generationObserved = false

    // ── P3：两模式 / 单张直生 / 多拍防抖 ─────────────────────────────────────

    /** 单张模式的“只留一张”照片槽（P3 §7.2）。 */
    internal val singlePhoto = GlassesSinglePhotoStore()

    /** 本次单张直生的 `GenerationController.runId`（0 = 没有在等）。 */
    private var singleRunId = 0

    /** P3：语音“生成”失败时的准确原因（未连接/没有照片/正在生成）。 */
    internal var lastVoiceGeneratePrompt: VoicePrompt = VoicePrompt.FAIL_GENERIC
        private set

    /** P3c：autoGen 事件驱动串行化（替代 1.5 s 防抖定时器；数量上限 1）。 */
    private val autoGenPending = GlassesAutoGenPending()

    /** 最近一次 autoGen 结论（诊断用；不含用户文本）。 */
    private var lastAutoGenAction: String = "-"

    /**
     * P3b：生产分发入口（`AppVoiceCommandHost` 注入，和语音“发送”共用同一个分发器）。
     *
     * `null` = 单测/未装配：自动发送只写“未装配”诊断，绝不自己新造一条分发链路。
     */
    private var autoSender: GlassesAutoSender? = null

    /** P3b：最近一次自动发送结论（诊断/单测；不含用户文本）。 */
    internal var lastAutoSendResult: GlassesAutoSendResult? = null
        private set

    /**
     * P3b：本次**眼镜触发**的多张生成 `runId`（0 = 没有）。
     *
     * 手机图片页“生成”也是 `PHONE_QUEUE`；没有这个武装标记就会把用户手动生成也自动发出去。
     */
    private var autoSendRunId = 0

    private val generationResultObserver = Observer<GenerationController.Outcome?> { outcome ->
        if (outcome == null) return@Observer
        val result = outcome.result
        val app = context as? CUSO4Application

        // P3 单张直生：只认本次 runId 的结局；成功回收旧 .cu/源图，失败删本次源图
        val singleOutcome = outcome.owner == GenerationController.Owner.GLASSES_SINGLE &&
            singleRunId != 0 && outcome.runId == singleRunId
        if (singleOutcome) {
            singleRunId = 0
            val file = result?.file
            if (result?.success == true && file != null && file.isFile && file.length() > 0L) {
                // “删旧、仅留 1 张”：旧 .cu 由 keepOnlyGenerated 删；源图保留给卡片/再生成
                app?.keepOnlyGenerated(file)
                singlePhoto.markGenerated()
                diag.log("PHOTO", "single generation ok ${file.name} ${file.length()}B")
            } else if (result != null) {
                // 失败：本次源图作废（用户重拍）；旧 .cu/tracker 不动
                singlePhoto.discard()
                lastVoiceGeneratePrompt = VoicePrompt.FAIL_GENERATE
                notice(R.string.glasses_notice_generate_failed, "single generation failed")
                diag.log("PHOTO", "single generation failed: ${result.error ?: "unknown"}")
            }
            // result == null（用户取消）：保留源图，等用户再试
        }

        // P3c：删掉 1.5 s 防抖；pending 由下面的“生成结束”事件统一续跑（成功/失败都续）。

        // P3b：这次结局是不是“眼镜触发”的（单张直生 / 多张武装过的 runId）
        val glassesTriggered = GlassesAutoSendTrigger.isArmed(
            owner = outcome.owner,
            runId = outcome.runId,
            singleOutcome = singleOutcome,
            armedRunId = autoSendRunId,
        )
        if (glassesTriggered) autoSendRunId = 0

        // 取消/清空（result == null）不算一次成功/失败，不在这里自动补跑 pending。
        if (result == null) return@Observer
        if (!result.success) {
            onGenerationFlowFinished()
            return@Observer
        }
        // P2 R1：只认**成功且文件有效**的生成（文件存在 + 大小 > 0）；失败/取消保留旧文件。
        val file = result.file
        if (file == null || !file.isFile || file.length() <= 0L) {
            onGenerationFlowFinished()
            return@Observer
        }
        val ref = app?.glassesLatestCu?.onGenerated(file, sourceOf(outcome.owner))
        if (app != null && ref == null) {
            onGenerationFlowFinished()
            return@Observer
        }
        // P3b：只对**眼镜触发**的生成自动发送（单张直生 / 多张武装 runId）。
        // 手机图片页手动生成只更新 tracker，保持“已生成，可分发”，不会被眼镜开关带走。
        if (glassesTriggered && prefs.autoSend) {
            // 自动发送会由分发回调给出最终“成功/跳过原因”；先告诉用户正在发，别停在“可分发”
            notice(R.string.glasses_notice_auto_sending, "autoSend=start")
            maybeAutoSend(file)
        } else {
            // 关闭自动发送 / 非眼镜触发：保持 P3 原行为（语音“发送”显式分发）
            lastNotice = GlassesNotice(R.string.glasses_notice_generated_ready)
            noticeUntilMs = nowMs() + NOTICE_TTL_MS
            if (phase == GlassesPhase.STARTED) showNoticeScreenFor(R.string.glasses_notice_generated_ready)
            _notice.postValue(lastNotice)
            post { renderNow(full = false) }
            if (glassesTriggered) maybeAutoSend(file) // 只写 OFF 诊断，不碰设备
        }
        // 本次生成（成功）已经收尾 ⇒ 事件驱动地续跑 pending（不排固定延迟）。
        onGenerationFlowFinished()
    }

    /**
     * P3c：一次生成**结束**（成功/失败）后的事件入口。
     *
     * 只做三件事：
     *  1. 开关已关 / 会话不在 Started ⇒ 丢弃 pending（不自动生成）；
     *  2. 没有 pending ⇒ 什么都不做（不引入空转定时器）；
     *  3. 有 pending ⇒ 放到下一轮主线程事件里真正启动（不递归调用堆栈）。
     */
    private fun onGenerationFlowFinished() {
        if (phase != GlassesPhase.STARTED) {
            autoGenPending.clear()
            return
        }
        val kind = autoGenPending.onGenerationFinished(prefs.autoGen) ?: return
        lastAutoGenAction = "resume:${kind.name}"
        diag.log("AUTOGEN", "generation finished; resume pending=${kind.name}")
        mainHandler.post { runPendingAutoGen(kind) }
    }

    /**
     * 真正启动 pending（主线程、下一轮事件）。
     *
     * 如果此时又出现新的生成（例如用户刚在图片页点了生成），把请求放回 pending，
     * 由那次生成的结束事件再续跑；数量仍为 1，不排队。
     */
    private fun runPendingAutoGen(kind: GlassesAutoGenKind) {
        if (phase != GlassesPhase.STARTED || !prefs.autoGen) {
            lastAutoGenAction = "drop:${kind.name}"
            diag.log("AUTOGEN", "pending dropped phase=$phase autoGen=${prefs.autoGen}")
            autoGenPending.clear()
            return
        }
        if (GenerationController.isRunning()) {
            autoGenPending.defer(kind)
            lastAutoGenAction = "defer:${kind.name}"
            diag.log("AUTOGEN", "pending deferred owner=${GenerationController.activeOwner()}")
            return
        }
        when (kind) {
            GlassesAutoGenKind.SINGLE -> {
                val start = startSingleGeneration()
                if (start is GlassesSingleStart.Denied &&
                    start.prompt == VoicePrompt.FAIL_ALREADY_RUNNING
                ) {
                    // 极小竞态：启动瞬间别的生成刚被受理 ⇒ 再等下一次结束事件
                    autoGenPending.defer(kind)
                }
            }

            GlassesAutoGenKind.MULTI -> {
                if (!startMultiGenerationNow() && GenerationController.isRunning()) {
                    autoGenPending.defer(kind)
                }
            }
        }
    }

    /**
     * P3b：生成成功后的自动发送（单张/多张同一入口）。
     *
     *  · 开关关：只记日志，不碰分发器；
     *  · 无设备/传输中/远控占用：分发器如实回 Rejected ⇒ 屏上提示并跳过，**不排队、不重试**；
     *  · 分发本身异步（`GlassesDistributor.sendLatest` 立即返回），不会阻塞拍照/后续生成。
     */
    private fun maybeAutoSend(file: File?) {
        if (phase != GlassesPhase.STARTED) {
            onAutoSendResult(GlassesAutoSendResult.NOT_READY, file)
            return
        }
        val sender = autoSender
        if (sender == null) {
            onAutoSendResult(GlassesAutoSendResult.NOT_WIRED, file)
            return
        }
        GlassesAutoSendCoordinator(
            enabled = { prefs.autoSend },
            send = { onDone -> sender.send(onDone) },
            onResult = { result -> onAutoSendResult(result, file) },
        ).onGenerationFinished(success = true, file = file)
    }

    /** 自动发送结论落屏/落诊断；`noticeRes == null` 时只写开发者日志。 */
    private fun onAutoSendResult(result: GlassesAutoSendResult, file: File?) {
        lastAutoSendResult = result
        diag.log(
            "AUTOSEND",
            "${GlassesAutoSendPolicy.logText(result)} file=${file?.name ?: "-"}",
        )
        val res = GlassesAutoSendPolicy.noticeRes(result)
        // 手机 Toast（MainActivity 观察 notice）与会话状态无关；眼镜提示屏只在 STARTED 时渲染
        if (res != null) notice(res, "autoSend=${result.name}")
    }

    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    private val deviceFactsListener: () -> Unit = { mainHandler.post { renderNow(full = false) } }

    private val renderTick = object : Runnable {
        override fun run() {
            if (phase != GlassesPhase.STARTED) return
            onRenderTick()
            renderNow(full = false)
            mainHandler.postDelayed(this, RENDER_TICK_MS)
        }
    }

    init {
        photos.onPhoto = { photo -> handlePhoto(photo) }
        photos.onFailure = { failure -> handlePhotoFailure(failure) }
        // SDK 回调线程 → 主线程；输入判定/发屏/拍照全部在主线程串行
        input.onWake = { post { handleWake() } }
        input.onInterrupt = { active -> post { handleInterrupt(active) } }
    }

    /**
     * P5b：常听管线回调（工作线程 → 主线程）。
     *
     * 四条口径：
     *  1. 唤醒 ⇒ **先亮屏**（熄屏页/提示打断都收掉）再进命令态，屏上提示“正在识别中”；
     *  2. 识别文本只经 [voiceCommandSink] 在内存里交给 P5c，**不落盘、不进日志**；
     *  3. 成功/失败都落到**眼镜提示页**（手机 Toast 同一文案）；
     *  4. 状态变化只刷新手机卡片，不改变会话五态。
     */
    internal val voiceListener: GlassesVoicePort.Listener = object : GlassesVoicePort.Listener {
        override fun onWake() = post { handleVoiceWake() }

        override fun onCommand(text: String, decodeMs: Long) =
            post { handleVoiceCommand(text, decodeMs) }

        override fun onCommandFailed(failure: VoiceCommandFailure) =
            post { handleVoiceCommandFailed(failure) }

        override fun onStateChanged(status: GlassesVoiceStatus) = post { publishVoice(status) }
    }

    /**
     * P5c 接缝：一句话的识别文本（内存回调），返回值 = **命令是否真的执行成功**。
     *
     * P5b 本批为 `null`（只识别不执行）⇒ 屏上显示“已识别，下一版执行”；
     * P5c 接上并返回 `true` ⇒ 同一路径自动显示“识别成功，已生效”。
     */
    @Volatile
    var voiceCommandSink: ((String) -> Boolean)? = null

    /**
     * P5c：真正的 NLU + 执行协调器（`create()` 里装配；单测不传 = 保持 P5b 的“只识别不执行”）。
     *
     * 旧 [voiceCommandSink] 保留为更早的接缝：`voiceCommands != null` 时优先走 P5c，
     * 否则仍按 P5b 的行为处理（屏上“已识别，下一版执行”）。这样 P5b 的守卫测试与历史行为
     * 都不会因为本批改动而失真。
     */
    internal var voiceCommands: VoiceCommandCenter? = null

    /** 语音“拍照”的等待槽（由 `AppVoiceCommandHost` 装入；照片真正入队/失败后回调一次）。 */
    private var voicePhotoDone: ((Boolean) -> Unit)? = null

    /** 语音拍照失败时给执行层的**准确**原因（未连接/忙/队列不可用/拍照失败）。 */
    internal var lastVoiceCapturePrompt: VoicePrompt = VoicePrompt.FAIL_CAPTURE
        private set

    /** P5c 诊断：最近一次的意图/计划/回显（**只存枚举与短名，绝不存识别原文**）。 */
    private var lastVoiceIntent: String? = null
    private var lastVoicePlan: String? = null
    private var lastVoiceResult: String? = null

    /** P5c：二次确认 10 s 的精确计时器（与 P5b 熄屏计时同一套做法）。 */
    private val voiceConfirmTimer = Runnable { onVoiceConfirmTimer() }

    fun phase(): GlassesPhase = phase

    /** P2 手机卡片：最近一张眼镜照片（源 WebP；没有则 null）。 */
    fun lastPhoto(): File? = photos.lastPhoto()

    /** P5c 装配：`create()` 在构造完成后调用；单测可注入假 host 的协调器。 */
    internal fun attachVoiceCommands(center: VoiceCommandCenter) {
        voiceCommands = center
    }

    /**
     * P3b 装配：把生产分发器接到“生成成功 → 自动发送”。
     *
     * 必须与语音“发送”共用同一个 `GlassesDistributor`（单飞/仲裁器/快照必删都只有一套）；
     * 只是多了一个触发点，不改变语音路径的二次确认。
     */
    internal fun attachAutoSender(sender: GlassesAutoSender) {
        autoSender = sender
    }

    /**
     * P3b：语音“生成”（多张）受理后，把当前 runId 标记成**眼镜触发**。
     *
     * 由 `AppVoiceCommandHost.generate` 在 `GlassesQueuePort.generate()` 成功后调用；
     * 手机图片页自己的“生成”按钮不会调用它。
     */
    internal fun armAutoSendForCurrentGeneration() {
        if (!GenerationController.isRunning()) return
        autoSendRunId = GenerationController.currentRunId()
        diag.log("AUTOSEND", "armed runId=$autoSendRunId")
    }

    /**
     * P5c/P3e：语音“拍照”入口 —— **一次只拍 1 张**。
     *
     * 与 [capturePhoto] 的区别只有一点：结果通过 [onDone] 回给执行层：照片**真正入队/入槽成功**
     * 才算成功，门控拒绝/超时/入队被拒都回 false（绝不“takePhoto 下发成功”就说拍好了）。
     *
     * P3e 起不再接收张数、也不再偷偷切模式：落到单张槽（替换）还是多张队列（追加）只由
     * 当前 [captureMode] 决定；模式只能经 [setCaptureModeForVoice] 显式切换。
     *
     * 线程：主线程；[onDone] 保证在主线程且只回调一次。
     */
    internal fun captureForVoice(onDone: (Boolean) -> Unit) {
        if (voicePhotoDone != null) {
            onDone(false)
            return
        }
        diag.log("VOICE", "photo mode=${captureMode().id}")
        lastVoiceCapturePrompt = VoicePrompt.FAIL_CAPTURE
        voicePhotoDone = onDone
        if (!capturePhoto()) {
            voicePhotoDone = null
            onDone(false)
        }
    }

    /** 当前拍照模式（P3：debug 覆盖优先，与屏上显示一致）。 */
    fun captureMode(): GlassesCaptureMode = debugModeOverride ?: prefs.captureMode

    /** 单张槽里是否有一张待生成的照片。 */
    internal fun hasSinglePhoto(): Boolean = singlePhoto.hasPhoto()

    /**
     * P3/P3e：语音“单张模式/多张模式”入口（写眼镜自己的 prefs，不影响手机主设置）。
     *
     * **只切模式、不拍照**：结果回显由语音协调器统一走 `GlassesVoiceFeedback` 的
     * “已生效”路径（`DONE_MODE_SINGLE/MULTI`），这里不再额外弹一条 notice 抢屏。
     */
    internal fun setCaptureModeForVoice(mode: GlassesCaptureMode) {
        applyCaptureMode(mode, announce = false)
        lastUserInputMs = nowMs()
        diag.log("VOICE", "capture mode=${mode.id}")
    }

    /**
     * P3：切换屏高亮轮选（复用 P5c 的 SWITCH_PREV/NEXT/INDEX 意图）。
     *
     * 语音切设备本来就会经仲裁器执行；“切换屏显示当前高亮”再加一条**可见反馈**：
     * 若当前就在切换屏，直接移动 `>` 高亮；不在则把切换屏推到栈顶（结果提示 3 s 后回到它）。
     * 不改执行通道、不发起连接。
     */
    internal fun onVoiceSwitchTarget(device: DeviceRef) {
        val rows = directory.rows(snapshotSummary(), DeveloperMode.isEnabled())
        if (rows.isEmpty()) {
            diag.log("VOICE", "switch highlight skipped: no paired rows")
            return
        }
        val screen = currentScreen()
        val current = (screen as? GlassesScreen.Switch)?.normalizedHighlight()
            ?: directory.currentIndex(rows).coerceAtLeast(0)
        val target = GlassesSwitchHighlight.target(current, rows.size, device)
        val next = GlassesScreen.Switch(target)
        if (screen is GlassesScreen.Switch) {
            manualScreen = next
            lastUserInputMs = nowMs()
            renderNow(full = true)
        } else {
            pushScreen(next)
        }
        diag.log("VOICE", "switch highlight=${target + 1}/${rows.size} target=${rows[target].label}")
    }

    /**
     * P3：语音“生成”触发**单张直生**（owner=`GLASSES_SINGLE`）。
     *
     * 前置判定见 [GlassesSingleGenerationPolicy]；通过后 `tryStart` 一次（不抢占手机队列任务），
     * 结果由 [generationResultObserver] 更新 tracker/清理。回调语义由 `AppVoiceCommandHost`
     * 观察 `GenerationController.result` 后给出（“生成成功/失败”都要等真实结果）。
     */
    internal fun startSingleGeneration(): GlassesSingleStart {
        val decision = GlassesSingleGenerationPolicy.decide(
            started = phase == GlassesPhase.STARTED,
            hasPhoto = singlePhoto.hasPhoto(),
            generating = GenerationController.isRunning(),
        )
        if (decision != GlassesSingleDecision.Start) {
            val prompt = GlassesSingleGenerationPolicy.denyPrompt(decision)
            lastVoiceGeneratePrompt = prompt
            diag.log("VOICE", "single generate denied: $decision")
            return GlassesSingleStart.Denied(prompt)
        }
        val app = context as? CUSO4Application
            ?: return GlassesSingleStart.Denied(VoicePrompt.FAIL_NOT_READY)
        val photo = singlePhoto.current()
            ?: return GlassesSingleStart.Denied(VoicePrompt.FAIL_NO_PHOTO)

        val started = GenerationController.tryStart(
            appContext = app,
            label = context.getString(R.string.gen_notification_images),
            owner = GenerationController.Owner.GLASSES_SINGLE,
        ) { onProgress ->
            // 复用既有裁切（中心正方 → 240×240 JPEG）与既有图片生成管线
            when (val crop = ImageProcessor.cropAndCache(context, Uri.fromFile(photo))) {
                is ImageProcessor.CropResult.Ok -> {
                    singlePhoto.attachCrop(File(crop.cachedPath))
                    CuFileGenerator.generateFromUris(
                        context = context,
                        frames = listOf(
                            CuFileGenerator.FrameInfo(
                                uri = crop.cachedUri,
                                displayName = photo.name,
                                // 单张不走多张的“拍照间隔”：走 1 h 持久停留（P3b 语义）
                                delayMs = GlassesPhotoQueuePolicy.SINGLE_PHOTO_STAY_MS,
                            ),
                        ),
                        outputDir = context.cacheDir,
                        tier = app.preferenceHelper.getGenTier(),
                        allowCompress = app.preferenceHelper.getImageCompress(),
                        onProgress = onProgress,
                        onTempFile = { f -> app.registerTempFile(f.absolutePath) },
                    )
                }

                is ImageProcessor.CropResult.Fail ->
                    CuFileGenerator.CuGenerationResult(
                        success = false,
                        error = "crop:${crop.step}",
                    )
            }
        }
        if (!started) {
            lastVoiceGeneratePrompt = VoicePrompt.FAIL_ALREADY_RUNNING
            diag.log("VOICE", "single generate tryStart rejected")
            return GlassesSingleStart.Denied(VoicePrompt.FAIL_ALREADY_RUNNING)
        }
        singleRunId = GenerationController.currentRunId()
        diag.log("PHOTO", "single generation start runId=$singleRunId file=${photo.name}")
        return GlassesSingleStart.Started(singleRunId)
    }

    /** P5c：把一句话送进生产路径（debug extra 用；与真人识别走同一个 [handleVoiceCommand]）。 */
    internal fun debugInjectVoiceCommand(text: String) {
        diag.log("DEV", "inject voice textLen=${text.length}")
        handleVoiceCommand(text, 0L)
    }

    /**
     * P3b 验收（debug extra）：**不依赖眼镜会话**，直接把“最近一份 `.cu`”送进自动发送链。
     *
     * 只跳过“生成成功”这个触发点；仲裁器/容量/电量/快照/playCu 仍是生产实现，
     * 用于无眼镜硬件时验证“无设备跳过 / 开关关闭不发送”的真机分支。
     */
    internal fun debugInjectAutoSend() {
        val app = context as? CUSO4Application
        // 分发前置会先问仲裁器；文件只是让执行器有东西可传（无设备时根本不会走到文件校验）
        val file = app?.newestGenerated() ?: File(context.cacheDir, "auto_send_probe.cu").apply {
            runCatching { writeText("CU") }
        }
        diag.log("DEV", "inject autoSend probe file=${file.name}")
        val sender = autoSender
        if (sender == null) {
            onAutoSendResult(GlassesAutoSendResult.NOT_WIRED, file)
            return
        }
        GlassesAutoSendCoordinator(
            enabled = { prefs.autoSend },
            send = { onDone -> sender.send(onDone) },
            onResult = { result -> onAutoSendResult(result, file) },
        ).onGenerationFinished(success = true, file = file)
    }

    /** 语音拍照的等待槽只回调一次（成功=照片已入队；失败=门控/超时/入队被拒）。 */
    private fun finishVoicePhoto(ok: Boolean) {
        val callback = voicePhotoDone ?: return
        voicePhotoDone = null
        callback(ok)
    }

    // ── P5b：常听 / 熄屏 / 保活 手机侧 API（全部主线程）─────────────────────

    /** 常听总开关（隐私）：关闭即停音频流并释放引擎。 */
    fun isListenEnabled(): Boolean = prefs.listenEnabled

    /**
     * 设置常听总开关。
     *
     * `Started` 时立即起/停音频流与前台服务；非 `Started` 只记偏好（下次 Started 生效）。
     */
    fun setListenEnabled(enabled: Boolean) {
        if (prefs.listenEnabled == enabled) {
            publishVoice()
            return
        }
        prefs.listenEnabled = enabled
        diag.log("VOICE", "listen enabled=$enabled phase=$phase")
        voice?.setEnabled(enabled)
        if (phase == GlassesPhase.STARTED) {
            if (enabled) startVoiceAndAudio() else stopVoiceAndAudio()
        } else if (!enabled) {
            keepAlive?.stopService()
        }
        markActivity()
        publishVoice()
        publishKeepAlive()
        notice(if (enabled) R.string.glasses_notice_listen_on else R.string.glasses_notice_listen_off)
    }

    /** 自动熄屏开关（默认开）：关掉时若正在熄屏/提示打断，立即回到内容屏。 */
    fun isAutoSleepEnabled(): Boolean = prefs.autoSleep

    /** P3c：拍完是否自动生成（手机卡片开关）。 */
    fun isAutoGenEnabled(): Boolean = prefs.autoGen

    /**
     * P3c：设置 autoGen。
     *
     *  · 关：**不取消**已经受理的生成，只丢弃尚未开始的 pending（之后拍的照片只入队/替换）；
     *  · 开：只影响**之后**的照片/生成结束事件，不主动补生成此前已经拍好的照片。
     */
    fun setAutoGenEnabled(enabled: Boolean) {
        if (prefs.autoGen == enabled) {
            renderNow(full = false)
            return
        }
        prefs.autoGen = enabled
        if (!enabled) autoGenPending.clear()
        lastAutoGenAction = "switch:$enabled"
        diag.log("AUTOGEN", "autoGen=$enabled pending=${autoGenPending.pending()?.name ?: "-"}")
        renderNow(full = false)
    }

    fun setAutoSleepEnabled(enabled: Boolean) {
        if (prefs.autoSleep == enabled) return
        prefs.autoSleep = enabled
        diag.log("SLEEP", "autoSleep=$enabled phase=${sleep.phase}")
        if (!enabled && sleep.phase != SleepPhase.AWAKE) advanceSleep(SleepEvent.Wake)
        if (!enabled) {
            mainHandler.removeCallbacks(sleepTimer)
            mainHandler.removeCallbacks(noticeTimer)
        }
        markActivity()
        renderNow(full = false)
    }

    /** 当前熄屏状态（手机卡片显示/调试用）。 */
    fun sleepPhase(): SleepPhase = sleep.phase

    /** 手机按钮 / P5c 的 SLEEP 意图：立即进熄屏页（不退出会话，KWS 继续听）。 */
    fun requestSleep() {
        if (phase != GlassesPhase.STARTED) {
            diag.log("SLEEP", "requestSleep ignored phase=$phase")
            notice(R.string.glasses_not_ready, "phase=${phase.name}")
            return
        }
        advanceSleep(SleepEvent.Enter)
    }

    /** 手机按钮 / debug：从熄屏页唤醒回熄屏前页面。 */
    fun wakeFromSleep() {
        if (phase != GlassesPhase.STARTED) return
        advanceSleep(SleepEvent.Wake)
    }

    /** 保活/权限现状（界面据此显示“后台常听 / 仅前台”与引导项）。 */
    fun keepAliveSnapshot(): GlassesKeepAliveStatus =
        keepAlive?.status() ?: _keepAlive.value ?: GlassesKeepAliveStatus()

    /** 常听模式（关 / 后台 / 仅前台）。 */
    fun listenMode(): GlassesListenMode =
        GlassesKeepAlivePolicy.listenMode(prefs.listenEnabled, keepAliveSnapshot().serviceRunning)

    /** 用户已确认过厂商额外设置（引导页“我知道了”）。 */
    fun acknowledgeOemReminder() {
        prefs.keepAliveOemAck = true
        publishKeepAlive()
    }

    /** 刷新保活状态（界面 onResume / 从系统设置返回时调）。 */
    fun refreshKeepAlive() {
        publishKeepAlive()
        renderNow(full = false)
    }

    fun voiceSnapshot(): GlassesVoiceStatus =
        voice?.status() ?: _voice.value ?: GlassesVoiceStatus(enabled = prefs.listenEnabled)

    /**
     * 连接眼镜：权限 → 蓝牙开关 → 预检（AI App/版本）→ 授权（无 token 时）→ create/connect。
     */
    fun connect(activity: Activity): GlassesStart {
        diag.log("SESSION", "connect requested (phase=$phase)")
        if (phase != GlassesPhase.IDLE) {
            return if (phase == GlassesPhase.STARTING) GlassesStart.Connecting
            else GlassesStart.Blocked(GlassesBlocker.Failed(null))
        }

        val missing = permissions.missingBluetoothPermissions()
        if (missing.isNotEmpty()) {
            diag.log("PERM", "missing bluetooth permissions: ${missing.joinToString(",")}")
            block(GlassesBlocker.NeedBtPermission, GlassesNotice(R.string.glasses_need_bluetooth))
            permissions.requestBluetoothPermissions(activity, REQUEST_BT_PERMISSIONS, missing.toTypedArray())
            return GlassesStart.Blocked(GlassesBlocker.NeedBtPermission)
        }

        if (!permissions.isBluetoothEnabled()) {
            diag.log("PERM", "bluetooth adapter is off")
            block(GlassesBlocker.BluetoothOff, GlassesNotice(R.string.glasses_bt_off))
            return GlassesStart.Blocked(GlassesBlocker.BluetoothOff)
        }

        when (val preflight = auth.preflight()) {
            GlassesPreflight.Ready -> Unit
            GlassesPreflight.NotInstalled -> {
                block(GlassesBlocker.NotInstalled, GlassesNotice(R.string.glasses_ai_missing))
                return GlassesStart.Blocked(GlassesBlocker.NotInstalled)
            }
            GlassesPreflight.VersionTooLow -> {
                block(GlassesBlocker.VersionTooLow, GlassesNotice(R.string.glasses_ai_outdated))
                return GlassesStart.Blocked(GlassesBlocker.VersionTooLow)
            }
            is GlassesPreflight.Error -> {
                diag.log("SESSION", "preflight error: ${preflight.cause.javaClass.simpleName}")
                block(GlassesBlocker.Failed(null), GlassesNotice(R.string.glasses_error_generic))
                return GlassesStart.Failed(null)
            }
        }

        closeReason = null
        lastError = null
        lastPausedReason = null

        if (!auth.hasToken()) {
            blocker = GlassesBlocker.NeedAuthorization
            publish()
            // 语音 P5b：**必须**同时申请 `MICROPHONE`，否则 `startAudioStream()` 会直接
            // 返回 `INTERNAL_ERROR(9001)`（真机实测）。这是**眼镜端**能力授权，不是 Android
            // `RECORD_AUDIO`（APP 不申请手机录音）。
            val sent = auth.request(
                activity,
                listOf(GlassPermission.CAMERA, GlassPermission.MICROPHONE, GlassPermission.MEDIA)
            ) { outcome ->
                post { handleAuthOutcome(outcome) }
            }
            if (!sent) {
                block(GlassesBlocker.NeedAuthorization, GlassesNotice(R.string.glasses_need_auth))
                return GlassesStart.Blocked(GlassesBlocker.NeedAuthorization)
            }
            // SDK 可能在 request 内同步回调（已授权过）；此时 phase 已离开 IDLE
            return if (phase == GlassesPhase.IDLE) GlassesStart.Authorizing else GlassesStart.Connecting
        }

        return startSession()
    }

    /** 用户/开发者主动断开：先发最后一帧清空，再 close；最终态由 onSessionClosed 收敛。 */
    fun disconnect() {
        if (phase == GlassesPhase.IDLE) return
        diag.log("SESSION", "disconnect requested (phase=$phase)")
        stopRenderTick()
        GlassesDeviceFacts.listener = null
        transition(GlassesEvent.DisconnectRequested)
        renderer.close()
        runCatching { session?.close() }
            .onFailure { diag.log("SESSION", "session.close threw: ${it.javaClass.simpleName}") }
    }

    /** P0 开发者入口：连接 + Started 后自动拍一张（不改变正式 UI 路径）。 */
    fun startDevFlow(activity: Activity) {
        devFlow = true
        autoCaptureOnStart = true
        probeScheduled = false
        diag.log("DEV", "P0 dev flow: connect + auto photo + low-level probe")
        connect(activity)
    }

    /**
     * 拍照入口（AI 键单击 / P0 debug / P1 自动补拍共用）。
     *
     * **拍照策略**：先过 [GlassesPhotoPolicy]——
     *  · 眼镜单张直生在生成 ⇒ “正在生成，稍后拍”（保护它正在裁切的源图）；
     *  · 手机队列生成**不拦**：照片继续入队，autoGen 只记 pending（P3c：拍照无最小间隔）；
     *  · 正在传输 ⇒ “正在传输，稍后拍”，**不拍照**；
     *  · 队列有文字/GIF/视频/导入素材 ⇒ 拒绝（绝不走会清素材的 `addImages`）；
     *  · 空闲且队列可追加 ⇒ `takePhoto` → `appendPhoto`。
     */
    fun capturePhoto(): Boolean {
        if (phase != GlassesPhase.STARTED) {
            diag.log("PHOTO", "capture ignored: phase=$phase")
            notice(R.string.glasses_not_ready, "phase=${phase.name}")
            return false
        }
        val gate = photoGate()
        when (val decision = GlassesPhotoPolicy.decide(gate)) {
            is GlassesPhotoDecision.Deny -> {
                diag.log(
                    "PHOTO",
                    "capture blocked: ${decision.reason.name} singleGen=${gate.singleGenerating} " +
                        "transferring=${gate.transferring} queue=${gate.queueSize}/${gate.capacity} " +
                        "other=${gate.otherMaterial} port=${gate.portAvailable}"
                )
                lastVoiceCapturePrompt = when (decision.reason) {
                    GlassesPhotoDeny.NOT_CONNECTED -> VoicePrompt.FAIL_NOT_CONNECTED
                    GlassesPhotoDeny.SINGLE_GENERATING,
                    GlassesPhotoDeny.TRANSFERRING,
                    GlassesPhotoDeny.BUSY -> VoicePrompt.FAIL_BUSY

                    else -> VoicePrompt.FAIL_GENERIC
                }
                notice(decision.reason.textRes, "gate=${decision.reason.name}")
                return false
            }

            GlassesPhotoDecision.Allow -> Unit
        }
        val started = photos.capture()
        if (!started) {
            lastVoiceCapturePrompt = VoicePrompt.FAIL_BUSY
            notice(R.string.glasses_busy)
        }
        diag.log("PHOTO", "capture requested (queue=${gate.queueSize}/${gate.capacity})")
        return started
    }

    private fun photoGate(): GlassesPhotoGate {
        val facts = snapshotFacts()
        val single = captureMode() == GlassesCaptureMode.SINGLE
        val port = queuePort()
        val other = port?.let { runCatching { it.hasBlockingMaterial() }.getOrDefault(true) } ?: false
        return GlassesPhotoGate(
            connected = facts.connected,
            // P3c：只有**眼镜单张直生**会替换/删除正在裁切的源图 ⇒ 它跑着时拒绝拍照。
            // 手机队列生成不拦：照片继续入队，autoGen 用 pending 事件串行化（拍照无最小间隔）。
            singleGenerating = GenerationController.isRunning() &&
                GenerationController.activeOwner() == GenerationController.Owner.GLASSES_SINGLE,
            transferring = facts.transferring,
            portAvailable = port != null,
            queueSize = port?.let { runCatching { it.queueSize() }.getOrDefault(0) } ?: 0,
            capacity = port?.let { runCatching { it.capacity() }.getOrDefault(0) } ?: 0,
            otherMaterial = other,
            capturing = photos.isBusy(),
            // 单张：任何情况下先清空；多张：遇到 GIF/视频/文字/导入也先清空，纯图片保留。
            replaceQueue = single || other,
        )
    }

    private fun queuePort(): GlassesQueuePort? =
        (context as? CUSO4Application)?.glassesQueuePort

    // ── P5b：常听管线 / 后台常驻 / 熄屏 实现 ────────────────────────────────

    /**
     * 起常听：音频流 + 管线 + 前台服务。
     *
     * 顺序是刻意的：**先开流再起服务** —— 流是用户体验的实质（有声音才算在听），
     * 服务只是保活；服务起不来只降级（仅前台），不阻断常听。
     */
    private fun startVoiceAndAudio() {
        val port = voice
        if (port == null) {
            diag.log("VOICE", "no port (unit-test wiring); skip")
            return
        }
        if (!prefs.listenEnabled) {
            diag.log("VOICE", "listen disabled by privacy switch")
            return
        }
        port.setEnabled(true)
        port.start()
        val streamOk = sessionIo?.startAudio { bytes -> port.onAudio(bytes) } ?: false
        diag.log("VOICE", "audio stream start ok=$streamOk")
        val serviceOk = startForegroundService()
        publishVoice()
        publishKeepAlive()
        if (!streamOk) {
            notice(R.string.glasses_notice_mic_unavailable, "audio stream start failed")
        }
        // 保活失败 ⇒ 如实降级（屏上提示一次 + 卡片显示“仅前台”）
        if (!serviceOk && !bgHintShown) {
            bgHintShown = true
            notice(R.string.glasses_notice_bg_limited, "foreground service start failed")
        } else if (serviceOk && !keepAliveSnapshot().batteryUnrestricted && !bgHintShown) {
            // 服务起来了但没豁免电池优化：仍提示一次（MIUI/ColorOS 会冻结后台）
            bgHintShown = true
            notice(R.string.glasses_notice_bg_hint, "battery optimization not ignored")
        }
    }

    /** 停常听：先停流（不再收音频），再停管线（释放 native），最后退前台服务。 */
    private fun stopVoiceAndAudio() {
        sessionIo?.stopAudio()
        voice?.stop()
        // P5c：暂停/关闭会中断命令态；挂起的发送确认不能留到下一次唤醒误执行
        mainHandler.removeCallbacks(voiceConfirmTimer)
        voiceCommands?.reset()
        voicePhotoDone = null
        stopForegroundService()
        publishVoice()
        publishKeepAlive()
        diag.log("VOICE", "listen stopped")
    }

    private fun startForegroundService(): Boolean {
        val port = keepAlive ?: return false
        val ok = runCatching { port.startService() }.getOrDefault(false)
        diag.log("KEEPALIVE", "start service ok=$ok")
        return ok
    }

    private fun stopForegroundService() {
        runCatching { keepAlive?.stopService() }
    }

    private fun publishVoice(status: GlassesVoiceStatus? = null) {
        _voice.value = status ?: voice?.status() ?: GlassesVoiceStatus(enabled = prefs.listenEnabled)
    }

    private fun publishKeepAlive() {
        _keepAlive.value = keepAlive?.status() ?: GlassesKeepAliveStatus()
    }

    /** 会话开始/暂停/关闭/释放：熄屏状态与两个计时器一起复位。 */
    private fun resetSleep() {
        mainHandler.removeCallbacks(sleepTimer)
        mainHandler.removeCallbacks(noticeTimer)
        sleep = SleepState(lastActivityMs = nowMs())
    }

    /** 用户相关事件：重置自动熄屏计时（语音/唤醒/通知/手机操作都会调）。 */
    private fun markActivity() {
        sleep = SleepMachine.reduce(sleep, SleepEvent.Activity, nowMs(), prefs.autoSleep).state
        scheduleSleepTimer()
    }

    /**
     * 10 s 空闲熄屏的**精确计时器**（不靠 1 Hz 渲染节拍：那样实测会晚 1~2 s）。
     *
     * 每次“用户相关事件”重排一次；进入熄屏/提示打断就取消。
     */
    private fun scheduleSleepTimer() {
        mainHandler.removeCallbacks(sleepTimer)
        if (phase != GlassesPhase.STARTED) return
        if (sleep.phase != SleepPhase.AWAKE) return
        if (!prefs.autoSleep) return
        val due = sleep.lastActivityMs + SleepMachine.IDLE_TO_SLEEP_MS
        val delay = (due - nowMs()).coerceAtLeast(0L)
        diag.log("SLEEP", "schedule idle timer delay=$delay")
        mainHandler.postDelayed(sleepTimer, delay)
    }

    private fun onSleepTimer() {
        if (phase != GlassesPhase.STARTED) return
        val idleMs = nowMs() - sleep.lastActivityMs
        diag.log("SLEEP", "idle timer fired idleMs=$idleMs phase=${sleep.phase}")
        advanceSleep(SleepEvent.Tick)
        // 没到点（被新活动重置）就按新时间再排一次
        if (sleep.phase == SleepPhase.AWAKE) scheduleSleepTimer()
    }

    /** 通知打断 10 s 的精确计时器（到期回熄屏或留在亮屏，由状态机决定）。 */
    private fun scheduleNoticeTimer() {
        mainHandler.removeCallbacks(noticeTimer)
        if (sleep.phase != SleepPhase.NOTICE_INTERRUPT) return
        val delay = (sleep.noticeUntilMs - nowMs()).coerceAtLeast(0L)
        mainHandler.postDelayed(noticeTimer, delay)
    }

    private fun onNoticeTimer() {
        if (phase != GlassesPhase.STARTED) return
        advanceSleep(SleepEvent.NoticeExpired)
    }

    /** 推进熄屏状态机并执行副作用。 */
    private fun advanceSleep(event: SleepEvent) {
        val transition = SleepMachine.reduce(
            state = sleep,
            event = event,
            nowMs = nowMs(),
            autoSleep = prefs.autoSleep,
            currentScreen = currentScreen(),
        )
        sleep = transition.state
        if (transition.effects.isNotEmpty()) applySleepEffects(transition.effects)
    }

    private fun applySleepEffects(effects: List<SleepEffect>) {
        for (effect in effects) {
            when (effect) {
                SleepEffect.ENTER_SLEEP -> {
                    mainHandler.removeCallbacks(sleepTimer)
                    mainHandler.removeCallbacks(noticeTimer)
                    if (phase != GlassesPhase.STARTED) continue
                    manualScreen = GlassesScreen.Sleep
                    autoNoticeScreen = false
                    noticeReturnScreen = null
                    // 熄屏期间 1 Hz 刷新暂停（无 diff 不发帧，省电、少唤醒）
                    stopRenderTick()
                    dimBrightness()
                    lastScreenId = null
                    renderNow(full = true)
                    diag.log(
                        "SLEEP",
                        "enter return=${sleep.returnScreen?.id ?: "auto"} " +
                            "screen=${GlassesScreen.Sleep.id}",
                    )
                }

                SleepEffect.EXIT_SLEEP -> {
                    mainHandler.removeCallbacks(sleepTimer)
                    mainHandler.removeCallbacks(noticeTimer)
                    // 即使会话已经离开 Started（暂停/关闭）也要把亮度恢复，否则眼镜一直黑
                    restoreBrightnessIfDimmed()
                    if (phase != GlassesPhase.STARTED) continue
                    manualScreen = sleep.returnScreen
                    autoNoticeScreen = false
                    noticeReturnScreen = null
                    startRenderTick()
                    scheduleSleepTimer()
                    lastScreenId = null
                    renderNow(full = true)
                    diag.log("SLEEP", "exit -> ${manualScreen?.id ?: "auto"}")
                }

                SleepEffect.NOTICE_INTERRUPT -> {
                    if (phase != GlassesPhase.STARTED) continue
                    // 亮屏显示提示：记住“熄屏前页面”供 10 s 后回落；1 Hz 恢复用于兜底判定
                    manualScreen = sleep.returnScreen
                    restoreBrightnessIfDimmed()
                    startRenderTick()
                    scheduleNoticeTimer()
                    diag.log("SLEEP", "notice interrupt until=${sleep.noticeUntilMs}")
                }
            }
        }
    }

    /** 熄屏：眼镜显示器亮度降到最低（CXR-L `setGlassBrightness` 0..100）。 */
    private fun dimBrightness() {
        val io = sessionIo ?: return
        if (prefs.brightnessDimmed) return
        // 先记脏标记再下发：即使进程此刻被杀，下次 Started 也会恢复
        prefs.brightnessDimmed = true
        val ok = io.setBrightness(SLEEP_BRIGHTNESS)
        if (!ok) {
            // 下发失败 ⇒ 眼镜亮度没被改（真机该机型/版本该 API 回 9001），撤销标记：
            // 否则每次会话启动都会白试一次“恢复亮度”，日志也会误导。
            prefs.brightnessDimmed = false
        }
        diag.log("DISPLAY", "sleep brightness=$SLEEP_BRIGHTNESS ok=$ok")
    }

    /** 恢复熄灭前的亮度（幂等；成功才清脏标记，失败留到下次 Started 再试）。 */
    private fun restoreBrightnessIfDimmed() {
        if (!prefs.brightnessDimmed) return
        val io = sessionIo ?: return
        val level = prefs.glassesBrightness
        val ok = io.setBrightness(level)
        if (ok) prefs.brightnessDimmed = false
        diag.log("DISPLAY", "restore brightness=$level ok=$ok")
    }

    /** 1 Hz 推进：熄屏计时 + 常听快照（卡片/诊断）。 */
    private fun onRenderTick() {
        advanceSleep(SleepEvent.Tick)
        voiceCommands?.onTick(nowMs())?.let { handleVoiceReply(it) }
        publishVoice()
        publishKeepAlive()
    }

    /** KWS 命中“紫铜紫铜”（主线程）：亮屏 + 进入命令态 + 眼镜提示页“正在识别中”。 */
    private fun handleVoiceWake() {
        if (phase != GlassesPhase.STARTED) {
            diag.log("VOICE", "wake ignored phase=$phase")
            return
        }
        diag.log("VOICE", "wake sleep=${sleep.phase} screen=${currentScreen().id}")
        advanceSleep(SleepEvent.Wake)
        lastUserInputMs = nowMs()
        showVoiceStatus(GlassesVoiceFeedback.recognizingRes(), GlassesVoiceFeedback.RECOGNIZING_TTL_MS)
    }

    /**
     * 一句话识别完成（主线程）。
     *
     * P5c 起：文本只经 [voiceCommands] 在内存里进 NLU/执行；日志仍只记长度/耗时
     * （隐私红线）。未装 P5c 协调器时保持 P5b 的“只识别不执行”。
     */
    private fun handleVoiceCommand(text: String, decodeMs: Long) {
        if (phase != GlassesPhase.STARTED) return
        advanceSleep(SleepEvent.Activity)
        lastUserInputMs = nowMs()
        diag.log("VOICE", "command textLen=${text.length} decodeMs=$decodeMs")
        val center = voiceCommands
        if (center != null) {
            mainHandler.removeCallbacks(voiceConfirmTimer)
            center.onCommand(text) { reply -> post { handleVoiceReply(reply) } }
            return
        }

        // ── P5b 兼容路径（未装配 P5c；屏上不谎报“已生效”）────────────────────
        val sink = voiceCommandSink
        val executed = if (sink == null) {
            false
        } else {
            runCatching { sink.invoke(text) }
                .onFailure { diag.log("VOICE", "command sink threw: ${it.javaClass.simpleName}") }
                .getOrDefault(false)
        }
        diag.log("VOICE", "command feedback executed=$executed textLen=${text.length} (P5b sink)")
        showVoiceStatus(GlassesVoiceFeedback.successRes(executed), NOTICE_SCREEN_TTL_MS)
    }

    /**
     * P5c 回显（主线程）：执行结果/澄清/二次确认/取消都落到**眼镜提示页**（手机 Toast 同一句）。
     *
     * 隐私：这里只处理枚举与结构化参数，**不拼识别原文**。
     */
    private fun handleVoiceReply(reply: VoiceReply) {
        if (phase != GlassesPhase.STARTED) return
        mainHandler.removeCallbacks(voiceConfirmTimer)
        val center = voiceCommands
        lastVoicePlan = center?.lastPlanId
        when (reply) {
            is VoiceReply.Done -> {
                val result = reply.result
                lastVoiceResult = result.prompt.name + if (result.success) ":ok" else ":fail"
                diag.log(
                    "VOICE",
                    "plan=${center?.lastPlanId ?: "-"} result=${result.prompt.name} " +
                        "success=${result.success} effective=${result.effective}",
                )
                if (result.silent) {
                    // 熄屏：提示会把刚黑掉的屏又点亮 —— 静默成功，仅写诊断
                    lastVoiceIntent = center?.lastPlanId
                    return
                }
                val line = GlassesVoiceFeedback.resultLine(result)
                showVoiceStatus(line.res, NOTICE_SCREEN_TTL_MS, *line.args.toTypedArray())
            }

            is VoiceReply.Ask -> {
                lastVoiceIntent = "clarify:${reply.prompt.name}"
                lastVoiceResult = "ask:${reply.prompt.name}"
                diag.log("VOICE", "clarify=${reply.prompt.name}")
                showVoiceStatus(
                    GlassesVoiceFeedback.promptLine(reply.prompt).res,
                    VOICE_ASK_TTL_MS,
                )
            }

            is VoiceReply.Confirm -> {
                lastVoiceIntent = center?.lastPlanId
                lastVoiceResult = "confirm"
                diag.log("VOICE", "confirm pending plan=${center?.lastPlanId ?: "-"}")
                showVoiceStatus(
                    GlassesVoiceFeedback.promptLine(reply.prompt).res,
                    VOICE_CONFIRM_TTL_MS,
                )
                val delay = (reply.deadlineMs - nowMs()).coerceAtLeast(0L)
                mainHandler.postDelayed(voiceConfirmTimer, delay)
            }

            is VoiceReply.Cancelled -> {
                lastVoiceResult = "cancelled"
                diag.log("VOICE", "confirm cancelled/timeout")
                showVoiceStatus(
                    GlassesVoiceFeedback.promptLine(reply.prompt).res,
                    NOTICE_SCREEN_TTL_MS,
                )
            }
        }
    }

    /** 二次确认 10 s 到点：由协调器判定并回“已取消”；重复调用无副作用。 */
    private fun onVoiceConfirmTimer() {
        val reply = voiceCommands?.onTick(nowMs()) ?: return
        handleVoiceReply(reply)
    }

    /** 一句话没识别出来（超时/空文本/异常）：眼镜提示页 + 手机 Toast 同一句“识别失败，请重试”。 */
    private fun handleVoiceCommandFailed(failure: VoiceCommandFailure) {
        if (phase != GlassesPhase.STARTED) return
        advanceSleep(SleepEvent.Activity)
        lastUserInputMs = nowMs()
        diag.log("VOICE", "command failed=${failure.name}")
        showVoiceStatus(GlassesVoiceFeedback.failureRes(), NOTICE_SCREEN_TTL_MS)
    }

    /**
     * 语音状态提示（P5b 追加）：**眼镜提示页** + 手机 Toast，同一条文案。
     *
     * “正在识别中”保留 [GlassesVoiceFeedback.RECOGNIZING_TTL_MS]（覆盖命令态 10 s 超时），
     * 成功/失败 3 s 后自动回原屏；熄屏中先按“通知打断”亮屏，绝不只在手机上提示。
     */
    private fun showVoiceStatus(@StringRes res: Int, ttlMs: Long, vararg args: Any) {
        if (phase != GlassesPhase.STARTED) return
        interruptSleepForNotice()
        val value = GlassesNotice(res, null, args.toList())
        lastNotice = value
        noticeUntilMs = nowMs() + ttlMs
        if (args.isEmpty()) {
            showNoticeScreenFor(res, ttlMs = ttlMs)
        } else {
            showNoticeScreenFor(res, *args, ttlMs = ttlMs)
        }
        _notice.postValue(value)
        lastUserInputMs = nowMs()
        markActivity()
        renderNow(full = true)
    }

    /** 关键通知打断熄屏（§附录 F 定稿）：亮屏显示提示 10 s，之后按开关回落。 */
    private fun interruptSleepForNotice() {
        if (sleep.phase == SleepPhase.AWAKE) {
            markActivity()
            return
        }
        advanceSleep(SleepEvent.NoticeShown)
    }

    // ── P1：屏幕 API（P2 的输入最终调用这里；P1 debug extra 也走同一入口）──────

    /**
     * 指定要显示的屏（主线程；`Started` 前调用只记录，`Started` 后首帧生效）。
     *
     * P2 的单击/双击映射到同一入口；P1 debug extra 也走这里（便于逐屏验收）。
     * 直接指定会清空屏栈（把该屏当成新的根）。
     */
    fun showScreen(screen: GlassesScreen) {
        // 熄屏态下直接指定屏（debug/手机）⇒ 先按“唤醒”收敛状态机，避免屏与状态打架
        if (sleep.phase != SleepPhase.AWAKE) advanceSleep(SleepEvent.Wake)
        manualScreen = screen
        screenHistory.clear()
        autoNoticeScreen = false
        noticeReturnScreen = null
        lastUserInputMs = nowMs()
        markActivity()
        diag.log("SCREEN", "manual screen=${screen.id}")
        renderNow(full = true)
    }

    /** 回到按上下文自动选屏（状态屏 / 未连接屏）。 */
    fun resetScreen() {
        if (sleep.phase != SleepPhase.AWAKE) advanceSleep(SleepEvent.Wake)
        manualScreen = null
        screenHistory.clear()
        autoNoticeScreen = false
        noticeReturnScreen = null
        lastUserInputMs = nowMs()
        markActivity()
        diag.log("SCREEN", "auto screen")
        renderNow(full = true)
    }

    /** 当前实际显示的屏（诊断/debug dump 用）。 */
    fun currentScreen(): GlassesScreen =
        GlassesScreenSelector.current(manualScreen, snapshotFacts())

    // ── P2：AI 键输入 / 屏栈 ────────────────────────────────────────────────

    /**
     * P2 debug：注入一次/两次 AI 键（**走与真机完全相同的 350 ms 判定与动作分发**）。
     *
     * 仅 debug 构建由 `MainActivity` 调用；不改变正式入口。真实 `onAiWake` 无法用
     * adb 模拟（眼镜硬件按键），因此用这个入口验证判定/导航/动作，真机按键由用户按。
     */
    internal fun debugInjectWake(times: Int) {
        val count = times.coerceIn(1, 2)
        diag.log("DEV", "inject AI key x$count")
        handleWake()
        if (count == 2) {
            mainHandler.postDelayed({ handleWake() }, DEBUG_SECOND_WAKE_DELAY_MS)
        }
    }

    /** P2 debug：注入打断（返回上一屏）。 */
    internal fun debugInjectBack() {
        diag.log("DEV", "inject AI interrupt")
        handleInterrupt(true)
    }

    /** P2 debug：临时允许/禁止眼镜切换设备（不写 prefs）。 */
    internal fun setSwitchAllowedForDebug(allowed: Boolean) {
        debugSwitchAllowed = allowed
        diag.log("DEV", "allow glasses switch=$allowed")
    }

    // ── P2：350 ms 判定 → 屏/动作 ──────────────────────────────────────────

    private fun handleWake() {
        if (phase != GlassesPhase.STARTED) {
            wakeReducer.reset()
            return
        }
        // 熄屏页：任意 AI 键手势都先唤醒（用户看不到屏，不该要求“盲按某一下”）
        if (sleep.phase != SleepPhase.AWAKE) {
            wakeReducer.reset()
            mainHandler.removeCallbacks(wakeTimer)
            diag.log("INPUT", "wake from sleep via AI key")
            advanceSleep(SleepEvent.Wake)
            lastUserInputMs = nowMs()
            return
        }
        markActivity()
        applyWakeStep(wakeReducer.onWake(nowMs()))
    }

    private fun onWakeTimer() {
        if (phase != GlassesPhase.STARTED) {
            wakeReducer.reset()
            return
        }
        applyWakeStep(wakeReducer.onTimer(nowMs()))
    }

    private fun applyWakeStep(step: GlassesWakeStep) {
        when (step) {
            GlassesWakeStep.Idle -> Unit
            is GlassesWakeStep.Wait -> {
                mainHandler.removeCallbacks(wakeTimer)
                mainHandler.postDelayed(wakeTimer, step.delayMs)
            }

            is GlassesWakeStep.Emit -> {
                mainHandler.removeCallbacks(wakeTimer)
                // ★ 双击：这里只发一次 DOUBLE；单击计时器已被取消 ⇒ 不会补发单击
                dispatchGesture(step.gesture)
                // 主线程长阻塞时旧按键按单击处理，同时还有一次新按键在等
                step.nextDelayMs?.let { mainHandler.postDelayed(wakeTimer, it) }
            }
        }
    }

    private fun dispatchGesture(gesture: GlassesGesture) {
        val screen = currentScreen()
        val intent = GlassesInputMap.intentOf(screen, gesture)
        lastUserInputMs = nowMs()
        markActivity()
        lastGesture = "${gesture.name}@${screen.id}"
        diag.log("INPUT", "gesture=${gesture.name} screen=${screen.id} intent=${intent.javaClass.simpleName}")
        when (intent) {
            GlassesIntent.WakeFromSleep -> advanceSleep(SleepEvent.Wake)
            GlassesIntent.ShowDevices -> pushScreen(GlassesScreen.Devices(0))
            GlassesIntent.ShowSwitch -> openSwitchScreen()
            GlassesIntent.ShowCamera -> pushScreen(GlassesScreen.Camera)
            GlassesIntent.NextPage -> nextDevicesPage(screen)
            GlassesIntent.Capture -> capturePhoto()
            GlassesIntent.TogglePause -> togglePauseResume()
            GlassesIntent.SwitchDevice -> confirmSwitchDevice()
            GlassesIntent.ToggleMode -> toggleCaptureMode()
            GlassesIntent.Retry -> {
                // 只重算/重渲染；眼镜永不发起连接（REQ §15）
                diag.log("INPUT", "retry render (no connect from glasses)")
                renderNow(full = true)
            }

            GlassesIntent.DismissNotice -> closeNoticeScreen()
            GlassesIntent.Back -> handleInterrupt(true)
        }
    }

    private fun handleInterrupt(active: Boolean) {
        if (!active) return
        if (phase != GlassesPhase.STARTED) return
        // 打断优先：清掉尚在 350 ms 窗口里的单击，避免“返回后又触发一次动作”
        wakeReducer.reset()
        mainHandler.removeCallbacks(wakeTimer)
        lastUserInputMs = nowMs()
        // 熄屏页：打断键同样先亮屏（返回语义在熄屏时没有意义）
        if (sleep.phase != SleepPhase.AWAKE) {
            diag.log("INPUT", "interrupt wakes sleep")
            advanceSleep(SleepEvent.Wake)
            return
        }
        markActivity()
        diag.log("INPUT", "interrupt/back screen=${currentScreen().id}")
        if (autoNoticeScreen) {
            closeNoticeScreen()
            return
        }
        if (!popScreen()) diag.log("INPUT", "back ignored (already auto root)")
    }

    /** 屏栈推进：元素 `null` = 回到自动选屏。 */
    private fun pushScreen(next: GlassesScreen) {
        if (autoNoticeScreen) return
        screenHistory.addLast(manualScreen)
        manualScreen = next
        lastUserInputMs = nowMs()
        diag.log("SCREEN", "push ${next.id} depth=${screenHistory.size}")
        renderNow(full = true)
    }

    /** 返回上一屏；返回 false = 已经在自动根屏（无栈可退）。 */
    private fun popScreen(): Boolean {
        if (autoNoticeScreen) {
            closeNoticeScreen()
            return true
        }
        if (screenHistory.isEmpty()) {
            if (manualScreen == null) return false
            manualScreen = null
        } else {
            manualScreen = screenHistory.removeLast()
        }
        lastUserInputMs = nowMs()
        diag.log("SCREEN", "pop -> ${manualScreen?.id ?: "auto"} depth=${screenHistory.size}")
        renderNow(full = true)
        return true
    }

    /** 关闭临时提示屏（恢复被它盖住的那一屏；没有则回自动）。 */
    private fun closeNoticeScreen() {
        // 熄屏被通知打断时的“关闭”= 按开关决定回熄屏还是留在亮屏（附录 F 定稿）
        if (sleep.phase == SleepPhase.NOTICE_INTERRUPT) {
            advanceSleep(SleepEvent.NoticeDismissed)
            diag.log("SCREEN", "sleep notice closed -> sleep=${sleep.phase}")
            return
        }
        autoNoticeScreen = false
        manualScreen = noticeReturnScreen
        noticeReturnScreen = null
        noticeScreenTtlMs = NOTICE_SCREEN_TTL_MS
        lastUserInputMs = nowMs()
        diag.log("SCREEN", "notice closed -> ${manualScreen?.id ?: "auto"}")
        renderNow(full = true)
    }

    /** 进切换屏：每次进入把高亮轮转到“当前设备的下一台”，避免只有一个设备可选。 */
    private fun openSwitchScreen() {
        val rows = directory.rows(snapshotSummary(), DeveloperMode.isEnabled())
        if (rows.isEmpty()) {
            notice(R.string.glasses_line_no_paired, "switch: no paired rows")
            return
        }
        switchEntryCount += 1
        val current = directory.currentIndex(rows)
        val highlight = if (current >= 0) {
            (current + switchEntryCount) % rows.size
        } else {
            0
        }
        pushScreen(GlassesScreen.Switch(highlight))
    }

    private fun nextDevicesPage(screen: GlassesScreen) {
        val devices = screen as? GlassesScreen.Devices ?: return
        val rows = directory.rows(snapshotSummary(), DeveloperMode.isEnabled())
        val pageCount = directory.page(rows, 0).pageCount
        val next = if (pageCount <= 1) 0 else (devices.normalizedPage() + 1) % pageCount
        manualScreen = devices.copy(page = next)
        lastUserInputMs = nowMs()
        diag.log("SCREEN", "devices page=${next + 1}/$pageCount")
        renderNow(full = true)
    }

    /**
     * 状态屏双击：暂停/继续（`0x23`，经 [GlassesDeviceActions] 复用既有命令通道）。
     *
     * 方向由设备回报的播放状态决定（`0x27` 的暂停位）：已暂停 ⇒ 继续，否则 ⇒ 暂停。
     */
    private fun togglePauseResume() {
        val facts = snapshotFacts()
        if (!facts.connected) {
            notice(R.string.glasses_notice_not_connected, "pause: no device")
            return
        }
        val pause = facts.playState != GlassesPlayState.PAUSED
        val sent = actions?.pauseResume(pause) ?: false
        diag.log("ACTION", "pauseResume pause=$pause sent=$sent play=${facts.playState}")
        if (!sent) {
            notice(R.string.glasses_notice_action_failed, "pauseResume write failed")
        } else {
            notice(
                if (pause) R.string.glasses_notice_pause_sent else R.string.glasses_notice_resume_sent
            )
        }
    }

    /**
     * 切换屏双击：确认高亮设备。
     *
     * 遵守 REQ §15：默认 `allowGlassesSwitch=false` 时只提示“请在手机端切换”，不调
     * `requestUserConnect`；打开开关（或 P2 debug 临时放开）才经由 [GlassesDeviceActions]。
     */
    private fun confirmSwitchDevice() {
        val screen = currentScreen() as? GlassesScreen.Switch ?: return
        val rows = directory.rows(snapshotSummary(), DeveloperMode.isEnabled())
        if (rows.isEmpty()) {
            notice(R.string.glasses_line_no_paired, "switch: no rows")
            return
        }
        val highlight = screen.normalizedHighlight().coerceIn(0, rows.size - 1)
        val target = rows[highlight]
        val summary = snapshotSummary()
        if (target.connected || (summary.connected && target.mac.equals(summary.currentMac, true))) {
            notice(R.string.glasses_notice_already_current, "switch: already ${target.mac}")
            return
        }
        val allowed = debugSwitchAllowed ?: prefs.allowGlassesSwitch
        if (!allowed) {
            notice(R.string.glasses_notice_switch_off, "switch disabled by prefs")
            return
        }
        val accepted = actions?.switchDevice(target.mac) ?: false
        diag.log("ACTION", "switchDevice mac=${target.mac} accepted=$accepted")
        if (accepted) {
            switchEntryCount = 0
            notice(R.string.glasses_notice_switching)
            renderNow(full = true)
        } else {
            notice(R.string.glasses_notice_switch_failed, "switch rejected")
        }
    }

    /**
     * 拍照屏双击 / 语音“单张/多张模式”：写自己的 [GlassesPrefs]，不影响手机主设置。
     */
    private fun toggleCaptureMode() {
        val next = when (captureMode()) {
            GlassesCaptureMode.SINGLE -> GlassesCaptureMode.MULTI
            GlassesCaptureMode.MULTI -> GlassesCaptureMode.SINGLE
        }
        applyCaptureMode(next, announce = true)
        lastUserInputMs = nowMs()
        diag.log("ACTION", "capture mode=${next.id}")
    }

    /**
     * P3：切换拍照模式的唯一实现（屏显/debug 覆盖/pending 一起收敛）。
     *
     * P3c：切模式时丢弃尚未开始的 pending（避免“待生成”跨模式跑到另一条生成链）；
     * 已经受理的生成不取消。
     *
     * @param announce true = 立即给“已切换单张/多张模式”提示（屏上双击切模式）；
     *   false = 语音切换：结果行由语音协调器统一回显，避免两条提示抢屏。
     */
    private fun applyCaptureMode(mode: GlassesCaptureMode, announce: Boolean) {
        prefs.captureMode = mode
        // P1 debug 的模式覆盖也要跟着走，否则验收时屏上不变化
        debugModeOverride = mode
        autoGenPending.clear()
        if (announce) {
            notice(
                if (mode == GlassesCaptureMode.MULTI) R.string.glasses_notice_mode_multi
                else R.string.glasses_notice_mode_single
            )
        }
        renderNow(full = true)
    }

    private fun sourceOf(owner: GenerationController.Owner): CuSource =
        when (owner) {
            GenerationController.Owner.PHONE_QUEUE -> CuSource.PHONE_QUEUE
            GenerationController.Owner.GLASSES_SINGLE -> CuSource.GLASSES_SINGLE
        }

    /**
     * P1 验收：把当前屏的 `getCurrentCustomViewData()` 追加到
     * `files/glasses/p1_screens.txt`（不注册低层回调，不影响拍照）。
     */
    fun requestScreenDump() {
        pendingDump = true
        if (phase == GlassesPhase.STARTED) {
            renderNow(full = true)
            scheduleDump()
        } else {
            diag.log("DUMP", "queued until Started (phase=$phase)")
        }
    }

    // ── P1 debug（仅 debug 构建由 MainActivity 调用；不改正式行为/不落盘业务数据）──

    /**
     * 注入 3 台样例设备用于屏内容验收；只影响渲染入参，不写回 [GlassesDeviceFacts]。
     *
     * Home 改造：夹具只覆盖**设备类**事实（连接/电量/播放/亮度/温度）；
     * 文件状态（生成中/已生成/已发送/年龄）始终来自真实聚合器，避免夹具把四态写死。
     */
    internal fun applyDebugScene() {
        val rows = listOf(
            GlassesPairedDevice(1, "AA:BB:CC:00:00:42", "CUSO4_00000042", 42, PairedState.S2, false),
            GlassesPairedDevice(2, "AA:BB:CC:00:00:18", "CUSO4_00000018", 18, PairedState.S3, true),
            GlassesPairedDevice(3, "AA:BB:CC:00:00:07", "CUSO4_00000007", 7, PairedState.S1, false),
        )
        debugSummary = GlassesDeviceSummary(
            total = rows.size,
            currentName = "CUSO4_00000018",
            currentMac = rows[1].mac,
            connected = true,
            rows = rows,
        )
        debugFacts = GlassesFacts(
            connected = true,
            deviceName = "CUSO4_00000018",
            batteryPercent = 87,
            charging = false,
            lowBattery = false,
            playState = GlassesPlayState.PLAYING,
            brightnessPercent = 60,
            temperatureC = 41.2f,
        )
        diag.log("DEV", "P1 device fixture applied (3 devices, 1 connected; file facts stay real)")
        renderNow(full = true)
    }

    /**
     * Home 验收：覆盖状态屏“文件状态”四态（`null` = 回到真实事实）。
     *
     * 只改渲染入参；生产路径永远不会调用（debug extra 在 `MainActivity` 里 gate 住）。
     */
    internal fun setDebugFileStatus(status: GlassesFileStatus?) {
        debugFileStatus = status
        diag.log("DEV", "file status override=${status?.id ?: "auto"}")
        renderNow(full = true)
    }

    /** 直接显示提示屏（debug 验收低电/错误/已生成三类自然语言）。 */
    internal fun showDebugNotice(kind: GlassesDebugNotice) {
        val text = GlassesText.of(kind.textRes)
        lastNotice = GlassesNotice(kind.textRes)
        noticeUntilMs = nowMs() + NOTICE_TTL_MS
        // 熄屏中的提示同样走“打断亮屏”（真机验收用同一条生产路径）
        interruptSleepForNotice()
        autoNoticeScreen = false
        noticeReturnScreen = null
        manualScreen = GlassesScreen.Notice(text)
        diag.log("DEV", "P1 notice screen=${kind.id}")
        renderNow(full = true)
    }

    /**
     * P5b debug：注入一次**生产路径**的关键提示（`notice()`，不是直接设屏）。
     *
     * 用途：真机验收“通知打断熄屏 → 亮屏 10 s → 回熄屏”的完整链路。
     */
    internal fun debugInjectScreenWorthyNotice() {
        diag.log("DEV", "inject screen-worthy notice (sleep interrupt path)")
        notice(R.string.glasses_notice_generated_ready)
    }

    /**
     * P5b debug：注入一次**语音状态提示**（走生产的 [showVoiceStatus] 路径）。
     *
     * `recognizing|success|pending|failed` 四值，覆盖“正在识别中 / 识别成功，已生效 /
     * 已识别，下一版执行 / 识别失败，请重试”。用于真机验收提示页，不依赖真人说话。
     */
    internal fun debugInjectVoiceStatus(kind: String?) {
        val normalized = kind?.trim()?.lowercase()
        val res = when (normalized) {
            "recognizing", "listening" -> GlassesVoiceFeedback.recognizingRes()
            "success", "ok", "done" -> GlassesVoiceFeedback.successRes(executed = true)
            "pending", "heard" -> GlassesVoiceFeedback.successRes(executed = false)
            "failed", "fail", "error" -> GlassesVoiceFeedback.failureRes()
            else -> return
        }
        val ttl = if (normalized == "recognizing" || normalized == "listening") {
            GlassesVoiceFeedback.RECOGNIZING_TTL_MS
        } else {
            NOTICE_SCREEN_TTL_MS
        }
        diag.log("DEV", "inject voice status=$normalized")
        showVoiceStatus(res, ttl)
    }

    /** P5b debug：立即写一次诊断报告（含常听计数/熄屏/保活；**不含音频与识别文本**）。 */
    internal fun debugWriteP5bReport() {
        diag.log("DEV", "write P5b report")
        writeReport("p5b")
        voice?.let { port ->
            val status = port.status()
            diag.log(
                "VOICE",
                "report enabled=${status.enabled} state=${status.state} bytes=${status.audioBytes} " +
                    "frames=${status.frames} wake=${status.kwsHits} cmd=${status.commands} " +
                    "timeout=${status.timeouts} textLen=${status.lastTextLen} ready=${status.engineReady}",
            )
        }
        writeReport("p5b_voice")
    }

    /** 临时覆盖拍照模式（只影响屏内容；不写 [GlassesPrefs]，避免把验收偏好留在用户数据里）。 */
    internal fun setCaptureModeForDebug(mode: GlassesCaptureMode) {
        debugModeOverride = mode
        diag.log("DEV", "P1 capture mode=${mode.id}")
        renderNow(full = true)
    }

    /** P0 开发者入口：立即再做一次低层探测/屏幕内容读回（不改变会话）。 */
    fun probeNow() {
        if (phase != GlassesPhase.STARTED) {
            diag.log("PROBE", "probeNow ignored: phase=$phase")
            notice(R.string.glasses_not_ready, "phase=${phase.name}")
            return
        }
        runProbe("manual")
    }

    /** `MainActivity.onActivityResult` 转发；返回 true = 本次结果属于眼镜授权。 */
    fun onActivityResult(resultCode: Int, data: Intent?): Boolean {
        val outcome = auth.parse(resultCode, data) ?: return false
        post { handleAuthOutcome(outcome) }
        return true
    }

    /** `MainActivity.onRequestPermissionsResult` 转发。 */
    fun onPermissionsResult(activity: Activity, requestCode: Int, grantResults: IntArray) {
        if (requestCode != REQUEST_BT_PERMISSIONS) return
        if (grantResults.isNotEmpty() && grantResults.all { it == PackageManager.PERMISSION_GRANTED }) {
            diag.log("PERM", "bluetooth permissions granted; retry connect")
            connect(activity)
        } else {
            diag.log("PERM", "bluetooth permissions denied")
            block(GlassesBlocker.NeedBtPermission, GlassesNotice(R.string.glasses_need_bluetooth))
        }
    }

    fun onAppForeground() {
        diag.log("APP", "foreground (phase=$phase)")
        // 回前台整屏重发一次：后台期间 Paused/设备变化可能让旧帧过期（V2 §4.3）
        if (phase == GlassesPhase.STARTED) renderNow(full = true)
    }

    fun onAppBackground() {
        diag.log("APP", "background (phase=$phase)")
    }

    fun onTrimMemory(level: Int) {
        diag.log("APP", "onTrimMemory level=$level")
    }

    fun onNoticeShown() {
        if (_notice.value != null) _notice.postValue(null)
    }

    /** 释放（测试/进程收尾）：关闭会话、摘回调、清 token。 */
    fun release() {
        diag.log("SESSION", "release")
        stopVoiceAndAudio()
        restoreBrightnessIfDimmed()
        runCatching { (voice as? java.io.Closeable)?.close() }
        sessionIo?.detach()
        resetSleep()
        bgHintShown = false
        autoCaptureOnStart = false
        probeScheduled = false
        pendingDump = false
        debugFacts = null
        debugSummary = null
        debugModeOverride = null
        debugFileStatus = null
        manualScreen = null
        screenHistory.clear()
        switchEntryCount = 0
        debugSwitchAllowed = null
        wakeReducer.reset()
        autoGenPending.clear()
        lastAutoGenAction = "-"
        singleRunId = 0
        singlePhoto.reset()
        lastNotice = null
        autoNoticeScreen = false
        noticeReturnScreen = null
        mainHandler.removeCallbacks(wakeTimer)
        stopRenderTick()
        aggregator?.stop()
        stopGenerationObserver()
        GlassesDeviceFacts.listener = null
        photos.detach()
        input.detach()
        renderer.detach()
        val old = session
        session = null
        runCatching { old?.close() }
        auth.clearToken("release")
        phase = GlassesPhase.IDLE
        blocker = null
        closeReason = null
        lastError = null
        lastPausedReason = null
        sinceMs = nowMs()
        publish()
    }

    // ══════════════════════════════════════════════════════════════════════
    // create / connect
    // ══════════════════════════════════════════════════════════════════════

    private fun startSession(): GlassesStart {
        if (phase != GlassesPhase.IDLE) {
            diag.log("SESSION", "startSession ignored (phase=$phase)")
            return GlassesStart.Connecting
        }
        transition(GlassesEvent.AuthSucceeded)
        val token = auth.tokenOrNull() ?: run {
            auth.clearToken("no token before create")
            transition(GlassesEvent.AuthFailed(canceled = true))
            block(GlassesBlocker.NeedAuthorization, GlassesNotice(R.string.glasses_need_auth))
            return GlassesStart.Failed(null)
        }
        if (token.isBlank()) {
            auth.clearToken("blank token before create")
            transition(GlassesEvent.AuthFailed(canceled = true))
            block(GlassesBlocker.NeedAuthorization, GlassesNotice(R.string.glasses_need_auth))
            return GlassesStart.Failed(null)
        }

        val config = SessionConfig(
            sessionType = SessionType.CUSTOM_VIEW,
            glassesPackageName = "",
            aiInterceptMode = AiInterceptMode.BLOCK_AI,
            terminatingGracePeriodMs = TERMINATING_GRACE_MS,
            timeouts = SessionTimeouts(),
            viewData = renderer.initialViewData(),
            viewIconData = null,
            glassesActivityName = null,
            glassesApkPath = null,
        )
        diag.log(
            "SESSION",
            "SessionConfig CUSTOM_VIEW/BLOCK_AI viewData=${config.viewData?.length ?: 0}B noIcons"
        )

        val created = try {
            // 防御：上次异常退出可能留下会话；create 前先关掉（SDK 约定一个 Manager 只有一个 Session）
            runCatching { auth.currentManagerOrNull()?.getSession()?.close() }
            auth.manager().create(config)
        } catch (t: Throwable) {
            diag.log("SESSION", "create failed: ${t.javaClass.simpleName}")
            cleanupFailedStart(null)
            return GlassesStart.Failed(null)
        }

        session = created
        // 回调必须在 connect 之前注册（V2 §2.5）
        created.addLifecycleCallback(lifecycleCallback)
        renderer.attach(created)
        photos.attach(created)
        input.attach(created)
        blocker = null
        publish()

        try {
            created.connect(token)
            diag.log("SESSION", "connect(token) sent; waiting onConnectResult/onSessionStarted")
        } catch (t: Throwable) {
            diag.log("SESSION", "connect threw: ${t.javaClass.simpleName}")
            cleanupFailedStart(null)
            return GlassesStart.Failed(null)
        }
        return GlassesStart.Connecting
    }

    private fun cleanupFailedStart(code: SessionErrorCode?) {
        lastError = code
        val old = session
        session = null
        runCatching { old?.removeLifecycleCallback(lifecycleCallback) }
        photos.detach()
        input.detach()
        renderer.detach()
        runCatching { old?.close() }
        transition(GlassesEvent.ConnectFailed(code))
        val mapped = GlassesErrorMapper.blockerFor(code)
        blocker = mapped
        publish()
        _notice.postValue(GlassesErrorMapper.noticeFor(code))
    }

    // ══════════════════════════════════════════════════════════════════════
    // SDK 回调（全部 post 回主线程）
    // ══════════════════════════════════════════════════════════════════════

    private val lifecycleCallback = object : ISessionLifecycleCbk {
        override fun onSessionStarted() = post { handleStarted() }
        override fun onSessionPaused(reason: PausedReason) = post { handlePaused(reason) }
        override fun onSessionResumed() = post { handleResumed() }
        override fun onSessionTerminating(reason: TerminatingReason, gracePeriodMs: Long) =
            post { handleTerminating(reason, gracePeriodMs) }

        override fun onSessionClosed(reason: CloseReason) = post { handleClosed(reason) }
        override fun onConnectResult(success: Boolean, errorCode: SessionErrorCode?) =
            post { handleConnectResult(success, errorCode) }
    }

    private fun handleConnectResult(success: Boolean, code: SessionErrorCode?) {
        if (phase != GlassesPhase.STARTING) {
            diag.log("SESSION", "onConnectResult ignored (phase=$phase)")
            return
        }
        if (success) {
            // connect 成功 ≠ 能力可用；继续等 onSessionStarted（V2 §3.8）
            diag.log("SESSION", "onConnectResult success; waiting onSessionStarted")
            transition(GlassesEvent.ConnectAccepted)
        } else {
            diag.log("SESSION", "onConnectResult failed code=${code?.name ?: "null"}")
            cleanupFailedStart(code)
        }
    }

    private fun handleStarted() {
        val started = session
        if (started == null) {
            diag.log("SESSION", "onSessionStarted ignored (session=null)")
            return
        }
        transition(GlassesEvent.SessionStarted)
        renderer.attach(started)
        renderer.open()
        photos.arm()
        sessionIo?.attach(started)
        aggregator?.start()
        startGenerationObserver()
        blocker = null
        lastError = null
        lastPausedReason = null
        shotCount = 0
        lastShotIndex = 0
        lastScreenId = null
        lowBatteryNotified = false
        autoNoticeScreen = false
        noticeReturnScreen = null
        screenHistory.clear()
        lastUserInputMs = nowMs()
        switchEntryCount = 0
        debugSwitchAllowed = null
        wakeReducer.reset()
        // P5b：本次会话的熄屏/保活提示重新计数
        resetSleep()
        bgHintShown = false
        // 上次进程在熄屏期间被杀 ⇒ 眼镜亮度可能还是“最低”，先恢复再干别的
        restoreBrightnessIfDimmed()
        GlassesDeviceFacts.listener = deviceFactsListener
        startRenderTick()
        notice(R.string.glasses_connected)
        // P5b：常听（音频流 + 管线 + 前台服务）——Started 即开，后台/锁屏不中断
        startVoiceAndAudio()
        // P5b：10 s 空闲熄屏计时从“本次 Started”起算
        scheduleSleepTimer()
        // 首屏整屏下发（覆盖 connect 时的“正在连接”初始文本）
        renderNow(full = true)
        diag.log(
            "SESSION",
            "Started device=${GlassesDeviceFacts.summary} screen=${currentScreen().id} " +
                "listen=${prefs.listenEnabled} autoSleep=${prefs.autoSleep}",
        )
        writeReport("started")

        if (autoCaptureOnStart) {
            autoCaptureOnStart = false
            mainHandler.postDelayed({ capturePhoto() }, AUTO_CAPTURE_DELAY_MS)
        }
    }

    private fun handlePaused(reason: PausedReason) {
        if (phase != GlassesPhase.STARTED) {
            diag.log("SESSION", "onSessionPaused ignored (phase=$phase)")
            return
        }
        lastPausedReason = reason
        transition(GlassesEvent.SessionPaused(reason))
        stopRenderTick()
        mainHandler.removeCallbacks(wakeTimer)
        wakeReducer.reset()
        GlassesDeviceFacts.listener = null
        // P5b：会话暂停 ⇒ 音频流一定收不到数据，停管线与前台服务（恢复后重开）
        stopVoiceAndAudio()
        restoreBrightnessIfDimmed()
        resetSleep()
        notice(R.string.glasses_paused, "paused=${reason.name}")
    }

    private fun handleResumed() {
        if (phase != GlassesPhase.PAUSED) {
            diag.log("SESSION", "onSessionResumed ignored (phase=$phase)")
            return
        }
        transition(GlassesEvent.SessionResumed)
        renderer.resume()
        photos.arm()
        GlassesDeviceFacts.listener = deviceFactsListener
        startRenderTick()
        resetSleep()
        startVoiceAndAudio()
        scheduleSleepTimer()
        notice(R.string.glasses_resumed)
        renderNow(full = true)
    }

    private fun handleTerminating(reason: TerminatingReason, gracePeriodMs: Long) {
        diag.log("SESSION", "onSessionTerminating reason=${reason.name} grace=${gracePeriodMs}ms")
        transition(GlassesEvent.SessionTerminating(reason))
        stopRenderTick()
        GlassesDeviceFacts.listener = null
        stopVoiceAndAudio()
        restoreBrightnessIfDimmed()
        resetSleep()
    }

    private fun handleClosed(reason: CloseReason) {
        if (phase == GlassesPhase.IDLE) {
            diag.log("SESSION", "onSessionClosed ignored (already IDLE)")
            return
        }
        diag.log("SESSION", "onSessionClosed reason=${reason.name}")
        closeReason = reason
        // P5b：会话关闭 ⇒ 停常听、退前台服务、恢复熄屏前的亮度
        stopVoiceAndAudio()
        restoreBrightnessIfDimmed()
        resetSleep()
        session = null
        stopRenderTick()
        aggregator?.stop()
        stopGenerationObserver()
        mainHandler.removeCallbacks(wakeTimer)
        wakeReducer.reset()
        autoGenPending.clear()
        lastAutoGenAction = "-"
        pendingDump = false
        manualScreen = null
        screenHistory.clear()
        switchEntryCount = 0
        debugSwitchAllowed = null
        lastNotice = null
        lowBatteryNotified = false
        autoNoticeScreen = false
        noticeReturnScreen = null
        shotCount = 0
        lastShotIndex = 0
        lastScreenId = null
        GlassesDeviceFacts.listener = null
        transition(GlassesEvent.SessionClosed(reason))
        renderer.detach()
        photos.detach()
        input.detach()
        blocker = if (reason == CloseReason.USER_CLOSED || reason == CloseReason.GLASSES_EXIT) {
            null
        } else {
            GlassesErrorMapper.blockerFor(reason)
        }
        lastError = null
        publish()
        _notice.postValue(GlassesErrorMapper.noticeFor(reason))
        writeReport("closed")
    }

    private fun handleAuthOutcome(outcome: GlassesAuthOutcome) {
        when (outcome) {
            GlassesAuthOutcome.Success -> {
                diag.log("AUTH", "authorization success; creating session")
                blocker = null
                publish()
                startSession()
            }

            is GlassesAuthOutcome.Failed -> {
                val mapped = GlassesBlocker.AuthDenied(outcome.canceled)
                blocker = mapped
                transition(GlassesEvent.AuthFailed(outcome.canceled))
                val res = if (outcome.canceled) R.string.glasses_auth_canceled
                else R.string.glasses_need_auth
                _notice.postValue(
                    GlassesNotice(
                        textRes = res,
                        devDetail = outcome.code?.let { "code=${it.name}(${it.code})" },
                    )
                )
            }
        }
    }

    // ══════════════════════════════════════════════════════════════════════
    // 拍照 / 探测
    // ══════════════════════════════════════════════════════════════════════

    private fun handlePhoto(photo: GlassesPhoto) {
        shotCount += 1
        lastShotIndex = shotCount
        diag.log("PHOTO", "ready ${photo.file.name} ${photo.width}x${photo.height} ${photo.bytes}B")
        writeReport(
            "photo",
            "photo=${photo.file.absolutePath} ${photo.width}x${photo.height} ${photo.bytes}B " +
                "elapsed=${photo.elapsedMs}ms sha256=${photo.sha256}"
        )

        // P3e：一次拍照只拍 1 张；落点由当前模式决定（单张槽替换 / 多张队列追加）。
        when (captureMode().photoLane()) {
            GlassesPhotoLane.SINGLE_SLOT -> handleSinglePhoto(photo)
            GlassesPhotoLane.MULTI_QUEUE -> handleMultiPhoto(photo)
        }
        renderNow(full = false)
    }

    /**
     * 单张模式：**先清空图片队列，再把这张照片入队**（照片始终进图片页）。
     * 清空包括用户自己加的图片/GIF/视频/文字/导入素材。
     */
    private fun handleSinglePhoto(photo: GlassesPhoto) {
        val old = singlePhoto.replace(photo.file)
        diag.log(
            "PHOTO",
            "single kept latest file=${photo.file.name} replaced=${old?.name ?: "-"}",
        )
        val port = queuePort()
        if (port == null) {
            diag.log("PHOTO", "queue port missing; photo kept on disk only")
            lastVoiceCapturePrompt = VoicePrompt.FAIL_NOT_READY
            notice(R.string.glasses_notice_need_app, "queue port missing")
            finishVoicePhoto(false)
            scheduleProbe("after_photo")
            return
        }
        diag.log("PHOTO", "single append with clear (queue replaced by this photo)")
        port.appendPhoto(
            photo.file,
            GlassesPhotoQueuePolicy.SINGLE_PHOTO_STAY_MS,
            clearQueue = true,
        ) { outcome -> post { handleAppendOutcome(photo, outcome) } }
        scheduleProbe("after_photo")
    }

    /**
     * P3 多张模式：追加到既有图片队列末尾；**拍照无最小间隔**（P3c 删除 5 s）。
     *
     * 入队成功后由 [requestAutoGen] 决定：autoGen 开 ⇒ 立刻生成；生成中 ⇒ 只记 pending。
     * 绝不调用 `ImageQueueViewModel.addImages`（P0 路径的 cancelGeneration + clear）。
     */
    private fun handleMultiPhoto(photo: GlassesPhoto) {
        val port = queuePort()
        if (port == null) {
            diag.log("PHOTO", "queue port missing; photo kept on disk only")
            lastVoiceCapturePrompt = VoicePrompt.FAIL_NOT_READY
            notice(R.string.glasses_notice_need_app, "queue port missing")
            finishVoicePhoto(false)
            scheduleProbe("after_photo")
            return
        }
        // P3c：不传间隔；用端口默认的“这一张停留 1 s”（播放停留，不是拍照间隔）。
        val clear = captureMode() == GlassesCaptureMode.SINGLE ||
            runCatching { port.hasBlockingMaterial() }.getOrDefault(false)
        diag.log("PHOTO", "multi append clear=$clear (queue=${port.queueSize()}/${port.capacity()})")
        port.appendPhoto(photo.file, clearQueue = clear) { outcome ->
            post { handleAppendOutcome(photo, outcome) }
        }
        scheduleProbe("after_photo")
    }

    /** 照片入队结果（主线程）：成功给“已加入队列（第 N 项）”，失败给具体原因。 */
    private fun handleAppendOutcome(photo: GlassesPhoto, outcome: GlassesAppendResult) {
        when (outcome) {
            is GlassesAppendResult.Ok -> {
                diag.log(
                    "PHOTO",
                    "appended queue index=${outcome.index} total=${outcome.total} file=${photo.file.name}"
                )
                notice(R.string.glasses_notice_added_queue, null, outcome.total)
                writeReport("photo_queue", "index=${outcome.index} total=${outcome.total}")
                finishVoicePhoto(true)
                requestAutoGen(GlassesAutoGenKind.MULTI)
            }

            is GlassesAppendResult.Rejected -> {
                val res = when (outcome.reason) {
                    GlassesAppendReject.IMPORTED,
                    GlassesAppendReject.OTHER_MATERIAL -> R.string.glasses_notice_queue_other

                    GlassesAppendReject.FULL -> R.string.glasses_notice_queue_full
                    GlassesAppendReject.IMAGE_FAILED -> R.string.glasses_photo_failed
                }
                diag.log("PHOTO", "append rejected: ${outcome.reason.name}")
                lastVoiceCapturePrompt = if (outcome.reason == GlassesAppendReject.IMAGE_FAILED) {
                    VoicePrompt.FAIL_CAPTURE
                } else {
                    VoicePrompt.FAIL_GENERIC
                }
                notice(res, "append=${outcome.reason.name}")
                writeReport("photo_append_failed", "reason=${outcome.reason.name}")
                finishVoicePhoto(false)
            }
        }
        renderNow(full = false)
    }

    /**
     * P3c：拍照后的 autoGen 唯一入口。
     *
     *  · 开关关 ⇒ 返回 [GlassesAutoGenAction.Off]（只入队/替换）；
     *  · 有生成在跑 ⇒ pending（数量上限 1，只保留最新一张）；
     *  · 空闲 ⇒ 立刻启动单张直生 / 队列生成；如果启动瞬间发现生成刚被受理，则放回 pending。
     */
    private fun requestAutoGen(kind: GlassesAutoGenKind): GlassesAutoGenAction {
        if (phase != GlassesPhase.STARTED) {
            autoGenPending.clear()
            lastAutoGenAction = "skip:notStarted"
            return GlassesAutoGenAction.Off
        }
        val action = autoGenPending.onPhoto(
            autoGen = prefs.autoGen,
            generating = GenerationController.isRunning(),
            kind = kind,
        )
        lastAutoGenAction = when (action) {
            GlassesAutoGenAction.Off -> "off:${kind.name}"
            is GlassesAutoGenAction.Pending -> "pending:${kind.name}"
            GlassesAutoGenAction.GenerateNow -> "now:${kind.name}"
        }
        diag.log(
            "AUTOGEN",
            "photo kind=${kind.name} action=$lastAutoGenAction " +
                "running=${GenerationController.isRunning()} " +
                "owner=${GenerationController.activeOwner()}",
        )
        when (action) {
            GlassesAutoGenAction.Off, is GlassesAutoGenAction.Pending -> Unit

            GlassesAutoGenAction.GenerateNow -> when (kind) {
                GlassesAutoGenKind.SINGLE -> {
                    val start = startSingleGeneration()
                    if (start is GlassesSingleStart.Denied &&
                        start.prompt == VoicePrompt.FAIL_ALREADY_RUNNING
                    ) {
                        autoGenPending.defer(kind)
                        lastAutoGenAction = "defer:${kind.name}"
                    }
                }

                GlassesAutoGenKind.MULTI -> {
                    if (!startMultiGenerationNow() && GenerationController.isRunning()) {
                        autoGenPending.defer(kind)
                        lastAutoGenAction = "defer:${kind.name}"
                    }
                }
            }
        }
        return action
    }

    /**
     * P3c：立刻用既有 `GlassesQueuePort.generate()`（= 图片页同一条 `generateCuFile`）生成。
     *
     * @return true = 已受理；false = 端口/队列/模式不允许（调用方按是否忙决定是否 pending）
     */
    private fun startMultiGenerationNow(): Boolean {
        if (phase != GlassesPhase.STARTED) return false
        // 单张与多张现在都进图片队列；生成统一走队列，不再按 captureMode 拒绝。
        if (GenerationController.isRunning()) return false
        val port = queuePort() ?: return false
        val ok = runCatching { port.generate() }.getOrDefault(false)
        diag.log(
            "AUTOGEN",
            "multi generate accepted=$ok queue=${port.queueSize()}/${port.capacity()}",
        )
        if (ok) {
            // P3b：只有眼镜触发的生成才武装 autoSend（手机图片页手动生成不武装）
            autoSendRunId = GenerationController.currentRunId()
        }
        return ok
    }

    private fun handlePhotoFailure(failure: GlassesPhotoFailure) {
        val detail = describe(failure)
        diag.log("PHOTO", "failed: $detail")
        val res = when (failure) {
            GlassesPhotoFailure.Timeout -> R.string.glasses_photo_timeout
            GlassesPhotoFailure.NotArmed -> R.string.glasses_not_ready
            GlassesPhotoFailure.Busy -> R.string.glasses_busy
            else -> R.string.glasses_photo_failed
        }
        lastVoiceCapturePrompt = if (failure == GlassesPhotoFailure.Busy) {
            VoicePrompt.FAIL_BUSY
        } else {
            VoicePrompt.FAIL_CAPTURE
        }
        notice(res, detail)
        writeReport("photo_failed", detail)
        finishVoicePhoto(false)
        scheduleProbe("after_photo_fail")
    }

    private fun describe(failure: GlassesPhotoFailure): String = when (failure) {
        is GlassesPhotoFailure.Sdk -> "sdk=${failure.code?.name ?: "null"}"
        GlassesPhotoFailure.Timeout -> "timeout"
        GlassesPhotoFailure.Decode -> "decode"
        GlassesPhotoFailure.NotArmed -> "notArmed"
        GlassesPhotoFailure.Busy -> "busy"
        is GlassesPhotoFailure.Io -> "io=${failure.cause.javaClass.simpleName}"
    }

    private fun scheduleProbe(stage: String) {
        if (!devFlow || probeScheduled) return
        probeScheduled = true
        mainHandler.postDelayed({ runProbe(stage) }, PROBE_DELAY_MS)
    }

    /**
     * P0 验收：用低层 `getCurrentCustomViewData()`（或等价）读回屏幕内容，
     * 不依赖眼镜目视；同时一次性探测低层图像回调。
     */
    private fun runProbe(stage: String) {
        val report = photos.probeLowLevel()
        if (report == null) {
            diag.log("PROBE", "stage=$stage no session")
            writeReport("probe_$stage", "probe=no session")
            return
        }
        diag.log(
            "PROBE",
            "stage=$stage ${report.summary()} viewData=${report.currentViewData?.take(240)}"
        )
        writeReport(
            "probe_$stage",
            buildString {
                appendLine("probe=${report.summary()}")
                appendLine("viewOpened=${report.viewOpened}")
                appendLine("currentViewData=${report.viewDataForReport()}")
                appendLine("renderer.last=${renderer.lastRenderedText()}")
            }
        )

        // P0 spike：探测会临时注册/恢复底层回调；再拍一张证明 SDK 的拍照通道未被破坏。
        if (devFlow && stage == "after_photo") {
            mainHandler.postDelayed({
                if (phase == GlassesPhase.STARTED) {
                    diag.log("DEV", "second photo after probe (verify SDK image callback restored)")
                    capturePhoto()
                }
            }, SECOND_PHOTO_DELAY_MS)
        }
    }

    // ══════════════════════════════════════════════════════════════════════
    // 状态机 / 状态发布 / 工具
    // ══════════════════════════════════════════════════════════════════════

    private fun transition(event: GlassesEvent) {
        val from = phase
        val t = GlassesPhaseMachine.reduce(from, event)
        phase = t.phase
        sinceMs = nowMs()
        diag.log(
            "STATE",
            "${from.name} -> ${t.phase.name} event=${event.javaClass.simpleName} " +
                "effects=${t.effects.joinToString(",")}"
        )
        for (effect in t.effects) {
            when (effect) {
                GlassesEffect.STOP_RENDERING -> renderer.suspend()
                GlassesEffect.CANCEL_PHOTO -> photos.cancel("state:${t.phase.name}")
                GlassesEffect.CLEAR_TOKEN -> auth.clearToken("event:${event.javaClass.simpleName}")
                GlassesEffect.PUBLISH_STATUS -> Unit
            }
        }
        publish()
    }

    private fun publish() {
        val detail = if (DeveloperMode.isEnabled()) {
            buildString {
                append("phase=").append(phase.name)
                blocker?.let { append(" blocker=").append(it.javaClass.simpleName) }
                closeReason?.let { append(" close=").append(it.name) }
                lastError?.let { append(" code=").append(it.name).append("(").append(it.code).append(")") }
                lastPausedReason?.let { append(" paused=").append(it.name) }
            }
        } else {
            null
        }
        _status.value = GlassesStatus(
            phase = phase,
            blocker = blocker,
            closeReason = closeReason,
            sinceMs = sinceMs,
            deviceName = GlassesDeviceFacts.summary.currentName,
            lastError = lastError,
            pausedReason = if (phase == GlassesPhase.PAUSED) lastPausedReason else null,
            devDetail = detail,
        )
    }

    private fun block(newBlocker: GlassesBlocker, notice: GlassesNotice?) {
        blocker = newBlocker
        publish()
        if (notice != null) _notice.postValue(notice)
    }

    private fun notice(@StringRes res: Int, devDetail: String? = null, vararg args: Any) {
        val value = GlassesNotice(res, devDetail, args.toList())
        lastNotice = value
        noticeUntilMs = nowMs() + NOTICE_TTL_MS
        // critical/需要用户知道 ⇒ 整屏提示 3 s（V2 §5.7）；其余只走横幅
        if (phase == GlassesPhase.STARTED && GlassesNoticePolicy.demandsScreen(res)) {
            // 熄屏中：关键提示自动打断熄屏（亮屏 10 s，之后按开关回落，附录 F 定稿）
            interruptSleepForNotice()
            showNoticeScreenFor(res, *args)
        } else {
            markActivity()
        }
        _notice.postValue(value)
        post { renderNow(full = false) }
    }

    /**
     * 把 manualScreen 临时切到提示屏，并记住 [ttlMs] 后要返回的屏（不自行发屏）。
     *
     * [ttlMs] 默认 3 s（V2 §5.7）；语音状态“正在识别中”传 11 s 覆盖命令态超时窗口。
     */
    private fun showNoticeScreenFor(
        @StringRes res: Int,
        vararg args: Any,
        ttlMs: Long = NOTICE_SCREEN_TTL_MS,
    ) {
        if (!autoNoticeScreen) noticeReturnScreen = manualScreen
        manualScreen = GlassesScreen.Notice(GlassesText(res, args.toList()))
        autoNoticeScreen = true
        noticeScreenShownAtMs = nowMs()
        noticeScreenTtlMs = ttlMs
    }

    // ══════════════════════════════════════════════════════════════════════
    // P1 渲染（1 Hz + 事实变化 + 手动屏）
    // ══════════════════════════════════════════════════════════════════════

    private fun snapshotFacts(): GlassesFacts {
        val real = aggregator?.snapshot() ?: GlassesFacts()
        // Home 改造：设备夹具只覆盖“设备类”事实；文件状态（生成中/已生成/已发送/年龄）
        // 始终取真实聚合器，避免夹具把四态写死、掩盖真机实际状态。
        val base = debugFacts?.let { fixture ->
            fixture.copy(
                generating = real.generating,
                generatePercent = real.generatePercent,
                generated = real.generated,
                transferring = real.transferring,
                transferPercent = real.transferPercent,
                sent = real.sent,
                latestFileAgeSec = real.latestFileAgeSec,
            )
        } ?: real
        // debug 四态覆盖（验收用；不写回任何事实源）
        val facts = debugFileStatus?.let { status ->
            base.copy(
                generating = status == GlassesFileStatus.GENERATING,
                // 生成中不伪造“有文件”：generated 仍按真实事实，四态判定由 GENERATING 优先
                generated = when (status) {
                    GlassesFileStatus.NOT_GENERATED -> false
                    GlassesFileStatus.GENERATING -> base.generated
                    GlassesFileStatus.GENERATED, GlassesFileStatus.SENT -> true
                },
                sent = status == GlassesFileStatus.SENT,
            )
        } ?: base
        val port = queuePort() ?: return facts.copy(
            queueSize = 0,
            queueCapacity = 0,
            queueBlocked = false,
            queuePortAvailable = false,
        )
        return facts.copy(
            queueSize = runCatching { port.queueSize() }.getOrDefault(0),
            queueCapacity = runCatching { port.capacity() }.getOrDefault(0),
            queueBlocked = runCatching { port.hasBlockingMaterial() }.getOrDefault(true),
            queuePortAvailable = true,
        )
    }

    private fun snapshotSummary(): GlassesDeviceSummary =
        debugSummary ?: GlassesDeviceFacts.summary

    private fun buildState(
        screen: GlassesScreen,
        facts: GlassesFacts,
        summary: GlassesDeviceSummary,
    ): GlassesUiState = GlassesScreenContent.build(
        screen = screen,
        facts = facts,
        summary = summary,
        prefs = GlassesPrefsSnapshot(
            mode = debugModeOverride ?: prefs.captureMode,
            autoGen = prefs.autoGen,
        ),
        notice = lastNotice?.let { GlassesText(it.textRes, it.textArgs) },
        devMode = DeveloperMode.isEnabled(),
        shotCount = shotCount,
        lastShotIndex = lastShotIndex,
        directory = directory,
    )

    /**
     * 构建并下发一帧。
     *
     * 只在这里读 [GlassesStatusAggregator] 快照；1 Hz tick / 设备事实变化 / 提示事件 / 手动切屏
     * 全部走同一个入口，因此 diff 口径只有一份。切屏（id 变化）自动整屏重发。
     */
    private fun renderNow(full: Boolean = false) {
        if (phase != GlassesPhase.STARTED) return
        val facts = snapshotFacts()
        val summary = snapshotSummary()

        // 提示 3 s 过期（不发屏，只在下一帧清空横幅）
        if (lastNotice != null && nowMs() >= noticeUntilMs) lastNotice = null

        // 整屏提示到点回上一屏（V2 §5.7：普通 3 s；语音状态“正在识别中”11 s）；
        // debug 指定提示屏不自动返回。熄屏被通知打断时改由 [SleepMachine] 的 10 s 判定负责。
        if (autoNoticeScreen && sleep.phase != SleepPhase.NOTICE_INTERRUPT &&
            nowMs() - noticeScreenShownAtMs >= noticeScreenTtlMs
        ) {
            autoNoticeScreen = false
            manualScreen = noticeReturnScreen
            noticeReturnScreen = null
            noticeScreenTtlMs = NOTICE_SCREEN_TTL_MS
        }

        // 8 s 无操作回根（V2 §6.2）：只对手动屏生效；提示屏/自动屏/熄屏页不动
        if (sleep.phase == SleepPhase.AWAKE && manualScreen != null && !autoNoticeScreen &&
            nowMs() - lastUserInputMs >= IDLE_RETURN_ROOT_MS
        ) {
            diag.log("INPUT", "idle ${IDLE_RETURN_ROOT_MS}ms; return to auto root")
            manualScreen = null
            screenHistory.clear()
            switchEntryCount = 0
        }

        // 低电预警：只在上升沿提示一次（状态位清掉后重置）
        if (facts.lowBattery && !lowBatteryNotified) {
            lowBatteryNotified = true
            lastNotice = GlassesNotice(R.string.glasses_notice_low_battery)
            noticeUntilMs = nowMs() + NOTICE_TTL_MS
            interruptSleepForNotice()
            showNoticeScreenFor(R.string.glasses_notice_low_battery)
            _notice.postValue(lastNotice)
        } else if (!facts.lowBattery) {
            lowBatteryNotified = false
        }

        val screen = GlassesScreenSelector.current(manualScreen, facts)
        val screenChanged = screen.id != lastScreenId
        val state = buildState(screen, facts, summary)
        renderer.render(state, full || screenChanged)
        lastScreenId = screen.id
        if (pendingDump) scheduleDump()
    }

    private fun scheduleDump() {
        if (dumpScheduled) return
        dumpScheduled = true
        mainHandler.postDelayed({
            dumpScheduled = false
            if (pendingDump) {
                pendingDump = false
                writeScreenDump()
            }
        }, DUMP_DELAY_MS)
    }

    /** 读取 `isCustomViewOpened` + `getCurrentCustomViewData()`，追加到 `p1_screens.txt`。 */
    private fun writeScreenDump() {
        val s = session
        if (s == null) {
            diag.log("DUMP", "no session")
            return
        }
        val facts = snapshotFacts()
        val summary = snapshotSummary()
        val screen = GlassesScreenSelector.current(manualScreen, facts)
        val view = GlassesLowLevelProbe.readView(s)
        val rendered = buildState(screen, facts, summary)
            .renderedTexts { it.resolve(context) }
        val body = buildString {
            appendLine(
                "phase=$phase fixture=${debugFacts != null} " +
                    "fileFixture=${debugFileStatus != null} screen=${screen.id} " +
                    "fileStatus=${facts.fileStatus.id}"
            )
            appendLine(
                "nodes=${GlassesViewJson.ALL_NODE_IDS.size} " +
                    "updateNodes=${GlassesViewJson.CONTENT_IDS.size} icons=0"
            )
            appendLine("opened=${view?.opened}")
            appendLine("viewData=${view?.json ?: "<null>"}")
            rendered.forEach { (id, text) -> appendLine("$id=$text") }
            // Home 改造删掉的“已生成/已发送/最近文件”三行只保留在开发者诊断文件里（不上普通首页）
            appendLine(
                "file generating=${facts.generating} generated=${facts.generated} " +
                    "sent=${facts.sent} ageSec=${facts.latestFileAgeSec ?: "-"}"
            )
            appendLine("renderer.last=${renderer.lastRenderedText()}")
        }
        diag.appendScreenDump(context, screen.id, body)
        diag.log("DUMP", "screen=${screen.id} opened=${view?.opened} jsonLen=${view?.json?.length ?: 0}")
    }

    private fun startGenerationObserver() {
        if (generationObserved) return
        generationObserved = true
        GenerationController.result.observeForever(generationResultObserver)
    }

    private fun stopGenerationObserver() {
        if (!generationObserved) return
        generationObserved = false
        autoSendRunId = 0
        GenerationController.result.removeObserver(generationResultObserver)
    }

    private fun startRenderTick() {
        mainHandler.removeCallbacks(renderTick)
        mainHandler.postDelayed(renderTick, RENDER_TICK_MS)
    }

    private fun stopRenderTick() {
        mainHandler.removeCallbacks(renderTick)
    }

    private fun post(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else mainHandler.post { block() }
    }

    private fun writeReport(tag: String, extra: String = "") {
        val body = buildString {
            appendLine("phase=$phase blocker=$blocker close=$closeReason lastError=$lastError")
            appendLine("summary=${GlassesDeviceFacts.summary}")
            appendLine("session=${session != null}")
            appendLine("screen=${currentScreen().id} stack=${screenHistory.size} lastGesture=$lastGesture")
            appendLine("input aiWake=${input.aiWakeCount} interrupt=${input.interruptCount}")
            // P5b：常听/熄屏/保活只记状态与计数（**绝不含音频、识别文本**）
            appendLine(
                "voice enabled=${prefs.listenEnabled} status=${voice?.status()}",
            )
            // P5c：只记意图/计划/回显枚举，**绝不记识别原文**
            appendLine(
                "nlu intent=${lastVoiceIntent ?: "-"} plan=${lastVoicePlan ?: "-"} " +
                    "result=${lastVoiceResult ?: "-"} " +
                    "confirm=${voiceCommands?.hasPendingConfirmation() == true}",
            )
            appendLine(
                "sleep phase=${sleep.phase} return=${sleep.returnScreen?.id ?: "auto"} " +
                    "autoSleep=${prefs.autoSleep} dimmed=${prefs.brightnessDimmed}",
            )
            appendLine(
                "keepalive mode=${listenMode()} status=${keepAlive?.status()}",
            )
            queuePort()?.let { port ->
                appendLine("queue size=${port.queueSize()} capacity=${port.capacity()} blocked=${port.hasBlockingMaterial()}")
            } ?: appendLine("queue port=null")
            appendLine(
                "p3 mode=${captureMode().id} single=${singlePhoto.hasPhoto()} " +
                    "singleRun=$singleRunId autoGen=${prefs.autoGen} " +
                    "autoGenAction=$lastAutoGenAction " +
                    "autoGenPending=${autoGenPending.pending()?.name ?: "-"} " +
                    "fullPolicy=${GlassesPhotoQueuePolicy.FULL_POLICY}" +
                    " generatePrompt=${lastVoiceGeneratePrompt.name}",
            )
            if (extra.isNotBlank()) appendLine(extra)
            photos.lastPhoto()?.let { appendLine("lastPhoto=${it.absolutePath}") }
            photos.lastProbeReport()?.let {
                appendLine("lastProbe=${it.summary()}")
                appendLine("lastProbeViewOpened=${it.viewOpened}")
                appendLine("lastProbeViewData=${it.viewDataForReport()}")
            }
        }
        diag.writeReport(context, tag, body)
    }

    companion object {
        /** 蓝牙运行时权限请求码（`MainActivity` 只转发这个码）。 */
        const val REQUEST_BT_PERMISSIONS = 0x6C01

        /**
         * 应用级装配入口：只构造内存对象，**不碰 SDK**（`CxrSessionManager` 在首次
         * `connect()` 预检时才 `getInstance`）。
         */
        fun create(context: Context): GlassesSessionController {
            val appContext = context.applicationContext
            val diag = GlassesDiag()
            val app = appContext as? CUSO4Application
            // P5b：常听管线（KWS/ASR）在这里只构造内存对象，模型在会话 Started 后才准备。
            val voice = ExtGlassesVoicePort(appContext)
            val controller = GlassesSessionController(
                context = appContext,
                auth = GlassesAuthPort(appContext, diag),
                diag = diag,
                permissions = AndroidGlassesPermissions(appContext),
                aggregator = app?.let {
                    GlassesStatusAggregator(
                        ble = it.bleClient,
                        transfer = it.fileTransferManager,
                        prefs = it.preferenceHelper,
                        newestGenerated = it::newestGenerated,
                        tracker = it.glassesLatestCu,
                    )
                },
                actions = app?.let { AppGlassesDeviceActions(it) },
                voice = voice,
                sessionIo = CxrSessionIo(diag),
                keepAlive = AndroidGlassesKeepAlive(appContext),
            )
            // 回调里只做 post 回主线程（管线在工作线程，控制器的状态全在主线程）
            voice.setListener(controller.voiceListener)
            // P5c：NLU + 执行层（生产 host 只复用既有通道；单测走 create 之外的注入）
            app?.let {
                val host = AppVoiceCommandHost(it, controller)
                controller.attachVoiceCommands(VoiceCommandCenter(host))
                // P3b：自动发送复用同一个 host/分发器（单飞/仲裁器/快照口径只有一套）
                controller.attachAutoSender(host)
            }
            return controller
        }

        private const val TERMINATING_GRACE_MS = 5_000L
        private const val RENDER_TICK_MS = 1_000L
        private const val AUTO_CAPTURE_DELAY_MS = 1_500L
        private const val PROBE_DELAY_MS = 500L
        private const val SECOND_PHOTO_DELAY_MS = 1_500L

        /** P2：8 s 无操作自动回根（V2 §6.2）。 */
        private const val IDLE_RETURN_ROOT_MS = 8_000L

        /** P2 debug：模拟双击时两次 `onAiWake` 的间隔（必须 < 350 ms）。 */
        private const val DEBUG_SECOND_WAKE_DELAY_MS = 90L

        /** 提示屏/横幅停留时长（V2 §5.7：3 s 自动回上一屏；P1 只清横幅）。 */
        private const val NOTICE_TTL_MS = 3_000L

        /** 整屏提示自动返回时长（V2 §5.7）。 */
        private const val NOTICE_SCREEN_TTL_MS = 3_000L

        /** P5c：澄清问句多留 2 s（用户要听清/想一下）。 */
        private const val VOICE_ASK_TTL_MS = 5_000L

        /** P5c：发送二次确认窗口（与 `VoiceCommandCenter.CONFIRM_TIMEOUT_MS` 同口径）。 */
        private const val VOICE_CONFIRM_TTL_MS = 10_000L

        /** dump 延迟：等 `customViewUpdate` 在 SDK/AI App 侧生效后再读回。 */
        private const val DUMP_DELAY_MS = 700L

        /** P5b：熄屏时眼镜显示器亮度（CXR-L `setGlassBrightness` 0..100 的最低档）。 */
        private const val SLEEP_BRIGHTNESS = 0
    }
}
