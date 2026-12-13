package mihon.translation

import android.content.Context
import android.graphics.Bitmap
import android.os.Bundle
import android.system.Os
import android.system.OsConstants
import android.system.StructStat
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.security.MessageDigest
import java.util.UUID

/**
 * Explicitly opted-in private replay evidence; successful files remain for verified host export.
 * Bitmap files contain logical getPixels() ARGB integers in little-endian order (B, G, R, A),
 * including for ALPHA_8 inputs. They are not native pixel buffers or one-byte native alpha masks.
 * No Bitmap, caller byte array, JSON value, or native model handle is retained by this helper.
 */
internal class OcrReplayArtifacts private constructor(
    private val cache: File,
    private val directory: File,
) {
    private val cacheIdentity = Os.lstat(cache.path)
    private val directoryIdentity = Os.lstat(directory.path)
    private val counters = mutableMapOf<Pair<Int, String>, Int>()
    private val encodedPages = mutableSetOf<Int>()
    private val reservedNames = mutableSetOf<String>()
    private val retained = linkedMapOf<String, RetainedFile>()
    private var partialCleanupFailed = false

    @Synchronized
    fun saveEncoded(page: Int, bytes: ByteArray): JSONObject = guarded(2) {
        check(page in PAGES && page !in encodedPages)
        check(bytes.isNotEmpty() && bytes.size.toLong() <= MAX_FILE_BYTES)
        encodedPages += page
        val name = "page$page-encoded.bin"
        saveFile(name, page, "encoded", bytes.size.toLong()) { write -> write(bytes, 0, bytes.size) }
            .json(directory.name)
    }

    /** Only a successfully written encoded page may be read; the caller owns and clears the result. */
    @Synchronized
    fun readEncoded(page: Int): ByteArray = guarded(7) {
        check(page in PAGES && page in encodedPages)
        val record = checkNotNull(retained["page$page-encoded.bin"])
        check(record.role == "encoded" && record.page == page && record.bytes in 1L..MAX_FILE_BYTES)
        readVerified(record, MAX_FILE_BYTES)
    }

    @Synchronized
    fun saveBitmap(page: Int, role: String, bitmap: Bitmap): JSONObject = guarded(3) {
        check(role in BITMAP_ROLES && !bitmap.isRecycled)
        val width = bitmap.width
        val height = bitmap.height
        check(width > 0 && height > 0)
        val rawBytes = Math.multiplyExact(Math.multiplyExact(width.toLong(), height.toLong()), 4L)
        check(rawBytes <= MAX_FILE_BYTES)
        capacity(2, rawBytes + MAX_BITMAP_METADATA_BYTES)
        val stem = nextStem(page, role)
        val density = bitmap.density
        val config = bitmap.config?.name ?: "null"
        val hasAlpha = bitmap.hasAlpha()
        val premultiplied = bitmap.isPremultiplied
        val chunkWidth = minOf(width, CHUNK_PIXELS)
        val chunkRows = if (chunkWidth == width) minOf(height, maxOf(1, CHUNK_PIXELS / width)) else 1
        val pixels = IntArray(chunkWidth * chunkRows)
        val buffer = ByteArray(pixels.size * 4)
        try {
            val raw = saveFile("$stem.argb32le", page, role, rawBytes) { write ->
                var y = 0
                while (y < height) {
                    val rows = minOf(chunkRows, height - y)
                    var x = 0
                    while (x < width) {
                        val columns = minOf(chunkWidth, width - x)
                        bitmap.getPixels(pixels, 0, columns, x, y, columns, rows)
                        val count = columns * rows
                        for (index in 0 until count) {
                            val pixel = pixels[index]
                            val offset = index * 4
                            buffer[offset] = pixel.toByte()
                            buffer[offset + 1] = (pixel ushr 8).toByte()
                            buffer[offset + 2] = (pixel ushr 16).toByte()
                            buffer[offset + 3] = (pixel ushr 24).toByte()
                        }
                        write(buffer, 0, count * 4)
                        x += columns
                    }
                    y += rows
                }
            }
            val metadata = JSONObject().put("schemaVersion", 1).put("page", page).put("role", role)
                .put("representation", REPRESENTATION).put("byteOrder", "LITTLE_ENDIAN")
                .put("channelByteOrder", "B,G,R,A").put("bytesPerLogicalPixel", 4)
                .put("nativeBitmapBuffer", false).put("alpha8NativeBuffer", false)
                .put("width", width).put("height", height).put("density", density)
                .put("config", config).put("hasAlpha", hasAlpha).put("isPremultiplied", premultiplied)
                .put("rawFile", raw.json(directory.name))
            val metadataBytes = metadata.toString().toByteArray(Charsets.UTF_8)
            try {
                check(metadataBytes.size <= MAX_BITMAP_METADATA_BYTES)
                val sidecar =
                    saveFile("$stem.meta.json", page, "$role-metadata", metadataBytes.size.toLong()) { write ->
                        write(metadataBytes, 0, metadataBytes.size)
                    }
                raw.json(directory.name).put("bitmap", metadata).put("metadataFile", sidecar.json(directory.name))
            } finally {
                metadataBytes.fill(0)
            }
        } finally {
            pixels.fill(0)
            buffer.fill(0)
        }
    }

    @Synchronized
    fun saveJson(page: Int, role: String, value: JSONObject): JSONObject = guarded(4) {
        check(role in JSON_ROLES)
        verifyJson(value, 0, intArrayOf(0))
        val text = value.toString()
        check(text.length <= MAX_JSON_BYTES)
        val bytes = text.toByteArray(Charsets.UTF_8)
        try {
            check(bytes.size <= MAX_JSON_BYTES)
            val stem = nextStem(page, role)
            saveFile("$stem.json", page, role, bytes.size.toLong()) { write -> write(bytes, 0, bytes.size) }
                .json(directory.name)
        } finally {
            bytes.fill(0)
        }
    }

    /** Rebuilds geometry/trace/residual only from a successful own saveJson call. */
    @Synchronized
    fun readJson(page: Int, role: String, ordinal: Int = 1): JSONObject = guarded(8) {
        check(page in PAGES && role in JSON_ROLES && ordinal in 1..MAX_ROLE_COUNTER)
        val name = "page$page-$role-${ordinal.toString().padStart(4, '0')}.json"
        val record = checkNotNull(retained[name])
        check(record.page == page && record.role == role)
        val bytes = readVerified(record, MAX_JSON_BYTES.toLong())
        try {
            JSONObject(bytes.toString(Charsets.UTF_8)).also { verifyJson(it, 0, intArrayOf(0)) }
        } finally {
            bytes.fill(0)
        }
    }

    /** Reopens only recorded files with NOFOLLOW and verifies size, SHA, device and inode. */
    @Synchronized
    fun inventory(): JSONObject = guarded(5) { inventoryVerified() }

    /** A fresh manifest, not a finish/cleanup operation. The host owns successful-file cleanup. */
    @Synchronized
    fun manifest(): JSONObject = guarded(6) {
        inventoryVerified().put("schemaVersion", 1).put("hostCleanupRequired", true)
            .put("successfulFilesAutomaticallyDeleted", false).put("partialCleanupFailed", partialCleanupFailed)
            .put("bitmapRepresentation", REPRESENTATION).put("pageNumbers", JSONArray(PAGES.sorted()))
            .put("maxFiles", MAX_FILES).put("maxFileBytes", MAX_FILE_BYTES).put("maxTotalBytes", MAX_TOTAL_BYTES)
    }

    private fun nextStem(page: Int, role: String): String {
        check(page in PAGES && role in BITMAP_ROLES + JSON_ROLES)
        val key = page to role
        val next = (counters[key] ?: 0) + 1
        check(next <= MAX_ROLE_COUNTER)
        counters[key] = next
        return "page$page-$role-${next.toString().padStart(4, '0')}"
    }

    private fun capacity(files: Int, bytes: Long) {
        check(files > 0 && bytes >= 0)
        check(reservedNames.size + files <= MAX_FILES)
        check(retained.values.sumOf { it.bytes } + bytes <= MAX_TOTAL_BYTES)
    }

    private fun saveFile(
        name: String,
        page: Int,
        role: String,
        expectedBytes: Long,
        body: (((ByteArray, Int, Int) -> Unit) -> Unit),
    ): RetainedFile {
        check(page in PAGES && expectedBytes in 1L..MAX_FILE_BYTES)
        check(name.matches(FILE_NAME) && name !in reservedNames)
        capacity(1, expectedBytes)
        verifyDirectory()
        val file = File(directory, name)
        check(file.parentFile == directory && file.canonicalFile == file.absoluteFile)
        check(!Files.exists(file.toPath(), NOFOLLOW_LINKS))
        reservedNames += name
        val descriptor = Os.open(
            file.path,
            OsConstants.O_WRONLY or OsConstants.O_CREAT or OsConstants.O_EXCL or OsConstants.O_NOFOLLOW,
            OWNER_READ_WRITE,
        )
        var identity: StructStat? = null
        var complete = false
        try {
            val created = Os.fstat(descriptor)
            identity = created
            verifyRegular(created, expectedBytes = 0)
            val digest = MessageDigest.getInstance("SHA-256")
            var written = 0L
            body { bytes, offset, length ->
                check(offset >= 0 && length >= 0 && offset.toLong() + length <= bytes.size)
                check(written + length <= expectedBytes)
                var position = offset
                val end = offset + length
                while (position < end) {
                    val count = Os.write(descriptor, bytes, position, minOf(end - position, IO_CHUNK_BYTES))
                    check(count > 0)
                    digest.update(bytes, position, count)
                    position += count
                    written += count
                }
            }
            check(written == expectedBytes)
            Os.fsync(descriptor)
            verifyRegular(Os.fstat(descriptor), expectedBytes)
            verifyDirectory()
            val saved = Os.lstat(file.path)
            verifyRegular(saved, expectedBytes)
            check(sameIdentity(saved, created))
            val record = RetainedFile(name, page, role, expectedBytes, hex(digest.digest()), saved.st_dev, saved.st_ino)
            check(retained.put(name, record) == null)
            complete = true
            return record
        } finally {
            try {
                Os.close(descriptor)
            } finally {
                if (!complete) {
                    try {
                        verifyDirectory()
                        val created = checkNotNull(identity)
                        val partial = Os.lstat(file.path)
                        check(
                            sameIdentity(partial, created) && OsConstants.S_ISREG(partial.st_mode) &&
                                partial.st_nlink == 1L,
                        )
                        Files.delete(file.toPath())
                    } catch (error: Throwable) {
                        partialCleanupFailed = true
                        if (error is VirtualMachineError || error is ThreadDeath) throw error
                        if (error is CancellationException) throw CancellationException("OCR replay capture cancelled")
                    }
                }
            }
        }
    }

    private fun inventoryVerified(): JSONObject {
        verifyDirectory()
        val listed = checkNotNull(directory.listFiles())
        check(listed.size <= MAX_FILES && listed.map { it.name }.toSet() == retained.keys)
        val rows = JSONArray()
        for (record in retained.values.sortedBy { it.name }) {
            val file = File(directory, record.name)
            check(file.parentFile == directory && file.canonicalFile == file.absoluteFile)
            val buffer = ByteArray(IO_CHUNK_BYTES)
            val descriptor = Os.open(file.path, OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW, 0)
            try {
                val initial = Os.fstat(descriptor)
                verifyRegular(initial, record.bytes)
                check(initial.st_dev == record.device && initial.st_ino == record.inode)
                val digest = MessageDigest.getInstance("SHA-256")
                var size = 0L
                while (true) {
                    val count = Os.read(descriptor, buffer, 0, buffer.size)
                    check(count >= 0)
                    if (count == 0) break
                    size += count
                    check(size <= record.bytes)
                    digest.update(buffer, 0, count)
                }
                check(size == record.bytes && hex(digest.digest()) == record.sha256)
                val final = Os.fstat(descriptor)
                val path = Os.lstat(file.path)
                verifyRegular(final, record.bytes)
                verifyRegular(path, record.bytes)
                check(sameIdentity(initial, final) && sameIdentity(initial, path))
                rows.put(record.json(directory.name))
            } finally {
                buffer.fill(0)
                Os.close(descriptor)
            }
        }
        verifyDirectory()
        check(checkNotNull(directory.list()).toSet() == retained.keys)
        val total = retained.values.sumOf { it.bytes }
        check(total <= MAX_TOTAL_BYTES)
        return JSONObject().put("directoryName", directory.name).put("files", rows)
            .put("fileCount", retained.size).put("totalBytes", total)
            .put("expectedPathsOnly", true).put("sizeSha256AndInodeVerified", true)
    }

    private fun readVerified(record: RetainedFile, maximum: Long): ByteArray {
        check(retained[record.name] === record && record.bytes in 1L..maximum)
        verifyDirectory()
        val file = File(directory, record.name)
        check(file.parentFile == directory && file.canonicalFile == file.absoluteFile)
        val bytes = ByteArray(record.bytes.toInt())
        val eof = ByteArray(1)
        val descriptor = Os.open(file.path, OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW, 0)
        var complete = false
        try {
            val initial = Os.fstat(descriptor)
            verifyRegular(initial, record.bytes)
            check(initial.st_dev == record.device && initial.st_ino == record.inode)
            val digest = MessageDigest.getInstance("SHA-256")
            var position = 0
            while (position < bytes.size) {
                val count = Os.read(descriptor, bytes, position, minOf(bytes.size - position, IO_CHUNK_BYTES))
                check(count > 0)
                digest.update(bytes, position, count)
                position += count
            }
            check(Os.read(descriptor, eof, 0, 1) == 0 && hex(digest.digest()) == record.sha256)
            val final = Os.fstat(descriptor)
            val path = Os.lstat(file.path)
            verifyRegular(final, record.bytes)
            verifyRegular(path, record.bytes)
            check(sameIdentity(initial, final) && sameIdentity(initial, path))
            verifyDirectory()
            complete = true
            return bytes
        } finally {
            eof.fill(0)
            try {
                Os.close(descriptor)
            } catch (error: Throwable) {
                bytes.fill(0)
                throw error
            } finally {
                if (!complete) bytes.fill(0)
            }
        }
    }

    private fun verifyDirectory() {
        check(cache.isDirectory && cache.canonicalFile == cache.absoluteFile)
        check(!Files.isSymbolicLink(cache.toPath()) && sameIdentity(Os.lstat(cache.path), cacheIdentity))
        check(directory.parentFile == cache && directory.canonicalFile == directory.absoluteFile)
        check(Files.isDirectory(directory.toPath(), NOFOLLOW_LINKS) && !Files.isSymbolicLink(directory.toPath()))
        val current = Os.lstat(directory.path)
        check(OsConstants.S_ISDIR(current.st_mode) && sameIdentity(current, directoryIdentity))
        check((current.st_mode and PERMISSION_BITS) == OWNER_DIRECTORY)
    }

    private data class RetainedFile(
        val name: String,
        val page: Int,
        val role: String,
        val bytes: Long,
        val sha256: String,
        val device: Long,
        val inode: Long,
    ) {
        fun json(directoryName: String): JSONObject = JSONObject().put("directoryName", directoryName)
            .put("relativePath", name).put("page", page).put("role", role)
            .put("bytes", bytes).put("sha256", sha256).put("device", device).put("inode", inode)
    }

    companion object {
        private const val MAX_FILE_BYTES = 32L * 1024 * 1024
        private const val MAX_TOTAL_BYTES = 128L * 1024 * 1024
        private const val MAX_JSON_BYTES = 2 * 1024 * 1024
        private const val MAX_BITMAP_METADATA_BYTES = 4096L
        private const val MAX_FILES = 64
        private const val MAX_ROLE_COUNTER = 8
        private const val CHUNK_PIXELS = 16_384
        private const val IO_CHUNK_BYTES = 64 * 1024
        private const val OWNER_READ_WRITE = 0x180
        private const val OWNER_DIRECTORY = 0x1C0
        private const val PERMISSION_BITS = 0x1FF
        private const val REPRESENTATION = "GET_PIXELS_ARGB32_LE"
        private val PAGES = setOf(2, 3)
        private val BITMAP_ROLES = setOf("decoded", "analysis", "mask", "local-mask")
        private val JSON_ROLES = setOf("geometry", "trace", "residual")
        private val FORBIDDEN_JSON_KEYS = setOf(
            "text", "originaltext", "bodytext", "correctedtext", "url", "apikey", "cookie", "authorization", "gallery",
        )
        private val FILE_NAME = Regex(
            "page[23]-(?:encoded\\.bin|(?:decoded|analysis|mask|local-mask)-000[1-8]\\.(?:argb32le|meta\\.json)|" +
                "(?:geometry|trace|residual)-000[1-8]\\.json)",
        )

        fun create(context: Context, arguments: Bundle): OcrReplayArtifacts? {
            if (arguments.getString("liveHitomiOcrReplayCapture") != "true") return null
            return guarded(1) {
                check(context.packageName == "app.yomitori.yakuyomi.audit")
                val runId = checkNotNull(arguments.getString("diagnosticRunId"))
                check(UUID.fromString(runId).toString() == runId)
                val cache = context.cacheDir.canonicalFile
                check(!Files.isSymbolicLink(context.cacheDir.toPath()) && cache.isDirectory)
                check(cache.canonicalFile == cache.absoluteFile)
                val directory = File(cache, "ocr-replay-$runId")
                check(directory.parentFile == cache && directory.canonicalFile == directory.absoluteFile)
                check(!Files.exists(directory.toPath(), NOFOLLOW_LINKS))
                Os.mkdir(directory.path, OWNER_DIRECTORY)
                OcrReplayArtifacts(cache, directory).also { it.verifyDirectory() }
            }
        }

        private fun verifyRegular(value: StructStat, expectedBytes: Long) {
            check(OsConstants.S_ISREG(value.st_mode) && value.st_nlink == 1L)
            check((value.st_mode and PERMISSION_BITS) == OWNER_READ_WRITE && value.st_size == expectedBytes)
        }

        private fun sameIdentity(first: StructStat, second: StructStat): Boolean =
            first.st_dev == second.st_dev && first.st_ino == second.st_ino

        private fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it.toInt() and 0xFF) }

        private fun verifyJson(value: Any?, depth: Int, count: IntArray) {
            check(depth <= 16 && ++count[0] <= 65_536)
            when (value) {
                is JSONObject -> {
                    val keys = value.keys()
                    while (keys.hasNext()) {
                        val key = keys.next()
                        check(key.length <= 128)
                        val normalized = key.lowercase().replace("_", "").replace("-", "")
                        check(normalized !in FORBIDDEN_JSON_KEYS)
                        verifyJson(value.get(key), depth + 1, count)
                    }
                }
                is JSONArray -> for (index in 0 until value.length()) verifyJson(value.get(index), depth + 1, count)
                is Number -> check(value.toDouble().isFinite())
                is String -> check(value.length <= MAX_JSON_BYTES)
                is Boolean, null, JSONObject.NULL -> Unit
                else -> error("Unsupported replay metadata type")
            }
        }

        private inline fun <T> guarded(stage: Int, block: () -> T): T = try {
            block()
        } catch (error: Throwable) {
            when (error) {
                is VirtualMachineError, is ThreadDeath -> throw error
                is CancellationException -> throw CancellationException("OCR replay capture cancelled")
                else -> throw IllegalStateException("OCR replay capture stage $stage failed")
            }
        }
    }
}
