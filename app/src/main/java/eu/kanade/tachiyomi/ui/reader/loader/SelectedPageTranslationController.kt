package eu.kanade.tachiyomi.ui.reader.loader

import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import kotlinx.coroutines.flow.StateFlow

/** Selection owns inference; loading an image or prefetching a chapter never does. */
internal interface SelectedPageTranslationController {
    val owner: PageLoader
    val progress: StateFlow<OnlineTranslatedPageLoader.Progress?>

    fun select(page: ReaderPage, translate: Boolean, explicitRetry: Boolean = false, retryVersion: Long = 0L)
    fun stop()
    suspend fun stopAndJoin(keepSelection: Boolean = false): Long

    /** A saved-page write drains selection work and prevents an automatic undo of that write. */
    suspend fun withExclusivePageOperation(page: ReaderPage, block: suspend () -> Boolean): Boolean

    /** Reconcile a managed commit without scheduling inference or revoking an explicit stop. */
    fun onStoredPageChanged(page: ReaderPage) {}
}

internal fun PageLoader.selectedPageTranslationController(): SelectedPageTranslationController? = when (this) {
    is OnlineTranslatedPageLoader -> this
    is DownloadPageLoader -> selectedTranslationController
    else -> null
}
