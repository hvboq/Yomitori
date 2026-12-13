package mihon.translation

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Debug
import android.os.SystemClock
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import eu.kanade.domain.base.BasePreferences
import eu.kanade.tachiyomi.data.translation.TranslationEngineService
import eu.kanade.tachiyomi.ui.main.MainActivity
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import li.joye.yakuyomi.engine.PageResult
import li.joye.yakuyomi.engine.PageStats
import li.joye.yakuyomi.engine.TranslationEngine
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import tachiyomi.domain.translation.service.TranslationPreferences
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Native process-lifecycle integration and isolated races, without external translation requests. */
@RunWith(AndroidJUnit4::class)
class EngineLifecycleTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun appProcessStopReleasesNativeModelsAndResumeReacquires() = runBlocking<Unit> {
        check(context.packageName == "app.yomitori.yakuyomi.audit") { "ISOLATED_AUDIT_REQUIRED" }
        NativeDiagnosticIdleGuard.requireIdle(context)
        val preferences = Injekt.get<TranslationPreferences>()
        val method = "boxfill"
        val intent = Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        val report = JSONObject().put("startedAtEpochMs", System.currentTimeMillis())
            .put("providerIsLoopback", true).put("inpaintMethod", method)
            .put("closeEvidence", "Service engine detached and lifecycle mutex acquired after close returned")
            .put("memoryIsObservationalNoPassThreshold", true)
        OnlineReaderSettings(context).use { settings ->
            // A fresh MainActivity writes false even when the preference was absent.
            settings.set(Injekt.get<BasePreferences>().incognitoMode, false)
            settings.set(preferences.translationMasterEnabled, false)
            settings.set(preferences.liveTranslate, false)
            settings.set(preferences.provider, "custom")
            settings.set(preferences.apiBase, "http://127.0.0.1:1/v1/")
            settings.set(preferences.model, "lifecycle-fixture")
            settings.set(preferences.apiKeyFor("custom"), "")
            NativeDiagnosticIdleGuard.requireIdle(context)
            val service = Injekt.get<TranslationEngineService>()
            assertTrue("Local models and temporary provider must be ready", service.isReady())
            try {
                ActivityScenario.launch<MainActivity>(intent).use { scenario ->
                    scenario.onActivity { it.ready = true }
                    awaitEngineTestProcessState(true)
                    service.warmUp(method)
                    assertTrue(service.warm.value)
                    val first = verifiedWarmEngine(service)
                    report.put("afterWarm", memory(service))
                    // Real Activity -> ProcessLifecycleOwner -> App.onStop -> prewarm adapter -> service.
                    // No direct service.onBackground()/App.onStop() invocation in this test.
                    report.put("activityStopRequestedElapsedRealtimeMs", SystemClock.elapsedRealtime())
                    scenario.moveToState(Lifecycle.State.CREATED)
                    val stopped = awaitEngineTestProcessState(false)
                    val stopObservedAt = SystemClock.elapsedRealtime()
                    report.put("processStoppedState", stopped.name)
                        .put("processStopObservedElapsedRealtimeMs", stopObservedAt)
                    delay(30_000)
                    assertTrue("Normal short background transition keeps warm models", service.warm.value)
                    report.put("beforeClose", memory(service))
                    withTimeout(45_000) {
                        service.warm.first { !it }
                        // The lifecycle mutex is released after the service's close call returns.
                        (field("mutex").get(service) as Mutex).withLock { assertNull(engine(service)) }
                    }
                    report.put("backgroundCloseElapsedMs", SystemClock.elapsedRealtime() - stopObservedAt)
                        .put("afterClose", memory(service))
                    scenario.moveToState(Lifecycle.State.RESUMED)
                    report.put("processResumedState", awaitEngineTestProcessState(true).name)
                    service.warmUp(method)
                    assertTrue(service.warm.value)
                    val reacquired = verifiedWarmEngine(service)
                    assertNotSame("Released native engine must be recreated", first, reacquired)
                    report.put("nativeEngineIdentityChanged", first !== reacquired)
                        .put("afterReacquire", memory(service))
                    verifyBlankPage(service, method)
                    assertTrue("Inference must use the reacquired engine", reacquired === verifiedWarmEngine(service))
                    report.put("blankPageSkipped", true).put("blankPageDetectedLines", 0)
                }
            } finally {
                withContext(NonCancellable) { service.shutdown() }
            }
            assertFalse(service.warm.value)
            report.put("afterFinalShutdown", memory(service))
            NativeDiagnosticIdleGuard.requireIdle(context)
        }
        report.put("temporarySettingsRestored", true).put("passed", true)
        val output = File(context.getExternalFilesDir(null), "engine-lifecycle/result.json")
        check(output.parentFile!!.isDirectory || output.parentFile!!.mkdirs())
        output.writeText(report.toString(2))
        println("ENGINE_LIFECYCLE_REPORT=${output.absolutePath}")
        println(report.toString(2))
    }

    @Test
    fun suspendingShutdownWaitsForBothPagesAndNativeClose() = runBlocking<Unit> {
        val started = List(2) { CompletableDeferred<Unit>() }
        val finish = List(2) { CompletableDeferred<Unit>() }
        val sequence = AtomicInteger()
        val closeStarted = CompletableDeferred<Unit>()
        val allowClose = CountDownLatch(1)
        val closed = AtomicInteger()
        val fake = object : TranslationEngine {
            override suspend fun translatePage(page: Bitmap): PageResult {
                val index = sequence.getAndIncrement()
                started[index].complete(Unit)
                finish[index].await()
                return skipped("shutdown lifecycle fixture")
            }
            override fun warmUp() = Unit
            override fun close() {
                closeStarted.complete(Unit)
                check(allowClose.await(10, TimeUnit.SECONDS)) { "Test did not release native close" }
                closed.incrementAndGet()
            }
        }
        val service = isolatedService(fake)
        val page = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
        try {
            val calls = List(2) { async(Dispatchers.Default) { service.translatePage(page, "boxfill") } }
            withTimeout(10_000) { started.forEach { it.await() } }
            val shutdown = async(Dispatchers.Default) { service.shutdown() }
            delay(100)
            assertFalse("shutdown must wait for both pages", shutdown.isCompleted)
            finish[0].complete(Unit)
            withTimeout(10_000) { while (calls.count { it.isCompleted } != 1) delay(10) }
            assertFalse("shutdown must still wait for the second page", shutdown.isCompleted)
            finish[1].complete(Unit)
            withTimeout(10_000) {
                calls.forEach { it.await() }
                closeStarted.await()
            }
            assertFalse("Detach alone must not complete shutdown", shutdown.isCompleted)
            assertEquals(0, closed.get())
            allowClose.countDown()
            withTimeout(10_000) { shutdown.await() }
            assertEquals(1, closed.get())
            assertFalse(service.warm.value)
        } finally {
            finish.forEach { it.complete(Unit) }
            allowClose.countDown()
            service.shutdown()
            page.recycle()
        }
    }

    @Test
    fun cancellingShutdownCallerCannotLoseDeferredNativeRelease() = runBlocking<Unit> {
        val started = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val closed = CompletableDeferred<Unit>()
        val closeCount = AtomicInteger()
        val fake = object : TranslationEngine {
            override suspend fun translatePage(page: Bitmap): PageResult {
                started.complete(Unit)
                finish.await()
                return skipped("cancelled shutdown caller fixture")
            }
            override fun warmUp() = Unit
            override fun close() {
                closeCount.incrementAndGet()
                closed.complete(Unit)
            }
        }
        val service = isolatedService(fake)
        val page = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
        try {
            val call = async(Dispatchers.Default) { service.translatePage(page, "boxfill") }
            withTimeout(10_000) { started.await() }
            // UNDISPATCHED registers the explicit request before its first IO suspension.
            val shutdown = async(start = CoroutineStart.UNDISPATCHED) { service.shutdown() }
            shutdown.cancelAndJoin()
            assertEquals(0, closeCount.get())
            finish.complete(Unit)
            assertTrue(call.await() is PageResult.Skipped)
            withTimeout(10_000) { closed.await() }
            assertEquals(1, closeCount.get())
            assertFalse(service.warm.value)
        } finally {
            finish.complete(Unit)
            service.shutdown()
            page.recycle()
        }
    }

    @Test
    fun trimDuringConcurrentPagesReturnsImmediatelyAndClosesOnlyAfterBothFinish() = runBlocking<Unit> {
        val active = AtomicInteger()
        val closed = AtomicInteger()
        val started = List(2) { CompletableDeferred<Unit>() }
        val finish = List(2) { CompletableDeferred<Unit>() }
        val sequence = AtomicInteger()
        val fake = object : TranslationEngine {
            override suspend fun translatePage(page: Bitmap): PageResult {
                val index = sequence.getAndIncrement()
                active.incrementAndGet()
                started[index].complete(Unit)
                return try {
                    finish[index].await()
                    skipped("lifecycle fixture")
                } finally {
                    active.decrementAndGet()
                }
            }
            override fun warmUp() = Unit
            override fun close() {
                check(active.get() == 0) { "Closed an engine still used by a page" }
                closed.incrementAndGet()
            }
        }
        val service = isolatedService(fake)
        val page = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
        try {
            val calls = List(2) { async(Dispatchers.Default) { service.translatePage(page, "boxfill") } }
            withTimeout(10_000) { started.forEach { it.await() } }
            // Run the real callback entry on main: close must happen on IO after this returns.
            InstrumentationRegistry.getInstrumentation().runOnMainSync { service.shutdownBlocking() }
            delay(100)
            assertEquals(0, closed.get())
            assertTrue(service.warm.value)
            finish[0].complete(Unit)
            withTimeout(10_000) { while (active.get() != 1) delay(10) }
            assertEquals(0, closed.get())
            finish[1].complete(Unit)
            calls.forEach { assertTrue(it.await() is PageResult.Skipped) }
            withTimeout(10_000) { while (closed.get() == 0) delay(10) }
            assertEquals(1, closed.get())
            assertFalse(service.warm.value)
        } finally {
            finish.forEach { it.complete(Unit) }
            service.shutdown()
            page.recycle()
        }
    }

    private fun engine(service: TranslationEngineService): TranslationEngine? = field("engine").get(service)
        as TranslationEngine?

    private suspend fun verifyBlankPage(service: TranslationEngineService, method: String) {
        val page = Bitmap.createBitmap(256, 256, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }
        try {
            val result = service.translatePage(page, method)
            try {
                assertTrue("Blank page must run through the reacquired engine", result is PageResult.Skipped)
                val skipped = result as PageResult.Skipped
                assertEquals("Blank page must have no detected lines", 0, skipped.stats.lines)
                assertEquals(true, skipped.analysis?.progress?.noTextDetected)
                assertFalse("Input bitmap remains caller-owned", page.isRecycled)
            } finally {
                when (result) {
                    is PageResult.Translated -> {
                        result.page.recycle()
                        result.analysis?.mask?.recycle()
                    }
                    is PageResult.Partial -> {
                        result.page.recycle()
                        result.analysis.mask.recycle()
                    }
                    is PageResult.Skipped -> result.analysis?.mask?.recycle()
                    is PageResult.Failed -> Unit
                }
            }
        } finally {
            page.recycle()
        }
    }

    private suspend fun verifiedWarmEngine(service: TranslationEngineService): TranslationEngine =
        (field("mutex").get(service) as Mutex).withLock {
            check(field("warmedUp").getBoolean(service)) { "NATIVE_WARMUP_NOT_COMPLETED" }
            checkNotNull(engine(service)) { "NATIVE_ENGINE_NOT_CREATED" }
        }

    private fun skipped(reason: String) = PageResult.Skipped(reason, PageStats(0, 0, 0, 0, 0, 0, 0, 0))

    private fun memory(service: TranslationEngineService): JSONObject {
        val info = Debug.MemoryInfo().also(Debug::getMemoryInfo)
        return JSONObject().put("epochMs", System.currentTimeMillis())
            .put("elapsedRealtimeMs", SystemClock.elapsedRealtime())
            .put("nativeHeapAllocatedBytes", Debug.getNativeHeapAllocatedSize())
            .put("pssKiB", info.totalPss).put("warm", service.warm.value)
    }

    private fun field(name: String) = TranslationEngineService::class.java.getDeclaredField(name).apply {
        isAccessible = true
    }

    private fun isolatedService(engine: TranslationEngine): TranslationEngineService {
        val service = TranslationEngineService(context)
        val signature = TranslationEngineService::class.java.getDeclaredMethod(
            "configSignature",
            String::class.java,
            TranslationPreferences::class.java,
        ).apply { isAccessible = true }.invoke(service, "boxfill", Injekt.get<TranslationPreferences>().snapshot())
        field("engine").set(service, engine)
        field("builtSignature").set(service, signature)
        field("warmedUp").setBoolean(service, true)
        @Suppress("UNCHECKED_CAST")
        (field("_warm").get(service) as MutableStateFlow<Boolean>).value = true
        service.onForeground()
        return service
    }
}

internal suspend fun awaitEngineTestProcessState(expected: Boolean) = withTimeout(10_000) {
    withContext(Dispatchers.Main.immediate) {
        ProcessLifecycleOwner.get().lifecycle.currentStateFlow.first {
            it.isAtLeast(Lifecycle.State.STARTED) == expected
        }
    }
}
