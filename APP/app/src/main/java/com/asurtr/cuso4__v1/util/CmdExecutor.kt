package com.asurtr.cuso4__v1.util

import com.asurtr.cuso4__v1.net.ApiCode
import com.asurtr.cuso4__v1.net.CmdApi
import com.asurtr.cuso4__v1.net.GroupAllow
import com.asurtr.cuso4__v1.net.ReqLedger

/**
 * 被控端执行器的**接缝**：所有"要碰硬件/蓝牙"的能力都从这里进来。
 *
 * 为什么要抽接口：执行器真正的价值是**错误码映射**（哪一步失败该回 4001 还是 4005），
 * 而那部分必须能在 JVM 单测里穷举，不能依赖真机。
 */
interface DeviceGateway {

    /** 当前 BLE 连着的设备 SN（没连 = null） */
    fun heldSn(): Long?

    /** 设备播放状态（`0x27` 的 status 字节；没读到 = null） */
    fun deviceState(): Int?

    /** 电量百分比（`0x25`；没读到 = null） */
    fun batteryPercent(): Int?

    /** 是否正在传文件（此时不接受新指令 ⇒ 4002） */
    fun transferBusy(): Boolean

    /** 该设备的用户区字节数（`.cu` 容量校验用；没读到 = null） */
    fun userAreaBytes(): Long?

    /** 0x21 设亮度；**过温被拒（NACK 0x07）时必须返回 false**，不能只看 write 返回 */
    suspend fun setBrightness(level: Int): Boolean

    /** 0x24 背光开关 */
    suspend fun setBacklight(on: Boolean): Boolean

    /** 0x2B 旋转（angle 0/1/2/3 ⇒ 0/90/180/270） */
    suspend fun setRotation(angle: Int): Boolean

    /**
     * 最近一次 0x21/0x24/0x2B 是否被设备以"过温保护"拒绝（`NACK 0x07` / `0x31` 事件 6）。
     *
     * 只在对应 set 方法返回 false 时有意义：执行器据此把失败文案说成"过温"而不是
     * 笼统的"设备未确认执行"（E03）。默认 false 便于测试替身只在需要时覆写。
     */
    fun lastWriteRejectedByOverheat(): Boolean = false

    /** 0x23 暂停/继续 */
    suspend fun pauseResume(pause: Boolean): Boolean

    /**
     * E07：设备 `0x27` 回读的暂停位是否**已经**等于 [pause]。
     *
     * 目前只有暂停/继续能从设备回读（`0x27` 的 bit0）；返回 null = 还没有可用的回读，
     * 执行器**不能**拿它证明"已经生效"。用途：3s 确认窗口刚好错过一条迟到的 `0x27` 时，
     * 失败但设备实际已在目标状态 ⇒ 记账（防止断线重连后服务器重放同一条指令再执行一次）。
     */
    suspend fun pauseStateMatches(pause: Boolean): Boolean? = null

    /**
     * 播放一份 `.cu`：0x20 擦除 → 等 0x2C → 传输（含重传/CRC）。
     * @param path 本地文件路径（执行器负责先下载并校验）
     */
    suspend fun playCu(path: String): CuPlayResult
}

/** `.cu` 播放的两段失败（擦除与传输的失败码不同，界面才说得清） */
sealed class CuPlayResult {
    object Ok : CuPlayResult()

    /** `0x20` 擦除失败 ⇒ 4004 */
    object EraseFailed : CuPlayResult()

    /** 传输失败（重传耗尽 / CRC 不过 / NACK） ⇒ 4005 */
    object TransferFailed : CuPlayResult()

    /**
     * E08：真正开始前发现设备已被占用（本机正在传 / 另一台手机派发的擦除还在跑）。
     *
     * 与 [EraseFailed] 分开：擦除失败是"动了设备但没成功"，这里是"根本没开始动设备"，
     * 执行器要回 `4002 设备忙`而不是 `4004 擦除失败`。
     */
    object DeviceBusy : CuPlayResult()
}

/**
 * `.cu` 云端下载的接缝（P4 的 `CuRelay` 实现它；单测可注入假实现）。
 *
 * 失败约定（执行器据此映射成不同的 `4xxx` 码，界面才说得清是哪一步坏了）：
 *  · [CuRelay.Expired] ⇒ 云存档已销毁（让控制者重发）；
 *  · [CuRelay.ChecksumMismatch] ⇒ 校验不过；
 *  · [CuRelay.Cancelled] ⇒ 被取消；
 *  · [java.io.IOException] ⇒ 本地写盘/空间问题。
 */
interface CuDownloader {
    /**
     * 下载并校验一份 `.cu`。
     *
     * @return 本地文件路径
     */
    suspend fun download(blobId: String, destDir: String): String
}

/**
 * `.cu` 容量判据的预留字节（E06）：用户区里必须给 `.cu` 的 16B 文件头留位置，
 * 因此上限是 `用户区 − 16`（与固件 `HandleFileHeader` / 服务器 `/cmd` 的 `4010` 同口径）。
 */
private const val CU_HEADER_RESERVE = 16L

/** 执行结果（用于日志与上报） */
data class ExecOutcome(
    val state: CmdApi.ReportState,
    val errorCode: Int? = null,
    val errorText: String? = null
) {
    val ok: Boolean get() = state == CmdApi.ReportState.OK
}

/**
 * **被控端执行器**：复核 → 调硬件 → 如实回报（`DESIGN_账号与组管理_V1.md` §9.6）。
 *
 * 四条写死在实现里的规矩：
 *  1. **幂等**：`(cmd_id, sn)` 只执行一次 —— 本地记 `executed_cmd_ids`（最近 200 条），
 *     断线重连后服务器重放同一批指令也不会重复执行（`.cu` 重放一次的代价是几十秒）；
 *  2. **过期不执行**：`expires_at` 过了直接回 `state=5`（控制类 60s、`.cu` 600s 由服务器定）；
 *  3. **`.cu` 先校验容量**：`size > 用户区 − 16` 就地回 `4010`（**别等下载完几十 MB 才发现装不下**）；
 *  4. **开关优先**：用户关了"允许被远程控制"⇒ 一律 `4009`（服务器侧也会拦，这里是本地兜底）。
 */
class CmdExecutor(
    private val gateway: DeviceGateway,
    private val downloader: CuDownloader?,
    private val cacheDir: String,
    private val ledger: ExecutedLedger = ExecutedLedger(),
    private val nowSec: () -> Long = { System.currentTimeMillis() / 1000 },
    private val log: (String) -> Unit = {},
    /** `.cu` 结构自洽校验（可注入：单测里的假下载器不落真实文件） */
    private val validateCu: (java.io.File) -> Boolean = { CuFileValidator.validate(it).valid },
    /**
     * "我的设备 → allow_mask" 快照（`/group/mine` 落盘的那份，见 [GroupAllow]）。
     *
     * 执行**前**的本地复核用它：服务器已经校验过一遍，这里是"收窄立刻生效"的第二道。
     * 快照缺失 ⇒ 不拦（口径写在 [GroupAllow] 的类注释里）。
     */
    private val groupAllowRaw: () -> String? = { null }
) {

    /** 低电量保护阈值（与既有 `PowerGuard` 口径一致：<10% 不接受新任务） */
    var lowBatteryThreshold: Int = DEFAULT_LOW_BATTERY_PERCENT

    /**
     * 执行一条指令（**不负责上报**：返回值交给调用方报，便于单测断言）。
     */
    suspend fun execute(cmd: CmdApi.PendingCmd, agentEnabled: Boolean): ExecOutcome {
        // ① 幂等：这条指令已经执行过 ⇒ 不重复执行（回 OK，让服务器把状态收敛到终态）
        if (ledger.contains(cmd.cmdId)) {
            log("cmd ${cmd.cmdId} 已执行过，跳过（幂等）")
            return ExecOutcome(CmdApi.ReportState.OK)
        }

        // ② 开关
        if (!agentEnabled) return fail(cmd, ApiCode.EXEC_AGENT_OFF, "用户已关闭允许远程控制")

        // ②b 本地复核（§9.6①）：我是否仍在这个组、这台 SN 的 allow_mask 是否允许这个动作。
        //    放在"过期"之前：已经不该执行的指令，连过期判断都不必走。
        // 未知 kind（服务器下发了本版不认识的类型）**不拦**：判据是"掩码有没有这一位"，
        // 而未知类型连位都查不到 —— 服务器对这种指令自己会回 1004，本地别乱扣帽子。
        val kindCode = cmd.kind?.code
        val verdict = if (kindCode == null) GroupAllow.Verdict.ALLOW
        else GroupAllow.decide(groupAllowRaw(), cmd.sn, kindCode)
        when (verdict) {
            GroupAllow.Verdict.NOT_IN_GROUP ->
                return fail(cmd, ApiCode.GROUP_GONE, "本机已不在该组")
            GroupAllow.Verdict.MASK_DENIED ->
                return fail(cmd, ApiCode.MASK_DENIED, "机主已收窄权限，不允许这类操作")
            GroupAllow.Verdict.ALLOW -> Unit
        }

        // ③ 过期
        if (cmd.expiresAtSec in 1..nowSec()) {
            return ExecOutcome(CmdApi.ReportState.EXPIRED, ApiCode.EXEC_CMD_EXPIRED, "指令已过期")
        }

        // ④ 设备在场（held_sn 必须就是这台）
        val held = gateway.heldSn()
        if (held == null || held != cmd.sn) {
            return fail(cmd, ApiCode.EXEC_DEVICE_OFFLINE, "设备未连接")
        }

        // ⑤ 忙（正在传输）
        if (gateway.transferBusy()) {
            return fail(cmd, ApiCode.EXEC_DEVICE_BUSY, "设备忙")
        }

        // ⑥ 电量（.cu 传输耗时长，低电量直接拒）
        val battery = gateway.batteryPercent()
        if (battery != null && battery < lowBatteryThreshold) {
            return fail(cmd, ApiCode.EXEC_LOW_BATTERY, "设备电量不足")
        }

        val kind = cmd.kind ?: return fail(cmd, ApiCode.BAD_PARAM, "未知指令类型 ${cmd.rawKind}")

        // `.cu` 单独一条路径：它的失败码要区分"下载失败/校验失败/擦除失败/传输失败"
        if (kind == CmdApi.Kind.SEND_CU) return executeSendCu(cmd)

        val ok = try {
            when (kind) {
                CmdApi.Kind.BRIGHTNESS -> gateway.setBrightness(cmd.level.coerceIn(0, 100))
                CmdApi.Kind.BACKLIGHT -> gateway.setBacklight(cmd.level > 0)
                CmdApi.Kind.ROTATION -> gateway.setRotation(cmd.angle.coerceIn(0, 3))
                CmdApi.Kind.PAUSE -> gateway.pauseResume(pause = true)
                CmdApi.Kind.RESUME -> gateway.pauseResume(pause = false)
                CmdApi.Kind.SEND_CU -> error("上面已 return")
            }
        } catch (e: Exception) {
            log("cmd ${cmd.cmdId} 执行异常: ${e.message}")
            false
        }

        val outcome = if (ok) {
            ExecOutcome(CmdApi.ReportState.OK)
        } else if (gateway.lastWriteRejectedByOverheat()) {
            // E03: 设备已明确回过 0x07，不能报"设备未确认"这种像是丢包的文案
            ExecOutcome(
                CmdApi.ReportState.FAIL, ApiCode.EXEC_TRANSFER_FAILED, "设备过温保护中，已拒绝执行，请降温后重试"
            )
        } else {
            ExecOutcome(CmdApi.ReportState.FAIL, ApiCode.EXEC_TRANSFER_FAILED, "设备未确认执行")
        }
        // E07: 失败但设备快照**已经是目标状态** ⇒ 这次效果其实已经落地。
        //      不记账的话，断线重连后服务器重放同一条 cmd_id 会让暂停/继续再执行一遍。
        //      返回 OK 而不是 FAIL：对幂等语义操作，"已经处于目标状态"就是成功。
        if (!outcome.ok && alreadyAtTarget(kind)) {
            log("cmd ${cmd.cmdId} 未收到确认，但设备已处于目标状态（幂等记账，避免重放）")
            ledger.remember(cmd.cmdId)
            return ExecOutcome(CmdApi.ReportState.OK)
        }
        if (outcome.ok) ledger.remember(cmd.cmdId)
        return outcome
    }

    /**
     * E07：这次失败是否"其实已经生效"。
     *
     * 只有能从设备回读的指令才可能给 true —— 目前 `0x27` 只暴露暂停位（0x23）；
     * 亮度/背光/旋转在设备侧没有读回（`0x27` bit5-7 属 E14/B2），这里**不猜**。
     */
    private suspend fun alreadyAtTarget(kind: CmdApi.Kind): Boolean = when (kind) {
        CmdApi.Kind.PAUSE -> gateway.pauseStateMatches(pause = true) == true
        CmdApi.Kind.RESUME -> gateway.pauseStateMatches(pause = false) == true
        else -> false
    }

    /**
     * `.cu`：下载（含 SHA-256 校验）→ 擦除 → 传输。
     *
     * 每一步的失败码都不同 —— 用户看到的话也就不同（"文件校验失败，请重新发送" vs
     * "设备擦除失败" vs "传输中断"），糊成一个 4005 就没法排障。
     */
    private suspend fun executeSendCu(cmd: CmdApi.PendingCmd): ExecOutcome {
        val blobId = cmd.blobId ?: return fail(cmd, ApiCode.BAD_PARAM, "指令缺少 blob_id")
        val dl = downloader ?: return fail(cmd, ApiCode.EXEC_TRANSFER_FAILED, "未接入云中转")

        // E06①：指令**带了 size** 就先按设备用户区拦（下载几十 MB 之前就该失败）。
        //        控制者新版会带上；旧版不带 ⇒ 走下面的"下载后按真实长度复核"。
        val areaBefore = gateway.userAreaBytes()
        cmd.blobSize?.let { declared ->
            if (areaBefore != null && declared > areaBefore - CU_HEADER_RESERVE) {
                return cuTooBig(cmd, declared, areaBefore)
            }
        }

        // E08①：下载可能要好几分钟，先看设备是否已经被本地/另一台手机占用；
        //        忙就别开始下载，省一次流量与一次无意义的擦除。
        if (gateway.transferBusy()) return busy(cmd)

        val path = try {
            dl.download(blobId, cacheDir)
        } catch (e: CuRelay.RelayError) {
            val (state, code, text) = when (e) {
                is CuRelay.ChecksumMismatch ->
                    Triple(CmdApi.ReportState.FAIL, ApiCode.EXEC_BLOB_CHECKSUM, "文件校验失败，请重新发送")

                is CuRelay.Expired ->
                    Triple(CmdApi.ReportState.FAIL, ApiCode.EXEC_TRANSFER_FAILED, "文件已过期，请让控制者重新发送")

                is CuRelay.Cancelled ->
                    Triple(CmdApi.ReportState.EXPIRED, ApiCode.EXEC_CMD_EXPIRED, "已取消")
            }
            return ExecOutcome(state, code, text)
        } catch (e: java.io.IOException) {
            // 写盘失败基本就是空间不够（ENOSPC）；这一档必须与控制者说清楚"是手机装不下"
            return ExecOutcome(CmdApi.ReportState.FAIL, ApiCode.EXEC_NO_LOCAL_SPACE, "手机空间不足")
        } catch (e: Exception) {
            return fail(cmd, ApiCode.EXEC_TRANSFER_FAILED, "下载失败: ${e.message}")
        }

        // E06②：下载完按**真实文件长度**再复核一次（旧控制者不带 size / 声明值不可信）。
        // 容量判据只认设备实测 0x2E 的 user_area_bytes；没读到就不拦（固件 NACK 0x03 兜底）。
        val actualBytes = runCatching { java.io.File(path).length() }.getOrDefault(0L)
        val areaNow = gateway.userAreaBytes() ?: areaBefore
        if (actualBytes > 0L && areaNow != null && actualBytes > areaNow - CU_HEADER_RESERVE) {
            return cuTooBig(cmd, actualBytes, areaNow)
        }

        // 下载完先做一次**结构自洽**校验（与队列发送 `.cu` 前同一套 CuFileValidator）：
        // 半个文件/头坏掉的文件传给设备只会白等一轮擦除，代价是几十秒。
        val structureOk = runCatching { validateCu(java.io.File(path)) }.getOrDefault(false)
        if (!structureOk) {
            return ExecOutcome(CmdApi.ReportState.FAIL, ApiCode.EXEC_BLOB_CHECKSUM, "文件结构校验失败，请重新发送")
        }

        // E08②：真正动设备前**必须再确认一次** —— 下载期间本地可能已经开始了一轮传输，
        //        而远控与本地发送之间没有共享互锁（设备侧 0x02 只是最后一道兜底）。
        if (gateway.transferBusy()) return busy(cmd)

        return when (val r = gateway.playCu(path)) {
            is CuPlayResult.Ok -> {
                ledger.remember(cmd.cmdId)
                ExecOutcome(CmdApi.ReportState.OK)
            }

            is CuPlayResult.EraseFailed ->
                ExecOutcome(CmdApi.ReportState.FAIL, ApiCode.EXEC_ERASE_FAILED, "设备擦除失败")

            is CuPlayResult.TransferFailed ->
                ExecOutcome(CmdApi.ReportState.FAIL, ApiCode.EXEC_TRANSFER_FAILED, "传输失败")

            is CuPlayResult.DeviceBusy -> busy(cmd)
        }
    }

    /** E06：`.cu` 超过设备用户区容量（`用户区 − 16B 文件头`）⇒ `4010`，一帧都不发 */
    private fun cuTooBig(cmd: CmdApi.PendingCmd, bytes: Long, userArea: Long): ExecOutcome {
        log("cmd ${cmd.cmdId} 的 .cu 大小 $bytes > 用户区 $userArea − $CU_HEADER_RESERVE")
        return fail(cmd, ApiCode.EXEC_BLOB_TOO_BIG, "文件超过设备用户区容量")
    }

    /** E08：设备忙（本机/另一台手机正在擦除或传输） */
    private fun busy(cmd: CmdApi.PendingCmd): ExecOutcome =
        fail(cmd, ApiCode.EXEC_DEVICE_BUSY, "设备忙，请稍后重试")

    private fun fail(cmd: CmdApi.PendingCmd, code: Int, text: String): ExecOutcome {
        log("cmd ${cmd.cmdId} 失败: $code $text")
        return ExecOutcome(CmdApi.ReportState.FAIL, code, text)
    }

    companion object {
        /**
         * 低电量阈值（P3 R4）：远控执行与眼镜分发**同源**，避免两处各写一个 10。
         *
         * 口径：设备电量 < 10% 不接受新的 `.cu` 任务（与既有 `PowerGuard` 一致）。
         */
        const val DEFAULT_LOW_BATTERY_PERCENT = 10
    }
}

/**
 * 幂等记账：最近 [CAPACITY] 条已执行的 `cmd_id`。
 *
 * 为什么要本地再记一份：服务器的 `cmd_target(cmd_id, sn)` 主键确实能防重复**投递**，
 * 但"断线重连后客户端重放"发生在本地 —— 不记就会重复执行（发 `.cu` 的代价尤其大）。
 *
 * ⚠ 存档的逗号编解码走 [ReqLedger]（**只有那一份实现**）：本类原先自带一个
 *   `ReqLedgerCodec`，与 `ReqLedger.decodeIds/encodeIds` 是同一件事的两份代码，
 *   过滤口径还不一样（它滤 `> 0`、那边滤 `>= 0`）—— 已合并，统一用 `> 0`
 *   （理由写在 `ReqLedger` 的类注释里：0 是本工程的"无/未知"哨兵，服务器 id 从 1 起）。
 */
class ExecutedLedger(
    private val store: () -> String? = { null },
    private val persist: (String) -> Unit = {}
) {
    private val ids: MutableList<Long> = ReqLedger.decodeExecutedIds(store()).toMutableList()

    fun contains(cmdId: Long): Boolean = ids.contains(cmdId)

    fun remember(cmdId: Long) {
        ids.remove(cmdId)
        ids.add(cmdId)
        while (ids.size > CAPACITY) ids.removeAt(0)
        persist(ReqLedger.encodeExecutedIds(ids))
    }

    companion object {
        /** 最近 200 条（与文档 §9.6 一致） */
        const val CAPACITY = 200
    }
}
