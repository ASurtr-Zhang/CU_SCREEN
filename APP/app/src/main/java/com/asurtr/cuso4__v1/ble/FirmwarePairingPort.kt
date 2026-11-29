package com.asurtr.cuso4__v1.ble

/**
 * **配对/绑定操作接缝**（配对模型 V2 V7.0.0；契约 `_audit/DESIGN_配对模型_V2_实现.md` §3.2/§3.3）。
 *
 * 为什么是端口：`PairedDeviceRegistry` 是纯 JVM 可单测的逻辑，不能直接碰 Android 的
 * `BluetoothDevice` / `BLEClient`。两个动作各是一个可替换实现：
 *  · [forgetDevice] —— BLE 命令（0x12 sub=0x01，等 0x13 或 300ms），**只有已连接目标**才能发；
 *  · [removeBond] —— 手机侧系统绑定（`BluetoothDevice.removeBond()`）。
 *
 * 生产实现是 [BleFirmwarePairingPort]（依赖 [BLEClient]）；单测用假实现钉删除顺序。
 */
interface FirmwarePairingPort {

    /**
     * 请求设备**清除本机绑定并回到配对模式**（耳机式"忘记此设备"）。
     *
     * 语义 = "命令已被设备受理"（0x13 `status == OK`），不是"设备已经回配对模式"。
     * 超时/未连接/设备拒绝都返回 false（**不假装成功**）。
     */
    fun forgetDevice(mac: String): Boolean

    /**
     * 移除手机侧的**系统 BLE 绑定**（`BluetoothDevice.removeBond()`）。
     *
     * @return true = 已移除或本来就没有绑定（本机侧目标已达成）；false = 移除请求失败
     */
    fun removeBond(mac: String): Boolean
}

/**
 * 未装配实现：**不下发任何命令、如实返回 false**。
 *
 * 生产路径在 `CUSO4Application` 里装的是 [BleFirmwarePairingPort]；这个实现只留给
 * 单测/降级装配（例如没有蓝牙适配器的环境），绝不假装成功。
 */
object NoopFirmwarePairingPort : FirmwarePairingPort {
    override fun forgetDevice(mac: String): Boolean = false
    override fun removeBond(mac: String): Boolean = false
}
