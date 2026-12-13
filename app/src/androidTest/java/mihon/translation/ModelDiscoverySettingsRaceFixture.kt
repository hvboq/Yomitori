package mihon.translation

import android.content.Context
import android.os.Bundle
import androidx.test.platform.app.InstrumentationRegistry
import eu.kanade.domain.source.interactor.GetSourcesWithFavoriteCount
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.tachiyomi.ui.translation.ReselectState
import eu.kanade.tachiyomi.ui.translation.TranslationTabReselectFixture
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import tachiyomi.core.common.preference.AndroidPreferenceStore
import tachiyomi.domain.category.interactor.GetCategories
import tachiyomi.domain.category.repository.CategoryRepository
import tachiyomi.domain.download.service.DownloadPreferences
import tachiyomi.domain.source.repository.SourceRepository
import tachiyomi.domain.translation.service.TranslationPreferences
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.fullType
import uy.kohesive.injekt.api.get
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.lang.reflect.Proxy
import java.lang.reflect.Type
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/** Reuses the established UUID graph/raw-preference/prewarm lifetime guard, not its tab UI. */
internal class ModelDiscoverySettingsRaceFixture(target: Context, method: String) : Closeable {
    private val graph = TranslationTabReselectFixture(target, method, target.resources.configuration.locales[0])
    val context get() = graph.context
    val configuration get() = graph.configuration
    val report: JSONObject get() = graph.report
    val preferences: TranslationPreferences get() = Injekt.get()
    private val leases = mutableListOf<ModelDiscoveryFactoryLease>()
    private val servers = mutableListOf<ModelDiscoveryGateServer>()
    private var compositionOwner: Job? = null
    var uiStarted: Boolean
        get() = graph.uiContentStarted
        set(value) {
            graph.uiContentStarted = value
        }

    fun prepare() {
        report.put("actualHomeNavigationItem", false).put("actualTranslationTabContent", false)
            .put("actualSettingsTranslationContent", true).put("completeHomeActivity", false)
            .put("testFamily", "MODEL_DISCOVERY_SETTINGS_RACE").put("nativeInference", false)
            .put("http", true).put("networkScope", "BOUNDED_LOOPBACK_ONLY")
            .put("privatePreferenceStore", "UUID_ANDROID_SHARED_PREFERENCES")
        graph.prepare()
        graph.prepareState(ReselectState.COLD)
        val categories = proxy(CategoryRepository::class.java) { name ->
            check(name == "getAllAsFlow") { "MODEL_DISCOVERY_UNEXPECTED_CATEGORY_ACCESS" }
            flowOf(emptyList<tachiyomi.domain.category.model.Category>())
        }
        val sources = proxy(SourceRepository::class.java) { name ->
            check(name == "getSourcesWithFavoriteCount") { "MODEL_DISCOVERY_UNEXPECTED_SOURCE_ACCESS" }
            flowOf(emptyList<Pair<tachiyomi.domain.source.model.Source, Long>>())
        }
        lease(fullType<GetCategories>().type, GetCategories(categories))
        lease(
            fullType<GetSourcesWithFavoriteCount>().type,
            GetSourcesWithFavoriteCount(sources, SourcePreferences(store())),
        )
        lease(fullType<DownloadPreferences>().type, DownloadPreferences(store()))
        preferences.apply {
            liveTranslate.set(false)
            translationEnabled.set(false)
            nightReadEnabled.set(false)
            quickstartShown.set(true)
            privacyAcknowledged.set(true)
            showAdvanced.set(false)
        }
    }

    fun profile(base: String, key: String = "") {
        preferences.apply {
            provider.set("custom")
            apiBase.set(base)
            apiKeyFor("custom").set(key)
            apiKeyFor("sakura").set("")
            model.set(UNSELECTED)
        }
    }

    fun afterComposeHostCreated() {
        check(!uiStarted && compositionOwner == null) { "MODEL_DISCOVERY_HOST_BOUNDARY_MUST_PRECEDE_CONTENT" }
        check(report.getBoolean("composeHostObservedBeforeScenario"))
        graph.verifyComposeHostPreferenceBoundary()
    }

    fun server(
        models: List<String>,
        keys: List<String> = List(models.size) { "" },
        rows: (String) -> JSONArray = { id -> JSONArray().put(JSONObject().put("id", id)) },
    ) = ModelDiscoveryGateServer(models, keys, rows).also(servers::add)

    fun observeCompositionOwner(owner: Job) {
        check(compositionOwner == null || compositionOwner === owner)
        compositionOwner = owner
        graph.observeCompositionOwner(owner)
    }

    override fun close() {
        var failure: Throwable? = null
        report.put("additionalFactoryLeasesRestored", false).put("fixtureCleanupPassed", false)
        fun cleanup(action: () -> Unit) {
            try {
                action()
            } catch (error: Throwable) {
                if (failure == null) failure = error else failure!!.addSuppressed(error)
            }
        }
        // The outer RuleChain runs after Compose closes its host. Join effects before restoring DI.
        cleanup {
            if (uiStarted) {
                runBlocking {
                    withTimeout(10_000) { checkNotNull(compositionOwner).join() }
                    check(compositionOwner!!.isCompleted) { "MODEL_DISCOVERY_COMPOSITION_NOT_DRAINED" }
                }
            }
        }
        if (failure != null) throw checkNotNull(failure) // Leave owned bindings/evidence for recovery.
        servers.asReversed().forEach { server -> cleanup { server.close() } }
        report.put("loopbackServers", JSONArray(servers.map { it.safeSummary() }))
        leases.asReversed().forEach { lease -> cleanup { lease.close() } }
        cleanup { graph.close() }
        report.put("additionalFactoryLeasesRestored", leases.all { it.restored })
            .put("loopbackWorkersDrained", servers.all { it.drained })
            .put("fixtureCleanupPassed", failure == null && report.optBoolean("fixtureCleanupPassed", false))
        failure?.let { throw it }
    }

    fun publish(failure: Throwable?) {
        report.put("terminal", true)
        if (failure != null) report.put("passed", false).put("failureClass", failure.javaClass.simpleName)
        InstrumentationRegistry.getInstrumentation().sendStatus(
            2,
            Bundle().apply { putString("modelDiscoverySettingsRaceEvidence", report.toString()) },
        )
    }

    private fun store() = AndroidPreferenceStore(
        context,
        context.getSharedPreferences("model-discovery-ui", Context.MODE_PRIVATE),
    )
    private fun lease(type: Type, value: Any) {
        leases += ModelDiscoveryFactoryLease(type, value)
    }

    private fun <T> proxy(type: Class<T>, invoke: (String) -> Any?): T {
        @Suppress("UNCHECKED_CAST")
        return Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { self, method, arguments ->
            when (method.name) {
                "toString" -> "ModelDiscoveryPrivateRepository"
                "hashCode" -> System.identityHashCode(self)
                "equals" -> self === arguments?.firstOrNull()
                else -> invoke(method.name)
            }
        } as T
    }

    companion object {
        const val UNSELECTED = "fixture-unselected"
        const val KEY_A = "neutral-fixture-key-a"
        const val KEY_B = "neutral-fixture-key-b"
    }
}

internal class ModelDiscoveryFactoryLease(private val type: Type, value: Any) : Closeable {
    private val registrar = Injekt.registrar

    @Suppress("UNCHECKED_CAST")
    private val factories = registrar.javaClass.getDeclaredField("factories").apply { isAccessible = true }
        .get(registrar) as ConcurrentHashMap<Type, () -> Any>
    private val original = checkNotNull(factories[type])
    private val replacement: () -> Any = { value }
    var restored = false
        private set
    init {
        check(registrar.javaClass.name == "dev.mihon.injekt.PatchedDefaultRegister")
        check(factories.replace(type, original, replacement))
    }
    override fun close() {
        check(factories.replace(type, replacement, original)) { "MODEL_DISCOVERY_FACTORY_OWNER_CHANGED" }
        restored = true
    }
}

/** One or two sequential bounded GET requests. No external URL, user key, request body or retry. */
internal class ModelDiscoveryGateServer(
    private val models: List<String>,
    private val keys: List<String>,
    private val rows: (String) -> JSONArray,
) : Closeable {
    private val listener = ServerSocket(0, 2, InetAddress.getByName("127.0.0.1")).apply { soTimeout = 250 }
    val base = "http://127.0.0.1:${listener.localPort}/v1"
    private val received = List(models.size) { CountDownLatch(1) }
    private val releases = List(models.size) { CountDownLatch(1) }
    private val attempted = List(models.size) { CountDownLatch(1) }
    private val sockets = ConcurrentHashMap.newKeySet<Socket>()
    private val requests = AtomicInteger()
    private val authMatched = AtomicInteger()
    private val responseAttempts = AtomicInteger()
    private val error = AtomicReference<Throwable?>()

    @Volatile private var closed = false

    @Volatile var drained = false
        private set
    private val worker = thread(isDaemon = true, name = "model-discovery-loopback") {
        try {
            require(models.size in 1..2 && models.size == keys.size)
            var index = 0
            while (!closed && index < models.size) {
                val socket = try {
                    listener.accept()
                } catch (_: SocketTimeoutException) {
                    continue
                }
                sockets += socket
                try {
                    socket.use {
                        it.soTimeout = 10_000
                        val input = it.getInputStream()
                        var total = 0
                        fun line(): String {
                            val bytes = ByteArrayOutputStream()
                            while (true) {
                                val value = input.read()
                                check(value >= 0) { "MODEL_DISCOVERY_REQUEST_HEADER_EOF" }
                                check(++total <= 16_384 && bytes.size() <= 4096) { "MODEL_DISCOVERY_HEADER_BOUND" }
                                if (value == 10) return bytes.toString("UTF-8").trimEnd('\r')
                                bytes.write(value)
                            }
                        }
                        check(line() == "GET /v1/models HTTP/1.1") { "MODEL_DISCOVERY_GET_MODELS_REQUIRED" }
                        val headers = linkedMapOf<String, String>()
                        var headerCount = 0
                        while (true) {
                            val header = line()
                            if (header.isEmpty()) break
                            check(++headerCount <= 64) { "MODEL_DISCOVERY_HEADER_COUNT_BOUND" }
                            check(':' in header)
                            headers[header.substringBefore(':').lowercase()] = header.substringAfter(':').trim()
                        }
                        val expected = keys[index].takeIf(String::isNotEmpty)?.let { key -> "Bearer $key" }
                        check(headers["authorization"] == expected) { "MODEL_DISCOVERY_NEUTRAL_AUTH_MISMATCH" }
                        authMatched.incrementAndGet()
                        requests.incrementAndGet()
                        received[index].countDown()
                        check(releases[index].await(30, TimeUnit.SECONDS) || closed) {
                            "MODEL_DISCOVERY_RESPONSE_GATE_TIMEOUT"
                        }
                        if (!closed) {
                            responseAttempts.incrementAndGet()
                            val body = JSONObject().put("data", rows(models[index]))
                                .toString().toByteArray(Charsets.UTF_8)
                            try {
                                it.getOutputStream().apply {
                                    val headers = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n" +
                                        "Content-Length: ${body.size}\r\nConnection: close\r\n\r\n"
                                    write(headers.toByteArray())
                                    write(body)
                                    flush()
                                }
                            } catch (_: IOException) {
                                // An invalidated request may have already cancelled this socket.
                            }
                        }
                    }
                } finally {
                    sockets -= socket
                    attempted[index].countDown()
                }
                index++
            }
        } catch (failure: Throwable) {
            if (!closed) error.compareAndSet(null, failure)
        }
    }

    fun awaitReceived(index: Int) {
        check(received[index].await(10, TimeUnit.SECONDS)) { "MODEL_DISCOVERY_REQUEST_NOT_RECEIVED" }
        error.get()?.let { throw it }
    }

    fun release(index: Int) {
        releases[index].countDown()
    }
    fun awaitResponseAttempt(index: Int) {
        check(attempted[index].await(10, TimeUnit.SECONDS)) { "MODEL_DISCOVERY_RESPONSE_ATTEMPT_NOT_FINISHED" }
        error.get()?.let { throw it }
    }

    fun safeSummary() = JSONObject().put("requests", requests.get()).put("expectedRequests", models.size)
        .put("allExpectedRequestsReceived", requests.get() == models.size)
        .put("authorizationMatchedExpectedNeutralKeys", authMatched.get() == requests.get())
        .put("responseAttempts", responseAttempts.get()).put("workerDrained", drained)
        .put("modelValuesAreNeutralFixtures", true).put("endpointOrKeyValuesReported", false)

    override fun close() {
        closed = true
        releases.forEach(CountDownLatch::countDown)
        listener.close()
        sockets.toList().forEach { socket -> runCatching { socket.close() } }
        worker.join(5_000)
        check(!worker.isAlive) { "MODEL_DISCOVERY_LOOPBACK_WORKER_NOT_DRAINED" }
        drained = true
        error.get()?.let { throw it }
    }
}
