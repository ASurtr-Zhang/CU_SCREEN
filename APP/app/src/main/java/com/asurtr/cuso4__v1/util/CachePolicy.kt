package com.asurtr.cuso4__v1.util

/**
 * 缓存清理策略 —— **纯逻辑, 无 Android 依赖**, 因此可以在 JVM 单测里直接验证
 * "哪些文件该删、哪些必须留" (见 CachePolicyTest)。
 *
 * 为什么值得单独抽出来: 缓存目录里同时躺着几种"看起来一样"的东西 ——
 * 队列正在用的裁剪图、刚生成还没发的 .cu、已导出给用户的 .cu、上一次运行留下的残留。
 * 清早了队列缩略图全变占位图; 清晚了 32M 档一份 31MB 的生成文件会堆成空间黑洞。
 * 判定规则集中在这里, 删文件的代码只负责执行。
 */
object CachePolicy {

    /** 生成的动画文件: 前缀 + 后缀 (CuFileGenerator 写在 cacheDir 根下) */
    const val GENERATED_PREFIX = "animation_"
    const val CU_SUFFIX = ".cu"

    /** 裁剪缓存: 目录名 + 文件前缀 */
    const val CROP_DIR = "crops"
    const val CROP_PREFIX = "crop_"

    /** 升级包目录 (下载的 APK, 安装完即无用) */
    const val APK_DIR = "apks"

    /** 预览页手动打开 .cu 时的固定副本名 (每次打开都覆盖) */
    const val PREVIEW_OPENED = "preview_opened.cu"

    /** cacheDir 根下可回收的命名: 本 APP 自己产生的临时产物 */
    fun isSweepableTopLevel(name: String): Boolean =
        name.startsWith("cuso4_") || name.startsWith(CROP_PREFIX) || name.endsWith(CU_SUFFIX)

    /** crops/ 下可回收的命名 */
    fun isSweepableCrop(name: String): Boolean = name.startsWith(CROP_PREFIX)

    /** 是否是"生成出来的动画文件" (只有最新一份需要保留) */
    fun isGenerated(name: String): Boolean =
        name.startsWith(GENERATED_PREFIX) && name.endsWith(CU_SUFFIX)

    // ⚠ 这里曾经有一个 `selectDeletable(candidates, protectedPaths)`（= `filterNot { 受保护 }`）。
    //   它零生产调用：`CUSO4Application.sweepCache` / `sweepSubDir` 里内联的就是同一句过滤
    //   （逐文件删时还要顺带累加字节数，套不进"先挑出一批再统一删"的形状）。
    //   只被 `CachePolicyTest` 引用 ⇒ 实现与用例一并删除，避免"两处过滤口径"。

    /**
     * 生成文件里应淘汰的旧版本: 除 [keep] 之外的全部。
     * 只保留最新一份 —— 预览页与"发送"都只用得到最新那份, 更旧的没有存在价值。
     *
     * @param keep 必须保留的路径; 传 null 表示一份都不留
     */
    fun selectStaleGenerated(candidates: List<String>, keep: String?): List<String> =
        candidates.filter { it != keep }

    /**
     * 把队列里存的 URI 转成"受保护的绝对路径"。
     *
     * 队列里的裁剪缓存是 `file://` URI (图片项), GIF 项是 `content://` (不属于缓存目录,
     * 直接忽略)。重启后会话内的临时文件登记是空的, 只能靠这里反推出"正在被引用的裁剪图",
     * 否则清理会把队列缩略图的源文件删掉。
     */
    fun queueReferencedPaths(uriStrings: List<String>): Set<String> =
        uriStrings.filter { it.startsWith(FILE_SCHEME) }
            .map { it.removePrefix(FILE_SCHEME) }
            .filter { it.isNotEmpty() }
            .toSet()

    private const val FILE_SCHEME = "file://"
}
