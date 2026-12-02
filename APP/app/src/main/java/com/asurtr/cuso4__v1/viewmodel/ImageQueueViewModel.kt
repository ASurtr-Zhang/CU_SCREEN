package com.asurtr.cuso4__v1.viewmodel

import android.app.Application
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.provider.MediaStore
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.Observer
import androidx.lifecycle.viewModelScope
import com.asurtr.cuso4__v1.CUSO4Application
import com.asurtr.cuso4__v1.R
import com.asurtr.cuso4__v1.ble.BLEConstants
import com.asurtr.cuso4__v1.ble.ImmersiveMode
import com.asurtr.cuso4__v1.ble.BLEConstants.GenTier
import com.asurtr.cuso4__v1.ble.FileTransferManager
import com.asurtr.cuso4__v1.glasses.GlassesAppendReject
import com.asurtr.cuso4__v1.glasses.GlassesAppendResult
import com.asurtr.cuso4__v1.glasses.GlassesPhotoAppendDecision
import com.asurtr.cuso4__v1.glasses.GlassesPhotoQueuePolicy
import com.asurtr.cuso4__v1.service.GenerationController
import com.asurtr.cuso4__v1.util.CuCodecProfile
import com.asurtr.cuso4__v1.util.CuFileGenerator
import com.asurtr.cuso4__v1.util.CuFileValidator
import com.asurtr.cuso4__v1.util.CuRepresentation
import com.asurtr.cuso4__v1.util.DeveloperMode
import com.asurtr.cuso4__v1.util.GifDelayParser
import com.asurtr.cuso4__v1.util.ImageProcessor
import com.asurtr.cuso4__v1.util.PreferenceHelper
import com.asurtr.cuso4__v1.util.TextSpec
import com.asurtr.cuso4__v1.util.TextTimeline
import com.asurtr.cuso4__v1.util.generateTextCuFile
import com.asurtr.cuso4__v1.util.VideoCapacity
import com.asurtr.cuso4__v1.util.VideoSource
import com.asurtr.cuso4__v1.util.VideoTimeline
import com.asurtr.cuso4__v1.util.VideoTiming
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job

import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * `.cu` 生成 / 发送的中枢。
 *
 * 与固件对齐的硬规则:
 *   1. 生成预算由**档位**决定: 8M = 7MB (565 ≤63 条 / 4:2:0 ≤84 条) /
 *      32M = 31MB (565 ≤282 条 / 4:2:0 ≤376 条) —— 条数按**当前帧格式**算
 *      (见 BLEConstants.GenTier.maxRecordsOf); 分区口径自 V4.5.0 起;
 *   2. 发送前先过 [CuFileValidator] 的结构自洽校验 (记录步进/掩码/时长/条数);
 *      **含 kind=4（V3 块压缩）记录的文件一律拦下** —— 固件目前只认 1/2/3;
 *      容量判据**只认固件 CMD=0x2E 上报的 user_area_bytes**, 不做任何回退推断;
 *   3. GIF 的"每帧毫秒"来自 GIF 自身 ÷ 播放倍速 (0.1X–2X), 但**显示上限是硬约束**
 *      （**全天候 50ms/帧 = 20FPS**, GIF 与图片同口径; 参数集 2026-10-21; 定点规则见
 *      [CuFileGenerator.displayCeilingFor]）: 源帧率 × 倍速超过上限时**丢帧**（不拉慢动画）
 *      并把丢帧数告知用户, 策略唯一实现在 util/FramePacer.kt; 慢放与慢速 GIF 一帧不丢。
 *      图片的"毫秒"是停留时长, 下限同样是 50ms。
 */
class ImageQueueViewModel(application: Application) : AndroidViewModel(application) {

    /** 队列项: 图片 / GIF / MP4(队列里最多一个"定时素材") / 文字 / 导入的 .cu 占位项 */
    data class QueueItem(
        val uri: Uri,
        val displayName: String,
        val type: String = "image",
        /** 图片停留时长 (ms); 定时素材项忽略 */
        val delayMs: Long = 1000,
        /** 播放倍速 ×100 (30..300); 图片项忽略。GIF 与 MP4 共用同一个倍速口径 */
        val speedPct: Int = BLEConstants.SPEED_DEFAULT_PCT,
        /**
         * **裁剪窗口（ms）**—— 只有 MP4 项用: 只取源视频的这一段。
         * `[0, 0]` = 整段（默认）；`clampTrim` 保证 `0 ≤ start < end ≤ 时长`。
         */
        val trimStartMs: Long = 0L,
        val trimEndMs: Long = 0L,
        /**
         * **文字项**（`type == "text"`）的完整规格 —— V4.10.0。
         *
         * 文字项**独占队列**（与 GIF/MP4 同规矩）：一个文件只能有一种表示法，
         * 而文字默认走 `kind=4`（图片走 `kind=3`），混排会产出怪文件（`Writer` 直接拒收）。
         */
        val text: TextSpec? = null,
        /**
         * **导入即测的结果**（B2f；只有视频项会用）—— 前 1 秒按真实生成通路编码得到的
         * 每帧地板字节 + 每帧耗时。`null` = 还没测到（测量中/尚未开始）；测失败时是一个
         * `measured=false` 的 [VideoCapacity.Probe]。
         *
         * 容量判据（预测/预算/一键调整/生成预处理）都从这里取数，见
         * [VideoTimeline.videoSlotCap] / [VideoCapacity.criterion]。
         */
        val probe: VideoCapacity.Probe? = null
    )

    /** [V4.11.30] 沉浸对话模式运行态（仅文字页"单页+逐字关"时可开启; 非沉浸操作自动取消） */
    var immersiveMode: Boolean
        get() = ImmersiveMode.enabled
        set(value) { ImmersiveMode.enabled = value }

    private val _queue = MutableLiveData<List<QueueItem>>(emptyList())
    val queue: LiveData<List<QueueItem>> = _queue

    private val _isProcessing = MutableLiveData(false)
    val isProcessing: LiveData<Boolean> = _isProcessing

    private val _isGenerating = MutableLiveData(false)
    val isGenerating: LiveData<Boolean> = _isGenerating

    /**
     * 生成进度（0..100）。
     *
     * 口径全部在 [CuFileGenerator] 的 `Progress` 里（压缩通路趟数事先未知 ⇒ 用几何份额,
     * 单调不减、永不越过 100%）; 这里只做转发。0 = 还没开始/已结束（界面据此隐藏进度）。
     */
    private val _generationPercent = MutableLiveData(0)
    val generationPercent: LiveData<Int> = _generationPercent

    /** true = 当前内容是导入的 .cu (只读, 只允许发送/导出/清空) */
    private val _isImportedMode = MutableLiveData(false)
    val isImportedMode: LiveData<Boolean> = _isImportedMode

    private val _generationResult = MutableLiveData<CuFileGenerator.CuGenerationResult?>(null)
    val generationResult: LiveData<CuFileGenerator.CuGenerationResult?> = _generationResult

    private val _transferState =
        MutableLiveData<FileTransferManager.TransferState>(FileTransferManager.TransferState.IDLE)
    val transferState: LiveData<FileTransferManager.TransferState> = _transferState

    private val _transferProgress = MutableLiveData(0f)
    val transferProgress: LiveData<Float> = _transferProgress

    /**
     * 统一的用户提示通道 (UI 侧以 Toast + 日志区展示)。
     *
     * B2b：普通模式只放"结论"；技术明细（文件大小/magic/结构校验原因/记录类型…）放
     * [messageDetail]，由界面**仅在开发者模式**显示。直接给 `_message.value` 赋值的
     * 普通提示没有明细，界面会按 normal 文本比对自动隐藏旧明细。
     */
    private val _message = MutableLiveData("")
    val message: LiveData<String> = _message

    private val _messageDetail = MutableLiveData<MessageDetail?>(null)
    val messageDetail: LiveData<MessageDetail?> = _messageDetail

    /** 一条提示的"普通结论 + 开发者模式明细"（两者成对，明细为空 = 没有技术信息） */
    data class MessageDetail(val normal: String, val detail: String)

    private val _eraseCompleted = MutableLiveData(false)
    val eraseCompleted: LiveData<Boolean> = _eraseCompleted

    /** 当前生成档位 (8M / 32M), 持久化 */
    private val _genTier = MutableLiveData(BLEConstants.GenTier.DEFAULT)
    val genTier: LiveData<GenTier> = _genTier

    /** GIF 播放倍速 ×100, 持久化 */
    private val _speedPct = MutableLiveData(BLEConstants.SPEED_DEFAULT_PCT)
    val speedPct: LiveData<Int> = _speedPct

    /** 倍速提示 (只有队列里有 GIF 时才有内容) */
    private val _speedNote = MutableLiveData("")
    val speedNote: LiveData<String> = _speedNote

    /** 当前档位预算文案, 直接显示在档位开关旁 */
    private val _budgetText = MutableLiveData("")
    val budgetText: LiveData<String> = _budgetText

    /**
     * **图片模式是否允许压缩档（`kind=4`）**（持久化, 默认关）。
     *
     * ⚠ 它**只影响图片通路**: 图片一律走阶梯 `kind=1 → 2 → 3`, 本开关只决定"前三档都装不下时
     * 能不能再落到 `kind=4`"。定时素材（GIF/MP4）与文字通路的压缩口径**不受它影响**
     * （见 [CuFileGenerator.generateFromUris] 的 `allowCompress`）。
     */
    private val _imageCompress = MutableLiveData(false)
    val imageCompress: LiveData<Boolean> = _imageCompress

    /**
     * **图片张数上限说明**（8M/32M × 开关关/开 四种组合, 数字全部现算）。
     *
     * 单独一条 LiveData 而不是塞进 [budgetText]: 预算行说的是"当前这份素材会依次试哪些档",
     * 而这一条说的是"开关换掉的是什么、四种组合各能装多少张" —— 它必须在**没有素材时也看得见**
     * （用户是先看规则再选素材）。
     */
    private val _imageCapacityNote = MutableLiveData("")
    val imageCapacityNote: LiveData<String> = _imageCapacityNote

    /** 参数(档位/倍速/队列)变化后, 已生成的 .cu 需要重新生成 */
    private val _needRegenerate = MutableLiveData(false)
    val needRegenerate: LiveData<Boolean> = _needRegenerate

    private val prefs = PreferenceHelper(application)

    private var fileTransferManager: FileTransferManager? = null
    private var importedCuFile: File? = null

    /** GIF 逐帧时长缓存 (读取一次: 倍速提示与生成都用它) */
    private var gifTiming: CuFileGenerator.GifTiming? = null

    // ⚠ P4 起"在跑的生成任务"由应用级 `GenerationController` 持有（生成不再绑在 ViewModel 上）：
    //   单飞 / 任务号归属 / 取消 / 耗时统计都在那里, 这里只做"观察 + 转发"。
    private var generationObserved = false

    /**
     * 生成观察者（V4.9.19 起保存引用并在 [onCleared] 注销）。
     *
     * ⚠ 以前直接把 lambda 交给 `observeForever` 就完事了 —— 那是**永久订阅**:
     * `GenerationController` 是应用级单例, 它持有的 lambda 又捕获了本 ViewModel
     * ⇒ 每次 ViewModel 重建（切标签页 / 转屏）都留下两个再也不会被调用的观察者,
     * ViewModel 与其队列位图**永远回收不掉**。表现就是"滑来滑去标签页"内存一路涨、最后闪退。
     * 与传输那组观察者（[removeTransferObservers]）同一套规矩: **订阅了就要在 onCleared 注销**。
     */
    private var genStateObserver: Observer<GenerationController.State>? = null
    private var genResultObserver: Observer<GenerationController.Outcome?>? = null

    /** [V4.11.33] 一键发送: 生成完成后自动走沉浸发送(仅文字页沉浸模式设定) */
    @Volatile private var quickSendPending = false

    /**
     * 把应用级控制器的状态与结果接到界面用的 LiveData 上（**幂等**：只接一次）。
     *
     * ViewModel 可能被重建（换页 / 转屏 / 重新进入页面），而任务还在跑 ⇒
     * 每次构造都接上观察者，于是界面显示的永远是**当前任务**的进度（而不是"重新进来看到 0"）。
     *
     * ⚠ **两份数据都按任务号过滤**：生成跑在后台线程、投递到主线程是异步的,
     * 旧任务的进度/结局完全可能在新任务开跑之后才送到。不过滤的话,
     * ① 旧进度会让进度条"跳回去"; ② 旧结局会以"生成成功"的名义去 `keepOnlyGenerated`,
     * 把**新任务正在写的产物删掉**（正是 V4.9.13 那类报障的根因）。
     */
    private fun observeGeneration() {
        if (generationObserved) return
        generationObserved = true
        genStateObserver = Observer<GenerationController.State> { st ->
            // P2 R1：先按归属过滤，再按任务号过滤 —— 眼镜任务的状态不能被图片页显示
            if (!GenerationController.Ownership.accepts(st.owner, GenerationController.Owner.PHONE_QUEUE)) {
                return@Observer
            }
            if (st.runId != GenerationController.currentRunId()) return@Observer
            _isGenerating.value = st.running
            _generationPercent.value = if (st.running) st.percent else 0
        }.also { GenerationController.state.observeForever(it) }
        genResultObserver = Observer<GenerationController.Outcome?> { out ->
            if (out == null || out.runId != GenerationController.currentRunId()) return@Observer
            // P2 R1：眼镜单张生成的结局不得被手机队列消费（否则会误删/误报队列产物）
            if (!GenerationController.Ownership.accepts(out.owner, GenerationController.Owner.PHONE_QUEUE)) {
                return@Observer
            }
            val res = out.result ?: return@Observer
            // 档位以**结果里带回来的**为准（= 生成启动时那个）；旧结果/导入没有它才退回当前档位
            val tier = res.tierCode?.let { BLEConstants.GenTier.fromTierCode(it) }
                ?: _genTier.value ?: BLEConstants.GenTier.DEFAULT
            // 结果文案按**结果自己的 codec** 说话（图片自 V4.11.17 起也走阶梯 ⇒ 不再是写死的 kind=3）
            applyGenerationResult(res, tier)
            if (quickSendPending) {
                quickSendPending = false
                if (res.success && ImmersiveMode.enabled) {
                    sendCuFile()
                }
            }
            GenerationController.consumeResult()
        }.also { GenerationController.result.observeForever(it) }
    }

    /**
     * MP4 的只读元信息缓存（加入队列时读一次：预估行与生成都用它）。
     * 与 [gifTiming] 对称：**时间轴的来源**不同，后面的通路完全一样。
     */
    private var videoInfo: VideoSource.VideoInfo? = null

    /**
     * 视频**预测表**缓存（[VideoTimeline]）：一份视频 + 一个裁剪窗口 + 一个档位容量 ⇒ 一张表，
     * 表里含全部倍速档。**拖动倍速只查表，绝不重算、更不碰视频文件**。
     */
    private var videoTable: VideoTimeline.Table? = null

    /** 建表时用的档位容量（与 [videoTable] 配套：档位变了表就得重建） */
    private var videoTableTierBytes: Long = 0L

    /** 建表时用的每帧地板（B2f：实测结果到了/失败了，表就得重建） */
    private var videoTableFloorBytes: Int = -1

    /** 建表时容量是否已被实测确认（B2f） */
    private var videoTableBytesVerified: Boolean = false

    /**
     * **导入即测**（B2f）的进行态。
     *
     * `true` = 正在测前 1 秒；此时预测行显示"正在实测"，一键调整按钮不出现
     * （拿不到数就不许改用户设置）。
     */
    private var videoMeasuring = false

    /** 在跑的实测任务（换素材/清空时取消；实测本身可取消，见 [CuFileGenerator.measureVideoFloorBytes]） */
    private var videoProbeJob: Job? = null

    /** 用户点生成打断实测: 本次生成不应应用实测门禁。 */
    private var videoGateBypassedByInterrupt = false

    /** 用户打断实测的这次生成: UI 只显示提示, 不卖卖展示实测 / 保守门禁值。 */
    private var videoUnmeasuredRun = false

    /** 用户点生成后，等待实测任务释放媒体资源；非 null 时忽略重复点击。 */
    private var videoProbeStopJob: Job? = null

    /** 本次素材已点生成：后续异步 info 读取完成的实测不再启动（避免与生成抢媒体资源）。 */
    private var videoProbeSuppressed = false

    /**
     * 视频帧缓存（缩略图 / 预览帧）：key = `"uri|size"`。
     *
     * 队列里最多一个视频项 ⇒ 容量给 4 就够（120 缩略图 + 240 预览 + 换素材时的余量）。
     * 这解决的是**界面卡顿的真正来源**：过去每次绑定都重新解码一帧（还要扫一遍视频文件）。
     * 纯 Kotlin 的 LRU（不用 `android.util.LruCache`），因此 harness 里也能跑。
     */
    private val videoFrames = LinkedHashMap<String, Bitmap>()

    /** 正在解码中的 key（同一次拖动会问很多遍，必须去重） */
    private val videoFramesInFlight = HashSet<String>()

    /** 解码**失败过**的 key：不再重试（否则每次绑定都会再解一遍） */
    private val videoFramesFailed = HashSet<String>()

    /** 视频帧就绪信号（值本身无意义，只用"变了"通知界面刷新缩略图 / 弹出预览） */
    private val _videoFrameTick = MutableLiveData(0L)
    val videoFrameTick: LiveData<Long> = _videoFrameTick

    /**
     * 当前素材**真正会写出去**的帧数（GIF = 按倍速与显示上限排布后的槽位数, 由
     * [refreshSpeedNote] 里那同一个 [BLEConstants.pacePlan] 给出; 0 = 还不知道）。
     *
     * 只给预算文案用: 压缩档的单帧字节数由内容决定, 只有拿到帧数才能报"每帧摊到多少"。
     */
    private var plannedFrames = 0

    /** 生成该 .cu 时用的档位与倍速, 用于判断"参数已变需重新生成" */
    private var generatedTierCode: Int? = null
    private var generatedSpeedPct: Int? = null

    /** 生成该 .cu 时视频的"时长|裁剪起|裁剪止"指纹（只有 MP4 用; 见 [videoKey]） */
    private var generatedVideoKey: String? = null

    private var transferStateObserver: Observer<FileTransferManager.TransferState>? = null
    private var transferProgressObserver: Observer<Float>? = null
    private var eraseCompletedObserver: Observer<Boolean>? = null
    private var transferFailureObserver: Observer<String?>? = null

    init {
        _genTier.value = prefs.getGenTier()
        _speedPct.value = prefs.getGifSpeedPct()
        _imageCompress.value = prefs.getImageCompress()
        refreshImageCapacityNote()
        refreshBudgetText()
        observeGeneration()      // P4: 生成跑在应用级, 这里只观察（重建后也能接着显示）
        loadQueue()
    }

    // ══════════════════════════════════════════════════════════════════════
    // 档位 / 倍速
    // ══════════════════════════════════════════════════════════════════════

    /** 用户手动切换生成档位 → 清掉自动切档标记, 避免下次连接被自动覆盖 */
    fun setGenTier(tier: GenTier) {
        _genTier.value = tier
        prefs.setGenTier(tier)
        prefs.clearLastAutoTierMac()
        // 档位影响"用哪一档表示法/每帧多少字节" ⇒ 视频预估行也要跟着刷新
        // （表会因 videoTableTierBytes 不等而自动重建）
        refreshSpeedNote()
        markStaleIfGenerated()
    }

    /** 设备连接后自动切档 (由 CUSO4Application 触发; 已由 lastAutoTierMac 保证"仅一次") */
    fun applyAutoTier(tier: GenTier) {
        _genTier.value = tier
        prefs.setGenTier(tier)
        refreshSpeedNote()
        markStaleIfGenerated()
    }

    /**
     * **图片模式是否允许压缩档（`kind=4`）**（用户开关, 持久化）。
     *
     * 关 = 图片只走阶梯 `kind=1 → 2 → 3`, 前三档都装不下就如实报"超出容量";
     * 开 = 允许再落到 `kind=4`。**只影响图片通路**（定时素材的压缩口径与它无关）。
     *
     * 切它会改变"这份素材会走哪条阶梯" ⇒ 已生成的 `.cu` 需要重新生成（与切档位同一条纪律）。
     */
    fun setImageCompress(on: Boolean) {
        if ((_imageCompress.value ?: false) == on) return
        _imageCompress.value = on
        prefs.setImageCompress(on)
        refreshImageCapacityNote()
        // 预算行也要跟着变: 开关换掉的是"这份素材会不会走到第 ④ 档"（预算文案按阶梯说话）
        refreshBudgetText()
        markStaleIfGenerated()
    }

    /**
     * **图片张数上限说明**（8M/32M × 开关关/开 四种组合）。
     *
     * 四个张数**全部由代码现算**（[CuFileGenerator.imageCapacity] → `GenTier.maxRecordsOf` /
     * `capacitySlots` 那一条既有口径）, 文案模板里**没有**任何写死的数字 ——
     * 容量口径一改, 这里跟着变（`CuImageLadderTest` 逐个数复核）。
     */
    /** B2b：开发者模式切换后，重算"依赖可见性"的生成说明（普通模式/开发者模式两套文案） */
    fun refreshDeveloperVisibility() {
        refreshImageCapacityNote()
        refreshBudgetText()
        // B2c：倍速/视频预估行也有普通/开发者两套（FPS/ms/编码/每帧 KB 只在开发者模式）
        refreshSpeedNote()
    }

    private fun refreshImageCapacityNote() {
        val res = getApplication<Application>().resources
        // B2b：普通模式只保留一句结论；kind/565/张数明细只在开发者模式显示
        if (!DeveloperMode.isEnabled()) {
            _imageCapacityNote.value = res.getString(R.string.image_capacity_short)
            return
        }
        val c8 = CuFileGenerator.imageCapacity(BLEConstants.GenTier.TIER_8M)
        val c32 = CuFileGenerator.imageCapacity(BLEConstants.GenTier.TIER_32M)
        _imageCapacityNote.value = res.getString(
            R.string.image_ladder_note,
            c8.raw420, c32.raw420,        // 关压缩: 最后一条"不压缩"的档（4:2:0）能装多少张
            c8.compressed, c32.compressed, // 开压缩: 记录条数上限
            c8.full565, c32.full565       // 第一档（565 全帧）口径
        )
    }

    /**
     * 带动画/视频的"定时素材"项在**纯拖动**倍速时只更新数值与提示（查表），
     * 落盘与"需重新生成"标记留给松手时的 [commitSpeed]。
     *
     * 为什么必须拆开：滑杆一次拖动会发几十次事件，而"把倍速写回队列项"会让列表
     * 判定内容变化 ⇒ 重建视图 ⇒ 过去连带把视频缩略图重解一遍（主线程卡死）。
     *
     * 门禁与 [setGifSpeed] 一致：倍速只参与 GIF/MP4 生成，图片模式下（或队列里没有
     * 定时素材时）即使从界面以外调进来也必须无效，否则会顺带把已生成的图片 `.cu`
     * 误标记为"需重新生成"。
     */
    fun previewSpeed(pct: Int) {
        if (!isTimedMode()) return
        val v = BLEConstants.clampSpeedPct(pct)
        // 取值没变就别刷提示(拖动的每一步都会进来)
        if (v == (_speedPct.value ?: BLEConstants.SPEED_DEFAULT_PCT)) return
        _speedPct.value = v
        refreshSpeedNote()
    }

    /**
     * 松手时提交倍速：写队列项 + 落盘 + 标记"需重新生成"。
     *
     * 与 [previewSpeed] 合起来就是原来的 [setGifSpeed] 语义（拖动期间不做这些）。
     */
    fun commitSpeed() {
        if (!isTimedMode()) return
        val v = _speedPct.value ?: return
        prefs.setGifSpeedPct(v)
        val current = _queue.value?.toMutableList()
        if (current != null && current.any { isTimedType(it.type) && it.speedPct != v }) {
            for (i in current.indices) {
                if (isTimedType(current[i].type)) current[i] = current[i].copy(speedPct = v)
            }
            _queue.value = current
            saveQueue()
        }
        markStaleIfGenerated()
    }

    /** 调整播放倍速: 一步到位（预览 + 提交）。界面拖动时用 [previewSpeed]/[commitSpeed] 两段式 */
    fun setGifSpeed(pct: Int) {
        previewSpeed(pct)
        commitSpeed()
    }

    /** 队列里那一条**定时素材**项（GIF 或 MP4）; 没有则 null。 */
    private fun timedItem(): QueueItem? {
        if (_isImportedMode.value == true) return null
        return _queue.value?.firstOrNull { isTimedType(it.type) }
    }

    /** 倍速/时长/裁剪这些"时间轴参数"是否可用: 队列里存在定时素材且不在导入模式 */
    private fun isTimedMode(): Boolean = timedItem() != null

    /** 当前是不是 MP4。 */
    private fun isVideoMode(): Boolean = timedItem()?.type == "video"

    private fun isTimedType(type: String): Boolean = type == "gif" || type == "video"

    /**
     * 刷新倍速提示:
     *  · 非定时素材模式 ⇒ 说明该参数不可用;
     *  · GIF ⇒ 按缓存的 GCE 逐帧时长给出"会不会丢帧、丢多少";
     *  · MP4 ⇒ 在上面基础上再给出**预估行**（时长/分辨率@帧率/显示帧数/表示法/每帧预算/预计解码帧次，
     *    以及裁剪后是否超槽位上限）—— 视频的生成耗时要提前讲清楚，不能等用户干等几分钟。
     *
     * ⚠ **这里是"预估显示"的故障边界**（V4.10.8）：这些调用点一半在**启动恢复**（[loadQueue]）与
     * 协程里，一旦这里抛异常，用户看到的是"添加视频就闪退"甚至"再也进不去软件"（队列是持久化的，
     * 每次启动都会再走一遍同一条路）。V4.10.7 真的这么炸过一次（中文文案 `%1$d` 收到 `String` ⇒
     * `IllegalFormatConversionException`）。所以整段包一层：**显示失败就显示失败**，
     * 绝不把启动流程带走（同时打日志 + 在提示行里说明），真正的修复仍然靠
     * `StringsFormatTest` 那类用例在提交前拦住。
     */
    private fun refreshSpeedNote() {
        runCatching { refreshSpeedNoteInner() }.onFailure { e ->
            Log.e(TAG, "倍速/预估提示刷新失败（显示层问题，不影响队列与生成）", e)
            // B2c：普通模式只给一句结论；异常类名/message 只在开发者模式显示
            _speedNote.value = if (DeveloperMode.isEnabled()) {
                str(
                    R.string.dev_speed_estimate_failed_fmt,
                    e.javaClass.simpleName,
                    e.message.orEmpty()
                )
            } else {
                getApplication<Application>().getString(R.string.speed_estimate_failed)
            }
        }
    }

    private fun refreshSpeedNoteInner() {
        val res = getApplication<Application>().resources
        val item = timedItem()
        val tier = _genTier.value ?: prefs.getGenTier()
        val pct = _speedPct.value ?: BLEConstants.SPEED_DEFAULT_PCT

        if (item == null) {
            _speedNote.value = res.getString(R.string.speed_gif_only)
            plannedFrames = 0
            refreshBudgetText()
            return
        }
        if (item.type == "video" && videoUnmeasuredRun) {
            _speedNote.value = res.getString(R.string.video_probe_interrupted)
            plannedFrames = 0
            refreshBudgetText()
            return
        }
        if (item.type == "video") {
            refreshVideoEstimate(item, tier, pct)
            return
        }

        val timing = gifTiming
        val delays = timing?.delaysMs?.map { it.toLong() }.orEmpty()
        if (delays.isEmpty()) {
            _speedNote.value = ""
            plannedFrames = 0
            refreshBudgetText()
            return
        }
        // 与生成端同一个 FramePacer + **同一个显示上限定点规则**（全天候 50ms/20FPS,
        // 与帧格式、档位无关）：
        // 这里只是把"当前倍速会不会丢帧、丢多少"提前告诉用户，否则滑杆提示的丢帧数
        // 与实际生成结果会对不上。
        val ceiling = CuFileGenerator.displayCeilingFor(delays, pct, tier.userBytes)
        val plan = BLEConstants.pacePlan(delays, pct, ceiling)
        val fps = Math.round(1000.0 / plan.ceilingDelayMs).toInt()
        // 预算文案要的"帧数"就是这里的槽位数（生成端用的是同一个 pacer 与同一个上限规则）
        plannedFrames = plan.shownFrames
        _speedNote.value = if (plan.dropsFrames) {
            if (DeveloperMode.isEnabled()) {
                res.getString(
                    R.string.speed_note_dropping,
                    plan.ceilingDelayMs,
                    fps,
                    plan.sourceFrames,
                    plan.shownFrames,
                    plan.droppedFrames
                )
            } else {
                res.getString(R.string.speed_note_dropping_short)
            }
        } else {
            if (DeveloperMode.isEnabled()) {
                res.getString(
                    R.string.speed_note_info,
                    plan.sourceFrames,
                    delays.sumOf { it }.toDouble() / 1000.0,
                    BLEConstants.speedFromPct(pct)
                )
            } else {
                res.getString(R.string.speed_note_info_short, plan.sourceFrames, BLEConstants.speedFromPct(pct))
            }
        }
        refreshBudgetText()
    }

    /**
     * 刷新档位预算文案。
     *
     * 口径**只由 [CuFileGenerator.budgetText] 决定**（那里按真正会用的表示法换算,
     * 与生成通路同源）; 这里只负责把两件事喂给它:
     *  · **帧数**: 定时素材（GIF/MP4）= 按倍速与显示上限排布后的槽位数（[plannedFrames],
     *    与倍速提示同源）, 图片 = 队列张数（一张图一条记录）;
     *  · **是否允许压缩**: 只有定时素材通路允许（容量偏紧时它走 `kind=4`）,
     *    图片通路固定 `kind=3`（4:2:0 原样）, 不参与压缩。
     */
    private fun refreshBudgetText() {
        if (videoUnmeasuredRun) {
            _budgetText.value = str(R.string.video_probe_interrupted)
            return
        }
        val tier = _genTier.value ?: prefs.getGenTier()
        val res = getApplication<Application>().resources
        // B2b：普通模式只报"档位 + 容量"；565/4:2:0/帧数/阶梯等生成细节只在开发者模式显示
        if (!DeveloperMode.isEnabled()) {
            _budgetText.value = res.getString(
                R.string.budget_normal_fmt, tier.label, CuFileGenerator.userAreaMb(tier)
            )
            return
        }
        // 文字项：帧格式由 `TextFormat.autoFormat()` 定（当前 = V3 压缩 kind=4），
        // 所以这里的上限**必须**与文字页同一个 `TextTimeline.frameBudget`。
        // 队列页拿不到渲染器（量不了实测地板）⇒ 用兜底地板；**权威数字在文字页**
        // （那里按真实内容实测，与生成端同一份代码），文案里也这么写。
        // 曾经这里按图片口径（565 原样）报"最多 63 帧"，那是**错的**：文字从来不走 565。
        val textItem = _queue.value?.singleOrNull()?.takeIf { it.type == TYPE_TEXT }
        if (textItem != null && _isImportedMode.value != true) {
            val perFrame = TextTimeline.floorWithMargin(TextTimeline.DEFAULT_COMPRESSED_FLOOR_BYTES)
            val b = TextTimeline.frameBudget(tier, perFrame, compressed = true)
            // 每帧 KB 由**同一个格式化器**给出（一位小数）—— 以前文案里写死"5.4KB/帧"，
            // 而旁边的数字是按 5,400×1.05 = 5,670B 算的，两处对不上（V4.10.7 核对）
            _budgetText.value = res.getString(
                R.string.budget_text_fmt, tier.label, b.maxFrames, TextTimeline.perFrameKbText(perFrame)
            )
            return
        }
        val timed = isTimedMode()
        val frames = if (timed) plannedFrames else (_queue.value?.size ?: 0)
        // V4.9.17: 预算行同时报**上限**（硬上限/档位容量/实测时长三选最小）——
        // 切 8M/32M 时它的数字会跟着变, 用户能看出档位差别（切档位看不出变化正是报障点）。
        // ⚠ 压缩那一档: 定时素材通路**恒允许**（它的末档就是压缩档）; 图片通路由**界面开关**决定
        //   （关 ⇒ 只走 kind=1→2→3, 装不下就如实报超出容量）。
        _budgetText.value = CuFileGenerator.budgetText(
            tier, frames,
            allowCompress = if (timed) true else (_imageCompress.value ?: false),
            slotCap = slotCap(tier)
        )
    }

    /**
     * **视频预估行**（写进 [speedNote]，与倍速提示同一处显示）。
     *
     * 数据全部来自 [videoTable]（[VideoTimeline] 预测表）—— 表里每一行都是**调用生成端那同一个函数**
     * （[CuFileGenerator.planTimedMaterial]）算出来的，所以显示的帧数/丢帧/表示法/每帧预算与真正
     * 生成时**逐项一致**；额外给出"预计解码帧次"（见 [VideoTimeline.DECODES_PER_SLOT]）与"预计耗时"（P4）。
     *
     * ⚠ **这条路径上不许有任何媒体 IO**：表在"视频/裁剪/档位"变化时重建一次，
     * 拖动倍速只是查表（这是"拖滑杆不卡"的关键，见 [VideoTimeline] 的说明）。
     */
    private fun refreshVideoEstimate(item: QueueItem, tier: GenTier, pct: Int) {
        val res = getApplication<Application>().resources
        val info = videoInfo
        if (info == null) {
            _speedNote.value = res.getString(R.string.video_estimate_reading)
            plannedFrames = 0
            refreshBudgetText()
            return
        }
        // B2f: 导入即测进行中 —— 明确告知"正在量前 1 秒"，不拿估算值冒充结论
        if (videoMeasuring && item.probe == null) {
            _speedNote.value = res.getString(R.string.video_estimate_probing)
            plannedFrames = 0
            refreshBudgetText()
            return
        }
        val trim = VideoTiming.trimOf(item.trimStartMs, item.trimEndMs, info.durationMs)
        val table = videoTableFor(info, trim, tier, item)
        val row = table.rowFor(pct)
        plannedFrames = 0
        if (row == null) {
            _speedNote.value = ""
            refreshBudgetText()
            return
        }
        if (row.tooManySlots) {
            // V4.9.17: 超上限时把**原因**一起说出来（换 32M 档 / 提倍速 / 裁短 是三种不同的处置）
            // B2c：普通模式只给"怎么办"；帧数/上限来源/容量公式只在开发者模式
            val cap = slotCapFor(tier, item)
            _speedNote.value = if (DeveloperMode.isEnabled()) {
                CuFileGenerator.slotCapMessage(
                    row.slots, table.maxSlots, res.getString(R.string.dev_media_video),
                    cap.reason, tier = tier,
                    perFrameBytes = cap.perFrameBytes, bytesMeasured = cap.bytesMeasured
                )
            } else {
                res.getString(R.string.video_slot_cap_short)
            }
            refreshBudgetText()
            return
        }
        if (!row.usable) {
            // B2f：没有实测（或实测失败）⇒ **绝不**标"可生成"。按保守值给出"大约多少帧"，
            // 并明确这是估算（普通模式一句话，开发者模式带 25KB/帧与上限）。
            if (!table.bytesVerified) {
                _speedNote.value = if (DeveloperMode.isEnabled()) {
                    res.getString(
                        R.string.dev_video_estimate_conservative_fmt,
                        row.slots, table.maxSlots,
                        VideoCapacity.criterion(tier, null).perFrameKbText
                    )
                } else {
                    res.getString(R.string.video_estimate_conservative_fmt, row.slots)
                }
                refreshBudgetText()
                return
            }
            _speedNote.value = if (DeveloperMode.isEnabled()) {
                CuFileGenerator.overCapacityMessage(tier, row.budget, res.getString(R.string.dev_media_video))
            } else {
                res.getString(R.string.video_over_capacity_short)
            }
            refreshBudgetText()
            return
        }
        plannedFrames = row.slots
        // 表示法走**阶梯**（kind=1 → 2 → 3 → 4, 生成时逐档真编一遍量实际字节才定档）⇒
        // 这里如实报**会依次尝试的档位**; 只有"公式已证明装得下"时才敢只报首选档
        // （`guaranteedMode` —— ①档允许相同帧并时长 ⇒ 它的体积由内容决定, 不能拿 mode 当结论）。
        val ladder = row.guaranteedMode?.let { listOf(it) } ?: row.ladder
        // B2f: 压缩档的每帧 KB 用**导入实测**（含余量）—— 不再用 `cap / slots` 那个"预算摊平值"
        // （后者在 1790 帧时只有 4KB，正是"预测不说实话"的另一面）。
        val compressedKb = if (table.measuredFloorBytes > 0) {
            VideoCapacity.criterion(tier, table.measuredFloorBytes).perFrameKbText
        } else {
            VideoCapacity.criterion(tier, null).perFrameKbText
        }
        val codec = ladder.joinToString(" → ") { mode ->
            when (mode) {
                CuRepresentation.MODE_RAW_565 -> res.getString(R.string.video_codec_raw565)
                CuRepresentation.MODE_DELTA -> res.getString(R.string.video_codec_delta)
                CuRepresentation.MODE_RAW_420 -> res.getString(R.string.video_codec_raw420)
                else -> res.getString(R.string.video_codec_compressed, compressedKb)
            }
        }
        // P4: 有实测每帧耗时时补一句"预计约 x 分 y 秒"（没有就只报帧数, 不编数字）
        val timeHint = if (row.estimatedMs > 0L) {
            res.getString(R.string.video_estimate_time, formatDuration(row.estimatedMs))
        } else {
            ""
        }
        // V4.9.18: **设备上的播放时长**（= 各槽 delay 之和, 完全可预测, 不是估算）
        val playHint = res.getString(
            R.string.video_estimate_playback, VideoTimeline.formatPlayback(row.playbackMs)
        )
        _speedNote.value = if (DeveloperMode.isEnabled()) {
            res.getString(
                R.string.video_estimate,
                formatSeconds(trim.endMs - trim.startMs),
                info.displayWidth,
                info.displayHeight,
                info.fpsX1000 / 1000,
                row.slots,
                row.droppedFrames,
                codec,
                row.decodes
            )
        } else {
            // B2c：普通模式只报"素材时长 + 预计显示帧数"；分辨率/FPS/编码/每帧预算/解码量下沉
            res.getString(
                R.string.video_estimate_short,
                formatSeconds(trim.endMs - trim.startMs),
                row.slots
            )
        } + playHint + timeHint
        refreshBudgetText()
    }

    /**
     * **一键调整是否该出现**（B2f）。
     *
     * 出现条件：当前是视频项、测完（或测失败）、**当前设置装不下**。
     * 测量进行中不出现 —— 没有实测数就不许改用户设置（只能等或重测）。
     */
    fun videoAutoAdjustAvailable(): Boolean {
        if (_isImportedMode.value == true || videoMeasuring) return false
        val info = videoInfo ?: return false
        val item = _queue.value?.firstOrNull { it.type == "video" } ?: return false
        val tier = _genTier.value ?: prefs.getGenTier()
        val trim = VideoTiming.trimOf(item.trimStartMs, item.trimEndMs, info.durationMs)
        val row = videoTableFor(info, trim, tier, item)
            .rowFor(_speedPct.value ?: BLEConstants.SPEED_DEFAULT_PCT) ?: return false
        if (row.usable) return false
        // 装不下还得"裁得动"：至少保留 1 帧
        return VideoCapacity.trimEndMsForFrames(
            delaysFor(info, trim), trim.startMs, videoSlotCap(tier, item).slots
        ) != null
    }

    /**
     * **一键调整**（B2f 用户决策）：装不下 ⇒ 按实测保守值**自动裁短**（保留开头可行时长）+
     * 倍速固定 1×；装得下 ⇒ 不动。
     *
     * 产品规则（用户 2026-10-21）：
     *  · 裁剪长度**由实测每帧字节反解**（[VideoTimeline.videoSlotCap] → [VideoCapacity.trimEndMsForFrames]），
     *    不是猜的秒数；
     *  · 裁完必须**明说**"已裁到 X 秒"（普通模式 ≤20 字，中英成对）；
     *  · 没有实测数据 ⇒ 先补测（测量失败时不许拿保守值去改用户视频）；
     *  · 极端情况（裁不出 0 帧/视频太短）给可懂提示。
     */
    fun applyVideoAutoAdjust() {
        if (_isImportedMode.value == true) return
        val info = videoInfo ?: return
        val current = _queue.value?.toMutableList() ?: return
        val idx = current.indexOfFirst { it.type == "video" }
        if (idx < 0) return
        val item = current[idx]
        val tier = _genTier.value ?: prefs.getGenTier()

        // 没测到（失败/尚未开始）⇒ 先补测：不许在"没有实测数"时替用户裁视频。
        if (item.probe?.measured != true) {
            if (videoMeasuring) return
            showMessage(
                getApplication<Application>().getString(R.string.video_probe_retry),
                str(R.string.dev_video_probe_retry_fmt)
            )
            startVideoProbe(info, item.uri)
            return
        }

        val trim = VideoTiming.trimOf(item.trimStartMs, item.trimEndMs, info.durationMs)
        val delays = delaysFor(info, trim)
        val cap = videoSlotCap(tier, item)
        // ★ V5.0.1：一键调整只用到实测上限的 80%（见 VideoCapacity.AUTO_ADJUST_HEADROOM_PERCENT）。
        //   导入实测只采样前 3 秒，运动素材的中段每帧字节会高 30%+；不留白就会
        //   "一键调整后仍报太长 / 生成到 57% 才失败"（用户 2026-10-21 报障）。
        val safeSlots = VideoCapacity.autoAdjustFrameCap(cap.slots)
        var targetEnd = VideoCapacity.trimEndMsForFrames(delays, trim.startMs, safeSlots)
        if (targetEnd == null || targetEnd <= trim.startMs) {
            // 极端情况：连一帧都排不出来（空延迟/测量窗口异常）
            showMessage(
                getApplication<Application>().getString(R.string.video_auto_no_frames),
                str(R.string.dev_video_auto_no_frames_fmt, delays.size, cap.slots)
            )
            return
        }

        // ⚠ **回验（B2g 真机缺陷）**：裁剪后窗口的逐帧时长要**重新从样本时间戳推导**
        //   （`delaysFor` 会按新的 end 重新取样本，最后一帧的时长可能与裁剪前的切分不同）——
        //   60fps 素材实测会在边界多出若干 50ms 槽位（真机 610 → 611 / 551 → 560），
        //   于是"一键调整完仍报太长"。这里用**生成端同一个** `planTimedMaterial` 复算，
        //   不 Ok 就按源帧回退（上限 200 次 ≈ 3.3 秒 @60fps，足以覆盖一个槽位里的源帧数）。
        var refineGuard = 0
        while (refineGuard++ < 200) {
            val t = VideoTiming.trimOf(trim.startMs, targetEnd!!, info.durationMs)
            val plan = CuFileGenerator.planTimedMaterial(
                delaysFor(info, t), BLEConstants.SPEED_DEFAULT_PCT, tier.userBytes, safeSlots
            )
            if (plan is CuFileGenerator.TimedPlanResult.Ok) break
            val cur = delaysFor(info, VideoTiming.trimOf(trim.startMs, targetEnd!!, info.durationMs))
            if (cur.size < 2) break
            targetEnd = (targetEnd!! - cur.last().coerceAtLeast(1L)).coerceAtLeast(trim.startMs + 1L)
        }

        val target = targetEnd.coerceAtMost(trim.endMs)
        val trimmed = target < trim.endMs
        val speedChanged = (_speedPct.value ?: BLEConstants.SPEED_DEFAULT_PCT) !=
                BLEConstants.SPEED_DEFAULT_PCT
        if (!trimmed && !speedChanged) {
            // 本来就装得下 ⇒ 不动（"若本来就装得下则不动"）
            showMessage(getApplication<Application>().getString(R.string.video_auto_already_fits))
            return
        }

        // ① 裁剪（保留开头可行时长；起点不动） ② 倍速 1×（产品口径）
        current[idx] = item.copy(
            trimStartMs = trim.startMs,
            trimEndMs = if (trimmed) target else item.trimEndMs,
            speedPct = BLEConstants.SPEED_DEFAULT_PCT
        )
        _queue.value = current
        _speedPct.value = BLEConstants.SPEED_DEFAULT_PCT
        prefs.setGifSpeedPct(BLEConstants.SPEED_DEFAULT_PCT)
        saveQueue()
        refreshSpeedNote()
        markStaleIfGenerated()

        val keptMs = target - trim.startMs
        // 不足 1 秒时按 1 秒报（"已裁到 0 秒"不可读；最多只差 1 秒，且这时本来就只能生成 1~2 帧）
        val seconds = (keptMs / 1000L).toInt().coerceAtLeast(1)
        if (trimmed) {
            showMessage(
                str(R.string.video_trimmed_fmt, seconds),
                str(
                    R.string.dev_video_trimmed_fmt,
                    cap.slots, cap.perFrameBytes,
                    str(
                        if (cap.bytesMeasured) R.string.dev_probe_source_measured
                        else R.string.dev_probe_source_conservative
                    ),
                    delays.size, keptMs, trim.endMs - trim.startMs
                )
            )
        } else {
            showMessage(
                str(R.string.video_auto_speed_fmt, "%.1fX".format(java.util.Locale.US, 1.0f)),
                str(R.string.dev_video_auto_speed_fmt, cap.slots, cap.perFrameBytes, delays.size)
            )
        }
    }

    /**
     * **时长文案**（`"1分15秒"` / `"12秒"`）—— 直接复用 [VideoTimeline.formatPlayback]。
     *
     * V4.10.7: 这里曾经自己又写了一份（同样的"分/秒"拼装）⇒ 同一台设备上"预计生成时长"与
     * "播放时长"两句话由两份实现产出，任何一处改口径就会出现两种说法。**格式化只有一处**。
     */
    private fun formatDuration(ms: Long): String = VideoTimeline.formatPlayback(ms)

    /** 裁剪窗口内的逐帧时长（与生成端 `generateFromVideo` 同一个来源/兜底） */
    private fun delaysFor(info: VideoSource.VideoInfo, trim: VideoTiming.Trim): List<Long> {
        val samples = VideoTiming.samplesIn(info.sampleTimesUs, trim)
        return if (samples.isNotEmpty()) {
            VideoTiming.frameDelays(samples, trim).toList()
        } else {
            VideoTiming.uniformDelays(trim).toList()
        }
    }

    /** 该视频项实测到的每帧地板（未加余量；null = 没测到） */
    private fun measuredFloorOf(item: QueueItem?): Int? =
        item?.probe?.perFrameBytes?.takeIf { it > 0 }

    /** 生成成本的素材指纹（视频 = `video|uri|时长`，与 [GenerationController.costOf] 配套） */
    private fun videoCostKey(item: QueueItem): String =
        "video|${item.uri}|${videoInfo?.durationMs ?: 0L}"

    /** 当前素材的生成成本指纹（视频/GIF；图片/文字不需要时长上限） */
    private fun generationCostKey(item: QueueItem?): String? = when (item?.type) {
        "video" -> videoCostKey(item)
        "gif" -> "gif|${item.uri}"
        else -> null
    }

    /**
     * 每帧实测耗时（ms；0 = 没测过）—— **按素材+档位**取（B2f 修掉全局值互相覆盖）。
     *
     * ⚠ 只认**成功生成**的墙钟值：导入实测那 7 秒里，每帧是 `MediaMetadataRetriever` 逐帧
     * seek 取画面的随机访问成本，而真实生成走顺序硬解/帧缓存 ⇒ 两者不是一个量级。
     * 拿它去套"3 分钟时长预算"会把本来 1 分钟能跑完的素材砍到 30 秒。
     */
    private fun generationMsPerFrame(item: QueueItem?, tier: GenTier): Long {
        if (item == null) return 0L
        val key = generationCostKey(item) ?: return 0L
        return GenerationController.costOf(key, tier.code)
    }

    /**
     * **某素材在某档的生效槽位上限**（B2f 唯一计算处）。
     *
     * 视频 = [VideoTimeline.videoSlotCap]（档位容量 / 时长预算 / **实测字节**三者取小）；
     * GIF = 旧两条（没有逐帧字节的实测口径）；图片/文字不走这里。
     *
     * 预测表（[videoTableFor]）、预算文案（[refreshBudgetText]）、一键调整
     * （[applyVideoAutoAdjust]）、**真正生成时**传给 `generateFromVideo`/`generateFromGif`
     * 的都是它 —— 界面与生成端不可能再各说各话。
     */
    private fun slotCapFor(tier: GenTier, item: QueueItem?): VideoTiming.SlotCap = when (item?.type) {
        "video" -> VideoTimeline.videoSlotCap(
            tier, measuredFloorOf(item), generationMsPerFrame(item, tier)
        )

        "gif" -> VideoTimeline.effectiveSlotCap(tier, generationMsPerFrame(item, tier))
        else -> VideoTimeline.effectiveSlotCap(tier, 0L)
    }

    /** 当前定时素材的生效上限（GIF/视频）；无定时素材 ⇒ 旧两条口径 */
    private fun slotCap(tier: GenTier): VideoTiming.SlotCap = slotCapFor(tier, timedItem())

    /** 视频通路专用的上限（生成时按**捕获的那一项**算，不受生成期间队列变化影响） */
    private fun videoSlotCap(tier: GenTier, item: QueueItem): VideoTiming.SlotCap =
        VideoTimeline.videoSlotCap(tier, measuredFloorOf(item), generationMsPerFrame(item, tier))

    /**
     * 取（必要时重建）当前视频的预测表。
     *
     * 重建条件：**视频换了 / 裁剪窗口变了 / 档位容量变了 / 槽位上限变了 / 每帧实测值变了** ——
     * 倍速**不在**其中（表中已含全部倍速档）。上限与实测值都进条件，是因为它们一变，
     * "这一行是不是可生成"就会变（B2f）。
     * 重建本身是纯算术（20 档 × 一次 O(帧数) 排布），可在主线程调用。
     */
    private fun videoTableFor(
        info: VideoSource.VideoInfo,
        trim: VideoTiming.Trim,
        tier: GenTier,
        item: QueueItem
    ): VideoTimeline.Table {
        val cap = slotCapFor(tier, item)
        val msPerFrame = generationMsPerFrame(item, tier)
        val floor = measuredFloorOf(item) ?: 0
        val verified = item.probe?.measured == true
        val cached = videoTable
        if (cached != null && cached.coversTrim(trim.startMs, trim.endMs) &&
            videoTableTierBytes == tier.userBytes && cached.maxSlots == cap.slots &&
            cached.msPerFrame == msPerFrame && videoTableFloorBytes == floor &&
            videoTableBytesVerified == verified
        ) {
            return cached
        }
        val table = VideoTimeline.build(
            delaysFor(info, trim), trim, tier.userBytes, cap.slots,
            msPerFrame = msPerFrame, measuredFloorBytes = floor, bytesVerified = verified
        )
        videoTable = table
        videoTableTierBytes = tier.userBytes
        videoTableFloorBytes = floor
        videoTableBytesVerified = verified
        return table
    }

    private fun formatSeconds(ms: Long): String =
        String.format(java.util.Locale.US, "%.1fs", ms / 1000.0)

    /**
     * 档位 / 倍速变了 → 已生成的文件标记为"需重新生成"。
     *
     * ⚠ **只在状态发生跳变时提示一次**：倍速滑杆拖动时每一步都会调到这里（几十次），
     * 早期实现每次都 `_message.value = …`，于是 Toast 连着弹（用户反馈的"一直跳"）。
     * 另外反向也要处理：用户把参数**改回**生成时的取值 ⇒ 文件不再过期，标记要清掉。
     */
    private fun markStaleIfGenerated() {
        val result = _generationResult.value ?: return
        if (!result.success || result.file == null) return
        if (_isImportedMode.value == true) return
        val tierChanged = generatedTierCode != null && generatedTierCode != (_genTier.value?.code ?: 0)
        // 倍速/裁剪只影响定时素材(GIF/MP4): 图片模式下改它们不该把已生成的文件标记为过期
        val speedChanged = isTimedMode() && generatedSpeedPct != null &&
                generatedSpeedPct != (_speedPct.value ?: 0)
        val trimChanged = isVideoMode() && generatedVideoKey != null && generatedVideoKey != videoKey()
        val stale = tierChanged || speedChanged || trimChanged
        if (stale == (_needRegenerate.value == true)) return      // 无跳变 ⇒ 不重复提示
        _needRegenerate.value = stale
        if (stale) _message.value = getApplication<Application>().getString(R.string.need_regenerate_hint)
    }

    /**
     * 消费掉当前提示（一次性）。
     *
     * `_message` 是普通 `MutableLiveData`：界面重新观察（切 Tab、转屏、Fragment 重建）时
     * 会把**最后一条**再投递一次，于是"早就看过的提示"又弹一遍。界面弹完 Toast 就调用本方法
     * 把它清空，从而保证每条提示只出现一次。
     */
    fun onMessageShown() {
        if (!_message.value.isNullOrEmpty()) _message.value = ""
    }

    /**
     * 发一条提示：`normal` 给普通用户（结论），`detail` 只在开发者模式显示（可选）。
     *
     * 用成对数据而不是两个独立 LiveData：界面可据 `normal == 当前提示` 判断明细是否过期，
     * 这样直接走 [_message] 的普通提示不会把上一条的技术明细留在屏幕上。
     */
    private fun showMessage(normal: String, detail: String? = null) {
        _message.value = normal
        _messageDetail.value = MessageDetail(normal, detail.orEmpty())
    }

    /**
     * 取字符串（B2d）：本类的**用户可见文案全部走 resources**，中英各一份。
     *
     * 直写中文在 en 语言下会原样上屏（i18n 缺陷），`_rel/check_copy.py` 也会拦；
     * 普通模式的文案必须 ≤20 字/句、不含技术词；技术明细用 `dev_` 前缀的键，
     * 只有开发者模式才会被读到。
     */
    private fun str(resId: Int, vararg args: Any): String =
        getApplication<Application>().getString(resId, *args)

    private fun markGenerated(tierCode: Int? = null) {
        // 优先用"生成时那个档位"（结果带回来的），否则退回当前档位
        generatedTierCode = tierCode ?: _genTier.value?.code
        generatedSpeedPct = _speedPct.value
        generatedVideoKey = videoKey()
        _needRegenerate.value = false
    }

    /**
     * 视频的"生成参数指纹" = `时长|裁剪起|裁剪止`。
     *
     * 倍速由 [generatedSpeedPct] 单独盯；裁剪只对 MP4 有意义，因此单独算一个键，
     * 免得把 `QueueItem` 的 data class 整体塞进"过期判定"（那样任何字段变化都会误报）。
     */
    private fun videoKey(): String? {
        val item = _queue.value?.firstOrNull { it.type == "video" } ?: return null
        return "${videoInfo?.durationMs ?: 0}|${item.trimStartMs}|${item.trimEndMs}"
    }

    // ══════════════════════════════════════════════════════════════════════
    // 队列维护
    // ══════════════════════════════════════════════════════════════════════

    /**
     * 批量加入图片 (逐张裁切缓存); 队列里原有的**定时素材**（GIF / MP4）会被清掉（三者互斥：
     * 一个 .cu 只能是一种素材，图片可以多张、GIF/MP4 只能一条）。
     */
    fun addImages(uris: List<Uri>) {
        cancelGeneration("换图片素材")
        if (_isImportedMode.value == true) {
            _message.value = str(R.string.queue_import_readonly_image)
            return
        }
        _isProcessing.value = true
        viewModelScope.launch {
            try {
                val context = getApplication<Application>()
                val current = _queue.value?.toMutableList() ?: mutableListOf()
                if (current.any { isTimedType(it.type) }) {
                    current.clear()
                    _message.value = str(R.string.queue_cleared_timed)
                }
                // V4.10.4: 文字素材与图片**不能共存**（一个 .cu 只能有一种表示法，
                // 混排会被写入器直接拒收）⇒ 加图片先把文字项清掉（用户口径："其他格式的加入
                // 队列时也需要清空文字素材"）。文字项本来就独占队列，所以这里等价于清空队列。
                if (current.any { it.type == TYPE_TEXT }) {
                    current.clear()
                    _message.value = str(R.string.queue_cleared_text)
                }
                for (uri in uris) {
                    val name = getDisplayName(uri)
                    // 失败必须带上步骤与原因: 只说"处理图片失败"没法定位 (格式/内存/缓存目录都可能)
                    when (val cropResult = ImageProcessor.cropAndCache(context, uri)) {
                        is ImageProcessor.CropResult.Ok -> {
                            // 图片默认停留 1 秒 (语义: 这张到下一张的切换间隔)
                            current.add(QueueItem(cropResult.cachedUri, name, "image", 1000L))
                        }

                        is ImageProcessor.CropResult.Fail -> {
                            Log.w(TAG, "图片处理失败: $name ${cropResult.step} ${cropResult.reason}")
                            // B2b：普通模式只给结论；文件名/步骤/原因进开发者模式
                            showMessage(
                                getApplication<Application>().getString(R.string.image_process_failed),
                                str(
                                    R.string.dev_image_process_failed_fmt,
                                    name, cropResult.step, cropResult.reason
                                )
                            )
                        }
                    }
                }
                _queue.value = current
                gifTiming = null
                videoInfo = null
                resetVideoCaches()           // 换素材 ⇒ 预测表/实测结果/缩略图缓存全部作废
                refreshSpeedNote()
                saveQueue()
                markStaleIfGenerated()
            } catch (e: Exception) {
                Log.w(TAG, "批量添加图片出错", e)
                showMessage(
                    getApplication<Application>().getString(R.string.image_process_failed),
                    str(R.string.dev_image_process_error_fmt, e.javaClass.simpleName, e.message.orEmpty())
                )
            } finally {
                _isProcessing.value = false
            }
        }
    }

    // ══════════════════════════════════════════════════════════════════════
    // 眼镜照片入队（P2：不取消生成、不清文字/GIF/视频）
    // ══════════════════════════════════════════════════════════════════════

    /** 眼镜屏“队列 N 项”的口径（图片页看到的同一个 `_queue`）。 */
    fun glassesQueueSize(): Int = _queue.value?.size ?: 0

    /**
     * 眼镜模式可拍张数上限（当前档位 + 「图片允许压缩」开关）。
     *
     * 关压缩 = `kind=3` 4:2:0 的 `raw420`；开压缩 = 本档记录条数上限 `compressed`
     * （与手机图片页预算行同一套 [CuFileGenerator.imageCapacity] 口径，不另写公式）。
     */
    fun glassesCapacity(): Int {
        val tier = _genTier.value ?: BLEConstants.GenTier.DEFAULT
        val capacity = CuFileGenerator.imageCapacity(tier)
        return if (_imageCompress.value == true) capacity.compressed else capacity.raw420
    }

    /** 队列里是否有不能与图片混排的素材（文字/GIF/视频/导入的 `.cu`）。 */
    fun glassesHasBlockingMaterial(): Boolean {
        if (_isImportedMode.value == true) return true
        return _queue.value.orEmpty().any { it.type != "image" }
    }

    /**
     * P5c：语音“生成”入口。**复用图片页现有的 [generateCuFile]**（同一条生成通道、同一个
     * `GenerationController`、同一个档位/素材指纹口径），只是先做最便宜的可行性判断。
     *
     * @return true = 已交给生成控制器；false = 队列空/有互斥素材/正在处理，**没有**启动生成。
     */
    fun glassesGenerate(): Boolean {
        if (_isProcessing.value == true) return false
        if (glassesQueueSize() <= 0) return false
        if (glassesHasBlockingMaterial()) return false
        generateCuFile()
        return GenerationController.isRunning()
    }

    /**
     * **P2/P3 眼镜照片专用入队**：只追加一张已落盘图片，绝不取消生成、绝不清空/替换素材。
     *
     * P3c：**没有拍照最小间隔**；[delayMs] 只是这一张的**播放停留**（默认 1 s），
     * 与下一次拍照无关。队列容量/素材互斥判定统一走 [GlassesPhotoQueuePolicy]
     * （与屏上/单测同一口径）。
     *
     * 回调时序：`_isProcessing=false` **先复位再回调**，这样 autoGen 可以在回调里立刻
     * `generate()`（否则会被“处理中”误判为不可生成）。
     *
     * 与 [addImages] 的区别（P0 遗留的根因）：
     *  · `addImages` 第一行 `cancelGeneration(...)`、并且会 `current.clear()` 掉定时/文字素材；
     *  · 这里先做互斥与容量校验，存在非图片素材直接 [GlassesAppendReject.OTHER_MATERIAL]，
     *    在裁切完成后**再校验一次**（防止等待裁切期间用户换了素材），全程不动 `GenerationController`。
     *
     * 线程：主线程调用；裁切在 IO 协程，回调回主线程。
     */
    fun appendGlassesPhoto(
        uri: Uri,
        delayMs: Long = DEFAULT_GLASSES_PHOTO_DELAY_MS,
        clearQueue: Boolean = false,
        onResult: (GlassesAppendResult) -> Unit,
    ) {
        /** 追加前/裁切后的同一套校验；返回拒绝原因（`null` = 允许）。 */
        fun policyReject(): GlassesAppendReject? =
            when (val decision = GlassesPhotoQueuePolicy.decide(
                imported = _isImportedMode.value == true,
                blocked = glassesHasBlockingMaterial(),
                queueSize = glassesQueueSize(),
                capacity = glassesCapacity(),
            )) {
                GlassesPhotoAppendDecision.Append -> null
                is GlassesPhotoAppendDecision.Reject -> decision.reason
            }

        if (!clearQueue) {
            policyReject()?.let { reason ->
                onResult(GlassesAppendResult.Rejected(reason))
                return
            }
        }
        _isProcessing.value = true
        viewModelScope.launch {
            var outcome: GlassesAppendResult = GlassesAppendResult.Rejected(
                GlassesAppendReject.IMAGE_FAILED
            )
            try {
                val context = getApplication<Application>()
                val displayName = getDisplayName(uri)
                when (val cropResult = ImageProcessor.cropAndCache(context, uri)) {
                    is ImageProcessor.CropResult.Ok -> {
                        if (clearQueue) {
                            // 单张：任何情况下先清空；多张遇到 GIF/视频/导入/文字：也先清空。
                            clearAll()
                        }
                        // 裁切期间可能变了队列（用户换素材/导入）⇒ 追加前再校验一次
                        val reject = if (clearQueue) null else policyReject()
                        if (reject != null) {
                            outcome = GlassesAppendResult.Rejected(reject)
                        } else {
                            val current = _queue.value.orEmpty()
                            val updated = current + QueueItem(
                                cropResult.cachedUri,
                                displayName,
                                "image",
                                // P3c：多张的每张播放停留；与拍照间隔无关。
                                CuFileGenerator.imageStayDelayMs(delayMs),
                            )
                            _queue.value = updated
                            gifTiming = null
                            videoInfo = null
                            resetVideoCaches()
                            refreshSpeedNote()
                            saveQueue()
                            // 只标"需重新生成"；不取消正在跑的任务（P2 R1）
                            markStaleIfGenerated()
                            Log.i(TAG, "眼镜照片已追加到队列: index=${updated.lastIndex} total=${updated.size}")
                            outcome = GlassesAppendResult.Ok(updated.lastIndex, updated.size)
                        }
                    }

                    is ImageProcessor.CropResult.Fail -> {
                        Log.w(TAG, "眼镜照片裁切失败: $displayName ${cropResult.step} ${cropResult.reason}")
                        outcome = GlassesAppendResult.Rejected(GlassesAppendReject.IMAGE_FAILED)
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "眼镜照片入队出错", e)
                outcome = GlassesAppendResult.Rejected(GlassesAppendReject.IMAGE_FAILED)
            } finally {
                _isProcessing.value = false
            }
            // 先复位“处理中”再回调：autoGen 需要在这里立刻生成
            onResult(outcome)
        }
    }

    /** 加入 GIF: 替换整个队列 (GIF 与图片互斥), 并异步读一次逐帧时长 */
    fun addGif(uri: Uri) {
        cancelGeneration("换动画素材")
        if (_isImportedMode.value == true) {
            _message.value = str(R.string.queue_import_readonly_gif)
            return
        }
        val name = getDisplayName(uri)
        // GIF 不复制到应用缓存, 队列里存的就是原始 content:// —— 必须长期持有读权限:
        // 否则重启后授权失效, 缩略图退化成占位图、生成 .cu 报"无法打开 GIF"
        persistReadPermission(uri)
        val speed = prefs.getGifSpeedPct()
        _queue.value = listOf(QueueItem(uri, name, "gif", 0L, speed))
        _isImportedMode.value = false
        _speedPct.value = speed
        videoInfo = null
        resetVideoCaches()               // 换成 GIF ⇒ 视频的预测表/实测结果/缩略图全部作废
        _message.value = str(R.string.queue_gif_added)
        clearGenerationResult()

        viewModelScope.launch {
            val timing = CuFileGenerator.readGifTiming(getApplication(), uri)
            gifTiming = timing
            refreshSpeedNote()
            if (!timing.fromGif) {
                // B2b：ms/帧 属于技术细节 ⇒ 普通模式只说"按默认速度播放"
                showMessage(
                    getApplication<Application>().getString(R.string.gif_delay_default),
                    str(R.string.dev_gif_delay_default_fmt, GifDelayParser.DEFAULT_DELAY_MS)
                )
            }
        }
        saveQueue()
    }

    /**
     * **文字项入队**（V4.10.0）：整条队列替换成这一个文字项 —— 与 GIF/MP4 同规矩
     * （一个 `.cu` 只能有一种表示法：文字走 `kind=4`、图片是 `kind=3`，混排会被写入器拒收）。
     *
     * 入队后到「图片」页点生成 → 发送，与其它素材完全同一条链路
     * （进度 / 取消 / 唤醒锁 / 校验 / 发送守卫都在那边）；「图片」页的**生成目标会变灰**，
     * 档位由文字页自己那组开关决定（见 `ImageQueueFragment.refreshGenTierAvailability`）。
     *
     * @return true = 真的入队了（界面据此跳到「图片」页 + 报"已加入"）；
     *   false = 被拒（导入模式等），[message] 里已写明原因，界面直接显示它
     */
    fun addTextItem(spec: TextSpec): Boolean {
        cancelGeneration("换素材")
        if (_isImportedMode.value == true) {
            _message.value = str(R.string.queue_import_readonly_text)
            return false
        }
        val name = if (spec.mode == TextTimeline.Mode.PAGE) {
            str(R.string.queue_name_text_page)
        } else {
            str(R.string.queue_name_text_scroll)
        }
        _queue.value = listOf(QueueItem(Uri.EMPTY, name, TYPE_TEXT, 0L, text = spec))
        _isImportedMode.value = false
        videoInfo = null
        resetVideoCaches()
        _message.value = str(R.string.queue_text_added)
        clearGenerationResult()
        saveQueue()
        return true
    }

    /**
     * 加入 MP4：替换整个队列（与图片/GIF 互斥），随后**异步**读一次视频元信息。
     *
     * 读元信息要遍历视频轨的样本时间戳（不解码画面），长视频上是几十到几百毫秒的活儿
     * ⇒ 必须离开主线程；读失败（无视频轨/不可解码）时给出可执行提示并清掉这一项。
     *
     * 与 GIF 的差别只有"时间戳从哪来"：GIF = GCE，MP4 = 视频轨样本 PTS；
     * 之后的显示上限/丢帧/表示法阶梯/速率搜索全在 [CuFileGenerator.generateFromVideo] 里与 GIF 共用。
     */
    fun addVideo(uri: Uri) {
        cancelGeneration("换视频素材")
        videoProbeSuppressed = false
        if (_isImportedMode.value == true) {
            _message.value = str(R.string.queue_import_readonly_video)
            return
        }
        val name = getDisplayName(uri)
        // 与 GIF 同一约定：不复制进缓存，队列里存原始 content:// ⇒ 必须长期持有读权限
        persistReadPermission(uri)
        val speed = prefs.getGifSpeedPct()
        _queue.value = listOf(QueueItem(uri, name, "video", 0L, speed))
        _isImportedMode.value = false
        _speedPct.value = speed
        videoInfo = null
        resetVideoCaches()               // 换素材 ⇒ 预测表与缩略图缓存全部作废
        _message.value = str(R.string.queue_video_added)
        clearGenerationResult()
        _speedNote.value = getApplication<Application>().resources.getString(R.string.video_estimate_reading)
        saveQueue()

        viewModelScope.launch {
            val info = withContext(Dispatchers.IO) {
                VideoSource.readInfo(getApplication(), uri)
            }
            if (info == null) {
                _message.value = getApplication<Application>().resources
                    .getString(R.string.video_estimate_failed)
                videoInfo = null
                refreshSpeedNote()          // 会显示"读取失败"那一行
                return@launch
            }
            videoInfo = info
            // B2f 导入即测：前 1 秒走真实生成通路编码，实测每帧字节 ⇒ 容量判据（预测/一键/生成同源）。
            // 异步：读元信息之后立刻开始，用户能看到"正在实测…"；失败则按保守值估算且不标可生成。
            startVideoProbe(info, uri)
            // 裁剪窗口按视频时长钳一次（队列项里存的还是用户填的起止）
            refreshSpeedNote()
            showMessage(
                getApplication<Application>().getString(R.string.video_added),
                str(
                    R.string.dev_video_added_fmt,
                    name, info.displayWidth, info.displayHeight, info.durationMs / 1000.0
                )
            )
        }
    }

    /** 清空队列与生成结果, 并把传输状态一起复位 (避免 UI 卡在"传输中") */
    fun clearAll() {
        // 队列都要清空了 ⇒ 在跑的生成必须先停（否则它会继续写、还会删掉下一个任务的产物）
        cancelGeneration("清空队列")
        if (_isImportedMode.value == true) {
            importedCuFile?.let { (getApplication<CUSO4Application>()).tempFiles.remove(it.absolutePath) }
            importedCuFile?.delete()
            importedCuFile = null
            _generationResult.value = null
        }
        _queue.value = emptyList()
        gifTiming = null
        videoInfo = null
        resetVideoCaches()
        refreshSpeedNote()
        _isImportedMode.value = false
        _isProcessing.value = false
        _isGenerating.value = false
        _transferState.value = FileTransferManager.TransferState.IDLE
        _transferProgress.value = 0f
        _eraseCompleted.value = false
        _needRegenerate.value = false
        _message.value = str(R.string.queue_cleared)
        clearGenerationResult()
        saveQueue()
        // 队列清空后裁剪缓存与缩略图内存缓存都没用了: 立刻回收磁盘与内存, 不等系统触发
        ImageProcessor.clearThumbnailCache()
        (getApplication<Application>() as CUSO4Application).sweepUnusedCache()
    }

    /** 删除队列中的某一项 (导入模式只读) */
    fun removeItem(position: Int) {
        if (_isImportedMode.value == true) {
            _message.value = str(R.string.queue_import_readonly_item)
            return
        }
        val current = _queue.value?.toMutableList() ?: return
        if (position !in current.indices) return
        current.removeAt(position)
        _queue.value = current
        // 删项会改变"被生成的到底是哪份素材" ⇒ 在跑的任务立刻停手（半成品由生成器自己清理）
        cancelGeneration("队列项被删除")
        // 定时素材被删掉 ⇒ 它的"时间轴来源"缓存（GIF 的 GCE / MP4 的元信息）也一起失效
        if (current.none { isTimedType(it.type) }) {
            gifTiming = null
            videoInfo = null
            resetVideoCaches()
            refreshSpeedNote()
        }
        saveQueue()
        markStaleIfGenerated()
    }

    /**
     * 图片项: 修改"这张到下一张"的停留时长。
     * 钳位区间与 [CuFileGenerator]/[com.asurtr.cuso4__v1.ui.adapter.ImageQueueViewHolder] 一致。
     */
    fun updateDelay(position: Int, delayMs: Long) {
        val current = _queue.value?.toMutableList() ?: return
        if (position !in current.indices) return
        val old = current[position]
        if (isTimedType(old.type)) return
        current[position] = old.copy(
            delayMs = delayMs.coerceIn(BLEConstants.CU_MIN_DELAY_MS, MAX_IMAGE_DELAY_MS)
        )
        _queue.value = current
        saveQueue()
        markStaleIfGenerated()
    }

    /** [V4.11.34] 拖动排序: 移动队列项 (顺序改变 ⇒ 已生成产物过期) */
    fun moveItem(from: Int, to: Int) {
        if (_isImportedMode.value == true) return
        val current = _queue.value?.toMutableList() ?: return
        if (from !in current.indices || to !in current.indices || from == to) return
        val item = current.removeAt(from)
        current.add(to, item)
        _queue.value = current
        cancelGeneration("队列顺序被调整")
        saveQueue()
        markStaleIfGenerated()
    }

    /** [V4.11.34] 一键设定所有图片项的停留时长 (ms) */
    fun setAllImageDelays(delayMs: Long) {
        if (_isImportedMode.value == true) return
        val current = _queue.value?.toMutableList() ?: return
        val d = delayMs.coerceIn(BLEConstants.CU_MIN_DELAY_MS, MAX_IMAGE_DELAY_MS)
        var changed = false
        for (i in current.indices) {
            val it = current[i]
            if (!isTimedType(it.type) && it.type == "image" && it.delayMs != d) {
                current[i] = it.copy(delayMs = d)
                changed = true
            }
        }
        if (!changed) return
        _queue.value = current
        saveQueue()
        markStaleIfGenerated()
    }

    /** 视频时长（ms）；未知/不是视频项 ⇒ 0。界面用它给裁剪输入框做上界提示。 */
    fun videoDurationMs(): Long = videoInfo?.durationMs ?: 0L

    // ══════════════════════════════════════════════════════════════════════
    // 视频帧（缩略图 / 预览）—— 缓存 + 异步, **绑定路径绝不解码**
    // ══════════════════════════════════════════════════════════════════════

    /** 只看缓存（列表绑定、预览取图都走这里）。null = 还没有，调用方应调 [ensureVideoFrame] */
    fun cachedVideoFrame(uri: Uri, size: Int): Bitmap? =
        synchronized(videoFrames) { videoFrames[videoFrameKey(uri, size)] }

    /** 这一帧是不是**已经确定取不到**（解码失败过）。界面据此停止等待并给提示 */
    fun videoFrameUnavailable(uri: Uri, size: Int): Boolean =
        synchronized(videoFrames) { videoFramesFailed.contains(videoFrameKey(uri, size)) }

    /**
     * 请求解码这一帧（异步 + 去重；就绪后 [videoFrameTick] 变化，界面再回来取缓存）。
     *
     * 复用已经读到的 [videoInfo] 可以省掉一次"扫全部样本 + 解一帧判方向" ——
     * 但只在请求的 uri 确实就是当前视频项时才复用（否则宁可自己去读）。
     */
    fun ensureVideoFrame(uri: Uri, size: Int) {
        val key = videoFrameKey(uri, size)
        synchronized(videoFrames) {
            if (videoFrames.containsKey(key) || videoFramesFailed.contains(key)) return
            if (!videoFramesInFlight.add(key)) return
        }
        val app = getApplication<Application>()
        viewModelScope.launch {
            val currentVideoUri = _queue.value?.firstOrNull { it.type == "video" }?.uri
            val known = videoInfo?.takeIf { currentVideoUri == uri }
            val bmp = withContext(Dispatchers.IO) {
                VideoSource.thumbnail(app, uri, size, known)
            }
            synchronized(videoFrames) {
                videoFramesInFlight.remove(key)
                if (bmp != null) {
                    videoFrames[key] = bmp
                    while (videoFrames.size > VIDEO_FRAME_CACHE) {
                        val oldest = videoFrames.keys.firstOrNull() ?: break
                        videoFrames.remove(oldest)
                    }
                } else {
                    videoFramesFailed.add(key)
                }
            }
            // 值本身无意义: 界面收到"变了"就回来取缓存（主线程投递 ⇒ 可以直接动 View）
            _videoFrameTick.postValue(System.nanoTime())
        }
    }

    private fun videoFrameKey(uri: Uri, size: Int): String = "$uri|$size"

    /** 换素材 / 清空时把视频相关的缓存一起丢掉（缩略图、预测表、实测结果、失败标记） */
    private fun resetVideoCaches() {
        videoProbeJob?.cancel()
        videoProbeJob = null
        videoProbeStopJob?.cancel()
        videoProbeStopJob = null
        videoMeasuring = false
        videoTable = null
        videoTableTierBytes = 0L
        videoTableFloorBytes = -1
        videoTableBytesVerified = false
        synchronized(videoFrames) {
            videoFrames.clear()
            videoFramesInFlight.clear()
            videoFramesFailed.clear()
        }
    }

    /**
     * **导入即测**（B2f）：加入/恢复视频后，异步把**前 1 秒**按真实生成通路编码一遍，
     * 实测每帧字节（[CuFileGenerator.measureVideoFloorBytes]），把结果写回该队列项
     * [QueueItem.probe]（含两个档位的容量判定）。
     *
     * 为什么要写回队列项而不是只放一个全局变量：队列可能被换素材/重启恢复，
     * 而"这份视频测出来的数"必须跟着**这份素材**走（诊断报告 R3 的同类问题：全局值会被覆盖）。
     *
     * 测量失败也会记一条 `measured=false` 的 probe（而不是留 null）：
     *  · 预测表据此把行标成"保守估算、不可生成"（用户口径：没测到就不许说能生成）；
     *  · 一键调整会先重测，而不是拿保守值去改用户的视频。
     */
    private fun startVideoProbe(info: VideoSource.VideoInfo, uri: Uri) {
        videoProbeJob?.cancel()
        if (videoProbeSuppressed) {
            videoMeasuring = false
            refreshSpeedNote()
            return
        }
        videoMeasuring = true
        refreshSpeedNote()
        val app = getApplication<Application>()
        videoProbeJob = viewModelScope.launch {
            val started = System.currentTimeMillis()
            // ⚠ 取消必须原样上抛（换素材/清空队列时不能让 runCatching 把它吞成"测量失败"）
            val probe = try {
                CuFileGenerator.measureVideoFloorBytes(app, uri, info)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "视频实测失败（按保守值估算，不标可生成）", e)
                null
            } ?: VideoCapacity.Probe.failed(
                0, 0L, System.currentTimeMillis() - started,
                info.durationMs
            )
            // 期间换了素材/清空队列 ⇒ 结果作废（不能把 A 的实测写进 B）
            val now = _queue.value?.firstOrNull { it.type == "video" }
            if (now == null || now.uri != uri) return@launch
            videoMeasuring = false
            val current = _queue.value?.toMutableList() ?: return@launch
            val idx = current.indexOfFirst { it.type == "video" && it.uri == uri }
            if (idx < 0) return@launch
            current[idx] = current[idx].copy(probe = probe)
            _queue.value = current
            refreshSpeedNote()
            Log.i(
                TAG,
                "CUVID probe cached uri=$uri measured=${probe.measured} " +
                        "perFrame=${probe.perFrameBytes}B frames=${probe.frames} " +
                        "window=${probe.windowMs}ms elapsed=${probe.elapsedMs}ms"
            )
        }
    }

    /**
     * 更新视频项的**裁剪窗口**（秒 → ms；`end ≤ 0` / 未填 = 整段）。
     *
     * 钳位只走 [VideoTiming.trimOf]（与生成端同一处），因此"预估行显示的帧数"
     * 与实际生成的帧数必然一致。裁剪变了 ⇒ 已生成的文件标记为"需重新生成"。
     */
    fun updateTrim(position: Int, startMs: Long, endMs: Long) {
        if (_isImportedMode.value == true) return
        val current = _queue.value?.toMutableList() ?: return
        val item = current.getOrNull(position) ?: return
        if (item.type != "video") return
        val duration = videoInfo?.durationMs ?: 0L
        val trim = VideoTiming.trimOf(startMs, endMs, duration)
        if (item.trimStartMs == trim.startMs && item.trimEndMs == trim.endMs) return
        current[position] = item.copy(trimStartMs = trim.startMs, trimEndMs = trim.endMs)
        _queue.value = current
        saveQueue()
        refreshSpeedNote()
        markStaleIfGenerated()
    }

    // ══════════════════════════════════════════════════════════════════════
    // 生成
    // ══════════════════════════════════════════════════════════════════════

    /**
     * 按队列内容选择生成通路: 单个 GIF/MP4 走定时素材通路, 全图片走图片通路, 混合则拒绝。
     *
     * **单飞（V4.9.13）**：生成是一件几十秒到几分钟的长活, 而且它**独占**两样东西 ——
     * `CuFileGenerator` 里那组复用的转换缓冲, 以及"只保留最新一份产物"的收尾逻辑。
     * 所以：
     *  · 起新任务前**先取消**旧任务（正常路径上按钮已经禁用了, 这里是兜底）；
     *  · 队列被清空 / 换素材 / 导入 `.cu` 时**取消**在跑的任务（见 [cancelGeneration]）;
     *  · 结果与进度都带**任务号**：旧任务跑完不再写回状态, 更不会去 `keepOnlyGenerated`
     *    把新任务的产物删掉（用户报障"重新生成就失败"的根因）;
     *  · 取消是"用户要求停", 不当失败报错。
     */
    /** [V4.11.33] 一键发送入口: 队列清理由界面负责; 这里负责"生成->自动发送" */
    fun requestQuickImmersiveSend() {
        quickSendPending = true
        generateCuFile()
    }

    /**
     * 用户点“生成”时，如果导入视频的实测还在跑：先取消实测、等它释放
     * MediaMetadataRetriever，再启动生成。实测期间直接生成会与取帧器抢占媒体资源而失败。
     * 重复点击只算一次。
     */
    fun generateCuFile() {
        videoProbeSuppressed = true
        val probe = videoProbeJob
        if (probe != null && probe.isActive) {
            if (videoProbeStopJob != null) return
            videoProbeJob = null
            videoMeasuring = false
            videoGateBypassedByInterrupt = true
            videoUnmeasuredRun = true
            refreshSpeedNote()
            probe.cancel()
            videoProbeStopJob = viewModelScope.launch {
                try {
                    probe.join()
                } finally {
                    videoProbeStopJob = null
                }
                if (videoGateBypassedByInterrupt) {
                    showMessage(getApplication<Application>().getString(R.string.video_probe_interrupted))
                }
                generateCuFileNow()
            }
            return
        }
        videoProbeJob = null
        generateCuFileNow()
    }

    private fun generateCuFileNow() {
        val queueItems = _queue.value ?: run { _message.value = str(R.string.queue_empty); return }
        if (queueItems.isEmpty()) {
            _message.value = str(R.string.queue_empty)
            return
        }
        if (_isImportedMode.value == true) {
            _message.value = str(R.string.queue_imported_ready)
            return
        }

        val tier = _genTier.value ?: BLEConstants.GenTier.DEFAULT
        val app = getApplication<Application>()

        // ★ 不阻断的预警：所选档位比**在场设备**的实测用户区还大 ⇒ 生成出来也发不出去。
        //   刻意**不拦**：允许"为另一台设备预生成"（离线生成是既有功能），只把话说清楚。
        (app as? CUSO4Application)?.bleClient?.lastStorageReply?.userAreaBytes
            ?.takeIf { it > 0L }
            ?.let { deviceBytes ->
                if (tier.userBytes > deviceBytes) {
                    val devTier = BLEConstants.GenTier.entries
                        .filter { it.userBytes <= deviceBytes }
                        .maxByOrNull { it.userBytes }
                    showMessage(
                        app.getString(R.string.cu_over_capacity),
                        str(
                            R.string.dev_over_capacity_fmt,
                            tier.label, devTier?.label ?: str(R.string.dev_smaller_tier)
                        )
                    )
                }
            }
        // P4: 交给应用级控制器 ⇒ 生成**不再绑在界面上**（离开页面/重建 Activity 都能继续,
        // 期间有前台服务保住进程）。单飞、进度、取消、耗时统计都在控制器里。
        val label = if (queueItems.size == 1 && queueItems[0].type == "video") {
            app.getString(R.string.gen_notification_video)
        } else if (queueItems.size == 1 && queueItems[0].type == "gif") {
            app.getString(R.string.gen_notification_gif)
        } else if (queueItems.size == 1 && queueItems[0].type == TYPE_TEXT) {
            app.getString(R.string.gen_notification_text_cu)
        } else {
            app.getString(R.string.gen_notification_images)
        }
        // B2f：把**素材指纹**交给控制器 —— 实测成本按"素材+档位+编码"记录，
        // 不再让后一次生成覆盖前一份素材的耗时（诊断报告 R3）。
        val costKey = when (val single = queueItems.singleOrNull()) {
            null -> null
            else -> when (single.type) {
                "video" -> videoCostKey(single)
                "gif" -> "gif|${single.uri}"
                else -> null
            }
        }
        GenerationController.start(
            app, label, costKey, GenerationController.Owner.PHONE_QUEUE
        ) { onProgress ->
            // ★ 把**启动时捕获**的档位钉进结果：完成提示与"需重新生成"的台账都用它，
            //   不用"完成那一刻的当前档位"（生成期间用户可以切档，见 CuGenerationResult.tierCode）
            runGeneration(app, queueItems, tier, onProgress).copy(tierCode = tier.code)
        }
        return
    }

    /** 真正的生成体（由 [GenerationController] 在应用级作用域里跑） */
    private suspend fun runGeneration(
        context: Application,
        queueItems: List<QueueItem>,
        tier: GenTier,
        onProgress: (Int) -> Unit
    ): CuFileGenerator.CuGenerationResult {
        val gifItems = queueItems.filter { it.type == "gif" }
        val videoItems = queueItems.filter { it.type == "video" }
        val isGifOnly = gifItems.size == 1 && queueItems.size == 1
        val isVideoOnly = videoItems.size == 1 && queueItems.size == 1
        val onTempFile: (File) -> Unit = { f ->
            (context as? CUSO4Application)?.registerTempFile(f.absolutePath)
        }
        // V4.9.17: **槽位上限必须由这里传下去** —— 与预估行/预算文案是同一个数（[slotCapFor]）,
        // 否则会出现"预估说上限 1791、生成端按 2400 判"这种两个数各说各话。
        // B2f: 视频的上限含**实测每帧字节**（videoSlotCap），且按**启动时那一项**算。
        val bypassGate = videoGateBypassedByInterrupt && isVideoOnly
        val maxSlots = if (bypassGate) {
            VideoTimeline.effectiveSlotCap(tier, generationMsPerFrame(queueItems.singleOrNull(), tier)).slots
        } else {
            slotCapFor(tier, queueItems.singleOrNull()).slots
        }
        videoGateBypassedByInterrupt = false
        return try {
            when {
                isGifOnly ->
                    CuFileGenerator.generateFromGif(
                        context, gifItems[0].uri, context.cacheDir, tier, gifItems[0].speedPct,
                        onProgress, onTempFile, maxSlots = maxSlots
                    )

                isVideoOnly ->
                    CuFileGenerator.generateFromVideo(
                        context, videoItems[0].uri, context.cacheDir, tier, videoItems[0].speedPct,
                        trimStartMs = videoItems[0].trimStartMs,
                        trimEndMs = videoItems[0].trimEndMs,
                        onProgress = onProgress,
                        onTempFile = onTempFile,
                        maxSlots = maxSlots
                    )

                queueItems.all { it.type == "image" } -> {
                    val frames = queueItems.map {
                        CuFileGenerator.FrameInfo(it.uri, it.displayName, it.delayMs)
                    }
                    // 图片也走阶梯（kind=1 → 2 → 3）; **是否允许再落到 kind=4 由界面开关决定**
                    // —— 关时前三档装不下就如实报"超出容量", 不偷偷压缩（用户 2026-10-05 口径）。
                    // onTempFile: 图片批次也可能跑多趟（逐档实测）⇒ 产物与帧缓存都要防缓存清理。
                    CuFileGenerator.generateFromUris(
                        context, frames, context.cacheDir, tier,
                        allowCompress = _imageCompress.value ?: false,
                        onProgress = onProgress,
                        onTempFile = onTempFile
                    )
                }

                // 文字通路（V4.10.0）：渲染器把文字画成帧, 走既有压缩/原样回路。
                // 表示法由 `TextSpec.autoFormat()` 决定（V4.10.4 起恒为 kind=4）；帧数上限
                // **不取 capacitySlots**（那是"压缩后 4KB/帧"的记录条数假设，文字实测最粗档
                // 每帧仍要约 5.3KB）⇒ V4.10.6 起按**实测每帧地板**折算（`TextRender.planScroll`）。
                queueItems.size == 1 && queueItems[0].type == TYPE_TEXT -> {
                    val spec = queueItems[0].text
                    if (spec == null) {
                        CuFileGenerator.CuGenerationResult(
                            success = false, error = str(R.string.dev_gen_error_text_spec)
                        )
                    } else {
                        generateTextCuFile(spec, context.cacheDir, tier, onProgress)
                    }
                }

                else -> CuFileGenerator.CuGenerationResult(
                    success = false, error = str(R.string.dev_gen_error_mixed_media)
                )
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e                          // 取消原样上抛（控制器据此静默收尾）
        } catch (e: Exception) {
            CuFileGenerator.CuGenerationResult(success = false, error = e.message)
        }
    }

    /** 生成完成后的收尾（由界面观察 [GenerationController.result] 后调回来） */
    private fun applyGenerationResult(
        result: CuFileGenerator.CuGenerationResult,
        tier: GenTier
    ) {
        videoProbeSuppressed = false
        videoUnmeasuredRun = false
        val context = getApplication<Application>()
        // ★ V5.0.1：结果必须写回 `_generationResult` —— 导出/发送按钮只看它
        //   （`btnExportCu.isEnabled` / `sendCuFile`）。P4 把生成搬到 GenerationController 后
        //   这里漏了赋值：产物明明生成成功，按钮却一直是灰的、用户以为"生成失败"。
        _generationResult.value = result
        if (result.success) {
            result.file?.let { (context as CUSO4Application).registerTempFile(it.absolutePath) }
            (context as CUSO4Application).keepOnlyGenerated(result.file)
            markGenerated(result.tierCode)
            // V4.9.17: 这次生成给了**实测每帧耗时** ⇒ 上限（时长那条）与"预计约 x 分 y 秒"都要更新。
            // 预测表的缓存键含 maxSlots 与 msPerFrame ⇒ 这里调一次就会自动重建（不需要手动清缓存）。
            refreshSpeedNote()
            val res = context.resources
            // **按实际 codec 说话**（图片自 V4.11.17 起也走阶梯, 不再是写死的 kind=3 ——
            // 这里若还按"图片批次"写死, 报的就把 kind=1/2 说成了 4:2:0）
            val suffix = when (result.codec) {
                CuCodecProfile.CODEC_BLOCK_V3 -> res.getString(R.string.gen_suffix_block_v3)
                CuCodecProfile.CODEC_YCBCR420 -> res.getString(R.string.gen_suffix_420_raw)
                else -> res.getString(R.string.gen_suffix_plain_565)
            }
            // B2b：档位/记录数/时长/大小/编码后缀都只在开发者模式显示
            showMessage(res.getString(R.string.cu_generate_ok), formatGenMsg(tier, result, suffix))
        } else {
            showMessage(
                context.getString(R.string.cu_generate_failed),
                str(R.string.dev_gen_failed_fmt, result.error.orEmpty())
            )
        }
    }

    /** 界面上的"取消生成"按钮（P4）：与队列变化触发的取消走同一条路 */
    fun cancelGenerationFromUi() {
        cancelGeneration("用户点了取消")
        _message.value = getApplication<Application>().resources.getString(R.string.gen_cancelled)
    }

    /**
     * **请当前生成任务停手**（V4.9.13）：队列被换掉 / 清空 / 导入 `.cu` 时调用。
     *
     * 取消是协作式的：生成器在**每个编帧/抽帧的边界**检查协程状态（见 `CuFileGenerator.RunGuard`），
     * 抛出取消信号后由各层 `finally` 收尾（关写入器、删半成品、删帧缓存），
     * 因此**不会**留下"半截文件 + 几十 MB 帧缓存"等着下次生成踩坑。
     *
     * 同步地把标志与进度清掉, 这样界面立刻可再点生成; 任务号自增 ⇒ 旧任务的收尾会被丢弃。
     */
    private fun cancelGeneration(reason: String) {
        // P2 R1：只取消手机队列自己的任务；眼镜单张生成不归队列管，不能被换素材/清空杀掉
        val cancelled = GenerationController.cancelIfOwner(
            GenerationController.Owner.PHONE_QUEUE, reason
        )
        if (!cancelled) return
        _isGenerating.value = false
        _generationPercent.value = 0
        Log.i(TAG, "已取消在跑的生成任务: $reason")
    }

    private fun formatGenMsg(
        tier: GenTier,
        r: CuFileGenerator.CuGenerationResult,
        /** 帧格式后缀 (图片恒为 4:2:0; GIF 恒为 565/增量) */
        formatSuffix: String = ""
    ): String {
        // 丢帧必须写进结果里: "已到 20FPS 显示上限" 是用户可感知的行为变化, 不能只在日志里
        val dropNote = if (r.dropsFrames) {
            getApplication<Application>().getString(
                R.string.gen_drop_note, r.shownFrames, r.droppedFrames, r.ceilingDelayMs
            )
        } else {
            ""
        }
        return str(
            R.string.dev_gen_ok_fmt,
            tier.label,
            r.sourceFrames,
            r.recordCount,
            r.durationMs / 1000.0,
            r.fileSize / (1024.0 * 1024.0),
            r.mergedCount,
            r.shownFrames
        ) + dropNote + formatSuffix
    }

    // ══════════════════════════════════════════════════════════════════════
    // 发送
    // ══════════════════════════════════════════════════════════════════════

    /**
     * 发送前校验（结构 + 容量）通过后，启动"擦除 → 传输"流程。
     *
     * ⚠ V4.10.4 起**没有**"压缩帧守卫"了：用户口径是"先把 APP 完整实现、不考虑固件"，
     * `kind=4` 的文件照发；固件 `CUSO4 V4.7.0` 还没有 V3 解码器，收到会按未知 kind 停播
     *（补解码器是下一批固件改动）。这里**只**做结构校验与容量校验。
     */
    fun sendCuFile() {
        val result = _generationResult.value
        if (result == null || !result.success || result.file == null) {
            _message.value = str(R.string.send_need_file)
            return
        }
        val ftm = fileTransferManager ?: run {
            showMessage(getApplication<Application>().getString(R.string.send_not_ready))
            return
        }
        // [V4.11.31] 守卫: 设备忙碌(正在擦除/传输)时不再竞争发送
        val st = ftm.transferState.value
        if (st != null && st != com.asurtr.cuso4__v1.ble.FileTransferManager.TransferState.IDLE &&
            st != com.asurtr.cuso4__v1.ble.FileTransferManager.TransferState.COMPLETED &&
            st != com.asurtr.cuso4__v1.ble.FileTransferManager.TransferState.ERROR
        ) {
            showMessage(str(R.string.send_device_busy))
            return
        }

        val file = result.file
        if (!file.exists()) {
            _message.value = str(R.string.send_file_missing)
            return
        }

        // ① 结构自洽校验: 记录步进 / 掩码 / 时长 / 条数 与文件大小必须完全对上
        val v = CuFileValidator.validate(file)
        if (!v.valid) {
            showMessage(
                getApplication<Application>().getString(R.string.cu_import_damaged),
                str(R.string.dev_cu_validate_failed_fmt, v.reason.orEmpty())
            )
            return
        }

        // [V4.11.32] 非沉浸操作必须先取消沉浸: 仅"队列只有单个文字素材"才算沉浸发送
        val immersiveOp = immersiveMode && (_queue.value?.singleOrNull()?.type == TYPE_TEXT)
        if (immersiveMode && !immersiveOp) {
            ImmersiveMode.reset()
        }
        if (immersiveOp) {
            if (v.recordCount != 1) {
                showMessage(getApplication<Application>().getString(R.string.immersive_record_only_fmt, v.recordCount))
                return
            }
            if (file.length() > BLEConstants.IMM_SLOT_BYTES) {
                showMessage(str(R.string.immersive_too_large))
                return
            }
        }

        // ② V4.10.4: 压缩档守卫**已删除** —— 用户口径是"先把 APP 完整实现、不考虑固件",
        //    文字默认走 kind=4（`TextSpec.FIRMWARE_DECODES_V3_KIND4 = true`），再拦就等于自相矛盾。
        //    结构性判据仍由 ① 的把关（校验器认 kind=4 的画像与记录布局）。
        //    ⚠ 固件 V4.7.0 尚无 V3 解码器 ⇒ 这类文件发过去设备会按"未知 kind"停播；
        //    补解码器是下一批固件改动（见 README 版本矩阵与 DEBUG-TODO）。

        // ③ 容量判据: 只认固件 CMD=0x2E 上报的 user_area_bytes, 未上报则拒绝发送
        val bleClient = (getApplication<CUSO4Application>()).bleClient
        val deviceBytes = bleClient.lastStorageReply?.userAreaBytes
        if (deviceBytes == null || deviceBytes <= 0L) {
            _message.value = str(R.string.send_no_capacity)
            return
        }
        if (file.length() > deviceBytes) {
            val tier = _genTier.value ?: BLEConstants.GenTier.DEFAULT
            // 设备实测容量对应哪一档（用户区不超过设备用户区的最大那档）——
            // 不写死"8M"：将来加档位/换硬件时这句话必须自己跟着变
            val deviceTier = BLEConstants.GenTier.entries
                .filter { it.userBytes <= deviceBytes }
                .maxByOrNull { it.userBytes }
            val hint = if (deviceTier != null && deviceTier != tier) {
                str(
                    R.string.dev_over_capacity_hint_fmt,
                    tier.label, deviceTier.label, deviceTier.label
                )
            } else {
                str(R.string.dev_over_capacity_hint)
            }
            showMessage(
                getApplication<Application>().getString(R.string.cu_over_capacity),
                str(
                    R.string.dev_file_too_big_fmt,
                    file.length() / (1024.0 * 1024.0), deviceBytes / (1024.0 * 1024.0), hint
                )
            )
            return
        }

        _eraseCompleted.value = false
        _transferState.value = FileTransferManager.TransferState.IDLE
        ftm.immersiveMode = immersiveOp
        if (immersiveOp) ImmersiveMode.framesSent++ else ImmersiveMode.framesSent = 0
        ftm.prepareErase(file.length())
        ftm.startEraseSequence()
    }

    // ══════════════════════════════════════════════════════════════════════
    // 导入 / 导出 (只接受当前格式 magic 0x43555F03)
    // ══════════════════════════════════════════════════════════════════════

    /** 导入 .cu: 校验 magic → 落盘到缓存 → 结构自洽校验; 任一不过直接删除并提示 */
    fun importCuFile(uri: Uri) {
        cancelGeneration("导入 .cu")
        viewModelScope.launch {
            val context = getApplication<Application>()
            try {
                val inputBytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                    ?: run {
                        showMessage(context.getString(R.string.cu_read_failed))
                        return@launch
                    }

                if (inputBytes.size < BLEConstants.CU_HEADER_SIZE) {
                    showMessage(
                        context.getString(R.string.cu_import_bad_format),
                        str(R.string.dev_cu_bad_format_short_fmt, BLEConstants.CU_HEADER_SIZE)
                    )
                    return@launch
                }

                val magic = ((inputBytes[0].toInt() and 0xFF) shl 24) or
                        ((inputBytes[1].toInt() and 0xFF) shl 16) or
                        ((inputBytes[2].toInt() and 0xFF) shl 8) or
                        (inputBytes[3].toInt() and 0xFF)
                if (magic != BLEConstants.CU_MAGIC) {
                    showMessage(
                        context.getString(R.string.cu_import_bad_format),
                        str(R.string.dev_cu_bad_format_magic_fmt, magic, BLEConstants.CU_MAGIC)
                    )
                    return@launch
                }

                importedCuFile?.delete()
                val file = File(context.cacheDir, "imported_${System.currentTimeMillis()}.cu")
                file.writeBytes(inputBytes)

                val v = CuFileValidator.validate(file)
                if (!v.valid) {
                    file.delete()
                    showMessage(
                        context.getString(R.string.cu_import_damaged),
                        str(R.string.dev_cu_import_detail_failed_fmt, v.reason.orEmpty())
                    )
                    return@launch
                }

                (context as CUSO4Application).registerTempFile(file.absolutePath)
                importedCuFile = file
                _generationResult.value = CuFileGenerator.CuGenerationResult(
                    success = true,
                    file = file,
                    recordCount = v.recordCount,
                    fileSize = file.length(),
                    durationMs = v.totalDurationMs,
                    // 导入的文件不是我们生成的: 没有"源/显示"之分, 两者都按记录数填, 免得读者看到 0
                    sourceFrames = v.recordCount,
                    shownFrames = v.recordCount
                )
                _queue.value = listOf(
                    QueueItem(Uri.EMPTY, str(R.string.queue_name_imported), "imported", 0L)
                )
                _isImportedMode.value = true
                _needRegenerate.value = false
                showMessage(
                    context.getString(R.string.cu_import_ok),
                    str(
                        R.string.dev_cu_import_ok_fmt,
                        v.recordCount, v.fullRecords, v.deltaRecords,
                        v.totalDurationMs / 1000.0, file.length() / (1024.0 * 1024.0)
                    )
                )
            } catch (e: Exception) {
                showMessage(
                    context.getString(R.string.cu_import_failed),
                    str(R.string.dev_cu_import_failed_fmt, e.message.orEmpty())
                )
            }
        }
    }

    /** 导出当前 .cu 到 SAF 选定的目标 */
    fun exportCuFile(targetUri: Uri) {
        viewModelScope.launch {
            val context = getApplication<Application>()
            val result = _generationResult.value
            if (result?.file == null || !result.file.exists()) {
                _message.value = str(R.string.export_no_file)
                return@launch
            }
            try {
                val outputStream = context.contentResolver.openOutputStream(targetUri)
                    ?: run {
                        showMessage(
                            context.getString(R.string.cu_export_failed),
                            str(R.string.dev_cu_export_write_failed)
                        )
                        return@launch
                    }
                outputStream.use { os ->
                    result.file.inputStream().use { src -> src.copyTo(os) }
                }
                (context as CUSO4Application).markExported(result.file.absolutePath)
                _message.value = str(R.string.export_ok)
            } catch (e: Exception) {
                showMessage(
                    context.getString(R.string.cu_export_failed),
                    str(R.string.dev_cu_export_failed_fmt, e.message.orEmpty())
                )
            }
        }
    }

    // ══════════════════════════════════════════════════════════════════════
    // 传输控制
    // ══════════════════════════════════════════════════════════════════════

    fun cancelTransfer() {
        fileTransferManager?.cancelTransfer()
    }

    /**
     * 接上 Application 里唯一的 [FileTransferManager]。
     *
     * 必须传 `Application` 自己持有的那个实例, 并且用 observeForever 后由 [onCleared] 注销;
     * 切勿在这里给 FileTransferManager 挂回调字段 —— 那样会被 Fragment 重建重复覆盖。
     */
    fun initFileTransferManager(ftm: FileTransferManager) {
        removeTransferObservers()
        fileTransferManager = ftm

        val stateObserver = Observer<FileTransferManager.TransferState> { state ->
            _transferState.value = state
        }
        transferStateObserver = stateObserver
        ftm.transferState.observeForever(stateObserver)

        val progressObserver = Observer<Float> { progress -> _transferProgress.value = progress }
        transferProgressObserver = progressObserver
        ftm.transferProgress.observeForever(progressObserver)

        val eraseObserver = Observer<Boolean> { done ->
            _eraseCompleted.value = done
            if (!done) return@Observer
            // P5c：语音分发走 DeviceGateway.playCu 自己的擦除→传输序列。同一帧里本页若也
            // 收到 eraseCompleted，会再启动一次发送（同一次擦除两份文件）⇒ 让路给语音分发。
            val app = getApplication<Application>() as? CUSO4Application
            if (app?.voiceDispatchActive == true) return@Observer
            _message.value = str(R.string.transfer_ready)
            ftm.immersiveMode = immersiveMode && (_queue.value?.singleOrNull()?.type == TYPE_TEXT)
            _generationResult.value?.file?.let { ftm.startNormalTransfer(it.absolutePath) }
        }
        eraseCompletedObserver = eraseObserver
        ftm.eraseCompleted.observeForever(eraseObserver)

        val failObserver = Observer<String?> { reason ->
            if (reason != null) {
                // B2b：传输失败原因可能含 BLE/协议细节 ⇒ 普通模式固定结论，原文进开发者模式
                showMessage(
                    getApplication<Application>().getString(R.string.transfer_failed),
                    reason
                )
            }
        }
        transferFailureObserver = failObserver
        ftm.failureReason.observeForever(failObserver)
    }

    private fun clearGenerationResult() {
        _generationResult.value = null
        generatedTierCode = null
        generatedSpeedPct = null
    }

    /**
     * 申请可长期持有的读权限 (仅对支持持久化的来源有效)。
     * 队列会跨重启恢复, 临时授权丢失后 GIF 的缩略图与 .cu 生成都会失败。
     */
    private fun persistReadPermission(uri: Uri) {
        try {
            getApplication<Application>().contentResolver.takePersistableUriPermission(
                uri, Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
        } catch (e: Exception) {
            Log.w(TAG, "来源不支持长期授权: ${e.javaClass.simpleName}")
        }
    }

    /** 优先取媒体库里的显示名, 取不到再退回 Uri 末段 */
    private fun getDisplayName(uri: Uri): String {
        val context = getApplication<Application>()
        return try {
            val cursor = context.contentResolver.query(
                uri, arrayOf(MediaStore.Images.Media.DISPLAY_NAME), null, null, null
            )
            cursor?.use {
                if (!it.moveToFirst()) {
                    uri.lastPathSegment ?: "unknown"
                } else {
                    val index = it.getColumnIndex(MediaStore.Images.Media.DISPLAY_NAME)
                    if (index >= 0) it.getString(index) else "unknown"
                }
            } ?: uri.lastPathSegment ?: "unknown"
        } catch (e: Exception) {
            uri.lastPathSegment ?: "unknown"
        }
    }

    /** 队列落盘 (导入模式不落盘: 导入的 .cu 是临时内容) */
    private fun saveQueue() {
        if (_isImportedMode.value == true) return
        // ⚠ 文字项**不持久化**（V4.10.0 的明文约定）：`UriWrapper` 存的是 uri/时长/倍速这一组字段，
        // 装不下 `TextSpec`；若照存，重启后会恢复出一个 `type="text"` 但 `text == null` 的空壳项
        // （生成时报"文字项缺少规格"），比"不恢复"更让人困惑。文字是编辑态内容，重启即弃。
        val wrappers = _queue.value
            ?.filter { it.type != TYPE_TEXT }
            ?.map {
                PreferenceHelper.UriWrapper(
                    it.uri, it.displayName, it.type, it.delayMs.toInt(), it.speedPct,
                    it.trimStartMs, it.trimEndMs
                )
            } ?: return
        prefs.saveImageQueue(wrappers)
    }

    /** 启动时恢复队列; 定时素材项同时恢复倍速与"时间轴来源"（GIF 的逐帧时长 / MP4 的元信息） */
    private fun loadQueue() {
        val wrappers = prefs.loadImageQueue()
        if (wrappers.isEmpty()) return

        val items = wrappers.map {
            QueueItem(
                it.uri, it.displayName, it.type, it.delayMs.toLong(), it.speedPct,
                it.trimStartMs, it.trimEndMs
            )
        }
        _queue.value = items
        items.firstOrNull { it.type == "gif" }?.let { gif ->
            _speedPct.value = gif.speedPct
            viewModelScope.launch {
                gifTiming = CuFileGenerator.readGifTiming(getApplication(), gif.uri)
                refreshSpeedNote()
            }
        }
        items.firstOrNull { it.type == "video" }?.let { video ->
            _speedPct.value = video.speedPct
            _speedNote.value = getApplication<Application>().resources
                .getString(R.string.video_estimate_reading)
            viewModelScope.launch {
                // 读元信息失败（文件被删/权限没了/编解码器不认）不许把协程炸掉
                // ——`viewModelScope` 里的未捕获异常会直接结束进程，那就是"一开就闪退"（V4.10.8 加固）
                val info = runCatching {
                    withContext(Dispatchers.IO) { VideoSource.readInfo(getApplication(), video.uri) }
                }.onFailure { Log.e(TAG, "恢复队列时读视频信息失败: ${video.displayName}", it) }.getOrNull()
                videoInfo = info
                if (info != null) {
                    // B2f：恢复出来的视频也要先实测（队列项里的 probe 不持久化）
                    startVideoProbe(info, video.uri)
                } else {
                    videoMeasuring = false
                }
                refreshSpeedNote()          // 读不到就走"无法读取视频信息"那一支
            }
        }
        // 启动路径上的显示刷新同样不许把进程带走（队列是持久化的 ⇒ 一旦抛异常就是"再也进不去"）
        runCatching { refreshBudgetText() }
            .onFailure { Log.e(TAG, "启动时刷新档位预算文案失败", it) }
    }

    private fun removeTransferObservers() {
        fileTransferManager?.let { ftm ->
            transferStateObserver?.let { ftm.transferState.removeObserver(it) }
            transferProgressObserver?.let { ftm.transferProgress.removeObserver(it) }
            eraseCompletedObserver?.let { ftm.eraseCompleted.removeObserver(it) }
            transferFailureObserver?.let { ftm.failureReason.removeObserver(it) }
        }
        transferStateObserver = null
        transferProgressObserver = null
        eraseCompletedObserver = null
        transferFailureObserver = null
    }

    override fun onCleared() {
        super.onCleared()
        removeTransferObservers()
        removeGenerationObservers()
    }

    /**
     * 注销生成观察者（V4.9.19）。
     *
     * 它们订的是**应用级单例**的 LiveData ⇒ 不注销就是永久订阅 + 永久持有本 ViewModel
     * （切标签页会不断重建 ViewModel, 内存只涨不降, 最后闪退）。
     */
    private fun removeGenerationObservers() {
        genStateObserver?.let { GenerationController.state.removeObserver(it) }
        genResultObserver?.let { GenerationController.result.removeObserver(it) }
        genStateObserver = null
        genResultObserver = null
        generationObserved = false
    }

    private companion object {
    /** 队列项类型：文字（V4.10.0）。图片/GIF/视频沿用既有的字符串字面量 */
    const val TYPE_TEXT = "text"
        /** 日志标签: 图片处理失败原因只在 logcat 里看得到 */
        const val TAG = "ImageQueueViewModel"

        /** 图片停留时长上限 (1 小时), 与 UI 输入框钳位一致 */
        const val MAX_IMAGE_DELAY_MS = 3_600_000L

        /** 眼镜照片默认**播放停留**（P3c：与拍照间隔无关；单张走 1 h 持久停留）。 */
        const val DEFAULT_GLASSES_PHOTO_DELAY_MS = 1_000L

        /**
         * 视频帧缓存条数。队列里最多一个视频项（120 缩略图 + 240 预览帧），给 4 条是留
         * "刚换过素材"的余量；每条 120px 缩略图约 57KB（240px 约 230KB）⇒ 最多约 1MB。
         */
        const val VIDEO_FRAME_CACHE = 4
    }
}
