package eu.kanade.tachiyomi.ui.setting.track

import eu.kanade.tachiyomi.data.track.OAuthState
import eu.kanade.tachiyomi.data.track.PkceVerifierStore
import eu.kanade.tachiyomi.data.track.TrackerManager
import eu.kanade.tachiyomi.data.track.anilist.AnilistApi
import eu.kanade.tachiyomi.data.track.bangumi.BangumiApi
import eu.kanade.tachiyomi.data.track.executeOAuthLogin
import eu.kanade.tachiyomi.data.track.hikka.HikkaApi
import eu.kanade.tachiyomi.data.track.mangabaka.MangaBakaApi
import eu.kanade.tachiyomi.data.track.myanimelist.MyAnimeListApi
import eu.kanade.tachiyomi.data.track.shikimori.ShikimoriApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.io.IOException
import java.net.URLDecoder

class TrackOAuthCallbackTest {

    @BeforeEach
    @AfterEach
    fun clearPendingOAuthStates() {
        AnilistApi.clearPendingOAuthState()
        MyAnimeListApi.clearPendingAuthState()
        MangaBakaApi.clearPendingAuthState()
        BangumiApi.clearPendingOAuthState()
        ShikimoriApi.clearPendingOAuthState()
        HikkaApi.clearPendingLogin()
    }

    private fun decode(value: String): String = URLDecoder.decode(value, Charsets.UTF_8.name())

    private fun callbacksRig(
        availableTrackers: Set<Long> = emptySet(),
    ): Pair<TrackOAuthCallbacks, MutableList<String>> {
        val events = mutableListOf<String>()
        val callbacks = TrackOAuthCallbacks(
            isAvailable = { it in availableTrackers },
            consumeAniListState = AnilistApi::consumePendingOAuthState,
            loginAniList = { events += "anilist:login:$it" },
            consumeMangaBakaState = MangaBakaApi::consumePendingOAuthState,
            clearMangaBakaPendingAuth = {
                MangaBakaApi.clearPendingAuthState()
                events += "mangabaka:clear"
            },
            loginMangaBaka = { events += "mangabaka:login:$it" },
            consumeMyAnimeListState = MyAnimeListApi::consumePendingOAuthState,
            clearMyAnimeListPendingAuth = {
                MyAnimeListApi.clearPendingAuthState()
                events += "myanimelist:clear"
            },
            loginMyAnimeList = { events += "myanimelist:login:$it" },
            consumeBangumiState = BangumiApi::consumePendingOAuthState,
            loginBangumi = { events += "bangumi:login:$it" },
            consumeShikimoriState = ShikimoriApi::consumePendingOAuthState,
            loginShikimori = { events += "shikimori:login:$it" },
            consumeHikkaPendingLogin = HikkaApi::consumePendingLogin,
            loginHikka = { events += "hikka:login:$it" },
        )
        return callbacks to events
    }

    @Test
    fun `OAuthState issues unique random states, consumes once, and rejects null empty mismatch and replay`() {
        val oauthState = OAuthState()
        assertFalse(oauthState.consume(null))
        assertFalse(oauthState.consume(""))
        assertFalse(oauthState.consume("unsolicited"))

        val first = oauthState.issue()
        val second = oauthState.issue()
        assertNotEquals(first, second)
        assertTrue(first.length >= 32)
        assertTrue(second.length >= 32)

        // Mismatch must not consume the active state.
        assertFalse(oauthState.consume(first))
        assertFalse(oauthState.consume(""))
        assertFalse(oauthState.consume(null))

        assertTrue(oauthState.consume(second))
        assertFalse(oauthState.consume(second))
    }

    @Test
    fun `PkceVerifierStore consumes stored verifier once and clears on abort`() {
        val store = PkceVerifierStore()
        assertNull(store.consume())

        store.store("verifier-1")
        assertEquals("verifier-1", store.consume())
        assertNull(store.consume())

        store.store("verifier-2")
        store.clear()
        assertNull(store.consume())
    }

    @Test
    fun `executeOAuthLogin preserves existing credentials on failure and rethrows cancellation`() = runTest {
        var committed = false
        val failed = executeOAuthLogin(
            trackerName = "AniList",
            authenticate = { throw IOException("network error") },
            commit = { _: String, _: String -> committed = true },
        )
        assertFalse(failed)
        assertFalse(committed)

        val succeeded = executeOAuthLogin(
            trackerName = "AniList",
            authenticate = { "token" to "user" },
            commit = { token, user ->
                assertEquals("token", token)
                assertEquals("user", user)
                committed = true
            },
        )
        assertTrue(succeeded)
        assertTrue(committed)

        var cancellationThrown = false
        try {
            executeOAuthLogin(
                trackerName = "AniList",
                authenticate = { throw CancellationException("cancelled") },
                commit = { _: String, _: String -> },
            )
        } catch (_: CancellationException) {
            cancellationThrown = true
        }
        assertTrue(cancellationThrown)
    }

    @Test
    fun `AniList callback rejects missing empty mismatched and replayed states and accepts valid one-time state`() =
        runTest {
            val (callbacks, events) = callbacksRig()

            // Before login starts: unsolicited token, missing token, and empty state must all be ignored.
            for (fragment in listOf("access_token=attacker", "", "access_token=attacker&state=")) {
                val params = TrackLoginActivity.parseCallbackParameters(null, fragment, ::decode)
                TrackLoginActivity.dispatchTrackOAuthCallback("anilist-auth", params, callbacks)
            }
            assertTrue(events.isEmpty())

            val state = AnilistApi.authUrlParameters()["state"]
            assertNotNull(state)

            // Mismatched state is rejected without consuming pending state.
            val wrongParams = TrackLoginActivity.parseCallbackParameters(
                null,
                "access_token=attacker&state=wrong-state",
                ::decode,
            )
            TrackLoginActivity.dispatchTrackOAuthCallback("anilist-auth", wrongParams, callbacks)
            assertTrue(events.isEmpty())

            // Valid callback succeeds once.
            val validParams = TrackLoginActivity.parseCallbackParameters(
                null,
                "access_token=real-token&state=$state",
                ::decode,
            )
            TrackLoginActivity.dispatchTrackOAuthCallback("anilist-auth", validParams, callbacks)
            assertEquals(listOf("anilist:login:real-token"), events)

            // Replayed callback with same state is rejected.
            TrackLoginActivity.dispatchTrackOAuthCallback("anilist-auth", validParams, callbacks)
            assertEquals(listOf("anilist:login:real-token"), events)
        }

    @Test
    fun `MangaBaka callback rejects code-less forged state and empty state before initiation`() = runTest {
        val (callbacks, events) = callbacksRig()

        // Previously bypassed verifyOAuthState when code == null or matched initial "" with state=.
        for (query in listOf("state=forged", "code=forged&state=", "code=forged")) {
            val params = TrackLoginActivity.parseCallbackParameters(query, null, ::decode)
            TrackLoginActivity.dispatchTrackOAuthCallback("mangabaka-auth", params, callbacks)
        }
        assertTrue(events.isEmpty())

        val authParams = MangaBakaApi.authUrlParameters()
        val state = authParams["state"]
        assertNotNull(state)
        assertNotNull(authParams["code_challenge"])

        // Aborted callback (valid state, missing code) clears PKCE verifier without login or logout.
        val abortedParams = TrackLoginActivity.parseCallbackParameters("state=$state", null, ::decode)
        TrackLoginActivity.dispatchTrackOAuthCallback("mangabaka-auth", abortedParams, callbacks)
        assertEquals(listOf("mangabaka:clear"), events)
        assertNull(MangaBakaApi.consumePendingCodeVerifier())

        // Fresh login accepts valid code + state once and rejects replay.
        val secondState = MangaBakaApi.authUrlParameters()["state"]
        val validParams = TrackLoginActivity.parseCallbackParameters("code=mb-code&state=$secondState", null, ::decode)
        TrackLoginActivity.dispatchTrackOAuthCallback("mangabaka-auth", validParams, callbacks)
        TrackLoginActivity.dispatchTrackOAuthCallback("mangabaka-auth", validParams, callbacks)
        assertEquals(listOf("mangabaka:clear", "mangabaka:login:mb-code"), events)
        assertNotNull(MangaBakaApi.consumePendingCodeVerifier())
        assertNull(MangaBakaApi.consumePendingCodeVerifier())
    }

    @Test
    fun `MyAnimeList callback requires one-time state and ignores missing or mismatched callbacks`() = runTest {
        val (callbacks, events) = callbacksRig()

        for (query in listOf("", "code=forged", "code=forged&state=", "state=forged")) {
            val params = TrackLoginActivity.parseCallbackParameters(query, null, ::decode)
            TrackLoginActivity.dispatchTrackOAuthCallback("myanimelist-auth", params, callbacks)
        }
        assertTrue(events.isEmpty())

        val authParams = MyAnimeListApi.authUrlParameters()
        val state = authParams["state"]
        assertNotNull(state)
        assertNotNull(authParams["code_challenge"])

        val mismatch = TrackLoginActivity.parseCallbackParameters("code=mal-code&state=wrong", null, ::decode)
        TrackLoginActivity.dispatchTrackOAuthCallback("myanimelist-auth", mismatch, callbacks)
        assertTrue(events.isEmpty())

        val valid = TrackLoginActivity.parseCallbackParameters("code=mal-code&state=$state", null, ::decode)
        TrackLoginActivity.dispatchTrackOAuthCallback("myanimelist-auth", valid, callbacks)
        TrackLoginActivity.dispatchTrackOAuthCallback("myanimelist-auth", valid, callbacks)
        assertEquals(listOf("myanimelist:login:mal-code"), events)
        assertNotNull(MyAnimeListApi.consumePendingCodeVerifier())
        assertNull(MyAnimeListApi.consumePendingCodeVerifier())
    }

    @Test
    fun `Bangumi and Shikimori enforce availability gate and one-time state without inventing PKCE`() = runTest {
        val bangumiParams = BangumiApi.authUrlParameters()
        val shikimoriParams = ShikimoriApi.authUrlParameters()
        val bgmState = bangumiParams["state"]
        val smState = shikimoriParams["state"]
        assertNotNull(bgmState)
        assertNotNull(smState)
        assertFalse("code_challenge" in bangumiParams)
        assertFalse("code_challenge" in shikimoriParams)

        // Unavailable trackers ignore callbacks even with valid state and do not consume pending state.
        val (unavailableCallbacks, unavailableEvents) = callbacksRig(availableTrackers = emptySet())
        TrackLoginActivity.dispatchTrackOAuthCallback(
            "bangumi-auth",
            mapOf("code" to "bgm-code", "state" to bgmState),
            unavailableCallbacks,
        )
        TrackLoginActivity.dispatchTrackOAuthCallback(
            "shikimori-auth",
            mapOf("code" to "sm-code", "state" to smState),
            unavailableCallbacks,
        )
        assertTrue(unavailableEvents.isEmpty())

        val (availableCallbacks, availableEvents) = callbacksRig(
            availableTrackers = setOf(TrackerManager.BANGUMI, TrackerManager.SHIKIMORI),
        )
        // Missing, empty, or mismatched state must be rejected without consuming the active state.
        for (badState in listOf(null, "", "wrong-state")) {
            TrackLoginActivity.dispatchTrackOAuthCallback(
                "bangumi-auth",
                mapOf("code" to "bgm-forged", "state" to badState),
                availableCallbacks,
            )
            TrackLoginActivity.dispatchTrackOAuthCallback(
                "shikimori-auth",
                mapOf("code" to "sm-forged", "state" to badState),
                availableCallbacks,
            )
        }
        assertTrue(availableEvents.isEmpty())

        // Valid state + code logs in once; replay is rejected.
        val validBgm = mapOf("code" to "bgm-code", "state" to bgmState)
        val validSm = mapOf("code" to "sm-code", "state" to smState)
        TrackLoginActivity.dispatchTrackOAuthCallback("bangumi-auth", validBgm, availableCallbacks)
        TrackLoginActivity.dispatchTrackOAuthCallback("bangumi-auth", validBgm, availableCallbacks)
        TrackLoginActivity.dispatchTrackOAuthCallback("shikimori-auth", validSm, availableCallbacks)
        TrackLoginActivity.dispatchTrackOAuthCallback("shikimori-auth", validSm, availableCallbacks)
        assertEquals(listOf("bangumi:login:bgm-code", "shikimori:login:sm-code"), availableEvents)

        // Missing or blank code with fresh valid state consumes state without login or logout.
        val abortedBgmState = BangumiApi.authUrlParameters()["state"]
        val abortedSmState = ShikimoriApi.authUrlParameters()["state"]
        TrackLoginActivity.dispatchTrackOAuthCallback(
            "bangumi-auth",
            mapOf("state" to abortedBgmState),
            availableCallbacks,
        )
        TrackLoginActivity.dispatchTrackOAuthCallback(
            "shikimori-auth",
            mapOf("code" to "  ", "state" to abortedSmState),
            availableCallbacks,
        )
        assertEquals(listOf("bangumi:login:bgm-code", "shikimori:login:sm-code"), availableEvents)
        assertFalse(BangumiApi.consumePendingOAuthState(abortedBgmState))
        assertFalse(ShikimoriApi.consumePendingOAuthState(abortedSmState))
    }

    @Test
    fun `Hikka preserves protocol params, blocks unsolicited callbacks, and allows one-time pending login`() =
        runTest {
            val (availableCallbacks, availableEvents) = callbacksRig(availableTrackers = setOf(TrackerManager.HIKKA))

            // Unsolicited callback before authUrl() is rejected without login or logout.
            TrackLoginActivity.dispatchTrackOAuthCallback(
                "hikka-auth",
                mapOf("reference" to "unsolicited-ref"),
                availableCallbacks,
            )
            assertTrue(availableEvents.isEmpty())

            val hikkaParams = HikkaApi.authUrlParameters()
            assertEquals(setOf("reference", "scope"), hikkaParams.keys)

            // Unavailable tracker ignores callback without consuming pending login.
            val (unavailableCallbacks, unavailableEvents) = callbacksRig(availableTrackers = emptySet())
            TrackLoginActivity.dispatchTrackOAuthCallback(
                "hikka-auth",
                mapOf("reference" to "hk-ref"),
                unavailableCallbacks,
            )
            assertTrue(unavailableEvents.isEmpty())

            // A malformed callback consumes the pending window, so a later reference cannot reuse it.
            TrackLoginActivity.dispatchTrackOAuthCallback("hikka-auth", emptyMap(), availableCallbacks)
            TrackLoginActivity.dispatchTrackOAuthCallback("hikka-auth", mapOf("reference" to "  "), availableCallbacks)
            assertTrue(availableEvents.isEmpty())

            // Start again, then a valid reference consumes the pending login once; replay is rejected.
            HikkaApi.authUrlParameters()
            val validHikka = mapOf("reference" to "hk-ref")
            TrackLoginActivity.dispatchTrackOAuthCallback("hikka-auth", validHikka, availableCallbacks)
            TrackLoginActivity.dispatchTrackOAuthCallback("hikka-auth", validHikka, availableCallbacks)
            assertEquals(listOf("hikka:login:hk-ref"), availableEvents)

            HikkaApi.authUrlParametersAt(nowNanos = 0L)
            assertFalse(HikkaApi.consumePendingLoginAt(nowNanos = 10L * 60L * 1_000_000_000L + 1L))
        }

    @Test
    fun `parseCallbackParameters merges query and fragment parameters`() {
        val params = TrackLoginActivity.parseCallbackParameters(
            encodedQuery = "state=query-state",
            encodedFragment = "access_token=frag-token&token_type=Bearer",
            decode = ::decode,
        )
        assertEquals("query-state", params["state"])
        assertEquals("frag-token", params["access_token"])
        assertEquals("Bearer", params["token_type"])
    }
}
