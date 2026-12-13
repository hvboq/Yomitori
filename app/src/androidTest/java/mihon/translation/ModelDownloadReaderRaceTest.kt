package mihon.translation

import android.graphics.Bitmap
import android.graphics.Color
import android.os.Bundle
import android.os.Process
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import eu.kanade.tachiyomi.data.translation.ModelDownloadManager
import eu.kanade.tachiyomi.data.translation.TranslationEngineConfig
import eu.kanade.tachiyomi.data.translation.TranslationEngineConfig.ModelGroup
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import li.joye.yakuyomi.engine.Detector
import li.joye.yakuyomi.engine.ModelDownloader
import mihon.translation.ModelDownloadPublicationTest.Companion.detectorNames
import mihon.translation.ModelDownloadPublicationTest.Companion.detectorRoles
import mihon.translation.ModelDownloadPublicationTest.Fixture
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** A33 isolated audit race: concurrent publication vs pre-resolved Detector load and resolver. */
@RunWith(AndroidJUnit4::class)
class ModelDownloadReaderRaceTest {
    @Test(timeout = 180_000)
    fun preResolvedDetectorPathSurvivesConcurrentPublicationWindow(): Unit = runBlocking {
        check(InstrumentationRegistry.getArguments().getString("modelDownloadReaderRace") == "true") {
            "MODEL_DOWNLOAD_READER_RACE_OPT_IN_REQUIRED"
        }
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        check(target.packageName == "app.yomitori.yakuyomi.audit") { "ISOLATED_AUDIT_REQUIRED" }
        NativeDiagnosticIdleGuard.requireIdle(target)

        val cache = target.cacheDir.canonicalFile
        val root = File(cache, "model-reader-race-${UUID.randomUUID()}")
        check(root.parentFile == cache && root.mkdir() && root.canonicalFile == root)

        val installedDir = TranslationEngineConfig.downloadedDir(target)
        val sources = listOf("dbnet_detect.ncnn.param", "dbnet_detect.ncnn.bin").map { File(installedDir, it) }
        val binPublished = CountDownLatch(1)
        val readersReady = CountDownLatch(2)
        val releasePublication = CountDownLatch(1)
        val barrierReleasedBeforeCap = AtomicBoolean(false)

        var fixture: Fixture? = null
        var downloadJob: Deferred<ModelDownloadManager.State>? = null
        var detectorThread: Thread? = null
        var resolverThread: Thread? = null
        var pins: List<Pair<File, FilePin>> = emptyList()
        var failure: Throwable? = null

        fun cleanup(action: () -> Unit) {
            try {
                action()
            } catch (error: Throwable) {
                failure = retainFailure(failure, error)
            }
        }

        try {
            val beforePins = sources.map(::statPin)
            val owned = Fixture(
                target = target,
                root = root,
                roles = detectorRoles,
                names = detectorNames,
                onBinPublished = {
                    binPublished.countDown()
                    barrierReleasedBeforeCap.set(releasePublication.await(15_000L, TimeUnit.MILLISECONDS))
                },
                sourceFiles = sources,
            ).also { fixture = it }
            pins = sources.mapIndexed { i, file ->
                assertEquals(beforePins[i], statPin(file))
                file to beforePins[i].copy(sha256 = owned.expectedSha256(i))
            }

            owned.installOldDetector()
            val selected = checkNotNull(TranslationEngineConfig.resolveDetectorModel(owned.context))
            val expectedParam = owned.file(0).canonicalFile
            val expectedBin = owned.file(1).canonicalFile
            assertEquals(expectedParam, File(selected).canonicalFile)

            downloadJob = async(Dispatchers.IO) { owned.download(ModelGroup.TRANSLATION, timeoutMs = 120_000L) }
            assertTrue(
                "Download did not reach onBinPublished (state=${owned.manager.state.value})",
                binPublished.await(90_000L, TimeUnit.MILLISECONDS),
            )

            val detectorResult = AtomicReference<Result<Triple<Int, Int, Int>>>()
            val resolverResult = AtomicReference<Result<String?>>()
            detectorThread = Thread({
                val guarded = runCatching { assertSafeForNativeLoad(selected, pins[0].second, pins[1].second) }
                readersReady.countDown()
                detectorResult.set(guarded.mapCatching { detectBlank256(selected) })
            }, "model-race-detector").apply { start() }
            resolverThread = Thread({
                readersReady.countDown()
                resolverResult.set(runCatching { TranslationEngineConfig.resolveDetectorModel(owned.context) })
            }, "model-race-resolver").apply { start() }

            assertTrue("Reader threads did not start", readersReady.await(15_000L, TimeUnit.MILLISECONDS))
            val raceDeadline = SystemClock.elapsedRealtime() + 1_500L
            for (thread in listOf(detectorThread, resolverThread)) {
                val remaining = raceDeadline - SystemClock.elapsedRealtime()
                if (remaining > 0L) thread.join(remaining)
            }
            val bothPending = detectorResult.get() == null && resolverResult.get() == null
            releasePublication.countDown()

            val terminal = downloadJob.await()
            assertTrue("Expected State.Done, observed $terminal", terminal is ModelDownloadManager.State.Done)
            assertTrue("onBinPublished barrier expired before release", barrierReleasedBeforeCap.get())
            assertEquals(2, owned.publications.get())
            assertEquals(1, owned.releases.get())
            assertEquals(2, owned.requests.get())
            assertFileMatches(expectedParam, pins[0].second)
            assertFileMatches(expectedBin, pins[1].second)
            assertEquals(setOf(expectedParam.name, expectedBin.name), checkNotNull(owned.modelsDir.list()).toSet())

            joinChecked(detectorThread, 60_000L, "Detector")
            joinChecked(resolverThread, 15_000L, "Resolver")

            val (lines, maskWidth, maskHeight) = checkNotNull(detectorResult.get()).getOrThrow()
            assertEquals("White 256x256 page must detect 0 lines", 0, lines)
            assertEquals(256, maskWidth)
            assertEquals(256, maskHeight)

            val resolved = checkNotNull(resolverResult.get()).getOrThrow()
            assertNotNull("Concurrent resolveDetectorModel returned null during publication", resolved)
            assertEquals(expectedParam, File(resolved!!).canonicalFile)
            assertEquals(expectedBin, File(resolved.removeSuffix(".param") + ".bin").canonicalFile)
            assertTrue("Both readers should remain pending while the base param is hidden", bothPending)
            InstrumentationRegistry.getInstrumentation().sendStatus(
                2,
                Bundle().apply {
                    putString("modelPublicationReaders", "both pending; resolved pair; 0 lines; 256x256 mask")
                },
            )
        } catch (error: Throwable) {
            failure = error
        } finally {
            cleanup { releasePublication.countDown() }
            cleanup { joinChecked(detectorThread, 30_000L, "Detector") }
            cleanup { joinChecked(resolverThread, 15_000L, "Resolver") }
            cleanup { downloadJob?.let { job -> runBlocking { withTimeout(30_000L) { job.cancelAndJoin() } } } }
            cleanup { fixture?.close() }
            for ((file, pin) in pins) {
                cleanup {
                    assertEquals("Installed ${file.name} stat changed", pin.copy(sha256 = ""), statPin(file))
                    assertEquals("Installed ${file.name} sha256 changed", pin.sha256, ModelDownloader.sha256(file))
                }
            }
            cleanup { deleteOwned(root, cache) }
            cleanup { NativeDiagnosticIdleGuard.requireIdle(target) }
        }
        failure?.let { throw it }
    }

    private data class FilePin(val dev: Long, val ino: Long, val mtime: Long, val size: Long, val sha256: String = "")

    private companion object {
        fun detectBlank256(selected: String): Triple<Int, Int, Int> {
            val page = Bitmap.createBitmap(256, 256, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }
            return try {
                Detector(selected).use { detector ->
                    val detected = detector.detect(page)
                    try {
                        Triple(detected.lines.size, detected.textMask.width, detected.textMask.height)
                    } finally {
                        detected.textMask.recycle()
                    }
                }
            } finally {
                page.recycle()
            }
        }

        fun assertSafeForNativeLoad(paramPath: String, paramPin: FilePin, binPin: FilePin) {
            val paramFile = File(paramPath)
            val binFile = File(paramPath.removeSuffix(".param") + ".bin")
            if (!paramFile.exists()) {
                if (binFile.exists()) assertFileMatches(binFile, binPin)
                return
            }
            assertFileMatches(paramFile, paramPin)
            assertFileMatches(binFile, binPin)
        }

        fun statPin(file: File): FilePin {
            check(file.isFile && !Files.isSymbolicLink(file.toPath())) { "Missing trained DBNet file: ${file.name}" }
            val stat = Os.lstat(file.path)
            check(OsConstants.S_ISREG(stat.st_mode) && stat.st_uid == Process.myUid() && stat.st_size > 0L) {
                "Invalid installed DBNet file: ${file.name}"
            }
            return FilePin(stat.st_dev, stat.st_ino, stat.st_mtime, stat.st_size)
        }

        fun assertFileMatches(file: File, expected: FilePin) {
            check(file.isFile && !Files.isSymbolicLink(file.toPath()) && file.length() == expected.size) {
                "Unexpected file or size for ${file.name}: actual=${file.length()} expected=${expected.size}"
            }
            val actualSha = ModelDownloader.sha256(file)
            check(actualSha == expected.sha256) { "Unexpected sha256 for ${file.name}: actual=$actualSha" }
        }

        fun joinChecked(thread: Thread?, timeoutMs: Long, label: String) {
            if (thread == null) return
            thread.join(timeoutMs)
            check(!thread.isAlive) { "$label thread still alive after ${timeoutMs}ms" }
        }

        fun retainFailure(prior: Throwable?, next: Throwable): Throwable = when {
            prior == null -> next
            prior === next -> prior
            (next is CancellationException || next is Error) && !(prior is CancellationException || prior is Error) ->
                next.apply { addSuppressed(prior) }
            else -> prior.apply { addSuppressed(next) }
        }

        fun deleteOwned(directory: File, cache: File) {
            check(directory.parentFile == cache && directory.name.startsWith("model-reader-race-"))
            val id = directory.name.removePrefix("model-reader-race-")
            check(UUID.fromString(id).toString() == id)
            val pending = ArrayDeque<File>().apply { add(directory) }
            val entries = mutableListOf<File>()
            while (pending.isNotEmpty()) {
                val entry = pending.removeLast()
                check(entry.canonicalFile == entry && entry.toPath().startsWith(directory.toPath()))
                check(!Files.isSymbolicLink(entry.toPath()) && (entry.isFile || entry.isDirectory))
                entries += entry
                if (entry.isDirectory) pending += checkNotNull(entry.listFiles())
                check(entries.size + pending.size <= 64)
            }
            for (entry in entries.asReversed()) check(entry.delete())
            assertFalse("Owned race cache directory must be removed", directory.exists())
        }
    }
}
