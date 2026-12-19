package eu.kanade.tachiyomi.data.translation

import android.content.Context
import android.content.res.Resources
import eu.kanade.tachiyomi.data.translation.TranslationEngineConfig.ModelGroup
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import li.joye.yakuyomi.engine.ModelProgress
import li.joye.yakuyomi.engine.RemoteModel
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class ModelDownloadManagerNightReleaseTest {

    @TempDir
    lateinit var tempDir: Path

    private fun testContext(root: File): Context {
        val resources = mockk<Resources>(relaxed = true)
        every { resources.getString(any()) } returns "msg"
        every { resources.getString(any(), *anyVararg()) } returns "msg"
        val context = mockk<Context>(relaxed = true)
        every { context.filesDir } returns root
        every { context.resources } returns resources
        every { context.getString(any()) } returns "msg"
        every { context.getString(any(), *anyVararg()) } returns "msg"
        return context
    }

    @Test
    fun `NIGHT batch publishing shared detector releases warm translation engine on success`() {
        runBlocking {
            val releases = AtomicInteger(0)
            val detector = RemoteModel(
                role = "detector",
                name = "dbnet_v2.ncnn.bin",
                url = "https://models.invalid/dbnet_v2.ncnn.bin",
                size = 10L,
                sha256 = "a".repeat(64),
            )
            val charseg = RemoteModel(
                role = "charseg",
                name = "manga_seg.ncnn.bin",
                url = "https://models.invalid/manga_seg.ncnn.bin",
                size = 10L,
                sha256 = "b".repeat(64),
            )
            val manager = ModelDownloadManager(
                context = testContext(tempDir.toFile()),
                fetchManifest = { listOf(detector, charseg) },
                ensureModels = { models, _, onPublished, _ ->
                    models.forEach(onPublished)
                },
                releaseEngine = { releases.incrementAndGet() },
            )

            manager.download(ModelGroup.NIGHT)
            val terminal = withTimeout(5_000L) {
                manager.state.first { it is ModelDownloadManager.State.Done || it is ModelDownloadManager.State.Error }
            }

            terminal shouldBe ModelDownloadManager.State.Done(ModelGroup.NIGHT)
            releases.get() shouldBe 1
        }
    }

    @Test
    fun `NIGHT batch updating only charseg without touching detector does not release translation engine`() {
        runBlocking {
            val releases = AtomicInteger(0)
            val charseg = RemoteModel(
                role = "charseg",
                name = "manga_seg.ncnn.bin",
                url = "https://models.invalid/manga_seg.ncnn.bin",
                size = 10L,
                sha256 = "b".repeat(64),
            )
            val manager = ModelDownloadManager(
                context = testContext(tempDir.toFile()),
                fetchManifest = { listOf(charseg) },
                ensureModels = { models, _, onPublished, _ ->
                    models.forEach(onPublished)
                },
                releaseEngine = { releases.incrementAndGet() },
            )

            manager.download(ModelGroup.NIGHT)
            val terminal = withTimeout(5_000L) {
                manager.state.first { it is ModelDownloadManager.State.Done || it is ModelDownloadManager.State.Error }
            }

            terminal shouldBe ModelDownloadManager.State.Done(ModelGroup.NIGHT)
            releases.get() shouldBe 0
        }
    }

    @Test
    fun `NIGHT batch pruning retired shared detector file releases warm translation engine`() {
        runBlocking {
            val root = tempDir.toFile()
            val modelsDir = File(root, "models").apply { mkdirs() }
            val retiredDetector = File(modelsDir, "dbnet_old.ncnn.bin").apply { writeBytes(byteArrayOf(1, 2, 3)) }
            val releases = AtomicInteger(0)
            val currentDetector = RemoteModel(
                role = "detector",
                name = "dbnet_new.ncnn.bin",
                url = "https://models.invalid/dbnet_new.ncnn.bin",
                size = 10L,
                sha256 = "c".repeat(64),
            )
            val manager = ModelDownloadManager(
                context = testContext(root),
                fetchManifest = { listOf(currentDetector) },
                ensureModels = { _, _, _, _ -> },
                releaseEngine = { releases.incrementAndGet() },
            )

            manager.download(ModelGroup.NIGHT)
            val terminal = withTimeout(5_000L) {
                manager.state.first { it is ModelDownloadManager.State.Done || it is ModelDownloadManager.State.Error }
            }

            terminal shouldBe ModelDownloadManager.State.Done(ModelGroup.NIGHT)
            retiredDetector.exists() shouldBe false
            releases.get() shouldBe 1
        }
    }

    @Test
    fun `fatal Error propagates instead of becoming State Error and resets Running state`() {
        runBlocking {
            val allowFailure = CountDownLatch(1)
            val published = CountDownLatch(1)
            val propagated = CompletableDeferred<Throwable>()
            val expectedError = AssertionError("fatal-download-error")
            val charseg = RemoteModel(
                role = "charseg",
                name = "manga_seg.ncnn.bin",
                url = "https://models.invalid/manga_seg.ncnn.bin",
                size = 10L,
                sha256 = "b".repeat(64),
            )
            val manager = ModelDownloadManager(
                context = testContext(tempDir.toFile()),
                fetchManifest = { listOf(charseg) },
                ensureModels = { models, _, onPublished, _ ->
                    onPublished(models.single())
                    published.countDown()
                    allowFailure.await(5, TimeUnit.SECONDS) shouldBe true
                    throw expectedError
                },
                releaseEngine = {},
                coroutineContext = Dispatchers.IO + CoroutineExceptionHandler { _, throwable ->
                    propagated.complete(throwable)
                },
            )

            manager.download(ModelGroup.NIGHT)
            withTimeout(5_000L) {
                manager.state.first { it is ModelDownloadManager.State.Running }
            }
            published.await(5, TimeUnit.SECONDS) shouldBe true
            allowFailure.countDown()

            val captured = withTimeout(5_000L) { propagated.await() }
            captured shouldBe expectedError
            val terminal = withTimeout(5_000L) {
                manager.state.first { it !is ModelDownloadManager.State.Running }
            }
            terminal shouldBe ModelDownloadManager.State.Idle
            manager.filesRevision.value shouldBe 1
        }
    }

    @Test
    fun `Verifying phase reports monotonically increasing percentage using completed plus verified bytes`() {
        runBlocking {
            val m1 = RemoteModel(
                role = "detector",
                name = "manga_det_v03.ncnn.bin",
                url = "https://models.invalid/m1",
                size = 50L,
                sha256 = "a".repeat(64),
            )
            val m2 = RemoteModel(
                role = "inpainter",
                name = "aot_1024.ncnn.bin",
                url = "https://models.invalid/m2",
                size = 50L,
                sha256 = "b".repeat(64),
            )
            val v1Verifying = CompletableDeferred<Unit>()
            val allowV1Publish = CompletableDeferred<Unit>()
            val v2Verifying = CompletableDeferred<Unit>()
            val allowV2Publish = CompletableDeferred<Unit>()
            val manager = ModelDownloadManager(
                context = testContext(tempDir.toFile()),
                fetchManifest = { listOf(m1, m2) },
                ensureModels = { models, _, onPublished, onProgress ->
                    onProgress(ModelProgress.Downloading(models[0].role, models[0].name, 50L, 50L))
                    onProgress(ModelProgress.Verifying(models[0].role, models[0].name))
                    v1Verifying.complete(Unit)
                    allowV1Publish.await()
                    onPublished(models[0])
                    onProgress(ModelProgress.Done(models[0].role, models[0].name))
                    onProgress(ModelProgress.Downloading(models[1].role, models[1].name, 50L, 50L))
                    onProgress(ModelProgress.Verifying(models[1].role, models[1].name))
                    v2Verifying.complete(Unit)
                    allowV2Publish.await()
                    onPublished(models[1])
                    onProgress(ModelProgress.Done(models[1].role, models[1].name))
                },
                releaseEngine = {},
            )

            manager.download(ModelGroup.TRANSLATION)
            withTimeout(5_000L) { v1Verifying.await() }
            withTimeout(5_000L) {
                manager.state.first { it is ModelDownloadManager.State.Running && it.percent == 50 }
            }
            allowV1Publish.complete(Unit)

            withTimeout(5_000L) { v2Verifying.await() }
            withTimeout(5_000L) {
                manager.state.first { it is ModelDownloadManager.State.Running && it.percent == 100 }
            }
            allowV2Publish.complete(Unit)

            withTimeout(5_000L) {
                manager.state.first { it is ModelDownloadManager.State.Done || it is ModelDownloadManager.State.Error }
            } shouldBe ModelDownloadManager.State.Done(ModelGroup.TRANSLATION)
        }
    }

    @Test
    fun `TRANSLATION download schedules optional ngram file after required models`() {
        runBlocking {
            val ngram = RemoteModel(
                role = "ocr",
                name = "manga_ngram_v03.bin",
                url = "https://models.invalid/manga_ngram_v03.bin",
                size = 10L,
                sha256 = "c".repeat(64),
            )
            val detector = RemoteModel(
                role = "detector",
                name = "manga_det_v03.ncnn.bin",
                url = "https://models.invalid/manga_det_v03.ncnn.bin",
                size = 10L,
                sha256 = "a".repeat(64),
            )
            val ocr = RemoteModel(
                role = "ocr",
                name = "manga_rec_v03.ncnn.bin",
                url = "https://models.invalid/manga_rec_v03.ncnn.bin",
                size = 10L,
                sha256 = "b".repeat(64),
            )
            var passedOrder: List<String> = emptyList()
            val manager = ModelDownloadManager(
                context = testContext(tempDir.toFile()),
                fetchManifest = { listOf(ngram, detector, ocr) },
                ensureModels = { models, _, onPublished, _ ->
                    passedOrder = models.map { it.name }
                    models.forEach(onPublished)
                },
                releaseEngine = {},
            )

            manager.download(ModelGroup.TRANSLATION)
            val terminal = withTimeout(5_000L) {
                manager.state.first { it is ModelDownloadManager.State.Done || it is ModelDownloadManager.State.Error }
            }

            terminal shouldBe ModelDownloadManager.State.Done(ModelGroup.TRANSLATION)
            passedOrder shouldBe listOf("manga_det_v03.ncnn.bin", "manga_rec_v03.ncnn.bin", "manga_ngram_v03.bin")
        }
    }
}
