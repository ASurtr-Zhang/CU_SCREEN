package com.asurtr.cuso4__v1.ble

/**
 * 单次 GATT 写的看门狗（纯 Kotlin，可 JVM 单测）。
 *
 * 为什么需要它：`onCharacteristicWrite` 是写队列**唯一**的释放点。真机上回调可能丢失
 * （链路僵死 / 系统 BLE 栈丢了 GATT 事件），一旦丢失，`isWriting` 会永远为 true，
 * 其后所有写（含 `0x20` 擦除、`0x01` 文件头）都只会排队、设备侧毫无感知 ——
 * 表现就是"传输永远停在 0%"。
 *
 * 这里把"到点触发回调"与 Android `Handler` 解耦：生产代码用 `Handler.postDelayed`，
 * 单测用假调度器直接 `run()` 到点动作，从而把"超时必须触发"钉死在 JVM 上。
 *
 * @param timeoutMs 超时时长
 * @param post 投递一个延时任务（生产 = `handler.postDelayed(runnable, delayMs)`）
 * @param remove 撤销一个尚未执行的任务（生产 = `handler.removeCallbacks(runnable)`）
 * @param onTimeout 到点仍未撤销时的动作（生产 = 清写队列 + 通知传输层失败）
 */
internal class WriteWatchdog(
    private val timeoutMs: Long,
    private val post: (Runnable, Long) -> Unit,
    private val remove: (Runnable) -> Unit,
    private val onTimeout: () -> Unit
) {

    private var pending: Runnable? = null

    /** 当前是否有一个等待回调的写（测试与日志用） */
    val isArmed: Boolean get() = pending != null

    /** 开始一次写的等待；重复 arm 会先撤掉上一次（同一时刻只有一次在途写） */
    fun arm() {
        disarm()
        val runnable = object : Runnable {
            override fun run() {
                // 已被 disarm 的任务即使被调度器"取出后才执行"也不能再触发
                if (pending !== this) return
                pending = null
                onTimeout()
            }
        }
        pending = runnable
        post(runnable, timeoutMs)
    }

    /** 回调到达 / 清空队列 / 断连时撤销；已到点的任务不会再触发 */
    fun disarm() {
        pending?.let(remove)
        pending = null
    }
}
