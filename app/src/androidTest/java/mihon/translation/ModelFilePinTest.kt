package mihon.translation

import android.os.Bundle
import android.system.Os
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import eu.kanade.tachiyomi.data.translation.ModelDownloadManager
import eu.kanade.tachiyomi.data.translation.TranslationEngineConfig.ModelGroup
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import li.joye.yakuyomi.engine.InternalEngineApi
import li.joye.yakuyomi.engine.ModelFileAccess
import li.joye.yakuyomi.engine.NcnnBackend
import li.joye.yakuyomi.engine.Ocr
import li.joye.yakuyomi.engine.OcrConfig
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

@RunWith(AndroidJUnit4::class)
class ModelFilePinTest {
    @OptIn(InternalEngineApi::class)
    @Test(timeout = 60_000)
    fun trainedOcrSelectsItsGraphAndSharedWeights() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        check(InstrumentationRegistry.getArguments().getString("modelPinNativeOcr") == "true")
        val target = instrumentation.targetContext
        NativeDiagnosticIdleGuard.requireIdle(target)
        val base = File(target.filesDir, "models/ocr_48px_ctc.ncnn.param")
        val dictionary = target.assets.open("models/alphabet-all-v5.txt").bufferedReader().use { it.readLines() }
        val backends = listOf(false, true).map { mixed ->
            Ocr(base.path, dictionary, OcrConfig(ncnnMixed = mixed, ncnnFp16Storage = true)).use { ocr ->
                val expected = if (mixed && NcnnBackend.cpuSupportsFp16) "NCNN-mixed" else "NCNN"
                assertEquals(expected, ocr.backend)
                ocr.backend
            }
        }
        NativeDiagnosticIdleGuard.requireIdle(target)
        instrumentation.sendStatus(2, Bundle().apply { putString("loadedOcrVariants", backends.joinToString()) })
    }

    @Suppress("INVISIBLE_MEMBER", "INVISIBLE_REFERENCE")
    @Test(timeout = 30_000)
    fun pinnedFilesSurviveUpdateAndDeletionAndCloseOnReaderFailure() {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        NativeDiagnosticIdleGuard.requireIdle(target)
        val root = File(target.cacheDir.canonicalFile, "model-pin-${UUID.randomUUID()}")
        check(root == root.canonicalFile && root.mkdir())
        val requestedBin = CountDownLatch(1)
        val releaseResponse = CountDownLatch(1)
        val fixture = ModelDownloadPublicationTest.Fixture(
            target,
            root,
            listOf("ocr", "ocr"),
            listOf("ocr_fixture.ncnn.param", "ocr_fixture.ncnn.bin"),
            onBinRequest = {
                requestedBin.countDown()
                check(releaseResponse.await(10, TimeUnit.SECONDS))
            },
        )
        try {
            val graph = fixture.file(0)
            val weights = fixture.file(1)
            val oldGraph = byteArrayOf(17, 18)
            val oldWeights = byteArrayOf(27, 28)
            graph.writeBytes(oldGraph)
            weights.writeBytes(oldWeights)
            File(fixture.modelsDir, "manga_seg-fixture.bin").writeBytes(byteArrayOf(8))
            val pins = mutableMapOf<String, Pair<Long, Long>>()
            val readerError = IllegalStateException("reader failed after opening both files")
            fixture.manager.download(ModelGroup.TRANSLATION)
            check(requestedBin.await(10, TimeUnit.SECONDS))
            val observedError = runCatching {
                ModelFileAccess.withPinnedPair({ graph.path }, weights.path) { graphFd, weightsFd ->
                    for ((file, fd) in listOf(graph to graphFd, weights to weightsFd)) {
                        check(fd.startsWith("/proc/self/fd/"))
                        val original = Os.stat(file.path)
                        val opened = Os.stat(fd)
                        assertEquals(original.st_dev, opened.st_dev)
                        assertEquals(original.st_ino, opened.st_ino)
                        pins[fd] = opened.st_dev to opened.st_ino
                    }
                    releaseResponse.countDown()
                    val terminal = runBlocking {
                        withTimeout(10_000) {
                            fixture.manager.state.first {
                                it is ModelDownloadManager.State.Done || it is ModelDownloadManager.State.Error
                            }
                        }
                    }
                    check(terminal is ModelDownloadManager.State.Done)
                    assertArrayEquals(fixture.contents[0], graph.readBytes())
                    assertArrayEquals(fixture.contents[1], weights.readBytes())
                    assertEquals(2, fixture.manager.delete(ModelGroup.TRANSLATION))
                    assertFalse(graph.exists())
                    assertFalse(weights.exists())
                    assertArrayEquals(oldGraph, File(graphFd).readBytes())
                    assertArrayEquals(oldWeights, File(weightsFd).readBytes())
                    throw readerError
                }
            }.exceptionOrNull()
            check(observedError === readerError) { "Unexpected read result: $observedError" }
            assertEquals(2, pins.size)
            for ((fd, original) in pins) {
                val current = runCatching { Os.stat(fd) }.getOrNull()
                check(current == null || (current.st_dev to current.st_ino) != original)
            }
        } finally {
            releaseResponse.countDown()
            try {
                fixture.close()
            } finally {
                check(root == root.canonicalFile && root.deleteRecursively())
                NativeDiagnosticIdleGuard.requireIdle(target)
            }
        }
    }

    @OptIn(InternalEngineApi::class)
    @Suppress("INVISIBLE_MEMBER", "INVISIBLE_REFERENCE")
    @Test(timeout = 15_000)
    fun missingFileFallbackReleasesStableNamesLockBeforeCallingLoad() {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        NativeDiagnosticIdleGuard.requireIdle(target)
        val root = File(target.cacheDir.canonicalFile, "model-pin-fallback-${UUID.randomUUID()}")
        check(root == root.canonicalFile && root.mkdir())
        try {
            val presentParam = File(root, "present.param").apply { writeBytes(byteArrayOf(1, 2, 3)) }
            val absentParam = File(root, "absent.param").also { check(!it.exists()) }
            val absentBin = File(root, "absent.bin").also { check(!it.exists()) }
            ModelFileAccess.withPinnedPair({ absentParam.path }, absentBin.path) { loadedParam, loadedBin ->
                assertEquals("", loadedParam)
                assertEquals("", loadedBin)
                assertPeerCanAcquireStableNames()
            }
            val observedParam = ModelFileAccess.withPinnedPair(
                { presentParam.path },
                absentBin.path,
            ) { loadedParam, loadedBin ->
                assertTrue(loadedParam.startsWith("/proc/self/fd/"))
                val original = Os.stat(presentParam.path)
                val opened = Os.stat(loadedParam)
                assertEquals(original.st_dev to original.st_ino, opened.st_dev to opened.st_ino)
                assertEquals("", loadedBin)
                assertPeerCanAcquireStableNames()
                loadedParam
            }
            val afterStat = runCatching { Os.stat(observedParam) }.getOrNull()
            val expected = Os.stat(presentParam.path)
            check(afterStat == null || (afterStat.st_dev to afterStat.st_ino) != (expected.st_dev to expected.st_ino))

            if (NcnnBackend.available) {
                val tinyValidParam = File(root, "tiny.param").apply {
                    writeText("7767517\n2 2\nInput input 0 1 in0\nReLU relu 1 1 in0 out0 0=0\n")
                }
                assertEquals(0L, NcnnBackend.createNet(absentParam.path, absentBin.path))
                assertEquals(0L, NcnnBackend.createNet(presentParam.path, absentBin.path))
                assertEquals(0L, NcnnBackend.createNet(tinyValidParam.path, absentBin.path))
            }
        } finally {
            check(root == root.canonicalFile && root.deleteRecursively())
            NativeDiagnosticIdleGuard.requireIdle(target)
        }
    }

    private fun assertPeerCanAcquireStableNames() {
        val acquired = CountDownLatch(1)
        val peerFailure = AtomicReference<Throwable?>()
        val peer = thread(name = "stable-names-fallback-probe") {
            try {
                ModelFileAccess.withStableNames { acquired.countDown() }
            } catch (error: Throwable) {
                peerFailure.set(error)
            }
        }
        try {
            assertTrue("Fallback load held global ModelFileAccess lock", acquired.await(5, TimeUnit.SECONDS))
        } finally {
            peer.join(2_000)
        }
        peerFailure.get()?.let { throw it }
        assertFalse(peer.isAlive)
    }
}
