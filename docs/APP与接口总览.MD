# APP 与接口总览

> **APP 同时是“遥控器 + 内容生成器 + 预览器 + 被控端 + 眼镜扩展宿主”。**
> 它向下通过 BLE 控制 CH586M，向上通过 HTTPS 接服务器/账号/组/远程指令，横向通过 AIDL 与眼镜扩展交互；本文按“启动与分层 → Android 平台接口 → 设备接口 → 服务器接口 → 被控/扩展接口”说明整体。
> 代码路径来自当前开源仓库；代码块为节选，完整实现以“文件:行号”为准。

当前 APP：`applicationId = com.fllab.cuso4_linker`，版本 7.2.0 / versionCode 383（`APP/version.properties`）。

---

## 一、模块与分层

### 1.1 Gradle 模块

| 模块 | 类型 | 职责 |
|---|---|---|
| `:app` | Android application | 主界面、生成、预览、BLE、服务器、前台服务、远程被控 |
| `:contract` | Android library | 与眼镜扩展共享的 AIDL/Parcelable/常量，最小契约 |
| `:glasses-ext` | Android application | 眼镜扩展增量 APK（2.0.0；独立 applicationId/版本线；E2 语音/模型已上收，宿主约15.9MB） |
| `:glasses-host-bridge` | Android library | 宿主侧桥接口占位，不依赖 `:app` |

`settings.gradle.kts` 的模块声明与 `app/build.gradle.kts` 的 `implementation(project(":contract"))` 是模块依赖的唯一边界；`contract` 不反向依赖 `app`。

### 1.2 包结构

```
com.asurtr.cuso4__v1
├── CUSO4Application.kt       进程级装配：BLE/仲裁/服务器/缓存/前台服务
├── MainActivity.kt           5 页 ViewPager2 容器
├── ble/                      BLEClient、ProtocolHelper、FileTransferManager、ConnectionArbiter、配对
├── net/                      ServerClient、账号/组/设备/发布/远程指令/握手
├── service/                  GenerationService、AgentService、GlassesVoiceService
├── ui/                       activity/fragment/control/device/group/adapter/view
├── viewmodel/                ImageQueueViewModel 等状态
├── util/                     `.cu` 编解码/生成/校验、FramePacer、缓存、OTA HEX 解析
├── glasses/                  CXR 会话、语音、眼镜 UI 适配
└── extension/                眼镜扩展 AIDL 宿主服务、包名/版本/下载
```

分层原则：

- **UI 不直接碰协议/文件**：Fragment 通过 ViewModel/Application 调用 `BLEClient`/`FileTransferManager`/`CuFileGenerator`；
- **BLE 只有一条连接**：所有使用者经 `ConnectionArbiter` 仲裁；
- **`.cu` 生成与预览同源**：`CuFileGenerator` 与 `CuDecoder` 共用 `CuEncoder`/`CuBlockCodec`/`BLEConstants`；
- **服务只做生命周期，不做业务状态**：`GenerationController` 持有应用级任务，页面只是观察者。

---

## 二、启动装配：`CUSO4Application`

`CUSO4Application.onCreate()`（`APP/app/src/main/java/com/asurtr/cuso4__v1/CUSO4Application.kt:333-446`）是进程级唯一装配点：

```kotlin
bleClient = BLEClient(this)
fileTransferManager = FileTransferManager(bleClient)
preferenceHelper = PreferenceHelper(this)

connectionArbiter = ConnectionArbiter(
    connectAction = ::connectBleForArbiter,
    disconnectAction = { bleClient.disconnect() },
    localDeviceMacs = { preferenceHelper.loadPairedDevices().map { it.mac } },
    remoteExecutor = ConnectionArbiter.RemoteExecutor { command, onResult -> ... }
)

fileTransferManager.onTransferSessionChanged = { active ->
    if (active) connectionArbiter.notifyTransferStarted()
    else connectionArbiter.notifyTransferFinished()
}

bleClient.frameHandler = BLEClient.FrameHandler { cmd, data ->
    when (cmd) {
        CMD_ACK, CMD_NACK, CMD_ERASE_DONE -> fileTransferManager.processFrame(cmd, data)
    }
}
```

启动时还做三件“必须最早”的事：

1. **崩溃日志**：`installCrashLogger()` / `restoreLastCrashLog()`（`setupServer()` 内）——晚一步会漏启动期崩溃；
2. **缓存清理**：`cleanupOnStartup()` 清理旧升级包、裁剪缓存、旧生成文件、预览副本；
3. **连接后自动查询**：`onConnectedReady` 里按“状态 → 版本 → 容量 → SN/设备信息”顺序发 `0x26/0x28/0x2D/0x32`，并安排自动切档（`CUSO4Application.kt:434-445`）。

> **不挡启动**：服务器握手在 `appScope` 后台跑，失败只投 `handshakeEvent`；本地生成/BLE 功能不依赖服务器。

---

## 三、UI 与页面

`MainActivity` 用 `ViewPager2` + `TabLayout` 放 5 页（`MainActivity.kt:103-111`）：

```kotlin
val pages = listOf(
    PageItem(getString(R.string.tab_device), DeviceFragment::class.java) { DeviceFragment() },
    PageItem(getString(R.string.tab_queue), ImageQueueFragment::class.java) { ImageQueueFragment() },
    PageItem(getString(R.string.tab_text), TextViewFragment::class.java) { TextViewFragment() },
    PageItem(getString(R.string.tab_preview), PreviewFragment::class.java) { PreviewFragment() },
    PageItem(getString(R.string.tab_control), ControlFragment::class.java) { ControlFragment() }
)
```

| 页面 | 主要职责 | 关键依赖 |
|---|---|---|
| 设备 | 扫描/配对/连接/已配对列表/组管理 | `BLEClient`、`PairingAdv`、`DeviceVerifier` |
| 图片 | 图片/GIF/MP4/文字入队、生成 `.cu`、发送/导出 | `ImageQueueViewModel`、`CuFileGenerator`、`FileTransferManager` |
| 文字 | 文字规格、逐字/滚动时间轴、加入队列 | `TextRender`、`TextTimeline` |
| 预览 | 打开/载入最新 `.cu`、播放/暂停/倍速/旋转/亮度 | `CuDecoder`、`CuPlayerView`、`FramePacer` |
| 控制 | 亮度/背光/旋转/暂停/电量/温度/版本/OTA | `BLEConstants`、`ProtocolHelper`、`UpdateChecker` |

其他 Activity：`LoginActivity`、`ProfileActivity`、`FeedbackActivity`；眼镜相关调试入口由 `MainActivity` 的 Intent extras 处理。

---

## 四、Android 平台接口

### 4.1 权限与硬件特性

`AndroidManifest.xml:5-45` 声明了：

- BLE：`BLUETOOTH_SCAN`（`neverForLocation`）、`BLUETOOTH_CONNECT`、精确/粗略位置（兼容旧系统）；
- 媒体：`READ_MEDIA_IMAGES`、旧系统 `READ_EXTERNAL_STORAGE(maxSdk=32)`；
- 网络/安装：`INTERNET`、`REQUEST_INSTALL_PACKAGES`；
- 前台服务：`FOREGROUND_SERVICE`、`FOREGROUND_SERVICE_DATA_SYNC`、`FOREGROUND_SERVICE_CONNECTED_DEVICE`、`POST_NOTIFICATIONS`；
- 长任务：`WAKE_LOCK`、`REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`；
- 眼镜扩展：自定义 normal 权限 `BIND_EXT_HOST`；
- 硬件特性：`bluetooth_le` 必需，`location` 非必需。

### 4.2 前台服务

`AndroidManifest.xml:133-159`：

```xml
<service android:name=".service.GenerationService"
    android:exported="false"
    android:foregroundServiceType="dataSync" />

<service android:name=".service.AgentService"
    android:exported="false"
    android:foregroundServiceType="connectedDevice" />

<service android:name=".service.GlassesVoiceService"
    android:exported="false"
    android:stopWithTask="false"
    android:foregroundServiceType="connectedDevice" />
```

- `GenerationService`：`.cu` 生成为几十秒到几分钟，FGS + `PARTIAL_WAKE_LOCK` 防锁屏后 CPU 停；通知栏有进度/取消；
- `AgentService`：允许被远程控制期间常驻，持 BLE 连接并执行服务器指令；
- `GlassesVoiceService`：眼镜语音常听，`connectedDevice` 类型（**不是 microphone**）；音频来自 CXR-L 会话，不申请 `RECORD_AUDIO`。

### 4.3 媒体/文件接口

| 场景 | Android 接口 | 注意点 |
|---|---|---|
| 选图片/GIF/视频 | `ActivityResultContracts.OpenDocument`/`GetContent` | 用 `ContentResolver` 读，不假设文件路径 |
| 导出 `.cu` | `ActivityResultContracts.CreateDocument` | SAF 返回的 `lastPathSegment` 不是文件名，必须查 `OpenableColumns.DISPLAY_NAME`（`CuExportName`） |
| 图片解码 | `BitmapFactory` + `ImageDecoder` | `BitmapFactory` 按 `inSampleSize` 下采样，避免大图 OOM |
| GIF 帧时长 | `Movie` / `GifDelayParser` | 以 GCE 延迟为准，读不到用保守默认 |
| 视频帧/时长 | `MediaMetadataRetriever` / `MediaExtractor` | PTS 驱动时间轴，不整段解码 |
| 生成裁剪缓存 | `cacheDir/crops` | 队列引用的裁剪图受保护，不随便清 |

### 4.4 网络与安全

- 服务器基址 `https://formlesslab.cn/api/app/v1/`（`net/ServerClient.kt:357`），公网 CA，系统信任库校验；
- 全局 `HttpURLConnection` 出口（`UrlConnectionTransport`），所有请求统一添加 `Authorization: Bearer`（有 token 时）与 `Accept: application/json`；
- `client_id` 由本机生成并持久化（`ClientId`），服务器用它做在线状态/限流/指令投递；
- 账号 token 存 `TokenVault`（Android Keystore AES-GCM 封装），不落明文；
- 敏感日志（token、SN 等）在 `Diagnostics` 层脱敏后才进反馈附件。

---

## 五、与固件的接口：BLE

APP 使用 `BLEClient` 连接 `CUSO4_` 前缀设备，服务/特征固定：

- Service `0000FFE0-...`；
- Write `0000FFE1-...`（Write Without Response，**要求加密链路**）；
- Notify `0000FFE2-...`（CCCD 需加密写）。

单帧协议 = `CMD(1) + SEQ(2) + LEN(2) + FLAGS(1) + payload`，大端；文件传输/OTA/命令/查询全部走这一层。详细帧格式、命令表、传输状态机见 `蓝牙总览.MD`。

APP 侧关键类：

| 类 | 职责 |
|---|---|
| `BLEClient` | 扫描/连接/绑定/服务发现/MTU/PHY/通知/写队列 |
| `ProtocolHelper` | 帧、文件头、数据块、OTA 头、ACK/NACK、状态/电量/版本解析 |
| `FileTransferManager` | 擦除→文件头→窗口数据→ACK→FIN→完成/失败 |
| `ConnectionArbiter` | 本地 UI / 远控共用一条 BLE 链路，传输期间互斥 |
| `BleDeviceGateway` | 把“控制命令”封装成 BLE 请求并等 ACK |
| `PairingAdv` / `BleFirmwarePairingPort` | 配对广播状态、0x12/0x13 配对管理 |

---

## 六、与服务器的接口

### 6.1 HTTP 出口

`ServerClient` 是唯一 HTTP 出口（`net/ServerClient.kt:130-315`）：

```kotlin
val baseUrl: String = BASE_URL,          // https://formlesslab.cn/api/app/v1/
private val tokenProvider: () -> String? = { null },
private val clientIdProvider: () -> String? = { null },

suspend fun postJson(path: String, body: JSONObject? = null, auth: Boolean = true, ...): JSONObject
suspend fun getJson(path: String, query: Map<String, String?> = emptyMap(), ...): JSONObject
suspend fun postBytes(path: String, body: ByteArray, ...): JSONObject
suspend fun getBytes(path: String, rangeFrom: Long? = null, ...): ByteArray
```

统一信封/错误处理在 `ApiEnvelope`/`ApiFailure`/`ApiCode`；失败日志带 `req_id`（反馈工单与服务器日志对账用），但 `req_id` 不进用户可见文案。

### 6.2 接口域

| 域 | 类 | 说明 |
|---|---|---|
| 账号 | `AccountApi` | 邮箱验证码/注册/登录/改密/改邮箱/资料 |
| 会话 | `SessionGuard`/`TokenVault` | 登录门禁、token 解密/无效时清缓存 |
| 握手 | `HandshakeGate`/`HandshakeModels` | 版本/固件/SN/产品上报，带回归属/入组/更新请求 |
| 设备/组 | `DeviceApi`/`GroupApi`/`GroupAllow` | 我的设备、组、allow_mask、加入申请 |
| 远程指令 | `CmdChannel`/`CmdApi`/`PresenceApi` | 长轮询取指令、在线心跳、执行回执 |
| 发布/OTA | `ReleaseApi`/`UpdateChecker` | App/固件发布信息、下载、校验 |
| 文件中转 | `BlobApi`/`CuRelay`/`CuRelayDownloader` | `.cu` 分块上传/下载（客户端之间中转） |
| 反馈 | `FeedbackApi`/`Diagnostics` | 用户反馈 + 脱敏日志附件 |

### 6.3 握手与账号的衔接

`CUSO4Application.setupServer()`（`CUSO4Application.kt:482-544`）装配：

```kotlin
tokenVault = TokenVault(KeystoreAeadBox(), PrefsTokenKv(preferenceHelper))
serverClient = ServerClient(
    baseUrl = ServerClient.resolveBaseUrl(BuildConfig.DEV_SERVER_BASE_URL),
    tokenProvider = { tokenVault.load() },
    clientIdProvider = { preferenceHelper.getClientId() },
    debugLog = { msg -> appendLog(msg) }
)
sessionGate = SessionGuard(...)
handshakeGate = HandshakeGate(...)
```

“启动握手”失败只通知、不挡本地功能；联网操作前由 `SessionGuard` 保证登录门禁（`ensureHandshake(force=true)`）。

---

## 七、被控端与远程指令

`AgentService` 是被控端前台服务：`startLoop()` 里建 `CmdChannel`，由 `RemoteCmdRunner` 拉取/执行服务器指令；执行前经 `ConnectionArbiter.requestRemoteExecute()` 拿到 BLE 链路，完成后回执。

流程：

1. 服务器 `cmd_id` 游标 → `CmdChannel.tick()`；
2. `RemoteCmdRunner` 解析指令（亮度/背光/播放/发送 `.cu` 等）；
3. `ConnectionArbiter` 判断当前是否本地占用/传输中；忙则拒绝或等待；
4. `BleDeviceGateway` 发 BLE 命令并等设备 ACK；
5. `RemoteCommandDispatcher` 把结果转成 `ExecOutcome` 回服务器；
6. 断链/超时/低电/过温都收敛成明确失败，不假装成功。

> 远程执行与本地 UI **共用一条 BLE 链路**；`ConnectionArbiter` 的互斥是“传输中不接受远控启动”的唯一保证，避免两个写循环同时往 FFE1 写。

---

## 八、眼镜扩展接口（AIDL）

`contract` 模块定义 AIDL 接口（`IGlassesHost`/`IGlassesExt`/回调/Parcelable）。宿主 `ExtHostService` 是唯一 Binder 入口：

- `AndroidManifest` 声明 `exported=true` + 自定义 `normal` 权限；
- `onBind` 返回 `IGlassesHost.Stub`；
- `attach()` 做 **uid / 包名 / 签名证书** 二次校验（`ExtHostService.kt:149-165`），不通过的调用方直接拒绝；
- `getProtocolInfo()`/`requestDeviceFacts()`/`getLatestCu()` 暴露宿主能力；
- `executeCommand()` 把扩展命令经既有 BLE/队列执行；
- `openPhotoHandoff()`/`deliverVoiceIntent()` 处理拍照与语音意图。

```kotlin
override fun attach(...): AttachResult {
    val denied = verifyCaller()
    if (denied != null) return AttachResult(denied, ...)
    val neg = Contract.negotiate(...)
    ...
}
```

> `ExtHostService` 不直接信任包名/权限：`verifyCaller()` 同时校验 UID、包列表与签名证书，Binder 侧再校验一次；权限只是第一道门。

---

## 九、APP 侧 OTA

APP 的 OTA 分两条：

1. **APP 自身升级**：`UpdateChecker.downloadAsset` → 校验 SHA/hash → `REQUEST_INSTALL_PACKAGES` 安装；
2. **设备固件 OTA**：下载固件 → **`IntelHex.parseFile` 解析成镜像** → 写临时 `.bin` → `FileTransferManager.startOtaTransfer(bin, version)`。

关键代码（`ControlFragment.kt:1036-1069`）：

```kotlin
/* OTA 必须传**镜像**, 不能传 .hex 文本:
 * 固件 OTA_InstallStaged() 是把收到的字节原样写进内部 CodeFlash 的,
 * 传 523KB 的 ASCII HEX 会装出一个无法启动的镜像。这里先解析成镜像再传 */
val image = when (val parsed = IntelHex.parseFile(file)) {
    is IntelHex.Result.Fail -> { ...; return@launch }
    is IntelHex.Result.Ok -> parsed
}
val binFile = java.io.File(file.parentFile, file.nameWithoutExtension + ".bin")
binFile.writeBytes(image.image.bytes)
...
app.fileTransferManager.startOtaTransfer(binFile.absolutePath, verShort)
```

`IntelHex` 还预检“镜像基址必须是 0x4000、大小 ≤256KB（OTA 暂存区）”；不满足直接拒收，不开始传输。固件侧收尾校验/写元数据/复位见 `固件与接口总览.MD`。

---

## 十、错误、观测与缓存

| 机制 | 说明 |
|---|---|
| BLE 连接失败 | `BLEClient.connectFailure` 枚举：超时/MTU 协商失败/MTU 过小/绑定失败/被对端拒绝 |
| 传输失败 | `FileTransferManager` 状态机 → `ERROR` + 原因；ACK 超时/断链/写回丢/低电/过温/校验失败分别有文案 |
| 生成失败 | `GenerationController` 记录 runId/owner/异常栈；FGS 通知可取消 |
| 日志 | `CUSO4Application.logBuffer` 环形缓冲；反馈页可附带最近日志（`Diagnostics` 脱敏） |
| 崩溃 | `installCrashLogger` 写 `cacheDir/last_crash.txt`；启动时恢复 |
| 缓存 | `CUSO4Application.sweepCache()`/`cleanupOnStartup()`；保护队列引用、最新生成文件、导出文件 |
| 开发者模式 | 版本号 7 连击切换；普通 UI 不显示 SN/容量/错误码/日志 |
| 编码线程 | 控制页开发者卡片：默认多线程，可切单线程；并行只影响逐块 DCT/AC 能量，单/多线程产物逐字节一致 |
| 视频实测/生成互斥 | 点生成时先取消导入实测并等待 MediaMetadataRetriever 释放，再启动生成；重复点击只算一次 |

---

## 十一、代码地图

| 层 | 文件 | 职责 |
|---|---|---|
| 应用装配 | `CUSO4Application.kt` | BLE/仲裁/服务器/缓存/前台服务/握手 |
| 主容器 | `MainActivity.kt` | 5 页 ViewPager2、主题、眼镜 Intent |
| BLE | `ble/BLEClient.kt`、`ProtocolHelper.kt`、`FileTransferManager.kt`、`ConnectionArbiter.kt` | 连接/帧/传输/仲裁 |
| 网络 | `net/ServerClient.kt`、`AccountApi.kt`、`CmdChannel.kt`、`HandshakeGate.kt` | HTTP、账号、远程指令、握手 |
| 生成 | `util/CuFileGenerator.kt`、`CuEncoder.kt`、`CuRepresentation.kt`、`FramePacer.kt` | `.cu` 生成 |
| 预览 | `util/CuDecoder.kt`、`ui/view/CuPlayerView.kt`、`PreviewFragment.kt` | 解码/显示 |
| 前台服务 | `service/GenerationService.kt`、`AgentService.kt`、`GlassesVoiceService.kt` | 长任务/被控/语音 |
| 眼镜扩展 | `extension/ExtHostService.kt`、`contract` AIDL | Binder 宿主接口 |
| 工具 | `util/IntelHex.kt`、`UpdateChecker.kt`、`CachePolicy.kt`、`Diagnostics.kt` | OTA 解析、升级、缓存、日志脱敏 |

---

## 十二、排障入口

1. **连不上设备**：先看扫描是否过滤到 `CUSO4_` 名字、`connectFailure` 具体枚举（MTU/绑定/被拒），再看固件是否在 PAIRING 模式；
2. **连上但发不了文件**：看 `FileTransferManager` 状态（擦除 ACK/0x2C/文件头/ACK 偏移）、固件 NACK 码；
3. **生成失败**：看 `GenerationController` 失败日志（异常栈）与 `CuFileGenerator` 的 `CUVID` 阶梯日志；
4. **预览卡顿**：看 `PreviewFragment` ticker 是否每 tick 只渲染一帧、`FramePacer` 是否在丢帧而不是补帧；
5. **远控失败**：看 `AgentService` 是否常驻、`ConnectionArbiter` 是否被本地传输占用、服务器回执码；
6. **OTA 失败**：先确认传的是解析后的镜像而非 HEX；再看 0x10 后暂存擦除、CRC32、电量、bootloader 安装。
