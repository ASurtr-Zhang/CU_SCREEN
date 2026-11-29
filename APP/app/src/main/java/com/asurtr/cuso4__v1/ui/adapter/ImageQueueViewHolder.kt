package com.asurtr.cuso4__v1.ui.adapter

import android.graphics.Bitmap
import android.view.View
import android.view.inputmethod.EditorInfo
import androidx.recyclerview.widget.RecyclerView
import com.asurtr.cuso4__v1.ble.BLEConstants
import java.util.Locale

/**
 * 队列项视图: 序号 / 类型 / 缩略图。
 *
 * 三种素材各显示什么（**互斥**，同一行不同时出现）：
 *  · 图片：可编辑的"停留 ms"；
 *  · GIF ：只读倍速（由生成区的倍速滑块统一调整）；
 *  · MP4 ：只读倍速 + **可编辑的裁剪窗口（秒，留空 = 整段）**。
 * 导入项 (type = "imported") 都不显示, 也不允许删除。
 */
class ImageQueueViewHolder(
    val binding: com.asurtr.cuso4__v1.databinding.ItemImageThumbnailBinding
) : RecyclerView.ViewHolder(binding.root) {

    /** 防止"回车提交"与"失焦提交"各触发一次 */
    private var isCommitting = false

    /** 图片停留时长上限 (1 小时), 与 ViewModel/生成器保持一致 */
    private val maxDelayMs = 3_600_000L

    fun bind(
        orderNumber: Int,
        type: String,
        /** 显示用的类型标签（文字项显示"文字"而不是内部字面量 `text`） */
        typeLabel: String = type,
        /** 图片停留时长 (ms) */
        delayMs: Long,
        /** 播放倍速 ×100 (30..300); GIF 与 MP4 共用 */
        speedPct: Int,
        /** 视频裁剪窗口（ms）；0/0 = 整段 */
        trimStartMs: Long,
        trimEndMs: Long,
        /** 视频总时长（ms）；0 = 未知（只做下限校验） */
        videoDurationMs: Long,
        thumbnail: Bitmap?,
        onDelayChanged: (Long) -> Unit,
        onTrimChanged: (Long, Long) -> Unit,
        onDeleteClick: () -> Unit,
        onItemClick: () -> Unit
    ) {
        binding.tvOrderNumber.text = "$orderNumber"
        binding.tvImageType.text = typeLabel

        val isImage = type == "image"
        val isTimed = type == "gif" || type == "video"
        val isVideo = type == "video"
        binding.layoutDelay.visibility = if (isImage) View.VISIBLE else View.GONE
        binding.layoutSpeed.visibility = if (isTimed) View.VISIBLE else View.GONE
        binding.layoutTrim.visibility = if (isVideo) View.VISIBLE else View.GONE

        binding.etDelayMs.setText(String.format(Locale.US, "%d", delayMs))
        binding.etDelayMs.isEnabled = isImage
        bindSpeed(speedPct)
        // 裁剪按"秒"显示（毫秒级精度对用户没有意义）；0/0 = 整段 ⇒ 留空
        binding.etTrimStart.setText(if (trimStartMs > 0L) secondsText(trimStartMs) else "")
        binding.etTrimEnd.setText(if (trimEndMs > 0L) secondsText(trimEndMs) else "")
        this.videoDurationMs = videoDurationMs
        this.boundTrimStartMs = trimStartMs
        this.boundTrimEndMs = trimEndMs

        bindThumbnail(thumbnail)

        binding.etDelayMs.setOnEditorActionListener { _, actionId, _ ->
            if (actionId != EditorInfo.IME_ACTION_DONE) {
                false
            } else {
                commitDelay(delayMs, isImage, onDelayChanged)
                binding.etDelayMs.clearFocus()
                true
            }
        }

        binding.etDelayMs.setOnFocusChangeListener { _, hasFocus ->
            if (!hasFocus) commitDelay(delayMs, isImage, onDelayChanged)
        }

        // 裁剪：两个输入框都按"回车/失焦"提交，提交时按视频时长钳位（与 ViewModel 同一处规则）
        val trimCommit = { ->
            commitTrim(isVideo, onTrimChanged)
        }
        binding.etTrimStart.setOnEditorActionListener { _, actionId, _ ->
            if (actionId != EditorInfo.IME_ACTION_DONE) false else {
                trimCommit(); binding.etTrimStart.clearFocus(); true
            }
        }
        binding.etTrimEnd.setOnEditorActionListener { _, actionId, _ ->
            if (actionId != EditorInfo.IME_ACTION_DONE) false else {
                trimCommit(); binding.etTrimEnd.clearFocus(); true
            }
        }
        binding.etTrimStart.setOnFocusChangeListener { _, hasFocus -> if (!hasFocus) trimCommit() }
        binding.etTrimEnd.setOnFocusChangeListener { _, hasFocus -> if (!hasFocus) trimCommit() }

        binding.root.setOnClickListener {
            binding.etDelayMs.clearFocus()
            binding.etTrimStart.clearFocus()
            binding.etTrimEnd.clearFocus()
            onItemClick()
        }

        binding.btnDelete.isEnabled = type != "imported"
        binding.btnDelete.setOnClickListener { onDeleteClick() }
    }

    /** 本次绑定对应的裁剪值（用于"没变就不回写"） */
    private var boundTrimStartMs = 0L
    private var boundTrimEndMs = 0L
    private var videoDurationMs = 0L

    /**
     * **局部刷新**：只改"×N.N"。
     *
     * 拖动倍速滑杆时用（拖动期间不改队列、不重建列表），以及 `PAYLOAD_SPEED` 的局部绑定。
     * 只碰一个 TextView ⇒ 不影响焦点、不触发缩略图与其它控件。
     */
    fun bindSpeed(speedPct: Int) {
        binding.tvSpeedValue.text = String.format(Locale.US, "%.1fX", speedPct / 100f)
    }

    /**
     * **局部刷新**：只改缩略图（异步解码完成后回填）。
     * `null` ⇒ 回到占位图标（取不到帧时界面不会一直空着）。
     */
    fun bindThumbnail(bitmap: Bitmap?) {
        if (bitmap != null) {
            binding.ivThumbnail.setImageBitmap(bitmap)
        } else {
            binding.ivThumbnail.setImageResource(android.R.drawable.ic_menu_gallery)
        }
    }

    private fun secondsText(ms: Long): String =
        String.format(Locale.US, "%.1f", ms / 1000.0)

    /**
     * 提交裁剪窗口（秒 → ms）。
     *
     * 两个框都留空 ⇒ 整段（`0/0`，与队列/生成端的"0 = 整段"约定一致）；
     * 只填一个 ⇒ 另一个取"片头/片尾"。非法输入按空处理。
     * 真正的钳位（最小窗口、起止顺序、不超时长）在 `VideoTiming.trimOf` 一处完成，
     * 这里只负责把用户填的数字变成 ms。
     */
    private fun commitTrim(editable: Boolean, onTrimChanged: (Long, Long) -> Unit) {
        if (!editable || isCommitting) return
        isCommitting = true
        try {
            val startSec = binding.etTrimStart.text.toString().trim().toDoubleOrNull()
            val endSec = binding.etTrimEnd.text.toString().trim().toDoubleOrNull()
            val startMs = if (startSec == null || startSec <= 0.0) 0L else (startSec * 1000.0).toLong()
            val endMs = if (endSec == null || endSec <= 0.0) 0L else (endSec * 1000.0).toLong()
            if (startMs == boundTrimStartMs && endMs == boundTrimEndMs) return
            boundTrimStartMs = startMs
            boundTrimEndMs = endMs
            onTrimChanged(startMs, endMs)
        } finally {
            isCommitting = false
        }
    }

    /**
     * 提交输入框里的停留时长。
     *
     * @param defaultDelay 输入非法 (空/非数字) 时的回退值
     * @param editable false (GIF/视频/导入项) 直接忽略, 避免把只读字段写回队列
     */
    private fun commitDelay(defaultDelay: Long, editable: Boolean, onDelayChanged: (Long) -> Unit) {
        if (!editable || isCommitting) return
        isCommitting = true
        try {
            val raw = binding.etDelayMs.text.toString().toLongOrNull() ?: defaultDelay
            // 下限 50ms (全天候格式下限 = 20FPS 上限, 与固件一致), 上限 1 小时
            val value = raw.coerceIn(BLEConstants.CU_MIN_DELAY_MS, maxDelayMs)
            // 值没变就不回写、不上报: 失焦往往只是"去点另一个输入框",
            // 无谓的队列更新会连带刷新列表, 而刷新正是崩溃的来源 (见 ImageQueueAdapter.submitList)
            if (value == defaultDelay) return
            binding.etDelayMs.setText(String.format(Locale.US, "%d", value))
            onDelayChanged(value)
        } finally {
            isCommitting = false
        }
    }
}
