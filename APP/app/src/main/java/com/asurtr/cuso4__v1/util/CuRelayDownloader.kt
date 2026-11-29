package com.asurtr.cuso4__v1.util

import com.asurtr.cuso4__v1.net.ServerClient
import java.io.File

/**
 * [CuDownloader] 的真机实现：把"云存档 → 本地文件"这段接到 P4 的 [CuRelay] 上。
 *
 * 三个刻意的决定：
 *  1. **落盘文件名带 `relay_` 前缀**：既有的缓存清理认 `cuso4_*` / `crop_*` / `*.cu`，
 *     这里再给一个明确前缀，避免和中转文件与用户导出的文件混在一起；
 *  2. **不传 `expectedSha256`**：服务器在 `/cmd` 的 `params` 里只给 `blob_id`，不下发摘要，
 *     所以我们只能做"传输完整性"（TCP + 服务器端存储校验），
 *     **端到端的第二层是 `.cu` 文件头里的 MD5**（固件会校验）——
 *     这一条必须如实写在文档与告警文案里，不能声称"全程 SHA-256 校验"；
 *  3. 覆盖同名旧文件（同名 blob 内容相同，服务器按 SHA-256 去重）。
 */
class CuRelayDownloader(
    private val client: ServerClient,
    private val onProgress: (got: Long, total: Long) -> Unit = { _, _ -> }
) : CuDownloader {

    override suspend fun download(blobId: String, destDir: String): String {
        val dir = File(destDir)
        if (!dir.exists()) dir.mkdirs()
        val dest = File(dir, "relay_${blobId.take(32)}.cu")
        CuRelay.download(
            client = client,
            blobId = blobId,
            expectedSha256 = null,
            dest = dest,
            onProgress = onProgress
        )
        return dest.absolutePath
    }

    companion object {
        /** 中转文件的命名前缀（缓存清理与排查都认它） */
        const val PREFIX = "relay_"
    }
}
