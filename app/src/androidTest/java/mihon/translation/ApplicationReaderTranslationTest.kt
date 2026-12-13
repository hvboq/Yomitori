package mihon.translation

import android.app.Application
import android.content.Context
import android.graphics.BitmapFactory
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import android.util.AtomicFile
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.viewModelScope
import androidx.preference.PreferenceManager
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import androidx.work.WorkManager
import app.cash.sqldelight.async.coroutines.await
import app.cash.sqldelight.async.coroutines.awaitAsList
import app.cash.sqldelight.db.SqlDriver
import com.davemorrissey.labs.subscaleview.SubsamplingScaleImageView
import com.hippo.unifile.UniFile
import eu.kanade.domain.base.BasePreferences
import eu.kanade.tachiyomi.App
import eu.kanade.tachiyomi.core.security.SecurityPreferences
import eu.kanade.tachiyomi.crash.TraceLog
import eu.kanade.tachiyomi.data.download.DownloadManager
import eu.kanade.tachiyomi.data.download.DownloadProvider
import eu.kanade.tachiyomi.data.translation.EngineDiagnosticAvailability
import eu.kanade.tachiyomi.data.translation.OcrProgressCodec
import eu.kanade.tachiyomi.data.translation.PageProcessingReason
import eu.kanade.tachiyomi.data.translation.PageTranslator
import eu.kanade.tachiyomi.data.translation.PartialPageStore
import eu.kanade.tachiyomi.data.translation.StartupEnginePrewarm
import eu.kanade.tachiyomi.data.translation.TranslationBusy
import eu.kanade.tachiyomi.data.translation.TranslationCache
import eu.kanade.tachiyomi.data.translation.TranslationEngineConfig
import eu.kanade.tachiyomi.data.translation.TranslationEngineService
import eu.kanade.tachiyomi.data.translation.TranslationManager
import eu.kanade.tachiyomi.data.translation.TranslationStatsStore
import eu.kanade.tachiyomi.data.translation.TranslationStore
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.ui.reader.ReaderActivity
import eu.kanade.tachiyomi.ui.reader.ReaderViewModel
import eu.kanade.tachiyomi.ui.reader.loader.DownloadPageLoader
import eu.kanade.tachiyomi.ui.reader.loader.OnlineTranslatedPageLoader
import eu.kanade.tachiyomi.ui.reader.loader.SelectedPageTranslationController
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import eu.kanade.tachiyomi.ui.reader.setting.ReaderOrientation
import eu.kanade.tachiyomi.ui.reader.setting.ReadingMode
import eu.kanade.tachiyomi.ui.reader.viewer.pager.PagerPageHolder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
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
import li.joye.yakuyomi.engine.RegionProgress
import li.joye.yakuyomi.engine.RegionState
import mihon.source.hitomi.HitomiSource
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.preference.AndroidPreferenceStore
import tachiyomi.core.common.preference.PreferenceStore
import tachiyomi.data.Database
import tachiyomi.domain.category.repository.CategoryRepository
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.chapter.repository.ChapterRepository
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.model.MangaUpdate
import tachiyomi.domain.manga.repository.MangaRepository
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.domain.storage.service.StorageManager
import tachiyomi.domain.translation.service.TranslationPreferences
import tachiyomi.i18n.MR
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.fullType
import uy.kohesive.injekt.api.get
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.lang.reflect.Type
import java.net.URI
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** Real downloaded-HTTP Reader menu, existing Application graph,
 and one approved input repeated twice. */
@RunWith(AndroidJUnit4::class)
class ApplicationReaderTranslationTest {
    @Test(timeout = 900_000)
    fun downloadedHitomiPageUsesDefaultApplicationServiceFromReaderMenu(): Unit = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val arguments = InstrumentationRegistry.getArguments()
        check(
            context.packageName == AUDIT &&
                Process.is64Bit() &&
                "arm64-v8a" in Build.SUPPORTED_ABIS,
        )
        check(arguments.getString("applicationReaderTranslation") == "true") {
            "EXPLICIT_READER_OPT_IN_REQUIRED"
        }
        check(arguments.getString("configureTranslation") != "true") {
            "USER_SETTING_WRITES_FORBIDDEN"
        }
        val requestedResult = arguments.getString("applicationReaderTranslationExpectedResult")
        val expectedResult = when (requestedResult) {
            null, "TRANSLATED" -> PageTranslator.SinglePageResult.TRANSLATED
            "PARTIAL" -> PageTranslator.SinglePageResult.PARTIAL
            else -> error("EXPLICIT_READER_RESULT_MODE_REQUIRED")
        }
        val partialMode = expectedResult == PageTranslator.SinglePageResult.PARTIAL
        val retryArgument = arguments.getString("applicationReaderRetryPending")
        check(retryArgument == null || retryArgument in setOf("false", "true"))
        val retryPending = retryArgument == "true"
        check(!retryPending || partialMode) { "PENDING_RETRY_REQUIRES_EXPLICIT_PARTIAL_MODE" }
        val captureArgument = arguments.getString("applicationReaderPendingCapture")
        check(captureArgument == null || captureArgument in setOf("false", "true"))
        val capturePending = captureArgument == "true"
        check(!capturePending || partialMode) { "PENDING_CAPTURE_REQUIRES_EXPLICIT_PARTIAL_MODE" }
        val automaticReleaseArgument = arguments.getString("applicationReaderAutomaticRelease")
        check(automaticReleaseArgument == null || automaticReleaseArgument in setOf("false", "true"))
        val automaticRelease = automaticReleaseArgument == "true"
        val runId = arguments.getString("applicationReaderTranslationRunId").orEmpty()
        check(
            runId.length == 36 &&
                runCatching { UUID.fromString(runId).toString() }.getOrNull() == runId,
        )
        val readerPath = arguments.getString("hitomiReader").orEmpty()
        check(readerPath.matches(Regex("/reader/[0-9]{1,12}\\.html"))) {
            "BOUNDED_APPROVED_READER_PATH_REQUIRED"
        }
        val selectedNumber = arguments.getString("hitomiPage").orEmpty().toIntOrNull()
        check(
            selectedNumber != null &&
                selectedNumber in 1..3,
        ) {
            "APPROVED_FRONT_PAGE_NUMBER_REQUIRED"
        }
        val base = arguments.getString("liveTranslationBase").orEmpty()
        val model = arguments.getString("liveTranslationModel").orEmpty()
        val address = runCatching { URI(base) }.getOrNull()
        check(
            base.length in 1..2048 && base.none(Char::isISOControl) && address != null &&
                address.scheme in setOf("http", "https") && !address.host.isNullOrBlank() &&
                address.rawUserInfo == null &&
                address.rawQuery == null &&
                address.rawFragment == null &&
                (address.port == -1 || address.port in 1..65535),
        )
        check(model.length in 1..256 && model.none(Char::isISOControl))
        val report = JSONObject().put("schemaVersion", 1).put("runId", runId).put("passed", false)
            .put("actualReaderMenuExercised", false).put("normalSignedPackageExercised", false)
            .put("privateDiReplacements", 0)
            .put("sourceWrappersInstalled", 0)
            .put("userPreferenceWritesByTest", 0)
            .put("applicationScopeCancelled", false).put("downloadQueueExercised", false)
            .put("imageAcquiredBeforeReader", true)
            .put("freshStoredCopies", 2)
            .put("selectedSourcePageCount", 1)
            .put("urlsTextImagesIdsOrHashesExported", false)
            .put("raw31RequiresIndependentHostCheck", true)
            .put("sqliteFileBytesOrSequencePreservedClaimed", false)
            .put("automaticReaderReleaseProven", false)
            .put("automaticReaderReleaseRequested", automaticRelease)
            .put("automaticReaderReleaseObservationAttempted", false)
            .put("lastReaderFinishInvokedDirectly", false)
            .put("lastReaderFinishDrainedBeforeReleaseObservation", false)
            .put("lastReaderScopeJobsCompleted", 0)
            .put("actualProcessOnStopAfterReaderFinish", false)
            .put("backgroundForcedByHomeOrOtherActivityClose", false)
            .put("publicShutdownFailureCleanupCalls", 0)
            .put("measuredLastReaderPreFinishStopAndJoinCalls", 0)
            .put("firstReaderCloseUsesExistingPreStop", true)
            .put("nativeUnmappingOrResidentMemoryRecoveryProven", false)
            .put("memoryLeakAbsenceProven", false)
            .put("nativeInferenceCallsCounted", false).put("translationWireAttemptsCounted", false)
            .put("publicShutdownCleanupCalls", 0).put("ownedStateRetainedForRecovery", false)
            .put("partialResultExplicitlyRequested", partialMode)
            .put("expectedPageResult", expectedResult.name).put("terminalPartial", false)
            .put("partialJournalProvenanceVerified", false)
            .put("retryPendingExplicitlyRequested", retryPending)
            .put("retryWireRequestsMeasured", false)
        var failure: Throwable? = null
        var ledger: OwnedLedger? = null
        var tree: OwnedDownload? = null
        var ownedManga: Manga? = null
        var ownedChapter: Chapter? = null
        var rowSnapshot: Rows? = null
        var originalPreferences: Map<String, *>? = null
        var originalStatistics: List<TranslationStatsStore.DayStat>? = null
        var originalGrants: List<List<Any>>? = null
        var originalModels: Map<String, List<Long>>? = null
        var originalWork: Map<String, Map<UUID, androidx.work.WorkInfo.State>>? = null
        var factory: FactoryWitness? = null
        var service: TranslationEngineService? = null
        var serviceJob: Job? = null
        var native: NativeOwners? = null
        var source: HitomiSource? = null
        var sourceClient: Any? = null
        var encoded: ByteArray? = null
        var firstSession: ReaderSession? = null
        var secondSession: ReaderSession? = null
        var originalPixels: IntArray? = null
        var renderedPixels: IntArray? = null
        val manager by lazy { Injekt.get<TranslationManager>() }
        val downloads by lazy { Injekt.get<DownloadManager>() }
        val provider by lazy { Injekt.get<DownloadProvider>() }
        val mangas by lazy { Injekt.get<MangaRepository>() }
        val chapters by lazy { Injekt.get<ChapterRepository>() }
        val statistics by lazy { Injekt.get<TranslationStatsStore>() }
        suspend fun cleanup(action: suspend () -> Unit): Boolean = try {
            action()
            true
        } catch (error: Throwable) {
            failure = retainFailure(failure, error)
            false
        }
        try {
            requireCachedIdle(context)
            requireBackgroundAndNoActivity()
            readOnlyStorageAdmission(context)
            requirePendingDeleteEmpty(context, downloads)
            originalPreferences = preferences(context)
            check("translation_api_key" !in checkNotNull(originalPreferences)) {
                "NO_LEGACY_KEY_MIGRATION_ALLOWED"
            }
            check(!Injekt.get<SecurityPreferences>().useAuthenticator.get()) {
                "SAVED_AUTHENTICATION_MUST_BE_DISABLED"
            }
            check(
                Injekt.get<BasePreferences>().incognitoMode.isSet() &&
                    !Injekt.get<BasePreferences>().incognitoMode.get(),
            )
            factory = FactoryWitness()
            val app = Injekt.get<Application>()
            val prefs = Injekt.get<TranslationPreferences>()
            val store = Injekt.get<PreferenceStore>()
            check(
                app is App &&
                    app === context.applicationContext &&
                    store is AndroidPreferenceStore,
            )
            check(field(prefs, "preferenceStore") === store && prefs.translationMasterEnabled.get())
            check(
                prefs.provider.get() in setOf("custom", "sakura") &&
                    prefs.apiBase.get() == base && prefs.model.get() == model,
            )
            check(prefs.activeApiKey().isBlank()) { "CURRENT_KEYLESS_SAVED_SERVER_REQUIRED" }
            val method = prefs.inpaintMethod.get()
            val config = TranslationEngineConfig.buildEngineConfig(prefs, method)
            check(
                config.translator.model == model && config.translator.apiBase ==
                    LlmProviders.chatUrlOf(LlmProviders.byId(prefs.provider.get()), base),
            )
            check(field(manager, "restored") == true)
            requireQueuesEmpty(manager, downloads)
            val shared = Injekt.get<TranslationEngineService>()
            check(
                field(shared, "context") === app &&
                    field(shared, "translationPreferences") === prefs &&
                    field(shared, "diagnosticCapture") == null &&
                    field(manager, "engineService") === shared,
            )
            check(
                !shared.warm.value && !shared.loading.value &&
                    inFlight(shared) == 0 && field(shared, "engine") == null,
            )
            val appJob = checkNotNull(
                (field(shared, "scope") as CoroutineScope).coroutineContext[Job],
            )
            check(appJob.isActive && shared.isReady())
            originalModels = modelMetadata(app)
            originalStatistics = statistics.allDays()
            originalGrants = grants(context)
            originalWork = workSnapshot(context)
            val sources = Injekt.get<SourceManager>()
            withTimeout(20_000) { sources.isInitialized.first { it } }
            val builtin = checkNotNull(sources.get(HitomiSource.ID) as? HitomiSource)
            source = builtin
            sourceClient = builtin.client
            rowSnapshot = Rows.capture()
            ledger = OwnedLedger(context, runId)
            checkNotNull(ledger).prepare()
            val selected = withTimeout(30_000) {
                builtin.getPageList(SChapter.create().apply { url = readerPath }).also {
                    check(it.size in checkNotNull(selectedNumber)..10_000)
                }[checkNotNull(selectedNumber) - 1]
            }
            selected.imageUrl = withTimeout(30_000) { builtin.getImageUrl(selected) }
            encoded = withTimeout(120_000) {
                withContext(Dispatchers.IO) {
                    builtin.getImage(selected).use { response ->
                        check(response.isSuccessful) { "APPROVED_HITOMI_IMAGE_REQUIRED" }
                        response.body.byteStream().use { readBounded(it, MAX_INPUT) }
                    }
                }
            }
            val imageBounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(
                checkNotNull(encoded),
                0,
                checkNotNull(encoded).size,
                imageBounds,
            )
            val extension = imageBounds.outMimeType?.removePrefix("image/")
                ?.let { if (it == "jpeg") "jpg" else it }.orEmpty()
            check(
                extension in setOf("avif", "webp", "jpg", "png") &&
                    imageBounds.outWidth in 1..8192 && imageBounds.outHeight in 1..8192 &&
                    imageBounds.outWidth.toLong() * imageBounds.outHeight <= 16_000_000,
            )
            report.put("builtinHitomiIdentityVerified", true).put("publicSourcePageListCalls", 1)
                .put("publicSourceImageUrlCalls", 1).put("publicSourceImageGetCalls", 1)
                .put("inputWidth", imageBounds.outWidth).put("inputHeight", imageBounds.outHeight)
            val mangaUrl = "/application-reader/" + runId
            val title = "Application reader " + runId
            check(mangas.getMangaByUrlAndSourceId(mangaUrl, builtin.id) == null)
            val createdManga = mangas.insertNetworkManga(
                listOf(
                    Manga.create().copy(
                        source = builtin.id,
                        url = mangaUrl,
                        title = title,
                        initialized = true,
                    ),
                ),
            ).single()
            ownedManga = createdManga
            checkNotNull(ledger).manga(createdManga)
            check(!createdManga.favorite && createdManga.id > 0)
            check(!manager.willLiveTranslate(createdManga)) {
                "SAVED_MANUAL_ONLY_ELIGIBILITY_REQUIRED_WITHOUT_SETTING_CHANGES"
            }
            val createdChapter = chapters.addAll(
                listOf(
                    Chapter.create().copy(
                        mangaId = createdManga.id,
                        url = "/application-reader-chapter/" + runId,
                        name = "Owned first-page reader",
                        chapterNumber = 1.0,
                    ),
                ),
            ).single()
            ownedChapter = createdChapter
            checkNotNull(ledger).chapter(createdChapter)
            check(!createdChapter.read && createdChapter.lastPageRead == 0L)
            mangas.update(
                MangaUpdate(
                    createdManga.id,
                    viewerFlags =
                    (
                        ReadingMode.LEFT_TO_RIGHT.flagValue or
                            ReaderOrientation.LOCKED_PORTRAIT.flagValue
                        ).toLong(),
                ),
            )
            tree = OwnedDownload(
                provider,
                builtin,
                createdManga,
                createdChapter,
                checkNotNull(ledger),
            )
            checkNotNull(tree).prepare(checkNotNull(encoded), extension)
            check(!manager.chapterHasNightBeforePage(checkNotNull(tree).chapterDirectory))
            check(
                provider.findReadableDownloadedChapterDir(
                    createdChapter.name,
                    createdChapter.scanlator,
                    createdChapter.url,
                    createdManga.title,
                    builtin,
                )?.uri == checkNotNull(tree).chapterDirectory.uri,
            )
            val translator = PageTranslator(app)
            check(
                field(translator, "context") === app &&
                    field(translator, "engineService") === shared &&
                    field(translator, "translationPreferences") === prefs &&
                    field(translator, "statsStore") === statistics,
            )
            check(
                !translator.isPageTranslated(
                    checkNotNull(tree).chapterDirectory,
                    checkNotNull(tree).first.name!!,
                ),
            )
            check(!translator.isChapterTranslated(checkNotNull(tree).chapterDirectory))
            requirePendingDeleteEmpty(context, downloads)
            check(preferences(context) == originalPreferences)
            checkNotNull(factory).verify()
            NativeDiagnosticIdleGuard.requireIdle(context)
            // The cold admitted singleton is adopted only before owned Activity work.
            service = shared
            serviceJob = appJob
            report.put("applicationRegisteredServiceIdentityVerified", true)
                .put("savedProfileAndManualEligibilityVerified", true)
            emit(report, "prepared", checkNotNull(ledger))
            firstSession = ReaderSession(
                context,
                createdManga.id,
                createdChapter.id,
                checkNotNull(tree),
                downloads,
            )
            checkNotNull(firstSession).open()
            awaitStartupSettled(shared)
            requireQueuesEmpty(manager, downloads)
            check(
                preferences(context) == originalPreferences &&
                    !manager.willLiveTranslate(createdManga),
            )
            val session = checkNotNull(firstSession)
            val page = session.page()
            check(page.uri == checkNotNull(tree).first.uri)
            check(readImage(context, checkNotNull(page.uri)).contentEquals(checkNotNull(encoded)))
            check(session.controller().progress.value == null) {
                "MANUAL_MENU_MUST_PRECEDE_PROCESSING"
            }
            originalPixels = session.pixels(centralInterior = partialMode)
            report.put(
                "visualSampleRegion",
                if (partialMode) "SSIV_CENTER_HALF" else "VISIBLE_HOLDER",
            )
                .put("fullScreenPixelEqualityClaimed", false)
                .put("visualSampleWidth", session.sampleWidth)
                .put("visualSampleHeight", session.sampleHeight)
                .put("visualViewportWidth", session.viewportWidth)
                .put("visualViewportHeight", session.viewportHeight)
                .put(
                    "visualSampleAreaFraction",
                    session.sampleWidth.toDouble() * session.sampleHeight /
                        (session.viewportWidth.toDouble() * session.viewportHeight),
                )
            val reload = page.reloadFlow.value
            var menuStartedNanos: Long? = null
            session.longPress()
            checkOnlineReaderAction(
                context.packageName,
                context.stringResource(MR.strings.reader_translate_this_page),
                context.stringResource(MR.strings.reader_stop_page_translate),
                click = true,
                beforeClick = {
                    check(preferences(context) == originalPreferences)
                    requirePendingDeleteEmpty(context, downloads)
                    checkNotNull(factory).verify()
                    menuStartedNanos = SystemClock.elapsedRealtimeNanos()
                },
            )
            report.put("actualReaderMenuExercised", true).put("realLongPressObserved", true)
            var requestVersion: Long? = null
            waitFor(10_000) {
                requestVersion = session.selectedManualRequestVersion()
                requestVersion != null
            }
            val expectedRequest = checkNotNull(requestVersion)
            report.put("manualRequestIdentityBound", true)
            waitFor(420_000) {
                val progress = session.controller().progress.value
                if (progress == null || progress.page !== page ||
                    progress.retryVersion != expectedRequest
                ) {
                    false
                } else {
                    val terminal = progress.stage == OnlineTranslatedPageLoader.Stage.FINISHED ||
                        progress.stage == OnlineTranslatedPageLoader.Stage.FAILED
                    if (terminal) {
                        if (!report.has("menuToTerminalElapsedMs")) {
                            val elapsed = SystemClock.elapsedRealtimeNanos() -
                                checkNotNull(menuStartedNanos)
                            report.put("menuToTerminalElapsedMs", elapsed / 1_000_000.0)
                        }
                        report.put("actualTerminalStage", progress.stage.name)
                            .put("actualPageResult", progress.result?.name ?: "NONE")
                        check(
                            progress.stage == OnlineTranslatedPageLoader.Stage.FINISHED &&
                                progress.result == expectedResult && progress.failureCode == null,
                        ) {
                            "UNEXPECTED_READER_TERMINAL_" + progress.stage.name + "_" +
                                (progress.result?.name ?: "NONE")
                        }
                    }
                    terminal && page.status == Page.State.Ready && page.reloadFlow.value > reload
                }
            }
            session.requireSelection()
            native = NativeOwners(shared)
            session.requireDefaultOwners(app, shared, prefs, statistics, builtin)
            val dir = checkNotNull(tree).chapterDirectory
            val firstName = checkNotNull(checkNotNull(tree).first.name)
            check(
                translator.isPageTranslated(dir, firstName) == !partialMode &&
                    !translator.isChapterTranslated(dir),
            )
            check(translator.hasDisplayableTranslation(dir, firstName))
            check(!translator.isPageTranslated(dir, checkNotNull(tree).second.name!!))
            check(
                readImage(
                    context,
                    checkNotNull(tree).second.uri,
                ).contentEquals(checkNotNull(encoded)),
            )
            val original = checkNotNull(translator.originalForPreview(dir, firstName))
            check(readImage(context, original.uri).contentEquals(checkNotNull(encoded)))
            val rendered = readImage(context, checkNotNull(tree).first.uri)
            check(!rendered.contentEquals(checkNotNull(encoded)))
            val renderedDigest = sha(rendered)
            rendered.fill(0)
            val filesBeforeDetails = checkNotNull(tree).facts()
            val details = checkNotNull(translator.getPageProcessingDetails(dir, firstName))
            var partialJournalRevision: String? = null
            val expectedReason = if (partialMode) {
                PageProcessingReason.PARTIAL
            } else {
                PageProcessingReason.TRANSLATED
            }
            check(details.outcome.reason == expectedReason)
            val counts = checkNotNull(details.outcome.counts)
            check(counts.translatedRegions > 0 && counts.regions >= counts.translatedRegions)
            if (partialMode) {
                check(counts.pendingRegions > 0)
                checkNotNull(details.outcome.pendingOcr)
                val materials = checkNotNull(dir.findFile(".yakuyomi"))
                val store = PartialPageStore.forUniFile(context, dir, materials)
                // recover=false validates committed original/output/mask bodies without writes.
                val journal = checkNotNull(store.load(firstName, recover = false))
                check(!journal.complete && journal.generation == 1L)
                check(
                    journal.width == imageBounds.outWidth &&
                        journal.height == imageBounds.outHeight,
                )
                check(
                    journal.original.provenance == PartialPageStore.OriginalProvenance.EXACT_BYTES,
                )
                check(journal.original.sha256 == sha(checkNotNull(encoded)))
                check(journal.original.length == checkNotNull(encoded).size.toLong())
                check(journal.previousOutputSha256 == journal.original.sha256)
                check(journal.outputSha256 == renderedDigest)
                val progress = OcrProgressCodec.decode(
                    journal.progressPayload,
                    journal.width,
                    journal.height,
                )
                check(progress.hasPending && progress.regions.size == counts.regions)
                check(
                    progress.regions.count { it.state == RegionState.TRANSLATED } ==
                        counts.translatedRegions,
                )
                check(
                    progress.regions.count { it.state == RegionState.OCR_PENDING } ==
                        counts.pendingRegions,
                )
                if (capturePending) {
                    val runtime = shared.captureRuntimeDiagnostics()
                    check(runtime.availability == EngineDiagnosticAvailability.AVAILABLE) {
                        "CURRENT_IDLE_NATIVE_RUNTIME_REQUIRED_FOR_CAPTURE"
                    }
                    check(journal.rawMaskLength in 1..ApplicationReaderPendingCapture.MAX_MASK_BYTES)
                    val maskFile = checkNotNull(materials.findFile(journal.rawMaskSnapshotName))
                    check(maskFile.isFile && maskFile.length() == journal.rawMaskLength.toLong())
                    val rawMask = maskFile.openInputStream().use {
                        readBounded(it, ApplicationReaderPendingCapture.MAX_MASK_BYTES)
                    }
                    val capture = try {
                        ApplicationReaderPendingCapture.retain(
                            context,
                            runId,
                            checkNotNull(encoded),
                            rawMask,
                            journal,
                            checkNotNull(runtime.snapshot),
                        )
                    } finally {
                        rawMask.fill(0)
                    }
                    instrumentation.sendStatus(
                        2,
                        Bundle().apply { putString("applicationReaderPendingCapture", capture.toString()) },
                    )
                    report.put("privatePendingCaptureRetained", true)
                        .put("privatePendingCaptureStage", "FIRST_PARTIAL_COMMITTED")
                }
                partialJournalRevision = journal.revision
                report.put("partialJournalProvenanceVerified", true)
                    .put("savedJournalGeneration", journal.generation)
                    .put("savedJournalComplete", journal.complete)
            } else {
                check(counts.pendingRegions == 0)
            }
            report.put("pageRegionCount", counts.regions)
                .put("translatedRegionCount", counts.translatedRegions)
                .put("pendingRegionCount", counts.pendingRegions)
                .put(
                    "pendingUnrecognizedLineCount",
                    details.outcome.pendingOcr?.unrecognizedLines ?: JSONObject.NULL,
                )
                .put(
                    "pendingHeldRecognizedLineCount",
                    details.outcome.pendingOcr?.heldRecognizedLines ?: JSONObject.NULL,
                )
            check(checkNotNull(tree).facts() == filesBeforeDetails) {
                "DETAIL_QUERY_MUST_BE_READ_ONLY"
            }
            renderedPixels = session.pixels(centralInterior = partialMode) { frame ->
                !frame.contentEquals(checkNotNull(originalPixels))
            }
            check(!checkNotNull(originalPixels).contentEquals(checkNotNull(renderedPixels))) {
                "VISIBLE_READER_IMAGE_MUST_CHANGE"
            }
            report.put("terminalTranslated", !partialMode).put("terminalPartial", partialMode)
                .put("firstPageOriginalExact", true)
                .put("firstPageOutputChanged", true)
                .put("firstPageCompletion", !partialMode).put("wholeChapterComplete", false)
                .put("secondPageExactAndUntranslated", true)
                .put("readOnlyDetailsAvailable", true).put("readerReloadObserved", true)
                .put("visibleReaderPixelsChanged", true)
                .put("applicationDefaultPageFactoryVerified", true)
                .put("nativeDefaultOwnersVerified", true)
            requireQueuesEmpty(manager, downloads)
            session.closeGuarded()
            report.put("firstReaderClosed", true)
            requirePendingDeleteEmpty(context, downloads)
            secondSession = ReaderSession(
                context,
                createdManga.id,
                createdChapter.id,
                checkNotNull(tree),
                downloads,
            )
            checkNotNull(secondSession).open()
            report.put("reopenedReaderOpenObserved", true)
            val reopened = checkNotNull(secondSession)
            reopened.requireDefaultOwners(
                app,
                shared,
                prefs,
                statistics,
                builtin,
                requireFactoryUsed = false,
            )
            check(
                reopened.page().uri == checkNotNull(tree).first.uri &&
                    sha(readImage(context, checkNotNull(tree).first.uri)) == renderedDigest,
            )
            check(
                translator.isPageTranslated(dir, firstName) == !partialMode &&
                    !translator.isChapterTranslated(dir),
            )
            check(translator.hasDisplayableTranslation(dir, firstName))
            check(
                readImage(
                    context,
                    checkNotNull(tree).second.uri,
                ).contentEquals(checkNotNull(encoded)),
            )
            if (partialMode) {
                val beforeReopenedDetails = checkNotNull(tree).facts()
                val reopenedDetails = checkNotNull(
                    translator.getPageProcessingDetails(dir, firstName),
                )
                check(reopenedDetails == details)
                val materials = checkNotNull(dir.findFile(".yakuyomi"))
                val store = PartialPageStore.forUniFile(context, dir, materials)
                val journal = checkNotNull(store.load(firstName, recover = false))
                check(journal.revision == partialJournalRevision && !journal.complete)
                check(journal.generation == report.getLong("savedJournalGeneration"))
                check(journal.outputSha256 == renderedDigest)
                check(checkNotNull(tree).facts() == beforeReopenedDetails)
            }
            report.put("reopenedStoredBytesAndMetadataVerified", true)
            val reopenedPixels = reopened.pixels(centralInterior = partialMode) { frame ->
                val expected = checkNotNull(renderedPixels)
                val sameSize = frame.size == expected.size
                report.put("reopenedVisualSampleWidth", reopened.sampleWidth)
                    .put("reopenedVisualSampleHeight", reopened.sampleHeight)
                    .put("reopenedVisualSampleSizeMatches", sameSize)
                    .put(
                        "reopenedImageDimensionsMatch",
                        reopened.imageWidth == session.imageWidth &&
                            reopened.imageHeight == session.imageHeight,
                    )
                val mismatch = if (sameSize) {
                    frame.indices.count { frame[it] != expected[it] }
                } else {
                    null
                }
                report.put("reopenedVisualPixelMismatchCount", mismatch ?: JSONObject.NULL)
                sameSize && mismatch == 0
            }
            try {
                check(reopenedPixels.contentEquals(checkNotNull(renderedPixels))) {
                    "REOPENED_READER_MUST_DISPLAY_COMMITTED_IMAGE"
                }
            } finally {
                reopenedPixels.fill(0)
            }
            checkNotNull(native).requireStillWarm(shared)
            report.put("readerReopened", true).put("reopenedCommittedImageVerified", true)
                .put("sameWarmEngineAcrossReaders", true)
                .put("noAdditionalMenuRetryRequested", true)

            if (retryPending) {
                waitFor(10_000) { reopened.pendingPartialStateObserved() }
                report.put("retryReopenedPendingStateObserved", true)
                val pendingIndicatorVisible = reopened.renderedPendingIndicator(report)
                report.put("retryRenderedPendingIndicatorVerified", pendingIndicatorVisible)
                val materials = checkNotNull(dir.findFile(".yakuyomi"))
                val store = PartialPageStore.forUniFile(context, dir, materials)
                val beforeRetry = checkNotNull(store.load(firstName, recover = false))
                check(!beforeRetry.complete)
                val beforeProgress = OcrProgressCodec.decode(
                    beforeRetry.progressPayload,
                    beforeRetry.width,
                    beforeRetry.height,
                )
                check(beforeProgress.hasPending)
                val succeeded = beforeProgress.regions
                    .filter { it.state == RegionState.TRANSLATED }
                    .associate { it.id to succeededRegionSignature(it) }
                check(succeeded.isNotEmpty())
                val previousVersion = reopened.selectedManualRequestVersion() ?: 0L
                val retryPage = reopened.page()
                val retryReload = retryPage.reloadFlow.value
                var retryStartedNanos: Long? = null
                reopened.longPress()
                checkOnlineReaderAction(
                    context.packageName,
                    context.stringResource(MR.strings.reader_translate_this_page),
                    context.stringResource(MR.strings.reader_stop_page_translate),
                    click = true,
                    beforeClick = {
                        check(preferences(context) == originalPreferences)
                        requirePendingDeleteEmpty(context, downloads)
                        checkNotNull(factory).verify()
                        checkNotNull(native).requireStillWarm(shared)
                        retryStartedNanos = SystemClock.elapsedRealtimeNanos()
                    },
                )
                report.put("noAdditionalMenuRetryRequested", false)
                    .put("retryRealLongPressObserved", true).put("retryMenuInvocations", 1)
                var retryVersion: Long? = null
                waitFor(10_000) {
                    retryVersion = reopened.selectedManualRequestVersion()
                    retryVersion?.let { it > previousVersion } == true
                }
                val retryRequest = checkNotNull(retryVersion)
                report.put("retryManualVersionAdvanced", true)
                var retriedResult: PageTranslator.SinglePageResult? = null
                waitFor(420_000) {
                    val terminal = reopened.controller().progress.value
                    if (terminal == null || terminal.page !== retryPage ||
                        terminal.retryVersion != retryRequest
                    ) {
                        false
                    } else if (terminal.stage == OnlineTranslatedPageLoader.Stage.FINISHED ||
                        terminal.stage == OnlineTranslatedPageLoader.Stage.FAILED
                    ) {
                        if (!report.has("retryToTerminalElapsedMs")) {
                            report.put(
                                "retryToTerminalElapsedMs",
                                (
                                    SystemClock.elapsedRealtimeNanos() -
                                        checkNotNull(retryStartedNanos)
                                    ) / 1_000_000.0,
                            )
                        }
                        report.put("retryTerminalStage", terminal.stage.name)
                            .put("retryActualPageResult", terminal.result?.name ?: "NONE")
                        check(
                            terminal.stage == OnlineTranslatedPageLoader.Stage.FINISHED &&
                                terminal.result in setOf(
                                    PageTranslator.SinglePageResult.PARTIAL,
                                    PageTranslator.SinglePageResult.TRANSLATED,
                                ) &&
                                terminal.failureCode == null,
                        ) {
                            "UNEXPECTED_READER_RETRY_TERMINAL_" + terminal.stage.name + "_" +
                                (terminal.result?.name ?: "NONE")
                        }
                        retriedResult = terminal.result
                        retryPage.status == Page.State.Ready &&
                            retryPage.reloadFlow.value > retryReload
                    } else {
                        false
                    }
                }
                reopened.requireSelection()
                reopened.requireDefaultOwners(app, shared, prefs, statistics, builtin)
                checkNotNull(native).requireStillWarm(shared)
                val afterRetry = checkNotNull(
                    store.load(
                        firstName,
                        expectedOriginal = beforeRetry.original,
                        recover = false,
                    ),
                )
                val afterProgress = OcrProgressCodec.decode(
                    afterRetry.progressPayload,
                    afterRetry.width,
                    afterRetry.height,
                )
                check(
                    afterRetry.width == beforeRetry.width &&
                        afterRetry.height == beforeRetry.height,
                )
                check(afterRetry.original == beforeRetry.original)
                check(afterRetry.safeContextPayload == beforeRetry.safeContextPayload)
                check(
                    afterRetry.rawMaskSha256 == beforeRetry.rawMaskSha256 &&
                        afterRetry.rawMaskLength == beforeRetry.rawMaskLength,
                )
                check(afterProgress.regions.size == beforeProgress.regions.size)
                check(
                    succeeded.all { (id, signature) ->
                        afterProgress.regions.getOrNull(id)?.let {
                            succeededRegionSignature(it) == signature
                        } == true
                    },
                ) { "PRIOR_TRANSLATED_REGIONS_MUST_REMAIN_EXACT" }
                val revisionAdvanced = afterRetry.revision != beforeRetry.revision
                if (revisionAdvanced) {
                    check(afterRetry.baseRevision == beforeRetry.revision)
                    check(afterRetry.generation == beforeRetry.generation + 1L)
                } else {
                    // Unchanged OCR may return PARTIAL without committing a new generation.
                    check(afterRetry == beforeRetry)
                }
                val complete = retriedResult == PageTranslator.SinglePageResult.TRANSLATED
                check(afterRetry.complete == complete && afterProgress.hasPending == !complete)
                check(translator.isPageTranslated(dir, firstName) == complete)
                check(!translator.isChapterTranslated(dir))
                check(translator.hasDisplayableTranslation(dir, firstName))
                check(!translator.isPageTranslated(dir, checkNotNull(tree).second.name!!))
                check(
                    readImage(context, checkNotNull(tree).second.uri)
                        .contentEquals(checkNotNull(encoded)),
                )
                val retryOriginal = checkNotNull(translator.originalForPreview(dir, firstName))
                check(readImage(context, retryOriginal.uri).contentEquals(checkNotNull(encoded)))
                check(
                    sha(readImage(context, checkNotNull(tree).first.uri)) ==
                        afterRetry.outputSha256,
                )
                val beforeRetryDetails = checkNotNull(tree).facts()
                val retryDetails = checkNotNull(translator.getPageProcessingDetails(dir, firstName))
                check(
                    retryDetails.outcome.reason == if (complete) {
                        PageProcessingReason.TRANSLATED
                    } else {
                        PageProcessingReason.PARTIAL
                    },
                )
                val retryCounts = checkNotNull(retryDetails.outcome.counts)
                val translatedAfter = afterProgress.regions
                    .count { it.state == RegionState.TRANSLATED }
                val pendingAfter = afterProgress.regions
                    .count { it.state == RegionState.OCR_PENDING }
                check(
                    retryCounts.translatedRegions == translatedAfter &&
                        retryCounts.pendingRegions == pendingAfter &&
                        retryCounts.regions == afterProgress.regions.size,
                )
                check(translatedAfter >= succeeded.size && pendingAfter <= counts.pendingRegions)
                check(checkNotNull(tree).facts() == beforeRetryDetails)
                report.put("retryPriorSucceededRegionsPreserved", true)
                    .put("retryOriginalAndMaskPreserved", true)
                    .put("retrySecondPageExactAndUntranslated", true)
                    .put("retryReaderReloadObserved", true)
                    .put("retryDefaultOwnersAndWarmEngineVerified", true)
                    .put("retryReadOnlyProgressVerified", true)
                    .put("retryTranslatedRegionCount", translatedAfter)
                    .put("retryPendingRegionCount", pendingAfter)
                    .put("retryPriorSucceededRegionCount", succeeded.size)
                    .put("retryPageCompletion", complete)
                    .put("retryJournalRevisionAdvanced", revisionAdvanced)
                    .put("retrySavedJournalGeneration", afterRetry.generation)
                    .put(
                        "retryDisplayBytesChanged",
                        afterRetry.outputSha256 != beforeRetry.outputSha256,
                    )
                check(pendingIndicatorVisible) { "REOPENED_PENDING_INDICATOR_MUST_BE_VISIBLE" }
            }
            if (automaticRelease) {
                report.put("automaticReaderReleaseObservationAttempted", true)
                observeAutomaticReaderRelease(
                    context,
                    reopened,
                    shared,
                    checkNotNull(native),
                    checkNotNull(serviceJob),
                    checkNotNull(tree),
                    manager,
                    downloads,
                    report,
                )
            }
        } catch (error: Throwable) {
            failure = error
        } finally {
            withContext(NonCancellable) {
                val readersClosed = cleanup {
                    secondSession?.closeGuarded()
                    firstSession?.closeGuarded()
                    report.put("ownedReaderActivitiesAndJobsClosed", true)
                        .put("pendingDeletionEmptyBeforeEveryReaderClose", true)
                }
                var released = service == null ||
                    (automaticRelease && report.optBoolean("automaticReaderReleaseProven"))
                if (readersClosed && service != null && !released) {
                    cleanup {
                        val shared = checkNotNull(service)
                        requireQueuesEmpty(manager, downloads)
                        check(TranslationBusy.active.value == 0 && inFlight(shared) == 0)
                        report.put("publicShutdownCleanupCalls", 1)
                        if (automaticRelease) report.put("publicShutdownFailureCleanupCalls", 1)
                        withTimeout(60_000) { shared.shutdown() }
                        check(
                            !shared.warm.value && !shared.loading.value &&
                                field(shared, "engine") == null && inFlight(shared) == 0,
                        )
                        native?.requireClosed()
                        check(checkNotNull(serviceJob).isActive)
                        released = true
                        report.put("nativeOwnersClosed", native != null)
                            .put("ownedLlmTransportQuiescent", native != null)
                            .put("applicationServiceScopeStillActive", true)
                    }
                }
                val protections = cleanup {
                    if (ledger != null) {
                        requirePendingDeleteEmpty(context, downloads)
                        requireQueuesEmpty(manager, downloads)
                    }
                    originalPreferences?.let { check(preferences(context) == it) }
                    originalStatistics?.let { check(statistics.allDays() == it) }
                    originalGrants?.let { check(grants(context) == it) }
                    originalModels?.let { check(modelMetadata(context) == it) }
                    originalWork?.let { check(workSnapshot(context) == it) }
                    factory?.verify()
                    source?.let {
                        check(
                            Injekt.get<SourceManager>().get(HitomiSource.ID) === it &&
                                it.client === sourceClient,
                        )
                    }
                    report.put("ordinaryPreferenceValuesUnchanged", true)
                        .put("translationStatisticsUnchanged", true)
                        .put("persistedUriGrantsUnchanged", true)
                        .put("modelMetadataUnchanged", true)
                        .put("sharedQueuesAndWorkUnchanged", true)
                        .put("defaultFactoriesAndSourceUnchanged", true)
                }
                // Admission may fail before ownership; keep lazy managers untouched.
                var ownRemoved = ledger == null &&
                    tree == null && ownedManga == null && ownedChapter == null
                if (ledger != null && readersClosed && released && protections) {
                    cleanup {
                        tree?.requireCleanupAdmission()
                        rowSnapshot?.verify(ownedManga?.id)
                        ownedChapter?.let { chapter ->
                            val current = checkNotNull(chapters.getChapterById(chapter.id))
                            check(
                                current.mangaId == ownedManga?.id && current.url == chapter.url &&
                                    !current.read && current.lastPageRead == 0L,
                            )
                            check(
                                chapter.id !in manager.translatedIds.value &&
                                    chapter.id !in manager.nightDoneIds.value,
                            )
                            chapters.removeChaptersWithIds(listOf(chapter.id))
                        }
                        ownedManga?.let { manga ->
                            val current = mangas.getMangaById(manga.id)
                            check(
                                current.source == HitomiSource.ID && current.url == manga.url &&
                                    current.title == manga.title && !current.favorite,
                            )
                            val count = Injekt.get<SqlDriver>().execute(
                                null,
                                "DELETE FROM mangas WHERE _id = ? AND source = ? AND url = ?" +
                                    " AND title = ? AND favorite = 0",
                                4,
                            ) {
                                bindLong(0, manga.id)
                                bindLong(1, HitomiSource.ID)
                                bindString(2, manga.url)
                                bindString(3, manga.title)
                            }.await()
                            check(count == 1L)
                            Injekt.get<SqlDriver>().notifyListeners("mangas", "chapters", "history")
                            Injekt.get<TranslationCache>().invalidate(manga.id)
                        }
                        rowSnapshot?.verify(null)
                        tree?.remove()
                        originalPreferences?.let { check(preferences(context) == it) }
                        originalStatistics?.let { check(statistics.allDays() == it) }
                        originalGrants?.let { check(grants(context) == it) }
                        originalModels?.let { check(modelMetadata(context) == it) }
                        originalWork?.let { check(workSnapshot(context) == it) }
                        requirePendingDeleteEmpty(context, downloads)
                        requireQueuesEmpty(manager, downloads)
                        checkNotNull(factory).verify()
                        ledger?.remove()
                        ownRemoved = true
                        report.put("ownedRowsHistoryAndFilesRemoved", true)
                            .put("otherDatabaseLogicalRowsUnchanged", true)
                    }
                }
                if (!ownRemoved) report.put("ownedStateRetainedForRecovery", ledger != null)
                cleanup {
                    if (readersClosed && released) {
                        requireBackgroundAndNoActivity()
                        NativeDiagnosticIdleGuard.requireIdle(context)
                        report.put("idleAfterPassed", true)
                    }
                }
                encoded?.fill(0)
                originalPixels?.fill(0)
                renderedPixels?.fill(0)
                report.put(
                    "passed",
                    failure == null &&
                        ownRemoved &&
                        report.optBoolean("readerReopened") &&
                        report.optBoolean("nativeOwnersClosed") && report.optBoolean("idleAfterPassed") &&
                        (
                            !automaticRelease ||
                                (
                                    report.optBoolean("automaticReaderReleaseProven") &&
                                        report.optInt("publicShutdownCleanupCalls") == 0 &&
                                        report.optInt("publicShutdownFailureCleanupCalls") == 0
                                    )
                            ),
                )
                if (!report.optBoolean("passed") && failure == null) {
                    failure = AssertionError("READER_TERMINAL_OR_CLEANUP_REQUIREMENTS_INCOMPLETE")
                }
                failure?.let { report.put("failureClass", it.javaClass.simpleName) }
                emit(report, "complete", ledger)
            }
        }
        failure?.let { throw it }
    }

    private suspend fun observeAutomaticReaderRelease(
        context: Context,
        session: ReaderSession,
        shared: TranslationEngineService,
        native: NativeOwners,
        serviceJob: Job,
        tree: OwnedDownload,
        manager: TranslationManager,
        downloads: DownloadManager,
        report: JSONObject,
    ) = coroutineScope {
        awaitStartupSettled(shared)
        requireQueuesEmpty(manager, downloads)
        native.requireStillWarm(shared)
        BackgroundTimer.requireForegroundAndIdle(shared)
        val storedFiles = tree.facts()
        check(serviceJob.isActive && Injekt.get<TranslationEngineService>() === shared)
        val finishRequested = CompletableDeferred<Unit>()
        var capturedTicket: BackgroundTimer? = null
        val warmProbe = async(start = CoroutineStart.UNDISPATCHED) {
            finishRequested.await()
            val ticket = BackgroundTimer.capture(shared).also { capturedTicket = it }
            val shortStarted = SystemClock.uptimeMillis()
            report.put("backgroundTimerCapturedElapsedRealtimeNanos", SystemClock.elapsedRealtimeNanos())
            delay(30_000)
            val shortUptime = SystemClock.uptimeMillis() - shortStarted
            check(shortUptime >= 30_000)
            ticket.requireUnchangedAndActive()
            native.requireStillWarm(shared)
            report.put("shortBackgroundWarmUptimeMs", shortUptime)
                .put("shortBackgroundWarmPassed", true)
                .put("backgroundWarmProbeFinishedElapsedRealtimeNanos", SystemClock.elapsedRealtimeNanos())
            ticket
        }
        try {
            session.finishFromReaderAndJoin(report) { check(finishRequested.complete(Unit)) }
            requireBackgroundAndNoActivity()
            check(report.getBoolean("actualProcessOnStopAfterReaderFinish"))
            val ticket = warmProbe.await()
            withTimeout(90_000) {
                check(ticket.normalCompletion.await()) {
                    "CAPTURED_READER_BACKGROUND_TIMER_MUST_COMPLETE_NORMALLY"
                }
                while (shared.warm.value || field(shared, "engine") != null) delay(25)
                // Detachment precedes close; wait for the production native-close mutex.
                (field(shared, "mutex") as Mutex).withLock { Unit }
                native.requireClosed()
            }
            ticket.requireExactlyOneConsume()
            requireQueuesEmpty(manager, downloads)
            requirePendingDeleteEmpty(context, downloads)
            requireBackgroundAndNoActivity()
            check(
                !shared.warm.value && !shared.loading.value && field(shared, "engine") == null &&
                    inFlight(shared) == 0 && serviceJob.isActive &&
                    Injekt.get<TranslationEngineService>() === shared,
            )
            check(tree.facts() == storedFiles) { "READER_EXIT_MUST_PRESERVE_STORED_PAGE_MATERIALS" }
            val exitElapsedMs = (
                SystemClock.elapsedRealtimeNanos() -
                    report.getLong("lastReaderFinishRequestedElapsedRealtimeNanos")
                ) / 1_000_000.0
            report.put("lastReaderFinishToOwnersClosedMs", exitElapsedMs)
                .put("automaticReaderReleaseProven", true)
                .put("automaticReleaseAwaitedAndNativeOwnersClosed", true)
                .put("nativeOwnersClosed", true).put("ownedLlmTransportQuiescent", true)
                .put("applicationServiceScopeStillActive", true)
                .put("capturedBackgroundTimerCompletedNormally", true)
                .put("capturedBackgroundTimerConsumedExactlyOnce", true)
                .put("backgroundReasonFingerprintVerified", true)
                .put("backgroundReasonFingerprint", "NORMAL_CAPTURED_BACKGROUND_TIMER_THEN_ONE_CONSUME")
                .put("releaseReasonEnumDirectlyObserved", false)
                .put("expectedProductionTimerReason", "BACKGROUND")
                .put("productionBackgroundGraceMs", 60_000)
                .put("timerOriginOnlyOnStopClaimed", false)
                .put("storedFilesUnchangedAcrossAutomaticRelease", true)
                .put("nativeCloseMutexBarrierPassed", true)
        } finally {
            withContext(NonCancellable) {
                warmProbe.cancelAndJoin()
                capturedTicket?.disposeObserver()
                finishRequested.cancel()
            }
        }
        Unit
    }

    @Test(timeout = 180_000)
    fun retainedBeforeStorageMutationFixtureIsRecoveredWithoutUserDataChanges(): Unit =
        runBlocking {
            val context = InstrumentationRegistry.getInstrumentation().targetContext
            val arguments = InstrumentationRegistry.getArguments()
            check(context.packageName == AUDIT && Process.is64Bit())
            check(arguments.getString("applicationReaderRecovery") == "true")
            check(arguments.getString("applicationReaderRecoveryBeforeStorageMutation") == "true")
            val failedRunId = arguments.getString("applicationReaderRecoveryFailedRunId").orEmpty()
            check(failedRunId.length == 36)
            check(
                runCatching { UUID.fromString(failedRunId).toString() }.getOrNull() == failedRunId,
            )
            val expectedSha = arguments.getString("applicationReaderRecoveryLedgerSha256").orEmpty()
            check(expectedSha.matches(Regex("[a-f0-9]{64}")))
            val report = JSONObject().put("schemaVersion", 1).put("phase", "complete")
                .put("passed", false).put("originalWorkflowPassed", false)
                .put("sourceCalls", 0).put("translationCalls", 0).put("nativeInferenceCalls", 0)
                .put("activityLaunches", 0).put("storageProviderCalls", 0)
                .put("userPreferenceWritesByTest", 0).put("privateDiReplacements", 0)
                .put("applicationScopeCancelled", false)
                .put("idsUrisTextOrHashesExported", false)
                .put("ownedMangaRowsRemoved", 0).put("ownedChapterRowsRemoved", 0)
                .put("privateLedgerFilesRemoved", 0).put("privateLedgerDirectoriesRemoved", 0)
            var failure: Throwable? = null
            var retained: RecoveryLedger? = null
            try {
                requireCachedIdle(context)
                requireBackgroundAndNoActivity()
                val beforePreferences = preferences(context)
                val statistics = Injekt.get<TranslationStatsStore>()
                val beforeStatistics = statistics.allDays()
                val beforeGrants = grants(context)
                val beforeModels = modelMetadata(context)
                val beforeWork = workSnapshot(context)
                val factories = FactoryWitness()
                retained = RecoveryLedger(context, failedRunId, expectedSha)
                val ledger = checkNotNull(retained)
                val payload = ledger.payload
                val mangaId = payload.getLong("ownedMangaId")
                val chapterId = payload.getLong("ownedChapterId")
                val mangaUrl = "/application-reader/" + failedRunId
                val chapterUrl = "/application-reader-chapter/" + failedRunId
                val title = "Application reader " + failedRunId
                val mangas = Injekt.get<MangaRepository>()
                val chapters = Injekt.get<ChapterRepository>()
                val categories = Injekt.get<CategoryRepository>()
                val database = Injekt.get<Database>()
                val manga = mangas.getMangaById(mangaId)
                check(manga.id == mangaId && manga.source == HitomiSource.ID)
                check(manga.url == mangaUrl && manga.title == title && !manga.favorite)
                check(mangas.getMangaByUrlAndSourceId(mangaUrl, HitomiSource.ID)?.id == mangaId)
                val chapter = checkNotNull(chapters.getChapterById(chapterId))
                check(chapter.id == chapterId && chapter.mangaId == mangaId)
                check(chapter.url == chapterUrl && chapter.name == "Owned first-page reader")
                check(!chapter.read && chapter.lastPageRead == 0L && !chapter.bookmark)
                check(chapters.getChapterByMangaId(mangaId).map { it.id } == listOf(chapterId))
                check(database.historyQueries.getHistoryByMangaId(mangaId).awaitAsList().isEmpty())
                check(categories.getCategoriesByMangaId(mangaId).isEmpty())
                val otherRows = Rows.capture(excludingMangaId = mangaId)
                otherRows.verify(mangaId)
                ledger.requireUnchanged()
                report.put("beforeStorageMutationLedgerVerified", true)
                    .put("exactOwnedMangaAndChapterVerified", true)
                    .put("ownHistoryAndCategoryLinksAbsent", true)
                requireCachedIdle(context)
                requireBackgroundAndNoActivity()
                check(preferences(context) == beforePreferences)
                check(statistics.allDays() == beforeStatistics && grants(context) == beforeGrants)
                check(modelMetadata(context) == beforeModels && workSnapshot(context) == beforeWork)
                factories.verify()
                check(mangas.getMangaById(mangaId) == manga)
                check(chapters.getChapterById(chapterId) == chapter)
                ledger.requireUnchanged()
                chapters.removeChaptersWithIds(listOf(chapterId))
                check(chapters.getChapterById(chapterId) == null)
                report.put("ownedChapterRowsRemoved", 1)
                val driver = Injekt.get<SqlDriver>()
                val count = driver.execute(
                    null,
                    "DELETE FROM mangas WHERE _id = ? AND source = ? AND url = ?" +
                        " AND title = ? AND favorite = 0",
                    4,
                ) {
                    bindLong(0, mangaId)
                    bindLong(1, HitomiSource.ID)
                    bindString(2, mangaUrl)
                    bindString(3, title)
                }.await()
                check(count == 1L)
                driver.notifyListeners("mangas", "chapters", "history")
                check(mangas.getMangaByUrlAndSourceId(mangaUrl, HitomiSource.ID) == null)
                report.put("ownedMangaRowsRemoved", 1)
                otherRows.verify(null)
                check(preferences(context) == beforePreferences)
                check(statistics.allDays() == beforeStatistics && grants(context) == beforeGrants)
                check(modelMetadata(context) == beforeModels && workSnapshot(context) == beforeWork)
                factories.verify()
                requireCachedIdle(context)
                requireBackgroundAndNoActivity()
                ledger.requireUnchanged()
                report.put("otherDatabaseLogicalRowsUnchanged", true)
                    .put("ordinaryPreferenceValuesUnchanged", true)
                    .put("translationStatisticsUnchanged", true)
                    .put("persistedUriGrantsUnchanged", true).put("modelMetadataUnchanged", true)
                    .put("sharedQueuesAndWorkUnchanged", true)
                    .put("defaultFactoriesUnchanged", true)
                ledger.remove()
                report.put("privateLedgerFilesRemoved", 1)
                    .put("privateLedgerDirectoriesRemoved", 1)
                requireCachedIdle(context)
                requireBackgroundAndNoActivity()
                report.put("idleAfterPassed", true).put("passed", true)
            } catch (error: Throwable) {
                failure = error
            } finally {
                retained?.clear()
                failure?.let { report.put("failureClass", it.javaClass.simpleName) }
                try {
                    emitOnlineReaderFlow("applicationReaderRecovery", report)
                } catch (error: Throwable) {
                    failure = retainFailure(failure, error)
                }
            }
            failure?.let { throw it }
            check(report.optBoolean("passed")) { "RECOVERY_REQUIREMENTS_INCOMPLETE" }
        }

    private class RecoveryLedger(context: Context, runId: String, expectedSha: String) {
        private val cache = context.cacheDir.canonicalFile
        private val root = File(cache, "application-reader-" + runId)
        private val file = File(root, "owned.json")
        private val rootIdentity: List<Long>
        private val fileIdentity: List<Long>
        private val parentGid: Int
        private val body: ByteArray
        private val expected = expectedSha
        val payload: JSONObject
        init {
            check(root.parentFile == cache && root.canonicalFile == root)
            val parentFacts = Os.lstat(cache.path)
            check(OsConstants.S_ISDIR(parentFacts.st_mode) && parentFacts.st_uid == Process.myUid())
            parentGid = parentFacts.st_gid
            rootIdentity = identity(root)
            fileIdentity = identity(file)
            requireShape()
            body = file.inputStream().use { readBounded(it, 32 * 1024) }
            check(sha(body) == expected)
            payload = JSONObject(body.toString(Charsets.UTF_8))
            val keys = setOf(
                "schemaVersion",
                "runId",
                "sourceId",
                "ownedMangaId",
                "ownedMangaUrl",
                "ownedChapterId",
                "ownedChapterUrl",
            )
            check(payload.keys().asSequence().toSet() == keys && payload.length() == 7)
            check(payload.get("schemaVersion") == 1 && payload.get("runId") == runId)
            for (key in listOf("sourceId", "ownedMangaId", "ownedChapterId")) {
                check(payload.get(key) is Int || payload.get(key) is Long)
            }
            check(payload.getLong("sourceId") == HitomiSource.ID)
            check(payload.getLong("ownedMangaId") > 0 && payload.getLong("ownedChapterId") > 0)
            check(payload.get("ownedMangaUrl") == "/application-reader/" + runId)
            check(payload.get("ownedChapterUrl") == "/application-reader-chapter/" + runId)
            requireUnchanged()
        }
        private fun identity(target: File): List<Long> = Os.lstat(target.path).let {
            val common = listOf(
                it.st_dev,
                it.st_ino,
                it.st_uid.toLong(),
                it.st_gid.toLong(),
                it.st_mode.toLong(),
                it.st_nlink,
            )
            if (OsConstants.S_ISREG(it.st_mode)) {
                common + listOf(it.st_size, it.st_mtime)
            } else {
                common
            }
        }
        private fun requireRoot() {
            check(root.parentFile == cache && root.canonicalFile == root)
            val facts = Os.lstat(root.path)
            check(OsConstants.S_ISDIR(facts.st_mode) && (facts.st_mode and 0xfff) == 0x1c0)
            val parentFacts = Os.lstat(cache.path)
            check(parentFacts.st_uid == Process.myUid() && parentFacts.st_gid == parentGid)
            check(facts.st_uid == Process.myUid() && facts.st_gid == parentGid)
            check(identity(root) == rootIdentity)
        }
        private fun requireShape() {
            requireRoot()
            check(root.listFiles()?.toList() == listOf(file))
            check(file.parentFile == root && file.canonicalFile == file)
            val facts = Os.lstat(file.path)
            check(OsConstants.S_ISREG(facts.st_mode) && (facts.st_mode and 0xfff) == 0x180)
            check(facts.st_uid == Process.myUid() && facts.st_gid == Os.getgid())
            check(facts.st_nlink == 1L && facts.st_size in 1..32768)
            check(identity(file) == fileIdentity)
        }
        fun requireUnchanged() {
            requireShape()
            val current = file.inputStream().use { readBounded(it, 32 * 1024) }
            try {
                check(current.contentEquals(body) && sha(current) == expected)
                requireShape()
            } finally {
                current.fill(0)
            }
        }
        fun remove() {
            requireUnchanged()
            check(file.delete())
            requireRoot()
            check(root.listFiles()?.isEmpty() == true && root.delete())
            check(!root.exists())
        }
        fun clear() {
            body.fill(0)
        }
    }

    private class ReaderSession(
        private val context: Context,
        private val mangaId: Long,
        private val chapterId: Long,
        private val tree: OwnedDownload,
        private val downloads: DownloadManager,
    ) {
        private var scenario: ActivityScenario<ReaderActivity>? = null
        private var activity: ReaderActivity? = null
        private var activityJob: Job? = null
        private var viewModelJob: Job? = null
        private var closed = false
        private var controllerJob: Job? = null
        private var selected: ReaderPage? = null
        private var launchAttempted = false
        var sampleWidth = 0
            private set
        var sampleHeight = 0
            private set
        var viewportWidth = 0
            private set
        var viewportHeight = 0
            private set
        var imageWidth = 0
            private set
        var imageHeight = 0
            private set
        suspend fun open() {
            requirePendingDeleteEmpty(context, downloads)
            requireNoActivity()
            launchAttempted = true
            scenario = ActivityScenario.launch<ReaderActivity>(
                ReaderActivity.newIntent(context, mangaId, chapterId),
            )
            checkNotNull(scenario).onActivity {
                activity = it
                activityJob = checkNotNull(it.lifecycleScope.coroutineContext[Job])
                viewModelJob = checkNotNull(it.viewModel.viewModelScope.coroutineContext[Job])
                it.hideMenu()
            }
            waitFor(60_000) {
                val current = checkNotNull(activity).viewModel.state.value
                current.initError == null &&
                    current.currentPage == 1 &&
                    current.viewerChapters?.currChapter?.let {
                        it.chapter.id == chapterId &&
                            it.pageLoader is DownloadPageLoader &&
                            it.pages?.size == 2 &&
                            it.pages!![0].status == Page.State.Ready &&
                            it.pages!![0].uri == tree.first.uri
                    } == true
            }
            val chapter = checkNotNull(
                checkNotNull(activity).viewModel.state.value.viewerChapters,
            ).currChapter
            selected = checkNotNull(chapter.pages)[0]
            check(checkNotNull(chapter.pages)[1].uri == tree.second.uri)
            val controller = controller()
            controllerJob = checkNotNull(
                (field(controller, "scope") as CoroutineScope).coroutineContext[Job],
            )
            requireSelection()
            awaitVisible()
        }
        fun page(): ReaderPage = checkNotNull(selected)
        fun controller(): SelectedPageTranslationController =
            checkNotNull(
                (page().chapter.pageLoader as DownloadPageLoader).selectedTranslationController,
            )

        @Suppress("DEPRECATION")
        suspend fun renderedPendingIndicator(report: JSONObject): Boolean {
            var label = ""
            checkNotNull(scenario).onActivity {
                it.hideMenu()
                label = it.stringResource(MR.strings.translation_status_ocr_pending)
            }
            check(label.isNotEmpty() && !checkNotNull(activity).viewModel.state.value.menuVisible)
            report.put("retryPendingIndicatorAppRootObserved", false)
                .put("retryPendingIndicatorNodeBoundExceeded", false)
                .put("retryPendingIndicatorNodeCount", 0)
            val deadline = SystemClock.elapsedRealtime() + 10_000
            while (SystemClock.elapsedRealtime() < deadline) {
                requireSelection()
                var visited = 0
                var bounded = true
                fun visibleLabel(node: AccessibilityNodeInfo, depth: Int): Boolean {
                    if (++visited > 1024 || depth > 64) {
                        bounded = false
                        return false
                    }
                    if (node.packageName?.toString() == AUDIT && node.isVisibleToUser &&
                        (node.text?.toString() == label || node.contentDescription?.toString() == label)
                    ) {
                        return true
                    }
                    for (index in 0 until node.childCount) {
                        if (!bounded) return false
                        val child = node.getChild(index) ?: continue
                        try {
                            if (visibleLabel(child, depth + 1)) return true
                        } finally {
                            child.recycle()
                        }
                    }
                    return false
                }
                val root = InstrumentationRegistry.getInstrumentation().uiAutomation.rootInActiveWindow
                var found = false
                if (root != null) {
                    try {
                        if (root.packageName?.toString() == AUDIT) {
                            report.put("retryPendingIndicatorAppRootObserved", true)
                            // Compose virtual descendants are traversed like the working menu probe.
                            found = visibleLabel(root, 0) && bounded
                        }
                    } finally {
                        root.recycle()
                    }
                }
                report.put(
                    "retryPendingIndicatorNodeCount",
                    maxOf(report.getInt("retryPendingIndicatorNodeCount"), visited),
                )
                if (!bounded) report.put("retryPendingIndicatorNodeBoundExceeded", true)
                if (found) {
                    check(pendingPartialStateObserved())
                    return true
                }
                delay(100)
            }
            return false
        }
        fun pendingPartialStateObserved(): Boolean {
            val status = controller().progress.value
            return status != null &&
                checkNotNull(activity).viewModel.state.value.onlinePagePartial &&
                status.page === page() &&
                status.stage == OnlineTranslatedPageLoader.Stage.STORED_PARTIAL
        }
        fun selectedManualRequestVersion(): Long? {
            val flow = field(checkNotNull(activity).viewModel, "selectedOnlinePage") as StateFlow<*>
            val selected = flow.value ?: return null
            if (field(selected, "page") !== page()) return null
            return (field(selected, "retryVersion") as Long).takeIf { it > 0L }
        }
        fun requireSelection() {
            val state = checkNotNull(activity).viewModel.state.value
            val current = checkNotNull(state.viewerChapters) {
                "READER_VIEWER_CHAPTERS_REQUIRED"
            }.currChapter
            check(
                state.currentPage == 1 &&
                    current === page().chapter &&
                    current.chapter.id == chapterId &&
                    current.pages?.size == 2 &&
                    current.pages?.get(0) === page() &&
                    page().uri == tree.first.uri,
            ) { "READER_PAGE_SELECTION_REQUIRED" }
            check(!current.chapter.read && current.chapter.last_page_read == 0) {
                "READER_UNREAD_CHAPTER_REQUIRED"
            }
            check(field(checkNotNull(activity).viewModel, "chapterToDownload") == null) {
                "READER_NO_CHAPTER_DOWNLOAD_REQUIRED"
            }
        }
        private fun visibleRect(centralInterior: Boolean = false): Rect {
            var failure: Throwable? = null
            val rectangle = Rect()
            checkNotNull(scenario).onActivity { current ->
                try {
                    check(!current.isFinishing && !current.isDestroyed) {
                        "READER_ACTIVITY_ALIVE_REQUIRED"
                    }
                    check(current.hasWindowFocus()) { "READER_WINDOW_FOCUS_REQUIRED" }
                    requireSelection()
                    val holder = try {
                        views(current.window.decorView)
                            .filterIsInstance<PagerPageHolder>().single {
                                it.page === page() && it.isShown && it.getGlobalVisibleRect(rectangle) &&
                                    rectangle.width() >= it.width * 0.95f
                            }
                    } catch (error: Throwable) {
                        error.addSuppressed(IllegalStateException("READER_SINGLE_VISIBLE_95PCT_HOLDER_REQUIRED"))
                        throw error
                    }
                    val image = try {
                        views(holder).filterIsInstance<SubsamplingScaleImageView>().single()
                    } catch (error: Throwable) {
                        error.addSuppressed(IllegalStateException("READER_SINGLE_SSIV_REQUIRED"))
                        throw error
                    }
                    check(image.isReady) { "READER_SSIV_READY_REQUIRED" }
                    check(image.sWidth > 0 && image.sHeight > 0) { "READER_SSIV_DIMENSIONS_REQUIRED" }
                    imageWidth = image.sWidth
                    imageHeight = image.sHeight
                    if (centralInterior) {
                        val visibleImage = Rect()
                        check(image.getGlobalVisibleRect(visibleImage)) { "READER_IMAGE_VISIBLE_RECT_REQUIRED" }
                        check(visibleImage.intersect(rectangle)) { "READER_IMAGE_HOLDER_INTERSECTION_REQUIRED" }
                        viewportWidth = visibleImage.width()
                        viewportHeight = visibleImage.height()
                        val width = viewportWidth / 2
                        val height = viewportHeight / 2
                        check(width > 0 && height > 0) { "READER_CENTRAL_SAMPLE_DIMENSIONS_REQUIRED" }
                        val left = visibleImage.left + (viewportWidth - width) / 2
                        val top = visibleImage.top + (viewportHeight - height) / 2
                        rectangle.set(left, top, left + width, top + height)
                    } else {
                        viewportWidth = rectangle.width()
                        viewportHeight = rectangle.height()
                    }
                    check(
                        rectangle.width() > 0 && rectangle.height() > 0 &&
                            rectangle.width().toLong() * rectangle.height() <= 4_000_000,
                    ) { "READER_SAMPLE_RECT_CAP_REQUIRED" }
                } catch (error: Throwable) {
                    failure = error
                }
            }
            failure?.let { throw it }
            return rectangle
        }
        private suspend fun awaitVisible() {
            var lastVisibilityFailure: Throwable? = null
            try {
                withTimeout(30_000) {
                    while (true) {
                        val attempt = runCatching { visibleRect() }
                        if (attempt.isSuccess) break
                        lastVisibilityFailure = attempt.exceptionOrNull()
                        delay(50)
                    }
                }
            } catch (error: TimeoutCancellationException) {
                lastVisibilityFailure?.takeIf { it !== error }?.let(error::addSuppressed)
                throw error
            }
        }
        suspend fun pixels(
            centralInterior: Boolean = false,
            satisfies: (IntArray) -> Boolean = { true },
        ): IntArray {
            checkNotNull(scenario).onActivity { it.hideMenu() }
            awaitVisible()
            var previous: IntArray? = null
            try {
                withTimeout(20_000) {
                    while (true) {
                        val bounds = try {
                            visibleRect(centralInterior)
                        } catch (error: IllegalStateException) {
                            if (error is CancellationException) throw error
                            previous?.fill(0)
                            previous = null
                            delay(50)
                            continue
                        }
                        sampleWidth = bounds.width()
                        sampleHeight = bounds.height()
                        val screenshot = checkNotNull(
                            InstrumentationRegistry.getInstrumentation()
                                .uiAutomation.takeScreenshot(),
                        )
                        val current: IntArray
                        try {
                            check(
                                bounds.left >= 0 && bounds.top >= 0 &&
                                    bounds.right <= screenshot.width &&
                                    bounds.bottom <= screenshot.height,
                            )
                            current = IntArray(bounds.width() * bounds.height())
                            screenshot.getPixels(
                                current,
                                0,
                                bounds.width(),
                                bounds.left,
                                bounds.top,
                                bounds.width(),
                                bounds.height(),
                            )
                        } finally {
                            screenshot.recycle()
                        }
                        if (previous?.contentEquals(current) == true) {
                            val matches = try {
                                satisfies(current)
                            } catch (error: Throwable) {
                                current.fill(0)
                                throw error
                            }
                            if (matches) {
                                previous?.fill(0)
                                previous = null
                                return@withTimeout current
                            }
                        }
                        previous?.fill(0)
                        previous = current
                        delay(100)
                    }
                    error("UNREACHABLE_STABLE_READER_CAPTURE")
                }.let { return it }
            } finally {
                previous?.fill(0)
            }
        }
        suspend fun longPress() {
            awaitVisible()
            val bounds = visibleRect()
            val instrumentation = InstrumentationRegistry.getInstrumentation()
            val down = SystemClock.uptimeMillis()
            fun pointer(action: Int) {
                val event = MotionEvent.obtain(
                    down,
                    SystemClock.uptimeMillis(),
                    action,
                    bounds.exactCenterX(),
                    bounds.exactCenterY(),
                    0,
                )
                try {
                    instrumentation.sendPointerSync(event)
                } finally {
                    event.recycle()
                }
            }
            pointer(MotionEvent.ACTION_DOWN)
            try {
                delay(ViewConfiguration.getLongPressTimeout().toLong() + 150)
            } finally {
                pointer(MotionEvent.ACTION_UP)
            }
            waitFor(10_000) {
                (
                    checkNotNull(activity).viewModel.state.value.dialog as?
                        ReaderViewModel.Dialog.PageActions
                    )
                    ?.page === page()
            }
        }
        fun requireDefaultOwners(
            app: Application,
            shared: TranslationEngineService,
            prefs: TranslationPreferences,
            statistics: TranslationStatsStore,
            source: HitomiSource,
            requireFactoryUsed: Boolean = true,
        ) {
            requireSelection()
            val loader = page().chapter.pageLoader as DownloadPageLoader
            check(
                field(loader, "source") === source &&
                    field(loader, "downloadManager") === Injekt.get<DownloadManager>() &&
                    field(loader, "downloadProvider") === Injekt.get<DownloadProvider>(),
            )
            val owner = field(loader, "pageTranslator\$delegate") as Lazy<*>
            check(owner.isInitialized() || !requireFactoryUsed) {
                "ACTUAL_DOWNLOADED_PAGE_FACTORY_MUST_HAVE_BEEN_USED"
            }
            if (!owner.isInitialized()) return
            val translator = owner.value as PageTranslator
            check(
                field(translator, "context") === app &&
                    field(translator, "engineService") === shared &&
                    field(translator, "translationPreferences") === prefs &&
                    field(translator, "statsStore") === statistics,
            )
        }
        suspend fun finishFromReaderAndJoin(report: JSONObject, beforeFinish: () -> Unit) {
            check(!closed && launchAttempted && scenario != null && activity != null)
            requirePendingDeleteEmpty(context, downloads)
            requireSelection()
            val reader = checkNotNull(activity)
            check(field(reader.viewModel, "chapterToDownload") == null)
            val jobs = listOf(checkNotNull(activityJob), checkNotNull(viewModelJob), checkNotNull(controllerJob))
            check(jobs.toSet().size == 3) { "THREE_DISTINCT_LAST_READER_SCOPES_REQUIRED" }
            check(jobs.all { it.isActive }) { "LAST_READER_SCOPES_MUST_BE_ACTIVE_BEFORE_FINISH" }
            val owner = ProcessLifecycleOwner.get()
            val stops = AtomicInteger()
            val stoppedAt = AtomicLong()
            val observer = object : DefaultLifecycleObserver {
                override fun onStop(owner: LifecycleOwner) {
                    stops.incrementAndGet()
                    stoppedAt.set(SystemClock.elapsedRealtimeNanos())
                }
            }
            withContext(Dispatchers.Main.immediate) {
                check(owner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED))
                owner.lifecycle.addObserver(observer)
            }
            try {
                var requested = 0L
                checkNotNull(scenario).onActivity {
                    check(it === reader && !it.isFinishing && !it.isDestroyed)
                    requirePendingDeleteEmpty(context, downloads)
                    check(field(it.viewModel, "chapterToDownload") == null)
                    requested = SystemClock.elapsedRealtimeNanos()
                    report.put("lastReaderWasTaskRoot", it.isTaskRoot)
                        .put("lastReaderFinishRequestedElapsedRealtimeNanos", requested)
                    // The measured exit must use Reader.finish; no controller pre-stop or scenario close.
                    beforeFinish()
                    it.finish()
                    report.put("lastReaderFinishInvokedDirectly", true)
                }
                withTimeout(30_000) { jobs.forEach { it.join() } }
                waitFor(30_000) {
                    reader.isDestroyed && checkNotNull(scenario).state == Lifecycle.State.DESTROYED
                }
                check(reader.isDestroyed && checkNotNull(scenario).state == Lifecycle.State.DESTROYED)
                check(jobs.all { it.isCompleted && it.isCancelled })
                closed = true
                checkNotNull(scenario).close()
                report.put("lastReaderDestroyedWithoutScenarioClose", true)
                    .put("lastReaderActivityScopeCompleted", true)
                    .put("lastReaderViewModelScopeCompleted", true)
                    .put("lastReaderControllerScopeCompleted", true)
                    .put("lastReaderScopeJobsCompleted", jobs.size)
                    .put("lastReaderScopesDrainedElapsedRealtimeNanos", SystemClock.elapsedRealtimeNanos())
                    .put("lastReaderFinishDrainedBeforeReleaseObservation", true)
                requirePendingDeleteEmpty(context, downloads)
                withTimeout(10_000) {
                    while (!withContext(Dispatchers.Main.immediate) {
                            stops.get() >= 1 && stoppedAt.get() >= requested &&
                                !owner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
                        }
                    ) {
                        delay(25)
                    }
                }
                requireNoActivity()
                report.put("actualProcessOnStopAfterReaderFinish", true)
                    .put("processOnStopObservedElapsedRealtimeNanos", stoppedAt.get())
                    .put("lastReaderExitLeftNoApplicationActivity", true)
                    .put("backgroundForcedByHomeOrOtherActivityClose", false)
            } finally {
                withContext(NonCancellable + Dispatchers.Main.immediate) { owner.lifecycle.removeObserver(observer) }
            }
        }

        suspend fun closeGuarded() {
            if (closed) return
            check(!launchAttempted || (scenario != null && activity != null)) {
                "UNADOPTED_ACTIVITY_REQUIRES_PRIVATE_RECOVERY"
            }
            // Reader.finish drains the GLOBAL pending-deletion store;
            // never close after this guard fails.
            requirePendingDeleteEmpty(context, downloads)
            activity?.let {
                check(field(it.viewModel, "chapterToDownload") == null)
                selected?.let {
                    requireSelection()
                    withTimeout(60_000) { controller().stopAndJoin(keepSelection = false) }
                }
            }
            requirePendingDeleteEmpty(context, downloads)
            scenario?.let { if (it.state != Lifecycle.State.DESTROYED) it.close() }
            withTimeout(30_000) {
                activityJob?.join()
                viewModelJob?.join()
                controllerJob?.join()
            }
            check(activity == null || checkNotNull(activity).isDestroyed)
            requirePendingDeleteEmpty(context, downloads)
            closed = true
        }
    }

    /** This ledger is private recovery data, never a public protocol payload. */
    private class OwnedLedger(context: Context, private val runId: String) {
        private val cache = context.cacheDir.canonicalFile
        val root = File(cache, "application-reader-" + runId)
        private val payload = JSONObject()
            .put("schemaVersion", 1)
            .put("runId", runId)
            .put("sourceId", HitomiSource.ID)
        private var created = false
        fun prepare() {
            check(root.parentFile == cache && !root.exists() && root.mkdir())
            created = true
            Os.chmod(root.path, 0x1c0)
            save()
        }
        private fun save() {
            check(created && root.canonicalFile == root && root.parentFile == cache)
            val bytes = payload.toString().toByteArray(Charsets.UTF_8)
            check(bytes.size <= 32 * 1024)
            val file = AtomicFile(File(root, "owned.json"))
            val output = file.startWrite()
            try {
                output.write(bytes)
                file.finishWrite(output)
            } catch (
                error: Throwable,
            ) {
                file.failWrite(output)
                throw error
            }
            Os.chmod(File(root, "owned.json").path, 0x180)
        }
        fun manga(value: Manga) {
            payload.put("ownedMangaId", value.id)
                .put("ownedMangaUrl", value.url)
            save()
        }
        fun chapter(value: Chapter) {
            payload.put("ownedChapterId", value.id).put("ownedChapterUrl", value.url)
            save()
        }
        fun directory(source: UniFile, manga: UniFile) {
            payload.put("sourceDirectoryUri", source.uri.toString())
                .put("ownedMangaDirectoryUri", manga.uri.toString())
            save()
        }
        fun remove() {
            if (!created) {
                check(!root.exists())
                return
            }
            check(root.canonicalFile == root && root.parentFile == cache)
            val files = checkNotNull(root.listFiles()).toList()
            check(files.size == 1 && files.single().name == "owned.json")
            val file = files.single()
            val before = Os.lstat(file.path)
            check(
                OsConstants.S_ISREG(before.st_mode) &&
                    before.st_uid == Process.myUid() &&
                    before.st_nlink == 1L &&
                    before.st_size in 1..32768 && file.canonicalFile == file && file.parentFile == root,
            )
            check(file.delete() && root.listFiles()?.isEmpty() == true && root.delete())
            created = false
        }
    }

    private class OwnedDownload(
        private val provider: DownloadProvider,
        private val source: HitomiSource,
        private val manga: Manga,
        private val chapter: Chapter,
        private val ledger: OwnedLedger,
    ) {
        private var sourceDirectory: UniFile? = null
        private var mangaDirectory: UniFile? = null
        private var beforeSourceChildren: Set<String>? = null
        private var mutationAttempted = false
        lateinit var chapterDirectory: UniFile
            private set
        lateinit var first: UniFile
            private set
        lateinit var second: UniFile
            private set
        fun prepare(input: ByteArray, extension: String) {
            check(Injekt.get<StorageManager>().peekDownloadsDirectory()?.isDirectory == true)
            mutationAttempted = true
            val parent = checkNotNull(provider.findSourceDir(source)).also { check(it.isDirectory) }
            sourceDirectory = parent
            beforeSourceChildren = children(parent)
            check(parent.findFile(provider.getMangaDirName(manga.title)) == null) {
                "ABSENT_OWNED_UUID_MANGA_DIRECTORY_REQUIRED"
            }
            val root = provider.getMangaDir(manga.title, source).getOrThrow()
            mangaDirectory = root
            ledger.directory(parent, root)
            check(
                root.isDirectory && root.name == provider.getMangaDirName(manga.title) &&
                    root.uri.toString() !in checkNotNull(beforeSourceChildren),
            )
            check(
                root.listFiles()?.isEmpty() == true &&
                    children(parent) == checkNotNull(beforeSourceChildren) + root.uri.toString(),
            )
            chapterDirectory = checkNotNull(
                root.createDirectory(
                    provider.getChapterDirName(chapter.name, chapter.scanlator, chapter.url),
                ),
            )
            check(chapterDirectory.isDirectory && chapterDirectory.listFiles()?.isEmpty() == true)
            first = checkNotNull(chapterDirectory.createFile("001." + extension))
            second = checkNotNull(chapterDirectory.createFile("002." + extension))
            for (file in listOf(first, second)) {
                check(file.isFile && file.length() == 0L)
                file.openOutputStream().use { it.write(input) }
                check(
                    file.openInputStream().use {
                        readBounded(it, MAX_INPUT)
                    }.contentEquals(input),
                )
            }
            requireOwned()
        }
        private fun children(directory: UniFile): Set<String> =
            checkNotNull(directory.listFiles()).also {
                check(it.size <= 10_000)
            }.map { it.uri.toString() }.toSet()
        private fun regularRawBoundary(file: UniFile) {
            if (file.uri.scheme == "file") {
                val raw = File(checkNotNull(file.uri.path))
                check(raw.canonicalFile == raw)
                val facts = Os.lstat(raw.path)
                check(OsConstants.S_ISDIR(facts.st_mode) || OsConstants.S_ISREG(facts.st_mode))
                if (OsConstants.S_ISREG(facts.st_mode)) check(facts.st_nlink == 1L)
            }
        }
        private fun entries(): List<UniFile> {
            val root = checkNotNull(mangaDirectory)
            val pending = mutableListOf(root)
            val entries = mutableListOf<UniFile>()
            val observed = mutableSetOf<String>()
            var bytes = 0L
            while (pending.isNotEmpty()) {
                val next = pending.removeAt(pending.lastIndex)
                check(observed.add(next.uri.toString()) && entries.size + pending.size < 256)
                regularRawBoundary(next)
                check(next.isDirectory || next.isFile)
                if (next.isDirectory) {
                    pending += checkNotNull(next.listFiles())
                } else {
                    check(
                        next.length() in 0..MAX_TREE_BYTES &&
                            bytes <= MAX_TREE_BYTES - next.length(),
                    )
                    bytes += next.length()
                }
                entries += next
            }
            return entries
        }
        fun requireCleanupAdmission() {
            if (!mutationAttempted) {
                check(sourceDirectory == null && mangaDirectory == null)
                return
            }
            requireOwned()
        }
        fun requireOwned() {
            val parent = checkNotNull(sourceDirectory)
            val root = checkNotNull(mangaDirectory)
            check(
                provider.findSourceDir(source)?.uri == parent.uri &&
                    parent.findFile(provider.getMangaDirName(manga.title))?.uri == root.uri &&
                    children(parent) == checkNotNull(beforeSourceChildren) + root.uri.toString(),
            )
            check(root.name == provider.getMangaDirName(manga.title) && root.isDirectory)
            entries()
        }
        fun facts(): Map<String, List<Any>> {
            requireOwned()
            return entries().associate { file ->
                file.uri.toString() to
                    if (file.isDirectory) {
                        listOf(checkNotNull(file.name), true)
                    } else {
                        listOf(
                            checkNotNull(file.name),
                            false,
                            file.length(),
                            file.lastModified(),
                            file.openInputStream().use { sha(readBounded(it, MAX_OWN_FILE)) },
                        )
                    }
            }
        }
        fun remove() {
            if (mangaDirectory == null) return
            requireOwned()
            val proven = facts()
            val all = entries()
            for (file in all.asReversed()) {
                val expected = checkNotNull(proven[file.uri.toString()])
                regularRawBoundary(file)
                check(file.name == expected[0])
                if (file.isDirectory) {
                    check(file.listFiles()?.isEmpty() == true)
                } else {
                    check(
                        listOf(
                            checkNotNull(file.name),
                            false,
                            file.length(),
                            file.lastModified(),
                            file.openInputStream().use { sha(readBounded(it, MAX_OWN_FILE)) },
                        ) == expected,
                    )
                }
                check(file.delete()) { "ONLY_VERIFIED_OWNED_UUID_CONTENT_MAY_BE_REMOVED" }
            }
            check(children(checkNotNull(sourceDirectory)) == beforeSourceChildren)
            check(
                checkNotNull(sourceDirectory)
                    .findFile(provider.getMangaDirName(manga.title)) == null,
            )
            mangaDirectory = null
        }
    }

    private class Rows(
        private val mangas: List<Any>,
        private val chapters: Map<Long, List<Any>>,
        private val history: Map<Long, List<Any>>,
        private val categories: List<Any>,
        private val mangaCategories: Map<Long, List<Any>>,
    ) {
        suspend fun verify(ownedManga: Long?) {
            val database = Injekt.get<Database>()
            val now = database.mangasQueries.getAllManga().awaitAsList()
            check(now.filter { it._id != ownedManga } == mangas) {
                "OTHER_MANGA_LOGICAL_ROWS_MUST_REMAIN_EXACT"
            }
            val chapterRepository = Injekt.get<ChapterRepository>()
            val categoryRepository = Injekt.get<CategoryRepository>()
            check(categoryRepository.getAll() == categories)
            for (id in chapters.keys) {
                check(chapterRepository.getChapterByMangaId(id) == chapters[id])
                check(database.historyQueries.getHistoryByMangaId(id).awaitAsList() == history[id])
                check(categoryRepository.getCategoriesByMangaId(id) == mangaCategories[id])
            }
            if (ownedManga == null) check(now == mangas)
        }
        companion object {
            suspend fun capture(excludingMangaId: Long? = null): Rows {
                val database = Injekt.get<Database>()
                val allMangas = database.mangasQueries.getAllManga().awaitAsList()
                check(allMangas.size <= 10_000)
                val mangas = allMangas.filter { it._id != excludingMangaId }
                val chapters = mutableMapOf<Long, List<Any>>()
                val history = mutableMapOf<Long, List<Any>>()
                val categories = Injekt.get<CategoryRepository>()
                val relations = mutableMapOf<Long, List<Any>>()
                var rowCount = 0
                for (manga in mangas) {
                    val pages = Injekt.get<ChapterRepository>().getChapterByMangaId(manga._id)
                    val visits = database.historyQueries
                        .getHistoryByMangaId(manga._id).awaitAsList()
                    rowCount += pages.size + visits.size
                    check(rowCount <= 100_000)
                    chapters[manga._id] = pages
                    history[manga._id] = visits
                    relations[manga._id] = categories.getCategoriesByMangaId(manga._id)
                }
                return Rows(mangas, chapters, history, categories.getAll(), relations)
            }
        }
    }

    /** Borrows the production background timer and never cancels application-owned work. */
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
            ) { "READER_BACKGROUND_TIMER_REPLACEMENT_OR_PRESSURE_REJECTED" }
        }
        fun requireExactlyOneConsume() = synchronized(lock) {
            check(
                generation < Long.MAX_VALUE && field(policy, "foreground") == false &&
                    field(policy, "operations") == 0 && field(policy, "pending") == null &&
                    field(policy, "timer") == null && field(policy, "generation") == generation + 1 &&
                    timer.isCompleted && !timer.isCancelled,
            ) { "ONLY_THE_CAPTURED_READER_BACKGROUND_TIMER_MAY_CONSUME_THIS_GENERATION" }
        }
        fun disposeObserver() = completionObserver.dispose()
        companion object {
            fun requireForegroundAndIdle(service: TranslationEngineService) {
                val policy = checkNotNull(field(service, "idleRelease"))
                synchronized(checkNotNull(field(policy, "lock"))) {
                    check(
                        field(policy, "foreground") == true && field(policy, "operations") == 0 &&
                            field(policy, "pending") == null,
                    ) { "FOREGROUND_IDLE_POLICY_REQUIRED_BEFORE_MEASURED_READER_FINISH" }
                }
            }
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
            check(
                Injekt.registrar === registrar &&
                    before.all { (type, value) -> factories[type] === value },
            )
        }
    }

    companion object {
        private const val AUDIT = "app.yomitori.yakuyomi.audit"
        private const val STATUS = "applicationReaderTranslation"
        private const val MAX_INPUT = 16 * 1024 * 1024
        private const val MAX_OWN_FILE = 192 * 1024 * 1024
        private const val MAX_TREE_BYTES = 384L * 1024 * 1024

        /** Observe pinned singleton wrappers without running any factory or Lazy initializer. */
        private fun materializedSingletons(): List<Any> {
            val registrar = Injekt.registrar
            check(registrar.javaClass.name == "dev.mihon.injekt.PatchedDefaultRegister")
            val values = field(registrar, "existingValues") as ConcurrentHashMap<*, *>
            val noKey = checkNotNull(field(registrar, "NOKEY"))
            val sentinelClass = Class.forName(
                "kotlin.UNINITIALIZED_VALUE",
                false,
                registrar.javaClass.classLoader,
            )
            val sentinel = checkNotNull(sentinelClass.getDeclaredField("INSTANCE").get(null))
            return values.entries.toList().mapNotNull { (key, stored) ->
                checkNotNull(key)
                checkNotNull(stored)
                check(key.javaClass.name == "dev.mihon.injekt.PatchedDefaultRegister\$Instance")
                if (field(key, "forKey") !== noKey) {
                    stored
                } else {
                    check(stored.javaClass.name == "kotlin.SynchronizedLazyImpl")
                    val initialized = field(stored, "_value")
                    if (initialized === sentinel) null else checkNotNull(initialized)
                }
            }
        }
        private fun requireCachedIdle(context: Context) {
            NativeDiagnosticIdleGuard.requireIdle(context)
            check(
                context.getSharedPreferences(
                    "chapters_to_delete",
                    Context.MODE_PRIVATE,
                ).all.isEmpty(),
            )
            for (owner in materializedSingletons()) {
                if (owner is DownloadManager) {
                    val pending = checkNotNull(field(owner, "pendingDeleter"))
                    check(field(pending, "lastAddedEntry") == null)
                }
                if (owner is TranslationManager) {
                    synchronized(checkNotNull(field(owner, "lock"))) {
                        check((field(owner, "pendingTranslate") as Map<*, *>).isEmpty())
                        check((field(owner, "pendingNight") as Map<*, *>).isEmpty())
                    }
                }
            }
        }
        private suspend fun readOnlyStorageAdmission(context: Context) {
            check(context.packageName == AUDIT)
            // AppModule initializes these real objects; this gate never materializes a factory.
            withTimeout(20_000) {
                while (true) {
                    val values = materializedSingletons()
                    val storage = values.filterIsInstance<StorageManager>().singleOrNull()
                    val provider = values.filterIsInstance<DownloadProvider>().singleOrNull()
                    val sources = values.filterIsInstance<SourceManager>().singleOrNull()
                    if (storage != null && provider != null &&
                        sources?.isInitialized?.value == true
                    ) {
                        val base = checkNotNull(field(storage, "baseDir") as? UniFile) {
                            "EXISTING_ACTUAL_STORAGE_BASE_REQUIRED"
                        }
                        check(base.exists() && base.isDirectory)
                        val downloads = checkNotNull(storage.peekDownloadsDirectory()) {
                            "EXISTING_ACTUAL_DOWNLOADS_DIRECTORY_REQUIRED"
                        }
                        check(downloads.isDirectory)
                        check(base.findFile("downloads")?.uri == downloads.uri)
                        val source = checkNotNull(sources.get(HitomiSource.ID) as? HitomiSource)
                        // getSourceDirName formats a label only;
                        // findSourceDir would create parents.
                        val name = provider.getSourceDirName(source)
                        check(downloads.findFile(name)?.isDirectory == true) {
                            "EXISTING_ACTUAL_HITOMI_DIRECTORY_REQUIRED"
                        }
                        return@withTimeout
                    }
                    delay(25)
                }
            }
        }

        /** RAM-only exact saved geometry/text signature; never emitted or hashed into reports. */
        private fun succeededRegionSignature(region: RegionProgress): List<Any> = listOf(
            region.id, region.state, region.direction, region.angle.toRawBits(),
            region.cx.toRawBits(), region.cy.toRawBits(), region.boxW.toRawBits(),
            region.boxH.toRawBits(), region.translatedText, region.onArt,
            region.lines.map { line ->
                listOf(
                    line.score.toRawBits(),
                    line.direction,
                    line.text,
                    line.intentionallyKept,
                    line.quad.map { listOf(it.x.toRawBits(), it.y.toRawBits()) },
                )
            },
        )
        private fun field(owner: Any, name: String): Any? = owner.javaClass.getDeclaredField(name)
            .apply { isAccessible = true }.get(owner)
        private fun inFlight(service: TranslationEngineService): Int =
            (field(service, "inFlight") as AtomicInteger).get()
        private fun preferences(context: Context): Map<String, *> =
            PreferenceManager.getDefaultSharedPreferences(context).all.mapValues { (_, value) ->
                if (value is Set<*>) value.toSet() else value
            }
        private fun requirePendingDeleteEmpty(context: Context, downloads: DownloadManager) {
            check(
                context.getSharedPreferences(
                    "chapters_to_delete",
                    Context.MODE_PRIVATE,
                ).all.isEmpty(),
            ) {
                "PENDING_DELETION_STORE_MUST_REMAIN_EMPTY"
            }
            check(
                field(
                    checkNotNull(field(downloads, "pendingDeleter")),
                    "lastAddedEntry",
                ) == null,
            ) {
                "PENDING_DELETION_MEMORY_MUST_REMAIN_EMPTY"
            }
        }
        private fun requireQueuesEmpty(manager: TranslationManager, downloads: DownloadManager) {
            check(
                manager.queueState.value.isEmpty() &&
                    downloads.queueState.value.isEmpty() &&
                    !downloads.isRunning,
            )
            check(TranslationBusy.active.value == 0)
            val context = Injekt.get<Application>()
            val translation = context.getSharedPreferences(
                "active_translations",
                Context.MODE_PRIVATE,
            )
            val download = context.getSharedPreferences("active_downloads", Context.MODE_PRIVATE)
            check(
                translation.all.values.none { it is String } &&
                    download.all.values.none { it is String },
            )
            check(
                TranslationStore.decodeMarks(
                    translation.getStringSet("pending_translate", null),
                    Long.MIN_VALUE,
                ).isEmpty(),
            )
            check(
                TranslationStore.decodeMarks(
                    translation.getStringSet("pending_night", null),
                    Long.MIN_VALUE,
                ).isEmpty(),
            )
        }
        private suspend fun requireBackgroundAndNoActivity() {
            withTimeout(3_000) {
                while (ProcessLifecycleOwner.get().lifecycle.currentState
                        .isAtLeast(Lifecycle.State.STARTED)
                ) {
                    delay(25)
                }
            }
            requireNoActivity()
            withContext(Dispatchers.Main.immediate) {
                val controller = checkNotNull(field(StartupEnginePrewarm, "controller"))
                check((field(controller, "pending") as Job?)?.isActive != true)
                val monitor = ActivityLifecycleMonitorRegistry.getInstance()
                check(
                    Stage.values().filter { it != Stage.DESTROYED }.all {
                        monitor.getActivitiesInStage(it).isEmpty()
                    },
                )
            }
            check(!TraceLog.isEnabled && EngineTrace.sink == null)
        }
        private suspend fun requireNoActivity() {
            withContext(Dispatchers.Main.immediate) {
                val monitor = ActivityLifecycleMonitorRegistry.getInstance()
                check(
                    Stage.values().filter { it != Stage.DESTROYED }.all {
                        monitor.getActivitiesInStage(it).isEmpty()
                    },
                )
            }
        }
        private suspend fun awaitStartupSettled(service: TranslationEngineService) {
            // The real foreground prewarm may use the same service;
            // observe and join its work, never cancel it.
            withTimeout(90_000) {
                while (!withContext(Dispatchers.Main.immediate) {
                        val controller = checkNotNull(field(StartupEnginePrewarm, "controller"))
                        field(controller, "finished") == true &&
                            (field(controller, "pending") as Job?)?.isActive != true
                    }
                ) {
                    delay(25)
                }
                val policy = checkNotNull(field(service, "idleRelease"))
                val lock = checkNotNull(field(policy, "lock"))
                val scopeJob = checkNotNull(
                    (field(service, "scope") as CoroutineScope).coroutineContext[Job],
                )
                while (true) {
                    val children = synchronized(lock) {
                        val timer = field(policy, "timer") as Job?
                        scopeJob.children.filter { it !== timer }.toList()
                    }
                    if (children.isEmpty()) break
                    children.forEach { it.join() }
                }
                (field(service, "mutex") as Mutex).withLock {
                    synchronized(lock) {
                        check(field(policy, "operations") == 0 && field(policy, "pending") == null)
                    }
                    check(!service.loading.value && inFlight(service) == 0)
                }
            }
        }
        private fun workSnapshot(
            context: Context,
        ): Map<String, Map<UUID, androidx.work.WorkInfo.State>> {
            val work = WorkManager.getInstance(context)
            return listOf("Downloader", "Translator", "TranslatorHeartbeat").associateWith { name ->
                work.getWorkInfosForUniqueWork(name).get(5, TimeUnit.SECONDS).also { rows ->
                    check(rows.size <= 1000 && rows.all { it.state.isFinished })
                }.associate { it.id to it.state }
            }
        }
        private fun grants(context: Context): List<List<Any>> =
            context.contentResolver.persistedUriPermissions
                .also { check(it.size <= 256) }.sortedBy { it.uri.toString() }.map {
                    listOf(
                        it.uri.toString(),
                        it.isReadPermission,
                        it.isWritePermission,
                        it.persistedTime,
                    )
                }
        private fun modelMetadata(context: Context): Map<String, List<Long>> {
            val directory = TranslationEngineConfig.downloadedDir(context).canonicalFile
            check(
                directory.parentFile == context.filesDir.canonicalFile &&
                    directory.name == "models",
            )
            val entries = checkNotNull(directory.listFiles())
            check(entries.size <= 128)
            for (base in listOf(
                "dbnet_detect.ncnn",
                "ocr_48px_ctc.ncnn",
                "mit_aot_fixed512.ncnn",
            )) {
                for (suffix in listOf(".param", ".bin")) {
                    val file = File(directory, base + suffix)
                    check(file.isFile && file.length() > 0 && file.canonicalFile == file)
                }
            }
            return entries.associate { file ->
                check(file.canonicalFile == file && file.parentFile == directory)
                val facts = Os.lstat(file.path)
                check(
                    OsConstants.S_ISREG(facts.st_mode) &&
                        facts.st_nlink == 1L &&
                        facts.st_uid == Process.myUid(),
                )
                file.name to listOf(
                    facts.st_dev,
                    facts.st_ino,
                    facts.st_uid.toLong(),
                    facts.st_gid.toLong(),
                    facts.st_mode.toLong(),
                    facts.st_nlink,
                    facts.st_size,
                    facts.st_mtime,
                )
            }
        }
        private fun readBounded(input: InputStream, maximum: Int): ByteArray {
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(64 * 1024)
            try {
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    check(output.size() <= maximum - count) { "OWNED_IMAGE_OR_FILE_BOUND_EXCEEDED" }
                    output.write(buffer, 0, count)
                }
                return output.toByteArray()
            } finally {
                buffer.fill(0)
            }
        }
        private fun readImage(context: Context, uri: Uri): ByteArray =
            checkNotNull(context.contentResolver.openInputStream(uri)).use {
                readBounded(it, MAX_OWN_FILE)
            }
        private fun sha(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes)
                .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        private fun views(root: View): Sequence<View> = sequence {
            yield(root)
            if (root is ViewGroup) {
                for (
                index in 0 until root.childCount
                ) {
                    yieldAll(views(root.getChildAt(index)))
                }
            }
        }
        private suspend fun waitFor(timeoutMs: Long, predicate: () -> Boolean) {
            withTimeout(timeoutMs) { while (!predicate()) delay(25) }
        }
        private fun emit(report: JSONObject, phase: String, ledger: OwnedLedger?) {
            val packet = if (phase == "prepared") {
                JSONObject()
                    .put("runId", report.getString("runId"))
                    .put("phase", phase)
                    .put("passed", false)
            } else {
                JSONObject(report.toString()).put("phase", phase)
            }
            ledger?.let { packet.put("relativeOwnedPrivateDirectory", it.root.name) }
            emitOnlineReaderFlow(STATUS, packet)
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
