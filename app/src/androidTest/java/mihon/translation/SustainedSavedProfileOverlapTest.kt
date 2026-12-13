package mihon.translation

import android.content.Context
import android.graphics.BitmapFactory
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import android.util.AtomicFile
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.data.translation.EngineConfigMapping
import eu.kanade.tachiyomi.data.translation.PageMaterials
import eu.kanade.tachiyomi.data.translation.PageTranslator
import eu.kanade.tachiyomi.data.translation.TranslationEngineConfig
import eu.kanade.tachiyomi.source.model.SChapter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import li.joye.yakuyomi.engine.EngineTrace
import li.joye.yakuyomi.engine.LlmTranslator
import li.joye.yakuyomi.engine.ModelSet
import li.joye.yakuyomi.engine.Pipeline
import li.joye.yakuyomi.engine.TranslationEngine
import mihon.source.hitomi.HitomiSource
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith
import tachiyomi.domain.translation.service.TranslationPreferences
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.URI
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/** Fresh stored-page API calls share one warm service; this is not a long-lived Reader Activity test. */
@RunWith(AndroidJUnit4::class)
class SustainedSavedProfileOverlapTest {
    @Test(timeout = 4_500_000)
    fun warmServiceProcessesFreshOverlappedCyclesForRequestedWindow(): Unit = runBlocking {
        val args = Arguments.read()
        val context = auditContext()
        val identity = processIdentity()
        val recorder = Recorder(context, args.runId)
        val report = JSONObject().put("schemaVersion", 1).put("runId", args.runId).put("mode", args.mode)
            .put("passed", false).put("completed", false).put("processingPassed", false)
            .put("durationPassed", false).put("storagePassed", false).put("cleanupPassed", false)
            .put("memoryCollectionComplete", false).put("cyclesCompleted", 0).put("pagesCompleted", 0)
            .put("workloadMinimumMs", args.minimumMs).put("workloadWallCapMs", WORKLOAD_CAP_MS)
            .put("clockDeltaQuantizationToleranceMs", CLOCK_DELTA_QUANTIZATION_TOLERANCE_MS)
            .put("maxCycles", MAX_CYCLES).put("minimumCycles", 2).put("processIdentity", identity)
            .put("storageHeadroomRequiredBytes", MIN_FREE_STORAGE_BYTES).put("storageAdmissionReservesDisk", false)
            .put("rootFacts", recorder.rootFacts()).put("normalApplicationSingletonUsed", false)
            .put("readerActivityExercised", false).put("chapterQueueUiExercised", false)
            .put("foregroundLifecycleSimulatedViaServiceApi", true).put("uniqueEncodedInputs", 0)
            .put("freshChapterCopiesPerCycle", 4).put("freshReaderCopiesPerCycle", 1)
            .put("imageAcquiredOnceBeforeWorkload", false).put("networkDownloadThroughoutWindow", false)
            .put("signatureFieldsExported", false).put("signatureFieldsHashed", false)
            .put("requestPayloadObserved", false).put("logicalRequestsMeasured", false)
            .put("physicalHttpAttemptsMeasured", false).put("apiKeyUsed", false)
            .put("leakAbsenceProven", false).put("nativePoolResidentBytes", JSONObject.NULL)
            .put("postCloseBoundary", "wholeOnlineReaderFlowScopeClose")
            .put("originalRawPreferencesModelsAndFilesRequireIndependentHostCheck", true)
        // A killed or disconnected attempt retains a false checkpoint instead of an absent success record.
        try {
            recorder.checkpoint(report)
            recorder.status(report, "prepared")
        } catch (error: Throwable) {
            try {
                recorder.close()
            } catch (closeFailure: Throwable) {
                throw retainFailure(error, closeFailure)
            }
            throw error
        }
        var scope: OnlineReaderFlowScope? = null
        var failure: Throwable? = null
        var sampler: PhysicalProcessMemorySampler? = null
        var memoryComplete = true
        val postClose = JSONArray()
        val transport = TransportMetrics()
        val power = context.getSystemService(PowerManager::class.java)
        val wake = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Yomitori:SavedProfileSoak")
        wake.setReferenceCounted(false)
        try {
            NativeDiagnosticIdleGuard.requireIdle(context)
            val memorySampler = PhysicalProcessMemorySampler(modelBasenames(context))
            sampler = memorySampler
            val beforeCreate = memorySampler.sample(detailed = true)
            memoryComplete = memoryComplete && detailedComplete(beforeCreate)
            report.put("beforeScopeCreationMemory", beforeCreate)
            wake.acquire(4_200_000L)
            check(wake.isHeld) { "BOUNDED_PARTIAL_WAKE_LOCK_REQUIRED" }
            report.put("powerBefore", powerState(power, wake))
            recorder.checkpoint(report)
            scope = OnlineReaderFlowScope(context)
            executeWithScope(
                context, checkNotNull(scope), args, memorySampler, power, wake, identity, recorder, report, transport,
            )
            report.put("processingPassed", true).put("storagePassed", true)
        } catch (error: Throwable) {
            failure = error
            report.put("failureClass", error.javaClass.simpleName)
        } finally {
            try {
                withContext(NonCancellable) {
                    val memory = sampler
                    if (memory != null) {
                        try {
                            val beforeClose = memory.sample(detailed = true)
                            memoryComplete = memoryComplete && detailedComplete(beforeClose)
                            report.put("beforeWholeScopeCloseMemory", beforeClose)
                        } catch (error: Throwable) {
                            memoryComplete = false
                            failure = retainFailure(failure, error)
                            report.put("memoryFailureClass", error.javaClass.simpleName)
                        }
                    } else {
                        memoryComplete = false
                    }
                    try {
                        scope?.let { report.put("scopeCleanup", closeScope(it)) }
                        scope = null
                        report.put("cleanupPassed", true)
                    } catch (error: Throwable) {
                        failure = retainFailure(failure, error)
                        report.put("cleanupFailureClass", error.javaClass.simpleName)
                    }
                    try {
                        report.put("llmTransport", transport.finishAfterScopeClose(report.getBoolean("cleanupPassed")))
                    } catch (error: Throwable) {
                        failure = retainFailure(failure, error)
                        report.put("transportFailureClass", error.javaClass.simpleName)
                    }
                    val closedAt = SystemClock.elapsedRealtime()
                    if (memory != null && report.getBoolean("cleanupPassed")) {
                        for (offset in listOf(0L, 30_000L, 120_000L)) {
                            try {
                                val remaining = offset - (SystemClock.elapsedRealtime() - closedAt)
                                if (remaining > 0) delay(remaining)
                                val sample = memory.sample(detailed = true)
                                memoryComplete = memoryComplete && detailedComplete(sample)
                                postClose.put(
                                    JSONObject().put("requestedOffsetMs", offset)
                                        .put("actualOffsetMs", SystemClock.elapsedRealtime() - closedAt)
                                        .put("memory", sample),
                                )
                                report.put("postWholeScopeCloseMemory", postClose)
                                recorder.checkpoint(report)
                            } catch (error: Throwable) {
                                memoryComplete = false
                                failure = retainFailure(failure, error)
                                report.put("memoryFailureClass", error.javaClass.simpleName)
                                break
                            }
                        }
                    }
                    val requiredBaselineSamples = listOf("beforeScopeCreationMemory", "beforeWholeScopeCloseMemory")
                    val baselinesComplete = requiredBaselineSamples.all { key ->
                        report.optJSONObject(key)?.optJSONObject("selfSmaps")?.optBoolean("complete") == true
                    }
                    val allMemoryCollected = memoryComplete && baselinesComplete && postClose.length() == 3
                    report.put("memoryCollectionComplete", allMemoryCollected)
                        .put("powerAfter", powerState(power, wake))
                    if (wake.isHeld) wake.release()
                    report.put("wakeLockReleased", !wake.isHeld)
                    try {
                        check(processIdentity().toString() == identity.toString()) { "PROCESS_IDENTITY_CHANGED" }
                        NativeDiagnosticIdleGuard.requireIdle(context)
                        report.put("postCleanupOriginalIdle", true)
                    } catch (error: Throwable) {
                        failure = retainFailure(failure, error)
                        report.put("postCleanupFailureClass", error.javaClass.simpleName)
                        report.put("cleanupPassed", false)
                    }
                    report.put("completed", true).put(
                        "passed",
                        failure == null &&
                            listOf(
                                "processingPassed",
                                "durationPassed",
                                "storagePassed",
                                "cleanupPassed",
                                "memoryCollectionComplete",
                            )
                                .all { report.getBoolean(it) },
                    )
                    try {
                        val sealedFiles = recorder.seal(report)
                        recorder.status(report, "sealed", sealedFiles)
                    } catch (error: Throwable) {
                        failure = retainFailure(failure, error)
                        throw checkNotNull(failure)
                    }
                }
            } catch (error: Throwable) {
                failure = retainFailure(failure, error)
            } finally {
                try {
                    if (wake.isHeld) wake.release()
                } catch (error: Throwable) {
                    failure = retainFailure(failure, error)
                }
                try {
                    recorder.close()
                } catch (error: Throwable) {
                    failure = retainFailure(failure, error)
                }
            }
        }
        failure?.let { throw it }
        check(report.getBoolean("passed")) { "SAVED_PROFILE_SOAK_INCOMPLETE_SEE_PRIVATE_REPORT" }
    }

    @Test(timeout = 60_000)
    fun memorySamplerObservesOwnProcessWithoutLoadingModels() {
        val context = auditContext(requireArm64 = false)
        NativeDiagnosticIdleGuard.requireIdle(context)
        val names = mutableSetOf("sentinel.bin")
        val sampler = PhysicalProcessMemorySampler(names)
        names.clear()
        names += "changed.bin"
        val bucket = PhysicalProcessMemorySampler::class.java.getDeclaredMethod("smapsBucket", String::class.java)
            .apply { isAccessible = true }
        check(bucket.invoke(sampler, "/neutral/sentinel.bin") == "modelNamedFile")
        check(bucket.invoke(sampler, "/neutral/sentinel.bin (deleted)") == "modelNamedFile")
        check(bucket.invoke(sampler, "/neutral/changed.bin") == "otherFileNamed")
        val basic = sampler.sample()
        requireBasicMemory(basic)
        check(!basic.has("selfSmaps"))
        val detailed = sampler.sample(detailed = true)
        requireBasicMemory(detailed)
        val smaps = detailed.getJSONObject("selfSmaps")
        if (smaps.getBoolean("complete")) {
            check(!smaps.isNull("buckets") && !smaps.isNull("totalsKiB"))
        } else {
            check(smaps.isNull("buckets") && smaps.isNull("totalsKiB"))
        }
        check(!detailed.toString().contains("/neutral/") && !detailed.toString().contains("sentinel.bin"))
        check(durationSatisfied(43, 2_704_686L, 2_704_687L, 2_700_000L))
        check(durationSatisfied(2, 60_000L, 60_001L, 60_000L))
        check(durationSatisfied(2, 60_001L, 60_000L, 60_000L))
        check(durationSatisfied(2, WORKLOAD_CAP_MS, WORKLOAD_CAP_MS + 1, 60_000L))
        check(!durationSatisfied(2, 60_000L, 60_002L, 60_000L))
        check(!durationSatisfied(2, 59_999L, 60_000L, 60_000L))
        check(!durationSatisfied(2, 60_000L, 59_999L, 60_000L))
        check(!durationSatisfied(1, 60_001L, 60_000L, 60_000L))
        check(!durationSatisfied(2, WORKLOAD_CAP_MS + 1, WORKLOAD_CAP_MS, 60_000L))
        check(!durationSatisfied(2, 60_000L, 3_600_000L, 60_000L))
        val ordinary = IllegalStateException("ordinary-control")
        val cancel = CancellationException("cancel-control")
        check(retainFailure(ordinary, cancel) === cancel && cancel.suppressed.single() === ordinary)
        val secondOrdinary = IllegalArgumentException("ordinary-control")
        val fatal = LinkageError("fatal-control")
        check(retainFailure(secondOrdinary, fatal) === fatal && fatal.suppressed.single() === secondOrdinary)
        val laterOrdinary = IllegalStateException("later-control")
        check(retainFailure(fatal, laterOrdinary) === fatal && fatal.suppressed.last() === laterOrdinary)
        val laterCancel = CancellationException("later-cancel-control")
        check(retainFailure(fatal, laterCancel) === fatal && fatal.suppressed.last() === laterCancel)
        check(retainFailure(fatal, fatal) === fatal && fatal.suppressed.size == 3)
        val calls = CallMetrics()
        calls.start(1, 10)
        calls.header(200)
        calls.body(3, request = true)
        calls.body(5, request = false)
        calls.finish(1, 1_000_010, failure = false)
        val observed = calls.finishCycle()
        check(
            observed.getBoolean("collectionComplete") && observed.getLong("callObjectsTerminal") == 1L &&
                observed.getDouble("callObjectStartToTerminalSumMs") == 1.0,
        )
        calls.finish(1, 2_000_000, failure = false)
        check(!calls.finishCycle().getBoolean("collectionComplete"))
        val overflow = CallMetrics()
        for (id in 1L..65L) overflow.start(id, 1)
        for (id in 1L..64L) overflow.finish(id, 2, failure = false)
        check(!overflow.finishCycle().getBoolean("collectionComplete"))
        val native = NativeIntervals()
        check(native.snapshot().getBoolean("collectionComplete") && !native.snapshot().getBoolean("observed"))
        native.observe("ncnn.inpaint.call s=768", 1, 10)
        native.observe("ncnn.inpaint.exit rc=0", 1, 1_000_010)
        check(
            native.snapshot().getBoolean("collectionComplete") && native.snapshot().getLong("observedCalls") == 1L &&
                native.snapshot().getDouble("callToExitTraceSumMs") == 1.0,
        )
        native.observe("ncnn.inpaint.exit rc=0", 1, 2_000_000)
        check(!native.snapshot().getBoolean("collectionComplete"))
        NativeDiagnosticIdleGuard.requireIdle(context)
    }

    private suspend fun executeWithScope(
        context: Context,
        scope: OnlineReaderFlowScope,
        args: Arguments,
        sampler: PhysicalProcessMemorySampler,
        power: PowerManager,
        wake: PowerManager.WakeLock,
        identity: JSONObject,
        recorder: Recorder,
        report: JSONObject,
        transport: TransportMetrics,
    ) {
        val preparationStarted = SystemClock.elapsedRealtime()
        scope.prepare(onEngineCreated = transport::engineCreated)
        report.put("scopePreparationWallMs", SystemClock.elapsedRealtime() - preparationStarted)
        val profile = engineProfile(scope.preferences)
        val prefs = scope.preferences
        check(prefs.provider.get() == "custom" && prefs.apiBase.get() == args.base && prefs.model.get() == args.model) {
            "LIVE_ARGUMENTS_MUST_MATCH_SAVED_PROFILE"
        }
        check(prefs.activeApiKey().isBlank() && prefs.snapshot().activeApiKey().isBlank()) {
            "KEYLESS_SAVED_PROFILE_REQUIRED"
        }
        scope.set(prefs.translationMasterEnabled, true)
        scope.set(prefs.translationEnabled, false)
        scope.set(prefs.liveTranslate, false)
        scope.set(prefs.keepMaterials, true)
        scope.set(prefs.nightReadEnabled, false)
        scope.set(prefs.nightReadGenerate, false)
        requireProfile(scope, profile)
        requireStorageHeadroom(scope.root, report, "storageUsableBytesBeforeInput")
        val source = NativeHitomiReaderSource(
            checkNotNull(scope.sources.get(HitomiSource.ID) as? HitomiSource),
            scope.uuid,
            args.readerPath,
            args.page,
        )
        scope.registerSource(source)
        val inputStarted = SystemClock.elapsedRealtime()
        val input = downloadSelectedInput(source)
        report.put("inputDownloadWallMs", SystemClock.elapsedRealtime() - inputStarted)
        val format = source.naturalFormat
        requireImage(input, format)
        report.put(
            "input",
            JSONObject().put("kind", "oneActualHitomiPageRepeated")
                .put("selectedPageCount", 1).put("selectedPageNumber", args.page).put("encodedBytes", input.size)
                .put("encoding", format),
        )
            .put("uniqueEncodedInputs", 1).put("imageAcquiredOnceBeforeWorkload", true)
            .put("sourceBeforeWorkload", source.evidence())
        val warmStart = SystemClock.elapsedRealtime()
        scope.engine.onForeground()
        scope.engine.warmUp(prefs.inpaintMethod.get())
        check(field(scope.engine, "warmedUp") == true && field(scope.engine, "engine") is Pipeline) {
            "SUCCESSFUL_PRODUCTION_WARMUP_REQUIRED"
        }
        requireProfile(scope, profile)
        transport.requireInstalled()
        transport.calls.resetAfterWarmup()
        report.put("warmUpWallMs", SystemClock.elapsedRealtime() - warmStart)
            .put("warmupExcludedFromWorkloadWindow", true)
        recorder.checkpoint(report)
        runWorkload(
            context,
            scope,
            input,
            format,
            profile,
            args,
            sampler,
            power,
            wake,
            identity,
            recorder,
            report,
            transport.calls,
        )
        val sourceEvidence = source.evidence()
        report.put("sourceAfterWorkload", sourceEvidence)
        check(sourceEvidence.getInt("pageListCalls") == 1 && sourceEvidence.getInt("imageRequestCalls") == 1)
    }

    private suspend fun closeScope(scope: OnlineReaderFlowScope): JSONObject = scope.close()

    private suspend fun runWorkload(
        context: Context,
        scope: OnlineReaderFlowScope,
        input: ByteArray,
        format: String,
        profile: List<String>,
        args: Arguments,
        sampler: PhysicalProcessMemorySampler,
        power: PowerManager,
        wake: PowerManager.WakeLock,
        identity: JSONObject,
        recorder: Recorder,
        report: JSONObject,
        http: CallMetrics,
    ) {
        val pipeline = checkNotNull(field(scope.engine, "engine") as? Pipeline)
        val method = scope.preferences.inpaintMethod.get()
        val started = SystemClock.elapsedRealtime()
        val uptimeStart = SystemClock.uptimeMillis()
        report.put("workloadStartedElapsedRealtimeMs", started).put("workloadStartedUptimeMs", uptimeStart)
        recorder.checkpoint(report)
        recorder.status(report, "workload")
        var cycles = 0
        do {
            check(cycles < MAX_CYCLES) { "CYCLE_CAP_REACHED_BEFORE_DURATION" }
            check(SystemClock.elapsedRealtime() - started < WORKLOAD_CAP_MS) { "WORKLOAD_WALL_CAP_EXCEEDED" }
            check(wake.isHeld) { "PARTIAL_WAKE_LOCK_EXPIRED" }
            check(processIdentity().toString() == identity.toString()) { "PROCESS_IDENTITY_CHANGED" }
            requireProfile(scope, profile)
            check(field(scope.engine, "engine") === pipeline && field(scope.engine, "warmedUp") == true) {
                "SAME_WARM_PIPELINE_REQUIRED"
            }
            val usableBeforeCycle = requireStorageHeadroom(scope.root, report, "storageUsableBytesBeforeLastCycle")
            val cycleStart = SystemClock.elapsedRealtime()
            val evidence = withTimeout(minOf(480_000L, WORKLOAD_CAP_MS - (cycleStart - started))) {
                runCycle(context, scope, input, format, method)
            }
            requireProfile(scope, profile)
            check(field(scope.engine, "engine") === pipeline && field(scope.engine, "warmedUp") == true)
            withTimeout(10_000) { while (!http.idle()) delay(25) }
            val callMetrics = http.finishCycle()
            check(callMetrics.getBoolean("collectionComplete") && callMetrics.getLong("callObjectsStarted") > 0) {
                "HTTP_CALL_OBSERVATION_INCOMPLETE"
            }
            cycles++
            val uptime = SystemClock.uptimeMillis() - uptimeStart
            val elapsed = SystemClock.elapsedRealtime() - started
            val row = JSONObject().put("cycle", cycles).put("cycleWallMs", SystemClock.elapsedRealtime() - cycleStart)
                .put("workloadElapsedMs", elapsed).put("workloadUptimeMs", uptime)
                .put("deepSleepGapMs", (elapsed - uptime).coerceAtLeast(0L))
                .put("usableStorageBytesBeforeCycle", usableBeforeCycle)
                .put("overlap", evidence).put("llmCallObjects", callMetrics)
                .put("memory", sampler.sample()).put("power", powerState(power, wake))
            requireBasicMemory(row.getJSONObject("memory"))
            recorder.append(row)
            report.put("cyclesCompleted", cycles).put("pagesCompleted", cycles * 5)
                .put("workloadElapsedMs", elapsed).put("workloadUptimeMs", uptime)
                .put("deepSleepGapMs", (elapsed - uptime).coerceAtLeast(0L))
                .put("sameWarmPipelineAllCycles", true).put("savedProfileAllCycles", true)
                .put("lastCycleOverlap", evidence).put("lastCycleLlmCallObjects", callMetrics)
            recorder.checkpoint(report)
            recorder.status(report, "cycle")
            // Uptime excludes deep sleep; wall time alone must not satisfy the active workload window.
        } while (SystemClock.uptimeMillis() - uptimeStart < args.minimumMs || cycles < 2)
        val finalUptime = SystemClock.uptimeMillis() - uptimeStart
        val finalElapsed = SystemClock.elapsedRealtime() - started
        report.put("workloadElapsedMs", finalElapsed).put("workloadUptimeMs", finalUptime)
            .put("deepSleepGapMs", (finalElapsed - finalUptime).coerceAtLeast(0L))
            .put("durationPassed", durationSatisfied(cycles, finalElapsed, finalUptime, args.minimumMs))
        check(finalElapsed <= WORKLOAD_CAP_MS) { "WORKLOAD_WALL_CAP_EXCEEDED" }
    }

    // Independently quantized millisecond clocks can differ by one tick.
    private fun durationSatisfied(cycles: Int, elapsedMs: Long, uptimeMs: Long, minimumMs: Long): Boolean =
        cycles >= 2 && elapsedMs in minimumMs..WORKLOAD_CAP_MS &&
            uptimeMs >= minimumMs && uptimeMs <= elapsedMs + CLOCK_DELTA_QUANTIZATION_TOLERANCE_MS

    private fun requireStorageHeadroom(directory: File, report: JSONObject, metric: String): Long {
        val usable = directory.usableSpace
        report.put(metric, usable).put(
            "minimumUsableStorageBytesAtAdmission",
            minOf(usable, report.optLong("minimumUsableStorageBytesAtAdmission", Long.MAX_VALUE)),
        )
        check(usable >= MIN_FREE_STORAGE_BYTES) { "INSUFFICIENT_PRIVATE_STORAGE_HEADROOM" }
        return usable
    }

    private suspend fun runCycle(
        context: Context,
        scope: OnlineReaderFlowScope,
        input: ByteArray,
        format: String,
        method: String,
    ): JSONObject = coroutineScope {
        val runId = UUID.randomUUID().toString()
        val readerDirectory = File(scope.root, "soak-reader-$runId")
        check(!readerDirectory.exists() && readerDirectory.mkdir())
        Os.chmod(readerDirectory.path, 0x1c0)
        requireOwned(readerDirectory, scope.root, directory = true)
        val page = File(readerDirectory, "00001.$format")
        check(page.createNewFile())
        Os.chmod(page.path, 0x180)
        FileOutputStream(page).use {
            it.write(input)
            it.fd.sync()
        }
        requireOwned(page, readerDirectory, directory = false)
        val chapter = checkNotNull(UniFile.fromFile(readerDirectory))
        val translator = PageTranslator(context)
        var harness: AotReaderOverlapHarness? = null
        var reader: kotlinx.coroutines.Deferred<PageTranslator.SinglePageOutcome>? = null
        val processing = AtomicBoolean(false)
        var evidence: JSONObject? = null
        var failure: Throwable? = null
        val native = NativeIntervals()
        var harnessSink: ((String) -> Unit)? = null
        var ownSink: ((String) -> Unit)? = null
        try {
            val overlap = AotReaderOverlapHarness(context, scope.root, scope.engine, runId, input, format, method)
            harness = overlap
            val previous = checkNotNull(EngineTrace.sink)
            harnessSink = previous
            val observer: (String) -> Unit = { message ->
                previous(message)
                native.observe(message, Thread.currentThread().id, SystemClock.elapsedRealtimeNanos())
            }
            ownSink = observer
            EngineTrace.sink = observer
            overlap.startChapter()
            withTimeout(60_000) {
                while (!overlap.readyBeforeHostInput()) delay(5)
            }
            overlap.armReaderAttempt { processing.get() }
            val readerJob = async(Dispatchers.Default) {
                processing.set(true)
                try {
                    translator.translateSinglePageDetailed(chapter, page.name, method)
                } finally {
                    processing.set(false)
                }
            }
            reader = readerJob
            while (!readerJob.isCompleted) {
                overlap.sample()
                delay(5)
            }
            val result = readerJob.await()
            check(
                result.result == PageTranslator.SinglePageResult.TRANSLATED && result.displayChanged &&
                    result.failureCode == null,
            ) { "PUBLIC_READER_PAGE_TRANSLATION_REQUIRED" }
            requireReaderStorage(translator, chapter, page, input)
            overlap.finish()
        } catch (error: Throwable) {
            failure = error
        } finally {
            withContext(NonCancellable) {
                try {
                    reader?.cancelAndJoin()
                    harness?.let {
                        (field(it, "chapterOwner") as Job).cancelAndJoin()
                        if (ownSink != null) {
                            check(EngineTrace.sink === ownSink) { "NATIVE_OBSERVER_OWNERSHIP_CHANGED" }
                            EngineTrace.sink = harnessSink
                        }
                        it.close()
                        val intervals = native.snapshot()
                        check(intervals.getBoolean("collectionComplete")) { "NATIVE_INTERVAL_COLLECTION_INCOMPLETE" }
                        evidence = trimmedOverlap(it.evidence()).put("nativeCallToExitTraceIntervals", intervals)
                    }
                    removeOwnedTree(readerDirectory, scope.root)
                } catch (error: Throwable) {
                    failure = retainFailure(failure, error)
                }
            }
        }
        failure?.let { throw it }
        check(checkNotNull(evidence).getBoolean("passed")) { "CYCLE_OVERLAP_AND_CLEANUP_REQUIRED" }
        check(!readerDirectory.exists())
        checkNotNull(evidence)
    }

    private suspend fun requireReaderStorage(
        translator: PageTranslator,
        chapter: UniFile,
        page: File,
        input: ByteArray,
    ) {
        check(translator.isPageTranslated(chapter, page.name))
        val backup = checkNotNull(translator.originalForPreview(chapter, page.name))
        check(backup.openInputStream().use { readBounded(it, MAX_IMAGE_BYTES) }.contentEquals(input)) {
            "READER_ORIGINAL_BACKUP_CHANGED"
        }
        val rendered = page.inputStream().use { readBounded(it, MAX_RENDERED_BYTES) }
        check(!rendered.contentEquals(input))
        val before = checkNotNull(BitmapFactory.decodeByteArray(input, 0, input.size))
        try {
            val after = checkNotNull(BitmapFactory.decodeByteArray(rendered, 0, rendered.size))
            try {
                check(before.width == after.width && before.height == after.height && !before.sameAs(after)) {
                    "DECODED_READER_PIXELS_MUST_DIFFER"
                }
            } finally {
                after.recycle()
            }
        } finally {
            before.recycle()
        }
        val materialsFile = File(page.parentFile, ".yakuyomi/" + page.nameWithoutExtension + ".json")
        val materials = Json { ignoreUnknownKeys = true }.decodeFromString<PageMaterials>(
            materialsFile.inputStream().use { readBounded(it, 4 * 1024 * 1024) }.toString(Charsets.UTF_8),
        )
        val regions = materials.regions.filterNot { it.preserveOriginal }
        check(
            regions.isNotEmpty() && regions.all { it.source.isNotBlank() && it.target.isNotBlank() } &&
                regions.any {
                    Regex("[ぁ-ゖァ-ヺ一-龯]").containsMatchIn(it.source) &&
                        Regex("[가-힣]").containsMatchIn(it.target)
                },
        ) { "ACTUAL_OCR_AND_KOREAN_MATERIALS_REQUIRED" }
    }

    private fun trimmedOverlap(value: JSONObject): JSONObject = JSONObject().also { result ->
        for (key in listOf(
            "passed", "processingPassed", "productionPipelineDepth", "pageCount",
            "pipelineDepthBeforeHostInput", "chapterOnlyServiceMaximum",
            "processingReaderAndUnfinishedChapterAtPipelineDepthPlusOne", "serviceInFlightMaximum",
            "aotWrapperMaximum", "actualNativeForwardMaximum", "successfulAotByRole", "enterByRole", "callByRole",
            "invalidTrace", "chapterJobsJoined", "chapterOriginalsCompletionAndOutputsRemoved", "traceRestored",
            "nativeAotObserved", "nativeAotCoverage", "exactNativeCallsPerPageRequired",
        )) {
            result.put(key, value.get(key))
        }
    }

    private suspend fun downloadSelectedInput(
        source: NativeHitomiReaderSource,
    ): ByteArray = withContext(Dispatchers.IO) {
        val selected = source.getPageList(SChapter.create().apply { url = "/chapter" }).single()
        selected.imageUrl = source.getImageUrl(selected)
        source.getImage(selected).use { response ->
            check(response.isSuccessful) { "REAL_IMAGE_DOWNLOAD_FAILED" }
            response.body.byteStream().use { readBounded(it, MAX_IMAGE_BYTES) }
        }
    }

    private fun requireImage(input: ByteArray, format: String) {
        check(format in setOf("avif", "webp") && input.size in 1..MAX_IMAGE_BYTES)
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(input, 0, input.size, bounds)
        check(
            bounds.outMimeType == "image/$format" && bounds.outWidth in 1..8192 && bounds.outHeight in 1..8192 &&
                bounds.outWidth.toLong() * bounds.outHeight <= 16_000_000L,
        ) { "BOUNDED_NATURAL_HITOMI_IMAGE_REQUIRED" }
    }

    private fun modelBasenames(context: Context): Set<String> {
        val directory = TranslationEngineConfig.downloadedDir(context).canonicalFile
        check(directory.parentFile == context.filesDir.canonicalFile && directory.name == "models")
        val files = checkNotNull(directory.listFiles()).toList()
        check(files.size <= 128)
        files.forEach { requireOwned(it, directory, directory = false, privateMode = false) }
        val models = checkNotNull(ModelSet.resolve(files.map { it.name to it.path }))
        val parameters = listOf(models.ocr, checkNotNull(models.detectorNcnn), checkNotNull(models.aotInpainterNcnn))
        val names = parameters.flatMap {
            listOf(File(it).name, File(it).name.removeSuffix(".param") + ".bin")
        }.toMutableSet()
        files.filter {
            it.name.startsWith(File(models.ocr).name.removeSuffix(".ncnn.param")) &&
                it.name.endsWith(".param")
        }.forEach { names += it.name }
        return names.toSet()
    }

    // Equality stays in RAM because profile fields include endpoint/model values.
    private fun engineProfile(preferences: TranslationPreferences): List<String> = preferences.snapshot().let {
        EngineConfigMapping.signatureFields(it) + listOf(it.inpaintMethod.get(), it.liveInpaintMethod.get())
    }

    private fun requireProfile(scope: OnlineReaderFlowScope, expected: List<String>) {
        check(engineProfile(scope.preferences) == expected) { "SAVED_ENGINE_PROFILE_CHANGED" }
    }

    private fun field(owner: Any, name: String): Any? = owner.javaClass.getDeclaredField(name)
        .apply { isAccessible = true }.get(owner)

    private fun auditContext(requireArm64: Boolean = true): Context =
        InstrumentationRegistry.getInstrumentation().targetContext.also {
            check(it.packageName == "app.yomitori.yakuyomi.audit") { "ISOLATED_AUDIT_REQUIRED" }
            if (requireArm64) check(Process.is64Bit() && "arm64-v8a" in Build.SUPPORTED_ABIS)
        }

    private fun processIdentity(): JSONObject {
        val raw = File("/proc/self/stat").readText()
        check(raw.substringBefore(" (").toInt() == Process.myPid())
        val fields = raw.substring(raw.lastIndexOf(')') + 2).trim().split(Regex("\\s+"))
        return JSONObject().put("uid", Process.myUid()).put("pid", Process.myPid()).put("startTicks", fields[19])
    }

    private fun powerState(power: PowerManager, wake: PowerManager.WakeLock): JSONObject {
        val result = JSONObject().put("partialWakeLockHeld", wake.isHeld).put("interactive", power.isInteractive)
            .put("deviceIdleMode", power.isDeviceIdleMode).put("wakeLockDoesNotProveDozeOrNetworkExemption", true)
            .put("thermalStatus", JSONObject.NULL).put("thermalStatusAvailable", false)
            .put("powerSaveMode", JSONObject.NULL).put("powerSaveModeAvailable", false)
        if (Build.VERSION.SDK_INT >= 29) {
            try {
                val thermal = power.currentThermalStatus
                if (thermal in 0..6) result.put("thermalStatus", thermal).put("thermalStatusAvailable", true)
            } catch (error: Exception) {
                if (error is CancellationException) throw error
            }
        }
        try {
            result.put("powerSaveMode", power.isPowerSaveMode).put("powerSaveModeAvailable", true)
        } catch (error: Exception) {
            if (error is CancellationException) throw error
        }
        return result
    }

    private fun requireBasicMemory(value: JSONObject) {
        for (key in listOf(
            "elapsedRealtimeMs", "pssKiB", "javaPssKiB", "nativePssKiB", "privateDirtyKiB",
            "javaHeapUsedBytes", "javaHeapCommittedBytes", "javaHeapMaxBytes", "nativeHeapAllocatedBytes",
            "nativeHeapSizeBytes", "nativeHeapFreeBytes", "observationStartElapsedRealtimeNanos",
            "observationEndElapsedRealtimeNanos", "observationMs",
        )) {
            check(value.getDouble(key) >= 0)
        }
        check(value.getInt("fdCount") >= -1 && value.getInt("threadCount") >= -1)
        val start = value.getLong("observationStartElapsedRealtimeNanos")
        val end = value.getLong("observationEndElapsedRealtimeNanos")
        check(end >= start)
    }

    private fun detailedComplete(value: JSONObject): Boolean {
        requireBasicMemory(value)
        val smaps = value.getJSONObject("selfSmaps")
        val complete = smaps.getBoolean("complete")
        check(
            if (complete) {
                !smaps.isNull("buckets") && !smaps.isNull("totalsKiB")
            } else {
                smaps.isNull("buckets") && smaps.isNull("totalsKiB")
            },
        )
        return complete
    }

    private fun readBounded(input: InputStream, maximum: Int): ByteArray {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            check(output.size().toLong() + count <= maximum) { "BOUNDED_OWNED_READ_REQUIRED" }
            output.write(buffer, 0, count)
        }
        check(output.size() > 0)
        return output.toByteArray()
    }

    private fun requireOwned(file: File, parent: File, directory: Boolean, privateMode: Boolean = true) {
        check(parent.canonicalFile == parent.absoluteFile && file.parentFile == parent)
        check(file.canonicalFile == file.absoluteFile)
        val stat = Os.lstat(file.path)
        check(stat.st_uid == Process.myUid())
        check(if (directory) OsConstants.S_ISDIR(stat.st_mode) else OsConstants.S_ISREG(stat.st_mode))
        if (!directory) check(stat.st_nlink == 1L)
        if (privateMode) check((stat.st_mode and 0x1ff) == if (directory) 0x1c0 else 0x180)
    }

    private fun removeOwnedTree(root: File, parent: File) {
        requireOwned(root, parent, directory = true)
        val entries = root.walkTopDown().take(101).toList()
        check(entries.size <= 100)
        for (entry in entries) {
            check(entry == root || entry.toPath().startsWith(root.toPath()))
            requireOwned(entry, checkNotNull(entry.parentFile), directory = entry.isDirectory, privateMode = false)
        }
        entries.asReversed().forEach { check(it.delete()) }
        check(!root.exists())
    }

    private fun retainFailure(previous: Throwable?, next: Throwable): Throwable {
        if (previous == null || previous === next) return next
        val previousCritical = previous is CancellationException || previous is Error
        val nextCritical = next is CancellationException || next is Error
        if (nextCritical && !previousCritical) {
            next.addSuppressed(previous)
            return next
        }
        previous.addSuppressed(next)
        return previous
    }

    /** Only the existing binding retains transport ownership, and it is dropped before post-close samples. */
    private inner class TransportMetrics {
        val calls = CallMetrics()
        private var binding: ObservedOwnedLlmClient? = null
        private var creations = 0
        private var hookFailed = false

        fun engineCreated(engine: TranslationEngine) {
            try {
                check(++creations == 1)
                val pipeline = checkNotNull(engine as? Pipeline)
                val llm = checkNotNull(field(pipeline, "translator") as? LlmTranslator)
                check(field(pipeline, "ownedLlmTranslator") === llm)
                binding = ObservedOwnedLlmClient.attach(llm, calls)
            } catch (error: Exception) {
                hookFailed = true
                throw error
            }
        }

        fun requireInstalled() {
            check(creations == 1 && !hookFailed && binding != null) { "OWNED_LLM_OBSERVER_NOT_INSTALLED" }
        }

        fun finishAfterScopeClose(scopeClosed: Boolean): JSONObject {
            val client = binding
            try {
                val closed = client?.closedState() ?: JSONObject().put("observed", false)
                val complete = scopeClosed && creations == 1 && !hookFailed && client != null && calls.idle() &&
                    listOf("sameOwnedTransport", "quiescent", "poolEmpty", "executorShutdown", "idleCallbackReleased")
                        .all { closed.optBoolean(it) }
                check(complete) { "OWNED_LLM_TRANSPORT_CLOSE_UNPROVEN" }
                return JSONObject().put("collectionComplete", true).put("engineCreationsObserved", creations)
                    .put("transportSettingsPreserved", true).put("ownedClientAfterScopeClose", closed)
                    .put("callObjects", calls.totals()).put("requestBodiesOrTextRecorded", false)
                    .put("addressesHeadersCredentialsRecorded", false).put("logicalPageRequestsMeasured", false)
            } finally {
                binding = null
            }
        }
    }

    /** EventListener events count Call objects, not logical page requests or physical wire attempts. */
    private class CallMetrics : EventListener.Factory {
        private val active = mutableMapOf<Long, Long>()
        private val codes = IntArray(500)
        private var ordinal = 0L
        private var invalid = false
        private var started = 0L
        private var ended = 0L
        private var failed = 0L
        private var headers = 0L
        private var requestBytes = 0L
        private var responseBytes = 0L
        private var nanos = 0L
        private var maxNanos = 0L
        private var totalCalls = 0L
        private var totalFailed = 0L
        private var totalNanos = 0L
        private var totalRequestBytes = 0L
        private var totalResponseBytes = 0L

        override fun create(call: Call): EventListener {
            val id = synchronized(this) { ++ordinal }
            return object : EventListener() {
                override fun callStart(call: Call) = start(id, SystemClock.elapsedRealtimeNanos())
                override fun responseHeadersEnd(call: Call, response: Response) = header(response.code)
                override fun requestBodyEnd(call: Call, byteCount: Long) = body(byteCount, request = true)
                override fun responseBodyEnd(call: Call, byteCount: Long) = body(byteCount, request = false)
                override fun callEnd(call: Call) = finish(id, SystemClock.elapsedRealtimeNanos(), failure = false)
                override fun callFailed(call: Call, ioe: IOException) =
                    finish(id, SystemClock.elapsedRealtimeNanos(), failure = true)
            }
        }

        @Synchronized
        fun start(id: Long, time: Long) {
            if (id in active || active.size >= 64 || time < 0) {
                invalid = true
                return
            }
            active[id] = time
            started++
        }

        @Synchronized
        fun header(code: Int) {
            if (code !in 100..599) {
                invalid = true
                return
            }
            codes[code - 100]++
            headers++
        }

        @Synchronized
        fun body(bytes: Long, request: Boolean) {
            if (bytes < 0) {
                invalid = true
                return
            }
            if (request) requestBytes += bytes else responseBytes += bytes
        }

        @Synchronized
        fun finish(id: Long, time: Long, failure: Boolean) {
            val start = active.remove(id)
            if (start == null || time < start) {
                invalid = true
                return
            }
            val duration = time - start
            ended++
            if (failure) failed++
            nanos += duration
            maxNanos = maxOf(maxNanos, duration)
        }

        @Synchronized
        fun idle(): Boolean = active.isEmpty()

        @Synchronized
        fun resetAfterWarmup() {
            check(!invalid && active.isEmpty() && started == ended) { "HTTP_WARMUP_OBSERVER_NOT_QUIESCENT" }
            resetEpoch()
        }

        @Synchronized
        fun finishCycle(): JSONObject {
            val responseCodes = JSONObject()
            codes.forEachIndexed { index, count -> if (count > 0) responseCodes.put((index + 100).toString(), count) }
            val value = JSONObject().put("collectionComplete", !invalid && active.isEmpty() && started == ended)
                .put("callObjectsStarted", started).put("callObjectsTerminal", ended).put("callObjectsFailed", failed)
                .put("responseHeadersEvents", headers).put("responseCodes", responseCodes)
                .put("requestBodyBytesEventsSum", requestBytes).put("responseBodyBytesEventsSum", responseBytes)
                .put("callObjectStartToTerminalSumMs", nanos / 1_000_000.0)
                .put("callObjectStartToTerminalMaxMs", maxNanos / 1_000_000.0)
                .put("parallelIntervalsAreNotAdditiveWallTime", true).put("logicalRequestsMeasured", false)
                .put("wireAttemptsMeasured", false)
            totalCalls += ended
            totalFailed += failed
            totalNanos += nanos
            totalRequestBytes += requestBytes
            totalResponseBytes += responseBytes
            resetEpoch()
            return value
        }

        @Synchronized
        fun totals(): JSONObject = JSONObject()
            .put("callObjectsTerminal", totalCalls).put("callObjectsFailed", totalFailed)
            .put("callObjectStartToTerminalSumMs", totalNanos / 1_000_000.0)
            .put("requestBodyBytesEventsSum", totalRequestBytes).put("responseBodyBytesEventsSum", totalResponseBytes)
            .put("collectionComplete", !invalid && active.isEmpty())

        private fun resetEpoch() {
            started = 0
            ended = 0
            failed = 0
            headers = 0
            requestBytes = 0
            responseBytes = 0
            nanos = 0
            maxNanos = 0
            codes.fill(0)
        }
    }

    /** CALL→EXIT is inside the global native lock; trace/JNI overhead means this is not pure inference. */
    private class NativeIntervals {
        private var activeThread = 0L
        private var started = 0L
        private var invalid = false
        private var completed = 0L
        private var failed = 0L
        private var nanos = 0L
        private var maxNanos = 0L

        @Synchronized
        fun observe(message: String, thread: Long, time: Long) {
            if (message.startsWith("ncnn.inpaint.call ")) {
                val size = message.removePrefix("ncnn.inpaint.call s=").toIntOrNull()
                if (activeThread != 0L || thread <= 0 || time < 0 || size == null || size !in 512..1024 ||
                    message != "ncnn.inpaint.call s=$size"
                ) {
                    invalid = true
                    return
                }
                activeThread = thread
                started = time
            } else if (message.startsWith("ncnn.inpaint.exit ")) {
                val code = message.removePrefix("ncnn.inpaint.exit rc=").toIntOrNull()
                if (activeThread != thread || activeThread == 0L || time < started || code == null ||
                    message != "ncnn.inpaint.exit rc=$code"
                ) {
                    invalid = true
                    return
                }
                val duration = time - started
                completed++
                if (code != 0) failed++
                nanos += duration
                maxNanos = maxOf(maxNanos, duration)
                activeThread = 0
                started = 0
            }
        }

        @Synchronized
        fun snapshot(): JSONObject = JSONObject().put("collectionComplete", !invalid && activeThread == 0L)
            .put("observedCalls", completed).put("failedReturns", failed).put("observed", completed > 0)
            .put("callToExitTraceSumMs", nanos / 1_000_000.0).put("callToExitTraceMaxMs", maxNanos / 1_000_000.0)
            .put("globalLockWaitIncluded", false).put("pureInferenceTimeMeasured", false)
            .put("traceAndJniOverheadIncluded", true).put("noCallMeansModelUnusedNotZeroCost", true)
    }

    private inner class Recorder(context: Context, private val id: String) : AutoCloseable {
        private val parent = context.filesDir.canonicalFile.also {
            check(it.name == "files" && it.parentFile == File(context.applicationInfo.dataDir).canonicalFile)
        }
        private val root = File(parent, "sustained-physical-$id").also {
            check(!it.exists() && it.mkdir()) { "FRESH_REPORT_UUID_REQUIRED" }
            Os.chmod(it.path, 0x1c0)
            requireOwned(it, parent, directory = true)
        }
        private val rootStat = Os.lstat(root.path)
        private val rows = File(root, "cycles.jsonl").also {
            check(it.createNewFile())
            Os.chmod(it.path, 0x180)
            requireOwned(it, root, directory = false)
        }
        private val rowsStat = Os.lstat(rows.path)
        private val stream = FileOutputStream(rows, true)
        private val checkpoint = File(root, "result.json")
        private var rowCount = 0
        private var writerClosed = false
        private var sealed = false
        private var closed = false

        fun rootFacts(): JSONObject = JSONObject().put("relativeDirectory", root.name).put("uid", rootStat.st_uid)
            .put("gid", rootStat.st_gid).put("device", rootStat.st_dev).put("inode", rootStat.st_ino)
            .put("mode", rootStat.st_mode and 0x1ff).put("canonicalBoundaryVerified", true)
            .put("symbolicLinksAllowed", false).put("regularFileSingleLinkRequired", true)

        private fun requireRoot() {
            requireOwned(root, parent, directory = true)
            val stat = Os.lstat(root.path)
            check(stat.st_ino == rootStat.st_ino && stat.st_dev == rootStat.st_dev && stat.st_gid == rootStat.st_gid)
            requireOwned(rows, root, directory = false)
            val rowStat = Os.lstat(rows.path)
            check(
                rowStat.st_ino == rowsStat.st_ino && rowStat.st_dev == rowsStat.st_dev &&
                    rowStat.st_gid == rowsStat.st_gid,
            )
            if (!writerClosed) {
                val descriptor = Os.fstat(stream.fd)
                check(
                    descriptor.st_ino == rowStat.st_ino && descriptor.st_dev == rowStat.st_dev &&
                        descriptor.st_nlink == 1L && descriptor.st_gid == rowStat.st_gid,
                )
            }
        }

        private fun requireExactFiles(): List<File> {
            requireRoot()
            val files = checkNotNull(root.listFiles()).toList()
            check(files.size == 2 && files.toSet() == setOf(rows, checkpoint))
            files.forEach { requireOwned(it, root, directory = false) }
            check(files.sumOf { it.length() } < 16L * 1024 * 1024)
            return files.sortedBy { it.name }
        }

        fun append(value: JSONObject) {
            check(!closed && !sealed && !writerClosed)
            requireRoot()
            val bytes = (value.toString() + "\n").toByteArray(Charsets.UTF_8)
            check(bytes.size <= 65_536 && rows.length() + bytes.size <= 64L * 1024 * 1024)
            check(++rowCount <= MAX_CYCLES)
            stream.write(bytes)
            stream.flush()
            stream.fd.sync()
            requireRoot()
        }

        fun checkpoint(value: JSONObject) {
            check(!closed && !sealed)
            requireRoot()
            if (checkpoint.exists()) requireOwned(checkpoint, root, directory = false)
            val bytes = value.toString().toByteArray(Charsets.UTF_8)
            check(bytes.size <= 131_072)
            val atomic = AtomicFile(checkpoint)
            val output = atomic.startWrite()
            try {
                Os.fchmod(output.fd, 0x180)
                val stat = Os.fstat(output.fd)
                check(OsConstants.S_ISREG(stat.st_mode) && stat.st_uid == Process.myUid() && stat.st_nlink == 1L)
                output.write(bytes)
                output.fd.sync()
                atomic.finishWrite(output)
            } catch (error: Throwable) {
                try {
                    atomic.failWrite(output)
                } catch (rollback: Throwable) {
                    throw retainFailure(error, rollback)
                }
                throw error
            }
            requireOwned(checkpoint, root, directory = false)
            requireRoot()
        }

        fun seal(value: JSONObject): JSONArray {
            check(!closed && !sealed && !writerClosed)
            try {
                requireExactFiles()
                check(rowCount == value.getInt("cyclesCompleted"))
                stream.flush()
                stream.fd.sync()
                stream.close()
                writerClosed = true
                val rowsManifest = fileManifest(rows)
                value.put("cycleRows", rowCount).put("cycleJsonlBytes", rowsManifest.getLong("bytes"))
                    .put("cycleJsonlSha256", rowsManifest.getString("sha256")).put("reportFilesSealed", true)
                val finalBytes = value.toString().toByteArray(Charsets.UTF_8).size
                check(finalBytes <= 131_072 && rows.length() + finalBytes < 16L * 1024 * 1024)
                requireExactFiles()
                checkpoint(value)
                val files = requireExactFiles()
                // The result hash leaves only through terminal status; no self-referential JSON hash is written.
                val manifest = JSONArray()
                files.forEach { manifest.put(fileManifest(it)) }
                requireExactFiles()
                sealed = true
                return manifest
            } catch (error: Throwable) {
                var retained = error
                value.put("passed", false).put("reportFilesSealed", false)
                try {
                    checkpoint(value)
                } catch (writeFailure: Throwable) {
                    retained = retainFailure(retained, writeFailure)
                }
                throw retained
            }
        }

        private fun fileManifest(file: File): JSONObject {
            requireOwned(file, root, directory = false)
            val before = Os.lstat(file.path)
            val digest = MessageDigest.getInstance("SHA-256")
            var bytes = 0L
            file.inputStream().use { input ->
                val descriptor = Os.fstat(input.fd)
                check(
                    descriptor.st_ino == before.st_ino && descriptor.st_dev == before.st_dev &&
                        descriptor.st_uid == before.st_uid && descriptor.st_gid == before.st_gid &&
                        descriptor.st_nlink == 1L,
                )
                val buffer = ByteArray(8192)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    bytes += count
                    check(bytes < 16L * 1024 * 1024)
                    digest.update(buffer, 0, count)
                }
            }
            requireOwned(file, root, directory = false)
            val after = Os.lstat(file.path)
            check(
                bytes == before.st_size && after.st_size == before.st_size && after.st_ino == before.st_ino &&
                    after.st_dev == before.st_dev && after.st_uid == before.st_uid && after.st_gid == before.st_gid &&
                    after.st_mode == before.st_mode && after.st_nlink == before.st_nlink,
            )
            return JSONObject().put("name", file.name).put("bytes", bytes)
                .put("sha256", digest.digest().joinToString("") { "%02x".format(it) })
                .put("uid", after.st_uid).put("gid", after.st_gid).put("device", after.st_dev)
                .put("inode", after.st_ino).put("mode", after.st_mode and 0x1ff).put("nlink", after.st_nlink)
        }

        fun status(value: JSONObject, phase: String, sealedFiles: JSONArray? = null) {
            check((phase == "sealed") == (sealedFiles != null))
            if (sealedFiles != null) check(sealed && writerClosed && sealedFiles.length() == 2)
            val status = JSONObject().put("runId", id).put("phase", phase)
                .put("relativeReport", root.name + "/result.json")
                .put("cyclesCompleted", value.getInt("cyclesCompleted"))
                .put("pagesCompleted", value.getInt("pagesCompleted"))
                .put("workloadElapsedMs", value.optLong("workloadElapsedMs", 0))
            if (sealedFiles != null) status.put("sealedFiles", sealedFiles).put("passed", value.getBoolean("passed"))
            InstrumentationRegistry.getInstrumentation().sendStatus(
                2,
                Bundle().apply {
                    putString("stream", "SAVED_PROFILE_SOAK_STATUS=$status")
                },
            )
        }

        override fun close() {
            if (!closed) {
                closed = true
                if (!writerClosed) {
                    stream.close()
                    writerClosed = true
                }
            }
        }
    }

    private data class Arguments(
        val runId: String,
        val mode: String,
        val minimumMs: Long,
        val base: String,
        val model: String,
        val readerPath: String,
        val page: Int,
    ) {
        companion object {
            fun read(): Arguments {
                val args = InstrumentationRegistry.getArguments()
                check(args.getString("savedProfileSoak") == "true") { "EXPLICIT_SAVED_PROFILE_SOAK_OPT_IN_REQUIRED" }
                check(args.getString("configureTranslation") != "true") { "PERSISTENT_CONFIGURATION_NOT_ALLOWED" }
                val id = args.getString("savedProfileSoakRunId").orEmpty()
                check(
                    id.matches(Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")) &&
                        UUID.fromString(id).toString() == id,
                ) { "CANONICAL_RUN_UUID_REQUIRED" }
                val mode = args.getString("savedProfileSoakMode").orEmpty()
                check(mode in setOf("SMOKE", "LONG")) { "EXPLICIT_FIXED_MODE_REQUIRED" }
                val base = args.getString("liveTranslationBase").orEmpty()
                val uri = runCatching { URI(base) }.getOrNull()
                check(
                    base.isNotBlank() && base.length <= 2048 && base.none(Char::isISOControl) && uri != null &&
                        uri.scheme in setOf("https", "http") && !uri.host.isNullOrBlank() && uri.rawUserInfo == null &&
                        uri.rawQuery == null && uri.rawFragment == null && (uri.port == -1 || uri.port in 1..65535),
                ) {
                    "EXPLICIT_CREDENTIAL_FREE_LIVE_BASE_REQUIRED"
                }
                val model = args.getString("liveTranslationModel").orEmpty()
                check(model.isNotBlank() && model.length <= 256 && model.none(Char::isISOControl)) {
                    "EXPLICIT_LIVE_MODEL_REQUIRED"
                }
                val reader = args.getString("hitomiReader").orEmpty()
                check(reader.matches(Regex("/reader/[1-9][0-9]{0,17}\\.html"))) { "EXPLICIT_RELATIVE_READER_REQUIRED" }
                val page = args.getString("hitomiPage").orEmpty()
                check(page.matches(Regex("[1-3]"))) { "EXPLICIT_SINGLE_FRONT_PAGE_REQUIRED" }
                return Arguments(
                    id,
                    mode,
                    if (mode == "SMOKE") 60_000L else 2_700_000L,
                    base,
                    model,
                    reader,
                    page.toInt(),
                )
            }
        }
    }

    private companion object {
        const val MAX_CYCLES = 1024
        const val WORKLOAD_CAP_MS = 3_600_000L
        const val CLOCK_DELTA_QUANTIZATION_TOLERANCE_MS = 1L

        // Five fresh outputs, original backups, journals and masks coexist within one cycle.
        const val MIN_FREE_STORAGE_BYTES = 1024L * 1024 * 1024
        const val MAX_IMAGE_BYTES = 16 * 1024 * 1024
        const val MAX_RENDERED_BYTES = 64 * 1024 * 1024
    }
}
