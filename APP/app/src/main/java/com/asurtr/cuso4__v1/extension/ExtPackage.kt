package com.asurtr.cuso4__v1.extension

import com.fllab.cuso4.contract.Contract

/**
 * 眼镜扩展 **增量包** 的固定口径（宿主侧唯一出处）。
 *
 * 增量包 = 独立安装的 `:glasses-ext` APK，由宿主按需从服务器下载/安装/更新；
 * 宿主本体不携带 CXR/Sherpa/模型资源。包名与 AIDL 契约 [Contract.EXT_PACKAGE] 必须一致。
 */
object ExtPackage {

    /** 扩展包 applicationId（= :contract 的 EXT_PACKAGE，跨进程 Binder 校验用）。 */
    const val PACKAGE: String = Contract.EXT_PACKAGE

    /** 服务器分发型号 code：复用宿主产品 CUSO4（服务器未注册独立产品，走独立渠道区分）。 */
    const val PRODUCT: String = "CUSO4"

    /** 独立发布渠道：扩展包走 EXT，宿主更新仍走服务器默认渠道（STABLE）。 */
    const val CHANNEL: String = "EXT"

    /** 扩展包 Gateway 的显式 action（宿主安装完成后拉起它；ext 自己启动 FGS）。 */
    const val ENABLE_ACTION: String = "com.fllab.cuso4_ext.action.ENABLE"

    /** 宿主接受的 ext 最低 versionCode（与 Contract 一致）。 */
    const val MIN_VERSION_CODE: Int = Contract.MIN_EXT_VERSION_CODE

    /** 下载缓存的相对目录（cacheDir/ext/）与文件名。 */
    const val CACHE_DIR: String = "ext"
    const val CACHE_FILE: String = "CUSO4_EXT.apk"

    /**
     * 把服务器 manifest 里的**绝对** url 转成 [ServerClient.getBytes] 需要的相对 path。
     * 例：`https://formlesslab.cn/api/app/v1/release/app/CUSO4EX/1.0.0/file` +
     * base=`https://formlesslab.cn/api/app/v1/` → `release/app/CUSO4EX/1.0.0/file`。
     * 不匹配（自定义域名/测试环境）返回 null，由调用方报错而不是瞎拼。
     */
    fun relativePath(baseUrl: String, absoluteUrl: String): String? {
        if (baseUrl.isBlank() || absoluteUrl.isBlank()) return null
        val base = if (baseUrl.endsWith('/')) baseUrl else "$baseUrl/"
        if (!absoluteUrl.startsWith(base)) return null
        val rest = absoluteUrl.removePrefix(base)
        return rest.ifBlank { null }
    }
}
