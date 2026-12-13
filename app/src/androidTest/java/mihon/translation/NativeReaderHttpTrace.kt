package mihon.translation

import android.os.SystemClock
import li.joye.yakuyomi.engine.Detector
import li.joye.yakuyomi.engine.Inpainter
import li.joye.yakuyomi.engine.LlmTranslator
import li.joye.yakuyomi.engine.Ocr
import li.joye.yakuyomi.engine.Pipeline
import li.joye.yakuyomi.engine.TranslationEngine
import okhttp3.Call
import okhttp3.Connection
import okhttp3.EventListener
import okhttp3.Handshake
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy

/** Read-only OkHttp client observation counters; never conflated with logical batches or server receipts. */
internal data class ReaderHttpCounts(val calls: Int, val exchanges: Int, val droppedCalls: Int)

/** An opt-in observer of the same private factory owner used by the real Reader menu. */
internal class NativeReaderHttpTrace {
    private val observer = ReaderHttpTransportObserver()

    @Volatile
    private var installed: ObservedOwnedLlmClient? = null

    @Volatile
    private var creations = 0

    @Volatile
    private var ownerVerified = false

    @Volatile
    private var nativeOwnersVerified = false

    @Volatile
    private var hookFailure: String? = null

    fun counts(): ReaderHttpCounts = observer.counts()

    fun engineCreated(engine: TranslationEngine) {
        try {
            check(++creations == 1) { "SINGLE_READER_ENGINE_GENERATION_REQUIRED" }
            val pipeline = checkNotNull(engine as? Pipeline) { "ACTUAL_FACTORY_PIPELINE_REQUIRED" }
            val llm = checkNotNull(traceField(pipeline, "translator") as? LlmTranslator)
            check(traceField(pipeline, "ownedLlmTranslator") === llm) { "FACTORY_OWNED_LLM_REQUIRED" }
            ownerVerified = true
            val native = listOf(
                checkNotNull(traceField(pipeline, "detector") as? Detector),
                checkNotNull(traceField(pipeline, "ocr") as? Ocr),
                checkNotNull(traceField(pipeline, "inpainter") as? Inpainter),
            )
            check(native.all { traceField(it, "ncnnHandle") as Long != 0L }) { "LIVE_NATIVE_OWNERS_REQUIRED" }
            nativeOwnersVerified = true
            installed = ObservedOwnedLlmClient.attach(llm, observer)
        } catch (failure: Exception) {
            hookFailure = ReaderHttpTransportObserver.safeFailure(failure)
            throw failure
        }
    }

    /** Scope.close has already awaited its own jobs and shut down the owning Pipeline. */
    fun finishAfterScopeClose(scopeClosed: Boolean): JSONObject {
        val client = installed
        // Drop the retained owner even if a scalar snapshot or reflection check fails.
        installed = null
        val observed = observer.snapshot()
        val closed = client?.closedState() ?: JSONObject().put("observed", false)
        val complete = scopeClosed && creations == 1 && ownerVerified && nativeOwnersVerified &&
            hookFailure == null && client != null && observed.getBoolean("complete") &&
            closed.optBoolean("sameOwnedTransport") && closed.optBoolean("quiescent") &&
            closed.optBoolean("poolEmpty") && closed.optBoolean("executorShutdown") &&
            closed.optBoolean("idleCallbackReleased")
        val result = JSONObject().put("schemaVersion", 1)
            .put("scope", "SAME_PRIVATE_READER_FACTORY_LLM_TRANSPORT")
            .put("collectionComplete", complete).put("engineCreationsObserved", creations)
            .put("factoryOwnedLlmVerified", ownerVerified).put("nativeOwnersVerifiedAtCreation", nativeOwnersVerified)
            .put("hookFailure", hookFailure ?: JSONObject.NULL)
            .put("transportSettingsPreserved", client != null).put("ownedClientAfterScopeClose", closed)
            .put("timeoutsMs", client?.timeouts() ?: JSONObject.NULL)
            .put("transport", observed).put("requestBodiesReadOrSerializedByObserver", false)
            .put("addressesHeadersCredentialsOrTextRecorded", false)
            .put("logicalPageRequestsMeasured", false).put("serverReceiptProven", false)
            .put("extraRequestsRetriesOrTimeoutChanges", false)
        return result
    }
}

/** The derived client uses exactly the original owner's pool, dispatcher and idle callback. */
internal class ObservedOwnedLlmClient private constructor(
    private val translator: LlmTranslator,
    private val original: OkHttpClient,
    private val observed: OkHttpClient,
    private val originalIdleCallback: Runnable?,
) {
    fun timeouts(): JSONObject = JSONObject().put("connect", observed.connectTimeoutMillis)
        .put("read", observed.readTimeoutMillis).put("write", observed.writeTimeoutMillis)
        .put("call", observed.callTimeoutMillis)

    fun closedState(): JSONObject {
        val same = traceField(translator, "client") === observed &&
            original.dispatcher === observed.dispatcher && original.connectionPool === observed.connectionPool
        val dispatcher = observed.dispatcher
        return JSONObject().put("observed", true).put("sameOwnedTransport", same)
            .put("quiescent", dispatcher.queuedCallsCount() == 0 && dispatcher.runningCallsCount() == 0)
            .put("poolEmpty", observed.connectionPool.connectionCount() == 0)
            .put("executorShutdown", dispatcher.executorService.isShutdown)
            .put("executorTerminated", dispatcher.executorService.isTerminated)
            .put("idleCallbackReleased", dispatcher.idleCallback == null)
            .put("idleCallbackWasPresentAtInstall", originalIdleCallback != null)
    }

    companion object {
        fun attach(translator: LlmTranslator, observer: EventListener.Factory): ObservedOwnedLlmClient {
            val original = checkNotNull(traceField(translator, "client") as? OkHttpClient)
            val idleCallback = original.dispatcher.idleCallback
            check(traceField(translator, "ownedDispatcher") === original.dispatcher)
            check(traceField(translator, "ownedConnectionPool") === original.connectionPool)
            check(traceField(translator, "transportIdleCallback") === idleCallback)
            val derived = original.newBuilder().eventListenerFactory(observer).build()
            requireSameTransport(original, derived)
            check(derived.dispatcher.idleCallback === idleCallback) { "OWNED_IDLE_CALLBACK_CHANGED" }
            LlmTranslator::class.java.getDeclaredField("client").apply { isAccessible = true }
                .set(translator, derived)
            check(traceField(translator, "client") === derived) { "OBSERVED_CLIENT_NOT_INSTALLED" }
            return ObservedOwnedLlmClient(translator, original, derived, idleCallback)
        }

        private fun requireSameTransport(before: OkHttpClient, after: OkHttpClient) {
            check(before.connectTimeoutMillis == after.connectTimeoutMillis)
            check(before.readTimeoutMillis == after.readTimeoutMillis)
            check(before.callTimeoutMillis == after.callTimeoutMillis)
            check(before.writeTimeoutMillis == after.writeTimeoutMillis)
            check(before.dispatcher === after.dispatcher && before.connectionPool === after.connectionPool)
            check(
                before.sslSocketFactory === after.sslSocketFactory &&
                    before.hostnameVerifier === after.hostnameVerifier,
            )
            check(
                before.dns === after.dns && before.proxy == after.proxy &&
                    before.proxySelector === after.proxySelector,
            )
            check(
                before.authenticator === after.authenticator &&
                    before.proxyAuthenticator === after.proxyAuthenticator,
            )
            check(before.cookieJar === after.cookieJar && before.cache === after.cache)
            check(
                before.followRedirects == after.followRedirects &&
                    before.followSslRedirects == after.followSslRedirects,
            )
            check(
                before.retryOnConnectionFailure == after.retryOnConnectionFailure &&
                    before.protocols == after.protocols,
            )
            check(
                before.connectionSpecs == after.connectionSpecs &&
                    before.certificatePinner == after.certificatePinner,
            )
            check(before.interceptors == after.interceptors && before.networkInterceptors == after.networkInterceptors)
            check(after.eventListenerFactory !== before.eventListenerFactory)
        }
    }
}

/** Stores only bounded primitive/enum events; Call/Request/Response/exception objects never escape callbacks. */
internal class ReaderHttpTransportObserver(
    private val clock: () -> Long = SystemClock::elapsedRealtimeNanos,
) : EventListener.Factory {
    private data class Row(
        val call: Int,
        val phase: String,
        val elapsedNs: Long,
        val byteCount: Long?,
        val statusCode: Int?,
        val failure: String?,
        val protocol: String?,
    )

    private val started = clock()
    private val rows = ArrayList<Row>()
    private val startedCalls = HashSet<Int>()
    private val terminalCalls = HashSet<Int>()
    private var calls = 0
    private var exchanges = 0
    private var droppedCalls = 0
    private var droppedEvents = 0
    private var failures = 0

    @Synchronized
    override fun create(call: Call): EventListener {
        if (calls >= MAX_CALLS) {
            droppedCalls++
            return EventListener.NONE
        }
        val ordinal = ++calls
        return object : EventListener() {
            override fun callStart(call: Call) = event(ordinal, "CALL_START")
            override fun dnsStart(call: Call, domainName: String) = event(ordinal, "DNS_START")
            override fun dnsEnd(call: Call, domainName: String, inetAddressList: List<java.net.InetAddress>) =
                event(ordinal, "DNS_END")
            override fun connectStart(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy) =
                event(ordinal, "CONNECT_START")
            override fun secureConnectStart(call: Call) = event(ordinal, "TLS_START")
            override fun secureConnectEnd(call: Call, handshake: Handshake?) = event(ordinal, "TLS_END")
            override fun connectEnd(call: Call, address: InetSocketAddress, proxy: Proxy, protocol: Protocol?) =
                event(ordinal, "CONNECT_END", protocol = protocol?.name)
            override fun connectFailed(
                call: Call,
                address: InetSocketAddress,
                proxy: Proxy,
                protocol: Protocol?,
                ioe: IOException,
            ) = event(ordinal, "CONNECT_FAILED", failure = safeFailure(ioe), protocol = protocol?.name)
            override fun connectionAcquired(call: Call, connection: Connection) =
                event(ordinal, "CONNECTION_ACQUIRED", protocol = connection.protocol().name)
            override fun connectionReleased(call: Call, connection: Connection) =
                event(ordinal, "CONNECTION_RELEASED")
            override fun requestHeadersStart(call: Call) = event(ordinal, "REQUEST_HEADERS_START")
            override fun requestHeadersEnd(call: Call, request: Request) = event(ordinal, "REQUEST_HEADERS_END")
            override fun requestBodyStart(call: Call) = event(ordinal, "REQUEST_BODY_START")
            override fun requestBodyEnd(call: Call, byteCount: Long) =
                event(ordinal, "REQUEST_BODY_END", byteCount = byteCount)
            override fun requestFailed(call: Call, ioe: IOException) =
                event(ordinal, "REQUEST_FAILED", failure = safeFailure(ioe))
            override fun responseHeadersStart(call: Call) = event(ordinal, "RESPONSE_HEADERS_START")
            override fun responseHeadersEnd(call: Call, response: Response) =
                event(ordinal, "RESPONSE_HEADERS_END", statusCode = response.code)
            override fun responseBodyStart(call: Call) = event(ordinal, "RESPONSE_BODY_START")
            override fun responseBodyEnd(call: Call, byteCount: Long) =
                event(ordinal, "RESPONSE_BODY_END", byteCount = byteCount)
            override fun responseFailed(call: Call, ioe: IOException) =
                event(ordinal, "RESPONSE_FAILED", failure = safeFailure(ioe))
            override fun callEnd(call: Call) = event(ordinal, "CALL_END")
            override fun callFailed(call: Call, ioe: IOException) =
                event(ordinal, "CALL_FAILED", failure = safeFailure(ioe))
        }
    }

    @Synchronized
    private fun event(
        call: Int,
        phase: String,
        byteCount: Long? = null,
        statusCode: Int? = null,
        failure: String? = null,
        protocol: String? = null,
    ) {
        try {
            when (phase) {
                "CALL_START" -> if (!startedCalls.add(call)) failures++
                "CALL_END", "CALL_FAILED" -> if (!terminalCalls.add(call) || call !in startedCalls) failures++
                "REQUEST_HEADERS_END" -> exchanges++
            }
            if ((byteCount != null && byteCount < 0) || (statusCode != null && statusCode !in 100..999)) {
                failures++
                return
            }
            if (rows.size >= MAX_EVENTS) {
                droppedEvents++
                return
            }
            val elapsed = clock() - started
            if (elapsed < 0) {
                failures++
                return
            }
            rows += Row(call, phase, elapsed, byteCount, statusCode, failure, protocol)
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            failures++
        }
    }

    @Synchronized
    fun counts(): ReaderHttpCounts = ReaderHttpCounts(calls, exchanges, droppedCalls)

    @Synchronized
    fun snapshot(): JSONObject = JSONObject().put("clock", "elapsedRealtimeNanos")
        .put("httpCallsObserved", calls).put("httpExchangesObserved", exchanges)
        .put("startedCalls", startedCalls.size).put("terminalCalls", terminalCalls.size)
        .put("droppedCalls", droppedCalls).put("droppedEvents", droppedEvents).put("observerFailures", failures)
        .put("maxCalls", MAX_CALLS).put("maxEvents", MAX_EVENTS)
        .put(
            "complete",
            calls in 1..MAX_CALLS && calls == startedCalls.size && startedCalls == terminalCalls &&
                droppedCalls == 0 && droppedEvents == 0 && failures == 0,
        )
        .put("requestBodyByteCountMeaning", "OKHTTP_REQUEST_BODY_END_NOT_WIRE_TOTAL_OR_SERVER_RECEIPT")
        .put("responseHeadersStartMeaning", "HEADER_READ_STARTED_NOT_FIRST_RESPONSE_BYTE")
        .put(
            "events",
            JSONArray(
                rows.map { row ->
                    JSONObject().put("call", row.call).put("phase", row.phase).put("elapsedNs", row.elapsedNs).also {
                        row.byteCount?.let { value -> it.put("byteCount", value) }
                        row.statusCode?.let { value -> it.put("statusCode", value) }
                        row.failure?.let { value -> it.put("failure", value) }
                        row.protocol?.let { value -> it.put("protocol", value) }
                    }
                },
            ),
        )

    companion object {
        private const val MAX_CALLS = 8
        private const val MAX_EVENTS = 256

        fun safeFailure(error: Throwable): String = when (error) {
            is kotlinx.coroutines.CancellationException -> "CANCELLED"
            is java.net.SocketTimeoutException -> "SOCKET_TIMEOUT"
            is java.io.InterruptedIOException -> "INTERRUPTED_IO"
            is java.net.UnknownHostException -> "DNS"
            is javax.net.ssl.SSLException -> "TLS"
            is java.net.SocketException -> "SOCKET"
            is IOException -> "IO"
            is AssertionError -> "ASSERTION"
            else -> "OTHER"
        }
    }
}

private fun traceField(owner: Any, name: String): Any? = owner.javaClass.getDeclaredField(name).apply {
    isAccessible = true
}.get(owner)
