package eu.kanade.tachiyomi.data.track.kavita

import eu.kanade.tachiyomi.BuildConfig
import okhttp3.Interceptor
import okhttp3.Response

class KavitaInterceptor(private val kavita: Kavita) : Interceptor {

    override fun intercept(chain: Interceptor.Chain): Response {
        val originalRequest = chain.request()
        if (kavita.authentications == null) {
            kavita.loadOAuth()
        }
        val jwtToken = kavita.authentications?.getTokenForRequestUrl(originalRequest.url)

        // Add the authorization header to the original request only when a token is available.
        val authRequestBuilder = originalRequest.newBuilder()
            .header("User-Agent", "Yakuyomi v${BuildConfig.VERSION_NAME} (${BuildConfig.APPLICATION_ID})")
        if (!jwtToken.isNullOrBlank()) {
            authRequestBuilder.addHeader("Authorization", "Bearer $jwtToken")
        }

        return chain.proceed(authRequestBuilder.build())
    }
}
