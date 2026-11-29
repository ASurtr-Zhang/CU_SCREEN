package com.asurtr.cuso4__v1.ui.adapter

import android.graphics.Typeface
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.asurtr.cuso4__v1.R
import com.asurtr.cuso4__v1.ble.BLEConstants
import com.asurtr.cuso4__v1.databinding.ItemCuFrameBinding
import com.asurtr.cuso4__v1.util.CuDecoder
import com.asurtr.cuso4__v1.util.DeveloperMode
import com.google.android.material.color.MaterialColors

/**
 * 帧列表明细: 帧号 / 该帧时长 / 记录类型, 点击跳到该帧。
 *
 * 播放时只刷新**旧、新两行** (notifyItemChanged), 不做整表重绑 ——
 * 帧数上限随档位与帧格式变化 (565 / 4:2:0): 8M 档 ≤63 / ≤84, 32M 档 ≤282 / ≤376,
 * 30FPS 下整表重绑会明显掉帧。
 */
class FrameListAdapter(
    private val onFrameClick: (Int) -> Unit
) : RecyclerView.Adapter<FrameListAdapter.Holder>() {

    private var records: List<CuDecoder.Record> = emptyList()
    private var currentIndex = -1

    fun submit(newRecords: List<CuDecoder.Record>) {
        records = newRecords
        currentIndex = -1
        notifyDataSetChanged()
    }

    /** 高亮当前帧 */
    fun setCurrentIndex(index: Int) {
        if (index == currentIndex) return
        val old = currentIndex
        currentIndex = index
        if (old in records.indices) notifyItemChanged(old)
        if (currentIndex in records.indices) notifyItemChanged(currentIndex)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder =
        Holder(ItemCuFrameBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun onBindViewHolder(holder: Holder, position: Int) {
        holder.bind(records[position], position == currentIndex, onFrameClick)
    }

    override fun getItemCount(): Int = records.size

    class Holder(private val binding: ItemCuFrameBinding) : RecyclerView.ViewHolder(binding.root) {

        fun bind(record: CuDecoder.Record, selected: Boolean, onClick: (Int) -> Unit) {
            val ctx = binding.root.context
            // B2c：普通模式只显示帧号；帧时长/记录类型（FULL/DELTA/4:2:0/V3）只在开发者模式
            if (!DeveloperMode.isEnabled()) {
                binding.root.text = ctx.getString(R.string.preview_frame_row_short, record.index + 1)
            } else {
                // 记录类型按 kind 如实显示（kind=3 曾经一律显示成 FULL, 会让人把 4:2:0 误读成
                // 未压缩全帧; kind=4 同理必须自成一档）; 未知 kind 回退到 FULL。
                val kind = ctx.getString(
                    when (record.kind) {
                        BLEConstants.CU_KIND_DELTA -> R.string.preview_kind_delta
                        BLEConstants.CU_KIND_YCBCR -> R.string.preview_kind_420
                        BLEConstants.CU_KIND_COMPRESSED -> R.string.preview_kind_v3
                        else -> R.string.preview_kind_full
                    }
                )
                binding.root.text = ctx.getString(
                    R.string.preview_frame_row, record.index + 1, record.delayMs, kind
                )
            }
            binding.root.setTextColor(
                MaterialColors.getColor(
                    binding.root,
                    if (selected) com.google.android.material.R.attr.colorPrimary
                    else com.google.android.material.R.attr.colorOnSurface
                )
            )
            binding.root.setTypeface(null, if (selected) Typeface.BOLD else Typeface.NORMAL)
            binding.root.setOnClickListener { onClick(record.index) }
        }
    }
}
