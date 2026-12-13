package mihon.translation

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.Color
import androidx.test.ext.junit.runners.AndroidJUnit4
import eu.kanade.tachiyomi.data.translation.TranslationEngineConfig
import eu.kanade.tachiyomi.data.translation.TranslationEngineService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import li.joye.yakuyomi.engine.PageResult
import li.joye.yakuyomi.engine.PageStats
import li.joye.yakuyomi.engine.TranslationEngine
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import tachiyomi.core.common.preference.AndroidPreferenceStore
import tachiyomi.core.common.storage.FolderProvider
import tachiyomi.domain.storage.service.StoragePreferences
import tachiyomi.domain.translation.service.TranslationPreferences
import java.io.File
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Scripted service warm-up contracts; never resolves user models or calls a translation server. */
@RunWith(AndroidJUnit4::class)
class WarmUpServiceBoundaryTest {
    @Test(timeout = 90_000)
    fun failedAndSkippedPagesStaySerializedUntilWarmUpSucceeds(): Unit = runBlocking {
        serviceWarmUpAudit(
            "failedAndSkippedPagesStaySerializedUntilWarmUpSucceeds",
            verify = { report ->
                val rows = report.getJSONArray("resultKinds")
                assertEquals(2, rows.length())
                assertTrue(
                    "WARM_UP_SERVICE_COLD_PAGES_MUST_WAIT_FOR_SUCCESSFUL_WARMUP",
                    (0 until rows.length()).all { index ->
                        val row = rows.getJSONObject(index)
                        row.getInt("warmUpCalls") == 3 && row.getInt("pageCalls") == 4 &&
                            row.getBoolean("secondWaitedForFirst") && row.getBoolean("thirdWaitedForSecond") &&
                            !row.getBoolean("warmAfterFirstReturned") && row.getBoolean("warmAtThirdEntry") &&
                            row.getBoolean("fourthEnteredWhileThirdActive") && row.getBoolean("warmAfterSuccess") &&
                            row.getInt("inFlightAfterCalls") == 0
                    },
                )
            },
        ) { fixture, report ->
            val rows = JSONArray()
            for (kind in WarmPageKind.entries) rows.put(fixture.coldPageSequence(kind))
            report.put("resultKinds", rows).put("ordinaryFailureWarmUpScriptConfigured", true)
                .put("sourceBorrowedByEveryCall", true)
        }
    }

    @Test(timeout = 90_000)
    fun synchronousWarmUpPreservesCancellationAndFatalSignals(): Unit = runBlocking {
        serviceWarmUpAudit(
            "synchronousWarmUpPreservesCancellationAndFatalSignals",
            verify = { report ->
                val rows = report.getJSONArray("signals")
                assertEquals(5, rows.length())
                assertTrue(
                    "WARM_UP_SERVICE_SIGNALS_MUST_REACH_CALLER",
                    (0 until rows.length()).all { index ->
                        val row = rows.getJSONObject(index)
                        row.getBoolean("sameThrownSignal") && row.getInt("inFlightAfterSignal") == 0 &&
                            if (row.getBoolean("cancellation")) {
                                row.getBoolean("sameEngineRecoveredAfterExplicitWarmUp") &&
                                    row.getInt("warmUpCallsAfterFollowup") == 2 &&
                                    row.getInt("pageCallsAfterFollowup") == 1
                            } else {
                                row.getBoolean("fatalFollowupRejectedOldEngine") &&
                                    row.getInt("warmUpCallsAfterFollowup") == 1 &&
                                    row.getInt("pageCallsAfterFollowup") == 0 &&
                                    row.getInt("closeCallsAfterFollowup") == 1
                            }
                    },
                )
            },
        ) { fixture, report ->
            val rows = JSONArray()
            for (signal in warmServiceSignals()) rows.put(fixture.synchronousSignal(signal))
            report.put("signals", rows).put("syntheticSignals", true)
                .put("actualMemoryExhaustion", false).put("publicWarmUpCalls", 6)
        }
    }

    /** The pre-fix cached engine never invokes its warm callback; this method is fixed-only. */
    @Test(timeout = 90_000)
    fun asynchronousWarmUpPreservesChildCompletionSignals(): Unit = runBlocking {
        serviceWarmUpAudit(
            "asynchronousWarmUpPreservesChildCompletionSignals",
            fixedOnly = true,
            verify = { report ->
                val rows = report.getJSONArray("asyncSignals")
                assertEquals(2, rows.length())
                assertTrue(
                    "WARM_UP_ASYNC_CHILD_SIGNAL_MUST_NOT_BE_CONSUMED",
                    (0 until rows.length()).all { index ->
                        val row = rows.getJSONObject(index)
                        row.getBoolean("actualChildCapturedWhileWarmUpBlocked") &&
                            row.getBoolean("completionCauseIsOriginalSignal") && row.getInt("warmUpCalls") == 1 &&
                            row.getInt("pageCalls") == 0 && row.getInt("inFlightAfterChild") == 0 &&
                            row.getBoolean("supervisorRemainedActive") &&
                            if (row.getBoolean("cancellation")) {
                                row.getInt("exceptionHandlerCalls") == 0
                            } else {
                                row.getInt("exceptionHandlerCalls") == 1 &&
                                    row.getBoolean("handlerReceivedOriginalSignal")
                            }
                    },
                )
            },
        ) { fixture, report ->
            val rows = JSONArray()
            for (signal in listOf(
                CancellationException("Synthetic warm-up cancellation"),
                AssertionError("Synthetic warm-up signal"),
            )) {
                rows.put(fixture.asynchronousSignal(signal))
            }
            report.put("asyncSignals", rows).put("publicWarmUpAsyncCalls", 2)
        }
    }

    /** Actual cancellation after a synchronous callback returns; selected only on the fixed build. */
    @Test(timeout = 90_000)
    fun cancelledWarmUpReturnCannotRegisterOrTranslatePage(): Unit = runBlocking {
        serviceWarmUpAudit(
            "cancelledWarmUpReturnCannotRegisterOrTranslatePage",
            fixedOnly = true,
            verify = { report ->
                assertTrue(
                    "WARM_UP_CANCELLED_RETURN_MUST_NOT_REGISTER_PAGE",
                    report.getBoolean("actualPageJobCancelledWhileWarmUpBlocked") &&
                        report.getBoolean("cancelledCallerPreservedSignal") &&
                        report.getInt("pageCallsBeforeExplicitRetry") == 0 &&
                        report.getInt("inFlightBeforeExplicitRetry") == 0 &&
                        !report.getBoolean("warmBeforeExplicitRetry") &&
                        report.getInt("warmUpCallsBeforeExplicitRetry") == 1 &&
                        report.getInt("warmUpCallsAfterExplicitRetry") == 2 &&
                        report.getInt("pageCallsAfterExplicitRetry") == 1 &&
                        report.getBoolean("warmAfterExplicitRetry"),
                )
            },
        ) { fixture, report ->
            fixture.cancelAtWarmUpReturn(report)
        }
    }
}

private enum class WarmPageKind {
    FAILED,
    SKIPPED,
    ;

    fun result(): PageResult = when (this) {
        FAILED -> PageResult.Failed("Synthetic ordinary page failure")
        SKIPPED -> PageResult.Skipped("Synthetic skipped page", PageStats(0, 0, 0, 0, 0, 0, 0, 0))
    }
}

private suspend fun serviceWarmUpAudit(
    method: String,
    fixedOnly: Boolean = false,
    verify: (JSONObject) -> Unit,
    block: suspend (WarmServiceFixture, JSONObject) -> Unit,
) = warmUpFailureAudit(method, native = false, verify = verify) { context, report ->
    report.put("scriptedService", true).put("fixedOnly", fixedOnly).put("actualActivity", false)
        .put("httpRequests", 0).put("nativeInference", false).put("liveHitomiOrLlmRequests", 0)
        .put("realModelInputsUnavailable", true).put("configurationSignatureExported", false)
    val fixture = WarmServiceFixture(context)
    var failure: Throwable? = null
    try {
        fixture.prepare(report)
        block(fixture, report)
    } catch (error: Throwable) {
        failure = error
    } finally {
        try {
            withContext(NonCancellable) { fixture.close(report) }
        } catch (cleanup: Throwable) {
            failure = combineWarmServiceFailure(failure, cleanup)
        }
    }
    failure?.let { throw it }
}

private class WarmServiceFixture(private val target: Context) {
    private val prefix = "warmup-service-${UUID.randomUUID()}"
    private val ownedJobs = mutableListOf<Job>()
    private val gateReleases = mutableListOf<() -> Unit>()
    private val services = mutableListOf<WarmServiceOwner>()
    private val bitmaps = mutableListOf<WarmBorrowedBitmap>()
    private var root: File? = null
    private var files: File? = null
    private var cache: File? = null
    private var backing: SharedPreferences? = null
    private var originalStorage: StoragePreferences? = null
    private var storageLease: StoragePreferences? = null
    private lateinit var context: Context
    private lateinit var preferences: TranslationPreferences

    fun prepare(report: JSONObject) {
        val directory = File(target.cacheDir.canonicalFile, prefix)
        check(!directory.exists() && directory.mkdir())
        check(directory.canonicalFile.parentFile == target.cacheDir.canonicalFile)
        root = directory
        val ownFiles = File(directory, "files").apply { check(mkdir()) }.also { files = it }
        val ownCache = File(directory, "cache").apply { check(mkdir()) }.also { cache = it }
        context = object : ContextWrapper(target) {
            override fun getFilesDir(): File = ownFiles
            override fun getCacheDir(): File = ownCache
        }
        val preferenceFile = File(target.applicationInfo.dataDir, "shared_prefs/$prefix.xml")
        check(!preferenceFile.exists())
        val ownBacking = target.getSharedPreferences(prefix, Context.MODE_PRIVATE).also { backing = it }
        check(ownBacking.all.isEmpty())
        val store = AndroidPreferenceStore(target, ownBacking)
        preferences = TranslationPreferences(store).apply {
            targetLangName.set("Korean")
            inpaintMethod.set("boxfill")
            liveInpaintMethod.set("boxfill")
        }
        val ownStorage = StoragePreferences(
            object : FolderProvider {
                override fun directory(): File = ownFiles
                override fun path(): String = ""
            },
            store,
        )
        originalStorage = TranslationEngineConfig.storagePreferencesOverride
        TranslationEngineConfig.storagePreferencesOverride = ownStorage
        storageLease = ownStorage
        assertSame(ownStorage, TranslationEngineConfig.storagePreferences)
        assertEquals("", ownStorage.baseStorageDirectory.get())
        assertEquals(null, TranslationEngineConfig.modelsDir(context))
        assertFalse(TranslationEngineConfig.downloadedDir(context).exists())
        assertEquals(null, TranslationEngineConfig.resolveModelSet(context))
        report.put("isolatedModelResolutionUnavailable", true).put("ownStorageLeaseInstalled", true)
            .put("ownPreferencesOnly", true)
    }

    suspend fun coldPageSequence(kind: WarmPageKind): JSONObject = coroutineScope {
        val entered = List(4) { CompletableDeferred<Unit>() }
        val release = List(4) { CompletableDeferred<Unit>() }
        gateReleases += { release.forEach { it.complete(Unit) } }
        val source = bitmap()
        val fake = WarmScriptedEngine(
            warm = { call -> if (call <= 2) throw IllegalStateException("Synthetic ordinary warm-up failure") },
            page = { call, input ->
                assertSame("WARM_UP_SERVICE_BORROWS_EXACT_BITMAP", source, input)
                check(call in 1..4)
                entered[call - 1].complete(Unit)
                release[call - 1].await()
                kind.result()
            },
        )
        val owner = service(fake)
        val first = async(start = CoroutineStart.UNDISPATCHED) { owner.service.translatePage(source, "boxfill") }
        ownedJobs += first
        withTimeout(10_000) { entered[0].await() }
        val second = async(start = CoroutineStart.UNDISPATCHED) { owner.service.translatePage(source, "boxfill") }
        ownedJobs += second
        val secondWaited = !entered[1].isCompleted
        release[0].complete(Unit)
        first.await()
        withTimeout(10_000) { entered[1].await() }
        val warmAfterFirst = warmed(owner.service)
        val third = async(start = CoroutineStart.UNDISPATCHED) { owner.service.translatePage(source, "boxfill") }
        ownedJobs += third
        val thirdWaited = !entered[2].isCompleted
        release[1].complete(Unit)
        second.await()
        withTimeout(10_000) { entered[2].await() }
        val warmAtThirdEntry = warmed(owner.service)
        val fourth = async(start = CoroutineStart.UNDISPATCHED) { owner.service.translatePage(source, "boxfill") }
        ownedJobs += fourth
        val fourthConcurrent = entered[3].isCompleted
        release[2].complete(Unit)
        release[3].complete(Unit)
        third.await()
        fourth.await()
        JSONObject().put("resultKind", kind.name).put("warmUpCalls", fake.warmCalls.get())
            .put("pageCalls", fake.pageCalls.get()).put("secondWaitedForFirst", secondWaited)
            .put("thirdWaitedForSecond", thirdWaited).put("warmAfterFirstReturned", warmAfterFirst)
            .put("warmAtThirdEntry", warmAtThirdEntry).put("fourthEnteredWhileThirdActive", fourthConcurrent)
            .put("warmAfterSuccess", warmed(owner.service)).put("inFlightAfterCalls", inFlight(owner.service))
    }

    suspend fun synchronousSignal(signal: Throwable): JSONObject {
        val source = bitmap()
        val fake = WarmScriptedEngine(
            warm = { call -> if (call == 1) throw signal },
            page = { _, input ->
                assertSame("WARM_UP_SERVICE_BORROWS_EXACT_BITMAP", source, input)
                PageResult.Failed("Synthetic followup page")
            },
        )
        val owner = service(fake)
        val thrown = warmServiceThrown { owner.service.warmUp("boxfill") }
        val inFlightAfter = inFlight(owner.service)
        val cancellation = signal is CancellationException
        var recovered = false
        var rejected = false
        if (cancellation) {
            owner.service.warmUp("boxfill")
            val result = owner.service.translatePage(source, "boxfill")
            recovered = result is PageResult.Failed && serviceField("engine").get(owner.service) === fake &&
                fake.closeCalls.get() == 0 && warmed(owner.service)
        } else {
            val result = owner.service.translatePage(source, "boxfill")
            rejected = result is PageResult.Failed && fake.pageCalls.get() == 0 && fake.closeCalls.get() == 1 &&
                serviceField("engine").get(owner.service) == null
        }
        return JSONObject().put("signalClass", signal.javaClass.simpleName).put("cancellation", cancellation)
            .put("sameThrownSignal", thrown === signal).put("inFlightAfterSignal", inFlightAfter)
            .put("sameEngineRecoveredAfterExplicitWarmUp", recovered).put("fatalFollowupRejectedOldEngine", rejected)
            .put("warmUpCallsAfterFollowup", fake.warmCalls.get()).put("pageCallsAfterFollowup", fake.pageCalls.get())
            .put("closeCallsAfterFollowup", fake.closeCalls.get())
    }

    suspend fun asynchronousSignal(signal: Throwable): JSONObject {
        val entered = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        gateReleases += { release.countDown() }
        val fake = WarmScriptedEngine(
            warm = {
                entered.complete(Unit)
                check(release.await(10, TimeUnit.SECONDS)) { "Warm-up fixture gate was not released" }
                throw signal
            },
            page = { _, _ -> error("WARM_UP_ASYNC_MUST_NOT_TRANSLATE") },
        )
        val owner = service(fake)
        val handlerErrors = ConcurrentLinkedQueue<Throwable>()
        val handlerEntered = CompletableDeferred<Throwable>()
        val supervisor = SupervisorJob()
        val scope = CoroutineScope(
            supervisor + Dispatchers.Default + CoroutineExceptionHandler { _, error ->
                handlerErrors += error
                handlerEntered.complete(error)
            },
        )
        owner.replacementScope = scope
        serviceField("scope").set(owner.service, scope)
        owner.service.warmUpAsync(forLive = false)
        withTimeout(10_000) { entered.await() }
        val child = supervisor.children.toList().single()
        ownedJobs += child
        val completed = CompletableDeferred<Throwable?>()
        val registration = child.invokeOnCompletion { completed.complete(it) }
        val captured = child.isActive && !child.isCompleted
        release.countDown()
        val cause = withTimeout(10_000) { completed.await().also { child.join() } }
        val cancellation = signal is CancellationException
        val handled = if (cancellation) null else withTimeout(10_000) { handlerEntered.await() }
        registration.dispose()
        return JSONObject().put("signalClass", signal.javaClass.simpleName).put("cancellation", cancellation)
            .put("actualChildCapturedWhileWarmUpBlocked", captured)
            .put("completionCauseIsOriginalSignal", cause === signal)
            .put("exceptionHandlerCalls", handlerErrors.size).put("handlerReceivedOriginalSignal", handled === signal)
            .put("supervisorRemainedActive", supervisor.isActive).put("warmUpCalls", fake.warmCalls.get())
            .put("pageCalls", fake.pageCalls.get()).put("inFlightAfterChild", inFlight(owner.service))
    }

    suspend fun cancelAtWarmUpReturn(report: JSONObject): Unit = coroutineScope {
        val source = bitmap()
        val entered = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        gateReleases += { release.countDown() }
        val fake = WarmScriptedEngine(
            warm = { call ->
                if (call == 1) {
                    entered.complete(Unit)
                    check(release.await(10, TimeUnit.SECONDS)) { "Warm-up fixture gate was not released" }
                }
            },
            page = { _, input ->
                assertSame("WARM_UP_SERVICE_BORROWS_EXACT_BITMAP", source, input)
                PageResult.Failed("Synthetic followup page")
            },
        )
        val owner = service(fake)
        val call = async(Dispatchers.Default) { owner.service.translatePage(source, "boxfill") }
        ownedJobs += call
        withTimeout(10_000) { entered.await() }
        val signal = CancellationException("Synthetic cancellation during synchronous warm-up")
        call.cancel(signal)
        val cancelledWhileBlocked = call.isCancelled && !call.isCompleted
        release.countDown()
        val thrown = warmServiceThrown { call.await() }
        call.join()
        report.put("actualPageJobCancelledWhileWarmUpBlocked", cancelledWhileBlocked)
            .put("cancelledCallerPreservedSignal", thrown === signal)
            .put("pageCallsBeforeExplicitRetry", fake.pageCalls.get())
            .put("inFlightBeforeExplicitRetry", inFlight(owner.service))
            .put("warmBeforeExplicitRetry", warmed(owner.service))
            .put("warmUpCallsBeforeExplicitRetry", fake.warmCalls.get())
        owner.service.warmUp("boxfill")
        owner.service.translatePage(source, "boxfill")
        report.put("warmUpCallsAfterExplicitRetry", fake.warmCalls.get())
            .put("pageCallsAfterExplicitRetry", fake.pageCalls.get())
            .put("warmAfterExplicitRetry", warmed(owner.service))
    }

    suspend fun close(report: JSONObject) {
        var failure: Throwable? = null
        suspend fun cleanup(action: suspend () -> Unit): Boolean =
            try {
                action()
                true
            } catch (error: Throwable) {
                failure = combineWarmServiceFailure(failure, error)
                false
            }
        gateReleases.forEach { release -> cleanup { release() } }
        ownedJobs.forEach { job -> cleanup { withTimeout(10_000) { job.cancelAndJoin() } } }
        for (owner in services.asReversed()) {
            cleanup { withTimeout(10_000) { owner.service.shutdown() } }
            cleanup {
                assertEquals("WARM_UP_SERVICE_CLOSES_OWN_ENGINE_ONCE", 1, owner.engine.closeCalls.get())
                assertEquals("WARM_UP_SERVICE_CLOSE_HAS_NO_ACTIVE_PAGE", 0, owner.engine.activeAtClose.get())
                assertEquals("WARM_UP_SERVICE_FINAL_IN_FLIGHT", 0, inFlight(owner.service))
            }
            cleanup {
                owner.replacementScope?.coroutineContext?.get(Job)?.let { withTimeout(10_000) { it.cancelAndJoin() } }
            }
            cleanup {
                requireNotNull(owner.originalScope.coroutineContext[Job]).let {
                    withTimeout(10_000) { it.cancelAndJoin() }
                }
            }
        }
        val drained = ownedJobs.all { it.isCompleted } && services.all { owner ->
            owner.originalScope.coroutineContext[Job]?.isCompleted == true &&
                (owner.replacementScope?.coroutineContext?.get(Job)?.isCompleted ?: true)
        }
        report.put("ownServicesAndOriginalReplacementScopesDrained", drained)
        if (!drained) {
            // Never recycle a borrowed input or expose user model storage to an undrained task.
            report.put("ownedResourcesReleased", false)
            throw combineWarmServiceFailure(failure, AssertionError("WARM_UP_SERVICE_OWNED_JOBS_MUST_DRAIN"))
        }
        var borrowedExact = true
        for (borrowed in bitmaps) {
            val exact = cleanup {
                try {
                    assertFalse("WARM_UP_SERVICE_BORROWED_BITMAP_ALIVE", borrowed.bitmap.isRecycled)
                    assertEquals(borrowed.density, borrowed.bitmap.density)
                    assertArrayEquals(
                        "WARM_UP_SERVICE_BORROWED_BITMAP_PIXELS",
                        borrowed.pixels,
                        pixels(borrowed.bitmap),
                    )
                } finally {
                    borrowed.bitmap.recycle()
                }
            }
            if (!exact) borrowedExact = false
        }
        report.put("borrowedInputsExactBeforeOwnCleanup", borrowedExact)
            .put("ownedBitmapsRecycled", bitmaps.all { it.bitmap.isRecycled })
        cleanup {
            storageLease?.let { lease ->
                try {
                    assertSame(lease, TranslationEngineConfig.storagePreferences)
                } finally {
                    TranslationEngineConfig.storagePreferencesOverride = originalStorage
                    assertSame(originalStorage, TranslationEngineConfig.storagePreferencesOverride)
                }
            }
            report.put("staticModelStorageRestored", true)
        }
        cleanup { backing?.let { check(it.edit().clear().commit()) } }
        cleanup {
            if (backing != null) check(target.deleteSharedPreferences(prefix))
            report.put("ownedPreferencesRemoved", true)
        }
        root?.let { directory ->
            cleanup {
                check(directory.name == prefix && directory.canonicalFile.parentFile == target.cacheDir.canonicalFile)
                check(directory.isDirectory && !Files.isSymbolicLink(directory.toPath()))
            }
            for (child in listOfNotNull(files, cache)) {
                cleanup {
                    check(child.canonicalFile.parentFile == directory && !Files.isSymbolicLink(child.toPath()))
                    check(child.listFiles()?.isEmpty() == true && child.delete())
                }
            }
            cleanup {
                check(directory.listFiles()?.isEmpty() == true && directory.delete())
            }
        }
        cleanup {
            check(root?.exists() != true)
            report.put("ownedFilesRemoved", true)
        }
        report.put("ownedResourcesReleased", failure == null)
        failure?.let { throw it }
    }

    private fun service(fake: WarmScriptedEngine): WarmServiceOwner {
        val service = TranslationEngineService(context)
        val owner = WarmServiceOwner(service, fake, serviceField("scope").get(service) as CoroutineScope)
        services += owner
        serviceField("translationPreferences").set(service, preferences)
        val signature = TranslationEngineService::class.java.getDeclaredMethod(
            "configSignature",
            String::class.java,
            TranslationPreferences::class.java,
        ).apply { isAccessible = true }.invoke(service, "boxfill", preferences.snapshot()) as String
        serviceField("engine").set(service, fake)
        serviceField("builtSignature").set(service, signature)
        serviceField("warmedUp").setBoolean(service, false)
        @Suppress("UNCHECKED_CAST")
        (serviceField("_warm").get(service) as MutableStateFlow<Boolean>).value = true
        service.onForeground()
        return owner
    }

    private fun bitmap(): Bitmap = Bitmap.createBitmap(
        IntArray(64) { Color.rgb(it * 3, it * 2, it) },
        8,
        8,
        Bitmap.Config.ARGB_8888,
    ).apply {
        density = 320
        bitmaps += WarmBorrowedBitmap(this, pixels(this), density)
    }
}

private data class WarmServiceOwner(
    val service: TranslationEngineService,
    val engine: WarmScriptedEngine,
    val originalScope: CoroutineScope,
    var replacementScope: CoroutineScope? = null,
)

private data class WarmBorrowedBitmap(val bitmap: Bitmap, val pixels: IntArray, val density: Int)

private class WarmScriptedEngine(
    private val warm: (Int) -> Unit,
    private val page: suspend (Int, Bitmap) -> PageResult,
) : TranslationEngine {
    val warmCalls = AtomicInteger()
    val pageCalls = AtomicInteger()
    val closeCalls = AtomicInteger()
    val activeAtClose = AtomicInteger()
    private val activePages = AtomicInteger()

    override fun warmUp() = warm(warmCalls.incrementAndGet())

    override suspend fun translatePage(page: Bitmap): PageResult {
        val call = pageCalls.incrementAndGet()
        activePages.incrementAndGet()
        return try {
            this.page(call, page)
        } finally {
            activePages.decrementAndGet()
        }
    }

    override fun close() {
        activeAtClose.addAndGet(activePages.get())
        closeCalls.incrementAndGet()
    }
}

private suspend fun warmServiceThrown(block: suspend () -> Any?): Throwable? = try {
    block()
    null
} catch (error: Throwable) {
    error
}

private fun warmServiceSignals(): List<Throwable> = listOf(
    CancellationException("Synthetic warm-up cancellation"),
    AssertionError("Synthetic warm-up signal"),
    OutOfMemoryError("Synthetic warm-up signal"),
    LinkageError("Synthetic warm-up signal"),
    StackOverflowError("Synthetic warm-up signal"),
)

private fun serviceField(name: String) = TranslationEngineService::class.java.getDeclaredField(name).apply {
    isAccessible = true
}

private fun warmed(service: TranslationEngineService): Boolean = serviceField("warmedUp").getBoolean(service)

private fun inFlight(service: TranslationEngineService): Int =
    (serviceField("inFlight").get(service) as AtomicInteger).get()

private fun pixels(bitmap: Bitmap): IntArray = IntArray(bitmap.width * bitmap.height).also {
    bitmap.getPixels(it, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
}

private fun combineWarmServiceFailure(original: Throwable?, next: Throwable): Throwable =
    original?.apply { if (next !== this) addSuppressed(next) } ?: next
