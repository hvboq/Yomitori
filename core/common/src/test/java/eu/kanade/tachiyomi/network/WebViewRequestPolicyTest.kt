package eu.kanade.tachiyomi.network

import okhttp3.Headers
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WebViewRequestPolicyTest {

    @Test
    fun `parseWebOrigin normalizes scheme, host, default port, ipv6, and idn while rejecting ambiguity`() {
        val expected = WebOrigin("https", "example.com", 443)
        assertEquals(expected, WebViewRequestPolicy.parseWebOrigin("HTTPS://EXAMPLE.COM:443/path?a=1"))
        assertEquals(expected, WebViewRequestPolicy.parseWebOrigin("https://example.com"))
        assertEquals(
            WebOrigin("http", "example.com", 80),
            WebViewRequestPolicy.parseWebOrigin("http://example.com:80/"),
        )
        assertEquals(
            WebOrigin("https", "example.com", 8443),
            WebViewRequestPolicy.parseWebOrigin("https://example.com:8443/"),
        )
        assertEquals(WebOrigin("https", "::1", 8443), WebViewRequestPolicy.parseWebOrigin("https://[::1]:8443/path"))
        assertEquals(
            WebViewRequestPolicy.parseWebOrigin("https://xn--bcher-kva.example/a"),
            WebViewRequestPolicy.parseWebOrigin("https://bücher.example/b"),
        )

        assertNull(WebViewRequestPolicy.parseWebOrigin("https://example.com@evil.com/path"))
        assertNull(WebViewRequestPolicy.parseWebOrigin("https://user:pass@example.com/path"))
        assertNull(WebViewRequestPolicy.parseWebOrigin("https://@example.com/path"))
        assertNull(WebViewRequestPolicy.parseWebOrigin("https://example.com./path"))
        assertNull(WebViewRequestPolicy.parseWebOrigin("httpfoo://example.com/path"))
        assertNull(WebViewRequestPolicy.parseWebOrigin("intent://example.com/#Intent;end"))
        assertNull(WebViewRequestPolicy.parseWebOrigin("file:///etc/hosts"))
        assertNull(WebViewRequestPolicy.parseWebOrigin("content://media/external/images/1"))
        assertNull(WebViewRequestPolicy.parseWebOrigin("javascript:alert(1)"))
        assertNull(WebViewRequestPolicy.parseWebOrigin("data:text/html,hi"))
        assertNull(WebViewRequestPolicy.parseWebOrigin("about:blank"))
    }

    @Test
    fun `extractSourceHeaders separates user-agent and strips chromium unsafe headers`() {
        val headers = Headers.Builder()
            .add("User-Agent", "CustomSourceUA/2.0")
            .add("Authorization", "Bearer secret-token")
            .add("Referer", "https://source.example/")
            .add("Host", "spoofed.example")
            .add("Proxy-Authorization", "Basic abc")
            .add("Content-Length", "10")
            .add("Connection", "Upgrade")
            .build()

        val extracted = WebViewRequestPolicy.extractSourceHeaders("https://source.example", headers)
        assertEquals(WebOrigin("https", "source.example", 443), extracted.trustedOrigin)
        assertEquals("CustomSourceUA/2.0", extracted.userAgent)
        assertEquals(
            mapOf(
                "authorization" to "Bearer secret-token",
                "referer" to "https://source.example/",
            ),
            extracted.sameOriginHeaders,
        )

        val untrusted = WebViewRequestPolicy.extractSourceHeaders("not-a-url", headers)
        assertNull(untrusted.trustedOrigin)
        assertEquals("CustomSourceUA/2.0", untrusted.userAgent)
        assertTrue(untrusted.sameOriginHeaders.isEmpty())
    }

    @Test
    fun `headersForInitialLoad attaches headers only for exact same-origin URLs`() {
        val origin = WebViewRequestPolicy.parseWebOrigin("https://source.example")
        val sourceHeaders = mapOf(
            "authorization" to "Bearer secret",
            "x-custom-token" to "custom-secret",
            "user-agent" to "ShouldNotBeInAdditionalHeaders",
        )

        assertEquals(
            mapOf("authorization" to "Bearer secret", "x-custom-token" to "custom-secret"),
            WebViewRequestPolicy.headersForInitialLoad("https://SOURCE.EXAMPLE:443/manga/1", origin, sourceHeaders),
        )
        assertTrue(
            WebViewRequestPolicy.headersForInitialLoad(
                "https://cdn.other.example/img/1.webp",
                origin,
                sourceHeaders,
            ).isEmpty(),
        )
        assertTrue(
            WebViewRequestPolicy.headersForInitialLoad(
                "https://sub.source.example/manga/1",
                origin,
                sourceHeaders,
            ).isEmpty(),
        )
        assertTrue(
            WebViewRequestPolicy.headersForInitialLoad(
                "http://source.example/manga/1",
                origin,
                sourceHeaders,
            ).isEmpty(),
        )
        assertTrue(
            WebViewRequestPolicy.headersForInitialLoad(
                "https://source.example:8443/manga/1",
                origin,
                sourceHeaders,
            ).isEmpty(),
        )
        assertTrue(
            WebViewRequestPolicy.headersForInitialLoad(
                "https://source.example@evil.example/manga/1",
                origin,
                sourceHeaders,
            ).isEmpty(),
        )
        assertTrue(
            WebViewRequestPolicy.headersForInitialLoad(
                "https://source.example/manga/1",
                null,
                sourceHeaders,
            ).isEmpty(),
        )
    }

    @Test
    fun `decideNavigation enforces same-origin GET, redirect stripping, popup, subframe, and scheme guards`() {
        val origin = WebViewRequestPolicy.parseWebOrigin("https://source.example")
        val headers = mapOf("authorization" to "Bearer secret", "x-api-key" to "secret-key")

        // Same-origin top-level GET -> attaches headers
        assertEquals(
            WebViewNavigationDecision.LoadUrl("https://source.example/ch/2", headers),
            WebViewRequestPolicy.decideNavigation(
                rawUrl = "https://source.example/ch/2",
                currentUrl = "https://source.example/ch/1",
                method = "GET",
                isForMainFrame = true,
                isRedirect = false,
                isPopup = false,
                trustedOrigin = origin,
                sameOriginHeaders = headers,
            ),
        )

        // Same-origin top-level POST -> AllowDefault (never convert POST to GET)
        assertEquals(
            WebViewNavigationDecision.AllowDefault,
            WebViewRequestPolicy.decideNavigation(
                rawUrl = "https://source.example/login",
                currentUrl = "https://source.example/",
                method = "POST",
                isForMainFrame = true,
                isRedirect = false,
                isPopup = false,
                trustedOrigin = origin,
                sameOriginHeaders = headers,
            ),
        )

        // Cross-origin click -> AllowDefault (no headers attached)
        assertEquals(
            WebViewNavigationDecision.AllowDefault,
            WebViewRequestPolicy.decideNavigation(
                rawUrl = "https://external.example/landing",
                currentUrl = "https://source.example/ch/1",
                method = "GET",
                isForMainFrame = true,
                isRedirect = false,
                isPopup = false,
                trustedOrigin = origin,
                sameOriginHeaders = headers,
            ),
        )

        // Cross-origin server redirect -> explicit LoadUrl with emptyMap() to break extra_headers inheritance
        assertEquals(
            WebViewNavigationDecision.LoadUrl("https://external.example/redirected", emptyMap()),
            WebViewRequestPolicy.decideNavigation(
                rawUrl = "https://external.example/redirected",
                currentUrl = "https://source.example/go",
                method = "GET",
                isForMainFrame = true,
                isRedirect = true,
                isPopup = false,
                trustedOrigin = origin,
                sameOriginHeaders = headers,
            ),
        )
        assertEquals(
            WebViewNavigationDecision.LoadUrl("https://external.example/redirected", emptyMap()),
            WebViewRequestPolicy.decideNavigation(
                rawUrl = "https://external.example/redirected",
                currentUrl = "https://external.example/redirected",
                method = "GET",
                isForMainFrame = true,
                isRedirect = true,
                isPopup = false,
                trustedOrigin = origin,
                sameOriginHeaders = headers,
            ),
        )

        // HTTPS -> HTTP downgrade redirect -> explicit LoadUrl with emptyMap()
        assertEquals(
            WebViewNavigationDecision.LoadUrl("http://source.example/downgraded", emptyMap()),
            WebViewRequestPolicy.decideNavigation(
                rawUrl = "http://source.example/downgraded",
                currentUrl = "https://source.example/go",
                method = "GET",
                isForMainFrame = true,
                isRedirect = true,
                isPopup = false,
                trustedOrigin = origin,
                sameOriginHeaders = headers,
            ),
        )

        // Popup window never receives source headers, even for trusted origin
        assertEquals(
            WebViewNavigationDecision.AllowDefault,
            WebViewRequestPolicy.decideNavigation(
                rawUrl = "https://source.example/popup",
                currentUrl = "about:blank",
                method = "GET",
                isForMainFrame = true,
                isRedirect = false,
                isPopup = true,
                trustedOrigin = origin,
                sameOriginHeaders = headers,
            ),
        )

        // Subframe navigation never hijacks main frame with LoadUrl; unsafe subframe schemes blocked
        assertEquals(
            WebViewNavigationDecision.AllowDefault,
            WebViewRequestPolicy.decideNavigation(
                rawUrl = "https://ads.example/frame",
                currentUrl = "https://source.example/ch/1",
                method = "GET",
                isForMainFrame = false,
                isRedirect = true,
                isPopup = false,
                trustedOrigin = origin,
                sameOriginHeaders = headers,
            ),
        )
        assertEquals(
            WebViewNavigationDecision.Block,
            WebViewRequestPolicy.decideNavigation(
                rawUrl = "intent://ads/#Intent;end",
                currentUrl = "https://source.example/ch/1",
                method = "GET",
                isForMainFrame = false,
                isRedirect = false,
                isPopup = false,
                trustedOrigin = origin,
                sameOriginHeaders = headers,
            ),
        )

        // Non-http(s) main-frame schemes blocked; about:blank allowed
        for (blocked in listOf(
            "intent://scan/#Intent;end",
            "httpfoo://source.example/x",
            "file:///data/data/app/shared_prefs/a.xml",
            "content://app.provider/file",
            "javascript:alert(1)",
            "data:text/html,<script>1</script>",
        )) {
            assertEquals(
                WebViewNavigationDecision.Block,
                WebViewRequestPolicy.decideNavigation(
                    rawUrl = blocked,
                    currentUrl = "https://source.example/ch/1",
                    method = "GET",
                    isForMainFrame = true,
                    isRedirect = false,
                    isPopup = false,
                    trustedOrigin = origin,
                    sameOriginHeaders = headers,
                ),
                "Expected scheme to be blocked: $blocked",
            )
        }
        assertEquals(
            WebViewNavigationDecision.AllowDefault,
            WebViewRequestPolicy.decideNavigation(
                rawUrl = "about:blank",
                currentUrl = "https://source.example/ch/1",
                method = "GET",
                isForMainFrame = true,
                isRedirect = false,
                isPopup = false,
                trustedOrigin = origin,
                sameOriginHeaders = headers,
            ),
        )
    }

    @Test
    fun `cloudflare header filter strips credentials and user-agent while preserving safe headers`() {
        val headers = Headers.Builder()
            .add("User-Agent", "TestUA/1.0")
            .add("Authorization", "Bearer secret")
            .add("Proxy-Authorization", "Basic secret")
            .add("Cookie", "session=secret")
            .add("auth", "hikka-secret")
            .add("X-Api-Key", "api-secret")
            .add("X-Auth-Token", "auth-secret")
            .add("X-Algolia-API-Key", "algolia-secret")
            .add("x-goog-api-key", "goog-secret")
            .add("Referer", "https://cf.example/")
            .add("Accept-Language", "ko-KR")
            .add("Host", "cf.example")
            .build()

        val filtered = WebViewRequestPolicy.filterCloudflareHeaders(headers)
        assertEquals(mapOf("referer" to "https://cf.example/", "accept-language" to "ko-KR"), filtered)
        assertFalse(filtered.keys.any { it.equals("authorization", ignoreCase = true) })
        assertFalse(filtered.keys.any { it.equals("cookie", ignoreCase = true) })
        assertFalse(filtered.keys.any { it.equals("auth", ignoreCase = true) })
        assertFalse(filtered.keys.any { it.equals("user-agent", ignoreCase = true) })

        // Cloudflare navigation mode preserves same-origin redirects natively and strips cross-origin redirects
        val cfOrigin = WebViewRequestPolicy.parseWebOrigin("https://cf.example/chapter/1")
        assertEquals(
            WebViewNavigationDecision.AllowDefault,
            WebViewRequestPolicy.decideNavigation(
                rawUrl = "https://cf.example/cdn-cgi/challenge",
                currentUrl = "https://cf.example/chapter/1",
                method = "GET",
                isForMainFrame = true,
                isRedirect = true,
                isPopup = false,
                trustedOrigin = cfOrigin,
                sameOriginHeaders = emptyMap(),
                reapplySameOriginHeaders = false,
            ),
        )
        assertEquals(
            WebViewNavigationDecision.LoadUrl("https://other.example/redirect", emptyMap()),
            WebViewRequestPolicy.decideNavigation(
                rawUrl = "https://other.example/redirect",
                currentUrl = "https://cf.example/chapter/1",
                method = "GET",
                isForMainFrame = true,
                isRedirect = true,
                isPopup = false,
                trustedOrigin = cfOrigin,
                sameOriginHeaders = emptyMap(),
                reapplySameOriginHeaders = false,
            ),
        )
    }
}
