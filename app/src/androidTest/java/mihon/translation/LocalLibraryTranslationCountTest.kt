package mihon.translation

import android.graphics.Color
import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import eu.kanade.tachiyomi.data.download.DownloadProvider
import eu.kanade.tachiyomi.data.translation.CompletionManifestCodec
import eu.kanade.tachiyomi.data.translation.TranslationCache
import eu.kanade.tachiyomi.source.Source
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.core.common.storage.FolderProvider
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.source.model.StubSource
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.domain.storage.service.StorageManager
import tachiyomi.domain.storage.service.StoragePreferences
import tachiyomi.domain.translation.service.TranslationPreferences
import tachiyomi.source.local.LocalSource
import tachiyomi.source.local.image.LocalCoverManager
import tachiyomi.source.local.io.LocalSourceFileSystem
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Isolated Android regression for [TranslationCache] local-source directory/file-type rules.
 * Uses only a UUID cache directory and private in-memory stores: no DB writes, no device prefs.
 */
@RunWith(AndroidJUnit4::class)
class LocalLibraryTranslationCountTest {

    @Test(timeout = 60_000)
    fun localCacheCountsRealChaptersIgnoresDecoysRefreshesAndRespectsExclusion(): Unit = runBlocking {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        assertEquals("Use the isolated audit package", AUDIT_PACKAGE, target.packageName)

        val uuid = UUID.randomUUID().toString()
        val root = File(target.cacheDir.canonicalFile, "local-translation-count-$uuid")
        check(!root.exists() && root.parentFile == target.cacheDir.canonicalFile && root.mkdir())

        var storage: StorageManager? = null
        var cache: TranslationCache? = null
        try {
            val storagePreferences = StoragePreferences(
                object : FolderProvider {
                    override fun directory(): File = root
                    override fun path(): String = Uri.fromFile(root).toString()
                },
                InMemoryPreferenceStore(),
            )
            val ownedStorage = StorageManager(target, storagePreferences).also { storage = it }
            val provider = DownloadProvider(target, ownedStorage, LibraryPreferences(InMemoryPreferenceStore()))
            val preferences = TranslationPreferences(InMemoryPreferenceStore())
            val fileSystem = LocalSourceFileSystem(ownedStorage)
            val localSource = LocalSource(target, fileSystem, LocalCoverManager(target, fileSystem))
            val onlineSource = StubSource(900_001L, "all", "Online count fixture $uuid")
            val sources = object : SourceManager by Injekt.get<SourceManager>() {
                override val isInitialized = MutableStateFlow(true)
                override fun get(sourceKey: Long): Source? = when (sourceKey) {
                    localSource.id -> localSource
                    onlineSource.id -> onlineSource
                    else -> null
                }
                override fun getOrStub(sourceKey: Long): Source = requireNotNull(get(sourceKey))
            }
            val ownedCache = TranslationCache(target, provider, sources, preferences, ownedStorage).also { cache = it }

            val png = failureEncoded(Color.WHITE)
            val manifest = CompletionManifestCodec.encode(setOf("001.png"))
            fun loose(path: File): File = path.apply {
                check(mkdirs())
                File(this, "001.png").writeBytes(png)
                File(this, CompletionManifestCodec.PRIMARY).writeBytes(manifest)
            }
            fun readCount(manga: Manga): Int = ownedCache.getTranslatedCount(manga)
            suspend fun scan(manga: Manga): Int {
                val scope = scopeJob(ownedCache)
                val observers = scope.children.toSet()
                assertEquals("First lookup schedules a background scan", 0, readCount(manga))
                withTimeout(10_000) { (scope.children.toSet() - observers).joinAll() }
                val count = readCount(manga)
                assertEquals("Completed scan must be cached", 0, scope.children.count { it !in observers })
                return count
            }
            val book = Manga.create().copy(
                id = 101L,
                source = localSource.id,
                url = "local-folder-$uuid",
                title = "Display Title $uuid",
            )
            val dir = File(root, "local/${book.url}").apply { check(mkdirs()) }
            val chapter = loose(File(dir, "chapter-1"))
            writeCompleteArchive(File(dir, "chapter-2.cbz"), png, manifest)
            loose(File(dir, "unfinished")).resolve("002.png").writeBytes(png)
            loose(File(dir, ".hidden"))
            File(dir, "cover.jpg").writeBytes(png)
            File(dir, "ComicInfo.xml").writeText("<ComicInfo/>")
            writeCompleteArchive(File(dir, "original.cbz.bak"), png, manifest)
            writeCompleteArchive(File(dir, "decoy.epub"), png, manifest)
            loose(File(root, "local/${book.title}/decoy"))
            val downloads = File(root, "downloads/${provider.getSourceDirName(localSource)}")
            loose(File(downloads, "${provider.getMangaDirName(book.title)}/decoy"))
            loose(File(downloads, "${provider.getMangaDirName(book.url)}/decoy"))

            val before = scan(book)
            emitOnlineReaderFlow("localLibraryCount", JSONObject().put("initial", before))
            assertEquals("Only the local directory and CBZ are complete", 2, before)
            File(chapter, "002.png").writeBytes(png)
            ownedCache.invalidate(book.id)
            val after = scan(book)
            assertEquals("The CBZ remains complete", 1, after)

            val online = book.copy(id = 202L, source = onlineSource.id, url = "/online/fixture")
            val onlineDownloads = File(root, "downloads/${provider.getSourceDirName(onlineSource)}")
            loose(File(onlineDownloads, "${provider.getMangaDirName(online.title)}/chapter"))
            val onlineCount = scan(online)
            assertEquals(1, onlineCount)

            val nested = book.copy(id = 303L, url = "${book.url}/../${book.url}")
            assertEquals("A local manga URL must name an immediate child", 0, scan(nested))
            preferences.translationSourcesExclude.set(setOf(localSource.id.toString()))
            ownedCache.invalidate(book.id)
            val excluded = scan(book)
            assertEquals(0, excluded)
            ownedCache.invalidate(online.id)
            assertEquals(1, scan(online))
            emitOnlineReaderFlow(
                "localLibraryRefresh",
                JSONObject().put("afterAppend", after).put("excluded", excluded).put("online", onlineCount),
            )
        } finally {
            withContext(NonCancellable) {
                cache?.let { cancelScope(it) }
                storage?.let { cancelScope(it) }
                check(root.canonicalFile.parentFile == target.cacheDir.canonicalFile)
                if (root.exists()) check(root.deleteRecursively())
            }
        }
    }

    private fun writeCompleteArchive(file: File, png: ByteArray, manifest: ByteArray) {
        ZipOutputStream(file.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry("001.png"))
            zip.write(png)
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("._001.png"))
            zip.write(byteArrayOf(1, 2, 3))
            zip.closeEntry()
            zip.putNextEntry(ZipEntry(CompletionManifestCodec.PRIMARY))
            zip.write(manifest)
            zip.closeEntry()
        }
    }

    private fun scopeJob(owner: Any): Job {
        val scope = owner.javaClass.getDeclaredField("scope").apply { isAccessible = true }.get(owner) as CoroutineScope
        return requireNotNull(scope.coroutineContext[Job])
    }

    private suspend fun cancelScope(owner: Any) {
        withTimeout(10_000) { scopeJob(owner).cancelAndJoin() }
    }

    private companion object {
        const val AUDIT_PACKAGE = "app.yomitori.yakuyomi.audit"
    }
}
