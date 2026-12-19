package mihon.source.aidoku

import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.tachiyomi.network.NetworkHelper
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.mockk.every
import io.mockk.mockk
import okhttp3.OkHttpClient
import org.junit.jupiter.api.Assumptions
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class AixArchiveExtractorTest {

    @Test
    fun `all six real workspace aix packages extract and pass chicory WASM validation`(@TempDir tempDir: File) {
        Assumptions.assumeTrue(
            AixTestHelpers.SIX_WORKSPACE_AIX_FILES.all { AixTestHelpers.findWorkspaceAixFile(it) != null },
            "Workspace .aix fixtures not present",
        )
        val ids = mutableListOf<String>()
        for (fileName in AixTestHelpers.SIX_WORKSPACE_AIX_FILES) {
            val aixFile = AixTestHelpers.resolveWorkspaceAixFile(fileName)
            val staging = File(tempDir, fileName.removeSuffix(".aix"))
            val extracted = aixFile.inputStream().use {
                AixArchiveExtractor.extractToStagingDir(it, staging)
            }
            extracted.wasmFile.isFile shouldBe true
            extracted.iconFile.shouldNotBeNull().isFile shouldBe true
            extracted.sha256.length shouldBe 64
            ids.add(extracted.aidokuId)

            val reloaded = AixArchiveExtractor.loadFromDirectory(staging, extracted.sha256)
            reloaded.aidokuId shouldBe extracted.aidokuId
            reloaded.sourceId shouldBe extracted.sourceId
        }
        ids shouldHaveSize 6
        ids.toSet() shouldBe setOf(
            "ja.mangamura",
            "ja.rawkuma",
            "ko.eleventoon",
            "multi.ehentai",
            "multi.hitomi",
            "multi.mangadex",
        )
    }

    @Test
    fun `rejects zip-slip traversal control characters and legacy v0_6 wasm binaries`(@TempDir tempDir: File) {
        val validJson = """{"info":{"id":"en.test","name":"Test","version":1,"languages":["en"]}}""".toByteArray()
        val validWasm = AixTestHelpers.buildMinimalAidokuWasm(includeAllRequiredExports = true)

        val traversalZip = AixTestHelpers.buildZipBytes(
            mapOf(
                "Payload/source.json" to validJson,
                "Payload/main.wasm" to validWasm,
                "../../evil.txt" to "pwn".toByteArray(),
            ),
        )
        shouldThrow<AixValidationException> {
            AixArchiveExtractor.extractToStagingDir(traversalZip.inputStream(), File(tempDir, "s1"))
        }

        val backslashZip = AixTestHelpers.buildZipBytes(
            mapOf(
                "Payload\\main.wasm" to validWasm,
                "Payload/source.json" to validJson,
            ),
        )
        shouldThrow<AixValidationException> {
            AixArchiveExtractor.extractToStagingDir(backslashZip.inputStream(), File(tempDir, "s2"))
        }

        val badMagicZip = AixTestHelpers.buildZipBytes(
            mapOf(
                "Payload/source.json" to validJson,
                "Payload/main.wasm" to "not-wasm".toByteArray(),
            ),
        )
        shouldThrow<AixValidationException> {
            AixArchiveExtractor.extractToStagingDir(badMagicZip.inputStream(), File(tempDir, "s3"))
        }

        val missingExportWasm = AixTestHelpers.buildMinimalAidokuWasm(includeAllRequiredExports = false)
        val legacyZip = AixTestHelpers.buildZipBytes(
            mapOf(
                "Payload/source.json" to validJson,
                "Payload/main.wasm" to missingExportWasm,
            ),
        )
        val err = shouldThrow<AixValidationException> {
            AixArchiveExtractor.extractToStagingDir(legacyZip.inputStream(), File(tempDir, "s4"))
        }
        err.message.orEmpty() shouldContain "get_search_manga_list"
    }

    @Test
    fun `streaming extraction digests sha256 handles large assets and enforces size caps`(
        @TempDir tempDir: File,
    ) {
        val validJson =
            """{"info":{"id":"en.stream","name":"StreamTest","version":1,"languages":["en"]}}""".toByteArray()
        val validWasm = AixTestHelpers.buildMinimalAidokuWasm(includeAllRequiredExports = true)
        val largeNestedAsset = ByteArray(2 * 1024 * 1024 + 512) { 0x2A } // > 2 MiB nested asset
        val largeUnknownTopLevel = ByteArray(2 * 1024 * 1024 + 64) { 0x3B } // > 2 MiB unknown top-level entry

        val validZip = AixTestHelpers.buildZipBytes(
            mapOf(
                "Payload/source.json" to validJson,
                "Payload/main.wasm" to validWasm,
                "Payload/assets/huge_dictionary.dat" to largeNestedAsset,
                "Payload/extra_dictionary.bin" to largeUnknownTopLevel,
            ),
        )
        val expectedSha = java.security.MessageDigest.getInstance("SHA-256")
            .digest(validZip)
            .joinToString("") { "%02x".format(it) }
        val okStaging = File(tempDir, "stream-ok")
        val extracted = AixArchiveExtractor.extractToStagingDir(validZip.inputStream(), okStaging)
        extracted.sha256 shouldBe expectedSha
        extracted.aidokuId shouldBe "en.stream"
        okStaging.list().orEmpty().none { it.startsWith(".aix-stage-") } shouldBe true

        // > 64 MiB uncompressed zip bomb must fail closed and clean staging temp files
        val bombBytes = ByteArrayOutputStream().use { baos ->
            ZipOutputStream(baos).use { zos ->
                zos.putNextEntry(ZipEntry("Payload/source.json"))
                zos.write(validJson)
                zos.closeEntry()
                zos.putNextEntry(ZipEntry("Payload/main.wasm"))
                zos.write(validWasm)
                zos.closeEntry()
                zos.putNextEntry(ZipEntry("Payload/assets/bomb.dat"))
                val oneMib = ByteArray(1024 * 1024)
                repeat(65) { zos.write(oneMib) }
                zos.closeEntry()
            }
            baos.toByteArray()
        }
        val bombStaging = File(tempDir, "stream-bomb")
        val bombErr = shouldThrow<AixValidationException> {
            AixArchiveExtractor.extractToStagingDir(bombBytes.inputStream(), bombStaging)
        }
        bombErr.message.orEmpty() shouldContain "Total uncompressed"
        bombStaging.list().orEmpty().none { it.startsWith(".aix-stage-") } shouldBe true

        // Compressed input > 32 MiB must fail closed while streaming and clean temp files
        val oversizedStream = object : InputStream() {
            private var remaining = 32 * 1024 * 1024 + 1
            override fun read(): Int = if (remaining-- > 0) 0 else -1
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (remaining <= 0) return -1
                val chunk = minOf(len, remaining)
                b.fill(0, off, off + chunk)
                remaining -= chunk
                return chunk
            }
        }
        val maxArchStaging = File(tempDir, "stream-over32m")
        val archErr = shouldThrow<AixValidationException> {
            AixArchiveExtractor.extractToStagingDir(oversizedStream, maxArchStaging)
        }
        archErr.message.orEmpty() shouldContain "Archive exceeds"
        maxArchStaging.list().orEmpty().none { it.startsWith(".aix-stage-") } shouldBe true
    }

    @Test
    fun `rejects excessive entry counts and missing manifest`(@TempDir tempDir: File) {
        val validJson = """{"info":{"id":"en.test","name":"Test","version":1,"languages":["en"]}}""".toByteArray()
        val validWasm = AixTestHelpers.buildMinimalAidokuWasm(includeAllRequiredExports = true)
        val many = LinkedHashMap<String, ByteArray>().apply {
            put("Payload/source.json", validJson)
            put("Payload/main.wasm", validWasm)
            for (i in 0..260) {
                put("Payload/extra_$i.txt", byteArrayOf(1))
            }
        }
        shouldThrow<AixValidationException> {
            AixArchiveExtractor.extractToStagingDir(
                AixTestHelpers.buildZipBytes(many).inputStream(),
                File(tempDir, "many"),
            )
        }

        val noManifest = AixTestHelpers.buildZipBytes(mapOf("Payload/main.wasm" to validWasm))
        shouldThrow<AixValidationException> {
            AixArchiveExtractor.extractToStagingDir(noManifest.inputStream(), File(tempDir, "nomanifest"))
        }
    }

    @Test
    fun `synthetic aix package imports reloads upgrades and uninstalls cleanly without workspace binaries`(
        @TempDir tempDir: File,
    ) {
        val validWasm = AixTestHelpers.buildMinimalAidokuWasm(includeAllRequiredExports = true)
        val v1Zip = AixTestHelpers.buildZipBytes(
            mapOf(
                "Payload/source.json" to
                    """{"info":{"id":"en.synth","name":"Synthetic Source","version":1,"languages":["en"]}}"""
                        .toByteArray(),
                "Payload/main.wasm" to validWasm,
            ),
        )
        val v2Zip = AixTestHelpers.buildZipBytes(
            mapOf(
                "Payload/source.json" to
                    """{"info":{"id":"en.synth","name":"Synthetic Source","version":2,"languages":["en"]}}"""
                        .toByteArray(),
                "Payload/main.wasm" to validWasm,
            ),
        )
        val sourcePrefs = SourcePreferences(InMemoryPreferenceStore())
        val rootDir = File(tempDir, "aix_sources")
        val cacheDir = File(tempDir, "aix_inline")
        val prefsMap = ConcurrentHashMap<String, android.content.SharedPreferences>()
        val client = OkHttpClient()
        val netHelper = mockk<NetworkHelper> { every { this@mockk.client } returns client }
        val context = mockk<android.content.Context>(relaxed = true)

        val manager = AixSourceManager(
            context = context,
            networkHelper = netHelper,
            sourcePreferences = sourcePrefs,
            rootDir = rootDir,
            inlineCacheDir = cacheDir,
            prefsProvider = { k -> prefsMap.computeIfAbsent(k) { InMemorySharedPreferences() } },
            canvasBackend = JvmAidokuCanvasBackend(),
            baseHttpClient = client,
        )
        val pkg1 = manager.importFromStream(v1Zip.inputStream())
        pkg1.version shouldBe 1
        val src = manager.getSource(pkg1.sourceId).shouldNotBeNull()
        src.name shouldBe "Synthetic Source"
        manager.installedPackagesFlow.value shouldHaveSize 1

        val reloaded = AixSourceManager(
            context = context,
            networkHelper = netHelper,
            sourcePreferences = sourcePrefs,
            rootDir = rootDir,
            inlineCacheDir = cacheDir,
            prefsProvider = { k -> prefsMap.computeIfAbsent(k) { InMemorySharedPreferences() } },
            canvasBackend = JvmAidokuCanvasBackend(),
            baseHttpClient = client,
        )
        reloaded.installedPackagesFlow.value.single().version shouldBe 1

        val pkg2 = reloaded.importFromStream(v2Zip.inputStream())
        pkg2.version shouldBe 2
        reloaded.installedPackagesFlow.value.single().version shouldBe 2
        reloaded.uninstall(pkg2.sourceId) shouldBe true
        reloaded.installedPackagesFlow.value shouldHaveSize 0
    }

    @Test
    fun `rejects oversized PNG icon dimensions and WASM modules exceeding max memory pages`(@TempDir tempDir: File) {
        val validJson = """{"info":{"id":"en.bomb","name":"Bomb","version":1,"languages":["en"]}}""".toByteArray()
        val validWasm = AixTestHelpers.buildMinimalAidokuWasm(includeAllRequiredExports = true)

        val bombIcon = ByteArray(24).apply {
            byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A).copyInto(this, 0)
            byteArrayOf(
                0,
                0,
                0,
                13,
                'I'.code.toByte(),
                'H'.code.toByte(),
                'D'.code.toByte(),
                'R'.code.toByte(),
            ).copyInto(this, 8)
            // width = 3000 (0x00000BB8) > MAX_ICON_DIMENSION (2048), height = 100
            byteArrayOf(0x00, 0x00, 0x0B, 0xB8.toByte(), 0x00, 0x00, 0x00, 0x64).copyInto(this, 16)
        }
        val iconBombZip = AixTestHelpers.buildZipBytes(
            mapOf(
                "Payload/source.json" to validJson,
                "Payload/main.wasm" to validWasm,
                "Payload/Icon.png" to bombIcon,
            ),
        )
        val iconErr = shouldThrow<AixValidationException> {
            AixArchiveExtractor.extractToStagingDir(iconBombZip.inputStream(), File(tempDir, "iconbomb"))
        }
        iconErr.message.orEmpty() shouldContain "exceed limit"

        // WASM with initial memory = 2049 pages (LEB128 0x81 0x10) exceeds AidokuWasmRuntime.MAX_WASM_PAGES (2048).
        val oversizedMemWasm = buildMinimalWasmWithInitialPages(byteArrayOf(0x81.toByte(), 0x10))
        val memBombZip = AixTestHelpers.buildZipBytes(
            mapOf(
                "Payload/source.json" to validJson,
                "Payload/main.wasm" to oversizedMemWasm,
            ),
        )
        val memErr = shouldThrow<AixValidationException> {
            AixArchiveExtractor.extractToStagingDir(memBombZip.inputStream(), File(tempDir, "membomb"))
        }
        memErr.message.orEmpty() shouldContain "initial memory"

        val directWasmFile = File(tempDir, "oversized.wasm").apply { writeBytes(oversizedMemWasm) }
        val manifest = AixSourceJson(info = AixSourceInfo(id = "en.bomb", name = "Bomb", version = 1))
        val runtime = AidokuWasmRuntime(
            aidokuId = "en.bomb",
            wasmFile = directWasmFile,
            httpClient = OkHttpClient(),
            defaultUserAgent = { "Agent" },
            defaultsStore = AidokuDefaultsStore(InMemoryAidokuDefaultsBackend(), manifest, emptyList()),
            canvasBackend = JvmAidokuCanvasBackend(),
        )
        try {
            shouldThrow<AidokuSourceException> {
                runtime.getSearchMangaList(null, 1, emptyList())
            }.message.orEmpty() shouldContain "exceeds limit"
        } finally {
            runtime.close()
        }
    }

    private fun buildMinimalWasmWithInitialPages(initialPagesLeb: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0x00, 0x61, 0x73, 0x6d, 0x01, 0x00, 0x00, 0x00))
        val types = byteArrayOf(
            4,
            0x60, 0x00, 0x00,
            0x60, 0x01, 0x7f, 0x00,
            0x60, 0x02, 0x7f, 0x7f, 0x01, 0x7f,
            0x60, 0x03, 0x7f, 0x7f, 0x7f, 0x01, 0x7f,
        )
        writeWasmSection(out, 1, types)
        writeWasmSection(out, 3, byteArrayOf(5, 0, 1, 3, 3, 2))
        writeWasmSection(out, 5, byteArrayOf(1, 0x00) + initialPagesLeb)
        val exports = ByteArrayOutputStream().apply {
            val fns = listOf(
                "start" to 0,
                "free_result" to 1,
                "get_search_manga_list" to 2,
                "get_manga_update" to 3,
                "get_page_list" to 4,
            )
            write(fns.size + 1)
            writeWasmExport(this, "memory", 0x02, 0)
            for ((n, idx) in fns) writeWasmExport(this, n, 0x00, idx)
        }.toByteArray()
        writeWasmSection(out, 7, exports)
        val code = ByteArrayOutputStream().apply {
            write(5)
            write(byteArrayOf(0x02, 0x00, 0x0b))
            write(byteArrayOf(0x02, 0x00, 0x0b))
            write(byteArrayOf(0x04, 0x00, 0x41, 0x7e, 0x0b))
            write(byteArrayOf(0x04, 0x00, 0x41, 0x7e, 0x0b))
            write(byteArrayOf(0x04, 0x00, 0x41, 0x7e, 0x0b))
        }.toByteArray()
        writeWasmSection(out, 10, code)
        return out.toByteArray()
    }

    private fun writeWasmSection(out: ByteArrayOutputStream, id: Int, payload: ByteArray) {
        out.write(id)
        writeVarUInt32(out, payload.size)
        out.write(payload)
    }

    private fun writeWasmExport(out: ByteArrayOutputStream, name: String, kind: Int, index: Int) {
        val bytes = name.toByteArray(Charsets.UTF_8)
        writeVarUInt32(out, bytes.size)
        out.write(bytes)
        out.write(kind)
        writeVarUInt32(out, index)
    }

    private fun writeVarUInt32(out: ByteArrayOutputStream, v: Int) {
        var value = v
        while (true) {
            val b = value and 0x7f
            value = value ushr 7
            if (value == 0) {
                out.write(b)
                return
            }
            out.write(b or 0x80)
        }
    }
}
