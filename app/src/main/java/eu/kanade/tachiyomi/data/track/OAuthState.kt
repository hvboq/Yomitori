package eu.kanade.tachiyomi.data.track

import kotlinx.coroutines.CancellationException
import logcat.LogPriority
import tachiyomi.core.common.util.system.logcat
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

internal class OAuthState(
    private val random: SecureRandom = SecureRandom(),
) {
    private val lock = Any()
    private var pendingState: String? = null

    fun issue(): String {
        val bytes = ByteArray(STATE_BYTE_LENGTH)
        random.nextBytes(bytes)
        val state = Base64.getUrlEncoder()
            .withoutPadding()
            .encodeToString(bytes)
        synchronized(lock) {
            pendingState = state
        }
        return state
    }

    /**
     * Verifies and consumes a pending one-time OAuth state.
     * Mismatched or missing candidates return false without clearing an in-flight state.
     */
    fun consume(candidate: String?): Boolean {
        if (candidate.isNullOrEmpty()) return false
        synchronized(lock) {
            val expected = pendingState ?: return false
            val matches = MessageDigest.isEqual(
                expected.toByteArray(Charsets.UTF_8),
                candidate.toByteArray(Charsets.UTF_8),
            )
            if (matches) {
                pendingState = null
            }
            return matches
        }
    }

    fun clear() {
        synchronized(lock) {
            pendingState = null
        }
    }

    companion object {
        private const val STATE_BYTE_LENGTH = 32
    }
}

internal class PkceVerifierStore {
    private val lock = Any()
    private var pendingVerifier: String? = null

    fun store(verifier: String) {
        synchronized(lock) {
            pendingVerifier = verifier
        }
    }

    fun consume(): String? = synchronized(lock) {
        val current = pendingVerifier
        pendingVerifier = null
        current
    }

    fun clear() {
        synchronized(lock) {
            pendingVerifier = null
        }
    }
}

internal suspend fun <O, U> executeOAuthLogin(
    trackerName: String,
    authenticate: suspend () -> Pair<O, U>,
    commit: (O, U) -> Unit,
): Boolean {
    return try {
        val (oauth, user) = authenticate()
        commit(oauth, user)
        true
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        OAuthState.logcat(LogPriority.ERROR, e) { "Failed to log in to $trackerName" }
        false
    }
}
