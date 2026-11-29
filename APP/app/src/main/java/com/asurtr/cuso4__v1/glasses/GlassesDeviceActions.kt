package com.asurtr.cuso4__v1.glasses

import com.asurtr.cuso4__v1.CUSO4Application
import com.asurtr.cuso4__v1.ble.ProtocolHelper

/**
 * 眼镜手势要执行的**少量设备动作**（P2 只做能安全验证的）：
 *  · 暂停/继续 = 既有 `0x23` 命令通道（与 `ControlViewModel.pausePlayback/resumePlayback` 同一条）；
 *  · 切换设备 = 既有 `ConnectionArbiter.requestUserConnect`（设备切换唯一入口）。
 *
 * 抽接口是为了让控制器可在 JVM 单测里注入假实现（不碰 BLE/仲裁器）。
 */
interface GlassesDeviceActions {

    /** 发 `0x23`：`pause=true` 暂停，`false` 继续。返回 false = 写失败/链路不可用。 */
    fun pauseResume(pause: Boolean): Boolean

    /** 经仲裁器切换/连接目标设备；返回 false = 被拒或参数非法。 */
    fun switchDevice(mac: String): Boolean
}

/** 生产实现：只复用既有通道，不新增 BLE 帧/状态机。 */
class AppGlassesDeviceActions(
    private val app: CUSO4Application,
) : GlassesDeviceActions {

    override fun pauseResume(pause: Boolean): Boolean = runCatching {
        app.bleClient.write(ProtocolHelper.makePauseResume(if (pause) 0 else 1))
        app.bleClient.isConnected()
    }.getOrDefault(false)

    override fun switchDevice(mac: String): Boolean = runCatching {
        app.connectionArbiter.requestUserConnect(mac).accepted
    }.getOrDefault(false)
}
