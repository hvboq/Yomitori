package eu.kanade.tachiyomi.data.track.myanimelist

import eu.kanade.tachiyomi.data.track.myanimelist.dto.MALOAuth
import eu.kanade.tachiyomi.network.parseAs
import kotlinx.serialization.json.Json
import okhttp3.Interceptor
import okhttp3.Response
import uy.kohesive.injekt.injectLazy
import java.io.IOException

class MyAnimeListInterceptor(private val myanimelist: MyAnimeList) : Interceptor {

    private val json: Json by injectLazy()
    private val refreshLock = Any()

    @Volatile
    private var oauth: MALOAuth? = myanimelist.loadOAuth()
    private val tokenExpired get() = myanimelist.getIfAuthExpired()

    override fun intercept(chain: Interceptor.Chain): Response {
        if (tokenExpired) {
            throw MALTokenExpired()
        }
        val originalRequest = chain.request()

        var currentOAuth = oauth
        if (currentOAuth?.isExpired() == true) {
            currentOAuth = refreshToken(chain)
        }

        if (currentOAuth == null) {
            throw IOException("MAL: User is not authenticated")
        }

        // Add the authorization header to the original request
        val authRequest = originalRequest.newBuilder()
            .addHeader("Authorization", "Bearer ${currentOAuth.accessToken}")
            // TODO(antsy): Add back custom user agent when they stop blocking us for no apparent reason
            // .header("User-Agent", "Yakuyomi v${BuildConfig.VERSION_NAME} (${BuildConfig.APPLICATION_ID})")
            .build()

        val response = chain.proceed(authRequest)
        if (response.code == 401) {
            response.close()
            val refreshedOAuth = refreshToken(chain, failedAccessToken = currentOAuth.accessToken)
            val retryRequest = originalRequest.newBuilder()
                .addHeader("Authorization", "Bearer ${refreshedOAuth.accessToken}")
                .build()
            return chain.proceed(retryRequest)
        }
        return response
    }

    /**
     * Called when the user authenticates with MyAnimeList for the first time. Sets the refresh token
     * and the oauth object.
     */
    fun setAuth(oauth: MALOAuth?) {
        synchronized(refreshLock) {
            this.oauth = oauth
            myanimelist.saveOAuth(oauth)
        }
    }

    private fun refreshToken(chain: Interceptor.Chain, failedAccessToken: String? = null): MALOAuth =
        synchronized(refreshLock) {
            if (tokenExpired) throw MALTokenExpired()
            val current = oauth ?: throw IOException("MAL: User is not authenticated")
            if (failedAccessToken == null && !current.isExpired()) {
                return@synchronized current
            }
            if (failedAccessToken != null && current.accessToken != failedAccessToken && !current.isExpired()) {
                return@synchronized current
            }

            val response = try {
                chain.proceed(MyAnimeListApi.refreshTokenRequest(current))
            } catch (_: Throwable) {
                throw MALTokenRefreshFailed()
            }

            return response.use { res ->
                if (res.code == 401) {
                    myanimelist.setAuthExpired()
                    throw MALTokenExpired()
                }

                runCatching {
                    if (res.isSuccessful) {
                        with(json) { res.parseAs<MALOAuth>() }
                    } else {
                        null
                    }
                }
                    .getOrNull()
                    ?.also {
                        this.oauth = it
                        myanimelist.saveOAuth(it)
                    }
                    ?: throw MALTokenRefreshFailed()
            }
        }
}

class MALTitleNotApproved : IOException("MAL: This title can't be added because it is waiting for approval.")
class MALTokenRefreshFailed : IOException("MAL: Failed to refresh account token")
class MALTokenExpired : IOException("MAL: Login has expired")
