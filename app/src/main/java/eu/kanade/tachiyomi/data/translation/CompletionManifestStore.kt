package eu.kanade.tachiyomi.data.translation

import java.util.UUID

/** Storage-independent transaction so partial writes can be injected without a special SAF provider. */
internal class CompletionManifestStore(
    private val readFiles: () -> Map<String, ByteArray>,
    private val write: (String, ByteArray) -> Boolean,
    private val delete: (String) -> Unit,
) {
    fun commit(pages: Set<String>, preloadedInitialFiles: Map<String, ByteArray>? = null) {
        val initialFiles = preloadedInitialFiles ?: readFiles()
        val previous = CompletionManifestCodec.resolve(initialFiles)
        val removingPages = previous.any { it !in pages }
        val existingCoveringCheckpoint = removingPages && initialFiles.entries.any { (name, bytes) ->
            CompletionManifestCodec.isCheckpoint(name) &&
                runCatching { CompletionManifestCodec.decode(bytes) }.getOrNull()?.containsAll(previous) == true
        }
        // When removing pages, avoid creating an extra superset checkpoint if a valid checkpoint
        // already covers previous; otherwise keep the full 3-write recovery transaction.
        val recovery = if (existingCoveringCheckpoint) {
            null
        } else {
            checkpointName().also {
                verifiedWrite(it, previous, CompletionManifestCodec.encode(previous))
            }
        }
        val encodedPages = CompletionManifestCodec.encode(pages)
        var readback = verifiedWrite(CompletionManifestCodec.PRIMARY, pages, encodedPages)
        // Failure here is still reported to the caller, but the verified primary truthfully records
        // pages whose image writes already succeeded. Resume may skip those pages; older recovery
        // copies are retained and the caller keeps its original-image recovery marker on failure.
        val completed = if (pages == previous && recovery != null) {
            recovery
        } else {
            checkpointName().also { readback = verifiedWrite(it, pages, encodedPages) }
        }
        // A verified current primary AND checkpoint exist before any older copy is removed.
        // Use that final readback: cleanup needs no extra full read and cannot touch later copies.
        readback.keys.filter { it != completed && CompletionManifestCodec.isCheckpoint(it) }.forEach(delete)
        if (removingPages) {
            check(CompletionManifestCodec.resolve(readFiles()) == pages) {
                "Superseded translation manifest checkpoint remained after removal"
            }
        }
    }

    private fun checkpointName(): String = CompletionManifestCodec.CHECKPOINT_PREFIX + UUID.randomUUID()

    private fun verifiedWrite(name: String, pages: Set<String>, bytes: ByteArray): Map<String, ByteArray> {
        check(write(name, bytes)) { "Cannot write translation manifest $name" }
        val readback = readFiles()
        check(readback[name]?.let(CompletionManifestCodec::decode) == pages) {
            "Translation manifest verification failed: $name"
        }
        return readback
    }
}
