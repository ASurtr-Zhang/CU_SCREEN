package com.fllab.cuso4.contract

import android.os.IBinder
import android.os.RemoteException

/**
 * `IBinder.DeathRecipient` 的安全封装（E0 骨架）。
 *
 * 典型用法（host 侧）：
 * ```
 * val watcher = BinderDeathWatcher("ext") { tag -> /* EXT_LOST，post 主线程 */ }
 * watcher.watch(ext.asBinder())
 * ...
 * watcher.unwatch()
 * ```
 *
 * 约定：
 *  - `linkToDeath` 成功才认为“已看护”；Binder 已死会抛 [RemoteException]，返回 false；
 *  - 死亡回调可能来自任意 Binder 线程，**必须 post 主线程**再改状态；
 *  - 重复 watch 同一个 binder 是幂等的；换 binder 会先解绑旧的；
 *  - 回调只发一次；之后 [isWatching] 为 false。
 *
 * @see Contract TIMEOUT_* / WATCHDOG_INTERVAL_MS
 * @see _audit/CONTRACT_AIDL_说明.md “死亡/重连”一节
 */
class BinderDeathWatcher(
    private val tag: String = "binder",
    private val onDeath: (String) -> Unit,
) {

    private val lock = Any()
    private var target: IBinder? = null

    private val recipient = IBinder.DeathRecipient {
        val notify = synchronized(lock) {
            val hadTarget = target != null
            target = null
            hadTarget
        }
        if (notify) {
            // 不持锁回调，避免调用方在回调里 unwatch/重新 watch 死锁。
            onDeath(tag)
        }
    }

    /** 开始看护；返回是否成功。null/已死 binder 返回 false。 */
    fun watch(binder: IBinder?): Boolean {
        if (binder == null) return false
        synchronized(lock) {
            if (target === binder) return true
            unwatchLocked()
            return try {
                binder.linkToDeath(recipient, 0)
                target = binder
                true
            } catch (e: RemoteException) {
                false
            }
        }
    }

    /** 解除看护；返回是否真的解绑了。 */
    fun unwatch(): Boolean = synchronized(lock) { unwatchLocked() }

    /** 当前是否在看护。 */
    @get:Synchronized
    val isWatching: Boolean
        get() = target != null

    private fun unwatchLocked(): Boolean {
        val binder = target ?: return false
        target = null
        return try {
            binder.unlinkToDeath(recipient, 0)
            true
        } catch (e: RemoteException) {
            false
        }
    }
}

/** 安全 linkToDeath（binder 已死/异常返回 false）。 */
fun linkToDeathQuietly(binder: IBinder?, recipient: IBinder.DeathRecipient): Boolean {
    if (binder == null) return false
    return try {
        binder.linkToDeath(recipient, 0)
        true
    } catch (e: RemoteException) {
        false
    }
}

/** 安全 unlinkToDeath（未注册/已死返回 false，不抛）。 */
fun unlinkToDeathQuietly(binder: IBinder?, recipient: IBinder.DeathRecipient): Boolean {
    if (binder == null) return false
    return try {
        binder.unlinkToDeath(recipient, 0)
        true
    } catch (e: RemoteException) {
        false
    }
}

/**
 * Binder 存活探测（轻量；不做跨进程业务调用）。
 *
 * `pingBinder()` 对本地 Binder 恒 true；仅用于快速排除“已死”的代理，
 * 不能替代 [Contract.TIMEOUT_PING_MS] 的业务 ping。
 */
object BinderLiveness {

    @JvmStatic
    fun isAlive(binder: IBinder?): Boolean {
        if (binder == null) return false
        return try {
            binder.isBinderAlive && binder.pingBinder()
        } catch (e: RemoteException) {
            false
        }
    }
}
