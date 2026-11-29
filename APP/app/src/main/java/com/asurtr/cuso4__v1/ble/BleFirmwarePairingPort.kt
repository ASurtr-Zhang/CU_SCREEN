package com.asurtr.cuso4__v1.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.util.Log
import java.util.Locale

/**
 * 配对/绑定操作的真实实现（配对模型 V2；契约 `_audit/DESIGN_配对模型_V2_实现.md` §3.3）。
 *
 * 「删除设备」= 耳机「忘记此设备」：
 *  1. **当前连接目标就是这台** ⇒ 下发 `0x12 sub=0x01`，最多等 `0x13` 或
 *     [BLEConstants.PAIRING_FORGET_REPLY_TIMEOUT_MS]（先让设备受理"清绑定 + 回配对模式"，
 *     再断开，否则命令可能还没发出去链路就没了）；
 *  2. 移除手机侧系统绑定（`BluetoothDevice.removeBond()`），失败只记录日志，
 *     调用方仍按用户意图清本地记录并给出对应文案。
 *
 * ⚠ [forgetDevice] 会**阻塞调用线程**（最长 300ms）等 0x13 —— 调用方
 * `PairedDeviceRegistry.delete` 必须在后台线程执行（生产 = `DeviceViewModel` 的 IO 协程）。
 */
class BleFirmwarePairingPort(private val bleClient: BLEClient) : FirmwarePairingPort {

    companion object {
        private const val TAG = "BlePairingPort"
    }

    /**
     * 下发"忘记设备"命令（0x12 sub=0x01）并等待 0x13 应答。
     *
     * @return true = 设备已受理（`status == PAIRING_STATUS_OK`）；未连接/非当前目标/超时/
     *         设备拒绝 ⇒ false（调用方据此提示"删除失败，请连按设备按键 5 次"）
     */
    override fun forgetDevice(mac: String): Boolean {
        val target = mac.trim().uppercase(Locale.ROOT)
        if (target.isEmpty()) return false
        val current = bleClient.getLastConnectedMac()?.trim()?.uppercase(Locale.ROOT)
        if (!bleClient.isConnected() || current != target) {
            Log.d(TAG, "忘记设备跳过：当前连接=${current ?: "无"}, 目标=$target")
            return false
        }
        val reply = bleClient.sendPairingCommandAndAwaitReply(
            BLEConstants.PAIRING_SUB_FORGET,
            BLEConstants.PAIRING_FORGET_REPLY_TIMEOUT_MS
        )
        if (reply == null) {
            Log.w(
                TAG,
                "忘记设备无应答（${BLEConstants.PAIRING_FORGET_REPLY_TIMEOUT_MS}ms 内未收到 0x13）"
            )
            return false
        }
        val accepted = reply.status == BLEConstants.PAIRING_STATUS_OK
        Log.d(
            TAG,
            "忘记设备应答: status=${reply.status}, pairing=${reply.pairing}, " +
                    "bond_count=${reply.bondCount}, accepted=$accepted"
        )
        return accepted
    }

    /**
     * 移除手机侧系统绑定。本机本来就没有绑定时返回 true（"本机侧忘记"这个目标已达成）。
     *
     * `BluetoothDevice.removeBond()` **不是公开 SDK API**（系统隐藏方法），只能反射调用；
     * 反射被系统拦截/机型没有该方法时如实返回 false —— 上层仍按用户意图清本地记录，
     * 但不会把"设备已回配对模式"当既成事实。
     */
    @SuppressLint("MissingPermission")
    override fun removeBond(mac: String): Boolean {
        val target = mac.trim()
        if (target.isEmpty()) return false
        val device = bleClient.getRemoteDevice(target) ?: run {
            Log.d(TAG, "移除系统绑定跳过：无法解析地址 $target")
            return false
        }
        return try {
            if (device.bondState != BluetoothDevice.BOND_BONDED) {
                Log.d(TAG, "移除系统绑定跳过：$target 本机无绑定")
                return true
            }
            @Suppress("UNCHECKED_CAST")
            val removed = device.javaClass.getMethod("removeBond").invoke(device) as? Boolean ?: false
            Log.d(TAG, "移除系统绑定: $target => $removed")
            removed
        } catch (t: Throwable) {
            // 权限缺失/系统隐藏 API 拦截都不能让删除流程崩掉：上层仍会清本地记录
            Log.w(TAG, "移除系统绑定失败: ${t.javaClass.simpleName}")
            false
        }
    }
}
