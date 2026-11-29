package com.asurtr.cuso4__v1.glasses

import com.asurtr.cuso4__v1.glasses.voice.DeviceRef

/**
 * 切换屏高亮轮选的**纯算术**（P3 ⑤）。
 *
 * 语音“上一台/下一台/切换到第 N 台”复用 P5c 意图；这里只决定 `>` 应该落在哪一行，
 * 真正的设备切换仍由 `AppVoiceCommandHost` 走 `ConnectionArbiter.requestUserConnect`。
 *
 * 口径：
 *  · [DeviceRef.Prev]/[DeviceRef.Next] 循环（第 1 台再上一台 = 最后一台）；
 *  · [DeviceRef.Index] 1 基，越界钳到 `[0, size-1]`（不越界崩溃）；
 *  · 当前/产品名保持当前高亮；
 *  · 空列表返回 0（屏上另有“还没有已配对设备”）。
 */
object GlassesSwitchHighlight {

    fun target(current: Int, size: Int, device: DeviceRef): Int {
        if (size <= 0) return 0
        val safeCurrent = current.coerceIn(0, size - 1)
        return when (device) {
            is DeviceRef.Index -> (device.oneBased - 1).coerceIn(0, size - 1)
            DeviceRef.Prev -> if (safeCurrent <= 0) size - 1 else safeCurrent - 1
            DeviceRef.Next -> if (safeCurrent >= size - 1) 0 else safeCurrent + 1
            DeviceRef.Current, DeviceRef.Product -> safeCurrent
        }
    }
}
