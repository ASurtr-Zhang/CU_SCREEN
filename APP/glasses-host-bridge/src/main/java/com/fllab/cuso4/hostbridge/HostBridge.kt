package com.fllab.cuso4.hostbridge

import com.fllab.cuso4.contract.CommandAccept
import com.fllab.cuso4.contract.CommandRequest
import com.fllab.cuso4.contract.CuMeta
import com.fllab.cuso4.contract.DeviceFacts
import com.fllab.cuso4.contract.PhotoHandoff
import com.fllab.cuso4.contract.ProtocolInfo
import com.fllab.cuso4.contract.VoiceIntent

/**
 * host 内部能力 → ext Binder 层的唯一桥接缝（E1a 只定义接口，无实现）。
 *
 * ## 为什么要独立模块
 * `:app` 的 `ExtHostService`（E1b）要实现 `:contract` 的 `IGlassesHost.Stub`，但
 * 它不能把 BLE / 生成 / 队列 / `ImageQueueViewModel` 等 host 内部类型暴露给 ext 侧。
 * 本模块把“Binder 层需要什么”固化成 6 个方法，E1b 在 `:app` 里写一个适配器
 * （例如 `AppHostBridge`）把调用转给现有 `ExtFactsProvider`/`ExtCommandExecutor`/
 * 照片入队与单张路径；**本模块不 import 任何 `:app` 类**。
 *
 * ## 实现约束（E1b 必须遵守，否则 Binder 线程会 ANR）
 * - 所有方法都可能在 Binder 线程池被调用；除 [protocolInfo]/[deviceFacts]/[latestCu]
 *   只读内存快照外，其余必须立即受理并异步执行，不得在 Binder 线程做 BLE/IO/生成。
 * - [acceptCommand] 只做校验/限流/幂等/受理，最终结果由 host 通过
 *   `IGlassesHostCallback.onCommandResult`（按 requestId）回一次。
 * - [onPhotoHandoff] 接收的 `ParcelFileDescriptor` 所有权归 host；实现必须复制/校验后
 *   finally 关闭，不得跨 Binder 调用返回后继续持有 fd。
 * - [onVoiceIntent] 只做槽位校验与执行，不信任 ext 的意图；识别全文不跨进程。
 * - 返回的 `DeviceFacts`/`CuMeta` 必须是不可变快照（`CuMeta.path` 恒空）。
 *
 * ## E1a 状态
 * 接口先行，`:app` 尚未依赖本模块；E1b 首步接线后才会产生行为变化。
 * 具体交接顺序见 `_audit/E1a_模块脚手架_记录.md` §6。
 */
interface HostBridge {

    /** host 侧协议/版本/能力（对应 `IGlassesHost.getProtocolInfo()`）。 */
    fun protocolInfo(): ProtocolInfo

    /** 当前设备事实快照（对应 `IGlassesHost.requestDeviceFacts()`/1 Hz 推送）。 */
    fun deviceFacts(): DeviceFacts

    /** 最新 `.cu` 元数据，`path` 恒空（对应 `IGlassesHost.getLatestCu()`）。 */
    fun latestCu(): CuMeta

    /** 仅受理/拒绝 ext 命令；执行与最终结果走回调（对应 `IGlassesHost.executeCommand`）。 */
    fun acceptCommand(command: CommandRequest): CommandAccept

    /** 接收 ext 交回的只读照片 fd；host 负责复制/校验/入队或单张生成。 */
    fun onPhotoHandoff(handoff: PhotoHandoff)

    /** 接收 ext 本地 NLU 产出的语音意图；host 负责槽位校验/执行。 */
    fun onVoiceIntent(intent: VoiceIntent)
}
