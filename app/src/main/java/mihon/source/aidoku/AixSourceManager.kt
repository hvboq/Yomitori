package mihon.source.aidoku

import android.content.Context
import android.content.SharedPreferences
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.tachiyomi.network.NetworkHelper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import logcat.LogPriority
import okhttp3.OkHttpClient
import tachiyomi.core.common.preference.getAndSet
import tachiyomi.core.common.util.system.logcat
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.ConcurrentHashMap

data class AixImportPreview(
    val aidokuId: String,
    val sourceId: Long,
    val name: String,
    val version: Int,
    val sha256: String,
    val existingPackage: AixInstalledPackage?,
)

class AixSourceManager internal constructor(
    private val context: Context,
    private val networkHelper: NetworkHelper,
    private val sourcePreferences: SourcePreferences,
    private val rootDir: File = File(context.filesDir, "aix_sources"),
    private val inlineCacheDir: File = File(context.cacheDir, "aix_inline"),
    private val prefsProvider: (String) -> SharedPreferences = { key ->
        context.getSharedPreferences(key, Context.MODE_PRIVATE)
    },
    private val canvasBackend: AidokuCanvasBackend = AndroidAidokuCanvasBackend(),
    private val baseHttpClient: OkHttpClient = networkHelper.client,
) {
    constructor(
        context: Context,
        networkHelper: NetworkHelper,
        sourcePreferences: SourcePreferences,
    ) : this(
        context = context,
        networkHelper = networkHelper,
        sourcePreferences = sourcePreferences,
        rootDir = File(context.filesDir, "aix_sources"),
    )
    private val lock = Any()
    private val sourcesById = LinkedHashMap<Long, AidokuHttpSource>()
    private val iconCache = ConcurrentHashMap<Long, ImageBitmap>()

    private val _installedPackagesFlow = MutableStateFlow<List<AixInstalledPackage>>(emptyList())
    val installedPackagesFlow: StateFlow<List<AixInstalledPackage>> = _installedPackagesFlow.asStateFlow()

    private val sourcesFlow = MutableStateFlow<List<AidokuHttpSource>>(emptyList())
    internal val installedSourcesFlow: StateFlow<List<AidokuHttpSource>> = sourcesFlow.asStateFlow()

    init {
        loadPersistedPackages()
    }

    fun getIconForSource(sourceId: Long): ImageBitmap? {
        iconCache[sourceId]?.let { return it }
        val pkg = synchronized(lock) { sourcesById[sourceId]?.pkg } ?: return null
        val iconFile = pkg.iconFile?.takeIf { it.isFile } ?: return null
        val expectedSha = pkg.sha256
        val bitmap = try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(iconFile.absolutePath, bounds)
            val w = bounds.outWidth
            val h = bounds.outHeight
            if (w !in 1..4096 || h !in 1..4096 || w.toLong() * h.toLong() > 16_000_000L) {
                return null
            }
            var sampleSize = 1
            while ((w / sampleSize) > 256 || (h / sampleSize) > 256) {
                sampleSize *= 2
            }
            val opts = BitmapFactory.Options().apply {
                inSampleSize = sampleSize
                inPreferredConfig = android.graphics.Bitmap.Config.ARGB_8888
            }
            BitmapFactory.decodeFile(iconFile.absolutePath, opts)?.asImageBitmap()
        } catch (_: OutOfMemoryError) {
            null
        } catch (_: Exception) {
            null
        } ?: return null
        synchronized(lock) {
            val currentSha = sourcesById[sourceId]?.pkg?.sha256
            if (currentSha == expectedSha) {
                iconCache[sourceId] = bitmap
            }
        }
        return bitmap
    }

    internal fun getSource(sourceId: Long): AidokuHttpSource? = synchronized(lock) { sourcesById[sourceId] }

    fun inspectFromUri(uri: Uri): AixImportPreview {
        val stream = context.contentResolver.openInputStream(uri)
            ?: throw IOException("Unable to open .aix stream: $uri")
        return stream.use(::inspectFromStream)
    }

    fun inspectFromStream(input: InputStream): AixImportPreview {
        ensureRootDirs()
        val inspectDir = File(rootDir, "inspect_${System.nanoTime()}")
        if (!inspectDir.mkdirs()) {
            throw IOException("Failed to create inspection directory: $inspectDir")
        }
        try {
            val extracted = AixArchiveExtractor.extractToStagingDir(input, inspectDir)
            val existingPkg = synchronized(lock) { sourcesById[extracted.sourceId]?.pkg }
            return AixImportPreview(
                aidokuId = extracted.aidokuId,
                sourceId = extracted.sourceId,
                name = extracted.manifest.info.name,
                version = extracted.manifest.info.version,
                sha256 = extracted.sha256,
                existingPackage = existingPkg,
            )
        } finally {
            inspectDir.deleteRecursively()
        }
    }

    fun importFromUri(
        uri: Uri,
        clearExistingPreferences: Boolean = false,
        expectedSha256: String? = null,
    ): AixInstalledPackage {
        val stream = context.contentResolver.openInputStream(uri)
            ?: throw IOException("Unable to open .aix stream: $uri")
        return stream.use { importFromStream(it, clearExistingPreferences, expectedSha256) }
    }

    fun importFromStream(
        input: InputStream,
        clearExistingPreferences: Boolean = false,
        expectedSha256: String? = null,
    ): AixInstalledPackage {
        synchronized(lock) {
            ensureRootDirs()
            val stagingDir = File(rootDir, "staging_${System.nanoTime()}")
            if (!stagingDir.mkdirs()) {
                throw IOException("Failed to create staging directory: $stagingDir")
            }
            var stagedMoved = false
            var registryWritten = false
            var targetBackupDir: File? = null
            var targetDir: File? = null
            var targetSourceId: Long? = null
            var previousSource: AidokuHttpSource? = null
            var previousRecord: RegistryEntry? = null
            var previousRecords: List<RegistryEntry> = emptyList()

            try {
                val extracted = AixArchiveExtractor.extractToStagingDir(input, stagingDir)
                if (expectedSha256 != null && extracted.sha256 != expectedSha256) {
                    throw AixValidationException("Package contents changed after confirmation")
                }
                targetSourceId = extracted.sourceId
                val targetName = "pkg_${extracted.sourceId}"
                val destDir = File(rootDir, targetName)
                targetDir = destDir
                val now = System.currentTimeMillis()
                val newPkg = AixInstalledPackage(
                    aidokuId = extracted.aidokuId,
                    sourceId = extracted.sourceId,
                    directory = destDir,
                    manifest = extracted.manifest,
                    filters = extracted.filters,
                    settings = extracted.settings,
                    wasmFile = File(destDir, "main.wasm"),
                    iconFile = extracted.iconFile?.let { File(destDir, "icon.png") },
                    sha256 = extracted.sha256,
                    installedAt = now,
                    effectiveLang = extracted.effectiveLang,
                    baseUrl = extracted.baseUrl,
                )

                val records = readRegistry().toMutableList()
                previousRecords = records.toList()
                previousRecord = records.firstOrNull { it.sourceId == extracted.sourceId }

                previousSource = sourcesById.remove(newPkg.sourceId)
                previousSource?.close()
                iconCache.remove(newPkg.sourceId)

                if (destDir.exists()) {
                    val backup = File(rootDir, "bak_${extracted.sourceId}_${System.nanoTime()}")
                    if (!destDir.renameTo(backup)) {
                        throw IOException("Failed to move existing package to backup before upgrade")
                    }
                    targetBackupDir = backup
                }

                if (!stagingDir.renameTo(destDir)) {
                    throw IOException("Failed to activate staged package directory")
                }
                stagedMoved = true

                val newEntry = RegistryEntry(
                    sourceId = newPkg.sourceId,
                    aidokuId = newPkg.aidokuId,
                    dirName = targetName,
                    sha256 = newPkg.sha256,
                    installedAt = now,
                )
                records.removeAll { it.sourceId == newPkg.sourceId }
                records.add(newEntry)
                writeRegistryAtomic(records)
                registryWritten = true

                if (clearExistingPreferences && previousRecord != null) {
                    runCatching {
                        prefsProvider("source_${newPkg.sourceId}").edit().clear().apply()
                    }
                }

                val source = createHttpSource(newPkg)
                sourcesById[newPkg.sourceId] = source

                // Explicit user import auto-enables language & removes disabled entry
                enableImportedSource(newPkg.sourceId, newPkg.effectiveLang)

                publishFlowsLocked()
                targetBackupDir?.deleteRecursively()
                return newPkg
            } catch (t: Throwable) {
                targetSourceId?.let { id ->
                    runCatching { sourcesById.remove(id)?.close() }
                    iconCache.remove(id)
                }
                if (stagedMoved) {
                    runCatching { targetDir?.deleteRecursively() }
                }
                if (targetBackupDir != null && targetDir != null && !targetDir.exists()) {
                    runCatching { targetBackupDir.renameTo(targetDir) }
                }
                if (previousRecord != null && targetDir != null && targetDir.exists()) {
                    runCatching {
                        if (registryWritten) {
                            writeRegistryAtomic(previousRecords)
                        }
                        val restored = AixArchiveExtractor.loadFromDirectory(targetDir, previousRecord.sha256)
                        val pkg = toInstalledPackage(restored, targetDir, previousRecord.installedAt)
                        sourcesById[pkg.sourceId] = createHttpSource(pkg)
                        publishFlowsLocked()
                    }
                } else {
                    if (registryWritten) {
                        runCatching { writeRegistryAtomic(previousRecords) }
                    }
                    publishFlowsLocked()
                }
                throw t
            } finally {
                if (!stagedMoved && stagingDir.exists()) {
                    stagingDir.deleteRecursively()
                }
            }
        }
    }

    fun uninstall(sourceId: Long): Boolean {
        synchronized(lock) {
            val removed = sourcesById.remove(sourceId) ?: return false
            removed.close()
            iconCache.remove(sourceId)

            val records = readRegistry().toMutableList()
            val entry = records.firstOrNull { it.sourceId == sourceId }
            records.removeAll { it.sourceId == sourceId }
            writeRegistryAtomic(records)

            val pkgDir = if (entry != null) {
                File(rootDir, entry.dirName)
            } else {
                File(rootDir, "pkg_$sourceId")
            }
            if (pkgDir.exists()) {
                pkgDir.deleteRecursively()
            }

            // Clean source-specific preferences & disabled source entry
            runCatching {
                prefsProvider("source_$sourceId").edit().clear().apply()
            }
            runCatching {
                sourcePreferences.disabledSources.getAndSet { it - sourceId.toString() }
            }

            val pkgInlineDir = File(inlineCacheDir, sourceId.toString())
            if (pkgInlineDir.exists()) {
                pkgInlineDir.deleteRecursively()
            }
            if (sourcesById.isEmpty() && inlineCacheDir.exists()) {
                inlineCacheDir.deleteRecursively()
            }

            publishFlowsLocked()
            return true
        }
    }

    private fun enableImportedSource(sourceId: Long, effectiveLang: String) {
        sourcePreferences.enabledLanguages.getAndSet { current ->
            if (effectiveLang in current) current else current + effectiveLang
        }
        sourcePreferences.disabledSources.getAndSet { current ->
            current - sourceId.toString()
        }
    }

    private fun loadPersistedPackages() {
        synchronized(lock) {
            ensureRootDirs()
            cleanupStrayStagingDirs()
            val records = readRegistry()
            for (entry in records) {
                val pkgDir = File(rootDir, entry.dirName)
                if (!pkgDir.isDirectory) {
                    logcat(LogPriority.WARN) { "Missing persisted .aix directory: ${pkgDir.absolutePath}" }
                    continue
                }
                runCatching {
                    val loaded = AixArchiveExtractor.loadFromDirectory(pkgDir, entry.sha256)
                    val pkg = toInstalledPackage(loaded, pkgDir, entry.installedAt)
                    sourcesById[pkg.sourceId] = createHttpSource(pkg)
                }.onFailure { err ->
                    logcat(LogPriority.ERROR, err) { "Failed loading persisted .aix package ${entry.aidokuId}" }
                }
            }
            publishFlowsLocked()
        }
    }

    private fun createHttpSource(pkg: AixInstalledPackage): AidokuHttpSource {
        return AidokuHttpSource(
            pkg = pkg,
            networkHelper = networkHelper,
            inlineCacheDir = File(inlineCacheDir, pkg.sourceId.toString()),
            prefsProvider = prefsProvider,
            canvasBackend = canvasBackend,
            baseHttpClient = baseHttpClient,
        )
    }

    private fun toInstalledPackage(
        extracted: AixExtractedArchive,
        dir: File,
        installedAt: Long,
    ): AixInstalledPackage {
        return AixInstalledPackage(
            aidokuId = extracted.aidokuId,
            sourceId = extracted.sourceId,
            directory = dir,
            manifest = extracted.manifest,
            filters = extracted.filters,
            settings = extracted.settings,
            wasmFile = extracted.wasmFile,
            iconFile = extracted.iconFile,
            sha256 = extracted.sha256,
            installedAt = installedAt,
            effectiveLang = extracted.effectiveLang,
            baseUrl = extracted.baseUrl,
        )
    }

    private fun publishFlowsLocked() {
        val list = sourcesById.values.toList()
        sourcesFlow.value = list
        _installedPackagesFlow.value = list.map { it.pkg }
    }

    private fun ensureRootDirs() {
        if (!rootDir.exists()) {
            rootDir.mkdirs()
        }
    }

    private fun cleanupStrayStagingDirs() {
        rootDir.listFiles()?.forEach { child ->
            if (child.isDirectory &&
                (
                    child.name.startsWith(
                        "staging_",
                    ) || child.name.startsWith("bak_") || child.name.startsWith("inspect_")
                    )
            ) {
                child.deleteRecursively()
            }
        }
    }

    private fun readRegistry(): List<RegistryEntry> {
        val regFile = File(rootDir, REGISTRY_FILE)
        val tmpFile = File(rootDir, "$REGISTRY_FILE.tmp")
        val sourceFile = when {
            regFile.isFile -> regFile
            tmpFile.isFile -> tmpFile
            else -> return emptyList()
        }
        return runCatching {
            aixJson.decodeFromString<RegistryFile>(sourceFile.readText(Charsets.UTF_8)).entries
        }.getOrElse { err ->
            logcat(LogPriority.ERROR, err) { "Failed to read .aix ${sourceFile.name}" }
            emptyList()
        }
    }

    private fun writeRegistryAtomic(entries: List<RegistryEntry>) {
        ensureRootDirs()
        val regFile = File(rootDir, REGISTRY_FILE)
        val tmpFile = File(rootDir, "$REGISTRY_FILE.tmp")
        val content = aixJson.encodeToString(RegistryFile.serializer(), RegistryFile(entries))
        FileOutputStream(tmpFile).use { fos ->
            fos.write(content.toByteArray(Charsets.UTF_8))
            fos.fd.sync()
        }
        try {
            Files.move(
                tmpFile.toPath(),
                regFile.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING,
            )
        } catch (_: Exception) {
            Files.move(
                tmpFile.toPath(),
                regFile.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
            )
        }
    }

    @Serializable
    private data class RegistryFile(
        val entries: List<RegistryEntry> = emptyList(),
    )

    @Serializable
    private data class RegistryEntry(
        val sourceId: Long,
        val aidokuId: String,
        val dirName: String,
        val sha256: String,
        val installedAt: Long,
    )

    companion object {
        private const val REGISTRY_FILE = "registry.json"
    }
}
