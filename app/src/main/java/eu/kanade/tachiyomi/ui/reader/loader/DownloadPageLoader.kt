package eu.kanade.tachiyomi.ui.reader.loader

import android.app.Application
import android.net.Uri
import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.data.database.models.toDomainChapter
import eu.kanade.tachiyomi.data.download.DownloadManager
import eu.kanade.tachiyomi.data.download.DownloadProvider
import eu.kanade.tachiyomi.data.translation.PageTranslator
import eu.kanade.tachiyomi.data.translation.TranslationCache
import eu.kanade.tachiyomi.data.translation.TranslationManager
import eu.kanade.tachiyomi.data.translation.toGlossaryKey
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.online.HttpSource
import eu.kanade.tachiyomi.ui.reader.model.ReaderChapter
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import eu.kanade.tachiyomi.util.storage.findChildFileByUri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import mihon.core.archive.archiveReader
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.translation.service.TranslationPreferences
import uy.kohesive.injekt.injectLazy

/**
 * Loader used to load a chapter from the downloaded chapters.
 */
internal class DownloadPageLoader(
    private val chapter: ReaderChapter,
    private val manga: Manga,
    private val source: Source,
    private val downloadManager: DownloadManager,
    private val downloadProvider: DownloadProvider,
) : PageLoader(), NightPageSource {

    private val context: Application by injectLazy()
    private val translationCache: TranslationCache by injectLazy()
    private val translationManager: TranslationManager by injectLazy()
    private val translationPreferences: TranslationPreferences by injectLazy()
    private val pageTranslator by lazy { PageTranslator(context) }

    @Volatile
    private var loadedPages: List<ReaderPage> = emptyList()
    private var storedController: StoredPageTranslationController? = null

    /** Archives have no independent writable page URI. HTTP loose pages own selection work only. */
    val selectedTranslationController: SelectedPageTranslationController?
        get() = synchronized(this) {
            if (source !is HttpSource || night?.chapterDir == null || isRecycled) {
                return@synchronized null
            }
            storedController ?: StoredPageTranslationController(
                owner = this,
                owns = { page ->
                    val target = page.sourcePage
                    target.chapter === chapter && chapter.pageLoader === this &&
                        loadedPages.any { it.sourcePage === target || it === target }
                },
                identity = { it.sourcePage.uri?.toString() },
                resolve = ::resolveStoredPage,
                completed = { stored ->
                    pageTranslator.isPageTranslated(stored.chapterDir, checkNotNull(stored.pageFile.name))
                },
                pending = { page ->
                    // Untouched chapters need no page inventory or translator construction.
                    if (night?.chapterDir?.findFile(".yakuyomi")?.isDirectory == true) {
                        resolveStoredPage(page)?.let { stored ->
                            PageTranslator.hasPendingOcr(context, stored.chapterDir, stored.pageFile)
                        } == true
                    } else {
                        false
                    }
                },
                pendingEnabled = { translationPreferences.translationMasterEnabled.get() },
                translate = { stored, manual ->
                    val directory = stored.chapterDir
                    val hadNight = translationManager.chapterHasNightBeforePage(directory)
                    val outcome = pageTranslator.translateSinglePageDetailed(
                        directory,
                        manga.toGlossaryKey(),
                        checkNotNull(stored.pageFile.name),
                        if (manual) {
                            translationPreferences.inpaintMethod.get()
                        } else {
                            translationManager.liveInpaintMethod()
                        },
                    )
                    if (outcome.result == PageTranslator.SinglePageResult.TRANSLATED ||
                        outcome.result == PageTranslator.SinglePageResult.PARTIAL ||
                        (outcome.result == PageTranslator.SinglePageResult.SKIPPED && outcome.displayChanged)
                    ) {
                        translationCache.invalidate(manga.id)
                        chapter.chapter.toDomainChapter()?.let {
                            translationManager.queueNightAfterPage(manga, it, hadNight)
                        }
                    }
                    outcome
                },
                refresh = { page, outcome ->
                    withContext(Dispatchers.Main.immediate) {
                        val target = page.sourcePage
                        if (!isRecycled && chapter.pageLoader === this@DownloadPageLoader &&
                            loadedPages.any { it.sourcePage === target || it === target }
                        ) {
                            val clearPreview = outcome?.result == PageTranslator.SinglePageResult.TRANSLATED ||
                                outcome?.result == PageTranslator.SinglePageResult.PARTIAL ||
                                (outcome?.result == PageTranslator.SinglePageResult.SKIPPED && outcome.displayChanged)
                            val previewWasShowing = target.isOriginalPreview
                            if (clearPreview) target.clearOriginalPreview()
                            target.status = Page.State.Ready
                            if (!clearPreview || !previewWasShowing) target.reload()
                            if (page !== target) {
                                page.status = Page.State.Ready
                            }
                        }
                    }
                },
            ).also { storedController = it }
        }

    val isArchive: Boolean get() = synchronized(this) { archivePageLoader != null }

    internal val looseChapterDir: UniFile?
        get() = synchronized(this) { night?.chapterDir }

    internal fun archiveCompletedPageIndices(): Set<Int>? {
        val archive = synchronized(this) { archivePageLoader } ?: return null
        return archive.completedPageIndices()
    }

    private fun resolveStoredPage(page: ReaderPage): OnlineTranslatedPageLoader.StoredPage? {
        val target = page.sourcePage
        val directory = night?.chapterDir ?: return null
        val uri = target.uri ?: return null
        val file = directory.findChildFileByUri(uri) ?: return null
        return OnlineTranslatedPageLoader.StoredPage(directory, file)
    }

    /**
     * 夜讀顯示端（檔位查找、檔名快取、每頁送出的檔名）：stream lambda 每次解碼都經它決定送夜讀檔還是原圖 →
     * 切換開關或檔位後 reload 立即生效。
     */
    @Volatile
    private var night: NightPageStreams? = NightPageStreams()

    private val pageListMutex = Mutex()
    private var archivePageLoader: ArchivePageLoader? = null

    /** 壓縮檔章（CBZ…）不支援夜讀：夜讀檔要逐檔落在 `<章>/.yakuyomi/`，壓縮檔內取不到。 */
    override val nightStreams: NightPageStreams?
        get() = synchronized(this) { night }

    override var isLocal: Boolean = true

    override suspend fun getPages(): List<ReaderPage> = pageListMutex.withLock {
        synchronized(this) { check(!isRecycled) }
        val dbChapter = chapter.chapter
        val chapterPath = downloadProvider.findReadableDownloadedChapterDir(
            dbChapter.name,
            dbChapter.scanlator,
            dbChapter.url,
            manga.title,
            source,
        )
        val file = chapterPath?.takeIf { it.isFile }
        currentCoroutineContext().ensureActive()
        synchronized(this) { check(!isRecycled) }
        val candidate = file?.let { ArchivePageLoader(it.archiveReader(context)) }
        var installed = false
        try {
            val nextNight = if (candidate == null) {
                NightPageStreams().apply { chapterDir = chapterPath?.takeIf { it.isDirectory } }
            } else {
                null
            }
            val pages = candidate?.getPages() ?: getPagesFromDirectory(checkNotNull(nextNight))
            currentCoroutineContext().ensureActive()
            val previous = synchronized(this) {
                check(!isRecycled)
                // Revoke the old selection but let its writes drain on the same controller as the new pages.
                storedController?.stop()
                loadedPages = pages
                night = nextNight
                val old = archivePageLoader
                archivePageLoader = candidate
                installed = true
                old
            }
            previous?.recycle()
            pages
        } finally {
            if (!installed) candidate?.recycle()
        }
    }

    override fun recycle() {
        val previous = synchronized(this) {
            if (isRecycled) return
            super.recycle()
            storedController?.recycle()
            storedController = null
            loadedPages = emptyList()
            night = null
            archivePageLoader.also { archivePageLoader = null }
        }
        previous?.recycle()
    }

    /**
     * 鬆散夾章的頁。章節夾（[NightPageStreams.chapterDir]）由 [getPages] 解析的下載夾提供：SAF 文件 URI 用
     * `UniFile.fromUri` 建出的物件 **parentFile 為 null**（只有 file:// 的 RawFile 拿得到 parent），所以不能只靠
     * parentFile；退化才試它。頁檔名要時才算（SAF 上取名字是一次查詢）、算一次就快取；開關關著時連名字都不取。
     */
    private fun getPagesFromDirectory(night: NightPageStreams): List<ReaderPage> {
        val pages = downloadManager.buildPageList(source, manga, chapter.chapter.toDomainChapter()!!)
        return pages.map { page ->
            val uri = page.uri ?: Uri.EMPTY
            night.registerSource(page.index) { UniFile.fromUri(context, uri) }
            ReaderPage(page.index, page.url, page.imageUrl) {
                // 夜讀：每次解碼都重查（開關 + 檔位 + 夜讀檔是否存在）——切換後 reload 立即生效，夜讀佇列後來才產出的檔也接得到。
                night.open(
                    page.index,
                    dirFallback = { UniFile.fromUri(context, uri)?.parentFile },
                ) { context.contentResolver.openInputStream(uri)!! }
            }.apply {
                this.uri = uri // Preserve file identity; an index can shift when other image formats are present.
                status = Page.State.Ready
            }
        }.also { runCatching { night.refresh() } }
    }

    override suspend fun loadPage(page: ReaderPage) {
        synchronized(this) { archivePageLoader }?.loadPage(page)
    }

    /**
     * 重繪後刷新單頁（讓覆蓋後的新圖「即時」上畫，不必離開章節重進）。
     *
     * 根因：本 loader 跟 [HttpPageLoader] 不同，**沒有 async queue / consumer**——`loadPage` 對目錄頁
     * 等於 no-op（頁在 [getPages] 就已是 [Page.State.Ready]）。所以單純把狀態設成 [Page.State.Queue]
     * 不會有人把它推回 Ready，頁會卡在轉圈圈；而 holder 的 `statusFlow.collectLatest { Ready -> setImage() }`
     * 只在「**重新**發出 Ready」時才會再 decode 一次（StateFlow 同值不重發）。
     *
     * 解法：在這裡直接驅動一次 `→ Ready` 轉換來觸發 holder 重 decode。頁的 `stream` 每次都重開檔案
     * （目錄頁＝`openInputStream(uri)`），所以讀到的是覆蓋後的新位元組；SSIV `setImage` 會整個 reset、
     * 不留舊 bitmap，故無快取殘影（目錄頁走 `BufferedSource` 直接 decode、無 Coil 記憶體快取）。
     *
     * 注意呼叫端（[eu.kanade.tachiyomi.ui.reader.ReaderViewModel.reRenderPage]）已先把狀態設成 Queue 並在
     * 數秒 IO 期間維持（轉圈圈當「重繪中」指示，且保證 Queue 確實被 collect 到），所以這裡設 Ready 必為
     * 真正的 Queue→Ready 轉換 → 觸發重 decode。即使在其他狀態（如錯誤重試鈕）呼叫，只要不是已在 Ready，
     * 設 Ready 同樣是真轉換、會重 decode；最壞情況（本已 Ready）才不重畫，不致出錯。
     */
    override fun retryPage(page: ReaderPage) {
        if (isRecycled) return
        val target = page.sourcePage
        target.status = Page.State.Ready
        target.reload()
        if (page !== target) {
            page.status = Page.State.Ready
            page.reload()
        }
    }
}
