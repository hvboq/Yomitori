package eu.kanade.tachiyomi.data.translation

import li.joye.yakuyomi.engine.ModelFileAccess
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.channels.FileChannel
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import java.nio.file.attribute.PosixFilePermission.OWNER_EXECUTE
import java.nio.file.attribute.PosixFilePermission.OWNER_READ
import java.nio.file.attribute.PosixFilePermission.OWNER_WRITE
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.util.Locale

internal class ModelSourceException(message: String, cause: Exception? = null) : IOException(message, cause)

/**
 * Bounded, streaming SAF-to-private-file cache. A size match is never content identity.
 * Failed source reads and incomplete copies leave the previous cache file untouched.
 * A replacement is published only after both source observations and a closed-file readback agree.
 * [ensureLocal] verifies a single resolver input; [ensureNcnnFamily] stages and verifies all
 * members of one NCNN family before publishing under [ModelFileAccess.withStableNames], moving
 * the shared `.bin` out of its live name across multi-file updates so interruption cannot leave
 * a mixed pair for base or mixed graphs.
 * This does not claim an atomic cross-family snapshot of an entire model set.
 * Non-null filesystem file keys are strict node fences. Filesystems without them (including the
 * Windows JDK provider) use creation/type/canonical-path metadata, with size/mtime/content checks
 * around file reads. That fallback is observational metadata fencing, not native inode identity;
 * creation times can be unsupported, coarse or mutable. The app-private directory is the OS boundary.
 */
internal object SafModelCache {
    // Keep the per-file bound aligned with inference-core ModelDownloader's manifest validator.
    internal const val MAX_MODEL_BYTES = 1024L * 1024 * 1024

    // Official models-v5 full set (detector + OCR + inpainter + night charseg = 11 files) is
    // 394,404,918 bytes (~376.1 MiB). 1 GiB covers the official set and fp32 BYOM variants
    // (~752 MiB) while bounding total private SAF cache growth.
    internal const val MAX_TOTAL_CACHE_BYTES = 1024L * 1024 * 1024

    // Require at least 256 MiB usable filesystem space beyond staging peaks.
    internal const val MIN_FREE_SPACE_BYTES = 256L * 1024 * 1024
    private const val BUFFER_BYTES = 64 * 1024
    private const val TEMP_PREFIX = ".saf-model-cache-"
    private const val TEMP_SUFFIX = ".tmp"

    // Serializes SAF cache mutations and budget checks; ModelFileAccess.withStableNames is only
    // acquired inside this lock for brief publication or pruning, keeping readers unblocked while staging.
    private val cacheLock = Any()

    internal data class Source(
        val name: String,
        val sourceLength: () -> Long,
        val openSource: () -> InputStream,
    )

    /** Production uses same-filesystem atomic replacement, also used by ModelDownloader. */
    internal interface FileIo {
        fun openTemporary(file: File): OutputStream
        fun publish(temporary: File, target: File)
        fun delete(target: File) {
            Files.delete(target.toPath())
        }
    }

    internal object SystemFileIo : FileIo {
        override fun openTemporary(file: File): OutputStream =
            Files.newOutputStream(file.toPath(), WRITE, NOFOLLOW_LINKS)

        override fun publish(temporary: File, target: File) {
            Files.move(temporary.toPath(), target.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        }
    }

    fun ensureLocal(
        directory: File,
        name: String?,
        sourceLength: () -> Long,
        openSource: () -> InputStream,
        maximumBytes: Long = MAX_MODEL_BYTES,
        fileIo: FileIo = SystemFileIo,
        maxTotalBytes: Long = MAX_TOTAL_CACHE_BYTES,
        minFreeSpaceBytes: Long = MIN_FREE_SPACE_BYTES,
        availableBytes: (File) -> Long = { it.usableSpace },
    ): File {
        val source = Source(name ?: "model.onnx", sourceLength, openSource)
        return ensureFiles(
            directory = directory,
            sources = listOf(source.name to source),
            maximumBytes = maximumBytes,
            maxTotalBytes = maxTotalBytes,
            minFreeSpaceBytes = minFreeSpaceBytes,
            availableBytes = availableBytes,
            fileIo = fileIo,
            orphanMatcher = null,
        )
    }

    fun ensureNcnnFamily(
        directory: File,
        param: Source,
        bin: Source,
        mixed: Source? = null,
        optionalMixedName: String? = null,
        maximumBytes: Long = MAX_MODEL_BYTES,
        fileIo: FileIo = SystemFileIo,
        maxTotalBytes: Long = MAX_TOTAL_CACHE_BYTES,
        minFreeSpaceBytes: Long = MIN_FREE_SPACE_BYTES,
        availableBytes: (File) -> Long = { it.usableSpace },
        orphanMatcher: ((String) -> Boolean)? = null,
    ): File {
        val mixedName = optionalMixedName ?: mixed?.name
        require(mixed == null || mixed.name == mixedName) { "Conflicting mixed model cache filename" }
        val sources = buildList {
            add(param.name to param)
            if (mixedName != null) add(mixedName to mixed)
            add(bin.name to bin)
        }
        return ensureFiles(
            directory = directory,
            sources = sources,
            maximumBytes = maximumBytes,
            maxTotalBytes = maxTotalBytes,
            minFreeSpaceBytes = minFreeSpaceBytes,
            availableBytes = availableBytes,
            fileIo = fileIo,
            orphanMatcher = orphanMatcher,
        )
    }

    /**
     * Safely removes stale worker-owned temporary files and regular non-symlink files matching
     * [shouldDelete] inside an existing dedicated cache [directory].
     */
    fun prune(
        directory: File,
        shouldDelete: (String) -> Boolean,
    ): Int = synchronized(cacheLock) {
        val root = prepareCacheDirectory(directory, createIfMissing = false) ?: return@synchronized 0
        ModelFileAccess.withStableNames {
            val boundary = DirectoryBoundary(root)
            var removed = 0
            Files.newDirectoryStream(root.toPath()).use { stream ->
                for (child in stream) {
                    val name = child.fileName.toString()
                    val isTemp = isTempName(name)
                    if (!isTemp && !shouldDelete(name)) continue
                    boundary.requireChild(child.toFile())
                    val attrs = try {
                        Files.readAttributes(child, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
                    } catch (_: NoSuchFileException) {
                        continue
                    }
                    if (!attrs.isRegularFile || attrs.isSymbolicLink) continue
                    if (Files.deleteIfExists(child) && !isTemp) {
                        removed++
                    }
                }
            }
            removed
        }
    }

    // For a family the first entry is its base graph and the last is its shared weights.
    private fun ensureFiles(
        directory: File,
        sources: List<Pair<String, Source?>>,
        maximumBytes: Long,
        maxTotalBytes: Long,
        minFreeSpaceBytes: Long,
        availableBytes: (File) -> Long,
        fileIo: FileIo,
        orphanMatcher: ((String) -> Boolean)?,
    ): File {
        require(maximumBytes in 1..MAX_MODEL_BYTES) { "Invalid model cache byte bound" }
        require(maxTotalBytes in 1..MAX_TOTAL_CACHE_BYTES) { "Invalid total model cache byte bound" }
        require(minFreeSpaceBytes >= 0L) { "Invalid free space reserve" }
        val names = sources.map { it.first }
        names.forEach(::requireSafeName)
        require(names.distinctBy { it.lowercase(Locale.ROOT) }.size == names.size) { "Duplicate model cache filename" }
        return synchronized(cacheLock) {
            val root = checkNotNull(prepareCacheDirectory(directory, createIfMissing = true))
            val targets = names.map { File(root, it) }
            val targetKeys = names.map { it.lowercase(Locale.ROOT) }.toSet()
            val boundary = DirectoryBoundary(root)
            val tracked = mutableListOf<TrackedTemporary>()
            var failure: Throwable? = null
            try {
                val members = sources.zip(targets) { (_, source), target ->
                    CacheMember(target, source, inspectTarget(boundary, target))
                }
                val changes = members.filter { entry ->
                    val source = entry.source ?: return@filter entry.previous != null
                    val expected = fingerprintSource(source.sourceLength, source.openSource, maximumBytes)
                    val cached = entry.previous?.takeIf { it.bytes == expected.bytes }?.let {
                        fingerprintFile(boundary, entry.target, it, maximumBytes)
                    }
                    if (cached == expected) return@filter false
                    requireTargetUnchanged(boundary, entry.target, entry.previous)
                    entry.expected = expected
                    true
                }
                val plannedStagingBytes = changes.fold(0L) { acc, entry ->
                    val expected = entry.expected ?: return@fold acc
                    saturatedAdd(acc, expected.bytes)
                }
                if (plannedStagingBytes > 0L) {
                    checkBudget(
                        boundary = boundary,
                        members = members,
                        targetKeys = targetKeys,
                        plannedStagingBytes = plannedStagingBytes,
                        maxTotalBytes = maxTotalBytes,
                        minFreeSpaceBytes = minFreeSpaceBytes,
                        availableBytes = availableBytes,
                        orphanMatcher = orphanMatcher,
                    )
                    for (entry in changes) {
                        val source = entry.source ?: continue
                        val expected = checkNotNull(entry.expected)
                        requireTargetUnchanged(boundary, entry.target, entry.previous)
                        entry.staged = stageSource(boundary, source, expected, fileIo, tracked)
                    }
                }
                val bin = members.last()
                val hiddenBin = if (changes.size > 1 &&
                    bin.previous != null
                ) {
                    createTrackedTemporary(boundary, tracked)
                } else {
                    null
                }
                ModelFileAccess.withStableNames {
                    for (entry in members) {
                        requireTargetUnchanged(boundary, entry.target, entry.previous)
                        entry.staged?.let { requireStagedUnchanged(boundary, it) }
                    }
                    hiddenBin?.let { requireTemporaryFence(boundary, it) }
                    when (changes.size) {
                        0 -> Unit
                        1 -> applyMemberMutation(fileIo, changes.single())
                        else -> publishFamilyWithBinGate(fileIo, bin, changes, hiddenBin)
                    }
                    sweepStaleAndOrphansLocked(
                        boundary = boundary,
                        targetKeys = targetKeys,
                        trackedTempNames = tracked.mapTo(HashSet(tracked.size)) { it.file.name },
                        orphanMatcher = orphanMatcher,
                    )
                }
                targets.first()
            } catch (error: Throwable) {
                failure = error
                throw error
            } finally {
                cleanupTemporaries(boundary, tracked, failure)
            }
        }
    }

    private fun prepareCacheDirectory(directory: File, createIfMissing: Boolean): File? {
        if (Files.isSymbolicLink(directory.toPath())) fail("Model cache directory must not be a symbolic link")
        val absolute = directory.absoluteFile
        val parent = absolute.parentFile ?: fail("Invalid model cache directory")
        val path = absolute.toPath()
        if (Files.isSymbolicLink(path)) fail("Model cache directory must not be a symbolic link")
        if (Files.isSymbolicLink(parent.toPath())) fail("Model cache directory parent must not be a symbolic link")
        if (!Files.exists(path, NOFOLLOW_LINKS)) {
            if (!createIfMissing) return null
            try {
                if (path.fileSystem.supportedFileAttributeViews().contains("posix")) {
                    Files.createDirectory(
                        path,
                        PosixFilePermissions.asFileAttribute(setOf(OWNER_READ, OWNER_WRITE, OWNER_EXECUTE)),
                    )
                } else {
                    Files.createDirectory(path)
                }
            } catch (_: FileAlreadyExistsException) {
                // Re-verified below without following symbolic links.
            }
        }
        val attrs = Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        if (!attrs.isDirectory || attrs.isSymbolicLink) fail("Invalid model cache directory")
        val canonicalParent = parent.canonicalFile
        val canonical = absolute.canonicalFile
        if (canonical != File(canonicalParent, absolute.name)) {
            fail("Model cache directory must not be a symbolic link")
        }
        return canonical
    }

    private fun checkBudget(
        boundary: DirectoryBoundary,
        members: List<CacheMember>,
        targetKeys: Set<String>,
        plannedStagingBytes: Long,
        maxTotalBytes: Long,
        minFreeSpaceBytes: Long,
        availableBytes: (File) -> Long,
        orphanMatcher: ((String) -> Boolean)?,
    ) {
        boundary.verify()
        val root = boundary.root
        var unrelatedLiveBytes = 0L
        Files.newDirectoryStream(root.toPath()).use { stream ->
            for (child in stream) {
                val name = child.fileName.toString()
                boundary.requireChild(child.toFile())
                val attrs = try {
                    Files.readAttributes(child, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
                } catch (_: NoSuchFileException) {
                    continue
                }
                if (!attrs.isRegularFile || attrs.isSymbolicLink) continue
                if (isTempName(name)) {
                    try {
                        Files.deleteIfExists(child)
                        continue
                    } catch (_: IOException) {
                        // Keep counting an undeletable temp file toward total usage.
                    }
                }
                val key = name.lowercase(Locale.ROOT)
                if (key in targetKeys) continue
                if (orphanMatcher != null && orphanMatcher(name)) continue
                unrelatedLiveBytes = saturatedAdd(unrelatedLiveBytes, attrs.size())
            }
        }

        var newFamilyFinalBytes = 0L
        for (entry in members) {
            val finalSize = when {
                entry.expected != null -> entry.expected!!.bytes
                entry.source == null -> 0L
                else -> entry.previous?.bytes ?: 0L
            }
            newFamilyFinalBytes = saturatedAdd(newFamilyFinalBytes, finalSize)
        }

        if (saturatedAdd(unrelatedLiveBytes, newFamilyFinalBytes) > maxTotalBytes) {
            fail("Model cache exceeds its total byte bound")
        }
        val usable = availableBytes(root)
        if (usable < minFreeSpaceBytes || usable - minFreeSpaceBytes < plannedStagingBytes) {
            fail("Insufficient storage space for model cache")
        }
    }

    private fun sweepStaleAndOrphansLocked(
        boundary: DirectoryBoundary,
        targetKeys: Set<String>,
        trackedTempNames: Set<String>,
        orphanMatcher: ((String) -> Boolean)?,
    ) {
        boundary.verify()
        Files.newDirectoryStream(boundary.root.toPath()).use { stream ->
            for (child in stream) {
                val name = child.fileName.toString()
                val isTemp = isTempName(name)
                if (isTemp) {
                    if (name in trackedTempNames) continue
                } else {
                    if (orphanMatcher == null) continue
                    if (name.lowercase(Locale.ROOT) in targetKeys || !orphanMatcher(name)) continue
                }
                try {
                    boundary.requireChild(child.toFile())
                    val attrs = Files.readAttributes(child, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
                    if (attrs.isRegularFile && !attrs.isSymbolicLink) {
                        Files.deleteIfExists(child)
                    }
                } catch (_: IOException) {
                    // Best-effort cleanup after publication must not fail a verified cache result.
                }
            }
        }
    }

    private fun isTempName(name: String): Boolean =
        name.startsWith(TEMP_PREFIX) && name.endsWith(TEMP_SUFFIX)

    private fun saturatedAdd(a: Long, b: Long): Long {
        if (a <= 0L || b <= 0L) return a + b
        return if (a > Long.MAX_VALUE - b) Long.MAX_VALUE else a + b
    }

    private class CacheMember(val target: File, val source: Source?, val previous: FileIdentity?) {
        var expected: Fingerprint? = null
        var staged: TrackedTemporary? = null
    }

    private class TrackedTemporary(
        val file: File,
        var expectedFence: NodeFence? = null,
        var verifiedIdentity: FileIdentity? = null,
        var active: Boolean = true,
    )

    private fun createTrackedTemporary(
        boundary: DirectoryBoundary,
        tracked: MutableList<TrackedTemporary>,
    ): TrackedTemporary {
        val staged = createTemporary(boundary.root)
        val temp = TrackedTemporary(staged)
        tracked += temp
        temp.expectedFence = checkNotNull(inspectTarget(boundary, staged)).fence
        return temp
    }

    private fun stageSource(
        boundary: DirectoryBoundary,
        source: Source,
        expected: Fingerprint,
        fileIo: FileIo,
        tracked: MutableList<TrackedTemporary>,
    ): TrackedTemporary {
        val temp = createTrackedTemporary(boundary, tracked)
        val beforeLength = checkedSourceLength(source.sourceLength, expected.bytes)
        val copied = source.openSource().use { input ->
            fileIo.openTemporary(temp.file).use { output ->
                fingerprint(input, expected.bytes, output)
            }
        }
        verifySourceLength(beforeLength, checkedSourceLength(source.sourceLength, expected.bytes), copied.bytes)
        if (copied != expected) throw ModelSourceException("Model source changed while preparing the cache")

        // Do not publish until writes and both stream closes have succeeded.
        FileChannel.open(temp.file.toPath(), WRITE, NOFOLLOW_LINKS).use { it.force(true) }
        val written = checkNotNull(inspectTarget(boundary, temp.file))
        if (written.fence != temp.expectedFence) fail("Model cache staging node changed")
        if (fingerprintFile(boundary, temp.file, written, expected.bytes) != expected) {
            fail("Model cache readback does not match its source")
        }
        temp.verifiedIdentity = written
        return temp
    }

    private fun requireStagedUnchanged(boundary: DirectoryBoundary, staged: TrackedTemporary) {
        if (inspectTarget(boundary, staged.file) != checkNotNull(staged.verifiedIdentity)) {
            fail("Model cache staging node changed")
        }
    }

    private fun requireTemporaryFence(boundary: DirectoryBoundary, temp: TrackedTemporary) {
        val observed = inspectTarget(boundary, temp.file)
        if (observed == null || observed.fence != temp.expectedFence) {
            fail("Model cache staging node changed")
        }
    }

    private fun applyMemberMutation(fileIo: FileIo, entry: CacheMember) {
        val staged = entry.staged
        if (staged != null) {
            fileIo.publish(staged.file, entry.target)
            staged.active = false
        } else {
            fileIo.delete(entry.target)
        }
    }

    private fun publishFamilyWithBinGate(
        fileIo: FileIo,
        binEntry: CacheMember,
        mutations: List<CacheMember>,
        hiddenBin: TrackedTemporary?,
    ) {
        var binHidden = false
        var graphsMutated = false
        try {
            if (hiddenBin != null) {
                fileIo.publish(binEntry.target, hiddenBin.file)
                hiddenBin.expectedFence = checkNotNull(binEntry.previous).fence
                binHidden = true
            }
            for (entry in mutations) {
                if (entry !== binEntry) {
                    applyMemberMutation(fileIo, entry)
                    graphsMutated = true
                }
            }
            val finalBin = binEntry.staged ?: hiddenBin
            if (finalBin != null) {
                fileIo.publish(finalBin.file, binEntry.target)
                finalBin.active = false
            }
        } catch (error: Throwable) {
            if (binHidden && !graphsMutated) {
                val hidden = checkNotNull(hiddenBin)
                try {
                    fileIo.publish(hidden.file, binEntry.target)
                    hidden.active = false
                } catch (restoreError: Throwable) {
                    if (error !== restoreError) error.addSuppressed(restoreError)
                }
            }
            throw error
        }
    }

    private fun cleanupTemporaries(
        boundary: DirectoryBoundary,
        tracked: List<TrackedTemporary>,
        primaryFailure: Throwable?,
    ) {
        var failure = primaryFailure
        for (item in tracked) {
            if (!item.active) continue
            try {
                val remaining = inspectTarget(boundary, item.file)
                if (remaining != null) {
                    if (remaining.fence != item.expectedFence) fail("Model cache staging node changed")
                    Files.delete(item.file.toPath())
                }
            } catch (cleanupError: Throwable) {
                if (failure == null) {
                    failure = cleanupError
                } else if (failure !== cleanupError) {
                    failure.addSuppressed(cleanupError)
                }
            }
        }
        if (primaryFailure == null && failure != null) throw failure
    }

    private fun requireSafeName(name: String) {
        require(
            name.isNotEmpty() && name.length <= 255 && name != "." && name != ".." &&
                name.toByteArray(Charsets.UTF_8).size <= 255 &&
                name.none { it == '/' || it == '\\' || it.isISOControl() } &&
                !name.lowercase(Locale.ROOT).startsWith(TEMP_PREFIX) &&
                !File(name).isAbsolute && !Regex("^[A-Za-z]:").containsMatchIn(name),
        ) { "Invalid model cache filename" }
    }

    private fun createTemporary(directory: File): File {
        val path = directory.toPath()
        return if (path.fileSystem.supportedFileAttributeViews().contains("posix")) {
            Files.createTempFile(
                path,
                TEMP_PREFIX,
                TEMP_SUFFIX,
                PosixFilePermissions.asFileAttribute(setOf(OWNER_READ, OWNER_WRITE)),
            ).toFile()
        } else {
            Files.createTempFile(path, TEMP_PREFIX, TEMP_SUFFIX).toFile()
        }
    }

    private class DirectoryBoundary(val root: File) {
        private val fence = nodeFence(directoryAttributes())

        fun verify() {
            if (root.canonicalFile != root || nodeFence(directoryAttributes()) != fence) {
                fail("Model cache directory changed")
            }
        }

        fun requireChild(file: File) {
            verify()
            if (file.parentFile != root || file.canonicalFile.parentFile != root) {
                fail("Model cache path escaped its directory")
            }
        }

        private fun directoryAttributes(): BasicFileAttributes {
            val attributes = Files.readAttributes(root.toPath(), BasicFileAttributes::class.java, NOFOLLOW_LINKS)
            if (!attributes.isDirectory || attributes.isSymbolicLink) fail("Invalid model cache directory")
            return attributes
        }
    }

    private sealed interface NodeFence {
        data class FileKey(val value: Any) : NodeFence
        data class Metadata(val created: FileTime) : NodeFence
    }

    // A provider changing between null/non-null keys changes variant and is rejected as well.
    private fun nodeFence(attributes: BasicFileAttributes): NodeFence =
        attributes.fileKey()?.let { NodeFence.FileKey(it) } ?: NodeFence.Metadata(attributes.creationTime())

    private data class FileIdentity(val fence: NodeFence, val bytes: Long, val modified: FileTime)
    private data class Fingerprint(val bytes: Long, val sha256: String)

    private fun inspectTarget(boundary: DirectoryBoundary, file: File): FileIdentity? {
        boundary.requireChild(file)
        val attributes = try {
            Files.readAttributes(file.toPath(), BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        } catch (_: NoSuchFileException) {
            return null
        }
        if (!attributes.isRegularFile || attributes.isSymbolicLink) fail("Invalid model cache target")
        return FileIdentity(nodeFence(attributes), attributes.size(), attributes.lastModifiedTime())
    }

    private fun requireTargetUnchanged(boundary: DirectoryBoundary, target: File, expected: FileIdentity?) {
        if (inspectTarget(boundary, target) != expected) fail("Model cache target changed")
    }

    private fun fingerprintFile(
        boundary: DirectoryBoundary,
        file: File,
        expected: FileIdentity,
        maximumBytes: Long,
    ): Fingerprint {
        requireTargetUnchanged(boundary, file, expected)
        if (expected.bytes !in 0..maximumBytes) fail("Model cache file exceeds its byte bound")
        val result = Files.newInputStream(file.toPath(), READ, NOFOLLOW_LINKS).use {
            fingerprint(it, maximumBytes, readingCache = true)
        }
        requireTargetUnchanged(boundary, file, expected)
        if (result.bytes != expected.bytes) fail("Model cache file length changed")
        return result
    }

    private fun fingerprintSource(
        sourceLength: () -> Long,
        openSource: () -> InputStream,
        maximumBytes: Long,
    ): Fingerprint {
        val before = checkedSourceLength(sourceLength, maximumBytes)
        val result = openSource().use { fingerprint(it, maximumBytes) }
        verifySourceLength(before, checkedSourceLength(sourceLength, maximumBytes), result.bytes)
        return result
    }

    /** SAF returns zero for some unavailable lengths; unknown lengths still have a strict stream cap. */
    private fun checkedSourceLength(sourceLength: () -> Long, maximumBytes: Long): Long = sourceLength().also {
        if (it > maximumBytes) throw ModelSourceException("Model source exceeds its byte bound")
    }

    private fun verifySourceLength(before: Long, after: Long, actual: Long) {
        if ((before > 0 && before != actual) || (after > 0 && after != actual)) {
            throw ModelSourceException("Model source length changed")
        }
    }

    private fun fingerprint(
        input: InputStream,
        maximumBytes: Long,
        output: OutputStream? = null,
        readingCache: Boolean = false,
    ): Fingerprint {
        fun invalidStream(message: String): Nothing {
            if (readingCache) fail(message)
            throw ModelSourceException(message)
        }
        val buffer = ByteArray(BUFFER_BYTES)
        val digest = MessageDigest.getInstance("SHA-256")
        var bytes = 0L
        try {
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                if (count == 0 || count > buffer.size) invalidStream("Model stream made no valid progress")
                if (count.toLong() > maximumBytes - bytes) invalidStream("Model stream exceeds its byte bound")
                output?.write(buffer, 0, count)
                digest.update(buffer, 0, count)
                bytes += count
            }
            if (!readingCache && bytes == 0L) throw ModelSourceException("Empty model source")
            return Fingerprint(bytes, digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) })
        } finally {
            buffer.fill(0)
        }
    }

    private fun fail(message: String): Nothing = throw IOException(message)
}
