package eu.kanade.tachiyomi.data.backup

import eu.kanade.tachiyomi.data.backup.models.BackupPreference
import eu.kanade.tachiyomi.data.backup.models.StringPreferenceValue
import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.preference.PreferenceStore
import java.util.Locale

/** Matches ConfigurableSource.preferenceKey without requiring the source to be installed. */
internal object SourcePreferenceBackupPolicy {
    private val NON_ALNUM_REGEX = Regex("[^a-z0-9]+")
    private val CAMEL_BOUNDARY_REGEX = Regex("(?<=[a-z0-9])(?=[A-Z])|(?<=[A-Z])(?=[A-Z][a-z])")

    private val SENSITIVE_EXACT_COMPACT = setOf(
        "apikey",
        "password",
        "passwd",
        "pass",
        "secret",
        "clientsecret",
        "token",
        "accesstoken",
        "refreshtoken",
        "idtoken",
        "authtoken",
        "apitoken",
        "jwt",
        "jwttoken",
        "cookie",
        "cookies",
        "authorization",
        "authheader",
        "basicauth",
        "bearer",
    )

    private val SENSITIVE_TOKEN_WORDS = setOf(
        "apikey",
        "password",
        "passwd",
        "secret",
        "token",
        "jwt",
        "cookie",
        "cookies",
        "authorization",
        "bearer",
    )

    private val SENSITIVE_TOKEN_SUFFIXES = setOf(
        "apikey",
        "password",
        "secret",
        "token",
    )

    private val ENDPOINT_EXACT_COMPACT = setOf(
        "apiurl",
        "baseurl",
        "serverurl",
        "hosturl",
        "endpoint",
        "endpointurl",
        "serveraddress",
        "url",
        "host",
        "domain",
        "address",
    )

    private val ENDPOINT_LAST_TOKENS = setOf(
        "url",
        "endpoint",
        "host",
    )

    fun isValidSourceKey(key: String): Boolean {
        // A canonical signed Long has at most 20 characters, including its optional minus sign.
        if (key.length !in 8..27 || !key.startsWith("source_")) return false
        val id = key.substring(7)
        return id.toLongOrNull()?.toString() == id
    }

    fun isSensitiveSourcePrefKey(key: String): Boolean {
        if (Preference.isPrivate(key)) return true
        val rawTokens = splitRawTokens(key)
        if (rawTokens.isEmpty()) return false
        val compact = rawTokens.joinToString("")
        if (compact in SENSITIVE_EXACT_COMPACT) return true
        val camelTokens = splitCamelTokens(key)
        val allTokens = (rawTokens + camelTokens).distinct()
        if (allTokens.any { it in SENSITIVE_TOKEN_WORDS }) return true
        if (allTokens.any { token -> SENSITIVE_TOKEN_SUFFIXES.any { suffix -> token.endsWith(suffix) } }) {
            return true
        }
        return camelTokens.zipWithNext().any { (first, second) ->
            (first == "api" && second == "key") ||
                (first == "auth" && second == "header") ||
                (first == "basic" && second == "auth")
        }
    }

    fun isEndpointSourcePrefKey(key: String): Boolean {
        val rawTokens = splitRawTokens(key)
        if (rawTokens.isEmpty()) return false
        val compact = rawTokens.joinToString("")
        if (compact in ENDPOINT_EXACT_COMPACT) return true
        val camelTokens = splitCamelTokens(key)
        return rawTokens.lastOrNull() in ENDPOINT_LAST_TOKENS ||
            camelTokens.lastOrNull() in ENDPOINT_LAST_TOKENS
    }

    fun prepareSourceRestore(
        preferences: List<BackupPreference>,
        store: PreferenceStore,
        includePrivatePreferences: Boolean,
    ): List<BackupPreference> {
        val nonAppState = preferences.filterNot { Preference.isAppState(it.key) }
        if (!includePrivatePreferences) {
            return nonAppState.filterNot {
                isSensitiveSourcePrefKey(it.key) || isEndpointSourcePrefKey(it.key)
            }
        }
        val existing = store.getAll()
        val changesEndpoint = nonAppState.any { pref ->
            isEndpointSourcePrefKey(pref.key) &&
                pref.value is StringPreferenceValue &&
                pref.value.value.trim() != (existing[pref.key] as? String)?.trim().orEmpty()
        }
        if (changesEndpoint) {
            existing.forEach { (existingKey, existingValue) ->
                if (isSensitiveSourcePrefKey(existingKey)) {
                    deletePreference(store, existingKey, existingValue)
                }
            }
        }
        return nonAppState
    }

    private fun splitRawTokens(key: String): List<String> {
        val raw = key.trim().lowercase(Locale.ROOT)
        if (raw.isEmpty()) return emptyList()
        return raw.split(NON_ALNUM_REGEX).filter { it.isNotEmpty() }
    }

    private fun splitCamelTokens(key: String): List<String> {
        val trimmed = key.trim()
        if (trimmed.isEmpty()) return emptyList()
        return trimmed.replace(CAMEL_BOUNDARY_REGEX, " ")
            .lowercase(Locale.ROOT)
            .split(NON_ALNUM_REGEX)
            .filter { it.isNotEmpty() }
    }

    private fun deletePreference(store: PreferenceStore, key: String, value: Any?) {
        when (value) {
            is String -> store.getString(key).delete()
            is Boolean -> store.getBoolean(key).delete()
            is Int -> store.getInt(key).delete()
            is Long -> store.getLong(key).delete()
            is Float -> store.getFloat(key).delete()
            is Set<*> -> store.getStringSet(key).delete()
            else -> Unit
        }
    }
}
