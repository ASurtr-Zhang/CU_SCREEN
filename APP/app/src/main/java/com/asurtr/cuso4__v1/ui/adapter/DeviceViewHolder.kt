package com.asurtr.cuso4__v1.ui.adapter

import androidx.core.view.isVisible
import com.asurtr.cuso4__v1.R
import com.asurtr.cuso4__v1.ble.BLEClient
import com.asurtr.cuso4__v1.ui.VerifyState
import com.asurtr.cuso4__v1.util.DeviceVerifier

/**
 * 「已发现」设备卡片的视图绑定: 名称 / SN / 存储大小 / 校验状态 / 信号强度 / 连接按钮文案。
 *
 * ### B2b：技术信息按开发者模式整列隐藏
 *
 * 普通模式只显示**设备名 + 连接按钮**；以下四列只在开发者模式出现（`GONE`，且文本清空）：
 * SN、RSSI（dBm）、实测容量、四重校验状态。**不是显示 0 或"--"占位**。
 *
 * ### "不编造数据" 的两条显示规则（开发者模式内）
 * 1. **只有已连接的那一台**才有实测数据 (`CMD=0x2E` 容量 + `CMD=0x33` SN):
 *    SN 取 [DeviceVerifier.VerifyResult.displaySn] (校验不通过时为 `0`), 存储取
 *    [DeviceVerifier.VerifyResult.displayFlashTotalBytes] (一律实测值), 并显示校验状态;
 * 2. **仅扫描到的其它设备**只有广播名可解析: SN 显示广播名里的序号, 状态显示"未校验"，
 *    **不显示存储大小** (此时没有任何实测值, 不能拿预设档位顶替)。
 */
class DeviceViewHolder(
    val binding: com.asurtr.cuso4__v1.databinding.ItemDeviceBinding
) : androidx.recyclerview.widget.RecyclerView.ViewHolder(binding.root) {

    fun bind(
        device: BLEClient.DeviceInfo,
        connected: Boolean,
        verifyResult: DeviceVerifier.VerifyResult?,
        developerMode: Boolean
    ) {
        val context = binding.root.context
        binding.tvDeviceName.text = device.name

        // 技术列：普通模式整列隐藏并清空（不让 SN/dBm/容量/校验留在 View 树里）
        binding.tvDeviceSerial.isVisible = developerMode
        binding.tvDeviceRssi.isVisible = developerMode
        binding.tvDeviceFlash.isVisible = developerMode
        binding.tvDeviceVerify.isVisible = developerMode

        if (developerMode) {
            // 已连接且已出结论: 只认实测 SN (校验不通过时 displaySn 恒为 0);
            // 其余情况 (仅扫描到 / 0x33 还没回来) 退回广播名里的序号 —— 那是唯一已知的信息
            val snText = if (connected && verifyResult != null) {
                context.getString(R.string.device_sn_fmt, verifyResult.displaySn)
            } else {
                // [V4.11.24] device.serial 是广播名后缀（String），而 device_sn_fmt 是
                // "SN: %1$d" —— 直接把 String 传进去会在开发者模式下抛
                // IllegalFormatConversionException 并让整个「设备」页崩溃（真机 2026-11-13）。
                // 广播名是唯一可解析来源: 解析成数字再格式化; 非法名原样显示, 不伪造数字。
                val serialNumber = DeviceVerifier.broadcastSnOf(device.name)
                if (serialNumber != null) {
                    context.getString(R.string.device_sn_fmt, serialNumber)
                } else {
                    device.serial
                }
            }
            binding.tvDeviceSerial.text = snText
            // 已连接那一项 SN 加粗, 与"仅扫描到"的灰色信息区分开
            binding.tvDeviceSerial.paint.isFakeBoldText = connected
            // 存储大小只在已连接时显示实测值; 未连接 = 无实测数据, 整行留空 (不猜档位)
            binding.tvDeviceFlash.text = if (connected) {
                VerifyState.flashText(context, verifyResult?.displayFlashTotalBytes ?: 0L)
            } else {
                ""
            }
            binding.tvDeviceVerify.text = context.getString(
                R.string.verify_state_fmt,
                context.getString(VerifyState.textRes(if (connected) verifyResult else null))
            )
            binding.tvDeviceRssi.text = "${device.rssi} dBm"
        } else {
            binding.tvDeviceSerial.text = ""
            binding.tvDeviceSerial.paint.isFakeBoldText = false
            binding.tvDeviceFlash.text = ""
            binding.tvDeviceVerify.text = ""
            binding.tvDeviceRssi.text = ""
        }

        // 已连接：按钮变成不可点的"已连接"（断开入口在「已配对」栏，一处状态一个入口）
        binding.btnConnect.text = context.getString(
            if (connected) R.string.connected else R.string.action_connect
        )
        binding.btnConnect.isEnabled = !connected
    }
}
