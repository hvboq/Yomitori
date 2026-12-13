package eu.kanade.domain.track.service

import eu.kanade.domain.track.model.AutoTrackState
import eu.kanade.tachiyomi.data.track.Tracker
import eu.kanade.tachiyomi.data.track.anilist.Anilist
import eu.kanade.tachiyomi.data.track.mangabaka.MangaBaka
import tachiyomi.core.common.preference.EncryptedStringPreference
import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.preference.PreferenceStore
import tachiyomi.core.common.preference.StringCrypto
import tachiyomi.core.common.preference.getEnum

class TrackPreferences @JvmOverloads constructor(
    private val preferenceStore: PreferenceStore,
    crypto: StringCrypto? = null,
) {

    private val cipher: StringCrypto = crypto ?: IdentityCrypto
    private val passwordCache = HashMap<Long, EncryptedStringPreference>()
    private val tokenCache = HashMap<Long, EncryptedStringPreference>()

    fun trackUsername(tracker: Tracker) = preferenceStore.getString(
        Preference.privateKey("pref_mangasync_username_${tracker.id}"),
        "",
    )

    fun trackDisplayUsername(tracker: Tracker) = preferenceStore.getString(
        Preference.privateKey("pref_mangasync_displayname_${tracker.id}"),
        "",
    )

    @Synchronized
    fun trackPassword(tracker: Tracker): Preference<String> = passwordCache.getOrPut(tracker.id) {
        EncryptedStringPreference(
            backing = preferenceStore.getString(
                Preference.privateKey("pref_mangasync_password_enc_${tracker.id}"),
                "",
            ),
            crypto = cipher,
            defaultValue = "",
            legacyPlaintext = preferenceStore.getString(
                Preference.privateKey("pref_mangasync_password_${tracker.id}"),
                "",
            ),
        )
    }

    fun trackAuthExpired(tracker: Tracker) = preferenceStore.getBoolean(
        Preference.privateKey("pref_tracker_auth_expired_${tracker.id}"),
        false,
    )

    fun setCredentials(tracker: Tracker, username: String, password: String) {
        trackUsername(tracker).set(username)
        trackPassword(tracker).set(password)
        trackAuthExpired(tracker).set(false)
    }

    @Synchronized
    fun trackToken(tracker: Tracker): Preference<String> = tokenCache.getOrPut(tracker.id) {
        EncryptedStringPreference(
            backing = preferenceStore.getString(
                Preference.privateKey("track_token_enc_${tracker.id}"),
                "",
            ),
            crypto = cipher,
            defaultValue = "",
            legacyPlaintext = preferenceStore.getString(
                Preference.privateKey("track_token_${tracker.id}"),
                "",
            ),
        )
    }

    val anilistScoreType: Preference<String> = preferenceStore.getString("anilist_score_type", Anilist.POINT_10)

    val mangabakaScoreType: Preference<String> = preferenceStore.getString("mangabaka_score_type", MangaBaka.STEP_1)

    val autoUpdateTrack: Preference<Boolean> = preferenceStore.getBoolean("pref_auto_update_manga_sync_key", true)

    val autoUpdateTrackOnMarkRead: Preference<AutoTrackState> = preferenceStore.getEnum(
        "pref_auto_update_manga_on_mark_read",
        AutoTrackState.ALWAYS,
    )
}

private object IdentityCrypto : StringCrypto {
    override fun encrypt(plain: String): String = plain
    override fun decrypt(encrypted: String): String? = encrypted.ifEmpty { null }
}
