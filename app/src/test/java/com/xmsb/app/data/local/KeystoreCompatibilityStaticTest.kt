package com.xmsb.app.data.local

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * API 21-22 兼容性静态防回归：
 * AndroidKeyStoreSpi.engineGetEntry 只在 API 23 实现，API 21-22 调用会抛 UnsupportedOperationException；
 * 旧版 RSA 分支必须使用 API 21 即可用的 KeyStore.getKey / getCertificate。
 */
class KeystoreCompatibilityStaticTest {
    private val appDir: File by lazy {
        val candidates = listOf(File("."), File("app"), File("androidapp/app"))
        candidates.map { it.absoluteFile }.firstOrNull {
            File(it, "src/main/java/com/xmsb/app/data/local/KeystoreTokenCipher.kt").isFile
        } ?: error("cannot locate app module from ${File(".").absolutePath}")
    }

    @Test
    fun legacyRsaBranchAvoidsGetEntryAndUsesApi21KeyStoreMethods() {
        val source = File(appDir, "src/main/java/com/xmsb/app/data/local/KeystoreTokenCipher.kt").readText()
        assertFalse("AndroidKeyStore.getEntry 在 API 23 才实现，API 21-22 不可用", source.contains(".getEntry("))
        assertFalse("PrivateKeyEntry 只能由 getEntry 返回，旧分支不应依赖", source.contains("PrivateKeyEntry"))
        assertTrue(source.contains("keyStore().getKey(ALIAS, null) as? PrivateKey"))
        assertTrue(source.contains("ks.getKey(ALIAS, null) as? PrivateKey"))
        assertTrue(source.contains("ks.getCertificate(ALIAS) as? X509Certificate"))
        assertTrue("旧版 RSA 路径必须保留在 KeystoreTokenCipher 中", source.contains("RsaWrappedAesCipher"))
    }
}
