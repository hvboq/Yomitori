package mihon.translation

import android.content.Context
import android.os.Process
import android.system.Os
import android.system.OsConstants
import android.system.StructStat
import androidx.test.platform.app.InstrumentationRegistry
import eu.kanade.tachiyomi.data.translation.OcrProgressCodec
import eu.kanade.tachiyomi.data.translation.PartialPageStore
import eu.kanade.tachiyomi.data.translation.StoredTranslationContext
import eu.kanade.tachiyomi.data.translation.toDiagnosticJson
import li.joye.yakuyomi.engine.EngineRuntimeSnapshot
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileDescriptor
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.security.MessageDigest
import java.util.UUID

/** A committed first partial's private evidence, not an observation of its earlier OCR inputs. */
internal object ApplicationReaderPendingCapture {
    private const val SOURCE_LIMIT = 16 * 1024 * 1024
    private const val PROGRESS_LIMIT = 4 * 1024 * 1024
    const val MAX_MASK_BYTES = 32 * 1024 * 1024
    private const val JSON_LIMIT = 256 * 1024
    private const val TOTAL_LIMIT = 64L * 1024 * 1024
    private const val IO_BYTES = 64 * 1024
    private const val OWNER_FILE = 0x180
    private const val OWNER_DIRECTORY = 0x1C0
    private const val MODE_BITS = 0xFFF
    private val UUID_PATTERN = Regex("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}")
    private val SHA_PATTERN = Regex("[0-9a-f]{64}")
    private val NAMES = setOf("original.bin", "progress.json", "raw-mask.bin", "metadata.json", "manifest.json")

    /** Caller supplies an AVAILABLE current-owner lease snapshot after FIRST_PARTIAL_COMMITTED. */
    fun retain(
        context: Context,
        runId: String,
        encoded: ByteArray,
        rawMask: ByteArray,
        journal: PartialPageStore.State,
        runtime: EngineRuntimeSnapshot,
    ): JSONObject {
        val arguments = InstrumentationRegistry.getArguments()
        check(arguments.getString("applicationReaderPendingCapture") == "true") {
            "EXPLICIT_APPLICATION_PENDING_CAPTURE_REQUIRED"
        }
        check(arguments.getString("applicationReaderTranslationRunId") == runId)
        check(context.packageName == "app.yomitori.yakuyomi.audit")
        check(UUID_PATTERN.matches(runId) && UUID.fromString(runId).toString() == runId)
        check(encoded.size in 1..SOURCE_LIMIT && rawMask.size in 1..MAX_MASK_BYTES)
        check(!journal.complete && journal.generation == 1L)
        check(journal.original.provenance == PartialPageStore.OriginalProvenance.EXACT_BYTES)
        check(journal.original.length == encoded.size.toLong() && journal.rawMaskLength == rawMask.size)
        check(SHA_PATTERN.matches(journal.original.sha256) && SHA_PATTERN.matches(journal.rawMaskSha256))
        check(
            UUID_PATTERN.matches(journal.revision) && UUID.fromString(journal.revision).toString() == journal.revision,
        )
        check(journal.baseRevision == null && journal.outputLength > 0)
        check(SHA_PATTERN.matches(journal.previousOutputSha256) && SHA_PATTERN.matches(journal.outputSha256))
        check(runtime.ocr != null && runtime.modelFileIdentity.name == "NOT_RECORDED")
        // Bound characters before either the codec or UTF-8 conversion can allocate another copy.
        check(journal.progressPayload.length in 1..PROGRESS_LIMIT)
        val progressUtf8Bytes = boundedUtf8Size(journal.progressPayload, PROGRESS_LIMIT)
        val progress = OcrProgressCodec.decode(journal.progressPayload, journal.width, journal.height)
        check(progress.hasPending)
        val originalSha = sha(encoded)
        val maskSha = sha(rawMask)
        check(originalSha == journal.original.sha256 && maskSha == journal.rawMaskSha256)
        val contextFingerprint = journal.safeContextPayload?.let {
            StoredTranslationContext.decode(it).semanticFingerprint
        }
        var progressBytes: ByteArray? = null
        var metadataBytes: ByteArray? = null
        var manifestBytes: ByteArray? = null
        var capture: Capture? = null
        try {
            val progressRaw = journal.progressPayload.toByteArray(Charsets.UTF_8).also { progressBytes = it }
            check(progressRaw.size == progressUtf8Bytes)
            val metadata = JSONObject().put("schemaVersion", 1).put("phase", "FIRST_PARTIAL_COMMITTED")
                .put("runId", runId)
                .put(
                    "journal",
                    JSONObject().put("revision", journal.revision).put("baseRevision", JSONObject.NULL)
                        .put("generation", journal.generation).put("complete", journal.complete)
                        .put("width", journal.width).put("height", journal.height)
                        .put("originalProvenance", journal.original.provenance.name)
                        .put("originalBytes", journal.original.length).put("originalSha256", originalSha)
                        .put("previousOutputSha256", journal.previousOutputSha256)
                        .put("outputSha256", journal.outputSha256).put("outputBytes", journal.outputLength)
                        .put("rawMaskBytes", journal.rawMaskLength).put("rawMaskSha256", maskSha)
                        .put("safeContextSemanticFingerprint", contextFingerprint ?: JSONObject.NULL),
                )
                .put(
                    "progress",
                    JSONObject().put("file", "progress.json").put("bytes", progressRaw.size)
                        .put("sha256", sha(progressRaw)).put("regionCount", progress.regions.size)
                        .put("pendingRegionCount", progress.pendingRegionIds.size),
                )
                .put("runtime", JSONObject(runtime.toDiagnosticJson().toString()))
                .put("runtimeSource", "CALLER_SUPPLIED_AVAILABLE_CURRENT_OWNER_SNAPSHOT")
                .put("loadedModelFileIdentity", "NOT_RECORDED")
                .put("originalEncodedBytesBoundToJournal", true)
                .put("rawMaskRepresentation", "JOURNAL_RAW_MASK_ENCODED_BYTES_UNMODIFIED")
                .put("actualBorrowedBitmapPixelsCaptured", false).put("decoderMetadataCaptured", false)
                .put("ocrSelectionTraceCaptured", false).put("chwCaptured", false)
                .put("pastReaderDInputIdentityProven", false).put("pastLoadedModelFileIdentityProven", false)
                .put("sourceGeometryComesFromCommittedProgress", true)
                .put("productionSettingsWrites", 0).put("modelWrites", 0).put("apiOrNetworkRequests", 0)
            val metadataRaw = jsonBytes(metadata).also { metadataBytes = it }
            val owned = Capture(context, runId).also { capture = it }
            owned.create()
            owned.write("original.bin", encoded)
            owned.write("progress.json", progressRaw)
            owned.write("raw-mask.bin", rawMask)
            owned.write("metadata.json", metadataRaw)
            val manifest = JSONObject().put("schemaVersion", 1).put("phase", "FIRST_PARTIAL_COMMITTED")
                .put("runId", runId).put("relativeDirectory", owned.directory.name)
                .put("directoryIdentity", identityJson(owned.verifyDirectory()))
                .put("files", owned.privateManifestFiles()).put("payloadFileCount", 4)
                .put("payloadBytes", owned.totalBytes()).put("retainedFileCountIncludingManifest", 5)
                .put("manifestSelfHashIncluded", false).put("hostExportAndCleanupRequired", true)
                .put("successfulFilesAutomaticallyRemoved", false)
            val manifestRaw = jsonBytes(manifest).also { manifestBytes = it }
            owned.write("manifest.json", manifestRaw)
            check(sha(encoded) == originalSha && sha(rawMask) == maskSha) { "BORROWED_CAPTURE_BYTES_CHANGED" }
            return owned.descriptor(runId)
        } catch (failure: Throwable) {
            capture?.cleanupAfterFailure(failure)
            throw failure
        } finally {
            progressBytes?.fill(0)
            metadataBytes?.fill(0)
            manifestBytes?.fill(0)
        }
    }

    private class Capture(context: Context, runId: String) {
        private val cache = context.cacheDir.canonicalFile
        private val cacheIdentity: StructStat
        val directory = File(cache, "application-reader-pending-$runId")
        private var directoryIdentity: StructStat? = null
        private val files = ArrayList<OwnedFile>()

        init {
            check(!Files.isSymbolicLink(context.cacheDir.toPath()))
            check(cache.name == "cache" && cache.parentFile == File(context.applicationInfo.dataDir).canonicalFile)
            check(cache.canonicalFile == cache.absoluteFile)
            cacheIdentity = Os.lstat(cache.path)
            check(OsConstants.S_ISDIR(cacheIdentity.st_mode) && cacheIdentity.st_uid == Process.myUid())
            check(directory.parentFile == cache && directory.canonicalFile == directory.absoluteFile)
        }

        fun create() {
            verifyCache()
            check(!Files.exists(directory.toPath(), NOFOLLOW_LINKS)) { "EXCLUSIVE_PENDING_CAPTURE_DIRECTORY_REQUIRED" }
            Os.mkdir(directory.path, OWNER_DIRECTORY)
            val created = Os.lstat(directory.path)
            check(OsConstants.S_ISDIR(created.st_mode) && created.st_uid == Process.myUid())
            directoryIdentity = created
            // A fresh cache child may inherit setgid; change only the inode opened and checked here.
            check((created.st_mode and MODE_BITS) in setOf(OWNER_DIRECTORY, OWNER_DIRECTORY or 0x400))
            withDescriptor(directory, OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW) { fd ->
                val opened = Os.fstat(fd)
                check(
                    OsConstants.S_ISDIR(opened.st_mode) && sameIdentity(created, opened) &&
                        sameIdentity(created, Os.lstat(directory.path)),
                )
                Os.fchmod(fd, OWNER_DIRECTORY)
                val ready = Os.fstat(fd)
                check(
                    sameInode(created, ready) && ready.st_uid == created.st_uid && ready.st_gid == created.st_gid &&
                        ready.st_nlink == created.st_nlink && ready.st_mode and MODE_BITS == OWNER_DIRECTORY,
                )
                directoryIdentity = ready
                check(sameIdentity(ready, Os.lstat(directory.path)))
                Os.fsync(fd)
            }
            verifyDirectory()
        }

        fun totalBytes(): Long = files.sumOf { it.bytes }

        fun write(name: String, bytes: ByteArray) {
            check(name in NAMES && files.none { it.file.name == name })
            check(bytes.isNotEmpty() && totalBytes() + bytes.size <= TOTAL_LIMIT)
            verifyDirectory()
            val file = File(directory, name)
            check(file.parentFile == directory && file.canonicalFile == file.absoluteFile)
            val expectedSha = sha(bytes)
            var record: OwnedFile? = null
            withDescriptor(
                file,
                OsConstants.O_WRONLY or OsConstants.O_CREAT or OsConstants.O_EXCL or OsConstants.O_NOFOLLOW,
                OWNER_FILE,
            ) { fd ->
                val created = Os.fstat(fd)
                check(
                    OsConstants.S_ISREG(created.st_mode) && created.st_uid == Process.myUid() && created.st_nlink == 1L,
                )
                val entry = OwnedFile(file, created, bytes.size.toLong(), expectedSha)
                files += entry
                record = entry
                regular(created, 0)
                check(sameIdentity(created, Os.lstat(file.path)))
                var offset = 0
                while (offset < bytes.size) {
                    val count = Os.write(fd, bytes, offset, minOf(IO_BYTES, bytes.size - offset))
                    check(count > 0)
                    offset += count
                }
                Os.fsync(fd)
                regular(Os.fstat(fd), entry.bytes)
                check(sameIdentity(created, Os.fstat(fd)))
            }
            verify(checkNotNull(record))
        }

        fun privateManifestFiles(): JSONArray {
            check(files.size == 4)
            return JSONArray(
                files.map { entry ->
                    val verified = verify(entry)
                    JSONObject().put("name", entry.file.name).put("bytes", entry.bytes).put("sha256", entry.sha256)
                        .put("identity", identityJson(verified))
                },
            )
        }

        fun descriptor(runId: String): JSONObject {
            check(files.size == 5 && files.map { it.file.name }.toSet() == NAMES && totalBytes() <= TOTAL_LIMIT)
            verifyDirectory()
            check(directory.list()?.toSet() == NAMES)
            val rows = JSONArray(
                files.map { entry ->
                    JSONObject().put("name", entry.file.name).put("bytes", entry.bytes)
                        .put("identity", identityJson(verify(entry)))
                },
            )
            withDescriptor(directory, OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW) { fd ->
                val opened = Os.fstat(fd)
                check(OsConstants.S_ISDIR(opened.st_mode) && sameIdentity(checkNotNull(directoryIdentity), opened))
                Os.fsync(fd)
            }
            val manifest = files.single { it.file.name == "manifest.json" }
            return JSONObject().put("schemaVersion", 1).put("runId", runId)
                .put("relativeDirectory", directory.name).put("directoryIdentity", identityJson(verifyDirectory()))
                .put("manifestBytes", manifest.bytes).put("manifestSha256", manifest.sha256)
                .put("files", rows).put("fileCount", files.size).put("totalBytes", totalBytes())
        }

        fun verifyDirectory(): StructStat {
            verifyCache()
            check(directory.parentFile == cache && directory.canonicalFile == directory.absoluteFile)
            val current = Os.lstat(directory.path)
            check(OsConstants.S_ISDIR(current.st_mode) && current.st_uid == Process.myUid())
            check(
                current.st_mode and MODE_BITS == OWNER_DIRECTORY &&
                    sameIdentity(checkNotNull(directoryIdentity), current),
            )
            return current
        }

        private fun verifyCache() {
            check(cache.canonicalFile == cache.absoluteFile && !Files.isSymbolicLink(cache.toPath()))
            val current = Os.lstat(cache.path)
            // Creating/removing this child legitimately changes the cache parent's directory link count.
            check(
                sameInode(cacheIdentity, current) && current.st_uid == cacheIdentity.st_uid &&
                    current.st_gid == cacheIdentity.st_gid && current.st_mode == cacheIdentity.st_mode,
            )
        }

        private fun verify(entry: OwnedFile): StructStat {
            verifyDirectory()
            val buffer = ByteArray(IO_BYTES)
            try {
                return withDescriptor(entry.file, OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW) { fd ->
                    val initial = Os.fstat(fd)
                    regular(initial, entry.bytes)
                    check(sameIdentity(entry.identity, initial))
                    val digest = MessageDigest.getInstance("SHA-256")
                    var read = 0L
                    while (true) {
                        val count = Os.read(fd, buffer, 0, buffer.size)
                        check(count >= 0)
                        if (count == 0) break
                        read += count
                        check(read <= entry.bytes)
                        digest.update(buffer, 0, count)
                    }
                    check(read == entry.bytes && hex(digest.digest()) == entry.sha256)
                    val final = Os.fstat(fd)
                    val path = Os.lstat(entry.file.path)
                    regular(final, entry.bytes)
                    regular(path, entry.bytes)
                    check(sameIdentity(initial, final) && sameIdentity(initial, path))
                    verifyDirectory()
                    path
                }
            } finally {
                buffer.fill(0)
            }
        }

        fun cleanupAfterFailure(original: Throwable) {
            fun cleanup(block: () -> Unit) {
                try {
                    block()
                } catch (failure: Throwable) {
                    if (failure !== original) original.addSuppressed(failure)
                }
            }
            for (entry in files.asReversed()) {
                cleanup {
                    verifyDirectory()
                    val current = Os.lstat(entry.file.path)
                    check(
                        sameIdentity(entry.identity, current) && current.st_uid == Process.myUid() &&
                            OsConstants.S_ISREG(current.st_mode) && current.st_nlink == 1L,
                    )
                    Files.delete(entry.file.toPath())
                    check(!Files.exists(entry.file.toPath(), NOFOLLOW_LINKS))
                }
            }
            directoryIdentity?.let { owned ->
                cleanup {
                    verifyCache()
                    val current = Os.lstat(directory.path)
                    check(
                        sameIdentity(owned, current) && OsConstants.S_ISDIR(current.st_mode) &&
                            current.st_uid == Process.myUid() && directory.list()?.isEmpty() == true,
                    )
                    Files.delete(directory.toPath())
                    check(!Files.exists(directory.toPath(), NOFOLLOW_LINKS))
                }
            }
        }
    }

    private data class OwnedFile(val file: File, val identity: StructStat, val bytes: Long, val sha256: String)

    private fun regular(value: StructStat, bytes: Long) {
        check(OsConstants.S_ISREG(value.st_mode) && value.st_uid == Process.myUid() && value.st_nlink == 1L)
        check(value.st_mode and MODE_BITS == OWNER_FILE && value.st_size == bytes)
    }

    private fun sameInode(a: StructStat, b: StructStat): Boolean = a.st_dev == b.st_dev && a.st_ino == b.st_ino

    private fun sameIdentity(a: StructStat, b: StructStat): Boolean = sameInode(a, b) && a.st_uid == b.st_uid &&
        a.st_gid == b.st_gid && a.st_mode == b.st_mode && a.st_nlink == b.st_nlink

    private fun identityJson(value: StructStat): JSONObject = JSONObject().put("device", value.st_dev)
        .put("inode", value.st_ino).put("uid", value.st_uid).put("gid", value.st_gid)
        .put("mode", value.st_mode).put("links", value.st_nlink)

    private inline fun <T> withDescriptor(file: File, flags: Int, mode: Int = 0, block: (FileDescriptor) -> T): T {
        val fd = Os.open(file.path, flags or OsConstants.O_CLOEXEC, mode)
        var failure: Throwable? = null
        try {
            return block(fd)
        } catch (caught: Throwable) {
            failure = caught
            throw caught
        } finally {
            try {
                Os.close(fd)
            } catch (closeFailure: Throwable) {
                if (failure == null) throw closeFailure
                if (failure !== closeFailure) failure.addSuppressed(closeFailure)
            }
        }
    }

    private fun jsonBytes(value: JSONObject): ByteArray {
        val text = value.toString()
        check(text.length in 1..JSON_LIMIT)
        val expectedBytes = boundedUtf8Size(text, JSON_LIMIT)
        return text.toByteArray(Charsets.UTF_8).also { bytes ->
            if (bytes.size != expectedBytes) {
                bytes.fill(0)
                error("BOUNDED_PENDING_CAPTURE_JSON_REQUIRED")
            }
        }
    }

    private fun boundedUtf8Size(text: String, cap: Int): Int {
        check(cap > 0)
        var bytes = 0
        var index = 0
        while (index < text.length) {
            val value = text[index].code
            val extra = when {
                value < 0x80 -> 1
                value < 0x800 -> 2
                value in 0xD800..0xDBFF -> {
                    check(index + 1 < text.length && text[index + 1].code in 0xDC00..0xDFFF) {
                        "VALID_PENDING_CAPTURE_UTF16_REQUIRED"
                    }
                    index++
                    4
                }
                else -> {
                    check(value !in 0xDC00..0xDFFF) { "VALID_PENDING_CAPTURE_UTF16_REQUIRED" }
                    3
                }
            }
            check(bytes <= cap - extra) { "BOUNDED_PENDING_CAPTURE_UTF8_REQUIRED" }
            bytes += extra
            index++
        }
        return bytes
    }

    private fun sha(bytes: ByteArray): String = hex(MessageDigest.getInstance("SHA-256").digest(bytes))

    private fun hex(bytes: ByteArray): String = try {
        bytes.joinToString("") { "%02x".format(it.toInt() and 255) }
    } finally {
        bytes.fill(0)
    }
}
