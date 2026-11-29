package com.asurtr.cuso4__v1.ui.adapter

import android.content.Context
import android.util.TypedValue
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.asurtr.cuso4__v1.R
import com.asurtr.cuso4__v1.databinding.ItemPairedDeviceBinding
import com.asurtr.cuso4__v1.ui.device.DeviceStates
import com.asurtr.cuso4__v1.ui.device.PairedAction
import com.asurtr.cuso4__v1.ui.device.PairedDeviceRow
import com.asurtr.cuso4__v1.ui.device.PairedState
import java.text.DateFormat
import java.util.Date

/**
 * 「已配对」列表（B1，需求 §14）。
 *
 * 状态 → 颜色/操作**全部来自 [DeviceStates]**（纯函数，已有单测）：
 *  · S1 灰 / S2 正常 / S3 绿 / S4·S5 黄 / S6 红；
 *  · 主按钮：S1 扫描、S2 连接、S3 断开连接、S4·S5 退出组、S6 无；
 *  · 删除按钮只在 S1~S3 出现（S4/S5/S6 需先退出组，§14.1）。
 */
class PairedDeviceAdapter(
    private val onClick: (PairedDeviceRow) -> Unit,
    private val onPrimary: (PairedDeviceRow) -> Unit,
    private val onDelete: (PairedDeviceRow) -> Unit
) : ListAdapter<PairedDeviceRow, PairedDeviceAdapter.Holder>(Diff()) {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder =
        Holder(ItemPairedDeviceBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val row = getItem(position)
        holder.bind(row)
        holder.binding.root.setOnClickListener { onClick(row) }
        holder.binding.btnPairedPrimary.setOnClickListener { onPrimary(row) }
        holder.binding.btnPairedDelete.setOnClickListener { onDelete(row) }
    }

    class Holder(val binding: ItemPairedDeviceBinding) : RecyclerView.ViewHolder(binding.root) {

        fun bind(row: PairedDeviceRow) {
            val context = binding.root.context
            val state = row.state
            binding.tvPairedName.text = row.record.name.ifBlank { row.record.mac }
            binding.tvPairedState.text = context.getString(DeviceStates.subtitleRes(state))
            binding.tvPairedState.setTextColor(stateColor(context, state))

            // 上次连接时间：没有时间（理论上不会发生）就整行隐藏，不显示 1970
            if (row.record.lastConnectedAt > 0L) {
                binding.tvPairedLast.visibility = View.VISIBLE
                binding.tvPairedLast.text = context.getString(
                    R.string.device_last_connected_fmt,
                    DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT)
                        .format(Date(row.record.lastConnectedAt))
                )
            } else {
                binding.tvPairedLast.visibility = View.GONE
            }

            // 单选指示：当前已连接（S3/S6）为选中；组管理只读态不可点选
            binding.radioPaired.isChecked = state == PairedState.S3 || state == PairedState.S6
            binding.radioPaired.isEnabled = !DeviceStates.isReadOnly(state)

            val action = DeviceStates.primaryAction(state)
            if (action == PairedAction.NONE) {
                binding.btnPairedPrimary.visibility = View.GONE
            } else {
                binding.btnPairedPrimary.visibility = View.VISIBLE
                binding.btnPairedPrimary.setText(primaryTextRes(action))
                // S4/S5 的"退出组"是只读设备唯一可做的操作，保持可点；
                // S6 没有主操作（上面的 NONE 已隐藏）。
                binding.btnPairedPrimary.isEnabled = true
            }

            binding.btnPairedDelete.visibility =
                if (DeviceStates.canDelete(state)) View.VISIBLE else View.GONE
        }

        private fun primaryTextRes(action: PairedAction): Int = when (action) {
            PairedAction.CONNECT -> R.string.action_connect
            PairedAction.DISCONNECT -> R.string.action_disconnect
            PairedAction.LEAVE_GROUP -> R.string.action_leave_group
            PairedAction.SCAN -> R.string.scan_device
            PairedAction.NONE -> R.string.action_connect
        }
    }

    private class Diff : DiffUtil.ItemCallback<PairedDeviceRow>() {
        override fun areItemsTheSame(oldItem: PairedDeviceRow, newItem: PairedDeviceRow): Boolean =
            oldItem.record.mac.equals(newItem.record.mac, ignoreCase = true)

        override fun areContentsTheSame(oldItem: PairedDeviceRow, newItem: PairedDeviceRow): Boolean =
            oldItem == newItem
    }

    private companion object {
        /** S1 灰 / S2 主题前景 / S3 绿 / S4·S5 黄 / S6 红（需求 §14 的界面表现） */
        fun stateColor(context: Context, state: PairedState): Int = when (state) {
            PairedState.S1 -> ContextCompat.getColor(context, android.R.color.darker_gray)
            PairedState.S2 -> themeColor(context, com.google.android.material.R.attr.colorOnSurface)
            PairedState.S3 -> ContextCompat.getColor(context, android.R.color.holo_green_dark)
            PairedState.S4, PairedState.S5 ->
                ContextCompat.getColor(context, android.R.color.holo_orange_dark)
            PairedState.S6 -> ContextCompat.getColor(context, android.R.color.holo_red_dark)
        }

        /** 主题属性 → 颜色（代码里拿不到 XML 的 `?attr/colorOnSurface`） */
        fun themeColor(context: Context, attr: Int): Int {
            val typed = TypedValue()
            context.theme.resolveAttribute(attr, typed, true)
            return if (typed.resourceId != 0) {
                ContextCompat.getColor(context, typed.resourceId)
            } else {
                typed.data
            }
        }
    }
}
