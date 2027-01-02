package com.xmsb.app.data.local

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/**
 * Bearer Token 持久化加解密抽象。
 *
 * 契约：
 * - [encrypt] 返回带版本前缀的密文（[TokenCipherFormat.PREFIX]），不得返回明文；
 *   加密不可用（含瞬态/系统错误及重试仍失败）时抛出 [TokenCipherException]。
 * - [decrypt] 仅接受带前缀的密文：
 *   * 返回 null：密文格式损坏或密钥明确永久失效（如 AEADBadTag/BadPadding/IllegalBlockSize/
 *     InvalidKey（含 KeyPermanentlyInvalidated）/密钥不存在），调用方可据此清理已存凭据；
 *   * 抛出 [TokenCipherException]：Keystore/Provider 暂时不可用、IOException、UnrecoverableKeyException
 *     等瞬态/系统错误；调用方必须保留已存密文与用户快照，等待下次读取重试；
 *   * 不得用空串/明文兜底。
 */
interface TokenCipher {
    fun encrypt(plaintext: String): String
    fun decrypt(ciphertext: String): String?
}

/** Token 加密/解密失败（加密不可用、Keystore 瞬态/系统异常等）。 */
class TokenCipherException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * 持久化密文格式：`enc:v1:` + Base64(payload)。
 * payload 首字节为模式：1 = AndroidKeyStore AES-GCM（API 23+）；
 * 2 = AndroidKeyStore RSA 包裹的一次性 AES-GCM 密钥（API 21-22）。
 * 模式字节之后：mode=2 时依次为 2 字节 wrappedKey 长度、wrappedKey；
 * 然后 1 字节 IV 长度、12 字节 IV、GCM 密文（含 16 字节 tag）。
 */
internal object TokenCipherFormat {
    const val PREFIX = "enc:v1:"
    const val MODE_AES_KEYSTORE = 1
    const val MODE_RSA_WRAPPED_AES = 2
    private const val MAX_WRAPPED_KEY_LENGTH = 1024
    private const val GCM_IV_BYTES = 12
    private const val GCM_TAG_BYTES = 16
    private const val MAX_ENCODED_LENGTH = 64 * 1024

    fun isEncrypted(value: String): Boolean = value.startsWith(PREFIX)

    internal data class Parsed(
        val mode: Int,
        val iv: ByteArray,
        val ciphertext: ByteArray,
        val wrappedKey: ByteArray?,
    )

    @OptIn(ExperimentalEncodingApi::class)
    fun encode(mode: Int, iv: ByteArray, ciphertext: ByteArray, wrappedKey: ByteArray? = null): String {
        val out = ByteArrayOutputStream(1 + 2 + (wrappedKey?.size ?: 0) + 1 + iv.size + ciphertext.size)
        out.write(mode)
        if (wrappedKey != null) {
            out.write((wrappedKey.size ushr 8) and 0xFF)
            out.write(wrappedKey.size and 0xFF)
            out.write(wrappedKey)
        }
        out.write(iv.size)
        out.write(iv)
        out.write(ciphertext)
        return PREFIX + Base64.encode(out.toByteArray())
    }

    @OptIn(ExperimentalEncodingApi::class)
    fun decode(value: String): Parsed? {
        if (!isEncrypted(value)) return null
        val encoded = value.substring(PREFIX.length)
        if (encoded.isEmpty() || encoded.length > MAX_ENCODED_LENGTH) return null
        val bytes = runCatching { Base64.decode(encoded) }.getOrNull() ?: return null
        if (bytes.isEmpty()) return null
        val buffer = ByteBuffer.wrap(bytes)
        val mode = buffer.get().toInt() and 0xFF
        if (mode != MODE_AES_KEYSTORE && mode != MODE_RSA_WRAPPED_AES) return null
        val wrapped = if (mode == MODE_RSA_WRAPPED_AES) {
            if (buffer.remaining() < 2) return null
            val length = buffer.short.toInt() and 0xFFFF
            if (length <= 0 || length > MAX_WRAPPED_KEY_LENGTH || buffer.remaining() < length) return null
            ByteArray(length).also { buffer.get(it) }
        } else {
            null
        }
        if (buffer.remaining() < 1) return null
        val ivLength = buffer.get().toInt() and 0xFF
        // 本实现始终使用 12 字节 GCM IV；其他长度视为格式损坏（避免进入 provider 参数异常）
        if (ivLength != GCM_IV_BYTES || buffer.remaining() < ivLength) return null
        val iv = ByteArray(ivLength).also { buffer.get(it) }
        if (buffer.remaining() < GCM_TAG_BYTES) return null
        val ciphertext = ByteArray(buffer.remaining()).also { buffer.get(it) }
        return Parsed(mode, iv, ciphertext, wrapped)
    }
}

/** AES-GCM 加解密（供 API 23+ 直接使用与 API 21-22 包裹 AES 密钥后使用）。 */
internal object AesGcm {
    const val TRANSFORMATION = "AES/GCM/NoPadding"
    const val TAG_BITS = 128

    fun encrypt(key: SecretKey, iv: ByteArray, plaintext: ByteArray): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(TAG_BITS, iv))
        return cipher.doFinal(plaintext)
    }

    fun decrypt(key: SecretKey, iv: ByteArray, ciphertext: ByteArray): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, iv))
        return cipher.doFinal(ciphertext)
    }
}
