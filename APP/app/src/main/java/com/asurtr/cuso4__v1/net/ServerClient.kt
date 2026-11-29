package com.asurtr.cuso4__v1.net

import android.util.Log
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.URLEncoder
import java.net.UnknownHostException
import java.nio.charset.StandardCharsets
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** 一次 HTTP 调用的入参（传输层与业务层之间的接缝，便于单测注入假实现） */
data class HttpRequest(
    val method: String,
    val url: String,
    val headers: Map<String, String>,
    val body: ByteArray? = null,
    /**
     * 本次调用的读超时（ms）；null = 用传输层实例的默认值。
     *
     * **E18**：`.cu` 云中转为 256KB/块，弱网下单块 5s 读超时太紧 ⇒ 分块上传/下载
     * 显式传 [ServerClient.BLOB_TIMEOUT_MS]（30s）。做成**每请求**覆盖（而不是另建
     * 一个传输层实例），是为了让"哪类请求用长超时"能在 JVM 单测里直接断言。
     */
    val readTimeoutMs: Int? = null
)

/** 一次 HTTP 调用的出参（判定需要的四样：状态、体、`Retry-After`、`X-Request-Id`） */
data class HttpResponse(
    val status: Int,
    val body: ByteArray,
    val retryAfterSec: Int? = null,
    /**
     * 响应头 `X-Request-Id`（服务器每个响应都带；与失败体里的 `req_id` **同源同值**）。
     *
     * 为什么要带出来：出问题时客服只能靠用户截图，而这个 id 是把截图对到服务器日志同一行的
     * **唯一钥匙**（`Reply.php` 用它串起请求）。APP 侧只把它**记进日志**，不显示给用户。
     */
    val requestId: String? = null
) {
    fun bodyText(): String = String(body, StandardCharsets.UTF_8)
}

/**
 * 传输层接缝。**唯一实现**是 [UrlConnectionTransport]；单测注入假实现即可覆盖
 * 全部信封/失败分派逻辑，不需要网络也不需要 Android。
 */
interface HttpTransport {
    /** 阻塞式执行（调用方负责放到 IO 线程） */
    fun call(request: HttpRequest): HttpResponse
}

/**
 * `HttpURLConnection` 实现（**不引入任何第三方网络库**，与既有 [com.asurtr.cuso4__v1.util.WarrantyApi]
 * 同一口径）。
 *
 * 超时口径（`DESIGN_账号与组管理_V1.md` §6.3 写死）：连接 3s + 读 5s。
 * 大文件分块（`.cu` 中转为 256KB/块）由 [HttpRequest.readTimeoutMs] **逐请求**覆盖为
 * [ServerClient.BLOB_TIMEOUT_MS]（30s）—— 见 E18。
 */
class UrlConnectionTransport(
    private val connectTimeoutMs: Int = ServerClient.CONNECT_TIMEOUT_MS,
    private val readTimeoutMs: Int = ServerClient.READ_TIMEOUT_MS
) : HttpTransport {

    override fun call(request: HttpRequest): HttpResponse {
        var conn: HttpURLConnection? = null
        try {
            conn = (URL(request.url).openConnection() as HttpURLConnection).apply {
                requestMethod = request.method
                connectTimeout = connectTimeoutMs
                readTimeout = request.readTimeoutMs ?: readTimeoutMs
                instanceFollowRedirects = true
                for ((k, v) in request.headers) setRequestProperty(k, v)
                if (request.body != null) {
                    doOutput = true
                    setFixedLengthStreamingMode(request.body.size)
                }
            }
            request.body?.let { conn.outputStream.use { out -> out.write(it) } }

            val status = conn.responseCode
            val stream = if (status in 200..299) conn.inputStream else conn.errorStream
            val bytes = stream?.use { input ->
                val buf = ByteArrayOutputStream()
                val chunk = ByteArray(16 * 1024)
                while (true) {
                    val n = input.read(chunk)
                    if (n <= 0) break
                    buf.write(chunk, 0, n)
                }
                buf.toByteArray()
            } ?: ByteArray(0)
            return HttpResponse(
                status = status,
                body = bytes,
                retryAfterSec = parseRetryAfter(conn.getHeaderField("Retry-After")),
                requestId = conn.getHeaderField("X-Request-Id")?.takeIf { it.isNotBlank() }
            )
        } catch (e: SocketTimeoutException) {
            throw ApiException(ApiFailure.Timeout(e.message))
        } catch (e: UnknownHostException) {
            throw ApiException(ApiFailure.Network(e.message ?: "unknown host"))
        } catch (e: ApiException) {
            throw e
        } catch (e: Exception) {
            throw ApiException(ApiFailure.Network(e.message ?: e.javaClass.simpleName))
        } finally {
            conn?.disconnect()
        }
    }

    /** `Retry-After` 可能是秒数也可能是 HTTP 日期；只认秒数，其余交给调用侧的默认值 */
    private fun parseRetryAfter(raw: String?): Int? =
        raw?.trim()?.toIntOrNull()?.takeIf { it > 0 }
}

/**
 * **APP 唯一的 HTTP 出口**（`DESIGN_账号与组管理_V1.md` §10）。
 *
 * 三条铁律：
 *  1. 基址留空 ⇒ **一个请求都不发**，直接抛 [ApiFailure.NotConfigured]
 *     （"服务器未接入"必须与"用户网络故障"分开，见 [ApiFailure]）；
 *  2. 业务失败一律走 [ApiEnvelope]，调用方只看 [ApiFailure]；
 *  3. 令牌只在**需要认证**的接口上带（`Authorization: Bearer <token>`，43 字符 base64url）。
 *
 * 基址（服务器已实现）：`https://formlesslab.cn/api/app/v1/`
 *   · 域名走**公共 CA（DigiCert）**，客户端用系统信任库即可 —— 不再依赖私有 CA；
 *   · 服务器侧的下载 URL 也一直是域名 ⇒ 全链路只留一个主机名，排查只看一处；
 *   · ⚠ **IP 入口已彻底不用**（V4.11.10）：`network_security_config.xml` 里 IP 那一节与自有 CA
 *     信任锚都已删除 ⇒ 客户端连 IP 会 TLS 校验失败。这是刻意的 ——
 *     用 IP 登录必须往客户端塞一张自有 CA，那等于让所有手机信任一把我们自己签的根，不安全。
 * 备案通过后换 `https://formlesslab.cn/api/app/v1/` —— 证书与信任锚都不用动。
 */
class ServerClient(
    /**
     * 基址。**公开只读**：调用方要能判断「这个客户端有没有配置」
     * （见 `WarrantyApi.verify` 的 Skipped 分支），而不是去读那个写死的常量。
     */
    val baseUrl: String = BASE_URL,
    private val transport: HttpTransport = UrlConnectionTransport(),
    /** 令牌提供者（登录后非空；P1 接加密存储） */
    private val tokenProvider: () -> String? = { null },
    /** `client_id` 提供者（必填：handshake/register/login/presence/pending 都校验） */
    private val clientIdProvider: () -> String? = { null },
    /**
     * 日志出口。默认只写 Logcat；**应用层会注入一个"既写 Logcat、又进环形缓冲"的实现**
     * （那份缓冲就是"帮助与反馈"随工单上传的日志，`CUSO4Application.logBuffer`）——
     * 失败日志里的 `req_id` 要靠它才能到达客服手里。
     */
    private val debugLog: (String) -> Unit = { Log.d(TAG, it) }
) {

    /** 服务器是否已接入（基址留空 = 未接入 ⇒ 全部联网功能显示"未接入"且不发请求） */
    val configured: Boolean get() = baseUrl.isNotBlank()

    val clientId: String? get() = clientIdProvider()

    // ══════════════════════════════════════════════════════════════════
    // JSON 接口
    // ══════════════════════════════════════════════════════════════════

    /** `POST` 一个 JSON（[body] 为 null 时发 `{}`），返回 [acceptCodes] 认可的回包（默认只认 `code=0`） */
    suspend fun postJson(
        path: String,
        body: JSONObject? = null,
        auth: Boolean = true,
        query: Map<String, String> = emptyMap(),
        acceptCodes: Set<Int> = setOf(ApiCode.OK)
    ): JSONObject = request("POST", path, query, (body ?: JSONObject()).toString(), auth, acceptCodes = acceptCodes)

    /** `GET` 一个 JSON 接口，`query` 会被 URL 编码（值里 null 的项直接省略） */
    suspend fun getJson(
        path: String,
        query: Map<String, String?> = emptyMap(),
        auth: Boolean = true,
        acceptCodes: Set<Int> = setOf(ApiCode.OK)
    ): JSONObject = request("GET", path, query, null, auth, acceptCodes = acceptCodes)

    // ══════════════════════════════════════════════════════════════════
    // 二进制接口（P4 的 .cu 中转：分块上传 / 下载）
    // ══════════════════════════════════════════════════════════════════

    /** 上传一块二进制（`POST /blob/part?blob_id=…&index=k`），返回回包 JSON */
    suspend fun postBytes(
        path: String,
        body: ByteArray,
        contentType: String = "application/octet-stream",
        query: Map<String, String?> = emptyMap(),
        auth: Boolean = true
    ): JSONObject {
        val headers = buildHeaders(auth, hasBody = true, contentType = contentType)
        // E18：分块上传走长读超时（30s），不是默认的 5s
        val response = execute("POST", path, query, body, headers, readTimeoutMs = BLOB_TIMEOUT_MS)
        return decideAndLog(response, path)
    }

    /**
     * 下载二进制（`GET /blob/{id}`，支持 `Range`）；**成功时返回原始字节，不回信封**。
     *
     * 三条口径：
     *  1. 2xx 就是文件内容（`.cu` 可能几 MB，绝不能当 JSON 去解析）；
     *  2. 万一 2xx 回的却是 JSON 错误信封（`{...}`），也认得出来并抛业务失败；
     *  3. **已销毁 ⇒ 404** ⇒ [ApiFailure.Http]`(404)`，调用方显示"文件已过期，请重新发送"。
     */
    suspend fun getBytes(
        path: String,
        query: Map<String, String?> = emptyMap(),
        auth: Boolean = true,
        rangeFrom: Long? = null,
        rangeTo: Long? = null
    ): ByteArray {
        val headers = buildHeaders(auth, hasBody = false, contentType = null).toMutableMap()
        if (rangeFrom != null) {
            headers["Range"] = if (rangeTo != null) "bytes=$rangeFrom-$rangeTo" else "bytes=$rangeFrom-"
        }
        // E18：分块下载同样走长读超时（30s），否则弱网下 256KB/块必然频繁超时
        val response = execute("GET", path, query, null, headers, readTimeoutMs = BLOB_TIMEOUT_MS)
        if (response.status in 200..299) {
            val text = response.bodyText().trimStart()
            if (text.startsWith("{")) {
                // 服务器按规范回二进制；真回了 JSON 就说明它在报错（200 + code!=0）
                decideAndLog(response, "blob(下载)")
            }
            return response.body
        }
        decideAndLog(response, "blob(下载)")
        error("unreachable")
    }

    // ══════════════════════════════════════════════════════════════════
    // 内部
    // ══════════════════════════════════════════════════════════════════

    private suspend fun request(
        method: String,
        path: String,
        query: Map<String, String?>,
        body: String?,
        auth: Boolean,
        contentType: String = JSON_CONTENT_TYPE,
        acceptCodes: Set<Int> = setOf(ApiCode.OK)
    ): JSONObject {
        val headers = buildHeaders(auth, hasBody = body != null, contentType = contentType)
        val response = execute(method, path, query, body?.toByteArray(StandardCharsets.UTF_8), headers)
        return decideAndLog(response, path, acceptCodes)
    }

    /**
     * 解析信封；**失败时先把 `req_id` 记进日志再抛**。
     *
     * 为什么放在这一层：`req_id` 是客服把用户截图对到服务器日志同一行的**唯一钥匙**，
     * 而 APP 的日志缓冲会随"帮助与反馈"一起上传（用户勾选"附带日志"时）。
     * 放在唯一的 HTTP 出口上，就不会漏掉任何一条失败路径。
     *
     * ⚠ **只进日志**，不进用户可见文案 —— 那是一串内部 id，对用户没有意义。
     */
    private fun decideAndLog(
        response: HttpResponse,
        label: String,
        acceptCodes: Set<Int> = setOf(ApiCode.OK)
    ): JSONObject = try {
        ApiEnvelope.decide(
            status = response.status,
            body = response.bodyText(),
            retryAfterSec = response.retryAfterSec,
            acceptCodes = acceptCodes,
            requestId = response.requestId
        )
    } catch (e: ApiException) {
        val reqId = when (val f = e.failure) {
            is ApiFailure.Business -> f.reqId
            is ApiFailure.Http -> f.reqId
            else -> response.requestId
        }
        val code = when (val f = e.failure) {
            is ApiFailure.Business -> f.code
            is ApiFailure.Http -> f.status
            else -> -1
        }
        // 与上面的请求日志同一口径：单测里 android.util.Log 是抛 Stub! 的桩，
        // **日志失败绝不许影响请求**（否则一次日志异常会把业务失败改写成别的失败）
        runCatching {
            debugLog(
                "HTTP 失败 $label code=$code" + (reqId?.let { " req_id=$it" } ?: "") +
                    "（把 req_id 提供给客服可快速定位）"
            )
        }
        throw e
    }

    private fun buildHeaders(auth: Boolean, hasBody: Boolean, contentType: String?): Map<String, String> {
        val headers = mutableMapOf("Accept" to "application/json")
        if (hasBody && contentType != null) headers["Content-Type"] = contentType
        if (auth) {
            val token = tokenProvider()
            if (!token.isNullOrBlank()) headers["Authorization"] = "Bearer $token"
        }
        return headers
    }

    private suspend fun execute(
        method: String,
        path: String,
        query: Map<String, String?>,
        body: ByteArray?,
        headers: Map<String, String>,
        readTimeoutMs: Int? = null
    ): HttpResponse {
        if (!configured) throw ApiException(ApiFailure.NotConfigured)
        val url = buildUrl(path, query)
        // 单测里 android.util.Log 是抛 Stub! 的桩 ⇒ 日志失败绝不许影响请求
        runCatching { debugLog("$method $url${if (body != null) " (${body.size}B)" else ""}") }
        return withContext(Dispatchers.IO) {
            transport.call(
                HttpRequest(
                    method = method,
                    url = url,
                    headers = headers,
                    body = body,
                    readTimeoutMs = readTimeoutMs
                )
            )
        }
    }

    /** 基址 + 路径 + 查询串；`query` 里值为 null 的项省略（如 `held_sn=` 不出现） */
    internal fun buildUrl(path: String, query: Map<String, String?> = emptyMap()): String {
        val base = baseUrl.trimEnd('/') + "/" + path.trimStart('/')
        val qs = query.entries
            .filter { it.value != null }
            .joinToString("&") { "${encode(it.key)}=${encode(it.value!!)}" }
        return if (qs.isEmpty()) base else "$base?$qs"
    }

    private fun encode(s: String): String = URLEncoder.encode(s, "UTF-8")

    companion object {
        private const val TAG = "ServerClient"

        /**
         * 服务器基址（末尾必须带 `/`）。**服务器已实现**（2026-09-27 核对）。
         * 留空即"未接入"：所有联网功能显示"未接入"并**不发任何请求**（离线可用性优先）。
         */
        /**
     * API 基址（**唯一一处**；改这里就等于全 APP 换服务器地址）。
     *
     * 2026-10-05（V4.11.9 换域名、V4.11.10 收敛为只走域名）：
     * 域名是备案后的正式入口，证书由公共 CA 签发 ⇒ 用系统信任库即可，**不再引入任何自有 CA**；
     * 而服务器侧的 `release_base_url` 早就是它 —— 下载 URL 与请求基址在同一个主机上。
     * ⚠ **不要再把这里改回 IP**：网络安全配置里 IP 的信任锚已经删掉，改回只会让所有请求 TLS 失败；
     * 真的需要临时直连 IP，请走电脑上的 `curl`（见 `_rel` 里的探活脚本），不要动 APP。
     */
    const val BASE_URL = "https://formlesslab.cn/api/app/v1/"

        /**
         * 基址解析：**空白覆盖值一律回落 [BASE_URL]**。
         *
         * 生产构建的 `BuildConfig.DEV_SERVER_BASE_URL` 恒为空串，所以线上只有一个来源；
         * 台架联调时用 `-PdevServerBaseUrl=http://127.0.0.1:PORT/api/app/v1/` 构建 debug 包
         * 即可把 OTA 检查/下载指向本机 mock 服务器（见 `obj/_v3_work/ota_mock_server.py`）。
         */
        fun resolveBaseUrl(devOverride: String?): String =
            if (devOverride.isNullOrBlank()) BASE_URL else devOverride.trim()

        const val JSON_CONTENT_TYPE = "application/json; charset=utf-8"

        /** 连接超时（§6.3 写死 3s） */
        const val CONNECT_TIMEOUT_MS = 3_000

        /** 读超时（§6.3 写死 5s） */
        const val READ_TIMEOUT_MS = 5_000

        /** 分块上传/下载用的长超时（256KB/块；服务器 `PART_SIZE=262144`） */
        const val BLOB_TIMEOUT_MS = 30_000
    }
}
