package eu.kanade.tachiyomi.data.saver

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import androidx.annotation.RequiresApi
import androidx.core.content.contentValuesOf
import androidx.core.net.toUri
import eu.kanade.tachiyomi.util.storage.DiskUtil
import eu.kanade.tachiyomi.util.storage.cacheImageDir
import eu.kanade.tachiyomi.util.storage.getUriCompat
import kotlinx.coroutines.CancellationException
import logcat.LogPriority
import okio.IOException
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.util.system.ImageUtil
import tachiyomi.core.common.util.system.logcat
import tachiyomi.i18n.MR
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import kotlin.time.Clock

class ImageSaver(
    val context: Context,
) {

    fun save(image: Image): Uri = image.data().buffered().use { input ->
        // A reader page can change between opens. Identify and export the same stream.
        val type = ImageUtil.findImageType(input) ?: throw IllegalArgumentException("Not an image")
        val filename = buildImageFilename(image.name, type.extension)

        when {
            image.location == Location.Cache -> saveToCache(image, input, filename)
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q -> saveApi29(image, type, filename, input)
            else -> save(input, image.location.directory(context), filename)
        }
    }

    private fun saveToCache(image: Image, input: InputStream, filename: String): Uri {
        val directory = context.cacheImageDir
        val previous = directory.listFiles().orEmpty().filter {
            image is Image.Page || it.name == filename || File(it, filename).isFile
        }
        val staged = Files.createTempDirectory(context.cacheDir.toPath(), "share-").toFile()
        try {
            input.use { source -> File(staged, filename).outputStream().use { source.copyTo(it) } }
            directory.mkdirs()
            // Keep the display name, but never give an earlier recipient a URI to a later image.
            val published = File(directory, staged.name)
            val uri = File(published, filename).getUriCompat(context)
            Files.move(staged.toPath(), published.toPath(), ATOMIC_MOVE)
            previous.forEach { it.deleteRecursively() }
            return uri
        } finally {
            staged.deleteRecursively()
        }
    }

    private fun save(inputStream: InputStream, directory: File, filename: String): Uri {
        val destFile = saveStagedToDirectory(inputStream, directory, filename)

        DiskUtil.scanMedia(context, destFile.toUri())

        return destFile.getUriCompat(context)
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun saveApi29(
        image: Image,
        type: ImageUtil.ImageType,
        filename: String,
        inputStream: InputStream,
    ): Uri {
        val isMimeTypeSupported = MimeTypeMap.getSingleton().hasMimeType(type.mime)

        val pictureDir = if (isMimeTypeSupported) {
            MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        } else {
            MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        }

        val imageLocation = (image.location as Location.Pictures).relativePath
        val relativePath = listOf(
            if (isMimeTypeSupported) Environment.DIRECTORY_PICTURES else Environment.DIRECTORY_DOCUMENTS,
            context.stringResource(MR.strings.app_name),
            imageLocation,
        ).joinToString(File.separator)

        val contentValues = contentValuesOf(
            MediaStore.MediaColumns.RELATIVE_PATH to relativePath,
            MediaStore.MediaColumns.DISPLAY_NAME to filename,
            MediaStore.MediaColumns.MIME_TYPE to type.mime,
            MediaStore.MediaColumns.DATE_MODIFIED to Clock.System.now().epochSeconds,
            MediaStore.MediaColumns.IS_PENDING to 1,
        )

        // A new MediaStore row lets the provider resolve filename collisions without opening an
        // existing saved image. Keep it pending until both streams have closed successfully.
        val resolver = context.contentResolver
        val picture = resolver.insert(pictureDir, contentValues)
            ?: throw IOException(context.stringResource(MR.strings.error_saving_picture))

        try {
            inputStream.use { input ->
                val output = resolver.openOutputStream(picture, "w")
                    ?: throw IOException(context.stringResource(MR.strings.error_saving_picture))
                output.use { input.copyTo(it) }
            }
            val published = resolver.update(
                picture,
                contentValuesOf(MediaStore.MediaColumns.IS_PENDING to 0),
                null,
                null,
            )
            if (published != 1) throw IOException(context.stringResource(MR.strings.error_saving_picture))
        } catch (failure: Throwable) {
            try {
                if (resolver.delete(picture, null, null) != 1) {
                    throw IOException("Unable to remove incomplete saved image")
                }
            } catch (cleanupFailure: Throwable) {
                if (cleanupFailure !== failure) failure.addSuppressed(cleanupFailure)
            }
            if (failure is CancellationException || failure !is Exception) throw failure
            logcat(LogPriority.ERROR, failure)
            throw IOException(context.stringResource(MR.strings.error_saving_picture), failure)
        }

        return picture
    }

    companion object {
        private val LEGACY_SAVE_LOCK = Any()

        internal fun buildImageFilename(name: String, extension: String): String {
            val cleanExtension = extension.trim().trimStart('.')
            val suffix = if (cleanExtension.isEmpty()) "" else ".$cleanExtension"
            val suffixBytes = suffix.toByteArray(Charsets.UTF_8).size
            val maxStemBytes = (DiskUtil.MAX_FILE_NAME_BYTES - suffixBytes).coerceAtLeast(1)
            val stem = DiskUtil.buildValidFilename(name, maxBytes = maxStemBytes).trimEnd('.', ' ')
            val safeStem = stem.ifEmpty { "(invalid)" }
            return "$safeStem$suffix"
        }

        internal fun saveStagedToDirectory(inputStream: InputStream, directory: File, filename: String): File {
            var staged: File? = null
            try {
                val tempFile = inputStream.use { input ->
                    if (!directory.isDirectory && !directory.mkdirs() && !directory.isDirectory) {
                        throw IOException("Failed to create image directory: $directory")
                    }
                    File.createTempFile(".image-save-", ".tmp", directory).also { file ->
                        staged = file
                        file.outputStream().use { output ->
                            input.copyTo(output)
                        }
                    }
                }
                return moveToUniqueDestination(tempFile, directory, filename)
            } finally {
                staged?.let { file ->
                    if (file.exists()) {
                        file.delete()
                    }
                }
            }
        }

        private fun moveToUniqueDestination(staged: File, directory: File, filename: String): File {
            val dotIndex = filename.lastIndexOf('.')
            val hasExtension = dotIndex > 0 && dotIndex < filename.lastIndex
            val stem = if (hasExtension) filename.substring(0, dotIndex) else filename
            val suffix = if (hasExtension) filename.substring(dotIndex) else ""
            val suffixBytes = suffix.toByteArray(Charsets.UTF_8).size
            synchronized(LEGACY_SAVE_LOCK) {
                var counter = 0
                while (true) {
                    val candidateName = if (counter == 0) {
                        filename
                    } else {
                        val disambiguator = " ($counter)"
                        val reserved = suffixBytes + disambiguator.toByteArray(Charsets.UTF_8).size
                        val maxStemBytes = (DiskUtil.MAX_FILE_NAME_BYTES - reserved).coerceAtLeast(1)
                        val truncatedStem = DiskUtil.truncateToLength(stem, maxStemBytes)
                            .trimEnd('.', ' ')
                            .ifEmpty { "(invalid)" }
                        "$truncatedStem$disambiguator$suffix"
                    }
                    val candidate = File(directory, candidateName)
                    if (!candidate.exists()) {
                        try {
                            try {
                                Files.move(staged.toPath(), candidate.toPath(), ATOMIC_MOVE)
                            } catch (_: AtomicMoveNotSupportedException) {
                                Files.move(staged.toPath(), candidate.toPath())
                            }
                            return candidate
                        } catch (_: FileAlreadyExistsException) {
                            // Another writer created this name concurrently; try the next suffix.
                        }
                    }
                    counter++
                }
            }
        }
    }
}

sealed class Image(
    open val name: String,
    open val location: Location,
) {
    data class Cover(
        val bitmap: Bitmap,
        override val name: String,
        override val location: Location,
    ) : Image(name, location)

    data class Page(
        val inputStream: () -> InputStream,
        override val name: String,
        override val location: Location,
    ) : Image(name, location)

    val data: () -> InputStream
        get() {
            return when (this) {
                is Cover -> {
                    {
                        val baos = ByteArrayOutputStream()
                        val readableBitmap = if (bitmap.config == Bitmap.Config.HARDWARE) {
                            bitmap.copy(Bitmap.Config.ARGB_8888, false)
                                ?: throw IOException("Failed to copy hardware cover bitmap")
                        } else {
                            bitmap
                        }
                        val encoded = try {
                            if (readableBitmap.hasAlpha()) {
                                val bounds = Rect(0, 0, readableBitmap.width, readableBitmap.height)
                                val flattened = Bitmap.createBitmap(
                                    readableBitmap.width,
                                    readableBitmap.height,
                                    Bitmap.Config.ARGB_8888,
                                )
                                flattened.density = readableBitmap.density
                                try {
                                    Canvas(flattened).apply {
                                        drawColor(Color.WHITE)
                                        drawBitmap(readableBitmap, bounds, bounds, null)
                                    }
                                    flattened.compress(Bitmap.CompressFormat.JPEG, 100, baos)
                                } finally {
                                    flattened.recycle()
                                }
                            } else {
                                readableBitmap.compress(Bitmap.CompressFormat.JPEG, 100, baos)
                            }
                        } finally {
                            if (readableBitmap !== bitmap) {
                                readableBitmap.recycle()
                            }
                        }
                        if (!encoded) throw IOException("Failed to encode cover image")
                        ByteArrayInputStream(baos.toByteArray())
                    }
                }
                is Page -> inputStream
            }
        }
}

sealed interface Location {
    @ConsistentCopyVisibility
    data class Pictures private constructor(val relativePath: String) : Location {
        companion object {
            fun create(relativePath: String = ""): Pictures {
                return Pictures(relativePath)
            }
        }
    }

    data object Cache : Location

    fun directory(context: Context): File {
        return when (this) {
            Cache -> context.cacheImageDir
            is Pictures -> {
                val file = File(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES),
                    context.stringResource(MR.strings.app_name),
                )
                if (relativePath.isNotEmpty()) {
                    return File(
                        file,
                        relativePath,
                    )
                }
                file
            }
        }
    }
}
