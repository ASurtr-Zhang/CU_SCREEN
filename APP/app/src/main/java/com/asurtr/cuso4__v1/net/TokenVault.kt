package com.asurtr.cuso4__v1.net

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.util.Base64
import android.util.Log
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * "把一段字节封起来"的最小接口（真实实现是 Android Keystore；单测注入假实现）。
 *
 * 抽这层的目的很实际：**Keystore 在 JVM 单测里不存在**，但"封装/还原/存档损坏怎么办"
 * 这些逻辑必须能测。
 */
interface AeadBox {
    /** 加密；失败返回 null（调用方据此降级，绝不把明文写盘） */
    fun seal(plain: ByteArray): ByteArray?

    /** 解密；任何异常（换机器、Keystore 被清、密文被改）都返回 null */
    fun open(blob: ByteArray): ByteArray?
}

/**
 * Android Keystore 的 AES-256-GCM 实现。
 *
 * 口径（`DESIGN_账号与组管理_V1.md` §4.2 / §13）：
 *  · 密钥**只存在于 Keystore**（`AndroidKeyStore`），不出硬件/TEE，APP 拿不到原始密钥；
 *  · 每次加密生成随机 12B IV，密文格式 = `IV(12) || ciphertext+tag`；
 *  · 不做用户认证绑定（`setUserAuthenticationRequired(false)`）—— 用户没设锁屏也能用，
 *    与本 APP 的定位（不做账号即不可用）一致；风险是 root/解锁后取走，已在 §13 如实声明。
 */
class KeystoreAeadBox(
    private val alias: String = DEFAULT_ALIAS
) : AeadBox {

    private fun key(): SecretKey? = try {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (ks.getEntry(alias, null) as? KeyStore.SecretKeyEntry)?.secretKey ?: generateKey()
    } catch (e: Exception) {
        log("取 Keystore 密钥失败: ${e.message}")
        null
    }

    private fun generateKey(): SecretKey? = try {
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        gen.init(
            KeyGenParameterSpec.Builder(
                alias,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setUserAuthenticationRequired(false)
                .build()
        )
        gen.generateKey()
    } catch (e: Exception) {
        log("生成 Keystore 密钥失败: ${e.message}")
        null
    }

    override fun seal(plain: ByteArray): ByteArray? = try {
        val k = key() ?: return null
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, k)
        val iv = cipher.iv
        iv + cipher.doFinal(plain)
    } catch (e: Exception) {
        log("加密失败: ${e.message}")
        null
    }

    override fun open(blob: ByteArray): ByteArray? = try {
        if (blob.size <= IV_LEN) {
            null
        } else {
            val k = key()
            if (k == null) {
                null
            } else {
                val cipher = Cipher.getInstance(TRANSFORMATION)
                cipher.init(Cipher.DECRYPT_MODE, k, GCMParameterSpec(TAG_BITS, blob, 0, IV_LEN))
                cipher.doFinal(blob, IV_LEN, blob.size - IV_LEN)
            }
        }
    } catch (e: Exception) {
        // 换手机/清过 Keystore/密文被改 都会走到这里 —— 一律当"没有令牌"，重新登录
        log("解密失败（按未登录处理）: ${e.message}")
        null
    }

    /** 单测里 `android.util.Log` 是抛 `Stub!` 的桩 ⇒ 包一层，日志永远不该让功能失败 */
    private fun log(message: String) {
        runCatching { Log.w(TAG, message) }
    }

    companion object {
        private const val TAG = "KeystoreAeadBox"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val IV_LEN = 12
        private const val TAG_BITS = 128

        /** 密钥别名（改了等于让所有老令牌作废，所以写死并带版本号） */
        const val DEFAULT_ALIAS = "cuso4_account_token_v1"
    }
}

/** 令牌存档接缝（真实实现是 SharedPreferences；单测用内存 Map） */
interface TokenKv {
    fun readToken(): String?
    fun writeToken(value: String?)
    fun readExpiresAtSec(): Long
    fun writeExpiresAtSec(value: Long)
}

/** [TokenKv] 的 SharedPreferences 实现 */
class PrefsTokenKv(private val prefs: com.asurtr.cuso4__v1.util.PreferenceHelper) : TokenKv {
    override fun readToken(): String? = prefs.getAccountToken()
    override fun writeToken(value: String?) = prefs.setAccountToken(value)
    override fun readExpiresAtSec(): Long = prefs.getAccountTokenExpires()
    override fun writeExpiresAtSec(value: Long) = prefs.setAccountTokenExpires(value)
}

/**
 * 令牌的**加解密 + 落盘**唯一入口。
 *
 * 三条硬规矩：
 *  1. **绝不明文落盘**：Keystore 不可用 ⇒ 宁可不保存（用户下次要重新登录），也不存明文；
 *  2. 存档带**版本前缀** `v1:`，将来换算法可以识别老档并作废；
 *  3. 读到坏档（换机、Keystore 被清、密文被改）⇒ 当成未登录**并顺手清掉**，
 *     **不动**本地队列/预设/文本规格（§4.2：令牌失效不许丢本地数据）。
 */
class TokenVault(
    private val box: AeadBox?,
    private val kv: TokenKv
) {

    /** 保存令牌（[expiresInSec] 是服务器给的"还有多少秒过期"，不是绝对时间） */
    fun save(token: String, expiresInSec: Long, nowSec: Long = System.currentTimeMillis() / 1000) {
        val sealed = box?.seal(token.toByteArray(Charsets.UTF_8))
        if (sealed == null) {
            log("Keystore 不可用，放弃保存令牌（绝不写明文）")
            kv.writeToken(null)
            kv.writeExpiresAtSec(0L)
            return
        }
        kv.writeToken(PREFIX + Base64.getEncoder().encodeToString(sealed))
        kv.writeExpiresAtSec(if (expiresInSec > 0) nowSec + expiresInSec else 0L)
    }

    /** 读令牌；没有/坏档/已过期 ⇒ null */
    fun load(nowSec: Long = System.currentTimeMillis() / 1000): String? {
        val raw = kv.readToken() ?: return null
        if (!raw.startsWith(PREFIX)) {
            // 不是本版本的存档（或有人手工塞了明文）⇒ 一律作废
            clear()
            return null
        }
        val blob = try {
            Base64.getDecoder().decode(raw.removePrefix(PREFIX))
        } catch (e: Exception) {
            clear()
            return null
        }
        val plain = box?.open(blob)
        if (plain == null) {
            clear()
            return null
        }
        val expiry = kv.readExpiresAtSec()
        if (expiry > 0 && nowSec >= expiry) {
            // 服务器 30 天滚动续期；本地过期说明很久没联网了 ⇒ 当作需要重新登录
            clear()
            return null
        }
        return String(plain, Charsets.UTF_8)
    }

    /** 退出登录 / 令牌失效：只清令牌与到期时间，**不碰**任何本地数据 */
    fun clear() {
        kv.writeToken(null)
        kv.writeExpiresAtSec(0L)
    }

    /** 令牌到期时刻（epoch 秒；0 = 未知）—— 个人中心显示用 */
    fun expiresAtSec(): Long = kv.readExpiresAtSec()

    /** 单测里 `android.util.Log` 是抛 `Stub!` 的桩 ⇒ 包一层，日志永远不该让功能失败 */
    private fun log(message: String) {
        runCatching { Log.w(TAG, message) }
    }

    companion object {
        private const val TAG = "TokenVault"

        /** 存档版本前缀（换算法时改它，老档会被识别为坏档并作废） */
        const val PREFIX = "v1:"
    }
}
