package eu.kanade.tachiyomi.data.translation

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.data.translation.TranslationEngineConfig.ModelGroup
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.core.common.storage.FolderProvider
import tachiyomi.domain.storage.service.StoragePreferences
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.addSingleton
import uy.kohesive.injekt.api.get
import java.io.File
import java.nio.file.Path
import java.util.IdentityHashMap

class TranslationEngineConfigSafCacheTest {
    @TempDir
    lateinit var temporary: Path

    @Test
    fun `SAF copies isolate inside dedicated saf-models directory without colliding with filesDir or models`() {
        val filesDir = temporary.resolve("files").toFile().apply { check(mkdir()) }
        val legacyFile = File(filesDir, "dbnet_detect.ncnn.param").apply { writeText("legacy-root-file") }
        val appFile = File(filesDir, "unrelated-app-data.dat").apply { writeText("keep-app-file") }
        val downloadedDir = File(filesDir, "models").apply { check(mkdir()) }
        val downloadedSentinel = File(downloadedDir, "unrelated.bin").apply { writeText("keep-downloaded") }

        val paramV1 = byteArrayOf(1, 2, 3, 4)
        val paramV2 = byteArrayOf(5, 6, 7, 8)
        val binV2 = byteArrayOf(9, 10, 11, 12, 13, 14)

        val uriMap = IdentityHashMap<Uri, ByteArray>()
        val context = testContext(filesDir, uriMap)
        val singleDoc = fakeSafFile("dbnet_detect.ncnn.param", paramV1, uriMap)

        val storedSingle = File(TranslationEngineConfig.ensureLocal(context, singleDoc))
        val safCache = TranslationEngineConfig.safCacheDir(context).canonicalFile
        storedSingle.parentFile shouldBe safCache
        storedSingle.name shouldBe "dbnet_detect.ncnn.param"
        storedSingle.readBytes().contentEquals(paramV1) shouldBe true

        // Legacy filesDir root files and downloaded models/ must remain untouched.
        legacyFile.readText() shouldBe "legacy-root-file"
        appFile.readText() shouldBe "keep-app-file"
        downloadedSentinel.readText() shouldBe "keep-downloaded"

        val safDir = fakeSafDir(
            listOf(
                fakeSafFile("dbnet_v2.ncnn.param", paramV2, uriMap),
                fakeSafFile("dbnet_v2.ncnn.bin", binV2, uriMap),
            ),
        )
        val resolved = File(
            checkNotNull(TranslationEngineConfig.resolveNcnnRole(context, lazyOf(safDir), "dbnet")),
        )
        resolved.parentFile shouldBe safCache
        resolved.name shouldBe "dbnet_v2.ncnn.param"
        resolved.readBytes().contentEquals(paramV2) shouldBe true
        File(safCache, "dbnet_v2.ncnn.bin").readBytes().contentEquals(binV2) shouldBe true

        // Old un-selected detector copy inside saf-models/ is pruned; legacy filesDir/ root file is preserved.
        storedSingle.exists() shouldBe false
        legacyFile.exists() shouldBe true
        legacyFile.readText() shouldBe "legacy-root-file"
        appFile.readText() shouldBe "keep-app-file"
        downloadedSentinel.readText() shouldBe "keep-downloaded"
    }

    @Test
    fun `downloaded role prunes shadowed SAF role cache while preserving other roles and legacy root files`() {
        val filesDir = temporary.resolve("files-shadow").toFile().apply { check(mkdir()) }
        val legacyRoot = File(filesDir, "dbnet_byom.ncnn.param").apply { writeText("legacy") }
        val downloadedDir = File(filesDir, "models").apply { check(mkdir()) }
        val downloadedParam = File(downloadedDir, "dbnet_detect.ncnn.param").apply { writeBytes(byteArrayOf(1)) }
        File(downloadedDir, "dbnet_detect.ncnn.bin").writeBytes(byteArrayOf(2))

        val safCache = File(filesDir, "saf-models").apply { check(mkdir()) }
        val staleTemp = File(safCache, ".saf-model-cache-leftover.tmp").apply { writeBytes(byteArrayOf(3)) }
        val shadowedParam = File(safCache, "dbnet_byom.ncnn.param").apply { writeBytes(byteArrayOf(4)) }
        val shadowedBin = File(safCache, "dbnet_byom.ncnn.bin").apply { writeBytes(byteArrayOf(5)) }
        val otherRoleParam = File(safCache, "ocr_48px_ctc.ncnn.param").apply { writeBytes(byteArrayOf(6)) }
        val otherRoleBin = File(safCache, "ocr_48px_ctc.ncnn.bin").apply { writeBytes(byteArrayOf(7)) }

        val context = testContext(filesDir, emptyMap())
        val resolved = TranslationEngineConfig.resolveNcnnRole(context, lazyOf(null), "dbnet")

        resolved shouldBe downloadedParam.absolutePath
        staleTemp.exists() shouldBe false
        shadowedParam.exists() shouldBe false
        shadowedBin.exists() shouldBe false
        otherRoleParam.exists() shouldBe true
        otherRoleBin.exists() shouldBe true
        legacyRoot.exists() shouldBe true
        legacyRoot.readText() shouldBe "legacy"
    }

    @Test
    fun `hidden AppleDouble dotfiles in downloaded or SAF folders are never selected as models`() {
        val filesDir = temporary.resolve("files-hidden-models").toFile().apply { check(mkdir()) }
        val downloadedDir = File(filesDir, "models").apply { check(mkdir()) }
        File(downloadedDir, "._dbnet_detect.ncnn.param").writeBytes(byteArrayOf(0, 5, 22, 7))
        File(downloadedDir, "._dbnet_detect.ncnn.bin").writeBytes(byteArrayOf(0, 5, 22, 7))
        val realParam = File(downloadedDir, "dbnet_detect.ncnn.param").apply { writeBytes(byteArrayOf(1)) }
        File(downloadedDir, "dbnet_detect.ncnn.bin").writeBytes(byteArrayOf(2))

        val context = testContext(filesDir, emptyMap())
        TranslationEngineConfig.resolveNcnnRole(context, lazyOf(null), "dbnet") shouldBe realParam.absolutePath

        // When only hidden dotfiles exist in SAF, resolution must return null rather than loading them.
        val uriMap = IdentityHashMap<Uri, ByteArray>()
        val safOnlyHidden = fakeSafDir(
            listOf(
                fakeSafFile("._aot_1024.ncnn.param", byteArrayOf(0, 5, 22, 7), uriMap),
                fakeSafFile("._aot_1024.ncnn.bin", byteArrayOf(0, 5, 22, 7), uriMap),
            ),
        )
        TranslationEngineConfig.resolveNcnnRole(
            testContext(filesDir, uriMap),
            lazyOf(safOnlyHidden),
            "aot_1024",
        ) shouldBe null

        TranslationEngineConfig.groupsOfFile("._manga_det_v03.ncnn.param") shouldBe emptySet()
        TranslationEngineConfig.groupsOfFile("._dbnet_detect.ncnn.param") shouldBe emptySet()
        TranslationEngineConfig.groupsOfFile("._manga_seg_s.ncnn.bin") shouldBe emptySet()
        TranslationEngineConfig.groupsOfFile("._manga_rec_v03.ncnn.param") shouldBe emptySet()
    }

    @Test
    fun `group prune helpers remove only targeted model files inside saf-models`() {
        val filesDir = temporary.resolve("files-prune").toFile().apply { check(mkdir()) }
        val legacyRoot = File(filesDir, "manga_seg_s.ncnn.bin").apply { writeText("legacy") }
        val downloadedDir = File(filesDir, "models").apply { check(mkdir()) }
        File(downloadedDir, "manga_det_v03.ncnn.param").writeBytes(byteArrayOf(1))
        File(downloadedDir, "manga_det_v03.ncnn.bin").writeBytes(byteArrayOf(2))
        File(downloadedDir, "manga_seg_s.ncnn.param").writeBytes(byteArrayOf(3))
        File(downloadedDir, "manga_seg_s.ncnn.bin").writeBytes(byteArrayOf(4))

        val safCache = File(filesDir, "saf-models").apply { check(mkdir()) }
        val detBin = File(safCache, "manga_det_v03.ncnn.bin").apply { writeBytes(byteArrayOf(5)) }
        val legacyDetBin = File(safCache, "dbnet_detect.ncnn.bin").apply { writeBytes(byteArrayOf(55)) }
        val yoloBin = File(safCache, "manga_seg_s.ncnn.bin").apply { writeBytes(byteArrayOf(6)) }
        val csegBin = File(safCache, "cartoonseg.ncnn.bin").apply { writeBytes(byteArrayOf(7)) }
        val ocrBin = File(safCache, "manga_rec_v03.ncnn.bin").apply { writeBytes(byteArrayOf(8)) }
        val noteFile = File(safCache, "keep-note.txt").apply { writeText("keep") }

        val context = testContext(filesDir, emptyMap())

        // NIGHT download only has detector + yolo downloaded (not cartoonseg), so only those SAF copies prune.
        TranslationEngineConfig.pruneSafCacheForDownloadedGroup(context, ModelGroup.NIGHT) shouldBe 3
        detBin.exists() shouldBe false
        legacyDetBin.exists() shouldBe false
        yoloBin.exists() shouldBe false
        csegBin.exists() shouldBe true
        ocrBin.exists() shouldBe true
        noteFile.exists() shouldBe true
        legacyRoot.exists() shouldBe true

        // Explicit group delete prune removes remaining TRANSLATION model files only, keeping non-model files.
        TranslationEngineConfig.pruneSafCache(context) { name ->
            ModelGroup.TRANSLATION in TranslationEngineConfig.groupsOfFile(name)
        } shouldBe 1
        ocrBin.exists() shouldBe false
        csegBin.exists() shouldBe true
        noteFile.exists() shouldBe true
        legacyRoot.exists() shouldBe true
    }

    @Test
    fun `legacy v5 three-model directory triggers modelsOutdated until all five Aidoku V2 models exist`() {
        val filesDir = temporary.resolve("files-outdated").toFile().apply { check(mkdir()) }
        val downloadedDir = File(filesDir, "models").apply { check(mkdir()) }
        for (legacy in listOf(
            "dbnet_detect.ncnn.param",
            "dbnet_detect.ncnn.bin",
            "ocr_48px_ctc.ncnn.param",
            "ocr_48px_ctc.ncnn.bin",
            "mit_aot_fixed512.ncnn.param",
            "mit_aot_fixed512.ncnn.bin",
        )) {
            File(downloadedDir, legacy).writeBytes(byteArrayOf(1, 2))
        }
        val context = testContext(filesDir, emptyMap())
        TranslationEngineConfig.hasAllModels(context) shouldBe true
        TranslationEngineConfig.modelsResolvable(context) shouldBe false
        TranslationEngineConfig.modelsOutdated(context) shouldBe true

        // Installing all 5 Aidoku V2 NCNN pairs clears modelsOutdated and marks modelsResolvable true.
        for (aidoku in listOf(
            "koharu_rfdetr_648.ncnn.param",
            "koharu_rfdetr_648.ncnn.bin",
            "manga_det_v03.ncnn.param",
            "manga_det_v03.ncnn.bin",
            "manga_rec_v03.ncnn.param",
            "manga_rec_v03_mixed.ncnn.param",
            "manga_rec_v03.ncnn.bin",
            "manga_ngram_v03.bin",
            "mask_unet_s6.ncnn.param",
            "mask_unet_s6.ncnn.bin",
            "aot_1024.ncnn.param",
            "aot_1024.ncnn.bin",
        )) {
            File(downloadedDir, aidoku).writeBytes(byteArrayOf(3, 4))
        }
        TranslationEngineConfig.hasAllModels(context) shouldBe true
        TranslationEngineConfig.modelsResolvable(context) shouldBe true
        TranslationEngineConfig.modelsOutdated(context) shouldBe false
    }

    @Test
    fun `v6 downloaded detector and inpaint roles prune legacy dbnet and aot SAF cache orphans`() {
        val filesDir = temporary.resolve("files-v6-prune").toFile().apply { check(mkdir()) }
        val downloadedDir = File(filesDir, "models").apply { check(mkdir()) }
        File(downloadedDir, "manga_det_v03.ncnn.param").writeBytes(byteArrayOf(1))
        File(downloadedDir, "manga_det_v03.ncnn.bin").writeBytes(byteArrayOf(2))
        File(downloadedDir, "aot_1024.ncnn.param").writeBytes(byteArrayOf(3))
        File(downloadedDir, "aot_1024.ncnn.bin").writeBytes(byteArrayOf(4))

        val safCache = File(filesDir, "saf-models").apply { check(mkdir()) }
        val legacyDetParam = File(safCache, "dbnet_detect.ncnn.param").apply { writeBytes(byteArrayOf(5)) }
        val legacyDetBin = File(safCache, "dbnet_detect.ncnn.bin").apply { writeBytes(byteArrayOf(6)) }
        val legacyCtd = File(safCache, "comictextdetector.onnx").apply { writeBytes(byteArrayOf(7)) }
        val legacyAotParam = File(safCache, "mit_aot_fixed512.ncnn.param").apply { writeBytes(byteArrayOf(8)) }
        val legacyAotBin = File(safCache, "mit_aot_fixed512.ncnn.bin").apply { writeBytes(byteArrayOf(9)) }
        val unrelatedSaf = File(safCache, "other_keep.ncnn.param").apply { writeBytes(byteArrayOf(10)) }

        val context = testContext(filesDir, emptyMap())
        TranslationEngineConfig.resolveNcnnRole(
            context,
            lazyOf(null),
            "manga_det",
            legacyKeywords = arrayOf("dbnet", "comictextdetector"),
        )
        TranslationEngineConfig.resolveNcnnRole(
            context,
            lazyOf(null),
            "aot_1024",
            legacyKeywords = arrayOf("aot", "lama"),
        )

        legacyDetParam.exists() shouldBe false
        legacyDetBin.exists() shouldBe false
        legacyCtd.exists() shouldBe false
        legacyAotParam.exists() shouldBe false
        legacyAotBin.exists() shouldBe false
        unrelatedSaf.exists() shouldBe true
    }

    private fun testContext(filesDir: File, uriMap: Map<Uri, ByteArray>): Context {
        val resolver = mockk<ContentResolver>()
        every { resolver.openInputStream(any()) } answers {
            val uri = firstArg<Uri>()
            uriMap[uri]?.inputStream()
        }
        val context = mockk<Context>()
        every { context.filesDir } returns filesDir
        every { context.contentResolver } returns resolver
        return context
    }

    private fun fakeSafFile(name: String, bytes: ByteArray, uriMap: MutableMap<Uri, ByteArray>): UniFile {
        val uri = mockk<Uri>()
        uriMap[uri] = bytes
        return mockk<UniFile>().apply {
            every { this@apply.name } returns name
            every { this@apply.isFile } returns true
            every { this@apply.length() } returns bytes.size.toLong()
            every { this@apply.uri } returns uri
        }
    }

    private fun fakeSafDir(children: List<UniFile>): UniFile = mockk<UniFile>().apply {
        every { listFiles() } returns children.toTypedArray()
    }

    companion object {
        @BeforeAll
        @JvmStatic
        fun registerStoragePreferences() {
            if (runCatching { Injekt.get<StoragePreferences>() }.isFailure) {
                Injekt.addSingleton(
                    StoragePreferences(
                        folderProvider = object : FolderProvider {
                            override fun directory(): File = File("")
                            override fun path(): String = ""
                        },
                        preferenceStore = InMemoryPreferenceStore(),
                    ),
                )
            }
        }
    }
}
