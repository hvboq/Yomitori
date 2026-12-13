package eu.kanade.tachiyomi.data.translation

import android.content.Context
import android.graphics.Bitmap
import eu.kanade.tachiyomi.crash.TraceLog
import eu.kanade.tachiyomi.data.translation.model.TranslationFailureCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import li.joye.yakuyomi.engine.EngineRuntimeDiagnosticsApi
import li.joye.yakuyomi.engine.InternalEngineApi
import li.joye.yakuyomi.engine.OcrSelectionDiagnostics
import li.joye.yakuyomi.engine.PageAnalysis
import li.joye.yakuyomi.engine.PageResult
import li.joye.yakuyomi.engine.Pipeline
import li.joye.yakuyomi.engine.TranslationEngine
import li.joye.yakuyomi.engine.TranslationPromptOptions
import li.joye.yakuyomi.engine.Yakuyomi
import li.joye.yakuyomi.engine.promptoptions.resumePage
import li.joye.yakuyomi.engine.promptoptions.translatePage
import li.joye.yakuyomi.engine.promptoptions.translationContext
import logcat.LogPriority
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.translation.service.TranslationPreferences
import tachiyomi.i18n.MR
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.util.concurrent.atomic.AtomicInteger

/**
 * 翻譯引擎的**常駐（warm）服務**（process singleton，於 [AppModule] 註冊）。
 *
 * 用途：讓整章翻（[PageTranslator.translateChapter] 逐章透過本服務）共用**同一顆**引擎實例，
 * 避免佇列一章接一章 drain 時、每章 `Yakuyomi.create(...).use { }` 都重新載入 NCNN 模型
 * （M4 ⑦ 引擎生命週期）。即時翻譯開著時尤其關鍵：reader 連讀多章＝佇列連翻多章。
 *
 * **去字法可變**：[translatePage] 帶 `methodRaw` 參數（boxfill / auto_whole / auto_tile）。
 * 同一個去字法連續呼叫＝復用 warm 引擎；去字法在章與章間變了＝簽章變→重建（見 [ensureEngine]/[configSignature]）。
 * （即時翻走自己的 liveInpaintMethod pref、不是固定值；本服務服務的是受管理佇列的整章翻。）
 *
 * **並發（跨頁流水線）**：warm 引擎的 [translatePage] **可並發呼叫**（偵測/OCR/翻譯/去字 session 共用、真機實測
 * 併發翻多頁不 crash、不汙染輸出）→ reader/佇列可把「頁 N 的網路翻譯」疊上「頁 N+1 的裝置端偵測/OCR」，
 * 淺併發（~4）達約 2× 循序速率（見 [PageTranslator] 的 pipelineDepth）。[mutex] 只序列化**引擎生命週期**
 * （建/重建/關），不再序列化每頁推論；在飛頁數由 [inFlight] 計數，關閉前等它歸零（見 [shutdown]/[shutdownBlocking]）。
 * **生命週期**：lazy 建（首次 [translatePage] 或 [warmUp] 才建、不拖 app 冷啟）；設定改了（簽章變）下次呼叫重建；
 *   **不在翻完一頁/一章後關**。背景閒置 60 秒、前景閒置 5 分鐘後釋放；系統背景回收或舊版記憶體壓力訊號
 *   提前要求釋放。即時翻關或不需保暖的佇列收尾仍可呼叫 [shutdown]。
 *
 * **記憶體**：模型的實際常駐成本依後端、執行設定及裝置而異，不能以模型檔案大小估計。
 * 釋放只在所有已登記的操作結束後進行；新操作可取消過時的閒置決定，下次需要時 lazy 重建。
 */
class TranslationEngineService(private val context: Context) {

    private var scopedGlossaryStore: MangaTranslationGlossaryStore? = null
    private val glossaryStore by lazy { scopedGlossaryStore ?: Injekt.get<MangaTranslationGlossaryStore>() }

    internal constructor(
        context: Context,
        store: MangaTranslationGlossaryStore,
        capture: DiagnosticCapture? = null,
    ) : this(context) {
        scopedGlossaryStore = store
        diagnosticCapture = capture
    }

    // Shared only by pages in one chapter attempt. The service mutex guards access.
    internal class ChapterModelSetup {
        var failure: TranslationFailureCode? = null
    }

    // Only an explicitly constructed private diagnostic service receives this option.
    // The ordinary public Context constructor and its factory path remain unchanged.
    private var diagnosticCapture: DiagnosticCapture? = null

    internal constructor(context: Context, diagnosticCapture: DiagnosticCapture) : this(context) {
        this.diagnosticCapture = diagnosticCapture
    }

    @OptIn(InternalEngineApi::class)
    internal class DiagnosticCapture private constructor(
        val ocrSelection: OcrSelectionDiagnostics?,
        private val onStoredPageInput: ((Bitmap, Boolean) -> Unit)?,
        private val onEngineCreated: ((TranslationEngine) -> Unit)?,
        private val onStoredResult: ((StoredPageResult) -> Unit)? = null,
    ) {
        constructor(
            ocrSelection: OcrSelectionDiagnostics,
            onStoredPageInput: ((Bitmap, Boolean) -> Unit)? = null,
        ) : this(ocrSelection, onStoredPageInput, null)

        @Volatile
        var inputObservationFailureClass: String? = null
            private set

        @Volatile
        var engineObservationFailureClass: String? = null
            private set

        fun observeStoredResult(result: StoredPageResult) {
            try {
                onStoredResult?.invoke(result)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                inputObservationFailureClass = failure.javaClass.name
            }
        }

        fun observeCreatedEngine(engine: TranslationEngine) {
            try {
                onEngineCreated?.invoke(engine)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                // Diagnostic observers cannot turn an ordinary page into an inference failure.
                engineObservationFailureClass = failure.javaClass.name
            }
        }

        fun observeStoredPageInput(src: Bitmap, resume: Boolean) {
            try {
                onStoredPageInput?.invoke(src, resume)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                // Observation must not turn an otherwise valid page into an inference failure.
                inputObservationFailureClass = failure.javaClass.name
            }
        }

        companion object {
            fun storedPages(
                created: (TranslationEngine) -> Unit,
                input: (Bitmap, Boolean) -> Unit,
                result: (StoredPageResult) -> Unit,
            ) = DiagnosticCapture(null, input, created, result)

            fun transportOnly(onEngineCreated: (TranslationEngine) -> Unit): DiagnosticCapture =
                DiagnosticCapture(null, null, onEngineCreated)
        }
    }

    private val translationPreferences: TranslationPreferences = Injekt.get()

    /**
     * 只序列化引擎**生命週期**（建/重建/關）＋在飛計數的註冊點——**不**序列化每頁推論（跨頁流水線靠此）。
     * 每頁翻譯只在此鎖下短暫「確保引擎已建 + [inFlight]++」，隨即放鎖去跑 `engine.translatePage`（可多頁並發）。
     */
    private val mutex = Mutex()

    /** 目前在引擎內飛的頁數（跨頁併發下 >1）。關閉前等它歸零，避免關掉正在用的 native session（use-after-close）。 */
    private val inFlight = AtomicInteger(0)

    /**
     * True only after every required component completes the serialized warm-up successfully.
     * A Failed/Skipped/returned page cannot prove that unused native sessions were initialized.
     * Failed attempts keep inference under mutex; a later operation can retry warm-up once.
     * Read and written only under mutex, and reset with the engine generation.
     */
    private var warmedUp = false

    @Volatile
    // A failed concurrent call must block reuse before the next registration acquires mutex.
    private var engineInvalidated = false

    /** Warmup/release always use IO; main-thread lifecycle callbacks never close native models. */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val idleRelease: IdleModelReleaseController = IdleModelReleaseController(scope, release = { request ->
        scope.launch { releaseRequestedEngine(request) }
    })

    /** Model checks may snapshot the reference. Registration, replacement and close use [mutex]. */
    @Volatile
    private var engine: TranslationEngine? = null

    /** 上次建引擎時的設定簽章（含去字法）；與當前簽章不同 → 設定/去字法改過 → 重建。只在 [mutex] 下讀寫。 */
    private var builtSignature: String? = null
    private var builtSafTree: String? = null

    /** 引擎是否正在建構：給 reader 角落指示器顯示「引擎載入中…」。建構期間 true、完成/失敗轉 false。 */
    private val _loading = MutableStateFlow(false)
    val loading: StateFlow<Boolean> = _loading.asStateFlow()

    /** 引擎是否已預載（warm，建好常駐中）：給書庫工具列圖示顯示「有/無預載」。建好＝true、釋放＝false。 */
    private val _warm = MutableStateFlow(false)
    val warm: StateFlow<Boolean> = _warm.asStateFlow()

    /**
     * Explicit read-only owner lease. Does not build/warm an engine, hash settings, refresh idle
     * lifetime, or borrow handles beyond this lock. A detached engine may still be closing elsewhere.
     */
    @OptIn(EngineRuntimeDiagnosticsApi::class)
    internal suspend fun captureRuntimeDiagnostics(): EngineDiagnosticObservation = withContext(Dispatchers.IO) {
        if (_loading.value) return@withContext EngineDiagnosticObservation(EngineDiagnosticAvailability.BUSY)
        mutex.withLock {
            val current = engine?.takeUnless { engineInvalidated }
                ?: return@withLock EngineDiagnosticObservation(EngineDiagnosticAvailability.NO_OWNED_ENGINE)
            if (inFlight.get() != 0) {
                return@withLock EngineDiagnosticObservation(EngineDiagnosticAvailability.BUSY)
            }
            val snapshot = current.runtimeDiagnostics()
            if (snapshot == null) {
                EngineDiagnosticObservation(EngineDiagnosticAvailability.UNSUPPORTED)
            } else {
                EngineDiagnosticObservation(EngineDiagnosticAvailability.AVAILABLE, snapshot)
            }
        }
    }

    /**
     * 引擎是否就緒：key 有設 + 3 顆模型齊。給 [ChapterLoader] 決定要不要包 [TranslatingPageLoader]。
     *
     * **刻意不檢查 [TranslationPreferences.translationEnabled]**——那是「下載時翻譯章節」（離線整章翻）的開關，
     * 手動翻的使用者常關著它；即時翻譯由 [TranslationPreferences.liveTranslate] 獨立控制（在 [ChapterLoader.shouldTranslateLive] 檢查），
     * 故此處只看 key + 模型，否則即時翻會被 translationEnabled 靜默擋掉。
     */
    fun isReady(): Boolean {
        if (!translationPreferences.hasCredentials()) return false
        if (TranslationEngineConfig.isProviderBaseMissing(translationPreferences)) return false
        return TranslationEngineConfig.modelsResolvable(context)
    }

    internal suspend fun ensureModelsResolvable(modelContext: Context): Boolean {
        val owner = engine
        if (TranslationEngineConfig.modelsResolvable(modelContext)) return true
        if (owner != null) {
            withContext(Dispatchers.IO) {
                mutex.withLock {
                    // A slow provider failure belongs to the owner observed before the lookup.
                    if (engine === owner && builtSafTree != null) {
                        if (inFlight.get() == 0) closeEngine() else engineInvalidated = true
                    }
                }
            }
        }
        return false
    }

    /**
     * 用 warm 引擎翻譯單頁，回原始 [PageResult]，包括不能記完成 manifest 的 Partial。
     * 呼叫端保存原本、部分進度與成功譯文，再決定完成、略過或重試。
     *
     * 不 recycle 輸入 [src]（所有權屬呼叫端）；成功時 [PageResult.Translated.page] 是引擎產出的新 bitmap。
     *
     * 引擎建不起來（缺模型/缺 key/建構例外）→ 回 [PageResult.Failed]（不丟例外）：呼叫端把它當「該頁失敗、留原圖」處理，
     * 不會誤把原圖蓋掉、也不會中斷整章迴圈（§11）。
     *
     * **並發**：只在 [mutex] 下短暫「確保引擎已建（模型 SAF→filesDir 複製也在此）＋ [inFlight]++」，
     * 隨即放鎖去跑 `engine.translatePage`——所以多頁可同時在引擎內（跨頁流水線）。關閉會等 [inFlight] 歸零。
     *
     * @param methodRaw 去字法原始字串（boxfill / auto_whole / auto_tile）；與 warm 引擎當前去字法不同 → 重建引擎。
     *   Successful warm-up is reused. A cold generation retries warm-up once before the next operation.
     */
    suspend fun translatePage(src: Bitmap, methodRaw: String): PageResult =
        translatePage(src, methodRaw, null)

    internal suspend fun translatePage(src: Bitmap, methodRaw: String, key: MangaGlossaryKey?): PageResult =
        executePage(src, methodRaw, "translatePage", key) { engine, options ->
            if (!options.isEmpty() && engine.translationContext(options) == null) {
                PageRequest.unavailable()
            } else {
                PageRequest.Run(null, false, options, engine) { engine.translatePage(src, options) }
            }
        }.result

    /**
     * Resume pending OCR against the preserved original. The original and borrowed analysis mask
     * remain caller-owned. This uses the same registration, cold-first inference, settings and
     * idle-release protection as a new page; it never creates a separate unmanaged engine.
     */
    suspend fun resumePage(src: Bitmap, analysis: PageAnalysis, methodRaw: String): PageResult =
        resumePage(src, analysis, methodRaw, null)

    internal suspend fun resumePage(
        src: Bitmap,
        analysis: PageAnalysis,
        methodRaw: String,
        key: MangaGlossaryKey?,
    ): PageResult =
        executePage(src, methodRaw, "resumePage", key) { engine, options ->
            if (options.isEmpty()) {
                PageRequest.Run(null, false, options, engine) { engine.resumePage(src, analysis) }
            } else {
                PageRequest.unavailable()
            }
        }.result

    /**
     * Select resume or fresh inference using the actual engine registered for this operation.
     * A missing legacy context or changed semantics starts from the caller's preserved original;
     * unknown/malformed context fails before page inference and never reuses saved targets.
     * The caller owns [src] and any borrowed [savedAnalysis] mask, including when restarting.
     */
    internal suspend fun translateStoredPage(
        src: Bitmap,
        savedAnalysis: PageAnalysis?,
        savedContextPayload: String?,
        methodRaw: String,
        chapterSetup: ChapterModelSetup? = null,
    ): StoredPageResult = translateStoredPage(src, savedAnalysis, savedContextPayload, methodRaw, chapterSetup, null)

    internal suspend fun translateStoredPage(
        src: Bitmap,
        savedAnalysis: PageAnalysis?,
        savedContextPayload: String?,
        methodRaw: String,
        chapterSetup: ChapterModelSetup? = null,
        key: MangaGlossaryKey?,
    ): StoredPageResult {
        // Validate before ensureEngine's native warm-up, without reading preferences separately.
        val savedContext = try {
            savedContextPayload?.let(StoredTranslationContext::decode)
        } catch (_: IllegalArgumentException) {
            return StoredPageResult(
                PageResult.Failed("Invalid stored translation context; previous output retained"),
                null,
                false,
            )
        }
        return executePage(src, methodRaw, "translateStoredPage", key, chapterSetup) { engine, options ->
            val context = engine.translationContext(options)
            if (context == null) {
                if (options.isEmpty()) {
                    PageRequest.Rejected(
                        "Translation engine context is unknown; previous output retained",
                    )
                } else {
                    PageRequest.unavailable()
                }
            } else {
                val payload = StoredTranslationContext.encode(context)
                val restarted = savedAnalysis != null && savedContext != context
                PageRequest.Run(payload, restarted, options, engine) {
                    diagnosticCapture?.observeStoredPageInput(src, savedAnalysis != null && !restarted)
                    if (savedAnalysis != null && !restarted) {
                        engine.resumePage(src, savedAnalysis, options)
                    } else {
                        engine.translatePage(src, options)
                    }
                }
            }
        }
    }

    private sealed interface PageRequest {
        data class Run(
            val contextPayload: String?,
            val restarted: Boolean,
            val options: TranslationPromptOptions,
            val engine: TranslationEngine,
            val infer: suspend () -> PageResult,
        ) : PageRequest

        data class Rejected(val reason: String, val code: TranslationFailureCode? = null) : PageRequest

        companion object {
            fun unavailable() = Rejected(
                "Translation preferences unavailable",
                TranslationFailureCode.GLOSSARY_CONTEXT_UNAVAILABLE,
            )
        }
    }

    private suspend fun executePage(
        src: Bitmap,
        methodRaw: String,
        operation: String,
        key: MangaGlossaryKey?,
        chapterSetup: ChapterModelSetup? = null,
        prepare: (TranslationEngine, TranslationPromptOptions) -> PageRequest,
    ): StoredPageResult = withEngineWork {
        // Only a successful component warm-up permits parallel page registration.
        // An incomplete attempt keeps this page under the lifecycle mutex, including its network
        // wait, so another cold operation cannot race native initialization.
        TraceLog.log(
            "svc",
            "$operation.enter ${src.width}x${src.height} method=$methodRaw warm=$warmedUp if=${inFlight.get()}",
        )
        var requestForConcurrent: PageRequest.Run? = null
        val handled: StoredPageResult? = mutex.withLock {
            var setupFailure = chapterSetup?.failure
            val e = if (setupFailure == null) {
                ensureEngine(methodRaw) {
                    setupFailure = it
                    chapterSetup?.failure = it
                }
            } else {
                null
            }
            if (e == null) {
                val message = when (setupFailure) {
                    TranslationFailureCode.MODEL_UNAVAILABLE -> MR.strings.translation_failure_model_unavailable
                    TranslationFailureCode.STORAGE -> MR.strings.translation_failure_storage
                    else -> MR.strings.engine_unavailable
                }
                return@withLock StoredPageResult(
                    PageResult.Failed(context.stringResource(message)),
                    null,
                    false,
                    setupFailure,
                )
            }
            // prepare captures e.translationContext while the same lifecycle mutex still protects
            // registration. A later settings change cannot relabel this result as a newer engine.
            val prepared = try {
                val options = glossaryStore.effective(key?.mangaId, key?.ownerSha256)
                try {
                    prepare(e, options)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    if (options.isEmpty()) throw error
                    PageRequest.unavailable()
                }
            } catch (error: GlossaryStoreException) {
                if (error.error == GlossaryError.STORAGE) {
                    PageRequest.Rejected("Cannot read translation preferences", TranslationFailureCode.STORAGE)
                } else {
                    PageRequest.unavailable()
                }
            }
            val request = when (prepared) {
                is PageRequest.Rejected -> return@withLock StoredPageResult(
                    PageResult.Failed(prepared.reason),
                    null,
                    false,
                    prepared.code,
                )
                is PageRequest.Run -> prepared
            }
            inFlight.incrementAndGet() // 在鎖下註冊 → 關閉不會在註冊中途插入而漏算在飛頁
            if (!warmedUp) {
                // Incomplete warm-up keeps the whole page serialized. Its result does not
                // authorize concurrency; the next registration may retry component warm-up.
                try {
                    inferPage(request)
                } finally {
                    inFlight.decrementAndGet()
                }
            } else {
                requestForConcurrent = request // 已暖 → 放鎖後併發跑
                null
            }
        }
        if (handled != null) return@withEngineWork handled
        // 已暖 → 放鎖、多頁並發進引擎（跨頁流水線）。
        val request = requestForConcurrent!!
        TraceLog.log("svc", "$operation.concurrent.call inFlight=${inFlight.get()}")
        try {
            inferPage(request)
        } finally {
            inFlight.decrementAndGet()
            TraceLog.log("svc", "$operation.concurrent.done inFlight=${inFlight.get()}")
        }
    }

    internal suspend fun observeQuiescentWarmEngine(inspect: (TranslationEngine) -> Unit) = mutex.withLock {
        check(diagnosticCapture != null && warmedUp && inFlight.get() == 0)
        inspect(checkNotNull(engine))
    }

    private suspend fun inferPage(request: PageRequest.Run): StoredPageResult {
        val result = try {
            val page = request.infer()
            if (!request.options.isEmpty() && request.engine !is Pipeline && page is PageResult.Failed) {
                page.copy(reason = "Page translation failed")
            } else {
                page
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            if (failure !is Exception) {
                engineInvalidated = true
                if (failure is OutOfMemoryError) {
                    idleRelease.request(IdleModelReleaseController.Reason.MEMORY_PRESSURE)
                }
                throw failure
            }
            if (request.options.isEmpty()) {
                logcat(LogPriority.ERROR, failure) { "warm 引擎翻譯單頁失敗" }
                PageResult.Failed(PageTranslator.safeExceptionSummary(failure))
            } else {
                logcat(LogPriority.ERROR) { "Page translation failed" }
                PageResult.Failed("Page translation failed")
            }
        }
        return StoredPageResult(result, request.contextPayload, request.restarted).also { outcome ->
            if (request.contextPayload != null) diagnosticCapture?.observeStoredResult(outcome)
        }
    }

    /**
     * Preload without translating a page. Ordinary failures are best-effort; cancellation and Error propagate.
     * 由即時翻譯開關打開時呼叫（見 [SettingsTranslationScreen]）；不呼叫也無妨——首次 [translatePage] 會 lazy 建。
     *
     * @param methodRaw 預暖用的去字法（預設＝目前全域去字偏好；為即時翻譯預暖走 [warmUpAsync] 的 forLive，用即時翻譯的去字法）；
     * 之後 [translatePage] 帶不同去字法仍會按簽章重建。
     */
    suspend fun warmUp(methodRaw: String = translationPreferences.inpaintMethod.get()) = withEngineWork {
        mutex.withLock {
            ensureEngine(methodRaw)
            Unit
        }
    }

    private suspend fun <T> withEngineWork(block: suspend () -> T): T {
        idleRelease.onWorkStarted()
        return try {
            block()
        } finally {
            // Synchronous bookkeeping survives cancellation. Deferred close runs in the service's
            // independent IO scope, rather than inheriting the cancelled page's Job.
            idleRelease.onWorkFinished()
        }
    }

    /**
     * 取常駐引擎；簽章（含去字法）變了先關舊再重建，沒建過就建。建不起來（模型缺/例外）回 null。
     * **僅在 [mutex] 下呼叫**（[translatePage]/[warmUp] 內）。
     *
     * **併發安全（關鍵）**：重建要 [closeEngine]（釋放 native session）——但**絕不可**在有頁在飛（[inFlight]>0）時關，
     * Wait for existing calls to finish while holding the registration mutex. Their completion uses
     * only the atomic counter, so they can drain without acquiring this mutex. New calls must never
     * reuse an engine with stale endpoint/key settings. Cancellation releases the lock without closing
     * sessions that are still in use.
     */
    @OptIn(InternalEngineApi::class)
    private suspend fun ensureEngine(
        methodRaw: String,
        onSetupFailure: (TranslationFailureCode) -> Unit = {},
    ): TranslationEngine? {
        var preferences = translationPreferences.snapshot()
        var signature = configSignature(methodRaw, preferences)
        val current = engine
        fun canReuse() = signature == builtSignature && !engineInvalidated &&
            TranslationEngineConfig.isCurrentModelStorage(builtSafTree)

        if (current != null && canReuse()) {
            warmEngineIfNeeded(current)
            return current
        }

        // A changed configuration or invalidated engine must drain before native replacement.
        if (current != null) {
            // Existing calls decrement without this mutex. Keep registration locked while waiting,
            // so a new request can never be sent using the previous endpoint, key or language.
            while (inFlight.get() > 0) delay(20)
            preferences = translationPreferences.snapshot()
            signature = configSignature(methodRaw, preferences)
            if (canReuse()) {
                warmEngineIfNeeded(current)
                return current
            }
        }
        // inFlight==0（或還沒建過）→ 安全關舊重建，舊 native sessions 釋放後才建立新模型。
        // ★ 診斷紀錄是給使用者分享的：簽章含 API key，只能記遮蔽版（0.16.8–0.22.0 曾整串明文寫進紀錄）
        TraceLog.log("svc", "ensureEngine.rebuild method=${signatureMethod(methodRaw)} hadEngine=${current != null}")
        closeEngine()

        // 真正建構期間 → loading=true，給 reader 指示器顯示「引擎載入中…」。finally 確保任何出口都歸位。
        _loading.value = true
        return try {
            // 模型解析 + 字元表（SAF→filesDir 複製在此；缺模型回 null）。與離線翻共用同一份解析。
            TraceLog.log("svc", "ensureEngine.resolveModels")
            var selectedTree: String? = null
            var unavailable = TranslationFailureCode.MODEL_UNAVAILABLE
            val bundle = try {
                TranslationEngineConfig.resolveModelSet(context) { selectedTree = it }
            } catch (_: ModelSourceException) {
                null
            } catch (_: ModelCacheStorageException) {
                unavailable = TranslationFailureCode.STORAGE
                null
            }
            if (bundle == null) {
                currentCoroutineContext().ensureActive()
                onSetupFailure(unavailable)
                return null
            }
            // 去字法照呼叫端傳入（佇列逐章帶來的去字法），其餘參數（語言/緒數/排版…）照使用者設定。
            val cfg = TranslationEngineConfig.buildEngineConfig(preferences, methodRaw)
            TraceLog.log("svc", "ensureEngine.create.start")
            val built = diagnosticCapture?.ocrSelection?.let { selection ->
                Yakuyomi.createWithOcrSelectionDiagnostics(
                    bundle.models,
                    bundle.alphabet,
                    preferences.activeApiKey(),
                    selection,
                    cfg,
                )
            } ?: Yakuyomi.create(bundle.models, bundle.alphabet, preferences.activeApiKey(), cfg)
            TraceLog.log("svc", "ensureEngine.create.done")
            engine = built
            // The owner is already registered so cancellation/fatal observer signals close it
            // through the existing catch path. The default path has no observer or payload work.
            diagnosticCapture?.observeCreatedEngine(built)
            builtSignature = signature
            builtSafTree = selectedTree
            _warm.value = true
            warmEngineIfNeeded(built)
            built
        } catch (cancelled: CancellationException) {
            closeEngine()
            throw cancelled
        } catch (failure: Throwable) {
            logcat(LogPriority.ERROR, failure) { "建翻譯引擎失敗" }
            closeEngine()
            if (failure !is Exception) throw failure
            null
        } finally {
            _loading.value = false
        }
    }

    /** Called under mutex, before registering a page against this engine generation. */
    private suspend fun warmEngineIfNeeded(current: TranslationEngine) {
        if (warmedUp) return
        try {
            currentCoroutineContext().ensureActive()
            current.warmUp()
            currentCoroutineContext().ensureActive()
            warmedUp = true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            if (failure !is Exception) {
                engineInvalidated = true
                if (failure is OutOfMemoryError) {
                    idleRelease.request(IdleModelReleaseController.Reason.MEMORY_PRESSURE)
                }
                throw failure
            }
            currentCoroutineContext().ensureActive()
            logcat(LogPriority.WARN, failure) { "引擎暖機失敗，維持序列化推論" }
        }
    }

    /**
     * 影響引擎建構的設定 + 去字法的簽章。值變了＝要重建引擎（設定/去字法即時生效）。
     * 去字法（[methodRaw] 映射後的引擎 method，見 [signatureMethod]）納入 → 章與章間換去字法會重建；其餘語言/緒數/OCR/排版等
     * 改了也重建。
     *
     * **維護鐵則：本清單必須涵蓋 [TranslationEngineConfig.buildEngineConfig] 讀到的每一個 pref**
     * （＋ [TranslationPreferences.activeApiKey]，它不在 buildEngineConfig 裡、是另外傳給 `Yakuyomi.create`）；
     * pref 那部分在 [EngineConfigMapping.signatureFields]。
     * 漏一個＝改了那個設定卻沿用 warm 引擎、舊值繼續生效（曾漏 provider/model/apiBase/temperature →
     * 使用者在設定換 model 後請求仍打舊 model、持續 HTTP 400；改 API key 反而生效，只因 key 有在簽章裡）。
     * 日後在 buildEngineConfig 加讀任何 pref，**同時**在 [EngineConfigMapping.signatureFields] 加一行
     * （EngineConfigMappingTest 會擋）。
     */
    private fun configSignature(methodRaw: String, preferences: TranslationPreferences): String =
        // NUL 分隔避免相鄰欄位串接後碰撞
        (
            listOf(
                signatureMethod(methodRaw),
                preferences.activeApiKey(),
            ) + settingsFields(preferences)
            ).joinToString("\u0000")

    /**
     * 簽章裡的去字法用映射後的引擎 method（boxfill／aot），不用原始字串：引擎只看映射後的值，auto_whole 與舊版的
     * auto_tile／auto_aot 建出來是同一個引擎。用原始字串的話，舊使用者的即時翻去字法還是 auto_tile、一般去字法已遷移成
     * auto_whole，reader「翻譯這頁」與即時翻整章交替時每次都重新載入模型並暖機。
     */
    private fun signatureMethod(methodRaw: String): String = EngineConfigMapping.mapInpaintMethod(methodRaw)

    /**
     * [configSignature] 去字法與 API key 以外的欄位（API key 不經 buildEngineConfig，另外直接餵 Yakuyomi.create）。
     * 清單本身在 [EngineConfigMapping.signatureFields]，與 buildEngineConfig 同檔，
     * 有反射測試守著「buildEngineConfig 讀到的 pref 都在簽章裡」。
     */
    private fun settingsFields(
        preferences: TranslationPreferences,
    ): List<String> = EngineConfigMapping.signatureFields(preferences)

    /** Clear observable state under [mutex]; no native work while holding the policy's short lock. */
    private fun detachEngine(): TranslationEngine? {
        val detached = engine
        engine = null
        builtSignature = null
        builtSafTree = null
        _warm.value = false
        warmedUp = false
        engineInvalidated = false
        return detached
    }

    /** Native close stays serialized with acquisition, so old/new model generations never overlap. */
    private fun closeDetachedEngine(detached: TranslationEngine?) {
        try {
            detached?.close()
        } catch (e: Throwable) {
            logcat(LogPriority.WARN, e) { "關閉翻譯引擎時例外" }
        }
    }

    /** Existing configuration replacement already holds [mutex] and has drained [inFlight]. */
    private fun closeEngine() = closeDetachedEngine(detachEngine())

    private data class ReleaseTarget(val engine: TranslationEngine?)

    private suspend fun releaseRequestedEngine(request: IdleModelReleaseController.Request): Unit = withContext(
        Dispatchers.IO,
    ) {
        mutex.withLock {
            // consume() rechecks generation and *all* registered operations after acquiring the
            // lifecycle mutex. New work/foreground can invalidate a queued idle close meanwhile.
            val target = idleRelease.consume(request) {
                check(inFlight.get() == 0) { "Cannot release an engine with active pages" }
                ReleaseTarget(detachEngine())
            }
            if (target != null) {
                try {
                    closeDetachedEngine(target.engine)
                } finally {
                    request.completed.complete(Unit)
                }
                if (target.engine != null) {
                    TraceLog.log("svc", "engine.release reason=${request.reason.name.lowercase()}")
                }
            }
        }
    }

    /**
     * Explicit shutdown never interrupts current work and is not cancelled by foreground reentry.
     * If pages are active, their final completion consumes the retained request asynchronously.
     * This suspending entry waits for native close to finish; no lifecycle lock is held while
     * waiting for pages, and cancellation of the caller does not cancel the retained request.
     */
    suspend fun shutdown() {
        val request = idleRelease.request(IdleModelReleaseController.Reason.EXPLICIT)
        releaseRequestedEngine(request)
        request.completed.await()
    }

    fun onForeground() = idleRelease.onForeground()

    fun onBackground() = idleRelease.onBackground()

    /** Safe from memory callbacks: queue IO close, or defer it until current work drains. */
    fun onMemoryPressure() {
        idleRelease.request(IdleModelReleaseController.Reason.MEMORY_PRESSURE)
    }

    /**
     * [warmUp] 的 fire-and-forget 版（背景 IO、不阻塞呼叫端）：給 UI 即時翻開關用，避免在主執行緒載入模型。
     *
     * [forLive]＝為即時翻譯預暖（預設：即時翻譯開著就是）：用即時翻譯的去字法（[TranslationPreferences.liveInpaintMethod]）
     * 建——即時翻譯的頁帶這個去字法進來，用全域去字法建的話兩者設得不同時第一頁就整個重建、預暖白做（2026-10-07 審查）。
     * 否則用全域去字法（佇列的下載／手動翻）。去字法在呼叫當下讀：即時翻譯開關的 onValueChanged 在偏好寫入**之前**跑，那裡要明講
     * `forLive = true`。
     */
    fun warmUpAsync(forLive: Boolean = translationPreferences.liveTranslate.get()) {
        val method = if (forLive) {
            translationPreferences.liveInpaintMethod.get()
        } else {
            translationPreferences.inpaintMethod.get()
        }
        scope.launch {
            try {
                warmUp(method)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                logcat(LogPriority.WARN, failure) { "背景引擎預暖失敗" }
            }
        }
    }

    /** [shutdown] 的 fire-and-forget 版（背景 IO、不阻塞呼叫端）：給 UI 即時翻開關用，避免在主執行緒上等鎖/關閉 → ANR/crash。 */
    fun shutdownAsync() {
        idleRelease.request(IdleModelReleaseController.Reason.EXPLICIT)
    }

    /**
     * Compatibility entry point. Despite its old name, it never blocks a callback or closes on
     * main. Unlike the old tryLock/drop path, a busy engine retains the pressure request.
     */
    fun shutdownBlocking() {
        onMemoryPressure()
    }
}
