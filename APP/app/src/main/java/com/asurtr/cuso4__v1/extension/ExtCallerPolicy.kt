package com.asurtr.cuso4__v1.extension

import com.fllab.cuso4.contract.Contract
import java.security.MessageDigest

/**
 * 跨进程调用方校验策略（E1b-2）。
 *
 * `ExtHostService` 是 exported 的 Binder 入口：仅靠 Manifest 的 normal 权限
 * `BIND_EXT_HOST` 不足以证明"就是我们的增量包"，必须再做：
 *  1. `Binder.getCallingUid()` 对应包集合 ⊆ 允许包（[Contract.EXT_PACKAGE]）；
 *  2. 该包的签名证书 SHA-256 ∈ 允许证书集合（ext 独立证书 + debug 联调证书）。
 *
 * 证书集合 = **ext 独立 release 证书** + Android debug 证书（debug ext 包联调用）。
 */
object ExtCallerPolicy {

    /** E2 起 ext 独立 release 证书 SHA-256（glasses-ext/release-ext.jks）。 */
    const val EXT_RELEASE_CERT_SHA256 =
        "cb25f1e55098d2bd5f4a375c160cf163f85491db3c258e85d1991736c32e6b2e"

    /** E1a 记录的 Android debug 证书 SHA-256（debug/联调包）。 */
    const val DEBUG_CERT_SHA256 =
        "4c36d0d8ad034ab7e5218ecc5edfe4685797a2418db22719e0e5c86274614111"

    /** 允许的包集合：只允许眼镜扩展增量包。 */
    val allowedPackages: Set<String> = setOf(Contract.EXT_PACKAGE)

    /** 允许的签名证书指纹（小写 hex SHA-256）。 */
    val allowedCertSha256: Set<String> = setOf(EXT_RELEASE_CERT_SHA256, DEBUG_CERT_SHA256)

    /** 纯判定：包集合与证书指纹都命中才算可信。 */
    fun isTrusted(packages: Collection<String>?, certSha256: String?): Boolean {
        if (packages.isNullOrEmpty()) return false
        if (!allowedPackages.containsAll(packages)) return false
        val cert = certSha256?.lowercase()?.replace(":", "") ?: return false
        return allowedCertSha256.contains(cert)
    }

    /** 计算签名证书的 SHA-256（小写 hex）；调用方负责传 `signingInfo.apkContentsSigners`。 */
    fun certSha256(signatureBytes: ByteArray?): String? {
        if (signatureBytes == null || signatureBytes.isEmpty()) return null
        return MessageDigest.getInstance("SHA-256").digest(signatureBytes)
            .joinToString("") { "%02x".format(it) }
    }
}
