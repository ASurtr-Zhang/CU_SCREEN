package com.asurtr.cuso4__v1.util

import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile

/**
 * **带自适应预读窗口的随机读文件**（V4.9.20）—— `.cu` 解析/校验的唯一文件读取实现。
 *
 * ## 为什么需要它
 * `.cu` 的解析是"**逐条读 10B 记录头**"的访问模式：`kind=4` 压缩文件上一条记录几百字节到几 KB，
 * 1129 条记录就是上千次 `seek + readFully`（每次一次系统调用 + 一次分配），
 * `Info.maxRowOps` 的扫描与发送前校验又是两趟同样的模式。
 *
 * ## ⚠ 为什么窗口必须**自适应**（第一版固定 64KB 是错的）
 * 实测两种文件的访问模式完全相反（合成文件, 本机 JVM, 取 5 次最小值）：
 * ```
 * 1200 条小记录（≈4.2KB/条, 5.0MB, 压缩档的形态 —— 用户那个 1129 帧文件就是这形态）:
 *     直接 seek+read 7.25ms → 固定 64KB 窗口 3.82ms → **自适应 2.84ms（2.55×）**
 *   80 条大记录（≈86KB/条, 6.9MB, 原样 4:2:0 的形态）:
 *     直接 seek+read 0.94ms → 固定 64KB 窗口 0.68~2.1ms（抖动）→ 自适应 0.84ms
 * ```
 * 大记录文件里"记录之间的跨度 > 窗口" ⇒ 固定窗口每读一个 10B 记录头都要白读 64KB
 * （第一版实测反而比不缓冲慢一倍）。所以窗口按**上一窗的利用率**自适应：
 *  · 上一窗被用掉一半以上（顺序访问）⇒ 下一窗 ×4（上限 [maxWindowBytes]）;
 *  · 上一窗几乎没被用上（大跨度跳读）⇒ 下一窗 ÷4（下限 [MIN_WINDOW_BYTES]）。
 * 两种形态都落在"几乎不浪费"的一侧，而**语义完全一样**（见下）。
 *
 * ## 适用范围（别夸大）
 * `.cu` **不超过** [CuDecoder.IN_MEMORY_MAX_BYTES]（**1MB**，V4.9.21 从 8MB 降下来）时解码器走
 * **内存源**（整份读进堆），这条路不经过本类；本类服务的是**更大的文件**（>1MB 起，包含全部
 * 8M 档产物与 32M 档大文件）以及**发送前校验**（它一直走文件）。
 *
 * ## 语义（与"每次直接 seek+read"逐字节一致）
 *  · **命中窗口** ⇒ 直接 `arraycopy`，零分配；
 *  · **跨出窗口末端** ⇒ 从新偏移 refill 后继续拷（一次调用可跨多个窗口）；
 *  · **请求长度 > 窗口容量上限**（整帧 payload 那种大块）⇒ **绕开窗口**直接读，不污染窗口；
 *  · **反向跳读 / 远距离跳读** ⇒ refill（并据此缩小窗口）；
 *  · **越界** ⇒ 抛 `IllegalStateException`（与 `CuDecoder` 的内存源同款，判据只有一处）。
 *
 * ## 并发
 * **非线程安全**（一个实例一个读取者）。解码器与校验器各自持有自己的实例。
 *
 * @param file 只读打开的文件
 * @param windowBytes 预读窗口的**上限**（默认 [DEFAULT_WINDOW_BYTES]；
 *   单测会传很小的值来逼出跨界路径。窗口从该值起步, 之后按利用率自适应缩放）
 */
internal class BufferedFileReader(
    file: File,
    private val windowBytes: Int = DEFAULT_WINDOW_BYTES
) : Closeable {

    private val raf = RandomAccessFile(file, "r")

    /** 文件字节数（打开时取一次） */
    val size: Long = raf.length()

    /** 预读窗口 `[winOff, winOff + winLen)`；`winLen = 0` ⇒ 窗口里没有有效数据 */
    private val win = ByteArray(windowBytes)
    private var winOff = 0L
    private var winLen = 0

    /** 本窗已被拷出去的字节数（判断"这一窗值不值"的唯一依据） */
    private var winUsed = 0

    /** 下一次 refill 读多少（自适应: 用满则涨, 用不上则缩） */
    private var nextRead = windowBytes

    /**
     * 从 [off] 读 [len] 字节（新数组）。
     *
     * @throws IllegalStateException 越界（`off < 0` / `len < 0` / `off + len > size`）
     */
    fun readAt(off: Long, len: Int): ByteArray {
        val out = ByteArray(len)
        copyTo(off, len, out, 0)
        return out
    }

    /**
     * 从 [off] 读 [len] 字节到 [dst] 的 [dstOff] 处（**零分配**路径，帧缓冲直接落位）。
     *
     * @throws IllegalStateException 越界（同上）
     */
    fun copyTo(off: Long, len: Int, dst: ByteArray, dstOff: Int) {
        check(off >= 0 && len >= 0 && off + len <= size) {
            "越界读取 off=$off len=$len size=$size"
        }
        if (len == 0) return
        // 大块（整帧 payload / 整个掩码）: 直读更划算 —— 走窗口只会把窗口冲掉
        if (len > windowBytes) {
            raf.seek(off)
            raf.readFully(dst, dstOff, len)
            return
        }
        var pos = off
        var done = 0
        while (done < len) {
            fillIfNeeded(pos)
            val inWin = (winOff + winLen - pos).toInt()      // 窗口内从 pos 起还有多少
            // fillIfNeeded 之后窗口一定非空且覆盖 pos（范围已 check, 窗口不会读空）
            check(inWin > 0) { "预读窗口异常: off=$pos winOff=$winOff winLen=$winLen size=$size" }
            val n = minOf(inWin, len - done)
            System.arraycopy(win, (pos - winOff).toInt(), dst, dstOff + done, n)
            winUsed += n
            done += n
            pos += n
        }
    }

    /**
     * 保证窗口覆盖 [off]：不在窗口内就按 [nextRead] 重新读一窗，并根据**上一窗的利用率**
     * 调整下一窗的大小（见类文档的实测数据）。
     *
     * ⚠ 只向前 refill：解析与校验都是前向访问，反向跳读（几乎不发生）也只是多读一窗。
     */
    private fun fillIfNeeded(off: Long) {
        if (winLen > 0 && off >= winOff && off < winOff + winLen) return
        if (winLen > 0) {
            // 上一窗用到一半以上 ⇒ 顺序访问, 涨; 否则 ⇒ 大跨度跳读, 缩。
            // ⚠ 下限要**让位于** windowBytes: 单测会传 16~128B 的小窗口,
            //   这时 nextRead 绝不能超过数组长度（否则 RandomAccessFile.read 直接越界抛异常）
            val floor = minOf(MIN_WINDOW_BYTES, windowBytes)
            nextRead = if (winUsed * 2 >= winLen) {
                minOf(windowBytes, nextRead * 4)
            } else {
                maxOf(floor, nextRead / 4)
            }
        }
        raf.seek(off)
        val n = raf.read(win, 0, minOf(nextRead, win.size))   // 允许短读: winLen 记实际字节数
        winOff = off
        winLen = if (n <= 0) 0 else n
        winUsed = 0
    }

    override fun close() {
        raf.close()
    }

    companion object {
        /**
         * 预读窗口**上限** 64KB。
         *
         * 取值权衡：一条 `kind=4` 记录的"头 + 掩码 + 若干块记录"通常几百字节到几 KB，
         * 64KB 一窗能覆盖几十条记录 ⇒ 顺序扫描的系统调用数降到 1/15 左右；
         * 再大只是多吃内存（解码器 + 校验器各一份），收益递减。
         */
        const val DEFAULT_WINDOW_BYTES = 64 * 1024

        /**
         * 自适应下限 256B。
         *
         * 大记录文件（原样 565/4:2:0，一条 86~115KB）里窗口只会被浪费 ⇒ 缩到 256B 时
         * "白读"的量可以忽略（几十条记录合计几十 KB），同时仍能覆盖"头 + 掩码"的小读。
         */
        const val MIN_WINDOW_BYTES = 256
    }
}
