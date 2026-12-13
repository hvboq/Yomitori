package mihon.translation

import android.content.ComponentName
import android.content.ContentResolver
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.graphics.Color
import android.provider.DocumentsContract
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import eu.kanade.tachiyomi.data.translation.MangaGlossaryKey
import eu.kanade.tachiyomi.data.translation.MangaTranslationGlossaryStore
import eu.kanade.tachiyomi.data.translation.StoredTranslationContext
import eu.kanade.tachiyomi.data.translation.TranslationEngineConfig
import eu.kanade.tachiyomi.data.translation.TranslationEngineService
import eu.kanade.tachiyomi.data.translation.model.TranslationFailureCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import li.joye.yakuyomi.engine.HorizontalOcrContextPolicy
import li.joye.yakuyomi.engine.OcrConfig
import li.joye.yakuyomi.engine.OcrLineProgress
import li.joye.yakuyomi.engine.PageAnalysis
import li.joye.yakuyomi.engine.PageProgress
import li.joye.yakuyomi.engine.PageResult
import li.joye.yakuyomi.engine.PageStats
import li.joye.yakuyomi.engine.PromptOptionsTranslationEngine
import li.joye.yakuyomi.engine.Pt
import li.joye.yakuyomi.engine.RegionProgress
import li.joye.yakuyomi.engine.RegionState
import li.joye.yakuyomi.engine.TranslationContext
import li.joye.yakuyomi.engine.TranslationEngine
import li.joye.yakuyomi.engine.TranslationPromptOptions
import li.joye.yakuyomi.engine.TranslatorConfig
import li.joye.yakuyomi.engine.promptoptions.fromTranslator
import mihon.testprovider.SafAliasDocumentsProvider
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import tachiyomi.core.common.preference.AndroidPreferenceStore
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.core.common.storage.FolderProvider
import tachiyomi.domain.storage.service.StoragePreferences
import tachiyomi.domain.translation.service.TranslationPreferences
import java.io.Closeable
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/** Isolated service-policy races with tiny bitmaps; no native models, network or user-pref writes. */
@RunWith(AndroidJUnit4::class)
class ResumeContextServiceTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val glossaryRoot by lazy {
        java.io.File(context.cacheDir.canonicalFile, "glossary-${java.util.UUID.randomUUID()}")
    }
    private val glossaryStore by lazy {
        check(glossaryRoot.mkdir())
        eu.kanade.tachiyomi.data.translation.MangaTranslationGlossaryStore(glossaryRoot) { null }
    }
    private val isolatedPreferenceNames = mutableListOf<String>()

    @After
    fun removeOnlyIsolatedPreferenceFiles() {
        isolatedPreferenceNames.forEach { name ->
            val preferences = context.getSharedPreferences(name, Context.MODE_PRIVATE)
            assertTrue("Cannot flush isolated preference cleanup", preferences.edit().clear().commit())
            assertTrue("Cannot delete isolated preference XML", context.deleteSharedPreferences(name))
        }
        isolatedPreferenceNames.clear()
        if (glossaryRoot.exists()) check(glossaryRoot.deleteRecursively())
    }

    @Test
    fun glossaryAdmissionPinsEachOwnerUntilBothCallsDrain(): Unit = runBlocking {
        val owner = "a".repeat(64)
        val store = MangaTranslationGlossaryStore(glossaryRoot.apply { check(mkdir()) }) { owner }
        val a = MangaGlossaryKey(1, owner)
        val b = MangaGlossaryKey(2, owner)
        val first = TranslationPromptOptions(styleNote = "admitted")
        val edited = TranslationPromptOptions(styleNote = "edited")
        val alternate = TranslationPromptOptions(styleNote = "second")
        store.save(a, null, first)
        store.save(b, null, alternate)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val cfg = TranslatorConfig()
        val fake = object : CountingEngine(semantic(cfg)), PromptOptionsTranslationEngine {
            override fun contextForOptions(
                options: TranslationPromptOptions,
            ) = TranslationContext.fromTranslator(cfg, options)
            override suspend fun translatePageWithOptions(page: Bitmap, options: TranslationPromptOptions): PageResult {
                if (options == first) {
                    entered.complete(Unit)
                    release.await()
                }
                return translatePage(page)
            }
            override suspend fun resumePageWithOptions(
                original: Bitmap,
                analysis: PageAnalysis,
                options: TranslationPromptOptions,
            ): PageResult =
                error("Stale targets passed to resume")
        }
        val service = isolatedService(fake, preferences("Korean"), store = store)
        withInput { bitmap, analysis ->
            try {
                val old = async(Dispatchers.Default) {
                    service.translateStoredPage(bitmap, null, null, "boxfill", key = a)
                }
                withTimeout(5000) { entered.await() }
                store.save(a, store.openEditor(a).revision, edited)
                val second = service.translateStoredPage(bitmap, null, null, "boxfill", key = b)
                assertEquals(
                    fake.contextForOptions(alternate),
                    StoredTranslationContext.decode(second.contextPayload!!),
                )
                release.complete(Unit)
                val historical = old.await()
                assertEquals(
                    fake.contextForOptions(first),
                    StoredTranslationContext.decode(historical.contextPayload!!),
                )
                val restarted = service.translateStoredPage(
                    bitmap,
                    analysis,
                    historical.contextPayload,
                    "boxfill",
                    key = a,
                )
                assertTrue(restarted.restarted && restarted.result is PageResult.Skipped)
                assertEquals(
                    fake.contextForOptions(edited),
                    StoredTranslationContext.decode(restarted.contextPayload!!),
                )
                assertEquals(0, fake.resumed.get())
            } finally {
                release.complete(Unit)
                service.shutdown()
            }
        }
    }

    @Test
    fun sameLanguageFailoverResumesUsingActualEngineInsteadOfDifferentPreferences() = runBlocking {
        withInput { source, analysis ->
            val saved = semantic(TranslatorConfig(toLangName = "Korean", model = "old-route-model"))
            val actual = semantic(
                TranslatorConfig(
                    toLangName = "Korean",
                    provider = "custom",
                    model = "failover-model",
                    apiBase = "http://127.0.0.1/v1/chat/completions",
                ),
            )
            assertEquals(saved, actual)
            val fake = CountingEngine(actual)
            // Deliberately unrelated preferences cannot be substituted for the injected engine.
            val preferences = preferences("English")
            val service = isolatedService(fake, preferences)
            try {
                val result = service.translateStoredPage(
                    source,
                    analysis,
                    StoredTranslationContext.encode(saved),
                    "boxfill",
                )
                assertTrue(result.result is PageResult.Skipped)
                assertFalse(result.restarted)
                assertEquals(actual, StoredTranslationContext.decode(requireNotNull(result.contextPayload)))
                assertEquals(0, fake.full.get())
                assertEquals(1, fake.resumed.get())
                assertSame(analysis, fake.lastAnalysis)
            } finally {
                service.shutdown()
            }
        }
    }

    @Test
    fun targetLanguageChangeStartsFromOriginalWithoutPassingPreviousTargetsToResume() = runBlocking {
        withInput { source, analysis ->
            val saved = semantic(TranslatorConfig(toLangName = "Korean"))
            val current = semantic(TranslatorConfig(toLangName = "English"))
            val fake = CountingEngine(current)
            val service = isolatedService(fake, preferences("English"))
            val previous = analysis.progress
            try {
                val result = service.translateStoredPage(
                    source,
                    analysis,
                    StoredTranslationContext.encode(saved),
                    "boxfill",
                )
                assertTrue(result.restarted)
                assertEquals(current, StoredTranslationContext.decode(requireNotNull(result.contextPayload)))
                assertEquals(1, fake.full.get())
                assertEquals(0, fake.resumed.get())
                assertSame(source, fake.lastOriginal)
                assertSame(previous, analysis.progress)
                assertEquals(Color.WHITE, source.getPixel(0, 0))
                assertFalse(analysis.mask.isRecycled)
            } finally {
                service.shutdown()
            }
        }
    }

    @Test
    fun defaultOcrPolicyRestartsLegacyProgressWithoutReusingItsSuccessfulTarget() = runBlocking {
        withInput { source, analysis ->
            val ocr = OcrConfig()
            assertEquals(HorizontalOcrContextPolicy.GUARDED_32, ocr.horizontalContextPolicy)
            val translator = TranslationContext.fromTranslator(TranslatorConfig(toLangName = "Korean"))
            fun policyContext(policy: HorizontalOcrContextPolicy) = requireNotNull(
                TranslationContext.forPipeline(
                    translator,
                    TranslationContext.forOcrPolicy(ocr.ignoreBubble, policy),
                    null,
                ),
            )
            val legacy = policyContext(HorizontalOcrContextPolicy.LEGACY_16)
            val current = policyContext(ocr.horizontalContextPolicy)
            assertFalse(legacy == current)
            val pending = requireNotNull(analysis.progress).regions.single()
            val previousTarget = "이전 정책에서 성공한 번역"
            val progress = PageProgress(
                source.width,
                source.height,
                listOf(
                    pending.copy(
                        state = RegionState.TRANSLATED,
                        lines = pending.lines.map { it.copy(text = "以前の本文") },
                        translatedText = previousTarget,
                    ),
                    pending.copy(id = 1),
                ),
            )
            progress.validateFor(source.width, source.height)
            val savedAnalysis = PageAnalysis(analysis.mask, progress.toTextRegions(), progress)
            val before = IntArray(source.width * source.height).also {
                source.getPixels(it, 0, source.width, 0, 0, source.width, source.height)
            }
            val fake = CountingEngine(current)
            val service = isolatedService(fake, preferences("Korean"))
            try {
                val result = service.translateStoredPage(
                    source,
                    savedAnalysis,
                    StoredTranslationContext.encode(legacy),
                    "boxfill",
                )
                assertTrue(result.restarted)
                assertTrue(result.result is PageResult.Skipped)
                assertEquals(current, StoredTranslationContext.decode(requireNotNull(result.contextPayload)))
                assertEquals(1, fake.full.get())
                assertEquals(0, fake.resumed.get())
                assertSame(source, fake.lastOriginal)
                assertNull("Fresh inference must not receive old regions or targets", fake.lastAnalysis)
                assertSame(progress, savedAnalysis.progress)
                assertEquals(previousTarget, progress.regions[0].translatedText)
                assertEquals(previousTarget, savedAnalysis.regions[0].translatedText)
                assertEquals(listOf(1), progress.pendingRegionIds)
                assertFalse(source.isRecycled)
                assertFalse(analysis.mask.isRecycled)
                val after = IntArray(before.size).also {
                    source.getPixels(it, 0, source.width, 0, 0, source.width, source.height)
                }
                assertArrayEquals("Protected original must survive the policy restart", before, after)
            } finally {
                service.shutdown()
            }
        }
    }

    @Test
    fun absentLegacyContextRestartsButFreshPageIsNotReportedAsRestarted() = runBlocking {
        withInput { source, analysis ->
            val fake = CountingEngine(semantic(TranslatorConfig(toLangName = "Korean")))
            val service = isolatedService(fake, preferences("Korean"))
            try {
                val legacy = service.translateStoredPage(source, analysis, null, "boxfill")
                assertTrue(legacy.restarted)
                assertTrue(legacy.result is PageResult.Skipped)
                val fresh = service.translateStoredPage(source, null, null, "boxfill")
                assertFalse(fresh.restarted)
                assertEquals(2, fake.full.get())
                assertEquals(0, fake.resumed.get())
            } finally {
                service.shutdown()
            }
        }
    }

    @Test
    fun malformedAndUnknownPayloadsFailBeforeEngineCreationOrNativeWarmup() = runBlocking {
        withInput { source, analysis ->
            val service = TranslationEngineService(context, glossaryStore)
            try {
                val valid = StoredTranslationContext.encode(semantic(TranslatorConfig(toLangName = "Korean")))
                val payloads = listOf(
                    "{}",
                    "null",
                    valid.dropLast(1),
                    valid.replace("\"schemaVersion\":1", "\"schemaVersion\":99"),
                )
                payloads.forEach { payload ->
                    val result = service.translateStoredPage(source, analysis, payload, "boxfill")
                    assertTrue(result.result is PageResult.Failed)
                    assertNull(result.contextPayload)
                    assertFalse(result.restarted)
                    assertNull(field("engine").get(service))
                    assertEquals(0, (field("inFlight").get(service) as AtomicInteger).get())
                    assertFalse(service.loading.value)
                    assertFalse(analysis.mask.isRecycled)
                }
            } finally {
                service.shutdown()
            }
        }
    }

    @Test
    fun glossaryRejectionsClassifyStorageFutureStaleAndUnknownContextsWithoutInference(): Unit = runBlocking {
        withInput { bitmap, analysis ->
            val owner = "a".repeat(64)
            val store = MangaTranslationGlossaryStore(glossaryRoot.apply { check(mkdir()) }) { owner }
            val fake = CountingEngine(null)
            val service = isolatedService(fake, preferences("Korean"), store = store)
            try {
                val key = MangaGlossaryKey(1L, owner)
                val legacy = service.translateStoredPage(bitmap, analysis, null, "boxfill", key = key)
                assertTrue(legacy.result is PageResult.Failed)
                assertNull(legacy.setupFailure)
                store.save(null, null, TranslationPromptOptions(styleNote = "private-style"))
                suspend fun rejected(scope: MangaGlossaryKey, code: TranslationFailureCode) {
                    val result = service.translateStoredPage(bitmap, analysis, null, "boxfill", key = scope)
                    assertEquals(code, result.setupFailure)
                    assertNull(result.contextPayload)
                    assertTrue(result.result is PageResult.Failed)
                }
                rejected(key, TranslationFailureCode.GLOSSARY_CONTEXT_UNAVAILABLE)
                rejected(MangaGlossaryKey(1L, "b".repeat(64)), TranslationFailureCode.GLOSSARY_CONTEXT_UNAVAILABLE)
                val file = File(glossaryRoot, "translation-glossaries/global.json")
                file.writeText("""{"schemaVersion":2}""")
                rejected(key, TranslationFailureCode.GLOSSARY_CONTEXT_UNAVAILABLE)
                file.writeText("{")
                rejected(key, TranslationFailureCode.STORAGE)
                assertEquals(0, fake.full.get())
                assertEquals(0, fake.resumed.get())
            } finally {
                service.shutdown()
            }
        }
    }

    @Test
    fun unidentifiedInjectedEngineFailsWithoutInferringOrGuessingFromPreferences() = runBlocking {
        withInput { source, analysis ->
            val fake = CountingEngine(null)
            val service = isolatedService(fake, preferences("Korean"))
            try {
                val result = service.translateStoredPage(source, analysis, null, "boxfill")
                assertTrue(result.result is PageResult.Failed)
                assertNull(result.contextPayload)
                assertEquals(0, fake.full.get())
                assertEquals(0, fake.resumed.get())
            } finally {
                service.shutdown()
            }
        }
    }

    @Test
    fun preferencesChangedDuringInferenceCannotRelabelResultAndReleaseWaitsForRegistration() = runBlocking {
        withInput { source, analysis ->
            val actual = semantic(TranslatorConfig(toLangName = "Korean"))
            val started = CompletableDeferred<Unit>()
            val finish = CompletableDeferred<Unit>()
            val closed = CompletableDeferred<Unit>()
            val fake = object : CountingEngine(actual) {
                override suspend fun resumePage(original: Bitmap, analysis: PageAnalysis): PageResult {
                    started.complete(Unit)
                    finish.await()
                    return super.resumePage(original, analysis)
                }
                override fun close() {
                    super.close()
                    closed.complete(Unit)
                }
            }
            val preferences = preferences("Korean")
            val service = isolatedService(fake, preferences)
            try {
                val pending = async(Dispatchers.Default) {
                    service.translateStoredPage(source, analysis, StoredTranslationContext.encode(actual), "boxfill")
                }
                withTimeout(10_000) { started.await() }
                assertEquals(1, (field("inFlight").get(service) as AtomicInteger).get())
                preferences.targetLangName.set("French")
                service.shutdownBlocking()
                delay(100)
                assertEquals(0, fake.closed.get())
                finish.complete(Unit)
                val result = withTimeout(10_000) { pending.await() }
                assertFalse(result.restarted)
                assertEquals(actual, StoredTranslationContext.decode(requireNotNull(result.contextPayload)))
                val changed = StoredTranslationContext.encode(semantic(TranslatorConfig(toLangName = "French")))
                assertFalse(result.contextPayload == changed)
                withTimeout(10_000) { closed.await() }
                assertEquals(1, fake.closed.get())
            } finally {
                finish.complete(Unit)
                service.shutdown()
            }
        }
    }

    @Test
    fun changedSettingsDrainOldRegistrationAndUseTheEngineActuallySelectedAfterDrain() = runBlocking {
        assertDrainAfterRestoration(
            mutate = { service, preferences, initialSignature ->
                preferences.targetLangName.set("French")
                assertEquals("French", preferences.targetLangName.get())
                assertEquals(
                    "The mutable fixture must persist changes into snapshots",
                    "French",
                    preferences.snapshot().targetLangName.get(),
                )
                assertFalse(
                    "Changed snapshot must change the service signature",
                    signature(service, preferences.snapshot()) == initialSignature,
                )
                println("RESUME_CONTEXT_DRAIN_STAGE=french-snapshot-and-signature-verified")
            },
            restore = { service, preferences, initialSignature ->
                // The drain path must re-snapshot settings. Restore the old signature before the
                // old page finishes so the selected engine remains this same injected instance.
                preferences.targetLangName.set("Korean")
                assertEquals("Korean", preferences.snapshot().targetLangName.get())
                assertEquals(
                    "Restored snapshot must restore the original signature",
                    initialSignature,
                    signature(service, preferences.snapshot()),
                )
                println("RESUME_CONTEXT_DRAIN_STAGE=korean-snapshot-and-signature-restored")
            },
        )
    }

    @Test
    fun changedStorageTreeDrainsOldRegistrationAndReusesOriginalEngineWhenRestored() = runBlocking {
        val treeA = "content://mihon.translation.unused-saf.invalid/tree/folder-a"
        val treeB = "content://mihon.translation.unused-saf.invalid/tree/folder-b"
        val safAccesses = AtomicInteger()
        val unusedFiles = File(context.cacheDir, "unused-models-${UUID.randomUUID()}")
        val noSafContext = object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = unusedFiles
            override fun getContentResolver(): ContentResolver {
                safAccesses.incrementAndGet()
                throw AssertionError("Unexpected SAF provider access during warm drain reuse")
            }
        }
        withIsolatedStoragePreferences(treeA) { storage ->
            assertDrainAfterRestoration(
                serviceContext = noSafContext,
                builtSafTree = treeA,
                mutate = { service, preferences, initialSignature ->
                    storage.baseStorageDirectory.set(treeB)
                    assertEquals(
                        "Storage-only switch must leave TranslationPreferences signature unchanged",
                        initialSignature,
                        signature(service, preferences.snapshot()),
                    )
                    println("RESUME_CONTEXT_DRAIN_STAGE=storage-tree-switched-to-b")
                },
                restore = { _, _, _ ->
                    storage.baseStorageDirectory.set(treeA)
                    println("RESUME_CONTEXT_DRAIN_STAGE=storage-tree-restored-to-a")
                },
            )
            assertEquals("An engine reused after draining must not open a provider", 0, safAccesses.get())
        }
    }

    @Test
    fun coldFirstStoredInferenceStillSerializesBeforeSubsequentPageRegistration() = runBlocking {
        withInput { source, analysis ->
            val actual = semantic(TranslatorConfig(toLangName = "Korean"))
            val entered = List(2) { CompletableDeferred<Unit>() }
            val finish = List(2) { CompletableDeferred<Unit>() }
            val sequence = AtomicInteger()
            val fake = object : CountingEngine(actual) {
                override fun warmUp() = error("Synthetic warm-up failure retains cold serialization")
                override suspend fun resumePage(original: Bitmap, analysis: PageAnalysis): PageResult {
                    val index = sequence.getAndIncrement()
                    entered[index].complete(Unit)
                    finish[index].await()
                    return super.resumePage(original, analysis)
                }
            }
            val service = isolatedService(fake, preferences("Korean"), warmed = false)
            try {
                val first = async(Dispatchers.Default) {
                    service.translateStoredPage(source, analysis, StoredTranslationContext.encode(actual), "boxfill")
                }
                withTimeout(10_000) { entered[0].await() }
                val second = async(Dispatchers.Default) {
                    service.translateStoredPage(source, analysis, StoredTranslationContext.encode(actual), "boxfill")
                }
                delay(100)
                assertFalse(
                    "Cold engine must finish its first inference before admitting another",
                    entered[1].isCompleted,
                )
                assertEquals(1, (field("inFlight").get(service) as AtomicInteger).get())
                finish[0].complete(Unit)
                withTimeout(10_000) {
                    first.await()
                    entered[1].await()
                }
                finish[1].complete(Unit)
                withTimeout(10_000) { second.await() }
                assertEquals(2, fake.resumed.get())
            } finally {
                finish.forEach { it.complete(Unit) }
                service.shutdown()
            }
        }
    }

    @Test
    fun failedModelPreflightDuringInFlightCallPreservesActivePageAndBlocksRestoredSafReuse() = runBlocking {
        withOwnedEmptyModelRoot { files, original, empty ->
            withIsolatedStoragePreferences(original) { storage ->
                assertDrainAfterRestoration(
                    serviceContext = files,
                    builtSafTree = original,
                    expectReuse = false,
                    mutate = { service, _, _ ->
                        storage.baseStorageDirectory.set(empty)
                        assertFalse(service.ensureModelsResolvable(files))
                        assertTrue(service.warm.value)
                    },
                    restore = { _, _, _ -> storage.baseStorageDirectory.set(original) },
                )
            }
        }
    }

    @Test
    fun failedModelPreflightInvalidatesSameSafOwnerButPreservesReplacementAndDownloadedOwners() = runBlocking {
        withOwnedEmptyModelRoot { emptyModelContext, treeA, _ ->
            withIsolatedStoragePreferences(treeA) { _ ->
                withInput { source, analysis ->
                    val actual = semantic(TranslatorConfig(toLangName = "Korean"))
                    val encoded = StoredTranslationContext.encode(actual)

                    // Same idle SAF owner with original folder still selected must not be reused after failed check.
                    val staleSaf = CountingEngine(actual)
                    val staleService = isolatedService(
                        staleSaf,
                        preferences("Korean"),
                        serviceContext = emptyModelContext,
                        builtSafTree = treeA,
                    )
                    try {
                        assertFalse(staleService.ensureModelsResolvable(emptyModelContext))
                        val retryResult = staleService.translateStoredPage(source, analysis, encoded, "boxfill")
                        assertTrue(retryResult.result is PageResult.Failed)
                        assertEquals(0, staleSaf.resumed.get())
                        assertEquals(0, staleSaf.full.get())
                        assertEquals(1, staleSaf.closed.get())
                        assertNull(field("engine").get(staleService))
                        assertFalse(staleService.warm.value)
                    } finally {
                        withContext(NonCancellable) { staleService.shutdown() }
                    }

                    // A different SAF owner built since the preflight started must survive.
                    val originalSaf = CountingEngine(actual)
                    val replacementSaf = CountingEngine(actual)
                    val racedService = isolatedService(
                        originalSaf,
                        preferences("Korean"),
                        serviceContext = emptyModelContext,
                        builtSafTree = treeA,
                    )
                    val swaps = AtomicInteger()
                    val replacingContext = object : ContextWrapper(emptyModelContext) {
                        override fun getApplicationContext(): Context = this
                        override fun getContentResolver(): ContentResolver {
                            if (swaps.compareAndSet(0, 1)) {
                                field("engine").set(racedService, replacementSaf)
                            }
                            return super.getContentResolver()
                        }
                    }
                    try {
                        assertFalse(racedService.ensureModelsResolvable(replacingContext))
                        assertEquals(
                            "SAF preflight must exercise provider lookup before checking owner",
                            1,
                            swaps.get(),
                        )
                        assertSame(replacementSaf, field("engine").get(racedService))
                        assertEquals(0, replacementSaf.closed.get())
                        assertTrue(racedService.warm.value)
                        val reused = racedService.translateStoredPage(source, analysis, encoded, "boxfill")
                        assertTrue(reused.result is PageResult.Skipped)
                        assertEquals(1, replacementSaf.resumed.get())
                        assertEquals(0, replacementSaf.closed.get())
                    } finally {
                        withContext(NonCancellable) { racedService.shutdown() }
                    }

                    // A purely downloaded warm owner (builtSafTree == null) must survive.
                    val downloaded = CountingEngine(actual)
                    val downloadedService = isolatedService(
                        downloaded,
                        preferences("Korean"),
                        serviceContext = emptyModelContext,
                        builtSafTree = null,
                    )
                    try {
                        assertFalse(downloadedService.ensureModelsResolvable(emptyModelContext))
                        assertSame(downloaded, field("engine").get(downloadedService))
                        assertEquals(0, downloaded.closed.get())
                        assertTrue(downloadedService.warm.value)
                        val reused = downloadedService.translateStoredPage(source, analysis, encoded, "boxfill")
                        assertTrue(reused.result is PageResult.Skipped)
                        assertEquals(1, downloaded.resumed.get())
                        assertEquals(0, downloaded.closed.get())
                    } finally {
                        withContext(NonCancellable) { downloadedService.shutdown() }
                    }
                }
            }
        }
    }

    private suspend fun assertDrainAfterRestoration(
        serviceContext: Context = context,
        builtSafTree: String? = null,
        expectReuse: Boolean = true,
        mutate: suspend (TranslationEngineService, TranslationPreferences, String) -> Unit,
        restore: (TranslationEngineService, TranslationPreferences, String) -> Unit,
    ) = withInput { source, analysis ->
        coroutineScope {
            val actual = semantic(TranslatorConfig(toLangName = "Korean"))
            val entered = CompletableDeferred<Unit>()
            val finish = CompletableDeferred<Unit>()
            val sequence = AtomicInteger()
            val fake = object : CountingEngine(actual) {
                override suspend fun resumePage(original: Bitmap, analysis: PageAnalysis): PageResult {
                    if (sequence.getAndIncrement() == 0) {
                        entered.complete(Unit)
                        finish.await()
                    }
                    return super.resumePage(original, analysis)
                }
            }
            val preferences = preferences("Korean")
            val service = isolatedService(
                fake,
                preferences,
                serviceContext = serviceContext,
                builtSafTree = builtSafTree,
            )
            val initialSignature = field("builtSignature").get(service) as String
            suspend fun <T> stage(name: String, block: suspend () -> T): T {
                println("RESUME_CONTEXT_DRAIN_STAGE=$name")
                return try {
                    withTimeout(10_000) { block() }
                } catch (timeout: TimeoutCancellationException) {
                    val snapshotTarget = preferences.snapshot().targetLangName.get()
                    val changed = signature(service, preferences.snapshot()) != initialSignature
                    val storageCurrent = TranslationEngineConfig.isCurrentModelStorage(builtSafTree)
                    val locked = (field("mutex").get(service) as Mutex).isLocked
                    val active = (field("inFlight").get(service) as AtomicInteger).get()
                    throw AssertionError(
                        "Drain fixture timed out at $name: snapshotTarget=$snapshotTarget signatureChanged=$changed " +
                            "storageCurrent=$storageCurrent mutexLocked=$locked inFlight=$active " +
                            "entered=${sequence.get()} closed=${fake.closed.get()}",
                        timeout,
                    )
                }
            }
            var second: Deferred<*>? = null
            try {
                val first = async(Dispatchers.Default) {
                    service.translateStoredPage(source, analysis, StoredTranslationContext.encode(actual), "boxfill")
                }
                stage("first-inference-entered") { entered.await() }
                mutate(service, preferences, initialSignature)
                val queued = async(Dispatchers.Default) {
                    service.translateStoredPage(source, analysis, StoredTranslationContext.encode(actual), "boxfill")
                }.also { second = it }
                val mutex = field("mutex").get(service) as Mutex
                stage("registration-mutex-held-during-drain") { while (!mutex.isLocked) delay(10) }
                delay(100)
                assertFalse(queued.isCompleted)
                assertEquals("Changed settings must not reuse an engine before its old page drains", 1, sequence.get())
                assertEquals(1, (field("inFlight").get(service) as AtomicInteger).get())
                assertSame(fake, field("engine").get(service))
                assertEquals(0, fake.closed.get())
                restore(service, preferences, initialSignature)
                finish.complete(Unit)
                val results =
                    stage("both-inferences-finished-after-restored-snapshot") { listOf(first.await(), queued.await()) }
                val resumedPages = if (expectReuse) 2 else 1
                results.take(resumedPages).forEach {
                    assertTrue(it.result is PageResult.Skipped)
                    assertFalse(it.restarted)
                    assertEquals(actual, StoredTranslationContext.decode(requireNotNull(it.contextPayload)))
                }
                assertEquals(resumedPages, sequence.get())
                assertEquals(resumedPages, fake.resumed.get())
                assertEquals(0, fake.full.get())
                if (expectReuse) {
                    assertSame(fake, field("engine").get(service))
                    assertEquals(0, fake.closed.get())
                } else {
                    assertTrue(results.last().result is PageResult.Failed)
                    assertNull(field("engine").get(service))
                    assertFalse(service.warm.value)
                    assertEquals(1, fake.closed.get())
                }
            } finally {
                second?.cancel()
                finish.complete(Unit)
                withContext(NonCancellable) {
                    service.shutdown()
                }
            }
        }
    }

    private suspend fun withOwnedEmptyModelRoot(
        block: suspend (Context, String, String) -> Unit,
    ) {
        val authority = context.packageManager.getProviderInfo(
            ComponentName(context, SafAliasDocumentsProvider::class.java),
            0,
        ).authority
        val session = SafAliasDocumentsProvider.createSession(context)
        Closeable { session.close() }.use {
            fun tree(
                alias: String,
            ) = DocumentsContract.buildTreeDocumentUri(authority, "${session.id}|$alias").toString()
            val emptyModelContext = object : ContextWrapper(context) {
                override fun getApplicationContext(): Context = this
                override fun getFilesDir(): File = session.chapter
            }
            block(emptyModelContext, tree("root-a"), tree("root-b"))
        }
    }

    private suspend fun withIsolatedStoragePreferences(
        initialTree: String,
        block: suspend (StoragePreferences) -> Unit,
    ) {
        val original = TranslationEngineConfig.storagePreferencesOverride
        val leased = StoragePreferences(
            object : FolderProvider {
                override fun directory(): File = context.cacheDir
                override fun path(): String = ""
            },
            InMemoryPreferenceStore(),
        ).apply {
            baseStorageDirectory.set(initialTree)
            assertEquals(initialTree, baseStorageDirectory.get())
        }
        var failure: Throwable? = null
        try {
            TranslationEngineConfig.storagePreferencesOverride = leased
            assertSame(leased, TranslationEngineConfig.storagePreferences)
            block(leased)
        } catch (error: Throwable) {
            failure = error
        } finally {
            try {
                TranslationEngineConfig.storagePreferencesOverride = original
                assertSame(original, TranslationEngineConfig.storagePreferencesOverride)
            } catch (cleanup: Throwable) {
                failure = retainFailure(failure, cleanup)
            }
        }
        failure?.let { throw it }
    }

    private fun retainFailure(prior: Throwable?, next: Throwable): Throwable {
        if (prior == null) return next
        if (prior === next) return prior
        val priorCritical = prior is CancellationException || prior is Error
        val nextCritical = next is CancellationException || next is Error
        return if (nextCritical && !priorCritical) {
            next.apply { addSuppressed(prior) }
        } else {
            prior.apply { addSuppressed(next) }
        }
    }

    private fun semantic(config: TranslatorConfig): TranslationContext = requireNotNull(
        TranslationContext.forPipeline(
            TranslationContext.fromTranslator(config),
            TranslationContext.forOcrPolicy(0),
            null,
        ),
    )

    private fun preferences(target: String): TranslationPreferences {
        // snapshot() expects getAll() to return stored primitives. InMemoryPreferenceStore's
        // separate Preference copies do not reflect later writes there, so it cannot drive a
        // configuration-change race. Use a new private UUID file, never the user's default store.
        val name = "resume-context-${UUID.randomUUID()}"
        isolatedPreferenceNames += name
        val backing = context.getSharedPreferences(name, Context.MODE_PRIVATE)
        return TranslationPreferences(AndroidPreferenceStore(context, backing)).apply {
            targetLangName.set(target)
            assertEquals("Fixture direct target", target, targetLangName.get())
            assertEquals("Fixture snapshot target", target, snapshot().targetLangName.get())
        }
    }

    private suspend fun withInput(block: suspend (Bitmap, PageAnalysis) -> Unit) {
        val source = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }
        val mask = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.BLACK) }
        val progress = PageProgress(
            8,
            8,
            listOf(
                RegionProgress(
                    id = 0,
                    state = RegionState.OCR_PENDING,
                    lines = listOf(
                        OcrLineProgress(listOf(Pt(1f, 1f), Pt(6f, 1f), Pt(6f, 6f), Pt(1f, 6f)), 0.9f, "h", ""),
                    ),
                    direction = "h",
                ),
            ),
        )
        val analysis = PageAnalysis(mask, emptyList(), progress)
        try {
            block(source, analysis)
        } finally {
            source.recycle()
            mask.recycle()
        }
    }

    private open class CountingEngine(override val translationContext: TranslationContext?) : TranslationEngine {
        val full = AtomicInteger()
        val resumed = AtomicInteger()
        val closed = AtomicInteger()
        var lastOriginal: Bitmap? = null
        var lastAnalysis: PageAnalysis? = null
        override suspend fun translatePage(page: Bitmap): PageResult {
            full.incrementAndGet()
            lastOriginal = page
            return skipped()
        }
        override suspend fun resumePage(original: Bitmap, analysis: PageAnalysis): PageResult {
            resumed.incrementAndGet()
            lastOriginal = original
            lastAnalysis = analysis
            return skipped()
        }
        override fun warmUp() = Unit
        override fun close() {
            closed.incrementAndGet()
        }
        private fun skipped() = PageResult.Skipped("context fixture", PageStats(0, 0, 0, 0, 0, 0, 0, 0))
    }

    private fun field(name: String) = TranslationEngineService::class.java.getDeclaredField(name).apply {
        isAccessible = true
    }

    private fun isolatedService(
        engine: TranslationEngine,
        preferences: TranslationPreferences,
        warmed: Boolean = true,
        serviceContext: Context = context,
        builtSafTree: String? = null,
        store: MangaTranslationGlossaryStore = glossaryStore,
    ): TranslationEngineService {
        val service = TranslationEngineService(serviceContext, store)
        field("translationPreferences").set(service, preferences)
        val signature = signature(service, preferences.snapshot())
        field("engine").set(service, engine)
        field("builtSignature").set(service, signature)
        field("builtSafTree").set(service, builtSafTree)
        field("warmedUp").setBoolean(service, warmed)
        @Suppress("UNCHECKED_CAST")
        (field("_warm").get(service) as MutableStateFlow<Boolean>).value = true
        service.onForeground()
        return service
    }

    private fun signature(service: TranslationEngineService, preferences: TranslationPreferences): String =
        TranslationEngineService::class.java.getDeclaredMethod(
            "configSignature",
            String::class.java,
            TranslationPreferences::class.java,
        ).apply { isAccessible = true }.invoke(service, "boxfill", preferences) as String
}
