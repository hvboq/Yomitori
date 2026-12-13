package mihon.translation

import android.graphics.Bitmap
import android.os.Bundle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import eu.kanade.tachiyomi.data.translation.TranslationEngineService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import li.joye.yakuyomi.engine.InternalEngineApi
import li.joye.yakuyomi.engine.LlmTranslator
import li.joye.yakuyomi.engine.OcrSelectionDiagnostics
import li.joye.yakuyomi.engine.PageResult
import li.joye.yakuyomi.engine.TranslationEngine
import li.joye.yakuyomi.engine.TranslatorConfig
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID

/** Model-free loopback/callback controls; never reads user settings or calls the configured server. */
@RunWith(AndroidJUnit4::class)
class NativeReaderHttpTraceTest {
    @Test(timeout = 30_000)
    fun loopbackTransportRecordsBytesAndStatusWithoutSecretsAndKeepsOwnedClose(): Unit = runBlocking(Dispatchers.IO) {
        requireAudit()
        val sentinel = UUID.randomUUID().toString()
        val key = "synthetic-key-$sentinel"
        val text = "synthetic-body-$sentinel"
        val observer = ReaderHttpTransportObserver()
        val server = OneResponseServer()
        var translator: LlmTranslator? = null
        var installed: ObservedOwnedLlmClient? = null
        var failure: Throwable? = null
        try {
            val owner = LlmTranslator(
                key,
                TranslatorConfig(
                    provider = "custom",
                    apiBase = "${server.base}/synthetic-path-$sentinel/v1",
                    model = "synthetic-http-trace-control",
                    fromLangName = "English",
                    toLangName = "Korean",
                    sampleSource = "",
                    sampleTarget = "",
                    thinking = false,
                ),
            )
            translator = owner
            installed = ObservedOwnedLlmClient.attach(owner, observer)
            val result = owner.translateDetailed(listOf(text, "A second neutral sentence."))
            assertNull(result.error)
            assertNull(result.failure)
            assertEquals(listOf("안녕하세요.", "좋아요."), result.translations)
        } catch (caught: Throwable) {
            failure = caught
        } finally {
            try {
                translator?.close()
            } catch (cleanup: Throwable) {
                failure?.addSuppressed(cleanup) ?: run { failure = cleanup }
            }
            try {
                server.close()
            } catch (cleanup: Throwable) {
                failure?.addSuppressed(cleanup) ?: run { failure = cleanup }
            }
        }
        failure?.let { throw it }
        val attached = checkNotNull(installed)
        withTimeout(5_000) {
            while (!attached.closedState().getBoolean("executorShutdown") ||
                !attached.closedState().getBoolean("quiescent") || !attached.closedState().getBoolean("poolEmpty")
            ) {
                delay(10)
            }
        }
        server.failure?.let { throw AssertionError("SYNTHETIC_LOOPBACK_FAILED", it) }
        assertTrue(server.requestBodyBytes in 1..131_072)
        val trace = observer.snapshot()
        assertTrue(trace.getBoolean("complete"))
        assertEquals(1, trace.getInt("httpCallsObserved"))
        assertEquals(1, trace.getInt("httpExchangesObserved"))
        val events = trace.getJSONArray("events")
        val rows = (0 until events.length()).map { events.getJSONObject(it) }
        assertEquals(
            server.requestBodyBytes,
            rows.single { it.getString("phase") == "REQUEST_BODY_END" }.getLong("byteCount"),
        )
        assertEquals(200, rows.single { it.getString("phase") == "RESPONSE_HEADERS_END" }.getInt("statusCode"))
        assertEquals(1, rows.count { it.getString("phase") == "CALL_END" })
        assertEquals(0, rows.count { it.getString("phase") == "CALL_FAILED" })
        val serialized = trace.toString()
        for (privateValue in listOf(sentinel, key, text, server.base, "127.0.0.1", "Authorization")) {
            assertFalse("CONTENT_FREE_OBSERVER_REQUIRED", serialized.contains(privateValue))
        }
        val closed = attached.closedState()
        assertTrue(closed.getBoolean("sameOwnedTransport"))
        assertTrue(closed.getBoolean("idleCallbackWasPresentAtInstall"))
        assertTrue(closed.getBoolean("idleCallbackReleased"))
        assertTrue(closed.getBoolean("executorShutdown"))
        emit("loopback", trace.put("ownedClose", closed).put("passed", true))
    }

    @Test(timeout = 15_000)
    fun boundedCollectorMarksDroppedEventsAndObserverErrorsIncomplete(): Unit = runBlocking {
        requireAudit()
        val client = OkHttpClient()
        try {
            val call = client.newCall(Request.Builder().url("http://127.0.0.1/unexecuted-private-value").build())
            val observer = ReaderHttpTransportObserver()
            val listener = observer.create(call)
            listener.callStart(call)
            repeat(300) { listener.requestHeadersStart(call) }
            listener.callEnd(call)
            val truncated = observer.snapshot()
            assertEquals(256, truncated.getJSONArray("events").length())
            assertTrue(truncated.getInt("droppedEvents") > 0)
            assertFalse(truncated.getBoolean("complete"))
            var failClock = false
            val broken = ReaderHttpTransportObserver {
                check(!failClock) { "synthetic-private-clock-message" }
                0L
            }
            failClock = true
            val brokenListener = broken.create(call)
            brokenListener.callStart(call)
            brokenListener.callEnd(call)
            val failed = broken.snapshot()
            assertTrue(failed.getInt("observerFailures") > 0)
            assertFalse(failed.getBoolean("complete"))
            assertFalse(failed.toString().contains("synthetic-private-clock-message"))
            val capped = ReaderHttpTransportObserver()
            repeat(9) {
                val created = capped.create(call)
                created.callStart(call)
                created.callEnd(call)
            }
            assertEquals(8, capped.snapshot().getInt("httpCallsObserved"))
            assertEquals(1, capped.snapshot().getInt("droppedCalls"))
            assertFalse(capped.snapshot().getBoolean("complete"))
            emit("bounds", JSONObject().put("passed", true).put("eventLimit", 256).put("callLimit", 8))
        } finally {
            client.connectionPool.evictAll()
            client.dispatcher.executorService.shutdown()
        }
    }

    @OptIn(InternalEngineApi::class)
    @Test(timeout = 15_000)
    fun transportOnlyHookKeepsOcrOffAndPreservesCancellationAndFatalSignals(): Unit = runBlocking {
        requireAudit()
        var nativeOrPageCalls = 0
        val fake = object : TranslationEngine {
            override suspend fun translatePage(page: Bitmap): PageResult {
                nativeOrPageCalls++
                error("UNEXPECTED_PAGE_CALL")
            }
            override fun warmUp() {
                nativeOrPageCalls++
            }
            override fun close() {
                nativeOrPageCalls++
            }
        }
        var observed: TranslationEngine? = null
        val transport = TranslationEngineService.DiagnosticCapture.transportOnly { observed = it }
        assertNull(transport.ocrSelection)
        transport.observeCreatedEngine(fake)
        assertSame(fake, observed)
        assertNull(transport.engineObservationFailureClass)
        val ordinary = TranslationEngineService.DiagnosticCapture.transportOnly { error("synthetic-private-message") }
        ordinary.observeCreatedEngine(fake)
        assertEquals(IllegalStateException::class.java.name, ordinary.engineObservationFailureClass)
        val cancelled = CancellationException("synthetic cancellation")
        val cancelCapture = TranslationEngineService.DiagnosticCapture.transportOnly { throw cancelled }
        var caught: Throwable? = null
        try {
            cancelCapture.observeCreatedEngine(fake)
        } catch (signal: Throwable) {
            caught = signal
        }
        assertSame(cancelled, caught)
        assertNull(cancelCapture.engineObservationFailureClass)
        val fatal = AssertionError("synthetic fatal signal")
        val fatalCapture = TranslationEngineService.DiagnosticCapture.transportOnly { throw fatal }
        caught = null
        try {
            fatalCapture.observeCreatedEngine(fake)
        } catch (signal: Throwable) {
            caught = signal
        }
        assertSame(fatal, caught)
        assertNull(fatalCapture.engineObservationFailureClass)
        var inputCalls = 0
        val oldCapture = TranslationEngineService.DiagnosticCapture(
            OcrSelectionDiagnostics(1, 32),
        ) { _, _ -> inputCalls++ }
        oldCapture.observeCreatedEngine(fake)
        assertEquals(0, inputCalls)
        val bitmap = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
        try {
            oldCapture.observeStoredPageInput(bitmap, false)
        } finally {
            bitmap.recycle()
        }
        assertEquals(1, inputCalls)
        assertEquals(0, nativeOrPageCalls)
        emit(
            "capture",
            JSONObject().put("passed", true).put("ocrCollectorForTransport", false).put("nativeOrPageCalls", 0),
        )
    }

    private fun requireAudit() = check(
        InstrumentationRegistry.getInstrumentation().targetContext.packageName == "app.yomitori.yakuyomi.audit",
    ) { "ISOLATED_AUDIT_REQUIRED" }

    private fun emit(control: String, report: JSONObject) {
        InstrumentationRegistry.getInstrumentation().sendStatus(
            2,
            Bundle().apply { putString("nativeReaderHttpTraceRegression", report.put("control", control).toString()) },
        )
    }

    private class OneResponseServer : AutoCloseable {
        private val socket = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val base = "http://127.0.0.1:${socket.localPort}"

        @Volatile private var active: Socket? = null

        @Volatile var failure: Throwable? = null
            private set

        @Volatile var requestBodyBytes = 0L
            private set
        private val worker = Thread {
            try {
                socket.accept().use { peer ->
                    active = peer
                    peer.soTimeout = 10_000
                    val input = peer.getInputStream()
                    val header = ByteArrayOutputStream()
                    var tail = 0
                    while (tail != 0x0d0a0d0a) {
                        val next = input.read()
                        check(next >= 0 && header.size() < 16_384) { "BOUNDED_SYNTHETIC_HEADERS_REQUIRED" }
                        header.write(next)
                        tail = (tail shl 8) or next
                    }
                    val length = Regex("(?im)^Content-Length: ([0-9]+)\\s*$")
                        .find(header.toString(Charsets.US_ASCII.name()))?.groupValues?.get(1)?.toInt()
                    check(length != null && length in 1..131_072) { "BOUNDED_SYNTHETIC_BODY_REQUIRED" }
                    var remaining = length
                    val buffer = ByteArray(4096)
                    while (remaining > 0) {
                        val count = input.read(buffer, 0, minOf(remaining, buffer.size))
                        check(count > 0) { "COMPLETE_SYNTHETIC_BODY_REQUIRED" }
                        requestBodyBytes += count
                        remaining -= count
                    }
                    buffer.fill(0)
                    header.reset()
                    val body = "{\"choices\":[{\"message\":{\"content\":\"<|1|>안녕하세요.\\n<|2|>좋아요.\"}}]}"
                        .toByteArray(Charsets.UTF_8)
                    peer.getOutputStream().apply {
                        write(
                            (
                                "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n" +
                                    "Content-Length: ${body.size}\r\nConnection: close\r\n\r\n"
                                )
                                .toByteArray(Charsets.US_ASCII),
                        )
                        write(body)
                        flush()
                    }
                }
            } catch (caught: Throwable) {
                failure = caught
            } finally {
                active = null
            }
        }.apply {
            name = "native-reader-http-loopback"
            isDaemon = true
            start()
        }

        override fun close() {
            socket.close()
            // A normal request reaches EOF first; on a failed request close only our own socket.
            active?.close()
            worker.join(5_000)
            check(!worker.isAlive) { "OWNED_LOOPBACK_THREAD_NOT_JOINED" }
        }
    }
}
