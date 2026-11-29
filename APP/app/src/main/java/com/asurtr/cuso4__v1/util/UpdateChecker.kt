package com.asurtr.cuso4__v1.util

import android.content.Context
import android.content.Intent
import android.util.Log
import com.asurtr.cuso4__v1.net.ApiException
import com.asurtr.cuso4__v1.net.ApiFailure
import com.asurtr.cuso4__v1.net.ReleaseApi
import com.asurtr.cuso4__v1.net.ServerClient
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 更新检查与下载 —— **唯一更新源是我们自己的服务器**（V4.11.2 起）。
 *
 * ### 为什么换掉 GitHub
 * 旧实现直连 `api.github.com/repos/ASurtr-Zhang/CUSO4_APK_HEX/releases`，那条通路有四个问题：
 *  1. 与"服务器是唯一分发渠道"冲突（两套口径、两处能发版）；
 *  2. 要"拉全部 release 再自己挑版本最高"（GitHub 的 `/latest` 按创建时间，曾误报"已是最新"）；
 *  3. **下载后一步校验都没有**；
 *  4. 仓库要额外维护一份二进制。
 * 现在改为：`GET /release/latest?class=app|fw[&product=][&target=][&sn=]` + 下载后**校验摘要**。
 *
 * ### 三条写死的规矩
 *  1. **服务器说"判别信息不足"⇒ 没有更新**（`release:null`，不是错误）：APP 必须带 `product`
 *     （APP 包按型号）与 `sn`（固件按变体），否则服务器宁可不下发也不给错包。
 *  2. **下载必须校验**：APP 比 `sha256`、固件比 `md5`；不符 ⇒ **删文件**并如实报错，
 *     绝不把没验过的包交给安装器 / OTA。
 *  3. 失败文案分开：网络/服务器类走 [ApiFailure]（由 `NetText` 出人话），
 *     本地/协议类走 [CheckResult.error]；**"检查失败"永远不能显示成"已是最新"**。
 *
 * ### 为什么这里自己开 `HttpURLConnection`（而不复用 `ServerClient`）
 * 下载要**边收边算摘要 + 报进度**（15MB 的 APK 不该整个读进内存等算完），而
 * `ServerClient` 的传输接缝是"整包 ByteArray"。所以这里保留一条流式下载路径 —— 它是
 * **唯一的例外**：只下载、只认 2xx 与 JSON 错误信封，**绝不**用来发业务请求（业务一律走 `ServerClient`）。
 */
object UpdateChecker {

    private const val TAG = "UpdateChecker"
    private const val CONNECT_TIMEOUT = 10_000
    private const val READ_TIMEOUT = 60_000
    private const val BUFFER_BYTES = 64 * 1024

    /** `context.cacheDir` 下的下载目录（安装器只能读 FileProvider 暴露的路径） */
    private const val APK_DIR = "apks"

    /**
     * 一个可下载的包（由服务器 manifest 转来）。
     *
     * @param name 真实文件名（服务器 `file_name`；**不是** URL 末段 —— 那是路由词 `file`）
     * @param sha256 APP 包的摘要；固件为 null
     * @param md5 固件的摘要；APP 包为 null
     * @param notes 变更说明正文（服务器给文本，对话框里直接显示）
     */
    data class AssetInfo(
        val name: String,
        val version: String,
        val downloadUrl: String,
        val sha256: String? = null,
        val md5: String? = null,
        val size: Long? = null,
        val notes: String = ""
    ) {
        /** 该用哪个算法校验（服务器按文件类给其中一个） */
        val hashAlgo: HashCheck.Algo? get() = when {
            !sha256.isNullOrBlank() -> HashCheck.Algo.SHA256
            !md5.isNullOrBlank() -> HashCheck.Algo.MD5
            else -> null
        }

        /** 期望的摘要值（与 [hashAlgo] 配对） */
        val expectedHash: String? get() = sha256?.takeIf { it.isNotBlank() } ?: md5
    }

    /**
     * 检查结论。
     *
     * @param failure 网络/服务器类失败（UI 用 `NetText.reasonOf` 转文案）
     * @param error 本地/协议类失败（UI 直接显示这一句）；与 [failure] 至多一个非空
     */
    data class CheckResult(
        val hasUpdate: Boolean = false,
        val latestVersion: String = "",
        val asset: AssetInfo? = null,
        val failure: ApiFailure? = null,
        val error: String? = null,
        /** 服务器明确说"没有这个版本/判别信息不足"时为 true（UI 显示"已是最新"而不是失败） */
        val noReleaseOnServer: Boolean = false
    )

    /** 下载结论：[file] 与（[error] 或 [hashMismatch]）恰有一侧成立 */
    data class DownloadResult(
        val file: File? = null,
        val error: String? = null,
        /** 摘要不符（文件已删）—— UI 必须给一句专门的话，不能混进"下载失败" */
        val hashMismatch: Boolean = false
    )

    // ══════════════════════════════════════════════════════════════════
    // 检查
    // ══════════════════════════════════════════════════════════════════

    /**
     * 检查 APP 是否有新版本。
     *
     * @param product 型号 code（**必带**：服务器按型号取包，缺了就不下发）
     * @param localVersion 本机 `versionName`（握手/查询都只认 versionName 口径）
     */
    suspend fun checkSoftwareUpdate(
        client: ServerClient,
        product: String,
        localVersion: String,
        channel: String? = null
    ): CheckResult = check(client, ReleaseApi.CLASS_APP, localVersion, product = product, channel = channel)

    /**
     * 检查固件是否有新版本。
     *
     * @param sn 当前连着的设备 SN（**单数**：服务器据出厂库推变体）；没连设备就传 null
     *          —— 服务器那时**不下发**（两个变体的固件不同，发错等于让用户装错包）
     * @param localVersion 设备当前上报的固件版本（形如 `4.7.0`）
     */
    suspend fun checkFirmwareUpdate(
        client: ServerClient,
        sn: Long?,
        localVersion: String,
        target: String? = null
    ): CheckResult = check(client, ReleaseApi.CLASS_FW, localVersion, target = target, sn = sn)

    private suspend fun check(
        client: ServerClient,
        classCode: String,
        localVersion: String,
        product: String? = null,
        target: String? = null,
        sn: Long? = null,
        channel: String? = null
    ): CheckResult {
        val manifest = try {
            ReleaseApi.latest(
                client = client,
                classCode = classCode,
                product = product,
                target = target,
                sn = sn,
                channel = channel
            )
        } catch (e: ApiException) {
            // 服务器/网络失败：交给 UI 用 NetText 出文案（"未接入/网络不可用/服务器返回错误(code)"）
            return CheckResult(failure = e.failure)
        } catch (e: Exception) {
            Log.e(TAG, "检查更新失败", e)
            return CheckResult(error = e.message ?: e.javaClass.simpleName)
        }

        // 服务器说"没有可用版本"（判别信息不足 / 该类没发过 / 全下线）⇒ 这是**正常结论**
        if (manifest == null) return CheckResult(noReleaseOnServer = true)

        val asset = AssetInfo(
            name = manifest.fileName.ifBlank { "CUSO4_${manifest.ver}" },
            version = manifest.ver,
            downloadUrl = manifest.url,
            sha256 = manifest.sha256,
            md5 = manifest.md5,
            size = manifest.size,
            notes = manifest.notes
        )

        // 服务器没给摘要 ⇒ 不当"有更新"（更不能下完就装）：这是协议问题，如实说
        if (asset.hashAlgo == null) {
            return CheckResult(
                error = "服务器没有提供校验值（${manifest.classCode}），拒绝在未校验的情况下更新"
            )
        }

        return if (isNewer(manifest.ver, localVersion)) {
            CheckResult(hasUpdate = true, latestVersion = manifest.ver, asset = asset)
        } else {
            CheckResult(latestVersion = manifest.ver)
        }
    }

    // ══════════════════════════════════════════════════════════════════
    // 下载（流式 + 边下边算摘要 + 校验）
    // ══════════════════════════════════════════════════════════════════

    /**
     * 下载到 `context.cacheDir/apks/`（下载前清空该目录），**下完立刻校验摘要**。
     *
     * 校验不过 ⇒ **删掉文件**并回 [DownloadResult.hashMismatch]（半个/被换过的包绝不留盘）。
     *
     * @param onProgress 进度 0~100（服务器不给 `Content-Length` 时不回调）
     */
    suspend fun downloadAsset(
        context: Context,
        asset: AssetInfo,
        onProgress: (Int) -> Unit
    ): DownloadResult = withContext(Dispatchers.IO) {
        val algo = asset.hashAlgo
        val expected = asset.expectedHash
        if (algo == null || expected.isNullOrBlank()) {
            return@withContext DownloadResult(
                error = "缺少校验值，拒绝下载（未校验的包不允许安装）"
            )
        }

        var conn: HttpURLConnection? = null
        var outFile: File? = null
        try {
            conn = (URL(asset.downloadUrl).openConnection() as HttpURLConnection).apply {
                connectTimeout = CONNECT_TIMEOUT
                readTimeout = READ_TIMEOUT
                instanceFollowRedirects = true
            }
            val responseCode = conn.responseCode
            if (responseCode != HttpURLConnection.HTTP_OK) {
                // 服务器的错误信封是 JSON（`{"code":404,"reason":"该版本文件已下线…"}`）——
                // 把人话 reason 带出来，别只显示一个 HTTP 码
                val reason = runCatching {
                    val body = conn.errorStream?.bufferedReader()?.use { it.readText() }.orEmpty()
                    org.json.JSONObject(body).optString("reason")
                }.getOrDefault("")
                return@withContext DownloadResult(
                    error = if (reason.isNotEmpty()) reason else "服务器错误: HTTP $responseCode"
                )
            }

            val total = conn.contentLength.toLong()
            val dir = File(context.cacheDir, APK_DIR)
            dir.mkdirs()
            dir.listFiles()?.forEach { it.delete() }
            val file = File(dir, asset.name)
            outFile = file

            // 边收边算：15MB 的包不整个读进内存，也不必下完再重读一遍算摘要
            val digest = MessageDigest.getInstance(algo.jcaName)
            conn.inputStream.use { input ->
                FileOutputStream(file).use { output ->
                    val buffer = ByteArray(BUFFER_BYTES)
                    var downloaded = 0L
                    while (true) {
                        val n = input.read(buffer)
                        if (n <= 0) break
                        output.write(buffer, 0, n)
                        digest.update(buffer, 0, n)
                        downloaded += n
                        if (total > 0) onProgress(((downloaded * 100) / total).toInt().coerceIn(0, 100))
                    }
                }
            }

            val actual = HashCheck.toHex(digest.digest())
            if (!actual.equals(expected.trim(), ignoreCase = true)) {
                // 校验不过：删文件 —— 留一个"看起来能装"的坏包比没有更危险
                file.delete()
                Log.w(TAG, "摘要不符：期望 ${expected.take(16)}… 实际 ${actual.take(16)}…")
                return@withContext DownloadResult(hashMismatch = true)
            }
            onProgress(100)
            DownloadResult(file = file)
        } catch (e: java.net.UnknownHostException) {
            outFile?.delete()
            DownloadResult(error = "网络不可用")
        } catch (e: java.net.SocketTimeoutException) {
            outFile?.delete()
            DownloadResult(error = "网络超时")
        } catch (e: Exception) {
            outFile?.delete()
            Log.e(TAG, "downloadAsset error", e)
            DownloadResult(error = "下载失败: ${e.message}")
        } finally {
            conn?.disconnect()
        }
    }

    /** 拉起系统安装器安装已下载的 APK */
    fun installApk(context: Context, file: File) {
        val uri = androidx.core.content.FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            file
        )
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(intent)
    }

    /**
     * 逐段数值比较版本号（段数不同时缺位按 0；段内只保留数字，`V4`/`4`/`v4` 都算 4）。
     *
     * 口径与服务器 `Release::isNewer()`（PHP `version_compare`）一致：**只比较版本号**，
     * 不看发布时间 —— 所以服务器回滚时（把新版 `active=0`）APP 会照常提示"可更新"到旧版。
     *
     * @return true 表示 [latest] 比 [current] 新
     */
    internal fun isNewer(latest: String, current: String): Boolean {
        val latestParts = versionParts(latest)
        val currentParts = versionParts(current)
        for (i in 0 until maxOf(latestParts.size, currentParts.size)) {
            val l = latestParts.getOrElse(i) { 0 }
            val c = currentParts.getOrElse(i) { 0 }
            if (l > c) return true
            if (l < c) return false
        }
        return false
    }

    /** 版本串 → 逐段整数（段内只保留数字；完全无数字的段按 0） */
    private fun versionParts(version: String): List<Int> =
        version.trim().split(".").map { it.replace(Regex("[^0-9]"), "").toIntOrNull() ?: 0 }
}
