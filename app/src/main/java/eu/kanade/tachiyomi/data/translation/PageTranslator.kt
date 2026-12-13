package eu.kanade.tachiyomi.data.translation

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.util.Base64
import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.crash.TraceLog
import eu.kanade.tachiyomi.data.nightread.NetKind
import eu.kanade.tachiyomi.data.nightread.NightConcurrency
import eu.kanade.tachiyomi.data.nightread.NightGovernor
import eu.kanade.tachiyomi.data.nightread.NightLevel
import eu.kanade.tachiyomi.data.nightread.NightPageOutcome
import eu.kanade.tachiyomi.data.nightread.NightPages
import eu.kanade.tachiyomi.data.nightread.NightPerfProbe
import eu.kanade.tachiyomi.data.nightread.NightPolicy
import eu.kanade.tachiyomi.data.nightread.NightPump
import eu.kanade.tachiyomi.data.nightread.NightSourceRevision
import eu.kanade.tachiyomi.data.nightread.NightTicket
import eu.kanade.tachiyomi.data.translation.model.TranslationFailureCode
import eu.kanade.tachiyomi.util.lang.compareToCaseInsensitiveNaturalOrder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import li.joye.yakuyomi.engine.CharSegmenter
import li.joye.yakuyomi.engine.Detector
import li.joye.yakuyomi.engine.FailureKind
import li.joye.yakuyomi.engine.Inpainter
import li.joye.yakuyomi.engine.InpainterConfig
import li.joye.yakuyomi.engine.NcnnFlavor
import li.joye.yakuyomi.engine.NcnnForwardAbortedException
import li.joye.yakuyomi.engine.NightReadRenderer
import li.joye.yakuyomi.engine.NightReadStats
import li.joye.yakuyomi.engine.PageAnalysis
import li.joye.yakuyomi.engine.PageProgress
import li.joye.yakuyomi.engine.PageResult
import li.joye.yakuyomi.engine.ProcessingFailure
import li.joye.yakuyomi.engine.ProcessingStage
import li.joye.yakuyomi.engine.Pt
import li.joye.yakuyomi.engine.RenderConfig
import li.joye.yakuyomi.engine.Renderer
import li.joye.yakuyomi.engine.TextLine
import li.joye.yakuyomi.engine.TextRegion
import li.joye.yakuyomi.nightread.NightReadParams
import logcat.LogPriority
import mihon.core.archive.ArchiveReader
import mihon.core.archive.archiveReader
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.util.system.ImageUtil
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.translation.service.TranslationPreferences
import tachiyomi.i18n.MR
import tachiyomi.source.local.io.LocalSourcePath
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.IOException
import java.io.InputStream
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs

/**
 * M4 步驟 3a/3b：在 mihon 內翻譯一個章節的頁圖（就地覆蓋）。
 *
 * 模型（BYOM）：放在 **mihon「儲存位置」底下的 `models/` 子資料夾**（三顆 NCNN 模型：.param+.bin；OCR 兩份 .param
 *   共用一份 .bin）——
 *   跟下載/翻譯後的檔案同一個地方（使用者把儲存位置設成 OneDrive，模型/下載/譯檔就全在雲端）。
 *   走 SAF 讀取、串流複製到 filesDir 後以路徑 off-heap 載入（[ensureLocal]）。
 * key（BYOK）+ 語言對：從設定頁（[TranslationPreferences]）讀；key 空白時 fallback build-time key。
 * 字型：null → 系統 CJK fallback。
 * Durable translated/partial results replace the display; failed work preserves it. A fresh
 * analysis of a preserved original may restore that source and commit final skipped progress.
 */
class PageTranslator(private val context: Context) {

    private val translationPreferences: TranslationPreferences = Injekt.get()

    /**
     * 常駐（warm）翻譯引擎服務（process singleton）：[translateChapter] 逐頁透過它翻，
     * 引擎跨章復用、不每章重載 ~100MB（M4 ⑦）。本服務內部以 Mutex 序列化引擎存取；
     * drain 本就是單一消費者，故這裡的呼叫天然序列、額外鎖只是保險。
     */
    private val engineService: TranslationEngineService = Injekt.get()

    /** 翻譯統計（每日章/頁/token 計數）。[translateChapter] 章翻完時 record。 */
    private val statsStore: TranslationStatsStore = Injekt.get()

    /** key：設定頁（BYOK，Keystore 加密）。不再有 build 時寫進 APK 的後備 key（曾把開發者的 key 帶進發佈的 APK）。 */
    private fun apiKey(): String = translationPreferences.activeApiKey()

    /**
     * mihon 儲存位置（base）底下的 `models/` 子資料夾，使用者把三顆 NCNN 模型（.param+.bin；OCR 兩份 .param 共用一份 .bin）
     * 放這。委派共用 [TranslationEngineConfig]。
     */
    private fun modelsDir(): UniFile? = TranslationEngineConfig.modelsDir(context)

    /** 翻譯開關開 + key 有設 + 模型 3 顆齊，才翻得了（給下載 hook 判斷）。模型檢查委派 [TranslationEngineConfig]。 */
    fun isReady(): Boolean {
        if (!translationPreferences.translationMasterEnabled.get()) return false
        if (!translationPreferences.translationEnabled.get()) return false
        if (!translationPreferences.hasCredentials()) return false
        if (TranslationEngineConfig.isProviderBaseMissing(translationPreferences)) return false
        return TranslationEngineConfig.modelsResolvable(context)
    }

    /**
     * 跨頁流水線深度（同時在飛的頁數）：去字便宜（boxfill／即時翻）→ 深 4＝網路綁定、約 2× 循序速率；
     * 去字貴（aot／下載時 AI 去字）→ 深 2＝CPU 綁定（再深不加速，且多頁去字疊加吃記憶體）。真機 benchmark 定案。
     */
    private fun pipelineDepth(methodRaw: String): Int =
        if (TranslationEngineConfig.mapInpaintMethod(methodRaw) == "boxfill") 4 else 2

    /**
     * 翻譯 [chapterDir]（UniFile，相容本機/SAF）內所有頁圖、就地覆蓋成功的頁。
     * page-level resume（§11）：跳過 manifest 已記的頁、只補沒翻的；每頁成功就更新 manifest，
     * 中斷後重跑只補剩下的。回傳這次新翻成功的頁數。
     *
     * @param method 去字方法原始字串（boxfill / auto_whole / auto_tile）。由呼叫端（佇列 [TranslationManager]）
     *   於排入當下從 [TranslationPreferences.inpaintMethod] 擷取後逐章傳入——讓佇列裡每章可各自帶不同去字法、
     *   可在排隊時被改（見 [TranslationManager.setItemMethod]）。預設＝目前全域偏好，行為與舊版「讀全域 pref」一致。
     * @param nightMaterials controls optional night-reading sidecars only. Archive repacking keeps
     *   exact originals and resumable partial journals in `.yakuyomi/`, including when this is false.
     */
    suspend fun translateChapter(
        chapterDir: UniFile,
        method: String = translationPreferences.inpaintMethod.get(),
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> },
        shouldStop: () -> Boolean = { false },
        nightMaterials: Boolean = true,
        onPageDone: (pageName: String) -> Unit = {},
    ): Int = translateChapter(
        chapterDir,
        null,
        method,
        onProgress,
        shouldStop,
        nightMaterials,
        onPageDone,
    )

    internal suspend fun translateChapter(
        chapterDir: UniFile,
        key: MangaGlossaryKey?,
        method: String = translationPreferences.inpaintMethod.get(),
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> },
        shouldStop: () -> Boolean = { false },
        nightMaterials: Boolean = true,
        onPageDone: (pageName: String) -> Unit = {},
    ): Int = translateChapterDetailed(
        chapterDir,
        key,
        method,
        onProgress,
        shouldStop,
        nightMaterials,
        onPageDone,
    ).translatedPages

    /** Per-attempt safe metadata for the queue; the legacy count-only entry point stays unchanged. */
    suspend fun translateChapterDetailed(
        chapterDir: UniFile,
        method: String = translationPreferences.inpaintMethod.get(),
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> },
        shouldStop: () -> Boolean = { false },
        nightMaterials: Boolean = true,
        onPageDone: (pageName: String) -> Unit = {},
    ): ChapterTranslationResult = translateChapterDetailed(
        chapterDir,
        null,
        method,
        onProgress,
        shouldStop,
        nightMaterials,
        onPageDone,
    )

    internal suspend fun translateChapterDetailed(
        chapterDir: UniFile,
        key: MangaGlossaryKey?,
        method: String = translationPreferences.inpaintMethod.get(),
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> },
        shouldStop: () -> Boolean = { false },
        nightMaterials: Boolean = true,
        onPageDone: (pageName: String) -> Unit = {},
    ): ChapterTranslationResult = translateQueuedChapter(
        chapterDir,
        key,
        method,
        onProgress,
        shouldStop,
        shouldStop,
        nightMaterials,
        onPageDone,
    )

    internal suspend fun translateQueuedChapter(
        chapterDir: UniFile,
        method: String,
        onProgress: (done: Int, total: Int) -> Unit,
        shouldStop: () -> Boolean,
        stopBeforeNextPage: () -> Boolean,
        nightMaterials: Boolean = true,
        onPageDone: (pageName: String) -> Unit = {},
    ): ChapterTranslationResult = translateQueuedChapter(
        chapterDir,
        null,
        method,
        onProgress,
        shouldStop,
        stopBeforeNextPage,
        nightMaterials,
        onPageDone,
    )

    internal suspend fun translateQueuedChapter(
        chapterDir: UniFile,
        key: MangaGlossaryKey?,
        method: String,
        onProgress: (done: Int, total: Int) -> Unit,
        shouldStop: () -> Boolean,
        stopBeforeNextPage: () -> Boolean,
        nightMaterials: Boolean = true,
        onPageDone: (pageName: String) -> Unit = {},
    ): ChapterTranslationResult {
        val stopped = ChapterTranslationResult(0, stoppedBeforeAllPages = true)
        if (stopBeforeNextPage()) return stopped
        val setupFailure = when {
            TranslationEngineConfig.isProviderBaseMissing(
                translationPreferences,
            ) -> TranslationFailureCode.PROVIDER_CONFIGURATION
            !engineService.ensureModelsResolvable(context) -> TranslationFailureCode.MODEL_UNAVAILABLE
            else -> null
        }
        if (setupFailure != null) {
            val completed = completedChapterSize(chapterDir, stopBeforeNextPage)
            if (stopBeforeNextPage()) return stopped
            if (completed == 0) return ChapterTranslationResult(0, setupFailure)
            onProgress(completed, completed)
            return ChapterTranslationResult(0)
        }
        val pages = unsortedChapterImages(chapterDir) { if (stopBeforeNextPage()) return stopped }
        val images = pages.writable.sortedWith(readerPageOrder)
        val total = images.size + pages.readerOnly.size
        if (stopBeforeNextPage()) return stopped
        if (total == 0) return ChapterTranslationResult(0, TranslationFailureCode.NO_PAGES)
        for (image in images) {
            val name = image.name ?: continue
            pageLock(image).withPreparationLock(stopBeforeNextPage, onStop = { return stopped }) {
                recoverCapturedSourceLocked(chapterDir, image, name)
            }
        }
        // Metadata is deliberately cheap. A journal-backed completed page is additionally checked
        // under its page lock before it is skipped; damaged bytes cannot inherit an old checkpoint.
        if (stopBeforeNextPage()) return stopped
        val done = readDonePages(chapterDir).toMutableSet()
        for (image in images) {
            val name = image.name ?: continue
            if (name !in done) continue
            val valid = pageLock(image).withPreparationLock(stopBeforeNextPage, onStop = { return stopped }) {
                runCatchingNonFatal { loadJournal(chapterDir, name)?.complete != false } ?: false
            }
            if (!valid) done.remove(name)
        }
        if (stopBeforeNextPage()) return stopped
        val pending = images.filter { it.name !in done }
        // Honor a verified existing completion even if this installation cannot write the format.
        val readOnlyDone = pages.readerOnly.count { page ->
            if (stopBeforeNextPage()) return stopped
            val name = page.name ?: return@count false
            name in done && pageLock(page).withPreparationLock(stopBeforeNextPage, onStop = { return stopped }) {
                runCatchingNonFatal { loadJournal(chapterDir, name, recover = false)?.complete != false } ?: false
            }
        }
        val unsupported = TranslationFailureCode.UNSUPPORTED_PAGE_FORMAT.takeIf { readOnlyDone < pages.readerOnly.size }
        var processed = images.size - pending.size + readOnlyDone
        onProgress(processed, total)
        if (pending.isEmpty()) return ChapterTranslationResult(0, unsupported)

        val keepMaterials = translationPreferences.keepMaterials.get() || translationPreferences.liveTranslate.get()
        val nightOnly = nightMaterials && !keepMaterials && translationPreferences.nightReadEnabled.get()
        val stateMutex = Mutex()
        val gate = Semaphore(pipelineDepth(method))
        val chapterSetup = TranslationEngineService.ChapterModelSetup()
        var translated = 0
        var recordedUnchangedPage = false
        var promptTokens = 0
        var completionTokens = 0
        var materialsWarningRecorded = false
        var failureCode = unsupported
        var failureHttpCode: Int? = null
        var failureHttpAmbiguous = false
        var stoppedBeforeAllPages = false
        coroutineScope {
            for (image in pending) {
                if (stopBeforeNextPage()) {
                    stateMutex.withLock { stoppedBeforeAllPages = true }
                    break
                }
                gate.acquire()
                launch(Dispatchers.Default) {
                    try {
                        if (stopBeforeNextPage()) {
                            stateMutex.withLock { stoppedBeforeAllPages = true }
                            return@launch
                        }
                        val name = image.name ?: return@launch
                        val attempt = translateStoredPage(
                            chapterDir,
                            key,
                            image,
                            method,
                            false,
                            keepMaterials,
                            nightOnly,
                            chapterSetup,
                            shouldStop,
                        )
                        if (attempt.kind == AttemptKind.STOPPED) {
                            stateMutex.withLock { stoppedBeforeAllPages = true }
                            return@launch
                        }
                        // A committed partial already recorded its diagnostic under the page lock.
                        // Publish other failures before callbacks can start a newer page operation.
                        if (attempt.kind != AttemptKind.PARTIAL || !attempt.committed) {
                            attempt.error?.let { reason ->
                                pageLock(image).withLock {
                                    recordSinglePageError(chapterDir, name, reason, attempt.diagnosticCode)
                                }
                            }
                        }
                        attempt.materialsWarning?.let { warning ->
                            val recordWarning = stateMutex.withLock {
                                if (materialsWarningRecorded) {
                                    false
                                } else {
                                    materialsWarningRecorded = true
                                    true
                                }
                            }
                            if (recordWarning) recordMaterialsWarning(chapterDir, warning)
                        }
                        stateMutex.withLock {
                            val pageCode = attempt.chapterFailureCode()
                            failureCode = TranslationFailureCode.merge(failureCode, pageCode)
                            if (failureCode == TranslationFailureCode.MULTIPLE) {
                                failureHttpCode = null
                                failureHttpAmbiguous = true
                            } else if (!failureHttpAmbiguous && attempt.failureHttpCode != null) {
                                if (failureHttpCode == null || failureHttpCode == attempt.failureHttpCode) {
                                    failureHttpCode = attempt.failureHttpCode
                                } else {
                                    failureHttpCode = null
                                    failureHttpAmbiguous = true
                                }
                            }
                            promptTokens += attempt.stats?.promptTokens ?: 0
                            completionTokens += attempt.stats?.completionTokens ?: 0
                            if (attempt.kind == AttemptKind.TRANSLATED) translated++
                            if (attempt.kind == AttemptKind.SKIPPED || attempt.kind == AttemptKind.TOO_LARGE) {
                                recordedUnchangedPage = true
                            }
                            if (pageCode != TranslationFailureCode.UNSUPPORTED_PAGE_FORMAT) processed++
                            onProgress(processed, total)
                        }
                        // A newly journaled partial must reach chapter observers even when its display is unchanged.
                        if (attempt.committed) onPageDone(name)
                    } finally {
                        gate.release()
                    }
                }
            }
        }
        if (translated > 0 || promptTokens > 0 || completionTokens > 0) {
            statsStore.record(
                if (translated > 0 &&
                    isChapterTranslated(chapterDir)
                ) {
                    1
                } else {
                    0
                },
                translated,
                promptTokens,
                completionTokens,
            )
        }
        // Count fully translated pages as before. Archive callers separately preserve partial work
        // using hasPartialProgress; a useful output is not the same as completing all OCR groups.
        return ChapterTranslationResult(
            translated,
            failureCode,
            stoppedBeforeAllPages,
            failureHttpCode,
            hasNewCompletion = translated > 0 || recordedUnchangedPage,
        )
    }

    private enum class AttemptKind {
        TRANSLATED,
        PARTIAL,
        SKIPPED,
        ALREADY_DONE,
        FAILED,
        TOO_LARGE,
        NO_ORIGINAL,
        SOURCE_AMBIGUOUS,
        STOPPED,
    }

    private data class PageAttempt(
        val kind: AttemptKind,
        val stats: li.joye.yakuyomi.engine.PageStats? = null,
        val error: String? = null,
        val materialsWarning: String? = null,
        val displayChanged: Boolean = false,
        val failureCode: TranslationFailureCode? = null,
        val skipReason: PageProcessingReason? = null,
        // Keep explicit engine metadata separate from the legacy queue fallback to UNKNOWN.
        val diagnosticCode: TranslationFailureCode? = null,
        val failureHttpCode: Int? = null,
        val committed: Boolean = false,
    )

    private fun PageAttempt.chapterFailureCode(): TranslationFailureCode? = failureCode ?: when (kind) {
        AttemptKind.PARTIAL -> TranslationFailureCode.OCR_PENDING
        AttemptKind.NO_ORIGINAL -> TranslationFailureCode.ORIGINAL_MISSING
        AttemptKind.SOURCE_AMBIGUOUS -> TranslationFailureCode.ORIGINAL_AMBIGUOUS
        AttemptKind.FAILED -> TranslationFailureCode.UNKNOWN
        else -> null
    }

    private data class PreparedInput(
        val decoded: PageDecode.Ok,
        val journal: PartialPageStore.State?,
        val expectedPageSha256: String,
        val keepExistingOriginal: Boolean,
        val wasPending: Boolean,
        val preservedOriginal: UniFile? = null,
        val sourceToken: SourceToken,
    )

    private data class SourceToken(val epoch: String?, val processFence: Long)

    private fun capturedStore(chapterDir: UniFile): CapturedSourceStore? = existingMaterialsDir(chapterDir)?.let {
        CapturedSourceStore(CapturedSourceUniFileIo(context, chapterDir, it))
    }

    private class PageLockMaterialsSnapshot(
        val dir: UniFile,
        val allFiles: Map<String, UniFile>,
        val captureFiles: Map<String, UniFile>,
        val captureNames: Set<String>,
        val partialNames: Set<String>,
    ) {
        val allNames: Set<String> get() = allFiles.keys
        fun asPreloadedPair(): Pair<UniFile, Pair<Set<String>, Set<String>>> = dir to (captureNames to partialNames)
    }

    private fun snapshotPageLockMaterials(chapterDir: UniFile): PageLockMaterialsSnapshot? {
        val matDir = existingMaterialsDir(chapterDir) ?: return null
        LocalChapterStorage.requireContainedDirectory(
            chapterDir,
            matDir,
            expectedName = matDir.name,
            allowDotFile = true,
            message = "Invalid translation materials directory",
        )
        val allFiles = NightSourceRevision.inventory(matDir)
        if (allFiles.isEmpty()) {
            return PageLockMaterialsSnapshot(matDir, allFiles, emptyMap(), emptySet(), emptySet())
        }
        val captureFiles = LinkedHashMap<String, UniFile>()
        val partialNames = LinkedHashSet<String>()
        for ((fileName, file) in allFiles) {
            if (fileName.startsWith("capture-")) captureFiles[fileName] = file
            if (fileName.startsWith("partial-")) partialNames += fileName
        }
        return PageLockMaterialsSnapshot(matDir, allFiles, captureFiles, captureFiles.keys, partialNames)
    }

    private fun hasAnyWipInPartialNames(partialNames: Set<String>): Boolean =
        partialNames.any { it.endsWith(".wip") }

    private fun sourceToken(chapterDir: UniFile, page: UniFile, name: String): SourceToken =
        sourceTokenWithSnapshot(chapterDir, page, name, null)

    private fun sourceTokenWithSnapshot(
        chapterDir: UniFile,
        page: UniFile,
        name: String,
        preloadedSnapshot: PageLockMaterialsSnapshot?,
    ): SourceToken {
        val epoch = if (preloadedSnapshot != null) {
            NightSourceRevision.capturedEpoch(preloadedSnapshot.captureFiles, name, preloadedSnapshot.captureNames)
        } else {
            capturedStore(chapterDir)?.sourceEpoch(name)
        }
        return SourceToken(epoch, captureFences[PageIdentity.fromUri(page.uri)] ?: 0L)
    }

    private fun verifySourceToken(
        chapterDir: UniFile,
        page: UniFile,
        name: String,
        expected: SourceToken,
        preloadedSnapshot: PageLockMaterialsSnapshot? = null,
    ) {
        check(sourceTokenWithSnapshot(chapterDir, page, name, preloadedSnapshot) == expected) {
            "Captured source changed during processing"
        }
    }

    /** The caller holds this page's lock. Shares one capture scan when no recovery is needed. */
    private suspend fun recoverAndSourceTokenLocked(
        chapterDir: UniFile,
        page: UniFile,
        name: String,
        preloadedCaptureNames: Set<String>? = null,
        onRecovered: () -> Unit = {},
    ): SourceToken {
        val store = capturedStore(chapterDir)
        val epoch = if (store == null) {
            null
        } else {
            val state = store.pageState(name, preloadedCaptureNames)
            if (!state.hasPending) {
                state.epoch
            } else {
                recoverPendingCaptureLocked(chapterDir, page, name, store)
                onRecovered()
                store.sourceEpoch(name)
            }
        }
        return SourceToken(epoch, captureFences[PageIdentity.fromUri(page.uri)] ?: 0L)
    }

    /** The caller holds this page's lock. A failed recapture invalidates old inference too. */
    private suspend fun recoverCapturedSourceLocked(chapterDir: UniFile, page: UniFile, name: String) {
        val store = capturedStore(chapterDir) ?: return
        if (!store.hasPending(name)) return
        recoverPendingCaptureLocked(chapterDir, page, name, store)
    }

    private suspend fun recoverPendingCaptureLocked(
        chapterDir: UniFile,
        page: UniFile,
        name: String,
        store: CapturedSourceStore,
    ) {
        captureFences[PageIdentity.fromUri(page.uri)] = captureFenceSequence.incrementAndGet()
        withContext(NonCancellable) {
            manifestMutex.withLock {
                val directory = materialsDir(chapterDir) ?: throw java.io.IOException("Cannot fence capture recovery")
                val mutation = NightSourceRevision.begin(
                    context,
                    chapterDir,
                    directory,
                    name,
                    allowUnsettledCapture = true,
                )
                store.recover(name) { complete -> setCapturedPageCompletionLocked(chapterDir, name, complete) }
                mutation.committed()
            }
        }
    }

    /** Caller owns page lock then manifest lock. Verify the raw union, never a masking overlay. */
    private fun setCapturedPageCompletionLocked(chapterDir: UniFile, name: String, complete: Boolean) {
        val current = CompletionManifestCodec.resolve(readManifestFiles(chapterDir))
        val replacement = if (complete) current + name else current - name
        writeManifest(chapterDir, replacement)
        check(CompletionManifestCodec.resolve(readManifestFiles(chapterDir)) == replacement) {
            "Cannot verify captured page completion transition"
        }
    }

    /** Explicit user recapture: archive the old generation before replacing source and display. */
    suspend fun replaceCapturedSource(chapterDir: UniFile, pageName: String, encodedPng: ByteArray) {
        withContext(Dispatchers.IO) {
            require(pageName.isNotBlank() && pageName != "." && pageName != "..")
            require(pageName.toByteArray(Charsets.UTF_8).size <= 1024)
            require(pageName.none { it == '/' || it == '\\' || it.code < 32 || it.code == 127 })
            require(OriginalMaterial.extension(pageName).equals("png", ignoreCase = true)) {
                "Recapture requires an existing PNG page"
            }
            check(encodedPng.isNotEmpty() && encodedPng.size <= MAX_PAGE_BYTES) { "Invalid capture size" }
            val bytes = encodedPng.copyOf()
            check(bytes.size >= 8 && bytes.copyOfRange(0, 8).contentEquals(CAPTURE_PNG_SIGNATURE)) {
                "Capture is not a PNG image"
            }
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            check(
                bounds.outMimeType == "image/png" && PageSizeCap.check(bounds.outWidth, bounds.outHeight) ==
                    PageSizeCap.Verdict.Ok,
            ) { "Capture dimensions exceed the supported image bounds" }
            val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                ?: throw java.io.IOException("Cannot decode captured PNG")
            decoded.recycle()
            LocalChapterStorage.requireDirectory(chapterDir, "Invalid capture chapter directory")
            val page = findChild(chapterDir, pageName, dotFile = false)
                ?: throw java.io.IOException("Existing capture page is missing")
            pageLock(page).withLock {
                captureFences[PageIdentity.fromUri(page.uri)] = captureFenceSequence.incrementAndGet()
                try {
                    checkNotNull(selectedChapterImage(chapterDir, pageName))
                } catch (conflict: PageMaterialNameConflict) {
                    throw IllegalStateException("Capture page shares materials with another image", conflict)
                }
                recoverCapturedSourceLocked(chapterDir, page, pageName)
                manifestMutex.withLock {
                    // Read/recover all authoritative OCR state before archiving or mutating files.
                    loadJournal(chapterDir, pageName)
                    readDonePages(chapterDir)
                    val previousComplete = pageName in CompletionManifestCodec.resolve(readManifestFiles(chapterDir))
                    val directory = materialsDir(chapterDir) ?: throw java.io.IOException("Cannot archive capture")
                    val names = directory.listFiles()?.mapNotNullTo(linkedSetOf()) { file ->
                        val entryName = file.name ?: throw java.io.IOException("Capture material has no name")
                        entryName.takeIf { LocalChapterStorage.isContainedFile(directory, file, entryName, true) }
                    } ?: throw java.io.IOException("Cannot list capture materials")
                    val store = CapturedSourceStore(CapturedSourceUniFileIo(context, chapterDir, directory))
                    val coroutineContext = kotlinx.coroutines.currentCoroutineContext()
                    val mutation = NightSourceRevision.begin(context, chapterDir, directory, pageName)
                    try {
                        store.replace(
                            pageName,
                            bytes,
                            capturedMaterialNames(pageName, names),
                            previousComplete,
                            setComplete = { complete ->
                                setCapturedPageCompletionLocked(chapterDir, pageName, complete)
                            },
                            checkCancellation = { coroutineContext.ensureActive() },
                        )
                        mutation.committed()
                    } catch (failure: Exception) {
                        // The capture store verifies its rollback itself. Only settled canonical
                        // history can lift pending; an unresolved prepare leaves it revoked.
                        NightSourceRevision.settleFailure(failure) {
                            if (!store.hasPending(pageName)) mutation.committed()
                        }
                        throw failure
                    }
                }
            }
        }
    }

    /** A deleted filename can still own an original, a completion entry or a recovery journal. */
    internal fun capturePageSlots(
        chapterDir: UniFile,
        children: Array<out UniFile> = requireNotNull(chapterDir.listFiles()),
    ): CapturePageSlots {
        LocalChapterStorage.requireDirectory(chapterDir, "Invalid capture chapter directory")
        val names = children.map { requireNotNull(it.name) }
        val materials = children.firstOrNull { it.name == MATERIALS_DIR }?.let { directory ->
            LocalChapterStorage.requireContainedDirectory(chapterDir, directory, MATERIALS_DIR)
            requireNotNull(directory.listFiles()).mapNotNullTo(HashSet()) { file ->
                val entryName = requireNotNull(file.name)
                entryName.takeIf { LocalChapterStorage.isContainedFile(directory, file, entryName, true) }
            }
        }.orEmpty()
        val completed = if (names.any { it.startsWith(MARKER) }) {
            CompletionManifestCodec.resolve(readManifestFiles(chapterDir))
        } else {
            emptySet()
        }
        val errorPages = if (ERRORS_FILE in names) {
            synchronized(errorsFileLock) {
                readErrorLinesForUpdate(chapterDir)
            }.map { line ->
                line.removePrefix("$NIGHT_ERROR_PREFIX\t").substringBefore('\t')
            }
        } else {
            emptyList()
        }
        return CapturePageSlots(names + completed + errorPages, materials)
    }

    internal inner class CapturePageSlots(private val names: List<String>, private val materials: Set<String>) {
        private val occupiedStems = names.mapTo(HashSet()) { it.substringBeforeLast('.').lowercase() }.apply {
            for (material in materials) {
                val stem = material.lowercase().substringBefore(".orig.", "")
                if (stem.isNotEmpty()) add(stem)
            }
        }

        fun reserved(name: String): Boolean {
            if (name.substringBeforeLast('.').lowercase() in occupiedStems) return true
            if (materials.isEmpty()) return false
            return capturedMaterialNames(name, materials).isNotEmpty() ||
                CapturedSourceStore.hasArtifacts(name, materials) || NightSourceRevision.fileName(name) in materials ||
                materials.any { NightPolicy.belongsTo(it, name) }
        }

        fun nextPageNumber(): Int {
            var number = (names.asSequence() + materials.asSequence()).mapNotNull {
                it.substringBefore('.').substringBefore('!').substringBefore('~').toIntOrNull()
            }.maxOrNull()?.coerceAtLeast(0) ?: 0
            while (number < Int.MAX_VALUE) {
                number++
                if (!reserved("%03d.png".format(Locale.US, number))) return number
            }
            throw java.io.IOException("No capture page number available")
        }
    }

    private fun capturedMaterialNames(pageName: String, names: Set<String>): Set<String> {
        val base = OriginalMaterial.base(pageName)
        val originalNames = listOf(OriginalMaterial.exactName(pageName), OriginalMaterial.legacyName(pageName))
            .flatMap { listOf(it, it + OriginalMaterial.TMP_SUFFIX, it + OriginalMaterial.INFLIGHT_SUFFIX) }
        val exactNames = setOf(
            "$base.json",
            "$base$MASK_SUFFIX",
            NightTextBoxes.fileName(pageName),
            PageProcessingSummaryCodec.exactName(pageName),
        ) +
            NightPages.artifactNames(pageName).flatMap { listOf(it, NightPages.tmpName(it)) }
        return names.filterTo(linkedSetOf()) { name ->
            exactNames.any { it.equals(name, ignoreCase = true) } ||
                originalNames.any { it.equals(name, ignoreCase = true) } ||
                NightPages.parseRulesStamp(name)?.first == pageName
        } + PartialPageStore.artifactNames(pageName, names)
    }

    private fun ambiguousSourceAttempt() = PageAttempt(
        AttemptKind.SOURCE_AMBIGUOUS,
        error = "Cannot verify the current page against its saved original. Restore the original before retrying.",
    )

    /** Inference runs outside the page lock; source digest and journal revision bind its commit. */
    private suspend fun translateStoredPage(
        chapterDir: UniFile,
        key: MangaGlossaryKey?,
        pageFile: UniFile,
        method: String,
        forceRetranslate: Boolean,
        keepMaterials: Boolean,
        nightOnly: Boolean,
        chapterSetup: TranslationEngineService.ChapterModelSetup? = null,
        shouldStop: () -> Boolean,
    ): PageAttempt {
        val name = pageFile.name ?: return PageAttempt(
            AttemptKind.FAILED,
            failureCode = TranslationFailureCode.STORAGE,
        )
        var prepared: PreparedInput? = null
        var result: PageResult? = null
        var borrowedAnalysis: PageAnalysis? = null
        // Preparation and commit operate on local authorities; an inference exception is not
        // evidence of a storage failure or a particular transport problem.
        var exceptionCode = TranslationFailureCode.STORAGE
        try {
            val input = pageLock(pageFile).withPreparationLock(shouldStop, onStop = {
                return PageAttempt(AttemptKind.STOPPED)
            }) {
                LocalChapterStorage.requireContainedFile(chapterDir, pageFile, name)
                val token = recoverAndSourceTokenLocked(chapterDir, pageFile, name)
                val journal = loadJournal(chapterDir, name)
                val alreadyDone = name in readDonePages(chapterDir)
                if (!forceRetranslate && alreadyDone) return PageAttempt(AttemptKind.ALREADY_DONE)
                var detachedOriginal: Pair<UniFile, Boolean>? = null
                val existingMaterials = existingMaterialsDir(chapterDir)
                val kept = if (journal != null) {
                    existingMaterials?.let { findChild(it, journal.original.name) } ?: run {
                        exceptionCode = TranslationFailureCode.ORIGINAL_MISSING
                        throw java.io.IOException("Missing journal original")
                    }
                } else if (alreadyDone) {
                    ownOutputOriginal(chapterDir, pageFile, name)
                } else {
                    if (!recoverInterrupted(chapterDir, pageFile, name)) {
                        return PageAttempt(
                            AttemptKind.FAILED,
                            error = "Cannot recover previous page replacement",
                            failureCode = TranslationFailureCode.STORAGE,
                        )
                    }
                    // Missing records cannot authorize replacing a source: the visible page
                    // could be our old output or an externally replaced, unrelated image.
                    detachedOriginal = existingMaterials?.let { findOriginalMaterial(it, name) }
                    detachedOriginal?.first
                }
                // Legacy completion does not prove that the displayed pixels are an OCR source.
                // Never promote a completed display to a replacement original when its source is missing.
                if (kept == null && alreadyDone) {
                    return PageAttempt(AttemptKind.NO_ORIGINAL)
                }
                val sourceParent = if (kept != null) checkNotNull(existingMaterials) else chapterDir
                val source = kept ?: pageFile
                if (shouldStop()) return PageAttempt(AttemptKind.STOPPED)
                when (
                    val decoded = decodePageCapped(
                        sourceParent,
                        source,
                        allowDotFile = kept != null,
                        forTranslation = true,
                    )
                ) {
                    is PageDecode.TooLarge -> {
                        val targetSha256 = if (kept ==
                            null
                        ) {
                            decoded.sha256
                        } else {
                            PartialPageStore.sha256(readPageBytes(chapterDir, pageFile, allowDotFile = false))
                        }
                        if (detachedOriginal != null && decoded.sha256 != targetSha256) return ambiguousSourceAttempt()
                        return completeUnchangedPageLocked(
                            chapterDir, pageFile, journal, targetSha256,
                            kept, decoded.sha256, AttemptKind.TOO_LARGE, null,
                            PageSizeCap.tooLargeReason(decoded.width, decoded.height), !forceRetranslate, shouldStop,
                            token,
                        )
                    }
                    is PageDecode.Unreadable -> return PageAttempt(
                        AttemptKind.FAILED,
                        error = decoded.reason,
                        failureCode = decoded.failureCode,
                    )
                    is PageDecode.Ok -> {
                        val targetSha256 = try {
                            val displayBytes = if (kept == null) {
                                null
                            } else {
                                readPageBytes(chapterDir, pageFile, allowDotFile = false)
                            }
                            val targetSha = displayBytes?.let { PartialPageStore.sha256(it) } ?: decoded.sha256
                            val detached = detachedOriginal
                            if (detached != null && decoded.sha256 != targetSha &&
                                (
                                    detached.second ||
                                        !encodeStoredPage(
                                            chapterDir,
                                            pageFile,
                                            decoded.bitmap,
                                        ).contentEquals(displayBytes!!)
                                    )
                            ) {
                                decoded.bitmap.recycle()
                                return ambiguousSourceAttempt()
                            }
                            targetSha
                        } catch (failure: Throwable) {
                            decoded.bitmap.recycle()
                            throw failure
                        }
                        prepared = PreparedInput(
                            decoded,
                            journal,
                            targetSha256,
                            kept != null,
                            !alreadyDone,
                            kept,
                            token,
                        )
                        prepared!!
                    }
                }
            }
            val bitmap = input.decoded.bitmap
            val previous = input.journal
            if (previous != null && !previous.complete) {
                val progress = OcrProgressCodec.decode(previous.progressPayload, bitmap.width, bitmap.height)
                check(progress.hasPending) { "Pending journal contains no unresolved OCR groups" }
                val bytes = partialStore(chapterDir)!!.readRawMask(previous)
                val mask = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                    ?: throw java.io.IOException("Cannot decode saved original OCR mask")
                try {
                    borrowedAnalysis = PageAnalysis(mask, progress.toTextRegions(), progress)
                } catch (failure: Throwable) {
                    mask.recycle()
                    throw failure
                }
            }
            exceptionCode = TranslationFailureCode.UNKNOWN
            val inference = runTranslationUntilStopped(
                shouldStop,
                { operation: StoredPageResult -> recyclePageResult(operation.result) },
            ) {
                engineService.translateStoredPage(
                    bitmap,
                    borrowedAnalysis,
                    previous?.safeContextPayload,
                    method,
                    chapterSetup,
                    key,
                )
            } ?: return PageAttempt(AttemptKind.STOPPED)
            result = inference.result
            exceptionCode = TranslationFailureCode.STORAGE
            return when (val pageResult = result!!) {
                is PageResult.Translated -> persistStoredResult(
                    chapterDir, pageFile, input, pageResult.page, pageResult.analysis, pageResult.stats,
                    method, false, keepMaterials, nightOnly, inference.contextPayload,
                )
                is PageResult.Partial -> persistStoredResult(
                    chapterDir, pageFile, input, pageResult.page, pageResult.analysis, pageResult.stats,
                    method, true, true, false, inference.contextPayload,
                )
                is PageResult.Skipped -> {
                    if (input.keepExistingOriginal && (previous?.complete != false || inference.restarted)) {
                        // A fresh pass can intentionally keep every region or detect no text.
                        // Replace any previous translated display with the preserved source and
                        // bind its final analysis to the new context, including completed legacy
                        // pages and journals. Same-context pending resumes cannot skip old work.
                        persistStoredResult(
                            chapterDir, pageFile, input, bitmap, checkNotNull(pageResult.analysis), pageResult.stats,
                            method, false, keepMaterials, nightOnly, inference.contextPayload,
                            skipped = true,
                        )
                    } else if (previous != null && !previous.complete) {
                        PageAttempt(
                            AttemptKind.PARTIAL,
                            pageResult.stats,
                            "OCR_PENDING: preserved progress still needs recognition",
                        )
                    } else {
                        pageLock(pageFile).withLock {
                            completeUnchangedPageLocked(
                                chapterDir, pageFile, previous, input.expectedPageSha256,
                                input.preservedOriginal, input.decoded.sha256, AttemptKind.SKIPPED,
                                pageResult.stats, null, !forceRetranslate, shouldStop,
                                input.sourceToken,
                                PageProcessingOutcome.fromProgress(
                                    pageResult.analysis?.progress,
                                    pageResult.stats.lines,
                                    skipped = true,
                                ),
                                inference.contextPayload,
                            )
                        }
                    }
                }
                is PageResult.Failed -> {
                    val code = inference.setupFailure ?: pageResult.failure?.let {
                        TranslationFailureCode.fromProcessingFailure(it)
                    }
                    val httpCode = if (inference.setupFailure == null) {
                        extractSafeTranslateHttpCode(pageResult.failure, pageResult.reason)
                    } else {
                        null
                    }
                    PageAttempt(
                        AttemptKind.FAILED,
                        error = pageResult.reason,
                        failureCode = code ?: TranslationFailureCode.UNKNOWN,
                        diagnosticCode = code,
                        failureHttpCode = httpCode,
                    )
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            logcat(LogPriority.WARN, failure) { "Page translation failed without discarding preserved progress: $name" }
            return PageAttempt(
                AttemptKind.FAILED,
                stats = when (val attempted = result) {
                    is PageResult.Translated -> attempted.stats
                    is PageResult.Partial -> attempted.stats
                    is PageResult.Skipped -> attempted.stats
                    else -> null
                },
                error = safePageFailureSummary(failure),
                failureCode = exceptionCode,
            )
        } finally {
            result?.let(::recyclePageResult)
            borrowedAnalysis?.mask?.let { if (!it.isRecycled) it.recycle() }
            prepared?.decoded?.bitmap?.let { if (!it.isRecycled) it.recycle() }
        }
    }

    /** Caller owns the page lock; never acquire it while holding the chapter's state mutex. */
    private suspend fun completeUnchangedPageLocked(
        chapterDir: UniFile,
        pageFile: UniFile,
        journal: PartialPageStore.State?,
        expectedPageSha256: String,
        preservedOriginal: UniFile?,
        sourceSha256: String,
        kind: AttemptKind,
        stats: li.joye.yakuyomi.engine.PageStats?,
        error: String?,
        commitCompletion: Boolean,
        shouldStop: () -> Boolean,
        expectedSourceToken: SourceToken,
        processingOutcome: PageProcessingOutcome? = null,
        safeContextPayload: String? = null,
    ): PageAttempt {
        val coroutineContext = kotlinx.coroutines.currentCoroutineContext()
        coroutineContext.ensureActive()
        if (shouldStop()) return PageAttempt(AttemptKind.STOPPED, stats)
        val name = pageFile.name ?: throw java.io.IOException("Missing page name")
        verifySourceToken(chapterDir, pageFile, name, expectedSourceToken)
        val latest = loadJournal(chapterDir, name)
        check(latest?.revision == journal?.revision) { "Stale unchanged-page classification" }
        val currentSha256 = PartialPageStore.sha256(readPageBytes(chapterDir, pageFile, allowDotFile = false))
        check(currentSha256 == expectedPageSha256) {
            "Page changed during classification"
        }
        preservedOriginal?.let {
            val matDir = existingMaterialsDir(chapterDir)
                ?: throw java.io.IOException("Missing page materials directory")
            check(PartialPageStore.sha256(readPageBytes(matDir, it, allowDotFile = true)) == sourceSha256) {
                "Preserved source changed during classification"
            }
        }
        coroutineContext.ensureActive()
        if (shouldStop()) return PageAttempt(AttemptKind.STOPPED, stats)
        if (commitCompletion) {
            commitManifest(chapterDir, setOf(name))
            if (error == null) clearCompletedPageErrorLocked(chapterDir, name)
        }
        processingOutcome?.let {
            saveProcessingSummaryLocked(
                chapterDir,
                name,
                sourceSha256,
                expectedPageSha256,
                expectedSourceToken,
                latest?.revision,
                safeContextPayload,
                it,
            )
        }
        return PageAttempt(kind, stats, error, skipReason = processingOutcome?.reason)
    }

    private suspend fun persistStoredResult(
        chapterDir: UniFile,
        pageFile: UniFile,
        input: PreparedInput,
        output: Bitmap,
        analysis: PageAnalysis?,
        stats: li.joye.yakuyomi.engine.PageStats,
        method: String,
        partial: Boolean,
        keepMaterials: Boolean,
        nightOnly: Boolean,
        safeContextPayload: String? = null,
        skipped: Boolean = false,
    ): PageAttempt = pageLock(pageFile).withLock {
        persistStoredResultLocked(
            chapterDir = chapterDir,
            pageFile = pageFile,
            input = input,
            output = output,
            analysis = analysis,
            stats = stats,
            method = method,
            partial = partial,
            keepMaterials = keepMaterials,
            nightOnly = nightOnly,
            safeContextPayload = safeContextPayload,
            skipped = skipped,
            preVerified = false,
        )
    }

    private fun PageProgress.hasTranslatedRegions(): Boolean =
        regions.any { it.state == li.joye.yakuyomi.engine.RegionState.TRANSLATED }

    /** Caller holds [pageLock] for [pageFile]. */
    private suspend fun persistStoredResultLocked(
        chapterDir: UniFile,
        pageFile: UniFile,
        input: PreparedInput,
        output: Bitmap,
        analysis: PageAnalysis?,
        stats: li.joye.yakuyomi.engine.PageStats,
        method: String,
        partial: Boolean,
        keepMaterials: Boolean,
        nightOnly: Boolean,
        safeContextPayload: String? = null,
        skipped: Boolean = false,
        preVerified: Boolean = false,
        capturedPreviousOutputBytes: ByteArray? = null,
        preloadedMaterials: PageLockMaterialsSnapshot? = null,
    ): PageAttempt {
        val name = pageFile.name ?: throw java.io.IOException("Missing page name")
        val coroutineContext = kotlinx.coroutines.currentCoroutineContext()
        var materialsSnapshot = preloadedMaterials ?: snapshotPageLockMaterials(chapterDir)
        if (!preVerified) {
            LocalChapterStorage.requireContainedFile(chapterDir, pageFile, name)
            verifySourceToken(chapterDir, pageFile, name, input.sourceToken, materialsSnapshot)
        }
        val latest = if (preVerified) {
            input.journal
        } else {
            val hadWip = materialsSnapshot?.let { hasAnyWipInPartialNames(it.partialNames) } == true
            loadJournal(chapterDir, name, preloadedSnapshot = materialsSnapshot).also {
                if (hadWip) materialsSnapshot = snapshotPageLockMaterials(chapterDir)
            }
        }
        check(output.width == input.decoded.bitmap.width && output.height == input.decoded.bitmap.height) {
            "Translation output dimensions changed"
        }
        check(latest?.revision == input.journal?.revision) { "Stale page translation revision" }
        if (!preVerified && input.wasPending &&
            name in readDonePages(chapterDir, materialsSnapshot?.asPreloadedPair())
        ) {
            return PageAttempt(AttemptKind.ALREADY_DONE, stats)
        }
        val previousOutputBytes = if (preVerified && capturedPreviousOutputBytes != null) {
            capturedPreviousOutputBytes
        } else {
            readPageBytes(chapterDir, pageFile, allowDotFile = false).also {
                check(PartialPageStore.sha256(it) == input.expectedPageSha256) {
                    "Page changed during translation"
                }
            }
        }
        val materialDir = materialsSnapshot?.dir
            ?: materialsDir(chapterDir)
            ?: throw java.io.IOException("Cannot preserve page materials")
        val knownSourceBytes = previousOutputBytes.takeIf { input.expectedPageSha256 == input.decoded.sha256 }
        val saved = if (latest != null || input.keepExistingOriginal) {
            (
                input.preservedOriginal?.takeIf {
                    LocalChapterStorage.isContainedFile(materialDir, it, allowDotFile = true)
                }
                    ?: materialsSnapshot?.allFiles?.get(OriginalMaterial.exactName(name))
                    ?: findChild(materialDir, OriginalMaterial.exactName(name))
                )?.let { SavedOriginal(it, null) }
        } else {
            saveOriginalBytes(
                chapterDir,
                pageFile,
                knownSourceBytes = knownSourceBytes,
                existingMaterialsSnapshot = materialsSnapshot,
            )
        } ?: throw java.io.IOException("Cannot preserve exact original")
        val originalBytes = readPageBytes(materialDir, saved.file, allowDotFile = true)
        val originalMatches = if (knownSourceBytes != null) {
            originalBytes.contentEquals(knownSourceBytes)
        } else {
            PartialPageStore.sha256(originalBytes) == input.decoded.sha256
        }
        check(originalMatches && originalBytes.size.toLong() == input.decoded.length) {
            "Original changed during translation"
        }
        val journaled = partial || latest != null || (input.keepExistingOriginal && analysis?.progress != null)
        var committedJournal: PartialPageStore.State? = null
        var preEncodedMask: ByteArray? = null
        val displaySha256: String
        if (journaled) {
            val resumableAnalysis = checkNotNull(analysis) { "Missing resumable OCR analysis" }
            val progress = checkNotNull(resumableAnalysis.progress) { "Missing resumable OCR progress" }
            progress.validateFor(input.decoded.bitmap.width, input.decoded.bitmap.height)
            check(progress.hasPending == partial) { "OCR result completion disagrees with its progress" }
            val rawMask = encodeRawMask(resumableAnalysis.mask)
            preEncodedMask = rawMask
            val descriptor = latest?.original ?: PartialPageStore.Original(
                saved.file.name!!,
                input.decoded.sha256,
                input.decoded.length,
                when {
                    !input.keepExistingOriginal -> PartialPageStore.OriginalProvenance.EXACT_BYTES
                    OriginalMaterial.extension(name).equals("webp", ignoreCase = true) ->
                        PartialPageStore.OriginalProvenance.WEBP_COMPATIBLE_UNKNOWN
                    saved.file.name.equals(OriginalMaterial.exactName(name), ignoreCase = true) ->
                        PartialPageStore.OriginalProvenance.EXACT_BYTES
                    else -> PartialPageStore.OriginalProvenance.LEGACY_REENCODED
                },
            )
            // No rendered region: keep the verified source encoding, including JPEG metadata and pixels.
            val encodedOutput = if ((skipped || !progress.hasTranslatedRegions()) &&
                descriptor.canRestoreBytesTo(name)
            ) {
                originalBytes
            } else {
                encodeStoredPage(chapterDir, pageFile, output)
            }
            val journalStore = PartialPageStore.forUniFile(
                context,
                chapterDir,
                materialDir,
                preloadedCaptureFiles = materialsSnapshot?.captureFiles,
            )
            committedJournal = journalStore.commit(
                name,
                descriptor,
                output.width,
                output.height,
                OcrProgressCodec.encode(progress),
                encodedOutput,
                rawMask,
                input.journal?.revision,
                !partial,
                initialBaseline = if (latest == null && input.expectedPageSha256 != input.decoded.sha256) {
                    PartialPageStore.InitialBaseline(previousOutputBytes, input.expectedPageSha256)
                } else {
                    null
                },
                safeContextPayload = safeContextPayload,
                reuseIdenticalPartial = true,
                preloadedPartialNames = materialsSnapshot?.partialNames,
                checkCancellation = { coroutineContext.ensureActive() },
            )
            displaySha256 = committedJournal.outputSha256
        } else {
            coroutineContext.ensureActive()
            val encodedOutput = encodeStoredPage(chapterDir, pageFile, output)
            writeBackOrRestore(
                chapterDir,
                pageFile,
                saved,
                previousOutputBytes,
                encodedOutput,
                preloadedCaptureFiles = materialsSnapshot?.captureFiles,
            )
            displaySha256 = PartialPageStore.sha256(encodedOutput)
        }
        invalidateNightPage(materialDir, name, preloadedMaterialNames = materialsSnapshot?.allNames)
        val materialsWarning = if ((keepMaterials || journaled) && analysis != null) {
            saveMaterials(
                chapterDir,
                name,
                input.decoded.bitmap,
                analysis,
                method,
                true,
                preEncodedMask,
                preloadedSnapshot = materialsSnapshot,
            )
        } else if (nightOnly && analysis != null) {
            saveNightMaterials(
                chapterDir,
                pageFile,
                name,
                analysis,
                output.width,
                output.height,
                preloadedSnapshot = materialsSnapshot,
            )
        } else {
            null
        }
        // Pending journals override old manifest checkpoints. A final journal is independently
        // durable, so a failed legacy manifest update must not hide an already committed image.
        var warning = materialsWarning
        if (!partial) {
            if (journaled) {
                try {
                    commitManifest(chapterDir, setOf(name))
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Error) {
                    throw e
                } catch (_: Exception) {
                    warning = warning ?: "Completed journal saved; legacy completion manifest update failed"
                }
            } else {
                commitManifest(chapterDir, setOf(name))
            }
        }
        val inflightName = OriginalMaterial.inflightName(name)
        val inflightFile = saved.marker
            ?: if (materialsSnapshot == null || inflightName in materialsSnapshot!!.allNames) {
                materialDir.findFile(inflightName)
            } else {
                null
            }
        deleteFileOnly(
            materialDir,
            inflightFile,
            inflightName,
        )
        val error = if (partial) {
            "OCR_PENDING: ${analysis!!.progress!!.pendingRegionIds.size} region(s) need recognition; " +
                "retry uses preserved original"
        } else {
            null
        }
        if (partial) {
            recordSinglePageError(chapterDir, name, error!!)
        } else {
            clearCompletedPageErrorLocked(chapterDir, name)
        }
        val processing = PageProcessingOutcome.fromProgress(analysis?.progress, stats.lines, skipped)
        saveProcessingSummaryLocked(
            chapterDir,
            name,
            input.decoded.sha256,
            displaySha256,
            input.sourceToken,
            committedJournal?.revision,
            safeContextPayload,
            processing,
            knownMaterialDir = materialDir,
            knownExistingMaterialNames = materialsSnapshot?.allNames,
        )
        return PageAttempt(
            if (partial) AttemptKind.PARTIAL else AttemptKind.TRANSLATED,
            stats,
            error,
            warning,
            displayChanged = displaySha256 != input.expectedPageSha256,
            skipReason = processing.reason.takeIf { skipped },
            committed = true,
        )
    }

    /** Optional observations never authorize completion or turn a committed page into a failure. */
    private fun saveProcessingSummaryLocked(
        chapterDir: UniFile,
        name: String,
        sourceSha256: String,
        displaySha256: String,
        token: SourceToken,
        journalRevision: String?,
        safeContextPayload: String?,
        outcome: PageProcessingOutcome,
        knownMaterialDir: UniFile? = null,
        knownExistingMaterialNames: Set<String>? = null,
    ) {
        try {
            val directory = knownMaterialDir ?: materialsDir(chapterDir) ?: return
            val store = processingSummaryStore(chapterDir, directory, knownExistingMaterialNames)
            val binding = PageProcessingBinding(
                pageNameSha256 = PartialPageStore.sha256(name.toByteArray(Charsets.UTF_8)),
                sourceSha256 = sourceSha256,
                displaySha256 = displaySha256,
                sourceTokenSha256 = processingSourceDigest(token.epoch),
                journalRevision = journalRevision,
                contextSha256 = safeContextPayload?.let { StoredTranslationContext.decode(it).semanticFingerprint },
            )
            store.writeBestEffort(name, PageProcessingRecord(binding, outcome, System.currentTimeMillis()))
        } catch (exception: Exception) {
            if (exception is CancellationException) throw exception
            // No recognized text, page path or server configuration is logged for this optional record.
        }
    }

    private fun processingSummaryStore(
        chapterDir: UniFile,
        directory: UniFile,
        knownExistingMaterialNames: Set<String>? = null,
    ): PageProcessingSummaryStore {
        val io = CapturedSourceUniFileIo(context, chapterDir, directory)
        var writeAttempted = false
        return PageProcessingSummaryStore(
            readBytes = { name -> io.readMaterial(name, PageProcessingSummaryCodec.MAX_BYTES) },
            writeBytes = { name, bytes ->
                writeAttempted = true
                check(io.replaceMaterial(name, bytes)) { "Cannot write processing summary" }
            },
            delete = { name ->
                if (!writeAttempted && knownExistingMaterialNames != null && name !in knownExistingMaterialNames) {
                    // Snapshot under pageLock already proved no prior summary file existed.
                } else {
                    check(io.deleteMaterial(name)) { "Cannot retire processing summary" }
                }
            },
        )
    }

    // Only the persistent epoch belongs in an on-disk identity. The process fence still guards
    // inference commits, but resets on process restart and must not invalidate historical records.
    private fun processingSourceDigest(epoch: String?): String =
        PartialPageStore.sha256(("processing-source-v1:" + (epoch ?: "uncaptured")).toByteArray(Charsets.UTF_8))

    /** Explicit, read-only Reader query. Never recover journals, load models or consult current settings. */
    suspend fun getPageProcessingDetails(pageFile: UniFile): PageProcessingDetails? = withContext(Dispatchers.IO) {
        try {
            val chapter = pageFile.parentFile ?: pageFile.uri.takeIf { it.scheme == "file" }?.path
                ?.let { java.io.File(it).parentFile }?.let(UniFile::fromFile) ?: return@withContext null
            if (!LocalChapterStorage.isContainedFile(chapter, pageFile, allowDotFile = false)) return@withContext null
            readPageProcessingDetails(chapter, pageFile)
        } catch (exception: Exception) {
            if (exception is CancellationException) throw exception
            null
        }
    }

    /** SAF pages are resolved from their loader-owned chapter, not an inferred document parent. */
    suspend fun getPageProcessingDetails(chapterDir: UniFile, pageFileName: String): PageProcessingDetails? =
        withContext(Dispatchers.IO) {
            try {
                val page = findChild(chapterDir, pageFileName, dotFile = false) ?: return@withContext null
                readPageProcessingDetails(chapterDir, page)
            } catch (exception: Exception) {
                if (exception is CancellationException) throw exception
                null
            }
        }

    /** Explicit diagnostic query; it never recovers or grants completion/resume authority. */
    internal suspend fun getPageDiagnosticSnapshot(pageFile: UniFile): PageDiagnosticSnapshot? =
        withContext(Dispatchers.IO) {
            try {
                val chapter = pageFile.parentFile ?: pageFile.uri.takeIf { it.scheme == "file" }?.path
                    ?.let { java.io.File(it).parentFile }?.let(UniFile::fromFile) ?: return@withContext null
                if (!LocalChapterStorage.isContainedFile(chapter, pageFile)) return@withContext null
                readPageDiagnosticSnapshot(chapter, pageFile)
            } catch (exception: Exception) {
                if (exception is CancellationException) throw exception
                null
            }
        }

    /** SAF uses the exact chapter held by the Reader loader, as does the ordinary status query. */
    internal suspend fun getPageDiagnosticSnapshot(chapterDir: UniFile, pageFileName: String): PageDiagnosticSnapshot? =
        withContext(Dispatchers.IO) {
            try {
                val page = findChild(chapterDir, pageFileName, dotFile = false) ?: return@withContext null
                readPageDiagnosticSnapshot(chapterDir, page)
            } catch (exception: Exception) {
                if (exception is CancellationException) throw exception
                null
            }
        }

    private suspend fun readPageProcessingDetails(chapter: UniFile, pageFile: UniFile): PageProcessingDetails? {
        return try {
            pageLock(pageFile).withLock {
                readValidatedPageProcessingRecordLocked(chapter, pageFile)?.record?.let {
                    PageProcessingDetails(it.outcome, it.recordedAtEpochMs)
                }
            }
        } catch (exception: Exception) {
            if (exception is CancellationException) throw exception
            null
        }
    }

    private suspend fun readPageDiagnosticSnapshot(chapter: UniFile, pageFile: UniFile): PageDiagnosticSnapshot? = try {
        pageLock(pageFile).withLock {
            readValidatedPageProcessingRecordLocked(chapter, pageFile)?.let {
                // The additional 2MiB strict progress decode belongs only to this opt-in query.
                PageDiagnosticProjection.fromValidatedRecord(it.record, it.journal)
            }
        }
    } catch (exception: Exception) {
        if (exception is CancellationException) throw exception
        null
    }

    private data class ValidatedPageProcessingRecord(
        val record: PageProcessingRecord,
        val journal: PartialPageStore.State?,
    )

    /** Caller holds the exact page lock. No current settings or recovery operation is consulted. */
    private suspend fun readValidatedPageProcessingRecordLocked(
        chapter: UniFile,
        pageFile: UniFile,
    ): ValidatedPageProcessingRecord? {
        val name = pageFile.name ?: return null
        if (!LocalChapterStorage.isContainedFile(chapter, pageFile, name)) return null
        val directory = findMaterialsDir(chapter) ?: return null
        val bytes = CapturedSourceUniFileIo(context, chapter, directory)
            .readMaterial(PageProcessingSummaryCodec.exactName(name), PageProcessingSummaryCodec.MAX_BYTES)
            ?: return null
        val saved = PageProcessingSummaryCodec.decode(bytes) ?: return null
        val epoch = capturedStore(chapter)?.sourceEpoch(name) // Pending capture is rejected, never recovered.
        val journal = partialStore(chapter)?.currentStateInfo(name)
        val original = if (journal != null) {
            findChild(directory, journal.original.name) ?: return null
        } else {
            findOriginalMaterial(directory, name)?.first ?: pageFile
        }
        val sourceParent = if (original.uri == pageFile.uri) chapter else directory
        val sourceSha256 = processingFileSha256(sourceParent, original, allowDotFile = sourceParent === directory)
        val displaySha256 = if (original.uri == pageFile.uri) {
            sourceSha256
        } else {
            processingFileSha256(chapter, pageFile, allowDotFile = false)
        }
        if (journal != null && journal.original.sha256 != sourceSha256) return null
        val expected = PageProcessingBinding(
            pageNameSha256 = PartialPageStore.sha256(name.toByteArray(Charsets.UTF_8)),
            sourceSha256 = sourceSha256,
            displaySha256 = displaySha256,
            sourceTokenSha256 = processingSourceDigest(epoch),
            journalRevision = journal?.revision,
            // Fresh unchanged pages have no journal context authority. Their checked
            // historical context stays descriptive; it is never compared to preferences.
            contextSha256 = if (journal == null) {
                saved.binding.contextSha256
            } else {
                journal.safeContextPayload?.let { StoredTranslationContext.decode(it).semanticFingerprint }
            },
        )
        return saved.takeIf {
            PageProcessingSummaryCodec.matchesPageName(name, expected) && it.binding == expected
        }?.let { ValidatedPageProcessingRecord(it, journal) }
    }

    /** A Reader status query needs a bounded digest, never another full-page byte array or bitmap. */
    private suspend fun processingFileSha256(parent: UniFile, file: UniFile, allowDotFile: Boolean): String {
        val input = openInput(parent, file, allowDotFile)
            ?: throw java.io.IOException("Cannot verify processing summary image")
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        val operationContext = kotlinx.coroutines.currentCoroutineContext()
        var length = 0L
        input.use { stream ->
            check(file.length() <= MAX_PAGE_BYTES) { "Invalid processing summary image" }
            val buffer = ByteArray(8192)
            while (true) {
                operationContext.ensureActive()
                val count = stream.read(buffer)
                if (count < 0) break
                length += count
                check(length <= MAX_PAGE_BYTES) { "Processing summary image exceeds storage bound" }
                digest.update(buffer, 0, count)
            }
        }
        check(length > 0) { "Empty processing summary image" }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun recyclePageResult(result: PageResult) {
        val page = when (result) {
            is PageResult.Translated -> result.page
            is PageResult.Partial -> result.page
            else -> null
        }
        val mask = when (result) {
            is PageResult.Translated -> result.analysis?.mask
            is PageResult.Partial -> result.analysis.mask
            is PageResult.Skipped -> result.analysis?.mask
            else -> null
        }
        page?.let { if (!it.isRecycled) it.recycle() }
        mask?.let { if (!it.isRecycled) it.recycle() }
    }

    /**
     * （目前未使用）即時翻譯舊路徑：loader 逐頁進引擎翻、靠本法逐頁落地。即時翻已改為「整章排入翻譯佇列、
     * loader 只當顯示層」（[translateChapter] 已強制存素材），故 reader 不再呼叫本法。保留：無害、可供日後線上
     * （未下載）即時翻或單頁路徑復用。
     *
     * 即時翻譯（reader 邊讀邊翻）逐頁落地：把單頁的譯圖**就地覆蓋**下載檔、並寫素材 + 記 manifest，
     * 形狀與 [translateChapter] 逐頁所做的完全一致 → 重開章節走 page-level resume（manifest 命中跳過、不重翻）、
     * 且素材齊備可不重跑 OCR/翻譯直接換去字法重繪（[reRenderPage]/[reRenderChapter]）。
     *
     * 與 [translateChapter] 的差異：
     *  - **強制存素材**：即時翻不看 [TranslationPreferences.keepMaterials] 開關——重繪一定要素材，故 [analysis] 非 null 就存。
     *  - **manifest 上鎖**：多個 [TranslatingPageLoader.loadPage] 可併發落地同章不同頁 → 讀-改-寫經 [manifestMutex] 序列化，避免互蓋掉彼此剛加的頁名。
     *
     * §11：呼叫端只在**翻譯成功**（[output] 來自 [PageResult.Translated]）時才呼叫本法 → [writeBack] 只覆蓋成功頁；
     * 失敗/略過頁不進來、下載檔維持原圖。覆蓋之前先把下載檔的位元組原樣複製成重繪源（[saveOriginalBytes]，
     * 檔名見 [OriginalMaterial]）。整段在頁鎖內（[pageLock]），跟佇列落地同一頁互斥。
     *
     * @param keepExistingOriginal true＝頁檔現在是我們自己的成品、引擎的輸入是素材裡的原圖（呼叫端用
     *   [ownOutputOriginal] 判的）→ 原圖素材原封不動，不拿頁檔（譯圖）重存。
     * @param wasPending true＝進引擎之前這頁還沒進已翻清單。落地時若已在清單裡＝佇列在這段時間把它落地了
     *   （頁檔已是譯圖、原檔已存）→ 不再蓋一次，直接回 true。
     *
     * @param chapterDir 章目錄（鬆散下載夾；即時翻本里程碑只走已下載章）。
     * @param pageFile   這一頁的下載檔（會被 [translated] 覆蓋）。
     * @param original   這頁的原圖（引擎輸入；引擎回的是新 bitmap、不會動到它）——原檔位元組複製不成時的後備重繪源。
     * @param translated 譯後圖（覆蓋 [pageFile]）。
     * @param analysis   重繪素材（遮罩 + 文字區）；非 null 才存素材（即時翻一律帶素材，見上）。
     * @param methodRaw  去字法原始字串（即時翻走 liveInpaintMethod，預設 auto_whole），存進素材 json 供重繪 round-trip。
     * @return 是否落地成功（覆蓋 + 記 manifest 成功）。best-effort：包 runCatching，失敗回 false（下載檔可能已被覆蓋，但這只代表「已翻」，不毀畫）。
     */
    suspend fun persistLivePage(
        chapterDir: UniFile,
        pageFile: UniFile,
        original: Bitmap,
        translated: Bitmap,
        analysis: PageAnalysis?,
        methodRaw: String,
        keepExistingOriginal: Boolean = false,
        wasPending: Boolean = false,
    ): Boolean {
        val name = pageFile.name ?: return false
        return try {
            val attempt = pageLock(pageFile).withLock {
                LocalChapterStorage.requireContainedFile(chapterDir, pageFile, name)
                if (selectedChapterImage(chapterDir, name) == null) return@withLock null
                var materialsSnapshot = snapshotPageLockMaterials(chapterDir)
                val token = recoverAndSourceTokenLocked(
                    chapterDir,
                    pageFile,
                    name,
                    preloadedCaptureNames = materialsSnapshot?.captureNames,
                ) {
                    materialsSnapshot = snapshotPageLockMaterials(chapterDir)
                }
                // This compatibility API receives already-computed pixels, not a pre-inference
                // token. After an explicit recapture it cannot prove which source produced them.
                if (token.epoch != null || token.processFence != 0L) return@withLock null
                val hadWip = materialsSnapshot?.let { hasAnyWipInPartialNames(it.partialNames) } == true
                val journal = loadJournal(chapterDir, name, preloadedSnapshot = materialsSnapshot).also {
                    if (hadWip) materialsSnapshot = snapshotPageLockMaterials(chapterDir)
                }
                val alreadyDone = name in readDonePages(chapterDir, materialsSnapshot?.asPreloadedPair())
                if (wasPending && alreadyDone) return@withLock PageAttempt(AttemptKind.ALREADY_DONE)
                if (journal == null && !alreadyDone) {
                    val inflightPresent = materialsSnapshot?.let {
                        OriginalMaterial.inflightName(name) in it.allNames
                    } ?: true
                    if (inflightPresent) {
                        if (!recoverInterrupted(chapterDir, pageFile, name)) return@withLock null
                        materialsSnapshot = snapshotPageLockMaterials(chapterDir)
                    }
                }
                val existingMaterials = materialsSnapshot?.dir
                val detached = if (journal == null && !alreadyDone && !keepExistingOriginal) {
                    existingMaterials?.let { findOriginalMaterial(it, name, materialsSnapshot?.allFiles) }
                } else {
                    null
                }
                val keep = journal != null || keepExistingOriginal || alreadyDone || detached != null
                val source = if (keep) {
                    existingMaterials?.let { directory ->
                        if (journal != null) {
                            materialsSnapshot?.allFiles?.get(journal.original.name)
                                ?: findChild(directory, journal.original.name)
                        } else {
                            findOriginalMaterial(directory, name, materialsSnapshot?.allFiles)?.first
                        }
                    } ?: return@withLock null
                } else {
                    pageFile
                }
                val bytes: ByteArray
                val displayBytes: ByteArray
                val sourceSha: String
                val displaySha: String
                if (keep) {
                    bytes = readPageBytes(checkNotNull(existingMaterials), source, allowDotFile = true)
                    displayBytes = readPageBytes(chapterDir, pageFile, allowDotFile = false)
                    // Compatibility callers can retry a recovered exact source, but cannot
                    // silently replace an unrelated original after completion records disappeared.
                    if (detached != null && !bytes.contentEquals(displayBytes)) return@withLock null
                    sourceSha = PartialPageStore.sha256(bytes)
                    displaySha = if (bytes.contentEquals(displayBytes)) {
                        sourceSha
                    } else {
                        PartialPageStore.sha256(displayBytes)
                    }
                } else {
                    // source === pageFile: read and hash once under continuous pageLock.
                    bytes = readPageBytes(chapterDir, pageFile, allowDotFile = false)
                    displayBytes = bytes
                    sourceSha = PartialPageStore.sha256(bytes)
                    displaySha = sourceSha
                }
                if (isReaderOnlyImage(bytes) || !isReadableOriginal { bytes.inputStream() }) return@withLock null
                val input = PreparedInput(
                    PageDecode.Ok(original, sourceSha, bytes.size.toLong()),
                    journal,
                    displaySha,
                    keep,
                    wasPending,
                    source.takeIf { keep },
                    token,
                )
                val partial = analysis?.progress?.hasPending == true
                persistStoredResultLocked(
                    chapterDir = chapterDir,
                    pageFile = pageFile,
                    input = input,
                    output = translated,
                    analysis = analysis,
                    stats = li.joye.yakuyomi.engine.PageStats(0, 0, 0, 0, 0, 0, 0, 0),
                    method = methodRaw,
                    partial = partial,
                    keepMaterials = true,
                    nightOnly = false,
                    preVerified = true,
                    capturedPreviousOutputBytes = displayBytes,
                    preloadedMaterials = materialsSnapshot,
                )
            } ?: return false
            attempt.kind == AttemptKind.TRANSLATED || attempt.kind == AttemptKind.PARTIAL ||
                attempt.kind == AttemptKind.ALREADY_DONE
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            logcat(LogPriority.WARN, failure) { "Cannot persist live translation: $name" }
            false
        }
    }

    /**
     * 翻譯「單一頁」（reader 內「翻譯這頁」控制鈕用）：讀 [chapterDir] 內檔名 == [pageFileName] 的頁圖 →
     * 透過 warm [engineService] 翻 → [PageResult.Translated] 時用 [persistLivePage] 落地
     * （覆蓋下載檔 + 強制存重繪素材 + 記 manifest，與佇列逐頁完全相同的形狀）→ 回傳是否翻成功。
     *
     * 與佇列共用同一條路：
     *  - **引擎鎖**：走 [engineService.translatePage]，內部 [Mutex] 與佇列 drain 序列化（同實例不會並發翻多頁）。
     *  - **manifest 鎖**：[persistLivePage] 的 manifest 讀-改-寫經 [manifestMutex] 序列化（與佇列逐頁落地不互相蓋掉）。
     *
     * Translated and partial results are persisted with their completion state. A fresh skipped
     * analysis of a preserved original restores the source and commits its new final progress.
     * Other skipped/failed results preserve the existing display. Only loose downloaded pages
     * have an independently writable page URI.
     *
     * @param method 去字法原始字串（boxfill / auto_whole / auto_tile）；預設＝目前全域偏好。傳給引擎、也存進素材。
     * @return [SinglePageResult.TRANSLATED]＝翻成功並已覆蓋落地；[SinglePageResult.SKIPPED]＝處理成功但保留或復原原文；
     *   [SinglePageResult.NOT_TRANSLATED]＝失敗或解析不到檔；[SinglePageResult.NO_ORIGINAL]＝這頁已處理、沒有保留原圖，不能證明頁檔仍是未翻譯原文，
     *   拒絕再翻（什麼都不動）；[SinglePageResult.TOO_LARGE]＝頁圖超過像素上限（[PageSizeCap]），沒翻、原圖未動。
     * 整段算進 [TranslationBusy]（夜讀讓路）。
     */
    suspend fun translateSinglePage(
        chapterDir: UniFile,
        pageFileName: String,
        method: String = translationPreferences.inpaintMethod.get(),
    ): SinglePageResult = translateSinglePage(
        chapterDir,
        null,
        pageFileName,
        method,
    )

    internal suspend fun translateSinglePage(
        chapterDir: UniFile,
        key: MangaGlossaryKey?,
        pageFileName: String,
        method: String = translationPreferences.inpaintMethod.get(),
    ): SinglePageResult = translateSinglePageDetailed(chapterDir, key, pageFileName, method).result

    /** The current attempt's result and actual storage mutation, independent of optional summaries. */
    suspend fun translateSinglePageDetailed(
        chapterDir: UniFile,
        pageFileName: String,
        method: String = translationPreferences.inpaintMethod.get(),
    ): SinglePageOutcome = translateSinglePageDetailed(
        chapterDir,
        null,
        pageFileName,
        method,
    )

    internal suspend fun translateSinglePageDetailed(
        chapterDir: UniFile,
        key: MangaGlossaryKey?,
        pageFileName: String,
        method: String = translationPreferences.inpaintMethod.get(),
    ): SinglePageOutcome = TranslationBusy.track { translateSinglePageImpl(chapterDir, key, pageFileName, method) }

    private suspend fun translateSinglePageImpl(
        chapterDir: UniFile,
        key: MangaGlossaryKey?,
        pageFileName: String,
        method: String,
    ): SinglePageOutcome {
        // Recheck at the operation boundary: a queued selection may outlive a settings edit.
        // Reject local configuration errors before model resolution, page I/O or inference.
        if (TranslationEngineConfig.isProviderBaseMissing(translationPreferences)) {
            return SinglePageOutcome(
                SinglePageResult.NOT_TRANSLATED,
                displayChanged = false,
                failureCode = TranslationFailureCode.PROVIDER_CONFIGURATION,
            )
        }
        if (!engineService.ensureModelsResolvable(context)) {
            return SinglePageOutcome(
                SinglePageResult.NOT_TRANSLATED,
                displayChanged = false,
                failureCode = TranslationFailureCode.MODEL_UNAVAILABLE,
            )
        }
        val pages = try {
            selectedChapterPages(chapterDir, pageFileName)
        } catch (_: PageMaterialNameConflict) {
            return SinglePageOutcome(SinglePageResult.NOT_TRANSLATED, false, TranslationFailureCode.PAGE_NAME_CONFLICT)
        }
        val page = pages.writable.firstOrNull { it.name == pageFileName } ?: return SinglePageOutcome(
            SinglePageResult.NOT_TRANSLATED,
            displayChanged = false,
            failureCode = TranslationFailureCode.UNSUPPORTED_PAGE_FORMAT.takeIf {
                pages.readerOnly.any { it.name == pageFileName }
            },
        )
        val attempt = translateStoredPage(chapterDir, key, page, method, true, true, false) { false }
        // Persisted partials already recorded their diagnostic under the page lock. Repeating
        // that write here could replace a newer completion/failure with an old pending message.
        if (attempt.kind != AttemptKind.PARTIAL || !attempt.committed) {
            attempt.error?.let { reason ->
                pageLock(page).withLock {
                    recordSinglePageError(chapterDir, pageFileName, reason, attempt.diagnosticCode)
                }
            }
        }
        val result = when (attempt.kind) {
            AttemptKind.TRANSLATED -> if (attempt.skipReason != null) {
                SinglePageResult.SKIPPED
            } else {
                SinglePageResult.TRANSLATED
            }
            AttemptKind.ALREADY_DONE -> SinglePageResult.TRANSLATED
            AttemptKind.SKIPPED -> SinglePageResult.SKIPPED
            AttemptKind.PARTIAL -> SinglePageResult.PARTIAL
            AttemptKind.NO_ORIGINAL -> SinglePageResult.NO_ORIGINAL
            AttemptKind.SOURCE_AMBIGUOUS -> SinglePageResult.SOURCE_AMBIGUOUS
            AttemptKind.TOO_LARGE -> SinglePageResult.TOO_LARGE
            else -> SinglePageResult.NOT_TRANSLATED
        }
        return SinglePageOutcome(
            result,
            attempt.displayChanged,
            attempt.failureCode,
            attempt.skipReason,
            attempt.failureHttpCode,
        )
    }

    /** A completed call's outcome; displayChanged does not grant translated-completion authority. */
    data class SinglePageOutcome(
        val result: SinglePageResult,
        val displayChanged: Boolean,
        val failureCode: TranslationFailureCode? = null,
        val skipReason: PageProcessingReason? = null,
        val failureHttpCode: Int? = null,
    )

    /** [translateSinglePage] 的結果。 */
    enum class SinglePageResult {
        /** 翻成並已覆蓋落地。 */
        TRANSLATED,

        /** Safe groups are displayed; unresolved OCR groups remain resumable and not completed. */
        PARTIAL,

        /** This attempt successfully kept/restored the source; it does not assert translated completion. */
        SKIPPED,

        /** 失敗（網路、引擎）／找不到檔。 */
        NOT_TRANSLATED,

        /** 已處理但沒有保留原圖，無法證明頁檔仍是原文：拒絕再翻，什麼都沒動。 */
        NO_ORIGINAL,

        /** Preserved source and display cannot be associated after processing records were lost. */
        SOURCE_AMBIGUOUS,

        /** 頁圖超過像素上限（[PageSizeCap]）：沒解碼、沒翻，原圖未動；原因已寫進該話錯誤檔。 */
        TOO_LARGE,
    }

    /**
     * 這頁有沒有重繪素材（完整素材 json `<base>.json` 加原圖素材，[OriginalMaterial]）：重繪與「原圖（還原未翻）」都要兩者齊。
     * 只存夜讀素材的頁（遮罩＋夜讀文字框）、沒存素材的頁 → false。reader 開重繪對話框前先問（沒有就直接提示、不開），
     * [reRenderPage] 載去字模型前也先問。讀不到 → false。IO。
     */
    fun hasReRenderMaterials(chapterDir: UniFile, pageFileName: String): Boolean =
        hasPageMaterials(chapterDir, pageFileName) &&
            runCatchingNonFatal { selectedChapterImage(chapterDir, pageFileName) != null } == true

    private fun hasPageMaterials(chapterDir: UniFile, pageFileName: String): Boolean = runCatchingNonFatal {
        if (!LocalChapterStorage.isValidDirectory(chapterDir)) return false
        capturedStore(chapterDir)?.sourceEpoch(pageFileName)
        partialStore(chapterDir)?.currentStateInfo(pageFileName)?.let { return true }
        val matDir = findMaterialsDir(chapterDir) ?: return false
        findChild(matDir, NightTextBoxes.materialsJsonName(pageFileName)) != null &&
            findOriginalMaterial(matDir, pageFileName) != null
    } ?: false

    /** Display-only completion status. Processing uses the authoritative [readDonePages] directly. */
    fun isPageTranslated(chapterDir: UniFile, pageName: String): Boolean = runCatchingNonFatal {
        findChild(chapterDir, pageName, dotFile = false) != null && pageName in readDonePages(chapterDir)
    } ?: false

    /**
     * Read-only display lookup for page-scoped UI (never skip/write authority).
     * Returns null when completion metadata is unreadable, corrupt, or requires source recovery.
     */
    internal fun completedPageNamesReadOnly(chapterDir: UniFile): Set<String>? = try {
        if (!LocalChapterStorage.isValidDirectory(chapterDir)) {
            null
        } else {
            // Reuses manifestSnapshotLock + CompletionManifestCodec.resolve + PartialPageStore.applyDoneOverlay
            // and rejects pending captured-source recovery or corrupt/unreadable manifests.
            val done = readDonePages(chapterDir)
            if (done.isEmpty()) {
                emptySet()
            } else {
                val store = partialStore(chapterDir)
                if (store == null) {
                    done
                } else {
                    val stateForPage = store.indexedStateInfo()
                    done.filterTo(LinkedHashSet()) { name ->
                        try {
                            val state = stateForPage(name)
                            state?.safeContextPayload?.let(StoredTranslationContext::decode)
                            state == null || (
                                state.complete &&
                                    !OcrProgressCodec.decode(
                                        state.progressPayload,
                                        state.width,
                                        state.height,
                                    ).hasPending
                                )
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            false
                        }
                    }
                }
            }
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    }

    /**
     * Read-only eviction authority for one private online-cache page. The cache must hold its
     * ownership monitor and exclude all stream/work leases until deletion is finished. A busy
     * page lock, pending/corrupt authority or an unproven display always retains the entry.
     * Processing summaries are optional explanations and are never deletion authority here.
     */
    fun canDiscardOnlinePage(
        chapterDir: UniFile,
        pageFileName: String,
        expectedSourceSha256: String,
        expectedSourceBytes: Long,
        expectedDisplaySha256: String? = null,
    ): Boolean {
        val digestPattern = Regex("[a-f0-9]{64}")
        if (!LocalSourcePath.isValidSegment(pageFileName, allowDotFile = false) ||
            pageFileName.toByteArray(Charsets.UTF_8).size > 1024 ||
            !digestPattern.matches(expectedSourceSha256) || expectedSourceBytes !in 1..MAX_PAGE_BYTES.toLong() ||
            (expectedDisplaySha256 != null && !digestPattern.matches(expectedDisplaySha256))
        ) {
            return false
        }
        val page = runCatchingNonFatal { findChild(chapterDir, pageFileName, dotFile = false) } ?: return false
        val lock = pageLock(page)
        if (!lock.tryLock()) return false
        return try {
            fun matches(
                parent: UniFile,
                file: UniFile?,
                sha256: String,
                length: Long? = null,
                mask: Pair<Int, Int>? = null,
                allowDotFile: Boolean = true,
            ): Boolean {
                if (file == null) return false
                val input = openInput(parent, file, allowDotFile) ?: return false
                val digest = java.security.MessageDigest.getInstance("SHA-256")
                val header = ByteArray(33)
                var headerLength = 0
                var bytes = 0L
                val expectedFileLength = input.use { source ->
                    val fileLen = file.length()
                    if (fileLen !in 1..MAX_PAGE_BYTES.toLong() || (length != null && fileLen != length)) {
                        return false
                    }
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val read = source.read(buffer)
                        if (read < 0) break
                        if (read == 0) continue
                        bytes += read
                        if (bytes > MAX_PAGE_BYTES) return false
                        val keep = minOf(read, header.size - headerLength)
                        if (keep > 0) {
                            buffer.copyInto(header, headerLength, 0, keep)
                            headerLength += keep
                        }
                        digest.update(buffer, 0, read)
                    }
                    fileLen
                }
                if (bytes != expectedFileLength || (length != null && bytes != length)) return false
                if (digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) } != sha256) return false
                if (mask != null) {
                    if (headerLength != header.size || !header.copyOfRange(0, 8).contentEquals(CAPTURE_PNG_SIGNATURE) ||
                        !header.copyOfRange(12, 16).contentEquals(byteArrayOf(73, 72, 68, 82))
                    ) {
                        return false
                    }
                    fun intAt(offset: Int): Int = (0..3).fold(0) { value, index ->
                        (value shl 8) or (header[offset + index].toInt() and 255)
                    }
                    if (intAt(8) != 13 || intAt(16) != mask.first || intAt(20) != mask.second) return false
                }
                return true
            }

            val listedImages = chapterImages(chapterDir)
            val extraOnlineImages = listedImages.filter { it.name != pageFileName }
            val hasExpectedTarget = listedImages.size - extraOnlineImages.size == 1
            if (!hasExpectedTarget) return false
            if (extraOnlineImages.isNotEmpty()) {
                // OnlinePageCache keeps its immutable source bytes in source.bin beside origin.json.
                if (pageFileName == "source.bin" ||
                    extraOnlineImages.map { it.name } != listOf("source.bin") ||
                    findChild(chapterDir, "origin.json", dotFile = false) == null ||
                    !matches(
                        chapterDir,
                        extraOnlineImages.single(),
                        expectedSourceSha256,
                        expectedSourceBytes,
                        allowDotFile = false,
                    )
                ) {
                    return false
                }
            }
            val materials = existingMaterialsDir(chapterDir)
            if (materials == null) {
                readDonePages(chapterDir) // Reject an unreadable/corrupt completion ledger even for an untouched page.
                if (expectedDisplaySha256 != null && expectedDisplaySha256 != expectedSourceSha256) return false
                return matches(chapterDir, page, expectedSourceSha256, expectedSourceBytes, allowDotFile = false)
            }
            val listedMaterials = materials.listFiles() ?: return false
            val names = linkedSetOf<String>()
            for (entry in listedMaterials) {
                val entryName = entry.name ?: return false
                if (!LocalChapterStorage.isContainedFile(materials, entry, entryName, allowDotFile = true)) return false
                names += entryName
            }
            // Explicit recapture archives and interrupted writes remain recoverable evidence.
            if (names.any { it.startsWith("capture-") || it.endsWith(".wip") || it.endsWith(".tmp") }) return false
            val epoch = capturedStore(chapterDir)?.sourceEpoch(pageFileName) // Read-only; never recover here.
            findChild(materials, NightSourceRevision.fileName(pageFileName))?.let { revisionFile ->
                val revision = NightSourceRevision.read(revisionFile)
                if (!revision.committed || revision.capturedEpoch != epoch) return false
            }
            val prefix = "partial-${PartialPageStore.sha256(pageFileName.toByteArray(Charsets.UTF_8))}-"
            if (names.any { it.startsWith("partial-") && !it.startsWith(prefix) }) return false
            val journalNames = PartialPageStore.artifactNames(pageFileName, names)
            if (names.any { it.startsWith(prefix) && it !in journalNames } ||
                journalNames.any { it.substringBeforeLast('.') + ".commit" !in journalNames }
            ) {
                return false
            }
            val journal = partialStore(chapterDir)?.currentStateInfo(pageFileName)
            if (journal == null && names.any { it.startsWith(prefix) }) return false
            if (journal != null) {
                if (!journal.complete || journal.original.sha256 != expectedSourceSha256 ||
                    journal.original.length != expectedSourceBytes
                ) {
                    return false
                }
                val progress = OcrProgressCodec.decode(journal.progressPayload, journal.width, journal.height)
                if (progress.hasPending) return false
                journal.safeContextPayload?.let(StoredTranslationContext::decode)
                val origMat = findChild(materials, journal.original.name)
                val outSnap = findChild(materials, journal.outputSnapshotName)
                val maskSnap = findChild(materials, journal.rawMaskSnapshotName)
                val outLen = journal.outputLength.toLong()
                if (!matches(materials, origMat, expectedSourceSha256, expectedSourceBytes) ||
                    !matches(chapterDir, page, journal.outputSha256, outLen, allowDotFile = false) ||
                    !matches(materials, outSnap, journal.outputSha256, outLen) ||
                    !matches(
                        materials,
                        maskSnap,
                        journal.rawMaskSha256,
                        journal.rawMaskLength.toLong(),
                        journal.width to journal.height,
                    )
                ) {
                    return false
                }
                journal.initialBaseline?.let { baseline ->
                    val baselineFile = findChild(materials, checkNotNull(journal.initialBaselineSnapshotName))
                    if (!matches(materials, baselineFile, baseline.sha256, baseline.length.toLong())) return false
                }
                if (expectedDisplaySha256 != null && expectedDisplaySha256 != journal.outputSha256) return false
            } else {
                if (expectedDisplaySha256 == null) return false
                val original = OriginalMaterial.resolve(pageFileName, names)?.let { findChild(materials, it.name) }
                val sourceParent = if (original != null) materials else chapterDir
                val srcOk = matches(
                    sourceParent,
                    original ?: page,
                    expectedSourceSha256,
                    expectedSourceBytes,
                    allowDotFile = original != null,
                )
                if (!srcOk || !matches(chapterDir, page, expectedDisplaySha256, allowDotFile = false)) {
                    return false
                }
            }
            val done = readDonePages(chapterDir)
            pageFileName in done && done.all { it == pageFileName }
        } catch (_: Exception) {
            false
        } finally {
            lock.unlock()
        }
    }

    internal data class PageDisplayState(val displayable: Boolean, val complete: Boolean)

    /** Single-scan display status combining [hasDisplayableTranslation] and [isPageTranslated]. */
    internal fun pageDisplayState(chapterDir: UniFile, pageName: String): PageDisplayState = runCatchingNonFatal {
        val matDir = existingMaterialsDir(chapterDir)
        val preloaded = matDir?.let { it to listCaptureAndPartialMaterialNames(chapterDir, it) }
        val captureNames = preloaded?.second?.first
        val partialNames = preloaded?.second?.second
        if (matDir != null) {
            CapturedSourceStore(CapturedSourceUniFileIo(context, chapterDir, matDir))
                .sourceEpoch(pageName, captureNames)
            val journal = PartialPageStore.forUniFile(context, chapterDir, matDir)
                .currentStateInfo(pageName, partialNames)
            if (journal != null) {
                val displayable = OcrProgressCodec.decode(journal.progressPayload, journal.width, journal.height)
                    .hasTranslatedRegions()
                if (!journal.complete) {
                    return@runCatchingNonFatal PageDisplayState(displayable = displayable, complete = false)
                }
                val complete = runCatchingNonFatal {
                    findChild(chapterDir, pageName, dotFile = false) != null &&
                        pageName in readDonePages(chapterDir, preloaded)
                } ?: false
                return@runCatchingNonFatal PageDisplayState(displayable = displayable, complete = complete)
            }
        }
        val inDone = pageName in readDonePages(chapterDir, preloaded)
        val complete = inDone && findChild(chapterDir, pageName, dotFile = false) != null
        PageDisplayState(displayable = inDone, complete = complete)
    } ?: PageDisplayState(displayable = false, complete = false)

    /** UI-only metadata status: partial output can be visible without completing every OCR group. */
    fun hasDisplayableTranslation(chapterDir: UniFile, pageName: String): Boolean = runCatchingNonFatal {
        capturedStore(chapterDir)?.sourceEpoch(pageName)
        val journal = partialStore(chapterDir)?.currentStateInfo(pageName)
        if (journal != null) {
            OcrProgressCodec.decode(journal.progressPayload, journal.width, journal.height)
                .hasTranslatedRegions()
        } else {
            pageName in readDonePages(chapterDir)
        }
    } ?: false

    /** Metadata only; safe for the same inexpensive UI queries as [isPageTranslated]. */
    fun displayablePages(chapterDir: UniFile): Set<String> = chapterImages(chapterDir)
        .mapNotNull { it.name }.filterTo(mutableSetOf()) { hasDisplayableTranslation(chapterDir, it) }

    /** Archive persistence gate. A partial-only chapter still contains valuable durable progress. */
    fun hasPartialProgress(chapterDir: UniFile): Boolean = chapterImages(chapterDir).any { page ->
        val name = page.name ?: return@any false
        runCatchingNonFatal { partialStore(chapterDir)?.currentStateInfo(name)?.complete == false } ?: false
    }

    private data class ChapterPages<T>(val writable: List<T>, val readerOnly: List<T>) {
        val all get() = if (readerOnly.isEmpty()) writable else writable + readerOnly
    }

    private inline fun unsortedChapterImages(
        chapterDir: UniFile,
        requireUniqueMaterials: Boolean = true,
        beforeFile: () -> Unit = {},
    ): ChapterPages<UniFile> {
        beforeFile()
        if (!LocalChapterStorage.isValidDirectory(chapterDir)) return ChapterPages(emptyList(), emptyList())
        return chapterImageFiles(
            chapterDir,
            chapterDir.listFiles().orEmpty().asList(),
            requireUniqueMaterials,
            beforeFile,
        )
    }

    private inline fun chapterImageFiles(
        chapterDir: UniFile,
        listed: List<UniFile>,
        requireUniqueMaterials: Boolean = true,
        beforeFile: () -> Unit = {},
    ): ChapterPages<UniFile> {
        val files = listed.filter { file ->
            beforeFile()
            val name = file.name ?: return@filter false
            LocalChapterStorage.isContainedFile(chapterDir, file, expectedName = name, allowDotFile = false)
        }
        // An interrupted write can destroy the visible header. Keep the page eligible for recovery.
        val originals by lazy {
            existingMaterialsDir(chapterDir)?.let { dir ->
                LocalChapterStorage.listContainedFileNames(dir, nameFilter = { it.endsWith(".orig") || ".orig." in it })
                    ?: throw IOException("Cannot list saved originals")
            }.orEmpty()
        }
        return translationPages(
            files,
            nameOf = { file ->
                beforeFile()
                file.name.orEmpty()
            },
            requireUniqueMaterials = requireUniqueMaterials,
            hasOriginal = { OriginalMaterial.exactName(it) in originals },
            imageType = { readPageImageType(chapterDir, it) },
        )
    }

    /** A single-page operation only needs unambiguous ownership for its own materials. */
    private fun selectedChapterImage(chapterDir: UniFile, name: String): UniFile? =
        selectedChapterPages(chapterDir, name).writable.firstOrNull { it.name == name }

    private fun selectedChapterPages(chapterDir: UniFile, name: String): ChapterPages<UniFile> {
        val base = OriginalMaterial.base(name).lowercase()
        val siblings = chapterDir.listFiles()?.filter { file ->
            file.name?.let { OriginalMaterial.base(it).lowercase() == base } == true
        } ?: return ChapterPages(emptyList(), emptyList())
        return chapterImageFiles(chapterDir, siblings)
    }

    private fun readPageImageType(dir: UniFile, file: UniFile): ImageUtil.ImageType? {
        val stream = openInput(dir, file, dotFile = false) ?: throw IOException("Cannot open chapter page")
        return stream.use(ImageUtil::readImageType)
    }

    private inline fun <T> translationPages(
        files: Collection<T>,
        nameOf: (T) -> String,
        requireUniqueMaterials: Boolean = true,
        hasOriginal: (String) -> Boolean,
        imageType: (T) -> ImageUtil.ImageType?,
    ): ChapterPages<T> {
        // Read-only chapter menus can offer the operation when a saved original exists.
        // Before any writes, each material stem needs a single owner.
        val bases = if (requireUniqueMaterials) HashMap<String, Boolean>() else null
        val writable = ArrayList<T>()
        val readerOnly = ArrayList<T>()
        for (file in files) {
            val name = nameOf(file)
            if (!LocalSourcePath.isValidSegment(name, allowDotFile = false)) continue
            val canTranslate = if (isReaderPageImageName(name)) {
                OriginalMaterial.extension(name).lowercase() in IMAGE_EXT
            } else {
                val type = imageType(file)
                if (type == null && !hasOriginal(name)) continue
                type == null || type.extension in IMAGE_EXT
            }
            val previous = bases?.put(OriginalMaterial.base(name).lowercase(), canTranslate)
            if (previous != null && (canTranslate || previous)) throw PageMaterialNameConflict()
            if (canTranslate) writable += file else readerOnly += file
        }
        return ChapterPages(writable, readerOnly)
    }

    private val readerPageOrder = Comparator<UniFile> { left, right ->
        left.name.orEmpty().compareToCaseInsensitiveNaturalOrder(right.name.orEmpty())
    }

    private inline fun chapterImages(chapterDir: UniFile, beforeFile: () -> Unit = {}) =
        unsortedChapterImages(chapterDir, beforeFile = beforeFile).writable.sortedWith(readerPageOrder)

    private fun partialStore(
        chapterDir: UniFile,
        preloadedSnapshot: PageLockMaterialsSnapshot? = null,
    ): PartialPageStore? {
        val dir = preloadedSnapshot?.dir ?: existingMaterialsDir(chapterDir) ?: return null
        return PartialPageStore.forUniFile(
            context,
            chapterDir,
            dir,
            preloadedCaptureFiles = preloadedSnapshot?.captureFiles,
        )
    }

    private fun loadJournal(
        chapterDir: UniFile,
        pageName: String,
        recover: Boolean = true,
        preloadedSnapshot: PageLockMaterialsSnapshot? = null,
    ): PartialPageStore.State? {
        if (preloadedSnapshot != null && preloadedSnapshot.partialNames.isEmpty()) return null
        val store = if (preloadedSnapshot != null) {
            PartialPageStore.forUniFile(
                context,
                chapterDir,
                preloadedSnapshot.dir,
                preloadedCaptureFiles = preloadedSnapshot.captureFiles,
            )
        } else {
            partialStore(chapterDir)
        }
        return store?.load(
            pageName,
            recover = recover,
            preloadedPartialNames = preloadedSnapshot?.partialNames,
        )?.also { state ->
            state.safeContextPayload?.let(StoredTranslationContext::decode)
            val progress = OcrProgressCodec.decode(state.progressPayload, state.width, state.height)
            check(progress.hasPending != state.complete) { "Page journal completion disagrees with OCR progress" }
        }
    }

    /**
     * 讀某章已存的去字法（任一頁素材 json 的 method）；無素材＝null（不可便宜重繪）。
     * 給「改去字法後升級重繪」（[TranslationManager.reRenderAllUpgradable]）判斷向上/向下：
     * stored rank ≤ 新 rank 才重繪、向下保留最好結果。只看鬆散章（CBZ 素材在壓縮檔內、呼叫端不會傳進來）。
     */
    fun storedInpaintMethod(chapterDir: UniFile): String? {
        val matDir = findMaterialsDir(chapterDir) ?: return null
        // 只認完整素材 json：夜讀文字框檔（`<頁檔名>.nightboxes.json`）也是 .json 結尾，不排除的話只存文字框的章會被當成有素材
        // （先比檔名、再問 isFile：SAF 上 isFile 是逐檔查詢）。逐個試到解得開為止：萬一有個解不開的 .json 排在前面，
        // 這章照樣認得出有素材（正常第一個就解得開，只讀一個檔）。
        val candidates = matDir.listFiles()
            ?.filter { f -> f.name?.let(NightTextBoxes::isMaterialsJson) == true }
            .orEmpty()
        for (f in candidates) {
            if (!LocalChapterStorage.isContainedFile(matDir, f, f.name, allowDotFile = true)) continue
            decodeMaterialsFile(matDir, f)?.let { return it.method }
        }
        return null
    }

    /**
     * 換去字法重繪整章（§ 不重跑偵測/OCR/翻譯）：對 [chapterDir] 內每頁「有保留素材」的頁，
     * 用 [newMethod]（[TranslationPreferences.inpaintMethod] 原始字串）重做**去字 + 排版**、就地覆蓋頁圖。
     *
     * 復用翻譯時存下的素材（`.yakuyomi/` 的原圖 `<base>.orig.<副檔名>`，舊版是 `<base>.orig.webp`，見 [OriginalMaterial]；
     * 加上 `<base>.json` 遮罩/文字區/譯文），
     * 故**全程無網路、無 LLM、不載偵測/OCR 模型**——只載 lama 一顆。素材缺的頁直接跳過（不毀原圖）。
     * 重繪後把 json 的 `method` 改成 [newMethod]（保持記錄與檔案一致，下次比對才準）。回傳成功重繪的頁數。
     * 去字與排版參數（含去字解析度、遮罩膨脹、縱中橫）照使用者**目前**的設定，與翻譯同一份映射（[EngineConfigMapping]）。
     *
     * @param onProgress 進度回呼（done, total＝有素材的頁數）。
     * @param shouldStop 合作式中止（暫停/取消）：每頁邊界檢查，停在頁界、已重繪的頁保留。
     */
    suspend fun reRenderChapter(
        chapterDir: UniFile,
        newMethod: String,
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> },
        shouldStop: () -> Boolean = { false },
    ): Int = reRenderChapter(chapterDir, newMethod, onProgress, shouldStop) {}

    internal suspend fun reRenderChapter(
        chapterDir: UniFile,
        newMethod: String,
        onProgress: (done: Int, total: Int) -> Unit,
        shouldStop: () -> Boolean,
        onFailure: (TranslationFailureCode) -> Unit,
    ): Int {
        if (shouldStop()) return 0
        if (!LocalChapterStorage.isValidDirectory(chapterDir)) {
            onProgress(0, 0)
            return 0
        }
        val initialImages = chapterImages(chapterDir) { if (shouldStop()) return 0 }
        for (image in initialImages) {
            val name = image.name ?: continue
            pageLock(image).withPreparationLock(shouldStop, onStop = { return 0 }) {
                recoverCapturedSourceLocked(chapterDir, image, name)
            }
        }
        if (shouldStop()) return 0
        val matDir = findMaterialsDir(chapterDir)
        if (shouldStop()) return 0
        if (matDir == null) {
            onProgress(0, 0)
            return 0
        }
        // Recovery can change which pages or saved originals are readable.
        val originals = newMethod == ORIGINAL_METHOD
        val workList = chapterImages(chapterDir) { if (shouldStop()) return 0 }.filter { img ->
            if (shouldStop()) return 0
            val name = img.name ?: return@filter false
            if (originals) findOriginalMaterial(matDir, name) != null else hasPageMaterials(chapterDir, name)
        }
        if (shouldStop()) return 0
        onProgress(0, workList.size)
        if (workList.isEmpty() || shouldStop()) return 0

        suspend fun renderPages(inpainter: Inpainter?, renderCfg: RenderConfig?): Int {
            var processed = 0
            for (img in workList) {
                if (shouldStop()) break
                if (reRenderOnePage(chapterDir, matDir, img, newMethod, inpainter, renderCfg, shouldStop)) {
                    processed++
                    onProgress(processed, workList.size)
                }
            }
            if (processed < workList.size && !shouldStop()) onFailure(TranslationFailureCode.RERENDER_PAGE)
            return processed
        }
        if (originals) return renderPages(null, null)
        val inpainterCfg = EngineConfigMapping.inpainterConfig(translationPreferences, newMethod)
        val renderCfg = EngineConfigMapping.renderConfig(translationPreferences)
        // Reuse one inpainter for every admitted page in the chapter.
        val inpainter = reRenderInpainter(inpainterCfg, onFailure) ?: return 0
        return inpainter.use { renderPages(it, renderCfg) }
    }

    /**
     * 換去字法重繪「單頁」（§ 不重跑偵測/OCR/翻譯）：對 [chapterDir] 內檔名 == [pageFileName] 的頁，
     * 用 [newMethod]（[TranslationPreferences.inpaintMethod] 原始字串）重做**去字 + 排版**、就地覆蓋頁圖。
     *
     * 與 [reRenderChapter] 共用核心 [reRenderOnePage]，差別只在這裡只開一顆 lama session、只跑一頁
     * （reader 內長按某頁→選去字法→重繪當頁用）。素材缺/模型缺 → 回 false（不毀原圖）。
     * 整段算進 [TranslationBusy]（夜讀讓路；這條不經引擎服務與佇列，沒有別的訊號反映它）。
     */
    suspend fun reRenderPage(
        chapterDir: UniFile,
        pageFileName: String,
        newMethod: String,
        onSetupFailure: (TranslationFailureCode) -> Unit = {},
    ): Boolean = TranslationBusy.track { reRenderPageImpl(chapterDir, pageFileName, newMethod, onSetupFailure) }

    private suspend fun reRenderPageImpl(
        chapterDir: UniFile,
        pageFileName: String,
        newMethod: String,
        onSetupFailure: (TranslationFailureCode) -> Unit,
    ): Boolean {
        if (!LocalChapterStorage.isValidDirectory(chapterDir)) return false
        val img = try {
            selectedChapterImage(chapterDir, pageFileName)
        } catch (_: PageMaterialNameConflict) {
            onSetupFailure(TranslationFailureCode.PAGE_NAME_CONFLICT)
            return false
        } ?: return false
        pageLock(img).withLock { recoverCapturedSourceLocked(chapterDir, img, pageFileName) }
        // 原圖：用素材的原圖還原該頁，不需 lama / 排版 → 早於 lama 載入處理（避免為還原白載 ~100MB）。
        if (newMethod == ORIGINAL_METHOD) {
            val matDir = findMaterialsDir(chapterDir) ?: return false
            return reRenderOnePage(chapterDir, matDir, img, newMethod, null, null)
        }
        // 沒有重繪素材（沒存素材、只存夜讀素材的頁）→ 載去字模型之前就回 false，別為一定失敗的重繪白載 ~100MB。
        if (!hasPageMaterials(chapterDir, pageFileName)) return false
        val inpainterCfg = EngineConfigMapping.inpainterConfig(translationPreferences, newMethod)
        val renderCfg = EngineConfigMapping.renderConfig(translationPreferences)

        // 素材子夾不在 → 沒東西可重繪（回 false，保留原圖）。
        val matDir = findMaterialsDir(chapterDir) ?: return false

        return reRenderInpainter(inpainterCfg, onSetupFailure)?.use { inpainter ->
            reRenderOnePage(chapterDir, matDir, img, newMethod, inpainter, renderCfg)
        } ?: false
    }

    private fun reRenderInpainter(
        config: InpainterConfig,
        onSetupFailure: (TranslationFailureCode) -> Unit,
    ): Inpainter? {
        if (config.method == "boxfill") return Inpainter(null, config)
        val model = try {
            TranslationEngineConfig.resolveInpaintModel(context)
        } catch (_: ModelSourceException) {
            null
        } catch (_: ModelCacheStorageException) {
            onSetupFailure(TranslationFailureCode.STORAGE)
            return null
        }
        if (model == null) {
            onSetupFailure(TranslationFailureCode.MODEL_UNAVAILABLE)
            return null
        }
        return Inpainter(model, config)
    }

    /**
     * 產生整章的**夜讀版**（頁面本身變暗的分區重繪：白底／白泡變暗、字反白、人物原樣；離線預算、每頁 6–25 s）。
     * 對 [chapterDir] 內每頁成品圖（列頁規則與 [translateChapter] 相同：頂層圖檔、依檔名排序；`.yakuyomi/` 子夾
     * 是資料夾、被 isFile 自然濾掉）跑 [NightReadRenderer.renderTiers]（偵測 → 人物分割 → 分析一次 → 產品兩檔
     * [NightLevel.engineTiers]＝`[L2, L3]` 各合成），存成 `.yakuyomi/<頁檔名>.night.std.webp`（標準，一定有＝完成標記）
     * ＋只在與標準不同時才有的 `.night.more.webp`（更多）；**無損** WebP；檔名慣例與查找見 [NightPages]，完整頁檔名＋尾綴、
     * 不去副檔名。三檔格式（`.l1`／`.l2`／`.l3`）與舊版單檔 `<頁檔名>.night.webp` 只讀不寫，該頁新標準檔落地後刪掉。
     *
     * **resume**：已有新鮮完成標記的頁（[NightPages.markerName]：std，沒有就看三檔格式的 l1；[NightPages.isFresh]＝不比
     * 成品頁舊）而且是目前規則產生的（[NightPages.isPageOutdated]：std 旁的版本記號 ≥ [NightPages.RULES_VERSION]）直接跳過、
     * 計入 done——中斷後重跑只補剩下的；成品頁被覆寫過（重翻／重繪）的、舊規則產生的（沒有記號的兩檔格式、三檔格式、
     * 舊版單檔）重做。全章都新鮮 → 連模型都不載（省 ~150MB 載入與暖機）。每頁換檔完成後寫目前版本的記號（[writeRulesStamp]）。
     * 舊規則的頁只在這一章被排進來時才重做（章節列點月亮、設定 › 夜讀 一鍵更新、閱讀器長按）；版本變了不會自動排。
     * [forceBefore]（「以目前設定重新產生這一話」）：完成標記早於這個時間的頁也重做（換了亮度後用；三檔格式的頁也就此
     * 換成兩檔）。
     * **不覆蓋成品頁、不動 manifest**：夜讀版是另一張圖，翻譯狀態與它無關，§11 不變式自然成立。
     * **寫入順序**（[renderNightPage]）：兩檔都先寫暫存，舊檔一直留著（重做期間 reader 照樣端出舊夜讀版）；過期檢查過了
     * 才換檔：刪舊 std→more → more 暫存改名 → std 暫存改名（完成標記），再驗過期，接著刪同頁的三檔與舊版單檔。這頁沒有
     * 任何夜讀版可看的時間只剩這幾次檔案操作。reader 只認最終名、只在有 std 時才認 more，中途被殺不會端出半套。開跑先清
     * 上次殘留的暫存與永遠不會被顯示的檔（[NightPages.leftovers]：孤兒 more／l2／l3、已被 std 取代的三檔與舊版單檔）。
     * **過期競態**：每頁 decode 前記成品頁 (mtime, size)，std 改名前後各比一次——期間被覆寫（重翻／重繪／即時翻落地）就刪掉
     * 這頁所有夜讀檔、記錯、不計 done（下次補做）；否則夜讀檔 mtime 晚於覆寫、[NightPages.isFresh] 會誤判新鮮而留下舊畫面。
     * **大頁解碼**（[probeNightBounds]）：像素數 > 2×[NightReadRenderer.MAX_PIXELS] 的頁用 inSampleSize 先降到預算內
     * 再解，別把 20+ MPx 掃圖整張灌進 heap。
     *
     * **模型**：偵測器（dbnet，與翻譯共用、預設 [li.joye.yakuyomi.engine.DetectorConfig]＝sandbox 夜讀 A/B 驗過的配方）＋
     * 人物分割（yolo／cseg：一顆就單顆、兩顆聯集），整章所有頁共用一組（[NightNets]）。人物分割一顆都沒有 → 拋
     * [IllegalStateException]（訊息＝[MR.strings.nightread_missing_models]，佇列端 catch 後標 ERROR）；偵測器缺（翻譯模型
     * 沒下）同樣拋。先全部解析完才開 native handle，缺哪顆都不會留半開的。
     *
     * **併發與讓路**（[NightPump]＋[governor]）：只有夜讀在跑時一般優先權、多頁並行（上限見 [NightConcurrency]，每頁放行前
     * 再看實測剩餘 heap）、模型組多緒進全域鎖；翻譯／即時翻／reader 單頁翻譯或重繪在跑時自動降為一次一頁、nice 9，讓路
     * 持續一陣子後模型組換成 1 緒不進鎖（排空在飛頁後原地換；最早那頁也在下一次推論前／等鎖時丟回待做，免得換組被翻譯
     * 持續搶鎖拖住）。讓路時在飛不只一頁的，除最早那頁外在下一個檢查點（每次推論前、等翻譯讓出鎖時、重繪前）丟回待做。
     * 頁都跑在夜讀專用執行緒池（[NightWorkers]），不在 Dispatchers.Default／IO——那裡的執行緒翻譯也在用、不能改它們的優先權。
     * **單頁例外隔離**：某頁失敗（解碼／IO／native）記進該章 [ERRORS_FILE]（`(night)` 前綴行，見 [writeNightErrors]）、
     * 續做其他頁，不炸整章；OOM 的頁在主迴圈後以一次一頁補跑一輪，仍 OOM 才記錯。逐頁錯誤不管章怎麼結束（含開組失敗往外拋、
     * 協程被取消）都會落地。
     *
     * @param governor 夜讀的模式與放行控制（佇列 [TranslationManager] 持有的那份）。
     * @param onProgress 進度回呼（done, total）：done＝目前確認有夜讀版的頁數（含跳過的新鮮頁）、total＝章內頁數。
     *   從多條 worker 呼叫，但在同一把鎖內、done 單調遞增。
     * @param shouldStop 合作式中止（暫停/取消）：放行前後與每頁的檢查點（推論前、等鎖時、重繪前）檢查，已產生的夜讀版保留。
     * @param forceBefore >0＝完成標記（std 或三檔格式的 l1）修改時間早於此（epoch ms）的頁一律重做；0＝照一般新鮮度。
     * @param onFailure Reports a terminal setup error or the combined cause of failed pages, including partial runs.
     * @return 跑完後有夜讀版的頁數（含跳過的新鮮頁；被 [shouldStop] 中途停下時沒做到的頁不計入）；有頁的版本記號寫不出來
     *   時回 0（佇列標 ERROR，見 [NightChapter.result]）。
     * @throws IllegalStateException 人物分割／偵測模型缺、此儲存位置建不出 `.yakuyomi/` 子夾（一頁都存不了），或寫不出版本
     *   記號（[probeStampWritable]，載模型之前就試）。
     */
    suspend fun renderNightChapter(
        chapterDir: UniFile,
        governor: NightGovernor,
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> },
        shouldStop: () -> Boolean = { false },
        forceBefore: Long = 0L,
        onFailure: (TranslationFailureCode) -> Unit = {},
    ): Int {
        // 開跑時間（列章節夾之前記）：頁檔比它新（減寬限）的頁，文字框可能是列快照之後才寫的（[NightTextBoxes.mayHaveLateBoxes]）
        val startedAt = System.currentTimeMillis()
        if (shouldStop()) return 0
        if (!LocalChapterStorage.isValidDirectory(chapterDir)) {
            onFailure(TranslationFailureCode.NO_PAGES)
            onProgress(0, 0)
            return 0
        }
        val listed = chapterDir.listFiles().orEmpty()
        val images = chapterImageFiles(chapterDir, listed.asList()) {
            if (shouldStop()) return 0
        }.writable.sortedWith(readerPageOrder)
        for (image in images) {
            val name = image.name ?: continue
            pageLock(image).withPreparationLock(shouldStop, onStop = { return 0 }) {
                recoverCapturedSourceLocked(chapterDir, image, name)
                val journal = loadJournal(chapterDir, name)
                if (journal == null && name !in readDonePages(chapterDir) &&
                    !recoverInterrupted(chapterDir, image, name)
                ) {
                    onFailure(TranslationFailureCode.STORAGE)
                    throw java.io.IOException("Cannot settle interrupted source before Night generation")
                }
            }
        }
        if (shouldStop()) return 0
        val total = images.size

        // 列一次素材夾（無素材夾＝沒東西可清、也沒有夜讀版；這裡只 find 不 create，全章新鮮時不必建夾），照
        // [NightPages.cleanupPlan] 清掉（best-effort，刪不掉的下次開跑再清）：
        //  - 上次中途被殺留下的暫存（任何夜讀檔名 + `.tmp`；reader 不認、但佔空間）。
        //  - 永遠不會被顯示的最終檔（[NightPages.leftovers]：沒有 std 的 more、沒有 l1 的 l2／l3、有 std 的頁殘留的三檔與
        //    舊版單檔——都是被殺或刪不掉留下的）。
        //  - 已經不在這章的頁留下的夜讀檔與記號（[NightPages.filesOfMissingPages]）：不刪的話章節列會一直把這章算成「可更新」
        //    （這裡只做在的頁，永遠補不到它們）。
        //  - 孤兒與被更大版本取代的規則版本記號（[NightPages.staleStamps]）。
        // 其餘夜讀最終檔與記號留在 [existing]，下面判新鮮度直接查這張表（不逐頁 findFile）。
        // 清理放在「沒有頁」的提早結束之前：頁圖都不在了、`.yakuyomi/` 還有舊夜讀檔的章，不清的話會永遠顯示「可更新」。
        val cleanupDirectory = try {
            existingMaterialsDir(chapterDir)
        } catch (failure: IOException) {
            onFailure(TranslationFailureCode.STORAGE)
            throw failure
        }
        val matFiles = HashMap<String, UniFile>()
        cleanupDirectory?.let { dir ->
            LocalChapterStorage.listContainedFiles(dir, allowDotFile = true)?.forEach { f ->
                f.name?.let { matFiles[it] = f }
            }
        }
        // 「頁還在」看章節夾頂層的所有檔名（不過 isFile／副檔名）：SAF 上 isFile 是逐檔查詢，偶發失敗不該讓好好的頁被當成不在、
        // 夜讀版被刪。列出來的東西裡沒有頁圖、也沒有素材夾本身＝這次列目錄不可信（失敗時是空的），不清「不在本章的頁」——
        // 否則一次列目錄失敗會把整章的夜讀版刪光。
        val pageNames = listed.mapNotNullTo(HashSet()) { file ->
            if (shouldStop()) return 0
            val name = file.name ?: return@mapNotNullTo null
            name.takeIf { LocalSourcePath.isContainedChild(chapterDir, file, expectedName = name, allowDotFile = true) }
        }.takeIf { total > 0 || MATERIALS_DIR in it }
        val doomed = NightPages.cleanupPlan(matFiles.keys, pageNames)
        val imagesByName = LinkedHashMap<String, UniFile>(images.size)
        val imagesByPageKey = LinkedHashMap<String, UniFile>(images.size)
        val imagesByHashedStem = LinkedHashMap<String, UniFile>(images.size)
        for (img in images) {
            val imgName = img.name ?: continue
            val pageKey = NightSourceRevision.pageKey(imgName)
            imagesByName.putIfAbsent(imgName, img)
            imagesByPageKey.putIfAbsent(pageKey, img)
            imagesByHashedStem.putIfAbsent("night-$pageKey", img)
        }
        val cleanupOwners = doomed.groupBy { name ->
            val stem = NightPages.pageOf(name.removeSuffix(NightPages.TMP_SUFFIX))
                ?: NightPages.parseRulesStamp(name)?.first
            when {
                stem != null -> imagesByName[stem] ?: imagesByHashedStem[stem]
                else -> NightPolicy.parse(name)?.pageKey?.let(imagesByPageKey::get)
                    ?: images.firstOrNull { img ->
                        val imgName = img.name ?: return@firstOrNull false
                        name.startsWith("$imgName.night") ||
                            name.startsWith("night-${NightSourceRevision.pageKey(imgName)}.night")
                    }
            }
        }
        for ((owner, names) in cleanupOwners) {
            if (shouldStop()) return 0
            fun cleanCurrent() {
                val directory = cleanupDirectory ?: return
                val currentNames = LocalChapterStorage.listContainedFiles(directory, allowDotFile = true)
                    ?.mapNotNullTo(mutableSetOf()) { it.name } ?: return
                val stillDoomed = NightPages.cleanupPlan(currentNames, pageNames)
                for (name in names) {
                    if (shouldStop()) return
                    if (name in stillDoomed) runCatching { deleteFileOnly(directory, directory.findFile(name), name) }
                }
            }
            if (owner == null) {
                cleanCurrent()
            } else {
                pageLock(owner).withPreparationLock(shouldStop, onStop = { return 0 }) { cleanCurrent() }
            }
        }
        // 已經不在這章的頁留下的夜讀文字框檔（[NightTextBoxes.orphans]；列目錄不可信時不清，同上）。只給夜讀用的檔，在這裡一起清。
        for (n in NightTextBoxes.orphans(matFiles.keys, pageNames)) {
            if (shouldStop()) return 0
            val directory = cleanupDirectory ?: break
            runCatching { deleteFileOnly(directory, matFiles.getValue(n), n) }
                .onFailure { logcat(LogPriority.WARN, it) { "清孤兒夜讀文字框檔失敗 $n" } }
        }
        if (shouldStop()) return 0
        val existing = HashMap<String, UniFile>()
        for ((n, f) in matFiles) {
            if (n !in doomed &&
                (NightPages.isFinalNightFile(n) || NightPages.isRulesStamp(n) || NightPolicy.parse(n) != null)
            ) {
                existing[n] =
                    f
            }
        }
        if (total == 0) {
            onFailure(TranslationFailureCode.NO_PAGES)
            onProgress(0, 0)
            return 0
        }

        // 先分「已新鮮」與「待做」（page-level resume，[NightPages.needsRender]）：全章新鮮就不載模型。新鮮＝有完成標記
        // （std；沒有就看三檔格式的 l1）、不比頁圖舊、而且是目前規則產生的（[NightPages.isPageOutdated]：版本記號
        // < RULES_VERSION 的、只有三檔格式或舊版單檔的都算舊版——章節列標「可更新」的就是這些頁，排進來就只補它們）。
        // [forceBefore] > 0（「以目前設定重新產生」）：標記早於它的也重做。無檔名（SAF 異常）的頁既做不了也不算有。
        val recipes = NightPolicy.Recipes(existing.keys)
        val captureNames = matFiles.keys.filterTo(HashSet()) { it.startsWith("capture-") }
        val pending = ArrayList<NightJob>(total)
        var fresh = 0
        for (img in images) {
            if (shouldStop()) return fresh
            val name = img.name ?: continue
            val recipe = recipes.forPage(name, NightLevel.STANDARD)
            val needsRender = NightPages.needsRender(recipe) { markerName ->
                val marker = existing.getValue(markerName)
                NightPages.isFresh(marker, img) && (forceBefore <= 0L || marker.lastModified() >= forceBefore)
            }
            val reusable = !needsRender && runCatchingNonFatal {
                val io = NightPolicy.entry(img, name, matFiles, captureNames)
                NightPolicy.reusable(checkNotNull(recipe), io)
            } == true
            if (!reusable) {
                // 有去字遮罩檔＝譯後頁，重繪時多帶一份遮罩（估 heap 用，見 [NightJob.hasMask]）；文字框檔順手從同一次列目錄帶上
                pending += NightJob(
                    img,
                    name,
                    hasMask = "${OriginalMaterial.base(name)}$MASK_SUFFIX" in matFiles,
                    boxes = matFiles[NightTextBoxes.fileName(name)],
                )
            } else {
                fresh++
            }
        }
        onProgress(fresh, total)
        if (shouldStop()) return fresh
        if (pending.isEmpty()) {
            logcat { "夜讀版已齊、跳過 ${chapterDir.name}" }
            return fresh
        }

        // 素材子夾 get-or-create 一次（與 saveMaterials 同鎖：同章可能正被翻譯佇列併發建夾）。建不出來＝一頁都存不了 → 拋。
        val matDir = materialsDir(chapterDir) ?: run {
            onFailure(TranslationFailureCode.STORAGE)
            throw IllegalStateException("無法建立 .yakuyomi 子夾（此儲存位置可能不支援，建議改用內部儲存）")
        }

        // 版本記號寫得出來才開始（[NightPages.STAMP_PROBE]）：寫不出來的話做完的每頁都會一直是舊版，使用者每按一次更新
        // 整章（整庫）就重做一次。先試、不行就整章報錯（佇列標 ERROR），原因也寫進這章的錯誤檔。
        if (shouldStop()) return fresh
        if (!probeStampWritable(matDir)) {
            if (shouldStop()) return fresh
            onFailure(TranslationFailureCode.STORAGE)
            val reason = "規則版本記號寫不出來（此儲存位置可能不支援這種空檔），整章沒有產生"
            writeNightErrors(chapterDir, listOf("*\t$reason"))
            throw IllegalStateException(reason)
        }

        // 模型：先全解析（缺就拋、還沒開任何 native handle），開組交給 NightPump（在 worker 上開、依模式選組）。
        if (shouldStop()) return fresh
        val detectorPath = try {
            TranslationEngineConfig.resolveDetectorModel(context)
        } catch (e: ModelCacheStorageException) {
            onFailure(TranslationFailureCode.STORAGE)
            throw e
        } catch (e: ModelSourceException) {
            onFailure(TranslationFailureCode.MODEL_UNAVAILABLE)
            throw e
        } ?: run {
            onFailure(TranslationFailureCode.MODEL_UNAVAILABLE)
            throw IllegalStateException("偵測模型（dbnet）缺失，無法產生夜讀版")
        }
        val (yoloParam, csegParam) = try {
            TranslationEngineConfig.resolveCharSegModels(context)
        } catch (e: ModelCacheStorageException) {
            onFailure(TranslationFailureCode.STORAGE)
            throw e
        } catch (e: ModelSourceException) {
            onFailure(TranslationFailureCode.MODEL_UNAVAILABLE)
            throw e
        }
        if (yoloParam == null && csegParam == null) {
            onFailure(TranslationFailureCode.MODEL_UNAVAILABLE)
            throw IllegalStateException(context.stringResource(MR.strings.nightread_missing_models))
        }

        val chapter = NightChapter(
            chapterDir = chapterDir,
            matDir = matDir,
            namesAtStart = HashSet(existing.keys),
            startedAt = startedAt,
            total = total,
            done = fresh,
            onProgress = onProgress,
            base = nightBaseParams(),
            skipColor = translationPreferences.nightReadSkipColor.get(),
            // 夜讀版存無損 WebP（暗底上有損會出色帶）：API<30 沒有 WEBP_LOSSLESS 枚舉，退舊 WEBP q100（能拿到的最高品質）。
            webpFmt = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                Bitmap.CompressFormat.WEBP_LOSSLESS
            } else {
                @Suppress("DEPRECATION")
                Bitmap.CompressFormat.WEBP
            },
        )
        TraceLog.log("night", "renderNightChapter.start ${chapterDir.name} pages=$total pending=${pending.size}")
        var modelOpenFailed = false
        try {
            NightPump<NightJob, NightNets>(governor).run(
                pages = pending,
                open = { kind ->
                    // NightPump 開組失敗會退回另一組、只記一行進 governor.log（TraceLog，診斷紀錄預設關、沒有堆疊）；
                    // 這裡另記 logcat 帶堆疊，某台裝置 LOCKED 組一直開不起來、每章默默退回 FREE 時才查得到
                    try {
                        openNightNets(detectorPath, yoloParam, csegParam, kind, governor).also {
                            modelOpenFailed = false
                        }
                    } catch (t: Throwable) {
                        logcat(LogPriority.WARN, t) { "夜讀開組失敗 ${kind.tag}" }
                        modelOpenFailed = true
                        throw t
                    }
                },
                estimate = { job ->
                    val bounds = probeNightBounds(chapterDir, job.img) ?: throw NightImageReadException()
                    job.bounds = bounds
                    NightConcurrency.estBytes(bounds.workPx, inpaintMask = job.hasMask)
                },
                page = { job, ticket -> renderNightPage(job, ticket, chapter) },
                onError = { job, t ->
                    TraceLog.log("night", "${job.name} EXCEPTION ${t.javaClass.simpleName}: ${t.message}")
                    logcat(LogPriority.ERROR, t) { "夜讀頁例外（已隔離、續其他頁）${job.name}" }
                    val code = if (t is IOException) {
                        TranslationFailureCode.IMAGE_READ
                    } else {
                        TranslationFailureCode.RENDER
                    }
                    chapter.error("${job.name}\t例外 ${safeExceptionSummary(t)}", code)
                },
                onOomFinal = { job ->
                    chapter.error("${job.name}\t記憶體不足（OutOfMemoryError），留待下次補做", TranslationFailureCode.IMAGE_READ)
                },
                shouldStop = shouldStop,
            )
        } finally {
            // 章中途換組失敗往外拋（或協程被取消）時，前面各頁記的錯誤也要落地；例外照樣往外給佇列標 ERROR。
            // writeNightErrors 自己吞例外，不會蓋掉原本的例外。
            writeNightErrors(chapterDir, chapter.errors())
            // The pump can recover from an open failure by successfully opening the other model group.
            if (modelOpenFailed && !shouldStop()) onFailure(TranslationFailureCode.MODEL_UNAVAILABLE)
        }
        if (!shouldStop()) chapter.failureCode?.let(onFailure)
        return chapter.result()
    }

    // Stop only the lock wait. Once started, recovery must finish before releasing the page.
    private suspend inline fun <T> Mutex.withPreparationLock(
        noinline shouldStop: () -> Boolean,
        onStop: () -> Nothing,
        action: () -> T,
    ): T {
        if (shouldStop()) onStop()
        if (!tryLock() && runTranslationUntilStopped(shouldStop, discard = { unlock() }) { lock() } == null) onStop()
        try {
            if (shouldStop()) onStop()
            return action()
        } finally {
            unlock()
        }
    }

    /**
     * 夜讀一頁的工作項：[bounds] 由 producer 放行前量好（估 heap），worker 解碼沿用同一個 inSampleSize。
     * [hasMask]：開跑時素材夾裡有這頁的去字遮罩檔（`<base>.mask.png`）＝譯後頁，重繪會多帶一份遮罩
     * （[NightConcurrency.estBytes] 的 inpaintMask）。只看檔名、不讀 json：頁已還原成原圖（不傳遮罩）時多估一點，
     * 舊版內嵌 base64 遮罩的頁少估約 1 B/px，都在估算的雜訊內。
     * [boxes]：開跑時素材夾裡這頁的夜讀文字框檔（[NightTextBoxes]，只存夜讀素材的譯後頁才有）；沒看到＝null，
     * [renderNightPage] 在沒有完整素材 json、而且這頁可能是開跑前後才翻好的時候（[NightTextBoxes.mayHaveLateBoxes]）再找一次。
     */
    private class NightJob(val img: UniFile, val name: String, val hasMask: Boolean, val boxes: UniFile?) {
        @Volatile
        var bounds: NightBounds? = null

        override fun toString() = name
    }

    /** 頁圖尺寸與解碼降採樣；[workPx]＝實際跑的像素數（解碼後、引擎再縮到 ≤ MAX_PIXELS）。 */
    private class NightBounds(val w: Int, val h: Int, val sample: Int) {
        val workPx: Long
            get() = minOf(
                ((w + sample - 1L) / sample) * ((h + sample - 1L) / sample),
                NightReadRenderer.MAX_PIXELS.toLong(),
            )
    }

    /** 夜讀一章用的模型組（偵測器＋人物分割），整章所有頁共用；換組＝整組關掉再開（見 [NightPump]）。 */
    private class NightNets(val detector: Detector, val segmenter: CharSegmenter) : AutoCloseable {
        override fun close() {
            runCatching { segmenter.close() }
            runCatching { detector.close() }
        }
    }

    /**
     * 一章夜讀的共享狀態：done／skipped／errors 同一把鎖，`done++` 與 [onProgress] 也在鎖內（多頁並行下進度單調）。
     * 鎖的順序＝這裡 → TranslationManager 的 lock（manager 不會回呼進來，不會死鎖）。
     */
    private class NightChapter(
        val chapterDir: UniFile,
        val matDir: UniFile,
        /**
         * 開跑時（清完殘留後）`.yakuyomi/` 的夜讀最終檔與規則版本記號檔名，唯讀。彩頁略過時判這頁有沒有舊夜讀版要刪、
         * 寫新記號後刪同頁舊記號用——都只拿來決定要不要 findFile，不用來判新鮮度。
         */
        val namesAtStart: Set<String>,
        /** 這章夜讀開跑的時間（epoch ms，列章節夾之前記），判「文字框可能是列快照之後才寫的」用（[NightTextBoxes.mayHaveLateBoxes]）。 */
        val startedAt: Long,
        val total: Int,
        private var done: Int,
        private val onProgress: (Int, Int) -> Unit,
        /** 亮度等非檔位參數；兩檔的貼紙篩選由 nightread 的 `NightTier.apply` 套上（引擎 [NightReadRenderer.renderTiers]）。 */
        val base: NightReadParams,
        val skipColor: Boolean,
        val webpFmt: Bitmap.CompressFormat,
    ) {
        /** 開跑時每頁的規則版本記號檔名（頁檔名 → 記號檔名），唯讀。 */
        val stampsAtStart: Map<String, List<String>> = namesAtStart
            .mapNotNull { n -> NightPages.parseRulesStamp(n)?.let { (page, _) -> page to n } }
            .groupBy({ it.first }, { it.second })

        var failureCode: TranslationFailureCode? = null
            private set

        private var skipped = 0
        private var stampFailures = 0
        private val errors = ArrayList<String>()

        @Synchronized
        fun pageDone(skip: Boolean) {
            done++
            if (skip) skipped++
            onProgress(done, total)
        }

        @Synchronized
        fun error(line: String, code: TranslationFailureCode) {
            errors += line
            failureCode = TranslationFailureCode.merge(failureCode, code)
        }

        /** 某頁夜讀版換好了、版本記號卻寫不出來（[writeRulesStamp]）：記錯，整章算失敗（見 [result]）。 */
        @Synchronized
        fun stampFailed(line: String) {
            stampFailures++
            error(line, TranslationFailureCode.STORAGE)
        }

        @Synchronized
        fun errors(): List<String> = errors.toList()

        /**
         * 成功判準（佇列端的 >0）要的是「有夜讀版的頁」：只有彩頁略過、其餘全失敗 → 0 讓 drain 標 ERROR 可重試；
         * 全章彩頁且零錯誤仍回 done>0（否則永遠 ERROR）。
         * 有頁的版本記號寫不出來 → 也回 0：那幾頁的夜讀版照樣能看，但會一直顯示「可更新」；當成功離開佇列的話使用者只看得到
         * 「可更新」、看不到原因，按一次更新又整頁重做。標 ERROR 讓問題看得見，重試只補沒有記號的頁。
         */
        @Synchronized
        fun result(): Int = if (stampFailures > 0 || (done == skipped && errors.isNotEmpty())) 0 else done
    }

    /**
     * 依模型組開偵測器＋人物分割（在夜讀 worker 上、由 [NightPump] 呼叫）。LOCKED 組開好先各暖機一次：NCNN 首次推論含記憶體
     * 配置／算子初始化，要在多頁並發打進來之前做完，也別讓第一頁的計時吃掉。**FREE 組不暖機**：它只在讓路時用、一次一頁
     * （[NightConcurrency.FREE_MAX_PAGES]），沒有並發首推論的問題；暖機的 64×64 空白圖會被放大成全尺寸輸入（偵測 1024 長邊、
     * yolo 1024²、cseg 640²），在單緒、nice 9、和翻譯搶 CPU 下等於白跑一頁的推論，期間夜讀零進度。建到一半失敗會把已開的
     * 關掉再拋。模型組帶 [NightGovernor.forwardHook]：暖機與每頁的持鎖前向在讓路時照樣套 ceiling（暖機也是完整前向）；
     * 暫停／取消時暖機與頁的推論都可在等鎖期間放棄，開 LOCKED 組時讓路已久該換 FREE 也放棄暖機（見 [NightPump]；暖機自己
     * 吞掉例外，開好的組照樣回傳）。開不起來往外拋：章首 [NightPump] 會改開另一組、這章不再換組。
     */
    private fun openNightNets(
        detectorPath: String,
        yoloParam: String?,
        csegParam: String?,
        kind: NetKind,
        governor: NightGovernor,
    ): NightNets {
        val flavor = (if (kind == NetKind.FREE) NcnnFlavor.NIGHT_FREE else NcnnFlavor.NIGHT_LOCKED)
            .copy(hook = governor.forwardHook)
        val seg = NightReadRenderer.charSegmenter(yoloParam, csegParam, flavor)
            ?: throw IllegalStateException(context.stringResource(MR.strings.nightread_missing_models))
        val detector = try {
            Detector(detectorPath, flavor = flavor)
        } catch (t: Throwable) {
            seg.close()
            throw t
        }
        if (kind == NetKind.LOCKED) {
            try {
                seg.warmUp()
                detector.warmUp()
            } catch (e: NcnnForwardAbortedException) {
                logcat(LogPriority.WARN, e) { "Night net warm-up aborted; keeping initialized handles" }
                return NightNets(detector, seg)
            } catch (t: Throwable) {
                runCatching { detector.close() }.onFailure { if (it !== t) t.addSuppressed(it) }
                runCatching { seg.close() }.onFailure { if (it !== t) t.addSuppressed(it) }
                throw t
            }
        }
        return NightNets(detector, seg)
    }

    /**
     * 夜讀一頁（在夜讀 worker 上，由 [NightPump] 呼叫）：解碼 → 彩頁略過 → 偵測／分割（每次推論前 [NightTicket.checkpoint]，
     * 引擎等翻譯讓出鎖時也會問同一個條件）→ 重繪前檢查點（[NightTicket.keep]）→ 兩檔串流寫暫存 → 過期檢查 → 換檔（刪舊、
     * 暫存改名，std 最後＝完成標記）→ 再驗過期 → 刪同頁的舊格式（三檔、舊版單檔）→ 計 done。
     * 任一檢查點不過（暫停／取消，或讓路時不是最早那頁）→ 回 [NightPageOutcome.DROPPED] 丟回待做。
     * 一般錯誤自己記進 [chapter] 回 DONE；OOM 回 [NightPageOutcome.OOM] 交給 pump 補跑。
     *
     * **寫入順序**（兩檔版；目的＝任何時刻被殺，reader 都不會把新 more 配上舊 std、也不會讀到半截檔；而且舊夜讀版留到最後
     * 一刻——重新產生期間翻頁、預載、切檔位都照樣有舊的夜讀版可看，分析／合成／編碼途中 OOM 或例外也不會讓好好的夜讀頁消失）：
     *  1. 兩檔都只寫暫存（[NightRound.write]）；更多與標準相同時引擎交 null、不寫（查找時退到標準）。舊檔一個都不動。
     *     （規格原寫「more 直接寫最終名」；這裡照現行三檔版的做法連 more 也先寫暫存：直接寫最終名會在換檔前就蓋掉舊 more、
     *     讓它跟舊 std 配成一對，舊夜讀版也不再能原封不動地留到最後一刻。）
     *  2. 交檔途中任何例外：刪掉這一輪的暫存（[NightRound.discard]），記錯；舊檔原封不動。
     *  3. 過期檢查（改名前）：已過期＝刪暫存、連舊檔一起刪（成品頁變了，舊夜讀版也是舊畫面）。
     *  4. 換檔（[NightRound.commit]）：先刪舊 std（這頁的兩檔格式「未完成」，reader 退回三檔格式、舊版單檔或原圖），再刪舊
     *     more；刪不掉 → 刪暫存、記錯、下次再做（否則殘留的舊 more 會被當成「跟新標準不同」）。舊 std 刪不掉時就停在那裡、
     *     舊 more 不碰（舊的兩檔照舊成對顯示）。接著 more 暫存改名，最後 std 暫存改名（完成標記）。三檔格式與舊版單檔這時
     *     還在，所以舊章升級時這頁一直有夜讀版可看。
     *  5. 再驗一次過期（改名後才發現＝刪掉這頁所有夜讀檔，順序見 [NightPages.artifactNames]：先刪被 std 遮住的舊格式標記、
     *     再刪 std，刪到一半不會退回同頁的舊三檔），然後刪這頁的舊格式（l1、l2、l3、舊版單檔；std 在就不會被顯示，刪不掉
     *     也無害，下次開跑由 [NightPages.leftovers] 清）。
     *  6. 寫目前的規則版本記號、刪同頁舊記號（[writeRulesStamp]）。寫不出來＝記錯、整章標失敗（[NightChapter.result]），
     *     這頁的夜讀版照樣能看、但會顯示「可更新」，重試時重做。
     * **本函式不 suspend**：效能探針的 `thr=` 量的是同一條執行緒。
     */
    private class ObsoleteNightSource : RuntimeException()

    private fun renderNightPage(
        job: NightJob,
        ticket: NightTicket<NightNets>,
        chapter: NightChapter,
    ): NightPageOutcome {
        val img = job.img
        val name = job.name
        val round = NightRound(chapter.chapterDir, chapter.matDir, img, name, chapter.webpFmt)
        try {
            val sourceLock = pageLock(img)
            if (!sourceLock.tryLock(round)) return NightPageOutcome.DROPPED
            val policyWitness: NightPolicy.Witness
            val token = try {
                NightSourceRevision.ensureCommitted(context, chapter.chapterDir, chapter.matDir, name)
                policyWitness = NightPolicy.snapshot(chapter.chapterDir, chapter.matDir, name)
                sourceToken(chapter.chapterDir, img, name)
            } finally {
                sourceLock.unlock(round)
            }
            round.bindSource(token, policyWitness)
            // The producer's budget probe can precede a recapture; decode using current bounds.
            val bounds = probeNightBounds(chapter.chapterDir, img) ?: throw NightImageReadException()
            // 過期競態的前置快照：decode 前記成品頁 (mtime, size)，寫完後再比（見下）。
            val stamp = img.lastModified() to img.length()
            TraceLog.log("night", "$name decode.start")
            // 逐頁效能探針（見 NightPerfProbe）：分辨 CPU 限速、記憶體回收與讓路。
            val probe = NightPerfProbe.start()
            val tDecode = SystemClock.elapsedRealtime()
            val page =
                decodeForNight(chapter.chapterDir, img, BitmapFactory.Options().apply { inSampleSize = bounds.sample })
                    ?: throw NightImageReadException()
            val decodeMs = SystemClock.elapsedRealtime() - tDecode
            val stats = NightReadStats()
            var extraCount = 0
            var extraFrom = "-"
            var inpaintDims = "-"
            // 讀素材時的來源與翻譯在不在跑：換檔後判「素材是不是讀完之後才寫好」用（[NightTextBoxes.appearedLate]）
            var pickSource = NightTextBoxes.Source.NONE
            var translatingAtRead = false
            try {
                if (chapter.skipColor && isColorPage(page)) {
                    // 彩頁略過：不產生（reader 顯示原圖）、算作已處理（否則整章永遠「差幾頁」）。下次 resume 會再
                    // 量一次（解碼 + 取樣很便宜），不落任何標記檔。
                    // 這頁走到這裡＝它的夜讀版（若有）已不新鮮、被強制重做、或是舊規則產生的：照目前設定彩頁不該有夜讀版，
                    // 留著它就一直是舊版（章節列永遠「可更新」、一鍵更新也補不掉），所以一起刪掉（同作廢的順序）。
                    TraceLog.log("night", "$name SKIP colour page")
                    if (!sourceLock.tryLock(round)) return NightPageOutcome.DROPPED
                    try {
                        if (sourceToken(chapter.chapterDir, img, name) != token) return NightPageOutcome.DROPPED
                        if (!retireNightForColor(chapter.chapterDir, chapter.matDir, name, policyWitness)) {
                            chapter.error(
                                "$name\tCannot retire previous Night image for skipped color page",
                                TranslationFailureCode.STORAGE,
                            )
                            return NightPageOutcome.DONE
                        }
                    } finally {
                        sourceLock.unlock(round)
                    }
                    chapter.pageDone(skip = true)
                    return NightPageOutcome.DONE
                }
                // 譯後頁：翻譯素材的原文行框併進偵測（補短譯文漏抓、拉大泡比值分母；無素材＝空），去字遮罩給「更多」的
                // 孤島規則（nightread 規則版本 4；沒有素材也沒有遮罩檔／頁已還原成原圖＝null）。素材 json 只讀一次。
                // 行框先看完整素材 json，沒有才看夜讀文字框檔（只存夜讀素材的頁，[saveNightMaterials]；先後與防過期見
                // [NightTextBoxes.pick]）。遮罩怎麼帶見 [NightTextBoxes.maskUse]：文字框檔的頁要遮罩檔大小跟檔裡記的一樣；
                // 文字框檔對不上這張頁（頁檔換過）或讀不出來＝同時寫的遮罩也拿不準，一起不帶。
                // [translating]：讀素材之前翻譯在不在跑（[TranslationBusy]；記在頁檔快照之後）。在跑＝可能有頁正在落地、素材
                // 讀完之後才寫好，換檔後要再查一次（[lateNightMaterials]）。
                val translating = TranslationBusy.active.value > 0
                val base = OriginalMaterial.base(name)
                val materials = decodeMaterials(chapter.matDir, base)
                var boxesFile: UniFile? = null
                var boxes: NightTextBoxes.Boxes? = null
                if (materials == null) {
                    boxesFile = job.boxes
                        ?: if (NightTextBoxes.mayHaveLateBoxes(translating, stamp.first, chapter.startedAt)) {
                            findNightBoxes(chapter.matDir, name)
                        } else {
                            null
                        }
                    boxes = boxesFile?.let { readNightBoxes(chapter.matDir, it, name) }
                    if (boxes == null && job.boxes != null) {
                        // 開章快照的檔案句柄讀不出來（檔被刪掉重寫過，句柄指到舊的）→ 照名字再找一次
                        boxesFile = findNightBoxes(chapter.matDir, name)
                        boxes = boxesFile?.let { readNightBoxes(chapter.matDir, it, name) }
                    }
                }
                // 開章時看到過文字框檔、現在卻找不到也算「有、但拿不準」（遮罩一起不帶），不退回只存遮罩的舊頁那條
                val boxesPresent = boxesFile != null || job.boxes != null
                val pick = NightTextBoxes.pick(materials, boxes, boxesPresent, bounds.w, bounds.h, stamp.second)
                pickSource = pick.source
                translatingAtRead = translating
                if (pick.source == NightTextBoxes.Source.STALE_BOXES) {
                    val line = if (boxes == null) {
                        "夜讀文字框檔讀不出來，文字框與遮罩都不帶"
                    } else {
                        "夜讀文字框檔與頁對不上（${boxes.width}x${boxes.height}/${boxes.pageBytes}B 對 " +
                            "${bounds.w}x${bounds.h}/${stamp.second}B），文字框與遮罩都不帶"
                    }
                    TraceLog.log("night", "$name $line")
                    logcat(LogPriority.WARN) { "夜讀頁 $name $line" }
                }
                extraFrom = pick.source.name
                val extra = nightExtraLines(pick.quads, bounds.sample)
                extraCount = extra.size
                val inpaint = nightInpaintMask(
                    chapter.matDir,
                    base,
                    materials,
                    NightTextBoxes.maskUse(pick, boxes, job.hasMask),
                    bounds.sample,
                    page,
                )
                inpaint?.let { inpaintDims = "${it.width}x${it.height}" }
                val nets = ticket.nets
                // 引擎一次分析、產品兩檔（[NightLevel.engineTiers]＝L2、L3）依序交 ARGB_8888（>3.5 MPx 自動縮、輸出縮後
                // 尺寸）；sink 回傳後引擎就 recycle，所以這裡在 sink 裡寫完。page 與 inpaint 所有權不變：inpaint 在這次呼叫
                // 一結束就 recycle（引擎重繪前已轉成自己的遮罩），page 下面自己 recycle。
                val rendered = try {
                    NightReadRenderer.renderTiers(
                        page,
                        detector = nets.detector,
                        charSeg = nets.segmenter,
                        beforeInference = { ticket.checkpoint() },
                        base = chapter.base,
                        stats = stats,
                        extraLines = extra,
                        inpaintMask = inpaint,
                        // 重繪前檢查點：只問要不要繼續，不動任何檔（舊檔留到換檔那一刻，見寫入順序）
                        beforeRender = { ticket.keep() },
                        tiers = NightLevel.engineTiers,
                    ) { tier, bmp ->
                        val level = checkNotNull(NightLevel.ofTier(tier)) { "Unexpected Night tier ${tier.key}" }
                        round.record(level, hasBitmap = bmp != null)
                        // 1. 與前一檔相同（bmp == null；只會是更多）不存；有圖的檔位一律只寫暫存
                        if (bmp != null) {
                            if (!sourceLock.tryLock(round)) throw ObsoleteNightSource()
                            try {
                                if (sourceToken(chapter.chapterDir, img, name) != token) throw ObsoleteNightSource()
                                round.write(level, bmp)
                            } finally {
                                sourceLock.unlock(round)
                            }
                        }
                    }
                } catch (t: Throwable) {
                    // 2. 交檔途中出錯：這一輪的暫存全刪、舊檔沒動（推論階段出錯時本來就沒寫任何檔）
                    round.discard()
                    throw t
                } finally {
                    inpaint?.recycle()
                }
                if (!rendered) {
                    // 暫停／取消，或讓路時不是最早那頁：不寫檔、不計 done、不記錯，丟回待做（heap 由 finally 放掉）
                    TraceLog.log("night", "$name DROPPED before render ${ticket.describe()}")
                    return NightPageOutcome.DROPPED
                }
            } finally {
                page.recycle()
            }
            if (!sourceLock.tryLock(round)) {
                round.discard()
                return NightPageOutcome.DROPPED
            }
            try {
                if (sourceToken(chapter.chapterDir, img, name) != token) {
                    round.discard()
                    return NightPageOutcome.DROPPED
                }
                if (NightPolicy.snapshot(chapter.chapterDir, chapter.matDir, name) != policyWitness) {
                    round.discard()
                    return NightPageOutcome.DROPPED
                }
                // 3. 過期競態：產生期間成品頁被覆寫（重翻／重繪／即時翻落地）→ 剛寫的夜讀版是舊畫面，且它的 mtime 晚於覆寫、
                // isFresh 會誤判新鮮；刪掉、記錯、不計 done，留待下次補做（覆寫端的 invalidateNightPage 可能搶在我們落地之前
                // 跑、刪不到這份，所以這裡要自己驗；換檔前驗一次＝大多數情況連完成標記都不落地）。舊檔也一起刪：成品頁變了，
                // 舊夜讀版同樣是舊畫面。
                if (stamp != (img.lastModified() to img.length())) {
                    round.discard()
                    deleteNightFiles(chapter.matDir, NightPages.artifactNames(name))
                    return nightPageStale(chapter, name)
                }
                // 4. 換檔：刪舊 std→more（std 刪不掉就停）→ 新 more 改名 → 新 std 改名（完成標記）。舊檔刪不掉＝放棄這頁、記錯、
                // 下次再做。
                if (!round.commit()) {
                    round.discard()
                    TraceLog.log("night", "$name CLEAR FAILED old night files kept")
                    logcat(LogPriority.WARN) { "夜讀頁 $name 舊夜讀檔刪不掉，放棄這頁、留待下次補做" }
                    chapter.error("$name\t舊夜讀檔刪不掉，留待下次補做", TranslationFailureCode.STORAGE)
                    return NightPageOutcome.DONE
                }
                // 5. 改名後再驗一次過期，然後刪舊格式
                if (stamp != (img.lastModified() to img.length())) {
                    deleteNightFiles(chapter.matDir, NightPages.artifactNames(name))
                    return nightPageStale(chapter, name)
                }
                // 5b. 素材讀完之後才寫好（同章翻譯並行：頁檔在記快照之前已被覆蓋，遮罩／文字框或完整素材 json 卻還沒寫完）→
                // 剛換好的夜讀版少了框（泡會維持灰底黑字），而且它比頁檔新、之後會一直被當成新鮮版。刪掉、留待下次補做。
                // 只在讀素材之前翻譯正在跑、而且當時沒拿到可用的框時才查（[NightTextBoxes.appearedLate]），平常不多列素材夾。
                if (translatingAtRead &&
                    lateNightMaterials(chapter.matDir, name, pickSource, bounds.w, bounds.h, stamp.second)
                ) {
                    deleteNightFiles(chapter.matDir, NightPages.artifactNames(name))
                    return nightPageStale(chapter, name, "翻譯素材在產生期間才寫好，留待下次補做")
                }
                // 完成標記落地 → 三檔格式與舊版單檔作廢（有 std 就只讀兩檔）。刪不掉也無害：不會再被顯示，下次開跑清掉。
                deleteNightFiles(chapter.matDir, NightPages.oldFormatNames(name))
                // 6. 規則版本記號：std 落地之後才寫（中途被殺＝新頁看起來像舊版、下次多做一次，不會讓舊頁冒充新版）
                if (NightPolicy.snapshot(chapter.chapterDir, chapter.matDir, name) != round.publishedWitness()) {
                    return nightPageStale(chapter, name, "Night source/material revision changed")
                }
                if (!writeRulesStamp(chapter, name, round.policyStamps(), round.publishedWitness())) {
                    chapter.stampFailed("$name\t規則版本記號寫不出來（這頁會一直顯示可更新，這章標失敗、重試只補這種頁）")
                }
                val scaled = stats.scaledTo?.let { "${it.first}x${it.second}" } ?: "-"
                val line = "detect=${stats.detectMs}ms mask=${stats.maskMs}ms render=${stats.renderMs}ms " +
                    "decode=${decodeMs}ms encode=${round.encodeMs}ms tiers=[${stats.tierMs.orEmpty()}] " +
                    "files=${round.written()} scaledTo=$scaled extraLines=$extraCount($extraFrom) inpaint=$inpaintDims"
                val perf = "${ticket.describe()} ${probe.finish(context)} stages=[${stats.stagesMs.orEmpty()}]"
                logcat { "夜讀 $name $line $perf" }
                TraceLog.log("night", "$name done $line")
                TraceLog.log("night", "$name perf $perf")
                chapter.pageDone(skip = false)
                return NightPageOutcome.DONE
            } finally {
                sourceLock.unlock(round)
            }
        } catch (_: ObsoleteNightSource) {
            round.discard()
            return NightPageOutcome.DROPPED
        } catch (e: NcnnForwardAbortedException) {
            // 推論前／等鎖時放棄（暫停／取消，或讓路時不是最早那頁）：同重繪前放棄，丟回待做（page 已由 finally recycle；
            // 推論階段還沒刪舊檔、也沒寫新檔）
            TraceLog.log("night", "$name DROPPED before inference ${ticket.describe()}")
            return NightPageOutcome.DROPPED
        } catch (e: CancellationException) {
            round.discard()
            throw e
        } catch (oom: OutOfMemoryError) {
            // ★ OOM 不混進一般例外：page 已由 finally recycle、這一輪寫出的檔已由 discard 刪掉（寫檔階段的 OOM 由
            // compressToFile 吞成 false → 拋 IllegalStateException、同樣先 discard）。交給 NightPump：這章剩下的上限 1，
            // 主迴圈後補跑一輪，仍 OOM 才記錯。
            round.discard()
            TraceLog.log("night", "$name OOM ${oom.message}")
            logcat(LogPriority.ERROR, oom) { "夜讀頁記憶體不足（已隔離、稍後一次一頁補跑）$name" }
            return NightPageOutcome.OOM
        } catch (e: Error) {
            if (e !is VirtualMachineError) round.discard()
            throw e
        } catch (t: Exception) {
            // ★ 單頁例外隔離（解碼／IO／native）：記錯、續其他頁，不炸整章。
            round.discard()
            TraceLog.log("night", "$name EXCEPTION ${t.javaClass.simpleName}: ${t.message}")
            logcat(LogPriority.ERROR, t) { "夜讀頁例外（已隔離、續其他頁）$name" }
            val code = when (t) {
                is NightImageReadException -> TranslationFailureCode.IMAGE_READ
                is IOException -> TranslationFailureCode.STORAGE
                else -> TranslationFailureCode.RENDER
            }
            chapter.error("$name\t例外 ${safeExceptionSummary(t)}", code)
            return NightPageOutcome.DONE
        }
    }

    /**
     * 這頁夜讀版換檔完成後寫目前的規則版本記號（[NightPages.rulesStampName]，空檔；已存在＝重用，例如同版本強制重做），
     * 再刪掉開跑時列到的同頁其他版本記號（刪不掉無害：版本取同頁最大，下次開跑也會清）。回傳記號有沒有寫成。
     */
    private fun writeRulesStamp(
        chapter: NightChapter,
        page: String,
        policyStamps: List<String>,
        witness: NightPolicy.Witness,
    ): Boolean {
        val stamp = NightPages.rulesStampName(page)
        // Numeric legacy stamp is optional compatibility metadata; long legal source names
        // use hashed images/proofs and must never fail solely because this old suffix overflows.
        if (stamp.toByteArray(Charsets.UTF_8).size <= 255) createEmptyNamed(chapter.matDir, stamp)
        val created = ArrayList<UniFile>(policyStamps.size)
        try {
            for (name in policyStamps) {
                // Generation-specific authorities are never reused or overwritten.
                val file = LocalChapterStorage.createNewContainedFile(chapter.matDir, name, allowDotFile = true)
                    ?: return false
                created += file
                val bytes = NightPolicy.encode(checkNotNull(NightPolicy.parse(name)), witness)
                val output = openTruncating(chapter.matDir, file, name, allowDotFile = true) ?: return false
                output.use { it.write(bytes) }
                val actual = openInput(chapter.matDir, file)?.use { NightPolicy.readBounded(it, 512) } ?: return false
                if (!actual.contentEquals(bytes)) return false
            }
            // Remove old numeric records only after the complete pair has been published.
            val others = chapter.stampsAtStart[page].orEmpty().filter { it != stamp && it !in policyStamps }
            if (others.isNotEmpty()) deleteNightFiles(chapter.matDir, others)
            NightSourceRevision.changed(chapter.chapterDir, page)
            created.clear() // transfer the complete authority pair to the committed page
            return true
        } finally {
            // Failure never deletes originals/unrelated metadata or reuses an old proof.
            created.forEach { file ->
                runCatching {
                    val fileName = file.name
                    if (fileName != null && fileName in policyStamps) {
                        deleteFileOnly(chapter.matDir, file, fileName)
                    }
                }
            }
        }
    }

    /**
     * 在 [dir] 建（或重用）名叫 [name] 的空檔，而且檔名要**一字不差**：有的儲存位置會替不認得的副檔名補副檔名、或在同名時
     * 改名成「name (1)」，那樣記號等於沒寫（查的是原名）——建出來名字不對就刪掉、回 false。例外也回 false。
     */
    private fun createEmptyNamed(dir: UniFile, name: String): Boolean = try {
        LocalChapterStorage.findOrCreateContainedFile(dir, name, allowDotFile = true) != null
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        logcat(LogPriority.WARN, e) { "建空檔失敗 $name" }
        false
    }

    /**
     * 這個素材夾寫不寫得出版本記號（[NightPages.STAMP_PROBE]：建一個同類的空檔、檢查檔名、再刪掉）。產生端在載模型之前問一次，
     * 寫不出來就整章報錯，不要做完整章才發現每頁都沒有記號。
     */
    private fun probeStampWritable(matDir: UniFile): Boolean {
        val ok = createEmptyNamed(matDir, NightPages.STAMP_PROBE)
        deleteFileOnly(matDir, matDir.findFile(NightPages.STAMP_PROBE), NightPages.STAMP_PROBE)
        return ok
    }

    /** 過期競態的收尾：記錯（[reason]）、不計 done（下次補做）。呼叫端已刪掉這頁的夜讀檔。 */
    private fun nightPageStale(
        chapter: NightChapter,
        name: String,
        reason: String = "頁圖在產生期間被覆寫，留待下次補做",
    ): NightPageOutcome {
        TraceLog.log("night", "$name STALE during render, night files dropped: $reason")
        logcat(LogPriority.WARN) { "夜讀頁 $name 丟棄：$reason" }
        chapter.error("$name\t$reason", TranslationFailureCode.RENDER)
        return NightPageOutcome.DONE
    }

    /**
     * 換檔之後再看一次素材夾（[renderNightPage] 5b）：這頁讀素材時沒拿到可用的框（[source] 是 NONE 或 STALE_BOXES），現在卻
     * 有了完整素材 json 或對得上這張頁（[pageWidth]×[pageHeight]／[pageBytes]）的文字框檔 → true（判準見
     * [NightTextBoxes.appearedLate]）。只列一次素材夾。列不出來 → false（照舊留著這頁：少了框只會讓泡維持灰底，不會塗錯）。
     */
    private fun lateNightMaterials(
        matDir: UniFile,
        name: String,
        source: NightTextBoxes.Source,
        pageWidth: Int,
        pageHeight: Int,
        pageBytes: Long,
    ): Boolean {
        if (source != NightTextBoxes.Source.NONE && source != NightTextBoxes.Source.STALE_BOXES) return false
        val files = runCatchingNonFatal { matDir.listFiles() } ?: return false
        val jsonName = NightTextBoxes.materialsJsonName(name)
        val boxesName = NightTextBoxes.fileName(name)
        var hasJson = false
        var boxesFile: UniFile? = null
        for (f in files) {
            val fileName = f.name ?: continue
            if (!LocalChapterStorage.isContainedFile(matDir, f, expectedName = fileName, allowDotFile = true)) continue
            when (fileName) {
                jsonName -> hasJson = true
                boxesName -> boxesFile = f
            }
        }
        val boxesNow = if (hasJson) null else boxesFile?.let { readNightBoxes(matDir, it, name) }
        return NightTextBoxes.appearedLate(source, true, hasJson, boxesNow, pageWidth, pageHeight, pageBytes)
    }

    /**
     * 一頁一輪的夜讀寫檔帳（只在一條 worker 上用）：[write] 把每個檔位寫成暫存（舊檔不動），[commit] 才一口氣換檔，
     * 失敗時 [discard] 刪掉這一輪的暫存（與換檔途中已改名的 more），不留半套。
     */
    private inner class NightRound(
        private val chapterDir: UniFile,
        private val matDir: UniFile,
        private val sourcePage: UniFile,
        private val page: String,
        private val format: Bitmap.CompressFormat,
    ) {
        private var expectedSourceToken: SourceToken? = null
        private var expectedPolicyWitness: NightPolicy.Witness? = null

        fun bindSource(token: SourceToken, witness: NightPolicy.Witness) {
            expectedSourceToken = token
            expectedPolicyWitness = witness
        }

        /** 已寫好暫存、還沒改名的檔位。 */
        private val tmps = ArrayList<NightLevel>(2)

        /** 換檔途中已改成最終名的 more（std 改名失敗時要拆掉，免得變成孤兒）。 */
        private val finals = ArrayList<String>(1)
        private val levels = ArrayList<String>(2)
        private val recipe = LinkedHashMap<NightLevel, Boolean>()
        private val generation = java.util.UUID.randomUUID().toString().replace("-", "")
        private var committedPolicyNames: List<String>? = null

        fun record(level: NightLevel, hasBitmap: Boolean) {
            check(level !in recipe) { "Duplicate night tier" }
            check(level != NightLevel.STANDARD || hasBitmap) { "Night standard cannot be deduplicated" }
            recipe[level] = hasBitmap
        }

        fun policyStamps(): List<String> = checkNotNull(committedPolicyNames) { "Night round not committed" }
        fun publishedWitness(): NightPolicy.Witness = checkNotNull(expectedPolicyWitness)

        /** 這一輪編碼＋寫檔的總耗時（ms）。 */
        var encodeMs = 0L
            private set

        fun write(level: NightLevel, bmp: Bitmap) {
            val t = SystemClock.elapsedRealtime()
            tmps += level // 先記帳再寫：寫到一半失敗也要被 discard 清掉
            writeNightAtomic(matDir, NightPages.levelName(page, level), bmp, format, commit = false)
            levels += level.fileKey
            encodeMs += SystemClock.elapsedRealtime() - t
        }

        /**
         * 換檔：刪這頁舊的 std→more（std 先刪，reader 立刻退回三檔格式／舊版單檔／原圖、不會把新 more 配上舊 std）→ 新 more
         * 暫存改名 → 新 std 暫存改名（完成標記）。舊檔刪不掉 → 回 false（呼叫端 [discard]、記錯）；改名失敗拋
         * [IllegalStateException]（呼叫端 catch 後 [discard]）。三檔格式與舊版單檔不在這裡刪（std 落地、再驗過期之後才刪）。
         * **舊 std 刪不掉就停、不碰舊 more**（`stopOnFailure`）：否則這頁剩下「舊 std、沒有 more」——更多會退到標準（L2），
         * 而舊 std 不比頁圖舊、被當成新鮮，之後一般的產生都跳過這頁，直到手動「以目前設定重新產生」。停在這裡則舊的兩檔
         * 原封不動（照舊顯示）；std 刪掉了、more 刪不掉時，more 沒了 std 就是孤兒（reader 不認、下次開跑清掉），這頁也
         * 沒有完成標記、下次照樣重做。
         */
        fun commit(): Boolean {
            check(NightPolicy.snapshot(chapterDir, matDir, page) == expectedPolicyWitness) {
                "Night source/material revision changed"
            }
            check(NightLevel.STANDARD in tmps) { "夜讀標準檔沒寫出來" }
            check(recipe.keys == NightLevel.entries.toSet()) { "Incomplete night tier recipe" }
            check(tmps.toSet() == recipe.filterValues { it }.keys) { "Night tier write recipe mismatch" }
            val proofs = NightPolicy.names(page, generation, moreDistinct = recipe.getValue(NightLevel.MORE))
            // Validate all write components and the generation collision BEFORE deleting authority
            // or image data. A valid long source name can exceed the proof limit: fail preserving it.
            (NightPages.currentNames(page) + NightPages.currentNames(page).map(NightPages::tmpName)).forEach {
                check(
                    it.toByteArray(Charsets.UTF_8).size <= 255 && it.none { c ->
                        c == '/' || c == '\\' || c.code < 32
                    },
                )
            }
            check(
                proofs.all { LocalSourcePath.isSafeWriteTarget(matDir, it, allowDotFile = true) } &&
                    proofs.none { matDir.findFile(it) != null },
            ) { "Night proof generation collision" }
            val oldProofs = matDir.listFiles()?.mapNotNull { file ->
                val fileName = file.name ?: return@mapNotNull null
                if (!NightPolicy.belongsTo(fileName, page)) return@mapNotNull null
                if (!LocalChapterStorage.isContainedFile(matDir, file, expectedName = fileName, allowDotFile = true)) {
                    return false
                }
                fileName
            } ?: throw java.io.IOException("Cannot list existing night authority")
            if (!deleteNightFiles(matDir, oldProofs, stopOnFailure = true)) return false
            // Revoke cached old proof URIs durably before touching fixed final image names as
            // well. This barrier is auxiliary; source pixels/materials are unchanged here.
            val publication = NightSourceRevision.beginPublication(
                context,
                chapterDir,
                matDir,
                page,
                checkNotNull(expectedPolicyWitness),
            )
            try {
                if (!deleteNightFiles(matDir, NightPages.currentNames(page), stopOnFailure = true)) return false
                for (level in tmps.filter { it != NightLevel.STANDARD }) {
                    val finalName = NightPages.levelName(page, level)
                    tmps -= level // commitNightTmp 失敗時自己刪暫存
                    commitNightTmp(matDir, finalName)
                    finals += finalName
                }
                tmps -= NightLevel.STANDARD
                commitNightTmp(matDir, NightPages.levelName(page, NightLevel.STANDARD))
                finals.clear()
                committedPolicyNames = proofs
            } finally {
                // Even a derived-image failure has not changed the protected source/materials;
                // settle this barrier with a fresh UUID, never restore the previous revision.
                publication.committed()
                expectedPolicyWitness = NightPolicy.snapshot(chapterDir, matDir, page)
            }
            return true
        }

        /** 刪掉這一輪的暫存與換檔途中已改名的 more（best-effort）。可重複呼叫。 */
        fun discard() {
            val lock = pageLock(sourcePage)
            val alreadyHeld = lock.holdsLock(this)
            if (!alreadyHeld && !lock.tryLock(this)) return
            try {
                val expected = expectedSourceToken ?: return
                if (runCatchingNonFatal { sourceToken(chapterDir, sourcePage, page) } != expected) {
                    tmps.clear()
                    finals.clear()
                    return
                }
                if (runCatchingNonFatal { NightPolicy.snapshot(chapterDir, matDir, page) } !=
                    expectedPolicyWitness
                ) {
                    tmps.clear()
                    finals.clear()
                    return
                }
                tmps.forEach { level ->
                    val tmpName = NightPages.tmpName(NightPages.levelName(page, level))
                    deleteFileOnly(matDir, matDir.findFile(tmpName), tmpName)
                }
                tmps.clear()
                finals.forEach { n -> deleteFileOnly(matDir, matDir.findFile(n), n) }
                finals.clear()
            } finally {
                if (!alreadyHeld) lock.unlock(this)
            }
        }

        /** 寫出的檔位（log 用），例如 `std,more`。 */
        fun written(): String = levels.joinToString(",")
    }

    /**
     * 夜讀頁的尺寸與降採樣（只讀檔頭，producer 放行前用來估 heap）。像素數 > 2×[NightReadRenderer.MAX_PIXELS] 才設
     * inSampleSize（2 的冪、取最小能把解碼後像素數壓到 ≤ 2×上限的值），再交給 [NightReadRenderer.render]（它自己會再等比
     * 縮到 ≤ 上限）。目的＝別把 20+ MPx 的掃圖整張解進 heap；預算取 2× 而非 1× 是留餘裕給引擎的雙線性等比縮（品質比純
     * 2 的冪降採樣好）。縮後邊長用 ceil 估（保守）：解碼器對非整除邊長的取整因格式而異，寧可多縮一階也別超預算。
     * 開不了串流／讀不到尺寸／不是圖 → null。
     */
    private fun probeNightBounds(chapterDir: UniFile, img: UniFile): NightBounds? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        decodeForNight(chapterDir, img, bounds)
        val w = bounds.outWidth
        val h = bounds.outHeight
        if (w <= 0 || h <= 0) return null
        val budget = 2L * NightReadRenderer.MAX_PIXELS
        var sample = 1
        while (((w + sample - 1L) / sample) * ((h + sample - 1L) / sample) > budget) sample *= 2
        if (sample > 1) TraceLog.log("night", "${img.name} ${w}x$h > 2xMAX_PIXELS -> inSampleSize=$sample")
        return NightBounds(w, h, sample)
    }

    private class NightImageReadException(cause: IOException? = null) : IOException("頁圖解碼失敗", cause)

    private fun decodeForNight(chapterDir: UniFile, img: UniFile, options: BitmapFactory.Options): Bitmap? = try {
        openInput(chapterDir, img, dotFile = false)?.use { BitmapFactory.decodeStream(it, null, options) }
    } catch (e: IOException) {
        throw NightImageReadException(e)
    }

    /**
     * 設定 › 夜讀 的亮度數值 → 引擎的**基礎**參數（字 [NightReadParams.ink]／描亮邊線 [NightReadParams.edgeInk]／人物描邊
     * [NightReadParams.strokeObjV]／底色／場景亮度上限／墨線發光上限）。這裡再 clamp 一次（設定頁滑桿已限範圍，
     * 但 pref 可被匯入的備份帶進奇怪值）；發光上限鎖 < 場景上限（研究端不變式：線永遠比紙暗）。
     * 背景填黑的檔位（貼紙篩選、偽泡與亮島關閉）**不在這裡**：產生時兩檔（[NightLevel]）一律備齊，參數由 nightread 的
     * `NightTier.apply` 單一來源套上（[NightReadRenderer.renderTiers]）；偏好 `nightread_fill_level` 只決定 reader 顯示哪一檔。
     * 其餘參數維持 library 預設（改它等於改演算法）。
     */
    private fun nightBaseParams(): NightReadParams {
        val p = translationPreferences
        val bg = p.nightReadBg.get().coerceIn(0, 64)
        val dimCeil = p.nightReadDimCeil.get().coerceIn(bg + 20, 255)
        return NightReadParams(
            bg = bg,
            ink = p.nightReadInk.get().coerceIn(bg + 40, 255),
            edgeInk = p.nightReadEdgeInk.get().coerceIn(bg + 20, 255),
            strokeObjV = p.nightReadStrokeObjV.get().coerceIn(bg + 20, 255),
            dimCeil = dimCeil,
            glowCap = p.nightReadGlowCap.get().coerceIn(bg, dimCeil - 1),
        )
    }

    /**
     * 頁面是不是彩頁（「略過彩色頁」用）：每 8 px 取樣算 RGB 極差（彩度）的平均，> [COLOR_PAGE_CHROMA] 就當彩頁。
     * 黑白掃描頁經 JPEG 後彩度均值通常 < 5、淡彩底也在 10 以下；彩頁動輒 30+。只看均值：黑白頁上一小塊紅章不算彩頁。
     */
    private fun isColorPage(bmp: Bitmap): Boolean {
        val w = bmp.width
        val h = bmp.height
        val step = 8
        val cols = (w + step - 1) / step
        val row = IntArray(w)
        var sum = 0L
        var n = 0L
        var y = 0
        while (y < h) {
            bmp.getPixels(row, 0, w, 0, y, w, 1)
            var x = 0
            while (x < w) {
                val c = row[x]
                val r = (c shr 16) and 0xFF
                val g = (c shr 8) and 0xFF
                val b = c and 0xFF
                sum += maxOf(r, g, b) - minOf(r, g, b)
                n++
                x += step
            }
            y += step
        }
        if (n == 0L) return false
        return sum.toDouble() / n > COLOR_PAGE_CHROMA
    }

    /**
     * 譯後頁的「額外文字行」：這頁翻譯時的原文行四邊形（[NightTextBoxes.pick] 選好、濾好的：完整素材 `.yakuyomi/<base>.json`
     * 各文字區依序攤平，沒有才用夜讀文字框檔 `<頁檔名>.nightboxes.json`，兩份內容逐點相同）→ [TextLine]（score 1f），給
     * [NightReadRenderer.render] 與偵測結果聯集。素材字框是日文原框、比譯文大，既補 DBNet 對短譯文（「咦」「是的」）的漏抓，
     * 也把「泡面積：字框長邊²」的分母拉大——真機兩章 11 顆整顆白泡全救回、零退步（nightread docs/DECISIONS「譯後頁的泡」）。
     * 頁圖若以 inSampleSize 降採樣解碼，座標同步除以 [sample]。沒有框（未翻譯的章、沒存素材、框對不上這張頁）→ 空清單、
     * 照舊只用偵測。
     */
    private fun nightExtraLines(quads: List<List<List<Float>>>, sample: Int): List<TextLine> {
        if (quads.isEmpty()) return emptyList()
        val inv = 1f / sample
        return quads.map { q -> TextLine(q.map { Pt(it[0] * inv, it[1] * inv) }, 1f) }
    }

    /**
     * 開章快照沒看到這頁的夜讀文字框檔時再找一次（夜讀開跑之後才翻好的頁；SAF 上一次 findFile＝列一次素材夾，跟每頁數秒的
     * 夜讀比可以忽略）。找不到或例外 → null。
     */
    private fun findNightBoxes(matDir: UniFile, pageFileName: String): UniFile? = runCatchingNonFatal {
        findChild(matDir, NightTextBoxes.fileName(pageFileName))
    }

    /** 讀夜讀文字框檔（[NightTextBoxes.decode]）。讀不出、解不開 → null（記 log，這頁當作沒有）。OOM 照拋。 */
    private fun readNightBoxes(matDir: UniFile, file: UniFile, pageFileName: String): NightTextBoxes.Boxes? {
        val text = try {
            readBoundedText(matDir, file, MAX_SIDECAR_TEXT_BYTES)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Error) {
            throw e
        } catch (e: Exception) {
            logcat(LogPriority.WARN, e) { "夜讀頁 $pageFileName 文字框檔讀不出來，這頁不帶" }
            null
        } ?: return null
        return NightTextBoxes.decode(text).also { boxes ->
            if (boxes == null) logcat(LogPriority.WARN) { "夜讀頁 $pageFileName 文字框檔解不開（或版本看不懂），這頁不帶" }
        }
    }

    /**
     * 譯後頁的去字遮罩（[loadMask]：`.yakuyomi/<base>.mask.png`，舊素材退 json 內嵌）→ [NightReadRenderer.renderTiers] 的
     * inpaintMask，給 nightread「更多」的孤島規則（規則版本 4：去字區旁的小塊不塗）。以與頁圖相同的 inSampleSize（[sample]）
     * 解碼，大頁不必整張解進記憶體；引擎再跟頁一起縮到工作尺寸（最近鄰）。
     * 尺寸要與解碼後的 [page] 每邊相差 ≤ 1 px（降採樣的取整：頁 JPEG 進位、遮罩 PNG 捨去；不降採樣時兩者同尺寸）。
     * 沒有 json、只有夜讀素材的頁（沒開保留素材、夜讀開著時翻的，[saveNightMaterials]；這個改動之前的版本只存遮罩）也讀：
     * 那種頁一定是譯後頁（沒有原圖素材，還原不了）。[use]＝怎麼帶（[NightTextBoxes.maskUse]）：不帶（日文頁、文字框檔對不上
     * 或沒寫成遮罩——不 findFile，日文頁省一次 SAF 查詢）、帶但不比大小（完整素材、只存遮罩的舊頁）、遮罩檔大小要剛好是文字框
     * 檔記的（只存夜讀素材的頁；對不上＝遮罩被換過，不帶）。
     * 回 null＝與規則版本 3 相同：沒有素材、頁已還原成原圖（method＝[ORIGINAL_METHOD]：頁上是日文原圖，這份遮罩描述的
     * 去字不在這張圖上；nightread 的契約是日文頁傳 null）、沒有遮罩、大小對不上、解不開或讀檔例外（記 log、這頁照做），
     * 尺寸對不上（舊素材對不上這張頁，記 log）。OOM 照拋（[renderNightPage] 單獨處理）。回傳的 Bitmap 呼叫端用完要 recycle。
     */
    private fun nightInpaintMask(
        matDir: UniFile,
        base: String,
        materials: PageMaterials?,
        use: NightTextBoxes.MaskUse,
        sample: Int,
        page: Bitmap,
    ): Bitmap? {
        if (materials?.method == ORIGINAL_METHOD) return null
        val expectBytes = when (use) {
            NightTextBoxes.MaskUse.Skip -> return null
            NightTextBoxes.MaskUse.Unchecked -> null
            is NightTextBoxes.MaskUse.Exact -> use.bytes
        }
        val mask = try {
            loadMask(matDir, base, materials, sample, expectBytes)
        } catch (e: Exception) {
            logcat(LogPriority.WARN, e) { "夜讀頁 $base 去字遮罩讀不出來，這頁不帶遮罩" }
            null
        } ?: return null
        if (abs(mask.width - page.width) > 1 || abs(mask.height - page.height) > 1) {
            val line = "去字遮罩 ${mask.width}x${mask.height} 與頁 ${page.width}x${page.height}（sample=$sample）對不上，不帶遮罩"
            TraceLog.log("night", "$base $line")
            logcat(LogPriority.WARN) { "夜讀頁 $base $line" }
            mask.recycle()
            return null
        }
        return mask
    }

    /**
     * 夜讀檔**原子落地**：先把 [bmp] 壓進 [matDir] 同夾暫存名（`<finalName>.tmp`；reader 只認最終名、絕不會讀到半截檔），
     * 檢查不是空檔；[commit]＝true 再 [commitNightTmp] 改名成 [finalName]，false＝停在暫存（兩檔版一律如此：全部寫完、
     * 過期檢查過了才由 [NightRound.commit] 換檔，見 [renderNightPage]）。任一步失敗 → 刪暫存（不留孤兒）、拋 [IllegalStateException]（呼叫端記錯、續下一頁）。
     * 寫檔走 [compressToFile]（"wt" 截斷；殘留暫存被重用也不會留舊尾）。
     */
    private fun writeNightAtomic(
        matDir: UniFile,
        finalName: String,
        bmp: Bitmap,
        format: Bitmap.CompressFormat,
        commit: Boolean,
    ) {
        val tmpName = NightPages.tmpName(finalName)
        if (!compressToFile(matDir, tmpName, bmp, format, nightQuality(format))) {
            deleteFileOnly(matDir, matDir.findFile(tmpName), tmpName)
            throw IllegalStateException("夜讀版寫檔失敗")
        }
        val tmp = findChild(matDir, tmpName) ?: throw IllegalStateException("夜讀版暫存檔寫完卻找不到")
        if (tmp.length() <= 0L) {
            // compress 回 true 但檔是空的（SAF 串流異常）：別把空檔升成最終名、reader 會端出解不開的夜讀版
            deleteFileOnly(matDir, tmp, tmpName)
            throw IllegalStateException("夜讀版暫存為空")
        }
        if (commit) commitNightTmp(matDir, finalName)
    }

    /**
     * 夜讀版的壓縮參數：無損 WebP 的 quality 是「壓縮多用力」，不影響像素——50（2026-10-06；原本 100）。桌面 libwebp 1.3.2
     * 實測夜讀頁：解碼後與原圖逐像素相同（method 0–6 × quality 0／50／100 都是），編碼 681 → 285 ms／頁、檔案大 1.4%。
     * API < 30 退回的有損 WEBP 照舊 100（那裡的 quality 是畫質）。
     */
    private fun nightQuality(format: Bitmap.CompressFormat): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && format == Bitmap.CompressFormat.WEBP_LOSSLESS) 50 else 100

    /**
     * 夜讀暫存 `<finalName>.tmp` → 最終名 [finalName]：先刪既有同名最終檔再 `renameTo`。
     * 找不到暫存或改名失敗 → 刪暫存、拋 [IllegalStateException]。
     */
    private fun commitNightTmp(matDir: UniFile, finalName: String) {
        val tmpName = NightPages.tmpName(finalName)
        val tmp = findChild(matDir, tmpName) ?: throw IllegalStateException("夜讀版暫存檔不見了")
        val previous = LocalChapterStorage.findExistingFileStrict(matDir, finalName, true, "Invalid night image file")
        check(previous == null || deleteFileOnly(matDir, previous, finalName)) { "Cannot replace night image file" }
        val renamed = LocalChapterStorage.renameContainedFile(matDir, tmp, tmpName, finalName, allowDotFile = true)
        if (!renamed) {
            deleteFileOnly(matDir, tmp, tmpName)
            throw IllegalStateException("夜讀版暫存改名失敗（暫存已刪）")
        }
    }

    /**
     * 依序刪 [matDir] 裡的夜讀最終檔 [names]（存在才刪）。呼叫端給的清單都來自 [NightPages]（[NightPages.artifactNames]／
     * [NightPages.currentNames]／[NightPages.oldFormatNames]），每種格式都是**完成標記在前**：先刪標記，這頁在那個格式立刻
     * 「未完成」，reader 不會把殘留的 more 配上別的 std、或殘留的 l2 配上別的 l1。
     * 回傳是否全部刪乾淨（不存在的算乾淨；任何一個刪不掉＝false，呼叫端決定要不要放棄這頁）。
     * [stopOnFailure]＝true：第一個刪不掉就停、後面的不碰（[NightRound.commit] 用：舊 std 還在時不能先把舊 more 刪掉）；
     * false＝盡量刪（作廢、清舊格式：能刪多少算多少）。
     */
    private fun deleteNightFiles(matDir: UniFile, names: List<String>, stopOnFailure: Boolean = false): Boolean {
        var ok = true
        for (n in names) {
            val f = try {
                matDir.findFile(n)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                ok = false
                if (stopOnFailure) return false
                continue
            } ?: continue
            if (!deleteFileOnly(matDir, f, n) || !(runCatchingNonFatal { matDir.findFile(n) == null } ?: false)) {
                logcat(LogPriority.WARN) { "刪夜讀檔失敗 $n" }
                ok = false
                if (stopOnFailure) break
            }
        }
        return ok
    }

    /**
     * 把夜讀的逐頁失敗寫進該章 [ERRORS_FILE]，行格式 `(night)\t<頁名>\t<原因>`（與翻譯錯誤行 `<頁名>\t<原因>` 同檔）。
     * **只替換自己的行**：翻譯錯誤行是「未標記頁待重試」的線索，不能因夜讀跑一輪就被清掉；反過來夜讀重跑也不該累積
     * 重複行。合併後為空 → 刪檔（與 [translateChapter] 的「本輪無錯清舊檔」一致）。best-effort：失敗只記 log。
     */
    private suspend fun writeNightErrors(chapterDir: UniFile, nightErrors: List<String>) {
        try {
            // renderNightChapter also calls this from its cancellation finally block. Waiting for
            // a translation writer must not discard the night errors already collected there.
            withContext(NonCancellable) {
                manifestMutex.withLock {
                    synchronized(errorsFileLock) {
                        val existing = LocalChapterStorage.findExistingFileStrict(
                            chapterDir,
                            ERRORS_FILE,
                            true,
                            "Invalid translation error file",
                        )?.let { f ->
                            readBoundedText(chapterDir, f, MAX_SIDECAR_TEXT_BYTES)?.lineSequence()?.toList()
                        }.orEmpty()
                        val kept = existing.filterNot { it.isBlank() || it.startsWith(NIGHT_ERROR_PREFIX) }
                        val formatted = nightErrors.mapNotNull(::formatNightErrorLine)
                        val merged = kept + formatted
                        if (merged.isEmpty()) {
                            deleteFileOnly(chapterDir, chapterDir.findFile(ERRORS_FILE), ERRORS_FILE)
                        } else {
                            overwriteBytes(chapterDir, ERRORS_FILE, merged.joinToString("\n").toByteArray())
                        }
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Error) {
            throw e
        } catch (e: Exception) {
            logcat(LogPriority.WARN, e) { "寫夜讀錯誤檔失敗 ${chapterDir.name}" }
        }
    }

    /**
     * 作廢某頁的夜讀版（兩檔、三檔格式、舊版單檔，存在才刪；順序見 [NightPages.artifactNames]：標記照查找優先序反過來刪、
     * 附屬檔最後，刪到一半不會退回同頁更舊的夜讀版）。成品頁被覆寫——翻譯落地（[translateChapter]／
     * [persistLivePage]）、換去字法重繪或還原原圖（[reRenderOnePage]）——之後，夜讀版還是**舊畫面**：reader 開夜讀模式會
     * 端出過期的暗色頁（例如成品已換新去字法、夜讀版還是舊排版；還原原圖後夜讀版卻還是譯文）。刪掉＝退回「沒夜讀版 →
     * 顯示正常版」，由開關開著的夜讀佇列（翻完自動排）或章節多選「產生夜讀版」補做。[NightPages.isFresh] 靠 mtime 也擋得住
     * 多數情況，但 SAF 的 mtime 粒度／時鐘不保證，直接刪最穩。best-effort：[matDir] 為 null（無素材夾＝不可能有夜讀版）
     * 或刪失敗只記 log。
     */
    private fun invalidateNightPage(
        matDir: UniFile?,
        pageFileName: String,
        preloadedMaterialNames: Set<String>? = null,
    ) {
        if (matDir == null) return
        // Source revision was already revoked BEFORE the actual source/material write. Keep
        // old derived images for inspection/migration; only their policy authority is retired.
        try {
            val proofs = if (preloadedMaterialNames != null) {
                preloadedMaterialNames.filter { NightPolicy.belongsTo(it, pageFileName) }
            } else {
                NightSourceRevision.inventory(matDir) { NightPolicy.belongsTo(it, pageFileName) }.keys.toList()
            }
            if (proofs.isNotEmpty()) {
                deleteNightFiles(matDir, proofs)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Error) {
            throw e
        } catch (e: Exception) {
            logcat(LogPriority.WARN, e) { "Retiring Night proof failed $pageFileName" }
        }
    }

    /** Page lock owned. Also publishes an event when a later pause/failure prevents chapterDone. */
    private fun retireNightForColor(
        chapter: UniFile,
        materials: UniFile,
        page: String,
        witness: NightPolicy.Witness,
    ): Boolean {
        check(NightPolicy.snapshot(chapter, materials, page) == witness) { "Night color source changed" }
        val names = NightSourceRevision.inventory(materials).keys
        val proofs = names.filter { NightPolicy.belongsTo(it, page) }
        val images = NightPages.artifactNames(page).filter { it in names }
        if (proofs.isEmpty() && images.isEmpty()) return true
        val publication = NightSourceRevision.beginPublication(context, chapter, materials, page, witness)
        return try {
            // A failed delete is an error, never a claim that a page/cache was removed.
            deleteNightFiles(materials, proofs, stopOnFailure = true) &&
                deleteNightFiles(materials, images, stopOnFailure = true)
        } finally {
            // Derived-only retirement cannot restore old source revision/proofs on failure.
            publication.committed()
        }
    }

    /**
     * 重繪單頁的核心（[reRenderChapter] 逐頁迴圈 / [reRenderPage] 共用）：
     * 讀 [img] 對應的素材（json + 原圖 + 遮罩）→ lama 去字 → Renderer 排版 → 覆蓋 [img]，
     * 再把 json 的 `method` 更新為 [newMethod]。原圖素材先找原檔 `<base>.orig.<副檔名>`、沒有才找舊版
     * `<base>.orig.webp`（[OriginalMaterial.resolve]）。[newMethod]＝[ORIGINAL_METHOD] 時不去字不排版：有原檔就把位元組
     * 原樣寫回 [img]（[restoreOriginalBytes]），只有舊版 WebP 就解碼後照頁檔格式重新編碼寫回。
     *
     * 單頁包 try/catch：某頁素材壞（json 損毀/原圖缺/遮罩解不開）不該中斷整章，只記 log、回 false 略過、保留原圖。
     * 成功覆蓋回 true。
     *
     * @param matDir 章內 `.yakuyomi/` 素材子夾（呼叫端確保非 null）。
     * @param inpainter 已建好的 lama session（跨頁復用，避免逐頁重載 ~100MB）。
     */
    private suspend fun reRenderOnePage(
        chapterDir: UniFile,
        matDir: UniFile,
        img: UniFile,
        newMethod: String,
        inpainter: Inpainter?,
        renderCfg: RenderConfig?,
        shouldStop: () -> Boolean = { false },
    ): Boolean {
        val name = img.name ?: return false
        return pageLock(img).withPreparationLock(shouldStop, onStop = { return false }) {
            recoverCapturedSourceLocked(chapterDir, img, name)
            if (shouldStop()) return false
            reRenderOnePageLocked(chapterDir, matDir, img, name, newMethod, inpainter, renderCfg).also { changed ->
                if (changed) processingSummaryStore(chapterDir, matDir).invalidateBestEffort(name)
            }
        }
    }

    /** [reRenderOnePage] 的本體；呼叫時已握著這頁的頁鎖（跟翻譯落地同一頁互斥）。 */
    private suspend fun reRenderOnePageLocked(
        chapterDir: UniFile,
        matDir: UniFile,
        img: UniFile,
        name: String,
        newMethod: String,
        inpainter: Inpainter?,
        renderCfg: RenderConfig?,
    ): Boolean {
        val base = name.substringBeforeLast('.')
        val ownedBitmaps = mutableListOf<Bitmap>()
        return try {
            LocalChapterStorage.requireContainedFile(chapterDir, img, name)
            LocalChapterStorage.requireContainedDirectory(chapterDir, matDir, MATERIALS_DIR)
            loadJournal(chapterDir, name)?.let { journal ->
                return reRenderJournalPage(chapterDir, matDir, img, journal, newMethod, inpainter, renderCfg)
            }
            val materials = decodeMaterials(matDir, base)
            if (materials == null && newMethod == ORIGINAL_METHOD) {
                return restoreOriginalWithoutMaterials(chapterDir, matDir, img, name)
            }
            if (materials == null) return false
            val (originalFile, byteCopy) = findOriginalMaterial(matDir, name) ?: return false

            // A failed exact copy must restore the display, including when opening the provider
            // stream already truncated it. Pixel re-encoding cannot recover the original file.
            if (newMethod == ORIGINAL_METHOD && byteCopy) {
                val bytes = readableOriginalBytes(matDir, originalFile) ?: return false
                val previous = readPageBytes(chapterDir, img, allowDotFile = false)
                val operationContext = kotlinx.coroutines.currentCoroutineContext()
                operationContext.ensureActive()
                writeBackOrRestore(chapterDir, img, SavedOriginal(originalFile, null), previous, bytes) {
                    operationContext.ensureActive()
                }
                invalidateNightPage(matDir, name)
                saveMaterialsMethod(chapterDir, matDir, name, materials, newMethod)
                return true
            }

            val original = when (val decoded = decodePageCapped(matDir, originalFile, allowDotFile = true)) {
                is PageDecode.Ok -> decoded.bitmap
                is PageDecode.TooLarge, is PageDecode.Unreadable -> return false
            }
            ownedBitmaps.add(original)

            if (newMethod == ORIGINAL_METHOD) {
                val previousOutput = runCatchingNonFatal { readPageBytes(chapterDir, img, allowDotFile = false) }
                try {
                    writeBack(chapterDir, img, original)
                } catch (e: Throwable) {
                    if (e is VirtualMachineError) throw e
                    if (e is PageWriteInterrupted || e is CancellationException || e is Error) {
                        if (previousOutput != null) {
                            try {
                                writeBackBytes(chapterDir, img, previousOutput)
                                TraceLog.log(
                                    "page",
                                    "$name original restore write interrupted, previous output restored",
                                )
                            } catch (rollback: Throwable) {
                                if (rollback is VirtualMachineError) {
                                    if (rollback !== e) rollback.addSuppressed(e)
                                    throw rollback
                                }
                                if (rollback !== e) e.addSuppressed(rollback)
                            }
                        }
                    }
                    throw e
                }
                invalidateNightPage(matDir, name) // 成品頁換回原圖 → 舊夜讀版（暗色譯圖）作廢
                saveMaterialsMethod(chapterDir, matDir, name, materials, newMethod)
                original.recycle()
                return true
            }

            val mask = loadMask(matDir, base, materials)
            if (mask == null) {
                original.recycle()
                return false
            }
            ownedBitmaps.add(mask)

            val regions = regionsFromMaterials(materials)
            val cleaned = inpainter!!.inpaint(original, regions, mask) // 引擎內部 copy 輸入，不會 mutate original/mask
            ownedBitmaps.add(cleaned)
            val finalPage = Renderer.render(cleaned, regions, renderCfg!!, null) // 引擎內部 copy cleaned
            ownedBitmaps.add(finalPage)

            val previousOutput = if (!byteCopy) {
                runCatchingNonFatal { readPageBytes(chapterDir, img, allowDotFile = false) }
            } else {
                null
            }
            try {
                writeBack(chapterDir, img, finalPage)
            } catch (e: Throwable) {
                if (e is VirtualMachineError) throw e
                if (e is PageWriteInterrupted || e is CancellationException || e is Error) {
                    // 頁檔寫到一半（可能已被截斷）：有原檔就把它寫回去——原圖不比半截檔差（§11）；舊夜讀版跟著作廢。
                    // 編碼失敗（頁檔沒被碰）不在這裡：舊的成品原封不動留著。
                    val restoredOriginal = try {
                        if (byteCopy) {
                            restoreOriginalBytes(chapterDir, originalFile, img)
                        } else {
                            writeBack(chapterDir, img, original)
                            true
                        }
                    } catch (rollback: Throwable) {
                        if (rollback is VirtualMachineError) {
                            if (rollback !== e) rollback.addSuppressed(e)
                            throw rollback
                        }
                        if (rollback !== e) e.addSuppressed(rollback)
                        false
                    }
                    if (restoredOriginal) {
                        invalidateNightPage(matDir, name)
                        TraceLog.log("page", "$name reRender write interrupted, original restored")
                    } else if (previousOutput != null) {
                        try {
                            writeBackBytes(chapterDir, img, previousOutput)
                            TraceLog.log("page", "$name reRender write interrupted, previous output restored")
                        } catch (rollback: Throwable) {
                            if (rollback is VirtualMachineError) {
                                if (rollback !== e) rollback.addSuppressed(e)
                                throw rollback
                            }
                            if (rollback !== e) e.addSuppressed(rollback)
                        }
                    }
                }
                throw e
            }
            invalidateNightPage(matDir, name) // 成品頁換了去字法 → 舊夜讀版作廢
            // 更新 json 的 method（其餘素材不變），保持記錄與檔案一致。
            saveMaterialsMethod(chapterDir, matDir, name, materials, newMethod)

            original.recycle()
            mask.recycle()
            cleaned.recycle()
            finalPage.recycle()
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Error) {
            throw e
        } catch (e: Exception) {
            logcat(LogPriority.WARN, e) { "重繪頁失敗 $name（跳過、保留原圖）" }
            false
        } finally {
            ownedBitmaps.forEach { if (!it.isRecycled) it.recycle() }
        }
    }

    /** Rerender/restore advances the snapshot without discarding pending recognition or targets. */
    private suspend fun reRenderJournalPage(
        chapterDir: UniFile,
        matDir: UniFile,
        image: UniFile,
        journal: PartialPageStore.State,
        method: String,
        inpainter: Inpainter?,
        renderConfig: RenderConfig?,
    ): Boolean {
        val owned = mutableListOf<Bitmap>()
        try {
            val store = PartialPageStore.forUniFile(context, chapterDir, matDir)
            val originalFile = findChild(matDir, journal.original.name) ?: return false
            val originalBytes = readableOriginalBytes(matDir, originalFile) ?: return false
            val rawMaskBytes = store.readRawMask(journal)
            val progress = OcrProgressCodec.decode(journal.progressPayload, journal.width, journal.height)
            val showOriginal = method == ORIGINAL_METHOD || !progress.hasTranslatedRegions()
            val output = if (showOriginal && journal.original.canRestoreBytesTo(journal.pageName)) {
                originalBytes
            } else {
                val original = decodeByteArrayCapped(originalBytes) ?: return false
                owned += original
                if (showOriginal) {
                    // Legacy material may be WebP while the visible page is PNG/JPEG. Preserve
                    // the actual source and encode a compatible visible page without promotion.
                    encodeStoredPage(chapterDir, image, original)
                } else {
                    val mask = decodeByteArrayCapped(rawMaskBytes) ?: return false
                    owned += mask
                    val regions = progress.toTextRegions()
                    val cleaned = checkNotNull(inpainter).inpaint(original, regions, mask)
                    owned += cleaned
                    val rendered = Renderer.render(cleaned, regions, checkNotNull(renderConfig), null)
                    owned += rendered
                    encodeStoredPage(chapterDir, image, rendered)
                }
            }
            val coroutineContext = kotlinx.coroutines.currentCoroutineContext()
            store.commit(
                journal.pageName, journal.original, journal.width, journal.height, journal.progressPayload,
                output, rawMaskBytes, journal.revision, journal.complete,
                safeContextPayload = journal.safeContextPayload,
                checkCancellation = { coroutineContext.ensureActive() },
            )
            invalidateNightPage(matDir, journal.pageName)
            decodeMaterials(matDir, OriginalMaterial.base(journal.pageName))?.let {
                saveMaterialsMethod(chapterDir, matDir, journal.pageName, it, method)
            }
            return true
        } finally {
            owned.forEach { if (!it.isRecycled) it.recycle() }
        }
    }

    /** 讀 `.yakuyomi/<base>.json` → [PageMaterials]；缺檔/解析失敗回 null。 */
    private fun decodeMaterials(matDir: UniFile, base: String): PageMaterials? =
        findChild(matDir, "$base.json")?.let { decodeMaterialsFile(matDir, it) }

    /** 讀一份完整素材 json 檔 → [PageMaterials]；解析失敗回 null。 */
    private fun decodeMaterialsFile(matDir: UniFile, f: UniFile): PageMaterials? = try {
        readBoundedText(matDir, f, MAX_MATERIALS_JSON_BYTES)?.let(::decodeMaterialsText)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Error) {
        throw e
    } catch (_: Exception) {
        null
    }

    // Older providers can leave trailing bytes after an otherwise complete JSON object.
    private fun decodeMaterialsText(text: String): PageMaterials? =
        runCatchingNonFatal { MATERIALS_JSON.decodeFromString<PageMaterials>(text) }
            ?: runCatchingNonFatal { MATERIALS_JSON.decodeFromString<PageMaterials>(trimToRootObject(text)) }

    /** 從字串頭掃出根 json 物件的平衡結束位置（避開字串內的括號），截掉之後殘尾。找不到平衡點則原樣回傳（交給上層判失敗）。 */
    private fun trimToRootObject(s: String): String {
        var depth = 0
        var inStr = false
        var esc = false
        for (i in s.indices) {
            val c = s[i]
            if (inStr) {
                when {
                    esc -> esc = false
                    c == '\\' -> esc = true
                    c == '"' -> inStr = false
                }
            } else {
                when (c) {
                    '"' -> inStr = true
                    '{', '[' -> depth++
                    '}', ']' -> {
                        depth--
                        if (depth == 0) return s.substring(0, i + 1)
                    }
                }
            }
        }
        return s
    }

    /**
     * 載入這頁的去字遮罩：優先讀獨立檔 `<base>.mask.png`（新格式）；找不到才退回 json 內嵌 base64（舊素材相容）。
     * 走 native stream 解碼、不把整串 base64 灌進 JVM heap。[sample] > 1＝以 inSampleSize 降採樣解碼（夜讀跟頁圖用同一個，
     * 見 [nightInpaintMask]）；1＝原尺寸（重繪）。[expectBytes] 非 null＝遮罩檔的位元組數要剛好是它（夜讀文字框檔記的），
     * 不是就回 null（記 log），也不退回 json 內嵌。
     */
    private fun loadMask(
        matDir: UniFile,
        base: String,
        materials: PageMaterials?,
        sample: Int = 1,
        expectBytes: Long? = null,
    ): Bitmap? {
        val opts = if (sample > 1) BitmapFactory.Options().apply { inSampleSize = sample } else null
        val maskName = "$base$MASK_SUFFIX"
        if (expectBytes != null) {
            val f = findChild(matDir, maskName) ?: return null
            val len = f.length()
            if (len != expectBytes || len > MAX_PAGE_BYTES) {
                val line = "去字遮罩檔 ${len}B 與夜讀文字框檔記的 ${expectBytes}B 不同（遮罩被換過），不帶遮罩"
                TraceLog.log("night", "$base $line")
                logcat(LogPriority.WARN) { "夜讀頁 $base $line" }
                return null
            }
            val bytes = readPageBytes(matDir, f, allowDotFile = true)
            if (bytes.size.toLong() != expectBytes) return null
            return decodeByteArrayCapped(bytes, opts)
        }
        findChild(matDir, maskName)?.let { f ->
            val bytes = readPageBytes(matDir, f, allowDotFile = true)
            decodeByteArrayCapped(bytes, opts)?.let { return it }
        }
        if (materials != null && materials.mask.isNotEmpty() && materials.mask.length <= MAX_MATERIALS_JSON_BYTES) {
            val bytes = Base64.decode(materials.mask, Base64.NO_WRAP)
            return decodeByteArrayCapped(bytes, opts)
        }
        return null
    }

    private fun decodeByteArrayCapped(bytes: ByteArray, opts: BitmapFactory.Options? = null): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (PageSizeCap.check(bounds.outWidth, bounds.outHeight) !is PageSizeCap.Verdict.Ok) return null
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
    }

    private fun readBoundedText(parent: UniFile, file: UniFile, maxBytes: Int, allowDotFile: Boolean = true): String? {
        val expected = file.length()
        if (expected > maxBytes) {
            throw java.io.IOException("Sidecar exceeds maximum size ($maxBytes bytes)")
        }
        val input = openInput(parent, file, dotFile = allowDotFile) ?: return null
        return input.use {
            tachiyomi.source.local.LocalSource.readBoundedMetadataBytes(it, maxBytes)
        }.toString(Charsets.UTF_8)
    }

    /**
     * 從 [PageMaterials] 還原引擎的 [TextRegion] 清單（重繪用，不經偵測/OCR）：
     * 逐行四邊形 → [TextLine]（score 給 1f、回填原文供 Renderer 失敗時 fallback），
     * 再以公開建構子組 [TextRegion] 並貼回譯文/onArt。x0/y0/x1/y1 由行框自動導出（無需另存）。
     */
    private fun regionsFromMaterials(materials: PageMaterials): List<TextRegion> =
        materials.regions.map { rm ->
            val lines = rm.quads.map { q -> TextLine(q.map { Pt(it[0], it[1]) }, 1f) }
            lines.firstOrNull()?.text = rm.source // 譯文空白時 Renderer 退回 sourceText
            TextRegion(
                lines = lines,
                direction = rm.direction,
                angle = rm.angle,
                cx = rm.cx,
                cy = rm.cy,
                boxW = rm.boxW,
                boxH = rm.boxH,
            ).apply {
                translatedText = rm.target
                onArt = rm.onArt
                preserveOriginal = rm.preserveOriginal
            }
        }

    /** 重繪後覆寫 `.yakuyomi/<base>.json`：只改 [PageMaterials.method]、其餘（遮罩/文字區）原樣保留。best-effort。 */
    private fun saveMaterialsMethod(
        chapterDir: UniFile,
        matDir: UniFile,
        page: String,
        materials: PageMaterials,
        newMethod: String,
    ) {
        var write: NightMaterialWrite? = null
        try {
            write = beginNightMaterialWrite(chapterDir, matDir, page)
            val updated = materials.copy(method = newMethod)
            check(
                overwriteBytes(
                    matDir,
                    "${OriginalMaterial.base(page)}.json",
                    MATERIALS_JSON.encodeToString(updated).toByteArray(),
                ),
            )
            write!!.committed()
        } catch (e: CancellationException) {
            NightSourceRevision.settleFailure(e) { write?.rollback() }
            throw e
        } catch (e: Error) {
            if (e !is VirtualMachineError) {
                NightSourceRevision.settleFailure(e) { write?.rollback() }
            }
            throw e
        } catch (e: Exception) {
            NightSourceRevision.settleFailure(e) { write?.rollback() }
            logcat(LogPriority.WARN, e) { "重繪後更新 method 失敗 $page（不影響已覆蓋的頁圖）" }
        }
    }

    /** 該章是否已翻：manifest 涵蓋所有現有圖頁（chapterDir＝鬆散資料夾或 CBZ 解壓後暫存夾）。 */
    fun isChapterTranslated(chapterDir: UniFile): Boolean = completedChapterSize(chapterDir) > 0

    private fun completedChapterSize(chapterDir: UniFile, shouldStop: () -> Boolean = { false }): Int {
        return try {
            val images = unsortedChapterImages(chapterDir) { if (shouldStop()) return 0 }.all.mapNotNull { it.name }
            if (shouldStop() || images.isEmpty() || !readDonePages(chapterDir).containsAll(images)) return 0
            if (images.any { shouldStop() || loadJournal(chapterDir, it, recover = false)?.complete == false }) return 0
            images.size
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            0
        }
    }

    /** Read-only menu eligibility. Restoration still validates the source under the page lock. */
    fun hasChapterOriginal(chapter: UniFile): Boolean {
        if (chapter.isDirectory) {
            return unsortedChapterImages(chapter, requireUniqueMaterials = false).writable.any { page ->
                val name = page.name ?: return@any false
                try {
                    readableOriginal(chapter, name) != null
                } catch (_: IOException) {
                    false
                } catch (_: SecurityException) {
                    false
                }
            }
        }
        return inspectArchivePages(chapter) { images, files, open ->
            images.writable.any { page ->
                val source = OriginalMaterial.resolve(page) { "$MATERIALS_DIR/$it" in files }
                source != null && isReadableOriginal { open("$MATERIALS_DIR/${source.name}") }
            }
        }
    }

    /** A journal can supply the text, original and mask even when the optional material JSON is missing. */
    fun hasChapterReRenderMaterials(chapter: UniFile): Boolean {
        if (!chapter.isDirectory) {
            return inspectArchivePages(chapter) { pages, files, open ->
                hasSavedReRenderPage(pages.writable, files, open)
            }
        }
        return try {
            val materialsDir = LocalChapterStorage.findContainedDirectory(chapter, MATERIALS_DIR, allowDotFile = true)
                ?: return false
            val entries = reRenderFiles(materialsDir, "$MATERIALS_DIR/", allowDotFile = true)
            if (entries.isEmpty()) return false
            val images = translationPages(
                reRenderFiles(chapter).keys,
                nameOf = { it },
                requireUniqueMaterials = false,
                hasOriginal = { "$MATERIALS_DIR/${OriginalMaterial.exactName(it)}" in entries },
            ) { name ->
                val page = findChild(chapter, name, dotFile = false) ?: throw IOException("Missing chapter page")
                readPageImageType(chapter, page)
            }
            hasSavedReRenderPage(images.writable, entries.keys) { path ->
                entries[path]?.let { uri ->
                    LocalChapterStorage.openUri(context, materialsDir, uri, allowDotFile = true)
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            false
        }
    }

    private fun reRenderFiles(
        directory: UniFile,
        prefix: String = "",
        allowDotFile: Boolean = false,
    ): Map<String, Uri> {
        val uri = directory.uri
        if (DocumentsContract.isTreeUri(uri)) {
            val columns = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE)
            try {
                val children = DocumentsContract.buildChildDocumentsUriUsingTree(
                    uri,
                    DocumentsContract.getDocumentId(uri),
                )
                context.contentResolver.query(children, columns, null, null, null)?.use { cursor ->
                    val id = cursor.getColumnIndexOrThrow(Document.COLUMN_DOCUMENT_ID)
                    val name = cursor.getColumnIndexOrThrow(Document.COLUMN_DISPLAY_NAME)
                    val type = cursor.getColumnIndexOrThrow(Document.COLUMN_MIME_TYPE)
                    val files = mutableMapOf<String, Uri>()
                    while (cursor.moveToNext()) {
                        val mime = cursor.getString(type)
                        if (mime.isNullOrEmpty() || cursor.isNull(name) || cursor.isNull(id)) return@use
                        if (mime == Document.MIME_TYPE_DIR) continue
                        val entryName = cursor.getString(name)
                        if (!LocalSourcePath.isValidSegment(entryName, allowDotFile)) continue
                        files[prefix + entryName] =
                            DocumentsContract.buildDocumentUriUsingTree(uri, cursor.getString(id))
                    }
                    return files
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (denied: SecurityException) {
                throw denied
            } catch (_: Exception) {
                // Some providers only expose type on an individual document.
            }
        }
        return LocalChapterStorage.listContainedFiles(directory, allowDotFile).orEmpty().mapNotNull { file ->
            file.name?.let { prefix + it to file.uri }
        }.toMap()
    }

    private fun hasSavedReRenderPage(
        images: Collection<String>,
        files: Set<String>,
        open: (String) -> InputStream?,
    ): Boolean {
        val io = ArchiveTranslationState.ReadOnlyIo(files, open)
        val materials = io.materialNames()
        if (materials.isEmpty() || CapturedSourceStore(io).pendingPages().isNotEmpty()) return false
        val stateForPage = PartialPageStore(io).indexedStateInfo()
        return images.any { page ->
            if (OriginalMaterial.resolve(page, materials) == null) return@any false
            try {
                val state = stateForPage(page)
                if (state != null) {
                    state.original.name in materials && state.rawMaskSnapshotName in materials &&
                        state.outputSnapshotName in materials
                } else {
                    val json = io.readMaterial(NightTextBoxes.materialsJsonName(page), MAX_PAGE_BYTES)
                        ?: return@any false
                    val saved = decodeMaterialsText(json.toString(Charsets.UTF_8)) ?: return@any false
                    saved.mask.isNotEmpty() || OriginalMaterial.base(page) + MASK_SUFFIX in materials
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                false
            }
        }
    }

    /** ZIP/CBZ uses the same verified manifest and complete page coverage as loose chapters. */
    fun isArchiveTranslated(archive: UniFile): Boolean = inspectArchivePages(archive) { pages, files, open ->
        ArchiveTranslationState.isComplete(pages.all.toSet(), files, open)
    }

    private fun inspectArchivePages(
        archive: UniFile,
        inspect: (ChapterPages<String>, Set<String>, (String) -> InputStream?) -> Boolean,
    ): Boolean = try {
        archive.archiveReader(context).use { reader ->
            val entries = mutableListOf<Pair<String, Boolean>>()
            val imagesByHeader = HashMap<String, ImageUtil.ImageType>()
            var probes = 0
            reader.forEachEntry(SafeArchiveRewrite.MAX_ENTRIES) { entry, open ->
                val name = entry.name
                entries += name to entry.isFile
                if (entry.isFile && !isReaderPageImageName(name) &&
                    LocalSourcePath.isValidSegment(name, allowDotFile = false)
                ) {
                    if (++probes >
                        ArchiveReader.MAX_IMAGE_PROBES
                    ) {
                        throw IOException("Archive image probe limit exceeded")
                    }
                    open().use(ImageUtil::readImageType)?.let { imagesByHeader[name] = it }
                }
            }
            SafeArchiveRewrite.validateEntries(entries)
            val names = entries.filter { it.second }.mapTo(HashSet()) { it.first }
            val images = translationPages(
                names,
                nameOf = { it },
                hasOriginal = { "$MATERIALS_DIR/${OriginalMaterial.exactName(it)}" in names },
                imageType = imagesByHeader::get,
            )
            inspect(images, names, reader::getInputStream)
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        false
    }

    private fun listCaptureAndPartialMaterialNames(
        chapterDir: UniFile,
        matDir: UniFile,
    ): Pair<Set<String>, Set<String>> {
        LocalChapterStorage.requireContainedDirectory(
            chapterDir,
            matDir,
            expectedName = matDir.name,
            allowDotFile = true,
            message = "Invalid translation materials directory",
        )
        val listed = LocalChapterStorage.listContainedFileNames(
            matDir,
            allowDotFile = true,
            nameFilter = { it.startsWith("capture-") || it.startsWith("partial-") },
            onUnnamed = { throw IOException("Capture material has no name") },
        ) ?: throw IOException("Cannot list translation materials")
        if (listed.isEmpty()) return emptySet<String>() to emptySet()
        val captureNames = LinkedHashSet<String>()
        val partialNames = LinkedHashSet<String>()
        for (name in listed) {
            if (name.startsWith("capture-")) captureNames += name
            if (name.startsWith("partial-")) partialNames += name
        }
        return captureNames to partialNames
    }

    /** Authoritative processing state: unreadable storage cannot authorize inference or replacement. */
    @JvmOverloads
    private fun readDonePages(
        chapterDir: UniFile,
        preloadedMaterials: Pair<UniFile, Pair<Set<String>, Set<String>>>? = null,
    ): Set<String> {
        val matDir = preloadedMaterials?.first ?: existingMaterialsDir(chapterDir)
        val (captureNames, partialNames) = preloadedMaterials?.second
            ?: matDir?.let { listCaptureAndPartialMaterialNames(chapterDir, it) }
            ?: (null to null)
        check(
            matDir?.let {
                CapturedSourceStore(CapturedSourceUniFileIo(context, chapterDir, it))
                    .pendingPages(captureNames)
            }.isNullOrEmpty(),
        ) {
            "Captured source recovery is required before reading completion"
        }
        val legacy = CompletionManifestCodec.resolve(readManifestFiles(chapterDir))
        return matDir?.let {
            PartialPageStore.forUniFile(context, chapterDir, it).applyDoneOverlay(legacy, partialNames)
        } ?: legacy
    }

    private fun readManifestFiles(chapterDir: UniFile): Map<String, ByteArray> = synchronized(manifestSnapshotLock) {
        LocalChapterStorage.requireDirectory(chapterDir, "Invalid translation chapter directory")
        val files = (chapterDir.listFiles() ?: throw java.io.IOException("Cannot list translation manifests")).filter {
            it.name?.let { name ->
                name == MARKER || name == CompletionManifestCodec.PREVIOUS || CompletionManifestCodec.isCheckpoint(name)
            } == true && it.isFile
        }
        val readable = files.mapNotNull { file ->
            readManifestBytes(chapterDir, file)?.let { file.name!! to it }
        }.toMap()
        if (files.isNotEmpty() && !CompletionManifestCodec.hasUsableSnapshot(readable)) {
            throw java.io.IOException("No usable translation completion snapshot")
        }
        readable
    }

    private fun readManifestBytes(chapterDir: UniFile, file: UniFile): ByteArray? {
        if (!file.isFile) throw java.io.IOException("Translation manifest is no longer a file")
        val input = openInput(chapterDir, file) ?: throw java.io.IOException("Cannot open translation manifest")
        // Oversized/corrupt bytes remain codec failures; an I/O failure must not look like absence.
        return input.use(CompletionManifestCodec::read)
    }

    /** 覆寫 manifest（每頁成功後叫一次；小檔、相對翻譯耗時可忽略，給中斷後 resume）。只給 [commitManifest] 用。 */
    @JvmOverloads
    private fun writeManifest(
        chapterDir: UniFile,
        done: Set<String>,
        preloadedInitialFiles: Map<String, ByteArray>? = null,
    ) = synchronized(manifestSnapshotLock) {
        CompletionManifestStore(
            readFiles = { readManifestFiles(chapterDir) },
            write = { name, bytes -> writeExactNamed(chapterDir, name, bytes) },
            delete = { name -> deleteFileOnly(chapterDir, chapterDir.findFile(name), name) },
        ).commit(done, preloadedInitialFiles)
    }

    /**
     * manifest 的「讀-改-寫」：磁碟上現有的 ∪ [known]，寫回，回傳合併後的集合。經 [manifestMutex]（行程內所有
     * [PageTranslator] 共用一把）序列化——佇列（[translateChapter]）與 reader 單頁翻（[persistLivePage]）是不同的
     * 實例，各寫各的會互相洗掉對方剛加的頁名（被洗掉的頁之後會被當成沒翻過、拿譯圖再翻一次）。
     * [known] contains the pages completed by this caller, not a complete chapter snapshot.
     * Authoritative reads must succeed before replacement; unreadable storage is never an empty set.
     */
    private suspend fun commitManifest(chapterDir: UniFile, known: Set<String>): Set<String> =
        manifestMutex.withLock {
            val matDir = existingMaterialsDir(chapterDir)
            val (captureNames, partialNames) = matDir?.let { listCaptureAndPartialMaterialNames(chapterDir, it) }
                ?: (null to null)
            check(
                matDir?.let {
                    CapturedSourceStore(CapturedSourceUniFileIo(context, chapterDir, it))
                        .pendingPages(captureNames)
                }.isNullOrEmpty(),
            ) {
                "Captured source recovery is required before reading completion"
            }
            val initialManifestFiles = readManifestFiles(chapterDir)
            val legacy = CompletionManifestCodec.resolve(initialManifestFiles)
            val merged = matDir?.let {
                PartialPageStore.forUniFile(context, chapterDir, it).applyDoneOverlay(legacy + known, partialNames)
            } ?: (legacy + known)
            writeManifest(chapterDir, merged, initialManifestFiles)
            merged
        }

    /**
     * 把 [bmp]（譯圖／重繪圖／重新編碼的原圖）寫回頁檔 [file]。格式跟著副檔名走（[WriteBackFormat]：`.png` → PNG、`.webp` →
     * 有損 WebP、其他 → JPEG；JPEG 與 WebP 品質都是 [WriteBackFormat.QUALITY]）。
     * 寫入走 [openTruncating]（SAF 用 "wt"）：UniFile 的 openOutputStream 是 "w"，SAF 上不截斷，新檔比舊檔短時（`.webp` 頁改寫
     * WebP 後常見）會留一截舊尾、檔案大小也不會變小。Truncating writes are required; unsupported providers fail without a non-truncating fallback.
     *
     * **先在記憶體裡編碼完、才開頁檔**：截斷寫一開串流就把頁檔清空了，編碼器一開始就失敗（記憶體不足、編碼器初始化失敗）的話
     * 頁檔會變成空檔。編碼失敗拋一般 IOException（頁檔一個位元組都沒碰）；開了頁檔之後才失敗拋 [PageWriteInterrupted]
     * （頁檔可能已被截斷或只寫了一半，呼叫端手上有原檔就寫回去）。一頁編碼後只有幾 MB。
     * PNG：不透明的圖先標成沒有 alpha，寫成 RGB 而不是 RGBA（引擎輸出的 bitmap 都帶 alpha 通道，檔案會白白大一截）。
     */
    private fun encodePage(name: String?, bmp: Bitmap): ByteArray {
        val format = WriteBackFormat.forFileName(name)
        // 編碼器遇到超過格式上限的尺寸會直接失敗：先擋（反正下面也是先編碼才開頁檔，這裡只是讓原因清楚）。
        if (!format.fits(bmp.width, bmp.height)) {
            throw java.io.IOException("頁檔 $name 尺寸 ${bmp.width}x${bmp.height} 超過 $format 上限 ${format.maxSide}")
        }
        val fmt = when (format) {
            WriteBackFormat.PNG -> Bitmap.CompressFormat.PNG
            WriteBackFormat.WEBP -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                Bitmap.CompressFormat.WEBP_LOSSY
            } else {
                @Suppress("DEPRECATION")
                Bitmap.CompressFormat.WEBP // 品質 < 100 就是有損
            }
            WriteBackFormat.JPEG -> Bitmap.CompressFormat.JPEG
        }
        if (format == WriteBackFormat.PNG && bmp.hasAlpha() && (runCatchingNonFatal { isOpaque(bmp) } ?: false)) {
            bmp.setHasAlpha(false)
        }
        var jpegPaper: Bitmap? = null
        try {
            val image = if (format == WriteBackFormat.JPEG && bmp.hasAlpha() && !isOpaque(bmp)) {
                // JPEG cannot retain alpha. Composite physical pixels onto owned white paper,
                // preserving the caller bitmap and the separately retained exact original.
                Bitmap.createBitmap(bmp.width, bmp.height, Bitmap.Config.ARGB_8888).also { paper ->
                    jpegPaper = paper
                    paper.density = bmp.density
                    Canvas(paper).apply {
                        drawColor(Color.WHITE)
                        drawBitmap(bmp, null, Rect(0, 0, bmp.width, bmp.height), null)
                    }
                    paper.setHasAlpha(false)
                }
            } else {
                bmp
            }
            val encoded = java.io.ByteArrayOutputStream(1 shl 20)
            // Encode before opening/truncating the visible page, as with the opaque path.
            if (!image.compress(fmt, WriteBackFormat.QUALITY, encoded)) {
                throw java.io.IOException("頁檔編碼失敗 $name")
            }
            return encoded.toByteArray().also {
                check(it.size <= MAX_PAGE_BYTES) { "Encoded page exceeds storage bound" }
            }
        } finally {
            jpegPaper?.recycle()
        }
    }

    /** Explicit recovery needs the preserved source, not optional OCR JSON or masks. Page lock held. */
    private suspend fun restoreOriginalWithoutMaterials(
        chapterDir: UniFile,
        matDir: UniFile,
        page: UniFile,
        name: String,
    ): Boolean {
        val (original, byteCopy) = findOriginalMaterial(matDir, name) ?: return false
        val decoded = decodePageCapped(matDir, original, allowDotFile = true) as? PageDecode.Ok ?: return false
        try {
            val sourceBytes = readPageBytes(matDir, original, allowDotFile = true)
            check(PartialPageStore.sha256(sourceBytes) == decoded.sha256) { "Original changed during recovery" }
            val replacement = if (byteCopy) sourceBytes else encodeStoredPage(chapterDir, page, decoded.bitmap)
            val previousOutput = readPageBytes(chapterDir, page, allowDotFile = false)
            val operationContext = kotlinx.coroutines.currentCoroutineContext()
            operationContext.ensureActive()
            writeBackOrRestore(
                chapterDir,
                page,
                SavedOriginal(original, null),
                previousOutput,
                replacement,
            ) {
                operationContext.ensureActive()
                check(PartialPageStore.sha256(readPageBytes(matDir, original, allowDotFile = true)) == decoded.sha256) {
                    "Original changed during recovery"
                }
            }
            invalidateNightPage(matDir, name)
            return true
        } finally {
            decoded.bitmap.recycle()
        }
    }

    private fun encodeStoredPage(chapter: UniFile, page: UniFile, bitmap: Bitmap): ByteArray {
        val name = checkNotNull(page.name)
        if (isReaderPageImageName(name)) return encodePage(name, bitmap)
        // The exact original remains authoritative after a render or interrupted display write.
        val materials = existingMaterialsDir(chapter)
        val original = materials?.let { findChild(it, OriginalMaterial.exactName(name)) }
        val input = if (original == null) openInput(chapter, page, dotFile = false) else openInput(materials, original)
        val type = input?.use(ImageUtil::readImageType)?.takeIf { it.extension in IMAGE_EXT }
            ?: throw IOException("Cannot identify a supported page format")
        return encodePage("$name.${type.extension}", bitmap)
    }

    private fun writeBack(chapter: UniFile, file: UniFile, bmp: Bitmap) = writeBackBytes(
        chapter,
        file,
        encodeStoredPage(chapter, file, bmp),
    )

    private fun writeBackBytes(
        chapter: UniFile,
        file: UniFile,
        encoded: ByteArray,
        preloadedCaptureFiles: Map<String, UniFile>? = null,
    ) {
        val pageName = checkNotNull(file.name)
        LocalChapterStorage.requireContainedFile(chapter, file, pageName)
        val materials = materialsDir(chapter) ?: throw java.io.IOException("Cannot fence page replacement")
        val mutation = NightSourceRevision.begin(
            context,
            chapter,
            materials,
            pageName,
            preloadedCaptureFiles = preloadedCaptureFiles,
        )
        try {
            // Never fall back to a non-truncating SAF stream; opening can itself truncate then fail.
            val os = openTruncating(chapter, file, expectedName = pageName, allowDotFile = false)
                ?: throw java.io.IOException("Cannot open page for replacement")
            os.use { it.write(encoded) }
            check(file.length() == encoded.size.toLong()) { "Page replacement length mismatch" }
            check(readPageBytes(chapter, file, allowDotFile = false).contentEquals(encoded)) {
                "Page replacement readback mismatch"
            }
            mutation.committed()
        } catch (t: Throwable) {
            if (t is CancellationException || t is Error) throw t
            throw PageWriteInterrupted("頁檔寫到一半失敗 $pageName", t)
        }
    }

    internal fun writePageBytesForTest(chapter: UniFile, file: UniFile, encoded: ByteArray) =
        writeBackBytes(chapter, file, encoded)

    /** [writeBack] 開了頁檔之後才失敗（頁檔可能已被截斷或只寫了一半）。 */
    private class PageWriteInterrupted(message: String, cause: Throwable) : java.io.IOException(message, cause)

    /** 每個像素的 alpha 都是 255（分塊批次讀，不另配整張的陣列）。 */
    private fun isOpaque(bmp: Bitmap): Boolean {
        val w = bmp.width
        val h = bmp.height
        if (w <= 0 || h <= 0) return true
        val rowsPerChunk = maxOf(1, minOf(64, 65_536 / w))
        val buf = IntArray(w * minOf(rowsPerChunk, h))
        var y = 0
        while (y < h) {
            val rows = minOf(rowsPerChunk, h - y)
            bmp.getPixels(buf, 0, w, 0, y, w, rows)
            for (i in 0 until w * rows) {
                if (buf[i] ushr 24 != 0xFF) return false
            }
            y += rows
        }
        return true
    }

    /**
     * Keep the mandatory preserved source independent of rollback. Failed replacement restores
     * the captured previous visible bytes, which may already be a successful translation. This
     * also avoids copying a legacy WebP source verbatim into a PNG/JPEG target during recovery.
     * Rollback deliberately finishes without checking cancellation, then propagates the failure.
     */
    private fun writeBackOrRestore(
        chapter: UniFile,
        page: UniFile,
        saved: SavedOriginal?,
        previousOutputBytes: ByteArray,
        encoded: ByteArray,
        preloadedCaptureFiles: Map<String, UniFile>? = null,
        afterWrite: () -> Unit = {},
    ) {
        checkNotNull(saved) {
            "Cannot preserve the original page. Translation was not saved; check storage access and free space."
        }
        try {
            writeBackBytes(chapter, page, encoded, preloadedCaptureFiles)
            afterWrite()
        } catch (t: Throwable) {
            if (t is VirtualMachineError) throw t
            val restored = try {
                writeBackBytes(chapter, page, previousOutputBytes, preloadedCaptureFiles)
                true
            } catch (rollback: Throwable) {
                if (rollback is VirtualMachineError) {
                    if (rollback !== t) rollback.addSuppressed(t)
                    throw rollback
                }
                if (rollback !== t) t.addSuppressed(rollback)
                false
            }
            if (restored) {
                TraceLog.log("page", "${page.name} writeBack failed, previous output restored")
                findMaterialsDir(chapter)?.let { matDir ->
                    deleteFileOnly(matDir, saved.marker, OriginalMaterial.inflightName(page.name.orEmpty()))
                }
            }
            throw t
        }
    }

    /** [decodePageCapped] 的結果。 */
    private sealed interface PageDecode {
        class Ok(val bitmap: Bitmap, val sha256: String, val length: Long) : PageDecode

        class TooLarge(val width: Int, val height: Int, val sha256: String, val length: Long) : PageDecode

        class Unreadable(
            val reason: String,
            val failureCode: TranslationFailureCode = TranslationFailureCode.IMAGE_READ,
        ) : PageDecode
    }

    /**
     * 翻譯路徑的頁圖解碼（佇列整章 [translateChapter]、reader「翻譯這頁」[translateSinglePage] 共用；即時翻與擷取都走佇列）：
     * 先用 inJustDecodeBounds 只讀檔頭量寬高（不配置像素），過了 [PageSizeCap] 才整張解碼。超過上限 → [PageDecode.TooLarge]
     * （沒解碼）；讀不出尺寸、串流開不了、解不出來 → [PageDecode.Unreadable]（帶原因）。一般例外（IO／權限）收成 Unreadable；
     * Error（OOM 等）照拋，呼叫端自己隔離。
     */
    private fun decodePageCapped(
        parent: UniFile,
        f: UniFile,
        allowDotFile: Boolean,
        forTranslation: Boolean = false,
    ): PageDecode {
        val bytes = try {
            readPageBytes(parent, f, allowDotFile)
        } catch (failure: Exception) {
            return PageDecode.Unreadable(
                "Cannot read bounded page: ${failure.javaClass.simpleName}: ${failure.message}",
            )
        }
        if (forTranslation && isReaderOnlyImage(bytes)) {
            return PageDecode.Unreadable(
                "Unsupported translation image format",
                TranslationFailureCode.UNSUPPORTED_PAGE_FORMAT,
            )
        }
        // The cap probe and fingerprint use the same encoded bytes. Oversized pages allocate no
        // pixels, but still need a bounded digest before a skip can truthfully complete this file.
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (!OriginalImageIntegrity.isIntact(bounds.outMimeType, bytes.size) { bytes.inputStream() }) {
            return PageDecode.Unreadable("Damaged ${bounds.outMimeType} page")
        }
        return when (val dimensions = PageSizeCap.check(bounds.outWidth, bounds.outHeight)) {
            is PageSizeCap.Verdict.TooLarge -> PageDecode.TooLarge(
                dimensions.width,
                dimensions.height,
                PartialPageStore.sha256(bytes),
                bytes.size.toLong(),
            )
            PageSizeCap.Verdict.Unreadable -> PageDecode.Unreadable("Cannot decode original page header")
            PageSizeCap.Verdict.Ok -> BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.let {
                PageDecode.Ok(it, PartialPageStore.sha256(bytes), bytes.size.toLong())
            } ?: PageDecode.Unreadable("Cannot decode original page")
        }
    }

    private fun isReaderOnlyImage(bytes: ByteArray): Boolean =
        ImageUtil.findImageType(bytes.inputStream())?.let { it.extension !in IMAGE_EXT } == true

    private fun readPageBytes(parent: UniFile, file: UniFile, allowDotFile: Boolean): ByteArray {
        val input = openInput(parent, file, allowDotFile) ?: throw java.io.IOException("Cannot read page material")
        return input.use { stream ->
            check(file.length() <= MAX_PAGE_BYTES) { "Page material exceeds storage bound" }
            val output = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            while (true) {
                val count = stream.read(buffer)
                if (count < 0) break
                check(output.size().toLong() + count <= MAX_PAGE_BYTES) { "Page material exceeds storage bound" }
                output.write(buffer, 0, count)
            }
            output.toByteArray().also { check(it.isNotEmpty()) { "Empty page material" } }
        }
    }

    private fun encodeRawMask(mask: Bitmap): ByteArray =
        BinaryMaskPngEncoder.encode(mask).also {
            check(it.size <= MAX_PAGE_BYTES) { "OCR mask exceeds storage bound" }
        }

    /**
     * reader 單頁路徑把一頁的失敗原因寫進該話錯誤檔（[ERRORS_FILE]，行格式同佇列：`<頁名>\t<原因>`）：同頁舊的翻譯錯誤行換成
     * 這行，別頁的行與夜讀行原樣保留。明確的 typed 原因加在第三欄，legacy 的原因與兩欄格式不變。
     * 整章也逐頁更新，不在章末用舊結果取代較新的診斷。best-effort：失敗只記 log。
     */
    private suspend fun recordSinglePageError(
        chapterDir: UniFile,
        pageName: String,
        reason: String,
        diagnosticCode: TranslationFailureCode? = null,
    ) {
        // The page prefix and legacy reason stay unchanged; only explicit typed metadata is appended.
        val safePage = sanitizeErrorField(pageName)
        val safeReason = sanitizeErrorField(reason).ifEmpty { "Translation failed" }
        val diagnostic = diagnosticCode?.let { "$safeReason\t[failure=${it.wireValue}]" } ?: safeReason
        try {
            withContext(NonCancellable) {
                manifestMutex.withLock {
                    synchronized(errorsFileLock) {
                        val kept = readErrorLinesForUpdate(chapterDir).filterNot { it.startsWith("$safePage\t") }
                        check(
                            overwriteBytes(
                                chapterDir,
                                ERRORS_FILE,
                                (kept + "$safePage\t$diagnostic").joinToString("\n").toByteArray(),
                            ),
                        ) { "Cannot record page diagnostic" }
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Error) {
            throw e
        } catch (e: Exception) {
            logcat(LogPriority.WARN, e) { "寫翻譯錯誤檔失敗 ${chapterDir.name}" }
        }
    }

    internal suspend fun recordSinglePageErrorForTest(
        chapterDir: UniFile,
        pageName: String,
        reason: String,
        diagnosticCode: TranslationFailureCode? = null,
    ) = recordSinglePageError(chapterDir, pageName, reason, diagnosticCode)

    internal suspend fun writeNightErrorsForTest(chapterDir: UniFile, nightErrors: List<String>) =
        writeNightErrors(chapterDir, nightErrors)

    internal suspend fun recordMaterialsWarningForTest(chapterDir: UniFile, warning: String) =
        recordMaterialsWarning(chapterDir, warning)

    internal suspend fun clearCompletedPageErrorForTest(chapterDir: UniFile, pageName: String) =
        clearCompletedPageErrorLocked(chapterDir, pageName)

    internal fun decodeMaterialsFileForTest(matDir: UniFile, file: UniFile): PageMaterials? =
        decodeMaterialsFile(matDir, file)

    internal fun readNightBoxesForTest(matDir: UniFile, file: UniFile, pageFileName: String): NightTextBoxes.Boxes? =
        readNightBoxes(matDir, file, pageFileName)

    /** Materials warnings have no page owner; a later chapter cannot prove an old warning resolved. */
    private suspend fun recordMaterialsWarning(chapterDir: UniFile, warning: String) {
        val safeWarning = sanitizeErrorField(warning)
        if (safeWarning.isEmpty()) return
        try {
            withContext(NonCancellable) {
                manifestMutex.withLock {
                    synchronized(errorsFileLock) {
                        val existing = readErrorLinesForUpdate(chapterDir)
                        val line = "(materials)\t$safeWarning"
                        if (line !in existing) {
                            check(
                                overwriteBytes(
                                    chapterDir,
                                    ERRORS_FILE,
                                    (existing + line).joinToString("\n").toByteArray(),
                                ),
                            ) {
                                "Cannot record materials diagnostic"
                            }
                        }
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Error) {
            throw e
        } catch (e: Exception) {
            logcat(LogPriority.WARN, e) { "Cannot record materials diagnostic ${chapterDir.name}" }
        }
    }

    /** Caller holds the page lock, before returning a newly committed success to the reader. */
    private suspend fun clearCompletedPageErrorLocked(chapterDir: UniFile, pageName: String) {
        val safePage = sanitizeErrorField(pageName)
        try {
            manifestMutex.withLock {
                val (file, kept) = synchronized(errorsFileLock) {
                    val existingFile = LocalChapterStorage.findExistingFileStrict(
                        chapterDir,
                        ERRORS_FILE,
                        true,
                        "Invalid translation error file",
                    ) ?: return@synchronized null
                    // Unlike the display-only reader, a failed read cannot authorize deleting a file
                    // whose other-page/night/materials diagnostics are unknown.
                    val text = readBoundedText(chapterDir, existingFile, MAX_SIDECAR_TEXT_BYTES)
                        ?: throw java.io.IOException("Cannot read translation error file")
                    val lines = text.lineSequence().toList()
                    val filtered = lines.filterNot { it.startsWith("$safePage\t") }
                    if (filtered.size == lines.size) return@synchronized null
                    existingFile to filtered
                } ?: return@withLock
                // Only re-read large image/mask snapshots when this page has a diagnostic to clear.
                // Pending or damaged journals must never inherit a legacy completed checkpoint.
                val journal = loadJournal(chapterDir, pageName, recover = false)
                if (journal?.complete == false || (journal == null && pageName !in readDonePages(chapterDir))) {
                    return@withLock
                }
                synchronized(errorsFileLock) {
                    if (kept.all { it.isBlank() }) {
                        check(deleteFileOnly(chapterDir, file, ERRORS_FILE)) {
                            "Cannot remove resolved translation error file"
                        }
                    } else {
                        check(overwriteBytes(chapterDir, ERRORS_FILE, kept.joinToString("\n").toByteArray())) {
                            "Cannot remove resolved page diagnostic"
                        }
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Error) {
            throw e
        } catch (e: Exception) {
            logcat(LogPriority.WARN, e) { "Cannot clear resolved translation error ${chapterDir.name}" }
        }
    }

    /** Missing diagnostics are empty; unreadable diagnostics cannot authorize overwriting other owners. */
    private fun readErrorLinesForUpdate(chapterDir: UniFile): List<String> {
        val file = LocalChapterStorage.findExistingFileStrict(
            chapterDir,
            ERRORS_FILE,
            true,
            "Invalid translation error file",
        ) ?: return emptyList()
        val text = readBoundedText(chapterDir, file, MAX_SIDECAR_TEXT_BYTES)
            ?: throw java.io.IOException("Cannot read translation error file")
        return text.lineSequence().filter { it.isNotBlank() }.toList()
    }

    /**
     * 上次覆蓋頁檔到一半被打斷的善後（[OriginalMaterial.shouldRecover]；只給**還沒進清單**的頁用）：進行中記號在、
     * 原檔也在 → 頁檔可能是譯圖或半截檔，把原檔位元組寫回頁檔、刪記號。之後照常解碼、翻譯、重新複製原檔
     * （這時頁檔就是原檔，複製出來的內容相同）。沒有記號（絕大多數的頁）→ 什麼都不做。
     *
     * 不用「還沒進清單而原檔在就寫回」這種比較省事的判準：本機來源的頁使用者可以自己換檔，沒有記號就寫回會把
     * 使用者換上的新頁蓋成舊的。記號只在「原檔存好」到「這頁進清單」之間存在，正常跑完不會留下。
     *
     * @return false＝記號與原檔都在但寫不回頁檔（呼叫端這輪不要碰這頁；記號留著下次再試）。其餘 true。
     */
    private fun recoverInterrupted(chapterDir: UniFile, pageFile: UniFile, name: String): Boolean {
        if (!LocalChapterStorage.isContainedFile(chapterDir, pageFile, name)) return false
        val matDir = try {
            existingMaterialsDir(chapterDir)
        } catch (_: IOException) {
            return false
        } ?: return true
        val markerName = OriginalMaterial.inflightName(name)
        val marker = try {
            LocalChapterStorage.findExistingFileStrict(matDir, markerName, true, "Invalid recovery marker")
        } catch (_: IOException) {
            logcat(LogPriority.WARN) { "Invalid recovery marker for $name; page will not be replaced" }
            return false
        } ?: return true
        val original = findChild(matDir, OriginalMaterial.exactName(name))
        val hasOriginal = original != null
        if (!OriginalMaterial.shouldRecover(inManifest = false, hasMarker = true, hasExactOriginal = hasOriginal)) {
            deleteFileOnly(matDir, marker, markerName) // 記號在、原檔不在：沒東西可寫回
            return true
        }
        if (!restoreOriginalBytes(chapterDir, original!!, pageFile)) {
            TraceLog.log("page", "$name interrupted overwrite: restore original FAILED")
            logcat(LogPriority.WARN) { "上次翻譯被中斷，原檔寫不回頁檔 $name" }
            return false
        }
        TraceLog.log("page", "$name interrupted overwrite: original restored")
        deleteFileOnly(matDir, marker, markerName)
        return true
    }

    /**
     * 這頁已在已翻清單裡時：頁檔若是我們自己的成品（[OriginalMaterial.pageIsOwnOutput]），回傳素材裡的原圖檔
     * （原檔或舊版 WebP 都算）。Missing originals return null. If existing optional JSON is
     * older than the page, ownership is ambiguous: a failed metadata write and an external page
     * replacement look identical. Reject before inference instead of replacing a preserved original.
     */
    private fun ownOutputOriginal(chapterDir: UniFile, pageFile: UniFile, name: String): UniFile? {
        val matDir = existingMaterialsDir(chapterDir) ?: return null
        val (original, _) = findOriginalMaterial(matDir, name) ?: return null
        // Exact originals are mandatory; optional OCR materials may be disabled or fail to save.
        // Missing optional JSON must never cause a translated page to replace its own original.
        val json = findChild(matDir, NightTextBoxes.materialsJsonName(name)) ?: return original
        val own = OriginalMaterial.pageIsOwnOutput(
            inManifest = true,
            hasOriginal = true,
            pageMtime = pageFile.lastModified(),
            jsonMtime = json.lastModified(),
        )
        if (!own) {
            throw StaleMaterialsOwnershipException()
        }
        return original
    }

    /**
     * 開「截斷寫」串流（覆寫 [f]、不留舊尾）。
     *  - **SAF** DocumentFile 用 ContentResolver "wt"：繞過 DocumentFile「w」不截斷的老問題——寫比舊檔短的內容會留舊尾，
     *    對 json 尤其致命（去字法字串 boxfill(7)/auto_whole(10) 長度不同，由 auto_whole 改回 boxfill 時 json 變短、
     *    舊尾殘留 → decodeMaterials 解析失敗顯示「無素材」）。
     *  - **file-backed** UniFile（如壓縮檔解壓到 cacheDir 的暫存）用 [UniFile.openOutputStream]（FileOutputStream 本就截斷）：
     *    實測 ContentResolver "wt" 對 file:// uri **不落地** → marker(.yakuyomi_translated)/素材寫不進暫存 →
     *    重壓的 zip 沒 marker → isChapterTranslated=false → 整章誤判失敗（翻好卻變紅）。
     * best-effort：開不了回 null。
     */
    private fun openInput(dir: UniFile, file: UniFile, dotFile: Boolean = true): InputStream? =
        LocalChapterStorage.openInputStream(context, dir, file, file.name, dotFile)

    private fun findChild(dir: UniFile, name: String, dotFile: Boolean = true): UniFile? =
        LocalChapterStorage.findContainedFile(dir, name, dotFile)

    private fun findMaterialsDir(chapterDir: UniFile): UniFile? =
        LocalChapterStorage.findContainedDirectory(chapterDir, MATERIALS_DIR, allowDotFile = true)

    private fun existingMaterialsDir(chapterDir: UniFile): UniFile? =
        LocalChapterStorage.findExistingDirectoryStrict(chapterDir, MATERIALS_DIR, true, "Invalid materials directory")

    private fun openTruncating(
        dir: UniFile,
        f: UniFile,
        expectedName: String? = f.name,
        allowDotFile: Boolean = true,
    ): java.io.OutputStream? =
        LocalChapterStorage.openTruncatingOutputStream(context, dir, f, expectedName, allowDotFile)

    /** UniFile.delete is recursive for directories; all callers here own individual files only. */
    private fun deleteFileOnly(
        dir: UniFile,
        file: UniFile?,
        expectedName: String?,
        allowDotFile: Boolean = true,
    ): Boolean = LocalChapterStorage.deleteContainedFile(dir, file, expectedName, allowDotFile = allowDotFile)

    private fun overwriteBytes(dir: UniFile, name: String, bytes: ByteArray): Boolean = try {
        val f = LocalChapterStorage.findOrCreateContainedFile(dir, name)
        val os = f?.let { openTruncating(dir, it, name) }
        if (f == null || os == null) {
            false
        } else {
            os.use { it.write(bytes) }
            f.length() == bytes.size.toLong() &&
                openInput(dir, f)?.use { NightPolicy.readBounded(it, bytes.size) }?.contentEquals(bytes) == true
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Error) {
        throw e
    } catch (_: Exception) {
        false
    }

    /** 把 [bmp] 以 [format]/[quality] 壓進 [dir]/[name]，同樣走 "wt" 截斷（避免短輸出留舊尾）。best-effort：回傳是否成功。 */
    private fun compressToFile(
        dir: UniFile,
        name: String,
        bmp: Bitmap,
        format: Bitmap.CompressFormat,
        quality: Int,
    ): Boolean = try {
        val f = LocalChapterStorage.findOrCreateContainedFile(dir, name)
        val os = f?.let { openTruncating(dir, it, name) }
        if (os == null) {
            false
        } else {
            // 回傳 compress 本身的結果：編碼失敗（記憶體不足、串流中途錯）會留半截檔，呼叫端要知道（夜讀原子寫入靠這判）
            os.use { bmp.compress(format, quality, it) }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Error) {
        throw e
    } catch (_: Exception) {
        false
    }

    /**
     * 章內素材子夾 `.yakuyomi/` 的 get-or-create。併發翻多頁 → 用 [materialsDirLock] 序列化，避免同時 createDirectory
     * 建出重複子夾或回 null。建不出來回 null。
     */
    private fun materialsDir(chapterDir: UniFile): UniFile? = synchronized(materialsDirLock) {
        LocalChapterStorage.findOrCreateContainedDirectory(chapterDir, MATERIALS_DIR, allowDotFile = true)
    }

    /**
     * 章內素材子夾 `.yakuyomi/` 有沒有、沒有就建（[materialsDir]，同一把鎖）：自動排夜讀前先確定這個儲存位置放得下夜讀檔
     * （[TranslationManager] 的 canStoreNightFiles）。建不出來回 false。IO。
     */
    fun ensureMaterialsDir(chapterDir: UniFile): Boolean = try {
        materialsDir(chapterDir) != null
    } catch (e: CancellationException) {
        throw e
    } catch (e: Error) {
        throw e
    } catch (_: Exception) {
        false
    }

    /** [saveOriginalBytes] 存好的原檔 [file] 與它的進行中記號 [marker]（新原檔必須有記號；既有已完成頁可省略）。 */
    private class SavedOriginal(val file: UniFile, val marker: UniFile?)

    /**
     * 把頁檔 [pageFile] 的**位元組原樣**複製成重繪素材的原圖 `.yakuyomi/<base>.orig.<副檔名>`（檔名見 [OriginalMaterial]）。
     * 不解碼、不重新壓縮：存下來的就是下載下來那個檔，「原圖（還原未翻）」可以一個位元組不差地寫回去。
     *
     * **一定要在頁檔被譯圖覆蓋之前呼叫**，而且頁檔這時必須真的是原圖。呼叫端（[translateChapter]／[persistLivePage]）
     * 握著頁鎖、確認過三件事才會來：這頁不是別人剛落地的譯圖（落地前重讀清單）、不是上次覆蓋到一半留下的
     * （[recoverInterrupted] 先寫回）、不是我們自己的成品（[ownOutputOriginal]，那種情況原圖素材原封不動）。
     * Existing source files are immutable. A detached source must be verified/reused or rejected
     * before inference; recapturing a same-named page requires an explicit source-generation transition.
     *
     * 步驟：先寫暫存 `<最終名>.tmp`、長度與來源相同才改名成最終名，改名後再確認檔名與長度（SAF 上舊檔沒刪掉時，
     * 改名可能變成另一個檔名）；不取代既有原檔、再建立進行中記號 `<最終名>.wip`。被殺在半路只會留下暫存
     * （讀取端不認），不會留下半截的「原圖」讓之後的還原把壞檔寫回頁檔（§11）。
     * Any failed step returns null; callers must not replace the page without a verified original and recovery marker.
     */
    private fun saveOriginalBytes(
        chapterDir: UniFile,
        pageFile: UniFile,
        knownSourceBytes: ByteArray? = null,
        existingMaterialsSnapshot: PageLockMaterialsSnapshot? = null,
    ): SavedOriginal? {
        val pageName = pageFile.name ?: return null
        val finalName = OriginalMaterial.exactName(pageName)
        val tmpName = OriginalMaterial.tmpName(pageName)
        var pendingTmp: UniFile? = null // 還沒變成最終檔的暫存（失敗時要刪）
        var pendingDir: UniFile? = null
        val result: SavedOriginal? = try {
            LocalChapterStorage.requireContainedFile(chapterDir, pageFile, pageName)
            val d = existingMaterialsSnapshot?.dir ?: materialsDir(chapterDir) ?: return null
            pendingDir = d
            if (!LocalSourcePath.isSafeWriteTarget(d, finalName, allowDotFile = true)) return null
            // A source that appeared after inference began is not ours to replace either.
            val knownFiles = existingMaterialsSnapshot?.allFiles
            if (knownFiles != null) {
                if (finalName in knownFiles || findOriginalMaterial(d, pageName, knownFiles) != null) return null
            } else {
                if (d.findFile(finalName) != null || findOriginalMaterial(d, pageName) != null) return null
            }
            val tmp = LocalChapterStorage.findOrCreateContainedFile(d, tmpName) ?: return null
            pendingTmp = tmp
            val copied = if (knownSourceBytes != null) {
                openTruncating(d, tmp, tmpName)?.use { output ->
                    output.write(knownSourceBytes)
                    knownSourceBytes.size.toLong()
                }
            } else {
                openInput(chapterDir, pageFile, dotFile = false)?.use { input ->
                    openTruncating(d, tmp, tmpName)?.use { output -> input.copyTo(output) }
                }
            } ?: return null
            // 空檔、或寫進去的長度跟來源／落地後的長度對不上（串流中途斷掉）→ 不要
            val srcLen = knownSourceBytes?.size?.toLong() ?: pageFile.length()
            val tmpLen = tmp.length()
            if (copied <= 0L || (srcLen > 0L && srcLen != copied) || tmpLen != copied) {
                TraceLog.log("page", "$pageName orig copy length mismatch src=$srcLen copied=$copied landed=$tmpLen")
                logcat(LogPriority.WARN) {
                    "複製原檔長度不符 $pageName：來源 $srcLen、寫入 $copied、落地 $tmpLen（原圖不覆寫）"
                }
                return null
            }
            if (knownFiles != null) {
                if (finalName in knownFiles || findOriginalMaterial(d, pageName, knownFiles) != null) return null
            } else {
                if (d.findFile(finalName) != null || findOriginalMaterial(d, pageName) != null) return null
            }
            // 改名後再看一次：檔名要真的是最終名、長度要是這次複製的長度（舊檔沒刪掉時 SAF 可能改成別的檔名還回成功）。
            if (!LocalChapterStorage.renameContainedFile(d, tmp, tmpName, finalName) || tmp.length() != copied) {
                TraceLog.log("page", "$pageName orig rename failed -> ${tmp.name} len=${tmp.length()} want=$copied")
                logcat(LogPriority.WARN) { "原檔暫存改名失敗 $pageName → ${tmp.name}（原圖不覆寫）" }
                return null
            }
            pendingTmp = null // 已是最終檔
            // Existing exact/legacy originals are immutable; a new capture needs an explicit
            // source-generation transition, never implicit deletion during translation.
            // 進行中記號：從這裡到這頁進清單之間被打斷，下次靠它把原檔寫回頁檔（[recoverInterrupted]）。
            val markerName = OriginalMaterial.inflightName(pageName)
            val marker = try {
                LocalChapterStorage.findOrCreateContainedFile(d, markerName)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Error) {
                throw e
            } catch (_: Exception) {
                null
            }
            if (marker == null) {
                logcat(LogPriority.WARN) { "Cannot create recovery marker for $pageName; page will not be replaced" }
                return null
            }
            SavedOriginal(tmp, marker)
        } catch (e: CancellationException) {
            if (pendingDir != null) deleteFileOnly(pendingDir!!, pendingTmp, tmpName)
            throw e
        } catch (e: Error) {
            if (e !is VirtualMachineError && pendingDir != null) deleteFileOnly(pendingDir!!, pendingTmp, tmpName)
            throw e
        } catch (e: Exception) {
            logcat(LogPriority.WARN, e) { "複製原檔到素材失敗 $pageName（原圖不覆寫）" }
            null
        }
        if (result == null && pendingDir != null) deleteFileOnly(pendingDir!!, pendingTmp, tmpName)
        return result
    }

    /** Read-only original lookup for reader comparison, independent of optional OCR materials. */
    fun originalForPreview(chapterDir: UniFile, pageName: String): UniFile? =
        readableOriginal(chapterDir, pageName)?.takeIf {
            runCatchingNonFatal { selectedChapterImage(chapterDir, pageName) != null } == true
        }

    private fun readableOriginal(chapterDir: UniFile, pageName: String): UniFile? {
        if (!LocalSourcePath.isValidSegment(pageName, allowDotFile = false)) return null
        if (!LocalChapterStorage.isValidDirectory(chapterDir)) return null
        try {
            capturedStore(chapterDir)?.sourceEpoch(pageName)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return null
        }
        val matDir = findMaterialsDir(chapterDir) ?: return null
        val original = findOriginalMaterial(matDir, pageName)?.first ?: return null
        return original.takeIf {
            runCatchingNonFatal { isReadableOriginal { openInput(matDir, it) } } ?: false
        }
    }

    /** Resolve exact originals before legacy WebP copies, retaining the already-resolved file. */
    private fun findOriginalMaterial(
        matDir: UniFile,
        pageName: String,
        preloadedFiles: Map<String, UniFile>? = null,
    ): Pair<UniFile, Boolean>? {
        val hits = HashMap<String, UniFile>(2)
        val found = OriginalMaterial.resolve(pageName) { n ->
            val resolved = if (preloadedFiles != null) preloadedFiles[n] else findChild(matDir, n)
            resolved?.also { hits[n] = it } != null
        } ?: return null
        return hits.getValue(found.name) to found.byteCopy
    }

    /** Restore a preserved source for interrupted writes. The caller handles failed recovery. */
    private fun restoreOriginalBytes(chapter: UniFile, material: UniFile, page: UniFile): Boolean = try {
        val matDir = findMaterialsDir(chapter)
        if (matDir == null) {
            false
        } else {
            val bytes = readableOriginalBytes(matDir, material)
            if (bytes == null) {
                false
            } else {
                writeBackBytes(chapter, page, bytes)
                true
            }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Error) {
        throw e
    } catch (e: Exception) {
        logcat(LogPriority.WARN, e) { "原檔寫回頁檔失敗 ${page.name}" }
        false
    }

    private fun readableOriginalBytes(materials: UniFile, original: UniFile): ByteArray? =
        readPageBytes(materials, original, allowDotFile = true).takeIf { bytes ->
            isReadableOriginal { bytes.inputStream() }
        }

    /**
     * 保留重繪素材（§ 換去字法重繪用）：把這頁的原圖 + seg 遮罩 + 文字區存進章內 `.yakuyomi/` 子夾，
     * 日後可不重跑 OCR/翻譯、只換去字方法重繪。**best-effort**：全程包 runCatching，存失敗只記 log、絕不擋翻譯。
     *
     * - 原圖：正常情況由呼叫端在覆蓋頁檔**之前**用 [saveOriginalBytes] 把原檔位元組原樣複製成
     *   `$base.orig.<副檔名>`，或頁檔是我們自己的成品、素材裡本來就留著原圖（[originalSaved]＝true）：這裡不碰原圖素材。
     *   [originalSaved]＝false（複製失敗）才退回舊做法：把 [original]（引擎的輸入；引擎回的是新 bitmap、不會動到它）
     *   存成有損 WebP q90 的 `$base.orig.webp`，並刪掉可能殘留的舊原檔，免得之後還原到上一次的圖。
     * - `$base.mask.png`＝二值化的去字遮罩（無損）。
     * - `$base.json`＝[PageMaterials]（去字法 + 各文字區四邊形/角度/onArt/原文/譯文/bbox）。
     *
     * 子夾放在 chapterDir 底下：reader 列頁只看頂層圖檔副檔名 → 自動忽略；也不動既有頂層 `.yakuyomi_translated` manifest。
     */
    private fun saveMaterials(
        chapterDir: UniFile,
        pageName: String,
        original: Bitmap,
        analysis: PageAnalysis,
        method: String,
        originalSaved: Boolean,
        preEncodedMask: ByteArray? = null,
        preloadedSnapshot: PageLockMaterialsSnapshot? = null,
    ): String? {
        var write: NightMaterialWrite? = null
        return try {
            val base = OriginalMaterial.base(pageName)
            val dir = preloadedSnapshot?.dir
                ?: materialsDir(chapterDir)
                ?: return "素材存失敗：無法建立 .yakuyomi 子夾（此儲存位置可能不支援，建議改用內部儲存）"
            write = beginNightMaterialWriteWithSnapshot(chapterDir, dir, pageName, preloadedSnapshot)
            if (!originalSaved) {
                // 後備：原檔位元組沒複製成 → 照舊把解碼後的原圖存成有損 WEBP（API≥30 用 WEBP_LOSSY，否則舊 WEBP）。
                val webpFmt = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    Bitmap.CompressFormat.WEBP_LOSSY
                } else {
                    @Suppress("DEPRECATION")
                    Bitmap.CompressFormat.WEBP
                }
                val legacy = OriginalMaterial.legacyName(pageName)
                val exact = OriginalMaterial.exactName(pageName)
                // 上一次翻譯留下的原檔若還在，查找會先拿到它（那是上一次的圖）→ 先刪。頁檔是 .webp 時兩個檔名相同、直接蓋。
                if (exact != legacy) deleteFileOnly(dir, dir.findFile(exact), exact)
                compressToFile(dir, legacy, original, webpFmt, 90)
            }
            // 遮罩 → 獨立無損 PNG 檔（不再 base64 內嵌 json）：換去字法重繪只重寫小 json、遮罩檔不動；省 ~33% 膨脹、讀取走 native stream 不灌 heap。
            val encodedMask = preEncodedMask ?: BinaryMaskPngEncoder.encode(analysis.mask)
            check(overwriteBytes(dir, "$base$MASK_SUFFIX", encodedMask)) {
                "Cannot save translation mask"
            }
            // 文字區 → RegionMaterial（四邊形逐行、角度、onArt、原文、譯文、bbox）。
            val regions = analysis.regions.map { region ->
                RegionMaterial(
                    quads = region.lines.map { line -> line.quad.map { p -> listOf(p.x, p.y) } },
                    angle = region.angle,
                    onArt = region.onArt,
                    source = region.sourceText,
                    target = region.translatedText,
                    bbox = listOf(region.x0, region.y0, region.x1, region.y1),
                    direction = region.direction,
                    cx = region.cx,
                    cy = region.cy,
                    boxW = region.boxW,
                    boxH = region.boxH,
                    preserveOriginal = region.preserveOriginal,
                )
            }
            // mask 改存獨立檔 → materials 不帶 mask（預設空字串、不序列化進 json）。
            val materials = PageMaterials(method = method, regions = regions)
            val jsonOk = overwriteBytes(dir, "$base.json", MATERIALS_JSON.encodeToString(materials).toByteArray())
            check(jsonOk) { "Cannot save translation regions" }
            // 完整素材接手：之前只存夜讀素材時留下的文字框檔用不到了（夜讀先看完整 json），刪掉免得留著過期的一份。
            // json 沒寫成就留著（夜讀還能退回它）。
            if (jsonOk) {
                try {
                    val boxesName = NightTextBoxes.fileName(pageName)
                    if (preloadedSnapshot == null || boxesName in preloadedSnapshot.allNames) {
                        deleteFileOnly(
                            dir,
                            preloadedSnapshot?.allFiles?.get(boxesName) ?: dir.findFile(boxesName),
                            boxesName,
                        )
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Error) {
                    throw e
                } catch (e: Exception) {
                    logcat(LogPriority.WARN, e) { "刪舊夜讀文字框檔失敗 $pageName（夜讀先看完整素材，無害）" }
                }
            }
            write!!.committed()
            null
        } catch (e: CancellationException) {
            NightSourceRevision.settleFailure(e) { write?.rollback() }
            throw e
        } catch (e: Error) {
            if (e !is VirtualMachineError) {
                NightSourceRevision.settleFailure(e) { write?.rollback() }
            }
            throw e
        } catch (e: Exception) {
            NightSourceRevision.settleFailure(e) { write?.rollback() }
            logcat(LogPriority.WARN, e) { "保留重繪素材失敗 $pageName（不影響翻譯）" }
            "素材存失敗（此儲存位置可能不支援保留素材／重繪，建議改用內部儲存）：${safeExceptionSummary(e)}"
        }
    }

    /**
     * 只存夜讀要的兩份（沒開保留素材、即時翻譯也關、夜讀開著時翻的頁用；[translateChapter] 的 nightOnly）：
     *  1. 去字遮罩 `.yakuyomi/<base>.mask.png`（同 [saveMaterials] 的遮罩檔，無損 PNG），給夜讀「更多」的去字區規則。
     *  2. 夜讀文字框檔 `.yakuyomi/<頁檔名>.nightboxes.json`（[NightTextBoxes]）：每行原文四邊形（與 [saveMaterials] 的 json
     *     各文字區 quads 依序攤平後相同）＋頁圖寬高（[pageWidth]×[pageHeight]＝引擎輸入）＋頁檔（剛寫好的譯圖 [pageFile]）
     *     的位元組數＋遮罩檔的位元組數（遮罩沒寫成＝0），夜讀拿來補泡裡短中文的偵測；寬高與頁檔位元組數防過期，遮罩位元組數
     *     防遮罩被換掉（[NightTextBoxes.maskUse]）。
     * 遮罩先寫、文字框後寫（文字框要記遮罩的大小）。
     * **不寫的情況**：
     *  - 這頁已有完整素材 json（已翻清單遺失後重翻、或同 base 另一頁存了完整素材）：遮罩是完整素材的一部分，重繪要它跟
     *    json 配對，蓋掉會讓重繪用錯遮罩；夜讀也先看 json。兩份都不動。
     *  - 讀不到頁檔的位元組數：寫了夜讀也當對不上（只比寬高擋不住同尺寸的別張頁）。文字框不寫，同頁舊的一份刪掉（不能留著
     *    冒充這張頁）；遮罩照寫（這頁沒有文字框時跟這個改動之前只存遮罩的頁一樣用）。
     * 不寫完整 json、不存原圖：重繪／還原／升級的工作清單都看完整 json（[NightTextBoxes.materialsJsonName]），這種頁不會被
     * 當成有素材。best-effort，回錯誤訊息（null＝成功），不擋翻譯。呼叫時頁檔已是譯圖（覆蓋之後）、握著頁鎖。
     */
    private fun saveNightMaterials(
        chapterDir: UniFile,
        pageFile: UniFile,
        pageName: String,
        analysis: PageAnalysis,
        pageWidth: Int,
        pageHeight: Int,
        preloadedSnapshot: PageLockMaterialsSnapshot? = null,
    ): String? {
        var write: NightMaterialWrite? = null
        return try {
            val dir = preloadedSnapshot?.dir
                ?: materialsDir(chapterDir)
                ?: return "夜讀素材存失敗：無法建立 .yakuyomi 子夾（此儲存位置可能不支援，建議改用內部儲存）"
            val fullJsonName = NightTextBoxes.materialsJsonName(pageName)
            val hasFullJson = if (preloadedSnapshot != null) {
                fullJsonName in preloadedSnapshot.allNames
            } else {
                findChild(dir, fullJsonName) != null
            }
            if (hasFullJson) {
                TraceLog.log("page", "$pageName night materials skipped: full materials json present")
                return null
            }
            // 遮罩先壓成位元組（二值遮罩的 PNG 只有幾十 KB）再寫：文字框檔要記它的確切大小
            val png = runCatchingNonFatal { BinaryMaskPngEncoder.encode(analysis.mask) }
            write = beginNightMaterialWriteWithSnapshot(chapterDir, dir, pageName, preloadedSnapshot)
            val maskOk = png != null && overwriteBytes(dir, "${OriginalMaterial.base(pageName)}$MASK_SUFFIX", png)
            val boxesName = NightTextBoxes.fileName(pageName)
            val pageBytes = pageLength(pageFile)
            if (pageBytes <= 0L) {
                deleteFileOnly(dir, dir.findFile(boxesName), boxesName)
                logcat(LogPriority.WARN) { "夜讀文字框沒寫 $pageName：讀不到頁檔大小" }
                write!!.rollback()
                return if (maskOk) "夜讀文字框沒寫：讀不到頁檔大小（不影響翻譯）" else "夜讀遮罩與文字框都沒寫成（不影響翻譯）"
            }
            val quads = analysis.regions.flatMap { region ->
                region.lines.map { line -> line.quad.map { p -> listOf(p.x, p.y) } }
            }
            val maskBytes = if (maskOk) png?.size?.toLong() ?: 0L else 0L
            val boxesOk = writeExactNamed(
                dir,
                boxesName,
                NightTextBoxes.encode(pageWidth, pageHeight, pageBytes, maskBytes, quads).toByteArray(),
            )
            // No encoded mask means no mask write was attempted. A verified boxes record with
            // maskBytes=0 explicitly selects no mask, including when an older mask still exists.
            if (boxesOk && (maskOk || png == null)) write!!.committed() else write!!.rollback()
            when {
                !maskOk && !boxesOk -> "夜讀遮罩與文字框都寫檔失敗（不影響翻譯）"
                !boxesOk -> "夜讀文字框寫檔失敗（不影響翻譯）"
                !maskOk -> "夜讀遮罩寫檔失敗（文字框照寫、夜讀不帶遮罩；不影響翻譯）"
                else -> null
            }
        } catch (e: CancellationException) {
            NightSourceRevision.settleFailure(e) { write?.rollback() }
            throw e
        } catch (e: Error) {
            if (e !is VirtualMachineError) {
                NightSourceRevision.settleFailure(e) { write?.rollback() }
            }
            throw e
        } catch (e: Exception) {
            NightSourceRevision.settleFailure(e) { write?.rollback() }
            logcat(LogPriority.WARN, e) { "夜讀素材存失敗 $pageName（不影響翻譯）" }
            "夜讀素材存失敗：${safeExceptionSummary(e)}"
        }
    }

    /** Optional Night inputs have their own verified rollback; originals/journals are untouched. */
    private inner class NightMaterialWrite(
        private val chapter: UniFile,
        private val directory: UniFile,
        private val page: String,
        private val mutation: NightSourceRevision.Mutation,
        private val before: Map<String, ByteArray?>,
    ) {
        private var settled = false
        fun committed() {
            check(!settled)
            mutation.committed()
            settled = true
        }

        fun rollback() {
            if (settled) return
            // A prior COMMITTED write may have landed even when its readback failed. Revoke it
            // with a NEW pending record before restoring any selected material, never assume
            // that the original pending record is still durable.
            val rollback = NightSourceRevision.begin(context, chapter, directory, page)
            for ((name, bytes) in before) {
                if (bytes == null) {
                    val current = directory.findFile(name)
                    if (current != null) {
                        check(deleteFileOnly(directory, current, name) && directory.findFile(name) == null) {
                            "Cannot roll back optional Night material"
                        }
                    }
                } else {
                    check(overwriteBytes(directory, name, bytes)) { "Cannot restore optional Night material" }
                }
            }
            rollback.committed()
            settled = true // fresh UUID even when rollback restores identical size and mtime
        }
    }

    private fun beginNightMaterialWrite(
        chapter: UniFile,
        directory: UniFile,
        page: String,
    ): NightMaterialWrite = beginNightMaterialWriteWithSnapshot(chapter, directory, page, null)

    private fun beginNightMaterialWriteWithSnapshot(
        chapter: UniFile,
        directory: UniFile,
        page: String,
        preloadedSnapshot: PageLockMaterialsSnapshot?,
    ): NightMaterialWrite {
        LocalChapterStorage.requireContainedDirectory(chapter, directory, MATERIALS_DIR)
        val names =
            listOf(
                NightTextBoxes.materialsJsonName(page),
                OriginalMaterial.base(page) + MASK_SUFFIX,
                NightTextBoxes.fileName(page),
            )
        var remainingBytes = 16 * 1024 * 1024
        val before = names.associateWith { name ->
            if (preloadedSnapshot != null && name !in preloadedSnapshot.allNames) {
                null
            } else {
                LocalChapterStorage.findExistingFileStrict(directory, name, true, "Invalid optional Night material")
                    ?.let { file ->
                        check(remainingBytes > 0) { "Optional Night rollback exceeds budget" }
                        NightSourceRevision.readExact(file, remainingBytes).also { remainingBytes -= it.size }
                    }
            }
        }
        val mutation = NightSourceRevision.begin(
            context,
            chapter,
            directory,
            page,
            preloadedCaptureFiles = preloadedSnapshot?.captureFiles,
        )
        return NightMaterialWrite(chapter, directory, page, mutation, before)
    }

    /** 頁檔位元組數；讀不到（例外或 ≤ 0）就再讀一次，還是讀不到回 0。 */
    private fun pageLength(f: UniFile): Long {
        repeat(2) {
            val len = try {
                f.length()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Error) {
                throw e
            } catch (_: Exception) {
                0L
            }
            if (len > 0L) return len
        }
        return 0L
    }

    /**
     * 同 [overwriteBytes]，但建出來的檔名要**一字不差**（儲存位置同名衝突時可能建成 `name (1)`、或替副檔名補一段）：
     * 名字不對就刪掉、回 false，不留一個誰都不認、清理也清不到的檔。
     */
    private fun writeExactNamed(dir: UniFile, name: String, bytes: ByteArray): Boolean = try {
        val f = LocalChapterStorage.findOrCreateContainedFile(dir, name)
        val os = f?.let { openTruncating(dir, it, name) }
        if (f == null || os == null) {
            false
        } else {
            os.use { it.write(bytes) }
            f.length() == bytes.size.toLong() &&
                openInput(dir, f)?.use { NightPolicy.readBounded(it, bytes.size) }?.contentEquals(bytes) == true
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Error) {
        throw e
    } catch (_: Exception) {
        false
    }

    /** 二值化 seg 遮罩（>127 白 / 否則黑）→ 新 ARGB Bitmap（呼叫端負責 recycle）。getPixels/setPixels 批次，不逐像素。 */
    private fun binarizeMask(mask: Bitmap): Bitmap {
        val w = mask.width
        val h = mask.height
        val px = IntArray(w * h)
        mask.getPixels(px, 0, w, 0, 0, w, h)
        for (i in px.indices) {
            px[i] = if ((px[i] and 0xFF) > 127) Color.WHITE else Color.BLACK
        }
        return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply { setPixels(px, 0, w, 0, 0, w, h) }
    }

    /** Reader-supported image extensions (case-insensitive, excluding dotfiles) used for deletion guards. */
    internal fun isReaderPageImageName(name: String?): Boolean {
        if (name.isNullOrBlank() || name.startsWith('.')) return false
        val dot = name.lastIndexOf('.')
        if (dot <= 0 || dot == name.lastIndex) return false
        return name.substring(dot + 1).lowercase() in readerPageImageExtensions
    }

    /**
     * Removes one eligible captured page image under the page lock and manifest lock. Active
     * page-owned materials (including [NightPolicy] proofs and [PartialPageStore] journals) and
     * completion entries are cleaned only after the page file itself is confirmed gone; signed
     * recapture archives (`capture-*`), [NightSourceRevision] records, and basename-shared
     * materials owned with any surviving reader-supported sibling image are preserved.
     */
    suspend fun deleteCapturedPage(chapterDir: UniFile, pageName: String): Boolean = withContext(Dispatchers.IO) {
        require(pageName.isNotBlank() && pageName != "." && pageName != "..")
        require(pageName.toByteArray(Charsets.UTF_8).size <= 1024)
        require(pageName.none { it == '/' || it == '\\' || it.code < 32 || it.code == 127 })
        require(isReaderPageImageName(pageName)) { "Target is not an eligible page image: $pageName" }
        LocalChapterStorage.requireDirectory(chapterDir, "Invalid capture chapter directory")
        val initialListing = chapterDir.listFiles()
            ?: throw java.io.IOException("Cannot list chapter directory before delete")
        val initial = initialListing.firstOrNull { it.name == pageName } ?: return@withContext false
        LocalChapterStorage.requireContainedFile(chapterDir, initial, pageName, message = "Target page is not exact")
        pageLock(initial).withLock {
            captureFences[PageIdentity.fromUri(initial.uri)] = captureFenceSequence.incrementAndGet()
            recoverCapturedSourceLocked(chapterDir, initial, pageName)
            manifestMutex.withLock {
                val listed = chapterDir.listFiles()
                    ?: throw java.io.IOException("Cannot list chapter directory under lock")
                val page = listed.firstOrNull { it.name == pageName } ?: return@withLock false
                LocalChapterStorage.requireContainedFile(chapterDir, page, pageName)
                // Settle and verify local OCR authorities before touching the visible page.
                loadJournal(chapterDir, pageName)
                readDonePages(chapterDir)
                val base = OriginalMaterial.base(pageName)
                val directory = existingMaterialsDir(chapterDir)
                val sharedBasenameSibling = listed.any { sibling ->
                    val name = sibling.name ?: return@any false
                    if (name == pageName || !OriginalMaterial.base(name).equals(base, ignoreCase = true) ||
                        !LocalChapterStorage.isContainedFile(chapterDir, sibling, name)
                    ) {
                        return@any false
                    }
                    isReaderPageImageName(name) || readPageImageType(chapterDir, sibling) != null ||
                        directory?.let { findChild(it, OriginalMaterial.exactName(name)) } != null
                }
                val existingMaterials = directory?.let { dir ->
                    dir.listFiles()?.mapNotNullTo(linkedSetOf()) { file ->
                        val entryName = file.name ?: throw java.io.IOException("Capture material has no name")
                        entryName.takeIf { LocalChapterStorage.isContainedFile(dir, file, entryName, true) }
                    } ?: throw java.io.IOException("Cannot list capture materials")
                }.orEmpty()

                // Delete the visible page first and verify absence via a fresh directory listing
                // before retiring any active material or completion mark.
                val removed = try {
                    LocalChapterStorage.deleteContainedFile(chapterDir, page, pageName, allowDotFile = false)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    throw java.io.IOException("Cannot delete captured page: $pageName", error)
                }
                val afterDelete = chapterDir.listFiles()
                    ?: throw java.io.IOException("Cannot verify captured page removal: $pageName")
                if (!removed || afterDelete.any { it.name == pageName }) {
                    throw java.io.IOException("Captured page remained after delete: $pageName")
                }

                // Page is confirmed removed. Finish cleanup under NonCancellable so caller
                // cancellation cannot leave stale completion or active materials behind.
                withContext(NonCancellable) {
                    var cleanupFailure: java.io.IOException? = null
                    fun recordCleanupFailure(failure: java.io.IOException) {
                        val existing = cleanupFailure
                        if (existing == null) cleanupFailure = failure else existing.addSuppressed(failure)
                    }
                    if (directory != null) {
                        // Retire PartialPageStore journals in strict marker -> record -> payload
                        // stages, verifying each stage removed before deleting the next.
                        val partialAll = PartialPageStore.artifactNames(pageName, existingMaterials)
                        if (partialAll.isNotEmpty()) {
                            val markers = partialAll.filter { it.endsWith(".commit") || it.endsWith(".wip") }.sorted()
                            val records = partialAll.filter { it.endsWith(".record") }.sorted()
                            val payloads = (partialAll - markers.toSet() - records.toSet()).sorted()
                            deleteMaterialsVerified(directory, markers, "partial journal marker")
                            deleteMaterialsVerified(directory, records, "partial journal record")
                            deleteMaterialsVerified(directory, payloads, "partial journal payload")
                        }
                    }
                    try {
                        val rawManifest = CompletionManifestCodec.resolve(readManifestFiles(chapterDir))
                        if (pageName in rawManifest) {
                            setCapturedPageCompletionLocked(chapterDir, pageName, complete = false)
                        }
                    } catch (error: Exception) {
                        val ioError = error as? java.io.IOException
                            ?: java.io.IOException(
                                "Cannot update completion manifest for deleted page: $pageName",
                                error,
                            )
                        recordCleanupFailure(ioError)
                    }
                    if (directory != null) {
                        val activeMaterials = ownedActiveMaterialsForDelete(
                            pageName = pageName,
                            names = existingMaterials,
                            preserveSharedBasename = sharedBasenameSibling,
                        )
                        for (materialName in activeMaterials) {
                            val entry = directory.findFile(materialName) ?: continue
                            if (!deleteFileOnly(directory, entry, materialName) ||
                                directory.findFile(materialName) != null
                            ) {
                                recordCleanupFailure(
                                    java.io.IOException("Cannot delete active page material: $materialName"),
                                )
                            }
                        }
                    }
                    try {
                        clearDeletedPageErrorsLocked(chapterDir, pageName)
                    } catch (error: Exception) {
                        val ioError = error as? java.io.IOException
                            ?: java.io.IOException("Cannot clear deleted page errors: $pageName", error)
                        recordCleanupFailure(ioError)
                    }
                    NightSourceRevision.changed(chapterDir, pageName)
                    cleanupFailure?.let { throw it }
                }
                true
            }
        }
    }

    private fun deleteMaterialsVerified(directory: UniFile, targets: List<String>, kind: String) {
        if (targets.isEmpty()) return
        for (name in targets) {
            val entry = directory.findFile(name) ?: continue
            if (!deleteFileOnly(directory, entry, name)) {
                throw java.io.IOException("Cannot delete $kind: $name")
            }
        }
        val remaining = directory.listFiles()?.mapNotNullTo(hashSetOf()) { it.name }
            ?: throw java.io.IOException("Cannot verify $kind removal")
        val leftover = targets.firstOrNull { it in remaining }
        if (leftover != null) {
            throw java.io.IOException("Active $kind remained after delete: $leftover")
        }
    }

    /**
     * Reuses [capturedMaterialNames] plus [NightPolicy] proofs owned by [pageName], excluding
     * [PartialPageStore] journals (handled in verified stages before manifest update), signed
     * recapture history (`capture-*`), [NightSourceRevision], and (when [preserveSharedBasename]
     * is true) legacy basename-keyed artifacts shared with another reader-supported image.
     */
    private fun ownedActiveMaterialsForDelete(
        pageName: String,
        names: Set<String>,
        preserveSharedBasename: Boolean,
    ): List<String> {
        val partialNames = PartialPageStore.artifactNames(pageName, names)
        val base = OriginalMaterial.base(pageName)
        val legacyOriginal = OriginalMaterial.legacyName(pageName)
        val sharedBasenameNames = if (preserveSharedBasename) {
            setOf(
                "$base.json",
                "$base$MASK_SUFFIX",
                legacyOriginal,
                legacyOriginal + OriginalMaterial.TMP_SUFFIX,
                legacyOriginal + OriginalMaterial.INFLIGHT_SUFFIX,
            )
        } else {
            emptySet()
        }
        val owned = (capturedMaterialNames(pageName, names) - partialNames) +
            names.filter { NightPolicy.belongsTo(it, pageName) }
        val filtered = owned.filter { candidate ->
            sharedBasenameNames.none { it.equals(candidate, ignoreCase = true) }
        }
        val nightOrdered = NightPages.artifactNames(pageName).filter { it in filtered }
        val rest = (filtered - nightOrdered.toSet()).sorted()
        return (nightOrdered + rest).distinct()
    }

    /** Caller holds page lock and manifest lock after confirmed page deletion. */
    private fun clearDeletedPageErrorsLocked(chapterDir: UniFile, pageName: String) {
        synchronized(errorsFileLock) {
            val file = LocalChapterStorage.findExistingFileStrict(
                chapterDir,
                ERRORS_FILE,
                allowDotFile = true,
                message = "Invalid translation error file",
            ) ?: return
            val lines = readErrorLinesForUpdate(chapterDir)
            val kept = lines.filterNot {
                it.startsWith("$pageName\t") || it.startsWith("$NIGHT_ERROR_PREFIX\t$pageName\t")
            }
            if (kept.size == lines.size) return
            if (kept.all { it.isBlank() }) {
                if (!deleteFileOnly(chapterDir, file, ERRORS_FILE) || chapterDir.findFile(ERRORS_FILE) != null) {
                    throw java.io.IOException("Cannot remove resolved page error file for $pageName")
                }
            } else {
                if (!overwriteBytes(chapterDir, ERRORS_FILE, kept.joinToString("\n").toByteArray())) {
                    throw java.io.IOException("Cannot rewrite page error file for $pageName")
                }
            }
        }
    }

    private inline fun <T> runCatchingNonFatal(block: () -> T): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    private val readerPageImageExtensions = setOf("jpg", "jpeg", "png", "webp", "avif", "gif", "heif", "heic", "jxl")

    companion object {
        internal fun isReadableOriginal(open: () -> InputStream?): Boolean {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            val input = open() ?: return false
            input.use { BitmapFactory.decodeStream(it, null, bounds) }
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return false
            return OriginalImageIntegrity.isIntact(bounds.outMimeType, MAX_PAGE_BYTES, open)
        }

        /** UI hint on IO only; never recovery, image reads, engine construction or skip authority. */
        suspend fun hasPendingOcr(context: Context, chapterDir: UniFile, pageFile: UniFile): Boolean {
            val name = pageFile.name ?: return false
            return pageLock(pageFile).withLock {
                try {
                    if (!LocalChapterStorage.isContainedFile(chapterDir, pageFile, name)) return@withLock false
                    val directory = LocalChapterStorage.findExistingDirectoryStrict(
                        chapterDir,
                        MATERIALS_DIR,
                        true,
                        "Invalid page materials directory",
                    ) ?: return@withLock false
                    CapturedSourceStore(CapturedSourceUniFileIo(context, chapterDir, directory))
                        .sourceEpoch(name)
                    PartialPageStore.forUniFile(context, chapterDir, directory)
                        .currentStateInfo(name)?.complete == false
                } catch (error: Exception) {
                    if (error is CancellationException) throw error
                    false
                }
            }
        }

        // 章內 manifest：已處理頁名（每行一個）＝page-level resume + 「已翻」標記。
        // 放章節內（隨 CBZ/資料夾走）：reader 依副檔名濾掉、也不會灌爆 mihon 的下載計數。
        private const val MARKER = ".yakuyomi_translated"
        private val IMAGE_EXT = setOf("jpg", "jpeg", "png", "webp", "avif")

        // 重繪素材子夾（章內）：放原圖 + 遮罩/文字區 json。reader 列頁只看頂層圖檔 → 忽略此子夾。
        private const val MATERIALS_DIR = ".yakuyomi"
        private const val MAX_PAGE_BYTES = 192 * 1024 * 1024
        internal const val MAX_MATERIALS_JSON_BYTES = 16 * 1024 * 1024
        internal const val MAX_SIDECAR_TEXT_BYTES = 2 * 1024 * 1024
        private val ERROR_LINE_CONTROL = Regex("[\\r\\n\\t]+")
        private const val MAX_ERROR_MESSAGE_CHARS = 240
        private const val STALE_MATERIALS_OWNERSHIP_ERROR =
            "Cannot establish original ownership from stale materials; " +
                "existing page, original and completion were preserved"

        private class StaleMaterialsOwnershipException : java.io.IOException(STALE_MATERIALS_OWNERSHIP_ERROR)

        internal fun sanitizeErrorField(raw: String): String =
            raw.replace(ERROR_LINE_CONTROL, " ")
                .replace('\u0000', ' ')
                .trim()
                .take(MAX_ERROR_MESSAGE_CHARS)

        internal fun safeExceptionSummary(failure: Throwable): String =
            sanitizeErrorField(failure.javaClass.simpleName.ifBlank { "Exception" })

        private fun safePageFailureSummary(failure: Throwable): String =
            if (failure is StaleMaterialsOwnershipException) {
                STALE_MATERIALS_OWNERSHIP_ERROR
            } else {
                safeExceptionSummary(failure)
            }

        private fun formatNightErrorLine(rawEntry: String): String? {
            val tab = rawEntry.indexOf('\t')
            return if (tab < 0) {
                val safe = sanitizeErrorField(rawEntry)
                safe.takeIf { it.isNotEmpty() }?.let { "$NIGHT_ERROR_PREFIX\t$it" }
            } else {
                val pagePart = sanitizeErrorField(rawEntry.substring(0, tab))
                val reasonPart = sanitizeErrorField(rawEntry.substring(tab + 1))
                if (pagePart.isEmpty() && reasonPart.isEmpty()) {
                    null
                } else {
                    "$NIGHT_ERROR_PREFIX\t$pagePart\t$reasonPart"
                }
            }
        }

        /** 素材夾裡這頁去字遮罩的檔名尾綴（`<base>.mask.png`，[saveMaterials] 寫、[loadMask] 讀）。 */
        private const val MASK_SUFFIX = ".mask.png"

        /** 「略過彩色頁」的彩度門檻（RGB 極差均值，0–255）；見 [isColorPage]。 */
        private const val COLOR_PAGE_CHROMA = 18.0
        private val MATERIALS_JSON = Json { prettyPrint = false }

        /**
         * 序列化 [MATERIALS_DIR] 子夾的 get-or-create（`findFile ?: createDirectory` 是 check-then-act）。
         * 跨頁併發翻多頁時，多頁同時發現子夾不存在 → 同時 createDirectory → SAF 可能建出重複子夾/部分回 null。
         * 用 object 級鎖（跨所有 PageTranslator 實例）序列化這一小段；子夾存在後 findFile 命中、不再進 create。
         */
        private val materialsDirLock = Any()

        /**
         * 保護 manifest 的「讀-改-寫」（[commitManifest]）。放在 companion＝行程內所有 [PageTranslator] 實例共用：
         * 佇列（[TranslationManager] 的實例）與 reader 單頁翻（[ReaderViewModel] 的實例）會同時寫同一章的 manifest。
         * Shared translation/night diagnostics use this mutex too; page callers acquire their page lock first.
         */
        private val manifestMutex = Mutex()

        internal suspend fun <T> withManifestMutexForTest(block: suspend () -> T): T =
            manifestMutex.withLock { block() }

        /**
         * Synchronous completion readers also share the whole manifest snapshot transaction.
         * A writer may retire checkpoints only after every active reader has consumed its listed
         * files. Reentrant because commit readback calls readManifestFiles on this same thread.
         * Writers acquire manifestMutex before this monitor; no coroutine suspension is allowed here.
         */
        private val manifestSnapshotLock = Any()

        /**
         * Serializes synchronous readers (such as [capturePageSlots]) against [ERRORS_FILE] writers.
         * Writers acquire [manifestMutex] before this monitor; no coroutine suspension is allowed here.
         */
        private val errorsFileLock = Any()

        /**
         * 頁鎖（分條，行程內共用）：同一頁的「進場檢查」與「落地」（存原檔 → 覆蓋頁檔 → 存素材 → 記清單）不交錯。
         * 佇列與 reader 單頁翻／重繪可能同時碰同一頁；沒有鎖的話後到的一方會把先到一方剛寫好的譯圖當成原檔存起來。
         * 只擋同一頁（雜湊撞條的頁偶爾互等一下，無害），別頁照樣並發。拿鎖順序固定：頁鎖 → 章內狀態鎖 → manifest 鎖。
         */
        private val pageLocks = Array(32) { Mutex() }

        // Only explicitly recaptured pages get an entry; ordinary inference does not grow this map.
        private val captureFences = ConcurrentHashMap<PageIdentity, Long>()
        private val captureFenceSequence = AtomicLong()
        private val CAPTURE_PNG_SIGNATURE = byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10)

        private fun pageLock(pageFile: UniFile): Mutex =
            pageLocks[PageIdentity.fromUri(pageFile.uri).hashCode().mod(pageLocks.size)]

        /**
         * 重繪的「原圖」方法：用素材的原圖還原該頁（不去字/不排版、不載 lama）；有原檔就位元組原樣寫回，只有舊版 WebP
         * 才解碼後重新編碼（見 [OriginalMaterial]）。重繪對話框「原圖」選項對應此值。
         */
        const val ORIGINAL_METHOD = "original"

        /** 逐頁翻譯失敗紀錄（章內，每行「頁名\t原因」）：某頁失敗不中止整章，只記原因供查；reader 依副檔名濾掉。 */
        private const val ERRORS_FILE = ".yakuyomi_errors.txt"

        /** [ERRORS_FILE] 內夜讀失敗行的前綴（`(night)\t頁名\t原因`）：[writeNightErrors] 靠它只替換自己的行、不動翻譯錯誤行。 */
        private const val NIGHT_ERROR_PREFIX = "(night)"

        private val SAFE_HTTP_REASON_REGEX = Regex("^(?:translate: )?HTTP ([1-5][0-9]{2})$")

        internal fun extractSafeTranslateHttpCode(failure: ProcessingFailure?, reason: String?): Int? {
            if (failure?.stage != ProcessingStage.TRANSLATE) return null
            if (
                failure.kind !in setOf(
                    FailureKind.AUTH,
                    FailureKind.RATE_LIMIT,
                    FailureKind.HTTP_SERVER,
                    FailureKind.HTTP_REQUEST,
                )
            ) {
                return null
            }
            val raw = reason?.trim() ?: return null
            val match = SAFE_HTTP_REASON_REGEX.matchEntire(raw) ?: return null
            return match.groupValues[1].toIntOrNull()?.takeIf { it in 100..599 }
        }
    }
}

/**
 * 一頁的重繪素材（序列化進 `.yakuyomi/<name>.json`）。配原圖（`<name>.orig.<副檔名>`，舊版 `<name>.orig.webp`，
 * 見 [OriginalMaterial]）一起，
 * 日後可不重跑 OCR/翻譯、只換去字方法重繪整頁。
 */
@Serializable
data class PageMaterials(
    /** 當初 reader 用的去字方法字串（[TranslationPreferences.inpaintMethod] 原始值），重繪比對用。 */
    val method: String,
    val regions: List<RegionMaterial>,
    /** 舊格式：二值化 seg 遮罩內嵌 base64(NO_WRAP) PNG。新格式遮罩改存獨立檔 `<base>.mask.png`、此欄留空（相容讀舊素材）。 */
    val mask: String = "",
)

/** 一個文字區的重繪素材。 */
@Serializable
data class RegionMaterial(
    /** 逐行四邊形：每行一組 [x,y] 點（各 4 點）。 */
    val quads: List<List<List<Float>>>,
    val angle: Float,
    val onArt: Boolean,
    /** OCR 原文（region.sourceText）。 */
    val source: String,
    /** 譯文（region.translatedText）。 */
    val target: String,
    /** [x0, y0, x1, y1]。 */
    val bbox: List<Float>,
    /** 排版幾何（重繪時忠實還原 Renderer 需要）：直/橫書、中心 x/y、文字框寬/高。 */
    val direction: String,
    val cx: Float,
    val cy: Float,
    val boxW: Float,
    val boxH: Float,
    /** Excluded OCR regions must retain their original pixels during later re-rendering. */
    val preserveOriginal: Boolean = false,
)
