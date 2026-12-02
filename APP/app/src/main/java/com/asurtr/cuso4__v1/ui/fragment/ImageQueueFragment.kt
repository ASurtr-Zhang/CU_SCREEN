package com.asurtr.cuso4__v1.ui.fragment

import android.app.AlertDialog
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.fragment.app.activityViewModels
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.ItemTouchHelper
import com.asurtr.cuso4__v1.CUSO4Application
import com.asurtr.cuso4__v1.R
import com.asurtr.cuso4__v1.ble.BLEConstants
import com.asurtr.cuso4__v1.ble.FileTransferManager
import com.asurtr.cuso4__v1.databinding.FragmentImageQueueBinding
import com.asurtr.cuso4__v1.ui.adapter.ImageQueueAdapter
import com.asurtr.cuso4__v1.util.CuExportName
import com.asurtr.cuso4__v1.util.DeveloperMode
import com.asurtr.cuso4__v1.util.ImageProcessor
import com.asurtr.cuso4__v1.util.PowerGuard
import com.asurtr.cuso4__v1.ble.ImmersiveMode
import com.asurtr.cuso4__v1.ble.ProtocolHelper
import com.asurtr.cuso4__v1.viewmodel.ImageQueueViewModel

/**
 * 图片 Tab: 队列管理 / 档位与倍速 / 生成 / 导入导出 / 发送与传输状态。
 * 只做 UI 事件转发与状态渲染, 所有业务规则都在 [ImageQueueViewModel]。
 */
class ImageQueueFragment : Fragment() {

    private var _binding: FragmentImageQueueBinding? = null
    private val binding get() = _binding!!
    /**
     * ⚠ **必须是 Activity 作用域**（`activityViewModels`），不能是 `by viewModels()`。
     *
     * 「图片」页与「文字」页操作的是**同一条队列**：文字页 `addTextItem()` 写进去的项，
     * 只有两个页面拿到**同一个 ViewModel 实例**时才会出现在队列里。以前这里是 Fragment 作用域
     * ⇒ 两个实例各有一份 `_queue`，于是"加了文字，图片页什么都没有"（用户报障"加入队列仍未生效"）。
     * 顺带的好处：Fragment 被 `FragmentStateAdapter` 回收重建（滑远/转屏）时队列与生成状态不再重来。
     */
    private val viewModel: ImageQueueViewModel by activityViewModels()

    /** E15: COMPLETED 后读一次 0x27，确认设备真的在播放（不是空转/暂停）。 */
    private var awaitingPlaybackCheck = false
    private val playbackCheckHandler = Handler(Looper.getMainLooper())
    private val playbackCheckTimeout = Runnable {
        if (awaitingPlaybackCheck) finishPlaybackCheck(playing = false)
    }

    private lateinit var adapter: ImageQueueAdapter

    /** 用户点了视频预览但首帧还在异步解码: 记住是哪一项, 图来了自动弹出（`-1` = 没有在等） */
    private var pendingPreviewPosition = -1
    private var pendingPreviewUri: android.net.Uri? = null

    /** P4/B2f: 当前是否可点"一键调整"（装不下且能算出可行裁剪）；false = 隐藏 */
    private var autoAdjustAvailable = false

    /** V4.9.17: 本次进入页面是否已经问过"关掉电池优化"（同一个页面只打扰一次） */
    private var batteryAsked = false

    /** B2b：状态行当前那条普通结论 + 与它成对的技术明细（明细只给开发者模式） */
    private var lastShownMessage = ""
    private var lastDetail: ImageQueueViewModel.MessageDetail? = null

    /**
     * P4: 通知权限（13+）。**被拒也照样生成** —— 只是没有通知（前台服务仍在跑）,
     * 所以这里只是"顺手要一下", 不把它当生成的前置条件。
     */
    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (!granted) {
            Toast.makeText(requireContext(), getString(R.string.gen_notification_text), Toast.LENGTH_SHORT).show()
        }
    }

    private val imagePickerLauncher = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        if (uris.isNotEmpty()) viewModel.addImages(uris)
    }

    private val gifPickerLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri -> uri?.let { viewModel.addGif(it) } }

    /** MP4 选择器（SAF: 中文文件名/任意路径都由系统 URI 承担, 我们只拿 content://） */
    private val videoPickerLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri -> uri?.let { viewModel.addVideo(it) } }

    private val importCuLauncher = registerForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri -> uri?.let { viewModel.importCuFile(it) } }

    private val exportCuLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream")
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        // BUG 修复（2026-11-11，真机：导出 → 保存到「下载」后误报「必须以 .cu 结尾」）：
        //   CreateDocument 的返回 Uri 最后一段是 provider 的 **documentId**（下载 provider 为
        //   `msf:1794329238868`），不是用户输入的文件名 ⇒ 旧写法 `uri.lastPathSegment.endsWith(".cu")`
        //   在「下载」落点 100% 误判（SAF 已建出 0 字节空文件，App 却拒绝写入）。
        //   真实文件名必须查 OpenableColumns.DISPLAY_NAME（见 [queryDisplayName]），判定口径在
        //   [CuExportName]（纯函数，单测 CuExportNameTest 钉住）。
        val displayName = queryDisplayName(uri)
        if (!CuExportName.isAllowed(displayName, uri.lastPathSegment)) {
            Toast.makeText(requireContext(), getString(R.string.export_cu_extension), Toast.LENGTH_SHORT).show()
            return@registerForActivityResult
        }
        viewModel.exportCuFile(uri)
    }

    /**
     * 查 SAF 目标文档的**真实文件名**（`OpenableColumns.DISPLAY_NAME`）。
     *
     * provider 不支持/查询异常时返回 null（由 [CuExportName] 决定回退口径）。
     */
    private fun queryDisplayName(uri: Uri): String? = runCatching {
        requireContext().contentResolver.query(
            uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null
        )?.use { cursor ->
            val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (index >= 0 && cursor.moveToFirst()) cursor.getString(index) else null
        }
    }.getOrNull()

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?
    ): View {
        _binding = FragmentImageQueueBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        val app = requireActivity().application as CUSO4Application
        viewModel.initFileTransferManager(app.fileTransferManager)

        adapter = ImageQueueAdapter(
            context = requireContext(),
            onDeleteClick = { position -> viewModel.removeItem(position) },
            onDelayChanged = { position, delayMs -> viewModel.updateDelay(position, delayMs) },
            onTrimChanged = { position, startMs, endMs ->
                viewModel.updateTrim(position, startMs, endMs)
            },
            onItemClick = { position -> showImagePreview(position) },
            videoDurationMsProvider = { viewModel.videoDurationMs() },
            // 视频缩略图**只查缓存**: 绑定路径上不许解码（否则拖滑杆 = 每帧重解一次视频）
            videoThumbnailProvider = { uri, size -> viewModel.cachedVideoFrame(uri, size) },
            onVideoThumbnailMissing = { uri, size -> viewModel.ensureVideoFrame(uri, size) }
        )

        binding.rvImageQueue.layoutManager = GridLayoutManager(requireContext(), 2)
        binding.rvImageQueue.adapter = adapter

        // [V4.11.34] 长按拖动排序 (图片多张时最常用)
        // [V4.11.35] 只允许**上下**拖动排序: 网格里允许左右会让"路过邻列"就立刻对调,
        // 手感很差; 再配合 0.75 的移动阈值(默认 0.5)降低误交换。
        // [V4.11.37] 拖动排序: 网格支持四个方向; 拖动期间**只做本地视觉移动**,
        // 松手时才一次性写入 ViewModel —— 否则 queue LiveData -> submitList 会在拖动中
        // 整表重建, ItemTouchHelper 丢失被拖 ViewHolder(表现为"重合就丢触控")。
        var dragStartPos = -1
        var dragEndPos = -1
        val dragCallback = object : ItemTouchHelper.SimpleCallback(
            ItemTouchHelper.UP or ItemTouchHelper.DOWN or ItemTouchHelper.LEFT or ItemTouchHelper.RIGHT, 0
        ) {
            override fun onMove(
                recyclerView: androidx.recyclerview.widget.RecyclerView,
                viewHolder: androidx.recyclerview.widget.RecyclerView.ViewHolder,
                target: androidx.recyclerview.widget.RecyclerView.ViewHolder
            ): Boolean {
                val from = viewHolder.bindingAdapterPosition
                val to = target.bindingAdapterPosition
                if (from == androidx.recyclerview.widget.RecyclerView.NO_POSITION ||
                    to == androidx.recyclerview.widget.RecyclerView.NO_POSITION
                ) return false
                if (dragStartPos < 0) dragStartPos = from
                dragEndPos = to
                adapter.notifyItemMoved(from, to)
                return true
            }

            override fun onSwiped(
                viewHolder: androidx.recyclerview.widget.RecyclerView.ViewHolder,
                direction: Int
            ) = Unit

            override fun clearView(
                recyclerView: androidx.recyclerview.widget.RecyclerView,
                viewHolder: androidx.recyclerview.widget.RecyclerView.ViewHolder
            ) {
                super.clearView(recyclerView, viewHolder)
                if (dragStartPos >= 0 && dragEndPos >= 0 && dragStartPos != dragEndPos) {
                    viewModel.moveItem(dragStartPos, dragEndPos)
                }
                dragStartPos = -1
                dragEndPos = -1
            }

            override fun isLongPressDragEnabled(): Boolean = true
        }
        ItemTouchHelper(dragCallback).attachToRecyclerView(binding.rvImageQueue)

        setupActions()
        setupCollapsibleAdvanced()
        setupGenTier(app)
        setupSpeedSlider()
        setupObservers()
    }

    // ── 按钮 ──

    /** [V4.11.35] 队列固定 2 列: 文字/GIF/视频/图片都用正常大小(不拉扁); 条目加宽以完整显示延时输入框 */
    private fun applyQueueSpan(items: List<ImageQueueViewModel.QueueItem>) {
        val lm = binding.rvImageQueue.layoutManager as? GridLayoutManager ?: return
        if (lm.spanCount != 2) lm.spanCount = 2
    }

    /** [V4.11.36] A+B: 高级设置折叠(默认收起,状态记忆) + 长文案点开看全文 */
    private fun setupCollapsibleAdvanced() {
        val prefs = requireContext()
            .getSharedPreferences("ui_state", android.content.Context.MODE_PRIVATE)
        var expanded = prefs.getBoolean("image_queue_advanced", false)

        fun render() {
            binding.layoutAdvanced.visibility = if (expanded) View.VISIBLE else View.GONE
            binding.btnToggleAdvanced.setText(
                if (expanded) R.string.advanced_settings_hide else R.string.advanced_settings_show
            )
        }

        binding.btnToggleAdvanced.setOnClickListener {
            expanded = !expanded
            prefs.edit().putBoolean("image_queue_advanced", expanded).apply()
            render()
        }
        render()

        binding.tvBudget.setOnClickListener { showInfoDialog(binding.tvBudget.text) }
        binding.tvImageCapacityNote.setOnClickListener {
            showInfoDialog(binding.tvImageCapacityNote.text)
        }
    }

    private fun showInfoDialog(text: CharSequence) {
        if (text.isBlank()) return
        androidx.appcompat.app.AlertDialog.Builder(requireContext())
            .setTitle(R.string.queue_info_title)
            .setMessage(text)
            .setPositiveButton(R.string.common_confirm, null)
            .show()
    }

    private fun setupActions() {
        binding.btnAddImage.setOnClickListener {
            imagePickerLauncher.launch(arrayOf("image/jpeg", "image/png", "image/webp"))
        }
        binding.btnAddGif.setOnClickListener {
            gifPickerLauncher.launch(arrayOf("image/gif"))
        }
        // MP4: 与 GIF 同一套"定时素材"通路; 取 video/* 让系统选择器把视频都列出来
        binding.btnAddVideo.setOnClickListener {
            videoPickerLauncher.launch(arrayOf("video/*"))
        }
        binding.btnClearAll.setOnClickListener { viewModel.clearAll() }

        // [V4.11.34] 多张图片: 一键设定所有停留时长 (毫秒)
        binding.btnUnifiedDelay.setOnClickListener {
            val images = viewModel.queue.value.orEmpty().filter { it.type == "image" }
            if (images.size < 2) return@setOnClickListener
            val input = android.widget.EditText(requireContext()).apply {
                inputType = android.text.InputType.TYPE_CLASS_NUMBER
                setText(images.first().delayMs.toString())
                setSelection(text.length)
                setPadding(48, 24, 48, 24)
            }
            androidx.appcompat.app.AlertDialog.Builder(requireContext())
                .setTitle(getString(R.string.queue_unified_delay))
                .setMessage(getString(R.string.queue_unified_delay_message, images.size))
                .setView(input)
                .setPositiveButton("应用") { _, _ ->
                    input.text?.toString()?.toLongOrNull()?.let { viewModel.setAllImageDelays(it) }
                }
                .setNegativeButton("取消", null)
                .show()
        }
        binding.btnGenerateCu.setOnClickListener {
            ensureBackgroundAllowed { startGeneration() }
        }
        // P4: 生成中可取消（后台任务也可从通知栏取消）
        binding.btnCancelGenerate.setOnClickListener { viewModel.cancelGenerationFromUi() }
        // P4/B2f: 一键调整（按实测字节**自动裁短** + 倍速 1×；按下才生效，绝不自动改）
        binding.btnSuggest.setOnClickListener {
            if (!autoAdjustAvailable) return@setOnClickListener
            viewModel.applyVideoAutoAdjust()
            // 提示由 ViewModel 统一走 _message 通道（"已裁到 X 秒"/"已设 1.0X"），这里不再重复 Toast
            binding.btnSuggest.visibility = View.GONE
        }

        // [V4.11.30] MVP 调试入口: 长按"发送.cu"切换沉浸对话模式
        binding.btnSendCu.setOnLongClickListener {
            viewModel.immersiveMode = !viewModel.immersiveMode
            Toast.makeText(
                requireContext(),
                getString(
                    if (viewModel.immersiveMode) R.string.immersive_toast_on
                    else R.string.immersive_toast_off
                ),
                Toast.LENGTH_SHORT
            ).show()
            true
        }

        binding.btnSendCu.setOnClickListener {
            if (!isDeviceConnected()) {
                showNotConnected()
                return@setOnClickListener
            }
            if (binding.overlayErase.visibility == View.VISIBLE) {
                Toast.makeText(requireContext(), getString(R.string.erasing), Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            viewModel.sendCuFile()
        }

        binding.btnImportCu.setOnClickListener { importCuLauncher.launch("*/*") }
        binding.btnExportCu.setOnClickListener {
            exportCuLauncher.launch(getString(R.string.export_filename, System.currentTimeMillis()))
        }
        binding.btnCancelTransfer.setOnClickListener { viewModel.cancelTransfer() }
    }

    /** 生成目标 8M / 32M: 决定 .cu 预算与记录数上限 */
    private fun setupGenTier(app: CUSO4Application) {
        binding.toggleGenTier.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            val tier = if (checkedId == R.id.btnTier32M) {
                BLEConstants.GenTier.TIER_32M
            } else {
                BLEConstants.GenTier.TIER_8M
            }
            viewModel.setGenTier(tier)
        }
        viewModel.genTier.observe(viewLifecycleOwner) { tier ->
            val id = if (tier == BLEConstants.GenTier.TIER_32M) R.id.btnTier32M else R.id.btnTier8M
            if (binding.toggleGenTier.checkedButtonId != id) binding.toggleGenTier.check(id)
        }
        viewModel.budgetText.observe(viewLifecycleOwner) { binding.tvBudget.text = it }

        // V4.11.17 **图片模式是否允许压缩档（kind=4）**（用户口径: "仅在图片模式下生效"）:
        //  · 开关本身只写进 ViewModel/prefs —— 它只影响 `generateFromUris`，
        //    定时素材（GIF/MP4）与文字通路的压缩口径各有自己的判据，不受它影响;
        //  · 张数上限说明由 ViewModel 现算（8M/32M × 开关关/开）, 界面只负责显示;
        //  · 整行只在**图片模式**下可见（见 refreshImageCompressRow）。
        binding.switchImageCompress.setOnCheckedChangeListener { _, checked ->
            viewModel.setImageCompress(checked)
        }
        viewModel.imageCompress.observe(viewLifecycleOwner) { on ->
            if (binding.switchImageCompress.isChecked != on) {
                binding.switchImageCompress.isChecked = on
            }
        }
        viewModel.imageCapacityNote.observe(viewLifecycleOwner) { note ->
            binding.tvImageCapacityNote.text = note
        }

        // 新设备连接后的"仅一次"自动切档
        app.autoTierEvent.observe(viewLifecycleOwner) { tier ->
            if (tier != null) {
                viewModel.applyAutoTier(tier)
                Toast.makeText(
                    requireContext(),
                    getString(R.string.tier_auto_switched, tier.label),
                    Toast.LENGTH_SHORT
                ).show()
                app.onAutoTierShown()       // 一次性: 否则切 Tab / 转屏会把这个 Toast 再弹一遍
            }
        }
        viewModel.needRegenerate.observe(viewLifecycleOwner) { need ->
            // 参数改回生成时的取值 ⇒ 文件不再过期, 提示要跟着撤掉(否则会一直挂着"请重新生成")
            if (need) {
                lastShownMessage = getString(R.string.need_regenerate_hint)
                lastDetail = null
                binding.tvLog.text = lastShownMessage
                renderDevDetail()
            } else if (binding.tvLog.text == getString(R.string.need_regenerate_hint)) {
                lastShownMessage = ""
                binding.tvLog.text = ""
                renderDevDetail()
            }
        }
    }

    /**
     * 播放倍速 0.1X–2.0X（动画/视频共用；显示上限 20FPS＝50ms/帧，超过上限丢帧而非拉慢动画）。
     *
     * **两段式**：拖动中只更新"数值 + 预估行"（查表，零 IO、不写队列），**松手才提交**
     * （写队列 + 落盘 + 标记"需重新生成"）。否则一次拖动的几十次事件会逐次重建列表，
     * 而列表重建过去会连带重解视频缩略图 —— 主线程直接卡住。
     */
    private fun setupSpeedSlider() {
        binding.sliderSpeed.addOnChangeListener { _, value, fromUser ->
            val pct = BLEConstants.pctFromSpeed(value)
            binding.tvSpeedValue.text = getString(R.string.speed_value_format, pct / 100f)
            if (fromUser) {
                viewModel.previewSpeed(pct)
                adapter.previewSpeedText(pct)
            }
        }
        binding.sliderSpeed.addOnSliderTouchListener(
            object : com.google.android.material.slider.Slider.OnSliderTouchListener {
                // ★ 拖动期间**不让父容器拦截**（V4.11.15，真机走查查出）：
                //   本页在 ViewPager 里，横向拖动会被它当成"翻页"抢走，滑杆拖到一半页面就切走了。
                //   `requestDisallowInterceptTouchEvent` 会沿父链向上传播，抬手时必须恢复，
                //   否则本页之后所有横向手势（包括正常翻页）都会失灵。
                override fun onStartTrackingTouch(slider: com.google.android.material.slider.Slider) {
                    slider.parent?.requestDisallowInterceptTouchEvent(true)
                }

                override fun onStopTrackingTouch(slider: com.google.android.material.slider.Slider) {
                    slider.parent?.requestDisallowInterceptTouchEvent(false)
                    viewModel.commitSpeed()
                }
            }
        )
        viewModel.speedPct.observe(viewLifecycleOwner) { pct ->
            val v = pct / 100f
            if (kotlin.math.abs(binding.sliderSpeed.value - v) > 0.001f) {
                binding.sliderSpeed.value = v
            }
            binding.tvSpeedValue.text = getString(R.string.speed_value_format, v)
        }
        viewModel.speedNote.observe(viewLifecycleOwner) {
            binding.tvSpeedNote.text = it
            refreshSuggestion()
        }
    }

    // ── 状态渲染 ──

    /**
     * 图片页状态行的技术明细（B2b）。
     *
     * 只有"明细与当前普通结论成对"且开发者模式开启时才显示；否则 `GONE` 并清空文本。
     * 这样普通模式不会出现 magic/结构校验原因/FULL-DELTA/异常类名，也不会残留上一条的明细。
     */
    private fun renderDevDetail() {
        val detail = lastDetail?.takeIf { it.normal == lastShownMessage && it.detail.isNotBlank() }
        val visible = DeveloperMode.isEnabled() && detail != null
        binding.tvDevDetail.isVisible = visible
        binding.tvDevDetail.text = if (visible) detail!!.detail else ""
    }

    private fun setupObservers() {
        viewModel.isProcessing.observe(viewLifecycleOwner) { processing ->
            binding.progressProcessing.visibility = if (processing) View.VISIBLE else View.GONE
        }

        viewModel.queue.observe(viewLifecycleOwner) { items ->
            adapter.submitList(items)
            binding.tvQueueCount.text = getString(R.string.queue_count, items.size)
            // [V4.11.34] 单条目=超大(1列); 多条=2列放宽, 避免停留时长输入框被截断
            applyQueueSpan(items)
            val imageCount = items.count { it.type == "image" }
            binding.btnUnifiedDelay.visibility = if (imageCount >= 2) View.VISIBLE else View.GONE
            refreshSpeedAvailability()
            refreshGenTierAvailability(items)
            refreshImageCompressRow(items)
            refreshSuggestion()
        }

        // 视频帧（缩略图/预览）异步解码完成 ⇒ 局部补图 + 若正在等预览就弹出来
        // （拖动与滑动列表期间不再有任何解码, 这条信号是唯一的"图来了"入口）
        viewModel.videoFrameTick.observe(viewLifecycleOwner) {
            adapter.notifyVideoThumbnail()
            showPendingVideoPreviewIfReady()
        }

        viewModel.isImportedMode.observe(viewLifecycleOwner) { imported ->
            binding.btnAddImage.isEnabled = !imported
            binding.btnAddGif.isEnabled = !imported
            binding.btnAddVideo.isEnabled = !imported
            binding.btnGenerateCu.isEnabled = !imported
            refreshSpeedAvailability()
            refreshImageCompressRow(viewModel.queue.value.orEmpty())
        }

        viewModel.isGenerating.observe(viewLifecycleOwner) { generating ->
            binding.progressGenerate.visibility = if (generating) View.VISIBLE else View.GONE
            binding.tvGeneratePercent.visibility = if (generating) View.VISIBLE else View.GONE
            binding.btnCancelGenerate.visibility = if (generating) View.VISIBLE else View.GONE
            if (!generating) binding.tvGeneratePercent.text = ""
            // 导入模式下"生成"永久禁用, 不受 generating 影响
            if (viewModel.isImportedMode.value != true) {
                binding.btnGenerateCu.isEnabled = !generating
            }
        }

        // 生成进度百分比: 口径在 CuFileGenerator.Progress（压缩通路的趟数事先未知 ⇒
        // 用几何份额, 单调不减且永不越过 100%）, 这里只负责显示。
        viewModel.generationPercent.observe(viewLifecycleOwner) { pct ->
            binding.progressGenerate.isIndeterminate = false
            binding.progressGenerate.progress = pct
            binding.tvGeneratePercent.text = getString(R.string.generate_progress, pct)
        }

        viewModel.generationResult.observe(viewLifecycleOwner) { result ->
            binding.btnExportCu.isEnabled =
                result != null && result.success && result.file != null && result.file.exists()
        }

        viewModel.message.observe(viewLifecycleOwner) { msg ->
            if (msg.isNotEmpty()) {
                lastShownMessage = msg
                Toast.makeText(requireContext(), msg, Toast.LENGTH_SHORT).show()
                binding.tvLog.text = msg
                // 一次性消费: 否则切 Tab / 转屏时 LiveData 会把最后一条又投递一次(同一个 Toast 反复弹)
                viewModel.onMessageShown()
                renderDevDetail()
            }
        }

        // B2b：明细与"当前普通结论"成对显示；普通模式清空，开发者模式回填
        viewModel.messageDetail.observe(viewLifecycleOwner) { detail ->
            lastDetail = detail
            renderDevDetail()
        }
        DeveloperMode.enabled.observe(viewLifecycleOwner) {
            renderDevDetail()
            // 图片张数说明有普通/开发者两套文案，切换后要立即重算
            viewModel.refreshDeveloperVisibility()
        }

        viewModel.transferState.observe(viewLifecycleOwner) { state -> renderTransferState(state) }

        // E15: 传输完成后设备可能仍空转/暂停，不能只凭 COMPLETED 说“播放中”。
        (requireActivity().application as CUSO4Application).bleClient.statusReply
            .observe(viewLifecycleOwner) { data ->
                if (!awaitingPlaybackCheck) return@observe
                val payload = ProtocolHelper.parseFrame(data)?.second ?: return@observe
                val status = ProtocolHelper.parseStatusReply(payload) ?: return@observe
                finishPlaybackCheck(playing = status.status == 1)
            }

        viewModel.transferProgress.observe(viewLifecycleOwner) { progress ->
            binding.progressTransfer.progress = (progress * 100).toInt()
            binding.tvTransferState.text = getString(R.string.transfer_progress, (progress * 100).toInt())
        }

        viewModel.eraseCompleted.observe(viewLifecycleOwner) { completed ->
            if (completed) {
                binding.overlayErase.visibility = View.GONE
                binding.tvTransferState.text = getString(R.string.erase_done_transferring)
            }
        }
    }

    /**
     * 传输状态 → 进度条/擦除遮罩/取消按钮。
     * 除 IDLE 外的所有进行中状态都归到"传输中"分支, 避免新增状态时 UI 无反馈。
     */
    private fun beginPlaybackCheck() {
        awaitingPlaybackCheck = true
        playbackCheckHandler.removeCallbacks(playbackCheckTimeout)
        playbackCheckHandler.postDelayed(playbackCheckTimeout, 2_000L)
        runCatching {
            val app = requireActivity().application as CUSO4Application
            app.bleClient.write(ProtocolHelper.makeQueryStatus())
        }.onFailure { finishPlaybackCheck(playing = false) }
    }

    private fun finishPlaybackCheck(playing: Boolean) {
        if (!awaitingPlaybackCheck) return
        awaitingPlaybackCheck = false
        playbackCheckHandler.removeCallbacks(playbackCheckTimeout)
        binding.tvTransferState.text = getString(
            if (playing) R.string.transfer_complete else R.string.transfer_complete_not_playing
        )
    }

    private fun renderTransferState(state: FileTransferManager.TransferState) {
        when (state) {
            FileTransferManager.TransferState.IDLE -> {
                binding.progressTransfer.visibility = View.GONE
                binding.btnCancelTransfer.isEnabled = false
                binding.overlayErase.visibility = View.GONE
            }
            FileTransferManager.TransferState.WAITING_ERASE_ACK -> {
                binding.overlayErase.visibility = if (ImmersiveMode.hideProgress()) View.GONE else View.VISIBLE
                binding.tvTransferState.text = getString(R.string.waiting_erase_ack)
            }
            FileTransferManager.TransferState.WAITING_ERASE_DONE -> {
                binding.overlayErase.visibility = if (ImmersiveMode.hideProgress()) View.GONE else View.VISIBLE
                binding.tvTransferState.text = getString(R.string.erasing)
            }
            FileTransferManager.TransferState.COMPLETED -> {
                binding.progressTransfer.visibility = View.GONE
                binding.tvTransferState.text = getString(R.string.transfer_complete_checking)
                binding.overlayErase.visibility = View.GONE
                binding.btnCancelTransfer.isEnabled = false
                beginPlaybackCheck()
            }
            FileTransferManager.TransferState.ERROR -> {
                binding.progressTransfer.visibility = View.GONE
                binding.overlayErase.visibility = View.GONE
                binding.btnCancelTransfer.isEnabled = false
            }
            else -> {
                binding.progressTransfer.visibility = if (ImmersiveMode.hideProgress()) View.GONE else View.VISIBLE
                binding.btnCancelTransfer.isEnabled = true
                binding.tvTransferState.text = getString(R.string.transferring)
                binding.overlayErase.visibility = View.GONE
            }
        }
    }

    /**
     * 缩略图点击预览原图 (导入项无图可预览)。
     *
     * **视频首帧不再在主线程解**（4K 解一帧是几百毫秒, 点一下就会 ANR 边缘）:
     * 命中帧缓存就直接弹; 没命中就交给 ViewModel 异步解码, 这里记下"用户在等哪一项",
     * 解码完成后由 [showPendingVideoPreviewIfReady] 自动弹出。
     */
    private fun showImagePreview(position: Int) {
        val item = adapter.getItemAt(position) ?: return
        if (item.type == "imported") {
            Toast.makeText(requireContext(), getString(R.string.imported_no_preview), Toast.LENGTH_SHORT).show()
            return
        }
        if (item.type == "video") {
            val size = BLEConstants.CU_FRAME_WIDTH
            val cached = viewModel.cachedVideoFrame(item.uri, size)
            if (cached != null) {
                showPreviewDialog(position, item.displayName, cached, recycleOnDismiss = false)
                return
            }
            if (viewModel.videoFrameUnavailable(item.uri, size)) {
                Toast.makeText(requireContext(), getString(R.string.preview_failed), Toast.LENGTH_SHORT).show()
                return
            }
            pendingPreviewPosition = position
            pendingPreviewUri = item.uri
            viewModel.ensureVideoFrame(item.uri, size)
            Toast.makeText(requireContext(), getString(R.string.video_preview_reading), Toast.LENGTH_SHORT).show()
            return
        }
        // 与缩略图、设备实际播放同一套裁切 (GIF 以前按原始比例显示, 与图片项不一致)
        val bitmap = ImageProcessor.loadCroppedPreview(requireContext(), item.uri) ?: run {
            Toast.makeText(requireContext(), getString(R.string.preview_failed), Toast.LENGTH_SHORT).show()
            return
        }
        showPreviewDialog(position, item.displayName, bitmap, recycleOnDismiss = true)
    }

    /** 视频帧就绪信号的回调: 若用户正在等预览, 就把弹窗补上 */
    private fun showPendingVideoPreviewIfReady() {
        val position = pendingPreviewPosition
        val uri = pendingPreviewUri ?: return
        if (position < 0) return
        val size = BLEConstants.CU_FRAME_WIDTH
        val bitmap = viewModel.cachedVideoFrame(uri, size)
        if (bitmap == null) {
            if (viewModel.videoFrameUnavailable(uri, size)) {
                pendingPreviewPosition = -1
                pendingPreviewUri = null
                Toast.makeText(requireContext(), getString(R.string.preview_failed), Toast.LENGTH_SHORT).show()
            }
            return
        }
        pendingPreviewPosition = -1
        pendingPreviewUri = null
        val name = adapter.getItemAt(position)?.displayName.orEmpty()
        showPreviewDialog(position, name, bitmap, recycleOnDismiss = false)
    }

    /**
     * @param recycleOnDismiss 只有"我们自己解码出来的"位图才能在关闭时回收 ——
     *   视频帧来自 ViewModel 的缓存（还会被列表缩略图复用）, 回收它就是给缓存下毒。
     */
    private fun showPreviewDialog(
        position: Int,
        displayName: String,
        bitmap: android.graphics.Bitmap,
        recycleOnDismiss: Boolean
    ) {
        val imageView = ImageView(requireContext())
        imageView.setImageBitmap(bitmap)
        imageView.setPadding(16, 16, 16, 16)

        val builder = AlertDialog.Builder(requireContext())
            .setTitle(getString(R.string.preview_title, position + 1, displayName))
            .setView(imageView)
            .setPositiveButton(R.string.close) { dialog, _ -> dialog.dismiss() }
        if (recycleOnDismiss) {
            builder.setOnDismissListener { bitmap.recycle() }
        }
        builder.show()
    }

    /** P4: 13+ 才需要运行时通知权限; 已经问过就不再打扰（被拒也不拦生成） */
    private fun ensureNotificationPermission() {
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.TIRAMISU) return
        val granted = androidx.core.content.ContextCompat.checkSelfPermission(
            requireContext(), android.Manifest.permission.POST_NOTIFICATIONS
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED
        if (!granted) notificationPermissionLauncher.launch(android.Manifest.permission.POST_NOTIFICATIONS)
    }

    /**
     * V4.9.17: **后台生成的省电门禁** —— 生成前问一次"要不要关掉电池优化"。
     *
     * 为什么要在**开始生成之前**问: 用户报障"后台生成一半后停下来"。原因有两层 ——
     * ① 屏幕熄灭后 CPU 被停（已由 `GenerationService` 的 `PARTIAL_WAKE_LOCK` 解决）;
     * ② 系统对本应用做**电池优化** ⇒ 锁屏/切后台后进程被冻结或杀掉（前台服务也保不住）。
     * 第 ② 条只能由用户去系统设置关掉, 所以这里给一个直达入口。
     *
     * **两个按钮都会开始生成**: "去设置"只是顺手把设置页打开（生成在后台继续跑, 有通知栏进度）——
     * 绝不因为用户没关电池优化就拦着不让生成（拒绝/不理会照常生成, 只是后台有被掐的风险）。
     * 每次进入页面只问一次（[batteryAsked]）, 已经关掉过就直接生成。
     */
    private fun ensureBackgroundAllowed(block: () -> Unit) {
        if (batteryAsked || PowerGuard.isIgnoringBatteryOptimizations(requireContext())) {
            block()
            return
        }
        batteryAsked = true
        AlertDialog.Builder(requireContext())
            .setTitle(R.string.battery_title)
            .setMessage(R.string.battery_message)
            .setPositiveButton(R.string.battery_open) { _, _ ->
                if (!PowerGuard.openBatterySettings(requireContext())) {
                    Toast.makeText(requireContext(), R.string.battery_open_failed, Toast.LENGTH_LONG).show()
                }
                block()
            }
            .setNegativeButton(R.string.battery_later) { _, _ -> block() }
            .show()
    }

    /** 真正开始生成（通知权限 → ViewModel） */
    private fun startGeneration() {
        ensureNotificationPermission()
        viewModel.generateCuFile()
    }

    /**
     * P4/B2f: "一键调整"按钮 —— 当前设置装不下（按实测字节判）且能算出可行裁剪时亮出来。
     *
     * 按下后由 ViewModel**自动裁短 + 倍速 1×**（用户 2026-10-21 决策），界面只负责显示与
     * "按下才生效"；裁完提示走统一提示通道。
     */
    private fun refreshSuggestion() {
        autoAdjustAvailable = viewModel.videoAutoAdjustAvailable()
        binding.btnSuggest.visibility = if (autoAdjustAvailable) View.VISIBLE else View.GONE
    }

    private fun isDeviceConnected(): Boolean {
        val app = requireActivity().application as CUSO4Application
        return app.bleClient.isConnected()
    }

    private fun showNotConnected() {
        Toast.makeText(requireContext(), getString(R.string.not_connected_msg), Toast.LENGTH_SHORT).show()
    }

    override fun onDestroyView() {
        super.onDestroyView()
        // 视图没了就别再"等预览": LiveData 在重新观察时会重放最后一个值（切 Tab/转屏回来）,
        // 留着等待态就会平白弹出一个预览窗。
        pendingPreviewPosition = -1
        pendingPreviewUri = null
        _binding = null
    }

    /**
     * **生成目标变灰规则**（用户口径 V4.10.4）：队列里是**文字项**时，「图片」页的 8M/32M 变灰不可改。
     *
     * 理由：文字项的档位由**文字页**那组开关决定（两处写的是同一个 `genTier`，但入口该只有一个），
     * 在图片页改它只会让人以为"改了图片页的档位就对文字生效"，而文字页那边看着没动。
     * 队列为空 / 图片 / GIF / 视频时照常可用。
     */
    private fun refreshGenTierAvailability(items: List<ImageQueueViewModel.QueueItem>) {
        // 类型字面量与 `ImageQueueAdapter.TYPE_TEXT` / ViewModel 的私有 `TYPE_TEXT` 同值
        // （ViewModel 那个 companion 是 private，界面侧照既有做法用同一个字面量）
        val textOnly = items.isNotEmpty() && items.all { it.type == ImageQueueAdapter.TYPE_TEXT }
        binding.toggleGenTier.isEnabled = !textOnly
        for (id in intArrayOf(R.id.btnTier8M, R.id.btnTier32M)) {
            binding.toggleGenTier.findViewById<com.google.android.material.button.MaterialButton>(id)
                ?.isEnabled = !textOnly
        }
        binding.tvGenTierNote.visibility = if (textOnly) View.VISIBLE else View.GONE
    }

    /**
     * 倍速只对**定时素材**（GIF / MP4）生效: 图片 / 空队列 / 导入模式下整行变灰且滑块不可拖动。
     * ViewModel 侧另有一道门禁 ([ImageQueueViewModel.setGifSpeed] 直接忽略非定时素材模式),
     * 界面禁用只是第一层, 保证该参数在图片模式下"既不能调也不生效"。
     */
    private fun refreshSpeedAvailability() {
        val timed = viewModel.queue.value?.any { it.type == "gif" || it.type == "video" } == true
        val imported = viewModel.isImportedMode.value == true
        val available = timed && !imported
        binding.layoutSpeedRow.alpha = if (available) 1f else DISABLED_ALPHA
        binding.sliderSpeed.isEnabled = available
    }

    /**
     * **图片压缩开关那一行只在图片模式下可见**（用户口径: "仅在图片模式下生效"）。
     *
     * 可见条件 = 队列里**全是图片**（含空队列 —— 用户是先看规则再选素材; 导入模式除外）。
     * GIF / MP4 / 文字模式下把它藏起来, 免得被当成"全局允许压缩"的总闸 ——
     * 它其实只管 [CuFileGenerator.generateFromUris] 那一条通路。
     */
    private fun refreshImageCompressRow(items: List<ImageQueueViewModel.QueueItem>) {
        val imported = viewModel.isImportedMode.value == true
        val imageMode = !imported && items.all { it.type == "image" }
        val vis = if (imageMode) View.VISIBLE else View.GONE
        binding.layoutImageCompressRow.visibility = vis
        binding.tvImageCapacityNote.visibility = vis
    }

    private companion object {
        /** 不可用时的整行透明度 (变灰) */
        const val DISABLED_ALPHA = 0.4f
    }
}
