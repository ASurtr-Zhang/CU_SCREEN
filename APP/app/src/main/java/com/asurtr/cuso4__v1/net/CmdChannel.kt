package com.asurtr.cuso4__v1.net

import com.asurtr.cuso4__v1.net.CmdApi.PendingResult
import kotlinx.coroutines.delay

/**
 * 被控端的**取件循环**：心跳 + 按服务器给的间隔轮询 `/cmd/pending`。
 *
 * 为什么单独抽成类：这段逻辑有三处"写错了不会立刻发现、但会让用户抱怨"的地方，
 * 必须能在 JVM 单测里钉死：
 *  1. **间隔必须照 `next_in_sec`**（控制器 2 分钟内有动作 ⇒ 1s，否则 ⇒ 10s）。
 *     写死 3 秒 = 每月约 260MB 流量；照做约 78~90MB；
 *  2. **`since` 只增不减**：用"已取到的最大 cmd_id"当游标，避免重复执行；
 *  3. **心跳 25s**（服务器 45s 判离线），且**连上/断开 BLE 时立刻补发一次**
 *     —— 否则服务器以为我还没连上设备，指令全被判 `state=6 离线`。
 *
 * 本类**不做执行**（那是 `CmdExecutor` 的事）、**不碰 UI**：它只负责"按时取件并回调"。
 */
/**
 * 限流退避：优先采用服务端 `retry_after_sec`（1..3600 秒），否则用调用方给的默认值。
 * 只影响等待时长，不改变业务成功/失败语义。
 */
internal fun retryDelaySec(
    failure: ApiFailure,
    fallback: Int = CmdApi.DEFAULT_NEXT_IN_SEC,
): Int {
    val retry = (failure as? ApiFailure.Business)?.retryAfterSec
    if (retry != null && retry > 0) return retry.coerceIn(1, 3600)
    return fallback.coerceAtLeast(1)
}

class CmdChannel(
    private val client: ServerClient,
    private val clientId: String,
    private val appVer: String,
    private val polled: suspend (PendingResult) -> Unit,
    private val onError: (ApiFailure) -> Unit = {},
    private val nowSec: () -> Long = { System.currentTimeMillis() / 1000 }
) {

    /** 当前 BLE 连着的设备（心跳要上报；null = 没连） */
    @Volatile
    var heldSn: Long? = null
        private set

    @Volatile
    var heldUserBytes: Long? = null
        private set

    @Volatile
    var fwVer: String? = null
        private set

    @Volatile
    var deviceState: Int? = null
        private set

    /** "允许被远程控制"开关（关掉后服务器不再派发；本地也停止执行） */
    @Volatile
    var agentEnabled: Boolean = true
        private set

    /** 轮询游标：已取到的最大 `cmd_id`（**只增不减**） */
    private var since: Long = 0L

    /** 下一次心跳的到期时刻（秒） */
    private var nextHeartbeatSec: Long = 0L

    /** 诊断计数（不含敏感信息） */
    var pollCount: Int = 0
        private set
    var lastNextInSec: Int = CmdApi.DEFAULT_NEXT_IN_SEC
        private set

    /** BLE 状态变化时调用（连上/断开/换设备/读到容量或固件版本/0x27 三态变化） */
    fun updateDevice(
        heldSn: Long?,
        heldUserBytes: Long? = this.heldUserBytes,
        fwVer: String? = this.fwVer,
        deviceState: Int? = this.deviceState
    ) {
        val changed = this.heldSn != heldSn ||
            this.heldUserBytes != heldUserBytes ||
            this.fwVer != fwVer ||
            // E15: 播放/暂停/空闲三态一变也要立刻上报，否则联控界面要等下一次 25s 心跳
            this.deviceState != deviceState
        this.heldSn = heldSn
        this.heldUserBytes = heldUserBytes
        this.fwVer = fwVer
        this.deviceState = deviceState
        // 设备连接状态一变就立刻补发心跳：否则服务器不知道"现在这台设备有人守着"
        if (changed) nextHeartbeatSec = 0L
    }

    fun setAgentEnabled(enabled: Boolean) {
        if (agentEnabled != enabled) {
            agentEnabled = enabled
            nextHeartbeatSec = 0L      // 开关一变立刻上报，别让服务器继续派发
        }
    }

    /** 轮询游标（重连后想续上就用它；正常情况不用管） */
    fun currentSince(): Long = since

    /** 从存档恢复游标（进程重启后不重复执行老指令） */
    fun restoreSince(value: Long) {
        if (value > since) since = value
    }

    /**
     * 跑一轮"该发心跳就发心跳，然后取件"。
     *
     * 循环与延时由调用方（`AgentService`）控制，这里只做**一次**：
     * 好处是单测能精确控制时间，不用跟真实定时器打交道。
     *
     * @return 本轮结束到下一轮之间应当等待的秒数
     */
    suspend fun tick(): Int {
        val now = nowSec()

        if (now >= nextHeartbeatSec) {
            try {
                val ack = PresenceApi.beat(
                    client = client,
                    clientId = clientId,
                    appVer = appVer,
                    heldSn = heldSn,
                    heldUserBytes = heldUserBytes,
                    fwVer = fwVer,
                    deviceState = deviceState,
                    agentEnabled = agentEnabled
                )
                nextHeartbeatSec = now + ack.nextInSec
            } catch (e: ApiException) {
                // 心跳失败不打扰用户（服务器离线/无网时静默重试），但下一次要早点试
                onError(e.failure)
                nextHeartbeatSec = now + retryDelaySec(e.failure, HEARTBEAT_RETRY_SEC.toInt())
            }
        }

        // 关了"允许被远程控制"就不取件（服务器也不会派，但少一次请求）
        if (!agentEnabled) return CmdApi.DEFAULT_NEXT_IN_SEC

        return try {
            val result = CmdApi.pending(client, clientId, since)
            pollCount++
            lastNextInSec = result.nextInSec
            result.cmds.maxOfOrNull { it.cmdId }?.let { maxId ->
                // 游标只前进：服务器按 cmd_id 升序回，取最大值最稳
                if (maxId > since) since = maxId
            }
            polled(result)
            result.nextInSec
        } catch (e: ApiException) {
            onError(e.failure)
            // 失败退避：按省流量那一档等，别在断网时死循环打服务器
            retryDelaySec(e.failure)
        }
    }

    /** 反复跑 [tick]，直到 [isActive] 变 false（`AgentService` 用它） */
    suspend fun run(isActive: () -> Boolean) {
        while (isActive()) {
            val waitSec = tick()
            // 分片睡眠：这样退出时最多等 200ms，而不是整整 10 秒
            var slept = 0
            while (slept < waitSec * 1000 && isActive()) {
                delay(SLICE_MS)
                slept += SLICE_MS.toInt()
            }
        }
    }

    companion object {
        /** 心跳失败后的重试间隔（比正常 25s 短，尽快恢复在线状态） */
        const val HEARTBEAT_RETRY_SEC = 10L

        /** 睡眠分片（便于快速响应停止请求） */
        private const val SLICE_MS = 200L
    }
}
