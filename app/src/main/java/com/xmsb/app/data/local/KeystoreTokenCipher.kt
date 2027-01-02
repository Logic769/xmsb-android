@file:Suppress("DEPRECATION")

package com.xmsb.app.data.local

import android.content.Context
import android.os.Build
import android.security.KeyPairGeneratorSpec
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import androidx.annotation.RequiresApi
import java.math.BigInteger
import java.security.InvalidAlgorithmParameterException
import java.security.InvalidKeyException
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.UnrecoverableKeyException
import java.security.cert.X509Certificate
import java.util.Date
import javax.crypto.BadPaddingException
import javax.crypto.Cipher
import javax.crypto.IllegalBlockSizeException
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec
import javax.security.auth.x500.X500Principal

/**
 * 生产 TokenCipher：加密密钥由 Android Keystore 保护，落盘密文形如 `enc:v1:` + Base64。
 *
 * - API 23+：AndroidKeyStore 内生成 AES-256/GCM 密钥，Cipher 每次加密生成随机 IV。
 * - API 21-22：系统 Keystore 不支持 AES 密钥，改用 AndroidKeyStore RSA-2048 公钥
 *   包裹一次性随机 AES-256 密钥（PKCS#1 v1.5），再用 AES/GCM 加密 token；
 *   每次加密重新生成 AES 密钥，RSA 私钥始终不可导出。
 *
 * 异常语义：
 * - encrypt 失败区分瞬态（ProviderException/KeyStoreException/IOException/一般 SecurityException 等）
 *   与密钥永久失效（InvalidKeyException 含 KeyPermanentlyInvalidatedException、UnrecoverableKeyException、
 *   别名存在但密钥/证书缺失或损坏）。瞬态失败保留密钥原地重试一次；仅永久失效才删除别名重建一次。
 * - decrypt 仅在密文格式损坏或密钥/密文明确不可解（BadPaddingException 含 AEADBadTagException、
 *   IllegalBlockSizeException、InvalidKeyException 含 KeyPermanentlyInvalidatedException、密钥缺失）时
 *   返回 null；ProviderException、KeyStoreException、IOException、UnrecoverableKeyException 等瞬态/系统错误
 *   抛出 TokenCipherException，调用方保留密文与用户快照等待重试。
 *
 * 任何版本都不会回退到明文。
 */
class KeystoreTokenCipher(context: Context) : TokenCipher {
    private val appContext: Context = context.applicationContext ?: context

    @Synchronized
    override fun encrypt(plaintext: String): String {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                AesKeystoreCipher.encrypt(plaintext)
            } else {
                RsaWrappedAesCipher(appContext).encrypt(plaintext)
            }
        } catch (e: TokenCipherException) {
            throw e
        } catch (e: Exception) {
            throw TokenCipherException("token 加密失败", e)
        }
    }

    @Synchronized
    override fun decrypt(ciphertext: String): String? {
        // 格式解析失败属于永久损坏：返回 null，由 Prefs 清理会话
        val parsed = TokenCipherFormat.decode(ciphertext) ?: return null
        return try {
            when (parsed.mode) {
                TokenCipherFormat.MODE_AES_KEYSTORE -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    AesKeystoreCipher.decrypt(parsed)
                } else {
                    null
                }
                TokenCipherFormat.MODE_RSA_WRAPPED_AES -> RsaWrappedAesCipher(appContext).decrypt(parsed)
                else -> null
            }
        } catch (e: TokenCipherException) {
            throw e
        } catch (e: Exception) {
            if (isPermanentDecryptFailure(e)) {
                null
            } else {
                // ProviderException/KeyStoreException/IOException/UnrecoverableKeyException 等
                // 瞬态/系统错误：保留已存密文，交由调用方下次重试
                throw TokenCipherException("token 解密暂时不可用，保留密文等待重试", e)
            }
        }
    }
}

/** 明确的密钥永久失效：InvalidKeyException 覆盖 KeyPermanentlyInvalidatedException。 */
private fun isPermanentKeyFailure(e: Throwable): Boolean {
    var current: Throwable? = e
    var depth = 0
    while (current != null && depth < 16) {
        if (current is InvalidKeyException || current is UnrecoverableKeyException) return true
        val next = current.cause
        if (next === current) break
        current = next
        depth++
    }
    return false
}

/**
 * 密文损坏或密钥明确不可解，可安全清理凭据：
 * BadPaddingException（含 AEADBadTagException、RSA PKCS#1 填充错误）、IllegalBlockSizeException、
 * InvalidKeyException（含 KeyPermanentlyInvalidatedException）、InvalidAlgorithmParameterException。
 * 其余异常（KeyStore/Provider/IO/UnrecoverableKey 等）按瞬态处理，保留密文。
 */
private fun isPermanentDecryptFailure(e: Throwable): Boolean {
    var current: Throwable? = e
    var depth = 0
    while (current != null && depth < 16) {
        if (current is BadPaddingException ||
            current is IllegalBlockSizeException ||
            current is InvalidKeyException ||
            current is InvalidAlgorithmParameterException
        ) {
            return true
        }
        val next = current.cause
        if (next === current) break
        current = next
        depth++
    }
    return false
}

/** API 23+：AndroidKeyStore AES-256/GCM。 */
@RequiresApi(Build.VERSION_CODES.M)
private object AesKeystoreCipher {
    private const val KEYSTORE = "AndroidKeyStore"
    private const val ALIAS = "xmsb.token.aes.v1"

    fun encrypt(plaintext: String): String {
        return try {
            encryptOnce(plaintext)
        } catch (e: TokenCipherException) {
            throw e
        } catch (e: Exception) {
            if (isPermanentKeyFailure(e)) {
                // 仅确认密钥永久失效/损坏时才删除别名并重建一次
                runCatching { keyStore().deleteEntry(ALIAS) }
                encryptOnce(plaintext)
            } else {
                // 瞬态/系统错误：保留现有密钥，原地重试一次
                encryptOnce(plaintext)
            }
        }
    }

    private fun encryptOnce(plaintext: String): String {
        val key = getOrCreateKey()
        val cipher = Cipher.getInstance(AesGcm.TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key)
        val ciphertext = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
        return TokenCipherFormat.encode(TokenCipherFormat.MODE_AES_KEYSTORE, cipher.iv, ciphertext)
    }

    fun decrypt(parsed: TokenCipherFormat.Parsed): String? {
        if (parsed.wrappedKey != null) return null
        // 不吞异常：getKey 可能抛出 InvalidKey（永久失效→facade 返回 null）或
        // KeyStore/Provider/UnrecoverableKey（瞬态→facade 抛 TokenCipherException 保留密文）
        val key = keyStore().getKey(ALIAS, null) as? SecretKey ?: return null
        val plain = AesGcm.decrypt(key, parsed.iv, parsed.ciphertext)
        return String(plain, Charsets.UTF_8)
    }

    private fun getOrCreateKey(): SecretKey {
        val ks = keyStore()
        if (ks.containsAlias(ALIAS)) {
            try {
                val key = ks.getKey(ALIAS, null)
                if (key is SecretKey) return key
                // 别名存在但不是可用的 SecretKey：确认损坏，删除重建
            } catch (e: Exception) {
                if (!isPermanentKeyFailure(e)) throw e
                // 永久失效：删除后重建；瞬态异常向上抛，由 encrypt 原地重试且不删 key
            }
            runCatching { ks.deleteEntry(ALIAS) }
        }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
        val spec = KeyGenParameterSpec.Builder(
            ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setRandomizedEncryptionRequired(true)
            .build()
        generator.init(spec)
        return generator.generateKey()
    }

    private fun keyStore(): KeyStore = KeyStore.getInstance(KEYSTORE).also { it.load(null) }
}

/** API 21-22：AndroidKeyStore RSA 包裹一次性 AES 密钥 + AES/GCM。 */
private class RsaWrappedAesCipher(private val context: Context) {
    private companion object {
        const val KEYSTORE = "AndroidKeyStore"
        const val ALIAS = "xmsb.token.rsa.v1"
        const val RSA_TRANSFORMATION = "RSA/ECB/PKCS1Padding"
        const val AES_KEY_BYTES = 32
        const val GCM_IV_BYTES = 12
        const val DAY_MS = 24L * 60 * 60 * 1000
    }

    fun encrypt(plaintext: String): String {
        return try {
            encryptOnce(plaintext)
        } catch (e: TokenCipherException) {
            throw e
        } catch (e: Exception) {
            if (isPermanentKeyFailure(e)) {
                // 仅确认密钥永久失效/损坏时才删除别名并重建一次
                runCatching { keyStore().deleteEntry(ALIAS) }
                encryptOnce(plaintext)
            } else {
                // 瞬态/系统错误：保留现有密钥，原地重试一次
                encryptOnce(plaintext)
            }
        }
    }

    private fun encryptOnce(plaintext: String): String {
        val publicKey = getOrCreateKeyPair().public
        val aesKeyBytes = ByteArray(AES_KEY_BYTES).also { SecureRandom().nextBytes(it) }
        try {
            val iv = ByteArray(GCM_IV_BYTES).also { SecureRandom().nextBytes(it) }
            val ciphertext = AesGcm.encrypt(
                SecretKeySpec(aesKeyBytes, "AES"),
                iv,
                plaintext.toByteArray(Charsets.UTF_8),
            )
            val rsa = Cipher.getInstance(RSA_TRANSFORMATION)
            rsa.init(Cipher.ENCRYPT_MODE, publicKey)
            val wrapped = rsa.doFinal(aesKeyBytes)
            return TokenCipherFormat.encode(
                TokenCipherFormat.MODE_RSA_WRAPPED_AES,
                iv,
                ciphertext,
                wrappedKey = wrapped,
            )
        } finally {
            aesKeyBytes.fill(0)
        }
    }

    fun decrypt(parsed: TokenCipherFormat.Parsed): String? {
        val wrapped = parsed.wrappedKey ?: return null
        // API 21-22 的 AndroidKeyStoreSpi 未实现 getEntry；getKey/getCertificate 在 API 21 可用。
        // 不吞异常：永久 InvalidKey→facade 返回 null；瞬态 KeyStore/Provider/UnrecoverableKey→抛 TokenCipherException
        val privateKey = keyStore().getKey(ALIAS, null) as? PrivateKey ?: return null
        val rsa = Cipher.getInstance(RSA_TRANSFORMATION)
        rsa.init(Cipher.DECRYPT_MODE, privateKey)
        val aesKeyBytes = rsa.doFinal(wrapped)
        try {
            if (aesKeyBytes.size != AES_KEY_BYTES) return null
            val plain = AesGcm.decrypt(SecretKeySpec(aesKeyBytes, "AES"), parsed.iv, parsed.ciphertext)
            return String(plain, Charsets.UTF_8)
        } finally {
            aesKeyBytes.fill(0)
        }
    }

    private fun getOrCreateKeyPair(): KeyPair {
        val ks = keyStore()
        if (ks.containsAlias(ALIAS)) {
            try {
                val privateKey = ks.getKey(ALIAS, null) as? PrivateKey
                val cert = ks.getCertificate(ALIAS) as? X509Certificate
                if (privateKey != null && cert != null) return KeyPair(cert.publicKey, privateKey)
                // 别名存在但私钥/证书缺失或类型异常：确认损坏，删除重建
            } catch (e: Exception) {
                if (!isPermanentKeyFailure(e)) throw e
            }
            runCatching { ks.deleteEntry(ALIAS) }
        }
        return generateKeyPair()
    }

    private fun generateKeyPair(): KeyPair {
        val generator = KeyPairGenerator.getInstance("RSA", KEYSTORE)
        val now = System.currentTimeMillis()
        val spec = KeyPairGeneratorSpec.Builder(context)
            .setAlias(ALIAS)
            .setSubject(X500Principal("CN=xmsb-token-wrap"))
            .setSerialNumber(BigInteger.ONE)
            .setStartDate(Date(now - DAY_MS))
            .setEndDate(Date(now + 30L * 365 * DAY_MS))
            .setKeySize(2048)
            .build()
        generator.initialize(spec)
        return generator.generateKeyPair()
    }

    private fun keyStore(): KeyStore = KeyStore.getInstance(KEYSTORE).also { it.load(null) }
}
