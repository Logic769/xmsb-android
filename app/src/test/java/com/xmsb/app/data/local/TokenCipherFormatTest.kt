package com.xmsb.app.data.local

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64
import javax.crypto.spec.SecretKeySpec

class TokenCipherFormatTest {
    private fun b64(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)

    @Test
    fun isEncrypted_onlyMatchesVersionedPrefix() {
        assertTrue(TokenCipherFormat.isEncrypted("enc:v1:AAAA"))
        assertFalse(TokenCipherFormat.isEncrypted("plain-token"))
        assertFalse(TokenCipherFormat.isEncrypted(""))
        assertFalse(TokenCipherFormat.isEncrypted("ENC:V1:AAAA"))
    }

    @Test
    fun encodeDecode_modeAesKeystore_roundTrip() {
        val iv = ByteArray(12) { it.toByte() }
        val ciphertext = ByteArray(20) { (it + 1).toByte() }
        val encoded = TokenCipherFormat.encode(TokenCipherFormat.MODE_AES_KEYSTORE, iv, ciphertext)
        assertTrue(encoded.startsWith("enc:v1:"))
        val parsed = TokenCipherFormat.decode(encoded) ?: error("decode failed")
        assertEquals(TokenCipherFormat.MODE_AES_KEYSTORE, parsed.mode)
        assertArrayEquals(iv, parsed.iv)
        assertArrayEquals(ciphertext, parsed.ciphertext)
        assertNull(parsed.wrappedKey)
    }

    @Test
    fun encodeDecode_modeRsaWrappedAes_roundTrip() {
        val iv = ByteArray(12) { (it * 2).toByte() }
        val ciphertext = ByteArray(32) { it.toByte() }
        val wrapped = ByteArray(256) { (it % 251).toByte() }
        val encoded = TokenCipherFormat.encode(
            TokenCipherFormat.MODE_RSA_WRAPPED_AES,
            iv,
            ciphertext,
            wrapped,
        )
        val parsed = TokenCipherFormat.decode(encoded) ?: error("decode failed")
        assertEquals(TokenCipherFormat.MODE_RSA_WRAPPED_AES, parsed.mode)
        assertArrayEquals(iv, parsed.iv)
        assertArrayEquals(ciphertext, parsed.ciphertext)
        assertArrayEquals(wrapped, parsed.wrappedKey)
    }

    @Test
    fun decode_rejectsMalformedTruncatedOrUnknownModeValues() {
        val valid = TokenCipherFormat.encode(1, ByteArray(12), ByteArray(16))
        assertNotNull(TokenCipherFormat.decode(valid))
        assertNull(TokenCipherFormat.decode("plain-token"))
        assertNull(TokenCipherFormat.decode("enc:v2:AAAA"))
        assertNull(TokenCipherFormat.decode("enc:v1:"))
        assertNull(TokenCipherFormat.decode("enc:v1:!!!not-base64!!!"))
        assertNull(TokenCipherFormat.decode("enc:v1:" + b64(byteArrayOf(9))))
        assertNull(TokenCipherFormat.decode("enc:v1:" + b64(byteArrayOf(1))))
        assertNull(TokenCipherFormat.decode("enc:v1:" + b64(byteArrayOf(1, 12, 1, 2))))
        // IV 长度不能为 0/超界，且 GCM 密文至少包含 16 字节 tag
        assertNull(TokenCipherFormat.decode("enc:v1:" + b64(byteArrayOf(1, 0) + ByteArray(20))))
        // 只接受固定的 12 字节 GCM IV；其他长度视为格式损坏
        assertNull(TokenCipherFormat.decode("enc:v1:" + b64(byteArrayOf(1, 8) + ByteArray(8) + ByteArray(16))))
        assertNull(TokenCipherFormat.decode("enc:v1:" + b64(byteArrayOf(1, 12) + ByteArray(12) + ByteArray(15))))
        // mode=2 缺少/超长 wrappedKey 长度字段
        assertNull(TokenCipherFormat.decode("enc:v1:" + b64(byteArrayOf(2, 0))))
        assertNull(TokenCipherFormat.decode("enc:v1:" + b64(byteArrayOf(2, 0xFF.toByte(), 0xFF.toByte()) + ByteArray(32))))
    }

    @Test
    fun aesGcm_roundTrip_andTamperedCiphertextFails() {
        val key = SecretKeySpec(ByteArray(32) { it.toByte() }, "AES")
        val iv = ByteArray(12) { (it + 7).toByte() }
        val plain = "secret-正文-token"
        val ciphertext = AesGcm.encrypt(key, iv, plain.toByteArray(Charsets.UTF_8))
        assertEquals(plain, String(AesGcm.decrypt(key, iv, ciphertext), Charsets.UTF_8))
        val tampered = ciphertext.copyOf().also { it[it.size - 1] = (it[it.size - 1].toInt() xor 1).toByte() }
        assertTrue(runCatching { AesGcm.decrypt(key, iv, tampered) }.isFailure)
        val wrongIv = iv.copyOf().also { it[0] = (it[0].toInt() xor 1).toByte() }
        assertTrue(runCatching { AesGcm.decrypt(key, wrongIv, ciphertext) }.isFailure)
    }
}
