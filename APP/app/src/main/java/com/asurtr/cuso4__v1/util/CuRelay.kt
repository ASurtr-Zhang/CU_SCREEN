package com.asurtr.cuso4__v1.util

import com.asurtr.cuso4__v1.net.ApiCode
import com.asurtr.cuso4__v1.net.ApiException
import com.asurtr.cuso4__v1.net.ApiFailure
import com.asurtr.cuso4__v1.net.BlobApi
import com.asurtr.cuso4__v1.net.BlobApi.BlobSession
import com.asurtr.cuso4__v1.net.ServerClient
import java.io.File
import java.io.FileInputStream
import java.io.RandomAccessFile
import java.security.MessageDigest

/**
 * `.cu` 经服务器中转的**上传/下载编排**（`DESIGN_账号与组管理_V1.md` §9.7）。
 *
 * 纯 Kotlin（`java.io` / `java.security`），**不碰任何 Android API**：
 * 于是全部编排都能在 JVM 单测里跑 —— 真机上验一次 32MB 上传是分钟级成本，这里是毫秒级。
 *
 * 三件必须做对的事：
 *  1. **可续传**：`init` 回的 `uploaded_parts` 就是唯一真相，已传块直接跳过；
 *  2. **可取消**：`isCancelled()` 一旦为真立刻停手，**绝不 commit** ——
 *     没 commit 的 blob 不会被 `/cmd` 引用，而服务器保留已收下的块 ⇒ 下次还能续；
 *  3. **如实报错**：取消/校验失败/已过期各成一档（[RelayError]），文案由 UI 决定；
 *     网络与业务码失败**原样透传** [ApiException]（`4010` 要点名哪台设备装不下，压成一句话就丢了）。
 *
 * 有意**不做**的两件事（都是"看着聪明、实际必咬人"的）：
 *  · 不在本地记"哪些块传过"：换进程/换手机后这份账本必然与服务器不一致；
 *  · 不在本地预判 32MB 与设备用户区：容量的唯一真相在服务器（`1004` / `4010`），
 *    本地再拦一道只会让两边口径分叉。
 */
object CuRelay {

    /** 上传算哈希的缓冲区（256KB = 服务器 `part_size`）：峰值内存与文件大小无关 */
    const val IO_BUFFER_BYTES = 262_144

    // ⚠ 这里曾经有一个 `DOWNLOAD_CHUNK_BYTES = 1MB`（"下载时**期望**的块长"）。
    //   全仓零生产读取：本层的 Range 请求是**开区间** `bytes=N-`，块长完全由服务器决定
    //   （见下面 [download] 的结束条件那三条），APP 侧根本没有"按块长切"这条路径。
    //   唯一的引用是 `CuRelayTest` 拿它当"分片服务器的小片长"用的（`/ 16`）⇒ 一并删除，
    //   用例改用显式的字面量片长（更直白：它本来就是"测试自己的假服务器怎么分片"）。

    /** 下载中途 `total` 未知时的取值：二进制回包不给调用侧 `Content-Length`（见 [download]） */
    const val UNKNOWN_TOTAL = -1L

    private const val HTTP_NOT_FOUND = 404
    private const val HTTP_RANGE_NOT_SATISFIABLE = 416

    private const val HEX_DIGITS = "0123456789abcdef"

    /**
     * 中转失败的**本层**分档（网络/业务码失败不在这里，用 [ApiException] 原样穿透）。
     *
     * 为什么自建一套而不复用 [ApiFailure]：这三档不是"服务器说了什么"，而是"这次搬运怎么结束的"，
     * UI 的处理也完全不同（取消 ⇒ 可再点一次续传；校验失败 ⇒ 必须重发；过期 ⇒ 让发起方重新发送）。
     */
    sealed class RelayError(message: String) : Exception(message)

    /**
     * 用户/上层要求取消（[upload] 的 `isCancelled` 为真）。
     *
     * @param sentBytes 已经落在服务器上的字节数（含续传跳过的部分）—— 下次 `init` 会从这里接着来
     * @param totalBytes 文件总长
     */
    class Cancelled(val sentBytes: Long, val totalBytes: Long) : RelayError("relay cancelled")

    /**
     * 下载完成后 SHA-256 与预期不一致（网络层完整性失败）。
     *
     * @param expected 上层给的 sha256（来自发指令方，§9.5）
     * @param actual 实际算出来的 sha256
     */
    class ChecksumMismatch(val expected: String, val actual: String) :
        RelayError("sha256 mismatch")

    /** blob 已被服务器销毁（`GET blob/{id}` ⇒ 404，§9.5 的四个触发点）⇒ UI 显示"文件已过期，请重新发送" */
    class Expired(val blobId: String) : RelayError("blob expired or destroyed")

    // ══════════════════════════════════════════════════════════════════
    // 哈希
    // ══════════════════════════════════════════════════════════════════

    /**
     * 流式算 SHA-256 的小写十六进制（与服务器 `blob_id` = 前 32 位同一口径）。
     *
     * 为什么必须流式：32MB 的 `.cu` 全读进 `ByteArray` 再 `digest()` 会在低端机上直接 OOM，
     * 而这段代码还要跑在后台服务里（P3 的被控端）。这里峰值内存 = 一个 [IO_BUFFER_BYTES]。
     */
    fun sha256Hex(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(IO_BUFFER_BYTES)
        FileInputStream(file).use { input ->
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                if (n > 0) digest.update(buffer, 0, n)
            }
        }
        return hex(digest.digest())
    }

    // ══════════════════════════════════════════════════════════════════
    // 上传（控制者）
    // ══════════════════════════════════════════════════════════════════

    /**
     * 分块上传一个 `.cu` 并 commit，返回服务器给的会话（含 `blob_id`）。
     *
     * 顺序（每一步都能被打断而不留下坏状态）：
     *  ① 本地流式算 SHA-256 → ② `init`（拿 `blob_id` + `uploaded_parts`）→
     *  ③ 按 `part_size` 逐块 `putPart`（跳过服务器已持有的块）→ ④ `commit`。
     *
     * 取消点只有三处（**有意**不在哈希循环里插检查点：32MB 的哈希是亚秒级本地活儿，
     * 插进去只会让"取消到底停在哪一步"变得难预测）：
     *  算完哈希之后、每一块之前、commit 之前。
     *
     * @param onProgress `(已传, 总长)`。**只在整块成功后回调**；另外续传时补报一次基线
     *   （服务器已持有 N 块 ⇒ 先报一次 `(N 块字节, 总长)`，UI 才能立刻摆到正确位置），
     *   之后每成功一块报一次，全部传完时最后一次的 `sent == total`。
     * @param isCancelled 反复调用必须便宜（就是个标志位）；为真时抛 [Cancelled] 且**不 commit**
     * @throws Cancelled 被取消；已传的块留在服务器，下次 `init` 会告诉我们要补哪些
     */
    suspend fun upload(
        client: ServerClient,
        file: File,
        onProgress: (sent: Long, total: Long) -> Unit = { _, _ -> },
        isCancelled: () -> Boolean = { false }
    ): BlobSession {
        require(file.isFile) { "relay source is not a file" }
        val total = file.length()

        // ① 先算哈希：服务器拿它做去重与 blob_id，必须与上传内容完全一致
        val sha256 = sha256Hex(file)

        // ② 取消点 1：还没发 init。此处取消等于一个请求都没发（最省的取消）
        if (isCancelled()) throw Cancelled(0L, total)

        // ③ init：blob_id + 服务器已持有的块（断点续传的全部依据，APP 不留本地账本）
        val session = BlobApi.init(client, sha256, total)
        val partSize = session.partSize
        val partCount = session.partCount(total)
        var sent = session.uploadedBytes(total)

        // 续传基线：只补一次，不逐块回放（否则进度条会莫名其妙地"重放"一遍历史）
        if (sent > 0L) onProgress(sent, total)

        // ④ 逐块上传：每块按偏移从磁盘读进**这一块自己的**数组，内存里最多两个 part_size
        RandomAccessFile(file, "r").use { raf ->
            for (index in 0 until partCount) {
                if (session.isUploaded(index)) continue            // 服务器已有 ⇒ 跳过（续传）
                if (isCancelled()) throw Cancelled(sent, total)    // 取消点 2：每块之前
                val offset = index.toLong() * partSize
                val length = session.partLength(total, index).toInt()
                // 为什么每块单独分配、绝不复用同一个 part_size 缓冲区：交给 [BlobApi.putPart]
                // 之后这块字节的所有权就不在本层了 —— 传输层完全可以把它缓存下来延后发/重试
                // （缓冲型或带重试的实现都会），复用缓冲区让下一块把上一块的内容改写掉，
                // 服务器收到的"第 0 块"就成了第 1 块的字节：**拼出来的 .cu 是坏的**，
                // 而且校验和还是我们按原文算的，谁都不会发现。峰值内存仍与文件大小无关。
                val part = ByteArray(length)
                raf.seek(offset)
                raf.readFully(part)
                BlobApi.putPart(client, session.blobId, index, part)
                sent += length
                onProgress(sent, total)                            // 进度只在整块成功后报
            }
        }

        // ⑤ 取消点 3：commit 之前。不 commit ⇒ blob 不被引用、已传的块留着续传，这是刻意的
        if (isCancelled()) throw Cancelled(sent, total)
        BlobApi.commit(client, session.blobId)
        return session
    }

    // ══════════════════════════════════════════════════════════════════
    // 下载（被控端）
    // ══════════════════════════════════════════════════════════════════

    /**
     * 下载一个 blob 到 [dest]，并边下边算 SHA-256。
     *
     * 请求形状：首条不带 `Range`（按契约那就是"整个二进制流"），之后每条带 `Range: bytes=已收-`。
     * 结束条件有三个（三种都能在真实实现里遇到，都要吃得下）：
     *  **回包为空** / 越过末尾时 **416** / 越过末尾时 **`200 + 业务码`**（见 [isEndOfStream]）。
     * 为什么不用"这一块比期望块长小"当结束条件：开区间 Range 下这根本推不出末尾 ——
     * 服务器一次回整份、或按 `part_size` 分片，都会出现"短块但没完"。
     *
     * 进度口径：中途 `total` 传 [UNKNOWN_TOTAL]（-1），因为二进制回包不给调用侧 `Content-Length`；
     * **校验通过后**再补报一次 `(size, size)`，UI 拿它收尾到 100%（校验没过就不会报"完成"）。
     *
     * 失败一律**删掉 [dest]**：半个 `.cu` 落在目标路径上比没有更危险（下游会当完整文件去用）。
     *
     * @param expectedSha256 上层给的 sha256（来自发指令方）；为空则**跳过校验**（只落盘，由调用方负责）
     * @return [dest]（已存在且内容 = 完整 blob）
     * @throws Expired `GET` 回 404（blob 已销毁）
     * @throws ChecksumMismatch 校验失败（[dest] 已被删除）
     */
    suspend fun download(
        client: ServerClient,
        blobId: String,
        expectedSha256: String?,
        dest: File,
        onProgress: (got: Long, total: Long) -> Unit = { _, _ -> }
    ): File {
        dest.parentFile?.mkdirs()
        // 先建/清空目标：绝不在旧内容后面追加 —— .cu 是"文件头 + 记录"结构，追加必然毁掉它
        RandomAccessFile(dest, "rw").use { it.setLength(0) }

        val digest = MessageDigest.getInstance("SHA-256")
        var got = 0L
        try {
            while (true) {
                val chunk = try {
                    BlobApi.download(client, blobId, rangeFrom = got.takeIf { it > 0L })
                } catch (e: ApiException) {
                    val status = (e.failure as? ApiFailure.Http)?.status
                    // 已销毁 ⇒ "文件已过期，请重新发送"（唯一必须原样上报的 4xx）
                    if (status == HTTP_NOT_FOUND) throw Expired(blobId)
                    // 已经拿到数据之后的"续取"被服务器拒了（416 / 4xx / 业务码）⇒ 它不会再给更多了，
                    // 当成"流结束"，完整性交给下面的 SHA-256 判定。
                    // 为什么不一味抛：真实实现对"起点越界的 Range"回 `200 + {code:1004}` 也是有的，
                    // 那会把一次本来成功的下载变成假失败，而少拿的那部分一定会被校验拦住。
                    if (got > 0L && isEndOfStream(e)) break
                    throw e
                }
                if (chunk.isEmpty()) break
                writeAt(dest, got, chunk)
                digest.update(chunk)
                got += chunk.size
                // 服务器万一忽略 Range 而反复回整份，这里会撞上限：宁可报协议错，也不无限写盘。
                // （校验失败那一档也会兜住：写坏了必然 SHA-256 对不上，不会静默留下坏文件。）
                if (got > BlobApi.MAX_BLOB_BYTES) {
                    throw ApiException(ApiFailure.Malformed("blob exceeds max size while downloading"))
                }
                onProgress(got, UNKNOWN_TOTAL)
            }

            if (!expectedSha256.isNullOrBlank()) {
                val expected = expectedSha256.trim()
                val actual = hex(digest.digest())
                if (!actual.equals(expected, ignoreCase = true)) {
                    throw ChecksumMismatch(expected, actual)        // catch 里会删掉目标文件
                }
            }
            onProgress(got, got)
            return dest
        } catch (e: Throwable) {
            dest.delete()
            throw e
        }
    }

    // ══════════════════════════════════════════════════════════════════
    // 内部
    // ══════════════════════════════════════════════════════════════════

    /** 从 [offset] 写入（分块拼接）：偏移显式给出，不依赖追加模式，重跑一次也不会错位 */
    private fun writeAt(file: File, offset: Long, bytes: ByteArray) {
        RandomAccessFile(file, "rw").use { raf ->
            raf.seek(offset)
            raf.write(bytes)
        }
    }

    /**
     * "续取"失败是否等于"没有更多了"（见 [download] 的结束条件）。
     *
     * 协议/客户端类错误算：服务器明确拒绝了这次请求 ⇒ 再问也没用。
     * 网络超时、连不上、5xx、限流**不算** —— 那些是可重试故障，必须原样抛给上层
     * （UI 要显示"网络不可用 / 稍后重试"，而不是把它伪装成"下完了"）。
     */
    private fun isEndOfStream(e: ApiException): Boolean = when (val failure = e.failure) {
        is ApiFailure.Http -> failure.status == HTTP_RANGE_NOT_SATISFIABLE || failure.status in 400..499
        is ApiFailure.Business -> !ApiCode.isRetryable(failure.code)
        is ApiFailure.Malformed -> true
        else -> false
    }

    /** 小写十六进制（手写循环：`"%02x".format` 每字节一次格式化，128 个块的文件里纯属浪费） */
    private fun hex(bytes: ByteArray): String {
        val out = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            out.append(HEX_DIGITS[v ushr 4]).append(HEX_DIGITS[v and 0x0F])
        }
        return out.toString()
    }
}
