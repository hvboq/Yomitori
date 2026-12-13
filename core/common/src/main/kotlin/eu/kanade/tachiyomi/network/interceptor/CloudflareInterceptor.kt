package eu.kanade.tachiyomi.network.interceptor

import android.annotation.SuppressLint
import android.content.Context
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.core.content.ContextCompat
import eu.kanade.tachiyomi.network.AndroidCookieJar
import eu.kanade.tachiyomi.network.WebViewNavigationDecision
import eu.kanade.tachiyomi.network.WebViewRequestPolicy
import eu.kanade.tachiyomi.util.system.isOutdated
import eu.kanade.tachiyomi.util.system.toast
import okhttp3.Cookie
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.Response
import org.jsoup.Jsoup
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.i18n.MR
import java.io.IOException
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean

class CloudflareInterceptor(
    private val context: Context,
    private val cookieManager: AndroidCookieJar,
    defaultUserAgentProvider: () -> String,
) : WebViewInterceptor(context, defaultUserAgentProvider) {

    private val executor = ContextCompat.getMainExecutor(context)

    override fun shouldIntercept(response: Response): Boolean {
        // Check if Cloudflare anti-bot is on
        return if (response.code in ERROR_CODES && response.header("Server")?.lowercase(Locale.US) in SERVER_CHECK) {
            val document = Jsoup.parse(
                response.peekBody(MAX_CHALLENGE_BODY_BYTES).string(),
                response.request.url.toString(),
            )

            // solve with webview only on captcha, not on geo block
            document.getElementById("challenge-error-title") != null ||
                document.getElementById("challenge-error-text") != null
        } else {
            false
        }
    }

    override fun intercept(
        chain: Interceptor.Chain,
        request: Request,
        response: Response,
    ): Response {
        try {
            response.close()
            cookieManager.remove(request.url, COOKIE_NAMES, 0)
            val oldCookie = cookieManager.get(request.url)
                .firstOrNull { it.name == "cf_clearance" }
            resolveWithWebView(request, oldCookie)

            return chain.proceed(request)
        }
        // Because OkHttp's enqueue only handles IOExceptions, wrap the exception so that
        // we don't crash the entire app
        catch (e: CloudflareBypassException) {
            throw IOException(context.stringResource(MR.strings.information_cloudflare_bypass_failure), e)
        } catch (e: Exception) {
            throw IOException(e)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun resolveWithWebView(originalRequest: Request, oldCookie: Cookie?) {
        // We need to lock this thread until the WebView finds the challenge solution url, because
        // OkHttp doesn't support asynchronous interceptors.
        val latch = CountDownLatch(1)

        var webview: WebView? = null

        var challengeFound = false
        val cloudflareBypassed = AtomicBoolean(false)
        val finished = AtomicBoolean(false)
        var interrupted = false

        val origRequestUrl = originalRequest.url.toString()
        val trustedOrigin = WebViewRequestPolicy.parseWebOrigin(origRequestUrl)
        val headers = if (trustedOrigin != null) parseHeaders(originalRequest.headers) else emptyMap()

        executor.execute {
            if (finished.get()) {
                latch.countDown()
                return@execute
            }
            try {
                val created = createWebView(originalRequest)
                webview = created

                created.webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(
                        view: WebView?,
                        request: WebResourceRequest?,
                    ): Boolean {
                        return when (
                            val decision = WebViewRequestPolicy.decideNavigation(
                                rawUrl = request?.url?.toString(),
                                currentUrl = view?.url,
                                method = request?.method,
                                isForMainFrame = request?.isForMainFrame == true,
                                isRedirect = request?.isRedirect == true,
                                isPopup = false,
                                trustedOrigin = trustedOrigin,
                                sameOriginHeaders = emptyMap(),
                                reapplySameOriginHeaders = false,
                            )
                        ) {
                            WebViewNavigationDecision.AllowDefault -> false
                            WebViewNavigationDecision.Block -> true
                            is WebViewNavigationDecision.LoadUrl -> {
                                view?.loadUrl(decision.url, decision.headers)
                                true
                            }
                        }
                    }

                    override fun onPageFinished(view: WebView, url: String) {
                        fun isCloudFlareBypassed(): Boolean {
                            return cookieManager.get(origRequestUrl.toHttpUrl())
                                .firstOrNull { it.name == "cf_clearance" }
                                .let { it != null && it != oldCookie }
                        }

                        if (isCloudFlareBypassed()) {
                            cloudflareBypassed.set(true)
                            latch.countDown()
                        }

                        if (url == origRequestUrl && !challengeFound) {
                            // The first request didn't return the challenge, abort.
                            latch.countDown()
                        }
                    }

                    override fun onReceivedHttpError(
                        view: WebView?,
                        request: WebResourceRequest?,
                        errorResponse: WebResourceResponse?,
                    ) {
                        if (request?.isForMainFrame == true) {
                            if (errorResponse?.statusCode in ERROR_CODES) {
                                // Found the Cloudflare challenge page.
                                challengeFound = true
                            } else {
                                // Unlock thread, the challenge wasn't found.
                                latch.countDown()
                            }
                        }
                    }
                }

                created.loadUrl(origRequestUrl, headers)
            } catch (_: Throwable) {
                webview?.run {
                    runCatching {
                        stopLoading()
                        destroy()
                    }
                }
                webview = null
                latch.countDown()
            }
        }

        try {
            latch.awaitFor30Seconds()
        } catch (e: InterruptedException) {
            interrupted = true
            Thread.currentThread().interrupt()
            throw e
        } finally {
            finished.set(true)
            val wasInterrupted = interrupted
            executor.execute {
                val bypassed = cloudflareBypassed.get()
                val outdated = if (!bypassed && !wasInterrupted) {
                    runCatching { webview?.isOutdated() == true }.getOrDefault(false)
                } else {
                    false
                }

                webview?.run {
                    stopLoading()
                    destroy()
                }
                webview = null

                if (!bypassed && !wasInterrupted && outdated) {
                    context.toast(MR.strings.information_webview_outdated, Toast.LENGTH_LONG)
                }
            }
        }

        // Throw exception if we failed to bypass Cloudflare
        if (!cloudflareBypassed.get()) {
            throw CloudflareBypassException()
        }
    }
}

// Bound buffering and parsing of untrusted error HTML, including unknown-length responses.
// Challenge markers beyond this prefix leave the original response for normal error handling.
private const val MAX_CHALLENGE_BODY_BYTES = 256L * 1024L
private val ERROR_CODES = listOf(403, 503)
private val SERVER_CHECK = arrayOf("cloudflare-nginx", "cloudflare")
private val COOKIE_NAMES = listOf("cf_clearance")

private class CloudflareBypassException : Exception()
