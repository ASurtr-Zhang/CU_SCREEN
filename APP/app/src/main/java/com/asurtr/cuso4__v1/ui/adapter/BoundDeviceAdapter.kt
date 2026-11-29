package com.asurtr.cuso4__v1.ui.adapter

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import com.asurtr.cuso4__v1.databinding.ItemBoundDeviceBinding
import com.asurtr.cuso4__v1.net.DeviceApi

/**
 * 个人中心「我的设备」列表（`DESIGN_账号与组管理_V1.md` §7 设备归属）。
 *
 * 两条刻意的分工：
 *  1. **本类不做联网、不做确认弹窗** —— 它只把"用户点了哪一台的解绑"报给页面
 *     （[onUnbind]），二次确认与请求都在 `ProfileActivity` / `AccountViewModel` 里，
 *     免得"列表控件"和"网络状态"缠在一起；
 *  2. **时间格式由页面注入**（[formatTime]）—— 个人中心的"yyyy-MM-dd HH:mm / 未知用占位符"
 *     口径只有 `ProfileActivity.formatTime` 一处实现，列表不另写一份（否则同一页会出现
 *     两种时间写法）。
 *
 * 列表天然按 SN 去重：服务器的 `device_owner.sn` 就是主键，一台设备只会出现一行。
 */
class BoundDeviceAdapter(
    /** 点某行的「解绑」（页面负责弹确认框；本类不直接发请求） */
    private val onUnbind: (DeviceApi.BoundDevice) -> Unit,
    /** 绑定时间格式化（口径唯一实现在 `ProfileActivity`） */
    private val formatTime: (Long) -> String
) : ListAdapter<DeviceApi.BoundDevice, BoundDeviceViewHolder>(DiffCallback()) {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): BoundDeviceViewHolder =
        BoundDeviceViewHolder(
            ItemBoundDeviceBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        )

    override fun onBindViewHolder(holder: BoundDeviceViewHolder, position: Int) {
        holder.bind(getItem(position), formatTime, onUnbind)
    }

    /** SN 是归属主键：SN 相同即同一行；字段变化时靠 data class 的相等性判"内容变了" */
    class DiffCallback : DiffUtil.ItemCallback<DeviceApi.BoundDevice>() {
        override fun areItemsTheSame(
            oldItem: DeviceApi.BoundDevice,
            newItem: DeviceApi.BoundDevice
        ): Boolean = oldItem.sn == newItem.sn

        override fun areContentsTheSame(
            oldItem: DeviceApi.BoundDevice,
            newItem: DeviceApi.BoundDevice
        ): Boolean = oldItem == newItem
    }
}
