package eu.kanade.tachiyomi.ui.reader

import android.app.Application
import android.net.Uri
import androidx.annotation.IntRange
import androidx.compose.runtime.Immutable
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.hippo.unifile.UniFile
import eu.kanade.domain.base.BasePreferences
import eu.kanade.domain.chapter.model.toDbChapter
import eu.kanade.domain.manga.interactor.SetMangaViewerFlags
import eu.kanade.domain.manga.model.readerOrientation
import eu.kanade.domain.manga.model.readingMode
import eu.kanade.domain.source.interactor.GetIncognitoState
import eu.kanade.domain.track.interactor.TrackChapter
import eu.kanade.domain.track.service.TrackPreferences
import eu.kanade.tachiyomi.data.database.models.toDomainChapter
import eu.kanade.tachiyomi.data.download.DownloadManager
import eu.kanade.tachiyomi.data.download.DownloadProvider
import eu.kanade.tachiyomi.data.download.model.Download
import eu.kanade.tachiyomi.data.nightread.NightAvailability
import eu.kanade.tachiyomi.data.nightread.NightLevel
import eu.kanade.tachiyomi.data.nightread.NightSourceRevision
import eu.kanade.tachiyomi.data.saver.Image
import eu.kanade.tachiyomi.data.saver.ImageSaver
import eu.kanade.tachiyomi.data.saver.Location
import eu.kanade.tachiyomi.data.translation.DiagnosticExportSession
import eu.kanade.tachiyomi.data.translation.LocalChapterStorage
import eu.kanade.tachiyomi.data.translation.PageDiagnosticReport
import eu.kanade.tachiyomi.data.translation.PageProcessingDetails
import eu.kanade.tachiyomi.data.translation.PageProcessingReason
import eu.kanade.tachiyomi.data.translation.PageTranslator
import eu.kanade.tachiyomi.data.translation.ReaderLoaderKind
import eu.kanade.tachiyomi.data.translation.ReaderLocationDiagnostic
import eu.kanade.tachiyomi.data.translation.TranslationEngineConfig
import eu.kanade.tachiyomi.data.translation.TranslationEngineService
import eu.kanade.tachiyomi.data.translation.TranslationManager
import eu.kanade.tachiyomi.data.translation.model.TranslationFailureCode
import eu.kanade.tachiyomi.data.translation.model.TranslationItem
import eu.kanade.tachiyomi.data.translation.toGlossaryKey
import eu.kanade.tachiyomi.data.translation.writeDiagnosticDocument
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.online.HttpSource
import eu.kanade.tachiyomi.ui.reader.loader.ArchivePageLoader
import eu.kanade.tachiyomi.ui.reader.loader.ChapterLoader
import eu.kanade.tachiyomi.ui.reader.loader.DirectoryPageLoader
import eu.kanade.tachiyomi.ui.reader.loader.DownloadPageLoader
import eu.kanade.tachiyomi.ui.reader.loader.HttpPageLoader
import eu.kanade.tachiyomi.ui.reader.loader.NightPageSource
import eu.kanade.tachiyomi.ui.reader.loader.OnlineTranslatedPageLoader
import eu.kanade.tachiyomi.ui.reader.loader.PageLoader
import eu.kanade.tachiyomi.ui.reader.loader.SelectedPageTranslationController
import eu.kanade.tachiyomi.ui.reader.loader.StoredPageTranslationController
import eu.kanade.tachiyomi.ui.reader.loader.TranslatingPageLoader
import eu.kanade.tachiyomi.ui.reader.loader.selectedPageTranslationController
import eu.kanade.tachiyomi.ui.reader.model.InsertPage
import eu.kanade.tachiyomi.ui.reader.model.ReaderChapter
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import eu.kanade.tachiyomi.ui.reader.model.ViewerChapters
import eu.kanade.tachiyomi.ui.reader.setting.ReaderOrientation
import eu.kanade.tachiyomi.ui.reader.setting.ReaderPreferences
import eu.kanade.tachiyomi.ui.reader.setting.ReadingMode
import eu.kanade.tachiyomi.ui.reader.viewer.Viewer
import eu.kanade.tachiyomi.util.canEditCover
import eu.kanade.tachiyomi.util.chapter.filterDownloaded
import eu.kanade.tachiyomi.util.chapter.removeDuplicates
import eu.kanade.tachiyomi.util.editCover
import eu.kanade.tachiyomi.util.lang.byteSize
import eu.kanade.tachiyomi.util.storage.DiskUtil
import eu.kanade.tachiyomi.util.storage.findChildFileByUri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import logcat.LogPriority
import mihon.source.hitomi.HitomiSource
import tachiyomi.core.common.preference.toggle
import tachiyomi.core.common.util.lang.launchIO
import tachiyomi.core.common.util.lang.launchNonCancellable
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.core.common.util.lang.withUIContext
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.chapter.interactor.GetChaptersByMangaId
import tachiyomi.domain.chapter.interactor.UpdateChapter
import tachiyomi.domain.chapter.model.ChapterUpdate
import tachiyomi.domain.chapter.service.getChapterSort
import tachiyomi.domain.download.service.DownloadPreferences
import tachiyomi.domain.history.interactor.GetNextChapters
import tachiyomi.domain.history.interactor.UpsertHistory
import tachiyomi.domain.history.model.HistoryUpdate
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.manga.interactor.GetManga
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.domain.translation.service.TranslationPreferences
import tachiyomi.source.local.LocalSource
import tachiyomi.source.local.io.Format
import tachiyomi.source.local.isLocal
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.FilterInputStream
import java.io.InputStream
import java.util.Date
import java.util.concurrent.ConcurrentHashMap
import kotlin.getValue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds

/**
 * Presenter used by the activity to perform background operations.
 */
class ReaderViewModel @JvmOverloads constructor(
    private val savedState: SavedStateHandle,
    private val sourceManager: SourceManager = Injekt.get(),
    private val downloadManager: DownloadManager = Injekt.get(),
    private val downloadProvider: DownloadProvider = Injekt.get(),
    private val imageSaver: ImageSaver = Injekt.get(),
    val readerPreferences: ReaderPreferences = Injekt.get(),
    private val basePreferences: BasePreferences = Injekt.get(),
    private val downloadPreferences: DownloadPreferences = Injekt.get(),
    private val trackPreferences: TrackPreferences = Injekt.get(),
    private val trackChapter: TrackChapter = Injekt.get(),
    private val getManga: GetManga = Injekt.get(),
    private val getChaptersByMangaId: GetChaptersByMangaId = Injekt.get(),
    private val getNextChapters: GetNextChapters = Injekt.get(),
    private val upsertHistory: UpsertHistory = Injekt.get(),
    private val updateChapter: UpdateChapter = Injekt.get(),
    private val setMangaViewerFlags: SetMangaViewerFlags = Injekt.get(),
    private val getIncognitoState: GetIncognitoState = Injekt.get(),
    private val libraryPreferences: LibraryPreferences = Injekt.get(),
    private val translationManager: TranslationManager = Injekt.get(),
) : ViewModel() {

    private val mutableState = MutableStateFlow(State())
    val state = mutableState.asStateFlow()

    /**
     * Ids of the manga and chapter the reader was launched with, taken from the activity intent.
     */
    val mangaId = savedState.get<Long>("manga") ?: -1L
    private val initialChapterId = savedState.get<Long>("chapter") ?: -1L

    val hasValidArgs = mangaId != -1L && initialChapterId != -1L

    private val eventChannel = Channel<Event>(Channel.BUFFERED)
    val eventFlow = eventChannel.receiveAsFlow()

    /** Shared entry point for page actions and read-only saved processing records, created on demand. */
    private val pageTranslator by lazy { PageTranslator(Injekt.get<Application>()) }
    private var originalPreviewJob: Job? = null

    private val diagnosticExportSession = DiagnosticExportSession()
    private var diagnosticExportJob: Job? = null
    private var diagnosticPreparationVersion = 0L
    private var preparedDiagnosticAnchor: Pair<String, ProcessingSummaryAnchor>? = null
    private var processingSummarySessionId = 0L

    @Volatile
    private var readerSelectionVersion = 0L

    @Volatile
    internal var readerSelectedPage: ReaderPage? = null
        private set

    // Navigation is admitted and published on Main, in the same order as viewer input.
    private var chapterNavigationVersion = 0L
    private var adjacentRequest: Long? = null
    private var pendingChapterJump: Pair<ViewerChapters, ReaderPage>? = null
    private val progressWrites = Mutex()

    /** 翻譯偏好（即時翻譯開關 [TranslationPreferences.liveTranslate] 由設定面板切，切換後重載章節套用包裝）。 */
    private val translationPreferences: TranslationPreferences = Injekt.get()

    /** 常駐翻譯引擎服務：觀察其載入狀態（[TranslationEngineService.loading]）→ reader 角落指示器顯示「引擎載入中…」。 */
    private val translationEngineService: TranslationEngineService = Injekt.get()

    /**
     * 夜讀模式開關（[ReaderPreferences.nightReadMode]）的即時值，給 reader UI（懸浮鈕的日常／夜讀狀態）。
     * 切換入口有兩處（懸浮鈕 [setNightMode] / 設定面板 checkbox）都只改偏好；重畫統一由 init 觀察 [nightEffective] 觸發。
     */
    val nightReadMode: StateFlow<Boolean> = readerPreferences.nightReadMode.stateIn(viewModelScope)

    /** 夜讀表層總開關（[TranslationPreferences.nightReadEnabled]）：關＝懸浮鈕不組合、loader 一律送原圖。 */
    val nightReadEnabled: StateFlow<Boolean> = translationPreferences.nightReadEnabled.stateIn(viewModelScope)

    /**
     * 有效夜讀模式＝總開關 AND 夜讀模式（兩個 loader 的 stream 也照這個判）。萬一出現「總開關關、模式開」（備份還原、
     * 別處漏同步），也不會卡在畫面上沒有入口能關的夜讀頁。
     */
    private val nightEffective: StateFlow<Boolean> = combine(nightReadEnabled, nightReadMode) { e, m -> e && m }
        .stateIn(viewModelScope, SharingStarted.Eagerly, nightReadEnabled.value && nightReadMode.value)

    /**
     * 目前顯示的夜讀檔位（標準／更多，偏好 `nightread_fill_level`，舊值 l1／protect／aggressive 照 [NightLevel.fromPref]
     * 對應；懸浮鈕與閱讀設定面板的 chips、設定 › 夜讀 寫的都是同一個值）。改變時 init 那條觀察者 debounce 後只重畫真的會變的頁。
     */
    val nightTier: StateFlow<NightLevel> = translationPreferences.nightReadFillLevel.changes()
        .map { NightLevel.fromPref(it) }
        .stateIn(
            viewModelScope,
            SharingStarted.Eagerly,
            NightLevel.fromPref(translationPreferences.nightReadFillLevel.get()),
        )

    /**
     * 畫面上目前看得到的頁（換檔位後判斷「這頁有沒有變」用）：單頁＝當前頁；雙頁對開＝兩頁；分割頁的半頁換成它的 parent
     * （兩半同一個檔）。null＝看得到哪些頁不確定（條漫：一畫面可能好幾頁）→ 不發「沒有差異」提示。
     */
    @Volatile
    private var visibleNightPages: List<ReaderPage>? = null

    /**
     * The manga loaded in the reader. It can be null when instantiated for a short time.
     */
    val manga: Manga?
        get() = state.value.manga

    /**
     * The chapter id of the currently loaded chapter. Used to restore from process kill.
     */
    private var chapterId = savedState.get<Long>("chapter_id") ?: -1L
        set(value) {
            savedState["chapter_id"] = value
            field = value
        }

    /**
     * The visible page index of the currently loaded chapter. Used to restore from process kill.
     */
    private var chapterPageIndex = savedState.get<Int>("page_index") ?: -1
        set(value) {
            savedState["page_index"] = value
            field = value
        }

    /**
     * The chapter loader for the loaded manga. It'll be null until [manga] is set.
     */
    private var loader: ChapterLoader? = null

    /**
     * The time the chapter was started reading
     */
    private var chapterReadStartTime: Long? = null

    private var chapterToDownload: Download? = null

    private val unfilteredChapterList by lazy {
        val manga = manga!!
        runBlocking { getChaptersByMangaId.await(manga.id, applyScanlatorFilter = false) }
    }

    /**
     * Chapter list for the active manga. It's retrieved lazily and should be accessed for the first
     * time in a background thread to avoid blocking the UI.
     */
    private val chapterList by lazy {
        val manga = manga!!
        val chapters = runBlocking { getChaptersByMangaId.await(manga.id, applyScanlatorFilter = true) }

        val selectedChapter = chapters.find { it.id == chapterId }
            ?: error("Requested chapter of id $chapterId not found in chapter list")

        val chaptersForReader = when {
            (readerPreferences.skipRead.get() || readerPreferences.skipFiltered.get()) -> {
                val filteredChapters = chapters.filterNot {
                    when {
                        readerPreferences.skipRead.get() && it.read -> true
                        readerPreferences.skipFiltered.get() -> {
                            (manga.unreadFilterRaw == Manga.CHAPTER_SHOW_READ && !it.read) ||
                                (manga.unreadFilterRaw == Manga.CHAPTER_SHOW_UNREAD && it.read) ||
                                (
                                    manga.downloadedFilterRaw == Manga.CHAPTER_SHOW_DOWNLOADED &&
                                        !downloadManager.isChapterDownloaded(
                                            it.name,
                                            it.scanlator,
                                            it.url,
                                            manga.title,
                                            manga.source,
                                        )
                                    ) ||
                                (
                                    manga.downloadedFilterRaw == Manga.CHAPTER_SHOW_NOT_DOWNLOADED &&
                                        downloadManager.isChapterDownloaded(
                                            it.name,
                                            it.scanlator,
                                            it.url,
                                            manga.title,
                                            manga.source,
                                        )
                                    ) ||
                                (manga.bookmarkedFilterRaw == Manga.CHAPTER_SHOW_BOOKMARKED && !it.bookmark) ||
                                (manga.bookmarkedFilterRaw == Manga.CHAPTER_SHOW_NOT_BOOKMARKED && it.bookmark)
                        }
                        else -> false
                    }
                }

                if (filteredChapters.any { it.id == chapterId }) {
                    filteredChapters
                } else {
                    filteredChapters + listOf(selectedChapter)
                }
            }
            else -> chapters
        }

        chaptersForReader
            .sortedWith(getChapterSort(manga, sortDescending = false))
            .run {
                if (readerPreferences.skipDupe.get()) {
                    removeDuplicates(selectedChapter)
                } else {
                    this
                }
            }
            .run {
                if (basePreferences.downloadedOnly.get()) {
                    filterDownloaded(manga)
                } else {
                    this
                }
            }
            .map { it.toDbChapter() }
            .map(::ReaderChapter)
    }

    private val incognitoMode: Boolean by lazy { getIncognitoState.await(manga?.source) }
    private val downloadAheadAmount = downloadPreferences.autoDownloadWhileReading.get()

    /**
     * 已觸發過「線上即時翻（下載 + 重載）」的章 id：每章只觸發一次，避免重複進同一章（換頁回到同章 / 重載後）
     * 重複下載。在 [onCurrentChapterActivated]（單一 viewModelScope coroutine、序列化）下存取，免額外鎖。
     */
    private val onlineTriggeredChapterIds = java.util.concurrent.ConcurrentHashMap.newKeySet<Long>()
    private val onlineTranslationLock = Any()

    // Serialize the first switch to a downloaded chapter with the refresh after a queue rewrite.
    private val downloadedChapterRefresh = Mutex()
    private val onlineTranslationPolls = mutableMapOf<Long, Job>()
    private val stoppedTranslationChapters = mutableSetOf<Long>()
    private val translationStopVersions = mutableMapOf<Long, Long>()
    private val pendingTranslationIntentRevision = MutableStateFlow(0L)

    private data class OnlinePageSelection(
        val page: ReaderPage,
        val retryVersion: Long = 0L,
        val refreshVersion: Long = 0L,
    )

    private val selectedOnlinePage = MutableStateFlow<OnlinePageSelection?>(null)
    private var onlinePageRetryVersion = 0L
    private var onlinePageRefreshVersion = 0L
    private val stoppedOnlinePages = mutableSetOf<Pair<Long, Int>>()

    @Volatile
    private var activeOnlinePageLoader: SelectedPageTranslationController? = null

    @Volatile
    private var activeOnlinePageChapter: ReaderChapter? = null
    private var onlinePageProgressJob: Job? = null

    internal data class ChapterOcrPendingSnapshot(
        val chapterId: Long,
        val pageLoader: PageLoader,
        val completedPageIndices: Set<Int>,
    )

    private data class OcrPendingLookupTrigger(
        val chapter: ReaderChapter?,
        val pageLoader: PageLoader?,
        val hasChapterOcrPendingError: Boolean,
        val revision: Long,
    )

    private val pageFailureBanner = MutableStateFlow<ReaderFailureBanner?>(null)
    private val dismissedQueueErrors = MutableStateFlow<Set<QueueErrorKey>>(emptySet())
    private val ocrPendingCompletedSnapshot = MutableStateFlow<ChapterOcrPendingSnapshot?>(null)
    private val ocrPendingLookupRevision = MutableStateFlow(0L)
    private val visibleBannerPageIndices = MutableStateFlow<Set<Int>>(emptySet())

    /**
     * 線上章的夜讀（[OnlineNightPrompt]）：[nightDownloadAskedIds]＝這次閱讀已經問過「要先下載嗎？」的章（打開夜讀模式時
     * 每話只問一次）；[nightDownloadRequestedIds]＝已經按了「下載」、還有一條在等它下載完的章（不再問、改提示下載中）。
     * 主執行緒寫入，等待結束時在 IO 撤回，所以用並行安全的集合。
     */
    private val nightDownloadAskedIds: MutableSet<Long> = ConcurrentHashMap.newKeySet()
    private val nightDownloadRequestedIds: MutableSet<Long> = ConcurrentHashMap.newKeySet()

    init {
        observeOnlinePageTranslation()
        viewModelScope.launch { observeOcrPendingPageScope() }

        // 即時翻譯「啟動」：只有**正在讀的當前章**（viewerChapters.currChapter）才觸發翻譯——
        // 修「讀第 N 話卻把預取的 N±1 話也自動下載/翻譯」的 bug。預取/相鄰章只 loadChapter（建 loader、載頁），
        // **永不**成為 currChapter，故下面這條永不對它們觸發。每次當前章改變（換章 / 開章）各觸發一次：
        //  - 當前章是「已下載 + 已包 TranslatingPageLoader」→ [TranslatingPageLoader.onActivated] 把整章插隊排入翻譯佇列。
        // Online translation is driven by selectedOnlinePage, never by loading a chapter.
        // 兩者都冪等（loader 端 enqueued 旗標 / VM 端 onlineTriggeredChapterIds 去重），重複進同一章不會重觸發。
        state.map { it.viewerChapters?.currChapter }
            .distinctUntilChanged()
            .filterNotNull()
            .onEach { currentChapter ->
                pageFailureBanner.value = null
                dismissedQueueErrors.value = emptySet()
                visibleBannerPageIndices.value = emptySet()
                onCurrentChapterActivated(currentChapter)
            }
            .launchIn(viewModelScope)

        translationManager.queueState
            .onEach { queue ->
                dismissedQueueErrors.update { dismissed ->
                    ReaderFailureBannerPolicy.pruneDismissedQueueErrors(dismissed, queue)
                }
            }
            .launchIn(viewModelScope)

        visibleBannerPageIndices
            .onEach { indices -> mutableState.update { it.copy(visiblePageIndices = indices) } }
            .launchIn(viewModelScope)

        combine(
            combine(
                state.map { Triple(it.currentChapter?.chapter?.id, it.currentChapter?.pageLoader, it.currentPage) }
                    .distinctUntilChanged { a, b ->
                        a.first == b.first && a.second === b.second && a.third == b.third
                    },
                visibleBannerPageIndices,
                translationManager.queueState,
            ) { (chapterId, currentLoader, currentPage), visibleIndices, queue ->
                FailureBannerScope(chapterId, currentLoader, currentPage, visibleIndices, queue)
            },
            combine(
                pageFailureBanner,
                dismissedQueueErrors,
                translationPreferences.translationMasterEnabled.changes(),
                translationPreferences.nightReadEnabled.changes(),
                ocrPendingCompletedSnapshot,
            ) { pageBanner, dismissed, masterEnabled, nightEnabled, ocrPendingCompleted ->
                FailureBannerInputs(pageBanner, dismissed, masterEnabled, nightEnabled, ocrPendingCompleted)
            },
        ) { scope, inputs ->
            val activeCompleted = inputs.ocrPendingCompleted
                ?.takeIf {
                    it.chapterId == scope.currentChapterId &&
                        it.pageLoader === scope.currentLoader &&
                        !it.pageLoader.isRecycled
                }
                ?.completedPageIndices
            ReaderFailureBannerPolicy.resolveBanner(
                currentChapterId = scope.currentChapterId,
                currentPage = scope.currentPage,
                queue = scope.queue,
                pageBanner = inputs.pageBanner,
                dismissed = inputs.dismissed,
                masterEnabled = inputs.masterEnabled,
                nightEnabled = inputs.nightEnabled,
                ocrPendingCompletedPageIndices = activeCompleted,
                visiblePageIndices = scope.visibleIndices,
            )
        }
            .distinctUntilChanged()
            .onEach { banner -> mutableState.update { it.copy(failureBanner = banner) } }
            .launchIn(viewModelScope)

        // Downloading for a requested translation is cancellable, but is not translation progress.
        // Observe each item's status as well as queue membership so ERROR immediately restores Retry.
        combine(
            state.map { it.currentChapter?.chapter?.id }.distinctUntilChanged(),
            downloadManager.queueState.flatMapLatest { queue ->
                if (queue.isEmpty()) {
                    flowOf(emptyMap<Long, Download.State>())
                } else {
                    combine(queue.map { download -> download.statusFlow.map { download.chapter.id to it } }) {
                        it.toMap()
                    }
                }
            },
            pendingTranslationIntentRevision,
        ) { chapterId, downloads, _ ->
            chapterId != null && translationManager.isPendingTranslate(chapterId) &&
                (downloads[chapterId] == Download.State.QUEUE || downloads[chapterId] == Download.State.DOWNLOADING)
        }
            .distinctUntilChanged()
            .onEach { pending -> mutableState.update { it.copy(translationDownloadPending = pending) } }
            .launchIn(viewModelScope)

        // 即時翻譯進度：把「正在讀的章 id」與翻譯佇列 [TranslationManager.queueState] 併流，
        // 找出佇列裡 chapter.id 對得上當前章的那一項 → 映成 reader 內角落小指示器的進度（QUEUE/TRANSLATING）。
        // 兩個來源任一變動都會重算（換章、佇列前進、開始/結束翻譯），找不到（沒在排隊/翻譯）→ null（不顯示）。
        combine(
            // 只關心「當前章 id」這一個維度，避免每翻一頁（state 其他欄位變）都重跑佇列比對。
            state.map { it.currentChapter?.chapter?.id }.distinctUntilChanged(),
            translationManager.queueState,
            translationManager.isTranslatePaused,
            translationManager.pausedMangas,
        ) { currentChapterId, queue, poolPaused, pausedMangas ->
            if (currentChapterId == null) return@combine null
            // 夜讀項不是翻譯：不算即時翻進度（與 MangaViewModel 章列指示器一致），否則同章排著夜讀會誤亮「翻譯中」。
            val item = queue.firstOrNull { it.chapter.id == currentChapterId && it.kind != TranslationItem.Kind.NIGHT }
                ?: return@combine null
            when (item.status) {
                // QUEUE＝排隊中（尚未開始、done/total 還沒意義）；TRANSLATING＝翻譯中、帶 done/total 進度。
                // ERROR 不顯示（reader 內只報「進行中」狀態；失敗在章節清單/佇列頁處理）。
                TranslationItem.Status.QUEUE ->
                    LiveTranslateProgress(
                        done = item.done,
                        total = item.total,
                        queued = true,
                        paused = item.isQueuePaused(poolPaused, pausedMangas),
                    )
                TranslationItem.Status.TRANSLATING ->
                    LiveTranslateProgress(done = item.done, total = item.total, queued = false)
                TranslationItem.Status.ERROR -> null
            }
        }
            .distinctUntilChanged()
            .onEach { progress -> mutableState.update { it.copy(liveTranslateProgress = progress) } }
            .launchIn(viewModelScope)

        // 引擎載入狀態 → reader 角落指示器（「引擎載入中…」）。即時翻開時 app 啟動 / 首章會背景載 ~100MB，
        // 這段時間在角落顯示載入中、讓使用者知道延遲是在掛載模型（非卡死）。建好後轉「翻譯中 X/Y」。
        translationEngineService.loading
            .onEach { loading -> mutableState.update { it.copy(engineLoading = loading) } }
            .launchIn(viewModelScope)

        // Local directories are not wrapped in TranslatingPageLoader. Refresh their actual file
        // streams as the managed queue completes pages, without routing them through Downloader.
        translationManager.donePageEvents
            .onEach { (chapterId, name) ->
                val viewerChapters = state.value.viewerChapters ?: return@onEach
                val targets = listOfNotNull(
                    viewerChapters.currChapter,
                    viewerChapters.prevChapter,
                    viewerChapters.nextChapter,
                ).filter { it.chapter.id == chapterId }
                if (targets.isEmpty()) return@onEach
                if (chapterId == viewerChapters.currChapter.chapter.id) {
                    ocrPendingLookupRevision.update { it + 1 }
                }
                for (chapter in targets) {
                    val uri = withIOContext {
                        val directory = when (val pageLoader = chapter.pageLoader) {
                            is DirectoryPageLoader -> pageLoader.file
                            is DownloadPageLoader -> if (!pageLoader.isArchive) {
                                pageLoader.looseChapterDir ?: resolveChapterDir(chapter)?.takeIf { it.isDirectory }
                            } else {
                                null
                            }
                            else -> null
                        } ?: return@withIOContext null
                        try {
                            directory.findFile(name)?.uri
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            null
                        }
                    }
                    chapter.pages.orEmpty().filter { it.uri == uri && uri != null }.forEach {
                        chapter.pageLoader?.selectedPageTranslationController()?.onStoredPageChanged(it)
                        it.clearOriginalPreview()
                        it.reload()
                    }
                }
            }
            .launchIn(viewModelScope)

        // Archives keep an open reader over the old bytes. Reopen only after the queue has finished
        // replacement/rollback (including partial success reported as ERROR), retaining page position.
        var activeLocalTranslations = emptySet<Long>()
        translationManager.queueState
            .onEach { queue ->
                val active = queue.filter {
                    it.kind != TranslationItem.Kind.NIGHT && it.status != TranslationItem.Status.ERROR
                }.mapTo(HashSet()) { it.chapter.id }
                val finished = activeLocalTranslations - active
                activeLocalTranslations = active
                val viewerChapters = state.value.viewerChapters ?: return@onEach
                val current = viewerChapters.currChapter
                if (current.chapter.id in finished) {
                    ocrPendingLookupRevision.update { it + 1 }
                    refreshChapterAfterTranslation(current)
                }
                val neighbors = listOfNotNull(viewerChapters.prevChapter, viewerChapters.nextChapter)
                    .filter { it.chapter.id in finished }
                for (neighbor in neighbors) {
                    when (val pageLoader = neighbor.pageLoader) {
                        is DownloadPageLoader -> if (pageLoader.isArchive) {
                            neighbor.resetLoader()
                            preload(neighbor)
                        } else {
                            neighbor.pages.orEmpty().forEach {
                                it.clearOriginalPreview()
                                it.reload()
                            }
                        }
                        is ArchivePageLoader -> if (manga?.isLocal() == true) {
                            neighbor.resetLoader()
                            preload(neighbor)
                        }
                        is DirectoryPageLoader -> neighbor.pages.orEmpty().forEach {
                            it.clearOriginalPreview()
                            it.reload()
                        }
                        else -> {
                            val currentManga = manga
                            if (
                                currentManga != null &&
                                neighbor.hasOnlinePages() &&
                                withIOContext {
                                    downloadManager.isChapterDownloaded(
                                        neighbor.chapter.name,
                                        neighbor.chapter.scanlator,
                                        neighbor.chapter.url,
                                        currentManga.title,
                                        currentManga.source,
                                        skipCache = true,
                                    )
                                }
                            ) {
                                neighbor.resetLoader()
                                preload(neighbor)
                            }
                        }
                    }
                }
            }
            .launchIn(viewModelScope)

        // 有效夜讀模式（總開關 AND 夜讀模式）切換 → 對 curr/prev/next 三章已載入的頁逐頁 reload()（holder 就地重 decode、
        // 保留縮放）。loader 的 stream 每次解碼都重讀開關 → 重 decode 就會換成夜讀版／原圖，不必離開章節。
        // drop(1) 跳過初始值（開 reader 時不重畫）；之後每次值真的改變才觸發。
        viewModelScope.launch {
            nightEffective.drop(1)
                .onEach { on ->
                    // Returning to day mode must not wait for an in-flight storage scan.
                    if (on) {
                        promptOnlineNight(OnlineNightPrompt.Trigger.NIGHT_ON)
                    } else {
                        reloadLoadedPages(nightEnabled = false)
                    }
                }
                .collectLatest { on ->
                    if (on) reloadLoadedPages(nightEnabled = true)
                }
        }

        observeNightTier()

        // 當前章的夜讀狀態（READY／LEGACY／NONE／UNSUPPORTED）→ 懸浮鈕的檔位可不可用、長按選單給哪個產生鈕。
        // 在 IO 掃、放進 state（不在 Composable 做 I/O）；當前章改變時重算，[openPageDialog] 時也再算一次。
        // 換章時先同步設成「還不知道」（null）：IO 掃描完成前檔位鈕不沿用上一章的狀態（否則從有夜讀版的章換到沒有的章，
        // 檔位鈕還能點；反過來點灰鈕會跳「產生夜讀版？」，而這章其實早就產生好了）。
        state.map { it.viewerChapters?.currChapter }
            .distinctUntilChanged()
            .filterNotNull()
            .onEach { currentChapter ->
                mutableState.update { it.copy(nightAvailability = null, nightOutdated = false) }
                refreshNightAvailability(currentChapter)
            }
            .launchIn(viewModelScope)

        // 當前章在夜讀佇列的進度（排隊或產生中；ERROR 不算）→ 懸浮鈕的進度環、長按選單「產生」鈕的顯示條件。
        // paused＝三層暫停任一層 hold 住（單章、這本的夜讀組、夜讀 pool）：提示改說「已暫停」，不顯示卡住的 0/0。
        combine(
            translationManager.queueState,
            state.map { it.viewerChapters?.currChapter?.chapter?.id }.distinctUntilChanged(),
            translationManager.isNightPaused,
            translationManager.pausedMangas,
        ) { queue, id, poolPaused, pausedMangas ->
            if (id == null) return@combine null
            val item = queue.firstOrNull {
                // 失敗項留佇列但不算「進行中」：讓產生鈕成為 reader 內的重試入口（enqueueNight 對 ERROR 回 QUEUE）
                it.kind == TranslationItem.Kind.NIGHT && it.chapter.id == id &&
                    it.status != TranslationItem.Status.ERROR
            } ?: return@combine null
            NightProgress(
                done = item.done,
                total = item.total,
                running = item.status == TranslationItem.Status.TRANSLATING,
                paused = item.isQueuePaused(poolPaused, pausedMangas),
            )
        }
            .distinctUntilChanged()
            .onEach { progress -> mutableState.update { it.copy(nightProgress = progress) } }
            .launchIn(viewModelScope)

        // Per-page source and proof events also run for failed/paused jobs. Filename alone
        // cannot detect regenerated bytes; loaders compare generation + filename tokens.
        var observedNightChange = NightSourceRevision.sequence
        NightSourceRevision.changes
            .onEach { change ->
                val missed = change.sequence != observedNightChange + 1
                observedNightChange = change.sequence
                val chapters = state.value.viewerChapters ?: return@onEach
                val loaded = listOfNotNull(chapters.currChapter, chapters.prevChapter, chapters.nextChapter)
                withIOContext {
                    loaded.forEach { chapter ->
                        val streams = (chapter.pageLoader as? NightPageSource)?.nightStreams ?: return@forEach
                        val pages = chapter.pages.orEmpty()
                        if (missed) {
                            // Bounded event buffer overflow: conservatively refresh at most the
                            // three loaded chapters, rather than retaining an unbounded page map.
                            try {
                                streams.refresh()
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Exception) {
                                // Best-effort refresh before reloading pages.
                            }
                            pages.forEach { it.reload() }
                        } else {
                            val changed = try {
                                streams.changedPages(change, pages)
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Exception) {
                                streams.index.invalidate()
                                pages
                            }
                            changed.forEach { it.reload() }
                        }
                    }
                }
            }
            .launchIn(viewModelScope)

        // 夜讀版剛做完的章若是 curr/prev/next 之一 → 讓那章 loader 的檔名快取失效、當前章重算狀態；夜讀模式開著就重畫
        // **那一章**已載入的頁（pager 預載的相鄰章也算，否則滑過去仍是舊圖）。整章重畫而非比檔名：重新產生後檔名不變、
        // 內容變了。用每次完成都會發的事件（同一章做第二次也要重畫）。
        translationManager.nightChapterDone
            .onEach { chapterId ->
                val chapters = state.value.viewerChapters ?: return@onEach
                val hit = listOfNotNull(chapters.currChapter, chapters.prevChapter, chapters.nextChapter)
                    .filter { it.chapter.id == chapterId }
                if (hit.isEmpty()) return@onEach
                withIOContext {
                    hit.forEach { chapter ->
                        try {
                            (chapter.pageLoader as? NightPageSource)?.nightStreams?.refresh()
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            // Best-effort refresh before availability check / reload.
                        }
                    }
                }
                if (chapters.currChapter.chapter.id == chapterId) refreshNightAvailability(chapters.currChapter)
                if (nightEffective.value) hit.flatMap { it.pages.orEmpty() }.forEach { it.reload() }
            }
            .launchIn(viewModelScope)

        if (hasValidArgs) {
            viewModelScope.launch { init() }
        }
    }

    override fun onCleared() {
        diagnosticExportJob?.cancel()
        diagnosticExportSession.clear()
        preparedDiagnosticAnchor = null
        synchronized(onlineTranslationLock) { selectedOnlinePage.value = null }
        clearOnlinePageStatus()
        activeOnlinePageLoader?.stop()
        val currentChapters = state.value.viewerChapters
        if (currentChapters != null) {
            currentChapters.unref()
            chapterToDownload?.let {
                downloadManager.addDownloadsToStartOfQueue(listOf(it))
            }
        }
    }

    /**
     * Called when the user pressed the back button and is going to leave the reader. Used to
     * trigger deletion of the downloaded chapters.
     */
    fun onActivityFinish() {
        synchronized(onlineTranslationLock) { selectedOnlinePage.value = null }
        clearOnlinePageStatus()
        activeOnlinePageLoader?.stop()
        deletePendingChapters()
    }

    /**
     * Initializes this presenter with the [mangaId] and [initialChapterId] the reader was launched
     * with. This method will fetch the manga from the database and initialize the initial chapter.
     * Failures are reported through [State.initError].
     */
    private suspend fun init() {
        withIOContext {
            try {
                val manga = getManga.await(mangaId) ?: error("Requested manga of id $mangaId not found")
                sourceManager.isInitialized.first { it }
                mutableState.update { it.copy(manga = manga) }
                if (chapterId == -1L) chapterId = initialChapterId

                val context = Injekt.get<Application>()
                val source = sourceManager.getOrStub(manga.source)
                loader = ChapterLoader(context, downloadManager, downloadProvider, manga, source)

                loadChapter(loader!!, chapterList.first { chapterId == it.chapter.id }) {
                    chapterPageIndex.takeIf { it >= 0 }
                }
            } catch (e: Throwable) {
                if (e is CancellationException || e is Error) {
                    throw e
                }
                mutableState.update { it.copy(initError = e) }
            }
        }
    }

    /**
     * Loads the given [chapter] with this [loader] and updates the currently active chapters.
     * Callers must handle errors.
     */
    private suspend fun loadChapter(
        loader: ChapterLoader,
        chapter: ReaderChapter,
        pageOnPublish: () -> Int?,
    ): ViewerChapters {
        // Own the chapter until the viewer accepts it, including cancellation on the dispatcher handoff.
        chapter.ref()
        try {
            loader.loadChapter(chapter)

            val chapterPos = chapterList.indexOf(chapter)
            val newChapters = ViewerChapters(
                chapter,
                chapterList.getOrNull(chapterPos - 1),
                chapterList.getOrNull(chapterPos + 1),
            )

            withUIContext {
                val pages = chapter.pages ?: throw CancellationException("Chapter pages were released")
                val jump = pageOnPublish()
                val previousToDownload = chapterToDownload
                if (
                    previousToDownload != null &&
                    previousToDownload.chapter.id != newChapters.currChapter.chapter.id &&
                    !previousToDownload.chapter.read
                ) {
                    downloadManager.addDownloadsToStartOfQueue(listOf(previousToDownload))
                }
                chapterToDownload = cancelQueuedDownloads(newChapters.currChapter)
                val outgoing = getCurrentChapter()
                if (outgoing != null && outgoing !== chapter && chapterReadStartTime != null) {
                    updateHistory()
                    restartReadTimer()
                }
                chapter.requestedPage = (jump ?: chapter.requestedPage).coerceIn(0, pages.lastIndex)
                pendingChapterJump = jump?.let { newChapters to pages[chapter.requestedPage] }
                chapterId = chapter.chapter.id!!
                chapterPageIndex = chapter.requestedPage
                newChapters.ref()
                visibleBannerPageIndices.value = emptySet()
                val previous = mutableState.getAndUpdate {
                    it.copy(
                        viewerChapters = newChapters,
                        currentPage = chapterPageIndex + 1,
                        bookmarked = newChapters.currChapter.chapter.bookmark,
                    )
                }
                previous.viewerChapters?.unref()
            }
            return newChapters
        } finally {
            chapter.unref()
        }
    }

    /**
     * Called when the user changed to the given [chapter] when changing pages from the viewer.
     * It's used only to set this chapter as active.
     */
    private fun loadNewChapter(chapter: ReaderChapter, version: Long) {
        val loader = loader ?: return

        viewModelScope.launchIO {
            logcat { "Loading ${chapter.chapter.url}" }

            try {
                loadChapter(loader, chapter) {
                    if (version != chapterNavigationVersion || getCurrentChapter() === chapter) {
                        throw CancellationException("Visible chapter changed")
                    }
                    null
                }
            } catch (e: Throwable) {
                if (e is CancellationException || e is Error) {
                    throw e
                }
                logcat(LogPriority.ERROR, e)
            }
        }
    }

    /** Activate whole-chapter work only for stored loaders; HTTP work is selected-page-only. */
    private suspend fun onCurrentChapterActivated(chapter: ReaderChapter) {
        val pageLoader = chapter.pageLoader
        if (pageLoader is OnlineTranslatedPageLoader ||
            (pageLoader is DownloadPageLoader && getSource() != null)
        ) {
            return
        }
        if (pageLoader is TranslatingPageLoader) {
            // 已下載 + 已包裝：整章插隊排入翻譯佇列（冪等；loader 內 enqueued 旗標去重）。
            synchronized(onlineTranslationLock) {
                if (chapter.chapter.id !in stoppedTranslationChapters) pageLoader.onActivated()
            }
            // 跨章預取：背景先翻下一章（已下載 + 合格 + 未翻），等使用者翻過去時已（部分）翻好＝體感即時。
            prefetchNextChapters(chapter)
            return
        }
        // Local Directory/Archive chapters retain their managed whole-chapter path.
        maybeTriggerOnlineLiveTranslate(chapter)
    }

    private data class OnlinePagePlan(
        val selection: OnlinePageSelection?,
        val masterEnabled: Boolean,
        val liveEnabled: Boolean,
        val currentChapter: ReaderChapter?,
        val wholeChapterBusy: Boolean,
    )

    /** Only the selected online page may start inference; image prefetch never reaches this flow. */
    private fun observeOnlinePageTranslation() {
        viewModelScope.launchIO {
            var deliveredManualVersion = 0L
            try {
                combine(
                    selectedOnlinePage,
                    translationPreferences.translationMasterEnabled.changes(),
                    translationPreferences.liveTranslate.changes(),
                    state.map {
                        it.currentChapter to (it.translationDownloadPending || it.liveTranslateProgress != null)
                    }.distinctUntilChanged(),
                ) { selection, master, live, chapter ->
                    OnlinePagePlan(selection, master, live, chapter.first, chapter.second)
                }.collectLatest { plan ->
                    val selection = plan.selection
                    if (!plan.masterEnabled && selection != null && selection.retryVersion > 0L) {
                        // Turning translation back on must not replay a previous manual action.
                        selectedOnlinePage.compareAndSet(selection, selection.copy(retryVersion = 0L))
                        return@collectLatest
                    }
                    val page = selection?.page
                    val online = page?.takeIf {
                        it.chapter === plan.currentChapter || selection.retryVersion > 0L
                    }
                        ?.chapter?.pageLoader?.selectedPageTranslationController()
                    if (activeOnlinePageLoader !== online) {
                        // A non-cooperative native call must drain before a different chapter's
                        // loader can start. Cancelling a selection cannot skip this ownership handoff.
                        withContext(NonCancellable) { activeOnlinePageLoader?.stopAndJoin() }
                        onlinePageProgressJob?.cancel()
                        activeOnlinePageLoader = online
                        activeOnlinePageChapter = page?.chapter.takeIf { online != null }
                        clearOnlinePageStatus()
                        if (online != null) observeOnlinePageProgress(online)
                    }
                    if (online == null) return@collectLatest
                    if (!plan.masterEnabled) {
                        mutableState.update { it.copy(onlinePagePartial = false) }
                    }

                    val chapterId = page.chapter.chapter.id
                    val manuallyRequested = selection.retryVersion > 0L
                    val stopped = synchronized(onlineTranslationLock) {
                        chapterId != null &&
                            (chapterId in stoppedTranslationChapters || (chapterId to page.index) in stoppedOnlinePages)
                    }
                    val automaticallyAllowed = if (
                        plan.masterEnabled && plan.liveEnabled && !plan.wholeChapterBusy && !stopped
                    ) {
                        try {
                            loader?.engineReady() == true && loader?.autoTranslateAllowed() == true
                        } catch (error: Exception) {
                            if (error is CancellationException) throw error
                            logcat(LogPriority.WARN, error) { "Checking selected-page translation eligibility failed" }
                            false
                        }
                    } else {
                        false
                    }
                    val translate = plan.masterEnabled && (manuallyRequested || automaticallyAllowed)
                    val retry = manuallyRequested && selection.retryVersion != deliveredManualVersion
                    if (translate && manuallyRequested) {
                        val context = Injekt.get<Application>()
                        if (TranslationEngineConfig.isProviderBaseMissing(translationPreferences)) {
                            online.select(page, translate = false, retryVersion = selection.retryVersion)
                            if (retry) {
                                deliveredManualVersion = selection.retryVersion
                                val currentLoader = page.chapter.pageLoader
                                withUIContext {
                                    setPageFailureBannerIfCurrent(
                                        page = page,
                                        loader = currentLoader,
                                        banner = ReaderFailureBanner(
                                            failureCode = TranslationFailureCode.PROVIDER_CONFIGURATION,
                                            retryTarget = RetryTarget.SinglePageTranslate(page, currentLoader),
                                        ),
                                    )
                                }
                                eventChannel.send(
                                    Event.TranslatePageResult(false, TranslationFailureCode.PROVIDER_CONFIGURATION),
                                )
                            }
                            return@collectLatest
                        }
                        if (!translationEngineService.ensureModelsResolvable(context)) {
                            online.select(page, translate = false, retryVersion = selection.retryVersion)
                            if (retry) {
                                deliveredManualVersion = selection.retryVersion
                                eventChannel.send(
                                    Event.TranslateModelsUnavailable(TranslationEngineConfig.modelsOutdated(context)),
                                )
                            }
                            return@collectLatest
                        }
                    }
                    val explicitRetry = retry && translate
                    if (explicitRetry) {
                        deliveredManualVersion = selection.retryVersion
                        withUIContext {
                            if (selectedOnlinePage.value?.page === page) {
                                pageFailureBanner.value = null
                            }
                        }
                    }
                    online.select(
                        page,
                        translate = translate,
                        explicitRetry = explicitRetry,
                        retryVersion = selection.retryVersion,
                    )
                    if (explicitRetry) {
                        eventChannel.send(Event.TranslatePageStarted)
                    }
                }
            } finally {
                withContext(NonCancellable) { activeOnlinePageLoader?.stopAndJoin() }
                onlinePageProgressJob?.cancel()
                activeOnlinePageLoader = null
                activeOnlinePageChapter = null
                clearOnlinePageStatus()
            }
        }
    }

    private fun observeOnlinePageProgress(online: SelectedPageTranslationController) {
        onlinePageProgressJob = online.progress.onEach { progress ->
            // A cancelled old observer must not clear a new loader's current progress.
            if (activeOnlinePageLoader !== online) return@onEach
            val selection = selectedOnlinePage.value
            if (progress == null || selection == null) {
                clearOnlinePageStatus()
                return@onEach
            }
            // A delayed old terminal must neither announce a new retry nor clear its progress.
            if (!progress.matchesSelection(
                    selection.page,
                    selection.retryVersion,
                    online.owner,
                    activeOnlinePageChapter,
                    getCurrentChapter(),
                )
            ) {
                return@onEach
            }
            val chapterId = progress.page.chapter.chapter.id
            val pageStopped = synchronized(onlineTranslationLock) {
                chapterId != null &&
                    (chapterId in stoppedTranslationChapters || (chapterId to progress.pageIndex) in stoppedOnlinePages)
            }
            val active = progress.stage == OnlineTranslatedPageLoader.Stage.WAITING_IMAGE ||
                progress.stage == OnlineTranslatedPageLoader.Stage.CAPTURING ||
                progress.stage == OnlineTranslatedPageLoader.Stage.TRANSLATING
            mutableState.update {
                it.copy(
                    onlinePageIndex = progress.pageIndex.takeIf { active },
                    onlinePagePartial = translationPreferences.translationMasterEnabled.get() &&
                        (
                            (progress.stage == OnlineTranslatedPageLoader.Stage.STORED_PARTIAL && !pageStopped) ||
                                (
                                    progress.stage == OnlineTranslatedPageLoader.Stage.FINISHED &&
                                        progress.result == PageTranslator.SinglePageResult.PARTIAL
                                    )
                            ),
                    onlinePageProgress = if (active) {
                        LiveTranslateProgress(
                            done = 0,
                            total = 1,
                            queued = progress.stage != OnlineTranslatedPageLoader.Stage.TRANSLATING,
                        )
                    } else {
                        null
                    },
                )
            }
            if (online is StoredPageTranslationController &&
                progress.stage == OnlineTranslatedPageLoader.Stage.FINISHED &&
                (
                    progress.result == PageTranslator.SinglePageResult.TRANSLATED ||
                        progress.result == PageTranslator.SinglePageResult.PARTIAL ||
                        progress.result == PageTranslator.SinglePageResult.SKIPPED
                    )
            ) {
                manga?.id?.let { Injekt.get<eu.kanade.tachiyomi.data.translation.TranslationCache>().invalidate(it) }
                ocrPendingLookupRevision.update { it + 1 }
            }
            if (ReaderFailureBannerPolicy.shouldClearPageBannerOnOnlineProgress(progress.stage, progress.result)) {
                pageFailureBanner.value = null
            }
            if (progress.stage == OnlineTranslatedPageLoader.Stage.FAILED ||
                (progress.stage == OnlineTranslatedPageLoader.Stage.FINISHED && selection.retryVersion > 0L)
            ) {
                val event = when (progress.result) {
                    PageTranslator.SinglePageResult.TRANSLATED -> {
                        pageFailureBanner.value = null
                        Event.TranslatePageResult(true)
                    }
                    PageTranslator.SinglePageResult.PARTIAL -> {
                        pageFailureBanner.value = null
                        Event.TranslatePagePartial
                    }
                    PageTranslator.SinglePageResult.SKIPPED -> {
                        pageFailureBanner.value = null
                        Event.TranslatePageSkipped(progress.skipReason)
                    }
                    PageTranslator.SinglePageResult.NO_ORIGINAL -> Event.TranslatePageNoOriginal
                    PageTranslator.SinglePageResult.SOURCE_AMBIGUOUS -> Event.TranslatePageSourceAmbiguous
                    PageTranslator.SinglePageResult.TOO_LARGE -> Event.TranslatePageTooLarge
                    else -> {
                        val code = progress.failureCode ?: TranslationFailureCode.UNKNOWN
                        val currentLoader = selection.page.chapter.pageLoader
                        setPageFailureBannerIfCurrent(
                            page = selection.page,
                            loader = currentLoader,
                            banner = ReaderFailureBanner(
                                failureCode = code,
                                failureHttpCode = progress.failureHttpCode,
                                retryTarget = RetryTarget.SinglePageTranslate(selection.page, currentLoader),
                            ),
                        )
                        Event.TranslatePageResult(false, progress.failureCode, progress.failureHttpCode)
                    }
                }
                eventChannel.send(event)
            }
        }.launchIn(viewModelScope)
    }

    private fun clearOnlinePageStatus() {
        mutableState.update {
            it.copy(onlinePageProgress = null, onlinePageIndex = null, onlinePagePartial = false)
        }
    }

    /**
     * 跨章預取（即時翻譯的「體感即時」真解）：讀某 live 章時，背景把**下一章**也排入翻譯佇列（不插隊、不搶當前章），
     * 翻到下一章時已（部分）翻好、page-level resume 接續。
     *
     * 章內預取早已有（[TranslatingPageLoader.onActivated] 把整章一次排入 → 讀第 1 頁時 2..N 已在翻）；這裡補的是跨「章」。
     * 跨頁併發（多頁同時推論）刻意不做：CPU 已到頂、多頁併發不加速（見 CLAUDE.md §8）。
     *
     * 範圍：只預取**已下載**的下一章（不在此自動下載未下載章——尊重資料/電量；未下載章仍由原路徑在讀到時處理）。
     * gate 與即時翻一致（開關 + 引擎就緒 + 來源/分類），且跳過已整章翻好的章。深度＝下 1 章（保守、夠用）。
     */
    private suspend fun prefetchNextChapters(current: ReaderChapter) = withIOContext {
        val manga = manga ?: return@withIOContext
        val loader = loader ?: return@withIOContext
        if (!translationPreferences.translationMasterEnabled.get()) return@withIOContext
        if (!translationPreferences.liveTranslate.get()) return@withIOContext
        if (!loader.engineReady()) return@withIOContext
        if (!loader.autoTranslateAllowed()) return@withIOContext
        val currentId = current.chapter.id ?: return@withIOContext
        val nextChapters = getNextChapters.await(manga.id, currentId, onlyUnread = false)
            .filter { it.id != currentId } // await 回傳含當前章起 → 去掉自己
            .take(1) // 預取深度＝下 1 章
        for (next in nextChapters) {
            if (translationManager.isTranslated(manga, next)) continue // 已整章翻好 → 不重排
            val downloaded = downloadManager.isChapterDownloaded(
                next.name,
                next.scanlator,
                next.url,
                manga.title,
                manga.source,
                skipCache = true,
            )
            if (downloaded) {
                // 背景翻（非 atFront）：當前章已被 onActivated 插隊到最前、優先翻完，下一章接著翻。即時翻預取用即時去字法（預設 AI 去字）。
                translationManager.translate(
                    manga,
                    listOf(next),
                    method = translationManager.liveInpaintMethod(),
                )
            }
        }
    }

    /**
     * Automatic translation for native local loaders. Directory/Archive chapters enqueue directly.
     * HTTP pages use the separate selected-page flow. Both share master/live/source/category gates and the
     * per-session activation latch; explicit Stop invalidates an activation waiting on those gates.
     */
    private suspend fun maybeTriggerOnlineLiveTranslate(chapter: ReaderChapter) {
        val manga = manga ?: return
        val loader = loader ?: return
        val chapterId = chapter.chapter.id ?: return
        val source = sourceManager.getOrStub(manga.source)
        if (source is LocalSource) {
            // Older versions incorrectly persisted local chapters as pending HTTP downloads.
            // Clear that impossible state even if automatic translation is now disabled.
            synchronized(onlineTranslationLock) {
                if (translationManager.isPendingTranslate(chapterId)) {
                    translationManager.clearPending(chapterId)
                    pendingTranslationIntentRevision.update { it + 1 }
                }
            }
        } else {
            // Online pages are selected individually. Opening an HTTP chapter must never mark
            // or enqueue the complete chapter in DownloadManager.
            return
        }
        val domainChapter = chapter.chapter.toDomainChapter() ?: return
        // gate：即時翻開關 + 引擎就緒（key+模型，**不含**「下載時翻譯」開關）+ 分類（與已下載路徑 shouldTranslateLive 同一份語義）。
        // ★ 用 loader.engineReady() 而非 translationManager.isReady()——後者含 translationEnabled，
        //   「只開即時翻、沒開下載時翻」的使用者會被它擋掉（線上顯示「未啟動」即此 bug）。
        // Keep all disk/SAF/DB checks strictly off Dispatchers.Main and outside synchronized(onlineTranslationLock).
        ReaderChapterTranslationActivation.runGuardedByStopVersion(
            lock = onlineTranslationLock,
            readStopVersionLocked = {
                if (chapterId in stoppedTranslationChapters || chapterId in onlineTriggeredChapterIds) {
                    null
                } else {
                    translationStopVersions[chapterId] ?: 0L
                }
            },
            evaluateOffMain = {
                if (!translationPreferences.translationMasterEnabled.get()) return@runGuardedByStopVersion false
                if (!translationPreferences.liveTranslate.get()) return@runGuardedByStopVersion false
                if (!loader.engineReady()) return@runGuardedByStopVersion false
                if (!loader.autoTranslateAllowed()) return@runGuardedByStopVersion false
                if (translationManager.isTranslated(manga, domainChapter)) return@runGuardedByStopVersion false
                val format = try {
                    source.getFormat(chapter.chapter, manga.url)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Error) {
                    throw e
                } catch (_: Exception) {
                    null
                }
                format is Format.Directory || format is Format.Archive
            },
            commitLocked = {
                if (getCurrentChapter()?.chapter?.id == chapterId &&
                    translationPreferences.translationMasterEnabled.get() &&
                    translationPreferences.liveTranslate.get() &&
                    onlineTriggeredChapterIds.add(chapterId)
                ) {
                    translationManager.translate(
                        manga,
                        listOf(domainChapter),
                        atFront = true,
                        method = translationManager.liveInpaintMethod(),
                    )
                }
            },
        )
    }

    /** Explicit whole-chapter request only: download, await publication, then reload stored pages. */
    private fun triggerOnlineLiveTranslate(chapter: ReaderChapter, explicitRetry: Boolean = false) {
        val manga = manga ?: return
        if (sourceManager.getOrStub(manga.source) !is HttpSource) return
        val domainChapter = chapter.chapter.toDomainChapter() ?: return
        synchronized(onlineTranslationLock) {
            if (explicitRetry) stoppedTranslationChapters.remove(domainChapter.id)
            if (domainChapter.id in stoppedTranslationChapters) return
            translationManager.markForTranslate(domainChapter.id)
            pendingTranslationIntentRevision.update { it + 1 }
            if (explicitRetry) {
                downloadManager.downloadChapterForReader(manga, domainChapter)
            } else {
                downloadManager.downloadChapters(manga, listOf(domainChapter))
            }
            if (onlineTranslationPolls[domainChapter.id]?.isActive == true) return
            val job = viewModelScope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
                awaitDownloadThenReload(chapter, "Online translation")
            }
            onlineTranslationPolls[domainChapter.id] = job
            job.invokeOnCompletion {
                synchronized(onlineTranslationLock) {
                    if (onlineTranslationPolls[domainChapter.id] ===
                        job
                    ) {
                        onlineTranslationPolls.remove(domainChapter.id)
                    }
                }
            }
            job.start()
        }
    }

    private suspend fun refreshChapterAfterTranslation(current: ReaderChapter) = downloadedChapterRefresh.withLock {
        if (getCurrentChapter() !== current) return@withLock
        when (val pageLoader = current.pageLoader) {
            is DownloadPageLoader -> if (pageLoader.isArchive) {
                withIOContext { reloadCurrentChapterPreservingPage(current) }
            } else {
                current.pages.orEmpty().forEach { page ->
                    pageLoader.selectedPageTranslationController()?.onStoredPageChanged(page)
                    page.clearOriginalPreview()
                    page.reload()
                }
            }
            is TranslatingPageLoader -> current.pages.orEmpty().forEach { page ->
                page.clearOriginalPreview()
                page.reload()
            }
            is ArchivePageLoader -> if (manga?.isLocal() == true) {
                withIOContext { reloadCurrentChapterPreservingPage(current) }
            }
            is DirectoryPageLoader -> current.pages.orEmpty().forEach {
                it.clearOriginalPreview()
                it.reload()
            }
            else -> {
                val currentManga = manga
                if (
                    currentManga != null &&
                    current.hasOnlinePages() &&
                    withIOContext {
                        downloadManager.isChapterDownloaded(
                            current.chapter.name,
                            current.chapter.scanlator,
                            current.chapter.url,
                            currentManga.title,
                            currentManga.source,
                            skipCache = true,
                        )
                    }
                ) {
                    withIOContext { reloadCurrentChapterPreservingPage(current) }
                }
            }
        }
    }

    private suspend fun openDownloadedChapter(chapter: ReaderChapter) = downloadedChapterRefresh.withLock {
        if (getCurrentChapter() !== chapter) return@withLock
        if (chapter.hasOnlinePages()) {
            reloadCurrentChapterPreservingPage(chapter)
        } else {
            refreshNightAvailability(chapter)
        }
    }

    /** Switch the open reader to a readable published download, independently of translation or night rendering. */
    private suspend fun awaitDownloadThenReload(chapter: ReaderChapter, what: String) {
        val manga = manga ?: return
        val source = sourceManager.getOrStub(manga.source)
        var waited = 0L
        while (true) {
            val stillCurrent = getCurrentChapter()?.chapter?.id == chapter.chapter.id
            val download = if (stillCurrent) {
                downloadProvider.findReadableDownloadedChapterDir(
                    chapter.chapter.name,
                    chapter.chapter.scanlator,
                    chapter.chapter.url,
                    manga.title,
                    source,
                )
            } else {
                null
            }
            when (
                OnlineDownloadPoll.step(
                    stillCurrent = stillCurrent,
                    downloadFound = download != null,
                    timedOut = waited >= ONLINE_DOWNLOAD_TIMEOUT_MS,
                )
            ) {
                OnlineDownloadPoll.Step.WAIT -> {
                    delay(ONLINE_DOWNLOAD_POLL_MS)
                    waited += ONLINE_DOWNLOAD_POLL_MS
                }
                OnlineDownloadPoll.Step.RELOAD -> {
                    openDownloadedChapter(chapter)
                    return
                }
                OnlineDownloadPoll.Step.LEFT -> {
                    logcat { "$what：使用者已離開此章，停止等待重載（下載與排入的工作在背景照做）" }
                    return
                }
                OnlineDownloadPoll.Step.TIMEOUT -> {
                    logcat(LogPriority.WARN) { "$what：等下載完成逾時，維持線上原圖（工作仍可能在背景完成）" }
                    return
                }
            }
        }
    }

    /**
     * 重載**當前章**並保留閱讀位置（線上下載完成後轉入已下載路徑用；復用 reader 既有的章節重載樣式）。
     *
     * 做法：
     *  1. 記下目前章節的 [ReaderChapter.requestedPage]，由 [onPageSelected] 更新。
     *  2. **回收並重置** curr/prev/next 三個 [ReaderChapter] 的 loader（recycle + pageLoader=null + state=Wait）
     *     → 讓 [ChapterLoader.getPageLoader] 重跑：當前章現已下載 → 重新包成 [TranslatingPageLoader]。
     *  3. 把當前章的 [ReaderChapter.requestedPage] 設成記下的頁 → viewer `setChapters` 會定位回該頁
     *     （見 PagerViewer.setChaptersInternal 的 `moveToPage(requestedPage)`）。
     *  4. [loadChapter] 重載當前章（重建 viewerChapters）+ 送 [Event.ReloadViewerChapters] 讓 viewer 重套章節。
     *
     * 已在背景（viewModelScope.launchIO）呼叫。失敗只記 log、維持原狀（線上原圖仍可讀，§11 不變式）。
     */
    private suspend fun reloadCurrentChapterPreservingPage(currChapter: ReaderChapter) {
        val loader = loader ?: return

        try {
            val activeController = withUIContext {
                currChapter.takeIf { state.value.viewerChapters?.currChapter === it }
                    ?.pageLoader
                    ?.selectedPageTranslationController()
            }
            if (activeController != null) {
                withContext(NonCancellable) { activeController.stopAndJoin() }
            }
            val (version, targetPage) = withUIContext {
                val chapters = state.value.viewerChapters
                if (chapters == null || chapters.currChapter !== currChapter) {
                    return@withUIContext null
                }
                pageFailureBanner.value = null
                val index = currChapter.requestedPage
                listOfNotNull(chapters.currChapter, chapters.prevChapter, chapters.nextChapter)
                    .forEach { it.resetLoader() }
                chapterNavigationVersion to index
            } ?: return
            loadChapter(loader, currChapter) {
                if (version != chapterNavigationVersion || getCurrentChapter() !== currChapter) {
                    throw CancellationException("Reader left the chapter")
                }
                targetPage
            }
            eventChannel.send(Event.ReloadViewerChapters)

            // 重載後當前章已下載 → 已重新包成 TranslatingPageLoader。**必須在此直接啟動**：
            // currChapter 仍是同一個 ReaderChapter 物件，init 的 currChapter flow 經 distinctUntilChanged 會視為「未變」
            // 而不重發 → 不會自動再呼 onCurrentChapterActivated。故在這裡顯式 onActivated() 把整章排入翻譯佇列。
            synchronized(onlineTranslationLock) {
                if (currChapter.chapter.id !in stoppedTranslationChapters) {
                    (currChapter.pageLoader as? TranslatingPageLoader)?.onActivated()
                }
            }
            // 夜讀狀態同理要自己重算（線上章是「不支援」，重載後是鬆散資料夾章：懸浮鈕與長按選單才會給夜讀的選項）
            refreshNightAvailability(currChapter)
            logcat { "線上即時翻：已重載當前章進已下載路徑（保留第 $targetPage 頁）" }
        } catch (e: Throwable) {
            if (e is Error) throw e
            if (e is CancellationException) {
                currentCoroutineContext().ensureActive()
                return
            }
            logcat(LogPriority.ERROR, e) { "線上即時翻：重載當前章失敗，維持原狀" }
        }
    }

    /**
     * Called when the user is going to load the prev/next chapter through the toolbar buttons.
     */
    private suspend fun loadAdjacent(chapter: ReaderChapter, firstPage: Boolean): Unit = withContext(
        Dispatchers.Main.immediate,
    ) {
        val loader = loader ?: return@withContext
        val version = ++chapterNavigationVersion
        adjacentRequest = version

        logcat { "Loading adjacent ${chapter.chapter.url}" }

        mutableState.update { it.copy(isLoadingAdjacentChapter = true) }
        try {
            withIOContext {
                loadChapter(loader, chapter) {
                    if (version != chapterNavigationVersion) throw CancellationException("Chapter navigation changed")
                    if (firstPage) 0 else chapter.requestedPage
                }
            }
        } catch (e: Throwable) {
            if (e is CancellationException || e is Error) {
                throw e
            }
            logcat(LogPriority.ERROR, e)
            if (version == chapterNavigationVersion) eventChannel.send(Event.ChapterLoadFailed(e))
        } finally {
            if (adjacentRequest == version) {
                adjacentRequest = null
                mutableState.update { it.copy(isLoadingAdjacentChapter = false) }
            }
        }
    }

    internal fun takeChapterJump(chapters: ViewerChapters): ReaderPage? {
        val (owner, page) = pendingChapterJump ?: return null
        if (owner.currChapter !== chapters.currChapter || owner.currChapter !== getCurrentChapter()) return null
        pendingChapterJump = null
        return page
    }

    /**
     * Called when the viewers decide it's a good time to preload a [chapter] and improve the UX so
     * that the user doesn't have to wait too long to continue reading.
     */
    suspend fun preload(chapter: ReaderChapter) {
        if (chapter.state != ReaderChapter.State.Wait && chapter.state !is ReaderChapter.State.Error) {
            return
        }

        val loader = loader ?: return
        try {
            logcat { "Preloading ${chapter.chapter.url}" }
            loader.loadChapter(chapter, requireReference = true)
        } catch (e: Throwable) {
            if (e is CancellationException || e is Error) {
                throw e
            }
            return
        }
        eventChannel.send(Event.ReloadViewerChapters)
    }

    fun onViewerLoaded(viewer: Viewer?) {
        mutableState.update {
            it.copy(viewer = viewer)
        }
    }

    /**
     * Called every time a page changes on the reader. Used to mark the flag of chapters being
     * read, update tracking services, enqueue downloaded chapter deletion, and updating the active chapter if this
     * [page]'s chapter is different from the currently active.
     */
    fun onPageSelected(
        page: ReaderPage,
        visible: List<ReaderPage>? = listOf(page),
        allowComplete: Boolean = true,
    ) {
        // Rebinding the adapter can report its old selection before it applies an explicit jump.
        if (pendingChapterJump != null) return
        val actualPage = (page as? InsertPage)?.parent ?: page
        val selectedChapter = actualPage.chapter
        val pages = selectedChapter.pages ?: return
        if (pages.getOrNull(actualPage.index) !== actualPage) return
        val previousPage = readerSelectedPage
        val previousActualPage = previousPage?.sourcePage
        val changedChapter = previousPage?.chapter !== selectedChapter
        if (changedChapter && previousPage != null &&
            (adjacentRequest == null || selectedChapter !== getCurrentChapter())
        ) {
            chapterNavigationVersion++
        }
        if (previousActualPage !== actualPage) {
            pageFailureBanner.value = null
        }
        if (previousPage !== page) {
            originalPreviewJob?.cancel()
            if (state.value.dialog is Dialog.ReRenderMethod) closeDialog()
            readerSelectedPage = page
            readerSelectionVersion++
        }
        // 夜讀換檔位的「這頁沒差異」提示看的是畫面上看得到的頁（分割頁的半頁＝parent 那個檔）
        visibleNightPages = visible?.map { (it as? InsertPage)?.parent ?: it }
        if (selectedChapter === getCurrentChapter()) {
            val visibleForBanner = visible
                ?.asSequence()
                ?.map { it.sourcePage }
                ?.filter { it.chapter === selectedChapter }
                ?.mapTo(LinkedHashSet()) { it.index }
                ?.takeIf { it.isNotEmpty() }
                ?: setOf(actualPage.index)
            visibleBannerPageIndices.value = visibleForBanner
        }

        val onlinePage = actualPage.takeIf { it.chapter.pageLoader?.selectedPageTranslationController() != null }
        // Split halves and repeated callbacks retain the same selection/manual request.
        synchronized(onlineTranslationLock) {
            if (selectedOnlinePage.value?.page !== onlinePage) {
                // A previous native call can take time to drain; its indicator belongs to the old page.
                clearOnlinePageStatus()
                selectedOnlinePage.value = onlinePage?.let { OnlinePageSelection(it) }
            }
        }

        // Both halves share progress, including when reading backward lands on the second half first.
        if (page is InsertPage || previousPage is InsertPage) {
            val previousOriginal = (previousPage as? InsertPage)?.parent ?: previousPage
            if (previousOriginal === actualPage) {
                if (allowComplete && actualPage.index == pages.lastIndex && !selectedChapter.chapter.read) {
                    persistReadingProgress {
                        updateChapterProgress(selectedChapter, actualPage, pages.lastIndex, allowComplete = true)
                    }
                }
                return
            }
        }

        // 即時翻譯：頁剛變成當前頁 → 若已翻好就補換譯圖（修「預載的相鄰頁在 off-screen 翻好、變當前頁卻卡原圖」）。
        (selectedChapter.pageLoader as? TranslatingPageLoader)?.refreshSelected(actualPage)
        selectedChapter.requestedPage = actualPage.index
        chapterId = selectedChapter.chapter.id!!
        chapterPageIndex = actualPage.index
        mutableState.update { it.copy(currentPage = actualPage.number) }
        persistReadingProgress { updateChapterProgress(selectedChapter, actualPage, pages.lastIndex, allowComplete) }

        if (selectedChapter !== getCurrentChapter()) {
            logcat { "Setting ${selectedChapter.chapter.url} as active" }
            loadNewChapter(selectedChapter, chapterNavigationVersion)
        }

        val inDownloadRange = actualPage.number.toDouble() / pages.size > 0.25
        if (inDownloadRange) {
            downloadNextChapters()
        }

        eventChannel.trySend(Event.PageChanged)
    }

    private fun downloadNextChapters() {
        if (downloadAheadAmount == 0) return
        val manga = manga ?: return

        // Only download ahead if current + next chapter is already downloaded too to avoid jank
        if (getCurrentChapter()?.pageLoader !is DownloadPageLoader) return
        val nextChapter = state.value.viewerChapters?.nextChapter?.chapter ?: return

        viewModelScope.launchIO {
            val isNextChapterDownloaded = downloadManager.isChapterDownloaded(
                nextChapter.name,
                nextChapter.scanlator,
                nextChapter.url,
                manga.title,
                manga.source,
            )
            if (!isNextChapterDownloaded) return@launchIO

            val chaptersToDownload = getNextChapters.await(manga.id, nextChapter.id!!).run {
                if (readerPreferences.skipDupe.get()) {
                    removeDuplicates(nextChapter.toDomainChapter()!!)
                } else {
                    this
                }
            }.take(downloadAheadAmount)

            downloadManager.downloadChapters(
                manga,
                chaptersToDownload,
            )
        }
    }

    /**
     * Removes [currentChapter] from download queue
     * if setting is enabled and [currentChapter] is queued for download
     */
    private fun cancelQueuedDownloads(currentChapter: ReaderChapter): Download? {
        val id = currentChapter.chapter.id ?: return null
        if (translationManager.isPendingTranslate(id) || translationManager.isPendingNight(id)) return null
        return downloadManager.getQueuedDownloadOrNull(id)?.also {
            downloadManager.cancelQueuedDownloads(listOf(it))
        }
    }

    /**
     * Determines if deleting option is enabled and nth to last chapter actually exists.
     * If both conditions are satisfied enqueues chapter for delete
     * @param currentChapter current chapter, which is going to be marked as read.
     */
    private fun deleteChapterIfNeeded(currentChapter: ReaderChapter) {
        val removeAfterReadSlots = downloadPreferences.removeAfterReadSlots.get()
        if (removeAfterReadSlots == -1) return

        // Determine which chapter should be deleted and enqueue
        val currentChapterPosition = chapterList.indexOf(currentChapter)
        val chapterToDelete = chapterList.getOrNull(currentChapterPosition - removeAfterReadSlots)

        // If chapter is completely read, no need to download it
        chapterToDownload = null

        if (chapterToDelete != null) {
            enqueueDeleteReadChapters(chapterToDelete)
        }
    }

    fun onPageConfirmedUnsplit(page: ReaderPage) {
        if (pendingChapterJump != null) return
        if (page is InsertPage || readerSelectedPage !== page) return
        val selectedChapter = page.chapter
        val pages = selectedChapter.pages ?: return
        if (pages.getOrNull(page.index) !== page) return
        if (page.index == pages.lastIndex && !selectedChapter.chapter.read) {
            persistReadingProgress {
                updateChapterProgress(selectedChapter, page, pages.lastIndex, allowComplete = true)
            }
        }
    }

    /**
     * Saves the chapter progress (last read page and whether it's read)
     * if incognito mode isn't on.
     */
    private suspend fun updateChapterProgress(
        readerChapter: ReaderChapter,
        page: Page,
        lastPageIndex: Int,
        allowComplete: Boolean = true,
    ) {
        val pageIndex = page.index

        if (!incognitoMode && page.status !is Page.State.Error) {
            readerChapter.chapter.last_page_read = pageIndex

            if (allowComplete && lastPageIndex == pageIndex) {
                updateChapterProgressOnComplete(readerChapter)
            }

            updateChapter.await(
                ChapterUpdate(
                    id = readerChapter.chapter.id!!,
                    read = readerChapter.chapter.read,
                    lastPageRead = readerChapter.chapter.last_page_read.toLong(),
                ),
            )
        }
    }

    private suspend fun updateChapterProgressOnComplete(readerChapter: ReaderChapter) {
        readerChapter.chapter.read = true
        updateTrackChapterRead(readerChapter)
        deleteChapterIfNeeded(readerChapter)

        val markDuplicateAsRead = libraryPreferences.markDuplicateReadChapterAsRead.get()
            .contains(LibraryPreferences.MARK_DUPLICATE_CHAPTER_READ_EXISTING)
        if (!markDuplicateAsRead) return

        val duplicateUnreadChapters = unfilteredChapterList
            .mapNotNull { chapter ->
                if (
                    !chapter.read &&
                    chapter.isRecognizedNumber &&
                    chapter.chapterNumber.toFloat() == readerChapter.chapter.chapter_number
                ) {
                    ChapterUpdate(id = chapter.id, read = true)
                } else {
                    null
                }
            }
        updateChapter.awaitAll(duplicateUnreadChapters)
    }

    fun restartReadTimer() {
        chapterReadStartTime = Clock.System.now().toEpochMilliseconds()
    }

    /**
     * Saves the chapter last read history if incognito mode isn't on.
     */
    fun updateHistory() {
        val startedAt = chapterReadStartTime ?: return
        chapterReadStartTime = null
        val readerChapter = getCurrentChapter()
        if (readerChapter == null) {
            // Yakuyomi 診斷（#9 已讀翻譯章不進歷史）：currentChapter 為 null → 不寫歷史。
            logcat { "Yakuyomi/history: skip — currentChapter is null" }
            return
        }
        if (incognitoMode) {
            logcat { "Yakuyomi/history: skip — incognito" }
            return
        }

        val chapterId = readerChapter.chapter.id!!
        val endTime = Date()
        val history = HistoryUpdate(chapterId, endTime, endTime.time - startedAt)
        persistReadingProgress { upsertHistory.await(history) }
    }

    private fun persistReadingProgress(write: suspend () -> Unit) {
        viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            withContext(NonCancellable) {
                progressWrites.withLock { withIOContext { write() } }
            }
        }
    }

    /**
     * Called from the activity to load and set the next chapter as active.
     */
    suspend fun loadNextChapter() {
        val nextChapter = state.value.viewerChapters?.nextChapter ?: return
        loadAdjacent(nextChapter, firstPage = true)
    }

    /**
     * Called from the activity to load and set the previous chapter as active.
     */
    suspend fun loadPreviousChapter() {
        val prevChapter = state.value.viewerChapters?.prevChapter ?: return
        loadAdjacent(prevChapter, firstPage = true)
    }

    /**
     * Yakuyomi：reader 內章節清單給 UI 顯示用的快照（已過濾/排序，與 reader 的章序一致）。
     * [chapterList] 早在開章時於背景初始化過，這裡是 lazy 命中的純記憶體存取。
     */
    fun getReaderChapters(): List<ReaderChapter> = chapterList

    /** Yakuyomi：當前正在讀的章 id（章節清單對話框用來標示「目前」）。 */
    val currentChapterId: Long?
        get() = state.value.currentChapter?.chapter?.id

    /** Yakuyomi：從章節清單對話框點選任一章 → 載入並設為當前章（背景跑、含載入狀態）。 */
    fun loadChapterFromList(chapterId: Long) {
        if (chapterId == currentChapterId) return
        val chapter = chapterList.firstOrNull { it.chapter.id == chapterId } ?: return
        viewModelScope.launch {
            loadAdjacent(chapter, firstPage = false)
        }
    }

    /**
     * Returns the currently active chapter.
     */
    private fun getCurrentChapter(): ReaderChapter? {
        return state.value.currentChapter
    }

    fun getSource() = manga?.source?.let { sourceManager.getOrStub(it) } as? HttpSource

    fun getChapterUrl(): String? {
        val sChapter = getCurrentChapter()?.chapter ?: return null
        val source = getSource() ?: return null

        return try {
            source.getChapterUrl(sChapter)
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e)
            null
        }
    }

    /**
     * Bookmarks the currently active chapter.
     */
    fun toggleChapterBookmark() {
        val chapter = getCurrentChapter()?.chapter ?: return
        val bookmarked = !chapter.bookmark
        chapter.bookmark = bookmarked

        viewModelScope.launchNonCancellable {
            updateChapter.await(
                ChapterUpdate(
                    id = chapter.id!!,
                    bookmark = bookmarked,
                ),
            )
        }

        mutableState.update {
            it.copy(
                bookmarked = bookmarked,
            )
        }
    }

    /**
     * Yakuyomi：裝置當下是否為平板 UI（外觀→平板介面 設定解析後的狀態）。由 ReaderActivity 設定/更新。
     * 影響「未指定 per-manga 模式」時的預設閱讀模式（手機 vs 平板）。
     */
    var isTabletUi: Boolean = false
        private set

    /**
     * Yakuyomi：更新平板 UI 狀態（折/展時呼叫）。回傳是否需要重建 viewer（＝有效閱讀模式因此改變）。
     * 若需重建，會先把當前頁存成 requestedPage，讓重建後的 viewer 停在原頁（對齊 setMangaReadingMode）。
     */
    fun setTabletUiState(value: Boolean): Boolean {
        if (isTabletUi == value) return false
        val before = getMangaReadingMode()
        isTabletUi = value
        val after = getMangaReadingMode()
        if (before == after) return false
        val currChapters = state.value.viewerChapters ?: return false
        val currChapter = currChapters.currChapter
        currChapter.requestedPage = chapterPageIndex.takeIf { it >= 0 } ?: currChapter.requestedPage
        return true
    }

    /**
     * Yakuyomi：自動偵測 webtoon 切到的閱讀模式（transient、不持久化）。偵測到長條圖時設成 CONTINUOUS_VERTICAL，
     * 只在該本未明確指定模式（readingMode==DEFAULT）時由 [getMangaReadingMode] 採用；換 reader session 即重置。
     */
    private var autoDetectedReadingMode: Int? = null

    /**
     * Returns the viewer position used by this manga or the default one.
     */
    fun getMangaReadingMode(resolveDefault: Boolean = true): Int {
        val default = run {
            val phone = readerPreferences.defaultReadingMode.get()
            if (!isTabletUi) return@run phone
            // Yakuyomi：平板/展開態 → 若有設專屬模式（非 DEFAULT）就用它，否則跟隨手機。
            val tablet = readerPreferences.tabletReadingMode.get()
            if (tablet == ReadingMode.DEFAULT.flagValue) phone else tablet
        }
        val readingMode = ReadingMode.fromPreference(manga?.readingMode?.toInt())
        return when {
            // Yakuyomi：該本未指定模式時，自動偵測到長條圖 → 連續直捲（覆寫預設，含對開預設）。
            resolveDefault && readingMode == ReadingMode.DEFAULT -> autoDetectedReadingMode ?: default
            else -> manga?.readingMode?.toInt() ?: default
        }
    }

    /**
     * Yakuyomi：本頁是否該嘗試自動偵測 webtoon（快速布林、給 [PagerPageHolder] 在解析長寬比前先 gate，省不必要的 bounds decode）。
     * 條件：總開關開 + 尚未切過 + 該本未明確指定模式 + 目前解析出的模式非 webtoon 系。
     */
    fun isAutoWebtoonEligible(): Boolean {
        if (!readerPreferences.autoDetectWebtoon.get()) return false
        if (autoDetectedReadingMode != null) return false
        if (ReadingMode.fromPreference(manga?.readingMode?.toInt()) != ReadingMode.DEFAULT) return false
        val current = ReadingMode.fromPreference(getMangaReadingMode())
        return current != ReadingMode.WEBTOON && current != ReadingMode.CONTINUOUS_VERTICAL
    }

    /**
     * Yakuyomi：[PagerPageHolder] 偵測到當前頁是長條圖時呼叫——切連續直捲並重建 viewer（存當前頁、不持久化）。
     * 二次防護（重複呼叫 / 已切過 / 該本已指定模式）由 [isAutoWebtoonEligible] 擋掉。
     */
    fun onAutoWebtoonDetected() {
        if (!isAutoWebtoonEligible()) return
        autoDetectedReadingMode = ReadingMode.CONTINUOUS_VERTICAL.flagValue
        val currChapters = state.value.viewerChapters ?: return
        val currChapter = currChapters.currChapter
        currChapter.requestedPage = chapterPageIndex.takeIf { it >= 0 } ?: currChapter.requestedPage
        eventChannel.trySend(Event.RebuildViewer)
    }

    /**
     * Updates the viewer position for the open manga.
     */
    fun setMangaReadingMode(readingMode: ReadingMode) {
        val manga = manga ?: return
        runBlocking(Dispatchers.IO) {
            setMangaViewerFlags.awaitSetReadingMode(manga.id, readingMode.flagValue.toLong())
            val currChapters = state.value.viewerChapters
            if (currChapters != null) {
                // Save current page
                val currChapter = currChapters.currChapter
                currChapter.requestedPage = chapterPageIndex.takeIf { it >= 0 } ?: currChapter.requestedPage

                mutableState.update {
                    it.copy(
                        manga = getManga.await(manga.id),
                    )
                }
                eventChannel.send(Event.ReloadViewerChapters)
            }
        }
    }

    /**
     * Returns the orientation type used by this manga or the default one.
     */
    fun getMangaOrientation(resolveDefault: Boolean = true): Int {
        val default = readerPreferences.defaultOrientationType.get()
        val orientation = ReaderOrientation.fromPreference(manga?.readerOrientation?.toInt())
        return when {
            resolveDefault && orientation == ReaderOrientation.DEFAULT -> default
            else -> manga?.readerOrientation?.toInt() ?: default
        }
    }

    /**
     * Updates the orientation type for the open manga.
     */
    fun setMangaOrientationType(orientation: ReaderOrientation) {
        val manga = manga ?: return
        viewModelScope.launchIO {
            setMangaViewerFlags.awaitSetOrientation(manga.id, orientation.flagValue.toLong())
            val currChapters = state.value.viewerChapters
            if (currChapters != null) {
                // Save current page
                val currChapter = currChapters.currChapter
                currChapter.requestedPage = chapterPageIndex.takeIf { it >= 0 } ?: currChapter.requestedPage

                mutableState.update {
                    it.copy(
                        manga = getManga.await(manga.id),
                    )
                }
                eventChannel.send(Event.SetOrientation(getMangaOrientation()))
                eventChannel.send(Event.ReloadViewerChapters)
            }
        }
    }

    fun toggleCropBorders(): Boolean {
        val isPagerType = ReadingMode.isPagerType(getMangaReadingMode())
        return if (isPagerType) {
            readerPreferences.cropBorders.toggle()
        } else {
            readerPreferences.cropBordersWebtoon.toggle()
        }
    }

    /**
     * Generate a filename for the given [manga] and [page]
     */
    private fun generateFilename(
        manga: Manga,
        page: ReaderPage,
    ): String {
        val chapter = page.chapter.chapter
        val filenameSuffix = " - ${page.number}"
        return DiskUtil.buildValidFilename(
            "${manga.title} - ${chapter.name}",
            DiskUtil.MAX_FILE_NAME_BYTES - filenameSuffix.byteSize(),
        ) + filenameSuffix
    }

    fun showMenus(visible: Boolean) {
        mutableState.update { it.copy(menuVisible = visible) }
    }

    fun showLoadingDialog() {
        mutableState.update { it.copy(dialog = Dialog.Loading) }
    }

    fun openReadingModeSelectDialog() {
        mutableState.update { it.copy(dialog = Dialog.ReadingModeSelect) }
    }

    fun openOrientationModeSelectDialog() {
        mutableState.update { it.copy(dialog = Dialog.OrientationModeSelect) }
    }

    fun openPageDialog(page: ReaderPage) {
        mutableState.update { it.copy(dialog = Dialog.PageActions(page)) }
        // 開對話框時再掃一次夜讀版：本章可能在閱讀期間才被夜讀佇列產出（章進來時掃的結果已過期）。
        refreshNightAvailability(page.chapter)
    }

    /** Read the saved result without loading images, models or translation settings. */
    fun openPageProcessingRecord() {
        val selected = (state.value.dialog as? Dialog.PageActions)?.page ?: return
        val page = (selected as? InsertPage)?.parent ?: selected
        val uri = page.uri ?: return
        val pageLoader = page.chapter.pageLoader ?: return
        when (pageLoader) {
            is DownloadPageLoader, is TranslatingPageLoader, is DirectoryPageLoader,
            is OnlineTranslatedPageLoader,
            -> Unit
            else -> return
        }
        val onlineSelection = selectedOnlinePage.value
        val anchor = ProcessingSummaryAnchor(
            sessionId = ++processingSummarySessionId,
            originalPage = selected,
            page = page,
            chapter = page.chapter,
            pageLoader = pageLoader,
            uri = uri,
            currentChapterAtOpen = state.value.currentChapter,
            currentPageAtOpen = state.value.currentPage,
            selectedPageAtOpen = readerSelectedPage,
            selectionVersionAtOpen = readerSelectionVersion,
            onlineSelectedPage = onlineSelection?.page,
            onlineRetryVersion = onlineSelection?.retryVersion,
            onlineRefreshVersion = onlineSelection?.refreshVersion,
        )
        val request = Dialog.ProcessingSummary(anchor = anchor)
        val sourceAtOpen = loader?.sourceForDiagnostics
        val mangaTitleAtOpen = manga?.title
        mutableState.update { it.copy(dialog = request) }
        viewModelScope.launchIO {
            val online = page.chapter.pageLoader as? OnlineTranslatedPageLoader
            val retained = online?.retainPage(page, touch = false)
            val details = try {
                if (online != null && retained == null) {
                    null
                } else {
                    resolvePageDiagnosticFile(page, sourceAtOpen, mangaTitleAtOpen)?.let { (directory, name) ->
                        pageTranslator.getPageProcessingDetails(directory, name)
                    }
                }
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                null
            } finally {
                retained?.close()
            }
            mutableState.update {
                // A dismissed dialog or a later page action owns the slot once this request is gone.
                if (it.dialog === request) {
                    it.copy(dialog = request.copy(details = details, isLoading = false))
                } else {
                    it
                }
            }
        }
    }

    /** Capture one bounded, read-only snapshot before asking where to save it. */
    fun preparePageDiagnosticExport() {
        val dialog = state.value.dialog as? Dialog.ProcessingSummary ?: return
        val anchor = dialog.anchor ?: return
        if (dialog.isLoading || dialog.isPreparingExport) return
        if (!isDiagnosticAnchorCurrent(anchor)) {
            viewModelScope.launch { eventChannel.send(Event.DiagnosticSaved(false)) }
            return
        }
        // Freeze the reader's existing objects and exact lookup inputs before asynchronous I/O.
        val chapterLoaderAtCapture = loader
        val sourceAtCapture = chapterLoaderAtCapture?.sourceForDiagnostics
        val mangaAtCapture = manga
        val chapterAtCapture = anchor.chapter.chapter
        val mangaTitleAtCapture = mangaAtCapture?.title
        val chapterNameAtCapture = chapterAtCapture.name
        val chapterScanlatorAtCapture = chapterAtCapture.scanlator
        val chapterUrlAtCapture = chapterAtCapture.url
        val loaderKindAtCapture = when (anchor.pageLoader) {
            is OnlineTranslatedPageLoader -> ReaderLoaderKind.ONLINE_CACHE
            is DownloadPageLoader -> ReaderLoaderKind.DOWNLOADED
            is DirectoryPageLoader -> ReaderLoaderKind.LOCAL_DIRECTORY
            is TranslatingPageLoader -> ReaderLoaderKind.TRANSLATING_WRAPPER
            else -> ReaderLoaderKind.OTHER
        }
        fun areReaderLookupInputsCurrent(): Boolean =
            loader === chapterLoaderAtCapture &&
                chapterLoaderAtCapture?.sourceForDiagnostics === sourceAtCapture &&
                manga === mangaAtCapture && manga?.title == mangaTitleAtCapture &&
                anchor.chapter.chapter === chapterAtCapture &&
                chapterAtCapture.name == chapterNameAtCapture &&
                chapterAtCapture.scanlator == chapterScanlatorAtCapture &&
                chapterAtCapture.url == chapterUrlAtCapture

        diagnosticExportJob?.cancel()
        diagnosticExportSession.cancelPrepared()
        preparedDiagnosticAnchor = null
        val preparationVersion = ++diagnosticPreparationVersion
        mutableState.update { current ->
            if (current.dialog === dialog) current.copy(dialog = dialog.copy(isPreparingExport = true)) else current
        }
        diagnosticExportJob = viewModelScope.launchIO {
            var bytes: ByteArray? = null
            try {
                val online = anchor.pageLoader as? OnlineTranslatedPageLoader
                online?.retainPage(anchor.page, touch = false).use { retained ->
                    check(online == null || retained != null)
                    check(isDiagnosticAnchorCurrent(anchor) && areReaderLookupInputsCurrent())
                    val (directory, name) = resolvePageDiagnosticFile(
                        anchor.page,
                        sourceAtCapture,
                        mangaTitleAtCapture,
                    ) ?: error("Page unavailable")
                    val downloadLookup = PageDiagnosticReport.observe {
                        if (sourceAtCapture !is HttpSource || mangaTitleAtCapture == null) {
                            null
                        } else {
                            downloadProvider.captureReadOnlyDiagnosticLookup(
                                chapterName = chapterNameAtCapture,
                                chapterScanlator = chapterScanlatorAtCapture,
                                chapterUrl = chapterUrlAtCapture,
                                mangaTitle = mangaTitleAtCapture,
                                source = sourceAtCapture,
                            )
                        }
                    }
                    bytes = PageDiagnosticReport.capture(
                        context = Injekt.get<Application>(),
                        pageTranslator = pageTranslator,
                        chapterDirectory = directory,
                        pageName = name,
                        pageIndex = anchor.page.index,
                        onlineRetryVersion = anchor.onlineRetryVersion.takeIf {
                            anchor.onlineSelectedPage === anchor.page && online != null
                        },
                        readerLocation = ReaderLocationDiagnostic(
                            actualLoaderKind = loaderKindAtCapture,
                            actualSourceIsBuiltinHitomi = sourceAtCapture?.let { it is HitomiSource },
                            downloadLookup = downloadLookup,
                        ),
                    )
                }
                // The cache lease is already closed. The picker receives only frozen metadata.
                withUIContext {
                    if (!isDiagnosticDialogCurrent(anchor)) return@withUIContext
                    if (!isDiagnosticAnchorCurrent(anchor) || !areReaderLookupInputsCurrent()) {
                        eventChannel.send(Event.DiagnosticSaved(false))
                        return@withUIContext
                    }
                    val prepared = diagnosticExportSession.prepare(bytes ?: return@withUIContext)
                        ?: return@withUIContext
                    preparedDiagnosticAnchor = prepared.token to anchor
                    eventChannel.send(Event.PrepareDiagnosticPicker(prepared.token, prepared.suggestedFileName))
                }
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                withUIContext {
                    if (diagnosticPreparationVersion == preparationVersion && isDiagnosticDialogCurrent(anchor)) {
                        eventChannel.send(Event.DiagnosticSaved(false))
                    }
                }
            } finally {
                bytes?.fill(0)
                withContext(NonCancellable + Dispatchers.Main.immediate) {
                    mutableState.update { current ->
                        val summary = current.dialog as? Dialog.ProcessingSummary
                        if (diagnosticPreparationVersion == preparationVersion && summary?.anchor === anchor) {
                            current.copy(dialog = summary.copy(isPreparingExport = false))
                        } else {
                            current
                        }
                    }
                }
            }
        }
    }

    /** Called immediately before the picker opens, while the original page is still selected. */
    fun markDiagnosticPickerLaunched(token: String): Boolean {
        val prepared = preparedDiagnosticAnchor ?: return false
        if (prepared.first != token) return false
        if (!isDiagnosticDialogCurrent(prepared.second) ||
            !isDiagnosticAnchorCurrent(prepared.second)
        ) {
            diagnosticExportSession.cancel(token)
            preparedDiagnosticAnchor = null
            if (isDiagnosticDialogCurrent(prepared.second)) {
                viewModelScope.launch { eventChannel.send(Event.DiagnosticSaved(false)) }
            }
            return false
        }
        if (!diagnosticExportSession.markLaunched(token)) return false
        preparedDiagnosticAnchor = null
        closeDialog()
        return true
    }

    fun onDiagnosticPickerLaunchFailed(token: String) {
        diagnosticExportSession.cancel(token)
        viewModelScope.launch { eventChannel.send(Event.DiagnosticSaved(false)) }
    }

    /** No current page or settings are consulted after a picker has been launched. */
    fun onDiagnosticDocumentResult(token: String?, uri: Uri?) {
        if (uri == null) {
            token?.let(diagnosticExportSession::cancel)
            return
        }
        val bytes = token?.let(diagnosticExportSession::takeForWrite)
        if (bytes == null) {
            viewModelScope.launch { eventChannel.send(Event.DiagnosticSaved(false)) }
            return
        }
        val writer = viewModelScope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
            val success = try {
                writeDiagnosticDocument(bytes) {
                    Injekt.get<Application>().contentResolver.openOutputStream(uri, "w")
                }
                true
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                false
            }
            eventChannel.send(Event.DiagnosticSaved(success))
        }
        // Also clear a payload if the scope was cancelled before this lazy job ever started.
        writer.invokeOnCompletion { bytes.fill(0) }
        writer.start()
    }

    private fun isDiagnosticDialogCurrent(anchor: ProcessingSummaryAnchor): Boolean =
        (state.value.dialog as? Dialog.ProcessingSummary)?.anchor === anchor

    private fun isDiagnosticAnchorCurrent(anchor: ProcessingSummaryAnchor): Boolean {
        val current = state.value
        val online = selectedOnlinePage.value
        return anchor.page.chapter === anchor.chapter &&
            ((anchor.originalPage as? InsertPage)?.parent ?: anchor.originalPage) === anchor.page &&
            anchor.chapter.pageLoader === anchor.pageLoader && !anchor.pageLoader.isRecycled &&
            anchor.page.uri == anchor.uri &&
            current.currentChapter === anchor.currentChapterAtOpen && current.currentPage == anchor.currentPageAtOpen &&
            readerSelectedPage === anchor.selectedPageAtOpen &&
            readerSelectionVersion == anchor.selectionVersionAtOpen &&
            online?.page === anchor.onlineSelectedPage && online?.retryVersion == anchor.onlineRetryVersion &&
            online?.refreshVersion == anchor.onlineRefreshVersion
    }

    /** Compare the saved original without rewriting the translated page or its completion state. */
    fun toggleOriginalPreview() {
        val selected = (state.value.dialog as? Dialog.PageActions)?.page ?: return
        val page = (selected as? InsertPage)?.parent ?: selected
        originalPreviewJob?.cancel()
        closeDialog()
        if (page.isOriginalPreview) {
            page.clearOriginalPreview()
            return
        }
        if (!state.value.canReadPageForAction(page)) return
        val loader = page.chapter.pageLoader ?: return
        val uri = page.uri
        originalPreviewJob = viewModelScope.launchIO {
            val online = loader as? OnlineTranslatedPageLoader
            online?.retainPage(page).use { retained ->
                val original: (() -> InputStream)? = try {
                    if (page is ArchivePageLoader.PageWithOriginal) {
                        page.originalForPreview()
                    } else {
                        val target = if (online == null || retained != null) resolveDownloadedPageFile(page) else null
                        target?.let { pageTranslator.originalForPreview(it.first, it.second) }?.let { saved ->
                            { openRetainedOriginalPreview(page, saved.uri) }
                        }
                    }
                } catch (error: Throwable) {
                    if (error is CancellationException || error is Error) throw error
                    null
                }
                withUIContext {
                    if (
                        page.chapter.pageLoader !== loader ||
                        loader.isRecycled ||
                        page.uri != uri ||
                        (page is ArchivePageLoader.PageWithOriginal && !page.archiveOpen) ||
                        !state.value.canReadPageForAction(page)
                    ) {
                        return@withUIContext
                    }
                    if (original == null) {
                        eventChannel.send(Event.OriginalPreviewUnavailable)
                    } else {
                        page.showOriginalPreview(original)
                    }
                }
            }
        }
    }

    private fun openRetainedOriginalPreview(page: ReaderPage, uri: Uri): InputStream {
        val online = page.chapter.pageLoader as? OnlineTranslatedPageLoader
        val retained = online?.retainPage(page)
        check(online == null || retained != null) { "Online original is no longer available" }
        try {
            val stream = requireNotNull(Injekt.get<Application>().contentResolver.openInputStream(uri))
            if (retained == null) return stream
            return object : FilterInputStream(stream) {
                private var closed = false

                @Synchronized
                override fun close() {
                    if (closed) return
                    closed = true
                    try {
                        super.close()
                    } finally {
                        retained.close()
                    }
                }
            }
        } catch (error: Throwable) {
            retained?.close()
            throw error
        }
    }

    /**
     * 切換日常／夜讀（懸浮鈕）：只改偏好；重畫由 init 觀察 [nightEffective] 那條統一處理（設定面板 checkbox 也是同一條路）。
     */
    fun setNightMode(on: Boolean) {
        readerPreferences.nightReadMode.set(on)
    }

    /** 切換夜讀檔位（懸浮鈕／閱讀設定面板的 chips 寫同一個偏好）：重畫由 init 觀察 [nightTier] 那條 debounce 後處理。 */
    fun setNightTier(tier: NightLevel) {
        translationPreferences.nightReadFillLevel.set(tier.prefValue)
    }

    /**
     * 懸浮鈕上點了**不可用**的檔位（這章沒有可切檔位的夜讀版）：不支援的章提示要先下載；正在產生就報進度；否則跳確認框
     * 「為這一話產生夜讀版？」（確認後 [startChapterNightRender]）。
     */
    fun requestChapterNightRender() {
        val s = state.value
        when {
            // 換章後還沒掃完：不知道這章有沒有夜讀版，先不反應（免得對早就產生好的章跳「產生夜讀版？」）
            s.nightAvailability == null -> Unit
            // 線上章：問要不要先下載（[promptOnlineNight]）；壓縮檔章照舊提示「需先下載成鬆散資料夾」
            s.nightAvailability == NightAvailability.UNSUPPORTED -> {
                if (!promptOnlineNight(OnlineNightPrompt.Trigger.EXPLICIT)) eventChannel.trySend(Event.NightUnsupported)
            }
            s.nightProgress != null -> eventChannel.trySend(
                when {
                    s.nightProgress.paused -> Event.NightQueuePaused
                    !s.nightProgress.running -> Event.NightQueued
                    else -> Event.NightGenerating(done = s.nightProgress.done, total = s.nightProgress.total)
                },
            )
            else -> mutableState.update {
                it.copy(dialog = Dialog.NightGenerateConfirm(legacy = s.nightAvailability == NightAvailability.LEGACY))
            }
        }
    }

    /**
     * 把當前章排入夜讀佇列（[TranslationManager.nightRender]，明確要求 → 解除夜讀 pool 暫停）。入口：長按選單的「為這一話
     * 產生夜讀版」／「重新產生夜讀版」、懸浮鈕的確認框，以及 [force]＝「以目前設定重新產生這一話」（改了亮度後：
     * 新鮮的頁也重做）。非翻譯本也能用。做完由 init 觀察 [TranslationManager.nightChapterDone] 那條重掃／重畫。
     * 缺模型（偵測器／人物分割）→ 提示去下載；沒排進去（不是鬆散資料夾章）→ 提示要先下載，不送假「已排入」。
     */
    fun startChapterNightRender(force: Boolean = false) {
        closeDialog()
        if (!translationPreferences.nightReadEnabled.get()) return
        val manga = manga ?: return
        val readerChapter = getCurrentChapter() ?: return
        val domainChapter = readerChapter.chapter.toDomainChapter() ?: return
        viewModelScope.launchIO {
            val ctx = Injekt.get<Application>()
            if (!TranslationEngineConfig.detectorResolvable(ctx) || !TranslationEngineConfig.charSegResolvable(ctx)) {
                eventChannel.send(Event.NightModelsUnavailable)
                return@launchIO
            }
            if (translationManager.nightRender(manga, listOf(domainChapter), force = force)) {
                eventChannel.send(Event.ChapterNightStarted)
            } else {
                eventChannel.send(Event.NightUnsupported)
            }
        }
    }

    /**
     * 線上章要夜讀（[OnlineNightPrompt]）：該問就跳「這話要先下載才能產生夜讀版，要下載嗎？」（[Dialog.NightDownloadConfirm]），
     * 已經按過「下載」就提示下載中。回傳是否處理了（false＝不是線上章、或夜讀總開關關著：呼叫端照原本的路走）。
     * 打開夜讀模式（[OnlineNightPrompt.Trigger.NIGHT_ON]）時若有別的對話框開著（例如從閱讀設定面板打開），先不問、也不算
     * 問過——不蓋掉使用者正在用的面板；之後點灰色的檔位鈕會再問。主執行緒呼叫。
     */
    private fun promptOnlineNight(trigger: OnlineNightPrompt.Trigger): Boolean {
        val chapter = getCurrentChapter() ?: return false
        val id = chapter.chapter.id ?: return false
        val action = OnlineNightPrompt.decide(
            trigger = trigger,
            online = chapter.hasOnlinePages(),
            nightEnabled = translationPreferences.nightReadEnabled.get(),
            asked = id in nightDownloadAskedIds,
            requested = id in nightDownloadRequestedIds,
        )
        return when (action) {
            OnlineNightPrompt.Action.NONE -> false
            OnlineNightPrompt.Action.SKIP -> true
            OnlineNightPrompt.Action.DOWNLOADING -> {
                eventChannel.trySend(Event.NightDownloadWaiting)
                true
            }
            OnlineNightPrompt.Action.ASK -> {
                if (trigger == OnlineNightPrompt.Trigger.NIGHT_ON && state.value.dialog != null) return true
                nightDownloadAskedIds += id
                mutableState.update { it.copy(dialog = Dialog.NightDownloadConfirm) }
                true
            }
        }
    }

    /** 長按選單在線上章的「為這一話產生夜讀版」：同點灰色檔位鈕，問要不要先下載。 */
    fun requestOnlineChapterNight() {
        closeDialog()
        if (!promptOnlineNight(OnlineNightPrompt.Trigger.EXPLICIT)) eventChannel.trySend(Event.NightUnsupported)
    }

    /**
     * [Dialog.NightDownloadConfirm] 按了「下載」：照即時翻譯的線上路徑——
     *  1. 夜讀模型先查（缺就提示去下載，不下載這話）。
     *  2. [TranslationManager.markForNight] 標記「下載完要產生夜讀版」，再下載這話（標記中的章一律存成鬆散資料夾）；章下載完由
     *     下載完成 hook 排入夜讀（要翻譯的章翻完才排），使用者中途離開閱讀器也照做。先標記再看下載狀態：已經下載好的話（例如即時
     *     翻譯先下載了）直接交給 [TranslationManager.onDownloadedForNight] 排入。
     *  3. [awaitDownloadThenReload] 等章節夾出現、重載這一話（保留頁碼）；之後夜讀版做好，`nightChapterDone` 那條照常重畫。
     * 只對當前章；fire-and-forget（不卡 UI）。
     * 「下載中」（[nightDownloadRequestedIds]）只在真的有一條在等的時候成立：等待一結束（重載了、下載成壓縮檔、換到別話、
     * 逾時、缺模型）就拿掉。否則換到別話再回來（條漫捲過章尾就算），點灰色檔位鈕只會一直說「還在下載」、卻沒有人在等、
     * 永遠不重載；拿掉之後會再問一次，按「下載」時這話若已下載好就直接排夜讀並重載。
     */
    fun startOnlineNightDownload() {
        closeDialog()
        if (!translationPreferences.nightReadEnabled.get()) return
        val manga = manga ?: return
        val readerChapter = getCurrentChapter() ?: return
        val id = readerChapter.chapter.id ?: return
        val domainChapter = readerChapter.chapter.toDomainChapter() ?: return
        if (!nightDownloadRequestedIds.add(id)) return
        viewModelScope.launchIO {
            try {
                val ctx = Injekt.get<Application>()
                if (!TranslationEngineConfig.detectorResolvable(ctx) ||
                    !TranslationEngineConfig.charSegResolvable(ctx)
                ) {
                    eventChannel.send(Event.NightModelsUnavailable)
                    return@launchIO
                }
                translationManager.markForNight(id)
                val downloaded = downloadManager.isChapterDownloaded(
                    readerChapter.chapter.name,
                    readerChapter.chapter.scanlator,
                    readerChapter.chapter.url,
                    manga.title,
                    manga.source,
                    skipCache = true,
                )
                if (downloaded) {
                    translationManager.onDownloadedForNight(manga, domainChapter)
                    if (!translationManager.isLooseChapter(manga, domainChapter)) {
                        // 早就下載成壓縮檔了：夜讀做不了
                        eventChannel.send(Event.NightUnsupported)
                        return@launchIO
                    }
                    eventChannel.send(Event.ChapterNightStarted)
                } else {
                    downloadManager.downloadChapters(manga, listOf(domainChapter))
                    eventChannel.send(Event.NightDownloadStarted)
                }
                logcat { "線上夜讀：下載後產生夜讀版 ${readerChapter.chapter.url} downloaded=$downloaded" }
                awaitDownloadThenReload(readerChapter, "線上夜讀")
            } finally {
                nightDownloadRequestedIds.remove(id)
            }
        }
    }

    /**
     * 對 curr/prev/next 三章所有已載入的頁呼叫 [ReaderPage.reload]（holder 就地重 decode `page.stream`、保留縮放）。
     * 三章都重畫＝pager 預載的相鄰頁（含跨章邊界）也一起換，不會滑過去才看到舊模式的圖。
     * 尚未載入/未綁 holder 的頁不受影響（它們之後首次解碼時本來就會讀當時的開關）。
     */
    private suspend fun reloadLoadedPages(nightEnabled: Boolean) {
        val chapters = state.value.viewerChapters ?: return
        for (chapter in listOfNotNull(chapters.currChapter, chapters.prevChapter, chapters.nextChapter)) {
            // Enabling Night retries a failed storage scan before the holder decodes the page again.
            if (nightEnabled && chapter.pageLoader is NightPageSource) {
                withIOContext { updateNightAvailability(chapter) }
            }
            chapter.pages.orEmpty().forEach { it.reload() }
        }
    }

    /**
     * 解析 [chapter] 的章節夾（頁圖所在的鬆散資料夾）：本機來源目錄章＝[DirectoryPageLoader.file]；
     * 已下載章（含即時翻包裝 [TranslatingPageLoader]）＝下載夾（與 [reRenderPage] 同源）。線上／封存章 → null。
     * 夜讀版存在章節夾的 `.yakuyomi/` 下，所以這是夜讀查找的根。
     */
    private fun ReaderChapter.hasOnlinePages(): Boolean =
        pageLoader is HttpPageLoader || pageLoader is OnlineTranslatedPageLoader

    private fun resolveChapterDir(chapter: ReaderChapter): UniFile? {
        val manga = manga ?: return null
        return when (val pageLoader = chapter.pageLoader) {
            is DirectoryPageLoader -> pageLoader.file
            is DownloadPageLoader, is TranslatingPageLoader -> downloadProvider.findChapterDir(
                chapter.chapter.name,
                chapter.chapter.scanlator,
                chapter.chapter.url,
                manga.title,
                sourceManager.getOrStub(manga.source),
            )
            else -> null
        }
    }

    /**
     * 背景（IO）重算 [chapter] 的夜讀狀態 → [State.nightAvailability]，順便更新那章 loader 的檔名快取（同一次列目錄）。
     * 只在 [chapter] 仍是當前章時才寫回（換章期間舊掃描完成不得蓋掉新章的結果）；失敗視為沒有（只影響檔位鈕可不可用）。
     */
    private fun refreshNightAvailability(chapter: ReaderChapter) {
        viewModelScope.launchIO { updateNightAvailability(chapter) }
    }

    private fun updateNightAvailability(chapter: ReaderChapter) {
        // 同一次列目錄順便判「舊規則產生的頁」（檔名快取裡含規則版本記號，見 NightPages.listFinal）
        val (availability, outdated) = try {
            val streams = (chapter.pageLoader as? NightPageSource)?.nightStreams
            val dir = if (streams != null) resolveChapterDir(chapter)?.takeIf { it.isDirectory } else null
            if (streams == null || dir == null) {
                NightAvailability.UNSUPPORTED to false
            } else {
                val summary = streams.refreshSummary(dir)
                summary.availability to summary.outdated
            }
        } catch (e: Throwable) {
            if (e is CancellationException || e is Error) throw e
            logcat(LogPriority.WARN, e) { "掃描夜讀版失敗" }
            NightAvailability.NONE to false
        }
        mutableState.update { s ->
            if (s.currentChapter === chapter) {
                s.copy(nightAvailability = availability, nightOutdated = outdated)
            } else {
                s
            }
        }
    }

    /**
     * 檔位切換 → debounce 150 ms（連點只算最後一下）→ 只重畫「上次送出的檔 ≠ 新檔位下會送的檔」的頁（由 loader 判，
     * 它記得每頁實際送出的檔名）。夜讀模式沒開時不動（之後開了本來就整批重畫）。init 呼叫一次。
     */
    private fun observeNightTier() {
        nightTier
            .drop(1)
            .debounce(NIGHT_TIER_DEBOUNCE)
            .onEach { if (nightEffective.value) reloadChangedNightPages() }
            .launchIn(viewModelScope)
    }

    /**
     * 換檔位後只重畫真的會變的頁：對 curr/prev/next 三章，請 loader 重列一次 `.yakuyomi/`、逐頁比「上次實際送出的檔」與
     * 「新檔位下會送的檔」（[eu.kanade.tachiyomi.ui.reader.loader.NightPageStreams.pagesToReload]），只 reload 不同的頁
     * （標準↔更多在 47 頁裡約一半（25 頁）會變；沒變的頁不重新解碼、也不閃）。畫面上看得到的頁（[visibleNightPages]：雙頁對開＝
     * 兩頁）**全都**沒變 → 發 [Event.NightTierNoDifference] 讓懸浮鈕短暫提示，免得使用者以為鈕壞了；條漫不確定看得到
     * 哪幾頁，不發。
     */
    private fun reloadChangedNightPages() {
        val chapters = state.value.viewerChapters ?: return
        val visible = visibleNightPages
        viewModelScope.launchIO {
            var visibleChanged: Boolean? = null
            for (chapter in listOfNotNull(chapters.currChapter, chapters.prevChapter, chapters.nextChapter)) {
                val streams = (chapter.pageLoader as? NightPageSource)?.nightStreams ?: continue
                val pages = chapter.pages ?: continue
                val changed = try {
                    streams.pagesToReload(pages)
                } catch (e: Throwable) {
                    if (e is CancellationException || e is Error) throw e
                    logcat(LogPriority.WARN, e) { "比對夜讀檔位失敗，整章重畫" }
                    pages
                }
                changed.forEach { it.reload() }
                val mine = visible?.filter { it.chapter === chapter }.orEmpty()
                if (mine.isNotEmpty()) {
                    val hit = changed.any { c -> mine.any { it.index == c.index } }
                    visibleChanged = (visibleChanged ?: false) || hit
                }
            }
            if (visibleChanged == false && state.value.nightAvailability == NightAvailability.READY) {
                eventChannel.send(Event.NightTierNoDifference)
            }
        }
    }

    /**
     * Offer text-removal methods only when complete re-render materials exist. A readable saved
     * original alone still permits restoration, even if OCR materials and completion records were
     * lost. Keep the existing fallback when the chapter directory or page cannot be resolved.
     */
    fun openReRenderDialog(page: ReaderPage) {
        val menu = state.value.dialog as? Dialog.PageActions ?: return
        if (menu.page !== page) return
        val actualPage = (page as? InsertPage)?.parent ?: page
        val request = Dialog.ReRenderMethod(
            actualPage,
            actualPage.chapter.pageLoader ?: return,
            actualPage.uri ?: return,
        )
        val selection = readerSelectionVersion
        viewModelScope.launchIO {
            val online = request.loader as? OnlineTranslatedPageLoader
            val methods = online?.retainPage(actualPage).use { retained ->
                if (online != null && retained == null) return@use null
                val target = try {
                    resolveDownloadedPageFile(actualPage, request.uri)
                } catch (e: Throwable) {
                    if (e is CancellationException || e is Error) throw e
                    logcat(LogPriority.WARN, e) { "查重繪素材失敗" }
                    null
                }
                if (target == null || pageTranslator.hasReRenderMaterials(target.first, target.second)) {
                    return@use request
                }
                try {
                    pageTranslator.originalForPreview(target.first, target.second)?.let {
                        request.copy(allowReRender = false)
                    }
                } catch (e: Throwable) {
                    if (e is CancellationException || e is Error) throw e
                    logcat(LogPriority.WARN, e) { "Checking saved original for restoration failed" }
                    null
                }
            }
            withUIContext {
                if (state.value.dialog !== menu) return@withUIContext
                if (readerSelectionVersion != selection || !request.isBound) {
                    closeDialog()
                } else if (methods == null) {
                    closeDialog()
                    eventChannel.send(Event.ReRenderNoMaterials)
                } else {
                    mutableState.update { it.copy(dialog = methods) }
                }
            }
        }
    }

    /**
     * Finds a downloaded or local directory page by its loader URI, including split-page parents.
     * Returns null when the chapter directory or exact child file no longer exists. Performs IO.
     */
    private fun resolveDownloadedPageFile(page: ReaderPage, expectedUri: Uri? = null): Pair<UniFile, String>? {
        val actualPage = (page as? InsertPage)?.parent ?: page
        val chapter = actualPage.chapter
        (chapter.pageLoader as? OnlineTranslatedPageLoader)?.let { online ->
            val stored = online.resolvePage(actualPage) ?: return null
            if (expectedUri != null && stored.pageFile.uri != expectedUri) return null
            return stored.chapterDir to (stored.pageFile.name ?: return null)
        }
        // DirectoryPageLoader owns the real local chapter. Archives deliberately have no loose
        // page URI. Original comparison for an archive uses its own entry stream.
        val chapterDir = resolveChapterDir(chapter)?.takeIf { it.isDirectory } ?: return null
        val fileUri = expectedUri ?: actualPage.uri ?: return null
        val name = chapterDir.findChildFileByUri(fileUri)?.name
            ?: return null
        return chapterDir to name
    }

    /** Diagnostics use only existing storage and the source already bound to this reader. */
    private fun resolvePageDiagnosticFile(
        page: ReaderPage,
        source: Source?,
        mangaTitle: String?,
    ): Pair<UniFile, String>? {
        val actualPage = (page as? InsertPage)?.parent ?: page
        val chapter = actualPage.chapter
        (chapter.pageLoader as? OnlineTranslatedPageLoader)?.let { online ->
            val stored = online.resolvePage(actualPage) ?: return null
            return stored.chapterDir to (stored.pageFile.name ?: return null)
        }
        val chapterDir = when (val pageLoader = chapter.pageLoader) {
            is DirectoryPageLoader -> pageLoader.file
            is DownloadPageLoader, is TranslatingPageLoader -> {
                if (source == null || mangaTitle == null) return null
                downloadProvider.findChapterDirReadOnly(
                    chapterName = chapter.chapter.name,
                    chapterScanlator = chapter.chapter.scanlator,
                    chapterUrl = chapter.chapter.url,
                    mangaTitle = mangaTitle,
                    source = source,
                )
            }
            else -> null
        }?.takeIf { it.isDirectory } ?: return null
        val fileUri = actualPage.uri ?: return null
        val name = chapterDir.findChildFileByUri(fileUri)?.name
            ?: return null
        return chapterDir to name
    }

    fun openSettingsDialog() {
        mutableState.update { it.copy(dialog = Dialog.Settings) }
    }

    /** Yakuyomi：開 reader 內章節清單對話框。 */
    fun openChapterListDialog() {
        mutableState.update { it.copy(dialog = Dialog.ChapterList) }
    }

    fun closeDialog() {
        diagnosticPreparationVersion++
        diagnosticExportJob?.cancel()
        diagnosticExportJob = null
        diagnosticExportSession.cancelPrepared()
        preparedDiagnosticAnchor = null
        mutableState.update { it.copy(dialog = null) }
    }

    fun setBrightnessOverlayValue(value: Int) {
        mutableState.update { it.copy(brightnessOverlayValue = value) }
    }

    /**
     * Saves the image of the selected page on the pictures directory and notifies the UI of the result.
     * There's also a notification to allow sharing the image somewhere else or deleting it.
     */
    fun saveImage() {
        val page = (state.value.dialog as? Dialog.PageActions)?.page ?: return
        if (!state.value.canReadPageForAction(page)) return
        val manga = manga ?: return
        val stream = page.displayStream ?: return

        val context = Injekt.get<Application>()
        val notifier = SaveImageNotifier(context)
        notifier.onClear()

        val filename = generateFilename(manga, page)

        // Pictures directory.
        val relativePath = if (readerPreferences.folderPerManga.get()) {
            DiskUtil.buildValidFilename(
                manga.title,
            )
        } else {
            ""
        }

        // Copy file in background.
        viewModelScope.launchNonCancellable {
            try {
                val uri = imageSaver.save(
                    image = Image.Page(
                        inputStream = stream,
                        name = filename,
                        location = Location.Pictures.create(relativePath),
                    ),
                )
                withUIContext {
                    notifier.onComplete(uri)
                    eventChannel.send(Event.SavedImage(SaveImageResult.Success(uri)))
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                notifier.onError(e.message)
                eventChannel.send(Event.SavedImage(SaveImageResult.Error(e)))
            }
        }
    }

    /**
     * Shares the image of the selected page and notifies the UI with the path of the file to share.
     * The image must be first copied to the internal partition because there are many possible
     * formats it can come from, like a zipped chapter, in which case it's not possible to directly
     * get a path to the file and it has to be decompressed somewhere first. Only the last shared
     * image will be kept so it won't be taking lots of internal disk space.
     */
    fun shareImage(copyToClipboard: Boolean) {
        val page = (state.value.dialog as? Dialog.PageActions)?.page ?: return
        if (!state.value.canReadPageForAction(page)) return
        val manga = manga ?: return
        val stream = page.displayStream ?: return

        val filename = generateFilename(manga, page)

        viewModelScope.launchNonCancellable {
            try {
                val uri = imageSaver.save(
                    image = Image.Page(
                        inputStream = stream,
                        name = filename,
                        location = Location.Cache,
                    ),
                )
                eventChannel.send(if (copyToClipboard) Event.CopyImage(uri) else Event.ShareImage(uri, page))
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                eventChannel.send(Event.SavedImage(SaveImageResult.Error(e)))
            }
        }
    }

    /**
     * Sets the image of the selected page as cover and notifies the UI of the result.
     */
    fun setAsCover() {
        val page = (state.value.dialog as? Dialog.PageActions)?.page ?: return
        if (!state.value.canReadPageForAction(page)) return
        val manga = manga ?: return
        val stream = page.displayStream ?: return

        viewModelScope.launchNonCancellable {
            val result = try {
                if (manga.canEditCover) {
                    stream().use { input ->
                        manga.editCover(Injekt.get(), input)
                    }
                    SetAsCoverResult.Success
                } else {
                    SetAsCoverResult.AddToLibraryFirst
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                SetAsCoverResult.Error
            }
            eventChannel.send(Event.SetCoverResult(result))
        }
    }

    /**
     * Re-render the selected saved page using its original, mask and translated regions, without
     * repeating detection, OCR or translation. Keep the current image visible during background work,
     * then reload the saved file in place on either result: an interrupted write can restore the
     * original image even when re-rendering reports failure.
     */
    fun reRenderPage(method: String, dialog: Dialog.ReRenderMethod) {
        if (state.value.dialog !== dialog) return
        if (!dialog.allowReRender && method != "original") return
        val page = dialog.page
        closeDialog()
        if (!dialog.isBound) return
        reRenderPageInternal(method, page, dialog.loader, dialog.uri, dialog.allowReRender)
    }

    private fun reRenderPageInternal(
        method: String,
        page: ReaderPage,
        pageLoader: PageLoader,
        expectedUri: Uri,
        allowReRender: Boolean,
    ) {
        if (!translationPreferences.translationMasterEnabled.get()) return // 硬總開關：關時不重繪、不載引擎
        val manga = manga ?: return
        val chapter = page.chapter
        val sourcePage = page.sourcePage
        if (chapter.pageLoader !== pageLoader || pageLoader.isRecycled) return
        pageFailureBanner.value = null

        viewModelScope.launchIO {
            val previous = mutableState.getAndUpdate {
                it.copy(reRenderingPages = it.reRenderingPages + sourcePage)
            }
            if (sourcePage in previous.reRenderingPages) return@launchIO

            val online = pageLoader as? OnlineTranslatedPageLoader
            val selectedController = pageLoader.selectedPageTranslationController()
            val retained = online?.retainPage(page)

            var failureCode: TranslationFailureCode? = null
            suspend fun reRender(dir: UniFile, name: String) =
                pageTranslator.reRenderPage(dir, name, method) { failureCode = it }

            // A failed write can restore the original file, so the visible holder must reload it too.
            suspend fun finish(ok: Boolean) {
                withUIContext {
                    if (!ok) {
                        setPageFailureBannerIfCurrent(
                            page = page,
                            loader = pageLoader,
                            banner = ReaderFailureBanner(
                                failureCode = failureCode ?: TranslationFailureCode.UNKNOWN,
                                retryTarget = RetryTarget.SinglePageReRender(
                                    method = method,
                                    page = page,
                                    loader = pageLoader,
                                    uri = page.uri ?: expectedUri,
                                    allowReRender = allowReRender,
                                ),
                            ),
                        )
                    }
                    page.reload()
                }
                eventChannel.send(Event.ReRenderResult(ok, failureCode))
            }

            try {
                eventChannel.send(Event.ReRenderStarted)
                if (online != null && retained == null) {
                    finish(false)
                    return@launchIO
                }
                val target = resolveDownloadedPageFile(page, expectedUri)
                if (target == null) {
                    finish(false)
                    return@launchIO
                }
                val (chapterDir, pageFileName) = target

                // 覆寫前先問這章有沒有夜讀版（覆寫會刪掉這頁的夜讀檔，事後問會漏掉「只有這頁有」的章）
                val hadNight = translationManager.chapterHasNightBeforePage(chapterDir)
                val ok = if (online != null) {
                    online.withPageOperation(page, expectedUri) { stored ->
                        reRender(stored.chapterDir, stored.pageFile.name!!)
                    }
                } else if (selectedController != null) {
                    selectedController.withExclusivePageOperation(page) {
                        reRender(chapterDir, pageFileName)
                    }
                } else {
                    reRender(chapterDir, pageFileName)
                }
                // 補排夜讀放在 finish 前：finish 會等 UI 收事件，使用者這時退出 reader 的話後面的程式碼不會跑
                if (ok) {
                    withUIContext { page.clearOriginalPreview() }
                    ocrPendingLookupRevision.update { it + 1 }
                    requeueNightAfterPage(manga, chapter, hadNight)
                }
                finish(ok)
            } catch (e: Throwable) {
                if (e is CancellationException || e is Error) throw e
                logcat(LogPriority.ERROR, e) { "重繪當頁失敗" }
                finish(false)
            } finally {
                mutableState.update { it.copy(reRenderingPages = it.reRenderingPages - sourcePage) }
                retained?.close()
                if (selectedController != null && !pageLoader.isRecycled) {
                    synchronized(onlineTranslationLock) {
                        val latest = selectedOnlinePage.value
                        if (
                            latest != null &&
                            latest.page !== sourcePage &&
                            latest.page.chapter.pageLoader === pageLoader
                        ) {
                            selectedOnlinePage.value = latest.copy(refreshVersion = ++onlinePageRefreshVersion)
                        }
                    }
                }
            }
        }
    }

    /**
     * 單頁重繪（含還原原圖）／單頁翻譯成功之後：那頁的夜讀版已被覆寫端作廢，這章本來有夜讀版（[hadNight]，覆寫前問的）
     * 或已在夜讀佇列的話排回夜讀佇列把這頁補回（[TranslationManager.queueNightAfterPage]，不動暫停）。在 TranslationManager
     * 自己的 scope 上跑、馬上返回，reader 關掉也照樣排。做完由 init 觀察 [TranslationManager.nightChapterDone] 那條重掃／重畫。
     */
    private fun requeueNightAfterPage(manga: Manga, chapter: ReaderChapter, hadNight: Boolean) {
        if (chapter.pageLoader is OnlineTranslatedPageLoader) return
        val domainChapter = chapter.chapter.toDomainChapter() ?: return
        translationManager.queueNightAfterPage(manga, domainChapter, hadNight)
    }

    /**
     * Translate one file-backed page. Online pages use their selected-page controller so image
     * prefetch, native cancellation and private-cache ownership remain serialized. Stored pages
     * keep the existing shared engine/source/manifest transaction and refresh path.
     */
    fun translateThisPage() {
        val selected = (state.value.dialog as? Dialog.PageActions)?.page ?: return
        closeDialog()
        translatePageInternal(selected)
    }

    fun retryFailureBanner() {
        val banner = state.value.failureBanner ?: return
        pageFailureBanner.value = null
        when (val target = banner.retryTarget) {
            is RetryTarget.SinglePageTranslate -> translatePageInternal(target.page)
            is RetryTarget.SinglePageReRender -> reRenderPageInternal(
                method = target.method,
                page = target.page,
                pageLoader = target.loader,
                expectedUri = target.page.uri ?: target.uri,
                allowReRender = target.allowReRender,
            )
            is RetryTarget.ChapterQueue -> {
                if (target.kind != TranslationItem.Kind.NIGHT) {
                    synchronized(onlineTranslationLock) {
                        stoppedTranslationChapters.remove(target.chapterId)
                    }
                }
                dismissedQueueErrors.update { dismissed ->
                    dismissed.filterNotTo(LinkedHashSet()) { (chapterId, kind, _) ->
                        chapterId == target.chapterId && kind == target.kind
                    }
                }
                translationManager.retryChapter(target.chapterId, target.kind)
            }
        }
    }

    private suspend fun observeOcrPendingPageScope() {
        combine(
            state.map { it.viewerChapters?.currChapter to it.viewerChapters?.currChapter?.pageLoader }
                .distinctUntilChanged { a, b -> a.first === b.first && a.second === b.second },
            translationManager.queueState,
            ocrPendingLookupRevision,
        ) { (chapter, pageLoader), queue, revision ->
            val chapterId = chapter?.chapter?.id
            val hasOcrPending = chapterId != null && queue.any {
                it.chapter.id == chapterId &&
                    it.kind == TranslationItem.Kind.TRANSLATE &&
                    it.status == TranslationItem.Status.ERROR &&
                    it.failureCode == TranslationFailureCode.OCR_PENDING
            }
            OcrPendingLookupTrigger(chapter, pageLoader, hasOcrPending, revision)
        }
            .distinctUntilChanged { a, b ->
                a.chapter === b.chapter &&
                    a.pageLoader === b.pageLoader &&
                    a.hasChapterOcrPendingError == b.hasChapterOcrPendingError &&
                    a.revision == b.revision
            }
            .onEach { trigger ->
                val chapter = trigger.chapter
                val pageLoader = trigger.pageLoader
                val chapterId = chapter?.chapter?.id
                if (chapter == null || pageLoader == null || chapterId == null || !trigger.hasChapterOcrPendingError) {
                    ocrPendingCompletedSnapshot.value = null
                } else {
                    ocrPendingCompletedSnapshot.update { prev ->
                        if (prev?.chapterId == chapterId && prev.pageLoader === pageLoader) prev else null
                    }
                }
            }
            .collectLatest { trigger ->
                val chapter = trigger.chapter ?: return@collectLatest
                val pageLoader = trigger.pageLoader ?: return@collectLatest
                val chapterId = chapter.chapter.id ?: return@collectLatest
                if (!trigger.hasChapterOcrPendingError) return@collectLatest
                val completed = withIOContext {
                    resolveOcrPendingCompletedPageIndices(chapter, pageLoader)
                }
                if (
                    !pageLoader.isRecycled &&
                    state.value.currentChapter === chapter &&
                    chapter.pageLoader === pageLoader
                ) {
                    ocrPendingCompletedSnapshot.value = completed?.let {
                        ChapterOcrPendingSnapshot(chapterId, pageLoader, it)
                    }
                }
            }
    }

    private fun resolveOcrPendingCompletedPageIndices(
        chapter: ReaderChapter,
        pageLoader: PageLoader,
    ): Set<Int>? {
        if (pageLoader.isRecycled) return null
        return when (pageLoader) {
            is ArchivePageLoader -> pageLoader.completedPageIndices()
            is DownloadPageLoader -> if (pageLoader.isArchive) {
                pageLoader.archiveCompletedPageIndices()
            } else {
                val dir = pageLoader.looseChapterDir ?: resolveChapterDir(chapter)?.takeIf { it.isDirectory }
                    ?: return null
                resolveLooseCompletedPageIndices(chapter, dir, precomputedNames = null)
            }
            is DirectoryPageLoader -> resolveLooseCompletedPageIndices(
                chapter,
                pageLoader.file,
                precomputedNames = pageLoader.pageNames,
            )
            is TranslatingPageLoader -> {
                val dir = (pageLoader.delegateLoader as? DownloadPageLoader)?.looseChapterDir
                    ?: resolveChapterDir(chapter)?.takeIf { it.isDirectory }
                    ?: return null
                resolveLooseCompletedPageIndices(chapter, dir, precomputedNames = null)
            }
            else -> null
        }
    }

    private fun resolveLooseCompletedPageIndices(
        chapter: ReaderChapter,
        chapterDir: UniFile,
        precomputedNames: List<String>?,
    ): Set<Int>? {
        val pages = chapter.pages?.takeIf { it.isNotEmpty() } ?: return null
        val completedNames = pageTranslator.completedPageNamesReadOnly(chapterDir) ?: return null
        if (completedNames.isEmpty()) return emptySet()
        if (!precomputedNames.isNullOrEmpty()) {
            return precomputedNames.mapIndexedNotNullTo(HashSet()) { index, name ->
                index.takeIf { name in completedNames }
            }
        }
        val children = chapterDir.listFiles() ?: return null
        val completedUris = HashMap<Uri, String>(completedNames.size)
        for (file in children) {
            val name = file.name ?: continue
            if (
                name in completedNames &&
                LocalChapterStorage.isContainedFile(chapterDir, file, name, allowDotFile = false)
            ) {
                completedUris[file.uri] = name
            }
        }
        return pages.mapNotNullTo(HashSet()) { page ->
            val target = page.sourcePage
            val uri = target.uri ?: return@mapNotNullTo null
            target.index.takeIf { uri in completedUris }
        }
    }

    fun dismissFailureBanner() {
        val banner = state.value.failureBanner
        pageFailureBanner.value = null
        val target = banner?.retryTarget as? RetryTarget.ChapterQueue
        if (target != null) {
            val key = ReaderFailureBannerPolicy.queueErrorKey(target.chapterId, target.kind, banner.failureCode)
            dismissedQueueErrors.update { it + key }
        }
    }

    private fun setPageFailureBannerIfCurrent(
        page: ReaderPage,
        loader: PageLoader?,
        banner: ReaderFailureBanner,
    ) {
        val currentState = state.value
        val canPublish = ReaderFailureBannerPolicy.shouldPublishPageBanner(
            page = page,
            loader = loader,
            currentChapterId = currentState.currentChapter?.chapter?.id,
            currentPage = currentState.currentPage,
            masterEnabled = translationPreferences.translationMasterEnabled.get(),
            visiblePageIndices = visibleBannerPageIndices.value,
        )
        if (canPublish) {
            pageFailureBanner.value = banner
        }
    }

    private fun translatePageInternal(selected: ReaderPage) {
        val page = (selected as? InsertPage)?.parent ?: selected
        pageFailureBanner.value = null
        if (!translationPreferences.translationMasterEnabled.get()) return // 硬總開關：關時不翻、不載引擎
        if (page.chapter.pageLoader?.selectedPageTranslationController() != null) {
            synchronized(onlineTranslationLock) {
                page.chapter.chapter.id?.let { stoppedOnlinePages.remove(it to page.index) }
                mutableState.update { it.copy(onlinePagePartial = false) }
                selectedOnlinePage.value = OnlinePageSelection(page, ++onlinePageRetryVersion)
            }
            return
        }
        val manga = manga ?: return
        val chapter = page.chapter
        val pageLoader = chapter.pageLoader ?: return
        if (pageLoader.isRecycled) return
        val method = translationPreferences.inpaintMethod.get()

        viewModelScope.launchIO {
            // 模型不可用（缺 / 舊版 v1）→ 明確提示去設定更新，別轉圈圈後用 generic「翻譯失敗」冒充網路錯（修 0.16.0 舊模型靜默）。
            val ctx = Injekt.get<Application>()
            if (TranslationEngineConfig.isProviderBaseMissing(translationPreferences)) {
                withUIContext {
                    setPageFailureBannerIfCurrent(
                        page = page,
                        loader = pageLoader,
                        banner = ReaderFailureBanner(
                            failureCode = TranslationFailureCode.PROVIDER_CONFIGURATION,
                            retryTarget = RetryTarget.SinglePageTranslate(page, pageLoader),
                        ),
                    )
                }
                eventChannel.send(Event.TranslatePageResult(false, TranslationFailureCode.PROVIDER_CONFIGURATION))
                return@launchIO
            }
            if (!translationEngineService.ensureModelsResolvable(ctx)) {
                eventChannel.send(Event.TranslateModelsUnavailable(TranslationEngineConfig.modelsOutdated(ctx)))
                return@launchIO
            }
            // Report the actual operation result. Display restoration lives in finally, including cancellation.
            suspend fun finish(ok: Boolean, event: Event = Event.TranslatePageResult(ok)) {
                eventChannel.send(event)
            }

            // The file stays readable while translation runs, including after a reader rotation.
            val previous = mutableState.getAndUpdate {
                it.copy(manuallyTranslatingPages = it.manuallyTranslatingPages + page)
            }
            if (page in previous.manuallyTranslatingPages) return@launchIO
            try {
                eventChannel.send(Event.TranslatePageStarted)
                val target = resolveDownloadedPageFile(page)
                if (target == null) {
                    withUIContext {
                        setPageFailureBannerIfCurrent(
                            page = page,
                            loader = pageLoader,
                            banner = ReaderFailureBanner(
                                failureCode = TranslationFailureCode.UNKNOWN,
                                retryTarget = RetryTarget.SinglePageTranslate(page, pageLoader),
                            ),
                        )
                    }
                    finish(false)
                    return@launchIO
                }
                val (chapterDir, pageFileName) = target
                // 覆寫前先問這章有沒有夜讀版（同 reRenderPage）
                val hadNight = translationManager.chapterHasNightBeforePage(chapterDir)
                val outcome = pageTranslator.translateSinglePageDetailed(
                    chapterDir,
                    manga.toGlossaryKey(),
                    pageFileName,
                    method,
                )
                when (outcome.result) {
                    PageTranslator.SinglePageResult.TRANSLATED -> {
                        withUIContext { page.clearOriginalPreview() }
                        Injekt.get<eu.kanade.tachiyomi.data.translation.TranslationCache>().invalidate(manga.id)
                        ocrPendingLookupRevision.update { it + 1 }
                        requeueNightAfterPage(manga, chapter, hadNight) // finish 前：見 reRenderPage
                        finish(true)
                    }
                    PageTranslator.SinglePageResult.PARTIAL -> {
                        withUIContext { page.clearOriginalPreview() }
                        Injekt.get<eu.kanade.tachiyomi.data.translation.TranslationCache>().invalidate(manga.id)
                        ocrPendingLookupRevision.update { it + 1 }
                        requeueNightAfterPage(manga, chapter, hadNight)
                        finish(false, Event.TranslatePagePartial)
                    }
                    PageTranslator.SinglePageResult.SKIPPED -> {
                        // Only a stored source restoration invalidated the display and its Night image.
                        if (outcome.displayChanged) {
                            withUIContext { page.clearOriginalPreview() }
                            Injekt.get<eu.kanade.tachiyomi.data.translation.TranslationCache>().invalidate(manga.id)
                            ocrPendingLookupRevision.update { it + 1 }
                            requeueNightAfterPage(manga, chapter, hadNight)
                        }
                        eventChannel.send(Event.TranslatePageSkipped(outcome.skipReason))
                    }
                    PageTranslator.SinglePageResult.NOT_TRANSLATED -> {
                        val code = outcome.failureCode ?: TranslationFailureCode.UNKNOWN
                        withUIContext {
                            setPageFailureBannerIfCurrent(
                                page = page,
                                loader = pageLoader,
                                banner = ReaderFailureBanner(
                                    failureCode = code,
                                    failureHttpCode = outcome.failureHttpCode,
                                    retryTarget = RetryTarget.SinglePageTranslate(page, pageLoader),
                                ),
                            )
                        }
                        finish(false, Event.TranslatePageResult(false, outcome.failureCode, outcome.failureHttpCode))
                    }
                    // 已翻過、沒有原圖素材（只存夜讀素材的頁）：什麼都沒動，說清楚為什麼不翻、別冒充「翻譯失敗」
                    PageTranslator.SinglePageResult.NO_ORIGINAL -> finish(false, Event.TranslatePageNoOriginal)
                    PageTranslator.SinglePageResult.SOURCE_AMBIGUOUS ->
                        finish(false, Event.TranslatePageSourceAmbiguous)
                    // 頁圖超過像素上限：沒翻、原圖沒動，說清楚原因
                    PageTranslator.SinglePageResult.TOO_LARGE -> finish(false, Event.TranslatePageTooLarge)
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                logcat(LogPriority.ERROR, e) { "翻譯這頁失敗" }
                withUIContext {
                    setPageFailureBannerIfCurrent(
                        page = page,
                        loader = pageLoader,
                        banner = ReaderFailureBanner(
                            failureCode = TranslationFailureCode.UNKNOWN,
                            retryTarget = RetryTarget.SinglePageTranslate(page, pageLoader),
                        ),
                    )
                }
                finish(false)
            } finally {
                mutableState.update { it.copy(manuallyTranslatingPages = it.manuallyTranslatingPages - page) }
                eu.kanade.tachiyomi.ui.reader.loader.refreshAfterPageOperation(page)
            }
        }
    }

    /** Stop only the selected online page; unrelated batch translations/downloads are untouched. */
    fun stopPageTranslate() {
        val selected = (state.value.dialog as? Dialog.PageActions)?.page ?: selectedOnlinePage.value?.page ?: return
        val page = (selected as? InsertPage)?.parent ?: selected
        closeDialog()
        val online = page.chapter.pageLoader?.selectedPageTranslationController() ?: return
        synchronized(onlineTranslationLock) {
            page.chapter.chapter.id?.let { stoppedOnlinePages.add(it to page.index) }
            selectedOnlinePage.value = OnlinePageSelection(page)
        }
        online.stop()
        clearOnlinePageStatus()
    }

    /** Explicit whole-chapter translation; online sources first download the entire chapter. */
    fun startChapterTranslate() {
        closeDialog()
        if (!translationPreferences.translationMasterEnabled.get()) return // 硬總開關：關時不翻、不送「已開始」假回饋
        val manga = manga ?: return
        val readerChapter = getCurrentChapter() ?: return
        val domainChapter = readerChapter.chapter.toDomainChapter() ?: return

        val selectedController = readerChapter.pageLoader?.selectedPageTranslationController()
        val stopVersion = synchronized(onlineTranslationLock) {
            stoppedTranslationChapters.remove(domainChapter.id)
            translationStopVersions[domainChapter.id] ?: 0L
        }
        viewModelScope.launchIO {
            // 模型不可用（缺 / 舊版 v1）→ 明確提示去設定更新，別送假「已開始」再默默變紅（修 0.16.0 舊模型靜默）。
            val ctx = Injekt.get<Application>()
            if (!translationEngineService.ensureModelsResolvable(ctx)) {
                eventChannel.send(Event.TranslateModelsUnavailable(TranslationEngineConfig.modelsOutdated(ctx)))
                return@launchIO
            }
            if (selectedController != null) {
                synchronized(onlineTranslationLock) {
                    selectedOnlinePage.value?.page?.takeIf { it.chapter === readerChapter }?.let { page ->
                        stoppedOnlinePages.add(domainChapter.id to page.index)
                        selectedOnlinePage.value = OnlinePageSelection(page)
                    }
                }
                clearOnlinePageStatus()
            }
            try {
                withContext(NonCancellable) { selectedController?.stopAndJoin(keepSelection = true) }
                val local = sourceManager.getOrStub(manga.source) as? LocalSource
                if (local != null) {
                    // Local chapters already exist outside downloads. Never mark them as pending
                    // HTTP downloads; TranslationManager resolves and safely commits their format.
                    val format = local.getFormat(readerChapter.chapter, manga.url)
                    if (format !is Format.Directory && format !is Format.Archive) {
                        eventChannel.send(Event.TranslatePageResult(false))
                        return@launchIO
                    }
                    synchronized(onlineTranslationLock) {
                        if ((translationStopVersions[domainChapter.id] ?: 0L) != stopVersion) return@launchIO
                        translationManager.translate(
                            manga,
                            listOf(domainChapter),
                            atFront = true,
                            method = translationManager.liveInpaintMethod(),
                        )
                    }
                    eventChannel.send(Event.ChapterTranslateStarted)
                    return@launchIO
                }
                val isDownloaded = downloadManager.isChapterDownloaded(
                    readerChapter.chapter.name,
                    readerChapter.chapter.scanlator,
                    readerChapter.chapter.url,
                    manga.title,
                    manga.source,
                    skipCache = true,
                )
                if (isDownloaded) {
                    synchronized(onlineTranslationLock) {
                        if ((translationStopVersions[domainChapter.id] ?: 0L) != stopVersion) return@launchIO
                    }
                    // A timed-out download poll may have left this reader using its HTTP loader.
                    if (readerChapter.hasOnlinePages()) openDownloadedChapter(readerChapter)
                    val pageLoader = synchronized(onlineTranslationLock) {
                        if ((translationStopVersions[domainChapter.id] ?: 0L) != stopVersion) return@launchIO
                        readerChapter.pageLoader
                    }
                    if (pageLoader is TranslatingPageLoader) {
                        // Explicit retries check disk/SAF/CBZ translation state off-main and outside locks.
                        val alreadyTranslated = pageLoader.isAlreadyTranslatedForRestart()
                        synchronized(onlineTranslationLock) {
                            if ((translationStopVersions[domainChapter.id] ?: 0L) != stopVersion) return@launchIO
                            if (!alreadyTranslated && readerChapter.pageLoader === pageLoader) {
                                pageLoader.enqueueRestartLocked()
                            }
                        }
                    } else {
                        synchronized(onlineTranslationLock) {
                            if ((translationStopVersions[domainChapter.id] ?: 0L) != stopVersion) return@launchIO
                            // reader 控制鈕「翻這話」＝即時情境 → 即時去字法（預設 AI 去字，與自動即時翻一致）。
                            translationManager.translate(
                                manga,
                                listOf(domainChapter),
                                atFront = true,
                                method = translationManager.liveInpaintMethod(),
                            )
                        }
                    }
                } else {
                    // 線上：走與自動相同的「下載 + 完成後重載進已下載路徑」流程（本 session 也會顯示）。
                    // 登記去重集合，避免隨後 currChapter flow 的自動路徑重觸發同一章。
                    readerChapter.chapter.id?.let { onlineTriggeredChapterIds.add(it) }
                    synchronized(onlineTranslationLock) {
                        if ((translationStopVersions[domainChapter.id] ?: 0L) != stopVersion) return@launchIO
                        triggerOnlineLiveTranslate(readerChapter, explicitRetry = true)
                    }
                }
                eventChannel.send(Event.ChapterTranslateStarted)
            } catch (e: Throwable) {
                if (e is CancellationException || e is Error) throw e
                logcat(LogPriority.ERROR, e) { "開始翻譯這話失敗" }
            }
        }
    }

    /**
     * 「中止這話翻譯」（reader 頁動作對話框，當前章**正在**翻譯佇列時顯示）：
     * [TranslationManager.cancel] 取消當前章——涵蓋 QUEUE（直接移除）與 TRANSLATING（設合作式中止旗標
     * [TranslationManager] `stopActive`，正在翻的章在下一頁邊界停下後移除），兩態皆生效。
     * 取消後角落指示器（併流自 queueState）自動消失。
     */
    fun stopChapterTranslate() {
        closeDialog()
        val chapterId = getCurrentChapter()?.chapter?.id ?: return
        synchronized(onlineTranslationLock) {
            stoppedTranslationChapters.add(chapterId)
            translationStopVersions[chapterId] = (translationStopVersions[chapterId] ?: 0L) + 1L
            onlineTranslationPolls.remove(chapterId)?.cancel()
            translationManager.cancelPendingTranslation(chapterId)
            pendingTranslationIntentRevision.update { it + 1 }
        }
        viewModelScope.launchIO { eventChannel.send(Event.ChapterTranslateStopped) }
    }

    enum class SetAsCoverResult {
        Success,
        AddToLibraryFirst,
        Error,
    }

    sealed interface SaveImageResult {
        class Success(val uri: Uri) : SaveImageResult
        class Error(val error: Throwable) : SaveImageResult
    }

    /**
     * Starts the service that updates the last chapter read in sync services. This operation
     * will run in a background thread and errors are ignored.
     */
    private fun updateTrackChapterRead(readerChapter: ReaderChapter) {
        if (incognitoMode) return
        if (!trackPreferences.autoUpdateTrack.get()) return

        val manga = manga ?: return
        val context = Injekt.get<Application>()

        viewModelScope.launchNonCancellable {
            trackChapter.await(context, manga.id, readerChapter.chapter.chapter_number.toDouble())
        }
    }

    /**
     * Enqueues this [chapter] to be deleted when [deletePendingChapters] is called. The download
     * manager handles persisting it across process deaths.
     */
    private fun enqueueDeleteReadChapters(chapter: ReaderChapter) {
        if (!chapter.chapter.read) return
        val manga = manga ?: return

        viewModelScope.launchNonCancellable {
            downloadManager.enqueueChaptersToDelete(listOf(chapter.chapter.toDomainChapter()!!), manga)
        }
    }

    /**
     * Deletes all the pending chapters. This operation will run in a background thread and errors
     * are ignored.
     */
    private fun deletePendingChapters() {
        viewModelScope.launchNonCancellable {
            downloadManager.deletePendingChapters()
        }
    }

    @Immutable
    data class State(
        val manga: Manga? = null,
        val initError: Throwable? = null,
        val viewerChapters: ViewerChapters? = null,
        val bookmarked: Boolean = false,
        val isLoadingAdjacentChapter: Boolean = false,
        val currentPage: Int = -1,
        val visiblePageIndices: Set<Int> = emptySet(),

        /**
         * Viewer used to display the pages (pager, webtoon, ...).
         */
        val viewer: Viewer? = null,
        val dialog: Dialog? = null,
        val menuVisible: Boolean = false,
        @IntRange(from = -100, to = 100) val brightnessOverlayValue: Int = 0,

        /**
         * 正在讀的這一章的即時翻譯進度（在 reader 角落顯示小指示器）。
         * null＝當前章不在翻譯佇列（沒排隊也沒在翻）→ 不顯示。
         * 由 [translationManager] 的佇列與當前章 id 併流算得（見 init 區塊）。
         */
        val liveTranslateProgress: LiveTranslateProgress? = null,
        /** One selected online page; never a whole-chapter download or translation queue. */
        val onlinePageProgress: LiveTranslateProgress? = null,
        val onlinePageIndex: Int? = null,
        val manuallyTranslatingPages: Set<ReaderPage> = emptySet(),
        val reRenderingPages: Set<ReaderPage> = emptySet(),
        /** Saved partial output on the selected page; this is not an active translation. */
        val onlinePagePartial: Boolean = false,
        /** Pending online translation download; used for Stop, never as translated-page progress. */
        val translationDownloadPending: Boolean = false,
        /** 引擎是否正在載入（~100MB）：reader 角落指示器顯示「引擎載入中…」（[eu.kanade.presentation.reader.ReaderLiveTranslateIndicator]）。 */
        val engineLoading: Boolean = false,

        /**
         * 當前章的夜讀狀態（有可切檔位的夜讀版／只有舊版單檔／沒有／不支援）。懸浮鈕據此決定檔位鈕可不可用，長按選單據此給
         * 「產生」或「以目前設定重新產生」。IO 掃描結果、由 [refreshNightAvailability] 更新。null＝還不知道（進閱讀器、
         * 換章後掃描完成前）：檔位鈕畫成灰、點了不反應，長按選單不給產生鈕。
         */
        val nightAvailability: NightAvailability? = null,
        /**
         * 當前章的夜讀版裡有舊規則產生的頁（app 更新改了夜讀規則；見 NightPages 的規則版本）：長按選單多給「更新夜讀版」。
         * 與 [nightAvailability] 同一次掃描；還不知道＝false。
         */
        val nightOutdated: Boolean = false,
        /** 當前章在夜讀佇列的進度（排隊或產生中）；null＝不在佇列（或失敗待重試）。 */
        val nightProgress: NightProgress? = null,
        val failureBanner: ReaderFailureBanner? = null,
    ) {
        val currentChapter: ReaderChapter?
            get() = viewerChapters?.currChapter

        val totalPages: Int
            get() = currentChapter?.pages?.size ?: -1

        fun canReadPageForAction(page: ReaderPage, status: Page.State = page.sourcePage.status): Boolean {
            val source = page.sourcePage
            val onlineBusy = onlinePageProgress != null &&
                onlinePageIndex == source.index &&
                source.chapter === currentChapter
            return status == Page.State.Ready &&
                source !in manuallyTranslatingPages &&
                source !in reRenderingPages &&
                !onlineBusy
        }
    }

    /**
     * 當前章在翻譯佇列中的進度快照（給 reader 內角落小指示器）。
     * [queued]＝true 表示僅排隊中（尚未開始翻、[done]/[total] 還未生效）；false＝翻譯中（[done]/[total] 有效）。
     */
    @Immutable
    data class LiveTranslateProgress(
        val done: Int,
        val total: Int,
        val queued: Boolean,
        val paused: Boolean = false,
    )

    /**
     * 當前章在夜讀佇列的進度快照（[running]＝產生中、false＝排隊中，[done]/[total] 還沒意義時都是 0）。
     * [paused]＝排隊中且被暫停 hold 住（單章、這本的夜讀組或夜讀 pool）。
     */
    @Immutable
    data class NightProgress(
        val done: Int,
        val total: Int,
        val running: Boolean,
        val paused: Boolean = false,
    ) {
        /**
         * 懸浮鈕進度環：null＝不畫（排隊中、暫停中：沒在動，畫一個停住的環像卡死）；[Float.NaN]＝不定進度（剛開跑、
         * 總頁數還不知道）；其餘 0..1。
         */
        val ring: Float?
            get() = when {
                !running -> null
                total <= 0 -> Float.NaN
                else -> (done.toFloat() / total).coerceIn(0f, 1f)
            }
    }

    @Immutable
    data class ReaderFailureBanner(
        val failureCode: TranslationFailureCode?,
        val failureHttpCode: Int? = null,
        val retryTarget: RetryTarget,
    )

    sealed interface RetryTarget {
        data class SinglePageTranslate(
            val page: ReaderPage,
            val loader: PageLoader? = page.chapter.pageLoader,
        ) : RetryTarget

        data class SinglePageReRender(
            val method: String,
            val page: ReaderPage,
            val loader: PageLoader,
            val uri: Uri,
            val allowReRender: Boolean = true,
        ) : RetryTarget

        data class ChapterQueue(
            val chapterId: Long,
            val kind: TranslationItem.Kind,
        ) : RetryTarget
    }

    /** Reader-only identity; none of these objects are serialized into an exported document. */
    data class ProcessingSummaryAnchor(
        val sessionId: Long,
        val originalPage: ReaderPage,
        val page: ReaderPage,
        val chapter: ReaderChapter,
        val pageLoader: PageLoader,
        val uri: Uri,
        val currentChapterAtOpen: ReaderChapter?,
        val currentPageAtOpen: Int,
        val selectedPageAtOpen: ReaderPage?,
        val selectionVersionAtOpen: Long,
        val onlineSelectedPage: ReaderPage?,
        val onlineRetryVersion: Long?,
        val onlineRefreshVersion: Long?,
    )

    sealed interface Dialog {
        data object Loading : Dialog
        data object Settings : Dialog
        data object ReadingModeSelect : Dialog
        data object OrientationModeSelect : Dialog
        data class PageActions(val page: ReaderPage) : Dialog

        data class ProcessingSummary(
            val details: PageProcessingDetails? = null,
            val isLoading: Boolean = true,
            val anchor: ProcessingSummaryAnchor? = null,
            val isPreparingExport: Boolean = false,
        ) : Dialog

        /** 重繪當頁去字法選擇對話框（帶著要重繪的頁）。 */
        data class ReRenderMethod(
            val page: ReaderPage,
            val loader: PageLoader,
            val uri: Uri,
            val allowReRender: Boolean = true,
        ) : Dialog {
            val isBound: Boolean get() = page.chapter.pageLoader === loader && !loader.isRecycled && page.uri == uri
        }

        /** Yakuyomi：reader 內章節清單（點章跳轉，不離開 reader）。 */
        data object ChapterList : Dialog

        /** 夜讀懸浮鈕點了不可用的檔位：「為這一話產生夜讀版？」[legacy]＝這章只有舊版單檔（文字改「重新產生」）。 */
        data class NightGenerateConfirm(val legacy: Boolean) : Dialog

        /** 線上章要夜讀：「這話要先下載才能產生夜讀版，要下載嗎？」（確認後 [startOnlineNightDownload]）。 */
        data object NightDownloadConfirm : Dialog
    }

    sealed interface Event {
        data object ReloadViewerChapters : Event
        data class ChapterLoadFailed(val error: Throwable) : Event

        /** Yakuyomi：自動偵測 webtoon 切閱讀模式後，重建 viewer（updateViewer + setChapters）。 */
        data object RebuildViewer : Event
        data object PageChanged : Event
        data class SetOrientation(val orientation: Int) : Event
        data class SetCoverResult(val result: SetAsCoverResult) : Event

        data class SavedImage(val result: SaveImageResult) : Event
        data class ShareImage(val uri: Uri, val page: ReaderPage) : Event
        data class CopyImage(val uri: Uri) : Event

        data class PrepareDiagnosticPicker(val token: String, val suggestedFileName: String) : Event
        data class DiagnosticSaved(val success: Boolean) : Event

        /** 開始重繪當頁（IO 約需數秒）：給 UI 提示「重繪中…」；頁面同時會顯示 per-page 轉圈圈。 */
        data object ReRenderStarted : Event

        /** 重繪當頁結果（true＝成功覆蓋並刷新／false＝無素材或失敗），給 UI 提示。 */
        data class ReRenderResult(val success: Boolean, val failureCode: TranslationFailureCode?) : Event

        /** Neither complete re-render materials nor a readable saved original are available. */
        data object ReRenderNoMaterials : Event

        data object OriginalPreviewUnavailable : Event

        /** 「翻譯這頁」拒絕：這頁已翻過、沒有原圖素材（頁檔就是譯圖），再翻沒有意義。什麼都沒動。 */
        data object TranslatePageNoOriginal : Event

        /** Saved original exists, but missing records cannot establish the displayed page's source. */
        data object TranslatePageSourceAmbiguous : Event

        /** 「翻譯這頁」沒翻：頁圖超過像素上限（[eu.kanade.tachiyomi.data.translation.PageSizeCap]），原圖沒動。 */
        data object TranslatePageTooLarge : Event

        /** 開始翻譯當頁（IO 約需數秒）：給 UI 提示「翻譯中…」；頁面同時會顯示 per-page 轉圈圈。 */
        data object TranslatePageStarted : Event

        /** 翻譯當頁結果（true＝成功覆蓋並刷新／false＝失敗），給 UI 提示。 */
        data class TranslatePageResult(
            val success: Boolean,
            val failureCode: TranslationFailureCode? = null,
            val failureHttpCode: Int? = null,
        ) : Event

        /** Saved successful regions remain visible while unread regions can be retried. */
        data object TranslatePagePartial : Event

        /** The current attempt safely kept/restored the source without applying a translation. */
        data class TranslatePageSkipped(val reason: PageProcessingReason?) : Event

        /** 已把當前章排入翻譯（已下載＝排佇列／線上＝觸發下載 + 標記待翻），給 UI 提示「已開始」。 */
        data object ChapterTranslateStarted : Event

        /** 已中止當前章翻譯（取消佇列項 / 中止進行中），給 UI 提示「已中止」。 */
        data object ChapterTranslateStopped : Event

        /** 已把當前章排入夜讀佇列（頁動作對話框「為這一話產生夜讀版」），給 UI 提示「已排入」。 */
        data object ChapterNightStarted : Event

        /** 夜讀模型（偵測器／人物分割）缺，給 UI 提示去下載模型。 */
        data object NightModelsUnavailable : Event

        /** 這章不支援夜讀（壓縮檔章、線上章）：提示要先下載成鬆散資料夾。 */
        data object NightUnsupported : Event

        /** 這章的夜讀版正在產生（點了不可用的檔位）：提示進度（[total] 為 0＝剛開跑、還不知道頁數，不顯示數字）。 */
        data class NightGenerating(val done: Int, val total: Int) : Event

        /** 這章已排入夜讀佇列、還沒輪到（點了不可用的檔位）。 */
        data object NightQueued : Event

        /** 這章在夜讀佇列裡、但被暫停 hold 住（點了不可用的檔位）。 */
        data object NightQueuePaused : Event

        /** 換了檔位、當前頁卻沒變（這頁在這一檔跟上一檔一樣）：懸浮鈕短暫提示。 */
        data object NightTierNoDifference : Event

        /** 線上章按了「下載」：開始下載，下載完會自動產生夜讀版。 */
        data object NightDownloadStarted : Event

        /** 線上章已經按過「下載」、還在下載（又點了灰色檔位鈕）：下載完會自動產生夜讀版。 */
        data object NightDownloadWaiting : Event

        /** 模型不可用（缺 / 舊版 v1 → v2 引擎載不動）→ 提示去設定下載/更新，別靜默或用 generic 失敗冒充。outdated=true＝有舊檔待更新。 */
        data class TranslateModelsUnavailable(val outdated: Boolean) : Event
    }

    companion object {
        /** 線上即時翻：偵測「下載完成（章目錄出現）」的輪詢間隔。權威信號＝目錄存在，1.5s 一次足夠即時又不耗 CPU。 */
        private const val ONLINE_DOWNLOAD_POLL_MS = 1_500L

        /** 線上即時翻：等下載完成的上限（逾時放棄重載、維持線上原圖；下載/翻譯仍可能在背景完成）。 */
        private const val ONLINE_DOWNLOAD_TIMEOUT_MS = 5 * 60 * 1_000L

        /** 夜讀檔位連點：只算最後一下（停 150 ms 才重畫）。 */
        private val NIGHT_TIER_DEBOUNCE = 150.milliseconds
    }
}

internal typealias QueueErrorKey = Triple<Long, TranslationItem.Kind, TranslationFailureCode?>

private data class FailureBannerScope(
    val currentChapterId: Long?,
    val currentLoader: PageLoader?,
    val currentPage: Int,
    val visibleIndices: Set<Int>,
    val queue: List<TranslationItem>,
)

private data class FailureBannerInputs(
    val pageBanner: ReaderViewModel.ReaderFailureBanner?,
    val dismissed: Set<QueueErrorKey>,
    val masterEnabled: Boolean,
    val nightEnabled: Boolean,
    val ocrPendingCompleted: ReaderViewModel.ChapterOcrPendingSnapshot?,
)

internal object ReaderFailureBannerPolicy {
    fun queueErrorKey(item: TranslationItem): QueueErrorKey =
        queueErrorKey(item.chapter.id, item.kind, item.failureCode)

    fun queueErrorKey(
        chapterId: Long,
        kind: TranslationItem.Kind,
        failureCode: TranslationFailureCode?,
    ): QueueErrorKey = Triple(chapterId, kind, failureCode ?: TranslationFailureCode.UNKNOWN)

    fun pruneDismissedQueueErrors(
        dismissed: Set<QueueErrorKey>,
        queue: List<TranslationItem>,
    ): Set<QueueErrorKey> {
        if (dismissed.isEmpty()) return dismissed
        val activeErrorKeys = queue.asSequence()
            .filter { it.status == TranslationItem.Status.ERROR }
            .mapTo(HashSet(), ::queueErrorKey)
        return if (dismissed.all { it in activeErrorKeys }) {
            dismissed
        } else {
            dismissed.filterTo(LinkedHashSet()) { it in activeErrorKeys }
        }
    }

    fun shouldPublishPageBanner(
        page: ReaderPage,
        loader: PageLoader?,
        currentChapterId: Long?,
        currentPage: Int,
        masterEnabled: Boolean,
        visiblePageIndices: Set<Int> = emptySet(),
    ): Boolean {
        if (!masterEnabled || currentChapterId == null || loader == null) return false
        val sourcePage = page.sourcePage
        if (sourcePage.chapter.chapter.id != currentChapterId) return false
        val effectiveVisibleIndices = visiblePageIndices.ifEmpty {
            if (currentPage > 0) setOf(currentPage - 1) else emptySet()
        }
        if (sourcePage.index !in effectiveVisibleIndices) return false
        if (loader.isRecycled || sourcePage.chapter.pageLoader !== loader) return false
        return true
    }

    fun shouldClearPageBannerOnOnlineProgress(
        stage: OnlineTranslatedPageLoader.Stage,
        result: PageTranslator.SinglePageResult?,
    ): Boolean = stage == OnlineTranslatedPageLoader.Stage.FINISHED && (
        result == PageTranslator.SinglePageResult.TRANSLATED ||
            result == PageTranslator.SinglePageResult.PARTIAL ||
            result == PageTranslator.SinglePageResult.SKIPPED
        )

    fun resolveBanner(
        currentChapterId: Long?,
        currentPage: Int,
        queue: List<TranslationItem>,
        pageBanner: ReaderViewModel.ReaderFailureBanner?,
        dismissed: Set<QueueErrorKey>,
        masterEnabled: Boolean,
        nightEnabled: Boolean,
        ocrPendingCompletedPageIndices: Set<Int>? = null,
        visiblePageIndices: Set<Int> = emptySet(),
    ): ReaderViewModel.ReaderFailureBanner? {
        if (pageBanner != null) {
            val (page, loader) = when (val target = pageBanner.retryTarget) {
                is ReaderViewModel.RetryTarget.SinglePageTranslate -> target.page to target.loader
                is ReaderViewModel.RetryTarget.SinglePageReRender -> target.page to target.loader
                is ReaderViewModel.RetryTarget.ChapterQueue -> null to null
            }
            if (
                page != null &&
                shouldPublishPageBanner(
                    page,
                    loader,
                    currentChapterId,
                    currentPage,
                    masterEnabled,
                    visiblePageIndices,
                )
            ) {
                return pageBanner
            }
        }
        val effectiveVisibleIndices = visiblePageIndices.ifEmpty {
            if (currentPage > 0) setOf(currentPage - 1) else emptySet()
        }
        val currentPagesConfirmedComplete = ocrPendingCompletedPageIndices != null &&
            effectiveVisibleIndices.isNotEmpty() &&
            effectiveVisibleIndices.all { it in ocrPendingCompletedPageIndices }
        val queueError = currentChapterId?.let { id ->
            queue.firstOrNull { item ->
                item.chapter.id == id &&
                    item.status == TranslationItem.Status.ERROR &&
                    (if (item.kind == TranslationItem.Kind.NIGHT) nightEnabled else masterEnabled) &&
                    queueErrorKey(item) !in dismissed &&
                    !(
                        item.kind == TranslationItem.Kind.TRANSLATE &&
                            item.failureCode == TranslationFailureCode.OCR_PENDING &&
                            currentPagesConfirmedComplete
                        )
            }
        }
        if (queueError != null) {
            return ReaderViewModel.ReaderFailureBanner(
                failureCode = queueError.failureCode ?: TranslationFailureCode.UNKNOWN,
                failureHttpCode = queueError.failureHttpCode,
                retryTarget = ReaderViewModel.RetryTarget.ChapterQueue(queueError.chapter.id, queueError.kind),
            )
        }
        return null
    }
}

/**
 * Lock-free off-main I/O boundary for chapter activation and explicit restart.
 * Ensures disk/SAF/CBZ checks never execute on Main or while holding `onlineTranslationLock`,
 * and re-validates `stopVersion` under the lock before mutating state or enqueuing work.
 */
internal object ReaderChapterTranslationActivation {
    suspend fun runGuardedByStopVersion(
        lock: Any,
        readStopVersionLocked: () -> Long?,
        evaluateOffMain: suspend () -> Boolean,
        commitLocked: (Long) -> Unit,
    ): Boolean {
        val stopVersion = synchronized(lock) { readStopVersionLocked() } ?: return false
        val eligible = withIOContext { evaluateOffMain() }
        if (!eligible) return false
        return synchronized(lock) {
            if (readStopVersionLocked() != stopVersion) return@synchronized false
            commitLocked(stopVersion)
            true
        }
    }
}
