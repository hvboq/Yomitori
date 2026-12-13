package mihon.translation

import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import eu.kanade.presentation.webview.WebViewScreenContent
import eu.kanade.tachiyomi.network.WebViewRequestPolicy
import eu.kanade.tachiyomi.util.system.hasCloudflareChallenge
import eu.kanade.tachiyomi.util.system.setDefaultSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * Verifies real Android WebView header isolation across two distinct loopback origins
 * (distinct ports on 127.0.0.1) without external network access or real credentials.
 */
@RunWith(AndroidJUnit4::class)
class WebViewHeaderBoundaryTest {

    @get:Rule
    val compose = createComposeRule()

    @Before
    fun requireAuditPackageBeforeCreatingWebView() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assertEquals("Only the isolated audit package may run this fixture", AUDIT_PACKAGE, context.packageName)
    }

    @Test
    fun sameOriginLoadReceivesHeadersAndCrossOriginRedirectDropsThem() {
        val landedLatch = CountDownLatch(1)
        val serverB = LoopbackHttpServer { path ->
            if (path == "/landed") landedLatch.countDown()
            htmlResponse("<html><body>landed</body></html>")
        }
        val serverA = LoopbackHttpServer { path ->
            if (path == "/start") {
                redirectResponse("http://127.0.0.1:${serverB.port}/landed")
            } else {
                htmlResponse("<html><body>origin-a</body></html>")
            }
        }
        try {
            val trustedOrigin = WebViewRequestPolicy.parseWebOrigin("http://127.0.0.1:${serverA.port}")
            val sourceHeaders = mapOf(
                "authorization" to SYNTHETIC_AUTH,
                "x-custom-auth" to SYNTHETIC_CUSTOM,
                "referer" to "http://127.0.0.1:${serverA.port}/",
            )

            compose.setContent {
                MaterialTheme {
                    WebViewScreenContent(
                        onNavigateUp = {},
                        initialTitle = "Audit",
                        url = "http://127.0.0.1:${serverA.port}/start",
                        defaultUserAgentProvider = { DEFAULT_UA },
                        onShare = {},
                        onOpenInBrowser = {},
                        onClearCookies = {},
                        headers = sourceHeaders,
                        trustedOrigin = trustedOrigin,
                        userAgent = SOURCE_UA,
                    )
                }
            }

            assertTrue("Cross-origin redirect did not reach server B", landedLatch.await(15, TimeUnit.SECONDS))

            val startRequest = serverA.requests.first { it.path == "/start" }
            assertEquals(SYNTHETIC_AUTH, startRequest.headers["authorization"])
            assertEquals(SYNTHETIC_CUSTOM, startRequest.headers["x-custom-auth"])
            assertEquals(SOURCE_UA, startRequest.headers["user-agent"])

            val landedRequest = serverB.requests.first { it.path == "/landed" }
            assertFalse(
                "Cross-origin redirect must not receive Authorization",
                landedRequest.headers.containsKey("authorization"),
            )
            assertFalse(
                "Cross-origin redirect must not receive custom source headers",
                landedRequest.headers.containsKey("x-custom-auth"),
            )
        } finally {
            serverA.close()
            serverB.close()
        }
    }

    @Test
    fun crossOriginInitialUrlNeverReceivesSourceHeaders() {
        val imageLatch = CountDownLatch(1)
        val serverB = LoopbackHttpServer { path ->
            if (path == "/cdn-image") imageLatch.countDown()
            htmlResponse("<html><body>cdn-image</body></html>")
        }
        val serverA = LoopbackHttpServer { htmlResponse("<html><body>unused</body></html>") }
        try {
            val trustedOrigin = WebViewRequestPolicy.parseWebOrigin("http://127.0.0.1:${serverA.port}")
            val sourceHeaders = mapOf(
                "authorization" to SYNTHETIC_AUTH,
                "x-custom-auth" to SYNTHETIC_CUSTOM,
            )

            compose.setContent {
                MaterialTheme {
                    WebViewScreenContent(
                        onNavigateUp = {},
                        initialTitle = "Audit CDN",
                        url = "http://127.0.0.1:${serverB.port}/cdn-image",
                        defaultUserAgentProvider = { DEFAULT_UA },
                        onShare = {},
                        onOpenInBrowser = {},
                        onClearCookies = {},
                        headers = sourceHeaders,
                        trustedOrigin = trustedOrigin,
                        userAgent = SOURCE_UA,
                    )
                }
            }

            assertTrue("Initial cross-origin load did not reach server B", imageLatch.await(15, TimeUnit.SECONDS))

            val cdnRequest = serverB.requests.first { it.path == "/cdn-image" }
            assertFalse(
                "Cross-origin initial URL must not receive Authorization",
                cdnRequest.headers.containsKey("authorization"),
            )
            assertFalse(
                "Cross-origin initial URL must not receive custom source headers",
                cdnRequest.headers.containsKey("x-custom-auth"),
            )
        } finally {
            serverA.close()
            serverB.close()
        }
    }

    @Test
    fun sameOriginNavigationKeepsHeadersAndCrossOriginNavigationDropsThem() {
        val externalLatch = CountDownLatch(1)
        val serverB = LoopbackHttpServer { path ->
            if (path == "/external") externalLatch.countDown()
            htmlResponse("<html><body>external</body></html>")
        }
        val serverA = LoopbackHttpServer { path ->
            when (path) {
                "/page1" -> htmlResponse(
                    """<html><body><script>window.location.href="/page2";</script></body></html>""",
                )
                "/page2" -> htmlResponse(
                    "<html><body><script>" +
                        "window.location.href=\"http://127.0.0.1:${serverB.port}/external\";" +
                        "</script></body></html>",
                )
                else -> htmlResponse("<html><body>ok</body></html>")
            }
        }
        try {
            val trustedOrigin = WebViewRequestPolicy.parseWebOrigin("http://127.0.0.1:${serverA.port}")
            val sourceHeaders = mapOf(
                "authorization" to SYNTHETIC_AUTH,
                "x-custom-auth" to SYNTHETIC_CUSTOM,
            )

            compose.setContent {
                MaterialTheme {
                    WebViewScreenContent(
                        onNavigateUp = {},
                        initialTitle = "Audit Nav",
                        url = "http://127.0.0.1:${serverA.port}/page1",
                        defaultUserAgentProvider = { DEFAULT_UA },
                        onShare = {},
                        onOpenInBrowser = {},
                        onClearCookies = {},
                        headers = sourceHeaders,
                        trustedOrigin = trustedOrigin,
                        userAgent = SOURCE_UA,
                    )
                }
            }

            assertTrue("Cross-origin navigation did not reach server B", externalLatch.await(15, TimeUnit.SECONDS))

            val page1 = serverA.requests.first { it.path == "/page1" }
            assertEquals(SYNTHETIC_AUTH, page1.headers["authorization"])
            assertEquals(SYNTHETIC_CUSTOM, page1.headers["x-custom-auth"])

            val page2 = serverA.requests.first { it.path == "/page2" }
            assertEquals(SYNTHETIC_AUTH, page2.headers["authorization"])
            assertEquals(SYNTHETIC_CUSTOM, page2.headers["x-custom-auth"])

            val external = serverB.requests.first { it.path == "/external" }
            assertFalse(
                "Cross-origin navigation must not receive Authorization",
                external.headers.containsKey("authorization"),
            )
            assertFalse(
                "Cross-origin navigation must not receive custom source headers",
                external.headers.containsKey("x-custom-auth"),
            )
        } finally {
            serverA.close()
            serverB.close()
        }
    }

    @Test
    fun defaultSettingsDisableFileAndContentAccessAndCloudflareHelperDetectsChallenge(): Unit = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val webViewRef = AtomicReference<WebView>()
        val allowFileAccess = AtomicBoolean(true)
        val allowContentAccess = AtomicBoolean(true)
        val expectedUrl = AtomicReference<String?>()
        val loadedLatch = AtomicReference<CountDownLatch>()
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val webView = WebView(context).apply {
                setDefaultSettings()
                webViewClient = object : WebViewClient() {
                    override fun onPageFinished(view: WebView?, url: String?) {
                        if (url == expectedUrl.get()) {
                            loadedLatch.get()?.countDown()
                        }
                    }
                }
            }
            allowFileAccess.set(webView.settings.allowFileAccess)
            allowContentAccess.set(webView.settings.allowContentAccess)
            webViewRef.set(webView)
        }
        val webView = checkNotNull(webViewRef.get())
        try {
            assertFalse("allowFileAccess must be disabled", allowFileAccess.get())
            assertFalse("allowContentAccess must be disabled", allowContentAccess.get())

            suspend fun loadAndCheck(url: String, html: String): Boolean {
                val latch = CountDownLatch(1)
                expectedUrl.set(url)
                loadedLatch.set(latch)
                InstrumentationRegistry.getInstrumentation().runOnMainSync {
                    webView.loadDataWithBaseURL(url, html, "text/html", "utf-8", url)
                }
                assertTrue("WebView page load timed out for $url", latch.await(15, TimeUnit.SECONDS))
                return withContext(Dispatchers.Main) {
                    webView.hasCloudflareChallenge()
                }
            }

            assertTrue(
                "Cloudflare Ray ID challenge page must be detected",
                loadAndCheck(
                    "https://example.invalid/cf-challenge",
                    "<html><body><p>Checking browser. Ray ID is 0123456789abcdef</p></body></html>",
                ),
            )
            assertFalse(
                "Ordinary HTML page must not trigger Cloudflare challenge detection",
                loadAndCheck(
                    "https://example.invalid/ordinary",
                    "<html><body><p>Ordinary page content</p></body></html>",
                ),
            )
        } finally {
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                webView.stopLoading()
                webView.destroy()
            }
        }
    }

    private data class RecordedRequest(
        val path: String,
        val headers: Map<String, String>,
    )

    private class LoopbackHttpServer(
        private val handler: (String) -> ByteArray,
    ) : AutoCloseable {
        private val socket = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val port: Int = socket.localPort
        val requests = CopyOnWriteArrayList<RecordedRequest>()

        private val worker = thread(isDaemon = true) {
            while (!socket.isClosed) {
                val client = try {
                    socket.accept()
                } catch (_: IOException) {
                    break
                }
                client.use { conn ->
                    conn.soTimeout = 5_000
                    val reader = BufferedReader(InputStreamReader(conn.getInputStream(), Charsets.UTF_8))
                    val requestLine = reader.readLine() ?: return@use
                    val path = requestLine.split(' ').getOrNull(1).orEmpty()
                    val headers = LinkedHashMap<String, String>()
                    while (true) {
                        val line = reader.readLine()
                        if (line.isNullOrEmpty()) break
                        val colon = line.indexOf(':')
                        if (colon > 0) {
                            val name = line.substring(0, colon).trim().lowercase(Locale.US)
                            val value = line.substring(colon + 1).trim()
                            headers[name] = value
                        }
                    }
                    if (path != "/favicon.ico") {
                        requests += RecordedRequest(path, headers)
                    }
                    val response = if (path == "/favicon.ico") {
                        "HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                            .toByteArray(Charsets.UTF_8)
                    } else {
                        handler(path)
                    }
                    conn.getOutputStream().write(response)
                    conn.getOutputStream().flush()
                }
            }
        }

        override fun close() {
            socket.close()
            worker.join(2_000)
        }
    }

    private companion object {
        const val AUDIT_PACKAGE = "app.yomitori.yakuyomi.audit"
        const val DEFAULT_UA = "YakuyomiDefaultAuditUA/1.0"
        const val SOURCE_UA = "YakuyomiSourceAuditUA/1.0"
        const val SYNTHETIC_AUTH = "Bearer synthetic-audit-token"
        const val SYNTHETIC_CUSTOM = "synthetic-custom-header-value"

        fun htmlResponse(body: String): ByteArray {
            val bytes = body.toByteArray(Charsets.UTF_8)
            val headers = "HTTP/1.1 200 OK\r\n" +
                "Content-Type: text/html; charset=utf-8\r\n" +
                "Cache-Control: no-store\r\n" +
                "Content-Length: ${bytes.size}\r\n" +
                "Connection: close\r\n\r\n"
            return headers.toByteArray(Charsets.UTF_8) + bytes
        }

        fun redirectResponse(location: String): ByteArray {
            return (
                "HTTP/1.1 302 Found\r\n" +
                    "Location: $location\r\n" +
                    "Cache-Control: no-store\r\n" +
                    "Content-Length: 0\r\n" +
                    "Connection: close\r\n\r\n"
                ).toByteArray(Charsets.UTF_8)
        }
    }
}
