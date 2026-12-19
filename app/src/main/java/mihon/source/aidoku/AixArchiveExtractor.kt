package mihon.source.aidoku

import com.dylibso.chicory.wasm.ChicoryException
import com.dylibso.chicory.wasm.Parser
import com.dylibso.chicory.wasm.types.ExternalType
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.util.Locale
import java.util.zip.ZipInputStream

internal class AixValidationException(message: String, cause: Throwable? = null) : IOException(message, cause)

internal data class AixExtractedArchive(
    val aidokuId: String,
    val sourceId: Long,
    val manifest: AixSourceJson,
    val filters: List<AixFilterDef>,
    val settings: List<AixSettingDef>,
    val wasmFile: File,
    val iconFile: File?,
    val sha256: String,
    val effectiveLang: String,
    val baseUrl: String,
)

/**
 * Security-hardened extractor and validator for Aidoku `.aix` packages.
 */
internal object AixArchiveExtractor {
    private const val MAX_ARCHIVE_BYTES = 32 * 1024 * 1024
    private const val MAX_UNCOMPRESSED_BYTES = 64 * 1024 * 1024L
    private const val MAX_ENTRY_COUNT = 256
    private const val MAX_JSON_BYTES = 2 * 1024 * 1024
    private const val MAX_ICON_BYTES = 4 * 1024 * 1024
    private const val MAX_ICON_DIMENSION = 2048
    private const val MAX_ICON_PIXELS = 4_000_000L
    private const val MAX_WASM_BYTES = 16 * 1024 * 1024
    private val ID_REGEX = Regex("^[A-Za-z0-9._-]{1,128}$")
    private val REQUIRED_EXPORTS = setOf(
        "start",
        "free_result",
        "get_search_manga_list",
        "get_manga_update",
        "get_page_list",
    )
    private val WASM_MAGIC = byteArrayOf(0x00, 0x61, 0x73, 0x6d)

    fun extractToStagingDir(
        input: InputStream,
        stagingDir: File,
    ): AixExtractedArchive {
        if (!stagingDir.exists() && !stagingDir.mkdirs()) {
            throw IOException("Failed to create staging directory: $stagingDir")
        }

        val tempArchive = File.createTempFile(".aix-stage-", ".tmp", stagingDir)
        val archiveSha256: String
        var entryCount = 0
        var totalUncompressed = 0L
        var sourceJsonBytes: ByteArray? = null
        var filtersJsonBytes: ByteArray? = null
        var settingsJsonBytes: ByteArray? = null
        var wasmBytes: ByteArray? = null
        var iconBytes: ByteArray? = null
        var sourceJsonFromPayload = false

        try {
            archiveSha256 = copyArchiveBoundedAndDigest(input, tempArchive, MAX_ARCHIVE_BYTES)

            ZipInputStream(BufferedInputStream(FileInputStream(tempArchive))).use { zis ->
                while (true) {
                    val entry = zis.nextEntry ?: break
                    entryCount++
                    if (entryCount > MAX_ENTRY_COUNT) {
                        throw AixValidationException(
                            "Too many entries in .aix archive ($entryCount > $MAX_ENTRY_COUNT)",
                        )
                    }
                    val rawName = entry.name ?: continue
                    validateZipPath(rawName, stagingDir)
                    if (entry.isDirectory) {
                        zis.closeEntry()
                        continue
                    }

                    val normalized = rawName.trimStart('/')
                    val lower = normalized.lowercase(Locale.ROOT)
                    val baseName = lower.substringAfterLast('/')
                    val inPayload = lower.startsWith("payload/") && lower.count { it == '/' } == 1
                    val atRoot = '/' !in lower

                    if (!inPayload && !atRoot) {
                        // Ignore nested resource subdirectories without heap buffering; enforce total budget.
                        totalUncompressed += skipEntryBounded(zis, totalUncompressed)
                        zis.closeEntry()
                        continue
                    }

                    val maxForFile = when (baseName) {
                        "source.json", "filters.json", "settings.json" -> MAX_JSON_BYTES
                        "main.wasm" -> MAX_WASM_BYTES
                        "icon.png" -> MAX_ICON_BYTES
                        else -> null
                    }
                    if (maxForFile == null) {
                        totalUncompressed += skipEntryBounded(zis, totalUncompressed)
                        zis.closeEntry()
                        continue
                    }
                    val data = readEntryBounded(zis, maxForFile, totalUncompressed)
                    totalUncompressed += data.size
                    zis.closeEntry()

                    when (baseName) {
                        "source.json" -> if (sourceJsonBytes == null || (inPayload && !sourceJsonFromPayload)) {
                            sourceJsonBytes = data
                            sourceJsonFromPayload = inPayload
                        }
                        "filters.json" -> if (filtersJsonBytes == null || inPayload) {
                            filtersJsonBytes = data
                        }
                        "settings.json" -> if (settingsJsonBytes == null || inPayload) {
                            settingsJsonBytes = data
                        }
                        "main.wasm" -> if (wasmBytes == null || inPayload) {
                            wasmBytes = data
                        }
                        "icon.png" -> if (iconBytes == null || inPayload) {
                            iconBytes = data
                        }
                    }
                }
            }
        } finally {
            tempArchive.delete()
        }

        val rawSourceJson = sourceJsonBytes
            ?: throw AixValidationException("Missing Payload/source.json in .aix archive")
        val manifest = try {
            aixJson.decodeFromString(AixSourceJson.serializer(), rawSourceJson.toString(Charsets.UTF_8))
        } catch (e: Exception) {
            throw AixValidationException("Invalid source.json: ${e.message}", e)
        }

        val aidokuId = manifest.info.id.trim()
        if (!ID_REGEX.matches(aidokuId)) {
            throw AixValidationException("Invalid source id in source.json: '${manifest.info.id}'")
        }
        if (manifest.info.name.isBlank()) {
            throw AixValidationException("Blank source name in source.json")
        }

        val filters = filtersJsonBytes?.let { bytes ->
            try {
                aixJson.decodeFromString<List<AixFilterDef>>(bytes.toString(Charsets.UTF_8))
            } catch (e: Exception) {
                throw AixValidationException("Invalid filters.json: ${e.message}", e)
            }
        } ?: emptyList()

        val settings = settingsJsonBytes?.let { bytes ->
            try {
                aixJson.decodeFromString<List<AixSettingDef>>(bytes.toString(Charsets.UTF_8))
            } catch (e: Exception) {
                throw AixValidationException("Invalid settings.json: ${e.message}", e)
            }
        } ?: emptyList()

        val rawWasm = wasmBytes
            ?: throw AixValidationException("Missing Payload/main.wasm in .aix archive")
        validateWasmModule(rawWasm, aidokuId)

        // Write normalized payload files cleanly into stagingDir
        File(stagingDir, "source.json").writeBytes(rawSourceJson)
        filtersJsonBytes?.let { File(stagingDir, "filters.json").writeBytes(it) }
        settingsJsonBytes?.let { File(stagingDir, "settings.json").writeBytes(it) }
        val wasmOut = File(stagingDir, "main.wasm").apply { writeBytes(rawWasm) }
        val iconOut = iconBytes?.let { bytes ->
            validateIconDimensions(bytes, aidokuId)
            File(stagingDir, "icon.png").apply { writeBytes(bytes) }
        }

        val sourceId = AixSourceId.fromKey(aidokuId)
        val effectiveLang = AixSourceId.resolveMihonLang(manifest.info.languages)
        val baseUrl = manifest.info.allUrls.firstOrNull().orEmpty()

        return AixExtractedArchive(
            aidokuId = aidokuId,
            sourceId = sourceId,
            manifest = manifest,
            filters = filters,
            settings = settings,
            wasmFile = wasmOut,
            iconFile = iconOut,
            sha256 = archiveSha256,
            effectiveLang = effectiveLang,
            baseUrl = baseUrl,
        )
    }

    fun loadFromDirectory(
        dir: File,
        sha256: String,
    ): AixExtractedArchive {
        val sourceFile = File(dir, "source.json")
        val wasmFile = File(dir, "main.wasm")
        if (!sourceFile.isFile || !wasmFile.isFile) {
            throw AixValidationException("Corrupt installed .aix directory: $dir")
        }
        val manifest = aixJson.decodeFromString(AixSourceJson.serializer(), sourceFile.readText(Charsets.UTF_8))
        val filtersFile = File(dir, "filters.json")
        val filters = if (filtersFile.isFile) {
            aixJson.decodeFromString<List<AixFilterDef>>(filtersFile.readText(Charsets.UTF_8))
        } else {
            emptyList()
        }
        val settingsFile = File(dir, "settings.json")
        val settings = if (settingsFile.isFile) {
            aixJson.decodeFromString<List<AixSettingDef>>(settingsFile.readText(Charsets.UTF_8))
        } else {
            emptyList()
        }
        val iconFile = File(dir, "icon.png").takeIf { it.isFile }
        val aidokuId = manifest.info.id.trim()
        return AixExtractedArchive(
            aidokuId = aidokuId,
            sourceId = AixSourceId.fromKey(aidokuId),
            manifest = manifest,
            filters = filters,
            settings = settings,
            wasmFile = wasmFile,
            iconFile = iconFile,
            sha256 = sha256,
            effectiveLang = AixSourceId.resolveMihonLang(manifest.info.languages),
            baseUrl = manifest.info.allUrls.firstOrNull().orEmpty(),
        )
    }

    internal fun validateWasmModule(wasmBytes: ByteArray, aidokuId: String) {
        if (wasmBytes.size < 8 || !wasmBytes.copyOfRange(0, 4).contentEquals(WASM_MAGIC)) {
            throw AixValidationException("Invalid WASM binary header for $aidokuId")
        }
        val module = try {
            Parser.parse(wasmBytes)
        } catch (e: ChicoryException) {
            throw AixValidationException("Failed to parse WASM module for $aidokuId: ${e.message}", e)
        } catch (e: Exception) {
            throw AixValidationException("Failed to parse WASM module for $aidokuId: ${e.message}", e)
        }

        val memSecOpt = module.memorySection()
        if (memSecOpt.isPresent) {
            val memSec = memSecOpt.get()
            if (memSec.memoryCount() > 1) {
                throw AixValidationException("Unsupported multiple WASM memories for $aidokuId")
            }
            for (i in 0 until memSec.memoryCount()) {
                val initialPages = memSec.getMemory(i).limits().initialPages()
                if (initialPages > AidokuWasmRuntime.MAX_WASM_PAGES) {
                    throw AixValidationException(
                        "WASM initial memory ($initialPages pages) exceeds maximum (${AidokuWasmRuntime.MAX_WASM_PAGES}) for $aidokuId",
                    )
                }
            }
        }

        val exportSection = module.exportSection()
        val exportedFunctions = HashSet<String>(exportSection.exportCount())
        for (i in 0 until exportSection.exportCount()) {
            val exp = exportSection.getExport(i)
            if (exp.exportType() == ExternalType.FUNCTION) {
                exportedFunctions.add(exp.name())
            }
        }
        val missing = REQUIRED_EXPORTS - exportedFunctions
        if (missing.isNotEmpty()) {
            throw AixValidationException(
                "Unsupported .aix ABI for $aidokuId (missing Aidoku v0.7+ exports: ${missing.joinToString(", ")}). " +
                    "Legacy Aidoku v0.6 .aix files are not supported.",
            )
        }
    }

    private fun validateIconDimensions(bytes: ByteArray, aidokuId: String) {
        if (bytes.size < 24) return
        val isPng = bytes[0] == 0x89.toByte() &&
            bytes[1] == 0x50.toByte() &&
            bytes[2] == 0x4E.toByte() &&
            bytes[3] == 0x47.toByte() &&
            bytes[4] == 0x0D.toByte() &&
            bytes[5] == 0x0A.toByte() &&
            bytes[6] == 0x1A.toByte() &&
            bytes[7] == 0x0A.toByte()
        if (!isPng) return
        val isIhdr = bytes[12] == 'I'.code.toByte() &&
            bytes[13] == 'H'.code.toByte() &&
            bytes[14] == 'D'.code.toByte() &&
            bytes[15] == 'R'.code.toByte()
        if (!isIhdr) return
        val width = ((bytes[16].toInt() and 0xFF) shl 24) or
            ((bytes[17].toInt() and 0xFF) shl 16) or
            ((bytes[18].toInt() and 0xFF) shl 8) or
            (bytes[19].toInt() and 0xFF)
        val height = ((bytes[20].toInt() and 0xFF) shl 24) or
            ((bytes[21].toInt() and 0xFF) shl 16) or
            ((bytes[22].toInt() and 0xFF) shl 8) or
            (bytes[23].toInt() and 0xFF)
        if (width !in 1..MAX_ICON_DIMENSION ||
            height !in 1..MAX_ICON_DIMENSION ||
            width.toLong() * height.toLong() > MAX_ICON_PIXELS
        ) {
            throw AixValidationException("Icon dimensions ${width}x$height exceed limit for $aidokuId")
        }
    }

    private fun validateZipPath(name: String, stagingDir: File) {
        if (name.isEmpty() || name.any { it.code < 0x20 || it.code == 0x7f }) {
            throw AixValidationException("Invalid entry name in .aix archive")
        }
        if (name.startsWith("/") || name.startsWith("\\") || '\\' in name) {
            throw AixValidationException("Unsafe path in .aix archive: $name")
        }
        val segments = name.split('/')
        if (segments.any { it == ".." || (it == "." && segments.size > 1) }) {
            throw AixValidationException("Path traversal detected in .aix archive: $name")
        }
        val canonicalRoot = stagingDir.canonicalPath + File.separator
        val resolved = File(stagingDir, name).canonicalPath
        if (resolved != stagingDir.canonicalPath && !resolved.startsWith(canonicalRoot)) {
            throw AixValidationException("Canonical path escapes staging directory: $name")
        }
    }

    private fun copyArchiveBoundedAndDigest(input: InputStream, destFile: File, maxBytes: Int): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(16 * 1024)
        var total = 0
        FileOutputStream(destFile).use { out ->
            while (true) {
                val read = input.read(buf)
                if (read == -1) break
                total += read
                if (total > maxBytes) {
                    throw AixValidationException("Archive exceeds maximum allowed size ($maxBytes bytes)")
                }
                digest.update(buf, 0, read)
                out.write(buf, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun skipEntryBounded(input: InputStream, totalSoFar: Long): Long {
        val buf = ByteArray(16 * 1024)
        var entryTotal = 0L
        while (true) {
            val read = input.read(buf)
            if (read == -1) break
            entryTotal += read
            if (totalSoFar + entryTotal > MAX_UNCOMPRESSED_BYTES) {
                throw AixValidationException("Total uncompressed .aix size exceeds $MAX_UNCOMPRESSED_BYTES bytes")
            }
        }
        return entryTotal
    }

    private fun readEntryBounded(
        input: InputStream,
        maxEntryBytes: Int,
        totalSoFar: Long,
    ): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        var entryTotal = 0
        while (true) {
            val read = input.read(buf)
            if (read == -1) break
            entryTotal += read
            if (entryTotal > maxEntryBytes) {
                throw AixValidationException("Archive entry exceeds limit ($maxEntryBytes bytes)")
            }
            if (totalSoFar + entryTotal > MAX_UNCOMPRESSED_BYTES) {
                throw AixValidationException("Total uncompressed .aix size exceeds $MAX_UNCOMPRESSED_BYTES bytes")
            }
            out.write(buf, 0, read)
        }
        return out.toByteArray()
    }
}
