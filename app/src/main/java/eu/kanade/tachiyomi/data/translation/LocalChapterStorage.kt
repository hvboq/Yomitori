package eu.kanade.tachiyomi.data.translation

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import com.hippo.unifile.UniFile
import tachiyomi.source.local.io.LocalSourcePath
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes

/**
 * Shared containment and TOCTOU-hardened I/O boundary for chapter directories and `.yakuyomi`
 * sidecars. Raw `file://` paths use [LocalSourcePath] + [LinkOption.NOFOLLOW_LINKS]; SAF
 * `content://` trees keep provider semantics and authority binding.
 */
internal object LocalChapterStorage {

    /** Post-`NOFOLLOW_LINKS` raw stream hook kept strictly for OriginalRestoreFaultTest fault injection. */
    internal interface RawOutputStreamDecorator {
        fun wrapRawOutputStream(stream: OutputStream): OutputStream
    }

    private const val MATERIALS_DIR = ".yakuyomi"

    fun isValidDirectory(directory: UniFile): Boolean {
        val uri = runCatching { directory.uri }.getOrNull() ?: return false
        if (uri.scheme != ContentResolver.SCHEME_FILE) return runCatching { directory.isDirectory }.getOrDefault(false)
        val path = rawPathOrNull(uri, directory) ?: return false
        return runCatching { verifyRawDirectory(path) }.isSuccess
    }

    fun requireDirectory(directory: UniFile, message: String = "Chapter directory is not a valid regular directory") {
        if (!isValidDirectory(directory)) throw IOException(message)
    }

    fun isContainedFile(parent: UniFile, child: UniFile, expectedName: String? = null, allowDotFile: Boolean = false) =
        isContained(parent, child, expectedName, allowDotFile, directory = false)

    fun isContainedDirectory(
        parent: UniFile,
        child: UniFile,
        expectedName: String? = null,
        allowDotFile: Boolean = true,
    ) = isContained(parent, child, expectedName, allowDotFile, directory = true)

    fun requireContainedFile(
        parent: UniFile,
        child: UniFile,
        expectedName: String? = null,
        allowDotFile: Boolean = false,
        message: String = "Storage entry escapes chapter directory",
    ) {
        if (!isContainedFile(parent, child, expectedName, allowDotFile)) throw IOException(message)
    }

    fun requireContainedDirectory(
        parent: UniFile,
        child: UniFile,
        expectedName: String? = null,
        allowDotFile: Boolean = true,
        message: String = "Storage directory escapes chapter directory",
    ) {
        if (!isContainedDirectory(parent, child, expectedName, allowDotFile)) throw IOException(message)
    }

    fun findContainedFile(parent: UniFile, name: String, allowDotFile: Boolean = false): UniFile? =
        findContained(parent, name, allowDotFile, directory = false)

    fun findContainedDirectory(parent: UniFile, name: String, allowDotFile: Boolean = true): UniFile? =
        findContained(parent, name, allowDotFile, directory = true)

    fun findExistingFileStrict(
        parent: UniFile,
        name: String,
        allowDotFile: Boolean = false,
        message: String = "Invalid storage entry: $name",
    ): UniFile? = findExistingStrict(parent, name, allowDotFile, directory = false, message = message)

    fun findExistingDirectoryStrict(
        parent: UniFile,
        name: String,
        allowDotFile: Boolean = true,
        message: String = "Invalid chapter subdirectory: $name",
    ): UniFile? = findExistingStrict(parent, name, allowDotFile, directory = true, message = message)

    fun findOrCreateContainedDirectory(parent: UniFile, name: String, allowDotFile: Boolean = true): UniFile? =
        findOrCreate(parent, name, allowDotFile, directory = true, createOnly = false)

    fun findOrCreateContainedFile(parent: UniFile, name: String, allowDotFile: Boolean = true): UniFile? =
        findOrCreate(parent, name, allowDotFile, directory = false, createOnly = false)

    fun createNewContainedFile(parent: UniFile, name: String, allowDotFile: Boolean = true): UniFile? =
        findOrCreate(parent, name, allowDotFile, directory = false, createOnly = true)

    fun listContainedFiles(
        parent: UniFile,
        allowDotFile: Boolean = false,
        nameFilter: ((String) -> Boolean)? = null,
        onUnnamed: (() -> Unit)? = null,
    ): List<UniFile>? {
        val out = ArrayList<UniFile>()
        if (!visitContainedFiles(parent, allowDotFile, nameFilter, onUnnamed) { _, file -> out += file }) return null
        return out
    }

    fun listContainedFileNames(
        parent: UniFile,
        allowDotFile: Boolean = false,
        nameFilter: ((String) -> Boolean)? = null,
        onUnnamed: (() -> Unit)? = null,
    ): LinkedHashSet<String>? {
        val out = LinkedHashSet<String>()
        if (!visitContainedFiles(parent, allowDotFile, nameFilter, onUnnamed) { name, _ -> out += name }) return null
        return out
    }

    /** Verifies [parent] once and returns a direct-child file checker (single `lstat` per child on `file://`). */
    internal fun directChildFileChecker(
        parent: UniFile,
        allowDotFile: Boolean = true,
        invalidDirectoryMessage: String = "Chapter directory is not a valid regular directory",
    ): (UniFile, String) -> Boolean {
        val parentUri = runCatching { parent.uri }.getOrNull() ?: throw IOException(invalidDirectoryMessage)
        if (parentUri.scheme != ContentResolver.SCHEME_FILE) {
            if (!runCatching { parent.isDirectory }.getOrDefault(false)) throw IOException(invalidDirectoryMessage)
            return { file, name -> isContainedFile(parent, file, name, allowDotFile) }
        }
        val parentPath = rawPathOrNull(parentUri, parent) ?: throw IOException(invalidDirectoryMessage)
        val realParent = verifyRawDirectory(parentPath, invalidDirectoryMessage)
        return { file, name -> isContainedDirectChildFile(parent, parentPath, realParent, file, name, allowDotFile) }
    }

    private inline fun visitContainedFiles(
        parent: UniFile,
        allowDotFile: Boolean,
        noinline nameFilter: ((String) -> Boolean)?,
        noinline onUnnamed: (() -> Unit)?,
        onContained: (String, UniFile) -> Unit,
    ): Boolean {
        val parentUri = runCatching { parent.uri }.getOrNull() ?: return false
        if (parentUri.scheme != ContentResolver.SCHEME_FILE) {
            if (!runCatching { parent.isDirectory }.getOrDefault(false)) return false
            val listed = parent.listFiles() ?: return false
            for (file in listed) {
                val name = file.name
                if (name == null) {
                    onUnnamed?.invoke()
                    continue
                }
                if (nameFilter != null && !nameFilter(name)) continue
                if (isContainedFile(parent, file, name, allowDotFile)) onContained(name, file)
            }
            return true
        }
        val parentPath = rawPathOrNull(parentUri, parent) ?: return false
        val realParent = runCatching { verifyRawDirectory(parentPath) }.getOrNull() ?: return false
        val listed = parent.listFiles() ?: return false
        for (file in listed) {
            val name = file.name
            if (name == null) {
                onUnnamed?.invoke()
                continue
            }
            if (nameFilter != null && !nameFilter(name)) continue
            if (isContainedDirectChildFile(parent, parentPath, realParent, file, name, allowDotFile)) {
                onContained(name, file)
            }
        }
        return true
    }

    private fun isContainedDirectChildFile(
        parent: UniFile,
        parentPath: Path,
        realParent: Path,
        file: UniFile,
        name: String,
        allowDotFile: Boolean,
    ): Boolean {
        if (!LocalSourcePath.isValidSegment(name, allowDotFile)) return false
        val childUri = runCatching { file.uri }.getOrNull() ?: return false
        val childPath = rawPathOrNull(childUri, file) ?: return false
        if (childPath.parent == parentPath && childPath.fileName?.toString() == name) {
            val direct = realParent.resolve(name)
            return runCatching {
                val attrs = Files.readAttributes(
                    direct,
                    BasicFileAttributes::class.java,
                    LinkOption.NOFOLLOW_LINKS,
                )
                !attrs.isSymbolicLink && attrs.isRegularFile
            }.getOrDefault(false)
        }
        return isContainedFile(parent, file, name, allowDotFile)
    }

    /** Re-verifies containment before read; touches [child.uri] at most once for SAF query budgets. */
    fun openInputStream(
        context: Context,
        parent: UniFile,
        child: UniFile,
        expectedName: String? = null,
        allowDotFile: Boolean = false,
    ): InputStream? {
        val (rawPath, safUri) = resolveStreamTarget(parent, child, expectedName, allowDotFile)
        return if (rawPath != null) {
            Files.newInputStream(rawPath, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)
        } else {
            context.contentResolver.openInputStream(safUri)
        }
    }

    fun openUri(context: Context, parent: UniFile, uri: Uri, allowDotFile: Boolean = true): InputStream? {
        val parentUri = parent.uri
        if (parentUri.scheme == ContentResolver.SCHEME_FILE || uri.scheme == ContentResolver.SCHEME_FILE) {
            if (parentUri.scheme != ContentResolver.SCHEME_FILE || uri.scheme != ContentResolver.SCHEME_FILE) {
                throw IOException("Mixed storage scheme for chapter entry")
            }
            val childPath = uri.path?.let { File(it).toPath() } ?: throw IOException("Missing local file path")
            val name = childPath.fileName?.toString() ?: throw IOException("Missing local file name")
            if (!LocalSourcePath.isValidSegment(name, allowDotFile)) throw IOException("Invalid local file name")
            val verified = verifyRawPaths(
                rawPathOrNull(parentUri, parent) ?: throw IOException("Missing local parent path"),
                childPath,
                name,
            )
            return Files.newInputStream(verified, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)
        }
        if (uri == parentUri || uri.scheme != parentUri.scheme || uri.authority != parentUri.authority) {
            throw IOException("SAF entry escapes parent authority")
        }
        return context.contentResolver.openInputStream(uri)
    }

    /** Standalone `file://` read without following symlinks; `.yakuyomi` entries also bind their chapter root. */
    fun openInputStreamNoFollow(file: UniFile): InputStream? {
        val uri = file.uri
        if (uri.scheme == ContentResolver.SCHEME_FILE) {
            val path = rawPathOrNull(uri, file) ?: throw IOException("Missing local file path")
            val parentPath = path.parent ?: throw IOException("Missing local file parent")
            val name = path.fileName?.toString() ?: throw IOException("Missing local file name")
            val verified = verifyRawPaths(parentPath, path, name)
            return Files.newInputStream(verified, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)
        }
        if (!file.isFile) throw IOException("Storage entry is not a file")
        return file.openInputStream()
    }

    /** Re-verifies containment before truncating write (`NOFOLLOW_LINKS` on `file://`, `"wt"` on SAF). */
    fun openTruncatingOutputStream(
        context: Context,
        parent: UniFile,
        child: UniFile,
        expectedName: String? = null,
        allowDotFile: Boolean = false,
    ): OutputStream? {
        val (rawPath, safUri) = resolveStreamTarget(parent, child, expectedName, allowDotFile)
        if (rawPath != null) {
            val raw = Files.newOutputStream(
                rawPath,
                StandardOpenOption.WRITE,
                StandardOpenOption.TRUNCATE_EXISTING,
                LinkOption.NOFOLLOW_LINKS,
            )
            return if (child is RawOutputStreamDecorator) child.wrapRawOutputStream(raw) else raw
        }
        return if (child.isFile) context.contentResolver.openOutputStream(safUri, "wt") else null
    }

    fun deleteContainedFile(
        parent: UniFile,
        file: UniFile?,
        expectedName: String?,
        allowDotFile: Boolean = true,
    ): Boolean = file != null && expectedName != null && runCatching {
        val (rawPath, _) = resolveStreamTarget(parent, file, expectedName, allowDotFile)
        if (rawPath != null) {
            Files.deleteIfExists(rawPath)
        } else {
            file.isFile && file.name == expectedName && file.delete()
        }
    }.getOrDefault(false)

    fun renameContainedFile(
        parent: UniFile,
        source: UniFile,
        sourceName: String,
        targetName: String,
        allowDotFile: Boolean = true,
    ): Boolean {
        if (!isContainedFile(parent, source, sourceName, allowDotFile) ||
            !LocalSourcePath.isSafeWriteTarget(parent, targetName, allowDotFile)
        ) {
            return false
        }
        val parentUri = runCatching { parent.uri }.getOrNull() ?: return false
        if (parentUri.scheme == ContentResolver.SCHEME_FILE) {
            val targetPath = runCatching { resolveDirectRawChild(parentUri, parent, targetName, "") }.getOrNull()
                ?: return false
            if (Files.isSymbolicLink(targetPath) || Files.exists(targetPath, LinkOption.NOFOLLOW_LINKS)) return false
        }
        // unifile 08f224c8f9: RawFile.renameTo updates mFile and TreeDocumentFile.renameTo updates mUri in place.
        return runCatching { source.renameTo(targetName) }.getOrDefault(false) &&
            isContainedFile(parent, source, targetName, allowDotFile)
    }

    private fun isContained(
        parent: UniFile,
        child: UniFile,
        expectedName: String?,
        allowDotFile: Boolean,
        directory: Boolean,
    ): Boolean {
        if (!LocalSourcePath.isContainedChild(parent, child, expectedName, allowDotFile)) return false
        val childUri = runCatching { child.uri }.getOrNull() ?: return false
        if (childUri.scheme == ContentResolver.SCHEME_FILE) {
            val parentPath = rawPathOrNull(parent.uri, parent) ?: return false
            val childPath = rawPathOrNull(childUri, child) ?: return false
            return runCatching {
                verifyRawDirectory(parentPath)
                !Files.isSymbolicLink(childPath) && isExpectedRawType(childPath, directory)
            }.getOrDefault(false)
        }
        return runCatching { if (directory) child.isDirectory else child.isFile }.getOrDefault(false)
    }

    private fun findContained(parent: UniFile, name: String, allowDotFile: Boolean, directory: Boolean): UniFile? {
        if (!LocalSourcePath.isValidSegment(name, allowDotFile) || !isValidDirectory(parent)) return null
        return parent.findFile(name)?.takeIf { isContained(parent, it, name, allowDotFile, directory) }
    }

    private fun findExistingStrict(
        parent: UniFile,
        name: String,
        allowDotFile: Boolean,
        directory: Boolean,
        message: String,
    ): UniFile? {
        if (!LocalSourcePath.isValidSegment(name, allowDotFile)) throw IOException(message)
        requireDirectory(parent, message)
        val parentUri = parent.uri
        if (parentUri.scheme == ContentResolver.SCHEME_FILE) {
            val candidate = resolveDirectRawChild(parentUri, parent, name, message)
            if (Files.isSymbolicLink(candidate)) throw IOException(message)
            if (!Files.exists(candidate, LinkOption.NOFOLLOW_LINKS)) return null
            if (!isExpectedRawType(candidate, directory)) throw IOException(message)
        }
        val child = parent.findFile(name) ?: return null
        if (!isContained(parent, child, name, allowDotFile, directory)) throw IOException(message)
        return child
    }

    private fun findOrCreate(
        parent: UniFile,
        name: String,
        allowDotFile: Boolean,
        directory: Boolean,
        createOnly: Boolean,
    ): UniFile? {
        if (!LocalSourcePath.isSafeWriteTarget(parent, name, allowDotFile)) return null
        val parentUri = runCatching { parent.uri }.getOrNull() ?: return null
        if (parentUri.scheme == ContentResolver.SCHEME_FILE) {
            val candidate = runCatching { resolveDirectRawChild(parentUri, parent, name, "") }.getOrNull()
                ?: return null
            val exists = Files.exists(candidate, LinkOption.NOFOLLOW_LINKS)
            if ((createOnly && exists) || (exists && !isExpectedRawType(candidate, directory))) return null
        } else if (createOnly && parent.findFile(name) != null) {
            return null
        }
        val entry = when {
            directory -> parent.findFile(name) ?: parent.createDirectory(name)
            createOnly -> parent.createFile(name)
            else -> parent.findFile(name) ?: parent.createFile(name)
        } ?: return null
        return entry.takeIf { isContained(parent, it, name, allowDotFile, directory) }
    }

    private fun resolveStreamTarget(
        parent: UniFile,
        child: UniFile,
        expectedName: String?,
        allowDotFile: Boolean,
    ): Pair<Path?, Uri> {
        val childName = child.name ?: throw IOException("Missing storage entry name")
        if (!LocalSourcePath.isValidSegment(childName, allowDotFile)) throw IOException("Invalid storage entry name")
        if (expectedName != null && childName != expectedName) throw IOException("Storage entry name mismatch")
        val parentUri = parent.uri
        val childUri = child.uri
        if (parentUri.scheme == ContentResolver.SCHEME_FILE || childUri.scheme == ContentResolver.SCHEME_FILE) {
            if (parentUri.scheme != ContentResolver.SCHEME_FILE || childUri.scheme != ContentResolver.SCHEME_FILE) {
                throw IOException("Mixed storage scheme for chapter entry")
            }
            val parentPath = rawPathOrNull(parentUri, parent) ?: throw IOException("Missing local parent path")
            val childPath = rawPathOrNull(childUri, child) ?: throw IOException("Missing local child path")
            return verifyRawPaths(parentPath, childPath, childName) to childUri
        }
        if (childUri == parentUri ||
            childUri.scheme != parentUri.scheme ||
            childUri.authority != parentUri.authority
        ) {
            throw IOException("SAF entry escapes parent authority")
        }
        return null to childUri
    }

    private fun resolveDirectRawChild(parentUri: Uri, parent: UniFile, name: String, message: String): Path {
        val parentPath = rawPathOrNull(parentUri, parent) ?: throw IOException(message)
        val realParent = verifyRawDirectory(parentPath, message)
        val candidate = realParent.resolve(name).normalize()
        if (candidate == realParent || candidate.parent != realParent || candidate.fileName?.toString() != name) {
            throw IOException(message)
        }
        return candidate
    }

    private fun verifyRawDirectory(
        dirPath: Path,
        message: String = "Local chapter directory is not a regular directory",
    ): Path {
        if (Files.isSymbolicLink(dirPath) || !Files.isDirectory(dirPath, LinkOption.NOFOLLOW_LINKS)) {
            throw IOException(message)
        }
        val realDir = dirPath.toRealPath()
        // Bind `.yakuyomi` to its chapter parent so a symlinked chapter root cannot bypass matDir-only reads.
        if (dirPath.fileName?.toString() == MATERIALS_DIR) {
            val chapterPath = dirPath.parent ?: throw IOException(message)
            if (Files.isSymbolicLink(chapterPath) || !Files.isDirectory(chapterPath, LinkOption.NOFOLLOW_LINKS)) {
                throw IOException(message)
            }
            val realChapter = chapterPath.toRealPath()
            if (realDir == realChapter || realDir.parent != realChapter) throw IOException(message)
        }
        return realDir
    }

    private fun verifyRawPaths(parentPath: Path, childPath: Path, expectedName: String): Path {
        val realParent = verifyRawDirectory(parentPath)
        if (Files.isSymbolicLink(childPath) || !Files.isRegularFile(childPath, LinkOption.NOFOLLOW_LINKS)) {
            throw IOException("Local chapter entry is not a regular non-symlink file")
        }
        val realChild = childPath.toRealPath()
        if (realChild == realParent ||
            realChild.parent != realParent ||
            childPath.fileName?.toString() != expectedName ||
            realChild.fileName?.toString() != expectedName
        ) {
            throw IOException("Local chapter entry resolves outside its chapter directory")
        }
        return realParent.resolve(expectedName)
    }

    private fun isExpectedRawType(path: Path, directory: Boolean): Boolean = if (directory) {
        Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)
    } else {
        Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)
    }

    private fun rawPathOrNull(uri: Uri, file: UniFile): Path? =
        if (uri.scheme == ContentResolver.SCHEME_FILE) (file.filePath ?: uri.path)?.let { File(it).toPath() } else null
}
