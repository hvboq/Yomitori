package eu.kanade.tachiyomi.ui.setting.track

import android.net.Uri
import androidx.lifecycle.lifecycleScope
import eu.kanade.tachiyomi.data.track.TrackerManager
import kotlinx.coroutines.launch
import logcat.LogPriority
import tachiyomi.core.common.util.system.logcat

class TrackLoginActivity : BaseOAuthLoginActivity() {

    override fun handleResult(uri: Uri) {
        val data = parseCallbackParameters(
            encodedQuery = uri.encodedQuery,
            encodedFragment = uri.encodedFragment,
            decode = Uri::decode,
        )

        lifecycleScope.launch {
            dispatchTrackOAuthCallback(
                host = uri.host,
                data = data,
                callbacks = TrackOAuthCallbacks(
                    isAvailable = trackerManager::isAvailable,
                    consumeAniListState = trackerManager.aniList::consumeOAuthState,
                    loginAniList = { trackerManager.aniList.login(it) },
                    consumeMangaBakaState = trackerManager.mangaBaka::consumeOAuthState,
                    clearMangaBakaPendingAuth = trackerManager.mangaBaka::clearPendingAuth,
                    loginMangaBaka = { trackerManager.mangaBaka.login(it) },
                    consumeMyAnimeListState = trackerManager.myAnimeList::consumeOAuthState,
                    clearMyAnimeListPendingAuth = trackerManager.myAnimeList::clearPendingAuth,
                    loginMyAnimeList = { trackerManager.myAnimeList.login(it) },
                    consumeBangumiState = trackerManager.bangumi::consumeOAuthState,
                    loginBangumi = { trackerManager.bangumi.login(it) },
                    consumeShikimoriState = trackerManager.shikimori::consumeOAuthState,
                    loginShikimori = { trackerManager.shikimori.login(it) },
                    consumeHikkaPendingLogin = trackerManager.hikka::consumePendingLogin,
                    loginHikka = { trackerManager.hikka.login(it) },
                ),
            )
            returnToSettings()
        }
    }

    companion object {
        internal fun parseCallbackParameters(
            encodedQuery: String?,
            encodedFragment: String?,
            decode: (String) -> String,
        ): Map<String, String?> {
            val result = LinkedHashMap<String, String?>()
            fun parseInto(raw: String?) {
                if (raw.isNullOrBlank()) return
                raw.split("&")
                    .filter { it.isNotBlank() }
                    .forEach { entry ->
                        val parts = entry.split("=", limit = 2)
                        val key = decode(parts[0])
                        val value = parts.getOrNull(1)?.let(decode)
                        result[key] = value
                    }
            }
            parseInto(encodedQuery)
            parseInto(encodedFragment)
            return result
        }

        internal suspend fun dispatchTrackOAuthCallback(
            host: String?,
            data: Map<String, String?>,
            callbacks: TrackOAuthCallbacks,
        ) {
            when (host) {
                "anilist-auth" -> handleStateProtectedCallback(
                    providerName = "AniList",
                    credential = data["access_token"],
                    state = data["state"],
                    consumeState = callbacks.consumeAniListState,
                    login = callbacks.loginAniList,
                )
                "mangabaka-auth" -> handleStateProtectedCallback(
                    providerName = "MangaBaka",
                    credential = data["code"],
                    state = data["state"],
                    consumeState = callbacks.consumeMangaBakaState,
                    onAborted = callbacks.clearMangaBakaPendingAuth,
                    login = callbacks.loginMangaBaka,
                )
                "myanimelist-auth" -> handleStateProtectedCallback(
                    providerName = "MyAnimeList",
                    credential = data["code"],
                    state = data["state"],
                    consumeState = callbacks.consumeMyAnimeListState,
                    onAborted = callbacks.clearMyAnimeListPendingAuth,
                    login = callbacks.loginMyAnimeList,
                )
                "bangumi-auth" -> {
                    if (!callbacks.isAvailable(TrackerManager.BANGUMI)) return
                    handleStateProtectedCallback(
                        providerName = "Bangumi",
                        credential = data["code"],
                        state = data["state"],
                        consumeState = callbacks.consumeBangumiState,
                        login = callbacks.loginBangumi,
                    )
                }
                "shikimori-auth" -> {
                    if (!callbacks.isAvailable(TrackerManager.SHIKIMORI)) return
                    handleStateProtectedCallback(
                        providerName = "Shikimori",
                        credential = data["code"],
                        state = data["state"],
                        consumeState = callbacks.consumeShikimoriState,
                        login = callbacks.loginShikimori,
                    )
                }
                "hikka-auth" -> handlePendingLoginCallback(
                    providerName = "Hikka",
                    isAvailable = callbacks.isAvailable(TrackerManager.HIKKA),
                    credential = data["reference"],
                    consumePendingLogin = callbacks.consumeHikkaPendingLogin,
                    login = callbacks.loginHikka,
                )
            }
        }

        private suspend fun handleStateProtectedCallback(
            providerName: String,
            credential: String?,
            state: String?,
            consumeState: (String?) -> Boolean,
            onAborted: () -> Unit = {},
            login: suspend (String) -> Unit,
        ) {
            if (!consumeState(state)) {
                logcat(LogPriority.WARN) { "Rejected $providerName OAuth callback with missing or invalid state" }
                return
            }
            if (credential.isNullOrBlank()) {
                onAborted()
                logcat(LogPriority.WARN) { "Ignored $providerName OAuth callback without credential" }
                return
            }
            login(credential)
        }

        private suspend fun handlePendingLoginCallback(
            providerName: String,
            isAvailable: Boolean,
            credential: String?,
            consumePendingLogin: () -> Boolean,
            login: suspend (String) -> Unit,
        ) {
            if (!isAvailable) return
            if (!consumePendingLogin()) {
                logcat(LogPriority.WARN) { "Rejected unsolicited or expired $providerName OAuth callback" }
                return
            }
            if (credential.isNullOrBlank()) {
                logcat(LogPriority.WARN) { "Ignored $providerName OAuth callback without credential" }
                return
            }
            login(credential)
        }
    }
}

internal class TrackOAuthCallbacks(
    val isAvailable: (Long) -> Boolean,
    val consumeAniListState: (String?) -> Boolean,
    val loginAniList: suspend (String) -> Unit,
    val consumeMangaBakaState: (String?) -> Boolean,
    val clearMangaBakaPendingAuth: () -> Unit = {},
    val loginMangaBaka: suspend (String) -> Unit,
    val consumeMyAnimeListState: (String?) -> Boolean,
    val clearMyAnimeListPendingAuth: () -> Unit = {},
    val loginMyAnimeList: suspend (String) -> Unit,
    val consumeBangumiState: (String?) -> Boolean,
    val loginBangumi: suspend (String) -> Unit,
    val consumeShikimoriState: (String?) -> Boolean,
    val loginShikimori: suspend (String) -> Unit,
    val consumeHikkaPendingLogin: () -> Boolean,
    val loginHikka: suspend (String) -> Unit,
)
