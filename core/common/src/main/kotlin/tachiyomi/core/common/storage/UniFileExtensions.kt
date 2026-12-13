package tachiyomi.core.common.storage

import android.content.ContentResolver
import androidx.core.net.toFile
import com.hippo.unifile.UniFile
import okio.ByteString
import okio.HashingSink
import okio.blackholeSink
import okio.buffer
import okio.source
import java.io.IOException
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively

val UniFile.extension: String?
    get() = name?.substringAfterLast('.')

val UniFile.nameWithoutExtension: String?
    get() = name?.substringBeforeLast('.')

val UniFile.displayablePath: String
    get() = filePath ?: uri.toString()

@OptIn(ExperimentalPathApi::class)
fun UniFile.deleteWithoutFollowingLinks(): Boolean {
    if (uri.scheme != ContentResolver.SCHEME_FILE) return delete()
    // RawFile.delete() recurses through directory symlinks.
    return try {
        uri.toFile().toPath().deleteRecursively()
        true
    } catch (_: IOException) {
        false
    }
}

fun UniFile.sha256(): ByteString {
    val digest = HashingSink.sha256(blackholeSink())
    openInputStream().source().buffer().use { it.readAll(digest) }
    return digest.hash
}
