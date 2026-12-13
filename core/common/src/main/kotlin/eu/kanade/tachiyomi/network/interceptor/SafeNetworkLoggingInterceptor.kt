package eu.kanade.tachiyomi.network.interceptor

import android.util.Log
import eu.kanade.tachiyomi.network.sanitizeUrlForLog
import okhttp3.Interceptor
import okhttp3.Response
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Allowlist-only network logger that respects [isEnabled] dynamically per call.
 *
 * Never logs request headers, bodies, URL userinfo/query/fragment, Set-Cookie,
 * Location, authentication challenges, or non-allowlisted response headers.
 */
class SafeNetworkLoggingInterceptor(
    private val isEnabled: () -> Boolean,
    private val log: (String) -> Unit = { message ->
        Log.i(TAG, message)
    },
) : Interceptor {

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        if (!isEnabled()) {
            return chain.proceed(request)
        }

        val safeRequestUrl = sanitizeUrlForLog(request.url)
        val protocolSuffix = chain.connection()?.protocol()?.let { " $it" }.orEmpty()
        val requestBodyLength = request.body?.let { body ->
            runCatching { body.contentLength() }.getOrDefault(-1L)
        }
        val requestBodyInfo = if (requestBodyLength != null && requestBodyLength >= 0L) {
            " ($requestBodyLength-byte body)"
        } else {
            ""
        }

        log("--> ${request.method} $safeRequestUrl$protocolSuffix$requestBodyInfo")

        val startNs = System.nanoTime()
        val response = try {
            chain.proceed(request)
        } catch (e: Exception) {
            val tookMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs)
            val errorType = e::class.java.simpleName.ifEmpty { "Exception" }
            log("<-- HTTP FAILED ($errorType) ${request.method} $safeRequestUrl (${tookMs}ms)")
            throw e
        }

        val tookMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs)
        val contentLength = response.body.contentLength()
        val bodySize = if (contentLength >= 0L) "$contentLength-byte body" else "unknown-length body"
        val safeResponseUrl = sanitizeUrlForLog(response.request.url)
        log("<-- ${response.code} $safeResponseUrl (${tookMs}ms, $bodySize)")

        val responseHeaders = response.headers
        for (i in 0 until responseHeaders.size) {
            val name = responseHeaders.name(i)
            if (name.lowercase(Locale.US) in ALLOWED_RESPONSE_HEADERS) {
                val sanitizedValue = responseHeaders.value(i)
                    .replace('\r', ' ')
                    .replace('\n', ' ')
                    .take(MAX_HEADER_VALUE_LENGTH)
                log("$name: $sanitizedValue")
            }
        }

        return response
    }

    companion object {
        private const val TAG = "OkHttp"
        private const val MAX_HEADER_VALUE_LENGTH = 200
        private val ALLOWED_RESPONSE_HEADERS = setOf(
            "content-type",
            "content-length",
            "content-encoding",
            "cache-control",
            "retry-after",
            "cf-ray",
        )
    }
}
