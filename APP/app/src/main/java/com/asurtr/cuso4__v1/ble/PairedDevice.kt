package com.asurtr.cuso4__v1.ble

import java.util.Locale

/**
 * **已配对设备记录**（设备页「已配对」栏的数据模型；需求 §2.1 / §12.1 / §14，B1）。
 *
 * 权威存储**只在手机本地**（V7.0.0 起「删除设备」还会下发固件忘记命令并移除系统绑定，
 * 见 [FirmwarePairingPort]）；手机记录仍是「已配对」列表的唯一数据源。
 *
 * 字段口径：
 *  · [mac] —— BLE 地址，是"同一台设备"的唯一判据（大小写不敏感）；
 *  · [sn] —— 设备实测 SN（`CMD=0x33` 应答）；尚未拿到时是 0 —— **不猜**；
 *  · [name] —— 连接时的广播名（`CUSO4_00000042`），仅用于展示；
 *  · [lastConnectedAt] —— 最近一次连接成功的时间（毫秒），「已配对」按它倒序。
 *
 * 编解码刻意不使用 `org.json`：本地单测跑在 android.jar 的桩上，
 * `org.json` 在 JVM 单测里不可用（与 `PreferenceHelper` 里素材队列的注释同一原因）。
 * 一行一台、字段用 `\t` 分隔；非法行整行丢弃 —— 绝不把半截记录显示成设备。
 */
data class PairedDevice(
    val mac: String,
    val sn: Long = 0L,
    val name: String = "",
    val lastConnectedAt: Long = 0L
) {
    /** 统一 MAC 口径（比较用；UI 展示仍用原字符串） */
    fun normalizedMac(): String = mac.trim().uppercase(Locale.ROOT)

    companion object {
        /** 「已配对」最多保留 16 台（耳机式列表，足够；避免本地存档无限增长） */
        const val MAX_RECORDS = 16

        /** 清洗设备名：不能带分隔符/换行，否则整行记录会被写坏 */
        fun sanitizeName(raw: String?): String =
            raw.orEmpty().replace('\t', ' ').replace('\n', ' ').replace('\r', ' ').trim()

        /** 编码：一行一台；`sn` / 时间必须是数字，写坏的行解码时整行丢弃 */
        fun encode(records: List<PairedDevice>): String =
            sortByRecent(records).take(MAX_RECORDS).joinToString("\n") { r ->
                listOf(
                    r.mac.trim(),
                    r.sn.toString(),
                    sanitizeName(r.name),
                    r.lastConnectedAt.toString()
                ).joinToString("\t")
            }

        /**
         * 解码；任何非法行（字段不足 / MAC 为空 / 数字解析失败）**整行丢弃**。
         * 同一 MAC 重复出现时保留时间更新的那条。
         */
        fun decode(raw: String?): List<PairedDevice> {
            if (raw.isNullOrBlank()) return emptyList()
            val parsed = raw.lineSequence().mapNotNull { line ->
                val parts = line.split('\t')
                if (parts.size < 4) return@mapNotNull null
                val mac = parts[0].trim()
                if (mac.isEmpty()) return@mapNotNull null
                val sn = parts[1].trim().toLongOrNull() ?: return@mapNotNull null
                val at = parts[3].trim().toLongOrNull() ?: return@mapNotNull null
                PairedDevice(mac = mac, sn = sn, name = sanitizeName(parts[2]), lastConnectedAt = at)
            }.toList()
            // 同一 MAC 只留最新一条（老存档被手工改坏/重复写入时的兜底）
            val deduped = LinkedHashMap<String, PairedDevice>()
            for (record in parsed) {
                val key = record.normalizedMac()
                val existing = deduped[key]
                if (existing == null || record.lastConnectedAt >= existing.lastConnectedAt) {
                    deduped[key] = record
                }
            }
            return sortByRecent(deduped.values.toList())
        }

        /** 「最近使用」排序（最新在前）；时间相同按 MAC 稳定排序，避免列表自己跳动 */
        fun sortByRecent(records: List<PairedDevice>): List<PairedDevice> =
            records.sortedWith(compareByDescending<PairedDevice> { it.lastConnectedAt }
                .thenBy { it.normalizedMac() })

        /**
         * 插入/更新一条记录（按 MAC 去重），返回**未持久化**的新列表。
         *
         * 更新规则：`sn` / `name` 只在新值非空时覆盖 —— 连接刚建立时 SN 还是 0，
         * 不能把上一轮已经拿到的 SN 抹掉。
         */
        fun upsert(records: List<PairedDevice>, record: PairedDevice): List<PairedDevice> {
            val key = record.normalizedMac()
            if (key.isEmpty()) return records
            val old = records.firstOrNull { it.normalizedMac() == key }
            val merged = PairedDevice(
                mac = record.mac.trim().uppercase(Locale.ROOT),
                sn = if (record.sn > 0L) record.sn else old?.sn ?: 0L,
                name = sanitizeName(record.name).ifEmpty { old?.name.orEmpty() },
                lastConnectedAt = maxOf(record.lastConnectedAt, old?.lastConnectedAt ?: 0L)
            )
            return sortByRecent(records.filterNot { it.normalizedMac() == key } + merged)
                .take(MAX_RECORDS)
        }

        /** 更新某台设备的实测 SN（`0x33` 应答后调用；0 表示"没拿到"，忽略） */
        fun updateSn(records: List<PairedDevice>, mac: String, sn: Long): List<PairedDevice> {
            if (sn <= 0L) return records
            val key = mac.trim().uppercase(Locale.ROOT)
            if (key.isEmpty()) return records
            return records.map { r ->
                if (r.normalizedMac() == key) r.copy(sn = sn) else r
            }
        }

        /** 忘记一台设备（只清本地记录；让设备回配对模式依赖固件命令 0x12/0x13） */
        fun remove(records: List<PairedDevice>, mac: String): List<PairedDevice> {
            val key = mac.trim().uppercase(Locale.ROOT)
            if (key.isEmpty()) return records
            return records.filterNot { it.normalizedMac() == key }
        }
    }
}

/** 配对记录的持久化接缝（生产 = `PreferenceHelper`；单测 = 内存实现） */
interface PairedDeviceRepository {
    fun load(): List<PairedDevice>
    fun save(records: List<PairedDevice>)
}

/**
 * 「删除设备」的结果（配对契约 §3.3/§3.4）。
 *
 * 界面据此区分提示（文案键见 §3.4）：
 * ```
 * 已连接 + 设备受理忘记(0x13 status=OK) → Forgotten     → pairing_forget_ok
 * 已连接 + 固件未受理(超时/拒绝)         → FirmwareRejected → pairing_forget_failed
 * 未连接（只清本机记录 + 尝试 removeBond） → LocalOnly      → pairing_forget_local_only
 * 仲裁器拒绝断开                         → Rejected(...)   → 记录保留，按拒绝原因提示
 * ```
 */
sealed class PairedDeleteResult {

    /** 仲裁器拒绝（远控占用等）：**什么都没做**，本地记录保留 */
    data class Rejected(val reason: ConnectionArbiter.RejectReason) : PairedDeleteResult()

    /** 已连接且设备已受理"忘记"命令：设备会回配对模式 */
    object Forgotten : PairedDeleteResult()

    /** 已连接但固件命令未受理（超时/设备拒绝）：记录仍删（用户意图），提示去设备上连按 5 次 */
    object FirmwareRejected : PairedDeleteResult()

    /** 未连接：只清本机记录并尝试移除系统绑定，设备需连按 5 次才会回配对模式 */
    object LocalOnly : PairedDeleteResult()

    val accepted: Boolean get() = this !is Rejected

    fun rejectReason(): ConnectionArbiter.RejectReason? = (this as? Rejected)?.reason
}

/**
 * **本地配对记录 + 用户连接动作**的纯逻辑（不依赖 Android，可 JVM 单测）。
 *
 * 为什么单独一层：设备页要同时处理"记录排序/新增/删除"与"经仲裁器连接"两件事，
 * 塞进 `DeviceViewModel` 就只能靠真机验证；这里把可测的规则全部收敛成同步函数，
 * ViewModel 只负责把 LiveData 与它桥接。
 *
 * ⚠ 并发：`delete` 的生产调用方是 ViewModel 的 **IO 协程**（[FirmwarePairingPort.forgetDevice]
 * 会阻塞等 0x13/300ms），而 `onConnected` 来自主线程的连接回调 —— `records` 的写必须加锁，
 * 读用 `@Volatile` 快照。
 *
 * @param connect 用户主动连接/切换（生产 = `ConnectionArbiter.requestUserConnect`）
 * @param disconnect 用户主动断开（生产 = `ConnectionArbiter.requestDisconnect`）
 * @param firmwarePairing 配对/绑定操作接缝（生产 = `BleFirmwarePairingPort`）
 * @param clock 时间源（单测注入固定值）
 */
class PairedDeviceRegistry(
    private val repository: PairedDeviceRepository,
    private val connect: (String) -> ConnectionArbiter.UserRequest,
    private val disconnect: () -> ConnectionArbiter.UserRequest,
    private val firmwarePairing: FirmwarePairingPort = NoopFirmwarePairingPort,
    private val clock: () -> Long = System::currentTimeMillis
) {

    private val recordsLock = Any()

    @Volatile
    private var records: List<PairedDevice> = repository.load()

    /** 当前记录（最近使用在前） */
    fun all(): List<PairedDevice> = records

    /**
     * 连接成功 ⇒ 写入/刷新配对记录（需求 §2.2「连接该设备 ⇒ 加入已配对」）。
     *
     * 只在**真的连上**之后调用（`BLEClient.ConnectionState.Connected`），
     * 连接失败不留记录 —— 避免"点过就算配对"。
     */
    fun onConnected(mac: String, name: String?, sn: Long = 0L): PairedDevice? {
        val trimmed = mac.trim()
        if (trimmed.isEmpty()) return null
        val record = PairedDevice(
            mac = trimmed,
            sn = sn,
            name = PairedDevice.sanitizeName(name),
            lastConnectedAt = clock()
        )
        synchronized(recordsLock) {
            records = PairedDevice.upsert(records, record)
            persist()
            return records.firstOrNull { it.normalizedMac() == record.normalizedMac() }
        }
    }

    /** `0x33` 应答拿到实测 SN 后补写记录（不改变最近连接时间） */
    fun onSnResolved(mac: String, sn: Long) {
        synchronized(recordsLock) {
            val next = PairedDevice.updateSn(records, mac, sn)
            if (next != records) {
                records = next
                persist()
            }
        }
    }

    /** 用户点「连接」/「切换设备」：**一律经仲裁器**（传输中会被拒） */
    fun requestConnect(mac: String): ConnectionArbiter.UserRequest = connect(mac.trim())

    /** 用户点「断开连接」：只断开、**保留配对记录**（§12 耳机范式：断开 ≠ 忘记） */
    fun requestDisconnect(): ConnectionArbiter.UserRequest = disconnect()

    /**
     * 用户点「删除设备」（= 耳机「忘记此设备」，配对契约 §3.3）。
     *
     * 顺序（**不可颠倒**）：
     *  1. 目标当前已连接 ⇒ **先**下发固件忘记命令（0x12 sub=0x01，等 0x13 或 300ms）——
     *     命令必须走当前链路，先断开就没机会发了；
     *  2. 再经仲裁器断开；被拒（远控占用）⇒ 返回 [PairedDeleteResult.Rejected]，记录保留；
     *  3. 移除手机侧系统绑定（`BluetoothDevice.removeBond()`，尝试）；
     *  4. 清本地记录。
     *
     * 未连接 ⇒ 只做 3 + 4，返回 [PairedDeleteResult.LocalOnly]（设备需连按 5 次才回配对模式）。
     * 已连接但固件命令未受理 ⇒ 记录**仍删**（用户意图优先），返回
     * [PairedDeleteResult.FirmwareRejected]，界面不要谎称"设备已回配对模式"。
     *
     * ⚠ 会在第 1 步**阻塞**最多 [BLEConstants.PAIRING_FORGET_REPLY_TIMEOUT_MS]，必须在后台线程调用。
     *
     * @param connectedMac 当前连接设备（null = 未连接）
     */
    fun delete(mac: String, connectedMac: String?): PairedDeleteResult {
        val key = mac.trim().uppercase(Locale.ROOT)
        if (key.isEmpty()) {
            return PairedDeleteResult.Rejected(ConnectionArbiter.RejectReason.INVALID_TARGET)
        }
        val isCurrent = connectedMac != null &&
                connectedMac.trim().uppercase(Locale.ROOT) == key
        var forgetAccepted = false
        if (isCurrent) {
            // ① 先固件命令（等 0x13 / 300ms）—— 这一步会阻塞，调用方必须在后台线程
            forgetAccepted = firmwarePairing.forgetDevice(key)
            // ② 再断开。若被仲裁器拒绝，整件事不生效（记录保留；前提是 UI 已隐藏 S4/S5/S6 的删除）
            val disconnectResult = requestDisconnect()
            if (!disconnectResult.accepted) {
                return PairedDeleteResult.Rejected(
                    disconnectResult.rejectReason() ?: ConnectionArbiter.RejectReason.REMOTE_OCCUPIED
                )
            }
        }
        // ③ 手机侧系统绑定（尝试；失败不阻断用户意图）
        firmwarePairing.removeBond(key)
        // ④ 清本地记录
        synchronized(recordsLock) {
            records = PairedDevice.remove(records, key)
            persist()
        }
        return when {
            !isCurrent -> PairedDeleteResult.LocalOnly
            forgetAccepted -> PairedDeleteResult.Forgotten
            else -> PairedDeleteResult.FirmwareRejected
        }
    }

    private fun persist() {
        repository.save(records)
    }
}
