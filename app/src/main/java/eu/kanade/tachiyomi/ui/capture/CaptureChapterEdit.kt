package eu.kanade.tachiyomi.ui.capture

import eu.kanade.tachiyomi.data.translation.TranslationCache
import eu.kanade.tachiyomi.data.translation.TranslationManager
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import logcat.LogPriority
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.chapter.repository.ChapterRepository
import tachiyomi.domain.manga.repository.MangaRepository
import tachiyomi.source.local.LocalSource
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

private val captureEditLocks = Array(32) { Mutex() }

internal suspend inline fun <T> withCaptureBookLock(book: String, edit: () -> T): T =
    captureEditLocks[book.lowercase().hashCode().mod(captureEditLocks.size)].withLock { edit() }

/** A provider can change a page even when the last write fails or is cancelled. */
internal suspend inline fun <T> editCapturedChapter(book: String, chapter: String, edit: () -> T): T = try {
    withCaptureBookLock(book, edit)
} finally {
    withContext(NonCancellable) {
        try {
            val manga = Injekt.get<MangaRepository>().getMangaByUrlAndSourceId(book, LocalSource.ID)
            if (manga != null) {
                Injekt.get<TranslationCache>().invalidate(manga.id)
                val row = Injekt.get<ChapterRepository>().getChapterByUrlAndMangaId("$book/$chapter", manga.id)
                if (row != null) Injekt.get<TranslationManager>().forgetChapterOutputs(listOf(row.id))
            }
        } catch (error: Exception) {
            // Cache notification must not change the result of an already committed capture.
            logcat(LogPriority.WARN) { "Could not refresh captured chapter state: ${error.javaClass.simpleName}" }
        }
    }
}
