package mihon.translation

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.system.Os
import android.system.OsConstants
import android.util.AtomicFile
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import eu.kanade.tachiyomi.data.translation.EngineDiagnosticAvailability
import eu.kanade.tachiyomi.data.translation.TranslationEngineService
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import li.joye.yakuyomi.engine.EngineRuntimeDiagnosticsApi
import li.joye.yakuyomi.engine.EngineRuntimeSnapshot
import li.joye.yakuyomi.engine.PageResult
import li.joye.yakuyomi.engine.PageStats
import li.joye.yakuyomi.engine.TranslationEngine
import mihon.core.migration.Migrator
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith
import tachiyomi.core.common.preference.AndroidPreferenceStore
import tachiyomi.core.common.preference.PreferenceStore
import tachiyomi.domain.translation.service.TranslationPreferences
import java.io.File
import java.security.MessageDigest
import java.util.Collections
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Actual service-lock regression using exclusively owned fake engines and UUID preferences.
 * No shared service is replaced. The constructor obtains a preference reference only; that field
 * is immediately replaced before any service operation with this fixture's own neutral store.
 * No native engine, real model, server, Reader screen or exported diagnostic document is tested.
 */
@RunWith(AndroidJUnit4::class)
@OptIn(EngineRuntimeDiagnosticsApi::class)
class RuntimeDiagnosticServiceLeaseTest {
    @Test(timeout = 120_000)
    fun ownedFakeServiceObservationsExcludeInferenceAndRelease() = runBlocking<Unit>(Dispatchers.IO) {
        val args = InstrumentationRegistry.getArguments()
        check(args.getString("runtimeDiagnosticServiceLease") == "true") {
            "Explicit service lease diagnostic opt-in required"
        }
        val id = args.getString("runtimeDiagnosticServiceLeaseRunId").orEmpty()
        check(UUID_PATTERN.matches(id) && UUID.fromString(id).toString() == id) {
            "Canonical fresh service lease UUID required"
        }
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName == "app.yomitori.yakuyomi.audit") { "Isolated audit package required" }
        Migrator.await()
        runObservation(context, id)
    }

    private suspend fun runObservation(context: Context, id: String) {
        val cache = context.cacheDir.canonicalFile
        check(cache.isDirectory)
        val directory = File(cache, "runtime-service-lease-$id")
        check(!directory.exists() && directory.mkdir()) { "Never reuse a service lease run" }
        requirePlain(directory, cache, directory = true)
        val cases = JSONArray()
        val report = JSONObject().put("schemaVersion", 1).put("runId", id)
            .put("scope", "OWNED_FAKE_SERVICE_LEASE_ONLY")
            .put("passed", false).put("finalized", false).put("sdk", Build.VERSION.SDK_INT)
            .put("targetPackage", context.packageName)
            .put("counterScope", "OWNED_FAKE_ENGINES_AND_FIXTURE_ONLY")
            .put("sharedServiceOrSingletonReplaced", false)
            .put("sharedTranslationPreferenceValuesReadByFixture", 0)
            .put("ownNeutralSignatureExportedOrHashed", false)
            .put("nativeAndNetworkCallsMadeByFake", 0)
            .put("cases", cases)
        var failure: Throwable? = null
        try {
            report.put("sharedIdleBefore", NativeDiagnosticIdleGuard.requireIdle(context))
            for (kind in Case.entries) runCase(context, id, kind, cases)
            check(cases.length() == Case.entries.size)
            report.put("sharedIdleAfter", NativeDiagnosticIdleGuard.requireIdle(context))
                .put("ownedPreferenceFilesRemoved", Case.entries.size)
                .put("ownedServiceScopesCompleted", Case.entries.size)
                .put("ownedBitmapsRecycled", Case.entries.size)
                .put("terminalCleanupComplete", true)
        } catch (error: Throwable) {
            failure = error
        } finally {
            report.put("passed", failure == null).put("finalized", true)
            try {
                writeReport(directory, cache, report)
            } catch (error: Throwable) {
                val previous = failure
                if (previous == null) failure = error else previous.addSuppressed(error)
            }
        }
        failure?.let { throw it }
        val bytes = File(directory, "result.json").readBytes()
        InstrumentationRegistry.getInstrumentation().sendStatus(
            2,
            Bundle().apply {
                putString(
                    "stream",
                    "RUNTIME_SERVICE_LEASE=" + JSONObject().put("runId", id).put("passed", true)
                        .put("cases", cases.length()).put("reportSha256", sha(bytes)),
                )
            },
        )
    }

    private suspend fun runCase(context: Context, id: String, kind: Case, rows: JSONArray) = supervisorScope {
        val fixture = OwnedFixture(context, id, kind)
        val row = JSONObject().put("case", kind.name).put("passed", false).put("cleanupComplete", false)
        rows.put(row)
        var failure: Throwable? = null
        try {
            fixture.initialize()
            when (kind) {
                Case.BUSY_DURING_PUBLIC_TRANSLATE -> busyDuringPublicTranslate(fixture, row)
                Case.IDLE_GETTER_BEFORE_PUBLIC_TRANSLATE_AND_SHUTDOWN -> getterBeforeTranslateAndShutdown(fixture, row)
                Case.IDLE_GETTER_BEFORE_SHUTDOWN_AND_MEMORY_PRESSURE -> getterBeforePressureRelease(fixture, row)
                Case.CANCEL_WAITING_GETTER_DURING_COLD_PUBLIC_TRANSLATE -> cancelWaitingGetter(fixture, row)
            }
        } catch (error: Throwable) {
            failure = error
        } finally {
            try {
                withContext(NonCancellable + Dispatchers.IO) { fixture.cleanup() }
                row.put("cleanupComplete", true)
            } catch (error: Throwable) {
                val previous = failure
                if (previous == null) failure = error else previous.addSuppressed(error)
            }
            row.put("runtimeGetterCalls", fixture.fake.getterCalls.get())
                .put("publicFakeTranslateCalls", fixture.fake.translateCalls.get())
                .put("fakeWarmupCalls", fixture.fake.warmupCalls.get())
                .put("fakeCloseCalls", fixture.fake.closeCalls.get())
                .put("ownPreferenceSnapshotReads", fixture.store?.snapshotReads?.get() ?: 0)
                .put("rejectedFactoryFallbacksDuringOperations", fixture.store?.rejectedFallbacks?.get() ?: 0)
                .put("factoryFallbackGuardPositiveControlPassed", fixture.factoryGuardPositiveControl)
        }
        failure?.let { throw it }
        check(fixture.fake.eventsSnapshot() == kind.expectedOrder) { "Owned service event order differs" }
        row.put("eventOrder", JSONArray(fixture.fake.eventsSnapshot().map { it.name }))
            .put("eventOrderVerified", true).put("passed", true)
    }

    private suspend fun CoroutineScope.busyDuringPublicTranslate(f: OwnedFixture, row: JSONObject) {
        val call = async(start = CoroutineStart.UNDISPATCHED) { f.service.translatePage(f.page, METHOD) }
            .also(f.jobs::add)
        await { f.fake.translateEntered.await() }
        check(f.inFlight.get() == 1 && !f.mutex.isLocked)
        val observation = f.service.captureRuntimeDiagnostics()
        check(observation.availability == EngineDiagnosticAvailability.BUSY && observation.snapshot == null)
        check(f.fake.getterCalls.get() == 0 && f.fake.closeCalls.get() == 0)
        f.fake.allowTranslate.complete(Unit)
        check(await { call.await() } is PageResult.Skipped)
        check(f.inFlight.get() == 0 && f.fake.translateCalls.get() == 1)
        row.put("busyObservation", observation.availability.name).put("busyGetterCalls", 0)
            .put("actualPublicTranslateCompleted", true)
    }

    private suspend fun CoroutineScope.getterBeforeTranslateAndShutdown(f: OwnedFixture, row: JSONObject) {
        val observation = async { f.service.captureRuntimeDiagnostics() }.also(f.jobs::add)
        f.fake.awaitGetterEntered()
        check(f.mutex.isLocked && f.inFlight.get() == 0)
        // We already run on IO. UNDISPATCHED reaches the locked mutex before returning, so the
        // page waiter is registered before shutdown; no delay-based admission assumption is used.
        val call = async(start = CoroutineStart.UNDISPATCHED) { f.service.translatePage(f.page, METHOD) }
            .also(f.jobs::add)
        check(!call.isCompleted && f.fake.translateCalls.get() == 0)
        check(f.store!!.snapshotReads.get() == 0)
        val shutdown = async(start = CoroutineStart.UNDISPATCHED) { f.service.shutdown() }.also(f.jobs::add)
        check(!shutdown.isCompleted && f.fake.closeCalls.get() == 0)
        check(f.fake.eventsSnapshot() == listOf(Phase.OBSERVE_ENTER))
        f.fake.allowGetter.countDown()
        val snapshot = await { observation.await() }
        check(snapshot.availability == EngineDiagnosticAvailability.UNSUPPORTED && snapshot.snapshot == null)
        await { f.fake.translateEntered.await() }
        check(f.inFlight.get() == 1 && !shutdown.isCompleted && f.fake.closeCalls.get() == 0)
        check(f.fake.eventsSnapshot() == listOf(Phase.OBSERVE_ENTER, Phase.OBSERVE_EXIT, Phase.TRANSLATE_ENTER))
        f.fake.allowTranslate.complete(Unit)
        check(await { call.await() } is PageResult.Skipped)
        await { shutdown.await() }
        check(f.fake.closeCalls.get() == 1 && f.store!!.snapshotReads.get() == 1)
        row.put("getterResult", snapshot.availability.name).put("publicTranslateBlockedDuringGetter", true)
            .put("shutdownBlockedUntilGetterAndPageFinished", true).put("actualPublicTranslateCompleted", true)
    }

    private suspend fun CoroutineScope.getterBeforePressureRelease(f: OwnedFixture, row: JSONObject) {
        val observation = async { f.service.captureRuntimeDiagnostics() }.also(f.jobs::add)
        f.fake.awaitGetterEntered()
        check(f.mutex.isLocked && f.inFlight.get() == 0)
        // Unlike a fire-and-forget trim worker alone, this public call deterministically reaches
        // the held mutex on IO before we inspect it. There are no page operations to defer close.
        val shutdown = async(start = CoroutineStart.UNDISPATCHED) { f.service.shutdown() }.also(f.jobs::add)
        check(!shutdown.isCompleted && f.fake.closeCalls.get() == 0)
        // The real memory callback returns on main while public shutdown remains queued.
        // Trim-worker mutex admission is not instrumented or claimed. The merged request must
        // preserve the already pending explicit shutdown instead of replacing it.
        InstrumentationRegistry.getInstrumentation().runOnMainSync { f.service.onMemoryPressure() }
        check(!shutdown.isCompleted && f.fake.closeCalls.get() == 0)
        check(f.fake.eventsSnapshot() == listOf(Phase.OBSERVE_ENTER))
        f.fake.allowGetter.countDown()
        val snapshot = await { observation.await() }
        check(snapshot.availability == EngineDiagnosticAvailability.UNSUPPORTED && snapshot.snapshot == null)
        await { shutdown.await() }
        check(f.fake.closeCalls.get() == 1 && f.store!!.snapshotReads.get() == 0)
        row.put("getterResult", snapshot.availability.name).put("mainMemoryCallbackReturnedDuringGetter", true)
            .put("publicShutdownQueuedDuringIdleGetter", true)
            .put("releaseRequestAttribution", "EXPLICIT_SHUTDOWN_WITH_MERGED_MEMORY_PRESSURE")
            .put("memoryPressureWorkerMutexAdmissionObserved", false)
            .put("memoryPressurePreservedExplicitShutdown", true).put("releaseEnteredOnlyAfterGetterExit", true)
    }

    private suspend fun CoroutineScope.cancelWaitingGetter(f: OwnedFixture, row: JSONObject) {
        val call = async(start = CoroutineStart.UNDISPATCHED) { f.service.translatePage(f.page, METHOD) }
            .also(f.jobs::add)
        await { f.fake.translateEntered.await() }
        check(f.inFlight.get() == 1 && f.mutex.isLocked)
        // A cold first page owns the mutex for its inference. The explicit capture waits there,
        // then cancellation removes that waiter without entering the fake runtime getter.
        val waiting = async(start = CoroutineStart.UNDISPATCHED) { f.service.captureRuntimeDiagnostics() }
            .also(f.jobs::add)
        check(!waiting.isCompleted && f.fake.getterCalls.get() == 0)
        await { waiting.cancelAndJoin() }
        check(waiting.isCancelled && f.fake.getterCalls.get() == 0 && f.fake.closeCalls.get() == 0)
        f.fake.allowTranslate.complete(Unit)
        check(await { call.await() } is PageResult.Skipped)
        check(f.inFlight.get() == 0)
        row.put("waitingCaptureCancelled", true).put("cancelledGetterCalls", 0)
            .put("actualPublicTranslateCompleted", true)
    }

    private class OwnedFixture(private val context: Context, id: String, private val kind: Case) {
        private val preferenceName = "runtime-service-lease-$id-${kind.ordinal}"
        private val preferenceDirectory = File(context.dataDir.canonicalFile, "shared_prefs")
        private val preferenceFile = File(preferenceDirectory, "$preferenceName.xml")
        private val preferenceBackup = File(preferenceDirectory, "$preferenceName.xml.bak")
        private var backing: SharedPreferences? = null
        private var scope: CoroutineScope? = null
        private var engineAttached = false
        private var preferenceMayExist = false
        private var pageCreated = false
        private var createdService: TranslationEngineService? = null
        val service: TranslationEngineService get() = checkNotNull(createdService)
        val fake = FakeEngine()
        val jobs = mutableListOf<Job>()
        var store: GuardedOwnStore? = null
            private set
        var factoryGuardPositiveControl = false
            private set
        lateinit var page: Bitmap
            private set
        val mutex: Mutex get() = serviceField("mutex").get(service) as Mutex
        val inFlight: AtomicInteger get() = serviceField("inFlight").get(service) as AtomicInteger

        suspend fun initialize() {
            check(preferenceDirectory.canonicalFile.parentFile == context.dataDir.canonicalFile)
            check(!preferenceFile.exists() && !preferenceBackup.exists()) { "Never reuse own preference files" }
            preferenceMayExist = true
            backing = context.getSharedPreferences(preferenceName, Context.MODE_PRIVATE)
            check(backing!!.edit().putBoolean("runtime_service_lease_fixture", true).commit())
            requirePlain(preferenceFile, preferenceDirectory.canonicalFile, directory = false)
            val ownStore = GuardedOwnStore(AndroidPreferenceStore(context, backing!!))
            store = ownStore
            val preferences = TranslationPreferences(ownStore)
            // Production constructor reads only Injekt's preference reference, not its values.
            val ownService = TranslationEngineService(context)
            createdService = ownService
            scope = serviceField("scope").get(ownService) as CoroutineScope
            serviceField("translationPreferences").set(ownService, preferences)
            check(serviceField("translationPreferences").get(ownService) === preferences) {
                "Owned service did not retain its isolated preferences"
            }
            mutex.withLock {
                serviceField("engine").set(ownService, fake)
                engineAttached = true
                serviceField("warmedUp").setBoolean(
                    ownService,
                    kind != Case.CANCEL_WAITING_GETTER_DURING_COLD_PUBLIC_TRANSLATE,
                )
                @Suppress("UNCHECKED_CAST")
                (serviceField("_warm").get(ownService) as MutableStateFlow<Boolean>).value = true
                // This signature contains only our neutral UUID-store defaults. It is held in
                // memory, never printed, serialized or hashed, and never uses shared preferences.
                val neutralSnapshot = preferences.snapshot()
                val signature = TranslationEngineService::class.java.getDeclaredMethod(
                    "configSignature",
                    String::class.java,
                    TranslationPreferences::class.java,
                ).apply { isAccessible = true }.invoke(ownService, METHOD, neutralSnapshot) as String
                serviceField("builtSignature").set(ownService, signature)
                ownStore.arm {
                    serviceField("engine").get(ownService) === fake &&
                        serviceField("builtSignature").get(ownService) == signature
                }
                // Prove the fallback guard rejects a detached owner before getAll/model lookup.
                serviceField("engine").set(ownService, null)
                try {
                    try {
                        preferences.snapshot()
                        error("Expected owned factory fallback rejection")
                    } catch (_: OwnedFactoryFallbackRejected) {
                        factoryGuardPositiveControl = true
                    }
                } finally {
                    serviceField("engine").set(ownService, fake)
                }
                ownStore.resetOperationCounters()
            }
            ownService.onForeground()
            page = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }
            pageCreated = true
        }

        suspend fun cleanup() {
            fake.allowGetter.countDown()
            fake.allowTranslate.complete(Unit)
            var failure: Throwable? = null
            fun retain(error: Throwable) {
                val previous = failure
                if (previous == null) failure = error else previous.addSuppressed(error)
            }
            try {
                await { jobs.forEach { it.cancelAndJoin() } }
                createdService?.let { own ->
                    await { own.shutdown() }
                    // shutdown closes the engine, but its queued release callback can still
                    // acquire the mutex to reject an already consumed request. Drain our own
                    // service scope before asserting that all lifecycle work is idle.
                    drainOwnedScope()
                    check(serviceField("engine").get(own) == null && serviceField("builtSignature").get(own) == null)
                    check(inFlight.get() == 0 && !mutex.isLocked && !own.warm.value && !own.loading.value)
                    val absent = own.captureRuntimeDiagnostics()
                    check(
                        absent.availability == EngineDiagnosticAvailability.NO_OWNED_ENGINE && absent.snapshot == null,
                    )
                }
            } catch (error: Throwable) {
                retain(error)
            } finally {
                try {
                    drainOwnedScope()
                } catch (error: Throwable) {
                    retain(error)
                }
                try {
                    if (pageCreated) {
                        page.recycle()
                        check(page.isRecycled)
                    }
                } catch (error: Throwable) {
                    retain(error)
                }
                try {
                    if (preferenceMayExist) {
                        backing?.let { check(it.edit().clear().commit()) }
                        check(context.deleteSharedPreferences(preferenceName))
                        check(!preferenceFile.exists() && !preferenceBackup.exists())
                    }
                } catch (error: Throwable) {
                    retain(error)
                }
            }
            try {
                if (engineAttached) check(fake.closeCalls.get() == 1)
                check(fake.activeGetters.get() == 0 && fake.activeTranslations.get() == 0)
                val expectedWarmUps = if (kind == Case.CANCEL_WAITING_GETTER_DURING_COLD_PUBLIC_TRANSLATE) 1 else 0
                check(fake.warmupCalls.get() == expectedWarmUps && fake.overlapViolations.get() == 0)
                check(store?.rejectedFallbacks?.get() == 0)
            } catch (error: Throwable) {
                retain(error)
            }
            failure?.let { throw it }
        }

        private suspend fun drainOwnedScope() {
            scope?.let { ownedScope ->
                val ownedJob = checkNotNull(ownedScope.coroutineContext[Job])
                ownedScope.cancel()
                await { ownedJob.join() }
                check(ownedJob.isCompleted)
            }
        }
    }

    /** A detached/mismatched owner cannot fall through to the real model resolver in a race. */
    private class OwnedFactoryFallbackRejected : AssertionError("Owned fixture rejected factory fallback")

    private class GuardedOwnStore(private val delegate: PreferenceStore) : PreferenceStore by delegate {
        private var ownerStillValid: (() -> Boolean)? = null
        private var initialRaw: Map<String, *>? = null
        val snapshotReads = AtomicInteger()
        val rejectedFallbacks = AtomicInteger()

        fun arm(checkOwner: () -> Boolean) {
            initialRaw = delegate.getAll().toMap()
            ownerStillValid = checkOwner
        }

        fun resetOperationCounters() {
            snapshotReads.set(0)
            rejectedFallbacks.set(0)
        }

        override fun getAll(): Map<String, *> {
            val guard = ownerStillValid
            if (guard != null && !guard()) {
                rejectedFallbacks.incrementAndGet()
                throw OwnedFactoryFallbackRejected()
            }
            val raw = delegate.getAll()
            if (guard != null && raw != initialRaw) {
                rejectedFallbacks.incrementAndGet()
                throw OwnedFactoryFallbackRejected()
            }
            if (guard != null) snapshotReads.incrementAndGet()
            return raw
        }
    }

    private class FakeEngine : TranslationEngine {
        val getterCalls = AtomicInteger()
        val translateCalls = AtomicInteger()
        val warmupCalls = AtomicInteger()
        val closeCalls = AtomicInteger()
        val activeGetters = AtomicInteger()
        val activeTranslations = AtomicInteger()
        val overlapViolations = AtomicInteger()
        private val events = Collections.synchronizedList(mutableListOf<Phase>())
        private val getterEntered = CountDownLatch(1)
        val allowGetter = CountDownLatch(1)
        val translateEntered = CompletableDeferred<Unit>()
        val allowTranslate = CompletableDeferred<Unit>()

        @OptIn(EngineRuntimeDiagnosticsApi::class)
        override fun runtimeDiagnostics(): EngineRuntimeSnapshot? {
            getterCalls.incrementAndGet()
            if (closeCalls.get() != 0 || activeTranslations.get() != 0) overlapViolations.incrementAndGet()
            activeGetters.incrementAndGet()
            events += Phase.OBSERVE_ENTER
            getterEntered.countDown()
            try {
                check(allowGetter.await(BARRIER_SECONDS, TimeUnit.SECONDS)) { "Getter barrier not released" }
                return null
            } finally {
                events += Phase.OBSERVE_EXIT
                activeGetters.decrementAndGet()
            }
        }

        suspend fun awaitGetterEntered() = withContext(Dispatchers.IO) {
            check(getterEntered.await(BARRIER_SECONDS, TimeUnit.SECONDS)) { "Getter did not reach its barrier" }
        }

        override suspend fun translatePage(page: Bitmap): PageResult {
            translateCalls.incrementAndGet()
            if (closeCalls.get() != 0 || activeGetters.get() != 0) overlapViolations.incrementAndGet()
            activeTranslations.incrementAndGet()
            events += Phase.TRANSLATE_ENTER
            translateEntered.complete(Unit)
            try {
                allowTranslate.await()
                return PageResult.Skipped("owned service lease fixture", PageStats(0, 0, 0, 0, 0, 0, 0, 0))
            } finally {
                events += Phase.TRANSLATE_EXIT
                activeTranslations.decrementAndGet()
            }
        }

        override fun warmUp() {
            warmupCalls.incrementAndGet()
            error("Owned fake service must never create or warm an engine")
        }

        override fun close() {
            closeCalls.incrementAndGet()
            if (activeGetters.get() != 0 || activeTranslations.get() != 0) overlapViolations.incrementAndGet()
            events += Phase.CLOSE
        }

        fun eventsSnapshot(): List<Phase> = synchronized(events) { events.toList() }
    }

    private enum class Phase { OBSERVE_ENTER, OBSERVE_EXIT, TRANSLATE_ENTER, TRANSLATE_EXIT, CLOSE }

    private enum class Case(val expectedOrder: List<Phase>) {
        BUSY_DURING_PUBLIC_TRANSLATE(listOf(Phase.TRANSLATE_ENTER, Phase.TRANSLATE_EXIT, Phase.CLOSE)),
        IDLE_GETTER_BEFORE_PUBLIC_TRANSLATE_AND_SHUTDOWN(
            listOf(Phase.OBSERVE_ENTER, Phase.OBSERVE_EXIT, Phase.TRANSLATE_ENTER, Phase.TRANSLATE_EXIT, Phase.CLOSE),
        ),
        IDLE_GETTER_BEFORE_SHUTDOWN_AND_MEMORY_PRESSURE(listOf(Phase.OBSERVE_ENTER, Phase.OBSERVE_EXIT, Phase.CLOSE)),
        CANCEL_WAITING_GETTER_DURING_COLD_PUBLIC_TRANSLATE(
            listOf(Phase.TRANSLATE_ENTER, Phase.TRANSLATE_EXIT, Phase.CLOSE),
        ),
    }

    private companion object {
        const val METHOD = "boxfill"
        const val BARRIER_SECONDS = 10L
        const val MAX_REPORT_BYTES = 128 * 1024
        val UUID_PATTERN = Regex("[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}")

        fun serviceField(name: String) = TranslationEngineService::class.java.getDeclaredField(name).apply {
            isAccessible = true
        }

        suspend fun <T> await(action: suspend () -> T): T = withTimeout(BARRIER_SECONDS * 1000) { action() }

        fun requirePlain(file: File, parent: File, directory: Boolean) {
            check(file.canonicalFile == file.absoluteFile && file.parentFile == parent.canonicalFile) {
                "Noncanonical owned fixture path"
            }
            val status = Os.lstat(file.path)
            check(if (directory) OsConstants.S_ISDIR(status.st_mode) else OsConstants.S_ISREG(status.st_mode))
            if (!directory) check(status.st_nlink == 1L)
        }

        fun writeReport(directory: File, cache: File, report: JSONObject) {
            requirePlain(directory, cache, directory = true)
            check(directory.listFiles()?.isEmpty() == true) { "Unexpected own run-directory entry" }
            val file = File(directory, "result.json")
            val bytes = report.toString(2).toByteArray(Charsets.UTF_8)
            check(bytes.size in 1..MAX_REPORT_BYTES)
            val atomic = AtomicFile(file)
            val output = atomic.startWrite()
            try {
                output.write(bytes)
                atomic.finishWrite(output)
            } catch (error: Throwable) {
                try {
                    atomic.failWrite(output)
                } catch (cleanup: Throwable) {
                    error.addSuppressed(cleanup)
                }
                throw error
            }
            requirePlain(file, directory, directory = false)
            check(file.length() == bytes.size.toLong() && file.readBytes().contentEquals(bytes))
            check(directory.listFiles()?.map { it.name } == listOf("result.json"))
        }

        fun sha(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }
}
