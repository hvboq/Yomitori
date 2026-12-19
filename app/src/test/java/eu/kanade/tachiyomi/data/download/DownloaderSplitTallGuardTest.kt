package eu.kanade.tachiyomi.data.download

import android.content.Context
import android.text.TextUtils
import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.data.cache.ChapterCache
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.core.common.util.system.ImageUtil
import tachiyomi.domain.download.service.DownloadPreferences
import tachiyomi.domain.source.service.SourceManager
import java.io.File

@OptIn(ExperimentalCoroutinesApi::class)
class DownloaderSplitTallGuardTest {

    @BeforeEach
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @AfterEach
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `splitTallImageIfNeeded returns original when split returns true without split artifacts`(
        @TempDir tempDir: File,
    ): Unit = runBlocking {
        val dir = UniFile.fromFile(tempDir)!!
        val original = File(tempDir, "001.jpg").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val imageUni = UniFile.fromFile(original)!!
        val downloader = newDownloader(splitEnabled = true)

        mockkObject(ImageUtil)
        try {
            coEvery {
                ImageUtil.splitTallImage(dir, imageUni, "001", null)
            } returns true

            downloader.splitTallImageIfNeeded(dir, "001", imageUni, null).name shouldBe "001.jpg"
        } finally {
            unmockkObject(ImageUtil)
        }
    }

    @Test
    fun `splitTallImageIfNeeded throws when original remains with split parts or work file`(
        @TempDir tempDir: File,
    ): Unit = runBlocking {
        val partDir = File(tempDir, "with-part").apply { mkdirs() }
        val partUniDir = UniFile.fromFile(partDir)!!
        val partOriginal = File(partDir, "001.jpg").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val partOriginalUni = UniFile.fromFile(partOriginal)!!
        val downloader = newDownloader(splitEnabled = true)

        mockkObject(ImageUtil)
        try {
            coEvery {
                ImageUtil.splitTallImage(partUniDir, partOriginalUni, "001", null)
            } coAnswers {
                File(partDir, "001__001.jpg").writeBytes(byteArrayOf(4, 5, 6))
                true
            }

            val partError = shouldThrow<InvalidDownloadResponse> {
                downloader.splitTallImageIfNeeded(partUniDir, "001", partOriginalUni, null)
            }
            partError.message.orEmpty() shouldContain "left original file intact"

            val workDir = File(tempDir, "with-work").apply { mkdirs() }
            val workUniDir = UniFile.fromFile(workDir)!!
            val workOriginal = File(workDir, "001.jpg").apply { writeBytes(byteArrayOf(1, 2, 3)) }
            val workOriginalUni = UniFile.fromFile(workOriginal)!!

            coEvery {
                ImageUtil.splitTallImage(workUniDir, workOriginalUni, "001", null)
            } coAnswers {
                File(
                    workDir,
                    ".yomitori-split-work-001-00000000-0000-0000-0000-000000000001.tmp",
                ).writeBytes(byteArrayOf(7, 8, 9))
                true
            }

            val workError = shouldThrow<InvalidDownloadResponse> {
                downloader.splitTallImageIfNeeded(workUniDir, "001", workOriginalUni, null)
            }
            workError.message.orEmpty() shouldContain "left original file intact"
        } finally {
            unmockkObject(ImageUtil)
        }
    }

    @Test
    fun `splitTallImageIfNeeded returns part1 on split or original when split returns false`(
        @TempDir tempDir: File,
    ): Unit = runBlocking {
        val dir = UniFile.fromFile(tempDir)!!
        val original = File(tempDir, "001.jpg").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val imageUni = UniFile.fromFile(original)!!
        val part1 = File(tempDir, "001__001.jpg")
        val downloader = newDownloader(splitEnabled = true)

        mockkObject(ImageUtil)
        mockkStatic(TextUtils::class)
        try {
            every { TextUtils.isEmpty(any()) } answers { (args[0] as? CharSequence).isNullOrEmpty() }
            coEvery {
                ImageUtil.splitTallImage(dir, imageUni, "001", null)
            } returns false

            downloader.splitTallImageIfNeeded(dir, "001", imageUni, null).name shouldBe "001.jpg"

            coEvery {
                ImageUtil.splitTallImage(dir, imageUni, "001", null)
            } coAnswers {
                original.delete()
                part1.writeBytes(byteArrayOf(4, 5, 6))
                true
            }

            downloader.splitTallImageIfNeeded(dir, "001", imageUni, null).name shouldBe "001__001.jpg"
        } finally {
            unmockkStatic(TextUtils::class)
            unmockkObject(ImageUtil)
        }
    }

    private fun newDownloader(splitEnabled: Boolean): Downloader {
        val prefs = DownloadPreferences(InMemoryPreferenceStore()).apply {
            splitTallImages.set(splitEnabled)
        }
        val store = mockk<DownloadStore>(relaxed = true) {
            every { restore() } returns emptyList()
        }
        val sourceManager = mockk<SourceManager>(relaxed = true) {
            every { isInitialized } returns MutableStateFlow(true)
        }
        return Downloader(
            context = mockk<Context>(relaxed = true),
            provider = mockk<DownloadProvider>(relaxed = true),
            cache = mockk<DownloadCache>(relaxed = true),
            sourceManager = sourceManager,
            chapterCache = mockk<ChapterCache>(relaxed = true),
            downloadPreferences = prefs,
            xml = mockk(relaxed = true),
            getCategories = mockk(relaxed = true),
            getTracks = mockk(relaxed = true),
            store = store,
            notifierFactory = { mockk(relaxed = true) },
            stopDownloadJob = {},
        )
    }
}
