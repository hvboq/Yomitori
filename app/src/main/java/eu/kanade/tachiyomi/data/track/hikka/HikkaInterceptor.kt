package eu.kanade.tachiyomi.data.track.hikka

import eu.kanade.tachiyomi.data.track.hikka.dto.HKAuthTokenInfo
import eu.kanade.tachiyomi.data.track.hikka.dto.HKOAuth
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.Response
import uy.kohesive.injekt.injectLazy
import java.io.IOException

class HikkaInterceptor(private val hikka: Hikka) : Interceptor {
    private val json: Json by injectLazy()
    private var oauth: HKOAuth? = hikka.loadOAuth()

    override fun intercept(chain: Interceptor.Chain): Response {
        val originalRequest = chain.request()
        if (!isAllowedHikkaApiUrl(originalRequest.url)) {
            return chain.proceed(originalRequest.newBuilder().removeHeader("auth").build())
        }

        val currAuth = oauth ?: throw IOException("Hikka: You are not authorized")

        if (currAuth.isExpired()) {
            val refreshTokenResponse = chain.proceed(HikkaApi.refreshTokenRequest(currAuth.accessToken))
            if (!refreshTokenResponse.isSuccessful) {
                refreshTokenResponse.close()
                hikka.logout()
                throw IOException("Hikka: The token is expired")
            } else {
                refreshTokenResponse.close()
            }

            chain.proceed(HikkaApi.authTokenInfo(currAuth.accessToken)).use { authTokenInfoResponse ->
                if (!authTokenInfoResponse.isSuccessful) {
                    throw IOException("Hikka: Auth token info failed")
                }

                val authTokenInfo = json.decodeFromString<HKAuthTokenInfo>(authTokenInfoResponse.body.string())
                setAuth(HKOAuth(currAuth.accessToken, authTokenInfo.expiration, authTokenInfo.created))
            }
        }

        val authRequest = originalRequest.newBuilder()
            .header("auth", currAuth.accessToken)
            .header("accept", "application/json")
            .build()

        return chain.proceed(authRequest)
    }

    fun setAuth(oauth: HKOAuth?) {
        this.oauth = oauth
        hikka.saveOAuth(oauth)
    }

    companion object {
        internal fun isAllowedHikkaApiUrl(url: HttpUrl): Boolean {
            return url.isHttps && url.host.equals("api.hikka.io", ignoreCase = true)
        }
    }
}
