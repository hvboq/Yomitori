package eu.kanade.tachiyomi.data.translation

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import com.hippo.unifile.UniFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import li.joye.yakuyomi.engine.ModelFileAccess
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.StandardOpenOption.READ
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import java.security.MessageDigest
import java.util.Collections
import java.util.IdentityHashMap

/** An explicit current-candidate observation, never an identity claim about a loaded Net. */
@Serializable
internal data class CurrentModelObservations(
    val schemaVersion: Int = 1,
    val scope: CurrentModelObservationScope = CurrentModelObservationScope.CURRENT_DISK_CANDIDATES_ONLY,
    val digestEncoding: CurrentModelDigestEncoding = CurrentModelDigestEncoding.ENCODED_BYTES_SHA256,
    val consistency: CurrentModelObservationConsistency =
        CurrentModelObservationConsistency.PER_FILE_METADATA_CHECKS_NOT_ATOMIC,
    val selectionState: CurrentModelSelectionState,
    val candidateOrderNotGuaranteed: Boolean,
    val files: List<CurrentModelFileObservation>,
)

@Serializable
internal enum class CurrentModelObservationScope { CURRENT_DISK_CANDIDATES_ONLY, }

/** The alphabet asset uses its encoded bytes, not the engine's canonical line-list digest. */
@Serializable
internal enum class CurrentModelDigestEncoding { ENCODED_BYTES_SHA256, }

@Serializable
internal enum class CurrentModelObservationConsistency { PER_FILE_METADATA_CHECKS_NOT_ATOMIC, }

@Serializable
internal enum class CurrentModelSelectionState { COMPLETE, AMBIGUOUS, LIMIT_EXCEEDED, UNREADABLE }

@Serializable
internal enum class CurrentModelRole {
    LAYOUT_PARAM,
    LAYOUT_BIN,
    DETECTOR_PARAM,
    DETECTOR_BIN,
    OCR_BASE_PARAM,
    OCR_MIXED_PARAM,
    OCR_BIN,
    OCR_NGRAM_BIN,
    MASK_PARAM,
    MASK_BIN,
    AOT_PARAM,
    AOT_BIN,
    ALPHABET_ASSET,
}

@Serializable
internal enum class CurrentModelLocation { APP_DOWNLOADED, SAF_SOURCE, PRIVATE_SAF_CACHE, APK_ASSET }

@Serializable
internal enum class CurrentModelObservationState { OBSERVED, MISSING, UNREADABLE, CHANGED, CAPPED, UNSUPPORTED_FILE }

@Serializable
internal enum class CurrentModelStabilityCheck { LOCAL_FILE_ATTRIBUTES, PROVIDER_METADATA_ONLY, APK_ASSET, NONE }

@Serializable
internal data class CurrentModelFileObservation(
    val role: CurrentModelRole,
    val location: CurrentModelLocation,
    val state: CurrentModelObservationState,
    val selectionAmbiguous: Boolean,
    val stabilityCheck: CurrentModelStabilityCheck,
    val observedBytes: Long? = null,
    val reportedLengthKnown: Boolean = false,
    val sha256: String? = null,
) {
    init {
        require(observedBytes == null || observedBytes >= 0L)
        require(
            if (state == CurrentModelObservationState.OBSERVED) {
                observedBytes != null && sha256 != null && Regex("[a-f0-9]{64}").matches(sha256)
            } else {
                sha256 == null
            },
        )
    }
}

/** These descriptors deliberately have no serializer and are never retained in an exported DTO. */
internal data class ModelDiagnosticCandidates(
    val selectionState: CurrentModelSelectionState,
    val candidateOrderNotGuaranteed: Boolean,
    val files: List<ModelDiagnosticCandidate>,
)

internal class ModelDiagnosticCandidate(
    val role: CurrentModelRole,
    val location: CurrentModelLocation,
    val source: ModelDiagnosticSource?,
    val unavailableState: CurrentModelObservationState = CurrentModelObservationState.MISSING,
    val selectionAmbiguous: Boolean = false,
)

internal enum class ModelDiagnosticSourceKind { MISSING, REGULAR, UNSUPPORTED }

internal class ModelDiagnosticMetadata(
    val kind: ModelDiagnosticSourceKind,
    val reportedLength: Long?,
    val stamp: Any?,
    val stabilityCheck: CurrentModelStabilityCheck,
) {
    fun sameObservation(other: ModelDiagnosticMetadata): Boolean =
        kind == other.kind && reportedLength == other.reportedLength && stamp == other.stamp &&
            stabilityCheck == other.stabilityCheck
}

internal interface ModelDiagnosticSource {
    fun metadata(): ModelDiagnosticMetadata
    fun open(): InputStream
}

internal class ModelDiagnosticDirectory(
    val entries: List<ModelDiagnosticNamedSource>,
    private val exactSource: ((String) -> ModelDiagnosticSource?)? = null,
) {
    fun source(name: String): ModelDiagnosticSource? =
        exactSource?.invoke(name) ?: entries.firstOrNull { it.name == name }?.source
}

internal class ModelDiagnosticNamedSource(val name: String, val source: ModelDiagnosticSource)

/** All hashing and source discovery are opt-in through [capture]; object initialization reads nothing. */
internal object CurrentModelDiagnostics {
    internal const val MAX_FILE_BYTES = 1024L * 1024 * 1024
    internal const val MAX_TOTAL_BYTES = 2L * 1024 * 1024 * 1024
    internal const val MAX_FILES = 32
    private const val BUFFER_BYTES = 64 * 1024

    suspend fun capture(context: Context): CurrentModelObservations = withContext(Dispatchers.IO) {
        currentCoroutineContext().ensureActive()
        val candidates = try {
            TranslationEngineConfig.diagnosticCandidates(context)
        } catch (error: ModelDiagnosticSelectionLimit) {
            rethrowCritical(error)
            return@withContext empty(CurrentModelSelectionState.LIMIT_EXCEEDED)
        } catch (error: IOException) {
            rethrowCritical(error)
            return@withContext empty(CurrentModelSelectionState.UNREADABLE)
        } catch (error: SecurityException) {
            rethrowCritical(error)
            return@withContext empty(CurrentModelSelectionState.UNREADABLE)
        }
        observe(candidates)
    }

    internal suspend fun observe(
        candidates: ModelDiagnosticCandidates,
        maximumFileBytes: Long = MAX_FILE_BYTES,
        maximumTotalBytes: Long = MAX_TOTAL_BYTES,
    ): CurrentModelObservations {
        require(maximumFileBytes in 1..MAX_FILE_BYTES)
        require(maximumTotalBytes in 1..MAX_TOTAL_BYTES)
        if (candidates.files.size > MAX_FILES) return empty(CurrentModelSelectionState.LIMIT_EXCEEDED)
        val budget = ReadBudget(maximumTotalBytes)
        val buffer = ByteArray(BUFFER_BYTES)
        return try {
            val rows = candidates.files.map { candidate ->
                currentCoroutineContext().ensureActive()
                observeOne(candidate, maximumFileBytes, budget, buffer)
            }
            CurrentModelObservations(
                selectionState = candidates.selectionState,
                candidateOrderNotGuaranteed = candidates.candidateOrderNotGuaranteed,
                files = rows,
            )
        } finally {
            buffer.fill(0)
        }
    }

    private fun empty(state: CurrentModelSelectionState) = CurrentModelObservations(
        selectionState = state,
        candidateOrderNotGuaranteed = true,
        files = emptyList(),
    )

    private suspend fun observeOne(
        candidate: ModelDiagnosticCandidate,
        maximumFileBytes: Long,
        budget: ReadBudget,
        buffer: ByteArray,
    ): CurrentModelFileObservation {
        var observedBytes: Long? = null
        var knownLength = false
        var stability = CurrentModelStabilityCheck.NONE
        fun row(state: CurrentModelObservationState, digest: String? = null) = CurrentModelFileObservation(
            role = candidate.role,
            location = candidate.location,
            state = state,
            selectionAmbiguous = candidate.selectionAmbiguous,
            stabilityCheck = stability,
            observedBytes = observedBytes,
            reportedLengthKnown = knownLength,
            sha256 = digest,
        )
        val source = candidate.source ?: return row(candidate.unavailableState)
        return try {
            val before = source.metadata()
            stability = before.stabilityCheck
            knownLength = (before.reportedLength ?: 0L) > 0L
            if ((before.reportedLength ?: 0L) < -1L) throw IOException("Invalid reported model length")
            when (before.kind) {
                ModelDiagnosticSourceKind.MISSING -> return row(CurrentModelObservationState.MISSING)
                ModelDiagnosticSourceKind.UNSUPPORTED -> return row(CurrentModelObservationState.UNSUPPORTED_FILE)
                ModelDiagnosticSourceKind.REGULAR -> Unit
            }
            if ((before.reportedLength ?: 0L) > maximumFileBytes ||
                (before.reportedLength ?: 0L) > budget.remaining
            ) {
                return row(CurrentModelObservationState.CAPPED)
            }
            val digest = MessageDigest.getInstance("SHA-256")
            var count = 0L
            // Failed/changed reads consume the same payload budget. At an exact boundary only
            // one extra transport byte is requested to distinguish EOF from a truncated hash.
            // Total transport is bounded by maximumTotalBytes + at most one probe per row.
            source.open().use { input ->
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val remaining = minOf(maximumFileBytes - count, budget.remaining)
                    if (remaining == 0L) {
                        val probe = input.read(buffer, 0, 1)
                        if (probe == -1) break
                        if (probe == 1) {
                            observedBytes = count + 1L
                            throw ModelDiagnosticReadCap()
                        }
                        throw IOException("Invalid model stream progress")
                    }
                    val read = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                    if (read == -1) break
                    if (read <= 0 || read > buffer.size ||
                        read > remaining
                    ) {
                        throw IOException("Invalid model stream progress")
                    }
                    count += read
                    budget.remaining -= read
                    observedBytes = count
                    digest.update(buffer, 0, read)
                }
            }
            observedBytes = count
            val after = source.metadata()
            if (!before.sameObservation(after) ||
                ((before.reportedLength ?: 0L) > 0L && before.reportedLength != count) ||
                ((after.reportedLength ?: 0L) > 0L && after.reportedLength != count)
            ) {
                return row(CurrentModelObservationState.CHANGED)
            }
            row(
                CurrentModelObservationState.OBSERVED,
                digest.digest().joinToString("") {
                    "%02x".format(it.toInt() and 0xff)
                },
            )
        } catch (error: ModelDiagnosticReadCap) {
            rethrowCritical(error)
            row(CurrentModelObservationState.CAPPED)
        } catch (error: ModelDiagnosticChanged) {
            rethrowCritical(error)
            row(CurrentModelObservationState.CHANGED)
        } catch (error: ModelDiagnosticUnsupported) {
            rethrowCritical(error)
            row(CurrentModelObservationState.UNSUPPORTED_FILE)
        } catch (error: IOException) {
            rethrowCritical(error)
            row(CurrentModelObservationState.UNREADABLE)
        } catch (error: SecurityException) {
            rethrowCritical(error)
            row(CurrentModelObservationState.UNREADABLE)
        }
    }

    private class ReadBudget(var remaining: Long)
    private class ModelDiagnosticReadCap : IOException()

    /** InputStream.use may attach a close cancellation/fatal error to an ordinary read error. */
    private fun rethrowCritical(error: Throwable) {
        val seen = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
        val pending = ArrayDeque<Throwable>()
        pending.add(error)
        while (pending.isNotEmpty()) {
            val next = pending.removeLast()
            if (!seen.add(next)) continue
            if (next is CancellationException || next is Error) throw next
            next.cause?.let { pending.add(it) }
            next.suppressed.forEach { pending.add(it) }
        }
    }
}

internal class ModelDiagnosticSelectionLimit : IOException()
internal class ModelDiagnosticChanged : IOException()
internal class ModelDiagnosticUnsupported : IOException()

/** Read-only candidate discovery mirrors role priority, but never calls the copying resolver. */
internal object CurrentModelDiagnosticSources {
    private const val MAX_DIRECTORY_ENTRIES = 64

    fun discover(
        context: Context,
        downloadedDirectory: File,
        safCacheDirectory: File,
        safDirectory: () -> UniFile?,
        alphabetAsset: String,
        layoutKeyword: String = "rfdetr",
        detectorKeyword: String,
        ocrBaseKeyword: String,
        ocrMixedSuffix: String,
        ocrNgramName: String? = "manga_ngram_v03.bin",
        maskKeyword: String = "mask_unet",
        aotKeyword: String = "aot_1024",
    ): ModelDiagnosticCandidates = selectCandidates(
        downloaded = ModelFileAccess.withStableNames { localDirectory(downloadedDirectory) },
        sourceDirectory = { safDirectory()?.let { directory(context, it) } },
        privateCache = { localCache(safCacheDirectory) },
        alphabetSource = AssetSource(context, alphabetAsset),
        layoutKeyword = layoutKeyword,
        detectorKeyword = detectorKeyword,
        ocrBaseKeyword = ocrBaseKeyword,
        ocrMixedSuffix = ocrMixedSuffix,
        ocrNgramName = ocrNgramName,
        maskKeyword = maskKeyword,
        aotKeyword = aotKeyword,
    )

    /** Pure selection is kept separate from listing/opening platform resources. */
    internal fun selectCandidates(
        downloaded: ModelDiagnosticDirectory,
        sourceDirectory: () -> ModelDiagnosticDirectory?,
        privateCache: () -> ModelDiagnosticDirectory,
        alphabetSource: ModelDiagnosticSource,
        layoutKeyword: String = "rfdetr",
        detectorKeyword: String,
        ocrBaseKeyword: String,
        ocrMixedSuffix: String,
        ocrNgramName: String? = "manga_ngram_v03.bin",
        maskKeyword: String = "mask_unet",
        aotKeyword: String = "aot_1024",
    ): ModelDiagnosticCandidates {
        val roleSpecs = listOf(
            RoleSpec(layoutKeyword, CurrentModelRole.LAYOUT_PARAM, CurrentModelRole.LAYOUT_BIN),
            RoleSpec(detectorKeyword, CurrentModelRole.DETECTOR_PARAM, CurrentModelRole.DETECTOR_BIN),
            RoleSpec(
                ocrBaseKeyword,
                CurrentModelRole.OCR_BASE_PARAM,
                CurrentModelRole.OCR_BIN,
                ocrMixedSuffix,
                ocrNgramName,
            ),
            RoleSpec(maskKeyword, CurrentModelRole.MASK_PARAM, CurrentModelRole.MASK_BIN),
            RoleSpec(aotKeyword, CurrentModelRole.AOT_PARAM, CurrentModelRole.AOT_BIN),
        )
        var saf: ModelDiagnosticDirectory? = null
        var safQueried = false
        val result = ArrayList<ModelDiagnosticCandidate>()
        var ambiguous = false
        for (spec in roleSpecs) {
            val localMatches = downloaded.entries.filter { matches(it.name, spec.keyword) }
            val local = selectParam(localMatches, downloaded)
            if (local != null) {
                val multiple = localMatches.size > 1
                ambiguous = ambiguous || multiple
                addRole(result, spec, local, downloaded, CurrentModelLocation.APP_DOWNLOADED, multiple)
            } else {
                if (!safQueried) {
                    safQueried = true
                    saf = sourceDirectory()
                }
                val candidates = saf
                val sourceMatches = candidates?.entries?.filter { matches(it.name, spec.keyword) }.orEmpty()
                val selected = candidates?.let { selectParam(sourceMatches, it) }
                val multiple = sourceMatches.size > 1
                ambiguous = ambiguous || multiple
                if (selected == null || candidates == null) {
                    result += ModelDiagnosticCandidate(spec.paramRole, CurrentModelLocation.SAF_SOURCE, null)
                    result += ModelDiagnosticCandidate(spec.binRole, CurrentModelLocation.SAF_SOURCE, null)
                    if (spec.mixedSuffix != null) {
                        result +=
                            ModelDiagnosticCandidate(
                                CurrentModelRole.OCR_MIXED_PARAM,
                                CurrentModelLocation.SAF_SOURCE,
                                null,
                            )
                    }
                    if (spec.ngramName != null) {
                        result +=
                            ModelDiagnosticCandidate(
                                CurrentModelRole.OCR_NGRAM_BIN,
                                CurrentModelLocation.SAF_SOURCE,
                                null,
                            )
                    }
                } else {
                    val matchedNgram = candidates.entries.firstOrNull { isNgramBin(it.name) }?.name
                    addRole(
                        result,
                        spec,
                        selected,
                        candidates,
                        CurrentModelLocation.SAF_SOURCE,
                        multiple,
                        resolvedNgramName = matchedNgram,
                    )
                    // Only the already selected names may be inspected in the private SAF cache directory.
                    // Do not list unrelated private app files merely to find an old SAF copy.
                    val cache = privateCache()
                    addNamedRole(
                        result,
                        spec,
                        selected.name,
                        cache,
                        CurrentModelLocation.PRIVATE_SAF_CACHE,
                        multiple,
                        resolvedNgramName = matchedNgram,
                    )
                }
            }
        }
        result +=
            ModelDiagnosticCandidate(CurrentModelRole.ALPHABET_ASSET, CurrentModelLocation.APK_ASSET, alphabetSource)
        if (result.size > CurrentModelDiagnostics.MAX_FILES) throw ModelDiagnosticSelectionLimit()
        return ModelDiagnosticCandidates(
            selectionState = if (ambiguous) {
                CurrentModelSelectionState.AMBIGUOUS
            } else {
                CurrentModelSelectionState.COMPLETE
            },
            // File.listFiles() and provider cursors do not define a portable ordering contract.
            candidateOrderNotGuaranteed = true,
            files = result.toList(),
        )
    }

    private fun addRole(
        output: MutableList<ModelDiagnosticCandidate>,
        spec: RoleSpec,
        selected: ModelDiagnosticNamedSource,
        directory: ModelDiagnosticDirectory,
        location: CurrentModelLocation,
        ambiguous: Boolean,
        resolvedNgramName: String? = null,
    ) = addNamedRole(output, spec, selected.name, directory, location, ambiguous, resolvedNgramName)

    private fun addNamedRole(
        output: MutableList<ModelDiagnosticCandidate>,
        spec: RoleSpec,
        paramName: String,
        directory: ModelDiagnosticDirectory,
        location: CurrentModelLocation,
        ambiguous: Boolean,
        resolvedNgramName: String? = null,
    ) {
        fun add(role: CurrentModelRole, name: String) {
            output += ModelDiagnosticCandidate(role, location, directory.source(name), selectionAmbiguous = ambiguous)
        }
        add(spec.paramRole, paramName)
        add(spec.binRole, binName(paramName))
        spec.mixedSuffix?.let {
            add(CurrentModelRole.OCR_MIXED_PARAM, paramName.removeSuffix(".ncnn.param").removeSuffix(".param") + it)
        }
        spec.ngramName?.let { fallbackNgram ->
            val effectiveNgram = resolvedNgramName
                ?: directory.entries.firstOrNull { isNgramBin(it.name) }?.name
                ?: fallbackNgram
            add(CurrentModelRole.OCR_NGRAM_BIN, effectiveNgram)
        }
    }

    private fun isNgramBin(name: String): Boolean {
        val lower = name.lowercase(java.util.Locale.ROOT)
        return !lower.startsWith(".") &&
            lower.endsWith(".bin") &&
            !lower.endsWith(".ncnn.bin") &&
            lower.contains("manga_ngram")
    }

    /**
     * Prefers the first matching `.param` whose derived `.bin` name is present in the same
     * directory listing, falling back to the first matching `.param` if no name pair exists.
     * This compares entry names only and does not check file type, readability, or integrity.
     */
    private fun selectParam(
        matches: List<ModelDiagnosticNamedSource>,
        directory: ModelDiagnosticDirectory,
    ): ModelDiagnosticNamedSource? {
        if (matches.size <= 1) return matches.firstOrNull()
        val entryNames = directory.entries.mapTo(HashSet(directory.entries.size)) { it.name }
        return matches.firstOrNull { binName(it.name) in entryNames } ?: matches.firstOrNull()
    }

    private fun binName(paramName: String): String = paramName.removeSuffix(".param") + ".bin"

    private fun matches(name: String, keyword: String): Boolean = name.lowercase(java.util.Locale.ROOT).let {
        !it.startsWith(".") && it.endsWith(".param") && it.contains(keyword)
    }

    private fun directory(context: Context, dir: UniFile): ModelDiagnosticDirectory = when (dir.uri.scheme) {
        "file" -> localDirectory(File(dir.uri.path ?: throw IOException("Missing model directory")))
        "content" -> contentDirectory(context, dir.uri)
        else -> throw IOException("Unsupported model directory")
    }

    private fun localDirectory(directory: File): ModelDiagnosticDirectory {
        if (Files.isSymbolicLink(directory.toPath())) throw IOException("Model directory is a link")
        val root = directory.canonicalFile
        val attrs = try {
            Files.readAttributes(root.toPath(), BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        } catch (_: NoSuchFileException) {
            return ModelDiagnosticDirectory(emptyList())
        }
        if (!attrs.isDirectory || attrs.isSymbolicLink) throw IOException("Invalid model directory")
        val fence = DirectoryFence(attrs.fileKey(), attrs.creationTime())
        val entries = ArrayList<ModelDiagnosticNamedSource>()
        Files.newDirectoryStream(root.toPath()).use { children ->
            for (child in children) {
                if (entries.size == MAX_DIRECTORY_ENTRIES) throw ModelDiagnosticSelectionLimit()
                val name = child.fileName.toString()
                entries += ModelDiagnosticNamedSource(name, LocalSource(root, fence, name))
            }
        }
        return ModelDiagnosticDirectory(entries)
    }

    private object MissingLocalSource : ModelDiagnosticSource {
        override fun metadata() = ModelDiagnosticMetadata(
            ModelDiagnosticSourceKind.MISSING,
            null,
            null,
            CurrentModelStabilityCheck.LOCAL_FILE_ATTRIBUTES,
        )

        override fun open(): InputStream = throw NoSuchFileException("Missing model cache directory")
    }

    private object UnsupportedLocalSource : ModelDiagnosticSource {
        override fun metadata() = ModelDiagnosticMetadata(
            ModelDiagnosticSourceKind.UNSUPPORTED,
            null,
            null,
            CurrentModelStabilityCheck.LOCAL_FILE_ATTRIBUTES,
        )

        override fun open(): InputStream = throw ModelDiagnosticUnsupported()
    }

    internal fun localCache(directory: File): ModelDiagnosticDirectory {
        if (Files.isSymbolicLink(directory.toPath())) {
            return ModelDiagnosticDirectory(emptyList(), exactSource = { UnsupportedLocalSource })
        }
        val root = directory.canonicalFile
        val attributes = try {
            Files.readAttributes(root.toPath(), BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        } catch (_: NoSuchFileException) {
            return ModelDiagnosticDirectory(emptyList())
        }
        if (!attributes.isDirectory || attributes.isSymbolicLink) {
            return ModelDiagnosticDirectory(emptyList(), exactSource = { UnsupportedLocalSource })
        }
        val fence = DirectoryFence(attributes.fileKey(), attributes.creationTime())
        return ModelDiagnosticDirectory(emptyList(), exactSource = { name -> LocalSource(root, fence, name) })
    }

    /** Exact-name adapter shared by the cache path and ordinary-file boundary tests. */
    internal fun exactLocalSource(directory: File, name: String): ModelDiagnosticSource {
        if (Files.isSymbolicLink(directory.toPath())) return UnsupportedLocalSource
        val root = directory.canonicalFile
        val attributes = try {
            Files.readAttributes(root.toPath(), BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        } catch (_: NoSuchFileException) {
            return MissingLocalSource
        }
        if (!attributes.isDirectory || attributes.isSymbolicLink) return UnsupportedLocalSource
        val fence = DirectoryFence(attributes.fileKey(), attributes.creationTime())
        return LocalSource(root, fence, name)
    }

    private fun contentDirectory(context: Context, uri: Uri): ModelDiagnosticDirectory {
        val authority = uri.authority ?: throw IOException("Missing model authority")
        val documentId = try {
            DocumentsContract.getDocumentId(uri)
        } catch (error: IllegalArgumentException) {
            throw IOException("Invalid model directory document", error)
        }
        if (documentId.length > MAX_DOCUMENT_ID_CHARS) throw ModelDiagnosticSelectionLimit()
        val tree = DocumentsContract.isTreeUri(uri)
        val children = if (tree) {
            DocumentsContract.buildChildDocumentsUriUsingTree(uri, documentId)
        } else {
            DocumentsContract.buildChildDocumentsUri(authority, documentId)
        }
        val projection =
            arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME)
        val entries = ArrayList<ModelDiagnosticNamedSource>()
        val cursor = context.contentResolver.query(children, projection, null, null, null)
            ?: throw IOException("Cannot list model directory")
        cursor.use {
            while (it.moveToNext()) {
                if (entries.size == MAX_DIRECTORY_ENTRIES) throw ModelDiagnosticSelectionLimit()
                if (it.isNull(0) || it.isNull(1)) throw IOException("Invalid model directory row")
                val id = it.getString(0)
                val name = it.getString(1)
                if (id.length > MAX_DOCUMENT_ID_CHARS) throw ModelDiagnosticSelectionLimit()
                if (!safeName(name)) throw ModelDiagnosticUnsupported()
                val child = if (tree) {
                    DocumentsContract.buildDocumentUriUsingTree(
                        uri,
                        id,
                    )
                } else {
                    DocumentsContract.buildDocumentUri(authority, id)
                }
                entries += ModelDiagnosticNamedSource(name, DocumentSource(context, child, id, name))
            }
        }
        return ModelDiagnosticDirectory(entries)
    }

    private data class RoleSpec(
        val keyword: String,
        val paramRole: CurrentModelRole,
        val binRole: CurrentModelRole,
        val mixedSuffix: String? = null,
        val ngramName: String? = null,
    )
    private data class DirectoryFence(val fileKey: Any?, val created: FileTime)
    private data class LocalStamp(val fileKey: Any?, val created: FileTime, val modified: FileTime, val size: Long)

    private class LocalSource(val root: File, val rootFence: DirectoryFence, val name: String) : ModelDiagnosticSource {
        private fun target(): File {
            if (!safeName(name)) throw ModelDiagnosticUnsupported()
            val currentRoot = try {
                Files.readAttributes(root.toPath(), BasicFileAttributes::class.java, NOFOLLOW_LINKS)
            } catch (_: NoSuchFileException) {
                throw ModelDiagnosticChanged()
            }
            if (!currentRoot.isDirectory || currentRoot.isSymbolicLink || root.canonicalFile != root ||
                DirectoryFence(currentRoot.fileKey(), currentRoot.creationTime()) != rootFence
            ) {
                throw ModelDiagnosticChanged()
            }
            val file = File(root, name)
            if (Files.isSymbolicLink(file.toPath()) ||
                file.canonicalFile.parentFile != root
            ) {
                throw ModelDiagnosticUnsupported()
            }
            return file
        }

        override fun metadata(): ModelDiagnosticMetadata {
            val file = target()
            val attrs = try {
                Files.readAttributes(file.toPath(), BasicFileAttributes::class.java, NOFOLLOW_LINKS)
            } catch (_: NoSuchFileException) {
                return ModelDiagnosticMetadata(
                    ModelDiagnosticSourceKind.MISSING,
                    null,
                    null,
                    CurrentModelStabilityCheck.LOCAL_FILE_ATTRIBUTES,
                )
            }
            return ModelDiagnosticMetadata(
                kind = if (attrs.isRegularFile && !attrs.isSymbolicLink) {
                    ModelDiagnosticSourceKind.REGULAR
                } else {
                    ModelDiagnosticSourceKind.UNSUPPORTED
                },
                reportedLength = attrs.size(),
                stamp = LocalStamp(attrs.fileKey(), attrs.creationTime(), attrs.lastModifiedTime(), attrs.size()),
                stabilityCheck = CurrentModelStabilityCheck.LOCAL_FILE_ATTRIBUTES,
            )
        }

        override fun open(): InputStream = Files.newInputStream(target().toPath(), READ, NOFOLLOW_LINKS)
    }

    private data class DocumentStamp(
        val id: String,
        val name: String,
        val mime: String?,
        val size: Long?,
        val modified: Long?,
    )

    private class DocumentSource(
        val context: Context,
        val uri: Uri,
        val id: String,
        val name: String,
    ) : ModelDiagnosticSource {
        override fun metadata(): ModelDiagnosticMetadata {
            if (!safeName(
                    name,
                )
            ) {
                return ModelDiagnosticMetadata(
                    ModelDiagnosticSourceKind.UNSUPPORTED,
                    null,
                    null,
                    CurrentModelStabilityCheck.PROVIDER_METADATA_ONLY,
                )
            }
            val projection = arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
                DocumentsContract.Document.COLUMN_SIZE,
                DocumentsContract.Document.COLUMN_LAST_MODIFIED,
            )
            val cursor = context.contentResolver.query(uri, projection, null, null, null)
                ?: throw IOException("Cannot inspect model document")
            cursor.use {
                if (!it.moveToFirst()) {
                    return ModelDiagnosticMetadata(
                        ModelDiagnosticSourceKind.MISSING,
                        null,
                        null,
                        CurrentModelStabilityCheck.PROVIDER_METADATA_ONLY,
                    )
                }
                if (it.isNull(0) || it.isNull(1) || it.getString(0) != id ||
                    it.getString(1) != name
                ) {
                    throw ModelDiagnosticChanged()
                }
                val mime = if (it.isNull(2)) null else it.getString(2)
                val size = if (it.isNull(3)) null else it.getLong(3)
                val modified = if (it.isNull(4)) null else it.getLong(4)
                if (it.moveToNext()) throw IOException("Unexpected model document count")
                return ModelDiagnosticMetadata(
                    if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                        ModelDiagnosticSourceKind.UNSUPPORTED
                    } else {
                        ModelDiagnosticSourceKind.REGULAR
                    },
                    size,
                    DocumentStamp(id, name, mime, size, modified),
                    CurrentModelStabilityCheck.PROVIDER_METADATA_ONLY,
                )
            }
        }

        override fun open(): InputStream =
            context.contentResolver.openInputStream(uri) ?: throw IOException("Cannot open model document")
    }

    private class AssetSource(val context: Context, val name: String) : ModelDiagnosticSource {
        // Runtime factory reads this asset with readLines(); these bytes are deliberately
        // distinct from the engine's canonical hash of the resulting alphabet strings.
        override fun metadata() = ModelDiagnosticMetadata(
            ModelDiagnosticSourceKind.REGULAR,
            null,
            null,
            CurrentModelStabilityCheck.APK_ASSET,
        )
        override fun open(): InputStream = context.assets.open(name)
    }

    private fun safeName(name: String): Boolean = name.isNotEmpty() && name != "." && name != ".." &&
        name.toByteArray(Charsets.UTF_8).size <= 255 && name.none { it == '/' || it == '\\' || it.isISOControl() } &&
        !File(name).isAbsolute && !Regex("^[A-Za-z]:").containsMatchIn(name)

    private const val MAX_DOCUMENT_ID_CHARS = 16 * 1024
}
