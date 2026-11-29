package com.asurtr.cuso4__v1.ble

/**
 * 过温拒写的**信号计数器**（纯 Kotlin，可 JVM 单测）。
 *
 * 固件 V4.12.0 的约定（`ble_protocol.c` 的过温门禁）：
 *  · 过温期间**每一条**被拒的写命令都会回 `NACK 0x07`（前提是帧带 `FLAG_ACK_REQ`，
 *    APP 所有下行帧默认都带 —— 见 `ProtocolHelper.makeFrame` 的默认参数）；
 *  · 每个过温周期**补发一次** `0x31` 事件 6（"已停止播放"），作为独立于 NACK 的证据链。
 *
 * 所以"一次写有没有被过温拒绝"不能只看 `BLEClient.write()`（它只表示帧排进了队列），
 * 必须在写下去之后观察这两个信号。本类只做一件事：每见到一个过温信号就把代数 +1；
 * 写之前记下代数、写之后看代数有没有变 —— 变了就是被拒。
 *
 * 用"代数"而不是布尔位：过温恢复后不需要任何人清标志，下一次写自然以新代数为基准，
 * 不会出现"曾经过热 ⇒ 永远失败"的粘滞状态。
 */
internal class OverheatTracker {

    /** NACK 0x07 与事件 6 共用的信号代数（只在 GATT 回调线程递增） */
    @Volatile
    var generation: Long = 0L
        private set

    /** 处理一条 `NACK 0x05` 的错误码；返回 true = 这是一个过温信号 */
    fun onNack(errorCode: Byte): Boolean {
        if (errorCode != BLEConstants.NACK_ERR_OVERHEAT) return false
        generation++
        return true
    }

    /** 处理一条 `0x31` 事件码；返回 true = 这是一个过温信号 */
    fun onEvent(eventCode: Int): Boolean {
        if (eventCode != BLEConstants.EVENT_STOPPED) return false
        generation++
        return true
    }
}
