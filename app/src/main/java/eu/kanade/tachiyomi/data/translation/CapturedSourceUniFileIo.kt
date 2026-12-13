package eu.kanade.tachiyomi.data.translation

import android.content.Context
import com.hippo.unifile.UniFile
import tachiyomi.source.local.io.LocalSourcePath
import java.io.ByteArrayOutputStream
import java.io.IOException

/** Exact-name, bounded and truncating storage for the page-lock-owned capture transaction. */
internal class CapturedSourceUniFileIo(
    private val context: Context,
    private val chapter: UniFile,
    private val materials: UniFile,
) : CapturedSourceStore.PrefixListingIo {
    override fun materialNames(): Set<String> {
        requireStorageRoots()
        return LocalChapterStorage.listContainedFileNames(
            materials,
            allowDotFile = true,
            onUnnamed = { throw IOException("Capture material has no name") },
        ) ?: throw IOException("Cannot list capture materials")
    }

    override fun materialNamesWithPrefix(prefix: String): Set<String> {
        requireStorageRoots()
        return LocalChapterStorage.listContainedFileNames(
            materials,
            allowDotFile = true,
            nameFilter = { it.startsWith(prefix) },
            onUnnamed = { throw IOException("Capture material has no name") },
        ) ?: throw IOException("Cannot list capture materials")
    }

    override fun readMaterial(name: String, maxBytes: Int): ByteArray? = read(materials, name, maxBytes, true)
    override fun readPage(pageName: String, maxBytes: Int): ByteArray? = read(chapter, pageName, maxBytes, false)

    override fun createMaterial(name: String, bytes: ByteArray): Boolean {
        requireName(name, allowDotFile = true)
        requireStorageRoots()
        val file = LocalChapterStorage.createNewContainedFile(materials, name, allowDotFile = true) ?: return false
        return write(materials, file, name, bytes, allowDotFile = true)
    }

    override fun replaceMaterial(name: String, bytes: ByteArray): Boolean {
        requireName(name, allowDotFile = true)
        requireStorageRoots()
        val file = LocalChapterStorage.findOrCreateContainedFile(materials, name, allowDotFile = true) ?: return false
        return write(materials, file, name, bytes, allowDotFile = true)
    }

    override fun deleteMaterial(name: String): Boolean {
        requireName(name, allowDotFile = true)
        requireStorageRoots()
        val file = LocalChapterStorage.findExistingFileStrict(
            materials,
            name,
            allowDotFile = true,
            message = "Capture file is not an exact contained file",
        ) ?: return true
        return LocalChapterStorage.deleteContainedFile(materials, file, name, allowDotFile = true) &&
            materials.findFile(name) == null
    }

    override fun replacePage(pageName: String, bytes: ByteArray): Boolean {
        requireName(pageName, allowDotFile = false)
        requireStorageRoots()
        val file = LocalChapterStorage.findContainedFile(chapter, pageName, allowDotFile = false) ?: return false
        return write(chapter, file, pageName, bytes, allowDotFile = false)
    }

    private fun requireStorageRoots() {
        LocalChapterStorage.requireContainedDirectory(
            chapter,
            materials,
            expectedName = materials.name,
            allowDotFile = true,
            message = "Invalid capture materials directory",
        )
    }

    private fun read(directory: UniFile, name: String, maxBytes: Int, allowDotFile: Boolean): ByteArray? {
        requireName(name, allowDotFile)
        requireStorageRoots()
        val file = LocalChapterStorage.findExistingFileStrict(
            directory,
            name,
            allowDotFile = allowDotFile,
            message = "Capture file is not an exact contained file",
        ) ?: return null
        val input = LocalChapterStorage.openInputStream(
            context,
            directory,
            file,
            expectedName = name,
            allowDotFile = allowDotFile,
        ) ?: throw IOException("Cannot read capture file")
        return input.use {
            if (maxBytes < 0 || file.length() > maxBytes) throw IOException("Capture file exceeds size limit")
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            while (true) {
                val count = it.read(buffer)
                if (count < 0) break
                if (output.size().toLong() + count > maxBytes) throw IOException("Capture file exceeds size limit")
                output.write(buffer, 0, count)
            }
            output.toByteArray()
        }
    }

    private fun write(
        directory: UniFile,
        file: UniFile,
        name: String,
        bytes: ByteArray,
        allowDotFile: Boolean,
    ): Boolean {
        val output = LocalChapterStorage.openTruncatingOutputStream(
            context,
            directory,
            file,
            expectedName = name,
            allowDotFile = allowDotFile,
        ) ?: return false
        output.use { it.write(bytes) }
        return file.length() == bytes.size.toLong()
    }

    private fun requireName(name: String, allowDotFile: Boolean) {
        require(name.toByteArray(Charsets.UTF_8).size <= 1024)
        require(LocalSourcePath.isValidSegment(name, allowDotFile))
    }
}
