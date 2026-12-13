package mihon.source.hitomi

import android.content.Context
import android.os.Bundle
import android.os.Process
import android.system.Os
import android.system.OsConstants
import android.system.StructStat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import mihon.translation.NativeDiagnosticIdleGuard
import okhttp3.Call
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.EventListener
import okhttp3.Handshake
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.dnsoverhttps.DnsOverHttps
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileDescriptor
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CancellationException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException

/** Independent fixed-policy DoH comparison; this does not instrument the production fallback loop. */
@RunWith(AndroidJUnit4::class)
class HitomiDohDiagnosticTest {
    @Test(timeout = 90_000)
    fun compareTwoPinnedResolversForOneMetadataHost() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val arguments = InstrumentationRegistry.getArguments()
        check(arguments.getString("liveHitomiDohDiagnostic") == "true") { "Explicit DoH diagnostic opt-in required" }
        check(context.packageName == "app.yomitori.yakuyomi.audit") { "Isolated audit installation required" }
        val runId = arguments.getString("liveHitomiDohDiagnosticRunId").orEmpty()
        check(
            runId.matches(Regex("[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}")) &&
                UUID.fromString(runId).toString() == runId,
        ) { "Canonical diagnostic UUID required" }
        val started = System.nanoTime()
        val attempts = JSONArray()
        val trace = Trace(started)
        val networkEntries = AtomicInteger()
        val routeRejected = AtomicBoolean()
        val executor = Executors.newFixedThreadPool(2) { task -> Thread(task, "hitomi-doh-probe") }
        val pool = ConnectionPool()
        val report = JSONObject()
            .put("schemaVersion", 1)
            .put("runId", runId)
            .put("passed", false)
            .put("finalized", false)
            .put("attempts", attempts).put("plannedLookups", 2).put("lookupSucceededCount", 0)
            .put("maximumHttpCalls", MAX_CALLS)
            .put("maximumEventsPerCall", MAX_EVENTS)
            .put("maximumNetworkInterceptorEntries", MAX_NETWORK_ENTRIES)
            .put("maximumCallbackEvents", MAX_CALLS * MAX_EVENTS).put("maximumReturnedAddressesPerLookup", MAX_FAMILIES)
            .put("connectTimeoutMs", 10_000).put("readTimeoutMs", 10_000).put("callTimeoutMs", 15_000)
            .put("maximumDnsResponseBytes", 65_536)
            .put("defaultIncludeIpv6Preserved", true)
            .put("defaultConnectionRetryPreserved", true)
            .put("noProxy", true)
            .put("tlsVerificationUnmodified", true)
            .put("redirectsEnabled", false)
            .put("httpCacheEnabled", false)
            .put("ownedDispatcherThreads", 2).put("ownedDispatcherDiffersFromProduction", true)
            .put("productionFallbackLoopInstrumented", false).put("networkFailureIsDiagnosticFailure", false)
            .put("selectedMethodNativeOcrOrInpaintCalls", 0)
            .put("selectedMethodLlmCalls", 0)
            .put("selectedMethodModelWeightReads", 0)
            .put("applicationStartupNativeOrLlmCallsMeasured", false).put("preferenceWritesBySelectedMethod", 0)
            .put("sharedSourceClientMutated", false).put("dnsBodiesRetained", false).put("addressesRetained", false)
            .put("fullUrlsRetained", false).put("queriesRetained", false).put("rawErrorsRetained", false)
            .put("clock", "System.nanoTime").put("causeOfPriorLatencyDetermined", false)
        var owner: PrivateReport? = null
        var client: OkHttpClient? = null
        var failure: Throwable? = null
        var completed = false
        var cleanupPassed = true
        fun remember(error: Throwable) {
            val original = failure
            val controlFlow = error is Error || error is CancellationException || error is InterruptedException
            val originalControlFlow =
                original is Error || original is CancellationException || original is InterruptedException
            if (original == null || (error is Error && original !is Error) || (controlFlow && !originalControlFlow)) {
                if (original != null && original !== error) error.addSuppressed(original)
                failure = error
            } else if (original !== error) {
                original.addSuppressed(error)
            }
        }
        try {
            val privateReport = PrivateReport(context, runId)
            owner = privateReport
            privateReport.checkpoint(report)
            NativeDiagnosticIdleGuard.requireIdle(context)
            report.put("idleBefore", true)
            check(HitomiDohDns.allows(HOST))
            val transport = OkHttpClient.Builder().proxy(Proxy.NO_PROXY)
                .followRedirects(false).followSslRedirects(false)
                .connectTimeout(10, TimeUnit.SECONDS).readTimeout(10, TimeUnit.SECONDS)
                .callTimeout(15, TimeUnit.SECONDS)
                .cache(null).connectionPool(pool).dispatcher(Dispatcher(executor))
                .eventListenerFactory { call ->
                    trace.listener(ENDPOINTS.indexOfFirst { it.first == call.request().url.host })
                }
                .addInterceptor { chain ->
                    val url = chain.request().url
                    if (!(
                            url.isHttps && url.port == 443 && ENDPOINTS.any { it.first == url.host } &&
                                url.encodedPath == "/dns-query" && url.username.isEmpty() &&
                                url.password.isEmpty() && url.fragment == null
                            )
                    ) {
                        routeRejected.set(true)
                        throw IOException("Diagnostic DoH route rejected")
                    }
                    if (trace.overflowed()) throw IOException("Diagnostic call budget exceeded")
                    HitomiDohDns.boundedResponse(chain.proceed(chain.request()))
                }.addNetworkInterceptor { chain ->
                    if (networkEntries.incrementAndGet() > MAX_NETWORK_ENTRIES) {
                        throw IOException("Diagnostic network-entry budget exceeded")
                    }
                    chain.proceed(chain.request())
                }.build().also { client = it }
            for ((index, endpoint) in ENDPOINTS.withIndex()) {
                if (Thread.currentThread().isInterrupted) throw InterruptedException("DoH diagnostic interrupted")
                val row = JSONObject()
                    .put("resolverIndex", index)
                    .put("lookupCompleted", false)
                    .put("lookupSucceeded", false)
                    .put("addressFamilyOrder", JSONObject.NULL)
                    .put("ipv4Count", JSONObject.NULL)
                    .put("ipv6Count", JSONObject.NULL)
                attempts.put(row)
                val lookupStarted = System.nanoTime()
                row.put("startNs", lookupStarted - started)
                try {
                    val addresses = DnsOverHttps.Builder().client(transport)
                        .url(("https://" + endpoint.first + "/dns-query").toHttpUrl())
                        .bootstrapDnsHosts(InetAddress.getByAddress(endpoint.second)).build().lookup(HOST)
                    if (Thread.currentThread().isInterrupted) throw InterruptedException("DoH diagnostic interrupted")
                    check(addresses.size <= MAX_FAMILIES) { "Diagnostic returned-family budget exceeded" }
                    val families = addresses.map {
                        if (it.address.size == 4) {
                            "IPv4"
                        } else if (it.address.size == 16) {
                            "IPv6"
                        } else {
                            "other"
                        }
                    }
                    val succeeded = addresses.isNotEmpty() && addresses.all(HitomiDohDns::isPublicAddress)
                    row.put("addressFamilyOrder", JSONArray(families)).put("ipv4Count", families.count { it == "IPv4" })
                        .put("ipv6Count", families.count { it == "IPv6" }).put("lookupSucceeded", succeeded)
                        .put(
                            "outcome",
                            if (succeeded) {
                                "resolved"
                            } else if (addresses.isEmpty()) {
                                "empty"
                            } else {
                                "nonPublicOrUnsupportedAddress"
                            },
                        )
                    if (succeeded) report.put("lookupSucceededCount", report.getInt("lookupSucceededCount") + 1)
                } catch (error: IOException) {
                    (error.cause as? InterruptedException)?.let {
                        remember(it)
                        throw it
                    }
                    (error.cause as? CancellationException)?.let {
                        remember(it)
                        throw it
                    }
                    if (Thread.currentThread().isInterrupted) {
                        val interrupted = InterruptedException("DoH diagnostic interrupted").apply { initCause(error) }
                        remember(interrupted)
                        throw interrupted
                    }
                    row.put("outcome", "failed").put("errorClass", safeClass(error))
                } catch (error: Throwable) {
                    remember(error)
                    throw error
                } finally {
                    row.put("lookupCompleted", true).put("elapsedNs", System.nanoTime() - lookupStarted)
                    report.put("httpCalls", trace.snapshot()).put("networkInterceptorEntries", networkEntries.get())
                    privateReport.checkpoint(report)
                }
            }
            check(trace.complete() && networkEntries.get() <= MAX_NETWORK_ENTRIES && !routeRejected.get()) {
                "Incomplete bounded DoH observations"
            }
            completed = true
        } catch (error: Throwable) {
            remember(error)
            report.put("harnessErrorClass", safeClass(error))
        } finally {
            val interruptedAtCleanup = Thread.interrupted()
            var cleanupInterrupted = failure as? InterruptedException
            if (interruptedAtCleanup && cleanupInterrupted == null) {
                cleanupInterrupted = InterruptedException("DoH cleanup entered interrupted")
            }
            cleanupInterrupted?.let { remember(it) }
            try {
                fun cleanup(action: () -> Unit) {
                    try {
                        action()
                    } catch (error: Throwable) {
                        cleanupPassed = false
                        report.put("cleanupErrorClass", safeClass(error))
                        if (error is InterruptedException && cleanupInterrupted == null) cleanupInterrupted = error
                        remember(error)
                    }
                }
                cleanup { client?.dispatcher?.cancelAll() }
                cleanup { pool.evictAll() }
                cleanup { executor.shutdownNow() }
                cleanup {
                    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                    while (!executor.isTerminated) {
                        val remaining = deadline - System.nanoTime()
                        if (remaining <= 0) break
                        try {
                            executor.awaitTermination(remaining, TimeUnit.NANOSECONDS)
                        } catch (error: InterruptedException) {
                            if (cleanupInterrupted == null) cleanupInterrupted = error
                            remember(error)
                        }
                    }
                    if (cleanupInterrupted != null) cleanupPassed = false
                    check(executor.isTerminated)
                }
                cleanup { pool.evictAll() }
                cleanup { check(pool.connectionCount() == 0) }
                cleanup {
                    val dispatcher = client?.dispatcher
                    check(
                        dispatcher == null ||
                            (dispatcher.queuedCallsCount() == 0 && dispatcher.runningCallsCount() == 0),
                    )
                }
                cleanup {
                    NativeDiagnosticIdleGuard.requireIdle(context)
                    report.put("idleAfter", true)
                }
                report
                    .put("httpCalls", trace.snapshot())
                    .put("networkInterceptorEntries", networkEntries.get())
                    .put("eventOverflow", trace.overflowed())
                    .put("callbackEventsObserved", trace.callbackCount())
                    .put("routeRejected", routeRejected.get())
                    .put("observationsComplete", trace.complete())
                    .put("ownedTransportCleanupPassed", cleanupPassed)
                    .put("ownedExecutorTerminated", executor.isTerminated)
                    .put("durationNs", System.nanoTime() - started).put("finalized", true)
                    .put(
                        "passed",
                        completed && cleanupPassed && failure == null && trace.complete() &&
                            networkEntries.get() <= MAX_NETWORK_ENTRIES && !routeRejected.get(),
                    )
                try {
                    val raw: ByteArray = checkNotNull(owner).checkpoint(report)
                    instrumentation.sendStatus(
                        2,
                        Bundle().apply {
                            putString(
                                "hitomiDohDiagnosticReport",
                                JSONObject()
                                    .put("schemaVersion", 1)
                                    .put("runId", runId)
                                    .put("relativePath", "files/hitomi-doh-probe-" + runId + "/result.json")
                                    .put("reportBytes", raw.size).put("reportSha256", sha(raw)).put("finalized", true)
                                    .put("passed", report.getBoolean("passed"))
                                    .put("lookupSucceededCount", report.getInt("lookupSucceededCount")).toString(),
                            )
                        },
                    )
                } catch (error: Throwable) {
                    if (error is InterruptedException && cleanupInterrupted == null) cleanupInterrupted = error
                    remember(error)
                    report.put("passed", false).put("reportErrorClass", safeClass(error))
                    try {
                        owner?.checkpoint(report)
                    } catch (reportError: Throwable) {
                        if (reportError is InterruptedException && cleanupInterrupted == null) {
                            cleanupInterrupted = reportError
                        }
                        remember(reportError)
                    }
                }
            } finally {
                if (interruptedAtCleanup || cleanupInterrupted != null) Thread.currentThread().interrupt()
            }
        }
        when (val error = failure) {
            is Error -> throw error
            is CancellationException -> throw error
            is InterruptedException -> throw error
            null -> check(report.getBoolean("passed")) { "DoH diagnostic incomplete" }
            else -> throw AssertionError("DoH diagnostic harness failed; inspect the private UUID report")
        }
    }

    @Test
    fun eventCollectorRejectsMissingTerminalAndOverflowWithoutContent() {
        fun started(): Trace = Trace(System.nanoTime()).also { trace ->
            for (index in 0..1) trace.record(trace.begin(index), "callStart")
        }
        val trace = started()
        check(!trace.complete())
        trace.record(0, "callEnd")
        trace.record(1, "callFailed", errorClass = "IOException")
        check(trace.complete())
        trace.record(0, "connectStart")
        check(!trace.complete())
        val overflow = started()
        repeat(MAX_EVENTS) { overflow.record(0, "connectStart") }
        check(overflow.overflowed() && !overflow.complete())
        val tooManyCalls = started()
        repeat(MAX_CALLS - 1) { tooManyCalls.begin(0) }
        check(tooManyCalls.overflowed() && !tooManyCalls.complete())
        val json = overflow.snapshot().toString()
        check(!json.contains(HOST) && !json.contains("dns-query") && ENDPOINTS.none { json.contains(it.first) })
    }

    private class Trace(private val started: Long) {
        private val rows = mutableListOf<JSONObject>()
        private var overflow = false
        private var invalid = false
        private var callbacks = 0

        @Synchronized
        fun begin(index: Int): Int {
            if (rows.size == MAX_CALLS || index !in ENDPOINTS.indices) {
                overflow = true
                return -1
            }
            rows += JSONObject()
                .put("callIndex", rows.size)
                .put("resolverIndex", index)
                .put("terminal", false)
                .put("events", JSONArray())
            return rows.lastIndex
        }

        @Synchronized
        fun record(index: Int, phase: String, status: Int? = null, errorClass: String? = null) {
            callbacks++
            if (callbacks > MAX_CALLS * MAX_EVENTS) overflow = true
            if (index !in rows.indices) {
                overflow = true
                return
            }
            val row = rows[index]
            val events = row.getJSONArray("events")
            if (row.getBoolean("terminal") || phase !in PHASES) invalid = true
            if (events.length() == MAX_EVENTS) {
                overflow = true
                return
            }
            val event = JSONObject().put("phase", phase).put("atNs", System.nanoTime() - started)
            status?.let { event.put("httpStatus", it) }
            errorClass?.let { event.put("errorClass", it) }
            events.put(event)
            if (phase == "callEnd" || phase == "callFailed") row.put("terminal", true)
        }

        @Synchronized
        fun overflowed(): Boolean = overflow

        @Synchronized
        fun callbackCount(): Int = callbacks

        @Synchronized
        fun snapshot(): JSONArray = JSONArray(rows.map { JSONObject(it.toString()) })

        @Synchronized
        fun complete(): Boolean = !overflow && !invalid &&
            rows.map { it.getInt("resolverIndex") }.toSet() == ENDPOINTS.indices.toSet() && rows.all { row ->
                val events = row.getJSONArray("events")
                row.getBoolean("terminal") && events.length() >= 2 &&
                    events.getJSONObject(0).getString("phase") == "callStart" &&
                    events.getJSONObject(events.length() - 1).getString("phase") in setOf("callEnd", "callFailed") &&
                    (0 until events.length()).count {
                        events.getJSONObject(it).getString("phase") in setOf("callEnd", "callFailed")
                    } == 1
            }

        fun listener(endpointIndex: Int): EventListener {
            val index = begin(endpointIndex)
            return object : EventListener() {
                override fun callStart(call: Call) = record(index, "callStart")
                override fun connectStart(
                    call: Call,
                    inetSocketAddress: InetSocketAddress,
                    proxy: Proxy,
                ) = record(index, "connectStart")
                override fun secureConnectStart(call: Call) = record(index, "secureConnectStart")
                override fun secureConnectEnd(call: Call, handshake: Handshake?) = record(index, "secureConnectEnd")
                override fun connectEnd(
                    call: Call,
                    inetSocketAddress: InetSocketAddress,
                    proxy: Proxy,
                    protocol: Protocol?,
                ) = record(index, "connectEnd")
                override fun connectFailed(
                    call: Call,
                    inetSocketAddress: InetSocketAddress,
                    proxy: Proxy,
                    protocol: Protocol?,
                    ioe: IOException,
                ) =
                    record(index, "connectFailed", errorClass = safeClass(ioe))
                override fun responseHeadersStart(call: Call) = record(index, "responseHeadersStart")
                override fun responseHeadersEnd(call: Call, response: Response) =
                    record(index, "responseHeadersEnd", status = response.code)
                override fun responseBodyStart(call: Call) = record(index, "responseBodyStart")
                override fun responseBodyEnd(call: Call, byteCount: Long) = record(index, "responseBodyEnd")
                override fun callEnd(call: Call) = record(index, "callEnd")
                override fun callFailed(call: Call, ioe: IOException) =
                    record(index, "callFailed", errorClass = safeClass(ioe))
            }
        }
    }

    private class PrivateReport(context: Context, runId: String) {
        private val root = context.filesDir.canonicalFile
        private val rootIdentity = Os.lstat(root.path)
        private val directory = File(root, "hitomi-doh-probe-" + runId)
        private val file = File(directory, "result.json")
        private val directoryIdentity: StructStat
        private val fileIdentity: StructStat

        init {
            check(root.parentFile == File(context.applicationInfo.dataDir).canonicalFile && root.name == "files")
            check(OsConstants.S_ISDIR(rootIdentity.st_mode) && rootIdentity.st_uid == Process.myUid())
            check(
                directory.canonicalFile == directory && directory.parentFile == root &&
                    !Files.exists(directory.toPath(), NOFOLLOW_LINKS),
            )
            Os.mkdir(directory.path, 0x1C0)
            directoryIdentity = Os.lstat(directory.path)
            check(
                OsConstants.S_ISDIR(directoryIdentity.st_mode) && directoryIdentity.st_uid == Process.myUid() &&
                    directoryIdentity.st_dev == rootIdentity.st_dev && directoryIdentity.st_mode and 0x1FF == 0x1C0,
            )
            val fd = Os.open(
                file.path,
                OsConstants.O_WRONLY or OsConstants.O_CREAT or OsConstants.O_EXCL or OsConstants.O_NOFOLLOW,
                0x180,
            )
            var failure: Throwable? = null
            fileIdentity = try {
                Os.fstat(fd).also {
                    check(
                        OsConstants.S_ISREG(it.st_mode) && it.st_uid == Process.myUid() &&
                            it.st_nlink == 1L && it.st_mode and 0x1FF == 0x180 && it.st_dev == directoryIdentity.st_dev,
                    )
                }
            } catch (error: Throwable) {
                failure = error
                throw error
            } finally {
                close(fd, failure)
            }
            boundary()
        }

        fun checkpoint(report: JSONObject): ByteArray {
            boundary()
            report
                .put(
                    "privateOwnership",
                    JSONObject()
                        .put("directory", identity(directoryIdentity))
                        .put("result", identity(fileIdentity)),
                )
            val raw: ByteArray = report.toString().toByteArray(Charsets.UTF_8)
            check(raw.size in 1..65_536)
            val fd = Os.open(file.path, OsConstants.O_WRONLY or OsConstants.O_NOFOLLOW, 0)
            var failure: Throwable? = null
            try {
                same(Os.fstat(fd), fileIdentity)
                Os.ftruncate(fd, 0L)
                var offset = 0
                while (offset < raw.size) {
                    val count = Os.write(fd, raw, offset, raw.size - offset)
                    check(count > 0 && count <= raw.size - offset)
                    offset += count
                }
                Os.fsync(fd)
                same(Os.fstat(fd), fileIdentity)
                check(Os.fstat(fd).st_size == raw.size.toLong())
            } catch (error: Throwable) {
                failure = error
                throw error
            } finally {
                close(fd, failure)
            }
            boundary()
            check(Os.lstat(file.path).st_size == raw.size.toLong())
            return raw
        }

        private fun boundary() {
            check(root.canonicalFile == root && directory.canonicalFile == directory && file.canonicalFile == file)
            same(Os.lstat(root.path), rootIdentity)
            same(Os.lstat(directory.path), directoryIdentity)
            same(Os.lstat(file.path), fileIdentity)
            check(checkNotNull(directory.list()).toList() == listOf("result.json"))
        }

        private fun same(actual: StructStat, original: StructStat) {
            check(
                actual.st_uid == Process.myUid() && actual.st_uid == original.st_uid &&
                    actual.st_gid == original.st_gid && actual.st_dev == original.st_dev &&
                    actual.st_ino == original.st_ino && actual.st_mode == original.st_mode,
            )
            if (OsConstants.S_ISREG(original.st_mode)) check(actual.st_nlink == 1L)
        }
    }

    private companion object {
        const val HOST = "ltn.gold-usergeneratedcontent.net"
        const val MAX_CALLS = 4
        const val MAX_EVENTS = 32
        const val MAX_NETWORK_ENTRIES = 8
        const val MAX_FAMILIES = 256
        val ENDPOINTS = listOf("1.1.1.1" to byteArrayOf(1, 1, 1, 1), "1.0.0.1" to byteArrayOf(1, 0, 0, 1))
        val PHASES = setOf(
            "callStart", "connectStart", "secureConnectStart", "secureConnectEnd", "connectEnd", "connectFailed",
            "responseHeadersStart", "responseHeadersEnd", "responseBodyStart", "responseBodyEnd",
            "callEnd", "callFailed",
        )

        fun safeClass(error: Throwable): String = when (error) {
            is SocketTimeoutException -> "SocketTimeoutException"
            is SSLPeerUnverifiedException -> "SSLPeerUnverifiedException"
            is SSLHandshakeException -> "SSLHandshakeException"
            is SSLException -> "SSLException"
            is UnknownHostException -> "UnknownHostException"
            is ConnectException -> "ConnectException"
            is InterruptedIOException -> "InterruptedIOException"
            is CancellationException -> "CancellationException"
            is InterruptedException -> "InterruptedException"
            is Error -> "Error"
            is IOException -> "IOException"
            is IllegalStateException -> "IllegalStateException"
            is SecurityException -> "SecurityException"
            else -> "OtherThrowable"
        }

        fun sha(raw: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(raw)
            .joinToString("") { "%02x".format(it.toInt() and 255) }

        fun identity(stat: StructStat): JSONObject = JSONObject().put("device", stat.st_dev).put("inode", stat.st_ino)
            .put("uid", stat.st_uid)
            .put("gid", stat.st_gid)
            .put("permissionsLow0777", stat.st_mode and 0x1FF)
            .put("links", stat.st_nlink)

        fun close(fd: FileDescriptor, failure: Throwable?) {
            try {
                Os.close(fd)
            } catch (error: Throwable) {
                if (failure == null) throw error
                if (error is Error && failure !is Error) {
                    error.addSuppressed(failure)
                    throw error
                }
                failure.addSuppressed(error)
            }
        }
    }
}
