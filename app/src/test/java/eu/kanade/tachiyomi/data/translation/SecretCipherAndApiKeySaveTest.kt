package eu.kanade.tachiyomi.data.translation

import eu.kanade.presentation.more.settings.screen.ApiKeySaveResult
import eu.kanade.presentation.more.settings.screen.confirmTranslationApiKeyChange
import eu.kanade.tachiyomi.data.backup.TranslationSettingsRestoreFence
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.preference.PreferenceStore
import tachiyomi.core.common.preference.StringCrypto
import tachiyomi.domain.translation.service.TranslationPreferences

class SecretCipherAndApiKeySaveTest {

    private class TestStringPreferenceStore : PreferenceStore by InMemoryPreferenceStore() {
        private val strings = mutableMapOf<String, Preference<String>>()

        override fun getString(key: String, defaultValue: String): Preference<String> =
            strings.getOrPut(key) { InMemoryPreferenceStore.InMemoryPreference(key, null, defaultValue) }

        override fun getAll(): Map<String, *> =
            strings.filterValues { it.isSet() }.mapValues { it.value.get() }
    }

    private class ControllableCrypto(var failEncrypt: Boolean = false) : StringCrypto {
        override fun encrypt(plain: String): String? {
            if (plain.isEmpty()) return ""
            if (failEncrypt) return null
            return "enc:$plain"
        }

        override fun decrypt(encrypted: String): String? =
            encrypted.takeIf { it.startsWith("enc:") }?.removePrefix("enc:")
    }

    @Test
    fun `SecretCipher returns null instead of plaintext when AndroidKeyStore is unavailable`() {
        assertNull(SecretCipher.encrypt("sk-test-api-key"))
    }

    @Test
    fun `SecretCipher returns empty string for empty input without touching keystore`() {
        assertEquals("", SecretCipher.encrypt(""))
    }

    @Test
    fun `confirmTranslationApiKeyChange reports encryption failure without overwriting key`() {
        val store = TestStringPreferenceStore()
        val crypto = ControllableCrypto(failEncrypt = false)
        val prefs = TranslationPreferences(store, crypto)
        prefs.provider.set("custom")
        assertTrue(prefs.setApiKey("custom", "existing-key"))

        val fence = TranslationSettingsRestoreFence()
        var invalidated = 0
        crypto.failEncrypt = true

        val result = confirmTranslationApiKeyChange(
            restoreFence = fence,
            expectedRevision = fence.state.value.revision,
            targetProviderId = "custom",
            newKey = "new-key",
            prefs = prefs,
            invalidateDiscovery = { invalidated++ },
        )

        assertEquals(ApiKeySaveResult.ENCRYPTION_FAILED, result)
        assertEquals(0, invalidated)
        assertEquals("enc:existing-key", store.getString("translation_api_key_enc__custom").get())
        assertEquals("existing-key", prefs.activeApiKey())
    }

    @Test
    fun `confirmTranslationApiKeyChange allows clearing key with empty string even when encryption fails`() {
        val store = TestStringPreferenceStore()
        val crypto = ControllableCrypto(failEncrypt = false)
        val prefs = TranslationPreferences(store, crypto)
        prefs.provider.set("custom")
        assertTrue(prefs.setApiKey("custom", "existing-key"))

        val fence = TranslationSettingsRestoreFence()
        var invalidated = 0
        crypto.failEncrypt = true

        val result = confirmTranslationApiKeyChange(
            restoreFence = fence,
            expectedRevision = fence.state.value.revision,
            targetProviderId = "custom",
            newKey = "",
            prefs = prefs,
            invalidateDiscovery = { invalidated++ },
        )

        assertEquals(ApiKeySaveResult.SAVED, result)
        assertEquals(1, invalidated)
        assertEquals("", prefs.activeApiKey())
    }

    @Test
    fun `confirmTranslationApiKeyChange rejects save while restore lease is active`() {
        val store = TestStringPreferenceStore()
        val crypto = ControllableCrypto(failEncrypt = false)
        val prefs = TranslationPreferences(store, crypto)
        prefs.provider.set("openai")

        val fence = TranslationSettingsRestoreFence()
        val revisionBefore = fence.state.value.revision
        var invalidated = 0

        fence.beginRestore().use {
            val result = confirmTranslationApiKeyChange(
                restoreFence = fence,
                expectedRevision = revisionBefore,
                targetProviderId = "openai",
                newKey = "new-key",
                prefs = prefs,
                invalidateDiscovery = { invalidated++ },
            )
            assertEquals(ApiKeySaveResult.STALE_OR_RESTORING, result)
        }

        assertEquals(0, invalidated)
        assertFalse(store.getString("translation_api_key_enc__openai").isSet())
    }

    @Test
    fun `deepseek legacy plaintext is preserved when setApiKey fails encryption`() {
        val store = TestStringPreferenceStore()
        store.getString("translation_api_key").set("legacy-deepseek-key")
        val crypto = ControllableCrypto(failEncrypt = true)
        val prefs = TranslationPreferences(store, crypto)
        prefs.provider.set("deepseek")

        assertFalse(prefs.setApiKey("deepseek", "new-deepseek-key"))
        assertFalse(store.getString("translation_api_key_enc").isSet())
        assertEquals("legacy-deepseek-key", store.getString("translation_api_key").get())
    }
}
