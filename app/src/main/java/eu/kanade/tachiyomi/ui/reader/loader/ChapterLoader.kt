package eu.kanade.tachiyomi.ui.reader.loader

import android.content.Context
import eu.kanade.tachiyomi.data.database.models.toDomainChapter
import eu.kanade.tachiyomi.data.download.DownloadManager
import eu.kanade.tachiyomi.data.download.DownloadProvider
import eu.kanade.tachiyomi.data.translation.TranslationEngineService
import eu.kanade.tachiyomi.data.translation.TranslationManager
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.online.HttpSource
import eu.kanade.tachiyomi.ui.reader.model.ReaderChapter
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.sync.withLock
import mihon.core.archive.archiveReader
import mihon.core.archive.epubReader
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.category.interactor.GetCategories
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.source.model.StubSource
import tachiyomi.domain.translation.service.TranslationPreferences
import tachiyomi.i18n.MR
import tachiyomi.source.local.LocalSource
import tachiyomi.source.local.io.Format
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

/**
 * Loader used to retrieve the [PageLoader] for a given chapter.
 */
class ChapterLoader(
    private val context: Context,
    private val downloadManager: DownloadManager,
    private val downloadProvider: DownloadProvider,
    private val manga: Manga,
    private val source: Source,
) {

    /** The source already bound to this reader, without a new SourceManager lookup. */
    internal val sourceForDiagnostics: Source get() = source

    // 即時翻譯（reader 邊讀邊翻）所需：偏好（開關 + 分類過濾）+ 常駐引擎服務（就緒檢查）。Injekt 取 process singleton。
    private val translationPreferences: TranslationPreferences = Injekt.get()
    private val translationEngineService: TranslationEngineService = Injekt.get()
    private val translationManager: TranslationManager = Injekt.get()

    // 即時翻譯分類過濾：用書庫分類（包含/排除）決定哪些書要即時翻（鏡射下載「新章分類」）。suspend 取分類。
    private val getCategories: GetCategories = Injekt.get()

    /**
     * Publishes a loader together with its validated pages. Concurrent requests reuse a successful load.
     */
    suspend fun loadChapter(chapter: ReaderChapter, requireReference: Boolean = false) {
        val generation = chapter.captureLoadGeneration(requireReference)
        chapter.loadMutex.withLock {
            var candidate: PageLoader? = null
            try {
                // Releasing the chapter can cancel page enumeration independently of the caller.
                val pages = coroutineScope {
                    if (!chapter.beginLoad(generation, coroutineContext.job)) return@coroutineScope null
                    withIOContext {
                        logcat { "Loading pages for ${chapter.chapter.name}" }
                        val loader = getPageLoader(chapter)
                        candidate = loader
                        ensureActive()
                        val pages = loader.getPages().onEach { it.chapter = chapter }
                        if (pages.isEmpty()) throw Exception(context.stringResource(MR.strings.page_list_empty_error))
                        pages
                    }
                } ?: return
                currentCoroutineContext().ensureActive()
                chapter.publishPages(generation, checkNotNull(candidate), pages)
            } catch (e: Throwable) {
                runCatching { candidate?.recycle() }.exceptionOrNull()?.let(e::addSuppressed)
                chapter.failLoad(generation, e)
                throw e
            }
        }
    }

    /**
     * Returns the page loader to use for this [chapter].
     *
     * suspend：[shouldTranslateLive] 的分類過濾需 `getCategories.await`（suspend）。唯一呼叫端是 [loadChapter]
     * 的 `withIOContext` 區塊，已在 suspend 環境，故改 suspend 無副作用。
     */
    private suspend fun getPageLoader(chapter: ReaderChapter): PageLoader {
        val dbChapter = chapter.chapter
        val isDownloaded = downloadManager.isChapterDownloaded(
            dbChapter.name,
            dbChapter.scanlator,
            dbChapter.url,
            manga.title,
            manga.source,
            skipCache = true,
        )
        val base = when {
            isDownloaded -> DownloadPageLoader(
                chapter,
                manga,
                source,
                downloadManager,
                downloadProvider,
            )
            source is LocalSource -> source.getFormat(chapter.chapter, manga.url).let { format ->
                when (format) {
                    is Format.Directory -> DirectoryPageLoader(format.file)
                    is Format.Archive -> ArchivePageLoader(format.file.archiveReader(context))
                    is Format.Epub -> EpubPageLoader(format.file.epubReader(context))
                }
            }
            source is HttpSource -> HttpPageLoader(chapter, source)
            source is StubSource -> error(context.stringResource(MR.strings.source_not_installed, source.toString()))
            else -> error(context.stringResource(MR.strings.loader_not_implemented_error))
        }
        // HTTP image prefetch remains HTTP-only. The wrapper may capture/translate only a page
        // explicitly selected by ReaderViewModel, and never registers a downloaded chapter.
        return try {
            when {
                base is HttpPageLoader -> OnlineTranslatedPageLoader(base, chapter, manga, context)
                // Downloaded HTTP pages translate only after page selection.
                source is HttpSource -> base
                shouldTranslateLive(chapter, isDownloaded) ->
                    TranslatingPageLoader(base, chapter, manga, source, downloadProvider, translationManager)
                else -> base
            }
        } catch (e: Throwable) {
            runCatching(base::recycle).exceptionOrNull()?.let(e::addSuppressed)
            throw e
        }
    }

    /**
     * Retain automatic managed chapter work for stored non-HTTP sources only. HTTP sources use
     * page selection even after a loose chapter has been downloaded. Their archives require an
     * explicit whole-chapter action because archive entries have no independently writable URI.
     */
    suspend fun shouldTranslateLive(chapter: ReaderChapter, isDownloaded: Boolean): Boolean {
        if (source is HttpSource) return false
        if (!isDownloaded) return false
        if (!translationPreferences.translationMasterEnabled.get()) return false
        if (!translationPreferences.liveTranslate.get()) return false
        if (!translationEngineService.isReady()) return false
        if (!autoTranslateAllowed()) return false

        // 已整章翻好 → 不即時翻（DownloadPageLoader 直接服務已覆蓋的譯圖）。toDomainChapter null（無 id）時保守不即時翻。
        val domainChapter = chapter.chapter.toDomainChapter() ?: return false
        if (translationManager.isTranslated(manga, domainChapter)) return false
        return true
    }

    /**
     * 「自動翻譯」是否該套用到本書（即時翻 + 線上自動翻共用）。兩道過濾 AND：
     *  - **來源排除**（per-source，[TranslationPreferences.translationSourcesExclude]）：命中＝不翻（全域硬排除）。
     *  - **分類過濾**（包含/排除，語義對齊下載「新章分類」）：包含非空→書至少屬其一才翻；命中任一排除→不翻；都空→全部翻。
     * 抽成 public 方法供 [shouldTranslateLive]（已下載）與
     * [eu.kanade.tachiyomi.ui.reader.ReaderViewModel] 的線上即時翻 gate 共用同一份語義
     * （[ReaderViewModel] 持有同一個 [ChapterLoader] 實例，直接呼叫此方法）。手動翻不查此。
     */
    suspend fun autoTranslateAllowed(): Boolean {
        if (translationManager.isSourceExcluded(manga)) return false
        val mangaCats = getCategories.await(manga.id).map { it.id.toString() }.toSet()
        val include = translationPreferences.liveTranslateCategories.get()
        val exclude = translationPreferences.liveTranslateCategoriesExclude.get()
        return (include.isEmpty() || mangaCats.any { it in include }) && mangaCats.none { it in exclude }
    }

    /**
     * 引擎是否就緒（key + 3 模型；**不含**「下載時翻譯章節」總開關）。與 [shouldTranslateLive] 用同一判定，
     * 供 [eu.kanade.tachiyomi.ui.reader.ReaderViewModel] 線上即時翻 gate 共用——避免線上路徑誤用含 translationEnabled
     * 的 [TranslationManager.isReady] 而把「只開即時翻、沒開下載時翻」的使用者擋成「未啟動」。
     */
    fun engineReady(): Boolean = translationEngineService.isReady()
}
