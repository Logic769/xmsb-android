package com.xmsb.app.data.local

import com.xmsb.app.TestFixtures
import com.xmsb.app.data.model.User
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** 可注入失败/记录调用的 JVM Fake TokenCipher。 */
private class RecordingTokenCipher : TokenCipher {
    var failEncrypt = false
    var transientDecryptFailure = false
    var permanentDecryptFailure = false
    var encryptCalls = 0
    var decryptCalls = 0

    override fun encrypt(plaintext: String): String {
        encryptCalls++
        if (failEncrypt) throw TokenCipherException("encrypt unavailable")
        val body = Base64.getEncoder().encodeToString(plaintext.toByteArray(Charsets.UTF_8))
        return TokenCipherFormat.PREFIX + body
    }

    override fun decrypt(ciphertext: String): String? {
        decryptCalls++
        if (!TokenCipherFormat.isEncrypted(ciphertext)) return null
        if (transientDecryptFailure) throw TokenCipherException("keystore temporarily unavailable")
        if (permanentDecryptFailure) return null
        val body = ciphertext.removePrefix(TokenCipherFormat.PREFIX)
        return runCatching { String(Base64.getDecoder().decode(body), Charsets.UTF_8) }.getOrNull()
    }
}

/** 可阻塞下一次 encrypt/decrypt 的 Fake，用于确定性并发交错测试。 */
private class BlockingTokenCipher : TokenCipher {
    private val blockEncryptOnce = AtomicBoolean(false)
    private val blockDecryptOnce = AtomicBoolean(false)
    val encryptEntered = CountDownLatch(1)
    val releaseEncrypt = CountDownLatch(1)
    val decryptEntered = CountDownLatch(1)
    val releaseDecrypt = CountDownLatch(1)

    fun blockNextEncrypt() {
        blockEncryptOnce.set(true)
    }

    fun blockNextDecrypt() {
        blockDecryptOnce.set(true)
    }

    override fun encrypt(plaintext: String): String {
        if (blockEncryptOnce.compareAndSet(true, false)) {
            encryptEntered.countDown()
            releaseEncrypt.await(5, TimeUnit.SECONDS)
        }
        val body = Base64.getEncoder().encodeToString(plaintext.toByteArray(Charsets.UTF_8))
        return TokenCipherFormat.PREFIX + body
    }

    override fun decrypt(ciphertext: String): String? {
        if (blockDecryptOnce.compareAndSet(true, false)) {
            decryptEntered.countDown()
            releaseDecrypt.await(5, TimeUnit.SECONDS)
        }
        if (!TokenCipherFormat.isEncrypted(ciphertext)) return null
        val body = ciphertext.removePrefix(TokenCipherFormat.PREFIX)
        return runCatching { String(Base64.getDecoder().decode(body), Charsets.UTF_8) }.getOrNull()
    }
}

private val json = TestFixtures.json

private val ALICE = User(
    id = 1,
    username = "alice",
    displayName = "Alice",
    department = "政策研究室",
    role = "user",
    status = "active",
)

private val BOB = User(id = 2, username = "bob", displayName = "Bob", role = "user", status = "active")

class TokenCipherPrefsTest {
    private val fake = FakeSharedPreferences()
    private val cipher = RecordingTokenCipher()
    private val prefs = Prefs(fake.prefs, cipher)

    private fun storedToken(): String? = fake.data["auth.token"] as? String

    private fun assertNoPlaintextAnywhere(plain: String) {
        assertTrue(
            "fake prefs 不应出现明文 token",
            fake.data.values.none { it is String && it.contains(plain) },
        )
    }

    private fun seedAdditionalUserData() {
        prefs.writeSearchHistory(listOf("历史"), json)
        prefs.notifyLastUnread = 3
        prefs.notifyLastId = 99L
        prefs.notifyPermissionAsked = true
        prefs.pushEnabled = false
        prefs.mainTab = 2
    }

    private fun assertUserScopedDataCleared() {
        assertFalse(fake.data.containsKey("auth.token"))
        assertFalse(fake.data.containsKey("auth.user"))
        assertTrue(prefs.readSearchHistory(json).isEmpty())
        assertFalse(fake.data.containsKey("notify.last_unread"))
        assertFalse(fake.data.containsKey("notify.last_id"))
        assertFalse(fake.data.containsKey("notify.perm_asked"))
        assertFalse(fake.data.containsKey("notify.push_enabled"))
        assertFalse(fake.data.containsKey("main.tab"))
    }

    @Test
    fun setter_writesPrefixedCiphertext_neverPlaintext_andReadsBack() {
        val secret = "eyJhbGciOiJIUzI1NiJ9.secret-token"
        prefs.token = secret
        val stored = storedToken()
        assertTrue(stored!!.startsWith(TokenCipherFormat.PREFIX))
        assertNotEquals(secret, stored)
        assertFalse(stored.contains(secret))
        assertNoPlaintextAnywhere(secret)
        assertEquals(secret, prefs.token)
    }

    @Test
    fun saveSession_writesEncryptedTokenAndUserInSingleEdit() {
        assertTrue("保存成功应返回 true", prefs.saveSession("secret-token", ALICE, json))
        val stored = storedToken()
        assertTrue(stored!!.startsWith(TokenCipherFormat.PREFIX))
        assertFalse(stored.contains("secret-token"))
        assertNoPlaintextAnywhere("secret-token")
        assertEquals("一次 edit 同时写入密文 token 与 user", 1, fake.editCount)
        assertEquals("secret-token", prefs.token)
        assertEquals("Alice", prefs.readUser(json)?.displayName)
    }

    @Test
    fun legacyPlaintextToken_isReturnedAndMigratedInPlace() {
        fake.data["auth.token"] = "legacy-token"
        assertEquals("legacy-token", prefs.token)
        val migrated = storedToken()
        assertTrue(migrated!!.startsWith(TokenCipherFormat.PREFIX))
        assertFalse(migrated.contains("legacy-token"))
        assertNoPlaintextAnywhere("legacy-token")
        assertEquals(1, cipher.encryptCalls)
        assertEquals("重读仍正确且不重复加密", "legacy-token", prefs.token)
        assertEquals(1, cipher.encryptCalls)
    }

    @Test
    fun legacyMigration_encryptFailure_failsClosedAndClearsFullSession() {
        prefs.saveSession("seed-token", ALICE, json)
        seedAdditionalUserData()
        fake.data["auth.token"] = "legacy-token"
        cipher.failEncrypt = true

        assertNull("迁移加密失败不得返回明文", prefs.token)
        assertUserScopedDataCleared()
        assertNoPlaintextAnywhere("legacy-token")
        assertNull(prefs.readUser(json))
    }

    @Test
    fun legacyMigration_commitFailure_failsClosedAndClearsFullSession() {
        prefs.saveSession("seed-token", ALICE, json)
        seedAdditionalUserData()
        fake.data["auth.token"] = "legacy-token"
        fake.commitResult = false

        assertNull("commit 返回 false 不得返回明文", prefs.token)
        assertUserScopedDataCleared()
        assertNoPlaintextAnywhere("legacy-token")
        assertNull(prefs.readUser(json))
    }

    @Test
    fun corruptedCiphertext_returnsNullAndClearsFullSession() {
        prefs.saveSession("secret-token", ALICE, json)
        seedAdditionalUserData()
        fake.data["auth.token"] = TokenCipherFormat.PREFIX + "!!!not-base64!!!"

        assertNull(prefs.token)
        assertUserScopedDataCleared()
        assertNoPlaintextAnywhere("secret-token")
        assertNull(prefs.readUser(json))
        assertNull("清理后再次读取仍为 null", prefs.token)
    }

    @Test
    fun permanentDecryptFailure_returnsNullAndClearsFullSession() {
        prefs.saveSession("secret-token", ALICE, json)
        seedAdditionalUserData()
        cipher.permanentDecryptFailure = true

        assertNull(prefs.token)
        assertUserScopedDataCleared()
        assertNoPlaintextAnywhere("secret-token")
        assertNull(prefs.readUser(json))
    }

    @Test
    fun transientDecryptFailure_returnsNullButKeepsCiphertextAndUserForRetry() {
        prefs.saveSession("secret-token", ALICE, json)
        prefs.writeSearchHistory(listOf("历史"), json)
        val stored = storedToken()
        cipher.transientDecryptFailure = true

        assertNull(prefs.token)
        assertEquals("瞬态失败不得删除密文", stored, storedToken())
        assertEquals(1, cipher.decryptCalls)
        assertEquals("Alice", prefs.readUser(json)?.displayName)
        assertEquals(listOf("历史"), prefs.readSearchHistory(json))

        cipher.transientDecryptFailure = false
        assertEquals("secret-token", prefs.token)
        assertEquals("下次读取应重试解密", 2, cipher.decryptCalls)
        assertEquals(stored, storedToken())
        assertEquals("Alice", prefs.readUser(json)?.displayName)
    }

    @Test
    fun clearSession_removesEncryptedTokenAndUser() {
        prefs.saveSession("secret-token", ALICE, json)
        prefs.writeSearchHistory(listOf("历史"), json)
        assertTrue(storedToken()!!.startsWith(TokenCipherFormat.PREFIX))
        prefs.clearSession()
        assertFalse(fake.data.containsKey("auth.token"))
        assertFalse(fake.data.containsKey("auth.user"))
        assertNull(prefs.token)
        assertNull(prefs.readUser(json))
        assertTrue(prefs.readSearchHistory(json).isEmpty())
    }

    @Test
    fun saveSession_encryptFailureNeverWritesPlaintext_andClearsFullSession() {
        prefs.saveSession("old-secret", ALICE, json)
        seedAdditionalUserData()
        cipher.failEncrypt = true
        assertFalse("加密失败 saveSession 必须返回 false", prefs.saveSession("new-secret", BOB, json))

        assertUserScopedDataCleared()
        assertNoPlaintextAnywhere("new-secret")
        assertNoPlaintextAnywhere("old-secret")
        assertNull(prefs.token)
        assertNull(prefs.readUser(json))
    }

    @Test
    fun saveSession_commitFailure_returnsFalseAndClearsFullSession() {
        assertTrue("初始保存成功应返回 true", prefs.saveSession("old-secret", ALICE, json))
        seedAdditionalUserData()
        fake.commitResult = false

        assertFalse("commit 失败 saveSession 必须返回 false", prefs.saveSession("new-secret", BOB, json))
        assertUserScopedDataCleared()
        assertNoPlaintextAnywhere("new-secret")
        assertNoPlaintextAnywhere("old-secret")
        assertNull(prefs.token)
        assertNull(prefs.readUser(json))

        // 恢复磁盘可写后，失败的旧/新会话都不应复活
        fake.commitResult = true
        assertNull(prefs.token)
        assertUserScopedDataCleared()
    }

    @Test
    fun tokenSetter_encryptFailure_clearsFullSessionInsteadOfWritingPlaintext() {
        prefs.saveSession("old-secret", ALICE, json)
        seedAdditionalUserData()
        cipher.failEncrypt = true
        prefs.token = "new-secret"

        assertNull(prefs.token)
        assertUserScopedDataCleared()
        assertNoPlaintextAnywhere("new-secret")
        assertNoPlaintextAnywhere("old-secret")
        assertNull(prefs.readUser(json))
    }

    @Test
    fun tokenSetterNull_removesToken() {
        prefs.saveSession("secret-token", ALICE, json)
        prefs.token = "another-token"
        assertTrue(storedToken()!!.startsWith(TokenCipherFormat.PREFIX))
        prefs.token = null
        assertNull(prefs.token)
        assertFalse(fake.data.containsKey("auth.token"))
    }

    @Test
    fun saveUser_requiresUsableEncryptedToken_andUpdatesSnapshot() {
        prefs.saveUser(BOB, json)
        assertNull(prefs.readUser(json))
        prefs.saveSession("secret-token", ALICE, json)
        prefs.saveUser(ALICE.copy(displayName = "Alice2"), json)
        assertEquals("Alice2", prefs.readUser(json)?.displayName)
    }

    @Test
    fun concurrentSaveSessionDuringLegacyMigration_doesNotOverwriteNewerToken() {
        val blockingCipher = BlockingTokenCipher()
        val blockingPrefs = Prefs(fake.prefs, blockingCipher)
        fake.data["auth.token"] = "legacy-A"
        blockingCipher.blockNextEncrypt()
        val pool = Executors.newFixedThreadPool(2)
        try {
            val readFuture = pool.submit(Callable { blockingPrefs.token })
            assertTrue(blockingCipher.encryptEntered.await(5, TimeUnit.SECONDS))
            val writeStarted = CountDownLatch(1)
            val writeFuture = pool.submit(Callable {
                writeStarted.countDown()
                blockingPrefs.saveSession("token-B", BOB, json)
                Unit
            })
            assertTrue(writeStarted.await(5, TimeUnit.SECONDS))
            // 给写线程时间真正尝试进入 saveSession；修复后它必须在 Prefs 锁上等待迁移结束
            Thread.sleep(200)
            blockingCipher.releaseEncrypt.countDown()
            assertEquals("legacy-A", readFuture.get(5, TimeUnit.SECONDS))
            writeFuture.get(5, TimeUnit.SECONDS)

            assertEquals("最终 token 必须是后写入的 B，不能被旧明文 A 覆盖", "token-B", blockingPrefs.token)
            assertEquals("Bob", blockingPrefs.readUser(json)?.displayName)
            val stored = fake.data["auth.token"] as String
            assertTrue(stored.startsWith(TokenCipherFormat.PREFIX))
            assertFalse(stored.contains("legacy-A"))
            assertNoPlaintextAnywhere("legacy-A")
            assertNoPlaintextAnywhere("token-B")
        } finally {
            blockingCipher.releaseEncrypt.countDown()
            pool.shutdownNow()
        }
    }

    @Test
    fun concurrentClearSessionDuringLegacyMigration_doesNotResurrectAndLaterWriteSurvives() {
        val blockingCipher = BlockingTokenCipher()
        val blockingPrefs = Prefs(fake.prefs, blockingCipher)
        fake.data["auth.token"] = "legacy-A"
        fake.data["auth.user"] = json.encodeToString(User.serializer(), ALICE)
        blockingPrefs.writeSearchHistory(listOf("A的历史"), json)
        blockingPrefs.notifyLastUnread = 3
        blockingCipher.blockNextEncrypt()
        val pool = Executors.newFixedThreadPool(2)
        try {
            val readFuture = pool.submit(Callable { blockingPrefs.token })
            assertTrue(blockingCipher.encryptEntered.await(5, TimeUnit.SECONDS))
            val clearStarted = CountDownLatch(1)
            val clearFuture = pool.submit(Callable {
                clearStarted.countDown()
                blockingPrefs.clearSession()
                Unit
            })
            assertTrue(clearStarted.await(5, TimeUnit.SECONDS))
            Thread.sleep(200)
            blockingCipher.releaseEncrypt.countDown()
            assertEquals("legacy-A", readFuture.get(5, TimeUnit.SECONDS))
            clearFuture.get(5, TimeUnit.SECONDS)

            assertNull("clearSession 不得被旧迁移写回的 A 复活", blockingPrefs.token)
            assertFalse(fake.data.containsKey("auth.token"))
            assertFalse(fake.data.containsKey("auth.user"))
            assertTrue(blockingPrefs.readSearchHistory(json).isEmpty())
            assertFalse(fake.data.containsKey("notify.last_unread"))
            assertNoPlaintextAnywhere("legacy-A")

            // 清理完成后新的写入不能被旧迁移/旧清理误删
            blockingPrefs.saveSession("token-B", BOB, json)
            assertEquals("token-B", blockingPrefs.token)
            assertEquals("Bob", blockingPrefs.readUser(json)?.displayName)
        } finally {
            blockingCipher.releaseEncrypt.countDown()
            pool.shutdownNow()
        }
    }
}
