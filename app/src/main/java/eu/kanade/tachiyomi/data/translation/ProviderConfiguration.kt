package eu.kanade.tachiyomi.data.translation

import li.joye.yakuyomi.engine.LlmProviders
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import tachiyomi.domain.translation.service.TranslationPreferences

/**
 * Local endpoint/model prerequisites shared by readiness checks and explicit-action preflight.
 * Editable providers require an HTTP(S) base and an effective model, including a preset default.
 * This leaf does not resolve model storage, read credentials, contact the server, or validate
 * model availability.
 * Built-in endpoints ignore the editable base, and custom/Sakura servers may remain keyless.
 */
internal fun isProviderConfigurationMissing(prefs: TranslationPreferences): Boolean {
    val preset = LlmProviders.byId(prefs.provider.get())
    if (!preset.baseEditable) return false
    return prefs.apiBase.get().trim().toHttpUrlOrNull() == null ||
        prefs.model.get().ifBlank { preset.defaultModel }.isBlank()
}
