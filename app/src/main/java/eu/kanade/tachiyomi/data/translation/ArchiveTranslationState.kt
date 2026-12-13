package eu.kanade.tachiyomi.data.translation

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CancellationException

/** Read-only archive completion check. A partial journal overrides every older manifest. */
internal object ArchiveTranslationState {
    fun isComplete(
        images: Set<String>,
        files: Set<String>,
        open: (String) -> InputStream?,
    ): Boolean = try {
        if (images.isEmpty()) {
            false
        } else {
            val manifestNames = files.filter {
                it == CompletionManifestCodec.PRIMARY || it == CompletionManifestCodec.PREVIOUS ||
                    CompletionManifestCodec.isCheckpoint(it)
            }
            val metadata = manifestNames.mapNotNull { name ->
                val input = open(name) ?: throw IOException("Cannot open archive completion manifest")
                input.use(CompletionManifestCodec::read)?.let { name to it }
            }.toMap()
            check(manifestNames.isEmpty() || CompletionManifestCodec.hasUsableSnapshot(metadata)) {
                "No usable translation completion snapshot"
            }
            val io = ReadOnlyIo(files, open)
            check(CapturedSourceStore(io).pendingPages().isEmpty()) { "Captured source recovery is required" }
            val store = PartialPageStore(io)
            val done = store.applyDoneOverlay(CompletionManifestCodec.resolve(metadata))
            images.all { name ->
                if (name !in done) {
                    false
                } else {
                    val state = store.load(name, recover = false)
                    state?.safeContextPayload?.let(StoredTranslationContext::decode)
                    state == null || (
                        state.complete &&
                            !OcrProgressCodec.decode(state.progressPayload, state.width, state.height).hasPending
                        )
                }
            }
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        false
    }

    /**
     * Read-only display lookup for per-page completion inside an archive (never skip/write authority).
     * Returns null if completion metadata is unreadable, corrupt, or requires captured-source recovery.
     */
    fun completedPages(
        images: Set<String>,
        files: Set<String>,
        open: (String) -> InputStream?,
    ): Set<String>? = try {
        if (images.isEmpty()) {
            emptySet()
        } else {
            val manifestNames = files.filter {
                it == CompletionManifestCodec.PRIMARY || it == CompletionManifestCodec.PREVIOUS ||
                    CompletionManifestCodec.isCheckpoint(it)
            }
            val metadata = manifestNames.mapNotNull { name ->
                val input = open(name) ?: throw IOException("Cannot open archive completion manifest")
                input.use(CompletionManifestCodec::read)?.let { name to it }
            }.toMap()
            check(manifestNames.isEmpty() || CompletionManifestCodec.hasUsableSnapshot(metadata)) {
                "No usable translation completion snapshot"
            }
            val io = ReadOnlyIo(files, open)
            check(CapturedSourceStore(io).pendingPages().isEmpty()) { "Captured source recovery is required" }
            val store = PartialPageStore(io)
            val done = store.applyDoneOverlay(CompletionManifestCodec.resolve(metadata))
            val stateForPage = store.indexedStateInfo()
            images.filterTo(LinkedHashSet()) { name ->
                if (name !in done) {
                    false
                } else {
                    try {
                        val state = stateForPage(name)
                        state?.safeContextPayload?.let(StoredTranslationContext::decode)
                        state == null || (
                            state.complete &&
                                !OcrProgressCodec.decode(state.progressPayload, state.width, state.height).hasPending
                            )
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        false
                    }
                }
            }
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    }

    class ReadOnlyIo(
        private val files: Set<String>,
        private val open: (String) -> InputStream?,
    ) : PartialPageStore.Io, CapturedSourceStore.Io {
        private val names = files.asSequence().filter { it.startsWith(".yakuyomi/") }
            .map { it.removePrefix(".yakuyomi/") }.toSet()

        override fun materialNames(): Set<String> = names

        override fun readMaterial(name: String, maxBytes: Int): ByteArray? =
            read(".yakuyomi/$name", maxBytes)

        override fun readPage(name: String, maxBytes: Int): ByteArray? = read(name, maxBytes)

        override fun createMaterial(name: String, bytes: ByteArray): Boolean = readOnly()
        override fun replaceMaterial(name: String, bytes: ByteArray): Boolean = readOnly()
        override fun deleteMaterial(name: String): Boolean = readOnly()
        override fun replacePage(name: String, bytes: ByteArray): Boolean = readOnly()

        private fun read(name: String, maxBytes: Int): ByteArray? {
            if (name !in files) return null
            val stream = open(name) ?: throw IOException("Cannot open listed archive entry")
            return stream.use { input ->
                val output = ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    if (output.size().toLong() + count > maxBytes) {
                        throw IOException("Archive material exceeds size limit")
                    }
                    output.write(buffer, 0, count)
                }
                output.toByteArray()
            }
        }

        private fun readOnly(): Nothing = throw IOException("Archive state check cannot modify files")
    }
}
