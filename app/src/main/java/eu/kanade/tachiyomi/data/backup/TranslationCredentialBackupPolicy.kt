package eu.kanade.tachiyomi.data.backup

import eu.kanade.tachiyomi.data.backup.models.BackupPreference
import eu.kanade.tachiyomi.data.backup.models.StringPreferenceValue
import tachiyomi.core.common.preference.PreferenceStore

/** Keystore-bound ciphertext is not portable; legacy plaintext must never leave this device. */
internal object TranslationCredentialBackupPolicy {
    private const val PRIVACY_ACK_KEY = "translation_privacy_ack"
    private const val TRANSLATION_ENABLED_KEY = "translation_enabled"
    private const val TRANSLATION_LIVE_KEY = "translation_live"
    private val ENDPOINT_CHANGE_RESET_KEYS = setOf(
        PRIVACY_ACK_KEY,
        TRANSLATION_ENABLED_KEY,
        TRANSLATION_LIVE_KEY,
    )
    private const val TRACK_TOKEN_PREFIX = "__PRIVATE_track_token_"
    private const val TRACK_TOKEN_ENC_PREFIX = "__PRIVATE_track_token_enc_"
    private const val TRACK_PASSWORD_PREFIX = "__PRIVATE_pref_mangasync_password_"
    private const val TRACK_PASSWORD_ENC_PREFIX = "__PRIVATE_pref_mangasync_password_enc_"

    fun isCredential(key: String): Boolean = key == "translation_api_key" ||
        key == "translation_api_key_enc" ||
        key.startsWith("translation_api_key_enc__") ||
        key.startsWith(TRACK_TOKEN_ENC_PREFIX) ||
        key.startsWith(TRACK_PASSWORD_ENC_PREFIX)

    @JvmOverloads
    fun prepareRestore(
        preferences: List<BackupPreference>,
        store: PreferenceStore,
        includePrivatePreferences: Boolean = false,
    ): List<BackupPreference> {
        val currentEndpoint = store.getString("translation_api_base").get().trim()
        val changesEndpoint = preferences.any {
            it.key == "translation_api_base" && it.value is StringPreferenceValue &&
                it.value.value.trim() != currentEndpoint
        }
        if (changesEndpoint) {
            // A restored endpoint must not receive credentials previously entrusted to another server.
            // Check every entry: restore applies duplicates in order, exposing intermediate endpoints.
            store.getString("translation_api_key_enc__custom").delete()
            store.getString("translation_api_key_enc__sakura").delete()
            store.getBoolean(PRIVACY_ACK_KEY).delete()
            store.getBoolean(TRANSLATION_ENABLED_KEY).delete()
            store.getBoolean(TRANSLATION_LIVE_KEY).delete()
        }
        if (includePrivatePreferences) {
            preferences.forEach { pref ->
                when {
                    pref.key.startsWith(TRACK_TOKEN_PREFIX) && !pref.key.startsWith(TRACK_TOKEN_ENC_PREFIX) -> {
                        val suffix = pref.key.removePrefix(TRACK_TOKEN_PREFIX)
                        store.getString("$TRACK_TOKEN_ENC_PREFIX$suffix").delete()
                    }
                    pref.key.startsWith(TRACK_PASSWORD_PREFIX) && !pref.key.startsWith(TRACK_PASSWORD_ENC_PREFIX) -> {
                        val suffix = pref.key.removePrefix(TRACK_PASSWORD_PREFIX)
                        store.getString("$TRACK_PASSWORD_ENC_PREFIX$suffix").delete()
                    }
                }
            }
        }
        return preferences.filterNot {
            isCredential(it.key) || (changesEndpoint && it.key in ENDPOINT_CHANGE_RESET_KEYS)
        }
    }
}
