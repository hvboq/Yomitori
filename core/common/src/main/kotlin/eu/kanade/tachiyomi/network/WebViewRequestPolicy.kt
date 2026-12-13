package eu.kanade.tachiyomi.network

import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.util.Locale

data class WebOrigin(
    val scheme: String,
    val host: String,
    val port: Int,
)

data class WebViewSourceHeaders(
    val trustedOrigin: WebOrigin?,
    val userAgent: String?,
    val sameOriginHeaders: Map<String, String>,
)

sealed interface WebViewNavigationDecision {
    /** Allow WebView to handle the navigation natively without adding extra headers. */
    data object AllowDefault : WebViewNavigationDecision

    /** Cancel/block the navigation (return true from shouldOverrideUrlLoading). */
    data object Block : WebViewNavigationDecision

    /** Issue an explicit WebView.loadUrl(url, headers) and return true. */
    data class LoadUrl(
        val url: String,
        val headers: Map<String, String>,
    ) : WebViewNavigationDecision
}

/**
 * Shared origin and header policy for source and Cloudflare WebViews.
 *
 * Source headers are attached only to exact same-origin (scheme, normalized host,
 * effective port) top-level GET navigations. User-Agent is extracted for
 * WebView.setUserAgent and omitted from additionalHttpHeaders.
 */
object WebViewRequestPolicy {

    // Based on IsRequestHeaderSafe in Chromium services/network/public/cpp/header_util.cc
    private val UNSAFE_WEBVIEW_HEADER_NAMES = setOf(
        "content-length",
        "host",
        "trailer",
        "te",
        "upgrade",
        "cookie2",
        "keep-alive",
        "transfer-encoding",
        "set-cookie",
    )

    private val CREDENTIAL_HEADER_NAMES = setOf(
        "authorization",
        "proxy-authorization",
        "cookie",
        "cookie2",
        "auth",
        "x-api-key",
        "api-key",
        "x-auth-token",
        "x-access-token",
        "x-session-token",
        "x-csrf-token",
        "x-xsrf-token",
        "x-algolia-api-key",
        "x-goog-api-key",
    )

    fun parseWebOrigin(rawUrl: String?): WebOrigin? {
        val trimmed = rawUrl?.trim().orEmpty()
        if (trimmed.isEmpty()) return null

        val schemeSep = trimmed.indexOf("://")
        if (schemeSep <= 0) return null

        val afterScheme = trimmed.substring(schemeSep + 3)
        val authority = afterScheme
            .substringBefore('/')
            .substringBefore('?')
            .substringBefore('#')
        if ('@' in authority) return null

        val parsed = trimmed.toHttpUrlOrNull() ?: return null
        if (parsed.username.isNotEmpty() || parsed.password.isNotEmpty()) return null
        if (parsed.host.isEmpty() || parsed.host.endsWith('.')) return null

        return WebOrigin(
            scheme = parsed.scheme,
            host = parsed.host,
            port = parsed.port,
        )
    }

    fun isSameOrigin(targetUrl: String?, trustedOrigin: WebOrigin?): Boolean {
        if (trustedOrigin == null) return false
        return parseWebOrigin(targetUrl) == trustedOrigin
    }

    fun isWebHttpUrl(rawUrl: String?): Boolean {
        val trimmed = rawUrl?.trim().orEmpty()
        return trimmed.isNotEmpty() && trimmed.toHttpUrlOrNull() != null
    }

    fun isAboutBlank(rawUrl: String?): Boolean {
        return rawUrl?.trim().equals("about:blank", ignoreCase = true)
    }

    fun initialUrlToLoad(rawUrl: String?): String? {
        val trimmed = rawUrl?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        return if (isWebHttpUrl(trimmed) || isAboutBlank(trimmed)) trimmed else null
    }

    fun isSafeWebViewHeader(name: String, value: String): Boolean {
        if (name.isEmpty() || '\r' in name || '\n' in name || '\r' in value || '\n' in value) {
            return false
        }
        val lowerName = name.lowercase(Locale.ENGLISH)
        val lowerValue = value.lowercase(Locale.ENGLISH)
        if (lowerName in UNSAFE_WEBVIEW_HEADER_NAMES || lowerName.startsWith("proxy-")) {
            return false
        }
        if (lowerName == "connection" && lowerValue == "upgrade") {
            return false
        }
        return true
    }

    fun isCredentialHeader(name: String): Boolean {
        return name.lowercase(Locale.ENGLISH) in CREDENTIAL_HEADER_NAMES
    }

    fun extractSourceHeaders(baseUrl: String?, headers: Headers): WebViewSourceHeaders {
        val trustedOrigin = parseWebOrigin(baseUrl)
        val userAgent = headers["User-Agent"]?.trim()?.takeIf { it.isNotEmpty() }
        val sameOriginHeaders = if (trustedOrigin != null) {
            filterAdditionalHeaders(
                headers.toMultimap().mapValues { it.value.getOrNull(0).orEmpty() },
            )
        } else {
            emptyMap()
        }
        return WebViewSourceHeaders(
            trustedOrigin = trustedOrigin,
            userAgent = userAgent,
            sameOriginHeaders = sameOriginHeaders,
        )
    }

    fun extractUserAgent(headers: Map<String, String>): String? {
        return headers.entries
            .firstOrNull { (name, _) -> name.equals("user-agent", ignoreCase = true) }
            ?.value
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
    }

    fun filterAdditionalHeaders(headers: Map<String, String>): Map<String, String> {
        if (headers.isEmpty()) return emptyMap()
        val filtered = LinkedHashMap<String, String>()
        for ((name, value) in headers) {
            if (name.equals("user-agent", ignoreCase = true)) continue
            if (!isSafeWebViewHeader(name, value)) continue
            filtered[name] = value
        }
        return filtered
    }

    fun headersForInitialLoad(
        initialUrl: String?,
        trustedOrigin: WebOrigin?,
        sameOriginHeaders: Map<String, String>,
    ): Map<String, String> {
        if (!isSameOrigin(initialUrl, trustedOrigin)) return emptyMap()
        return filterAdditionalHeaders(sameOriginHeaders)
    }

    /**
     * Filters headers for headless Cloudflare WebView resolution.
     *
     * Strips User-Agent (set via WebView.setUserAgent), Chromium-unsafe headers, and
     * credential headers (cookies still flow via CookieManager and OkHttp replays the
     * full authenticated request after cf_clearance is obtained), while retaining
     * non-credential same-origin headers for Cloudflare compatibility.
     */
    fun filterCloudflareHeaders(headers: Headers): Map<String, String> {
        return headers
            .filter { (name, value) ->
                !name.equals("user-agent", ignoreCase = true) &&
                    isSafeWebViewHeader(name, value) &&
                    !isCredentialHeader(name)
            }
            .groupBy(keySelector = { (name, _) -> name.lowercase(Locale.ENGLISH) }) { (_, value) -> value }
            .mapValues { it.value.getOrNull(0).orEmpty() }
    }

    fun filterCloudflareHeadersForUrl(requestUrl: String?, headers: Headers): Map<String, String> {
        if (parseWebOrigin(requestUrl) == null) return emptyMap()
        return filterCloudflareHeaders(headers)
    }

    fun decideNavigation(
        rawUrl: String?,
        currentUrl: String?,
        method: String?,
        isForMainFrame: Boolean,
        isRedirect: Boolean,
        isPopup: Boolean,
        trustedOrigin: WebOrigin?,
        sameOriginHeaders: Map<String, String>,
        reapplySameOriginHeaders: Boolean = true,
    ): WebViewNavigationDecision {
        val targetUrl = rawUrl?.trim()
        if (targetUrl.isNullOrEmpty()) return WebViewNavigationDecision.AllowDefault

        if (!isForMainFrame) {
            return if (isWebHttpUrl(targetUrl) || isAboutBlank(targetUrl)) {
                WebViewNavigationDecision.AllowDefault
            } else {
                WebViewNavigationDecision.Block
            }
        }

        if (!isWebHttpUrl(targetUrl)) {
            return if (isAboutBlank(targetUrl)) {
                WebViewNavigationDecision.AllowDefault
            } else {
                WebViewNavigationDecision.Block
            }
        }

        val isGet = method.equals("GET", ignoreCase = true)
        val isTrustedSameOrigin = !isPopup && isSameOrigin(targetUrl, trustedOrigin)

        if (isTrustedSameOrigin) {
            val filteredHeaders = filterAdditionalHeaders(sameOriginHeaders)
            return if (reapplySameOriginHeaders && isGet && filteredHeaders.isNotEmpty() && targetUrl != currentUrl) {
                WebViewNavigationDecision.LoadUrl(targetUrl, filteredHeaders)
            } else {
                WebViewNavigationDecision.AllowDefault
            }
        }

        // Cross-origin, scheme downgrade, userinfo, trailing-dot host, or popup:
        // on server redirects, explicitly start a clean navigation with empty headers
        // so Chromium cannot propagate prior extra_headers across origins.
        return if (isRedirect && isGet) {
            WebViewNavigationDecision.LoadUrl(targetUrl, emptyMap())
        } else {
            WebViewNavigationDecision.AllowDefault
        }
    }
}
