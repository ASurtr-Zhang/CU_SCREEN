package com.asurtr.cuso4__v1.ui.adapter

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import com.asurtr.cuso4__v1.ble.BLEClient
import com.asurtr.cuso4__v1.util.DeviceVerifier

/**
 * 「已发现」设备列表（B1）。点击「连接」→ 确认 → 经仲裁器连接 → 连上后加入「已配对」。
 *
 * 与旧设备页的差别：
 *  · **删除多选**：本地批量控制已按需求删除（长按多选没有消费者）；
 *  · 已连接那一项按钮变成**不可点的"已连接"**（断开入口统一在「已配对」栏，避免两个入口两套状态）；
 *  · 四重校验结论只对已连接的那一台生效，其它行不显示实测值。
 */
class DeviceAdapter(
    private val onConnectClick: (BLEClient.DeviceInfo) -> Unit,
    private val connectedMac: () -> String?,
    /** 已连接设备的四重校验结论; null = 尚未收到 0x33 或已断开 */
    private val verifyResult: () -> DeviceVerifier.VerifyResult?,
    /** B2b：开发者模式（false = 不显示 SN / dBm / 容量 / 校验列） */
    private val developerMode: () -> Boolean
) : ListAdapter<BLEClient.DeviceInfo, DeviceViewHolder>(DeviceDiffCallback()) {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): DeviceViewHolder {
        val binding = com.asurtr.cuso4__v1.databinding.ItemDeviceBinding.inflate(
            LayoutInflater.from(parent.context), parent, false
        )
        return DeviceViewHolder(binding)
    }

    override fun onBindViewHolder(holder: DeviceViewHolder, position: Int) {
        val item = getItem(position)
        val connected = item.device.address.equals(connectedMac(), ignoreCase = true)
        holder.bind(
            device = item,
            connected = connected,
            // 实测值只属于已连接的那一台: 其它设备传 null, 由 ViewHolder 退回"未校验 + 不显示存储"
            verifyResult = if (connected) verifyResult() else null,
            developerMode = developerMode()
        )
        holder.binding.btnConnect.setOnClickListener {
            if (!connected) onConnectClick(item)
        }
    }

    /** MAC 地址相同即视为同一设备; 其余字段 (名称/RSSI) 变化时才重绑 */
    class DeviceDiffCallback : DiffUtil.ItemCallback<BLEClient.DeviceInfo>() {
        override fun areItemsTheSame(oldItem: BLEClient.DeviceInfo, newItem: BLEClient.DeviceInfo): Boolean =
            oldItem.device.address.equals(newItem.device.address, ignoreCase = true)

        override fun areContentsTheSame(oldItem: BLEClient.DeviceInfo, newItem: BLEClient.DeviceInfo): Boolean =
            oldItem == newItem
    }
}
