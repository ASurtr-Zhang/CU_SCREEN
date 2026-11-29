package com.asurtr.cuso4__v1.viewmodel

import android.app.Application
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.LiveData
import androidx.lifecycle.MediatorLiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.Observer
import androidx.lifecycle.viewModelScope
import com.asurtr.cuso4__v1.CUSO4Application
import com.asurtr.cuso4__v1.R
import com.asurtr.cuso4__v1.ble.BLEClient
import com.asurtr.cuso4__v1.ble.ConnectionArbiter
import com.asurtr.cuso4__v1.ble.PairedDeleteResult
import com.asurtr.cuso4__v1.ble.PairedDevice
import com.asurtr.cuso4__v1.ble.PairedDeviceRegistry
import com.asurtr.cuso4__v1.ble.PairedDeviceRepository
import com.asurtr.cuso4__v1.ble.ProtocolHelper
import com.asurtr.cuso4__v1.glasses.GlassesDeviceFacts
import com.asurtr.cuso4__v1.glasses.GlassesDeviceSummary
import com.asurtr.cuso4__v1.glasses.GlassesPairedDevice
import com.asurtr.cuso4__v1.ui.device.DeviceStates
import com.asurtr.cuso4__v1.ui.device.PairedDeviceRow
import com.asurtr.cuso4__v1.ui.device.PairedState
import com.asurtr.cuso4__v1.util.DeveloperMode
import com.asurtr.cuso4__v1.util.DeviceVerifier
import com.asurtr.cuso4__v1.util.WarrantyApi
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * 设备 Tab 的状态中枢：**三栏（已配对 / 已发现 / 组管理）** 的数据与连接动作。
 *
 * ## B1 的三条口径
 *  1. **所有连接/断开都经 [ConnectionArbiter]**（§5「禁止旁路」）：本类不再直接调
 *     `BLEClient.connect/disconnect`，只转 `requestUserConnect` / `requestDisconnect`；
 *     拒绝原因由界面经 `ui/device/DeviceNotices` 映射成 `UI_COPY` 的文案。
 *  2. **配对记录只在本地**：连接成功才写记录（[PairedDeviceRegistry.onConnected]），
 *     断开保留记录；「删除设备」= 先固件忘记（0x12/0x13）再断开/移除系统绑定/清记录
 *     （见 [PairedDeleteResult]），端口由 [CUSO4Application.firmwarePairing] 装配。
 *  3. **「已发现」只列配对模式设备**：判据是广播 Service Data 标记（`pairingMode`），
 *     见 [isPairingModeDevice]。
 *  4. **「已配对」的状态是算出来的**：记录 + BLE 可达 + 当前连接 + 组管理 + 仲裁器远控态
 *     ⇒ [DeviceStates.resolve] 的 S1~S6（需求 §14）。本类只提供事实源，判定在纯函数里。
 *
 * ### 四重校验的归属
 * 校验只在**本 ViewModel 里算一次**，结论放进 [verifyResult] 给设备列表与控制页共读
 * （两页各自再算一遍必然会出现两套互相矛盾的结论）。触发点：`CMD=0x33` 应答到达 /
 * `CMD=0x2E` 应答到达（提供实测 Flash 总容量）/ 连接状态变化（断开即清空）。
 */
class DeviceViewModel(application: Application) : AndroidViewModel(application) {

    private val app = application as CUSO4Application
    val bleClient: BLEClient = app.bleClient

    val scannedDevices: LiveData<MutableList<BLEClient.DeviceInfo>> = bleClient.scannedDevices
    val connectionState: LiveData<BLEClient.ConnectionState> = bleClient.connectionState
    val connectedDeviceName: LiveData<String?> = bleClient.connectedDeviceName
    val logMessages: LiveData<String> = bleClient.logMessages

    /** 连接就绪前失败的原因（E01：MTU 协商失败/过小时必须给用户一句明确提示） */
    val connectFailure: LiveData<BLEClient.ConnectFailure?> = bleClient.connectFailure

    /** UI 弹过一次后消费，避免转屏重弹 */
    fun consumeConnectFailure() = bleClient.consumeConnectFailure()

    /**
     * 当前连接设备的四重校验结论；`null` = 尚未连接 / 已断开 / 还没收到 `0x33`。
     *
     * **不匹配时 [DeviceVerifier.VerifyResult.displaySn] 恒为 0** —— 列表与控制页都必须用它，
     * 不要直接拿广播名里的序号当 SN 显示。
     */
    private val _verifyResult = MutableLiveData<DeviceVerifier.VerifyResult?>(null)
    val verifyResult: LiveData<DeviceVerifier.VerifyResult?> = _verifyResult

    /**
     * 当前连接的 MAC；`null` = 未连接。
     * 列表用它把"已连接的那一项"与"只是扫描到的其它项"分开渲染。
     */
    private val _connectedMac = MutableLiveData<String?>(null)
    val connectedMac: LiveData<String?> = _connectedMac

    /** 本地配对记录（最近使用在前；B1 的权威存储只在手机）。 */
    private val _pairedDevices = MutableLiveData<List<PairedDevice>>(emptyList())
    val pairedDevices: LiveData<List<PairedDevice>> = _pairedDevices

    /** 组管理状态：我在组里的设备 SN（由 `GroupViewModel` 提供；空 = 没有组设备） */
    private val _groupManagedSns = MutableLiveData<Set<Long>>(emptySet())

    /** 仲裁器此刻正在远控的设备 MAC（S6 的唯一事实源；null = 没有远控在执行） */
    private val _remoteExecutingMac = MutableLiveData<String?>(null)

    /**
     * 「已配对」列表行 = 记录 + S1~S6 状态。
     *
     * 合并五个事实源（记录 / 扫描结果 / 当前连接 / 组管理 / 远控执行），
     * 任一变化都重算 —— 界面不需要自己拼状态。
     */
    private val _pairedRows = MediatorLiveData<List<PairedDeviceRow>>()
    val pairedRows: LiveData<List<PairedDeviceRow>> = _pairedRows

    /** 配对记录 + 连接动作的纯逻辑（可单测；见 `PairedDeviceRegistryTest`） */
    private val registry = PairedDeviceRegistry(
        repository = object : PairedDeviceRepository {
            override fun load(): List<PairedDevice> = app.preferenceHelper.loadPairedDevices()
            override fun save(records: List<PairedDevice>) = app.preferenceHelper.savePairedDevices(records)
        },
        connect = { mac -> app.connectionArbiter.requestUserConnect(mac) },
        disconnect = { app.connectionArbiter.requestDisconnect() },
        firmwarePairing = app.firmwarePairing
    )

    /**
     * 供 UI 弹一次 Toast 的提示事件 (**只提示, 不阻塞任何功能**)。
     *
     * [token] 每次递增, UI 只在 token 变化时弹一次: 同一次连接里 `0x2E` 与 `0x33` 各触发一次
     * 校验, 但结论相同 → token 不变 → 不会重复弹。
     */
    data class VerifyNotice(val type: Type, val messageRes: Int, val token: Long) {
        enum class Type {
            /** 前三项全部通过 (服务器未接入也算通过): 不弹提示 */
            PASS,

            /** 不匹配 → "SN与存储不匹配，请留意" */
            MISMATCH,

            /** 服务器已接入但请求失败 → "联网校验失败" (服务器未接入时**不弹**) */
            OFFLINE
        }
    }

    private val _verifyNotice = MutableLiveData<VerifyNotice?>(null)
    val verifyNotice: LiveData<VerifyNotice?> = _verifyNotice

    /** 最近一次成功投递的结论 (供 [refreshVerifyState] 重投, 不重算) */
    private var lastResult: DeviceVerifier.VerifyResult? = null

    /** 提示去重: 本次连接里已经弹过的结论类型 (换设备/断开时清空) */
    private var notifiedType: VerifyNotice.Type? = null
    private var noticeToken = 0L

    /**
     * [D6] 校验结果代次: `loadAndVerify()` 会被 0x33/0x2E/连接状态多次并发触发，
     * 而每次都要等一次联网校验（几十~几百 ms）。并发 launch 会乱序回写：先发起的
     * "info=null" 旧结果可能最后完成，把已经"通过"的结论覆盖成"不匹配"。
     * 结论只在代次仍是最新时投递。
     */
    private var verifyGeneration = 0L

    /**
     * [D6] 联网校验（第④项）按 "SN/容量" 缓存一次连接内只查一次。
     * 否则每次 0x33/0x2E 触发都会打一次 `/warranty/verify`，服务器会回
     * "查询过于频繁"，界面就在"通过/联网校验失败"之间来回跳。
     */
    private var onlineCacheKey: String? = null
    private var onlineCache: WarrantyApi.Result? = null


    private var deviceInfoObserver: Observer<ProtocolHelper.DeviceInfo?>? = null
    private val storageObserver = Observer<ProtocolHelper.StorageReply?> { loadAndVerify() }

    /** 仲裁器状态（只用来刷新 S6 的"远控占用中"标记，不直接改任何 UI 控件） */
    private val arbiterObserver = Observer<ConnectionArbiter.State> { refreshRemoteOccupancy() }

    private val connectionObserver = Observer<BLEClient.ConnectionState> { state ->
        // 换设备/重连先把上一台的结论与提示状态清掉, 避免把别人的 SN 显示成本次连接
        notifiedType = null
        if (state is BLEClient.ConnectionState.Connected) {
            val mac = bleClient.getLastConnectedMac()
            _connectedMac.value = mac
            // 连上才写配对记录（失败/只是点了按钮不算配对）。
            // name 优先用扫描快照里的广播名（连接后 device.name 可能是缓存值）。
            if (mac != null) {
                val advertised = bleClient.getLastConnectedName()
                    ?: bleClient.scannedDevices.value?.firstOrNull {
                        it.device.address.equals(mac, ignoreCase = true)
                    }?.name
                registry.onConnected(mac, advertised)
                _pairedDevices.value = registry.all()
            }
            refreshRemoteOccupancy()
            loadAndVerify()
        } else {
            _connectedMac.value = null
            lastResult = null
            _verifyResult.value = null
            // [D6] 断开即作废进行中的校验与联网缓存；重连后必须重新校验
            verifyGeneration++
            onlineCacheKey = null
            onlineCache = null
            refreshRemoteOccupancy()
        }
    }

    init {
        _pairedDevices.value = registry.all()

        // 0x33 一到达就算一次; 0x2E 提供实测 Flash 总容量。两者顺序不定, 因此各自触发
        deviceInfoObserver = Observer<ProtocolHelper.DeviceInfo?> { loadAndVerify() }
            .also { bleClient.deviceInfo.observeForever(it) }
        bleClient.storageReply.observeForever(storageObserver)
        bleClient.connectionState.observeForever(connectionObserver)
        app.connectionArbiter.observe().observeForever(arbiterObserver)

        // 五个事实源任一变化 → 重算 S1~S6
        _pairedRows.addSource(_pairedDevices) { recomputePairedRows() }
        _pairedRows.addSource(bleClient.scannedDevices) { recomputePairedRows() }
        _pairedRows.addSource(_connectedMac) { recomputePairedRows() }
        _pairedRows.addSource(_groupManagedSns) { recomputePairedRows() }
        _pairedRows.addSource(_remoteExecutingMac) { recomputePairedRows() }
        recomputePairedRows()
    }

    /** 扫描/连接所需的两个运行时权限是否都已授予 */
    val hasBluetoothPermissions: Boolean
        get() {
            val ctx = getApplication<Application>()
            return ContextCompat.checkSelfPermission(ctx, android.Manifest.permission.BLUETOOTH_SCAN) ==
                    PackageManager.PERMISSION_GRANTED &&
                    ContextCompat.checkSelfPermission(ctx, android.Manifest.permission.BLUETOOTH_CONNECT) ==
                    PackageManager.PERMISSION_GRANTED
        }

    fun startScan() {
        if (hasBluetoothPermissions) bleClient.startScan()
    }

    fun stopScan() {
        bleClient.stopScan()
    }

    // ══════════════════════════════════════════════════════════════════════
    // 连接 / 断开 / 删除（**全部经仲裁器**）
    // ══════════════════════════════════════════════════════════════════════

    /**
     * 用户点「连接」/「切换设备」（已配对 S2 或已发现条目）。
     *
     * @return 仲裁器结果：`TRANSFER_IN_PROGRESS` ⇒ 界面弹 `dialog_switch_blocked_*`；
     *   `REMOTE_OCCUPIED` ⇒ 弹 `dialog_remote_occupied_msg`。
     */
    fun requestConnect(mac: String): ConnectionArbiter.UserRequest = registry.requestConnect(mac)

    /** 用户点「断开连接」：保留配对记录（§12 耳机范式）。 */
    fun requestDisconnect(): ConnectionArbiter.UserRequest = registry.requestDisconnect()

    /**
     * 用户点「删除设备」：确认后调用（配对契约 §3.3）。
     *
     * 在 **IO 线程**执行：已连接时 registry 会先下发固件忘记命令并**阻塞等 0x13 或 300ms**
     * （不能占主线程），随后经仲裁器断开 → 移除系统绑定 → 清本地记录。
     * 结果经 [deleteNotice] 一次性投给界面（成功/失败文案不同）。
     */
    fun deletePairedDevice(record: PairedDevice) {
        // 主线程先取连接槽快照，再进 IO（不在后台线程读 LiveData 当前值）
        val connectedMac = _connectedMac.value
        viewModelScope.launch(Dispatchers.IO) {
            val result = registry.delete(record.mac, connectedMac)
            if (result.accepted) _pairedDevices.postValue(registry.all())
            _deleteNotice.postValue(result)
        }
    }

    /**
     * 「删除设备」的结果事件（一次性）：界面据此区分
     * `pairing_forget_ok` / `pairing_forget_failed` / `pairing_forget_local_only` / 拒绝原因。
     */
    private val _deleteNotice = MutableLiveData<PairedDeleteResult?>()
    val deleteNotice: LiveData<PairedDeleteResult?> = _deleteNotice

    /** 界面提示过一次删除结果后消费，避免切栏/转屏重弹 */
    fun consumeDeleteNotice() {
        if (_deleteNotice.value != null) _deleteNotice.value = null
    }

    /** 组管理设备集合由 `GroupViewModel.ui` 的成员列表提供（SN 匹配；0 = 还不知道 SN） */
    fun setGroupManagedSns(sns: Set<Long>) {
        if (_groupManagedSns.value != sns) _groupManagedSns.value = sns
    }

    /**
     * 「已发现」过滤判据（配对契约 §3.1）：**只列广播标记 = 配对模式的设备**。
     *
     * 标记解析在 `BLEClient` 扫描回调里完成（纯函数 `ble/PairingAdv.kt`，JVM 单测覆盖）；
     * 旧固件没有 Service Data(0x16/0xFFE0) 这条 AD ⇒ `pairingMode=false` ⇒ 不显示。
     * UI 只读 [isPairingModeDevice] 这一个判据。
     */
    fun isPairingModeDevice(info: BLEClient.DeviceInfo): Boolean = info.pairingMode

    // ══════════════════════════════════════════════════════════════════════
    // 校验（原有逻辑，不变）
    // ══════════════════════════════════════════════════════════════════════

    /**
     * 重新执行一次四重校验并投递结论。
     *
     * 结果一律用 `postValue`: 本函数既可能被 GATT 回调线程触发 (`0x33` 应答), 也可能在主线程
     * 被触发 (`0x2E` 应答 / 连接状态), `setValue` 在非主线程会直接抛异常。
     *
     * 校验**不阻塞任何功能**: 这里只投递结论与提示事件, 不碰档位、不碰传输、不禁用按钮。
     */
    fun loadAndVerify() {
        val info = bleClient.deviceInfo.value
        val advertised = bleClient.getLastConnectedName()
        val flashTotal = bleClient.lastStorageReply?.flashTotalBytes ?: 0L
        val verifiedMac = bleClient.getLastConnectedMac()
        val generation = ++verifyGeneration
        viewModelScope.launch {
            // 第 ④ 项联网校验：走 APP 唯一的 HTTP 出口（令牌由 ServerClient 统一注入；
            // 该端点服务器要求登录，裸 HTTP 会拿到 2001）
            val result = DeviceVerifier.verify(info, advertised, flashTotal) { sn, total ->
                // [D6] 一次连接内按 SN/容量缓存联网结论：0x33 与 0x2E 各触发一次校验，
                // 不缓存就会连打两次 /warranty/verify，被服务器限流成"查询过于频繁"
                val key = "$sn/$total"
                val cached = onlineCache
                if (key == onlineCacheKey && cached != null) {
                    cached
                } else {
                    val fresh = WarrantyApi.verify(app.serverClient, sn, total)
                    onlineCacheKey = key
                    onlineCache = fresh
                    fresh
                }
            }
            // [D6] 并发触发时只投递最新一次的结果：先发起的 null-info 旧结论可能后完成，
            // 若不丢弃会把已经"通过"的状态覆盖成"不匹配/SN=0"。
            if (generation != verifyGeneration) return@launch
            lastResult = result
            _verifyResult.postValue(result)
            // 0x33 应答给了实测 SN ⇒ 补齐配对记录（组管理状态靠 SN 匹配）
            if (result.displaySn > 0L && !verifiedMac.isNullOrBlank()) {
                registry.onSnResolved(verifiedMac, result.displaySn)
                _pairedDevices.postValue(registry.all())
            }
            // [D1] 0x33 尚未到达（info=null）时判"不匹配"只代表"还没校验"，
            // 此时弹"SN与存储不匹配"是误报；等 0x33 到达后再按真实结论提示。
            if (info == null && !result.passed) {
                bleClient.log("SN 校验: 等待 0x33（暂不提示）")
            } else {
                notifyVerify(result)
            }
        }
    }

    /** 把已算好的结论重投一次 (旋转屏幕后 Spinner 重建、或 UI 需要立刻拿到当前值) */
    fun refreshVerifyState() {
        lastResult?.let { _verifyResult.postValue(it) }
    }

    /**
     * 按结论决定是否弹提示, 并对"同一次连接里同一种结论"去重。
     *
     * 只有两种结论会弹: 不匹配 → [R.string.verify_attention]; 服务器已接入但请求失败 →
     * [R.string.verify_offline]。**服务器未接入 (URL 留空) 不弹** —— 那不是用户的网络故障,
     * 只在列表/详情的状态行显示"未校验（服务器未接入）"。
     */
    private fun notifyVerify(result: DeviceVerifier.VerifyResult) {
        val type = when {
            !result.passed -> VerifyNotice.Type.MISMATCH
            result.online == DeviceVerifier.OnlineState.FAILED -> VerifyNotice.Type.OFFLINE
            else -> VerifyNotice.Type.PASS
        }
        bleClient.log("SN 校验: ${result.reason ?: "通过"}")
        if (type == VerifyNotice.Type.PASS || type == notifiedType) return
        notifiedType = type
        _verifyNotice.postValue(
            VerifyNotice(
                type = type,
                messageRes = if (type == VerifyNotice.Type.MISMATCH) {
                    // B2b：普通模式不暴露"SN 与存储不匹配"的校验机制；原文只给开发者模式
                    if (DeveloperMode.isEnabled()) R.string.verify_attention else R.string.device_info_unverified
                } else {
                    R.string.verify_offline
                },
                token = ++noticeToken
            )
        )
    }

    // ══════════════════════════════════════════════════════════════════════
    // S1~S6 重算
    // ══════════════════════════════════════════════════════════════════════

    private fun recomputePairedRows() {
        val discovered = bleClient.scannedDevices.value.orEmpty()
            .map { it.device.address.trim().uppercase(Locale.ROOT) }
            .toSet()
        val connected = _connectedMac.value?.trim()?.uppercase(Locale.ROOT)
        val managed = _groupManagedSns.value.orEmpty()
        val remote = _remoteExecutingMac.value?.trim()?.uppercase(Locale.ROOT)

        val rows = _pairedDevices.value.orEmpty().map { record ->
            val mac = record.mac.trim().uppercase(Locale.ROOT)
            PairedDeviceRow(
                record = record,
                state = DeviceStates.resolve(
                    discovered = mac in discovered,
                    connected = connected != null && connected == mac,
                    groupManaged = record.sn > 0L && record.sn in managed,
                    remoteExecuting = remote != null && remote == mac
                )
            )
        }
        _pairedRows.value = rows

        // 眼镜 P1：把**设备页已算好的**“已配对列表 + S1~S6 + 当前连接”镜像给眼镜层。
        // 眼镜层只读这份快照（不自己读 BLE/配对记录、不复制 S1~S6 判定）。
        val currentName = _connectedMac.value?.let { mac ->
            _pairedDevices.value.orEmpty().firstOrNull {
                it.normalizedMac() == mac.trim().uppercase(Locale.ROOT)
            }?.name
        } ?: bleClient.getLastConnectedName() ?: bleClient.connectedDeviceName.value
        GlassesDeviceFacts.update(
            GlassesDeviceSummary(
                total = rows.size,
                currentName = currentName,
                currentMac = _connectedMac.value,
                connected = connected != null,
                rows = rows.mapIndexed { index, row ->
                    GlassesPairedDevice(
                        index = index + 1,
                        mac = row.record.mac,
                        name = row.record.name,
                        sn = row.record.sn,
                        state = row.state,
                        connected = row.record.normalizedMac() == connected
                    )
                }
            )
        )
    }

    /**
     * 刷新「远控占用中」的 MAC（S6）。
     *
     * 仲裁器进入 `REMOTE_EXECUTING` 时 `currentMac()` 可能还没连上（null）；等
     * `BLEClient.Connected` 回调把 MAC 补上后要再算一次 —— 所以这个方法同时挂在
     * 仲裁器状态与 BLE 连接状态两条信号上。
     */
    private fun refreshRemoteOccupancy() {
        val executing = app.connectionArbiter.currentState() == ConnectionArbiter.State.REMOTE_EXECUTING
        _remoteExecutingMac.value = if (executing) app.connectionArbiter.currentMac() else null
    }

    override fun onCleared() {
        super.onCleared()
        deviceInfoObserver?.let { bleClient.deviceInfo.removeObserver(it) }
        bleClient.storageReply.removeObserver(storageObserver)
        bleClient.connectionState.removeObserver(connectionObserver)
        app.connectionArbiter.observe().removeObserver(arbiterObserver)
        deviceInfoObserver = null
        bleClient.stopScan()
        // 界面退出 = 用户主动释放；仍走仲裁器（远控执行中会被拒，不能把远控链路掐掉）
        app.connectionArbiter.requestDisconnect()
    }
}
