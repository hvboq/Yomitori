package tachiyomi.source.local.io

import android.content.ContentResolver
import com.hippo.unifile.UniFile
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption

object LocalSourcePath {

    data class ChapterPath(
        val mangaDirName: String,
        val chapterName: String,
    )

    fun isValidSegment(segment: String, allowDotFile: Boolean = false): Boolean {
        if (segment.isBlank()) return false
        if (segment == "." || segment == "..") return false
        if (!allowDotFile && segment.startsWith('.')) return false
        return segment.none { it == '/' || it == '\\' || it.isISOControl() }
    }

    fun parseChapterUrl(
        chapterUrl: String,
        expectedMangaUrl: String? = null,
    ): ChapterPath? {
        val slashIndex = chapterUrl.indexOf('/')
        if (slashIndex <= 0 || slashIndex == chapterUrl.lastIndex) return null
        if (chapterUrl.indexOf('/', slashIndex + 1) != -1) return null

        val mangaDirName = chapterUrl.substring(0, slashIndex)
        val chapterName = chapterUrl.substring(slashIndex + 1)
        if (!isValidSegment(mangaDirName) || !isValidSegment(chapterName)) return null
        if (expectedMangaUrl != null && (!isValidSegment(expectedMangaUrl) || mangaDirName != expectedMangaUrl)) {
            return null
        }
        return ChapterPath(mangaDirName = mangaDirName, chapterName = chapterName)
    }

    fun isContainedChild(
        parent: UniFile,
        child: UniFile,
        expectedName: String? = null,
        allowDotFile: Boolean = false,
    ): Boolean {
        val childName = child.name ?: return false
        if (!isValidSegment(childName, allowDotFile)) return false
        if (expectedName != null && childName != expectedName) return false

        val parentFile = rawFileOrNull(parent)
        val childFile = rawFileOrNull(child)
        if (parentFile != null || childFile != null) {
            if (parentFile == null || childFile == null) return false
            return isContainedDirectChild(parentFile, childFile)
        }

        val parentUri = runCatching { parent.uri }.getOrNull() ?: return false
        val childUri = runCatching { child.uri }.getOrNull() ?: return false
        if (childUri == parentUri) return false
        if (childUri.scheme != parentUri.scheme || childUri.authority != parentUri.authority) return false
        return true
    }

    fun isSafeWriteTarget(
        parent: UniFile,
        childName: String,
        allowDotFile: Boolean = false,
    ): Boolean {
        if (!isValidSegment(childName, allowDotFile)) return false
        val parentFile = rawFileOrNull(parent) ?: return true
        return resolveSafeDirectChildFile(parentFile, childName, allowDotFile) != null
    }

    internal fun rawFileOrNull(file: UniFile): File? {
        val uri = runCatching { file.uri }.getOrNull() ?: return null
        if (uri.scheme != ContentResolver.SCHEME_FILE) return null
        val path = file.filePath ?: uri.path ?: return null
        return File(path)
    }

    internal fun isValidLocalRoot(localDir: UniFile, storageBaseDir: UniFile): Boolean {
        if (!localDir.isDirectory) return false
        val base = rawFileOrNull(storageBaseDir)
        val local = rawFileOrNull(localDir)
        if (base == null) return local == null && isContainedChild(storageBaseDir, localDir)
        if (local == null) return false
        return try {
            // The user-selected root can be an Android storage alias. Its local/ child cannot be a link.
            !Files.isSymbolicLink(local.toPath()) && local.toPath().toRealPath().parent == base.toPath().toRealPath()
        } catch (_: Exception) {
            false
        }
    }

    internal fun isContainedDirectChild(parentDir: File, childFile: File): Boolean {
        return try {
            val parentPath = parentDir.toPath()
            if (Files.isSymbolicLink(parentPath)) return false
            val realParent = parentPath.toRealPath()
            if (!Files.isDirectory(realParent, LinkOption.NOFOLLOW_LINKS)) return false

            val childPath = childFile.toPath()
            if (Files.isSymbolicLink(childPath)) return false

            val realChild = childPath.toRealPath()
            realChild != realParent && realChild.parent == realParent
        } catch (_: Exception) {
            false
        }
    }

    internal fun resolveSafeDirectChildFile(
        parentDir: File,
        childName: String,
        allowDotFile: Boolean = false,
    ): File? {
        if (!isValidSegment(childName, allowDotFile)) return null
        return try {
            val parentPath = parentDir.toPath()
            if (Files.isSymbolicLink(parentPath)) return null
            val realParent = parentPath.toRealPath()
            if (!Files.isDirectory(realParent, LinkOption.NOFOLLOW_LINKS)) return null

            val candidate = realParent.resolve(childName)
            if (candidate.parent != realParent) return null
            if (Files.isSymbolicLink(candidate)) return null
            if (Files.exists(candidate, LinkOption.NOFOLLOW_LINKS)) {
                val realCandidate = candidate.toRealPath()
                if (realCandidate.parent != realParent) return null
            }
            candidate.toFile()
        } catch (_: Exception) {
            null
        }
    }
}
