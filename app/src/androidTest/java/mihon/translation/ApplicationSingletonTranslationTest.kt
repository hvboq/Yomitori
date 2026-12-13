package mihon.translation

import android.app.Activity
import android.app.ActivityManager
import android.app.Application
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import android.util.Xml
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.preference.PreferenceManager
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import com.hippo.unifile.UniFile
import eu.kanade.domain.base.BasePreferences
import eu.kanade.tachiyomi.App
import eu.kanade.tachiyomi.BuildConfig
import eu.kanade.tachiyomi.core.security.SecurityPreferences
import eu.kanade.tachiyomi.crash.NativeCrashReporter
import eu.kanade.tachiyomi.crash.TraceLog
import eu.kanade.tachiyomi.data.download.DownloadManager
import eu.kanade.tachiyomi.data.translation.PageTranslator
import eu.kanade.tachiyomi.data.translation.StartupEnginePrewarm
import eu.kanade.tachiyomi.data.translation.TranslationBusy
import eu.kanade.tachiyomi.data.translation.TranslationEngineConfig
import eu.kanade.tachiyomi.data.translation.TranslationEngineService
import eu.kanade.tachiyomi.data.translation.TranslationManager
import eu.kanade.tachiyomi.data.translation.TranslationStatsStore
import eu.kanade.tachiyomi.ui.main.MainActivity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import li.joye.yakuyomi.engine.Detector
import li.joye.yakuyomi.engine.EngineTrace
import li.joye.yakuyomi.engine.Inpainter
import li.joye.yakuyomi.engine.LlmProviders
import li.joye.yakuyomi.engine.LlmTranslator
import li.joye.yakuyomi.engine.Ocr
import li.joye.yakuyomi.engine.Pipeline
import mihon.core.migration.Migrator
import mihon.domain.extension.repository.ExtensionStoreRepository
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith
import org.xmlpull.v1.XmlPullParser
import tachiyomi.core.common.Constants
import tachiyomi.core.common.preference.AndroidPreferenceStore
import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.preference.PreferenceStore
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.storage.service.StoragePreferences
import tachiyomi.domain.translation.service.TranslationPreferences
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.fullType
import uy.kohesive.injekt.api.get
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.StringReader
import java.lang.reflect.Type
import java.net.URI
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Exercises the registered audit Application service without DI replacement.
 * The opt-in lifecycle mode uses MainActivity; neither mode exercises Reader or Hitomi.
 */
@RunWith(AndroidJUnit4::class)
class ApplicationSingletonTranslationTest {
    @Test(timeout = 900_000)
    fun twoFreshStoredPagesUseRegisteredApplicationServiceAndReleaseItPublicly() =
        runProof(ReleaseMode.EXPLICIT_API)

    @Test(timeout = 900_000)
    fun actualProcessStopReleasesRegisteredServiceWithoutExplicitShutdown() =
        runProof(ReleaseMode.ACTUAL_PROCESS_STOP)

    private enum class ReleaseMode(val optIn: String, val runIdArgument: String, val status: String) {
        EXPLICIT_API("applicationSingletonTranslation", "applicationSingletonTranslationRunId", STATUS),
        ACTUAL_PROCESS_STOP(
            "applicationSingletonLifecycle",
            "applicationSingletonLifecycleRunId",
            "applicationSingletonLifecycle",
        ),
    }

    private fun runProof(mode: ReleaseMode): Unit = runBlocking {
        supervisorScope {
            val instrumentation = InstrumentationRegistry.getInstrumentation()
            val target = instrumentation.targetContext
            val args = InstrumentationRegistry.getArguments()
            check(target.packageName == AUDIT && Process.is64Bit() && "arm64-v8a" in Build.SUPPORTED_ABIS)
            check(args.getString(mode.optIn) == "true") {
                if (mode == ReleaseMode.EXPLICIT_API) {
                    "EXPLICIT_SINGLETON_API_OPT_IN_REQUIRED"
                } else {
                    "EXPLICIT_SINGLETON_LIFECYCLE_OPT_IN_REQUIRED"
                }
            }
            check(args.getString("configureTranslation") != "true") { "USER_CONFIGURATION_WRITES_FORBIDDEN" }
            val runId = args.getString(mode.runIdArgument).orEmpty()
            check(runId.length == 36 && runCatching { UUID.fromString(runId).toString() }.getOrNull() == runId) {
                "EXPLICIT_CANONICAL_RUN_UUID_REQUIRED"
            }
            val base = args.getString("liveTranslationBase").orEmpty()
            val model = args.getString("liveTranslationModel").orEmpty()
            val uri = runCatching { URI(base) }.getOrNull()
            check(
                base.isNotBlank() && base.length <= 2048 && base.none(Char::isISOControl) &&
                    uri != null && uri.scheme in setOf("http", "https") && !uri.host.isNullOrBlank() &&
                    uri.rawUserInfo == null &&
                    uri.rawQuery == null && uri.rawFragment == null && (uri.port == -1 || uri.port in 1..65535),
            )
            check(model.isNotBlank() && model.length <= 256 && model.none(Char::isISOControl))
            val report = JSONObject().put("schemaVersion", 1).put("runId", runId).put("passed", false)
                .put("apiProofOnly", true).put("readerActivityExercised", false).put("actualHitomiExercised", false)
                .put("normalSignedPackageExercised", false).put("chapterQueueExercised", false)
                .put("processLifecycleExercised", false).put("post120SecondsObserved", false)
                .put("privateDiReplacements", 0).put("userPreferenceWritesByTest", 0).put("modelWritesByTest", 0)
                .put("applicationScopeCancelled", false).put("factoryInvocationTraced", false)
                .put("raw31RequiresIndependentHostCheck", true).put("nativePoolResidentBytes", JSONObject.NULL)
                .put("memoryComparisonIsDescriptive", true).put("leakAbsenceProven", false)
            if (mode == ReleaseMode.ACTUAL_PROCESS_STOP) {
                report.put("apiProofOnly", false).put("releaseMode", mode.name).put("publicShutdownCalls", 0)
                    .put("failureCleanupPublicShutdownCalls", 0).put("idsValuesOrHashesExported", false)
                    .put("idsCounterRestored", false).put("idsRamBaselineAdvanced", false)
            }
            val cases = JSONArray().also { report.put("pages", it) }
            var failure: Throwable? = null
            var files: OwnedFiles? = null
            var service: TranslationEngineService? = null
            var ownWork: Deferred<Unit>? = null
            var native: NativeOwners? = null
            var factory: FactoryWitness? = null
            var serviceJob: Job? = null
            var sampler: PhysicalProcessMemorySampler? = null
            var originalPreferences: Map<String, *>? = null
            var statistics: TranslationStatsStore? = null
            var translatorOwner: PageTranslator? = null
            var originalStatistics: List<TranslationStatsStore.DayStat>? = null
            var input: ByteArray? = null
            var activity: MainLifetime? = null
            var ids: IdsCounterSnapshot? = null
            suspend fun cleanup(action: suspend () -> Unit): Boolean = try {
                action()
                true
            } catch (error: Throwable) {
                failure = retainFailure(failure, error)
                false
            }
            try {
                NativeDiagnosticIdleGuard.requireIdle(target)
                requireBackgroundWithoutPendingPrewarm()
                originalPreferences = preferenceValues(target)
                check("translation_api_key" !in checkNotNull(originalPreferences)) {
                    "LEGACY_KEY_MIGRATION_MUST_ALREADY_BE_COMPLETE"
                }
                factory = FactoryWitness()
                val app = Injekt.get<Application>()
                check(app is App && app === target.applicationContext) { "REGISTERED_TARGET_APPLICATION_REQUIRED" }
                val store = Injekt.get<PreferenceStore>()
                val prefs = Injekt.get<TranslationPreferences>()
                check(store is AndroidPreferenceStore && field(prefs, "preferenceStore") === store)
                check(
                    prefs.provider.get() in setOf("custom", "sakura") && prefs.apiBase.get() == base &&
                        prefs.model.get() == model,
                ) {
                    "ARGUMENTS_MUST_MATCH_CURRENT_SAVED_SERVER_WITHOUT_OVERRIDES"
                }
                check(prefs.activeApiKey().isBlank()) { "KEYLESS_SAVED_SERVER_REQUIRED" }
                val method = if (mode == ReleaseMode.EXPLICIT_API) {
                    prefs.inpaintMethod.get()
                } else {
                    prefs.liveInpaintMethod.get()
                }
                val config = TranslationEngineConfig.buildEngineConfig(prefs, method)
                check(
                    config.translator.model == model &&
                        config.translator.apiBase == LlmProviders.chatUrlOf(
                            LlmProviders.byId(prefs.provider.get()),
                            base,
                        ),
                )
                val manager = Injekt.get<TranslationManager>()
                val downloads = Injekt.get<DownloadManager>()
                check(
                    field(manager, "restored") == true && manager.queueState.value.isEmpty() &&
                        downloads.queueState.value.isEmpty() && !downloads.isRunning,
                ) {
                    "STARTUP_RESTORE_AND_ALL_QUEUES_MUST_BE_IDLE"
                }
                val shared = Injekt.get<TranslationEngineService>()
                check(
                    Injekt.get<TranslationEngineService>() === shared && field(shared, "context") === app &&
                        field(shared, "translationPreferences") === prefs && field(shared, "diagnosticCapture") == null,
                )
                check(field(manager, "engineService") === shared && field(manager, "context") === app)
                check(TranslationEngineConfig.storagePreferences === Injekt.get<StoragePreferences>())
                serviceJob = checkNotNull((field(shared, "scope") as CoroutineScope).coroutineContext[Job])
                check(checkNotNull(serviceJob).isActive && inFlight(shared) == 0 && field(shared, "engine") == null)
                val translator = PageTranslator(app).also { translatorOwner = it }
                statistics = Injekt.get<TranslationStatsStore>()
                check(
                    field(translator, "context") === app && field(translator, "engineService") === shared &&
                        field(translator, "translationPreferences") === prefs &&
                        field(translator, "statsStore") === statistics,
                )
                originalStatistics = checkNotNull(statistics).allDays()
                val modelNames = requireLocalPairs(app)
                check(shared.isReady()) { "REAL_SAVED_SERVICE_MUST_BE_READY" }
                sampler = PhysicalProcessMemorySampler(modelNames)
                input = instrumentation.context.assets.open(ASSET).use { source ->
                    boundedNeutralBytes(source).also { check(sha(it) == INPUT_SHA) }
                }
                files = OwnedFiles(target, runId)
                checkNotNull(files).prepare(checkNotNull(input))
                report.put("relativeOwnedCacheDirectory", checkNotNull(files).root.name)
                    .put("applicationContextAndPreferencesIdentityVerified", true)
                    .put("currentServerArgumentsMatched", true).put("inputSha256", INPUT_SHA)
                emitOnlineReaderFlow(
                    mode.status,
                    JSONObject().put("runId", runId).put("phase", "prepared")
                        .put("relativeOwnedCacheDirectory", checkNotNull(files).root.name).put("passed", false),
                )
                NativeDiagnosticIdleGuard.requireIdle(target)
                requireBackgroundWithoutPendingPrewarm()
                if (mode == ReleaseMode.ACTUAL_PROCESS_STOP) {
                    requireMainAdmission(target, store)
                    ids = IdsCounterSnapshot(target)
                }
                service = shared // Adopt only the proven-cold singleton, immediately before owned work.
                if (mode == ReleaseMode.ACTUAL_PROCESS_STOP) {
                    activity = MainLifetime(app, report)
                    checkNotNull(activity).open(target)
                }
                ownWork = async(Dispatchers.IO) {
                    for ((index, chapter) in checkNotNull(files).chapters.withIndex()) {
                        check(preferenceValues(target) == originalPreferences)
                        checkNotNull(factory).verify()
                        val dir = checkNotNull(UniFile.fromFile(chapter))
                        val outcome = translator.translateSinglePageDetailed(dir, PAGE, method)
                        check(outcome.result == PageTranslator.SinglePageResult.TRANSLATED && outcome.displayChanged) {
                            "FRESH_PAGE_MUST_COMMIT_A_FULL_TRANSLATION"
                        }
                        check(translator.isChapterTranslated(dir)) { "PUBLIC_COMPLETION_PROOF_REQUIRED" }
                        val original = checkNotNull(translator.originalForPreview(dir, PAGE))
                        val expectedOriginal = File(chapter, ".yakuyomi/001.orig.png")
                        check(expectedOriginal.canonicalFile == expectedOriginal && expectedOriginal.isFile)
                        check(original.uri == checkNotNull(UniFile.fromFile(expectedOriginal)).uri)
                        val originalBytes = app.contentResolver.openInputStream(original.uri)!!
                            .use(::boundedNeutralBytes)
                        check(originalBytes.contentEquals(checkNotNull(input))) {
                            "EXACT_ORIGINAL_BYTES_MUST_BE_RETAINED"
                        }
                        val output = File(chapter, PAGE)
                        val renderedSha = fileSha(output)
                        check(renderedSha != INPUT_SHA)
                        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                        BitmapFactory.decodeFile(output.path, bounds)
                        check(bounds.outWidth > 0 && bounds.outHeight > 0)
                        check(inFlight(shared) == 0 && shared.warm.value && !shared.loading.value)
                        val observed = NativeOwners(shared)
                        native?.let {
                            check(it.pipeline === observed.pipeline) {
                                "TWO_FRESH_PAGES_MUST_REUSE_THE_SAME_WARM_PIPELINE"
                            }
                        }
                        native = observed
                        cases.put(
                            JSONObject().put("sequence", index + 1).put("translated", true)
                                .put("exactOriginalRetained", true).put("outputEncodedSha256", renderedSha)
                                .put("outputWidth", bounds.outWidth).put("outputHeight", bounds.outHeight),
                        )
                    }
                }
                withTimeout(600_000) { checkNotNull(ownWork).await() }
                check(cases.length() == 2)
                report.put("twoFreshPagesPassed", true).put("sameWarmPipelineReused", true)
                    .put("defaultNativePipelineOwnersVerified", true)
                if (mode == ReleaseMode.ACTUAL_PROCESS_STOP) {
                    observeAutomaticRelease(
                        shared, checkNotNull(native), checkNotNull(activity), checkNotNull(sampler),
                        checkNotNull(files), translator, checkNotNull(input), checkNotNull(serviceJob), report,
                    )
                }
            } catch (error: Throwable) {
                failure = error
            } finally {
                withContext(NonCancellable) {
                    val drained = cleanup {
                        ownWork?.let { if (!it.isCompleted) it.cancel() }
                        withTimeout(60_000) { ownWork?.join() }
                        check(ownWork == null || checkNotNull(ownWork).isCompleted)
                        check(TranslationBusy.active.value == 0)
                        service?.let { check(inFlight(it) == 0) }
                    }
                    report.put("ownJobsDrained", drained)
                    var released = if (mode == ReleaseMode.EXPLICIT_API) ownWork == null else service == null
                    if (mode == ReleaseMode.EXPLICIT_API && drained && ownWork != null) {
                        cleanup {
                            val shared = checkNotNull(service)
                            checkNotNull(native).requireStillWarm(shared)
                            checkNotNull(files).requirePresent()
                            check(field(checkNotNull(translatorOwner), "engineService") === shared)
                            check(checkNotNull(input).isNotEmpty())
                            report.put("beforePublicShutdown", checkNotNull(sampler).sample(detailed = true))
                            checkNotNull(native).requireStillWarm(shared)
                        }
                        val closed = cleanup {
                            val shared = checkNotNull(service)
                            check(inFlight(shared) == 0 && TranslationBusy.active.value == 0)
                            val started = SystemClock.elapsedRealtimeNanos()
                            report.put("publicShutdownCalls", 1)
                            withTimeout(60_000) { shared.shutdown() }
                            val shutdownMs = (SystemClock.elapsedRealtimeNanos() - started) / 1_000_000.0
                            report.put("publicShutdownWallMs", shutdownMs)
                            check(
                                !shared.warm.value && !shared.loading.value && field(shared, "engine") == null &&
                                    inFlight(shared) == 0,
                            )
                            native?.requireClosed()
                            check(checkNotNull(serviceJob).isActive)
                            released = true
                            report.put("publicShutdownAwaitedAndNativeOwnersClosed", native != null)
                                .put("applicationServiceScopeStillActive", true)
                        }
                        if (closed && report.has("beforePublicShutdown")) {
                            cleanup {
                                report.put(
                                    "afterPublicShutdownBeforeOwnedCleanup",
                                    checkNotNull(sampler).sample(detailed = true),
                                )
                                checkNotNull(files).requirePresent()
                                check(field(checkNotNull(translatorOwner), "engineService") === service)
                                check(checkNotNull(input).isNotEmpty())
                                report.put("applicationGraphAndOwnedFilesRetainedAcrossSamples", true)
                                    .put("fixedPostShutdownDwellMs", 0).put("gcRequested", false)
                                    .put("afterSampleFollowsOwnedTransportQuiescence", true)
                            }
                        }
                    }
                    var activityClosed = mode == ReleaseMode.EXPLICIT_API
                    if (mode == ReleaseMode.ACTUAL_PROCESS_STOP) {
                        activityClosed = cleanup {
                            activity?.close()
                            report.put("ownedMainActivityClosed", true)
                        }
                    }
                    if (mode == ReleaseMode.ACTUAL_PROCESS_STOP && drained && service != null) {
                        released = report.optBoolean("automaticReleaseAwaitedAndNativeOwnersClosed")
                        if (!released) {
                            cleanup {
                                val shared = checkNotNull(service)
                                check(inFlight(shared) == 0 && TranslationBusy.active.value == 0)
                                report.put("failureCleanupPublicShutdownCalls", 1)
                                withTimeout(60_000) { shared.shutdown() }
                                check(!shared.warm.value && !shared.loading.value && field(shared, "engine") == null)
                                native?.requireClosed()
                                check(checkNotNull(serviceJob).isActive)
                                released = true
                            }
                        }
                    }
                    report.put("sharedServiceReleased", released)
                    if (drained && released && activityClosed) {
                        cleanup {
                            files?.remove()
                            report.put("ownedFilesRemoved", true)
                        }
                    }
                    cleanup {
                        factory?.let {
                            it.verify()
                            report.put("registeredFactoryIdentityUnchanged", true)
                        }
                        originalPreferences?.let {
                            check(preferenceValues(target) == it)
                            report.put("preferenceValuesUnchanged", true)
                        }
                        originalStatistics?.let {
                            check(checkNotNull(statistics).allDays() == it)
                            report.put("sharedStatisticsUnchanged", true)
                        }
                        if (mode == ReleaseMode.ACTUAL_PROCESS_STOP) {
                            ids?.observe(report)
                            check(report.optInt("readerActivityCreations", 0) == 0)
                        }
                        requireBackgroundWithoutPendingPrewarm()
                        NativeDiagnosticIdleGuard.requireIdle(target)
                        report.put("idleAfterPassed", true)
                    }
                    report.put(
                        "passed",
                        failure == null && report.optBoolean("twoFreshPagesPassed") &&
                            (
                                if (mode == ReleaseMode.EXPLICIT_API) {
                                    report.optBoolean("publicShutdownAwaitedAndNativeOwnersClosed")
                                } else {
                                    report.optBoolean("automaticReleaseAwaitedAndNativeOwnersClosed") &&
                                        report.optBoolean("backgroundReasonFingerprintVerified") &&
                                        report.optBoolean("ownedMainActivityClosed") &&
                                        report.optInt("failureCleanupPublicShutdownCalls") == 0 &&
                                        report.optBoolean("idsCounterBoundaryPassed")
                                }
                                ) &&
                            report.optBoolean("ownedFilesRemoved") &&
                            report.optBoolean("idleAfterPassed"),
                    )
                    failure?.let { report.put("failureClass", it.javaClass.simpleName) }
                    report.put("phase", "complete")
                    ids?.clear()
                    cleanup { emitOnlineReaderFlow(mode.status, report) }
                }
            }
            failure?.let { throw it }
        }
    }

    private suspend fun requireMainAdmission(context: Context, store: PreferenceStore) {
        check(!BuildConfig.UPDATER_ENABLED && BuildConfig.VERSION_CODE == 126) {
            "MAIN_UPDATER_DISABLED_AND_CURRENT_VERSION_REQUIRED"
        }
        val base = Injekt.get<BasePreferences>()
        check(base.shownOnboardingFlow.get() && base.incognitoMode.isSet() && !base.incognitoMode.get()) {
            "SAVED_ONBOARDING_AND_EXPLICIT_NON_INCOGNITO_REQUIRED"
        }
        check(!Injekt.get<SecurityPreferences>().useAuthenticator.get()) { "SAVED_AUTHENTICATION_MUST_BE_DISABLED" }
        check(!Injekt.get<LibraryPreferences>().autoClearChapterCache.get()) { "SAVED_CACHE_CLEAR_MUST_BE_DISABLED" }
        check(store.getInt(Preference.appStateKey("last_version_code"), 0).get() == BuildConfig.VERSION_CODE) {
            "CURRENT_MIGRATION_MARKER_REQUIRED_BEFORE_ACTIVITY"
        }
        val migration = field(Migrator, "result") as? Deferred<*>
        check(migration == null || (migration.isCompleted && !migration.isCancelled && migration.await() == false)) {
            "NO_MIGRATION_MAY_BE_REQUIRED_BEFORE_ACTIVITY"
        }
        check(Injekt.get<ExtensionStoreRepository>().getAll().isEmpty()) { "EMPTY_EXTENSION_STORE_LIST_REQUIRED" }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val crash = manager.getHistoricalProcessExitReasons(context.packageName, 0, 10).firstOrNull {
                NativeCrashReporter.isReportableExit(it.reason, it.status)
            }
            check(
                crash == null || crash.timestamp <= context
                    .getSharedPreferences("native_crash_reporter", Context.MODE_PRIVATE)
                    .getLong("last_reported_ts", 0L),
            ) { "NO_UNREPORTED_NATIVE_CRASH_MAY_REDIRECT_MAIN" }
        }
        withContext(Dispatchers.Main.immediate) {
            val monitor = ActivityLifecycleMonitorRegistry.getInstance()
            check(Stage.values().filter { it != Stage.DESTROYED }.all { monitor.getActivitiesInStage(it).isEmpty() }) {
                "NO_EXISTING_ACTIVITY_MAY_BE_CLEARED_OR_READER_FINISHED"
            }
        }
    }

    private suspend fun observeAutomaticRelease(
        shared: TranslationEngineService,
        native: NativeOwners,
        activity: MainLifetime,
        sampler: PhysicalProcessMemorySampler,
        files: OwnedFiles,
        translator: PageTranslator,
        input: ByteArray,
        serviceJob: Job,
        report: JSONObject,
    ) {
        withTimeout(90_000) {
            while (withContext(Dispatchers.Main.immediate) {
                    val controller = checkNotNull(field(StartupEnginePrewarm, "controller"))
                    (field(controller, "pending") as Job?)?.isActive == true
                } || shared.loading.value || inFlight(shared) != 0
            ) {
                delay(25)
            }
        }
        native.requireStillWarm(shared)
        files.requirePresent()
        check(field(translator, "engineService") === shared && input.isNotEmpty() && serviceJob.isActive)
        report.put("beforeAutomaticRelease", sampler.sample(detailed = true))
        native.requireStillWarm(shared)
        activity.stop()
        val ticket = BackgroundTimer.capture(shared)
        try {
            val shortStarted = SystemClock.uptimeMillis()
            delay(30_000)
            val shortUptime = SystemClock.uptimeMillis() - shortStarted
            check(shortUptime >= 30_000)
            ticket.requireUnchangedAndActive()
            native.requireStillWarm(shared)
            report.put("shortBackgroundWarmUptimeMs", shortUptime).put("shortBackgroundWarmPassed", true)
            withTimeout(90_000) {
                check(ticket.normalCompletion.await()) {
                    "CAPTURED_BACKGROUND_TIMER_MUST_COMPLETE_WITHOUT_CANCELLATION"
                }
                while (shared.warm.value || field(shared, "engine") != null) delay(25)
                // State detaches before close; the existing lifecycle mutex is the native-close barrier.
                (field(shared, "mutex") as Mutex).withLock { Unit }
                native.requireClosed()
            }
            ticket.requireExactlyOneConsume()
            check(
                !shared.warm.value && !shared.loading.value && field(shared, "engine") == null && inFlight(shared) == 0,
            )
            check(
                TranslationBusy.active.value == 0 && serviceJob.isActive &&
                    Injekt.get<TranslationEngineService>() === shared,
            )
            report.put("automaticReleaseAwaitedAndNativeOwnersClosed", true)
                .put("applicationServiceScopeStillActive", true)
                .put("capturedBackgroundTimerCompletedNormally", true).put("backgroundReasonFingerprintVerified", true)
                .put("backgroundReasonFingerprint", "NORMAL_CAPTURED_BACKGROUND_TIMER_THEN_ONE_CONSUME")
                .put("releaseReasonEnumDirectlyObserved", false).put("expectedProductionTimerReason", "BACKGROUND")
                .put("productionBackgroundGraceMs", 60_000).put("timerOriginOnlyOnStopClaimed", false)
            report.put("afterAutomaticReleaseBeforeOwnedCleanup", sampler.sample(detailed = true))
            files.requirePresent()
            check(field(translator, "engineService") === shared && input.isNotEmpty())
            ticket.requireExactlyOneConsume()
            report.put("applicationGraphAndOwnedFilesRetainedAcrossSamples", true).put("fixedPostReleaseDwellMs", 0)
                .put("gcRequested", false).put("afterSampleFollowsOwnedTransportQuiescence", true)
        } finally {
            ticket.disposeObserver()
        }
    }

    /** Borrows only the production policy timer; no application-owned Job is cancelled. */
    private class BackgroundTimer private constructor(
        private val policy: Any,
        private val lock: Any,
        private val timer: Job,
        private val generation: Long,
    ) {
        val normalCompletion = CompletableDeferred<Boolean>()
        private val completionObserver = timer.invokeOnCompletion { normalCompletion.complete(it == null) }
        fun requireUnchangedAndActive() = synchronized(lock) {
            check(
                field(policy, "foreground") == false && field(policy, "operations") == 0 &&
                    field(policy, "pending") == null && field(policy, "timer") === timer &&
                    field(policy, "generation") == generation && timer.isActive,
            ) {
                "BACKGROUND_TIMER_REPLACEMENT_OR_PRESSURE_REJECTED"
            }
        }
        fun requireExactlyOneConsume() = synchronized(lock) {
            check(
                generation < Long.MAX_VALUE && field(policy, "foreground") == false &&
                    field(policy, "operations") == 0 &&
                    field(policy, "pending") == null && field(policy, "timer") == null &&
                    field(policy, "generation") == generation + 1 && timer.isCompleted && !timer.isCancelled,
            ) {
                "ONLY_THE_CAPTURED_BACKGROUND_TIMER_MAY_CONSUME_THIS_GENERATION"
            }
        }
        fun disposeObserver() = completionObserver.dispose()
        companion object {
            suspend fun capture(service: TranslationEngineService): BackgroundTimer {
                val policy = checkNotNull(field(service, "idleRelease"))
                val lock = checkNotNull(field(policy, "lock"))
                withTimeout(10_000) {
                    while (synchronized(lock) { field(policy, "foreground") != false }) delay(25)
                }
                return synchronized(lock) {
                    check(
                        field(policy, "foreground") == false && field(policy, "operations") == 0 &&
                            field(policy, "pending") == null,
                    )
                    val timer = checkNotNull(field(policy, "timer") as? Job)
                    check(timer.isActive)
                    BackgroundTimer(policy, lock, timer, field(policy, "generation") as Long)
                }
            }
        }
    }

    private class MainLifetime(private val app: Application, private val report: JSONObject) :
        Application.ActivityLifecycleCallbacks, DefaultLifecycleObserver {
        private var scenario: ActivityScenario<MainActivity>? = null
        private var registered = false

        @Volatile private var main: MainActivity? = null

        @Volatile private var starts = 0

        @Volatile private var stops = 0

        @Volatile private var stopObservedNanos = 0L

        @Volatile private var mainCreations = 0

        @Volatile private var readerCreations = 0

        @Volatile private var otherCreations = 0

        @Volatile private var destroyed = false
        suspend fun open(context: Context) {
            withContext(Dispatchers.Main.immediate) {
                app.registerActivityLifecycleCallbacks(this@MainLifetime)
                registered = true
                ProcessLifecycleOwner.get().lifecycle.addObserver(this@MainLifetime)
            }
            val intent = Intent(context, MainActivity::class.java).setAction(Constants.SHORTCUT_LIBRARY)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            check(intent.data == null && intent.extras == null)
            scenario = ActivityScenario.launch<MainActivity>(intent)
            withTimeout(30_000) {
                while (!withContext(Dispatchers.Main.immediate) {
                        main?.let {
                            it.ready && it.isTaskRoot && !it.isFinishing &&
                                ProcessLifecycleOwner.get().lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
                        } == true
                    }
                ) {
                    delay(25)
                }
            }
            check(starts >= 1 && mainCreations == 1 && readerCreations == 0 && otherCreations == 0)
            report.put("savedMainAdmissionPassed", true).put("actualMainActivityForegroundObserved", true)
                .put("actualMainReadyObservedWithoutAssignment", true).put("mainIntentExplicitLibraryNoPayload", true)
        }
        suspend fun stop() {
            check(mainCreations == 1 && readerCreations == 0 && otherCreations == 0)
            val requested = SystemClock.elapsedRealtimeNanos()
            checkNotNull(scenario).moveToState(Lifecycle.State.CREATED)
            withTimeout(10_000) {
                while (!withContext(Dispatchers.Main.immediate) {
                        stops >= 1 && stopObservedNanos >= requested &&
                            !ProcessLifecycleOwner.get().lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
                    }
                ) {
                    delay(25)
                }
            }
            report.put("processLifecycleExercised", true).put("actualProcessOnStopObserved", true)
                .put("activityStopRequestedElapsedRealtimeNanos", requested)
                .put("processOnStopObservedElapsedRealtimeNanos", stopObservedNanos)
                .put("uiHiddenMayPrecedeProcessOnStop", true)
        }
        suspend fun close() {
            try {
                scenario?.let { if (it.state != Lifecycle.State.DESTROYED) it.close() }
                    ?: withContext(Dispatchers.Main.immediate) { main?.let { if (!it.isDestroyed) it.finish() } }
                withTimeout(10_000) {
                    while (main != null && !destroyed) delay(25)
                }
                withTimeout(10_000) {
                    while (withContext(Dispatchers.Main.immediate) {
                            ProcessLifecycleOwner.get().lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
                        }
                    ) {
                        delay(25)
                    }
                }
                report.put("mainActivityCreations", mainCreations).put("readerActivityCreations", readerCreations)
                    .put("unexpectedActivityCreations", otherCreations)
                check(mainCreations == 1 && readerCreations == 0 && otherCreations == 0 && destroyed)
            } finally {
                withContext(Dispatchers.Main.immediate) {
                    if (registered) {
                        ProcessLifecycleOwner.get().lifecycle.removeObserver(this@MainLifetime)
                        app.unregisterActivityLifecycleCallbacks(this@MainLifetime)
                        registered = false
                    }
                }
            }
        }
        override fun onStart(owner: LifecycleOwner) {
            starts++
        }
        override fun onStop(owner: LifecycleOwner) {
            stops++
            stopObservedNanos = SystemClock.elapsedRealtimeNanos()
        }
        override fun onActivityCreated(activity: Activity, state: Bundle?) {
            when {
                activity is MainActivity -> {
                    mainCreations++
                    if (main == null) main = activity
                }
                activity.javaClass.name == "eu.kanade.tachiyomi.ui.reader.ReaderActivity" -> readerCreations++
                else -> otherCreations++
            }
        }
        override fun onActivityDestroyed(activity: Activity) {
            if (activity === main) destroyed = true
        }
        override fun onActivityStarted(activity: Activity) = Unit
        override fun onActivityResumed(activity: Activity) = Unit
        override fun onActivityPaused(activity: Activity) = Unit
        override fun onActivityStopped(activity: Activity) = Unit
        override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) = Unit
    }

    /** Snapshot classification only. The independent host raw31 result is never rewritten here. */
    private class IdsCounterSnapshot(private val context: Context) {
        private val directory = File(context.applicationInfo.dataDir, "shared_prefs").canonicalFile
        private val source = File(directory, "android.app.ActivityThread.IDS.xml")
        private val protectedUid = Process.myUid()
        private val protectedGid = Os.getgid()
        private val protectedMode = Os.lstat(source.path).let { facts ->
            check(source.canonicalFile == source && OsConstants.S_ISREG(facts.st_mode))
            check(facts.st_uid == protectedUid && facts.st_gid == protectedGid)
            (facts.st_mode and 0xfff).also { mode ->
                check(mode == 0x180 || mode == 0x1b0) { "IDS_PRIVATE_APP_OWNER_MODE_REQUIRED" }
            }
        }
        private var before = read()
        init {
            try {
                document(before)
            } catch (error: Throwable) {
                clear()
                throw error
            }
        }
        private data class Document(val text: String, val key: String, val digits: String, val range: IntRange)
        private fun read(): ByteArray {
            check(source.canonicalFile == source && source.parentFile == directory)
            val first = identity(source)
            val facts = Os.lstat(source.path)
            check(
                OsConstants.S_ISREG(facts.st_mode) && facts.st_uid == protectedUid && facts.st_gid == protectedGid &&
                    facts.st_nlink == 1L && facts.st_size in 1..MAX_COUNTER_BYTES.toLong() &&
                    (facts.st_mode and 0xfff) == protectedMode,
            )
            val bytes = source.inputStream().use { input ->
                val output = ByteArrayOutputStream()
                val buffer = ByteArray(1024)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    check(output.size() <= MAX_COUNTER_BYTES - count)
                    output.write(buffer, 0, count)
                }
                output.toByteArray()
            }
            check(first == identity(source) && bytes.size.toLong() == facts.st_size)
            return bytes
        }
        private fun document(bytes: ByteArray): Document {
            val text = bytes.toString(Charsets.UTF_8)
            check(text.toByteArray(Charsets.UTF_8).contentEquals(bytes) && !text.contains("<!DOCTYPE"))
            val parser = Xml.newPullParser().apply { setInput(StringReader(text)) }
            var roots = 0
            var entries = 0
            var key: String? = null
            var digits: String? = null
            var event = parser.eventType
            while (event != XmlPullParser.END_DOCUMENT) {
                when (event) {
                    XmlPullParser.START_TAG -> when (parser.depth) {
                        1 -> check(++roots == 1 && parser.name == "map" && parser.attributeCount == 0)
                        2 -> {
                            check(++entries == 1 && parser.name == "int" && parser.attributeCount == 2)
                            val attributes = (0 until parser.attributeCount).map { index ->
                                check(parser.getAttributeNamespace(index).isNullOrEmpty())
                                parser.getAttributeName(index)
                            }.toSet()
                            check(attributes == setOf("name", "value"))
                            key = parser.getAttributeValue(null, "name")
                            digits = parser.getAttributeValue(null, "value")
                        }
                        else -> error("IDS_COUNTER_NESTING_FORBIDDEN")
                    }
                    XmlPullParser.TEXT -> check(parser.isWhitespace)
                }
                event = parser.next()
            }
            check(roots == 1 && entries == 1 && !key.isNullOrBlank())
            val number = checkNotNull(digits)
            check(
                number.matches(Regex("[0-9]+")) &&
                    number.toLongOrNull()?.let { it in 0..Int.MAX_VALUE.toLong() } == true,
            )
            val match = Regex("""\bvalue\s*=\s*(["'])([0-9]+)\1""").findAll(text).singleOrNull()
            check(match != null && match.groupValues[2] == number)
            return Document(text, checkNotNull(key), number, checkNotNull(match.groups[2]).range)
        }
        fun observe(report: JSONObject) {
            val after = read()
            try {
                val old = document(before)
                val current = document(after)
                check(old.key == current.key)
                val replaced = old.text.replaceRange(old.range, current.digits).toByteArray(Charsets.UTF_8)
                try {
                    check(replaced.contentEquals(after)) { "IDS_ONLY_THE_RAW_NUMERIC_VALUE_MAY_DIFFER" }
                } finally {
                    replaced.fill(0)
                }
                report.put("idsCounterBoundaryPassed", true)
                    .put("idsOriginalStrictRawBytesExact", before.contentEquals(after))
                    .put("idsNumericValueOnlyChanged", old.digits != current.digits)
                    .put("idsBoundaryIsSnapshotOnly", true).put("idsIndependentHostCounterProofRequired", true)
                    .put("originalHostRaw31FailureReclassified", false)
            } finally {
                after.fill(0)
            }
        }
        fun clear() {
            before.fill(0)
            before = ByteArray(0)
        }
    }

    private class NativeOwners(private val service: TranslationEngineService) {
        val pipeline = checkNotNull(field(service, "engine") as? Pipeline)
        private val owners = listOf(
            checkNotNull(field(pipeline, "detector") as? Detector),
            checkNotNull(field(pipeline, "ocr") as? Ocr),
            checkNotNull(field(pipeline, "inpainter") as? Inpainter),
        )
        private val llm = checkNotNull(field(pipeline, "translator") as? LlmTranslator)
        private val dispatcher = field(llm, "ownedDispatcher") as Dispatcher
        private val pool = field(llm, "ownedConnectionPool") as ConnectionPool
        init {
            check(field(pipeline, "ownedLlmTranslator") === llm)
            requireStillWarm(service)
        }
        fun requireStillWarm(shared: TranslationEngineService) {
            check(
                shared === service && field(shared, "engine") === pipeline && shared.warm.value &&
                    field(shared, "warmedUp") == true && inFlight(shared) == 0,
            )
            check(owners.all { field(it, "ncnnHandle") as Long != 0L })
        }
        suspend fun requireClosed() {
            check(owners.all { field(it, "ncnnHandle") == 0L })
            withTimeout(10_000) {
                while (dispatcher.queuedCallsCount() != 0 || dispatcher.runningCallsCount() != 0 ||
                    !dispatcher.executorService.isShutdown || pool.connectionCount() != 0
                ) {
                    delay(25)
                }
            }
        }
    }

    private class FactoryWitness {
        private val registrar = Injekt.registrar

        @Suppress("UNCHECKED_CAST")
        private val factories = field(registrar, "factories") as ConcurrentHashMap<Type, () -> Any>
        private val types = listOf(
            fullType<TranslationEngineService>().type,
            fullType<TranslationPreferences>().type,
            fullType<PreferenceStore>().type,
            fullType<TranslationManager>().type,
            fullType<TranslationStatsStore>().type,
        )
        private val before = types.associateWith { checkNotNull(factories[it]) }
        init {
            check(registrar.javaClass.name == "dev.mihon.injekt.PatchedDefaultRegister")
        }
        fun verify() {
            check(Injekt.registrar === registrar && before.all { (type, value) -> factories[type] === value })
        }
    }

    private class OwnedFiles(target: Context, runId: String) {
        private val cache = target.cacheDir.canonicalFile
        private val name = "application-singleton-" + runId
        val root = File(cache, name)
        val chapters = (1..2).map { File(root, "chapter-" + it) }
        private var created = false
        fun prepare(input: ByteArray) {
            check(!created && root.parentFile == cache && !root.exists() && root.mkdir())
            created = true
            Os.chmod(root.path, 0x1c0)
            for (chapter in chapters) {
                check(chapter.mkdir())
                Os.chmod(chapter.path, 0x1c0)
                File(chapter, PAGE).apply {
                    check(createNewFile())
                    writeBytes(input)
                }
            }
        }
        fun requirePresent() {
            check(created && root.isDirectory && chapters.all { File(it, PAGE).isFile })
        }
        fun remove() {
            if (!created) {
                check(!root.exists())
                return
            }
            check(root.parentFile == cache && root.canonicalFile == root && root.name == name)
            val pending = mutableListOf(root)
            val entries = mutableListOf<Pair<File, List<Long>>>()
            var bytes = 0L
            while (pending.isNotEmpty()) {
                val file = pending.removeAt(pending.lastIndex)
                check(file.canonicalFile == file && file.toPath().startsWith(root.toPath()))
                val stat = Os.lstat(file.path)
                check(
                    stat.st_uid == Process.myUid() &&
                        (OsConstants.S_ISDIR(stat.st_mode) || OsConstants.S_ISREG(stat.st_mode)),
                )
                if (OsConstants.S_ISDIR(stat.st_mode)) {
                    pending += checkNotNull(file.listFiles())
                } else {
                    check(stat.st_nlink == 1L && stat.st_size in 0..MAX_TREE_BYTES)
                    check(bytes <= MAX_TREE_BYTES - stat.st_size)
                    bytes += stat.st_size
                }
                entries += file to identity(file)
                check(entries.size + pending.size <= 128)
            }
            for ((file, expected) in entries.asReversed()) {
                check(file.canonicalFile == file && identity(file) == expected && file.delete())
            }
            check(!root.exists())
        }
    }

    companion object {
        private const val AUDIT = "app.yomitori.yakuyomi.audit"
        private const val STATUS = "applicationSingletonTranslation"
        private const val ASSET = "native-quality/vertical-punctuation.png"
        private const val INPUT_SHA = "281ffb1cc92aa692bddf6ea1429ecbb32a3ea6cfc974c09329154abd628010f3"
        private const val PAGE = "001.png"
        private const val MAX_COUNTER_BYTES = 16 * 1024
        private const val MAX_INPUT = 4 * 1024 * 1024
        private const val MAX_TREE_BYTES = 128L * 1024 * 1024

        private fun field(owner: Any, name: String): Any? = owner.javaClass.getDeclaredField(name)
            .apply { isAccessible = true }.get(owner)
        private fun inFlight(service: TranslationEngineService): Int =
            (field(service, "inFlight") as AtomicInteger).get()
        private fun preferenceValues(context: Context): Map<String, *> =
            PreferenceManager.getDefaultSharedPreferences(context).all.mapValues { (_, value) ->
                if (value is Set<*>) value.toSet() else value
            }
        private fun requireBackgroundWithoutPendingPrewarm() {
            check(!ProcessLifecycleOwner.get().lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED))
            val controller = checkNotNull(field(StartupEnginePrewarm, "controller"))
            check((field(controller, "pending") as Job?)?.isActive != true)
            check(!TraceLog.isEnabled && EngineTrace.sink == null)
        }
        private fun requireLocalPairs(app: Application): Set<String> {
            val directory = TranslationEngineConfig.downloadedDir(app).canonicalFile
            check(directory.parentFile == app.filesDir.canonicalFile && directory.name == "models")
            val files = checkNotNull(directory.listFiles())
            check(files.size <= 128)
            val bases = listOf("dbnet_detect.ncnn", "ocr_48px_ctc.ncnn", "mit_aot_fixed512.ncnn")
            val parameters = files.filter {
                it.name.endsWith(".param") &&
                    listOf("dbnet", "ocr_48px_ctc.ncnn", "aot").any(it.name.lowercase()::contains)
            }.map { it.name }.toSet()
            check(parameters == bases.map { it + ".param" }.toSet())
            for (base in bases) {
                for (suffix in listOf(".param", ".bin")) {
                    val file = File(directory, base + suffix)
                    check(file.canonicalFile == file && file.isFile && file.length() > 0)
                }
            }
            return files.filter { it.isFile }.map { it.name }.toSet()
        }
        private fun identity(file: File): List<Long> = Os.lstat(file.path).let {
            val stable = listOf(it.st_dev, it.st_ino, it.st_uid.toLong(), it.st_gid.toLong(), it.st_mode.toLong())
            if (OsConstants.S_ISREG(it.st_mode)) stable + listOf(it.st_nlink, it.st_size, it.st_mtime) else stable
        }
        private fun boundedNeutralBytes(input: InputStream): ByteArray {
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                check(output.size() <= MAX_INPUT - count)
                output.write(buffer, 0, count)
            }
            return output.toByteArray().also { check(it.isNotEmpty()) }
        }
        private fun sha(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        private fun fileSha(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            check(file.isFile && file.length() in 1..MAX_TREE_BYTES)
            file.inputStream().use { input ->
                val buffer = ByteArray(64 * 1024)
                var count = 0L
                while (true) {
                    val size = input.read(buffer)
                    if (size < 0) break
                    count += size
                    check(count <= MAX_TREE_BYTES)
                    digest.update(buffer, 0, size)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
        }
        private fun retainFailure(prior: Throwable?, next: Throwable): Throwable {
            if (prior == null || prior === next) return prior ?: next
            val critical = next is CancellationException || next is Error
            val previousCritical = prior is CancellationException || prior is Error
            return if (critical && !previousCritical) {
                next.apply { addSuppressed(prior) }
            } else {
                prior.apply { addSuppressed(next) }
            }
        }
    }
}
