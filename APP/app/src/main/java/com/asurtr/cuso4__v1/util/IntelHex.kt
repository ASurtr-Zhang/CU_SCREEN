package com.asurtr.cuso4__v1.util

import java.io.File

/**
 * Intel HEX → 二进制镜像。**纯 Kotlin, 无 Android 依赖**, 可 JVM 单测。
 *
 * 为什么需要它: OTA 下载到的是 `.hex` 文本（约 2.8× 二进制），而固件
 * `OTA_InstallStaged()` 是把收到的字节**原样**写进内部 CodeFlash —— 直接传 `.hex`
 * 等于把 ASCII 文本写进代码区, 装完无法启动。这里先解析成镜像再传:
 *   · 装进去的是可启动的镜像;
 *   · 传输量降到约 1/2.8（523KB → 182KB), BLE OTA 快得多;
 *   · 固件侧 `fw_size > MCU_APP_FLASH_SIZE` 的判据这才真正成立（拿镜像字节数比,
 *     而不是拿 HEX 文本字节数比）。
 *
 * 解析规则: 每条记录 `:LLAAAATT[DD..]CC`, 全部是十六进制 ASCII;
 * 校验和 = 除自身外所有字节之和的低 8 位取补（即全字节相加 & 0xFF == 0)。
 * 支持记录类型 00 数据 / 01 结束 / 02 扩展段 / 04 扩展线性地址 / 03/05 起始地址(忽略)。
 *
 * **OTA 镜像契约（固件 B8 起，解析时必须校验）**：
 *   · 应用链接基址 = **0x4000**（`0x0000~0x3FFF` 是常驻 bootloader，永不擦）；
 *   · 镜像 ≤ **256KB**（外部 Flash OTA 暂存区 `FLASH_OTA_STAGE_MAX`，真正的上限）；
 *   · 应用区本身 432KB（`0x4000~0x6FFFF`），256KB 暂存区从它里面划出。
 * 不是 `mk_image.py` 产出的 app 镜像（例如 merged hex 基址 0、原始 MRS hex）一律在
 * **发送前**拒收 —— 传过去固件也会以 descriptor/CRC/尺寸拒掉，但用户会白等一整轮传输。
 */
object IntelHex {

    /**
     * 应用区链接基址：`0x4000`（B8 起；`0x0000~0x3FFF` 是常驻 bootloader）。
     * 判据见固件 `User/config.h` 的 `APP_FLASH_BASE`。
     */
    const val OTA_IMAGE_BASE = 0x4000

    /**
     * 应用区上限 = **432KB**（`0x4000~0x6FFFF`）。
     *
     * ⚠ 旧值 448KB 是 **B8 之前**"整片 CodeFlash（0x00000~0x6FFFF）"的口径，已作废：
     *   B8 把低 16KB 划给 bootloader 后应用区只剩 432KB。
     * 注意 OTA 的实际闸门比它更小（暂存区 256KB，见 [OTA_STAGING_LIMIT_BYTES]）。
     */
    const val APP_LIMIT_BYTES = 432 * 1024

    /**
     * 外部 Flash OTA 暂存区上限 = **256KB**（固件 `FLASH_OTA_STAGE_MAX`）。
     *
     * 这是 APP 发 OTA 前**真正**要过的尺寸闸门：镜像先落到暂存区，超了固件在
     * `0x10` 头阶段就回 `NACK 0x03`，整轮传输白费。
     */
    const val OTA_STAGING_LIMIT_BYTES = 256 * 1024

    /** 解析出的镜像: [bytes] 从 [baseAddress] 起连续, 中途的地址空洞补 0 */
    class Image(val bytes: ByteArray, val baseAddress: Int) {
        val size: Int get() = bytes.size
    }

    /** 解析结果: 失败必须带可读原因, 不静默返回 null */
    sealed class Result {
        class Ok(val image: Image, val recordCount: Int, val dataBytes: Int) : Result()
        class Fail(val reason: String) : Result()
    }

    fun parseFile(file: File): Result {
        if (!file.exists()) return Result.Fail("文件不存在: ${file.name}")
        return try {
            parse(file.readText())
        } catch (e: Exception) {
            Result.Fail("读取失败: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    fun parse(text: String): Result {
        val chunks = ArrayList<Pair<Int, ByteArray>>()   // 地址 → 数据
        var extBase = 0                                   // 04/02 记录给出的高地址
        var sawEof = false
        var recordCount = 0
        var dataBytes = 0
        var lineNo = 0

        for (raw in text.lineSequence()) {
            lineNo++
            val line = raw.trim()
            if (line.isEmpty()) continue
            if (sawEof) break                             // 结束记录之后的内容一律忽略
            if (!line.startsWith(":")) return Result.Fail("第 $lineNo 行不是以 ':' 开头")

            val hex = line.substring(1)
            if (hex.length % 2 != 0) return Result.Fail("第 $lineNo 行十六进制串长度为奇数")
            val b = ByteArray(hex.length / 2)
            for (i in b.indices) {
                val hi = hexDigit(hex[i * 2])
                val lo = hexDigit(hex[i * 2 + 1])
                if (hi < 0 || lo < 0) return Result.Fail("第 $lineNo 行含非十六进制字符")
                b[i] = ((hi shl 4) or lo).toByte()
            }
            if (b.size < 5) return Result.Fail("第 $lineNo 行过短 (少于 5 字节)")

            val len = b[0].toInt() and 0xFF
            if (b.size != len + 5) {
                return Result.Fail("第 $lineNo 行长度不符: 声明 $len 字节, 实际 ${b.size - 5} 字节")
            }
            var sum = 0
            for (x in b) sum = (sum + (x.toInt() and 0xFF)) and 0xFF
            if (sum != 0) {
                return Result.Fail("第 $lineNo 行校验和不符 (全字节相加应为 0x00, 实际 0x%02X)".format(sum))
            }

            val addr = ((b[1].toInt() and 0xFF) shl 8) or (b[2].toInt() and 0xFF)
            val type = b[3].toInt() and 0xFF
            val data = b.copyOfRange(4, 4 + len)

            when (type) {
                0x00 -> {
                    chunks.add((extBase + addr) to data)
                    recordCount++
                    dataBytes += len
                }

                0x01 -> sawEof = true

                0x04 -> {
                    if (len != 2) return Result.Fail("第 $lineNo 行 04 记录长度必须为 2, 实际 $len")
                    extBase = (((data[0].toInt() and 0xFF) shl 8) or (data[1].toInt() and 0xFF)) shl 16
                }

                0x02 -> {
                    if (len != 2) return Result.Fail("第 $lineNo 行 02 记录长度必须为 2, 实际 $len")
                    extBase = ((((data[0].toInt() and 0xFF) shl 8) or (data[1].toInt() and 0xFF)) shl 4)
                }

                0x03, 0x05 -> Unit      // 起始地址: 本场景（镜像从应用区起点写入）忽略即可

                else -> return Result.Fail("第 $lineNo 行记录类型 0x%02X 不支持".format(type))
            }
        }

        if (!sawEof) return Result.Fail("缺少文件结束记录 (:00000001FF)")
        if (chunks.isEmpty()) return Result.Fail("没有任何数据记录")

        val min = chunks.minOf { it.first }
        val max = chunks.maxOf { it.first + it.second.size }
        val size = max - min

        // ① 基址必须是 0x4000：merged hex 从 0x0000 起（含 bootloader），原始 MRS hex 的
        //    起始地址也不对；两者发过去都会被固件拒收，必须在这里就拒绝发送。
        if (min != OTA_IMAGE_BASE) {
            return Result.Fail(
                "镜像基址 0x%08X 不是 0x4000（这是 merged/原始 MRS hex 的特征；OTA 只能发 app 镜像）"
                    .format(min)
            )
        }
        // ② OTA 暂存区 256KB —— 真正决定能否升级的上限
        if (size > OTA_STAGING_LIMIT_BYTES) {
            return Result.Fail(
                "镜像 ${size / 1024}KB 超过 OTA 暂存区上限 ${OTA_STAGING_LIMIT_BYTES / 1024}KB" +
                    "（应用区虽为 ${APP_LIMIT_BYTES / 1024}KB，但暂存区只有 256KB）"
            )
        }
        // ③ 应用区 432KB 的硬契约（256KB 闸门在前，正常不可达；保留以防暂存区将来扩容）
        if (size > APP_LIMIT_BYTES) {
            return Result.Fail(
                "镜像 ${size / 1024}KB 超过 CH586M 应用区上限 ${APP_LIMIT_BYTES / 1024}KB"
            )
        }

        val image = ByteArray(size)
        for ((a, d) in chunks) System.arraycopy(d, 0, image, a - min, d.size)
        return Result.Ok(Image(image, min), recordCount, dataBytes)
    }

    private fun hexDigit(c: Char): Int = when (c) {
        in '0'..'9' -> c - '0'
        in 'a'..'f' -> c - 'a' + 10
        in 'A'..'F' -> c - 'A' + 10
        else -> -1
    }
}
