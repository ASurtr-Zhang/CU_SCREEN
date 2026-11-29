package com.asurtr.cuso4__v1.util

import java.io.File
import java.security.MessageDigest

/**
 * 下载后的**摘要校验**（V4.11.2 新增）。
 *
 * 为什么必须有：旧通路（GitHub）从下载到安装**一步校验都没有** —— 网断了、被中间人换了包、
 * 服务器上文件被换掉，APP 都会照装不误。现在服务器在 manifest 里给了 `sha256`（APP）/`md5`（固件），
 * 下载完必须对一遍：**不符 ⇒ 删文件 + 如实报错**，绝不允许一个"没验过的包"走到安装/OTA。
 *
 * 纯 `java.security` + `java.io`（无 Android API）⇒ JVM 单测可跑，且按 **64KB 流式**读，
 * 不会把 15MB 的 APK 整个读进内存。
 */
object HashCheck {

    /** 摘要算法（与服务器 manifest 的字段一一对应） */
    enum class Algo(val jcaName: String) {
        SHA256("SHA-256"),
        MD5("MD5")
    }

    /**
     * 算文件摘要（小写十六进制）。
     *
     * @throws java.io.IOException 文件读不了
     */
    fun hex(file: File, algo: Algo): String {
        val digest = MessageDigest.getInstance(algo.jcaName)
        val buffer = ByteArray(BUFFER_BYTES)
        file.inputStream().use { input ->
            while (true) {
                val n = input.read(buffer)
                if (n <= 0) break
                digest.update(buffer, 0, n)
            }
        }
        return toHex(digest.digest())
    }

    /**
     * 校验文件摘要。
     *
     * @param expected 服务器给的摘要（大小写不敏感；**空白/null ⇒ 视为"服务器没给"**）
     * @return true = 校验通过；false = 不符
     * @throws IllegalStateException 服务器没给摘要时**不减配放行**（宁可报错也不装没验过的包）
     */
    fun verify(file: File, expected: String?, algo: Algo): Boolean {
        val want = expected?.trim()?.lowercase()
        require(!want.isNullOrEmpty()) { "服务器没有提供 ${algo.jcaName} 摘要，拒绝在未校验的情况下继续" }
        return hex(file, algo).equals(want, ignoreCase = true)
    }

    /** 字节 → 小写十六进制 */
    internal fun toHex(bytes: ByteArray): String {
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            sb.append(HEX[v ushr 4]).append(HEX[v and 0x0F])
        }
        return sb.toString()
    }

    private const val BUFFER_BYTES = 64 * 1024
    private val HEX = "0123456789abcdef".toCharArray()
}
