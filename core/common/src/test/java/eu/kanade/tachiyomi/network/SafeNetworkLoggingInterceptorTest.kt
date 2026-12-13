package eu.kanade.tachiyomi.network

import eu.kanade.tachiyomi.network.interceptor.SafeNetworkLoggingInterceptor
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

class SafeNetworkLoggingInterceptorTest {

    @Test
    fun `dynamic toggle disables and enables logging without recreating client`() {
        val enabled = AtomicBoolean(false)
        val logs = CopyOnWriteArrayList<String>()

        withLoopbackServer(
            handler = {
                httpResponse(
                    statusLine = "HTTP/1.1 200 OK",
                    headers = listOf("Content-Type: application/json"),
                    body = """{"ok":true}""",
                )
            },
        ) { port ->
            val client = OkHttpClient.Builder()
                .addNetworkInterceptor(SafeNetworkLoggingInterceptor(isEnabled = enabled::get, log = logs::add))
                .build()

            client.newCall(Request.Builder().url("http://127.0.0.1:$port/ping").build()).execute().use {
                assertEquals(200, it.code)
            }
            assertTrue(logs.isEmpty(), "Expected no logs while disabled")

            enabled.set(true)
            client.newCall(Request.Builder().url("http://127.0.0.1:$port/ping").build()).execute().use {
                assertEquals(200, it.code)
            }
            assertTrue(logs.any { "--> GET http://127.0.0.1:$port" in it })
            assertTrue(logs.any { "<-- 200 http://127.0.0.1:$port" in it })

            val countWhenEnabled = logs.size
            enabled.set(false)
            client.newCall(Request.Builder().url("http://127.0.0.1:$port/ping").build()).execute().use {
                assertEquals(200, it.code)
            }
            assertEquals(countWhenEnabled, logs.size, "Expected no new logs after disabling dynamically")
        }
    }

    @Test
    fun `never logs request headers, sensitive response headers, query params, userinfo, or fragments`() {
        val logs = CopyOnWriteArrayList<String>()
        var requestCount = 0

        withLoopbackServer(
            handler = { path ->
                requestCount++
                if (path.startsWith("/api/Plugin/authenticate")) {
                    httpResponse(
                        statusLine = "HTTP/1.1 302 Found",
                        headers = listOf(
                            "Location: /callback?code=SECRET_OAUTH_CODE&state=SECRET_STATE",
                            "Set-Cookie: session=SECRET_SET_COOKIE; HttpOnly",
                            "X-Response-Token: SECRET_RESP_HEADER",
                            "WWW-Authenticate: Bearer realm=\"SECRET_REALM\"",
                            "CF-Ray: 123456-ICN",
                        ),
                        body = "",
                    )
                } else {
                    httpResponse(
                        statusLine = "HTTP/1.1 200 OK",
                        headers = listOf(
                            "Content-Type: application/json; charset=utf-8",
                            "Retry-After: 30",
                            "Set-Cookie: cf_clearance=SECRET_CF_COOKIE",
                            "X-Server-Secret: SECRET_SERVER_TOKEN",
                        ),
                        body = """{"status":"ok"}""",
                    )
                }
            },
        ) { port ->
            val staticCookieJar = object : CookieJar {
                override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) = Unit
                override fun loadForRequest(url: HttpUrl): List<Cookie> {
                    return listOf(
                        Cookie.Builder()
                            .name("SESSION")
                            .value("SECRET_COOKIE_JAR_VALUE")
                            .domain(url.host)
                            .path("/")
                            .build(),
                    )
                }
            }

            val client = OkHttpClient.Builder()
                .cookieJar(staticCookieJar)
                .addInterceptor { chain ->
                    val authed = chain.request().newBuilder()
                        .header("Authorization", "Bearer SECRET_BEARER_TOKEN")
                        .header("auth", "SECRET_HIKKA_TOKEN")
                        .header("X-Algolia-API-Key", "SECRET_ALGOLIA_KEY")
                        .header("X-Custom-Extension-Key", "SECRET_EXT_HEADER")
                        .build()
                    chain.proceed(authed)
                }
                .addNetworkInterceptor(SafeNetworkLoggingInterceptor(isEnabled = { true }, log = logs::add))
                .build()

            val request = Request.Builder()
                .url(
                    "http://SECRET_USER:SECRET_PASS@127.0.0.1:$port" +
                        "/api/Plugin/authenticate?apiKey=SECRET_KAVITA_KEY&pluginName=Tachiyomi-Kavita#SECRET_FRAGMENT",
                )
                .post("{}".toRequestBody("application/json; charset=utf-8".toMediaType()))
                .build()

            client.newCall(request).execute().use { response ->
                assertEquals(200, response.code)
            }
            assertEquals(2, requestCount)

            val joined = logs.joinToString("\n")
            val forbiddenSecrets = listOf(
                "SECRET_BEARER_TOKEN",
                "SECRET_HIKKA_TOKEN",
                "SECRET_ALGOLIA_KEY",
                "SECRET_EXT_HEADER",
                "SECRET_COOKIE_JAR_VALUE",
                "SECRET_SET_COOKIE",
                "SECRET_CF_COOKIE",
                "SECRET_OAUTH_CODE",
                "SECRET_STATE",
                "SECRET_RESP_HEADER",
                "SECRET_REALM",
                "SECRET_SERVER_TOKEN",
                "SECRET_USER",
                "SECRET_PASS",
                "SECRET_KAVITA_KEY",
                "SECRET_FRAGMENT",
                "apiKey=",
                "pluginName=",
                "Authorization:",
                "Cookie:",
                "Set-Cookie:",
                "Location:",
                "WWW-Authenticate:",
                "X-Custom-Extension-Key:",
            )
            for (forbidden in forbiddenSecrets) {
                assertFalse(
                    joined.contains(forbidden, ignoreCase = true),
                    "Log leaked forbidden token: $forbidden\n$joined",
                )
            }

            assertTrue("--> POST http://127.0.0.1:$port" in joined)
            assertTrue("<-- 302 http://127.0.0.1:$port" in joined)
            assertTrue("CF-Ray: 123456-ICN" in joined)
            assertTrue("--> GET http://127.0.0.1:$port" in joined)
            assertTrue("<-- 200 http://127.0.0.1:$port" in joined)
            assertTrue("Content-Type: application/json; charset=utf-8" in joined)
            assertTrue("Retry-After: 30" in joined)
        }
    }

    @Test
    fun `failure logs exception class name and sanitized URL without leaking raw message`() {
        val logs = CopyOnWriteArrayList<String>()
        val client = OkHttpClient.Builder()
            .addInterceptor(SafeNetworkLoggingInterceptor(isEnabled = { true }, log = logs::add))
            .addInterceptor {
                throw IOException("Failed https://u:p@example.com/auth?apiKey=SECRET_ERR_KEY")
            }
            .build()

        val request = Request.Builder()
            .url("https://user:pass@example.com:443/api/login?token=SECRET_URL_TOKEN")
            .build()

        assertThrows(IOException::class.java) {
            client.newCall(request).execute()
        }

        val joined = logs.joinToString("\n")
        assertTrue("HTTP FAILED (IOException) GET https://example.com" in joined)
        assertFalse("SECRET_ERR_KEY" in joined)
        assertFalse("SECRET_URL_TOKEN" in joined)
        assertFalse("user:pass" in joined)
    }

    @Test
    fun `url sanitizers strip userinfo, query, fragment, and normalize default ports and ipv6`() {
        assertEquals(
            "https://example.com",
            sanitizeUrlForLog("https://user:pass@example.com:443/path/item?apiKey=secret#frag".toHttpUrl()),
        )
        assertEquals(
            "http://example.com:8080",
            sanitizeUrlForLog("http://example.com:8080/path?token=1".toHttpUrl()),
        )
        assertEquals(
            "https://[::1]:8443",
            sanitizeUrlForLog("https://[::1]:8443/test?key=secret".toHttpUrl()),
        )
        assertEquals("about:blank", sanitizeUrlStringForLog("about:blank"))
        assertEquals("<redacted-url>", sanitizeUrlStringForLog("data:text/html;base64,SGVsbG8="))
        assertEquals("<redacted:intent>", sanitizeUrlStringForLog("intent://scan/#Intent;scheme=zxing;end"))
        assertEquals("<redacted:https>", sanitizeUrlStringForLog("https://user:secret@bad host/private/path"))
        assertEquals(
            "Loaded https://kavita.example and https://host:8443 done",
            redactUrlsInLogMessage(
                "Loaded https://kavita.example/api/image?apiKey=SECRET1 and " +
                    "https://u:p@host:8443/cover.jpg?token=SECRET2#frag done",
            ),
        )
    }

    private fun withLoopbackServer(
        handler: (String) -> ByteArray,
        block: (Int) -> Unit,
    ) {
        val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val worker = thread(isDaemon = true) {
            while (!server.isClosed) {
                val socket = try {
                    server.accept()
                } catch (_: IOException) {
                    break
                }
                socket.use { conn ->
                    conn.soTimeout = 5_000
                    val reader = BufferedReader(InputStreamReader(conn.getInputStream(), Charsets.UTF_8))
                    val requestLine = reader.readLine() ?: return@use
                    val path = requestLine.split(' ').getOrNull(1).orEmpty()
                    var contentLength = 0
                    while (true) {
                        val header = reader.readLine()
                        if (header.isNullOrEmpty()) break
                        if (header.startsWith("Content-Length:", ignoreCase = true)) {
                            contentLength = header.substringAfter(':').trim().toIntOrNull() ?: 0
                        }
                    }
                    if (contentLength > 0) {
                        val sink = CharArray(contentLength)
                        var read = 0
                        while (read < contentLength) {
                            val count = reader.read(sink, read, contentLength - read)
                            if (count < 0) break
                            read += count
                        }
                    }
                    val response = handler(path)
                    conn.getOutputStream().write(response)
                    conn.getOutputStream().flush()
                }
            }
        }
        try {
            block(server.localPort)
        } finally {
            server.close()
            worker.join(2_000)
        }
    }

    private fun httpResponse(statusLine: String, headers: List<String>, body: String): ByteArray {
        val bodyBytes = body.toByteArray(Charsets.UTF_8)
        val headerBlock = buildString {
            append(statusLine).append("\r\n")
            for (header in headers) {
                append(header).append("\r\n")
            }
            append("Content-Length: ").append(bodyBytes.size).append("\r\n")
            append("Connection: close\r\n\r\n")
        }
        return headerBlock.toByteArray(Charsets.UTF_8) + bodyBytes
    }
}
