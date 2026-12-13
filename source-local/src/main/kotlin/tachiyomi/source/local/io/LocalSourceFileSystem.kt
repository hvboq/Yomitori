package tachiyomi.source.local.io

import com.hippo.unifile.UniFile
import tachiyomi.domain.storage.service.StorageManager

class LocalSourceFileSystem(
    private val storageManager: StorageManager,
) {

    fun getBaseDirectory(): UniFile? {
        val storageRoot = storageManager.getBaseDirectory() ?: return null
        val localDir = storageManager.getLocalSourceDirectory() ?: return null
        return localDir.takeIf { LocalSourcePath.isValidLocalRoot(it, storageRoot) }
    }

    fun getFilesInBaseDirectory(): List<UniFile> {
        val baseDir = getBaseDirectory() ?: return emptyList()
        return baseDir.listFiles().orEmpty()
            .filter { LocalSourcePath.isContainedChild(baseDir, it, allowDotFile = true) }
    }

    fun getMangaDirectory(name: String): UniFile? {
        if (!LocalSourcePath.isValidSegment(name)) return null
        val baseDir = getBaseDirectory() ?: return null
        val mangaDir = baseDir.findFile(name) ?: return null
        return mangaDir.takeIf {
            it.isDirectory && LocalSourcePath.isContainedChild(baseDir, it, expectedName = name)
        }
    }

    fun getFilesInMangaDirectory(name: String): List<UniFile> {
        val mangaDir = getMangaDirectory(name) ?: return emptyList()
        return mangaDir.listFiles().orEmpty()
            .filter { LocalSourcePath.isContainedChild(mangaDir, it, allowDotFile = true) }
    }

    fun getChapterFile(chapterUrl: String, expectedMangaUrl: String? = null): UniFile? {
        val parsed = LocalSourcePath.parseChapterUrl(chapterUrl, expectedMangaUrl) ?: return null
        val mangaDir = getMangaDirectory(parsed.mangaDirName) ?: return null
        val chapterFile = mangaDir.findFile(parsed.chapterName) ?: return null
        return chapterFile.takeIf {
            (it.isDirectory || it.isFile) &&
                LocalSourcePath.isContainedChild(mangaDir, it, expectedName = parsed.chapterName)
        }
    }
}
