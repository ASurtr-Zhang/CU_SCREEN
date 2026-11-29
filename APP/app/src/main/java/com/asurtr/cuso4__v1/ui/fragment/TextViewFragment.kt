package com.asurtr.cuso4__v1.ui.fragment

import android.graphics.Bitmap
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.fragment.app.activityViewModels
import androidx.lifecycle.lifecycleScope
import com.asurtr.cuso4__v1.R
import com.asurtr.cuso4__v1.MainActivity
import com.asurtr.cuso4__v1.ble.BLEConstants
import com.asurtr.cuso4__v1.ble.ImmersiveMode
import com.asurtr.cuso4__v1.databinding.FragmentTextBinding
import com.asurtr.cuso4__v1.service.GenerationController
import com.asurtr.cuso4__v1.util.CoalescingRunner
import com.asurtr.cuso4__v1.util.CuFileGenerator
import com.asurtr.cuso4__v1.util.DeveloperMode
import com.asurtr.cuso4__v1.util.FontFamily
import com.asurtr.cuso4__v1.util.GraphemeClusters
import com.asurtr.cuso4__v1.util.PreferenceHelper
import com.asurtr.cuso4__v1.util.TextAlign
import com.asurtr.cuso4__v1.util.TextFormat
import com.asurtr.cuso4__v1.util.TextProbeCache
import com.asurtr.cuso4__v1.util.TextProbePolicy
import com.asurtr.cuso4__v1.util.TextRenderer
import com.asurtr.cuso4__v1.util.TextPerf
import com.asurtr.cuso4__v1.util.TextSpec
import com.asurtr.cuso4__v1.util.TextTimeline
import com.asurtr.cuso4__v1.util.VideoTimeline
// 顶层函数（帧预算与滚动计划）：界面预览与生成本体共用同一份，必须显式 import
import com.asurtr.cuso4__v1.util.pageBudget
import com.asurtr.cuso4__v1.util.planScroll
import com.asurtr.cuso4__v1.util.textProbeKey
import com.asurtr.cuso4__v1.viewmodel.ImageQueueViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext

/**
 * **文字页**（V4.10.0）—— 输入 → 选项 → **所见即所得预览** → 加入队列。
 *
 * ## 三件事必须说清楚
 * 1. **预览就是设备会显示的像素**：预览帧不是另画一遍，而是"渲染 → 量化（4:2:0 或 565）→
 *    再按设备同一条路径还原"（`CuDecoder.ycbcr420ToRgb565` / `rgb565ToArgb`）。
 *    所以预览里看到的模糊/锯齿，设备上就是同样的模糊/锯齿 —— 这正是"所见即所得"的含义。
 * 2. **帧数是算出来的，不是拍的**：滚动模式的帧预算来自**单帧探针**（真编一帧量字节），
 *    见 [TextTimeline.frameBudget]。所以"本档最多 N 帧"这句话与生成端是同一个数。
 * 3. **kind=4 现在发不出去**：固件只认 `kind=1/2/3`，发送守卫会拦下 `kind=4` 文件。
 *    要真机显示就打开「兼容格式」（4:2:0 或 565），页面上有明说。
 *
 * 播放循环用主线程 `Handler`（每帧渲染几毫秒、间隔 ≥50ms），`onPause` 停、`onResume` 续；
 * 计算与渲染准备全在 IO（`viewLifecycleOwner.lifecycleScope` + `Dispatchers.IO`），可取消。
 *
 * ## V5.0.2：预览是「两段式」的（修"改参数卡几秒才出预览"）
 * 帧数实测（最粗档头段 + 中段各一个 GOP）真机要 **5~6 秒**，但它只影响帧数/时长/体积提示，
 * **不影响第一帧像素**。所以现在的顺序是：
 * ```
 * 改动 → 防抖 100ms → 快速准备（无实测）→ 立刻出图 → 用户停手 300ms → 后台实测 → 只更新数字
 * ```
 * 实测期间提示行显示"正在更新预览…"；画面已经在动，不会让人以为卡死。
 * 实测仍走与生成端**同一份** `planScroll`/`pageBudget`（缓存键覆盖所有会改变像素的字段），
 * 所以最终数字与生成端依旧同源。
 */
class TextViewFragment : Fragment() {

    private var _binding: FragmentTextBinding? = null
    private val binding get() = _binding!!

    private val viewModel: ImageQueueViewModel by activityViewModels()

    /** 规格与用户预设的落盘入口（`PreferenceHelper` 是 SharedPreferences 的唯一读写处） */
    private val prefs by lazy { PreferenceHelper(requireContext()) }

    // ── 当前编辑状态（界面的唯一真源；每次变化重算 spec 与预览）──
    private var mode = TextTimeline.Mode.PAGE
    private var direction = TextTimeline.Direction.LEFT
    private var fontFamily = FontFamily.SANS
    private var bold = false
    private var italic = false
    private var seamless = true
    private var typing = false
    private var immersiveAllowed: Boolean = false
    private var textColor = TextSpec.WHITE
    private var bgColor = TextSpec.BLACK
    private var fontSizePx = TextSpec.DEFAULT_PAGE_FONT_PX
    private var speedPxPerSec = TextTimeline.SPEED_DEFAULT_PX_PER_SEC
    private var stayDelayMs = TextSpec.DEFAULT_STAY_DELAY_MS

    // ── 渲染与预览 ──
    private var renderer: TextRenderer? = null
    private var prepared: Prepared? = null
    private var previewIndex = 0
    private var playing = true
    private var previewBitmap: Bitmap? = null
    private val previewPixels = IntArray(BLEConstants.CU_FRAME_WIDTH * BLEConstants.CU_FRAME_HEIGHT)
    private val handler = Handler(Looper.getMainLooper())

    /**
     * **合并连续改动 + 取消过期刷新**（V5.0.2）。
     *
     * 拖动滑杆会连发十几次规格变化；旧写法每次都要"建渲染器 + 6 秒实测"，
     * 既拖慢又可能乱序铺旧结果。这里是唯一的合并/取消入口（可单测）。
     */
    private var refreshRunner: CoalescingRunner? = null

    /** 本次预览的"帧数实测"还在后台跑 ⇒ 提示行显示"正在更新预览…"，不再展示半成品数字 */
    private var probePending = false

    // ── 诊断（V5.0.2）：端到端延迟 = 防抖 + 准备 + 铺图；只读、无业务作用 ──
    private var refreshGen = 0
    private var requestedAtMs = 0L
    private var firstFramePending = false
    /** 首帧日志要绑在**产生这一帧的那次请求**上（拖拽时旧 tick 可能晚于新请求落地） */
    private var firstFrameGen = 0
    private var firstFrameRequestedAtMs = 0L
    private var tickDueAtMs = 0L
    private var tickCount = 0

    /**
     * 一次"准备"的产物：计划 + 预估 + 可渲染的渲染器（**渲染器归界面所有，换新的就关旧的**）。
     *
     * [requestedSpeedPxPerSec] 只在滚动模式下有意义：容量封顶时 [speedPxPerSec]（实际）会高于它，
     * 界面必须把两个数都给出来（"实际 60 px/s（所选 20）"），不能只报实际值让用户以为选错了。
     */
    private class Prepared(
        val renderer: TextRenderer,
        val frames: Int,
        val delayMs: Long,
        val totalMs: Long,
        val estimatedBytes: Long,
        val stepPx: Int,
        val speedPxPerSec: Int,
        val notes: List<TextTimeline.Note>,
        val pageFit: TextTimeline.PageFit?,
        val capacity: TextTimeline.PageCapacity,
        val budget: TextTimeline.FrameBudget?,
        val reject: TextTimeline.Reject?,
        val requestedSpeedPxPerSec: Int = 0,
        /** 实际帧率 ×10（只有滚动模式用；容量封顶时会低于 [TextTimeline.FRAME_RATE_FPS] ×10） */
        val fpsX10: Int = TextTimeline.FRAME_RATE_FPS * 10,
        /**
         * **产生这份计划时用的档位**（生成目标）。
         *
         * 文案（"换 32M 档可到 N 帧"）必须引用它，而不是"现在开关在哪一档"：
         * 否则在 32M 档下会写出"本档最多 N 帧 … 换 32M 档可到 N 帧"这种自己跟自己比的话。
         */
        val tier: BLEConstants.GenTier = BLEConstants.GenTier.DEFAULT,
        /**
         * 这份计划是否**还在等后台实测地板**（V5.0.2 两段式刷新）。
         *
         * true ⇒ 预览已经画出来了（第一帧与最终产物逐像素相同），但帧数/每帧时长/体积
         * 还是按兜底地板算的；后台实测回来后用 [probeFloorBytes] 重算并替换。
         */
        val needsProbe: Boolean = false,
        /** 本次实测到的每帧地板原值（`qscale=255`）；null = 这次没实测（缓存/兜底/单帧） */
        val probeFloorBytes: Int? = null
    )

    private val tick = object : Runnable {
        override fun run() {
            val p = prepared ?: return
            val r = renderer ?: return
            val shown = previewFrames(p)
            val startedAt = SystemClock.uptimeMillis()
            val lateMs = if (tickDueAtMs == 0L) 0L else startedAt - tickDueAtMs
            r.previewArgb(previewIndex % shown, previewPixels)
            previewBitmap?.setPixels(
                previewPixels, 0, BLEConstants.CU_FRAME_WIDTH, 0, 0,
                BLEConstants.CU_FRAME_WIDTH, BLEConstants.CU_FRAME_HEIGHT
            )
            // 只重画同一块位图（`setImageBitmap` 每帧都新建 BitmapDrawable ⇒ 20 次/秒的无谓分配）
            binding.imageTextPreview.invalidate()
            // ⚠ 每帧时长与帧率**必须一起报**（帧率 = 1000 ÷ 时长）：曾经这里只报 ms，
            //    而下面那行估算报的是常量 20FPS ⇒ 长度变了、帧率却不动（用户报障点）。
            // B2c：普通模式只报"第 x/y 帧"；ms/FPS 只在开发者模式显示。
            updatePreviewHint(p)
            val costMs = SystemClock.uptimeMillis() - startedAt
            tickCount++
            // 诊断：首帧 = 用户操作 → 预览真正出现 的端到端延迟；之后只对慢帧/抽样打点
            if (firstFramePending) {
                firstFramePending = false
                TextPerf.log(
                    "preview.first",
                    "gen" to firstFrameGen, "index" to previewIndex,
                    "shown" to shown, "frames" to p.frames,
                    // 首帧像素哈希：同一规格在优化前后必须一致（"预览内容与优化前相同"的可对账证据）
                    "hash" to previewPixels.contentHashCode(),
                    "e2eMs" to (startedAt - firstFrameRequestedAtMs)
                )
            } else if (costMs >= SLOW_TICK_MS || tickCount % TextPerf.tickLogEvery == 0) {
                TextPerf.log(
                    "tick", "gen" to refreshGen, "frame" to previewIndex,
                    "costMs" to costMs, "lateMs" to lateMs, "delayMs" to p.delayMs
                )
            }
            previewIndex++
            if (previewIndex >= shown) previewIndex = 0
            if (playing) {
                tickDueAtMs = SystemClock.uptimeMillis() + p.delayMs
                handler.postDelayed(this, p.delayMs)
            }
        }
    }

    /** 预览帧号提示：普通模式只报帧号，开发者模式才带每帧 ms / FPS（B2c） */
    private fun updatePreviewHint(p: Prepared) {
        // 帧数实测还在后台跑 ⇒ 只报"正在更新"，不展示半成品帧数（避免数字跳来跳去）
        if (probePending) {
            binding.tvTextPreviewHint.text = getString(R.string.text_preview_updating)
            return
        }
        val shown = previewFrames(p)
        val base = if (DeveloperMode.isEnabled()) {
            getString(R.string.text_preview_hint_fmt, previewIndex + 1, shown, p.delayMs, fpsText(p.fpsX10))
        } else {
            getString(R.string.text_preview_hint_short_fmt, previewIndex + 1, shown)
        }
        binding.tvTextPreviewHint.text =
            base + if (p.frames > shown) " " + getString(R.string.text_preview_capped, shown) else ""
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentTextBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        previewBitmap = Bitmap.createBitmap(
            BLEConstants.CU_FRAME_WIDTH, BLEConstants.CU_FRAME_HEIGHT, Bitmap.Config.ARGB_8888
        )
        // 预览位图只挂一次：之后每帧只 setPixels + invalidate（不再每帧 new BitmapDrawable）
        binding.imageTextPreview.setImageBitmap(previewBitmap)
        refreshRunner = CoalescingRunner(viewLifecycleOwner.lifecycleScope, PREVIEW_DEBOUNCE_MS)
        // 先恢复上次的规格（含文本），再接线 —— 否则会出现"文字还在、模式按钮却是空的"
        // （框架只恢复 View 状态: 输入框里的字, 而模式/方向/字号是代码状态, 不在 View 里）
        restoreSpec()
        buildPresetRow()
        buildColorRow(binding.layoutTextColors, TEXT_PALETTE, textColor) { textColor = it; scheduleRefresh() }
        buildColorRow(binding.layoutBgColors, BG_PALETTE, bgColor) { bgColor = it; scheduleRefresh() }
        wireControls()
        applyModeVisibility()
        applyBoldItalicButtons()
        scheduleRefresh()
        // B2c：开发者模式切换后，速度/逐字/预估/备注四组文案立即换成普通版或技术版
        DeveloperMode.enabled.observe(viewLifecycleOwner) {
            updateSpeedLabel()
            updateTypingDelayInfo()
            prepared?.let { p ->
                binding.tvTextEstimate.text = estimateText(p)
                binding.tvTextNote.text = notesOf(p)
                updatePreviewHint(p)
            }
        }
    }

    /** 把存档里的规格铺回界面（控件状态 + 文本）；没存过就保持默认 */
    private fun restoreSpec() {
        prefs.loadTextSpec()?.let { saved ->
            mode = saved.mode
            direction = saved.direction
            fontFamily = saved.fontFamily
            bold = saved.bold
            italic = saved.italic
            seamless = saved.seamless
            typing = saved.typing
            textColor = saved.textColorArgb
            bgColor = saved.backgroundArgb
            fontSizePx = saved.fontSizePx.coerceIn(
                TextTimeline.fontRange(saved.mode).first, TextTimeline.fontRange(saved.mode).last
            )
            speedPxPerSec = TextTimeline.snapSpeed(saved.speedPxPerSec)
            stayDelayMs = saved.stayDelayMs.coerceIn(
                TextTimeline.MIN_TYPING_DELAY_MS, TextTimeline.MAX_TYPING_DELAY_MS
            )
            binding.etTextContent.setText(saved.text)
            binding.etTextContent.setSelection(saved.text.length)
        }
        // ⚠ **无论有没有存档都要铺一次控件状态**：没有存档时如果不铺，模式/方向/字体三组
        // 按钮就一个都不高亮 —— 用户看到的是"什么都没选"，而代码里其实有默认值（PAGE/LEFT/默认字体），
        // 于是"界面上没选中"与"实际会用哪个"对不上，属于界面说谎。
        // 用户口径：任何时候都必须是**确定选中其中一项**。
        syncControlsFromState()
        if (prefs.loadTextSpec() == null) persistSpec()   // 把默认值落盘 ⇒ 下次进来与本次完全一致
    }

    /** 代码状态 → 控件（三组单选按钮 + 两个开关 + 两个滑杆）；**唯一的铺状态入口** */
    private fun syncControlsFromState() {
        binding.toggleTextMode.check(
            if (mode == TextTimeline.Mode.SCROLL) R.id.btnModeScroll else R.id.btnModePage
        )
        binding.toggleDirection.check(
            when (direction) {
                TextTimeline.Direction.RIGHT -> R.id.btnDirRight
                TextTimeline.Direction.UP -> R.id.btnDirUp
                TextTimeline.Direction.DOWN -> R.id.btnDirDown
                else -> R.id.btnDirLeft
            }
        )
        binding.toggleFont.check(
            when (fontFamily) {
                FontFamily.SERIF -> R.id.btnFontSerif
                FontFamily.MONO -> R.id.btnFontMono
                else -> R.id.btnFontSans
            }
        )
        binding.switchSeamless.isChecked = seamless
        binding.switchTyping.isChecked = typing
        // 逐字延迟输入框：秒 ⇄ 毫秒（规格里存的是毫秒，界面用秒）
        binding.etTypingDelay.setText(TextTimeline.secondsText(stayDelayMs))
        applyBoldItalicButtons()
        applyTypingVisibility()
        updateTypingDelayInfo()
    }

    /** 存当前规格（每次重算后与"加入队列"时都存；不存就会丢模式/方向/字号） */
    private fun persistSpec() {
        if (_binding == null) return
        runCatching { prefs.saveTextSpec(currentSpec()) }
    }

    override fun onResume() {
        super.onResume()
        playing = true
        binding.btnPreviewPlay.setText(R.string.text_preview_pause)
        handler.removeCallbacks(tick)
        handler.post(tick)
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(tick)
    }

    override fun onDestroyView() {
        handler.removeCallbacks(tick)
        // 取消进行中的刷新/实测（实测内部的 RunGuard 会在下一帧边界停手）
        refreshRunner?.cancel()
        refreshRunner = null
        probePending = false
        renderer?.close()
        renderer = null
        previewBitmap?.recycle()
        previewBitmap = null
        _binding = null
        super.onDestroyView()
    }

    // ══════════════════════════════════════════════════════════════════════
    // 控件接线
    // ══════════════════════════════════════════════════════════════════════

    private fun wireControls() {
        binding.etTextContent.addTextChangedListener(
            object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
                override fun afterTextChanged(s: android.text.Editable?) {
                    // 逐字出现/单页容量都依赖文本 ⇒ 内容变化就重算（**不实时重排**，见 scheduleRefresh 的合并）
                    limitScrollLength(s?.toString().orEmpty())
                    updateTypingDelayInfo()          // 字数变了 ⇒ "共 N 字 ≈ M 秒"要跟着变
                    scheduleRefresh()
                }
            }
        )

        binding.toggleTextMode.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            mode = if (checkedId == R.id.btnModeScroll) TextTimeline.Mode.SCROLL else TextTimeline.Mode.PAGE
            applyModeVisibility()
            scheduleRefresh()
        }
        binding.toggleDirection.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            direction = when (checkedId) {
                R.id.btnDirRight -> TextTimeline.Direction.RIGHT
                R.id.btnDirUp -> TextTimeline.Direction.UP
                R.id.btnDirDown -> TextTimeline.Direction.DOWN
                else -> TextTimeline.Direction.LEFT
            }
            scheduleRefresh()
        }
        binding.toggleFont.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            fontFamily = when (checkedId) {
                R.id.btnFontSerif -> FontFamily.SERIF
                R.id.btnFontMono -> FontFamily.MONO
                else -> FontFamily.SANS
            }
            scheduleRefresh()
        }

        binding.sliderFontSize.addOnChangeListener { _, value, _ ->
            fontSizePx = value.toInt()
            // 拖动时左上角必须跟着变（真机报障: 只有松手重算后才刷新，看起来像"没更新"）
            binding.tvFontSizeValue.text = getString(R.string.text_font_size_fmt, fontSizePx)
            scheduleRefresh()
        }
        binding.sliderSpeed.addOnChangeListener { _, value, _ ->
            // 速度只能落在"每帧整数像素"的格点上（帧率固定 20FPS ⇒ 速度必是 20 的整数倍）
            speedPxPerSec = TextTimeline.snapSpeed(value.toInt())
            updateSpeedLabel()
            scheduleRefresh()
        }
        binding.switchSeamless.setOnCheckedChangeListener { _, v -> seamless = v; scheduleRefresh() }
        binding.switchImmersive.setOnCheckedChangeListener { _, v ->
            if (v && !immersiveAllowed) {
                binding.switchImmersive.isChecked = false
                ImmersiveMode.reset()
                androidx.appcompat.app.AlertDialog.Builder(requireContext())
                    .setTitle(R.string.immersive_dialog_title)
                    .setMessage(R.string.immersive_require_message)
                    .setPositiveButton(R.string.common_got_it, null)
                    .show()
                return@setOnCheckedChangeListener
            }
            ImmersiveMode.enabled = v
            if (!v) ImmersiveMode.framesSent = 0
            updateQueueButtonLabel()
        }

        // 置灰状态下点击整行 => 弹窗说明开启条件
        binding.layoutImmersive.setOnClickListener {
            if (!binding.switchImmersive.isEnabled) {
                androidx.appcompat.app.AlertDialog.Builder(requireContext())
                    .setTitle(R.string.immersive_dialog_title)
                    .setMessage(R.string.immersive_require_message_ping)
                    .setPositiveButton(R.string.common_got_it, null)
                    .show()
            }
        }

        binding.switchTyping.setOnCheckedChangeListener { _, v ->
            typing = v
            applyTypingVisibility()
            scheduleRefresh()
        }
        // 逐字延迟（秒）：逐字模式与图片项同一套 .cu 行为（每帧停 N 毫秒）⇒ 这里直接写 delay_ms
        binding.etTypingDelay.addTextChangedListener(
            object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
                override fun afterTextChanged(s: android.text.Editable?) {
                    val ms = TextTimeline.typingDelayMsFromSeconds(s?.toString().orEmpty())
                    if (ms == null) {
                        binding.layoutTypingDelay.error = getString(
                            R.string.text_typing_delay_bad,
                            TextTimeline.secondsText(TextTimeline.MIN_TYPING_DELAY_MS),
                            TextTimeline.secondsText(TextTimeline.MAX_TYPING_DELAY_MS)
                        )
                        return                               // 非法输入：不套默认值、不改规格
                    }
                    binding.layoutTypingDelay.error = null
                    stayDelayMs = ms
                    updateTypingDelayInfo()
                    scheduleRefresh()
                }
            }
        )
        // 加粗/斜体是**多选** toggle group：状态由控件自己管，这里只把结果收进代码状态
        binding.toggleFontStyle.addOnButtonCheckedListener { _, checkedId, isChecked ->
            when (checkedId) {
                R.id.btnBold -> bold = isChecked
                R.id.btnItalic -> italic = isChecked
            }
            scheduleRefresh()
        }

        binding.btnAutoFit.setOnClickListener {
            // 自动缩放：按**当前文本**在 [12,60] 里二分找最大可用字号（与生成前检查同一个量测器）
            val r = renderer ?: return@setOnClickListener
            val fit = TextTimeline.fitPage(binding.etTextContent.text?.toString().orEmpty(), r.measurer())
            if (fit.fits && fit.fontSizePx != fontSizePx) {
                fontSizePx = fit.fontSizePx
                binding.sliderFontSize.value = fit.fontSizePx.toFloat().coerceIn(
                    binding.sliderFontSize.valueFrom, binding.sliderFontSize.valueTo
                )
                scheduleRefresh()
            } else if (!fit.fits) {
                binding.tvTextNote.text = if (DeveloperMode.isEnabled()) {
                    getString(R.string.text_note_overflow, fit.lines, fit.heightPx, TextTimeline.SCREEN_PX)
                } else {
                    getString(R.string.text_note_overflow_short)
                }
            }
        }

        binding.btnPreviewPlay.setOnClickListener {
            playing = !playing
            binding.btnPreviewPlay.setText(
                if (playing) R.string.text_preview_pause else R.string.text_preview_play
            )
            handler.removeCallbacks(tick)
            if (playing) handler.post(tick)
        }

        binding.btnAddTextToQueue.setOnClickListener {
            // [V4.11.33] 沉浸模式 = 一键发送: 单帧语义, 清掉旧队列后只入队当前文字
            if (ImmersiveMode.enabled && !viewModel.queue.value.isNullOrEmpty()) {
                viewModel.clearAll()
            }
            val spec = currentSpec()
            if (spec.text.isBlank()) {
                binding.tvTextNote.text = getString(R.string.text_note_empty)
                return@setOnClickListener
            }
            if (spec.mode == TextTimeline.Mode.SCROLL &&
                TextTimeline.checkScrollText(spec.text) == TextTimeline.Reject.TOO_LONG
            ) {
                binding.tvTextNote.text =
                    getString(R.string.text_note_too_long, TextTimeline.MAX_SCROLL_CHARS)
                return@setOnClickListener
            }
            // 逐字模式装不下（帧数 = 字数）：入队也会在生成时失败 ⇒ 这里就拦下并说清怎么办
            prepared?.let { p ->
                if (p.pageFit != null && p.budget != null && p.frames > p.budget.maxFrames) {
                    binding.tvTextNote.text = if (DeveloperMode.isEnabled()) {
                        getString(
                            R.string.text_note_typing_limited,
                            p.frames, p.budget.maxFrames, TextTimeline.perFrameKbText(p.budget.perFrameBytes)
                        )
                    } else {
                        getString(R.string.text_note_typing_short)
                    }
                    return@setOnClickListener
                }
            }
            if (!viewModel.addTextItem(spec)) {
                // 入队被拒（导入模式等）：把 ViewModel 给的原因直接显示出来，别静默什么都不发生
                binding.tvTextNote.text = viewModel.message.value.orEmpty()
                return@setOnClickListener
            }
            persistSpec()
            binding.tvTextNote.text = getString(R.string.text_added)
            if (ImmersiveMode.enabled) {
                // [V4.11.33] 一键发送: 留在文字页, 生成完成后自动发送(不跳图片页)
                viewModel.requestQuickImmersiveSend()
            } else {
                // 用户口径（V4.10.2）：加入队列后直接跳到「图片」页 —— 入队成功的反馈就在那一页
                (activity as? MainActivity)?.showPage(ImageQueueFragment::class.java)
            }
        }

        binding.btnSavePreset.setOnClickListener {
            val text = binding.etTextContent.text?.toString().orEmpty().trim()
            if (text.isEmpty()) {
                binding.tvPresetHint.text = getString(R.string.text_preset_need_text)
                return@setOnClickListener
            }
            val list = TextSpec.sanitizePresets(prefs.loadTextPresets() + text)
            prefs.saveTextPresets(list)
            buildPresetRow()
            binding.tvPresetHint.text = getString(R.string.text_preset_saved)
        }

        // 生成目标 8M / 32M：与「图片」页共用同一个 `genTier`（写回 ViewModel ⇒ 两边同步）
        binding.toggleTextTier.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            val tier = if (checkedId == R.id.btnTextTier32M) {
                BLEConstants.GenTier.TIER_32M
            } else {
                BLEConstants.GenTier.TIER_8M
            }
            viewModel.setGenTier(tier)
        }

        // 档位切换（本页或「图片」页）都会改帧预算 ⇒ 回来时重算一次
        viewModel.genTier.observe(viewLifecycleOwner) { tier ->
            val id = if (tier == BLEConstants.GenTier.TIER_32M) R.id.btnTextTier32M else R.id.btnTextTier8M
            if (binding.toggleTextTier.checkedButtonId != id) binding.toggleTextTier.check(id)
            scheduleRefresh()
        }
    }

    private fun applyModeVisibility() {
        val scroll = mode == TextTimeline.Mode.SCROLL
        binding.layoutDirection.visibility = if (scroll) View.VISIBLE else View.GONE
        // 「速度」整块只对滚动有意义；「逐字出现」只对单页有意义（**各有自己的容器**，
        // 不再把它塞进 layoutSpeed —— 那样单页模式下父容器 GONE，开关等于永远看不见）
        binding.layoutSpeed.visibility = if (scroll) View.VISIBLE else View.GONE
        binding.layoutTyping.visibility = if (scroll) View.GONE else View.VISIBLE
        applyTypingVisibility()
        // 字号区间随模式变（12~60 / 20~220）
        val range = TextTimeline.fontRange(mode)
        binding.sliderFontSize.valueFrom = range.first.toFloat()
        binding.sliderFontSize.valueTo = range.last.toFloat()
        if (fontSizePx < range.first) fontSizePx = range.first
        if (fontSizePx > range.last) fontSizePx = range.last
        if (fontSizePx == TextSpec.DEFAULT_PAGE_FONT_PX && scroll) {
            fontSizePx = TextSpec.DEFAULT_SCROLL_FONT_PX
        }
        binding.sliderFontSize.value = fontSizePx.toFloat()
        binding.tvFontSizeValue.text = getString(R.string.text_font_size_fmt, fontSizePx)
        // 速度滑杆只有"每帧 1~12 px"这些格点（速度 = 每帧位移 × 20；20FPS 是上限、不是恒定值）
        speedPxPerSec = TextTimeline.snapSpeed(speedPxPerSec)
        binding.sliderSpeed.valueFrom = TextTimeline.SPEED_MIN_PX_PER_SEC.toFloat()
        binding.sliderSpeed.valueTo = TextTimeline.SPEED_MAX_PX_PER_SEC.toFloat()
        binding.sliderSpeed.stepSize = TextTimeline.SPEED_STEP_PX_PER_SEC.toFloat()
        binding.sliderSpeed.value = speedPxPerSec.toFloat()
        updateSpeedLabel()
    }

    /** 逐字延迟输入框只在"单页 + 逐字出现"时出现（关掉逐字就没有"每字延迟"这回事） */
    private fun applyTypingVisibility() {
        val show = mode == TextTimeline.Mode.PAGE && typing
        binding.layoutTypingDelay.visibility = if (show) View.VISIBLE else View.GONE
        binding.tvTypingDelayInfo.visibility = if (show) View.VISIBLE else View.GONE

        // [V4.11.30] 沉浸对话模式: 仅"单页 + 逐字出现关"可用;
        // 条件不满足 => 置灰(不隐藏), 点击弹窗说明开启条件; 已开启则自动关闭
        val immAllowed = (mode == TextTimeline.Mode.PAGE) && !typing
        immersiveAllowed = immAllowed
        binding.switchImmersive.alpha = if (immAllowed) 1.0f else 0.45f
        if (!immAllowed && ImmersiveMode.enabled) {
            ImmersiveMode.reset()
        }
        binding.switchImmersive.isChecked = ImmersiveMode.enabled && immAllowed
        updateQueueButtonLabel()
    }

    /** [V4.11.33] 沉浸模式下"加入队列"按钮改为"一键发送" */
    private fun updateQueueButtonLabel() {
        val b = _binding ?: return
        if (ImmersiveMode.enabled) {
            b.btnAddTextToQueue.setText(R.string.text_send_now)
        } else {
            b.btnAddTextToQueue.setText(R.string.text_add_to_queue)
        }
    }

    /**
     * 逐字延迟标签：把"秒"换算成**每帧毫秒**与**整段时长**（用户填秒，设备侧只认 ms）。
     * 文本非法时由输入框自己报错（`TextInputLayout.error`），这里只显示生效值。
     */
    private fun updateTypingDelayInfo() {
        if (mode == TextTimeline.Mode.PAGE && typing) {
            val chars = GraphemeClusters.count(
                TextSpec.scrollTextOf(binding.etTextContent.text?.toString().orEmpty())
            )
            binding.tvTypingDelayInfo.text = if (DeveloperMode.isEnabled()) {
                getString(
                    R.string.text_typing_delay_info,
                    stayDelayMs,
                    chars,
                    VideoTimeline.formatPlayback(stayDelayMs * chars)
                )
            } else {
                getString(
                    R.string.text_typing_delay_short_fmt,
                    TextTimeline.secondsText(stayDelayMs),
                    chars
                )
            }
        } else {
            binding.tvTypingDelayInfo.text = ""
        }
    }

    /**
     * 速度标签：**把"每帧几个像素"与"固定 20FPS"一起说出来**。
     *
     * 帧率固定之后，"速度"只是"每帧位移"的另一种说法（`速度 = 每帧位移 × 20`）——
     * 用户真正能感知的顺滑度是**每帧位移**，所以两个数都给。
     */
    private fun updateSpeedLabel() {
        binding.tvSpeedValue.text = if (DeveloperMode.isEnabled()) {
            getString(
                R.string.text_speed_fmt,
                speedPxPerSec,
                TextTimeline.stepOf(speedPxPerSec),
                TextTimeline.FRAME_RATE_FPS
            )
        } else {
            getString(R.string.text_speed_short_fmt, speedPxPerSec)
        }
    }

    /**
     * 加粗/斜体：**多选 toggle group**，选中态由控件渲染（与字体格同一套 M3 外观）。
     *
     * 曾经用两个 `MaterialButton.isChecked = ...`：`MaterialButton` 在**非 checkable** 时
     * 对 `isChecked` 是**静默忽略**的 —— 于是按钮既没有开/关外观，按下去也看不出变化
     * （用户报障"加粗与斜体只有控件的框"）。改成 toggle group 后这个坑不存在。
     */
    private fun applyBoldItalicButtons() {
        val group = binding.toggleFontStyle
        if (bold) group.check(R.id.btnBold) else group.uncheck(R.id.btnBold)
        if (italic) group.check(R.id.btnItalic) else group.uncheck(R.id.btnItalic)
    }

    /** 滚动模式最多 1000 字：**按字素簇算**，超了就地截断并提示（不让用户打完才发现） */
    private fun limitScrollLength(text: String) {
        if (mode != TextTimeline.Mode.SCROLL || TextTimeline.checkScrollText(text) != TextTimeline.Reject.TOO_LONG) {
            return
        }
        val clusters = GraphemeClusters.split(text)
        val kept = clusters.take(TextTimeline.MAX_SCROLL_CHARS).joinToString("")
        binding.etTextContent.setText(kept)
        binding.etTextContent.setSelection(kept.length)
        binding.tvTextNote.text = getString(R.string.text_note_too_long, TextTimeline.MAX_SCROLL_CHARS)
    }

    // ══════════════════════════════════════════════════════════════════════
    // 规格 → 计划 → 预估（IO）
    // ══════════════════════════════════════════════════════════════════════

    private fun currentSpec(): TextSpec = TextSpec(
        text = binding.etTextContent.text?.toString().orEmpty(),
        mode = mode,
        fontSizePx = fontSizePx,
        textColorArgb = textColor,
        backgroundArgb = bgColor,
        bold = bold,
        italic = italic,
        fontFamily = fontFamily,
        align = TextAlign.CENTER,
        direction = direction,
        speedPxPerSec = speedPxPerSec,
        seamless = seamless,
        typing = typing,
        stayDelayMs = stayDelayMs,
        // 表示法**不暴露给用户**：由 TextSpec.autoFormat() 一处决定（固件支持 kind=4 就压缩，
        // 否则用原样 4:2:0 —— 现在固件还没有 V3 解码器，所以生成出来的文件是真能发的）
        format = TextSpec.autoFormat()
    )

    /**
     * **两段式刷新**（V5.0.2）：先出预览，再后台补"帧数实测"。
     *
     * 旧写法的致命处：每次改动都同步等 `measureCompressedFloorBytes`（最粗档头段+中段各一个 GOP，
     * 真机 ~5-6 秒）⇒ 预览要等实测完才铺图（用户报障"改字号/改文字卡几秒"）。
     * 实测只影响**帧数/每帧时长/体积提示**，不影响第一帧像素 ⇒ 拆成两段：
     *
     * ```
     * 改动 ─► 防抖 100ms ─► 快速准备（建渲染器 + 无实测计划，~30ms）─► 立刻铺第一帧
     *                                │
     *                                └─ 用户停手 300ms 后 ─► 后台实测（可取消）─► 重算计划/提示
     * ```
     *
     * 取消：连续改动会 `cancel` 上一个协程；实测内部带 [CuFileGenerator.RunGuard]（帧边界检查），
     * 回到主线程后再验一次代际 —— 过期结果连渲染器一起丢掉（不会乱序铺旧预览）。
     */
    private fun scheduleRefresh() {
        if (_binding == null) return
        val runner = refreshRunner ?: return
        requestedAtMs = SystemClock.uptimeMillis()
        TextPerf.log(
            "refresh.request", "mode" to mode,
            "len" to (binding.etTextContent.text?.length ?: 0),
            "font" to fontSizePx, "speed" to speedPxPerSec
        )
        refreshGen = runner.submit { gen -> refresh(gen) }
    }

    /** 一次刷新的完整流程（在 [CoalescingRunner] 的协程里跑：已过防抖、过期即被取消） */
    private suspend fun refresh(gen: Int) {
        val wokeAt = SystemClock.uptimeMillis()
        val spec = currentSpec()
        val tier = viewModel.genTier.value ?: BLEConstants.GenTier.DEFAULT
        // 缓存命中的规格直接把实测值喂给快速路径 ⇒ 连"更新中"都不用显示
        val key = textProbeKey(spec, tier)
        val cachedFloor = TextProbeCache.shared.get(key)
        val prepareStartedAt = SystemClock.uptimeMillis()
        val fast = withContext(Dispatchers.IO) {
            prepare(
                spec = spec, tier = tier, guard = CuFileGenerator.RunGuard { isActive },
                gen = gen, deferProbe = true, floorOverride = cachedFloor
            )
        }
        val preparedAt = SystemClock.uptimeMillis()
        TextPerf.log(
            "refresh.prepare", "gen" to gen, "cached" to (cachedFloor != null),
            "debounceMs" to (wokeAt - requestedAtMs),
            "ioMs" to (preparedAt - prepareStartedAt),
            "frames" to (fast?.frames ?: -1), "delayMs" to (fast?.delayMs ?: -1),
            "needsProbe" to (fast?.needsProbe ?: false)
        )
        if (_binding == null || !coroutineContext.isActive || refreshRunner?.isCurrent(gen) != true) {
            fast?.renderer?.close()
            TextPerf.log("refresh.stale", "gen" to gen)
            return
        }
        applyPrepared(fast)
        TextPerf.log(
            "refresh.apply", "gen" to gen,
            "sinceRequestMs" to (SystemClock.uptimeMillis() - requestedAtMs)
        )
        if (fast == null || !fast.needsProbe) return

        // ── 第二段：等用户停手，再跑重活（实测 ~5-6s，可被下一次改动取消）──
        delay(PROBE_DELAY_MS)
        if (_binding == null || !coroutineContext.isActive || refreshRunner?.isCurrent(gen) != true) return
        val probeStartedAt = SystemClock.uptimeMillis()
        val floor = withContext(Dispatchers.IO) {
            // ⚠ 用一个**独立的**渲染器做实测：界面上的渲染器正被 tick 逐帧使用，
            // 两个线程同时用它 = 数据竞争（画面混帧/崩）。实测渲染器用完就关。
            val probeRenderer = TextRenderer(spec)
            try {
                planOf(
                    spec = spec, tier = tier, r = probeRenderer,
                    guard = CuFileGenerator.RunGuard { isActive },
                    gen = gen, deferProbe = false, floorOverride = null
                ).probeFloorBytes
            } finally {
                probeRenderer.close()
            }
        }
        val probedAt = SystemClock.uptimeMillis()
        TextPerf.log(
            "probe.done", "gen" to gen, "ms" to (probedAt - probeStartedAt),
            "floorBytes" to (floor ?: -1),
            "sinceRequestMs" to (probedAt - requestedAtMs)
        )
        if (_binding == null || !coroutineContext.isActive || refreshRunner?.isCurrent(gen) != true) {
            TextPerf.log("probe.stale", "gen" to gen)
            return
        }
        if (floor == null || floor <= 0) {
            // 生成进行中等原因没法实测 ⇒ 停在兜底计划上，别把"更新中"永远挂着
            probePending = false
            prepared?.let { updatePreviewHint(it) }
            return
        }
        TextProbeCache.shared.put(key, floor)
        val live = renderer ?: return
        // 用**界面正在用的**渲染器重算计划（不新建、不重新渲染）⇒ 画面连续、只换数字
        val refined = planOf(
            spec = spec, tier = tier, r = live,
            guard = CuFileGenerator.RunGuard { true },
            gen = gen, deferProbe = false, floorOverride = floor
        )
        applyRefined(refined)
    }

    /**
     * 建渲染器并出计划（IO 线程）。
     *
     * @param deferProbe true = 两段式刷新的**第一段**：多帧压缩档先不实测（用缓存或兜底地板），
     *   先让预览出图；false = 允许实测（第二段补测 / 单帧模式）
     * @param floorOverride 已知实测地板（探针缓存命中 / 第二段补测）
     */
    private fun prepare(
        spec: TextSpec,
        tier: BLEConstants.GenTier,
        guard: CuFileGenerator.RunGuard,
        gen: Int,
        deferProbe: Boolean,
        floorOverride: Int?
    ): Prepared? {
        if (spec.text.isBlank()) return null
        val renderStartedAt = SystemClock.uptimeMillis()
        val r = TextRenderer(spec)
        val rendererMs = SystemClock.uptimeMillis() - renderStartedAt
        return try {
            val p = planOf(spec, tier, r, guard, gen, deferProbe, floorOverride)
            TextPerf.log(
                "prepare.done", "gen" to gen, "rendererMs" to rendererMs,
                "frames" to p.frames, "delay" to p.delayMs,
                "needsProbe" to p.needsProbe, "floor" to (p.probeFloorBytes ?: -1)
            )
            p
        } catch (t: Throwable) {
            r.close()
            throw t
        }
    }

    /**
     * 规格 + **既有渲染器** → 计划（第二段补测后要用界面正在用的那一份重算，所以不能在这里新建）。
     *
     * `deferProbe` 只决定"多帧压缩档这次要不要实测"：
     *  · 第一段：`deferProbe=true` ⇒ 不测，用 [floorOverride]（缓存）或兜底值；
     *  · 第二段：`deferProbe=false` ⇒ 允许测（调用方传 `floorOverride=null` 让它测）。
     * 单页普通模式只有 1 帧（约 10ms），**永远同步测**，不参与延后。
     */
    private fun planOf(
        spec: TextSpec,
        tier: BLEConstants.GenTier,
        r: TextRenderer,
        guard: CuFileGenerator.RunGuard,
        gen: Int,
        deferProbe: Boolean,
        floorOverride: Int?
    ): Prepared {
        val reject = if (spec.mode == TextTimeline.Mode.SCROLL) {
            TextTimeline.checkScrollText(spec.text)
        } else {
            null
        }
        if (reject != null) return Prepared(
            r, 0, TextTimeline.FRAME_DELAY_MS, 0L, 0L, 1, spec.speedPxPerSec, emptyList(), null,
            TextTimeline.PageCapacity(0, 0, 0), null, reject, tier = tier
        )
        // ⚠ **生成进行中不做探针**：探针要真编几十帧（最粗档地板实测 = 头段 + 中段各一个 GOP），
        // 而"在图片页生成时划到文字页"正是最容易撞上的时刻 —— 预览只是估算，用兜底地板即可；
        // 正式生成的帧数上限在生成入口里自己会实测（那里不抢）。
        // 这条与 `TextRenderer` 的私有平面缓冲一起，保证预览与后台生成**互不干扰**
        // （真机报障："生成时划到文字页会打断生成"）。
        val generating = GenerationController.isRunning()
        val needsProbe = deferProbe && TextProbePolicy.needsDeferredProbe(
            format = spec.format,
            mode = spec.mode,
            typing = spec.typing,
            cachedFloorBytes = floorOverride,
            generating = generating
        )
        // 第一段（needsProbe=true）绝不能偷偷实测 —— 那是用户报障的 5-6 秒卡顿来源
        val probe = floorOverride == null && !generating && !needsProbe
        val cacheable = spec.mode == TextTimeline.Mode.SCROLL || spec.typing
        if (spec.mode == TextTimeline.Mode.PAGE) {
            val fitStartedAt = SystemClock.uptimeMillis()
            val fit = TextTimeline.fitPage(spec.text, r.measurer(), spec.fontSizePx, spec.fontSizePx)
            val frames = if (spec.typing) GraphemeClusters.count(spec.text) else 1
            val stay = CuFileGenerator.imageStayDelayMs(spec.stayDelayMs)
            // 帧数由内容定（1 帧或字数）⇒ 容量只用来判断"装不装得下"（逐字模式会用到）
            val pb = pageBudget(r, frames, tier, spec.format, probe, guard, floorOverride)
            TextPerf.log(
                "prepare.page", "gen" to gen,
                "planMs" to (SystemClock.uptimeMillis() - fitStartedAt),
                "probe" to probe, "frames" to frames, "font" to spec.fontSizePx
            )
            return Prepared(
                tier = tier,
                renderer = r,
                frames = frames,
                delayMs = stay,
                totalMs = frames * stay,
                estimatedBytes = TextTimeline.estimateBytesFor(pb.budget, frames),
                stepPx = 1,
                speedPxPerSec = spec.speedPxPerSec,
                notes = emptyList(),
                pageFit = fit,
                capacity = r.capacityHint(),
                budget = pb.budget,
                reject = null,
                needsProbe = needsProbe,
                probeFloorBytes = if (probe && cacheable && frames > 1) pb.floorBytes else null
            )
        }
        // 滚动：实测每帧地板 → 帧数上限 → 计划（与生成本体**同一个** `planScroll`）
        val planStartedAt = SystemClock.uptimeMillis()
        val bundle = planScroll(r, spec, tier, probe, guard, floorOverride)
        val plan = bundle.plan
        TextPerf.log(
            "prepare.scroll", "gen" to gen,
            "planMs" to (SystemClock.uptimeMillis() - planStartedAt),
            "probe" to probe, "frames" to plan.frames, "delay" to plan.delayMs,
            "travel" to plan.travelPx, "len" to spec.text.length
        )
        return Prepared(
            tier = tier,
            renderer = r,
            frames = plan.frames,
            delayMs = plan.delayMs,
            totalMs = plan.totalMs,
            estimatedBytes = plan.estimatedBytes,
            stepPx = plan.stepPx,
            speedPxPerSec = plan.speedPxPerSec,
            notes = plan.notes,
            pageFit = null,
            capacity = r.capacityHint(),
            budget = bundle.budget,
            reject = null,
            requestedSpeedPxPerSec = plan.requestedSpeedPxPerSec,
            fpsX10 = plan.fpsX10,
            needsProbe = needsProbe,
            probeFloorBytes = if (probe) bundle.floorBytes else null
        )
    }

    private fun applyPrepared(p: Prepared?) {
        val old = renderer
        renderer = p?.renderer
        if (old !== p?.renderer) old?.close()
        prepared = p
        previewIndex = 0
        handler.removeCallbacks(tick)
        probePending = p?.needsProbe == true
        if (p == null) {
            binding.tvTextEstimate.text = ""
            binding.tvTextNote.text = getString(R.string.text_note_empty)
            binding.imageTextPreview.setImageDrawable(null)
            binding.tvTextPreviewHint.text = ""
            return
        }
        binding.tvTextEstimate.text = estimateText(p)
        binding.tvTextNote.text = notesOf(p)
        persistSpec()               // 规格落盘（退出再进来要能恢复模式/方向/字号/颜色）
        // p==null 时清过 drawable；这里把预览位图挂回去（正常路径只挂一次，之后靠 invalidate 重画）
        if (binding.imageTextPreview.drawable == null) {
            binding.imageTextPreview.setImageBitmap(previewBitmap)
        }
        // 立刻画第一帧；tick 末尾按 playing（用户按过暂停与否）决定是否续播
        tickDueAtMs = SystemClock.uptimeMillis()
        tickCount = 0
        firstFramePending = true
        firstFrameGen = refreshGen
        firstFrameRequestedAtMs = requestedAtMs
        handler.post(tick)
    }

    /**
     * **第二段结果落地**：只换计划（帧数/每帧时长/预估/提示），**不换渲染器、不重播**。
     *
     * 画面与第一段逐像素相同（同一个渲染器、同一份 spec），用户看到的是数字变准，
     * 而不是预览跳回第 0 帧重来。
     */
    private fun applyRefined(refined: Prepared) {
        if (_binding == null) return
        // 陈旧结果（渲染器已被新一轮替换）直接丢弃 —— 绝不 close 当前渲染器
        if (renderer !== refined.renderer) return
        prepared = refined
        probePending = false
        binding.tvTextEstimate.text = estimateText(refined)
        binding.tvTextNote.text = notesOf(refined)
        updatePreviewHint(refined)
        TextPerf.log(
            "probe.applied", "gen" to refreshGen,
            "frames" to refined.frames, "delayMs" to refined.delayMs,
            "sinceRequestMs" to (SystemClock.uptimeMillis() - requestedAtMs)
        )
    }

    /** 预估行（B2c）：普通模式只给"停留/一趟时长"，px/FPS/帧数/KB 只在开发者模式 */
    private fun estimateText(p: Prepared): String {
        val dev = DeveloperMode.isEnabled()
        if (p.pageFit != null) {
            return if (dev) {
                getString(
                    R.string.text_estimate_page_fmt,
                    p.frames,
                    VideoTimeline.formatPlayback(p.totalMs),
                    p.capacity.approxChars
                )
            } else {
                getString(
                    R.string.text_estimate_page_short_fmt,
                    VideoTimeline.formatPlayback(p.totalMs),
                    p.capacity.approxChars
                )
            }
        }
        return if (dev) {
            // 滚动：帧数 · 每帧位移 · **实际**帧率（= 1000 ÷ 每帧时长，二者必须一起变）· 一趟时长 · 体积
            getString(
                R.string.text_estimate_scroll_fmt,
                p.frames,
                p.stepPx,
                fpsText(p.fpsX10),
                p.delayMs,
                VideoTimeline.formatPlayback(p.totalMs),
                formatBytes(p.estimatedBytes)
            )
        } else {
            getString(
                R.string.text_estimate_scroll_short_fmt,
                p.frames,
                VideoTimeline.formatPlayback(p.totalMs)
            )
        }
    }

    /**
     * 把计划的**枚举提示**翻译成中文/英文文案（枚举在这里落地，纯算术层不碰文案）。
     *
     * B2c：普通模式只给"结论 + 动作"（≤20 字/句）；`FPS/ms/KB/kind/4:2:0/帧上限` 等
     * 技术原文只在开发者模式输出。两套文案都不删，切换开关即时重渲染（见 onViewCreated）。
     */
    private fun notesOf(p: Prepared): String {
        val dev = DeveloperMode.isEnabled()
        val lines = ArrayList<String>(4)
        p.pageFit?.let {
            // 屏幕高度由常量给（不许在文案里写死 240 —— 改屏就是改这里）
            if (!it.fits) {
                lines.add(
                    if (dev) {
                        getString(R.string.text_note_overflow, it.lines, it.heightPx, TextTimeline.SCREEN_PX)
                    } else {
                        getString(R.string.text_note_overflow_short)
                    }
                )
            }
        }
        if (TextTimeline.Note.FPS_LOWERED in p.notes && p.budget != null) {
            if (dev) {
                // "换 32M 档可到 N 帧"只在**当前不是 32M 档**时才有意义 —— 否则是自己跟自己比
                // （32M 档下的实测上限本来就小于条数上限，写成"换 32M 档可到同一个数"会让人以为没生效）。
                // 档位取 `p.tier`（产生这份计划的档位），不是"现在开关在哪一档"。
                val upgrade32M = if (p.tier == BLEConstants.GenTier.TIER_32M) {
                    ""
                } else {
                    getString(
                        R.string.text_advice_upgrade_32m,
                        TextTimeline.frameBudget(
                            BLEConstants.GenTier.TIER_32M, p.budget.perFrameBytes, compressed = true
                        ).maxFrames
                    )
                }
                // 容量装不下所需帧数 ⇒ **降帧率**（每帧停更久），速度不变。界面必须报出实际 FPS 与
                // 每帧时长，并说清这是**实测**上限（换 32M 档是回到 20FPS 的唯一一条路）。
                // 上限是被谁卡的，说法不一样：
                //   · 压缩档（文字常态）：按 `qscale=255` 的实测地板折算 ⇒ 报条数、每帧 KB、32M 档能到多少；
                //   · 原样格式：每条记录是格式常量 ⇒ 报"最多 N 帧（原样 4:2:0 …）"并点名档位条数上限。
                val fps = fpsText(p.fpsX10)
                lines.add(
                    when (p.budget.limit) {
                        TextTimeline.Limit.CAPACITY_SLOTS ->
                            getString(R.string.text_note_fps_lowered, p.frames, fps, p.delayMs, upgrade32M)

                        TextTimeline.Limit.COMPRESSED_BYTES ->
                            getString(
                                R.string.text_note_v3_limited,
                                p.frames,
                                TextTimeline.perFrameKbText(p.budget.perFrameBytes),
                                fps,
                                p.delayMs,
                                upgrade32M
                            )

                        TextTimeline.Limit.BYTE_BUDGET ->
                            getString(
                                R.string.text_note_byte_limited,
                                p.frames, fps, p.delayMs, p.budget.tierCapacitySlots
                            )
                    }
                )
            } else {
                // 普通模式：一句结论 + 一条可执行建议；数字/单位/编码明细全部下沉
                val shortRes = when (p.budget.limit) {
                    TextTimeline.Limit.CAPACITY_SLOTS -> R.string.text_note_fps_lowered_short
                    TextTimeline.Limit.COMPRESSED_BYTES -> R.string.text_note_v3_limited_short
                    TextTimeline.Limit.BYTE_BUDGET -> R.string.text_note_byte_limited_short
                }
                lines.add(
                    if (shortRes == R.string.text_note_fps_lowered_short) {
                        getString(shortRes, p.frames)
                    } else {
                        getString(shortRes)
                    }
                )
                if (p.tier != BLEConstants.GenTier.TIER_32M) {
                    lines.add(getString(R.string.text_advice_upgrade_32m_short))
                }
            }
        }
        // 逐字模式：帧数 = 字数 ⇒ 装不下只能**删字或换档**（没有"降帧率"这条路）——
        // 必须在生成前就说清楚，否则用户点生成才看到"超出容量"
        if (p.pageFit != null && p.budget != null && p.frames > p.budget.maxFrames) {
            if (dev) {
                // 逐字模式装不下只能删字；能不能"换档解决"取决于当前档位（32M 档下换档这条路不存在）
                val advice = if (p.tier == BLEConstants.GenTier.TIER_32M) {
                    getString(R.string.text_advice_typing_top)
                } else {
                    getString(
                        R.string.text_advice_typing_switch,
                        TextTimeline.frameBudget(
                            BLEConstants.GenTier.TIER_32M, p.budget.perFrameBytes, compressed = true
                        ).maxFrames
                    )
                }
                lines.add(
                    getString(
                        R.string.text_note_typing_limited,
                        p.frames, p.budget.maxFrames, TextTimeline.perFrameKbText(p.budget.perFrameBytes),
                        advice
                    )
                )
            } else {
                lines.add(getString(R.string.text_note_typing_short))
                lines.add(
                    getString(
                        if (p.tier == BLEConstants.GenTier.TIER_32M) {
                            R.string.text_advice_typing_top_short
                        } else {
                            R.string.text_advice_typing_switch_short
                        }
                    )
                )
            }
        }
        if (TextTimeline.Note.SINGLE_PASS in p.notes) {
            lines.add(
                getString(
                    if (dev) R.string.text_note_single_pass else R.string.text_note_single_pass_short
                )
            )
        }
        val compressed = specFormatIsCompressed()
        lines.add(
            getString(
                when {
                    dev && compressed -> R.string.text_note_auto_v3
                    dev -> R.string.text_note_auto_420
                    compressed -> R.string.text_note_auto_v3_short
                    else -> R.string.text_note_auto_420_short
                }
            )
        )
        return lines.joinToString("\n")
    }

    /** 当前自动选中的表示法是不是压缩档（文案与生成必须同源，直接问同一个函数） */
    private fun specFormatIsCompressed(): Boolean = TextSpec.autoFormat() == TextFormat.V3_COMPRESSED

    private fun formatBytes(bytes: Long): String =
        if (bytes >= 1024L * 1024L) "%.1fMB".format(bytes / 1048576.0) else "%dKB".format(bytes / 1024)

    /** 帧率文案（一位小数）：**与每帧时长同源**（`fpsX10` 由 `1000 ÷ delay` 算出） */
    private fun fpsText(fpsX10: Int): String = "%.1f".format(fpsX10 / 10.0)

    private fun previewFrames(p: Prepared): Int =
        p.frames.coerceAtMost(PREVIEW_MAX_FRAMES).coerceAtLeast(1)

    // ══════════════════════════════════════════════════════════════════════
    // 预设（**用户自定义**：没有内置语句，点"存为预设"攒自己的）与色板
    // ══════════════════════════════════════════════════════════════════════

    private fun buildPresetRow() {
        val row = binding.layoutPresets
        row.removeAllViews()
        val presets = prefs.loadTextPresets()
        binding.tvPresetHint.text = if (presets.isEmpty()) {
            getString(R.string.text_preset_hint)
        } else {
            getString(R.string.text_preset_count, presets.size)
        }
        presets.forEach { preset ->
            val btn = com.google.android.material.button.MaterialButton(
                requireContext(), null, com.google.android.material.R.attr.materialButtonOutlinedStyle
            )
            btn.text = preset
            btn.textSize = 12f
            btn.minWidth = 0
            btn.setPadding(dp(18), 0, dp(18), 0)
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, dp(36)
            )
            lp.marginEnd = dp(6)
            btn.layoutParams = lp
            // 点 = 填进输入框；**长按 = 删除**（用户口径: 预设是用户自己攒的，就得能自己删）
            btn.setOnClickListener {
                binding.etTextContent.setText(preset)
                binding.etTextContent.setSelection(preset.length)
                binding.tvPresetHint.text = getString(R.string.text_preset_count, prefs.loadTextPresets().size)
            }
            btn.setOnLongClickListener {
                prefs.saveTextPresets(prefs.loadTextPresets() - preset)
                buildPresetRow()
                binding.tvPresetHint.text = getString(R.string.text_preset_deleted)
                true
            }
            row.addView(btn)
        }
    }

    private fun buildColorRow(
        row: LinearLayout,
        palette: IntArray,
        initial: Int,
        onPick: (Int) -> Unit
    ) {
        row.removeAllViews()
        val swatches = ArrayList<View>(palette.size)
        palette.forEach { color ->
            val v = View(requireContext())
            val size = dp(26)
            val lp = LinearLayout.LayoutParams(size, size)
            lp.marginEnd = dp(6)
            v.layoutParams = lp
            v.background = swatchDrawable(color, selected = color == initial)
            v.setOnClickListener {
                swatches.forEachIndexed { i, s ->
                    s.background = swatchDrawable(palette[i], selected = palette[i] == color)
                }
                onPick(color)
            }
            swatches.add(v)
            row.addView(v)
        }
    }

    private fun swatchDrawable(color: Int, selected: Boolean): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(color)
            setStroke(
                dp(if (selected) 3 else 1),
                ContextCompat.getColor(
                    requireContext(),
                    if (selected) android.R.color.holo_blue_light else android.R.color.darker_gray
                )
            )
        }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt().coerceAtLeast(1)

    private companion object {
        /**
         * 预览刷新的防抖：**只合并"连续改动"**（拖滑杆/连打字），不承担"等用户停手"的职责。
         * 越短预览越跟手；100ms 足以把 20FPS 拖拽产生的十几次变化收成一次。
         */
        const val PREVIEW_DEBOUNCE_MS = 100L

        /**
         * 预览出图后，**再等多久**才启动"帧数实测"（最粗档头段+中段各一个 GOP，真机 ~5-6s）。
         * 用户还在连续调参时，这个窗口会被下一次改动直接取消 ⇒ 不会跑无谓的重活。
         */
        const val PROBE_DELAY_MS = 300L

        /** 诊断阈值：单帧渲染+铺图超过它就算"慢帧"（20FPS 的预算是 50ms） */
        const val SLOW_TICK_MS = 25L

        /** 预览最多播前 N 帧（32M 档上限可到数千帧；预览不是"过一遍全文"，够看清效果即可） */
        const val PREVIEW_MAX_FRAMES = 600

        val TEXT_PALETTE = intArrayOf(
            TextSpec.WHITE, 0xFFFF5252.toInt(), 0xFFFFD740.toInt(), 0xFF69F0AE.toInt(),
            0xFF40C4FF.toInt(), 0xFFE040FB.toInt(), 0xFFFFAB40.toInt(), 0xFFB0BEC5.toInt()
        )

        val BG_PALETTE = intArrayOf(
            TextSpec.BLACK, 0xFF102027.toInt(), 0xFF1A237E.toInt(), 0xFF1B5E20.toInt(),
            0xFF4E342E.toInt(), 0xFF37474F.toInt(), 0xFFFFFFFF.toInt(), 0xFF7B1FA2.toInt()
        )
    }
}
