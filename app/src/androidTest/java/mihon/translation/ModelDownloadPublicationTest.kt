package mihon.translation

import android.content.Context
import android.content.ContextWrapper
import android.os.Process
import android.system.Os
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import eu.kanade.tachiyomi.data.translation.ModelDownloadManager
import eu.kanade.tachiyomi.data.translation.TranslationEngineConfig
import eu.kanade.tachiyomi.data.translation.TranslationEngineConfig.ModelGroup
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import li.joye.yakuyomi.engine.ModelDownloader
import li.joye.yakuyomi.engine.RemoteModel
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.buffer
import okio.source
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/** Real manager and downloader with synthetic files and intercepted HTTP responses. */
@RunWith(AndroidJUnit4::class)
class ModelDownloadPublicationTest {
    @Test(timeout = 30_000)
    fun firstFilePublishedThenSecondFailsAndCachedRetryReleasesOnce() = runBlocking {
        withFixture { fixture ->
            val first = fixture.file(0)
            val second = fixture.file(1)
            val old = byteArrayOf(8, 8)
            first.writeBytes(old)
            second.writeBytes(fixture.contents[1])
            assertEquals(Process.myUid(), Os.stat(second.absolutePath).st_uid)
            assertTrue("Test must run as an app UID", Process.myUid() != 0)
            Os.chmod(second.absolutePath, 0)
            val failure = try {
                assertEquals(
                    "Second model must have no permission bits",
                    0,
                    Os.stat(second.absolutePath).st_mode and 0x1ff,
                )
                assertTrue(runCatching { second.inputStream().use { it.read() } }.exceptionOrNull() is IOException)
                fixture.download()
            } finally {
                Os.chmod(second.absolutePath, 0x180)
            }

            assertTrue(failure is ModelDownloadManager.State.Error)
            assertArrayEquals(fixture.contents[0], first.readBytes())
            assertArrayEquals(fixture.contents[1], second.readBytes())
            assertEquals("Published file must be visible at failure", 1, fixture.manager.filesRevision.value)
            assertEquals("A failed batch must keep the warm engine", 0, fixture.releases.get())
            assertEquals(1, fixture.publications.get())

            val success = fixture.download()

            assertTrue(success is ModelDownloadManager.State.Done)
            assertEquals("Cached retry must not publish another file", 1, fixture.publications.get())
            assertEquals("Cached retry must not change the files revision", 1, fixture.manager.filesRevision.value)
            assertEquals("Successful translation batch must release once", 1, fixture.releases.get())
            assertEquals("Both files must be cached on retry", 1, fixture.requests.get())
            assertArrayEquals(fixture.contents[0], first.readBytes())
            assertArrayEquals(fixture.contents[1], second.readBytes())
        }
    }

    @Test(timeout = 30_000)
    fun failedVerificationWithoutPublicationLeavesRevisionAndEngineUnchanged() = runBlocking {
        withFixture { fixture ->
            val first = fixture.file(0)
            val old = byteArrayOf(9, 9)
            first.writeBytes(old)
            fixture.corruptFirstResponse = true

            val failure = fixture.download()

            assertTrue(failure is ModelDownloadManager.State.Error)
            assertArrayEquals(old, first.readBytes())
            assertFalse(fixture.file(1).exists())
            assertEquals(
                "Checksum failure must clean its staging file",
                setOf(first.name),
                fixture.modelsDir.list()!!.toSet(),
            )
            assertEquals("Verification alone must not mark a publication", 0, fixture.manager.filesRevision.value)
            assertEquals(0, fixture.publications.get())
            assertEquals(0, fixture.releases.get())

            fixture.corruptFirstResponse = false
            val success = fixture.download()

            assertTrue(success is ModelDownloadManager.State.Done)
            assertTrue("Successful replacements must advance the revision", fixture.manager.filesRevision.value > 0)
            assertEquals(2, fixture.publications.get())
            assertEquals(1, fixture.releases.get())
            fixture.contents.forEachIndexed { index, bytes ->
                assertArrayEquals(bytes, fixture.file(index).readBytes())
            }
        }
    }

    @Test(timeout = 30_000)
    fun pruningOldTranslationFileAdvancesRevisionBeforeSuccess() = runBlocking {
        withFixture { fixture ->
            fixture.contents.forEachIndexed { index, bytes -> fixture.file(index).writeBytes(bytes) }
            val retired = File(fixture.modelsDir, "aot-retired.param").apply { writeBytes(byteArrayOf(42)) }

            val success = fixture.download()

            assertTrue(success is ModelDownloadManager.State.Done)
            assertFalse(retired.exists())
            assertEquals(0, fixture.publications.get())
            assertTrue("Deleting the obsolete file must advance the revision", fixture.manager.filesRevision.value > 0)
            assertEquals(1, fixture.releases.get())
        }
    }

    @Test(timeout = 30_000)
    fun nightDetectorPublicationReleasesTranslationEngineWhileCharsegOnlyDoesNot() = runBlocking {
        withFixture(listOf("detector", "ocr", "charseg")) { fixture ->
            fixture.file(0).writeBytes(byteArrayOf(9))
            fixture.file(1).writeBytes(fixture.contents[1])
            fixture.file(2).writeBytes(fixture.contents[2])

            assertTrue(fixture.download(ModelGroup.NIGHT) is ModelDownloadManager.State.Done)
            assertArrayEquals(fixture.contents[0], fixture.file(0).readBytes())
            assertEquals(1, fixture.publications.get())
            val nightRevision = fixture.manager.filesRevision.value
            assertTrue(nightRevision > 0)
            assertEquals(
                "Night detector publication must release stale translation engine immediately",
                1,
                fixture.releases.get(),
            )

            assertTrue(fixture.download(ModelGroup.TRANSLATION) is ModelDownloadManager.State.Done)
            assertEquals(
                "Cached translation batch must not release again after night detector release",
                1,
                fixture.releases.get(),
            )
            assertEquals(1, fixture.publications.get())
            assertEquals(nightRevision, fixture.manager.filesRevision.value)
            assertEquals(1, fixture.requests.get())

            assertTrue(fixture.download(ModelGroup.TRANSLATION) is ModelDownloadManager.State.Done)
            assertEquals("Repeated cached translation must not release again", 1, fixture.releases.get())
            assertEquals(nightRevision, fixture.manager.filesRevision.value)

            fixture.file(2).writeBytes(byteArrayOf(9))
            assertTrue(fixture.download(ModelGroup.NIGHT) is ModelDownloadManager.State.Done)
            assertArrayEquals(fixture.contents[2], fixture.file(2).readBytes())
            assertTrue(fixture.manager.filesRevision.value > nightRevision)
            assertEquals(2, fixture.publications.get())
            assertEquals(2, fixture.requests.get())
            assertEquals("Night-only charseg publication must not release translation", 1, fixture.releases.get())
            assertTrue(fixture.download(ModelGroup.TRANSLATION) is ModelDownloadManager.State.Done)
            assertEquals("Night-only charseg must not leave translation dirty", 1, fixture.releases.get())
        }
    }

    @Test(timeout = 30_000)
    fun failedDetectorBinUpdateDoesNotExposeMismatchedPairToColdResolver() = runBlocking {
        withFixture(detectorRoles, detectorNames) { fixture ->
            fixture.installOldDetector()
            fixture.failSecondResponse = true
            assertTrue(fixture.download() is ModelDownloadManager.State.Error)
            assertEquals(2, fixture.requests.get())
            fixture.assertDetector(oldParam, oldBin)
            assertEquals(0, fixture.publications.get())
            assertEquals(0, fixture.manager.filesRevision.value)
            assertEquals(0, fixture.releases.get())

            fixture.failSecondResponse = false
            assertTrue(fixture.download() is ModelDownloadManager.State.Done)
            fixture.assertDetector(fixture.contents[0], fixture.contents[1])
            assertEquals(2, fixture.publications.get())
            assertEquals(1, fixture.releases.get())
        }
    }

    @Test(timeout = 30_000)
    fun deletingAfterFailedOcrUpdateDiscardsTheVerifiedTransfer() = runBlocking {
        withFixture(listOf("ocr", "ocr"), listOf("ocr_fixture.ncnn.param", "ocr_fixture.ncnn.bin")) { fixture ->
            fixture.file(0).writeBytes(oldParam)
            fixture.file(1).writeBytes(oldBin)
            val nightModel = File(fixture.modelsDir, "manga_seg-night.bin").apply { writeBytes(byteArrayOf(42)) }
            fixture.failSecondResponse = true
            assertTrue(fixture.download() is ModelDownloadManager.State.Error)
            assertEquals(2, fixture.requests.get())
            assertEquals(2, fixture.manager.delete(ModelGroup.TRANSLATION))
            assertFalse(fixture.file(0).exists())
            assertFalse(fixture.file(1).exists())
            assertArrayEquals(byteArrayOf(42), nightModel.readBytes())

            fixture.failSecondResponse = false
            assertTrue(fixture.download() is ModelDownloadManager.State.Done)
            assertEquals("Deleting the group must discard its reusable downloads", 4, fixture.requests.get())
            assertArrayEquals(byteArrayOf(42), nightModel.readBytes())
        }
    }

    private suspend fun withFixture(
        roles: List<String> = listOf("ocr", "ocr"),
        names: List<String>? = null,
        block: suspend (Fixture) -> Unit,
    ) {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        check(target.packageName == "app.yomitori.yakuyomi.audit") { "ISOLATED_AUDIT_REQUIRED" }
        val root = File(target.cacheDir.canonicalFile, "model-publication-${UUID.randomUUID()}")
        check(root.mkdir() && root.canonicalFile.parentFile == target.cacheDir.canonicalFile)
        var fixture: Fixture? = null
        try {
            val initialized = Fixture(target, root, roles, names)
            fixture = initialized
            block(initialized)
        } finally {
            try {
                fixture?.close()
            } finally {
                check(root.canonicalFile.parentFile == target.cacheDir.canonicalFile)
                check(root.deleteRecursively() && !root.exists())
            }
        }
    }

    internal class Fixture(
        target: Context,
        root: File,
        roles: List<String> = listOf("ocr", "ocr"),
        names: List<String>? = null,
        reopen: Boolean = false,
        private val onBinRequest: () -> Unit = {},
        private val onBinPublished: () -> Unit = {},
        private val sourceFiles: List<File>? = null,
    ) {
        init {
            require(names == null || names.size == roles.size)
            require(sourceFiles == null || sourceFiles.size == roles.size)
        }

        val context: Context = object : ContextWrapper(target) {
            override fun getFilesDir(): File = root
            override fun getSystemService(name: String): Any? =
                if (name == Context.NOTIFICATION_SERVICE) null else super.getSystemService(name)
        }
        val modelsDir = File(root, "models").apply {
            check(canonicalFile.parentFile == root.canonicalFile && canonicalFile.name == name)
            check(if (reopen) isDirectory else mkdir())
        }
        val contents = listOf(byteArrayOf(1, 2, 3), byteArrayOf(4, 5, 6, 7), byteArrayOf(10, 11)).take(roles.size)
        private val models = roles.indices.map { index ->
            val name = names?.get(index) ?: when (roles[index]) {
                "layout" -> "koharu_rfdetr-fixture-$index.bin"
                "detector" -> "manga_det-fixture-$index.bin"
                "mask" -> "mask_unet-fixture-$index.bin"
                "inpainter" -> "aot_1024-fixture-$index.bin"
                "charseg" -> "manga_seg-fixture-$index.bin"
                else -> "manga_rec-fixture-$index.bin"
            }
            val source = sourceFiles?.get(index)
            val size = source?.length() ?: contents[index].size.toLong()
            val checksum = source?.let(ModelDownloader::sha256) ?: sha(contents[index])
            RemoteModel(roles[index], name, "https://fixture.invalid/$index", size, checksum)
        }
        val publications = AtomicInteger()
        val releases = AtomicInteger()
        val requests = AtomicInteger()

        @Volatile var corruptFirstResponse = false

        @Volatile var failSecondResponse = false
        private val client = OkHttpClient.Builder().addInterceptor { chain ->
            requests.incrementAndGet()
            val index = chain.request().url.encodedPathSegments.last().toInt()
            if (index == 1) onBinRequest()
            if (index == 1 && failSecondResponse) {
                return@addInterceptor Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                    .code(503).message("Service Unavailable").body(ByteArray(0).toResponseBody()).build()
            }
            val source = sourceFiles?.get(index)
            val body = if (source != null) {
                source.source().buffer().asResponseBody(contentLength = source.length())
            } else {
                val bytes = if (index == 0 && corruptFirstResponse) {
                    ByteArray(contents[index].size) { 7 }
                } else {
                    contents[index]
                }
                bytes.toResponseBody()
            }
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK").body(body).build()
        }.build()
        val manager = ModelDownloadManager(
            context = context,
            fetchManifest = { models },
            ensureModels = { requested, dir, onPublished, onProgress ->
                check(dir.canonicalFile == modelsDir.canonicalFile && requested.all { it in models })
                @Suppress("INVISIBLE_MEMBER", "INVISIBLE_REFERENCE")
                ModelDownloader.ensure(requested, dir, client, { model ->
                    publications.incrementAndGet()
                    onPublished(model)
                    if (model == models.getOrNull(1)) onBinPublished()
                }, onProgress)
                Unit
            },
            releaseEngine = { releases.incrementAndGet() },
        )

        fun file(index: Int) = File(modelsDir, models[index].name)

        fun expectedSha256(index: Int): String = models[index].sha256

        fun installOldDetector() {
            file(0).writeBytes(oldParam)
            file(1).writeBytes(oldBin)
            assertDetector(oldParam, oldBin)
        }

        fun assertDetector(param: ByteArray, bin: ByteArray) {
            val path = checkNotNull(TranslationEngineConfig.resolveDetectorModel(context))
            assertEquals(file(0).canonicalFile, File(path).canonicalFile)
            assertEquals(file(1).canonicalFile, File(path.removeSuffix(".param") + ".bin").canonicalFile)
            assertArrayEquals("Selected detector .param", param, file(0).readBytes())
            assertArrayEquals("Selected detector .bin", bin, file(1).readBytes())
        }

        suspend fun download(
            group: ModelGroup = ModelGroup.TRANSLATION,
            timeoutMs: Long = 10_000,
        ): ModelDownloadManager.State {
            manager.download(group)
            return withTimeout(timeoutMs) {
                manager.state.first { it is ModelDownloadManager.State.Done || it is ModelDownloadManager.State.Error }
            }
        }

        fun close() {
            val scope = ModelDownloadManager::class.java.getDeclaredField("scope")
                .apply { isAccessible = true }.get(manager) as CoroutineScope
            runBlocking { withTimeout(10_000) { checkNotNull(scope.coroutineContext[Job]).cancelAndJoin() } }
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
        }
    }

    internal companion object {
        val detectorRoles = listOf("detector", "detector")
        val detectorNames = listOf("manga_det-fixture.ncnn.param", "manga_det-fixture.ncnn.bin")
        val oldParam = byteArrayOf(21, 22, 23, 24)
        val oldBin = byteArrayOf(31, 32, 33)

        private fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }
    }
}
