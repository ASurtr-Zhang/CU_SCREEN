package com.asurtr.cuso4ext.glasses

/**
 * 配对设备六状态判定（E2-D5；迁移自宿主 `ui/device/DeviceState.kt` 的 **纯判定部分**）。
 *
 * 只保留 `resolve`：真正的状态机/文案/按钮权限仍属宿主 UI；ext 屏渲染只需要"当前行状态"。
 */
import com.asurtr.cuso4ext.R

object DeviceStates {

    /** 六状态副标题（与宿主同资源名；文案已迁入 ext）。 */
    fun subtitleRes(state: PairedState): Int = when (state) {
        PairedState.S1 -> R.string.device_state_s1_not_found
        PairedState.S2 -> R.string.device_state_s2_available
        PairedState.S3 -> R.string.device_state_s3_connected
        PairedState.S4 -> R.string.device_state_s4_group_managed
        PairedState.S5 -> R.string.device_state_s5_group_offline
        PairedState.S6 -> R.string.device_state_s6_remote_executing
    }


    fun resolve(
        discovered: Boolean,
        connected: Boolean,
        groupManaged: Boolean,
        remoteExecuting: Boolean,
    ): PairedState {
        if (groupManaged) {
            if (connected && remoteExecuting) return PairedState.S6
            if (!discovered) return PairedState.S5
            return PairedState.S4
        }
        return when {
            connected -> PairedState.S3
            discovered -> PairedState.S2
            else -> PairedState.S1
        }
    }
}
