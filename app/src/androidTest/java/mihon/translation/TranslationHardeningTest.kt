package mihon.translation

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.StrictMode
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.WorkManager
import com.hippo.unifile.TxOomUniFile
import com.hippo.unifile.UniFile
import eu.kanade.domain.chapter.model.toDbChapter
import eu.kanade.tachiyomi.data.download.DownloadProvider
import eu.kanade.tachiyomi.data.translation.CompletionManifestCodec
import eu.kanade.tachiyomi.data.translation.MangaTranslationGlossaryStore
import eu.kanade.tachiyomi.data.translation.OriginalMaterial
import eu.kanade.tachiyomi.data.translation.PageTranslator
import eu.kanade.tachiyomi.data.translation.TranslationBusy
import eu.kanade.tachiyomi.data.translation.TranslationCache
import eu.kanade.tachiyomi.data.translation.TranslationEngineConfig
import eu.kanade.tachiyomi.data.translation.TranslationEngineService
import eu.kanade.tachiyomi.data.translation.TranslationHeartbeatJob
import eu.kanade.tachiyomi.data.translation.TranslationJob
import eu.kanade.tachiyomi.data.translation.TranslationManager
import eu.kanade.tachiyomi.data.translation.TranslationStatsStore
import eu.kanade.tachiyomi.data.translation.TranslationStore
import eu.kanade.tachiyomi.data.translation.glossaryOwner
import eu.kanade.tachiyomi.data.translation.model.QueuePoolKey
import eu.kanade.tachiyomi.data.translation.model.TranslationFailureCode
import eu.kanade.tachiyomi.data.translation.model.TranslationItem
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.online.HttpSource
import eu.kanade.tachiyomi.ui.reader.loader.PageLoader
import eu.kanade.tachiyomi.ui.reader.loader.TranslatingPageLoader
import eu.kanade.tachiyomi.ui.reader.model.ReaderChapter
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import li.joye.yakuyomi.engine.FailureKind
import li.joye.yakuyomi.engine.PageAnalysis
import li.joye.yakuyomi.engine.PageResult
import li.joye.yakuyomi.engine.PageStats
import li.joye.yakuyomi.engine.ProcessingFailure
import li.joye.yakuyomi.engine.ProcessingStage
import li.joye.yakuyomi.engine.TranslationEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import tachiyomi.core.common.preference.AndroidPreferenceStore
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.core.common.storage.FolderProvider
import tachiyomi.domain.chapter.interactor.GetChapter
import tachiyomi.domain.chapter.interactor.GetChaptersByMangaId
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.chapter.repository.ChapterRepository
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.manga.interactor.GetFavorites
import tachiyomi.domain.manga.interactor.GetManga
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.repository.MangaRepository
import tachiyomi.domain.source.model.StubSource
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.domain.storage.service.StorageManager
import tachiyomi.domain.storage.service.StoragePreferences
import tachiyomi.domain.translation.service.TranslationPreferences
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.fullType
import uy.kohesive.injekt.api.get
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.lang.reflect.Proxy
import java.lang.reflect.Type
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Isolated real-ART regression tests for Wave 3 translation subsystem hardening:
 * bulk re-render cold-cache/excluded-source handling, TranslationCache `.bak` filtering &
 * invalidation, ensureRestored pre-restore tombstones, master/night switch races, retryManga,
 * provider preflight in translateQueuedChapter, and legacy WebP restore.
 */
@RunWith(AndroidJUnit4::class)
class TranslationHardeningTest {

    @Test(timeout = 60_000)
    fun bulkReRenderFindsColdCacheAndExcludedSourceFavorites(): Unit = runBlocking {
        withTxHardeningFixture { f ->
            val ch = f.chapter(1, "Ch ReRender")
            f.registerChapters(ch)
            f.preferences.translationMasterEnabled.set(true)
            f.preferences.inpaintMethod.set("auto_whole")
            f.preferences.translationSourcesExclude.set(setOf(f.source.id.toString()))

            val chapterDir = f.createChapterDirWithMaterials(ch, storedMethod = "boxfill")
            check(chapterDir.isDirectory)

            // Hold drain mutex so enqueued items stay observable without running native inference.
            val drainMutex = txField(f.manager, "drainMutex") as Mutex
            drainMutex.withLock {
                // Cache is completely cold AND source is excluded: bulk re-render must still find ch.
                assertEquals(0, f.translationCache.getTranslatedCount(f.manga))
                val upgraded = f.manager.reRenderAllUpgradable()
                assertEquals("BULK_UPGRADABLE_ENQUEUED", 1, upgraded)
                val item = f.manager.queueState.value.single()
                assertEquals(ch.id, item.chapter.id)
                assertEquals(TranslationItem.Kind.RERENDER, item.kind)
                assertEquals("auto_whole", item.method)

                f.manager.clearQueue()
                val stored = f.manager.reRenderAllWithStoredMethod()
                assertEquals("BULK_STORED_METHOD_ENQUEUED", 1, stored)
                val storedItem = f.manager.queueState.value.single()
                assertEquals(ch.id, storedItem.chapter.id)
                assertEquals("boxfill", storedItem.method)
                f.manager.clearQueue()
            }
        }
    }

    @Test(timeout = 60_000)
    fun translationCacheIgnoresRetainedCbzBackupsAndInvalidatesOnExcludedSourcesChange(): Unit = runBlocking {
        withTxHardeningFixture { f ->
            val ch = f.chapter(1, "Ch CBZ")
            f.registerChapters(ch)
            val mangaDir = f.mangaDir()
            val dirName = f.provider.getChapterDirName(ch.name, ch.scanlator, ch.url)
            val cbz = File(mangaDir, "$dirName.cbz")
            val bak = File(mangaDir, "$dirName.cbz.yomitori-original-00000000-0000-0000-0000-000000000001.bak")
            val tmpDir = File(mangaDir, "${dirName}_tmp").apply { check(mkdir()) }
            File(tmpDir, "001.png").writeBytes(f.pngBytes)
            File(tmpDir, CompletionManifestCodec.PRIMARY).writeBytes(CompletionManifestCodec.encode(setOf("001.png")))
            writeTranslatedCbz(cbz, "001.png", f.pngBytes)
            bak.writeBytes(cbz.readBytes())

            // Must count only ch1.cbz (1), never the retained .bak copy or _tmp staging dir.
            f.translationCache.getTranslatedCount(f.manga)
            withTimeout(10_000) {
                while (f.translationCache.getTranslatedCount(f.manga) != 1) delay(20)
            }
            assertEquals("ONLY_CBZ_COUNTED_NOT_BAK_OR_TMP", 1, f.translationCache.getTranslatedCount(f.manga))

            // Deleting ch1.cbz while leaving .bak must drop the translated count to 0.
            check(cbz.delete())
            f.translationCache.invalidate(f.manga.id)
            f.translationCache.getTranslatedCount(f.manga)
            delay(300)
            assertEquals("ORPHAN_BAK_NEVER_COUNTED", 0, f.translationCache.getTranslatedCount(f.manga))

            // Restoring ch1.cbz brings count back to 1; adding source to excluded set auto-invalidates to 0.
            writeTranslatedCbz(cbz, "001.png", f.pngBytes)
            f.translationCache.invalidate(f.manga.id)
            f.translationCache.getTranslatedCount(f.manga)
            withTimeout(10_000) {
                while (f.translationCache.getTranslatedCount(f.manga) != 1) delay(20)
            }
            val beforeChanges = f.translationCache.changes.value
            f.preferences.translationSourcesExclude.set(setOf(f.source.id.toString()))
            withTimeout(10_000) {
                while (f.translationCache.changes.value == beforeChanges) delay(20)
            }
            assertEquals(
                "EXCLUDED_SOURCE_CHANGE_INVALIDATES_CACHE",
                0,
                f.translationCache.getTranslatedCount(f.manga),
            )
        }
    }

    @Test(timeout = 60_000)
    fun ensureRestoredPreservesPreRestoreLivePauseResumeAndClearedPendingMarks(): Unit = runBlocking {
        withTxHardeningFixture(autoRestore = false) { f ->
            val chOld = f.chapter(1, "Ch Persisted")
            val chLive = f.chapter(2, "Ch Live")
            val chCleared = f.chapter(3, "Ch Cleared")
            f.registerChapters(chOld, chLive, chCleared)
            f.preferences.translationMasterEnabled.set(true)

            val preStore = TranslationStore(f.context)
            preStore.save(
                items = listOf(
                    TranslationStore.Saved(
                        mangaId = f.manga.id,
                        chapterId = chOld.id,
                        method = "boxfill",
                        reRenderMethod = null,
                        errored = false,
                        mangaPaused = true,
                    ),
                    TranslationStore.Saved(f.manga.id, chCleared.id, "boxfill", null, false),
                ),
                paused = true,
                nightPaused = true,
                marks = TranslationStore.PendingMarks(
                    translate = mapOf(chCleared.id to System.currentTimeMillis()),
                    night = mapOf(chCleared.id to System.currentTimeMillis()),
                ),
            )
            preStore.flushPendingWrites()

            val gate = CompletableDeferred<Unit>()
            val entered = CompletableDeferred<Unit>()
            f.mangaLookupHook = {
                entered.complete(Unit)
                gate.await()
            }

            f.createManager()
            val drainMutex = txField(f.manager, "drainMutex") as Mutex
            drainMutex.withLock {
                f.manager.restoreAsync()
                withTimeout(10_000) { entered.await() }

                // Before restore completes, live actions unpause the pool/manga and clear pending marks.
                f.manager.translate(f.manga, listOf(chLive))
                f.manager.resumeManga(f.manga.id, night = false)
                f.manager.clearPending(chCleared.id)
                val deletion = async(start = CoroutineStart.UNDISPATCHED) {
                    f.manager.cancelActiveForDeletion(listOf(chCleared.id))
                }
                try {
                    assertFalse(deletion.isCompleted)
                } finally {
                    gate.complete(Unit)
                }
                withTimeout(10_000) { deletion.await() }
                val remaining = setOf(chOld.id, chLive.id)
                assertEquals(remaining, f.manager.queueState.value.map { it.chapter.id }.toSet())
                assertEquals(remaining, preStore.restore().map { it.chapter.id }.toSet())

                withTimeout(10_000) { f.manager.ensureRestored() }

                assertFalse("LIVE_UNPAUSE_SURVIVES_RESTORE", f.manager.isTranslatePaused.value)
                assertTrue("UNTOUCHED_NIGHT_PAUSE_RESTORED", f.manager.isNightPaused.value)
                assertFalse(
                    "LIVE_MANGA_RESUME_SURVIVES_RESTORE",
                    QueuePoolKey(f.manga.id, false) in f.manager.pausedMangas.value,
                )
                assertFalse("CLEARED_PENDING_TRANSLATE_NOT_RESURRECTED", f.manager.isPendingTranslate(chCleared.id))
                assertFalse("CLEARED_PENDING_NIGHT_NOT_RESURRECTED", f.manager.isPendingNight(chCleared.id))
                f.manager.clearQueue()
            }
        }
    }

    @Test(timeout = 60_000)
    fun masterOffPendingAdmissionPreservesPauseAndRetryMangaUnpausesGroupAndRespectsKind(): Unit = runBlocking {
        withTxHardeningFixture { f ->
            val chPending = f.chapter(1, "Ch Pending")
            val chErr = f.chapter(2, "Ch Err")
            f.registerChapters(chPending, chErr)

            val drainMutex = txField(f.manager, "drainMutex") as Mutex
            drainMutex.withLock {
                f.preferences.translationMasterEnabled.set(true)
                f.preferences.nightReadEnabled.set(true)
                f.manager.markForTranslate(chPending.id)
                f.manager.pause(night = false)
                assertTrue(f.manager.isTranslatePaused.value)

                // Master OFF + pending download finishes: must keep user's translate pause intact!
                f.preferences.translationMasterEnabled.set(false)
                f.manager.onMasterEnabledChanged(false)
                assertTrue(f.manager.onDownloadedForTranslation(f.manga, chPending))
                assertTrue("MASTER_OFF_MUST_NOT_CLEAR_TRANSLATE_PAUSE", f.manager.isTranslatePaused.value)

                // Seed an ERROR entry under a paused manga group.
                f.preferences.translationMasterEnabled.set(true)
                f.manager.onMasterEnabledChanged(true)
                f.manager.translate(f.manga, listOf(chErr))
                f.manager.pauseManga(f.manga.id, night = false)
                f.setEntryError(chErr.id, TranslationFailureCode.SERVER_TIMEOUT)
                f.manager.pause(night = false)

                // With master OFF and night ON, retryManga(night = false) must be a complete no-op!
                f.preferences.translationMasterEnabled.set(false)
                f.manager.onMasterEnabledChanged(false)
                f.manager.retryManga(f.manga.id, night = false)
                assertEquals(
                    "DISABLED_POOL_RETRY_IS_NOOP",
                    TranslationItem.Status.ERROR,
                    f.manager.queueState.value.first { it.chapter.id == chErr.id }.status,
                )
                assertTrue("DISABLED_POOL_RETRY_KEEPS_PAUSED", f.manager.isTranslatePaused.value)

                // With master ON, retryManga clears pausedMangaKeys, transitions ERROR -> QUEUE, and unpauses pool.
                f.preferences.translationMasterEnabled.set(true)
                f.manager.onMasterEnabledChanged(true)
                f.manager.retryManga(f.manga.id, night = false)
                assertEquals(
                    "ENABLED_RETRY_MOVES_TO_QUEUE",
                    TranslationItem.Status.QUEUE,
                    f.manager.queueState.value.first { it.chapter.id == chErr.id }.status,
                )
                assertFalse(
                    "RETRY_MANGA_CLEARS_PAUSED_MANGA_KEY",
                    QueuePoolKey(f.manga.id, false) in f.manager.pausedMangas.value,
                )
                assertFalse("RETRY_MANGA_UNPAUSES_POOL", f.manager.isTranslatePaused.value)
                f.manager.clearQueue()
            }
        }
    }

    @Test(timeout = 60_000)
    fun haltForMasterOffBlocksRunDrainEvenBeforePreferenceCommit(): Unit = runBlocking {
        withTxHardeningFixture { f ->
            val ch = f.chapter(1, "Ch Switch Race")
            f.registerChapters(ch)
            f.preferences.translationMasterEnabled.set(true)

            val drainMutex = txField(f.manager, "drainMutex") as Mutex
            drainMutex.withLock {
                f.manager.translate(f.manga, listOf(ch))
                assertEquals(TranslationItem.Status.QUEUE, f.manager.queueState.value.single().status)

                // Simulate SwitchPreference callback order: haltForMasterOff runs BEFORE pref.set(false).
                f.manager.haltForMasterOff()
                assertTrue(f.preferences.translationMasterEnabled.get())
            }

            // Let runDrain execute while preference is STILL true: masterHalted must block it!
            delay(250)
            assertEquals(
                "HALT_MUST_PREVENT_PICKING_BEFORE_PREF_WRITE",
                TranslationItem.Status.QUEUE,
                f.manager.queueState.value.single().status,
            )
            f.preferences.translationMasterEnabled.set(false)
            f.manager.clearQueue()
        }
    }

    @Test(timeout = 60_000)
    fun translateQueuedChapterPreflightsProviderConfigAndLegacyWebpRestoreWorks(): Unit = runBlocking {
        withTxHardeningFixture { f ->
            val ch = f.chapter(1, "Ch Preflight")
            f.registerChapters(ch)
            f.preferences.provider.set("custom")
            f.preferences.apiBase.set("")
            f.preferences.model.set("")

            val dir = File(f.mangaDir(), f.provider.getChapterDirName(ch.name, ch.scanlator, ch.url))
                .apply { check(mkdirs()) }
            val pageFile = File(dir, "001.jpg").apply { writeBytes(f.jpgBytes) }
            val chapterUni = requireNotNull(UniFile.fromFile(dir))

            val translator = PageTranslator(f.context)
            val missingResult = translator.translateChapterDetailed(chapterUni)
            assertEquals(
                "MISSING_PROVIDER_CONFIG_FAILS_FAST",
                TranslationFailureCode.PROVIDER_CONFIGURATION,
                missingResult.failureCode,
            )
            assertEquals(0, missingResult.translatedPages)

            // Already-completed chapter still takes the completed fast-path even with unconfigured provider.
            File(dir, CompletionManifestCodec.PRIMARY).writeBytes(CompletionManifestCodec.encode(setOf("001.jpg")))
            val completeResult = translator.translateChapterDetailed(chapterUni)
            assertNull("COMPLETED_CHAPTER_FAST_PATH_SUCCEEDS", completeResult.failureCode)

            // Legacy WebP original restore (`byteCopy == false`) succeeds cleanly.
            val matDir = File(dir, ".yakuyomi").apply { check(mkdir()) }
            File(matDir, "001.orig.webp").writeBytes(f.webpBytes)
            File(matDir, "001.json").writeText("""{"method":"boxfill","regions":[]}""")
            assertTrue(
                "LEGACY_WEBP_ORIGINAL_RESTORE_SUCCEEDS",
                translator.reRenderPage(chapterUni, "001.jpg", PageTranslator.ORIGINAL_METHOD),
            )
            val decoded = BitmapFactory.decodeByteArray(pageFile.readBytes(), 0, pageFile.readBytes().size)
            assertNotNull("RESTORED_JPEG_DECODES_CLEANLY", decoded)
            decoded?.recycle()
        }
    }

    @Test(timeout = 60_000)
    fun reRenderPagePropagatesOutOfMemoryErrorInsteadOfSwallowing(): Unit = runBlocking {
        withTxHardeningFixture { f ->
            val ch = f.chapter(1, "Ch OOM")
            f.registerChapters(ch)
            val dir = f.createChapterDirWithMaterials(ch, storedMethod = "boxfill")
            val realDir = requireNotNull(UniFile.fromFile(dir))
            val oomDir = TxOomUniFile(realDir) { name ->
                if (name == "001.json") throw OutOfMemoryError("Synthetic re-render OOM")
            }

            val translator = PageTranslator(f.context)
            try {
                translator.reRenderPage(oomDir, "001.png", PageTranslator.ORIGINAL_METHOD)
                fail("Expected OutOfMemoryError to propagate out of reRenderPage")
            } catch (e: OutOfMemoryError) {
                assertEquals("Synthetic re-render OOM", e.message)
            }
            assertEquals("TRANSLATION_BUSY_RELEASED_AFTER_OOM", 0, TranslationBusy.active.value)
        }
    }

    @Test(timeout = 60_000)
    fun threePageChapterMethodEditPreservesInFlightAuthFailureWithoutAutoRetry(): Unit = runBlocking {
        withTxHardeningFixture { f ->
            val ch = f.chapter(1, "Ch Yield Auth")
            f.registerChapters(ch)
            f.preferences.provider.set("custom")
            f.preferences.apiBase.set("https://tx-hardening-c26.invalid/v1/")
            f.preferences.model.set("tx-hardening-c26")
            f.preferences.translationMasterEnabled.set(true)
            f.preferences.inpaintMethod.set("auto_whole")

            val dir = File(f.mangaDir(), f.provider.getChapterDirName(ch.name, ch.scanlator, ch.url))
                .apply { check(mkdirs()) }
            for (index in 1..3) {
                File(dir, "%03d.png".format(index)).writeBytes(f.pngBytes)
            }

            val calls = AtomicInteger(0)
            val page1Entered = CompletableDeferred<Unit>()
            val page2Entered = CompletableDeferred<Unit>()
            val releasePages = CompletableDeferred<Unit>()
            val scripted = object : TranslationEngine {
                override val translationContext = failureContext
                override suspend fun translatePage(page: Bitmap): PageResult {
                    val call = calls.incrementAndGet()
                    when (call) {
                        1 -> {
                            page1Entered.complete(Unit)
                            releasePages.await()
                            val out = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888).apply {
                                eraseColor(Color.GREEN)
                            }
                            return PageResult.Translated(out, PageStats(1, 1, 0, 0, 0, 0, 0, 0))
                        }
                        2 -> {
                            page2Entered.complete(Unit)
                            releasePages.await()
                            return PageResult.Failed(
                                "HTTP 401",
                                ProcessingFailure(ProcessingStage.TRANSLATE, FailureKind.AUTH),
                            )
                        }
                        else -> return PageResult.Failed(
                            "Unexpected auto-retry attempt $call",
                            ProcessingFailure(ProcessingStage.TRANSLATE, FailureKind.AUTH),
                        )
                    }
                }
                override suspend fun resumePage(original: Bitmap, analysis: PageAnalysis): PageResult =
                    error("Resume unused in auth yield test")
                override fun warmUp() = error("Native warmup forbidden in scripted hardening test")
                override fun close() = Unit
            }

            f.withDummyModels {
                f.installScriptedEngine("auto_whole", scripted)
                try {
                    f.manager.translate(f.manga, listOf(ch), method = "auto_whole")
                    withTimeout(10_000) {
                        page1Entered.await()
                        page2Entered.await()
                    }
                    // Method change sets yieldAfterActivePages = true while page 3 is still unstarted.
                    f.manager.setItemMethod(ch.id, "boxfill")
                } finally {
                    releasePages.complete(Unit)
                }

                val drainMutex = txField(f.manager, "drainMutex") as Mutex
                withTimeout(15_000) {
                    while (f.manager.queueState.value.singleOrNull()?.status != TranslationItem.Status.ERROR) {
                        delay(20)
                    }
                    drainMutex.withLock { Unit }
                }

                val item = f.manager.queueState.value.single()
                assertEquals("AUTH_ERROR_PRESERVED", TranslationItem.Status.ERROR, item.status)
                assertEquals("AUTH_CODE_PRESERVED", TranslationFailureCode.SERVER_AUTH, item.failureCode)
                assertEquals("AUTH_HTTP_401_PRESERVED", 401, item.failureHttpCode)
                assertEquals("NO_UNAUTHORIZED_AUTO_RETRY_ON_PAGE_3", 2, calls.get())
                f.manager.clearQueue()
            }
        }
    }

    @Test(timeout = 60_000)
    fun translatingPageLoaderRefreshesAfterStopAndQueueRetryWithoutMainThreadIo(): Unit = runBlocking {
        withTxHardeningFixture { f ->
            val ch = f.chapter(1, "Ch Live Observer")
            f.registerChapters(ch)
            f.preferences.provider.set("custom")
            f.preferences.apiBase.set("https://tx-hardening-c22.invalid/v1/")
            f.preferences.model.set("tx-hardening-c22")
            f.preferences.translationMasterEnabled.set(true)
            f.preferences.inpaintMethod.set("boxfill")
            f.preferences.liveInpaintMethod.set("boxfill")

            val dir = File(f.mangaDir(), f.provider.getChapterDirName(ch.name, ch.scanlator, ch.url))
                .apply { check(mkdirs()) }
            val pageFile = File(dir, "001.png").apply { writeBytes(f.pngBytes) }

            val readerChapter = ReaderChapter(ch.toDbChapter())
            val page0 = ReaderPage(0).apply {
                chapter = readerChapter
                uri = Uri.fromFile(pageFile)
                status = Page.State.Ready
            }
            val delegate = object : PageLoader() {
                override var isLocal: Boolean = true
                override suspend fun getPages(): List<ReaderPage> = listOf(page0)
                override fun retryPage(page: ReaderPage) {
                    page.status = Page.State.Ready
                }
            }

            // Deliberately do NOT call onActivated() to simulate a stopped/retried chapter.
            val loader = TranslatingPageLoader(
                delegate = delegate,
                chapter = readerChapter,
                manga = f.manga,
                source = f.source,
                downloadProvider = f.provider,
                translationManager = f.manager,
            )
            try {
                // Verify refreshSelected & retryPage perform zero synchronous disk I/O on Main.
                val diskViolations = CopyOnWriteArrayList<String>()
                InstrumentationRegistry.getInstrumentation().runOnMainSync {
                    val previousPolicy = StrictMode.getThreadPolicy()
                    try {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                            StrictMode.setThreadPolicy(
                                StrictMode.ThreadPolicy.Builder()
                                    .detectDiskReads()
                                    .detectDiskWrites()
                                    .penaltyListener({ it.run() }) { violation ->
                                        diskViolations += violation.toString()
                                    }
                                    .build(),
                            )
                        }
                        loader.refreshSelected(page0)
                        loader.retryPage(page0)
                    } finally {
                        StrictMode.setThreadPolicy(previousPolicy)
                    }
                }
                assertTrue(
                    "NO_MAIN_THREAD_DISK_IO_IN_REFRESH_OR_RETRY: $diskViolations",
                    diskViolations.isEmpty(),
                )
                assertTrue("OBSERVER_STARTED_WITHOUT_ON_ACTIVATED", txField(loader, "observerStarted") as Boolean)

                // Wait for retryPage's IO resolution so chapterDir & tracked are settled.
                val chapterDirField = loader.javaClass.getDeclaredField("chapterDir").apply { isAccessible = true }
                withTimeout(10_000) {
                    while (chapterDirField.get(loader) == null) delay(20)
                }

                // Activate original preview so we also verify swapToFile clears original preview.
                page0.showOriginalPreview { f.pngBytes.inputStream() }
                assertTrue(page0.isOriginalPreview)
                val beforeReload = page0.reloadFlow.value

                val scripted = object : TranslationEngine {
                    override val translationContext = failureContext
                    override suspend fun translatePage(page: Bitmap): PageResult {
                        val out = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888).apply {
                            eraseColor(Color.BLUE)
                        }
                        return PageResult.Translated(out, PageStats(1, 1, 0, 0, 0, 0, 0, 0))
                    }
                    override suspend fun resumePage(original: Bitmap, analysis: PageAnalysis): PageResult =
                        error("Resume unused")
                    override fun warmUp() = error("Native warmup forbidden")
                    override fun close() = Unit
                }

                f.withDummyModels {
                    f.installScriptedEngine("boxfill", scripted)
                    // Queue translation externally (as retryFailureBanner / Translation Queue tab would).
                    f.manager.translate(f.manga, listOf(ch), method = "boxfill")
                    withTimeout(15_000) {
                        while (page0.isOriginalPreview || page0.reloadFlow.value <= beforeReload) {
                            delay(20)
                        }
                    }
                    assertFalse("ORIGINAL_PREVIEW_CLEARED_ON_SWAP", page0.isOriginalPreview)
                    assertTrue("PAGE_RELOADED_ON_DONE_EVENT", page0.reloadFlow.value > beforeReload)
                    val drainMutex = txField(f.manager, "drainMutex") as Mutex
                    withTimeout(15_000) {
                        while (f.manager.queueState.value.isNotEmpty()) delay(20)
                        drainMutex.withLock { Unit }
                    }
                }
            } finally {
                loader.recycle()
            }
        }
    }

    private suspend fun withTxHardeningFixture(
        autoRestore: Boolean = true,
        block: suspend (TxHardeningFixture) -> Unit,
    ) {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        val fixture = TxHardeningFixture(target)
        var failure: Throwable? = null
        try {
            fixture.prepare(autoRestore)
            block(fixture)
        } catch (error: Throwable) {
            failure = error
        } finally {
            withContext(NonCancellable) {
                try {
                    fixture.close()
                } catch (cleanup: Throwable) {
                    if (failure == null) failure = cleanup else failure!!.addSuppressed(cleanup)
                }
            }
        }
        failure?.let { throw it }
    }
}

private class TxHardeningFixture(private val target: Context) {
    private val uuid = UUID.randomUUID()
    private val prefix = "tx-hardening-$uuid"
    private val root = File(target.cacheDir.canonicalFile, prefix).apply { check(mkdir()) }
    private val filesDir = File(root, "files").apply { check(mkdir()) }
    private val cacheDir = File(root, "cache").apply { check(mkdir()) }
    private val prefNames = ConcurrentHashMap.newKeySet<String>()

    val context: Context = object : ContextWrapper(target) {
        override fun getFilesDir(): File = this@TxHardeningFixture.filesDir
        override fun getCacheDir(): File = this@TxHardeningFixture.cacheDir
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            val owned = "$prefix-$name"
            prefNames += owned
            return target.getSharedPreferences(owned, mode)
        }
    }

    val pngBytes: ByteArray = encodeBitmap(Bitmap.CompressFormat.PNG, Color.WHITE)
    val jpgBytes: ByteArray = encodeBitmap(Bitmap.CompressFormat.JPEG, Color.LTGRAY)

    @Suppress("DEPRECATION")
    val webpBytes: ByteArray = encodeBitmap(Bitmap.CompressFormat.WEBP, Color.BLUE)

    val source: HttpSource = object : HttpSource() {
        override val id = (uuid.leastSignificantBits and Long.MAX_VALUE).coerceAtLeast(30_000_000L)
        override val name = "Tx Hardening Source"
        override val lang = "ja"
        override val baseUrl = "http://127.0.0.1"
        override val supportsLatest = false
    }

    val manga: Manga = Manga.create().copy(
        id = (uuid.mostSignificantBits and Long.MAX_VALUE).coerceAtLeast(30_000_000L),
        source = source.id,
        title = "Tx Hardening Manga $uuid",
        url = "/tx/$uuid",
        favorite = true,
    )

    private val chapters = ConcurrentHashMap<Long, Chapter>()

    @Volatile
    var mangaLookupHook: (suspend () -> Unit)? = null

    val preferences = TranslationPreferences(
        AndroidPreferenceStore(context, context.getSharedPreferences("tx_settings", Context.MODE_PRIVATE)),
    ).apply {
        translationMasterEnabled.set(false)
        translationEnabled.set(false)
        liveTranslate.set(false)
        nightReadEnabled.set(false)
        keepMaterials.set(true)
        inpaintMethod.set("boxfill")
        liveInpaintMethod.set("boxfill")
    }

    private val sources = object : SourceManager {
        private val ready = MutableStateFlow(true)
        private val list = MutableStateFlow<List<Source>>(listOf(source))
        override val isInitialized: StateFlow<Boolean> = ready.asStateFlow()
        override val sources: Flow<List<Source>> = list
        override fun get(sourceKey: Long): Source? = source.takeIf { it.id == sourceKey }
        override fun getOrStub(sourceKey: Long): Source = get(sourceKey) ?: StubSource(sourceKey, "ja", "Stub")
        override fun getAll(): List<Source> = list.value
        override fun getOnlineSources(): List<HttpSource> = listOf(source)
        override fun getStubSources(): List<StubSource> = emptyList()
    }

    private val mangaRepo = txProxyRepo<MangaRepository> { method, args ->
        when (method) {
            "getMangaById" -> {
                mangaLookupHook?.invoke()
                manga.takeIf { it.id == args?.get(0) as Long }
            }
            "getFavorites" -> listOf(manga)
            else -> error("Unexpected MangaRepository.$method")
        }
    }

    private val chapterRepo = txProxyRepo<ChapterRepository> { method, args ->
        when (method) {
            "getChapterById" -> chapters[args?.get(0) as Long]
            "getChapterByMangaId" -> chapters.values.filter { it.mangaId == args?.get(0) as Long }
            else -> error("Unexpected ChapterRepository.$method")
        }
    }

    lateinit var provider: DownloadProvider
    lateinit var translationCache: TranslationCache
    lateinit var manager: TranslationManager
    lateinit var engine: TranslationEngineService
    private val leases = mutableListOf<TxLease>()
    private val scopeOwners = mutableListOf<Any>()

    suspend fun withDummyModels(block: suspend () -> Unit) {
        val models = File(filesDir, "models").apply { check(mkdirs() || isDirectory) }
        for (name in listOf("dbnet_detect.ncnn", "ocr_48px_ctc.ncnn", "aot")) {
            File(models, "$name.param").writeBytes(byteArrayOf(0))
            File(models, "$name.bin").writeBytes(byteArrayOf(0))
        }
        val folder = object : FolderProvider {
            override fun directory(): File = filesDir
            override fun path(): String = Uri.fromFile(filesDir).toString()
        }
        val previous = TranslationEngineConfig.storagePreferencesOverride
        TranslationEngineConfig.storagePreferencesOverride = StoragePreferences(folder, InMemoryPreferenceStore())
        try {
            check(TranslationEngineConfig.modelsResolvable(context))
            block()
        } finally {
            TranslationEngineConfig.storagePreferencesOverride = previous
            engine.shutdown()
        }
    }

    suspend fun installScriptedEngine(method: String, scripted: TranslationEngine) {
        engine.shutdown()
        val drainMutex = txField(manager, "drainMutex") as Mutex
        drainMutex.withLock {
            val signature = engine.javaClass.getDeclaredMethod(
                "configSignature",
                String::class.java,
                TranslationPreferences::class.java,
            ).apply { isAccessible = true }.invoke(engine, method, preferences.snapshot())
            engine.javaClass.getDeclaredField("engine").apply { isAccessible = true }.set(engine, scripted)
            engine.javaClass.getDeclaredField("builtSignature").apply { isAccessible = true }.set(engine, signature)
            engine.javaClass.getDeclaredField("builtSafTree").apply { isAccessible = true }.set(engine, null)
            engine.javaClass.getDeclaredField("engineInvalidated").apply { isAccessible = true }
                .setBoolean(engine, false)
            engine.javaClass.getDeclaredField("warmedUp").apply { isAccessible = true }.setBoolean(engine, true)
            @Suppress("UNCHECKED_CAST")
            (txField(engine, "_warm") as MutableStateFlow<Boolean>).value = true
        }
    }

    fun chapter(index: Int, name: String): Chapter = Chapter.create().copy(
        id = manga.id xor (0x4000000000000000L + index),
        mangaId = manga.id,
        name = name,
        url = "/tx/ch/$index",
        chapterNumber = index.toDouble(),
    )

    fun registerChapters(vararg items: Chapter) {
        items.forEach { chapters[it.id] = it }
    }

    fun mangaDir(): File = File(
        filesDir,
        "downloads/${provider.getSourceDirName(source)}/${provider.getMangaDirName(manga.title)}",
    ).apply { check(mkdirs() || isDirectory) }

    fun createChapterDirWithMaterials(ch: Chapter, storedMethod: String): File {
        val dir = File(mangaDir(), provider.getChapterDirName(ch.name, ch.scanlator, ch.url))
            .apply { check(mkdirs() || isDirectory) }
        File(dir, "001.png").writeBytes(pngBytes)
        File(dir, CompletionManifestCodec.PRIMARY).writeBytes(CompletionManifestCodec.encode(setOf("001.png")))
        val mat = File(dir, ".yakuyomi").apply { check(mkdirs() || isDirectory) }
        File(mat, OriginalMaterial.exactName("001.png")).writeBytes(pngBytes)
        File(mat, "001.json").writeText("""{"method":"$storedMethod","regions":[]}""")
        File(mat, "001.mask.png").writeBytes(pngBytes)
        return dir
    }

    fun setEntryError(chapterId: Long, code: TranslationFailureCode) {
        val lock = txField(manager, "lock")

        @Suppress("UNCHECKED_CAST")
        val entries = txField(manager, "entries") as MutableList<Any>
        synchronized(lock) {
            for (entry in entries) {
                val chapter = txField(entry, "chapter") as Chapter
                if (chapter.id == chapterId) {
                    entry.javaClass.getDeclaredField("status").apply { isAccessible = true }
                        .set(entry, TranslationItem.Status.ERROR)
                    entry.javaClass.getDeclaredField("failureCode").apply { isAccessible = true }
                        .set(entry, code)
                }
            }
        }
        manager.javaClass.getDeclaredMethod("publish").apply { isAccessible = true }.invoke(manager)
    }

    suspend fun prepare(autoRestore: Boolean) {
        val folder = object : FolderProvider {
            override fun directory(): File = filesDir
            override fun path(): String = Uri.fromFile(filesDir).toString()
        }
        val storage = StorageManager(context, StoragePreferences(folder, InMemoryPreferenceStore()))
            .also(scopeOwners::add)
        withTimeout(5_000) {
            while (storage.getDownloadsDirectory() == null) delay(20)
        }
        provider = DownloadProvider(context, storage, LibraryPreferences(InMemoryPreferenceStore()))

        lease(fullType<StorageManager>().type, storage)
        lease(fullType<SourceManager>().type, sources)
        lease(fullType<DownloadProvider>().type, provider)
        lease(fullType<TranslationPreferences>().type, preferences)
        lease(fullType<GetManga>().type, GetManga(mangaRepo))
        lease(fullType<GetFavorites>().type, GetFavorites(mangaRepo))
        lease(fullType<GetChapter>().type, GetChapter(chapterRepo))
        lease(fullType<GetChaptersByMangaId>().type, GetChaptersByMangaId(chapterRepo))
        lease(fullType<TranslationStatsStore>().type, TranslationStatsStore(context))
        val glossaryStore = MangaTranslationGlossaryStore(filesDir) { id ->
            manga.takeIf { it.id == id }?.let { glossaryOwner(it.source, it.url) }
        }
        lease(fullType<MangaTranslationGlossaryStore>().type, glossaryStore)
        engine = TranslationEngineService(context, glossaryStore).also {
            scopeOwners += it
            lease(fullType<TranslationEngineService>().type, it)
        }
        translationCache = TranslationCache(context, provider, sources, preferences).also {
            scopeOwners += it
            lease(fullType<TranslationCache>().type, it)
        }
        if (autoRestore) {
            createManager()
            manager.ensureRestored()
        }
    }

    fun createManager() {
        manager = TranslationManager(context).also {
            scopeOwners += it
            lease(fullType<TranslationManager>().type, it)
        }
    }

    suspend fun close() {
        if (::manager.isInitialized) {
            preferences.translationMasterEnabled.set(false)
            preferences.nightReadEnabled.set(false)
            manager.clearQueue()
        }
        TranslationJob.stop(target)
        TranslationHeartbeatJob.stop(target)
        val work = WorkManager.getInstance(target)
        withTimeout(10_000) {
            while (listOf("Translator", "TranslatorHeartbeat").any { tag ->
                    work.getWorkInfosByTag(tag).get().any { !it.state.isFinished }
                }
            ) {
                delay(20)
            }
        }
        for (owner in scopeOwners.asReversed()) {
            val scope = txField(owner, "scope") as CoroutineScope
            withTimeout(10_000) { requireNotNull(scope.coroutineContext[Job]).cancelAndJoin() }
        }
        if (::engine.isInitialized) engine.shutdown()
        leases.asReversed().forEach(Closeable::close)
        for (name in prefNames) {
            target.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit()
            target.deleteSharedPreferences(name)
        }
        root.deleteRecursively()
    }

    private fun lease(type: Type, value: Any) {
        leases += TxLease(type, value)
    }

    private fun encodeBitmap(format: Bitmap.CompressFormat, color: Int): ByteArray =
        ByteArrayOutputStream().use { out ->
            val bmp = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
            try {
                bmp.eraseColor(color)
                check(bmp.compress(format, 90, out))
            } finally {
                bmp.recycle()
            }
            out.toByteArray()
        }
}

private fun writeTranslatedCbz(target: File, imageName: String, imageBytes: ByteArray) {
    ZipOutputStream(target.outputStream()).use { zip ->
        zip.putNextEntry(ZipEntry(imageName))
        zip.write(imageBytes)
        zip.closeEntry()
        zip.putNextEntry(ZipEntry(CompletionManifestCodec.PRIMARY))
        zip.write(CompletionManifestCodec.encode(setOf(imageName)))
        zip.closeEntry()
    }
}

private inline fun <reified T> txProxyRepo(
    crossinline handler: suspend (String, Array<out Any?>?) -> Any?,
): T = Proxy.newProxyInstance(
    T::class.java.classLoader,
    arrayOf(T::class.java),
) { _, method, args ->
    if (args != null && args.isNotEmpty() && args.last() is kotlin.coroutines.Continuation<*>) {
        val cont = args.last()
        val realArgs = args.copyOf(args.size - 1)
        val suspendFn: suspend () -> Any? = { handler(method.name, realArgs) }
        val invokeMethod = suspendFn.javaClass.methods.first {
            it.name == "invoke" && it.parameterTypes.size == 1
        }
        invokeMethod.invoke(suspendFn, cont)
    } else {
        runBlocking { handler(method.name, args) }
    }
} as T

private class TxLease(private val type: Type, instance: Any) : Closeable {
    private val registrar = Injekt.registrar

    @Suppress("UNCHECKED_CAST")
    private val factories = registrar.javaClass.getDeclaredField("factories").apply { isAccessible = true }
        .get(registrar) as ConcurrentHashMap<Type, () -> Any>
    private val original = checkNotNull(factories[type])
    private val replacement: () -> Any = { instance }

    init {
        check(factories.replace(type, original, replacement))
    }

    override fun close() {
        check(factories.replace(type, replacement, original))
    }
}

private fun txField(owner: Any, name: String): Any =
    checkNotNull(owner.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(owner))
