package com.asurtr.cuso4__v1.ble

import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData

/**
 * BLE **单连接槽**的统一仲裁器（需求 `REQ_设备页重构_配对模型_组远控_V1.md` §5；B0）。
 *
 * 为什么必须只有这一个：BLE 物理上同时只能连一台设备，而链路有三种使用者 ——
 * 用户手动连接/切换、本地文件传输（`.cu` / OTA）、组远控指令。三处各写一套
 * `connect()/disconnect()` 必然出现"远控刚连上、本地又把它换掉"的竞态。这里把
 * "谁在用链路"收敛成**唯一状态机**；所有入口都必须经过它（B1 再补 UI 接线）。
 *
 * ```
 * IDLE ──用户连接──> CONNECTING ──connected──> CONNECTED ──传输开始──> TRANSFERRING
 *   ▲                    │                        │                       │
 *   │                    └──失败/断开──> IDLE      └──远控指令──> REMOTE_EXECUTING
 *   │                                                    ▲                  │
 *   ├──恢复失败 / 无本地设备── CONNECTING ◄──远控结束─────┘                  │
 *   │                                                                       │
 *   └────────────── BLOCKED_WAITING ◄──本地传输中收到远控──────────────────────┘
 *                    │
 *                    └──传输结束──> 断开本地设备 → 连组设备 → REMOTE_EXECUTING
 * ```
 *
 * ### 优先级（严格）
 * 1. **组远控 > 用户手动**：`REMOTE_EXECUTING` / `BLOCKED_WAITING` 期间
 *    [requestUserConnect] 与 [requestDisconnect] 一律拒绝（[RejectReason.REMOTE_OCCUPIED]）；
 * 2. **本地传输不可被打断**：`TRANSFERRING` 期间用户切换设备被拒（[RejectReason.TRANSFER_IN_PROGRESS]）；
 *    远控指令到达则进入 [State.BLOCKED_WAITING]，传输一结束**立即**切到组设备执行；
 * 3. **远控结束必须归还**：断开组设备并连接**第一个本地设备**；没有本地设备就回 [State.IDLE]，
 *    不与任何硬件保持连接。
 * 4. **单链路不自动接管**（§12 耳机范式）：[requestExternalConnect] 在已连其它设备时默认拒绝
 *    （[RejectReason.NOT_TAKEN_OVER]）；用户主动切换仍走 [requestUserConnect]（B1 设备页）。
 *
 * ### 线程 / 重入
 * 所有入口在同一把锁上串行化（状态读写原子），**副作用（连接 / 断开 / 执行）一律放到锁外**。
 * 因此 `connectAction` 内同步回调 [notifyConnected]、执行器同步回调结果、或任何回调里再次
 * 调用本类，都不会死锁，也不会读到"改了一半"的状态。状态通过 `postValue` 投递（主线程），
 * B1 的界面直接 observe 即可。
 *
 * @param connectAction 发起/替换 BLE 连接（Application 里转到 `BLEClient.connect`）。
 *   约定：**它必须能替换现有连接**（`BLEClient.connect` 内部会先释放旧 GATT）。
 * @param disconnectAction 主动断开（Application 里转到 `BLEClient.disconnect`）。
 * @param localDeviceMacs **本地已配对**设备 MAC（用户可见顺序）；空 = 无本地设备。
 *   B0 还没有配对模型（固件侧延后），生产装配给空列表；B1 接配对记录后由它提供。
 *   提供者必须快速、无副作用（会在状态机锁内被读取）。
 * @param remoteExecutor 组远控执行器（B1 由 `AgentService` / `CmdExecutor` 接入）。
 *   未接线时如实回 [RemoteResult.Failed]，绝不假装成功。
 * @param connectTimeoutMs CONNECTING 超时预算（§12.1 参数化；计时由 BLE 层 / B1 驱动）。
 * @param reconnectBackoffMs 断线重连退避基数（§12.1 参数化；重连由 BLE 层 / B1 驱动）。
 */
class ConnectionArbiter(
    private val connectAction: (mac: String) -> Unit,
    private val disconnectAction: () -> Unit,
    private val localDeviceMacs: () -> List<String> = { emptyList() },
    private val remoteExecutor: RemoteExecutor = RemoteExecutor { _, onResult ->
        onResult(RemoteResult.Failed("远控执行器未接线（B1）"))
    },
    val connectTimeoutMs: Long = DEFAULT_CONNECT_TIMEOUT_MS,
    val reconnectBackoffMs: Long = DEFAULT_RECONNECT_BACKOFF_MS
) {

    companion object {
        /** CONNECTING 超时预算的默认值（与 `BLEClient.CONNECT_TIMEOUT_MS` 同口径，便于 B1 对齐） */
        const val DEFAULT_CONNECT_TIMEOUT_MS = 10_000L

        /** 断线重连退避基数的默认值（B1 可按真机调参） */
        const val DEFAULT_RECONNECT_BACKOFF_MS = 2_000L

        /** "最近使用设备"只留最近 8 台（排序 / 回连用，B1 读取） */
        private const val RECENT_CAPACITY = 8
    }

    /**
     * 链路状态。需求原文用 `Idle / Connecting / Transferring / RemoteExecuting / Blocked`；
     * 这里额外显式区分 [CONNECTED]（已连但空闲）与 [BLOCKED_WAITING]（远控在等本地传输释放）。
     */
    enum class State {
        /** 没有连接、没有传输、没有远控 */
        IDLE,

        /** 正在连接（用户连接，或远控结束后的归还连接） */
        CONNECTING,

        /** 已连接，链路空闲 */
        CONNECTED,

        /** 本地文件传输中（`.cu` / OTA；含擦除阶段） */
        TRANSFERRING,

        /** 组远控执行中（含"正在连接组设备"与"正在执行指令"） */
        REMOTE_EXECUTING,

        /** 远控已排队，等本地传输结束（此时仍是本地连接） */
        BLOCKED_WAITING
    }

    /** 被拒绝的**明确原因**。文案由 UI 层映射成 zh/en 字符串（B0 不新增字符串资源）。 */
    enum class RejectReason {
        /** UI：正在传输中，不可更改设备 */
        TRANSFER_IN_PROGRESS,

        /** UI：正在执行远程指令，不可切换设备 */
        REMOTE_OCCUPIED,

        /** 目标 MAC 为空 / 非法 */
        INVALID_TARGET,

        /** 已有一条远控指令在排队/执行（远控串行，不并发） */
        REMOTE_BUSY,

        /** UI：当前已连接其他设备，请先在已配对栏切换（耳机式"不自动接管"） */
        NOT_TAKEN_OVER,

        /** P3：当前没有可用的已连接设备（眼镜分发用；不发起连接）。 */
        NOT_CONNECTED
    }

    /**
     * **本地分发**的判定结果（P3 §8.2；`DESIGN_眼镜集成_V2.md` R3）。
     *
     * 与 [UserRequest]/[RemoteResult] 的区别：它**只读**当前槽位，绝不连接/切换/改状态；
     * 眼镜拿它决定“能不能现在发”，执行仍复用既有 `DeviceGateway.playCu`。
     */
    sealed class LocalDispatch {
        /** 已连接且空闲：可以在这台 MAC 上执行本地分发。 */
        data class Ready(val mac: String) : LocalDispatch()

        /** 当前不能发；[reason] 是明确的拒绝原因。 */
        data class Rejected(val reason: RejectReason) : LocalDispatch()
    }

    /** 用户操作的受理结果（连接 / 断开共用；被拒时带 [RejectReason] 供 UI 提示）。 */
    sealed class UserRequest {
        object Accepted : UserRequest()

        data class Rejected(val reason: RejectReason) : UserRequest()

        val accepted: Boolean get() = this is Accepted

        fun rejectReason(): RejectReason? = (this as? Rejected)?.reason
    }

    /**
     * 远控指令在仲裁器里的**最小身份**：目标组设备 MAC + 不透明载荷。
     *
     * 仲裁器只解释 [targetMac]；[payload] 原样交给 [RemoteExecutor]（B1 用来传
     * `CmdApi.PendingCmd`），[id] 只用于日志/幂等排查。
     */
    data class RemoteCommand(
        val targetMac: String,
        val id: Long = 0L,
        val payload: Any? = null
    )

    /** 远控执行的最终结果（仲裁器对"BLE 异常"必须回 [Failed.deviceError] = true）。 */
    sealed class RemoteResult {
        object Ok : RemoteResult()

        /**
         * @param deviceError true = BLE / 连接层异常（需求里的"回报异常"）；
         *   false = 指令本身执行失败（例如设备擦除失败）。
         * @param detail 执行器自己的结构化结果（B1b 起是 `util.CmdExecutor.ExecOutcome`）。
         *   仲裁器**不解释**它，只原样带回给调用方 —— 这样 `AgentService` 仍能按既有
         *   `4xxx` 错误码上报（4004 擦除失败 / 4005 传输失败…），而不是被一句
         *   `deviceError` 盖成同一个笼统原因。用 `Any?` 是为了不让 `ble` 层依赖 `util/net`。
         */
        data class Failed(
            val reason: String,
            val deviceError: Boolean = false,
            val detail: Any? = null
        ) : RemoteResult()

        /** 仲裁器直接拒绝，指令**没有执行** */
        data class Rejected(val reason: RejectReason) : RemoteResult()
    }

    /** 远控执行接缝（B1 由 `AgentService` 的 `CmdExecutor` 实现；单测注入假执行器）。 */
    fun interface RemoteExecutor {
        fun execute(command: RemoteCommand, onResult: (RemoteResult) -> Unit)
    }

    private enum class ConnectPurpose { NONE, USER, RESTORE }

    private data class PendingRemote(
        val command: RemoteCommand,
        val onResult: (RemoteResult) -> Unit,
        val generation: Long
    )

    private val lock = Any()

    private var machineState = State.IDLE
    private var connectedMac: String? = null
    private var connectPurpose = ConnectPurpose.NONE
    private var userTargetMac: String? = null

    /** 本地传输中收到、等传输结束再执行的远控指令 */
    private var queuedRemote: PendingRemote? = null

    /** 已受理、尚未结束的远控指令（连接中或执行中） */
    private var activeRemote: PendingRemote? = null

    /** 是否已经连上远控目标（决定何时真正调用执行器） */
    private var remoteLinkReady = false

    /** 远控代数：迟到的执行器回调不能影响下一条指令 */
    private var remoteGeneration = 0L

    /** 正在执行"主动断开"副作用（同步回调 [notifyDisconnected] 不应改写状态） */
    @Volatile
    private var releasing = false

    /** 最近使用的设备 MAC（最新在前；B1 用于排序 / 回连，最多 [RECENT_CAPACITY] 台） */
    private val usedMacs = ArrayDeque<String>()

    private val _state = MutableLiveData(State.IDLE)

    /** 状态流（B1 的 UI observe 它；一次性读取用 [currentState]） */
    val state: LiveData<State> = _state

    /** 供 B1 观察；与 [state] 是同一个 LiveData。 */
    fun observe(): LiveData<State> = _state

    /** 同步读取当前状态（测试 / 后台线程判断用，不要用 LiveData 当同步状态源） */
    fun currentState(): State = synchronized(lock) { machineState }

    /** 当前连接（或最近一次确认连接）的 MAC；未连接为 null */
    fun currentMac(): String? = synchronized(lock) { connectedMac }

    /** 最近使用设备（最新在前；B1 的"已配对"排序 / 回连可用，需再与配对记录取交集） */
    fun recentlyUsedMacs(): List<String> = synchronized(lock) { usedMacs.toList() }

    /**
     * P3：**本地分发槽位判定**（只读，不改变状态机）。
     *
     * | 状态 | 结果 |
     * |---|---|
     * | `CONNECTED` + `connectedMac != null` | [LocalDispatch.Ready] |
     * | `TRANSFERRING` | `Rejected(TRANSFER_IN_PROGRESS)` |
     * | `REMOTE_EXECUTING` / `BLOCKED_WAITING` | `Rejected(REMOTE_OCCUPIED)` |
     * | `IDLE` / `CONNECTING` | `Rejected(NOT_CONNECTED)` |
     *
     * 眼镜分发**必须**经这里，但**绝不**因为分发而连接/切换设备；传输开始/结束仍由
     * `FileTransferManager` 的会话回调驱动 [notifyTransferStarted]/[notifyTransferFinished]。
     */
    fun requestLocalDispatch(): LocalDispatch = synchronized(lock) {
        when (machineState) {
            State.CONNECTED -> {
                val mac = connectedMac
                if (mac != null && mac.isNotBlank()) {
                    LocalDispatch.Ready(mac)
                } else {
                    LocalDispatch.Rejected(RejectReason.NOT_CONNECTED)
                }
            }

            State.TRANSFERRING ->
                LocalDispatch.Rejected(RejectReason.TRANSFER_IN_PROGRESS)

            State.REMOTE_EXECUTING, State.BLOCKED_WAITING ->
                LocalDispatch.Rejected(RejectReason.REMOTE_OCCUPIED)

            State.IDLE, State.CONNECTING ->
                LocalDispatch.Rejected(RejectReason.NOT_CONNECTED)
        }
    }

    // ══════════════════════════════════════════════════════════════════════
    // 用户操作
    // ══════════════════════════════════════════════════════════════════════

    /**
     * 用户主动连接 / 切换设备（B1 设备页的"连接"与"切换"都走这里）。
     *
     * 规则：
     *  · 传输中 ⇒ 拒绝 [RejectReason.TRANSFER_IN_PROGRESS]（"正在传输中，不可更改设备"）；
     *  · 远控执行 / 等待中 ⇒ 拒绝 [RejectReason.REMOTE_OCCUPIED]（远控优先级更高）；
     *  · 已连着同一台 ⇒ 受理但不重复发连接动作（幂等）；
     *  · 已连着**另一台** ⇒ 受理并切换（这是用户显式动作；第二方请求见 [requestExternalConnect]）。
     */
    fun requestUserConnect(mac: String): UserRequest = requestConnect(mac, external = false)

    /**
     * "第二方想连"的入口（§12 耳机范式：单链路默认拒绝接管）。
     *
     * 与 [requestUserConnect] 的唯一差别：已连着另一台设备、或正在连另一台时，
     * **默认拒绝**并回 [RejectReason.NOT_TAKEN_OVER]；用户主动切换仍走 [requestUserConnect]。
     * （B1 接入"另一台手机请求接管"时使用；当前 APP 没有该通路。）
     */
    fun requestExternalConnect(mac: String): UserRequest = requestConnect(mac, external = true)

    private fun requestConnect(mac: String, external: Boolean): UserRequest {
        val effects = mutableListOf<() -> Unit>()
        val result = synchronized(lock) {
            val trimmed = mac.trim()
            when {
                trimmed.isEmpty() -> UserRequest.Rejected(RejectReason.INVALID_TARGET)

                // b. 传输中不可更改设备
                machineState == State.TRANSFERRING ->
                    UserRequest.Rejected(RejectReason.TRANSFER_IN_PROGRESS)

                // d. 远控执行/等待期间禁止用户抢占
                machineState == State.REMOTE_EXECUTING || machineState == State.BLOCKED_WAITING ->
                    UserRequest.Rejected(RejectReason.REMOTE_OCCUPIED)

                // §12.1 单链路：第二方请求默认不接管
                external && machineState == State.CONNECTED &&
                    connectedMac != null && connectedMac != trimmed ->
                    UserRequest.Rejected(RejectReason.NOT_TAKEN_OVER)

                external && machineState == State.CONNECTING &&
                    userTargetMac != null && userTargetMac != trimmed ->
                    UserRequest.Rejected(RejectReason.NOT_TAKEN_OVER)

                // 已经连着目标：幂等受理，不再发一次 connect
                machineState == State.CONNECTED && connectedMac == trimmed -> UserRequest.Accepted

                // 正在连的正好是目标：幂等
                machineState == State.CONNECTING &&
                    connectPurpose == ConnectPurpose.USER && userTargetMac == trimmed ->
                    UserRequest.Accepted

                else -> {
                    connectPurpose = ConnectPurpose.USER
                    userTargetMac = trimmed
                    setStateLocked(State.CONNECTING, effects)
                    effects += { connectAction(trimmed) }
                    UserRequest.Accepted
                }
            }
        }
        effects.forEach { it() }
        return result
    }

    /**
     * 用户手动断开（"断开连接"按钮；**不影响配对记录**）。
     *
     * 远控执行 / 等待中拒绝（远控优先级更高，不能让用户把远控链路掐掉）。
     * 传输中允许断开：这是用户的明确动作，传输会由 `FileTransferManager` 如实收敛为失败。
     */
    fun requestDisconnect(): UserRequest {
        val effects = mutableListOf<() -> Unit>()
        val result = synchronized(lock) {
            when (machineState) {
                State.REMOTE_EXECUTING, State.BLOCKED_WAITING ->
                    UserRequest.Rejected(RejectReason.REMOTE_OCCUPIED)

                State.IDLE -> UserRequest.Accepted

                else -> {
                    connectPurpose = ConnectPurpose.NONE
                    userTargetMac = null
                    connectedMac = null
                    setStateLocked(State.IDLE, effects)
                    effects += { disconnectAction() }
                    UserRequest.Accepted
                }
            }
        }
        effects.forEach { it() }
        return result
    }

    // ══════════════════════════════════════════════════════════════════════
    // 组远控
    // ══════════════════════════════════════════════════════════════════════

    /**
     * 组远控指令到达（**优先级最高**）。线程安全，可来自网络线程。
     *
     * 规则（§5）：
     *  · `IDLE` / `CONNECTED` ⇒ 立即（必要时切换连接）连到 [RemoteCommand.targetMac] 并执行；
     *  · `TRANSFERRING`（本地） ⇒ 进入 [State.BLOCKED_WAITING]，**传输结束立即**切到组设备执行；
     *  · 已有远控在排队/执行 ⇒ 拒绝（[RemoteResult.Rejected] + [RejectReason.REMOTE_BUSY]）；
     *  · 目标为空 ⇒ 拒绝（[RejectReason.INVALID_TARGET]）；
     *  · 连接 / 执行层的 BLE 异常 ⇒ 回 [RemoteResult.Failed.deviceError] = true。
     *
     * @return true = 已受理（可能立即执行或排队）；false = 已拒绝（[onResult] 会收到 Rejected）。
     */
    fun requestRemoteExecute(
        command: RemoteCommand,
        onResult: (RemoteResult) -> Unit
    ): Boolean {
        val effects = mutableListOf<() -> Unit>()
        val accepted = synchronized(lock) {
            when {
                command.targetMac.isBlank() -> {
                    effects += { onResult(RemoteResult.Rejected(RejectReason.INVALID_TARGET)) }
                    false
                }

                machineState == State.REMOTE_EXECUTING || machineState == State.BLOCKED_WAITING -> {
                    effects += { onResult(RemoteResult.Rejected(RejectReason.REMOTE_BUSY)) }
                    false
                }

                else -> {
                    remoteGeneration++
                    val pending = PendingRemote(
                        command = command.copy(targetMac = command.targetMac.trim()),
                        onResult = onResult,
                        generation = remoteGeneration
                    )
                    if (machineState == State.TRANSFERRING) {
                        // c. 本地传输中：排队等待，不抢占
                        queuedRemote = pending
                        setStateLocked(State.BLOCKED_WAITING, effects)
                    } else {
                        startRemoteLocked(pending, effects)
                    }
                    true
                }
            }
        }
        effects.forEach { it() }
        return accepted
    }

    /** 开始执行一条远控：必要时先释放本地链路，再连到组设备；连上后由 [notifyConnected] 调执行器。 */
    private fun startRemoteLocked(pending: PendingRemote, effects: MutableList<() -> Unit>) {
        queuedRemote = null
        activeRemote = pending
        remoteLinkReady = false
        connectPurpose = ConnectPurpose.NONE
        userTargetMac = null
        setStateLocked(State.REMOTE_EXECUTING, effects)

        val target = pending.command.targetMac
        if (connectedMac == target) {
            // 已经连在组设备上（少见，但合法）：不重连，直接执行
            remoteLinkReady = true
            effects += { invokeRemoteExecutor(pending) }
            return
        }
        if (connectedMac != null) {
            connectedMac = null
            queueRelease(effects)
        }
        effects += { connectAction(target) }
    }

    private fun invokeRemoteExecutor(pending: PendingRemote) {
        val generation = pending.generation
        val onDone: (RemoteResult) -> Unit = { result -> finishRemote(generation, result) }
        try {
            remoteExecutor.execute(pending.command, onDone)
        } catch (e: Exception) {
            finishRemote(
                generation,
                RemoteResult.Failed(
                    "远控执行异常: ${e.message ?: e.javaClass.simpleName}",
                    deviceError = true
                )
            )
        }
    }

    /** 执行器回报结果（或 BLE 异常收敛）后的统一出口：回报 → 释放 → 归还本地设备。 */
    private fun finishRemote(generation: Long, result: RemoteResult) {
        val effects = mutableListOf<() -> Unit>()
        synchronized(lock) {
            val pending = activeRemote
            if (pending == null || pending.generation != generation) return
            finishRemoteLocked(pending, result, effects, releaseLink = true)
        }
        effects.forEach { it() }
    }

    /**
     * 远控收尾（已在锁内）：回报调用方 → 断开组设备 → 连第一个本地设备（无则 IDLE）。
     *
     * @param releaseLink true = 主动释放链路（执行完 / 执行异常）；false = 链路已经断开
     *   （[notifyDisconnected] 进来，不必再调一次 disconnect）。
     */
    private fun finishRemoteLocked(
        pending: PendingRemote,
        result: RemoteResult,
        effects: MutableList<() -> Unit>,
        releaseLink: Boolean
    ) {
        if (activeRemote?.generation != pending.generation) return
        activeRemote = null
        remoteLinkReady = false
        connectPurpose = ConnectPurpose.NONE
        userTargetMac = null

        val wasLinked = connectedMac != null && connectedMac == pending.command.targetMac
        connectedMac = null

        // 先回报结果（调用方可能立刻发起下一条指令；此时状态已确定，不会读到半截）
        effects += { pending.onResult(result) }
        if (releaseLink && wasLinked) queueRelease(effects)

        // e. 回到"第一个本地设备"；没有就空闲，不保持任何连接
        val fallback = firstLocalMacLocked()
        if (fallback != null) {
            connectPurpose = ConnectPurpose.RESTORE
            userTargetMac = fallback
            setStateLocked(State.CONNECTING, effects)
            effects += { connectAction(fallback) }
        } else {
            setStateLocked(State.IDLE, effects)
        }
    }

    // ══════════════════════════════════════════════════════════════════════
    // BLE / 传输层通知（最小接线：现有回调只调这几个方法）
    // ══════════════════════════════════════════════════════════════════════

    /**
     * 连接就绪（`BLEClient.connectionState == Connected` 时由 Application 转发）。
     *
     * · `REMOTE_EXECUTING` 且 MAC 是远控目标 ⇒ 真正调用远控执行器；
     * · `CONNECTING` ⇒ 用户/归还连接完成 ⇒ `CONNECTED`（**只认目标 MAC**，丢弃换设备途中的迟到回调）；
     * · `IDLE` ⇒ 外部（既有直连路径）连上了，如实跟踪为 `CONNECTED`；
     * · 其余状态只更新当前 MAC。
     */
    fun notifyConnected(mac: String?) {
        val trimmed = mac?.trim().orEmpty()
        if (trimmed.isEmpty()) return

        val effects = mutableListOf<() -> Unit>()
        synchronized(lock) {
            when (machineState) {
                State.REMOTE_EXECUTING -> {
                    val pending = activeRemote
                    if (pending != null && pending.command.targetMac == trimmed) {
                        connectedMac = trimmed
                        rememberUsedLocked(trimmed)
                        if (!remoteLinkReady) {
                            remoteLinkReady = true
                            effects += { invokeRemoteExecutor(pending) }
                        }
                    }
                    // 其它 MAC = 换设备过程中旧链路的迟到回调：忽略，不覆盖 connectedMac
                }

                State.CONNECTING -> {
                    val target = userTargetMac
                    if (target != null && target != trimmed) {
                        // 不是本次目标（换设备途中的迟到回调）：不认
                        return@synchronized
                    }
                    connectedMac = trimmed
                    connectPurpose = ConnectPurpose.NONE
                    userTargetMac = null
                    rememberUsedLocked(trimmed)
                    setStateLocked(State.CONNECTED, effects)
                }

                State.IDLE -> {
                    connectedMac = trimmed
                    rememberUsedLocked(trimmed)
                    setStateLocked(State.CONNECTED, effects)
                }

                State.CONNECTED, State.TRANSFERRING, State.BLOCKED_WAITING -> {
                    connectedMac = trimmed
                    rememberUsedLocked(trimmed)
                }
            }
        }
        effects.forEach { it() }
    }

    /**
     * 链路断开（`BLEClient.connectionState == Disconnected` 时由 Application 转发）。
     *
     * · 远控执行中 ⇒ 回报"设备连接已断开"（`deviceError = true`）并归还本地设备；
     * · 本地传输中收到远控（`BLOCKED_WAITING`）而链路先断 ⇒ 不再等传输回调，立即切组设备执行；
     * · 其余 ⇒ 回到 `IDLE`（传输失败由 `FileTransferManager` 自己收敛）。
     */
    fun notifyDisconnected() {
        val effects = mutableListOf<() -> Unit>()
        synchronized(lock) {
            if (releasing) return

            when (machineState) {
                State.REMOTE_EXECUTING -> {
                    val pending = activeRemote
                    if (pending != null) {
                        finishRemoteLocked(
                            pending,
                            RemoteResult.Failed("设备连接已断开", deviceError = true),
                            effects,
                            releaseLink = false
                        )
                    } else {
                        connectedMac = null
                        setStateLocked(State.IDLE, effects)
                    }
                }

                State.BLOCKED_WAITING -> {
                    connectedMac = null
                    val pending = queuedRemote
                    if (pending != null) {
                        startRemoteLocked(pending, effects)
                    } else {
                        setStateLocked(State.IDLE, effects)
                    }
                }

                State.CONNECTING -> {
                    connectPurpose = ConnectPurpose.NONE
                    userTargetMac = null
                    connectedMac = null
                    setStateLocked(State.IDLE, effects)
                }

                State.CONNECTED, State.TRANSFERRING -> {
                    connectedMac = null
                    setStateLocked(State.IDLE, effects)
                }

                State.IDLE -> Unit
            }
        }
        effects.forEach { it() }
    }

    /**
     * BLE 异常（写超时 / 连接失败等，由 Application 转发）。
     *
     * 只有"用户连接中"与"远控执行中"需要在这里收敛；本地传输中的异常由
     * `FileTransferManager` 自己进 `ERROR`（避免一条链路故障被报两次）。
     */
    fun notifyError(reason: String? = null) {
        val text = reason?.takeIf { it.isNotBlank() } ?: "BLE 异常"
        val effects = mutableListOf<() -> Unit>()
        synchronized(lock) {
            when (machineState) {
                State.REMOTE_EXECUTING -> {
                    val pending = activeRemote
                    if (pending != null) {
                        finishRemoteLocked(
                            pending,
                            RemoteResult.Failed(text, deviceError = true),
                            effects,
                            releaseLink = true
                        )
                    } else {
                        connectedMac = null
                        setStateLocked(State.IDLE, effects)
                    }
                }

                State.CONNECTING -> {
                    connectPurpose = ConnectPurpose.NONE
                    userTargetMac = null
                    connectedMac = null
                    setStateLocked(State.IDLE, effects)
                }

                // 传输中/已连接：交给既有的传输/连接收敛路径，不在这里抢状态
                else -> Unit
            }
        }
        effects.forEach { it() }
    }

    // ══════════════════════════════════════════════════════════════════════
    // 本地文件传输（唯一信号源 = FileTransferManager 的"会话开始/结束"）
    // ══════════════════════════════════════════════════════════════════════

    /** 本地传输开始（含擦除阶段；由 `FileTransferManager` 的会话回调转发）。 */
    fun notifyTransferStarted() {
        val effects = mutableListOf<() -> Unit>()
        synchronized(lock) {
            // 远控自己的 .cu 传输不能把 REMOTE_EXECUTING 改写成 TRANSFERRING
            if (machineState == State.CONNECTED) setStateLocked(State.TRANSFERRING, effects)
        }
        effects.forEach { it() }
    }

    /**
     * 本地传输结束（完成 / 失败 / 取消都算；由 `FileTransferManager` 的会话回调转发）。
     *
     * `BLOCKED_WAITING` ⇒ **立即**切到组设备并执行（需求 c）；
     * `TRANSFERRING` ⇒ 回到 `CONNECTED`（链路还在）或 `IDLE`。
     */
    fun notifyTransferFinished() {
        val effects = mutableListOf<() -> Unit>()
        synchronized(lock) {
            when (machineState) {
                State.BLOCKED_WAITING -> {
                    val pending = queuedRemote
                    if (pending != null) {
                        startRemoteLocked(pending, effects)
                    } else {
                        setStateLocked(
                            if (connectedMac != null) State.CONNECTED else State.IDLE,
                            effects
                        )
                    }
                }

                State.TRANSFERRING -> setStateLocked(
                    if (connectedMac != null) State.CONNECTED else State.IDLE,
                    effects
                )

                else -> Unit
            }
        }
        effects.forEach { it() }
    }

    // ══════════════════════════════════════════════════════════════════════
    // 内部工具
    // ══════════════════════════════════════════════════════════════════════

    private fun setStateLocked(newState: State, effects: MutableList<() -> Unit>) {
        if (machineState == newState) return
        machineState = newState
        effects += { _state.postValue(newState) }
    }

    /** 主动释放链路；`releasing` 让同步到达的 [notifyDisconnected] 不覆盖收尾状态 */
    private fun queueRelease(effects: MutableList<() -> Unit>) {
        effects += {
            releasing = true
            try {
                disconnectAction()
            } finally {
                releasing = false
            }
        }
    }

    /** 第一个本地设备（去掉空串；顺序就是用户可见顺序） */
    private fun firstLocalMacLocked(): String? = localDeviceMacs()
        .asSequence()
        .map { it.trim() }
        .firstOrNull { it.isNotEmpty() }

    private fun rememberUsedLocked(mac: String) {
        usedMacs.remove(mac)
        usedMacs.addFirst(mac)
        while (usedMacs.size > RECENT_CAPACITY) usedMacs.removeLast()
    }
}
