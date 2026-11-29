package com.asurtr.cuso4__v1.ui.adapter

import androidx.core.view.isVisible
import androidx.recyclerview.widget.RecyclerView
import com.asurtr.cuso4__v1.R
import com.asurtr.cuso4__v1.databinding.ItemBoundDeviceBinding
import com.asurtr.cuso4__v1.net.DeviceApi
import com.asurtr.cuso4__v1.util.DeveloperMode
import com.asurtr.cuso4__v1.util.DeviceCapacity
import com.asurtr.cuso4__v1.ui.VerifyState

/**
 * 「我的设备」一行（`item_bound_device.xml`）的填充。
 *
 * 三条口径（`DESIGN_账号与组管理_V1.md` §7.3、§12）：
 *  1. **证明强度必须如实** —— `proof_level<=1` 就显示 `devices_proof_weak`
 *     （"当次连接 + 出厂记录一致"），**绝不说成"已确权"**；更强的档位（固件 `0x34/0x35`）
 *     现在不存在，也没有对应文案 ⇒ 留空，而不是拿一句更强的说法填上；
 *  2. **容量按服务器记录的字节数显示**（`flash_bytes` = 实测 Flash 总容量，与扫描列表
 *     的 `device_flash_fmt` 同一口径，同一台设备在 App 里只有一种说法）；
 *     服务器没给这个字段时才退回 [BLEConstants.GenTier] 的档位用户区 —— 档位→容量的
 *     换算只有 GenTier 一份，本类不另写数字；
 *  3. **不显示任何敏感信息** —— 没有邮箱、令牌、`client_id`（服务器回的 `bound_at` 只是时间戳）。
 *
 * **B2d（P2）**：按文案规范 §2.2 #18 收口 —— 普通模式只留"设备 …后 4 位 + 绑定时间 + 证明"，
 * **完整 SN / 容量 / 固件版本只在开发者模式**显示（技术信息不上普通界面）。
 */
class BoundDeviceViewHolder(
    private val binding: ItemBoundDeviceBinding
) : RecyclerView.ViewHolder(binding.root) {

    fun bind(
        device: DeviceApi.BoundDevice,
        formatTime: (Long) -> String,
        onUnbind: (DeviceApi.BoundDevice) -> Unit
    ) {
        val context = binding.root.context
        val dev = DeveloperMode.isEnabled()

        // 普通模式：只有后 4 位（与组成员行同一口径）；开发者模式：完整 SN（等宽字体便于核对）
        binding.tvBoundSn.text = if (dev) {
            context.getString(R.string.device_sn_fmt, device.sn)
        } else {
            context.getString(R.string.device_tail_fmt, (device.sn % TAIL_MODULUS).toInt())
        }

        // 容量与固件版本合成一行：**只有开发者模式**才显示（技术信息）；两个都没有就整行隐藏
        val parts = ArrayList<String>(2)
        capacityBytesOf(device)?.let { bytes ->
            // 与扫描列表**同一个格式化处**（`device_flash_fmt` 只有一份用法）
            parts.add(VerifyState.flashText(context, bytes))
        }
        device.fwVer?.let { ver ->
            parts.add(context.getString(R.string.fw_version_format, ver))
        }
        binding.tvBoundMeta.isVisible = dev && parts.isNotEmpty()
        binding.tvBoundMeta.text = if (dev) parts.joinToString(META_SEPARATOR) else ""

        // 绑定时间：服务器没给（0）就整行隐藏 —— 显示 1970 或占位符都会被读成"绑定于未知时间"
        val boundAt = device.boundAtSec
        binding.tvBoundAt.isVisible = boundAt > 0
        binding.tvBoundAt.text = if (boundAt > 0) {
            context.getString(R.string.devices_bound_at_fmt, formatTime(boundAt))
        } else {
            ""
        }

        binding.tvBoundProof.isVisible = device.weakProof
        binding.tvBoundProof.setText(R.string.devices_proof_weak)

        binding.btnUnbind.setOnClickListener { onUnbind(device) }
    }

    /**
     * 本行要显示的容量字节数；拿不到返回 null（该行不显示容量）。
     *
     * 口径（来源优先级、两个域的取值、总容量 vs 用户区）全部在 [DeviceCapacity.displayBytes] ——
     * 那里是**纯函数**，有 JVM 行为断言；本类只负责取字段与排版，不再自己算一遍。
     */
    private fun capacityBytesOf(device: DeviceApi.BoundDevice): Long? =
        DeviceCapacity.displayBytes(device.flashBytes, device.modelCode)

    private companion object {
        /** 同行两个字段之间的分隔符（纯标点，不需要翻译） */
        const val META_SEPARATOR = " · "

        /** 普通模式只露 SN 后 4 位（与组管理成员行同一口径） */
        const val TAIL_MODULUS = 10_000L
    }
}
