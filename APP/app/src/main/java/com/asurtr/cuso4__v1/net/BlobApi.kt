package com.asurtr.cuso4__v1.net

import org.json.JSONArray
import org.json.JSONObject

/**
 * `part_size` 的合理区间（文件级私有：嵌套类里也能直接用，不必绕外层 object 的可见性）：
 * 太小 ⇒ 块数爆炸（每块一次往返），太大 ⇒ 单块内存飙升。
 */
private const val PART_SIZE_MIN = 1024
private const val PART_SIZE_MAX = 4 * 1024 * 1024

/**
 * `.cu` 云存档中转的**接口薄壳**（`DESIGN_账号与组管理_V1.md` §9.7，接口见 §11 表 25~28）。
 *
 * 这一层只做三件事：拼路径与查询串、把 JSON 回包变成数据类、把二进制原样递给 [ServerClient]。
 * 真正的编排（算哈希、切块、跳过已传块、边下边校验）全在 [com.asurtr.cuso4__v1.util.CuRelay]。
 * 分开的理由：薄壳可以对着服务器实现逐条核对字段名，编排可以脱离网络在 JVM 单测里跑。
 *
 * 三条口径（服务器实现即真相，别自己加戏）：
 *  1. `part_size` **由服务器在 `init` 里给**（当前 `262144` = 256KB）。切小永远安全
 *     （服务器按 `index` 拼装），切太大反而会撞它自己的单块上限，所以离谱值退回默认；
 *  2. `uploaded_parts` 是**唯一真相**：APP 不留本地块账本，断线重连后再 `init` 一次即可续传；
 *  3. `code != 0` 一律由 [ServerClient] 抛 [ApiException]，这里**不吞不翻译** ——
 *     `4010`（大于目标设备用户区）/ `1004`（超 32MB）/ `3002`（无权下载）的语义
 *     只有调用方按 [ApiCode] 分派才不会丢信息。
 */
object BlobApi {

    /** 服务器 `init` 没给 `part_size`（或给了离谱值）时的默认分块：256KB（服务器 `PART_SIZE`） */
    const val DEFAULT_PART_SIZE = 262_144

    /**
     * 单文件上限 32MB（§9.1）。服务器同样校验，超了它会回 `1004`。
     *
     * 这里只是给 UI 做"选文件时先拦一道"的预检依据，**不作为发送前的判定**：
     * 容量与上限的唯一真相在服务器（`1004` / `4010`），本地再拦一次只会让两边口径分叉。
     */
    const val MAX_BLOB_BYTES = 32L * 1024 * 1024

    /** §11 表 25：`{sha256, size}` ⇒ `{blob_id, part_size, uploaded_parts}` */
    const val PATH_INIT = "blob/init"

    /** §11 表 26：`?blob_id=&index=`，**二进制体** */
    const val PATH_PART = "blob/part"

    /** §11 表 27：`{blob_id}`（commit 之后才允许被 `/cmd` 引用） */
    const val PATH_COMMIT = "blob/commit"

    /** §11 表 28：`blob/{id}` 二进制流，支持 `Range`，已销毁 ⇒ 404 */
    fun pathOf(blobId: String): String = "blob/${blobId.trim()}"

    /** `init` 回包的**原样形状**（字段名即协议：服务器回什么就是什么，不在这里改口径） */
    data class InitResult(
        val blobId: String,
        val partSize: Int,
        val uploadedParts: List<Int>
    ) {
        companion object {

            /**
             * 解析 `init` 回包。
             *
             * `blob_id` 为空按**协议违例**处理：与其让后面 128 次分块上传各撞一次 404，
             * 不如在这里立刻以 [ApiFailure.Malformed] 停住 —— 服务器换了字段名时一眼能看出来。
             */
            fun parse(json: JSONObject): InitResult {
                val blobId = json.optString("blob_id").trim()
                if (blobId.isEmpty()) {
                    throw ApiException(ApiFailure.Malformed("blob init without blob_id"))
                }
                val raw = json.optInt("part_size", BlobApi.DEFAULT_PART_SIZE)
                val partSize = if (raw in PART_SIZE_MIN..PART_SIZE_MAX) raw else BlobApi.DEFAULT_PART_SIZE
                return InitResult(blobId, partSize, parseParts(json.optJSONArray("uploaded_parts")))
            }

            /** `uploaded_parts` 可能是 null、空数组、含重复项；只收非负整数，顺序照服务器给的 */
            private fun parseParts(array: JSONArray?): List<Int> {
                if (array == null || array.length() == 0) return emptyList()
                val out = ArrayList<Int>(array.length())
                for (i in 0 until array.length()) {
                    val index = array.optInt(i, -1)
                    if (index >= 0) out.add(index)
                }
                return out
            }
        }
    }

    /**
     * **上传会话视图**：编排层需要知道的全部（服务器给的 id、块长、已传块）。
     *
     * 与 [InitResult] 分开的理由：回包形状是"协议"，会话视图是"切块算法"。
     * 后者要能在不碰 `org.json` 的地方算（单测里直接构造），也避免 CuRelay 依赖网络类型。
     */
    data class BlobSession(
        val blobId: String,
        val partSize: Int = BlobApi.DEFAULT_PART_SIZE,
        val uploadedParts: List<Int> = emptyList()
    ) {
        /** 查表用集合（`uploaded_parts` 可能重复）；它是派生值，不参与 equals/hashCode */
        private val uploadedSet: Set<Int> = uploadedParts.toSet()

        fun isUploaded(index: Int): Boolean = index in uploadedSet

        /** 总块数（0 字节文件 = 0 块；服务器对 `size=0` 会回 `1004`，这里不做特判） */
        fun partCount(size: Long): Int {
            if (size <= 0L || partSize <= 0) return 0
            return (((size - 1L) / partSize) + 1L).toInt()
        }

        /** 第 [index] 块的**实际**长度（末块通常不足一块；越界 ⇒ 0） */
        fun partLength(size: Long, index: Int): Long {
            if (index < 0 || partSize <= 0) return 0L
            val start = index.toLong() * partSize
            if (start >= size) return 0L
            return minOf(partSize.toLong(), size - start)
        }

        /** 服务器已持有的字节数：续传时用它把进度条直接摆到正确位置 */
        fun uploadedBytes(size: Long): Long {
            val count = partCount(size)
            return uploadedParts.distinct()
                .filter { it in 0 until count }
                .sumOf { partLength(size, it) }
        }

        /** 还缺哪些块（升序发：简单、好排查，服务器本来就允许乱序） */
        fun missingParts(size: Long): List<Int> = (0 until partCount(size)).filterNot { isUploaded(it) }

        companion object {
            fun of(result: InitResult): BlobSession =
                BlobSession(result.blobId, result.partSize, result.uploadedParts)
        }
    }

    /**
     * `POST blob/init {sha256, size}` ⇒ 上传会话（含服务器已持有的块）。
     *
     * `sha256` 由调用方**如实上报**：服务器拿它做去重与 `blob_id`（= sha256 前 32 位），
     * 同内容的 `.cu` 只存一份、多台设备共用一个 blob —— 所以别在这里加盐/改名，那会让去重失效。
     */
    suspend fun init(client: ServerClient, sha256: String, size: Long): BlobSession {
        val json = client.postJson(
            path = PATH_INIT,
            body = JSONObject()
                .put("sha256", sha256.trim())
                .put("size", size)
        )
        return BlobSession.of(InitResult.parse(json))
    }

    /**
     * `POST blob/part?blob_id=&index=`，**二进制体**（不是 base64，也不是 JSON 包装）。
     *
     * 服务器允许乱序与重传：同一个 `index` 传两遍只是覆盖，不会拼错。
     * 请求体大小必须 ≤ 服务器单块上限（256KB + 64B 头），所以调用方**必须**按
     * [BlobSession.partSize] 切，别自己定块长。
     */
    suspend fun putPart(client: ServerClient, blobId: String, index: Int, bytes: ByteArray) {
        client.postBytes(
            path = PATH_PART,
            body = bytes,
            query = linkedMapOf("blob_id" to blobId, "index" to index.toString())
        )
    }

    /** `POST blob/commit {blob_id}`：commit 之后这个 blob 才 `state=ready`，才允许被 `/cmd` 引用 */
    suspend fun commit(client: ServerClient, blobId: String) {
        client.postJson(path = PATH_COMMIT, body = JSONObject().put("blob_id", blobId))
    }

    /**
     * `GET blob/{id}`，**二进制流**。[rangeFrom] 非空且为正数时带 `Range: bytes=N-` 续传。
     *
     * 三种结局都交给调用方翻译（这里不猜）：
     *  · 2xx ⇒ 从 [rangeFrom] 起的那一段原始字节；
     *  · **404 ⇒ blob 已销毁**（"文件已过期，请重新发送"，§9.5）；
     *  · 其余 ⇒ [ApiException]，包括 `3002`（不是该 blob 的目标设备归属账号）。
     */
    suspend fun download(client: ServerClient, blobId: String, rangeFrom: Long? = null): ByteArray =
        client.getBytes(
            path = pathOf(blobId),
            // 0 或负数会拼出 `bytes=0-` / `bytes=-5-` 这种没意义的头，直接当成"从头下"
            rangeFrom = rangeFrom?.takeIf { it > 0L }
        )
}
