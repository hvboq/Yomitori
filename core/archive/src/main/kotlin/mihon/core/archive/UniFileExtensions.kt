package mihon.core.archive

import android.content.Context
import android.os.ParcelFileDescriptor
import com.hippo.unifile.UniFile

internal fun UniFile.openFileDescriptor(context: Context, mode: String): ParcelFileDescriptor =
    context.contentResolver.openFileDescriptor(uri, mode) ?: error("Failed to open file descriptor: ${filePath ?: uri}")

fun UniFile.archiveReader(context: Context) = openFileDescriptor(context, "r").use { ArchiveReader(it) }

fun UniFile.epubReader(context: Context): EpubReader {
    val reader = archiveReader(context)
    return try {
        EpubReader(reader)
    } catch (failure: Throwable) {
        runCatching(reader::close).exceptionOrNull()?.let(failure::addSuppressed)
        throw failure
    }
}
