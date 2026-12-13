package tachiyomi.source.local.image

import android.content.Context
import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.util.storage.DiskUtil
import okio.ByteString.Companion.encodeUtf8
import tachiyomi.core.common.storage.nameWithoutExtension
import tachiyomi.core.common.storage.sha256
import tachiyomi.core.common.util.system.ImageUtil
import tachiyomi.source.local.io.LocalSourceFileSystem
import tachiyomi.source.local.io.LocalSourcePath
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING

private const val DEFAULT_COVER_NAME = "cover.jpg"

class LocalCoverManager @JvmOverloads constructor(
    private val context: Context,
    private val fileSystem: LocalSourceFileSystem,
    private val maxCoverBytes: Long = MAX_COVER_BYTES,
    private val wrapRawFile: (File) -> UniFile = { checkNotNull(UniFile.fromFile(it)) },
    private val isImage: (UniFile) -> Boolean = { ImageUtil.isImage(it.name) { it.openInputStream() } },
) {

    init {
        require(maxCoverBytes > 0L) { "maxCoverBytes must be positive" }
    }

    fun find(mangaUrl: String): UniFile? {
        return fileSystem.getFilesInMangaDirectory(mangaUrl)
            // Get all file whose names start with "cover"
            .filter { it.isFile && it.nameWithoutExtension.equals("cover", ignoreCase = true) }
            // Get the first actual image
            .firstOrNull(isImage)
    }

    fun update(manga: SManga, inputStream: InputStream): UniFile? = update(manga, inputStream, onlyIfMissing = false)

    internal fun createIfMissing(manga: SManga, inputStream: InputStream): UniFile? =
        update(manga, inputStream, onlyIfMissing = true)

    private fun update(
        manga: SManga,
        inputStream: InputStream,
        onlyIfMissing: Boolean,
    ): UniFile? {
        var temporary: File? = null
        try {
            inputStream.use { input ->
                val dir = fileSystem.getMangaDirectory(manga.url) ?: return null
                val rawDir = LocalSourcePath.rawFileOrNull(dir)
                if (rawDir != null) {
                    val defaultCover = LocalSourcePath.resolveSafeDirectChildFile(rawDir, DEFAULT_COVER_NAME)
                        ?: throw IOException("Unsafe cover path")
                    if (defaultCover.isDirectory && find(manga.url) == null) {
                        throw IOException("Cover path is a directory")
                    }
                } else if (dir.findFile(DEFAULT_COVER_NAME)?.isDirectory == true && find(manga.url) == null) {
                    throw IOException("Cover path is a directory")
                }
                val parent = rawDir?.canonicalFile ?: context.cacheDir
                val file = File.createTempFile(".yomitori-cover-", ".tmp", parent)
                temporary = file
                val copied = file.outputStream().use { out ->
                    copyBounded(input, out, maxCoverBytes, "Cover image")
                }
                if (copied == 0L) throw IOException("Empty cover image")
            }
            // The selected stream can refer to the current cover. Finish and close it before replacing that file.
            val staged = checkNotNull(temporary)
            val (currentDir, target) = synchronized(this) {
                val directory = fileSystem.getMangaDirectory(manga.url)
                    ?: throw IOException("Local cover directory is unavailable")
                val existing = find(manga.url)
                // An explicit edit may have finished while the first page was being read.
                if (onlyIfMissing && existing != null) {
                    manga.thumbnail_url = existing.uri.toString()
                    return existing
                }
                val rawDir = LocalSourcePath.rawFileOrNull(directory)
                val written = if (rawDir != null) {
                    val targetName = existing?.name ?: DEFAULT_COVER_NAME
                    val cover = LocalSourcePath.resolveSafeDirectChildFile(rawDir, targetName)
                        ?: throw IOException("Unsafe cover path")
                    Files.move(staged.toPath(), cover.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
                    val rawTarget = File(rawDir, targetName)
                    if (!LocalSourcePath.isContainedDirectChild(rawDir, rawTarget)) {
                        throw IOException("Unsafe cover path")
                    }
                    wrapRawFile(rawTarget)
                } else {
                    replaceDocument(directory, existing, staged)
                }
                directory to written
            }
            if (LocalSourcePath.isSafeWriteTarget(currentDir, DiskUtil.NOMEDIA_FILE, allowDotFile = true)) {
                DiskUtil.createNoMediaFile(currentDir, context)
            }
            manga.thumbnail_url = target.uri.toString()
            return target
        } finally {
            temporary?.delete()
        }
    }

    private fun replaceDocument(directory: UniFile, existing: UniFile?, staged: File): UniFile {
        val target = existing ?: directory.createFile(DEFAULT_COVER_NAME) ?: throw IOException("Cannot create cover")
        if (!target.isFile || (existing == null && target.name != DEFAULT_COVER_NAME)) {
            throw IOException("Unexpected cover document")
        }
        fun write(file: File) {
            if (file.length() > maxCoverBytes) {
                throw IOException("Cover image exceeds maximum size ($maxCoverBytes bytes)")
            }
            val output =
                context.contentResolver.openOutputStream(target.uri, "wt") ?: throw IOException("Cannot open cover")
            output.use { out ->
                file.inputStream().use { input ->
                    copyBounded(input, out, maxCoverBytes, "Cover image")
                }
            }
            if (target.sha256() != wrapRawFile(file).sha256()) {
                throw IOException("Incomplete cover write")
            }
        }

        // A provider may truncate before throwing. Keep the last good cover across failed retries at the same URI.
        val key = target.uri.toString().encodeUtf8().sha256().hex()
        val recovery = File(context.noBackupFilesDir, "local-cover-$key.previous")
        if (existing != null && !recovery.exists()) {
            val size = existing.length()
            if (size > maxCoverBytes) {
                throw IOException("Existing cover exceeds maximum size ($maxCoverBytes bytes)")
            }
            val backup = File.createTempFile("local-cover-", ".tmp", context.noBackupFilesDir)
            try {
                val copied = existing.openInputStream().use { input ->
                    backup.outputStream().use { out ->
                        copyBounded(input, out, maxCoverBytes, "Existing cover backup")
                    }
                }
                if (size > 0 && copied != size) throw IOException("Incomplete previous cover")
                Files.move(backup.toPath(), recovery.toPath(), ATOMIC_MOVE)
            } finally {
                backup.delete()
            }
        }
        try {
            write(staged)
        } catch (failure: Exception) {
            try {
                if (recovery.isFile) {
                    write(recovery)
                    Files.delete(recovery.toPath())
                } else if (existing == null && !target.delete()) {
                    throw IOException("Cannot remove incomplete cover")
                }
            } catch (restore: Exception) {
                failure.addSuppressed(restore)
            }
            throw failure
        }
        Files.deleteIfExists(recovery.toPath())
        return target
    }

    companion object {
        const val MAX_COVER_BYTES = 32L * 1024 * 1024
        private const val COPY_BUFFER_BYTES = 8 * 1024

        private fun copyBounded(
            input: InputStream,
            output: OutputStream,
            maxBytes: Long,
            label: String,
        ): Long {
            val buffer = ByteArray(COPY_BUFFER_BYTES)
            var total = 0L
            while (true) {
                val remaining = maxBytes - total
                val toRead = minOf(buffer.size.toLong(), remaining + 1L).toInt()
                val count = input.read(buffer, 0, toRead)
                if (count < 0) return total
                if (count == 0) continue
                if (count.toLong() > remaining) {
                    throw IOException("$label exceeds maximum size ($maxBytes bytes)")
                }
                output.write(buffer, 0, count)
                total += count
            }
        }
    }
}
