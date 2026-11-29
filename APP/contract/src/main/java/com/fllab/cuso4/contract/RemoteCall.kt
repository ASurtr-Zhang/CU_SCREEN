package com.fllab.cuso4.contract

import android.os.DeadObjectException
import android.os.RemoteException
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * 跨进程同步调用的超时封装（E0 骨架，两端共用）。
 *
 * AIDL 同步方法本身**没有超时参数**；ext 调用 host 的 `attach/requestDeviceFacts/
 * executeCommand` 时，如果 host 主线程卡死，Binder 调用会一直等。本工具用 daemon
 * 线程 + `Future.get(timeout)` 给调用侧一个上限，超时映射 [ErrorCode.TIMEOUT]。
 *
 * 注意：
 *  - 超时**只放弃等待**，不能真正取消远端执行；长任务必须靠 requestId + 最终结果，
 *    不能反复重发（设计 §4.4）；
 *  - 不要在持锁/主线程等待长任务时使用（会 ANR）；用于短握手/短查询；
 *  - 本类本身不依赖 Binder，JVM 单测可直接覆盖超时/异常映射。
 */
object RemoteCall {

    /**
     * 在 [timeoutMs] 内执行 [call]。
     *
     * @throws RemoteTimeoutException 超时/中断（已取消 Future）
     * @throws Throwable [call] 抛出的原始异常（原样透传）
     */
    @JvmStatic
    fun <T> withTimeout(timeoutMs: Long, call: () -> T): T {
        require(timeoutMs > 0) { "timeoutMs must be > 0" }
        val task = FutureTask(Callable { call() })
        val thread = Thread(task, "contract-remote-call").apply {
            isDaemon = true
        }
        thread.start()
        return try {
            task.get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (e: TimeoutException) {
            task.cancel(true)
            throw RemoteTimeoutException(timeoutMs, e)
        } catch (e: InterruptedException) {
            task.cancel(true)
            Thread.currentThread().interrupt()
            throw RemoteTimeoutException(timeoutMs, e)
        } catch (e: ExecutionException) {
            throw e.cause ?: e
        }
    }

    /** 把常见跨进程异常映射成契约错误码（同步 catch 时用）。 */
    @JvmStatic
    fun codeOf(throwable: Throwable): ErrorCode = when (throwable) {
        is RemoteTimeoutException -> ErrorCode.TIMEOUT
        is DeadObjectException -> ErrorCode.BINDER_DEAD
        is RemoteException -> ErrorCode.REMOTE_EXCEPTION
        else -> ErrorCode.INTERNAL
    }

    /** 把“是否还活着”的探测包一层，避免 DeadObjectException 冒泡。 */
    @JvmStatic
    fun isAlive(binder: android.os.IBinder?): Boolean {
        if (binder == null) return false
        return try {
            binder.isBinderAlive && binder.pingBinder()
        } catch (e: RemoteException) {
            false
        }
    }
}

/**
 * 同步调用超过 [timeoutMs]（或等待线程被中断）。
 *
 * 调用方应映射为 [ErrorCode.TIMEOUT] 并放弃本次等待；不要立刻重发长任务。
 */
class RemoteTimeoutException(
    val timeoutMs: Long,
    cause: Throwable? = null,
) : RuntimeException("remote call timeout after ${timeoutMs}ms", cause)
