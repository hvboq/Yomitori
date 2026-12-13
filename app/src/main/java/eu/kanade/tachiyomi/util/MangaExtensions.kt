package eu.kanade.tachiyomi.util

import eu.kanade.domain.manga.interactor.UpdateManga
import eu.kanade.domain.manga.model.toSManga
import eu.kanade.tachiyomi.data.cache.CoverCache
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.model.MangaUpdate
import tachiyomi.source.local.image.LocalCoverManager
import tachiyomi.source.local.isLocal
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.InputStream
import kotlin.time.Clock

fun Manga.removeCovers(coverCache: CoverCache = Injekt.get()): Manga {
    if (isLocal()) return this
    return if (coverCache.deleteFromCache(this, true) > 0) {
        copy(coverLastModified = Clock.System.now().toEpochMilliseconds())
    } else {
        this
    }
}

val Manga.canEditCover: Boolean get() = isLocal() || favorite

suspend fun Manga.editCover(
    coverManager: LocalCoverManager,
    stream: InputStream,
    updateManga: UpdateManga = Injekt.get(),
    coverCache: CoverCache = Injekt.get(),
) {
    if (isLocal()) {
        val cover = checkNotNull(coverManager.update(toSManga(), stream)) { "Local cover directory is unavailable" }
        val update = MangaUpdate(
            id = id,
            thumbnailUrl = cover.uri.toString(),
            coverLastModified = Clock.System.now().toEpochMilliseconds(),
        )
        check(updateManga.await(update)) { "Cannot save local cover information" }
    } else if (favorite) {
        coverCache.setCustomCoverToCache(this, stream)
        check(updateManga.awaitUpdateCoverLastModified(id)) { "Cannot save custom cover information" }
    } else {
        stream.close()
    }
}
