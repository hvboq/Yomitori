package mihon.translation

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.system.Os
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.hippo.unifile.UniFile
import com.jakewharton.disklrucache.DiskLruCache
import eu.kanade.tachiyomi.data.cache.ChapterCache
import eu.kanade.tachiyomi.data.download.DownloadCache
import eu.kanade.tachiyomi.data.download.DownloadManager
import eu.kanade.tachiyomi.data.download.DownloadProvider
import eu.kanade.tachiyomi.data.download.DownloadedChapterContent
import eu.kanade.tachiyomi.data.download.Downloader
import eu.kanade.tachiyomi.extension.ExtensionManager
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.model.SMangaUpdate
import eu.kanade.tachiyomi.source.online.HttpSource
import eu.kanade.tachiyomi.ui.reader.loader.ArchivePageLoader
import eu.kanade.tachiyomi.ui.reader.loader.ChapterLoader
import eu.kanade.tachiyomi.ui.reader.loader.DownloadPageLoader
import eu.kanade.tachiyomi.ui.reader.loader.PageLoader
import eu.kanade.tachiyomi.ui.reader.model.ReaderChapter
import eu.kanade.tachiyomi.util.storage.DiskUtil
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import mihon.archive.ArchiveFixtureMapping
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.core.common.storage.FolderProvider
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.download.service.DownloadPreferences
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.source.model.StubSource
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.domain.storage.service.StorageManager
import tachiyomi.domain.storage.service.StoragePreferences
import tachiyomi.i18n.MR
import tachiyomi.source.local.LocalSource
import tachiyomi.source.local.image.LocalCoverManager
import tachiyomi.source.local.io.LocalSourceFileSystem
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Public download/cache/reader entry points, private files, and no OCR or remote source calls. */
@RunWith(AndroidJUnit4::class)
class DownloadCacheContentTest {
    @Test(timeout = 40_000)
    fun chapterLoaderRetriesRepairedLocalArchiveOnSameChapter(): Unit = runBlocking {
        withFixture { f ->
            val directory = File(f.rootA, "local/chapter-loader-retry").apply { check(mkdirs()) }
            val archive = File(directory, "Chapter.cbz")
            val replacement = File(directory, "replacement.cbz")
            f.archive(archive, mapOf("ComicInfo.xml" to METADATA))
            f.archive(replacement, mapOf("001.png" to f.png))
            val failedMapping = ArchiveFixtureMapping(archive)
            val manga = f.manga.copy(source = LocalSource.ID, url = directory.name)
            val owner = ReaderChapter(f.chapter(1).copy(url = "${directory.name}/${archive.name}"))
            val loader = ChapterLoader(f.context, f.manager(f.cache()), f.provider(), manga, f.localSource)
            var failedLoader: PageLoader? = null

            owner.ref()
            val loadedMapping = try {
                val failure = runCatching { loader.loadChapter(owner) }.exceptionOrNull()
                failedLoader = owner.pageLoader
                assertEquals(f.context.stringResource(MR.strings.page_list_empty_error), failure?.message)
                assertSame(failure, (owner.state as ReaderChapter.State.Error).error)
                assertNull(owner.pages)
                val failedMappingCount = failedMapping.count()

                Os.rename(replacement.path, archive.path)
                val nextMapping = ArchiveFixtureMapping(archive)
                loader.loadChapter(owner)
                val page = checkNotNull(owner.pages).single()
                assertSame(owner, page.chapter)
                assertTrue(owner.pageLoader is ArchivePageLoader)
                nextMapping.requireMapped("RETRIED_LOCAL_ARCHIVE_MAPPED")
                assertArrayEquals(f.png, checkNotNull(page.stream).invoke().use { it.readBytes() })
                assertEquals("FAILED_LOCAL_ARCHIVE_MAPPING_RELEASED", 0, failedMappingCount)
                assertNull("FAILED_LOCAL_ARCHIVE_LOADER_NOT_PUBLISHED", failedLoader)
                nextMapping
            } finally {
                owner.unref()
                failedLoader?.takeUnless { it.isRecycled }?.recycle()
            }
            assertEquals("RETRIED_LOCAL_ARCHIVE_MAPPING_RELEASED", 0, loadedMapping.count())
            assertSame(ReaderChapter.State.Wait, owner.state)
            assertNull(owner.pageLoader)
        }
    }

    @Test(timeout = 40_000)
    fun emptyAndMetadataOnlyDirectoriesAreNotDownloaded(): Unit = runBlocking {
        withFixture { f ->
            val empty = f.chapter(1)
            val metadata = f.chapter(2)
            f.directory(empty)
            val directory = f.directory(metadata)
            f.metadata(directory)
            File(directory, "PNG").writeBytes(METADATA)
            val before = f.storageSnapshot()
            val cache = f.cache()
            f.renew(cache)
            val actual = listOf(f.status(cache, empty), f.status(cache, metadata), cache.getDownloadCount(f.manga))
            f.assertStorageUnchanged(before)
            assertEquals("DL_CONTENT_EMPTY_METADATA", listOf(listOf(false, false), listOf(false, false), 0), actual)
        }
    }

    @Test(timeout = 40_000)
    fun preservedOriginalAloneIsNotADownloadedDisplayPage(): Unit = runBlocking {
        withFixture { f ->
            val chapter = f.chapter(1)
            val directory = f.directory(chapter)
            f.metadata(directory)
            val originals = File(directory, ".yakuyomi").apply { check(mkdir()) }
            File(originals, "001.orig.png").writeBytes(f.png)
            val before = f.storageSnapshot()
            val cache = f.cache()
            f.renew(cache)
            val actual = f.status(cache, chapter) to cache.getDownloadCount(f.manga)
            f.assertStorageUnchanged(before)
            assertEquals("DL_CONTENT_ORIGINAL_ONLY", listOf(false, false) to 0, actual)
        }
    }

    @Test(timeout = 40_000)
    fun regularAndExtensionlessImagesRemainDownloadedAndTemporaryChaptersDoNot(): Unit = runBlocking {
        withFixture { f ->
            val png = f.chapter(1)
            val extensionlessPng = f.chapter(2)
            val extensionlessAvif = f.chapter(3)
            val temporary = f.chapter(4)
            File(f.directory(png), "001.png").writeBytes(f.png)
            File(f.directory(extensionlessPng), "PNG").writeBytes(f.png)
            File(f.directory(extensionlessAvif), "001").writeBytes(f.avif)
            File(f.directory(temporary, suffix = "_tmp"), "001.png").writeBytes(f.png)
            val before = f.storageSnapshot()
            val cache = f.cache()
            f.renew(cache)
            val actual = listOf(png, extensionlessPng, extensionlessAvif, temporary).map { f.status(cache, it) }
            val count = cache.getDownloadCount(f.manga)
            f.assertStorageUnchanged(before)
            assertEquals(
                "DL_CONTENT_VALID_IMAGES_CONTROL",
                listOf(listOf(true, true), listOf(true, true), listOf(true, true), listOf(false, false)),
                actual,
            )
            assertEquals("DL_CONTENT_VALID_IMAGES_COUNT_CONTROL", 3, count)
        }
    }

    @Test(timeout = 40_000)
    fun imageArchiveRemainsDownloadedWithoutChangingArchiveBytes(): Unit = runBlocking {
        withFixture { f ->
            val chapter = f.chapter(1)
            f.archive(chapter, linkedMapOf("jpeg" to f.png, "ComicInfo.xml" to METADATA))
            val before = f.storageSnapshot()
            val cache = f.cache()
            f.renew(cache)
            val actual = f.status(cache, chapter) to cache.getDownloadCount(f.manga)
            f.assertStorageUnchanged(before)
            assertEquals("DL_CONTENT_VALID_ARCHIVE_CONTROL", listOf(true, true) to 1, actual)
        }
    }

    @Test(timeout = 40_000)
    fun emptyCorruptAndMetadataOnlyArchivesAreNotDownloaded(): Unit = runBlocking {
        withFixture { f ->
            val empty = f.chapter(1)
            val corrupt = f.chapter(2)
            val metadata = f.chapter(3)
            f.archive(empty, emptyMap())
            f.archiveFile(corrupt).writeBytes("invalid neutral archive".toByteArray())
            f.archive(
                metadata,
                linkedMapOf("ComicInfo.xml" to METADATA, "jpeg" to METADATA, ".yakuyomi/001.orig.png" to f.png),
            )
            val before = f.storageSnapshot()
            val cache = f.cache()
            f.renew(cache)
            val actual = listOf(empty, corrupt, metadata).map { f.status(cache, it) } to cache.getDownloadCount(f.manga)
            f.assertStorageUnchanged(before)
            assertEquals(
                "DL_CONTENT_INVALID_ARCHIVES",
                List(3) { listOf(false, false) } to 0,
                actual,
            )
        }
    }

    @Test(timeout = 40_000)
    fun persistedIndexCannotImportDownloadsFromADifferentStorageRoot(): Unit = runBlocking {
        withFixture { f ->
            val chapter = f.chapter(1)
            File(f.directory(chapter), "001.png").writeBytes(f.png)
            val before = f.storageSnapshot()
            val cacheA = f.cache()
            f.renew(cacheA)
            assertEquals("DL_CONTENT_ROOT_A_SEED_CONTROL", listOf(true, true), f.status(cacheA, chapter))
            assertEquals("DL_CONTENT_ROOT_A_COUNT_CONTROL", 1, cacheA.getDownloadCount(f.manga))
            f.persist(cacheA)
            val backgroundJobs = f.activeChildren(cacheA)
            assertTrue(
                "Cache seed must have an actual nonempty persisted index",
                f.indexFiles().any { it.length() > 0 },
            )
            f.closeScope(cacheA)

            // Same cache directory, different private storage directory: exercise actual disk restore.
            val cacheB = f.cache(f.rootB)
            f.awaitConstructorJobs(cacheB, backgroundJobs)
            val restoredStatus = f.status(cacheB, chapter)
            f.awaitRenewalIfPresent(cacheB)
            val count = cacheB.getDownloadCount(f.manga)
            f.assertStorageUnchanged(before)
            assertEquals(
                "DL_CONTENT_DIFFERENT_ROOT",
                listOf(false, false, 0),
                listOf(restoredStatus.first(), restoredStatus.last(), count),
            )
        }
    }

    @Test(timeout = 40_000)
    fun metadataDirectoryDoesNotBlockExplicitDownloadQueueAdmission(): Unit = runBlocking {
        withFixture { f ->
            val empty = f.chapter(1)
            val metadata = f.chapter(2)
            val downloaded = f.chapter(3)
            f.directory(empty)
            f.metadata(f.directory(metadata))
            File(f.directory(downloaded), "001.png").writeBytes(f.png)
            val before = f.storageSnapshot()
            val cache = f.cache()
            val downloader = f.downloader(cache)
            downloader.queueChapters(f.manga, listOf(empty, metadata, downloaded), autoStart = false)
            val queued = downloader.queueState.value.map { it.chapter.id }.toSet()
            val running = downloader.isRunning
            f.assertStorageUnchanged(before)
            assertEquals("DL_CONTENT_QUEUE_ADMISSION", setOf(empty.id, metadata.id), queued)
            assertFalse("An admission-only test must never start the downloader", running)
            assertEquals("No source endpoint may be invoked by queue admission", 0, f.source.calls.get())
        }
    }

    @Test(timeout = 40_000)
    fun releasingChapterWhilePageListIsPendingDiscardsLatePages() = pendingPageList(PendingLoad.LATE_RESULT)

    @Test(timeout = 40_000)
    fun cancelledPageListLeavesChapterReadyToRetry() = pendingPageList(PendingLoad.CALLER_CANCELLED)

    @Test(timeout = 40_000)
    fun releasingLastViewerCancelsSuspendedPageRequest() = pendingPageList(PendingLoad.SUSPENDED)

    @Test(timeout = 40_000)
    fun concurrentChapterLoadsShareOnePageListAndCacheItOnClose(): Unit = runBlocking {
        withFixture { f ->
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val requests = AtomicInteger()
            val source = object : NeutralHttpSource() {
                override suspend fun getPageList(chapter: SChapter): List<Page> {
                    val attempt = requests.incrementAndGet()
                    entered.complete(Unit)
                    release.await()
                    return listOf(Page(0, "page-$attempt"))
                }
            }
            val chapter = f.chapter(1).copy(url = "/concurrent/${UUID.randomUUID()}")
            val owner = ReaderChapter(chapter)
            val loader = ChapterLoader(f.context, f.manager(f.cache()), f.provider(), f.manga, source)
            val cache = Injekt.get<ChapterCache>()
            val key = DiskUtil.hashKeyForDisk("${chapter.mangaId}${chapter.url}")
            val disk = field(cache, "diskCache") as DiskLruCache
            check(disk.get(key)?.use { true } == null)
            // Keep a cleanup reference if a regression publishes the first loader early and overwrites it.
            var earlyOwner: PageLoader? = null
            owner.ref()
            try {
                val visibleUrl = try {
                    withContext(Dispatchers.IO) {
                        val first = async(start = CoroutineStart.UNDISPATCHED) { loader.loadChapter(owner) }
                        try {
                            withTimeout(10_000) { entered.await() }
                            earlyOwner = owner.pageLoader
                            val second = async(start = CoroutineStart.UNDISPATCHED) { loader.loadChapter(owner) }
                            release.complete(Unit)
                            first.await()
                            second.await()
                        } finally {
                            release.complete(Unit)
                        }
                    }
                    owner.pages?.single()?.url
                } finally {
                    owner.unref()
                    earlyOwner?.takeUnless { it.isRecycled }?.recycle()
                }
                val cached = withTimeout(5_000) {
                    while (disk.get(key)?.use { true } == null) delay(10)
                    cache.getPageListFromCache(chapter)
                }
                assertEquals("CONCURRENT_LOAD_FETCHES_ONE_LIST", 1, requests.get())
                assertEquals("page-1", visibleUrl)
                assertEquals("page-1", cached.single().url)
            } finally {
                disk.remove(key)
            }
        }
    }

    private enum class PendingLoad { CALLER_CANCELLED, LATE_RESULT, SUSPENDED }

    private fun pendingPageList(kind: PendingLoad): Unit = runBlocking {
        withFixture { f ->
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val ended = CompletableDeferred<Unit>()
            val source = object : NeutralHttpSource() {
                override suspend fun getPageList(chapter: SChapter): List<Page> {
                    entered.complete(Unit)
                    try {
                        if (kind == PendingLoad.LATE_RESULT) {
                            withContext(NonCancellable) { release.await() }
                        } else {
                            release.await()
                        }
                        return listOf(Page(0, "neutral"))
                    } finally {
                        ended.complete(Unit)
                    }
                }
            }
            val owner = ReaderChapter(f.chapter(1).copy(url = "/pending/${UUID.randomUUID()}"))
            val loader = ChapterLoader(f.context, f.manager(f.cache()), f.provider(), f.manga, source)
            owner.ref()
            var referenced = true
            try {
                coroutineScope {
                    val attempt = async { runCatching { loader.loadChapter(owner) } }
                    try {
                        withTimeout(10_000) { entered.await() }
                        if (kind == PendingLoad.CALLER_CANCELLED) {
                            attempt.cancelAndJoin()
                        } else {
                            owner.unref()
                            referenced = false
                            if (kind == PendingLoad.SUSPENDED) {
                                assertTrue(
                                    "LAST_REFERENCE_CANCELS_SUSPENDED_SOURCE",
                                    withTimeoutOrNull(3_000) { ended.await() } != null,
                                )
                            }
                            release.complete(Unit)
                            assertTrue("RETIRED_CHAPTER_REJECTS_LATE_LOAD", attempt.await().isFailure)
                        }
                        assertEquals("ABANDONED_LOAD_RETURNS_TO_WAIT", ReaderChapter.State.Wait, owner.state)
                        assertNull("ABANDONED_LOAD_RELEASES_OWNER", owner.pageLoader)
                    } finally {
                        release.complete(Unit)
                        attempt.cancelAndJoin()
                    }
                }
            } finally {
                if (referenced) owner.unref()
            }
        }
    }

    @Test(timeout = 40_000)
    fun downloadedArchivePreviewStaysBoundToItsReaderAndPage() = runBlocking<Unit> {
        withFixture { f ->
            val chapter = f.chapter(1)
            val saved = failureEncoded(Color.BLUE)
            val file = f.archiveFile(chapter)
            f.archive(chapter, mapOf("010.png" to f.png, "002.png" to f.png, ".yakuyomi/010.orig.png" to saved))
            val before = file.readBytes()
            val loader =
                DownloadPageLoader(ReaderChapter(chapter), f.manga, f.source, f.manager(f.cache()), f.provider())
            try {
                val pages = loader.getPages()
                assertEquals(2, pages.size)
                assertFalse(pages.first() is ArchivePageLoader.PageWithOriginal)
                val page = pages.last() as ArchivePageLoader.PageWithOriginal
                val open = requireNotNull(page.originalForPreview())
                open().use { held ->
                    val refreshed = loader.getPages().last() as ArchivePageLoader.PageWithOriginal
                    assertNull(page.originalForPreview())
                    assertTrue(runCatching { open().close() }.exceptionOrNull() is java.io.IOException)
                    assertArrayEquals(saved, held.readBytes())
                    assertArrayEquals(saved, requireNotNull(refreshed.originalForPreview())().use { it.readBytes() })
                }
                assertArrayEquals(before, file.readBytes())
            } finally {
                loader.recycle()
            }
        }
    }

    @Test(timeout = 40_000)
    fun archivePreviewRejectsDamagedAmbiguousAndUncommittedOriginals() = runBlocking<Unit> {
        withFixture { f ->
            val chapter = f.chapter(1)
            val original = failureEncoded(Color.GREEN)
            val pending = ".yakuyomi/capture-${sha("001.png".toByteArray())}-${"1".repeat(32)}.pending"
            val variants = listOf(
                mapOf(".yakuyomi/001.orig.png" to original.copyOf(original.size - 12)),
                mapOf(".yakuyomi/001.orig.png" to original, "001" to f.png),
                mapOf(".yakuyomi/001.orig.webp" to original, "001" to byteArrayOf(1), ".yakuyomi/001.orig" to f.png),
                mapOf(".yakuyomi/001.orig.png" to original, pending to byteArrayOf(1)),
            )
            for (extra in variants) {
                val file = f.archiveFile(chapter)
                f.archive(chapter, mapOf("001.png" to f.png) + extra)
                val before = file.readBytes()
                val loader =
                    DownloadPageLoader(ReaderChapter(chapter), f.manga, f.source, f.manager(f.cache()), f.provider())
                try {
                    val page = loader.getPages().last() as ArchivePageLoader.PageWithOriginal
                    if (pending in extra) {
                        val failure = runCatching { page.originalForPreview() }.exceptionOrNull()
                        assertTrue(failure is java.io.IOException)
                        assertEquals("Missing captured source authority", failure?.message)
                    } else {
                        assertNull(page.originalForPreview())
                    }
                    assertArrayEquals(f.png, requireNotNull(page.displayStream).invoke().use { it.readBytes() })
                    assertFalse(page.isOriginalPreview)
                    assertArrayEquals(before, file.readBytes())
                } finally {
                    loader.recycle()
                }
            }
        }
    }

    @Test(timeout = 40_000)
    fun repeatedArchivePageListsRetireEveryOwnedLoaderOnChapterClose(): Unit = runBlocking {
        withFixture { f ->
            val chapter = f.chapter(1)
            f.archive(chapter, mapOf("001.png" to f.png))
            val owner = ReaderChapter(chapter)
            val loader = DownloadPageLoader(owner, f.manga, f.source, f.manager(f.cache()), f.provider())
            val delegates = mutableSetOf<PageLoader>()
            owner.ref()
            owner.pageLoader = loader
            try {
                repeat(2) {
                    val page = loader.getPages().single()
                    delegates += field(loader, "archivePageLoader") as PageLoader
                    assertEquals(sha(f.png), requireNotNull(page.stream).invoke().use { sha(it.readBytes()) })
                }
                owner.unref()
                assertTrue(loader.isRecycled)
                assertTrue("ARCHIVE_EVERY_LIST_OWNER_RETIRED", delegates.all { it.isRecycled })
            } finally {
                if (!loader.isRecycled) owner.unref()
                delegates.filterNot { it.isRecycled }.forEach { it.recycle() }
            }
        }
    }

    @Test(timeout = 40_000)
    fun archivedChapterSwitchesToLoosePagesAndRetiresItsArchive(): Unit = runBlocking {
        withFixture { f ->
            val chapter = f.chapter(1)
            f.archive(chapter, mapOf("001.png" to f.png))
            val loader = DownloadPageLoader(
                ReaderChapter(chapter),
                f.manga,
                f.source,
                f.manager(f.cache()),
                f.provider(),
            )
            try {
                loader.getPages().single()
                val archive = field(loader, "archivePageLoader") as PageLoader
                assertTrue(loader.isArchive)
                val looseFile = File(f.directory(chapter), "001.avif").apply { writeBytes(f.avif) }
                val loose = loader.getPages().single()
                assertEquals(sha(f.avif), requireNotNull(loose.stream).invoke().use { sha(it.readBytes()) })
                assertTrue("ARCHIVE_RELEASED_ON_DIRECTORY_SWITCH", archive.isRecycled)
                assertFalse(loader.isArchive)
                assertTrue(loader.nightStreams?.chapterDir?.isDirectory == true)
                val controller = requireNotNull(loader.selectedTranslationController)
                loader.getPages()
                assertSame("LOOSE_REFRESH_KEEPS_CONTROLLER", controller, loader.selectedTranslationController)
                check(looseFile.delete())
                loader.getPages()
                assertTrue(loader.isArchive)
                assertNull(loader.selectedTranslationController)
                looseFile.writeBytes(f.avif)
                loader.getPages()
                assertSame("LOOSE_REENTRY_KEEPS_CONTROLLER", controller, loader.selectedTranslationController)
            } finally {
                loader.recycle()
            }
        }
    }

    @Test(timeout = 40_000)
    fun chapterRecycledDuringStorageLookupCannotInstallArchive(): Unit = runBlocking {
        withFixture { f ->
            val chapter = f.chapter(1)
            f.archive(chapter, mapOf("001.png" to f.png))
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            // The real provider requests the source's directory name while resolving the chapter.
            val source = object : Source by f.source {
                override fun toString(): String {
                    entered.countDown()
                    check(release.await(10, TimeUnit.SECONDS))
                    return f.source.toString()
                }
            }
            val loader = DownloadPageLoader(ReaderChapter(chapter), f.manga, source, f.manager(f.cache()), f.provider())
            try {
                val loading = async(Dispatchers.IO) { runCatching { loader.getPages() } }
                try {
                    assertTrue(entered.await(10, TimeUnit.SECONDS))
                    loader.recycle()
                } finally {
                    release.countDown()
                }
                val result = loading.await()
                assertTrue(
                    "ARCHIVE_LATE_LIST_AFTER_RECYCLE_REJECTED",
                    result.exceptionOrNull() is IllegalStateException,
                )
                assertFalse(loader.isArchive)
            } finally {
                if (!loader.isRecycled) loader.recycle()
                (field(loader, "archivePageLoader") as? PageLoader)?.takeUnless { it.isRecycled }?.recycle()
            }
        }
    }

    @Test(timeout = 40_000)
    fun readerFindsReadableLegacyDirectoryAndArchiveAfterMetadataOnlyPrimary(): Unit = runBlocking {
        withFixture { f ->
            val directoryChapter = f.chapter(1)
            val archiveChapter = f.chapter(2)
            File(f.directory(directoryChapter), ".thumbnail.png").writeBytes(f.png)
            f.archive(archiveChapter, mapOf("art/.thumbnails/preview.png" to f.png))
            val legacy = File(f.mangaDirectory(), directoryChapter.name).apply { check(mkdir()) }
            File(legacy, "001.png").writeBytes(f.png)
            f.archive(
                File(f.mangaDirectory(), f.archiveFile(archiveChapter).nameWithoutExtension + "_dl.cbz"),
                linkedMapOf("pages/001" to f.png, ".yakuyomi/001.orig.png" to f.png),
            )
            val before = f.storageSnapshot()
            val cache = f.cache()
            val manager = f.manager(cache)
            val directoryBytes = runCatching {
                val page = manager.buildPageList(f.source, f.manga, directoryChapter).single()
                requireNotNull(f.context.contentResolver.openInputStream(requireNotNull(page.uri))).use {
                    it.readBytes()
                }
            }.getOrNull()
            val loader = DownloadPageLoader(ReaderChapter(archiveChapter), f.manga, f.source, manager, f.provider())
            val archiveBytes = try {
                runCatching {
                    val page = loader.getPages().single()
                    requireNotNull(page.stream).invoke().use { it.readBytes() }
                }.getOrNull()
            } finally {
                loader.recycle()
            }
            f.assertStorageUnchanged(before)
            assertEquals(
                "DL_CONTENT_READER_ALIASES",
                listOf(sha(f.png), sha(f.png)),
                listOf(directoryBytes?.let(::sha), archiveBytes?.let(::sha)),
            )
            assertEquals("Local reader loading must invoke no source endpoint", 0, f.source.calls.get())
        }
    }

    @Test(timeout = 40_000)
    fun delayedInitRestoreNeverClobbersEarlierAddChapterMutation(): Unit = runBlocking {
        withFixture { f ->
            val ch1 = f.chapter(1)
            File(f.directory(ch1), "001.png").writeBytes(f.png)
            val seedCache = f.cache()
            seedCache.invalidateCache()
            withTimeout(10_000) {
                while (seedCache.getTotalDownloadCount() != 1 || seedCache.isInitializingState.value) {
                    delay(20)
                }
                while (!File(f.context.cacheDir, "dl_index_cache_v4").exists()) {
                    delay(25)
                }
            }

            val ch2 = f.chapter(2)
            val ch2Dir = f.directory(ch2)
            File(ch2Dir, "001.png").writeBytes(f.png)
            val mangaUni = checkNotNull(UniFile.fromFile(f.mangaDirectory()))
            val ch2Uni = checkNotNull(UniFile.fromFile(ch2Dir))
            val ch2Name = checkNotNull(ch2Uni.name)

            repeat(8) { attempt ->
                val cache = f.cache()
                cache.addChapter(ch2Name, mangaUni, f.manga, publishedChapter = ch2Uni)
                delay(50)
                assertTrue(
                    "ATTEMPT_${attempt}_CH2_MUST_SURVIVE_DELAYED_INIT",
                    cache.isChapterDownloaded(ch2.name, ch2.scanlator, ch2.url, f.manga.title, f.source.id, false),
                )
            }
        }
    }

    @Test(timeout = 30_000)
    fun concurrentMutationsDuringPausedRenewCacheDoNotBlockAndSurviveScanCommit(): Unit = runBlocking {
        repeat(5) { attempt ->
            withFixture { f ->
                val ch1 = f.chapter(1)
                val ch2 = f.chapter(2)
                val ch3 = f.chapter(3)
                val ch1Dir = f.directory(ch1)
                val ch2Dir = f.directory(ch2)
                val ch3Dir = f.directory(ch3)
                File(ch1Dir, "001.png").writeBytes(f.png)
                File(ch2Dir, "001.png").writeBytes(f.png)
                File(ch3Dir, "001.png").writeBytes(f.png)

                val ch1Name = checkNotNull(UniFile.fromFile(ch1Dir)?.name)
                val mangaUni = checkNotNull(UniFile.fromFile(f.mangaDirectory()))
                val ch2Uni = checkNotNull(UniFile.fromFile(ch2Dir))
                val ch2Name = checkNotNull(ch2Uni.name)

                val scanEnteredCh1 = java.util.concurrent.CountDownLatch(1)
                val allowScanProceed = java.util.concurrent.CountDownLatch(1)
                val gateUsed = java.util.concurrent.atomic.AtomicBoolean(false)
                val slowContent = object : DownloadedChapterContent(f.context) {
                    override fun hasReadablePage(chapter: UniFile): Boolean {
                        if (chapter.name == ch1Name && gateUsed.compareAndSet(false, true)) {
                            scanEnteredCh1.countDown()
                            check(
                                allowScanProceed.await(15, java.util.concurrent.TimeUnit.SECONDS),
                            ) { "Scan resume timed out" }
                        }
                        return super.hasReadablePage(chapter)
                    }
                }

                val cache = f.cache(chapterContent = slowContent)
                f.awaitConstructorJobs(cache, backgroundJobs = 3)
                cache.invalidateCache()
                assertTrue(
                    "ATTEMPT_${attempt}_SCAN_MUST_REACH_CH1",
                    scanEnteredCh1.await(10, java.util.concurrent.TimeUnit.SECONDS),
                )

                // Both mutations run while renewCache() is paused mid-scan and must not block on the scan.
                withTimeout(2_000) {
                    cache.addChapter(ch2Name, mangaUni, f.manga, publishedChapter = ch2Uni)
                    cache.removeChapter(ch3, f.manga)
                }
                assertTrue(
                    "ATTEMPT_${attempt}_CONCURRENT_ADD_VISIBLE_IMMEDIATELY",
                    cache.isChapterDownloaded(ch2.name, ch2.scanlator, ch2.url, f.manga.title, f.source.id, false),
                )

                allowScanProceed.countDown()
                f.awaitRenewalIfPresent(cache)

                assertTrue(
                    "ATTEMPT_${attempt}_CH1_DISCOVERED_BY_SCAN",
                    cache.isChapterDownloaded(ch1.name, ch1.scanlator, ch1.url, f.manga.title, f.source.id, false),
                )
                assertTrue(
                    "ATTEMPT_${attempt}_CH2_CONCURRENT_ADD_SURVIVED_COMMIT",
                    cache.isChapterDownloaded(ch2.name, ch2.scanlator, ch2.url, f.manga.title, f.source.id, false),
                )
                assertFalse(
                    "ATTEMPT_${attempt}_CH3_CONCURRENT_REMOVE_SURVIVED_COMMIT",
                    cache.isChapterDownloaded(ch3.name, ch3.scanlator, ch3.url, f.manga.title, f.source.id, false),
                )
            }
        }
    }

    private suspend fun withFixture(block: suspend (Fixture) -> Unit) {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        check(target.packageName == "app.yomitori.yakuyomi.audit") {
            "Download content tests require the isolated audit installation"
        }
        withTimeout(10_000) { Injekt.get<ExtensionManager>().isInitialized.first { it } }
        val fixture = Fixture(target)
        var failure: Throwable? = null
        try {
            block(fixture)
        } catch (error: Throwable) {
            failure = error
            throw error
        } finally {
            withContext(NonCancellable) {
                try {
                    fixture.close()
                } catch (cleanup: Throwable) {
                    if (failure == null) throw cleanup else failure.addSuppressed(cleanup)
                }
            }
        }
    }

    private class Fixture(private val target: Context) {
        private val prefix = "download-cache-content-${UUID.randomUUID()}"
        private val owned = File(target.cacheDir, prefix).apply { check(mkdir()) }
        private val privateCache = File(owned, "cache").apply { check(mkdir()) }
        val rootA = File(owned, "root-a").apply { check(mkdir()) }
        val rootB = File(owned, "root-b").apply { check(mkdir()) }
        private val preferenceNames = mutableSetOf<String>()
        val context = object : ContextWrapper(target) {
            override fun getCacheDir(): File = privateCache

            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
                val isolatedName = "$prefix-$name"
                synchronized(preferenceNames) { preferenceNames += isolatedName }
                return target.getSharedPreferences(isolatedName, mode)
            }
        }
        val source = NeutralHttpSource()
        val localSource by lazy {
            provider()
            val fileSystem = LocalSourceFileSystem(managers.getValue(rootA))
            LocalSource(context, fileSystem, LocalCoverManager(context, fileSystem))
        }
        private val sources = object : SourceManager {
            override val isInitialized = MutableStateFlow(true)
            override val sources = MutableStateFlow<List<Source>>(listOf(source))
            override fun get(sourceKey: Long): Source? = when (sourceKey) {
                LocalSource.ID -> localSource
                source.id -> source
                else -> null
            }
            override fun getOrStub(sourceKey: Long): Source = requireNotNull(get(sourceKey))
            override fun getAll(): List<Source> = listOf(source)
            override fun getOnlineSources(): List<HttpSource> = listOf(source)
            override fun getStubSources(): List<StubSource> = emptyList()
        }
        val manga = Manga.create().copy(
            id = 900_001,
            source = source.id,
            title = "Neutral download fixture",
            url = "/neutral",
        )
        val png = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888).let { bitmap ->
            try {
                bitmap.eraseColor(Color.WHITE)
                ByteArrayOutputStream().use { output ->
                    check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output))
                    output.toByteArray()
                }
            } finally {
                bitmap.recycle()
            }
        }
        val avif = InstrumentationRegistry.getInstrumentation().context.assets
            .open("translation-formats/white-32.avif").use { it.readBytes() }.also {
                check(it.size == 300 && sha(it) == "c03ca656b1ca74938cc7b270a34caa9e0147f2038ed1225464a4a2ed62c5594d")
            }
        private val managers = mutableMapOf<File, StorageManager>()
        private val providers = mutableMapOf<File, DownloadProvider>()
        private val scopeOwners = mutableListOf<Any>()

        fun chapter(number: Int): Chapter = Chapter.create().copy(
            id = 910_000L + number,
            mangaId = manga.id,
            name = "Chapter $number",
            url = "/neutral/chapter/$number",
            sourceOrder = number.toLong(),
        )

        fun provider(root: File = rootA): DownloadProvider = providers.getOrPut(root) {
            val folder = object : FolderProvider {
                override fun directory(): File = root
                override fun path(): String = Uri.fromFile(root).toString()
            }
            val storage = StorageManager(context, StoragePreferences(folder, InMemoryPreferenceStore()))
            managers[root] = storage
            scopeOwners += storage
            DownloadProvider(context, storage, LibraryPreferences(InMemoryPreferenceStore()))
        }

        fun mangaDirectory(): File = File(
            rootA,
            "downloads/${provider().getSourceDirName(source)}/${provider().getMangaDirName(manga.title)}",
        ).apply { check(isDirectory || mkdirs()) }

        fun directory(chapter: Chapter, suffix: String = ""): File = File(
            mangaDirectory(),
            provider().getChapterDirName(chapter.name, chapter.scanlator, chapter.url) + suffix,
        ).apply { check(isDirectory || mkdir()) }

        fun metadata(directory: File) {
            File(directory, ".nomedia").writeBytes(byteArrayOf())
            File(directory, "ComicInfo").writeBytes(METADATA)
        }

        fun archiveFile(chapter: Chapter): File = File(
            mangaDirectory(),
            provider().getChapterDirName(chapter.name, chapter.scanlator, chapter.url) + ".cbz",
        )

        fun archive(chapter: Chapter, entries: Map<String, ByteArray>) = archive(archiveFile(chapter), entries)

        fun archive(file: File, entries: Map<String, ByteArray>) {
            ZipOutputStream(file.outputStream()).use { zip ->
                entries.forEach { (name, bytes) ->
                    zip.putNextEntry(ZipEntry(name))
                    zip.write(bytes)
                    zip.closeEntry()
                }
            }
        }

        fun cache(
            root: File = rootA,
            chapterContent: DownloadedChapterContent = DownloadedChapterContent(context),
        ): DownloadCache {
            val provider = provider(root)
            return DownloadCache(
                context = context,
                provider = provider,
                sourceManager = sources,
                extensionManager = Injekt.get(),
                storageManager = managers.getValue(root),
                chapterContent = chapterContent,
            ).also {
                scopeOwners += it
            }
        }

        suspend fun downloader(cache: DownloadCache): Downloader = Downloader(
            context,
            provider(),
            cache,
            sourceManager = sources,
            downloadPreferences = DownloadPreferences(InMemoryPreferenceStore()),
        ).also {
            scopeOwners += it
            // Downloader restores its UUID-only store in a global Main launch; drain that initialization.
            InstrumentationRegistry.getInstrumentation().waitForIdleSync()
        }

        suspend fun manager(cache: DownloadCache): DownloadManager = DownloadManager(
            context,
            provider(),
            cache,
            sourceManager = sources,
            downloadPreferences = DownloadPreferences(InMemoryPreferenceStore()),
        ).also {
            scopeOwners += requireNotNull(field(it, "downloader"))
            InstrumentationRegistry.getInstrumentation().waitForIdleSync()
        }

        fun status(cache: DownloadCache, chapter: Chapter): List<Boolean> = listOf(true, false).map { skipCache ->
            cache.isChapterDownloaded(chapter.name, chapter.scanlator, chapter.url, manga.title, source.id, skipCache)
        }

        suspend fun renew(cache: DownloadCache) {
            cache.invalidateCache()
            val renewal = field(cache, "renewalJob") as? Job
            check(renewal != null) { "Public invalidation must launch a renewal" }
            withTimeout(10_000) { renewal.join() }
            check(!renewal.isCancelled) { "Fresh indexing must finish successfully" }
        }

        suspend fun awaitRenewalIfPresent(cache: DownloadCache) {
            (field(cache, "renewalJob") as? Job)?.let { withTimeout(10_000) { it.join() } }
        }

        suspend fun persist(cache: DownloadCache) {
            val writer = field(cache, "updateDiskCacheJob") as? Job
            check(writer != null) { "Fresh indexing must schedule the actual persisted index" }
            withTimeout(10_000) { writer.join() }
            check(!writer.isCancelled) { "The actual index writer must finish" }
            // The remaining children are the changes sharing, initialization state sharing, and storage listener.
            withTimeout(10_000) { while (activeChildren(cache) > 3) delay(10) }
        }

        fun indexFiles(): List<File> = privateCache.listFiles().orEmpty()
            .filter { it.name.startsWith("dl_index_cache_") }

        fun activeChildren(owner: Any): Int = scopeJob(owner).children.count { !it.isCompleted }

        suspend fun awaitConstructorJobs(cache: DownloadCache, backgroundJobs: Int) {
            // Observe finite restore work ending, rather than sleeping for an assumed I/O duration.
            withTimeout(10_000) { while (activeChildren(cache) > backgroundJobs) delay(10) }
        }

        suspend fun closeScope(owner: Any) {
            withTimeout(10_000) { scopeJob(owner).cancelAndJoin() }
        }

        fun storageSnapshot(): Map<String, String> = listOf(rootA, rootB).flatMap { root ->
            root.walkTopDown().filter { it.isFile }.map { file ->
                "${root.name}/${file.relativeTo(root).invariantSeparatorsPath}" to sha(file.readBytes())
            }.toList()
        }.toMap()

        fun assertStorageUnchanged(before: Map<String, String>) {
            assertEquals("DL_CONTENT_FILE_PRESERVATION", before, storageSnapshot())
        }

        suspend fun close() {
            scopeOwners.asReversed().forEach { closeScope(it) }
            assertEquals("DL_CONTENT_NO_SOURCE_CALLS", 0, source.calls.get())
            synchronized(preferenceNames) { preferenceNames.toList() }.forEach { name ->
                check(target.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit())
                check(target.deleteSharedPreferences(name))
            }
            val parent = target.cacheDir.canonicalFile
            val directory = owned.canonicalFile
            check(
                directory.parentFile == parent && directory.name == prefix &&
                    directory.name.startsWith("download-cache-content-"),
            )
            check(directory.deleteRecursively()) { "Cannot remove the owned download-content fixture" }
        }

        private fun scopeJob(owner: Any): Job = requireNotNull(
            (field(owner, "scope") as CoroutineScope).coroutineContext[Job],
        )
    }

    private open class NeutralHttpSource : HttpSource() {
        override val id = 9_000_001L
        override val name = "Neutral download fixture"
        override val lang = "all"
        override val baseUrl = "https://invalid.example"
        override val supportsLatest = false
        val calls = AtomicInteger()

        private fun unexpectedCall(): Nothing {
            calls.incrementAndGet()
            error("Download-content fixture must never access a source endpoint")
        }

        override suspend fun getPopularManga(page: Int): MangasPage = unexpectedCall()
        override suspend fun getLatestUpdates(page: Int): MangasPage = unexpectedCall()
        override suspend fun getSearchManga(page: Int, query: String, filters: FilterList): MangasPage =
            unexpectedCall()
        override suspend fun getMangaUpdate(
            manga: SManga,
            chapters: List<SChapter>,
            fetchDetails: Boolean,
            fetchChapters: Boolean,
        ): SMangaUpdate = unexpectedCall()
        override suspend fun getPageList(chapter: SChapter): List<Page> = unexpectedCall()
    }

    companion object {
        private val METADATA =
            "<?xml version=\"1.0\"?><ComicInfo><Title>Neutral fixture</Title></ComicInfo>".toByteArray()

        private fun field(owner: Any, name: String): Any? = owner.javaClass.getDeclaredField(name).apply {
            isAccessible = true
        }.get(owner)

        private fun sha(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
            .digest(bytes).joinToString("") { "%02x".format(it) }
    }
}
