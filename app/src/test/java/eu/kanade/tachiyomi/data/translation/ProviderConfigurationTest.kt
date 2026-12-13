package eu.kanade.tachiyomi.data.translation

import io.kotest.matchers.shouldBe
import li.joye.yakuyomi.engine.LlmProviders
import org.junit.jupiter.api.Test
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.preference.PreferenceStore
import tachiyomi.domain.translation.service.TranslationPreferences

/** The real local preflight uses no Android Context, model files, credentials, or server requests. */
class ProviderConfigurationTest {
    private fun prefs(providerId: String, base: String, modelId: String = "neutral-model") =
        TranslationPreferences(InMemoryPreferenceStore()).apply {
            provider.set(providerId)
            apiBase.set(base)
            model.set(modelId)
        }

    @Test
    fun `custom servers accept valid HTTP and HTTPS bases without an API key`() {
        val bases = listOf(
            "https://translation.example/v1/",
            "http://127.0.0.1:8000/v1",
            "http://[::1]:8000/v1/chat/completions",
        )
        for (base in bases) {
            val preferences = prefs("custom", base)
            preferences.activeApiKey() shouldBe ""
            preferences.hasCredentials() shouldBe true
            isProviderConfigurationMissing(preferences) shouldBe false
        }
    }

    @Test
    fun `editable providers accept whitespace padded URLs matching LlmProviders trimming`() {
        for (providerId in listOf("custom", "sakura")) {
            val padded = "  https://translation.example/v1 \n"
            val preferences = prefs(providerId, padded, "neutral-model")
            LlmProviders.chatUrlOf(LlmProviders.byId(providerId), padded) shouldBe
                "https://translation.example/v1/chat/completions"
            isProviderConfigurationMissing(preferences) shouldBe false
        }
    }

    @Test
    fun `editable providers reject missing malformed and non HTTP bases before inference`() {
        for (providerId in listOf("custom", "sakura")) {
            for (base in listOf("", " \t", "not-a-url", "http://", "https:///", "ftp://translation.example/v1")) {
                isProviderConfigurationMissing(prefs(providerId, base)) shouldBe true
            }
        }
    }

    @Test
    fun `custom servers require a nonblank model when the preset has no default`() {
        for (modelId in listOf("", " ", "\t\n")) {
            isProviderConfigurationMissing(
                prefs("custom", "https://translation.example/v1", modelId),
            ) shouldBe true
        }
        isProviderConfigurationMissing(
            prefs("custom", "https://translation.example/v1", "neutral-model"),
        ) shouldBe false
    }

    @Test
    fun `Sakura keeps its preset model fallback and keyless endpoint support`() {
        LlmProviders.byId("sakura").defaultModel.isNotBlank() shouldBe true
        for (modelId in listOf("", " \t")) {
            val preferences = prefs("sakura", "http://127.0.0.1:8000/v1", modelId)
            preferences.activeApiKey() shouldBe ""
            isProviderConfigurationMissing(preferences) shouldBe false
            preferences.model.get() shouldBe modelId
        }
    }

    @Test
    fun `built in provider endpoints ignore blank editable fields`() {
        for (preset in LlmProviders.ALL.filterNot { it.baseEditable }) {
            for (base in listOf("", "not-a-url")) {
                isProviderConfigurationMissing(prefs(preset.id, base, "")) shouldBe false
            }
        }
    }

    @Test
    fun `preflight reads only provider base and model without credential access or preference writes`() {
        val spy = ProviderPreferenceSpy()
        val preferences = TranslationPreferences(spy).apply {
            provider.set("custom")
            apiBase.set("https://translation.example/v1")
            model.set("neutral-model")
        }
        // Positive controls establish the spy observes encrypted key reads and actual writes.
        preferences.activeApiKey() shouldBe ""
        spy.readKeys.any { "api_key" in it } shouldBe true
        (spy.writes > 0) shouldBe true
        spy.readKeys.clear()
        spy.writes = 0

        isProviderConfigurationMissing(preferences) shouldBe false

        spy.readKeys shouldBe listOf("translation_provider", "translation_api_base", "translation_model")
        spy.writes shouldBe 0
    }

    private class ProviderPreferenceSpy(
        private val backing: PreferenceStore = InMemoryPreferenceStore(),
    ) : PreferenceStore by backing {
        val readKeys = mutableListOf<String>()
        var writes = 0

        override fun getString(key: String, defaultValue: String): Preference<String> {
            val preference = backing.getString(key, defaultValue)
            return object : Preference<String> by preference {
                override fun get(): String {
                    readKeys += key
                    return preference.get()
                }

                override fun isSet(): Boolean {
                    readKeys += key
                    return preference.isSet()
                }

                override fun set(value: String) {
                    writes++
                    preference.set(value)
                }

                override fun delete() {
                    writes++
                    preference.delete()
                }
            }
        }
    }
}
