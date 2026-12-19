package eu.kanade.tachiyomi.ui.reader.loader

import eu.kanade.tachiyomi.data.translation.ArchiveTranslationState
import eu.kanade.tachiyomi.data.translation.CapturedSourceStore
import eu.kanade.tachiyomi.data.translation.OriginalMaterial
import eu.kanade.tachiyomi.data.translation.PageTranslator
import eu.kanade.tachiyomi.data.translation.SafeArchiveRewrite
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import eu.kanade.tachiyomi.util.lang.compareToCaseInsensitiveNaturalOrder
import kotlinx.coroutines.CancellationException
import mihon.core.archive.ArchiveEntry
import mihon.core.archive.ArchiveReader
import tachiyomi.core.common.util.system.ImageUtil
import tachiyomi.source.local.io.LocalSourcePath
import java.io.IOException
import java.io.InputStream

/**
 * Loader used to load a chapter from an archive file.
 */
internal class ArchivePageLoader(
    private val reader: ArchiveReader,
    private val maxEntries: Int = ArchiveReader.MAX_ENTRIES,
    private val maxImageProbes: Int = ArchiveReader.MAX_IMAGE_PROBES,
    private val isImageStream: (InputStream) -> Boolean = { ImageUtil.findImageType(it) != null },
) : PageLoader() {
    override var isLocal: Boolean = true

    @Volatile
    private var pageEntryNames: List<String> = emptyList()

    init {
        require(maxEntries >= 0) { "maxEntries must be non-negative" }
        require(maxImageProbes >= 0) { "maxImageProbes must be non-negative" }
    }

    override suspend fun getPages(): List<ReaderPage> {
        val imageEntries = mutableListOf<ArchiveEntry>()
        val materials = mutableSetOf<String>()
        var probeCount = 0
        reader.forEachEntry(maxEntries) { entry, openCurrentStream ->
            if (!entry.isFile) return@forEachEntry
            if (entry.name.startsWith(".yakuyomi/")) {
                materials.add(entry.name.removePrefix(".yakuyomi/"))
                return@forEachEntry
            }
            if (entry.isTranslationMaterial()) return@forEachEntry
            val isImage = ImageUtil.isImage(entry.name) || run {
                if (++probeCount > maxImageProbes) {
                    throw IOException("Archive image probe limit exceeded ($maxImageProbes)")
                }
                openCurrentStream().use(isImageStream)
            }
            if (isImage) {
                imageEntries.add(entry)
            }
        }
        val sorted = imageEntries
            .sortedWith { f1, f2 -> f1.name.compareToCaseInsensitiveNaturalOrder(f2.name) }
        pageEntryNames = sorted.map { it.name }
        return sorted.mapIndexed { i, entry ->
            val original = if (materials.isNotEmpty() &&
                LocalSourcePath.isValidSegment(entry.name, allowDotFile = false)
            ) {
                OriginalMaterial.resolve(entry.name, materials::contains)
            } else {
                null
            }
            val page = original?.let { PageWithOriginal(i, entry.name, ".yakuyomi/${it.name}") } ?: ReaderPage(i)
            page.apply {
                stream = { reader.getInputStream(entry.name)!! }
                status = Page.State.Ready
            }
        }
    }

    /** Bound to this archive snapshot. Both local and downloaded loaders return the same page object. */
    internal inner class PageWithOriginal(
        index: Int,
        private val name: String,
        private val original: String,
    ) : ReaderPage(index) {
        val archiveOpen: Boolean get() = !isRecycled

        /** Read-only lookup on IO. Each decoder gets an independent stream on the same archive. */
        fun originalForPreview(): (() -> InputStream)? {
            if (!archiveOpen) return null
            val files = validatedFilesOrNull() ?: return null
            val stem = OriginalMaterial.base(name)
            val ambiguous = files.any { sibling ->
                sibling != name && LocalSourcePath.isValidSegment(sibling, allowDotFile = false) &&
                    OriginalMaterial.base(sibling).equals(stem, ignoreCase = true) &&
                    (sibling in pageEntryNames || ".yakuyomi/${OriginalMaterial.exactName(sibling)}" in files)
            }
            if (ambiguous) return null
            val io = ArchiveTranslationState.ReadOnlyIo(files, reader::getInputStream)
            CapturedSourceStore(io).sourceEpoch(name)
            val open = { reader.getInputStream(original) ?: throw IOException("Archived original unavailable") }
            return open.takeIf { PageTranslator.isReadableOriginal(it) }
        }
    }

    private fun validatedFilesOrNull(): Set<String>? {
        val entries = reader.useEntries(maxEntries = SafeArchiveRewrite.MAX_ENTRIES + 1) { seq ->
            seq.take(SafeArchiveRewrite.MAX_ENTRIES + 1).map { it.name to it.isFile }.toList()
        }
        if (entries.size > SafeArchiveRewrite.MAX_ENTRIES) return null
        SafeArchiveRewrite.validateEntries(entries)
        return entries.filter { it.second }.mapTo(HashSet()) { it.first }
    }

    internal fun completedPageIndices(): Set<Int>? = try {
        if (isRecycled) {
            null
        } else {
            val names = pageEntryNames
            if (names.isEmpty()) {
                null
            } else {
                val files = validatedFilesOrNull() ?: return null
                val completed = ArchiveTranslationState.completedPages(
                    images = names.toSet(),
                    files = files,
                    open = reader::getInputStream,
                ) ?: return null
                names.mapIndexedNotNullTo(HashSet()) { index, name ->
                    index.takeIf { name in completed }
                }
            }
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    }

    override suspend fun loadPage(page: ReaderPage) {
        check(!isRecycled)
    }

    override fun recycle() {
        super.recycle()
        reader.close()
    }
}
