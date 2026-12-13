package eu.kanade.tachiyomi.ui.capture

import android.app.Application
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.hippo.unifile.UniFile
import dev.icerock.moko.resources.StringResource
import eu.kanade.tachiyomi.data.translation.LocalChapterStorage
import eu.kanade.tachiyomi.data.translation.PageTranslator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.domain.manga.interactor.NetworkToLocalManga
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.storage.service.StorageManager
import tachiyomi.i18n.MR
import tachiyomi.source.local.LocalSource
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.IOException
import java.util.Locale

/*
 * Yakuyomi 擷取漫畫：連續截圖「停止」後的**確認模式**。
 *
 * ★ 2026-07 重構：這裡**不再是獨立 Screen**。確認頁被拆成「model（本檔）＋ 一個 composable 面板
 * （[eu.kanade.presentation.capture.CaptureReviewScreenContent]）」，由 [CaptureScreen] 以 [CaptureMode]
 * 模式切換的方式疊在**常駐的 WebView 之上**——推獨立 Screen 會讓 CaptureScreen 的 composition 被 dispose、
 * WebView 連同捲動/登入/JS 狀態一併重建（「繼續擷取」回去變 about:blank）。model 的邏輯（掃圖/
 * 刪選取/放棄 session/插入/重截/儲存）原封不動沿用，只是改成可 [configure] 重設書名/章名/session 頁碼。
 *
 * 純檢視 + 剔除壞頁 + 儲存：掃 `<local>/<書名>/<章名>/` 下的截圖，3 欄網格 + 順序標號 + 勾選刪除，
 * 網格按閱讀順序標號；儲存時保留檔名以及繫於檔名的原圖和翻譯素材。
 * 只操作該書/章夾內的圖檔，不碰別處。
 */

/**
 * 確認頁一張截圖：底層 [UniFile] + 顯示名 + 該頁記錄的網址 [url]（讀同名 `.url` sidecar，沒有＝null）。
 * [uri] 字串當網格 key / 選取集合的元素。
 */
data class CapturePage(val file: UniFile, val name: String, val url: String? = null) {
    val uri: String = file.uri.toString()
}

/**
 * 確認頁狀態：載入中 / 目前頁清單 / 已勾選（uri 字串集合）/ 儲存中。
 * [reloadKey] 每次重掃遞增，供縮圖破 coil 快取（重截同檔名覆蓋後顯示新圖，不留舊快取殘影）。
 * [sessionPageCount]＝本次連續截圖存下的頁數（>0 才顯示「放棄這次截圖」），由 [CaptureReviewViewModel.configure] 設。
 * [stopReason]/[stopDetail]＝連續擷取**自己**停下來的原因（按停止進來＝null）：頂端顯示一行提示，
 * 讓使用者知道「為什麼突然跳到這裡」（尤其是存檔失敗那種以前完全無聲的情況）。
 */
data class CaptureReviewState(
    val loading: Boolean = true,
    val pages: List<CapturePage> = emptyList(),
    val selected: Set<String> = emptySet(),
    val saving: Boolean = false,
    val reloadKey: Int = 0,
    val sessionPageCount: Int = 0,
    val stopReason: CaptureStopReason? = null,
    val stopDetail: CaptureSaveError? = null,
)

/**
 * 一次性事件（由 [CaptureScreen] 收）：
 * - [OpenManga]＝儲存完成 → 離開整個擷取畫面、跳該 local 漫畫詳情（此時 WebView 才銷毀）。
 * - [Back]＝結束確認模式回到擷取模式（放棄這次截圖後）。
 * - [Error]＝出錯了但**留在確認頁**（例：儲存時找不到 local 漫畫）→ 畫面層吐一則訊息，使用者可重試。
 * - [ReCapture] / [Insert]＝切到單張擷取模式（WebView 原地不動、只在該頁有記網址時 loadUrl 過去）。
 */
sealed interface CaptureReviewEvent {
    data class OpenManga(val mangaId: Long) : CaptureReviewEvent
    data object Back : CaptureReviewEvent
    data class Error(val messageRes: StringResource) : CaptureReviewEvent
    data class ReCapture(val target: ReCaptureTarget) : CaptureReviewEvent
    data class Insert(val target: InsertTarget) : CaptureReviewEvent
}

class CaptureReviewViewModel(
    private val storageManager: StorageManager = Injekt.get(),
    private val networkToLocalManga: NetworkToLocalManga = Injekt.get(),
    // 寫整章 meta（.yakuyomi_meta.json）需 context 開截斷串流（見 [writeMeta]）。
    private val context: Application = Injekt.get(),
) : ViewModel() {

    // ★ 改成 var：本 model 的實例跟著常駐的 CaptureScreen 活著（不再每次進確認頁 new 一個），
    // 進入確認模式時由 [configure] 設定當下的書名/章名/本次 session 頁碼。
    private var book = CaptureFolder("")
    private val safeBook get() = book.folderName
    private var chapter = CaptureFolder("")
    private val safeChapter get() = chapter.folderName

    // 本次連續截圖存下的頁碼（供 [discardSession] 只刪這批）。
    private var sessionPages: List<Int> = emptyList()

    private val _state = MutableStateFlow(CaptureReviewState())
    val state: StateFlow<CaptureReviewState> = _state.asStateFlow()

    private val _events = Channel<CaptureReviewEvent>()
    val events = _events.receiveAsFlow()
    private var loadJob: Job? = null
    private var loadGeneration: Long = 0L

    /**
     * 進入確認模式前設定目標章夾與本次 session 頁碼，並重掃該章夾。
     * 每次由 [CaptureScreen] 切到 [CaptureMode.REVIEW] 時呼叫（含連續截圖停止、單張重截/插入完成後回來）。
     * 重設勾選（上一輪的選取不該殘留），[loadPages] 會把 loading 關掉並帶新的 reloadKey 破縮圖快取。
     */
    internal fun configure(
        book: CaptureFolder,
        chapter: CaptureFolder,
        sessionPages: List<Int>,
        stopReason: CaptureStopReason? = null,
        stopDetail: CaptureSaveError? = null,
    ) {
        loadJob?.cancel()
        loadGeneration++
        this.book = book
        this.chapter = chapter
        this.sessionPages = sessionPages.toList()
        _state.update {
            CaptureReviewState(
                loading = true,
                reloadKey = it.reloadKey,
                sessionPageCount = this.sessionPages.size,
                stopReason = stopReason,
                stopDetail = stopDetail,
            )
        }
        loadPages()
    }

    /** 定位 `<local>/<safeBook>/<safeChapter>/`（任一層缺 → null）。 */
    private fun chapterDir(
        targetBook: CaptureFolder = book,
        targetChapter: CaptureFolder = chapter,
    ): UniFile? =
        storageManager.getLocalSourceDirectory()
            ?.let { targetBook.directory(it) }
            ?.let { targetChapter.directory(it) }

    /**
     * 掃該章夾內的圖檔（png/jpg/webp）、按閱讀器相同的自然順序排序。
     * 網址先讀整章 meta（`.yakuyomi_meta.json`，[readMeta] 一次）→ 每頁 `map[basename]`；
     * meta 沒有該頁 → **fallback** 讀舊 `NNN.url` sidecar（相容既有那批、不用重截）；都無＝null。
     */
    private fun scanPages(dir: UniFile): List<CapturePage> {
        val files = dir.listFiles().orEmpty()
        val meta = readMeta(dir)
        return sortedCapturePages(files)
            .map { file ->
                val base = file.name.orEmpty().substringBeforeLast('.')
                val url = meta[base]
                    ?: files.firstOrNull { it.name == "$base.url" }
                        ?.let { sidecar ->
                            try {
                                readCaptureSidecarUrl(dir, sidecar, "$base.url")
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Error) {
                                throw e
                            } catch (_: Exception) {
                                null
                            }
                        }
                CapturePage(file, file.name.orEmpty(), url)
            }
    }

    fun loadPages() {
        loadJob?.cancel()
        val generation = ++loadGeneration
        val targetBook = book
        val targetChapter = chapter
        loadJob = viewModelScope.launch {
            val pages = withIOContext {
                chapterDir(targetBook, targetChapter)?.let(::scanPages).orEmpty()
            }
            if (generation != loadGeneration) return@launch
            _state.update { s ->
                val uris = pages.map { it.uri }.toSet()
                s.copy(
                    loading = false,
                    pages = pages,
                    selected = s.selected.intersect(uris),
                    reloadKey = s.reloadKey + 1,
                )
            }
        }
    }

    /** 對某頁發起重截：帶該頁記錄的網址 [CapturePage.url] + 章夾定位 + 檔名，切到單張擷取模式（僅 .png 頁支援）。 */
    fun reCapture(page: CapturePage) {
        if (_state.value.saving) return
        if (!page.name.endsWith(".png", ignoreCase = true)) return
        val index = _state.value.pages.indexOf(page)
        if (index < 0) return
        viewModelScope.launch {
            _events.send(
                CaptureReviewEvent.ReCapture(
                    ReCaptureTarget(
                        page.url,
                        safeBook,
                        safeChapter,
                        page.name,
                        index + 1,
                    ),
                ),
            )
        }
    }

    /**
     * 在某頁前/後插入一張新截圖：算出插入位置頁碼（before＝該頁頁碼 N、after＝N+1）→ 切到單張擷取模式，
     * 並帶被長按那頁的網址 [CapturePage.url]（有記網址才 loadUrl 過去、否則 WebView 保持現狀讓使用者自己捲）。
     * 以目前的閱讀順序顯示頁碼，存檔時依目標檔名定位。
     */
    fun insert(page: CapturePage, before: Boolean) {
        if (_state.value.saving) return
        val index = _state.value.pages.indexOf(page)
        if (index < 0) return
        val pageNo = index + 1
        val insertAt = if (before) pageNo else pageNo + 1
        viewModelScope.launch {
            _events.send(
                CaptureReviewEvent.Insert(InsertTarget(safeBook, safeChapter, insertAt, page.url, page.name, before)),
            )
        }
    }

    /** 切換某頁的勾選（要刪的）。 */
    fun toggleSelection(uri: String) {
        if (_state.value.saving) return
        _state.update { s ->
            val sel = s.selected.toMutableSet()
            if (!sel.add(uri)) sel.remove(uri)
            s.copy(selected = sel)
        }
    }

    fun deleteSelected() {
        val state = _state.value
        if (state.saving || state.loading) return
        val targets = state.pages.filter { it.uri in state.selected }.map { it.name }
        if (targets.isEmpty()) return
        val targetBook = book
        val targetChapter = chapter
        _state.update { it.copy(saving = true) }
        viewModelScope.launch {
            try {
                if (!deletePages(targets, targetBook, targetChapter)) {
                    _events.send(CaptureReviewEvent.Error(MR.strings.capture_review_save_failed))
                }
            } finally {
                _state.update { it.copy(saving = false) }
            }
            if (book == targetBook && chapter == targetChapter) {
                loadPages()
            }
        }
    }

    fun discardSession() {
        val state = _state.value
        if (state.saving) return
        val names = sessionPages.distinct().map { "%03d.png".format(Locale.US, it) }
        val targetBook = book
        val targetChapter = chapter
        _state.update { it.copy(saving = true) }
        viewModelScope.launch {
            var deleted = false
            try {
                deleted = deletePages(names, targetBook, targetChapter)
                if (deleted) {
                    _events.send(CaptureReviewEvent.Back)
                } else {
                    _events.send(CaptureReviewEvent.Error(MR.strings.capture_review_save_failed))
                }
            } finally {
                _state.update { it.copy(saving = false) }
            }
            if (!deleted && book == targetBook && chapter == targetChapter) {
                loadPages()
            }
        }
    }

    private suspend fun deletePages(
        names: List<String>,
        targetBook: CaptureFolder = book,
        targetChapter: CaptureFolder = chapter,
    ): Boolean = withIOContext {
        val dir = chapterDir(targetBook, targetChapter) ?: return@withIOContext false
        val translator = PageTranslator(context)
        editCapturedChapter(targetBook.folderName, targetChapter.folderName) {
            var succeeded = true
            val removed = mutableSetOf<String>()
            for (name in names) {
                try {
                    if (translator.deleteCapturedPage(dir, name)) removed.add(name.substringBeforeLast('.'))
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    succeeded = false
                }
            }
            if (removed.isEmpty()) return@editCapturedChapter succeeded
            val files = dir.listFiles() ?: return@editCapturedChapter false
            val surviving = files.filter { it.isFile && translator.isReaderPageImageName(it.name) }
                .mapTo(hashSetOf()) { it.name.orEmpty().substringBeforeLast('.').lowercase() }
            val deletedUrls = mutableMapOf<String, String?>()
            for (stem in removed) {
                if (stem.lowercase() in surviving) continue
                val sidecar = files.firstOrNull { it.name == "$stem.url" }
                val deletedSidecar = sidecar == null || LocalChapterStorage.deleteContainedFile(
                    dir,
                    sidecar,
                    "$stem.url",
                    allowDotFile = false,
                )
                if (!deletedSidecar) {
                    succeeded = false
                }
                deletedUrls[stem] = null
            }
            val urlsSaved = deletedUrls.isEmpty() || updateMetaUrls(context, dir, deletedUrls)
            succeeded && urlsSaved
        }
    }

    /** Page names identify retained originals and OCR state. Review only numbers the visible grid. */
    fun save() {
        if (_state.value.saving || _state.value.loading) return
        val targetBook = book
        val targetChapter = chapter
        _state.update { it.copy(saving = true) }
        viewModelScope.launch {
            val mangaId = withIOContext {
                chapterDir(targetBook, targetChapter)?.let { findLocalMangaId(targetBook) }
            }
            if (mangaId != null) {
                _events.send(CaptureReviewEvent.OpenManga(mangaId))
            } else {
                _state.update { it.copy(saving = false) }
                _events.send(CaptureReviewEvent.Error(MR.strings.capture_review_save_failed))
            }
        }
    }

    /**
     * 找該 local 漫畫並取 id：LocalSource 的 manga url ＝書名夾名（[safeBook]）。
     * [NetworkToLocalManga] 依 (source, url) 找既有列，沒有就插一列並回傳帶 id 的 [Manga]。
     */
    private suspend fun findLocalMangaId(targetBook: CaptureFolder = book): Long? = try {
        val manga = Manga.create().copy(url = targetBook.folderName, title = targetBook.title, source = LocalSource.ID)
        networkToLocalManga(manga).id
    } catch (e: CancellationException) {
        throw e
    } catch (e: Error) {
        throw e
    } catch (_: Exception) {
        null
    }
}

internal const val MAX_CAPTURE_SIDECAR_BYTES = 64 * 1024

internal fun readCaptureSidecarUrl(dir: UniFile, file: UniFile, expectedName: String): String? {
    LocalChapterStorage.requireContainedFile(
        dir,
        file,
        expectedName = expectedName,
        allowDotFile = false,
        message = "Invalid capture sidecar file: $expectedName",
    )
    val expectedSize = file.length()
    if (expectedSize > MAX_CAPTURE_SIDECAR_BYTES) {
        throw IOException("Capture sidecar exceeds maximum size ($MAX_CAPTURE_SIDECAR_BYTES bytes)")
    }
    val input = LocalChapterStorage.openInputStreamNoFollow(file)
        ?: throw IOException("Cannot open capture sidecar: $expectedName")
    val bytes = input.use { LocalSource.readBoundedMetadataBytes(it, MAX_CAPTURE_SIDECAR_BYTES) }
    return sanitizeCaptureWebUrl(bytes.toString(Charsets.UTF_8).trim())
}
