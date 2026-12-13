package tachiyomi.core.common.preference

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

class EncryptedStringPreferenceTest {

    @Test
    fun `edits made during legacy encryption survive migration`() {
        for (replacement in listOf("replacement", "", null)) {
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val base = ToggleableCrypto()
            val cipher = object : StringCrypto by base {
                override fun encrypt(plain: String): String? {
                    if (plain == "legacy") {
                        entered.countDown()
                        check(release.await(10, TimeUnit.SECONDS))
                    }
                    return base.encrypt(plain)
                }
            }
            val backing = memoryPref("encrypted")
            val legacy = memoryPref("old", "legacy")
            val pref = EncryptedStringPreference(backing, cipher, "", legacy)
            val migration = FutureTask { pref.get() }
            val edit = FutureTask {
                if (replacement == null) pref.delete() else assertTrue(pref.trySet(replacement))
            }
            Thread(migration).start()
            try {
                assertTrue(entered.await(10, TimeUnit.SECONDS))
                val writer = Thread(edit).apply { start() }
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                while (writer.state != Thread.State.BLOCKED && !edit.isDone && System.nanoTime() < deadline) {
                    Thread.yield()
                }
                assertEquals(Thread.State.BLOCKED, writer.state)
            } finally {
                release.countDown()
            }
            migration.get(10, TimeUnit.SECONDS)
            edit.get(10, TimeUnit.SECONDS)
            assertFalse(legacy.isSet())
            assertEquals(replacement != null, backing.isSet())
            assertEquals(replacement.orEmpty(), EncryptedStringPreference(backing, base, "", legacy).get())
        }
    }

    private class ToggleableCrypto(var failEncrypt: Boolean = false, var throwOnEncrypt: Boolean = false) :
        StringCrypto {
        override fun encrypt(plain: String): String? {
            if (plain.isEmpty()) return ""
            if (throwOnEncrypt) throw IllegalStateException("Keystore error")
            if (failEncrypt) return null
            return "enc:$plain"
        }

        override fun decrypt(encrypted: String): String? =
            encrypted.takeIf { it.startsWith("enc:") }?.removePrefix("enc:")
    }

    private fun memoryPref(key: String, initial: String? = null) =
        InMemoryPreferenceStore.InMemoryPreference(key, initial, "")

    @Test
    fun `trySet returns false and preserves existing ciphertext when encryption returns null`() {
        val backing = memoryPref("translation_api_key_enc")
        val crypto = ToggleableCrypto(failEncrypt = false)
        val pref = EncryptedStringPreference(backing, crypto, "")

        assertTrue(pref.trySet("original-secret"))
        assertEquals("enc:original-secret", backing.get())

        crypto.failEncrypt = true
        assertFalse(pref.trySet("new-secret"))
        assertEquals("enc:original-secret", backing.get())
        assertEquals("original-secret", pref.get())
    }

    @Test
    fun `trySet returns false and preserves existing ciphertext when encryption throws`() {
        val backing = memoryPref("translation_api_key_enc")
        val crypto = ToggleableCrypto(failEncrypt = false)
        val pref = EncryptedStringPreference(backing, crypto, "")

        assertTrue(pref.trySet("original-secret"))

        crypto.throwOnEncrypt = true
        assertFalse(pref.trySet("new-secret"))
        assertEquals("enc:original-secret", backing.get())
        assertEquals("original-secret", pref.get())
    }

    @Test
    fun `set throws instead of storing plaintext when encryption fails`() {
        val backing = memoryPref("translation_api_key_enc")
        val crypto = ToggleableCrypto(failEncrypt = true)
        val pref = EncryptedStringPreference(backing, crypto, "")

        assertThrows(IllegalStateException::class.java) {
            pref.set("sensitive-secret")
        }
        assertFalse(backing.isSet())
        assertEquals("", backing.get())
    }

    @Test
    fun `empty string clear succeeds even when encryption is failing`() {
        val backing = memoryPref("translation_api_key_enc", "enc:existing-secret")
        val legacy = memoryPref("translation_api_key", "legacy-secret")
        val crypto = ToggleableCrypto(failEncrypt = true)
        val pref = EncryptedStringPreference(backing, crypto, "", legacyPlaintext = legacy)

        assertTrue(pref.trySet(""))
        assertEquals("", backing.get())
        assertFalse(legacy.isSet())
        assertEquals("", pref.get())
    }

    @Test
    fun `legacy migration failure preserves legacy plaintext without writing plaintext to backing and retries later`() {
        val backing = memoryPref("translation_api_key_enc")
        val legacy = memoryPref("translation_api_key", "legacy-secret")
        val crypto = ToggleableCrypto(failEncrypt = true)
        val pref = EncryptedStringPreference(backing, crypto, "", legacyPlaintext = legacy)

        assertEquals("", pref.get())
        assertFalse(backing.isSet())
        assertTrue(legacy.isSet())
        assertEquals("legacy-secret", legacy.get())

        crypto.failEncrypt = false
        assertEquals("legacy-secret", pref.get())
        assertEquals("enc:legacy-secret", backing.get())
        assertFalse(legacy.isSet())
    }

    @Test
    fun `failed trySet does not delete unmigrated legacy plaintext`() {
        val backing = memoryPref("translation_api_key_enc")
        val legacy = memoryPref("translation_api_key", "legacy-secret")
        val crypto = ToggleableCrypto(failEncrypt = true)
        val pref = EncryptedStringPreference(backing, crypto, "", legacyPlaintext = legacy)

        assertFalse(pref.trySet("replacement-secret"))
        assertFalse(backing.isSet())
        assertTrue(legacy.isSet())
        assertEquals("legacy-secret", legacy.get())
    }

    @Test
    fun `successful trySet replaces unmigrated legacy plaintext`() {
        val backing = memoryPref("translation_api_key_enc")
        val legacy = memoryPref("translation_api_key", "legacy-secret")
        val crypto = ToggleableCrypto(failEncrypt = false)
        val pref = EncryptedStringPreference(backing, crypto, "", legacyPlaintext = legacy)

        assertTrue(pref.trySet("replacement-secret"))
        assertEquals("enc:replacement-secret", backing.get())
        assertFalse(legacy.isSet())
        assertEquals("replacement-secret", pref.get())
    }

    @Test
    fun `existing ciphertext removes stale legacy plaintext`() {
        val backing = memoryPref("translation_api_key_enc", "enc:current-secret")
        val legacy = memoryPref("translation_api_key", "stale-secret")
        val pref = EncryptedStringPreference(backing, ToggleableCrypto(), "", legacyPlaintext = legacy)

        assertEquals("current-secret", pref.get())
        assertFalse(legacy.isSet())
    }

    @Test
    fun `delete removes both encrypted backing and legacy plaintext`() {
        val backing = memoryPref("translation_api_key_enc", "enc:secret")
        val legacy = memoryPref("translation_api_key", "legacy-secret")
        val crypto = ToggleableCrypto(failEncrypt = true)
        val pref = EncryptedStringPreference(backing, crypto, "", legacyPlaintext = legacy)

        pref.delete()
        assertFalse(backing.isSet())
        assertFalse(legacy.isSet())
    }
}
