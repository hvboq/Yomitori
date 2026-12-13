package mihon.translation

import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.Process
import android.provider.DocumentsContract
import android.system.Os
import android.system.OsConstants
import androidx.preference.PreferenceManager
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import eu.kanade.tachiyomi.data.translation.EngineDiagnosticAvailability
import eu.kanade.tachiyomi.data.translation.ModelDownloadManager
import eu.kanade.tachiyomi.data.translation.TranslationEngineConfig
import eu.kanade.tachiyomi.data.translation.TranslationEngineService
import eu.kanade.tachiyomi.data.translation.model.TranslationFailureCode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import li.joye.yakuyomi.engine.Detector
import li.joye.yakuyomi.engine.ModelDownloader
import li.joye.yakuyomi.engine.Ocr
import li.joye.yakuyomi.engine.OcrConfig
import li.joye.yakuyomi.engine.OcrRuntimeVariant
import li.joye.yakuyomi.engine.PageResult
import li.joye.yakuyomi.engine.TranslationEngine
import li.joye.yakuyomi.engine.Yakuyomi
import mihon.core.migration.Migrator
import mihon.testprovider.SafAliasDocumentsProvider
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.preference.AndroidPreferenceStore
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.preference.PreferenceStore
import tachiyomi.core.common.storage.FolderProvider
import tachiyomi.domain.storage.service.StoragePreferences
import tachiyomi.domain.translation.service.TranslationPreferences
import tachiyomi.i18n.MR
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.CancellationException
import java.util.concurrent.CopyOnWriteArrayList

/** Model selection with private files and SAF documents; trained native model checks are explicitly opt-in. */
@RunWith(AndroidJUnit4::class)
class TranslationModelResolutionTest {
    @Test(timeout = 30_000)
    fun missingModelAfterPreflightAndBlockedPrivateCacheHaveDistinctFailureReasons() {
        runBlocking { Migrator.await() }
        withFixture(isolatedPrefs = true) { fixture ->
            val tree = fixture.useSafTree()
            val folder = tree.checked(File(tree.directory, "models")).apply { check(mkdir()) }
            fixture.writePair(folder, OCR, payload(1) to payload(2))
            fixture.writePair(fixture.models, LAYOUT, payload(11) to payload(12))
            fixture.writePair(fixture.models, DETECTOR, payload(3) to payload(4))
            fixture.writePair(fixture.models, MASK, payload(13) to payload(14))
            fixture.writePair(fixture.models, INPAINT, payload(5) to payload(6))
            val downloadedBefore = fixture.modelNodes()
            val prefs = TranslationPreferences(fixture.backing).apply {
                provider.set("custom")
                apiBase.set("http://127.0.0.1:1/v1/")
                model.set("unused")
            }
            val service = TranslationEngineService(fixture.context)
            val serviceClass = TranslationEngineService::class.java
            serviceClass.getDeclaredField("translationPreferences").apply { isAccessible = true }.set(service, prefs)
            runBlocking {
                val page = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
                suspend fun assertSetupFailure(code: TranslationFailureCode, message: String) {
                    val direct = service.translatePage(page, "boxfill") as PageResult.Failed
                    val stored = service.translateStoredPage(page, null, null, "boxfill")
                    assertEquals(message, direct.reason)
                    assertEquals(message, (stored.result as PageResult.Failed).reason)
                    assertEquals(code, stored.setupFailure)
                    assertNull(stored.contextPayload)
                    assertFalse(stored.restarted || service.warm.value || service.loading.value || page.isRecycled)
                    assertEquals(
                        EngineDiagnosticAvailability.NO_OWNED_ENGINE,
                        service.captureRuntimeDiagnostics().availability,
                    )
                    assertTrue(fixture.cacheNodes().isEmpty())
                    assertEquals(downloadedBefore, fixture.modelNodes())
                    assertTrue(tree.writeModes.isEmpty())
                }

                try {
                    assertTrue(service.isReady())
                    val weights = tree.checked(File(folder, "$OCR.bin"))
                    check(weights.delete())
                    val providerMissing = folder.listFiles()!!.associate { it.name to fixture.node(it) }
                    assertSetupFailure(
                        TranslationFailureCode.MODEL_UNAVAILABLE,
                        fixture.context.stringResource(MR.strings.translation_failure_model_unavailable),
                    )
                    assertFalse(service.isReady())
                    assertEquals(setOf("models"), checkNotNull(fixture.files.listFiles()).map { it.name }.toSet())
                    assertEquals(providerMissing, folder.listFiles()!!.associate { it.name to fixture.node(it) })

                    weights.writeBytes(payload(2))
                    val providerRestored = folder.listFiles()!!.associate { it.name to fixture.node(it) }
                    assertTrue(service.isReady())
                    check(fixture.safCache.mkdir())
                    val obstruction = File(fixture.safCache, "$OCR.param").apply { check(mkdir()) }
                    val sentinel = fixture.write(obstruction, "sentinel.bin", payload(7))
                    val sentinelBefore = fixture.node(sentinel)
                    assertSetupFailure(
                        TranslationFailureCode.STORAGE,
                        fixture.context.stringResource(MR.strings.translation_failure_storage),
                    )
                    assertTrue(obstruction.isDirectory && !Files.isSymbolicLink(obstruction.toPath()))
                    assertEquals(sentinelBefore, fixture.node(sentinel))
                    assertEquals(listOf(sentinel.name), obstruction.list()?.toList())
                    assertEquals(
                        setOf("models", fixture.safCache.name),
                        checkNotNull(fixture.files.listFiles()).map { it.name }.toSet(),
                    )
                    assertEquals(
                        setOf("$OCR.param"),
                        checkNotNull(fixture.safCache.listFiles()).map { it.name }.toSet(),
                    )
                    assertEquals(providerRestored, folder.listFiles()!!.associate { it.name to fixture.node(it) })
                    assertTrue(tree.childQueries.get() > 0)
                    assertTrue(service.isReady())
                } finally {
                    page.recycle()
                    service.shutdown()
                    val scope = serviceClass.getDeclaredField("scope").apply {
                        isAccessible = true
                    }.get(service) as CoroutineScope
                    checkNotNull(scope.coroutineContext[Job]).cancelAndJoin()
                }
            }
        }
    }

    @Test(timeout = 30_000)
    fun incompleteFirstDownloadedDetectorDoesNotHideCompleteSibling() = withFixture { fixture ->
        val directory = fixture.models
        fixture.writePair(directory, LAYOUT, payload(11) to payload(12))
        fixture.writePair(directory, OCR, payload(4) to payload(5))
        fixture.writePair(directory, MASK, payload(13) to payload(14))
        fixture.writePair(directory, INPAINT, payload(6) to payload(7))
        val params = listOf("manga_det_first", "manga_det_second").mapIndexed { i, name ->
            fixture.write(directory, "$name.param", payload(i + 1))
        }
        val ordered = checkNotNull(directory.listFiles()).filter { it in params }
        assertEquals(2, ordered.size)
        val usable = ordered.last()
        fixture.write(directory, "${usable.nameWithoutExtension}.bin", payload(3))
        assertEquals(ordered, checkNotNull(directory.listFiles()).filter { it in params })
        fixture.useUnavailableSafTree()
        val before = fixture.modelNodes()
        fixture.storageReads = 0

        assertTrue(
            "A complete downloaded detector follows the orphan",
            TranslationEngineConfig.detectorResolvable(fixture.context),
        )
        fixture.assertPair(
            TranslationEngineConfig.resolveDetectorModel(fixture.context),
            directory,
            usable.nameWithoutExtension,
            usable.readBytes() to payload(3),
        )
        assertEquals(0, fixture.storageReads)
        assertTrue(TranslationEngineConfig.modelsResolvable(fixture.context))
        assertFalse(TranslationEngineConfig.modelsOutdated(fixture.context))
        assertEquals(
            usable.absolutePath,
            TranslationEngineConfig.resolveModelSet(fixture.context)?.models?.detectorNcnn,
        )
        assertEquals(0, fixture.storageReads)
        assertEquals(before, fixture.modelNodes())
        val args = InstrumentationRegistry.getArguments()
        val interrupted = args.getString("modelResolutionInterruptedUpdate") == "true"
        if (interrupted || args.getString("modelResolutionNativeDetector") == "true") {
            val installed = TranslationEngineConfig.downloadedDir(
                InstrumentationRegistry.getInstrumentation().targetContext,
            )
            for (ext in listOf("param", "bin")) {
                File(
                    installed,
                    "$DETECTOR.$ext",
                ).copyTo(File(directory, "${usable.nameWithoutExtension}.$ext"), overwrite = true)
            }
            if (interrupted) {
                val files = listOf(usable, File(directory, "${usable.nameWithoutExtension}.bin"))
                val download = ModelDownloadPublicationTest.Fixture(
                    fixture.context,
                    fixture.files,
                    ModelDownloadPublicationTest.detectorRoles,
                    files.map { it.name },
                    reopen = true,
                )
                try {
                    download.failSecondResponse = true
                    assertTrue(runBlocking { download.download() } is ModelDownloadManager.State.Error)
                    assertEquals(2, download.requests.get())
                    for (file in files) {
                        val original = File(installed, "$DETECTOR.${file.extension}")
                        assertEquals(
                            "Trained ${file.extension} after failed download",
                            ModelDownloader.sha256(original),
                            ModelDownloader.sha256(file),
                        )
                    }
                } finally {
                    download.close()
                }
            }
            val selected = TranslationEngineConfig.resolveDetectorModel(fixture.context)
            assertEquals(usable.absolutePath, selected)
            val (lines, maskWidth, maskHeight) = detectBlank256(checkNotNull(selected))
            assertEquals(0, lines)
            assertEquals(256, maskWidth)
            assertEquals(256, maskHeight)
            assertEquals(0, fixture.storageReads)
            InstrumentationRegistry.getInstrumentation().sendStatus(
                2,
                Bundle().apply {
                    putString("trainedDetectorAfterOrphan", "0 lines, 256x256 mask")
                    if (interrupted) {
                        putString(
                            "trainedDetectorAfterFailedUpdate",
                            "verified both hashes before native load",
                        )
                    }
                },
            )
        }
    }

    @Test(timeout = 30_000)
    fun incompleteFirstSafDetectorDoesNotHideCompleteSibling() = withFixture { fixture ->
        val session = fixture.useSafTree()
        fixture.writePair(fixture.models, LAYOUT, payload(11) to payload(12))
        fixture.writePair(fixture.models, OCR, payload(4) to payload(5))
        fixture.writePair(fixture.models, MASK, payload(13) to payload(14))
        fixture.writePair(fixture.models, INPAINT, payload(6) to payload(7))
        val directory = session.checked(File(session.directory, "models")).apply { check(mkdir()) }
        fixture.write(directory, "manga_det_a.param", payload(1))
        val pair = payload(2) to payload(3)
        fixture.writePair(directory, "manga_det_b", pair)
        // This DocumentsProvider returns children in ascending display-name order.
        fixture.oneSafLookup {
            assertTrue(
                "A complete SAF detector follows the orphan",
                TranslationEngineConfig.detectorResolvable(fixture.context),
            )
        }
        assertTrue(fixture.cacheNodes().isEmpty())
        fixture.oneSafLookup { assertTrue(TranslationEngineConfig.modelsResolvable(fixture.context)) }
        fixture.oneSafLookup { assertFalse(TranslationEngineConfig.modelsOutdated(fixture.context)) }
        assertTrue(fixture.cacheNodes().isEmpty())
        fixture.assertPair(
            fixture.oneSafLookup { TranslationEngineConfig.resolveDetectorModel(fixture.context) },
            fixture.safCache,
            "manga_det_b",
            pair,
        )
        assertFalse(File(fixture.safCache, "manga_det_a.param").exists())
    }

    @Test(timeout = 30_000)
    fun detectorDirectoriesAreNotModelFiles() = withFixture { fixture ->
        val session = fixture.useSafTree()
        val directory = session.checked(File(session.directory, "models")).apply { check(mkdir()) }
        val detectLabel = fixture.context.stringResource(MR.strings.model_role_detect)
        for (dir in listOf(directory, fixture.models)) {
            check(File(dir, "manga_det_a.param").mkdir())
            fixture.write(dir, "manga_det_a.bin", payload(1))
        }
        assertFalse(TranslationEngineConfig.modelPresence(fixture.context).single { it.label == detectLabel }.present)
        fixture.write(directory, "manga_det_b.param", payload(2))
        check(File(directory, "manga_det_b.bin").mkdir())
        assertTrue(TranslationEngineConfig.modelPresence(fixture.context).single { it.label == detectLabel }.present)
        assertFalse(TranslationEngineConfig.detectorResolvable(fixture.context))
        assertNull(TranslationEngineConfig.resolveDetectorModel(fixture.context))
        assertTrue(fixture.cacheNodes().isEmpty())
    }

    @Test(timeout = 30_000)
    fun completeDownloadedPairsNeverQueryUnavailableSaf() = withFixture { fixture ->
        val expected = linkedMapOf<String, Pair<ByteArray, ByteArray>>()
        for ((index, name) in ALL_BASES.withIndex()) {
            expected[name] = payload(index * 2 + 1) to payload(index * 2 + 2)
            fixture.writePair(fixture.models, name, expected.getValue(name))
        }
        fixture.useUnavailableSafTree()
        val before = fixture.modelNodes()
        fixture.storageReads = 0

        assertTrue(TranslationEngineConfig.modelsResolvable(fixture.context))
        assertTrue(TranslationEngineConfig.hasAllModels(fixture.context))
        assertFalse(TranslationEngineConfig.modelsOutdated(fixture.context))
        assertTrue(TranslationEngineConfig.modelPresence(fixture.context).all { it.present })
        assertTrue(TranslationEngineConfig.nightModelPresence(fixture.context).all { it.present })
        val bundle = checkNotNull(TranslationEngineConfig.resolveModelSet(fixture.context))
        fixture.assertPair(bundle.models.layoutNcnn, fixture.models, LAYOUT, expected.getValue(LAYOUT))
        fixture.assertPair(bundle.models.ocr, fixture.models, OCR, expected.getValue(OCR))
        fixture.assertPair(bundle.models.detectorNcnn, fixture.models, DETECTOR, expected.getValue(DETECTOR))
        fixture.assertPair(bundle.models.maskUnetNcnn, fixture.models, MASK, expected.getValue(MASK))
        fixture.assertPair(bundle.models.aotInpainterNcnn, fixture.models, INPAINT, expected.getValue(INPAINT))
        fixture.assertPair(
            TranslationEngineConfig.resolveInpaintModel(fixture.context),
            fixture.models,
            INPAINT,
            expected.getValue(INPAINT),
        )
        fixture.assertPair(
            TranslationEngineConfig.resolveDetectorModel(fixture.context),
            fixture.models,
            DETECTOR,
            expected.getValue(DETECTOR),
        )
        assertTrue(TranslationEngineConfig.detectorResolvable(fixture.context))
        assertTrue(TranslationEngineConfig.charSegResolvable(fixture.context))
        val (yolo, cseg) = TranslationEngineConfig.resolveCharSegModels(fixture.context)
        fixture.assertPair(yolo, fixture.models, YOLO, expected.getValue(YOLO))
        fixture.assertPair(cseg, fixture.models, CSEG, expected.getValue(CSEG))
        assertTrue(bundle.alphabet.isNotEmpty())
        assertEquals(before, fixture.modelNodes())
        // Every SAF entry reads this private preference first; zero also excludes failed queries.
        assertEquals("Complete local pairs must not enter SAF resolution", 0, fixture.storageReads)
    }

    @Test(timeout = 30_000)
    fun incompleteDownloadedPairUsesVerifiedSafPairAndMissingSafBinDoesNotReuseCache() = withFixture { fixture ->
        fixture.writePair(fixture.models, LAYOUT, payload(11) to payload(12))
        fixture.writePair(fixture.models, OCR, payload(1) to payload(2))
        fixture.writePair(fixture.models, MASK, payload(13) to payload(14))
        val fragment = fixture.write(fixture.models, "$DETECTOR.param", payload(3))
        val fragmentBefore = fixture.node(fragment)
        val session = fixture.useSafTree()
        val safModels = session.checked(File(session.directory, "models")).apply { check(mkdir()) }
        val detector = payload(4) to payload(5)
        val inpaint = payload(6) to payload(7)
        fixture.writePair(safModels, DETECTOR, detector)
        fixture.writePair(safModels, INPAINT, inpaint)
        val providerBefore = safModels.listFiles()!!.associate { it.name to fixture.node(it) }
        check(fixture.safCache.mkdir())
        for ((name, pair) in mapOf(DETECTOR to detector, INPAINT to inpaint)) {
            fixture.writePair(
                fixture.safCache,
                name,
                pair.first.map { (it.toInt() xor 0x7f).toByte() }.toByteArray() to
                    pair.second.map { (it.toInt() xor 0x7f).toByte() }.toByteArray(),
            )
        }
        val stale = fixture.cacheNodes()
        val downloadedBefore = fixture.modelNodes()

        fixture.oneSafLookup { assertTrue(TranslationEngineConfig.modelsResolvable(fixture.context)) }
        assertEquals("Readiness must not copy or replace a cache file", stale, fixture.cacheNodes())
        val bundle = fixture.oneSafLookup { checkNotNull(TranslationEngineConfig.resolveModelSet(fixture.context)) }
        fixture.assertPair(bundle.models.ocr, fixture.models, OCR, payload(1) to payload(2))
        fixture.assertPair(bundle.models.detectorNcnn, fixture.safCache, DETECTOR, detector)
        fixture.assertPair(bundle.models.aotInpainterNcnn, fixture.safCache, INPAINT, inpaint)
        val verified = fixture.cacheNodes()
        for ((name, old) in stale) {
            assertEquals("The stale cache deliberately has the same size", old.bytes, verified.getValue(name).bytes)
            assertNotEquals(
                "Equal length must not rescue stale cache bytes",
                old.sha256,
                verified.getValue(name).sha256,
            )
        }
        assertEquals(downloadedBefore, fixture.modelNodes())
        assertEquals(fragmentBefore, fixture.node(fragment))
        assertEquals(providerBefore, safModels.listFiles()!!.associate { it.name to fixture.node(it) })
        assertTrue(session.childQueries.get() > 0)
        assertTrue(session.reads.contains(session.documentId(File(safModels, "$DETECTOR.bin"))))

        fixture.oneSafLookup { checkNotNull(TranslationEngineConfig.resolveModelSet(fixture.context)) }
        assertEquals("Unchanged SAF sources must reuse the verified cache nodes", verified, fixture.cacheNodes())
        check(session.checked(File(safModels, "$DETECTOR.bin")).delete())
        val providerWithoutBin = safModels.listFiles()!!.associate { it.name to fixture.node(it) }
        fixture.oneSafLookup { assertFalse(TranslationEngineConfig.modelsResolvable(fixture.context)) }
        fixture.oneSafLookup { assertNull(TranslationEngineConfig.resolveModelSet(fixture.context)) }
        fixture.oneSafLookup { assertTrue(TranslationEngineConfig.modelsOutdated(fixture.context)) }
        assertEquals("Old copied files must not admit an incomplete current source", verified, fixture.cacheNodes())
        assertEquals(downloadedBefore, fixture.modelNodes())
        assertEquals(fragmentBefore, fixture.node(fragment))
        assertEquals(providerWithoutBin, safModels.listFiles()!!.associate { it.name to fixture.node(it) })
    }

    @Test(timeout = 30_000)
    fun safOcrWithoutMixedDoesNotLeavePreviousMixedParamCached() = withFixture { fixture ->
        val detector = payload(4) to payload(5)
        val inpaint = payload(6) to payload(7)
        fixture.writePair(fixture.models, LAYOUT, payload(11) to payload(12))
        fixture.writePair(fixture.models, DETECTOR, detector)
        fixture.writePair(fixture.models, MASK, payload(13) to payload(14))
        fixture.writePair(fixture.models, INPAINT, inpaint)
        val downloadedBefore = fixture.modelNodes()
        val unrelated = fixture.write(fixture.files, "user_notes.bin", payload(8))
        val unrelatedBefore = fixture.node(unrelated)
        val session = fixture.useSafTree()
        val safModels = session.checked(File(session.directory, "models")).apply { check(mkdir()) }
        val mixedName = OCR.removeSuffix(".ncnn") + "_mixed.ncnn.param"
        val ocrA = payload(1) to payload(2)
        val mixedA = payload(3)
        fixture.writePair(safModels, OCR, ocrA)
        fixture.write(safModels, mixedName, mixedA)
        val providerA = safModels.listFiles()!!.associate { it.name to fixture.node(it) }

        val bundleA = fixture.oneSafLookup { checkNotNull(TranslationEngineConfig.resolveModelSet(fixture.context)) }
        fixture.assertPair(bundleA.models.ocr, fixture.safCache, OCR, ocrA)
        fixture.assertPair(bundleA.models.detectorNcnn, fixture.models, DETECTOR, detector)
        fixture.assertPair(bundleA.models.aotInpainterNcnn, fixture.models, INPAINT, inpaint)
        val cachedMixedA = File(File(bundleA.models.ocr).parentFile, mixedName)
        assertArrayEquals(mixedA, cachedMixedA.readBytes())
        val cacheA = fixture.cacheNodes()
        assertEquals(setOf("$OCR.param", "$OCR.bin", mixedName), cacheA.keys)
        assertEquals(downloadedBefore, fixture.modelNodes())
        assertEquals(unrelatedBefore, fixture.node(unrelated))
        assertEquals(providerA, safModels.listFiles()!!.associate { it.name to fixture.node(it) })
        assertTrue(session.childQueries.get() > 0)
        for (name in listOf("$OCR.param", "$OCR.bin", mixedName)) {
            val source = session.checked(File(safModels, name))
            assertTrue(session.documentId(source) in session.reads)
            check(source.delete())
        }
        val ocrB = payload(9) to payload(10)
        fixture.writePair(safModels, OCR, ocrB)
        val providerB = safModels.listFiles()!!.associate { it.name to fixture.node(it) }
        assertEquals(setOf("$OCR.param", "$OCR.bin"), providerB.keys)

        fixture.oneSafLookup { assertTrue(TranslationEngineConfig.modelsResolvable(fixture.context)) }
        assertEquals("Readiness must not alter cached SAF files", cacheA, fixture.cacheNodes())
        val bundleB = fixture.oneSafLookup { checkNotNull(TranslationEngineConfig.resolveModelSet(fixture.context)) }
        fixture.assertPair(bundleB.models.ocr, fixture.safCache, OCR, ocrB)
        fixture.assertPair(bundleB.models.detectorNcnn, fixture.models, DETECTOR, detector)
        fixture.assertPair(bundleB.models.aotInpainterNcnn, fixture.models, INPAINT, inpaint)
        val cacheB = fixture.cacheNodes()
        for (name in listOf("$OCR.param", "$OCR.bin")) {
            assertEquals(cacheA.getValue(name).bytes, cacheB.getValue(name).bytes)
            assertNotEquals(cacheA.getValue(name).sha256, cacheB.getValue(name).sha256)
        }
        assertEquals(downloadedBefore, fixture.modelNodes())
        assertEquals(unrelatedBefore, fixture.node(unrelated))
        assertEquals(providerB, safModels.listFiles()!!.associate { it.name to fixture.node(it) })
        assertTrue(session.writeModes.isEmpty())

        assertFalse(
            "Stale cached SAF OCR mixed param from version A must not stay selectable beside version B",
            File(File(bundleB.models.ocr).parentFile, mixedName).exists(),
        )
        assertEquals(setOf("$OCR.param", "$OCR.bin"), cacheB.keys)
    }

    @Test(timeout = 30_000)
    fun failedSafDetectorParamOpenPreservesPreviousCachedPairUntilRetrySucceeds() = withFixture { fixture ->
        val session = fixture.useSafTree()
        val safModels = session.checked(File(session.directory, "models")).apply { check(mkdir()) }
        val first = payload(1) to payload(2)
        val second = payload(3) to payload(4)
        fixture.writePair(safModels, DETECTOR, first)
        val safParam = session.checked(File(safModels, "$DETECTOR.param"))
        val safBin = session.checked(File(safModels, "$DETECTOR.bin"))
        fun assertCachedPair(path: String, expected: Pair<ByteArray, ByteArray>) {
            val param = File(path)
            val bin = File(param.parentFile, param.name.removeSuffix(".param") + ".bin")
            for (file in listOf(param, bin)) {
                assertTrue(
                    file.isFile && file.canonicalFile.toPath().startsWith(fixture.safCache.canonicalFile.toPath()),
                )
                assertFalse(file.canonicalFile.toPath().startsWith(fixture.models.toPath()))
            }
            assertTrue(param.name.endsWith(".param"))
            assertArrayEquals(expected.first, param.readBytes())
            assertArrayEquals(expected.second, bin.readBytes())
        }

        val firstPath = checkNotNull(
            fixture.oneSafLookup { TranslationEngineConfig.resolveDetectorModel(fixture.context) },
        )
        assertCachedPair(firstPath, first)

        safParam.writeBytes(second.first)
        safBin.writeBytes(second.second)

        fixture.assertDetectorParamReadFails(safParam)
        assertCachedPair(firstPath, first)

        val secondPath = checkNotNull(
            fixture.oneSafLookup { TranslationEngineConfig.resolveDetectorModel(fixture.context) },
        )
        assertCachedPair(secondPath, second)
        assertTrue(fixture.modelNodes().isEmpty())
        assertArrayEquals(second.first, safParam.readBytes())
        assertArrayEquals(second.second, safBin.readBytes())
    }

    @Test(timeout = 180_000)
    fun safNativeOcrSwitchesFromMixedToBaseWhenSourceMixedRemoved() {
        requireSafNativeOptIn()
        withFixture { fixture ->
            fixture.writePair(fixture.models, LAYOUT, payload(11) to payload(12))
            fixture.writePair(fixture.models, DETECTOR, payload(4) to payload(5))
            fixture.writePair(fixture.models, MASK, payload(13) to payload(14))
            fixture.writePair(fixture.models, INPAINT, payload(6) to payload(7))
            val downloadedBefore = fixture.modelNodes()
            val session = fixture.useSafTree()
            val safModels = session.checked(File(session.directory, "models")).apply { check(mkdir()) }
            val baseName = "$OCR.param"
            val binName = "$OCR.bin"
            val mixedName = OCR.removeSuffix(".ncnn") + "_mixed.ncnn.param"
            val installed = TranslationEngineConfig.downloadedDir(
                InstrumentationRegistry.getInstrumentation().targetContext,
            )
            withReadOnlySources(installed, safModels, listOf(baseName, binName, mixedName)) { pins ->
                val ocrConfig = OcrConfig(ncnnMixed = true, ncnnFp16Storage = true)
                val bundleWithMixed = fixture.oneSafLookup {
                    checkNotNull(TranslationEngineConfig.resolveModelSet(fixture.context))
                }
                assertEquals(File(fixture.safCache, baseName).absolutePath, bundleWithMixed.models.ocr)
                for (name in listOf(baseName, binName, mixedName)) {
                    fixture.assertCachedFile(File(fixture.safCache, name), pins.getValue(name))
                    assertTrue(session.documentId(File(safModels, name)) in session.reads)
                }
                val backendWithMixed = Ocr(bundleWithMixed.models.ocr, bundleWithMixed.alphabet, ocrConfig).use { ocr ->
                    assertEquals("NCNN-mixed", ocr.backend)
                    ocr.backend
                }

                check(session.checked(File(safModels, mixedName)).delete())
                assertFalse(File(safModels, mixedName).exists())

                val bundleBaseOnly = fixture.oneSafLookup {
                    checkNotNull(TranslationEngineConfig.resolveModelSet(fixture.context))
                }
                assertEquals(File(fixture.safCache, baseName).absolutePath, bundleBaseOnly.models.ocr)
                for (name in listOf(baseName, binName)) {
                    fixture.assertCachedFile(File(fixture.safCache, name), pins.getValue(name))
                }
                val cachedMixed = File(fixture.safCache, mixedName)
                if (cachedMixed.exists()) fixture.assertCachedFile(cachedMixed, pins.getValue(mixedName))
                val backendWithoutMixed = Ocr(
                    bundleBaseOnly.models.ocr,
                    bundleBaseOnly.alphabet,
                    ocrConfig,
                ).use { ocr ->
                    assertEquals("NCNN", ocr.backend)
                    ocr.backend
                }
                assertFalse("Stale cached SAF mixed param must be absent", cachedMixed.exists())
                assertEquals(downloadedBefore, fixture.modelNodes())
                assertTrue(session.writeModes.isEmpty())
                InstrumentationRegistry.getInstrumentation().sendStatus(
                    2,
                    Bundle().apply {
                        putString("safNativeOcrBackends", "$backendWithMixed -> $backendWithoutMixed")
                    },
                )
            }
        }
    }

    @Test(timeout = 180_000)
    fun failedSafNativeDetectorParamOpenPreservesCachedPairForNativeLoad() {
        requireSafNativeOptIn()
        withFixture { fixture ->
            val session = fixture.useSafTree()
            val safModels = session.checked(File(session.directory, "models")).apply { check(mkdir()) }
            val paramName = "$DETECTOR.param"
            val binName = "$DETECTOR.bin"
            val installed = TranslationEngineConfig.downloadedDir(
                InstrumentationRegistry.getInstrumentation().targetContext,
            )
            withReadOnlySources(installed, safModels, listOf(paramName, binName)) { pins ->
                val cachedParamPath = checkNotNull(
                    fixture.oneSafLookup { TranslationEngineConfig.resolveDetectorModel(fixture.context) },
                )
                val cachedParam = File(fixture.safCache, paramName)
                val cachedBin = File(fixture.safCache, binName)
                assertEquals(cachedParam.absolutePath, cachedParamPath)
                fixture.assertCachedFile(cachedParam, pins.getValue(paramName))
                fixture.assertCachedFile(cachedBin, pins.getValue(binName))

                val safParam = session.checked(File(safModels, paramName))
                val safBin = session.checked(File(safModels, binName))
                safBin.writeBytes(payload(9))
                assertNotEquals(pins.getValue(binName).sha256, ModelDownloader.sha256(safBin))

                fixture.assertDetectorParamReadFails(safParam)

                fixture.assertCachedFile(cachedParam, pins.getValue(paramName))
                fixture.assertCachedFile(cachedBin, pins.getValue(binName))
                assertTrue(fixture.modelNodes().isEmpty())
                assertTrue(session.writeModes.isEmpty())

                val (lines, maskWidth, maskHeight) = detectBlank256(cachedParamPath)
                assertEquals("Blank 256x256 page must detect 0 lines", 0, lines)
                assertEquals(256, maskWidth)
                assertEquals(256, maskHeight)
                InstrumentationRegistry.getInstrumentation().sendStatus(
                    2,
                    Bundle().apply {
                        putString(
                            "safNativeDetectorAfterParamFault",
                            "verified old hashes; $lines lines; ${maskWidth}x$maskHeight mask",
                        )
                    },
                )
            }
        }
    }

    @Test(timeout = 180_000)
    fun warmServiceSwitchesSafOcrFromMixedToBaseWhenStorageFolderChanges() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("warmStorageSwitch") == "true")
        check(Process.is64Bit() && Yakuyomi.ncnnCpuSupportsFp16()) { "ARM64 fp16 CPU required for MIXED vs BASE OCR" }
        runBlocking { Migrator.await() }
        withFixture(isolatedPrefs = true) { fixture ->
            val method = "boxfill"
            val prefs = TranslationPreferences(fixture.backing).apply {
                provider.set("custom")
                apiBase.set("http://127.0.0.1:1/v1/")
                model.set("warm-storage-switch-no-http")
                apiKeyFor("custom").set("")
                inpaintMethod.set(method)
                liveInpaintMethod.set(method)
            }
            val snap = prefs.snapshot()
            assertEquals("http://127.0.0.1:1/v1/", snap.apiBase.get())
            assertEquals(method, snap.inpaintMethod.get())
            assertFalse(TranslationEngineConfig.isProviderBaseMissing(snap))
            val sessionMixed = fixture.addSafTree()
            val sessionBase = fixture.addSafTree(select = false)
            val modelsMixed = sessionMixed.checked(File(sessionMixed.directory, "models")).apply { check(mkdir()) }
            val modelsBase = sessionBase.checked(File(sessionBase.directory, "models")).apply { check(mkdir()) }
            val downloaded = listOf(
                "$LAYOUT.param",
                "$LAYOUT.bin",
                "$DETECTOR.param",
                "$DETECTOR.bin",
                "$MASK.param",
                "$MASK.bin",
                "$INPAINT.param",
                "$INPAINT.bin",
            )
            val baseOcr = listOf("$OCR.param", "$OCR.bin")
            val mixedName = OCR.removeSuffix(".ncnn") + "_mixed.ncnn.param"
            val installed = TranslationEngineConfig.downloadedDir(
                InstrumentationRegistry.getInstrumentation().targetContext,
            )
            withReadOnlySources(
                installed,
                listOf(fixture.models to downloaded, modelsMixed to (baseOcr + mixedName), modelsBase to baseOcr),
            ) { pins ->
                val downloadedBefore = downloaded.associateWith { pin(File(fixture.models, it)) }
                val created = CopyOnWriteArrayList<TranslationEngine>()
                val service = TranslationEngineService(
                    fixture.context,
                    TranslationEngineService.DiagnosticCapture.transportOnly(created::add),
                )
                fun field(name: String) =
                    TranslationEngineService::class.java.getDeclaredField(name).apply { isAccessible = true }
                field("translationPreferences").set(service, prefs)
                assertSame(prefs, field("translationPreferences").get(service))
                runBlocking(Dispatchers.IO) {
                    var failure: Throwable? = null
                    try {
                        assertTrue(service.isReady())
                        service.onForeground()
                        service.warmUp(method)
                        assertTrue(service.warm.value && created.size == 1)
                        assertTrue(sessionMixed.childQueries.get() > 0 && sessionBase.childQueries.get() == 0)
                        for (name in baseOcr + mixedName) {
                            fixture.assertCachedFile(File(fixture.safCache, name), pins.getValue(name))
                            assertTrue(sessionMixed.documentId(File(modelsMixed, name)) in sessionMixed.reads)
                        }
                        val before = service.captureRuntimeDiagnostics()
                        assertEquals(EngineDiagnosticAvailability.AVAILABLE, before.availability)
                        assertEquals(OcrRuntimeVariant.MIXED, before.snapshot?.ocr?.variant)
                        val mixedQueriesBefore = sessionMixed.childQueries.get()
                        service.onBackground()
                        assertTrue(service.warm.value)
                        fixture.selectSafTree(sessionBase)
                        service.onForeground()
                        assertTrue(service.warm.value)
                        assertBlankServicePage(service, method)
                        val after = service.captureRuntimeDiagnostics()
                        assertEquals(EngineDiagnosticAvailability.AVAILABLE, after.availability)
                        InstrumentationRegistry.getInstrumentation().sendStatus(
                            2,
                            Bundle().apply {
                                putString(
                                    "warmStorageOcrVariants",
                                    "${before.snapshot?.ocr?.variant} -> ${after.snapshot?.ocr?.variant}",
                                )
                            },
                        )
                        assertEquals(
                            "Warm service must switch from MIXED to BASE OCR after storage folder change",
                            OcrRuntimeVariant.BASE,
                            after.snapshot?.ocr?.variant,
                        )
                        assertTrue(service.warm.value && created.size == 2)
                        assertNotSame(created[0], created[1])
                        assertEquals(mixedQueriesBefore, sessionMixed.childQueries.get())
                        assertTrue(sessionBase.childQueries.get() > 0)
                        assertFalse("Stale mixed OCR param must be absent", File(fixture.safCache, mixedName).exists())
                        for (name in baseOcr) {
                            fixture.assertCachedFile(File(fixture.safCache, name), pins.getValue(name))
                            assertTrue(sessionBase.documentId(File(modelsBase, name)) in sessionBase.reads)
                        }
                        assertEquals(downloadedBefore, downloaded.associateWith { pin(File(fixture.models, it)) })
                        assertTrue(sessionMixed.writeModes.isEmpty() && sessionBase.writeModes.isEmpty())
                        InstrumentationRegistry.getArguments().getString("warmStoragePickerRunId")?.let { id ->
                            withPickedEmptyModelFolder(fixture.context, fixture.preferences.baseStorageDirectory, id) {
                                assertFalse(service.isReady())
                                assertBlankServicePage(service, method, expectModel = false)
                                val released = service.captureRuntimeDiagnostics()
                                assertEquals(EngineDiagnosticAvailability.NO_OWNED_ENGINE, released.availability)
                            }
                            assertBlankServicePage(service, method)
                            val reloaded = service.captureRuntimeDiagnostics()
                            assertEquals(OcrRuntimeVariant.BASE, reloaded.snapshot?.ocr?.variant)
                            val evidence = Bundle().apply {
                                putString("warmStorageSystemPicker", "empty -> no engine; restored -> BASE")
                            }
                            InstrumentationRegistry.getInstrumentation().sendStatus(2, evidence)
                        }
                        // When all roles come from downloads, changing the SAF folder must keep the warm engine.
                        for (name in baseOcr) {
                            val local = File(modelsBase, name).copyTo(File(fixture.models, name))
                            assertEquals(pins.getValue(name).sha256, ModelDownloader.sha256(local))
                        }
                        fixture.selectSafTree(sessionMixed)
                        assertBlankServicePage(service, method)
                        assertEquals(OcrRuntimeVariant.BASE, service.captureRuntimeDiagnostics().snapshot?.ocr?.variant)
                        val downloadedOwner = created.last()
                        val engineCount = created.size
                        fixture.selectSafTree(sessionBase)
                        fixture.storageReads = 0
                        assertBlankServicePage(service, method)
                        assertSame(downloadedOwner, created.last())
                        assertEquals(engineCount, created.size)
                        assertEquals("Downloaded-only reuse must skip the SAF folder lookup", 0, fixture.storageReads)
                        val downloadedEvidence = Bundle().apply {
                            putInt("downloadedWarmSafLookups", fixture.storageReads)
                        }
                        InstrumentationRegistry.getInstrumentation().sendStatus(2, downloadedEvidence)
                    } catch (error: Throwable) {
                        failure = error
                    } finally {
                        withContext(NonCancellable + Dispatchers.IO) {
                            try {
                                withTimeout(30_000) { service.shutdown() }
                                assertFalse(service.warm.value || service.loading.value)
                                val absent = service.captureRuntimeDiagnostics()
                                assertEquals(EngineDiagnosticAvailability.NO_OWNED_ENGINE, absent.availability)
                                assertNull(absent.snapshot)
                            } catch (error: Throwable) {
                                failure = retainFailure(failure, error)
                            } finally {
                                try {
                                    val scope = field("scope").get(service) as CoroutineScope
                                    withTimeout(15_000) { checkNotNull(scope.coroutineContext[Job]).cancelAndJoin() }
                                } catch (error: Throwable) {
                                    failure = retainFailure(failure, error)
                                }
                            }
                        }
                    }
                    failure?.let { throw it }
                }
            }
        }
    }

    private suspend fun assertBlankServicePage(
        service: TranslationEngineService,
        method: String,
        expectModel: Boolean = true,
    ) {
        val page = Bitmap.createBitmap(256, 256, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }
        try {
            val result = service.translatePage(page, method)
            try {
                if (expectModel) {
                    check(result is PageResult.Skipped)
                    assertEquals(0, result.stats.lines)
                    assertEquals(true, result.analysis?.progress?.noTextDetected)
                } else {
                    assertTrue(result is PageResult.Failed)
                }
                assertFalse(page.isRecycled)
            } finally {
                if (result is PageResult.Translated) result.page.recycle()
                if (result is PageResult.Partial) result.page.recycle()
                when (result) {
                    is PageResult.Translated -> result.analysis?.mask
                    is PageResult.Partial -> result.analysis.mask
                    is PageResult.Skipped -> result.analysis?.mask
                    is PageResult.Failed -> null
                }?.recycle()
            }
        } finally {
            if (!page.isRecycled) page.recycle()
        }
    }

    private fun withFixture(isolatedPrefs: Boolean = false, block: (Fixture) -> Unit) {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        check(target.packageName == "app.yomitori.yakuyomi.audit") { "Isolated audit installation required" }
        NativeDiagnosticIdleGuard.requireIdle(target)
        val cache = target.cacheDir.canonicalFile
        val original = TranslationEngineConfig.storagePreferencesOverride
        val directory = File(cache, "model-resolution-" + UUID.randomUUID())
        check(directory.parentFile == cache && directory.mkdir())
        val prefDir = File(File(target.applicationInfo.dataDir).canonicalFile, "shared_prefs")
        val prefName = if (isolatedPrefs) directory.name else null
        fun defaultPrefs() = PreferenceManager.getDefaultSharedPreferences(target).all
            .mapValues { (_, v) -> (v as? Set<*>)?.toSet() ?: v }
        val defaultBefore = if (isolatedPrefs) defaultPrefs() else null
        var ownedPrefs: android.content.SharedPreferences? = null
        var fixture: Fixture? = null
        var failure: Throwable? = null
        fun cleanup(action: () -> Unit) {
            try {
                action()
            } catch (error: Throwable) {
                failure = retainFailure(failure, error)
            }
        }
        try {
            val backing: PreferenceStore = if (prefName != null) {
                check(!File(prefDir, "$prefName.xml").exists() && !File(prefDir, "$prefName.xml.bak").exists())
                val prefs = target.getSharedPreferences(prefName, Context.MODE_PRIVATE).also {
                    check(it.all.isEmpty())
                    ownedPrefs = it
                }
                AndroidPreferenceStore(target, prefs)
            } else {
                InMemoryPreferenceStore()
            }
            val owned = Fixture(target, directory, backing).also { fixture = it }
            TranslationEngineConfig.storagePreferencesOverride = owned.preferences
            assertSame(owned.preferences, TranslationEngineConfig.storagePreferences)
            block(owned)
        } catch (error: Throwable) {
            failure = error
        } finally {
            cleanup {
                TranslationEngineConfig.storagePreferencesOverride = original
                assertSame(original, TranslationEngineConfig.storagePreferencesOverride)
            }
            cleanup { fixture?.closeProvider() }
            cleanup { deleteOwned(directory, cache) }
            cleanup { ownedPrefs?.let { check(it.edit().clear().commit()) } }
            cleanup {
                if (ownedPrefs != null && prefName != null) {
                    check(target.deleteSharedPreferences(prefName))
                    check(!File(prefDir, "$prefName.xml").exists() && !File(prefDir, "$prefName.xml.bak").exists())
                }
            }
            cleanup { defaultBefore?.let { assertTrue("Default preferences changed", it == defaultPrefs()) } }
            cleanup { NativeDiagnosticIdleGuard.requireIdle(target) }
        }
        failure?.let { throw it }
    }

    private class Fixture(
        target: Context,
        val directory: File,
        val backing: PreferenceStore = InMemoryPreferenceStore(),
    ) {
        val files = File(directory, "files").apply { check(mkdir()) }
        val models = File(files, "models").apply { check(mkdir()) }
        val context = object : ContextWrapper(target) {
            override fun getFilesDir(): File = files
        }
        val safCache = TranslationEngineConfig.safCacheDir(context)
        var storageReads = 0
        private val sessions = mutableListOf<SafAliasDocumentsProvider.Session>()
        private val session get() = sessions.lastOrNull()
        private val counted = object : PreferenceStore by backing {
            override fun getString(key: String, defaultValue: String): Preference<String> {
                val preference = backing.getString(key, defaultValue)
                return object : Preference<String> by preference {
                    override fun get(): String {
                        storageReads++
                        return preference.get()
                    }
                }
            }
        }
        val preferences = StoragePreferences(
            object : FolderProvider {
                override fun directory(): File = directory
                override fun path(): String = ""
            },
            counted,
        )
        private val authority = target.packageManager.getProviderInfo(
            ComponentName(target, SafAliasDocumentsProvider::class.java),
            0,
        ).authority

        fun useSafTree(): SafAliasDocumentsProvider.Session {
            check(sessions.isEmpty())
            return addSafTree()
        }

        fun addSafTree(select: Boolean = true): SafAliasDocumentsProvider.Session =
            SafAliasDocumentsProvider.createSession(context).also {
                sessions += it
                if (select) selectSafTree(it)
            }

        fun selectSafTree(target: SafAliasDocumentsProvider.Session) {
            check(target in sessions)
            preferences.baseStorageDirectory.set(tree(target.id).toString())
        }

        fun useUnavailableSafTree() {
            val owned = useSafTree()
            owned.close()
            sessions.remove(owned)
            assertFalse("The referenced UUID provider session has been removed", owned.directory.exists())
        }

        private fun tree(id: String): Uri = DocumentsContract.buildTreeDocumentUri(authority, "$id|root-a")

        fun <T> oneSafLookup(block: () -> T): T {
            storageReads = 0
            return block().also {
                assertEquals("One public operation must share its SAF directory lookup", 1, storageReads)
            }
        }

        fun assertDetectorParamReadFails(param: File) {
            val provider = checkNotNull(session)
            val mode = Os.lstat(param.path).st_mode and 0xFFF
            check(mode != 0)
            provider.reads.clear()
            Os.chmod(param.path, 0)
            try {
                oneSafLookup {
                    assertThrows(IOException::class.java) { TranslationEngineConfig.resolveDetectorModel(context) }
                }
                assertTrue("Provider must observe the unreadable param", provider.documentId(param) in provider.reads)
            } finally {
                Os.chmod(param.path, mode)
            }
        }

        fun write(parent: File, name: String, bytes: ByteArray): File = File(parent, name).also {
            check(bytes.size == 32 && !it.exists() && it.createNewFile())
            it.writeBytes(bytes)
        }

        fun writePair(parent: File, name: String, pair: Pair<ByteArray, ByteArray>) {
            write(parent, "$name.param", pair.first)
            write(parent, "$name.bin", pair.second)
        }

        fun assertPair(value: String?, parent: File, name: String, expected: Pair<ByteArray, ByteArray>) {
            val param = File(checkNotNull(value))
            assertEquals(File(parent, "$name.param").absolutePath, value)
            val bin = File(param.parentFile, param.name.removeSuffix(".param") + ".bin")
            assertTrue(param.isFile && bin.isFile)
            assertArrayEquals(expected.first, param.readBytes())
            assertArrayEquals(expected.second, bin.readBytes())
        }

        fun assertCachedFile(file: File, expected: Node) {
            val canonical = file.canonicalFile
            assertTrue(
                "Cached ${file.name} must be a regular file",
                file.isFile && !Files.isSymbolicLink(file.toPath()),
            )
            assertTrue(
                "Cached ${file.name} must stay inside private safCacheDir",
                canonical.toPath().startsWith(safCache.canonicalFile.toPath()),
            )
            assertFalse(
                "SAF ${file.name} must not resolve from downloadedDir",
                canonical.toPath().startsWith(models.canonicalFile.toPath()),
            )
            val actual = pin(file)
            check(actual.device != expected.device || actual.inode != expected.inode)
            assertEquals("Cached ${file.name} byte length mismatch", expected.bytes, actual.bytes)
            assertEquals("Cached ${file.name} sha256 mismatch", expected.sha256, actual.sha256)
        }

        fun modelNodes(): Map<String, Node> = checkNotNull(models.listFiles()).associate { it.name to node(it) }
        fun cacheNodes(): Map<String, Node> = safCache.takeIf { it.isDirectory }
            ?.listFiles().orEmpty().filter { it.isFile }.associate { it.name to node(it) }

        fun node(file: File): Node = pin(file, 32L..32L)

        fun closeProvider() {
            var failure: Throwable? = null
            while (sessions.isNotEmpty()) {
                try {
                    sessions.removeAt(sessions.lastIndex).close()
                } catch (error: Throwable) {
                    failure = retainFailure(failure, error)
                }
            }
            failure?.let { throw it }
        }
    }

    private data class Node(val device: Long, val inode: Long, val modified: Long, val bytes: Long, val sha256: String)

    companion object {
        private const val LAYOUT = "koharu_rfdetr_648.ncnn"
        private const val DETECTOR = "manga_det_v03.ncnn"
        private const val OCR = "manga_rec_v03.ncnn"
        private const val MASK = "mask_unet_s6.ncnn"
        private const val INPAINT = "aot_1024.ncnn"
        private const val YOLO = "manga_seg_s.ncnn"
        private const val CSEG = "cartoonseg.ncnn"
        private val ALL_BASES = listOf(LAYOUT, DETECTOR, OCR, MASK, INPAINT, YOLO, CSEG)

        private fun requireSafNativeOptIn() = assumeTrue(
            "Set modelResolutionSafNative=true on an audit device with trained models",
            InstrumentationRegistry.getArguments().getString("modelResolutionSafNative") == "true",
        )

        private fun detectBlank256(selected: String): Triple<Int, Int, Int> {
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

        private fun withReadOnlySources(
            installed: File,
            destinationDir: File,
            names: List<String>,
            block: (Map<String, Node>) -> Unit,
        ) = withReadOnlySources(installed, listOf(destinationDir to names), block)

        private fun withReadOnlySources(
            installed: File,
            targets: List<Pair<File, List<String>>>,
            block: (Map<String, Node>) -> Unit,
        ) {
            check(installed.isDirectory && !Files.isSymbolicLink(installed.toPath()))
            val root = installed.canonicalFile
            val unique = targets.flatMap { it.second }.distinct()
            fun installedNodes() = unique.associateWith { pin(File(root, it)) }
            val original = installedNodes()
            var failure: Throwable? = null
            try {
                for ((dir, names) in targets) {
                    for (name in names) {
                        val node = pin(File(root, name).copyTo(File(dir, name)))
                        val expected = original.getValue(name)
                        check(node.device != expected.device || node.inode != expected.inode)
                        assertEquals("Copied $name", expected.bytes to expected.sha256, node.bytes to node.sha256)
                    }
                }
                block(original)
            } catch (error: Throwable) {
                failure = error
            } finally {
                try {
                    assertEquals("Installed models after SAF resolution", original, installedNodes())
                } catch (error: Throwable) {
                    failure = retainFailure(failure, error)
                }
            }
            failure?.let { throw it }
        }

        private fun pin(file: File, sizes: LongRange = 1L..1024L * 1024 * 1024): Node {
            val stat = Os.lstat(file.path)
            check(file.canonicalFile == file.absoluteFile && OsConstants.S_ISREG(stat.st_mode))
            check(stat.st_uid == Process.myUid() && stat.st_nlink == 1L && stat.st_size in sizes)
            return Node(stat.st_dev, stat.st_ino, stat.st_mtime, stat.st_size, ModelDownloader.sha256(file))
        }

        private fun payload(seed: Int): ByteArray = ByteArray(32) { (seed * 13 + it).toByte() }

        private fun retainFailure(prior: Throwable?, next: Throwable): Throwable {
            if (prior == null) return next
            if (prior === next) return prior
            val priorCritical = prior is CancellationException || prior is Error
            val nextCritical = next is CancellationException || next is Error
            return if (nextCritical && !priorCritical) {
                next.apply { addSuppressed(prior) }
            } else {
                prior.apply { addSuppressed(next) }
            }
        }

        private fun deleteOwned(directory: File, cache: File) {
            check(directory.parentFile == cache && directory.name.startsWith("model-resolution-"))
            val id = directory.name.removePrefix("model-resolution-")
            check(UUID.fromString(id).toString() == id)
            val pending = mutableListOf(directory)
            val entries = mutableListOf<File>()
            while (pending.isNotEmpty()) {
                val entry = pending.removeAt(pending.lastIndex)
                check(entry.canonicalFile == entry && entry.toPath().startsWith(directory.toPath()))
                check(!Files.isSymbolicLink(entry.toPath()))
                check(entry.isFile || entry.isDirectory)
                entries += entry
                if (entry.isDirectory) pending += checkNotNull(entry.listFiles())
                check(entries.size + pending.size <= 64)
            }
            for (entry in entries.asReversed()) check(entry.delete())
            check(!directory.exists())
        }
    }
}
