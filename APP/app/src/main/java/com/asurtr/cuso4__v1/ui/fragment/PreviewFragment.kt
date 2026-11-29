package com.asurtr.cuso4__v1.ui.fragment

import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.format.Formatter
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.asurtr.cuso4__v1.CUSO4Application
import com.asurtr.cuso4__v1.R
import com.asurtr.cuso4__v1.ble.BLEConstants
import com.asurtr.cuso4__v1.databinding.FragmentPreviewBinding
import com.asurtr.cuso4__v1.ui.adapter.FrameListAdapter
import com.asurtr.cuso4__v1.util.CachePolicy
import com.asurtr.cuso4__v1.util.CuDecoder
import com.asurtr.cuso4__v1.util.DeveloperMode
import com.asurtr.cuso4__v1.util.CuCodecProfile
import com.asurtr.cuso4__v1.util.CuFileGenerator
import com.asurtr.cuso4__v1.util.CuFileValidator
import com.asurtr.cuso4__v1.util.FramePacer
import com.google.android.material.slider.Slider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicReference

/**
 * "预览"页: 直接解码 `.cu` 文件并播放 —— **看到的就是将要发给设备的内容**。
 *
 * 为什么要自己解码一遍: `.cu` 里的帧是 RGB565 + 行增量 (DELTA), 生成时的裁切、
 * 逐帧时长、播放倍速都已经烘进文件; 解码器 [CuDecoder] 与发送前校验 [CuFileValidator]
 * 共用同一套判据与报错措辞, 所以这一页既能"所见即所得", 也能在发送前暴露损坏文件。
 *
 * 播放时钟: 按"上一帧截止时间 + 该帧时长 ÷ 预览速度"推进, 落后时自然丢帧
 * (而不是越播越慢); 页面不可见 (onPause) 立即暂停, 不留任何后台定时器。
 */
class PreviewFragment : Fragment() {

    private var _binding: FragmentPreviewBinding? = null
    private val binding get() = _binding!!

    private lateinit var frameAdapter: FrameListAdapter
    private val handler = Handler(Looper.getMainLooper())

    private var decoder: CuDecoder? = null
    private var loadedFile: File? = null
    private var loadedName: String = ""

    /**
     * 上一次成功载入时算好的信息（B2b）。
     *
     * 开发者模式在**别的页面**被打开后切回本页时，用它原地重建「文件信息」卡，
     * 而不是重新解析一遍文件（`maxRowOps` 已经是缓存值，不会在主线程扫位流）。
     */
    private var lastPrepared: PrepareResult.Ok? = null

    /**
     * 正在解析的加载任务（V4.9.19）。
     *
     * 解析放在 `viewLifecycleOwner.lifecycleScope` + `Dispatchers.IO`：
     *  · 页面销毁 ⇒ 作用域自动取消（不会有一个后台任务回来操作已经没了的 View）;
     *  · 换文件 / 离开页面 ⇒ [loadJob] 主动取消（大文件的解析不排队堆积）。
     */
    private var loadJob: Job? = null

    /** 正在解析的文件: `onResume` 据此判断"同一个文件已经在加载了", 不再重复发起一遍 */
    private var loadingFile: File? = null

    private val frame565 = ByteArray(BLEConstants.CU_FRAME_BYTES)

    private var currentIndex = 0
    private var playing = false
    private var loop = true
    private var speed = 1f

    /**
     * 当前预览速度下的"显示计划"。
     *
     * 用的是**与生成时完全相同的** [FramePacer] 策略与显示上限（**全天候 50ms/20FPS**,
     * 与记录的帧格式无关）, 超过上限就丢帧而不是把动画拉慢。
     * 因此在预览里把倍速调到 2X 时, 看到的就是
     * "设备如果按 2X 生成会播成什么样"（含丢帧）。见 [rebuildPlan]。
     */
    private var plan: FramePacer.Plan? = null
    /** 计划里每个槽位的时长（与 [plan] 的 slots 同步；ticker 每 16ms 用，不重复 map 分配） */
    private var slotDelaysMs = LongArray(0)
    /** 当前处于 plan 的第几个槽位 */
    private var slotPos = 0

    /** 当前帧的显示截止时刻 (uptimeMillis), 以此为基准推进避免累计漂移 */
    private var frameDeadline = 0L
    private var seeking = false
    private var resumeAfterSeek = false

    /** 选择 .cu 文件; 里氏任何类型都能选, 由 magic 判定是不是 .cu */
    private val openCuLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let { copyAndLoad(it) }
    }

    /**
     * 播放时钟：**每个 tick 最多渲染一帧**。
     *
     * 旧实现是 `while (now >= frameDeadline) stepForward()`（每步都解码+渲染，上限 240 步）。
     * 预览 2X 时槽位被显示上限压到 50ms；若单帧实际成本超预算（kind=4 掉帧跳变时旧解码器还会
     * 从最近 I 帧重解最多 60 帧），主线程会在**同一条 tick 消息**里连续补渲染几百帧
     * ⇒ 卡死数秒 / ANR（2026-11-11 用户报障：预览 2.0X 巨卡甚至崩溃）。
     *
     * 现在的口径与「丢帧不拉慢」一致：时间轴照走，**欠的槽位只推进、不补渲染**，
     * 每个 tick 最多画"当前时刻应显示的那一帧"；严重落后时由 [FramePacer.nextSlot] 重锚。
     */
    private val ticker = object : Runnable {
        override fun run() {
            if (!playing) return
            val p = plan
            if (p == null || p.slots.isEmpty() || slotDelaysMs.isEmpty()) {
                pause()
                return
            }
            val step = FramePacer.nextSlot(
                slotPos = slotPos,
                deadlineMs = frameDeadline,
                slotDelaysMs = slotDelaysMs,
                nowMs = SystemClock.uptimeMillis(),
                loop = loop,
                maxSkip = FramePacer.MAX_SKIP_SLOTS,
            )
            if (step.stopped) {
                pause()
                return
            }
            if (step.moved) {
                slotPos = step.slotPos
                frameDeadline = step.deadlineMs
                showFrame(p.slots[slotPos].srcIndex)     // 只渲染这一帧
            }
            if (playing) handler.postDelayed(this, TICK_MS)
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentPreviewBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        frameAdapter = FrameListAdapter { index ->
            pause()
            showFrame(index)
        }
        binding.recyclerFrames.layoutManager = LinearLayoutManager(requireContext())
        binding.recyclerFrames.adapter = frameAdapter

        binding.btnLoadLatest.setOnClickListener { loadLatestGenerated(showToast = true) }
        binding.btnOpenFile.setOnClickListener { openCuLauncher.launch(arrayOf("*/*")) }
        binding.btnPlayPause.setOnClickListener { if (playing) pause() else play() }
        binding.btnRestart.setOnClickListener { restart() }
        binding.btnPrevFrame.setOnClickListener {
            pause()
            stepFrame(-1)
        }
        binding.btnNextFrame.setOnClickListener {
            pause()
            stepFrame(1)
        }
        binding.switchLoop.setOnCheckedChangeListener { _, checked -> loop = checked }
        binding.chipGroupSpeed.setOnCheckedStateChangeListener { _, checkedIds ->
            speed = speedOfChip(checkedIds.firstOrNull())
            // 换速度 ⇒ 重新算"显示哪些帧": 可能刚好跨过 20FPS 上限, 开始/停止丢帧
            rebuildPlan()
            if (playing) frameDeadline = SystemClock.uptimeMillis() + currentSlotDelay()
        }
        binding.chipGroupRotation.setOnCheckedStateChangeListener { _, checkedIds ->
            // `else -> 0` 就是 `chipRot0`（0°）那一档 —— XML 里它带 `android:checked="true"`。
            // 与 speedOfChip 同一条约定: 新增/调整旋转档必须同时改这里与 XML（V4.9.21 审计写明）。
            binding.playerView.rotationQuarter = when (checkedIds.firstOrNull()) {
                R.id.chipRot0 -> 0
                R.id.chipRot90 -> 1
                R.id.chipRot180 -> 2
                R.id.chipRot270 -> 3
                else -> 0
            }
        }
        binding.sliderBrightness.addOnChangeListener { _, value, _ ->
            binding.playerView.brightness = value / 100f
            binding.tvBrightnessValue.text = String.format(Locale.US, "%d%%", value.toInt())
        }
        binding.seekBar.addOnChangeListener { _, value, fromUser ->
            if (fromUser) seekTo(value.toLong())
        }
        binding.seekBar.addOnSliderTouchListener(object : Slider.OnSliderTouchListener {
            override fun onStartTrackingTouch(slider: Slider) {
                seeking = true
                resumeAfterSeek = playing
                pause()
            }

            override fun onStopTrackingTouch(slider: Slider) {
                seeking = false
                seekTo(slider.value.toLong())
                if (resumeAfterSeek) play()
            }
        })

        // 初值以控件为准 (旋转屏幕后由 View 状态恢复, 见 onViewStateRestored)
        binding.playerView.brightness = binding.sliderBrightness.value / 100f
        binding.tvBrightnessValue.text =
            String.format(Locale.US, "%d%%", binding.sliderBrightness.value.toInt())
        setTransportEnabled(false)
        updatePlayButton()
        DeveloperMode.enabled.observe(viewLifecycleOwner) { applyDeveloperVisibility() }
        applyDeveloperVisibility()

        if (savedInstanceState == null) {
            loadLatestGenerated(showToast = false)
        } else {
            restoreFromState(savedInstanceState)
        }
    }

    override fun onViewStateRestored(savedInstanceState: Bundle?) {
        super.onViewStateRestored(savedInstanceState)
        // 控件状态 (速度/循环/旋转/亮度) 由系统恢复后, 把值同步回播放逻辑
        loop = binding.switchLoop.isChecked
        speed = speedOfChip(binding.chipGroupSpeed.checkedChipId)
        rebuildPlan()
        binding.playerView.rotationQuarter = when (binding.chipGroupRotation.checkedChipId) {
            R.id.chipRot90 -> 1
            R.id.chipRot180 -> 2
            R.id.chipRot270 -> 3
            else -> 0
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_PATH, loadedFile?.absolutePath)
        outState.putString(STATE_NAME, loadedName)
        outState.putInt(STATE_INDEX, currentIndex)
    }

    override fun onResume() {
        super.onResume()
        val current = loadedFile
        val followingGenerated = current == null ||
                (current.parentFile == requireContext().cacheDir &&
                        current.name.startsWith(CachePolicy.GENERATED_PREFIX))

        // 图片页刚生成的新文件: 自动跟过去, 省一次点击; 用户手动打开的 .cu 不抢
        val newest = if (followingGenerated) newestGenerated() else null
        if (newest != null && newest.absolutePath != current?.absolutePath &&
            newest.absolutePath != loadingFile?.absolutePath
        ) {
            load(newest, newest.name)
            return
        }
        // 页面不可见时释放过解码器 (大文件会整份驻留内存): 回到本页按原文件、原帧重建。
        // ⚠ 已经在解析同一个文件时**不要**再发起一次（V4.9.19: onViewCreated 刚发起、onResume
        //   紧接着又来一次 ⇒ 同一份大文件解析两遍, 这正是"切到预览页卡住"的一半原因）
        if (decoder == null && current != null && loadingFile?.absolutePath != current.absolutePath) {
            if (current.exists()) {
                load(current, loadedName, currentIndex)
            } else {
                // 文件被"清理缓存"删掉了: 干净地回到未载入状态, 不留过期信息
                resetToEmpty()
            }
        }
    }

    override fun onPause() {
        super.onPause()
        pause()
        // 预览不是后台任务: 页面一走就把解析停掉、解码器放掉（重新打开只是再解析一次记录表）
        loadJob?.cancel()
        loadingFile = null
        decoder?.close()
        decoder = null
    }

    /** 回到"未载入"状态 (载入的文件被清理掉时) */
    private fun resetToEmpty() {
        pause()
        decoder?.close()
        decoder = null
        loadedFile = null
        loadedName = ""
        currentIndex = 0
        binding.tvSourceName.text = getString(R.string.preview_no_source)
        binding.tvSourceMeta.text = ""
        binding.tvEmptyHint.visibility = View.VISIBLE
        binding.playerView.showBlank()
        binding.tvFrameIndex.text = ""
        binding.tvTime.text = ""
        lastPrepared = null
        clearInfoTexts()
        binding.tvSourceMeta.text = ""
        binding.tvSourceMeta.isVisible = false
        binding.tvFileSummary.text = ""
        binding.tvFileSummary.isVisible = false
        binding.seekBar.valueFrom = 0f
        binding.seekBar.valueTo = 1f
        binding.seekBar.value = 0f
        frameAdapter.submit(emptyList())
        setTransportEnabled(false)
    }

    override fun onDestroyView() {
        super.onDestroyView()
        handler.removeCallbacks(ticker)
        playing = false
        loadJob?.cancel()             // 解析任务绑的是 viewLifecycleOwner, 这里再显式取消一次更稳
        loadJob = null
        loadingFile = null
        decoder?.close()
        decoder = null
        _binding = null
    }

    // ══════════════════════════════════════════════════════════════════════
    // 载入
    // ══════════════════════════════════════════════════════════════════════

    /** 最新生成的 .cu —— 与缓存保护用的是同一处判定 (Application 里那份) */
    private fun newestGenerated(): File? =
        (requireContext().applicationContext as CUSO4Application).newestGenerated()

    /**
     * [D27] 文件头 magic 是否合法（只读前 4B，不做完整解析）。
     *
     * 「取消生成」/写盘中断留下的半截 `.cu` 按修改时间会排在"最新"，旧实现直接把它交给
     * 解码器 ⇒ 用户看到「文件打不开 / magic 0x00000000」。这里先做 4B 判定，残片直接删掉。
     */
    private fun hasValidCuMagic(file: File): Boolean = runCatching {
        if (!file.isFile || file.length() < 16L) return@runCatching false
        file.inputStream().use { input ->
            val head = ByteArray(4)
            if (input.read(head) != 4) return@runCatching false
            val magic = ((head[0].toInt() and 0xFF) shl 24) or
                ((head[1].toInt() and 0xFF) shl 16) or
                ((head[2].toInt() and 0xFF) shl 8) or
                (head[3].toInt() and 0xFF)
            magic == BLEConstants.CU_MAGIC
        }
    }.getOrDefault(false)

    private fun loadLatestGenerated(showToast: Boolean) {
        val candidates = (requireContext().applicationContext as CUSO4Application)
            .generatedCandidatesNewestFirst()
        if (candidates.isEmpty()) {
            if (showToast) toast(getString(R.string.preview_no_generated))
            return
        }
        // [D27] 跳过"还在写"或已损坏的半截文件（取消/写入中的 .cu 头 4B magic 还是 0）。
        // 注意：**只跳过、不删除** —— 生成线程可能仍在这份文件上写，删掉会丢数据；
        // 写完后它会变成合法文件，下次「载入最新生成」自然能选中。
        viewLifecycleOwner.lifecycleScope.launch {
            val valid = withContext(Dispatchers.IO) {
                candidates.firstOrNull { hasValidCuMagic(it) }
            }
            if (valid == null) {
                if (showToast) toast(getString(R.string.preview_no_generated))
                return@launch
            }
            load(valid, valid.name)
        }
    }

    /**
     * SAF 给的 `content://` 不能直接给 RandomAccessFile: 复制成固定名缓存文件再解。
     *
     * ⚠ 复制也在 IO 线程（V4.9.19）: 用户打开的可能是 31MB 的 .cu, 主线程上复制一遍
     * 同样会把界面卡住（与解析同一个病根）。复制完成后回到主线程再走 [load]。
     */
    private fun copyAndLoad(uri: Uri) {
        val target = File(requireContext().cacheDir, CachePolicy.PREVIEW_OPENED)
        val appContext = requireContext().applicationContext
        viewLifecycleOwner.lifecycleScope.launch {
            val failure = withContext(Dispatchers.IO) {
                try {
                    val input = appContext.contentResolver.openInputStream(uri)
                        ?: return@withContext appContext.getString(R.string.dev_preview_open_failed)
                    input.use { source -> target.outputStream().use { sink -> source.copyTo(sink) } }
                    null
                } catch (e: Exception) {
                    e.message ?: e.javaClass.simpleName
                }
            }
            if (failure != null) {
                toast(loadFailureText(failure))
                return@launch
            }
            val name = uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() } ?: target.name
            load(target, name)
        }
    }

    private fun restoreFromState(state: Bundle) {
        val path = state.getString(STATE_PATH)
        val file = path?.let { File(it) }
        if (file != null && file.exists()) {
            load(file, state.getString(STATE_NAME) ?: file.name, state.getInt(STATE_INDEX, 0))
        } else {
            loadLatestGenerated(showToast = false)
        }
    }

    private fun load(file: File, displayName: String, startIndex: Int = 0) {
        pause()
        // 上一次解析可能还没做完（用户来回切页）: 取消它 —— 大文件的解析不能排队堆积
        loadJob?.cancel()
        decoder?.close()
        decoder = null
        loadedFile = file
        loadedName = displayName
        loadingFile = file
        showLoadingState(displayName)

        // **重活全在 IO 线程**（V4.9.19）: 解析记录表、最坏块行扫描、发送前校验都是**整文件**级别的
        // （31MB / 7900 条记录的文件上合计是秒级），以前全在主线程 ⇒ 切到预览页就卡住（大文件上 ANR）。
        //
        // `opened` 是"已经打开的解码器"的登记处: 解析完成但**没被接手**（页面切走了 / 抛异常）时,
        // 由 finally 统一关掉 —— 否则会漏一个打开的 RandomAccessFile。
        val opened = AtomicReference<CuDecoder?>(null)
        loadJob = viewLifecycleOwner.lifecycleScope.launch {
            try {
                val prepared = withContext(Dispatchers.IO) { prepare(file, opened) }
                loadingFile = null
                if (prepared is PrepareResult.Ok) {
                    applyLoaded(file, displayName, startIndex, prepared)
                    opened.set(null)                    // 解码器已交给字段持有, 不再由这里收尾
                } else {
                    val failed = prepared as PrepareResult.Failed
                    showLoadFailure(file, displayName, failed.text, reasonIsFinal = failed.reasonIsFinal)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                showLoadFailure(
                    file, displayName,
                    e.message ?: e.javaClass.simpleName
                )
            } finally {
                opened.getAndSet(null)?.close()
                if (loadingFile == file) loadingFile = null
            }
        }
    }

    /** [load] 里 IO 阶段的结果（主线程只做绑定, 不再算任何东西） */
    private sealed class PrepareResult {
        class Ok(
            val decoder: CuDecoder,
            /** 最坏块行操作数（kind=4 从位流重算; 0 = 不适用/解析不出来） */
            val maxRowOps: Long,
            /** 发送前校验的结论（与解析同源, 这里"再核一遍"; null = 通过） */
            val validationFailReason: String?
        ) : PrepareResult()

        class Failed(val text: String, val reasonIsFinal: Boolean) : PrepareResult()
    }

    /**
     * **IO 阶段**：打开并解析 .cu，顺带把两条"整文件级别"的结论算好。
     *
     * 为什么这两条也要放进来：
     *  · `info.maxRowOps` 是**按需扫描**（懒加载）—— 谁先读它谁付扫描的钱,
     *    而预览页的信息区**一定会读**它 ⇒ 放主线程等于每次切页都扫一整份位流;
     *  · `CuFileValidator.validate(file)` 又是一趟整文件顺序读。
     * 两条加起来在大文件上是几百毫秒到几秒。
     *
     * 解码器一打开就登记进 [opened]（取消/异常时由 [load] 的 finally 关闭）。
     */
    private suspend fun prepare(file: File, opened: AtomicReference<CuDecoder?>): PrepareResult {
        return when (val result = CuDecoder.open(file)) {
            is CuDecoder.OpenResult.Fail -> PrepareResult.Failed(
                text = if (result.reasonIsFinal) getString(R.string.verify_failed_regenerate) else result.reason,
                reasonIsFinal = result.reasonIsFinal
            )

            is CuDecoder.OpenResult.Ok -> {
                val d = result.decoder
                opened.set(d)
                // 两次"整文件级别"的读之间给一个取消点: 用户切走了就不必再算下一趟
                val maxRowOps = d.info.maxRowOps
                currentCoroutineContext().ensureActive()
                val verdict = CuFileValidator.validate(file)
                PrepareResult.Ok(
                    decoder = d,
                    maxRowOps = maxRowOps,
                    validationFailReason = if (verdict.valid) null else verdict.reason
                )
            }
        }
    }

    /** 主线程: 把 IO 阶段算好的东西绑到界面上（这一步不再有整文件扫描） */
    private fun applyLoaded(file: File, displayName: String, startIndex: Int, prepared: PrepareResult.Ok) {
        val d = prepared.decoder
        decoder = d
        // 载入的是生成文件时, "手动打开"留下的副本已经没用了: 立刻删掉不占空间
        if (file.parentFile == requireContext().cacheDir &&
            file.name.startsWith(CachePolicy.GENERATED_PREFIX)
        ) {
            File(requireContext().cacheDir, CachePolicy.PREVIEW_OPENED).delete()
        }
        val info = d.info
        binding.tvSourceName.text = displayName
        lastPrepared = prepared
        renderSourceMeta(info.fileSize, file.lastModified())
        binding.tvEmptyHint.visibility = View.GONE
        binding.seekBar.valueFrom = 0f
        binding.seekBar.valueTo = info.totalDurationMs.coerceAtLeast(1L).toFloat()
        frameAdapter.submit(info.records)
        bindInfo(info, prepared)
        setTransportEnabled(true)
        rebuildPlan()
        showFrame(startIndex.coerceIn(0, info.frameCount - 1))
    }

    /**
     * 解析中: 显示"正在解析…"并把传输控件禁掉。
     *
     * 大文件的解析要几百毫秒到几秒, 期间界面必须**明确告诉用户在干活**,
     * 而不是像以前那样整页卡住、连"是不是没反应"都判断不出来。
     */
    private fun showLoadingState(displayName: String) {
        binding.tvSourceName.text = displayName
        binding.tvSourceMeta.text = ""
        binding.tvSourceMeta.isVisible = false
        binding.tvEmptyHint.visibility = View.GONE
        binding.tvFrameIndex.text = ""
        binding.tvTime.text = ""
        lastPrepared = null
        clearInfoTexts()
        binding.tvFileSummary.text = ""
        binding.tvFileSummary.isVisible = false
        binding.seekBar.valueFrom = 0f
        binding.seekBar.valueTo = 1f
        binding.seekBar.value = 0f
        frameAdapter.submit(emptyList())
        setTransportEnabled(false)
    }

    private fun showLoadFailure(
        file: File,
        displayName: String,
        reason: String,
        reasonIsFinal: Boolean = false
    ) {
        binding.tvSourceName.text = displayName
        binding.tvEmptyHint.visibility = View.VISIBLE
        binding.playerView.showBlank()
        binding.tvFrameIndex.text = ""
        binding.tvTime.text = ""
        lastPrepared = null
        if (DeveloperMode.isEnabled()) {
            renderSourceMeta(file.length(), file.lastModified())
            binding.tvValidation.text = if (reasonIsFinal) {
                reason                                                    // 终局失败: 只显示这一句
            } else {
                getString(R.string.preview_validation_fail, reason)
            }
            clearInfoExceptValidation()
        } else {
            binding.tvSourceMeta.text = ""
            binding.tvSourceMeta.isVisible = false
            clearInfoTexts()
        }
        binding.tvFileSummary.setText(R.string.preview_file_bad)
        binding.tvFileSummary.isVisible = true
        binding.seekBar.valueFrom = 0f
        binding.seekBar.valueTo = 1f
        binding.seekBar.value = 0f
        frameAdapter.submit(emptyList())
        setTransportEnabled(false)
        toast(if (reasonIsFinal) reason else loadFailureText(reason))
    }

    /**
     * 预览页的"编码画像"行（来自文件头 `flags`）。
     *
     * 画像是**强制字段**且能走到这里就说明已通过 [CuHeaderProfileCheck] 的交叉校验
     * （缺失画像的文件在 [CuDecoder.open] 就被拒收）⇒ 这里不再有"未声明"这一档。
     */
    private fun profileText(info: CuDecoder.Info): String =
        getString(R.string.preview_info_profile, CuCodecProfile.codecName(info.codec))

    // ── B2b：开发者模式可见性 ──

    /**
     * 文件信息卡（大小/头字段/记录结构/校验原因）只在开发者模式显示；
     * 普通模式整卡 `GONE` 并清空文本，只保留一句"文件可用/已损坏"结论。
     *
     * B2e（真机验收 A）：**文件名 / 帧号 / 时码同样属于"文件信息"**（规范 §2），
     * 普通模式三行一起 `GONE`（布局里默认就是 `gone`，这里是唯一让它可见的开关）；
     * 开发者模式仍原样显示，切换即时生效（[DeveloperMode.enabled] 观察者）。
     */
    private fun applyDeveloperVisibility() {
        val dev = DeveloperMode.isEnabled()
        binding.cardFileInfo.isVisible = dev
        binding.tvSourceName.isVisible = dev
        binding.tvFrameIndex.isVisible = dev
        binding.tvTime.isVisible = dev
        if (dev) {
            lastPrepared?.let { prepared ->
                renderSourceMeta(prepared.decoder.info.fileSize, loadedFile?.lastModified() ?: 0L)
                bindInfo(prepared.decoder.info, prepared)
            }
        } else {
            binding.tvSourceMeta.text = ""
            binding.tvSourceMeta.isVisible = false
            clearInfoTexts()
        }
        // B2c：显示上限提示与当前帧标签也有普通/开发者两套（FPS/ms 只在开发者模式）
        rebuildPlan()
        updateProgressUi()
    }

    /** 源文件行：大小 + 修改时间属于文件信息，只在开发者模式显示 */
    private fun renderSourceMeta(sizeBytes: Long, modifiedMs: Long) {
        if (!DeveloperMode.isEnabled()) {
            binding.tvSourceMeta.text = ""
            binding.tvSourceMeta.isVisible = false
            return
        }
        binding.tvSourceMeta.text = "${Formatter.formatShortFileSize(requireContext(), sizeBytes)} · ${
            if (modifiedMs > 0L) {
                SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(modifiedMs))
            } else {
                ""
            }
        }"
        binding.tvSourceMeta.isVisible = true
    }

    private fun clearInfoTexts() {
        binding.tvInfoRecords.text = ""
        binding.tvInfoProfile.text = ""
        binding.tvInfoDuration.text = ""
        binding.tvInfoSize.text = ""
        binding.tvInfoRatio.text = ""
        binding.tvInfoTier.text = ""
        binding.tvInfoRowOps.text = ""
        binding.tvInfoRowOps.visibility = View.GONE
        binding.tvValidation.text = ""
    }

    /** 失败态：校验结论那一行要保留（若开发者模式），其余明细清空 */
    private fun clearInfoExceptValidation() {
        binding.tvInfoRecords.text = ""
        binding.tvInfoProfile.text = ""
        binding.tvInfoDuration.text = ""
        binding.tvInfoSize.text = ""
        binding.tvInfoRatio.text = ""
        binding.tvInfoTier.text = ""
        binding.tvInfoRowOps.text = ""
        binding.tvInfoRowOps.visibility = View.GONE
    }

    /** 载入失败：普通模式固定结论；开发者模式在方括号里附原始原因 */
    private fun loadFailureText(reason: String): String {
        val base = getString(R.string.preview_load_failed)
        return if (DeveloperMode.isEnabled() && reason.isNotBlank()) "$base [$reason]" else base
    }

    private fun bindInfo(info: CuDecoder.Info, prepared: PrepareResult.Ok) {
        // 普通模式也需要的自然语言结论：文件可用 / 已损坏
        binding.tvFileSummary.setText(
            if (prepared.validationFailReason != null) R.string.preview_file_bad else R.string.preview_file_ok
        )
        binding.tvFileSummary.isVisible = true
        // 技术明细：普通模式整块不写（不是置 0/占位）
        if (!DeveloperMode.isEnabled()) {
            clearInfoTexts()
            return
        }
        binding.tvInfoRecords.text = getString(
            R.string.preview_info_records,
            info.frameCount, info.fullRecords, info.deltaRecords, info.ycbcrRecords,
            info.compressedRecords
        )
        binding.tvInfoProfile.text = profileText(info)
        val avgFps = if (info.totalDurationMs > 0) info.frameCount * 1000.0 / info.totalDurationMs else 0.0
        binding.tvInfoDuration.text =
            getString(R.string.preview_info_duration, formatMs(info.totalDurationMs), avgFps)
        binding.tvInfoSize.text = getString(
            R.string.preview_info_size,
            Formatter.formatShortFileSize(requireContext(), info.fileSize)
        )
        // 压缩率 = 文件字节数 ÷ 未压缩 4:2:0 等价值（分母来自 Info.rawFrameBytes, 与生成端同源）
        val rawBytes = info.rawFrameBytes
        val percent = if (rawBytes > 0) info.fileSize * 100.0 / rawBytes else 0.0
        binding.tvInfoRatio.text = getString(
            R.string.preview_info_ratio,
            percent,
            Formatter.formatShortFileSize(requireContext(), info.fileSize),
            Formatter.formatShortFileSize(requireContext(), rawBytes)
        )

        val tiers = BLEConstants.GenTier.values().sortedBy { it.userBytes }
        val fit = tiers.firstOrNull { info.fileSize <= it.userBytes }
        val tierText = if (fit != null) {
            "${fit.label} ${Formatter.formatShortFileSize(requireContext(), fit.userBytes)}"
        } else {
            "${Formatter.formatShortFileSize(requireContext(), tiers.last().userBytes)} " +
                    "(${getString(R.string.preview_over_budget)})"
        }
        binding.tvInfoTier.text = getString(
            R.string.preview_info_tier,
            Formatter.formatShortFileSize(requireContext(), info.fileSize),
            tierText
        )

        // 最坏块行操作数: **kind=4 专有**（1/2/3 的显示路径没有块解码, 这个数不存在 ⇒ 整行隐藏）。
        // 值由解码器从位流本身算出（`info.maxRowOps`, 见其 KDoc）, 是固件 pre-flight 的同一口径。
        // ⚠ 这个数在 IO 阶段已经读过了（[prepare]）⇒ 这里取的是缓存值, 不再触发扫描。
        bindRowOpsLine(prepared.maxRowOps)

        // 用发送前校验器再核一遍: 两者判据同源, 若哪天真出现分歧, 这一行会立刻暴露出来。
        // 结论同样在 IO 阶段算好了（[prepare]）。
        binding.tvValidation.text = when {
            prepared.validationFailReason != null ->
                getString(R.string.preview_validation_fail, prepared.validationFailReason)

            info.warnings.isNotEmpty() ->
                getString(R.string.preview_validation_warn, info.warnings.joinToString("; "))

            else -> getString(R.string.preview_validation_ok)
        }
    }

    /**
     * 最坏块行操作数那一行（kind=4 专有）。
     *
     * 为什么值得占一行: 固件算的是**同一把尺子**（解一帧前按 `mask + n_ac` 得出最重块行的操作数,
     * 与 60,000 的行预算对照）, 而这个数在这里是**从文件本身重算**出来的 ——
     * 生成端自报是一回事, 文件里真的是另一回事, 两者不一致时这一行就是证据。
     *
     * 非 kind=4 文件整行隐藏（1/2/3 没有块解码通路, 这个数不存在）;
     * kind=4 但位流解析不出来时 [CuDecoder.Info.maxRowOps] = 0 ⇒ 显示"–"而不是一个会误导的 0,
     * 该文件的合法性由下面的校验行给出结论。
     *
     * @param ops 由 [prepare] 在 IO 线程算好并传进来（`info.maxRowOps` 是**懒扫描**,
     *   绝不在这里读 —— 那会让"切到预览页"变成一次主线程整文件扫描）
     */
    private fun bindRowOpsLine(ops: Long) {
        if ((decoder?.info?.compressedRecords ?: 0) <= 0) {
            binding.tvInfoRowOps.visibility = View.GONE
            return
        }
        binding.tvInfoRowOps.visibility = View.VISIBLE
        binding.tvInfoRowOps.text = if (ops > 0L) {
            getString(R.string.preview_info_row_ops, ops, CuFileGenerator.ROW_OPS_BUDGET)
        } else {
            getString(R.string.preview_info_row_ops_unavailable)
        }
    }

    private fun setTransportEnabled(enabled: Boolean) {
        binding.btnPlayPause.isEnabled = enabled
        binding.btnPrevFrame.isEnabled = enabled
        binding.btnNextFrame.isEnabled = enabled
        binding.btnRestart.isEnabled = enabled
        binding.seekBar.isEnabled = enabled
    }

    // ══════════════════════════════════════════════════════════════════════
    // 播放
    // ══════════════════════════════════════════════════════════════════════

    private fun play() {
        val d = decoder ?: return
        if (d.info.frameCount <= 0) return
        if (plan == null || plan!!.slots.isEmpty()) rebuildPlan()
        val p = plan ?: return
        // 不循环时播到尾帧再按播放 → 从头开始, 否则"按了没反应"
        if (!loop && currentIndex >= d.info.frameCount - 1) {
            slotPos = 0
            showFrame(p.slots[0].srcIndex)
        }
        playing = true
        updatePlayButton()
        frameDeadline = SystemClock.uptimeMillis() + currentSlotDelay()
        handler.removeCallbacks(ticker)
        handler.postDelayed(ticker, TICK_MS)
    }

    private fun pause() {
        playing = false
        handler.removeCallbacks(ticker)
        updatePlayButton()
    }

    private fun restart() {
        if (decoder == null) return
        slotPos = 0
        showFrame(plan?.slots?.firstOrNull()?.srcIndex ?: 0)
        if (playing) frameDeadline = SystemClock.uptimeMillis() + currentSlotDelay()
    }

    /** 前进一步（手动逐帧用；播放时钟在 [ticker] 里，按 [FramePacer.nextSlot] 只推进槽位） */
    private fun stepFrame(delta: Int) {
        val d = decoder ?: return
        showFrame((currentIndex + delta).coerceIn(0, d.info.frameCount - 1))
    }

    // ══════════════════════════════════════════════════════════════════════
    // 显示上限策略（与生成端共用 FramePacer, 保证"预览所见 = 设备所播"）
    // ══════════════════════════════════════════════════════════════════════

    /**
     * 倍速芯片 → 倍速值 (0.1X ~ 2X, 与生成侧的倍速范围一致)。
     *
     * ⚠ `else -> 1f` 是 **`chipSpeed1`（1X）这一档**，不是"兜底随便给一个值"：
     * `fragment_preview.xml` 里 `chipSpeed1` 带 `android:checked="true"`，所以"没有任何芯片被选中/选中了未列出的芯片"
     * 只可能出现在"XML 的默认档被改掉"这种情况下 —— 那时这里会**静默按 1X 播**。
     * **新增/调整倍速档必须同时改这里与 XML**（V4.9.21 审计把这条隐式约定写明）。
     */
    private fun speedOfChip(chipId: Int?): Float = when (chipId) {
        R.id.chipSpeed01 -> 0.1f
        R.id.chipSpeed025 -> 0.25f
        R.id.chipSpeed05 -> 0.5f
        R.id.chipSpeed1 -> 1f
        R.id.chipSpeed2 -> 2f
        else -> 1f
    }

    /** 以当前预览速度重建显示计划, 并把丢帧情况显示给用户 */
    private fun rebuildPlan() {
        val records = decoder?.info?.records
        if (records == null || records.isEmpty()) {
            plan = null
            slotDelaysMs = LongArray(0)
            binding.tvSpeedNotice.text = ""
            return
        }
        // 显示上限与生成端取同一个常量: **全天候 50ms/20FPS**, 与记录是 kind=1/2/3 还是
        // kind=4 无关（上一代实现里"压缩档 42 / 其余 40"的两档分支已删除）。
        // 生成端与预览端必须用同一个上限，否则"预览所见 = 设备所播"就不成立。
        val ceiling = displayCeiling()
        val p = FramePacer.plan(records.map { it.delayMs }, Math.round(speed * 100f), ceiling)
        plan = p
        slotDelaysMs = LongArray(p.slots.size) { p.slots[it].delayMs }
        slotPos = planSlotFor(currentIndex)
        // ⚠ FPS 必须由**实际上限**算出来，不要在文案里写死 "20FPS"。
        val fps = Math.round(1000.0 / ceiling).toInt()
        binding.tvSpeedNotice.text = when {
            !DeveloperMode.isEnabled() && p.dropsFrames ->
                getString(R.string.preview_speed_notice_dropping_short)

            !DeveloperMode.isEnabled() ->
                getString(R.string.preview_speed_notice_kept_short)

            p.dropsFrames -> getString(
                R.string.preview_speed_notice_dropping,
                p.ceilingDelayMs, fps, p.sourceFrames, p.shownFrames, p.droppedFrames
            )

            else -> getString(R.string.preview_speed_notice_kept, p.ceilingDelayMs, fps, p.shownFrames)
        }
    }

    /**
     * 本文件的显示上限: **恒 50ms（20FPS）** —— 解码操作数按 20FPS 计, GIF 与图片同口径,
     * kind=1/2/3 与 kind=4 同口径（因此不再需要按记录类型分支）。
     */
    private fun displayCeiling(): Long = BLEConstants.DISPLAY_CEILING_DELAY_MS

    private fun planSlotFor(index: Int): Int {
        val p = plan ?: return 0
        val i = p.slots.indexOfFirst { it.srcIndex >= index }
        return if (i < 0) 0 else i
    }

    /** 当前槽位的显示时长; 无计划时退回该文件档位的显示上限 */
    private fun currentSlotDelay(): Long =
        plan?.slots?.getOrNull(slotPos)?.delayMs ?: displayCeiling()

    private fun seekTo(timeMs: Long) {
        val d = decoder ?: return
        val index = d.info.frameIndexAt(timeMs)
        showFrame(index)
        if (playing) frameDeadline = SystemClock.uptimeMillis() + currentSlotDelay()
    }

    private fun showFrame(index: Int) {
        val d = decoder ?: return
        try {
            d.renderFrame(index, frame565)
        } catch (e: Exception) {
            // 渲染失败**绝不能闪退**（拖动进度条跳到任意帧时最容易被触发）：
            // 停住播放 + 明确提示，并记日志便于定位。
            Log.e(TAG, "预览渲染失败: index=$index", e)
            pause()
            toast(loadFailureText(e.message ?: e.javaClass.simpleName))
            return
        }
        binding.playerView.showFrame(frame565)
        currentIndex = index
        slotPos = planSlotFor(index)          // 手动选帧/前后步进后, 槽位跟着对齐
        frameAdapter.setCurrentIndex(index)
        updateProgressUi()
    }

    private fun updateProgressUi() {
        val info = decoder?.info ?: return
        val record = info.records.getOrNull(currentIndex) ?: return
        // B2e：普通模式不写帧号/时码（控件已 GONE；这里同时清空，避免切开关时闪出旧值）。
        // 开发者模式两行照旧：帧 1/1 · 本帧 1000ms / 00.00s / 总时长。
        if (DeveloperMode.isEnabled()) {
            binding.tvFrameIndex.text = getString(
                R.string.preview_frame_format, currentIndex + 1, info.frameCount, record.delayMs
            )
            binding.tvTime.text = getString(
                R.string.preview_time_format,
                formatMs(info.startMs[currentIndex]),
                formatMs(info.totalDurationMs)
            )
        } else {
            binding.tvFrameIndex.text = ""
            binding.tvTime.text = ""
        }
        // 拖动中由手指决定进度条, 不回写 (否则会与拖动打架)
        if (!seeking) {
            binding.seekBar.value = info.startMs[currentIndex].toFloat().coerceIn(
                binding.seekBar.valueFrom, binding.seekBar.valueTo
            )
        }
    }

    private fun updatePlayButton() {
        binding.btnPlayPause.setText(if (playing) R.string.preview_pause else R.string.preview_play)
    }

    private fun formatMs(ms: Long): String = if (ms < 60_000L) {
        String.format(Locale.US, "%.2fs", ms / 1000.0)
    } else {
        String.format(Locale.US, "%d:%04.1fs", ms / 60_000L, (ms % 60_000L) / 1000.0)
    }

    private fun toast(message: String) {
        Toast.makeText(requireContext(), message, Toast.LENGTH_SHORT).show()
    }

    private companion object {
        const val TAG = "PreviewFragment"

        /**
         * 轮询间隔: 槽位最短 50ms（显示上限）, 16ms 判定粒度足够且不浪费。
         * 注意：**每次 tick 最多渲染一帧**，欠的槽位由 [FramePacer.nextSlot] 只推进不渲染
         * （旧实现逐槽补渲染，2X 时会卡死数秒 —— 2026-11-11 修复）。
         */
        const val TICK_MS = 16L

        const val STATE_PATH = "preview_path"
        const val STATE_NAME = "preview_name"
        const val STATE_INDEX = "preview_index"
    }
}
