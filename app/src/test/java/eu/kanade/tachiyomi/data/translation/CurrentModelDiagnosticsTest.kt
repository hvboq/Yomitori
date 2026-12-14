package eu.kanade.tachiyomi.data.translation

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.security.MessageDigest

class CurrentModelDiagnosticsTest {
    @TempDir
    lateinit var temporary: Path

    @Test
    fun `candidate digest is encoded bytes and metadata only describes this observation`(): Unit = runBlocking {
        val source = Source(payload(37))
        val row = observe(source)

        row.state shouldBe CurrentModelObservationState.OBSERVED
        row.observedBytes shouldBe 37L
        row.sha256 shouldBe sha(source.bytes)
        row.reportedLengthKnown shouldBe true
        row.stabilityCheck shouldBe CurrentModelStabilityCheck.PROVIDER_METADATA_ONLY
        source.opens shouldBe 1
        source.closes shouldBe 1
        source.metadataReads shouldBe 2
    }

    @Test
    fun `zero and minus one provider lengths are explicitly unknown`(): Unit = runBlocking {
        for (length in listOf(0L, -1L)) {
            val source = Source(payload(17), length)
            val row = observe(source)
            row.state shouldBe CurrentModelObservationState.OBSERVED
            row.sha256 shouldBe sha(source.bytes)
            row.reportedLengthKnown shouldBe false
        }
    }

    @Test
    fun `empty source can be observed without claiming a valid model`(): Unit = runBlocking {
        val row = observe(Source(byteArrayOf(), 0L))
        row.state shouldBe CurrentModelObservationState.OBSERVED
        row.observedBytes shouldBe 0L
        row.sha256 shouldBe sha(byteArrayOf())
    }

    @Test
    fun `short reported stream and changing metadata cannot publish a digest`(): Unit = runBlocking {
        observe(Source(payload(5), 7L)).let {
            it.state shouldBe CurrentModelObservationState.CHANGED
            it.observedBytes shouldBe 5L
            it.sha256 shouldBe null
        }
        observe(Source(payload(7), 5L)).let {
            it.state shouldBe CurrentModelObservationState.CHANGED
            it.observedBytes shouldBe 7L
            it.sha256 shouldBe null
        }
        val changing = Source(payload(5)).apply {
            afterMetadata = metadata(length = 5L, stamp = "different-node")
        }
        observe(changing).let {
            it.state shouldBe CurrentModelObservationState.CHANGED
            it.sha256 shouldBe null
        }
    }

    @Test
    fun `close failure is unreadable even after all source bytes were hashed`(): Unit = runBlocking {
        val source = Source(payload(9)).apply { closeFailure = IOException(PRIVATE_CANARY) }
        val row = observe(source)
        row.state shouldBe CurrentModelObservationState.UNREADABLE
        row.observedBytes shouldBe 9L
        row.sha256 shouldBe null
        source.closes shouldBe 1
    }

    @Test
    fun `read cancellation and fatal errors retain throwable identity`() {
        val cancellation = CancellationException(PRIVATE_CANARY)
        val cancelled = Source(payload(9)).apply { readFailure = cancellation }
        assertSame(cancellation, shouldThrow<CancellationException> { runBlocking { observe(cancelled) } })
        cancelled.closes shouldBe 1
        val fatal = AssertionError(PRIVATE_CANARY)
        val failed = Source(payload(9)).apply { readFailure = fatal }
        assertSame(fatal, shouldThrow<AssertionError> { runBlocking { observe(failed) } })
        failed.closes shouldBe 1
    }

    @Test
    fun `critical close errors suppressed by an ordinary read error are not swallowed`() {
        val cancellation = CancellationException(PRIVATE_CANARY)
        val source = Source(payload(9)).apply {
            readFailure = IOException("ordinary read failure")
            closeFailure = cancellation
        }
        assertSame(cancellation, shouldThrow<CancellationException> { runBlocking { observe(source) } })
        val fatal = AssertionError(PRIVATE_CANARY)
        val other = Source(payload(9)).apply {
            readFailure = IOException("ordinary read failure")
            closeFailure = fatal
        }
        assertSame(fatal, shouldThrow<AssertionError> { runBlocking { observe(other) } })
    }

    @Test
    fun `invalid progress and invalid negative provider length are unreadable`(): Unit = runBlocking {
        for (read in listOf(0, -2, 100_000)) {
            val source = Source(payload(9)).apply { invalidRead = read }
            observe(source).state shouldBe CurrentModelObservationState.UNREADABLE
            source.closes shouldBe 1
        }
        val source = Source(payload(9), -2L)
        observe(source).state shouldBe CurrentModelObservationState.UNREADABLE
        source.opens shouldBe 0
    }

    @Test
    fun `declared oversize avoids opening the source and overflow uses just one transport probe`(): Unit = runBlocking {
        val declared = Source(payload(9), 21L)
        observe(declared, maximumFile = 20L).state shouldBe CurrentModelObservationState.CAPPED
        declared.opens shouldBe 0
        val stream = Source(payload(21), 0L)
        val capped = observe(stream, maximumFile = 20L)
        capped.state shouldBe CurrentModelObservationState.CAPPED
        capped.observedBytes shouldBe 21L
        capped.sha256 shouldBe null
        stream.bytesRead shouldBe 21L
        stream.closes shouldBe 1
    }

    @Test
    fun `exact file and total payload boundaries succeed only when a one byte probe proves EOF`(): Unit = runBlocking {
        for (limit in listOf(2L, 3L)) {
            for (reported in listOf(0L, limit)) {
                val source = Source(payload(limit.toInt()), reported)
                val row = observe(source, maximumFile = limit, maximumTotal = limit)
                row.state shouldBe CurrentModelObservationState.OBSERVED
                row.sha256 shouldBe sha(source.bytes)
                source.bytesRead shouldBe limit
                val extra = Source(payload(limit.toInt() + 1), reported)
                val capped = observe(extra, maximumFile = limit, maximumTotal = limit)
                capped.state shouldBe CurrentModelObservationState.CAPPED
                capped.sha256 shouldBe null
                extra.bytesRead shouldBe limit + 1L
            }
        }
    }

    @Test
    fun `total budget includes partial reads and prevents reading a later known source`(): Unit = runBlocking {
        val first = Source(payload(6))
        val second = Source(payload(8), 0L)
        val third = Source(payload(1))
        val result = CurrentModelDiagnostics.observe(
            candidates(first, second, third),
            maximumFileBytes = 16L,
            maximumTotalBytes = 10L,
        )

        result.files.map { it.state } shouldBe listOf(
            CurrentModelObservationState.OBSERVED,
            CurrentModelObservationState.CAPPED,
            CurrentModelObservationState.CAPPED,
        )
        first.bytesRead + second.bytesRead + third.bytesRead shouldBe 11L
        second.bytesRead shouldBe 5L
        third.opens shouldBe 0
    }

    @Test
    fun `ordinary failure also consumes the bytes already read from total budget`(): Unit = runBlocking {
        val first = Source(payload(6)).apply { closeFailure = IOException("close") }
        val second = Source(payload(5))
        val result = CurrentModelDiagnostics.observe(
            candidates(first, second),
            maximumFileBytes = 16L,
            maximumTotalBytes = 10L,
        )
        result.files.map { it.state } shouldBe
            listOf(CurrentModelObservationState.UNREADABLE, CurrentModelObservationState.CAPPED)
        first.bytesRead shouldBe 6L
        second.opens shouldBe 0
    }

    @Test
    fun `stream buffer never requests more than sixty four kibibytes`(): Unit = runBlocking {
        val source = Source(payload(196_609))
        val result = observe(source, maximumFile = 300_000L, maximumTotal = 600_000L)
        result.state shouldBe CurrentModelObservationState.OBSERVED
        source.largestRequestedRead shouldBe 65_536
        result.sha256 shouldBe sha(source.bytes)
    }

    @Test
    fun `missing and unsupported metadata do not open or fingerprint a stream`(): Unit = runBlocking {
        for (kind in listOf(ModelDiagnosticSourceKind.MISSING, ModelDiagnosticSourceKind.UNSUPPORTED)) {
            val source = Source(payload(4)).apply { initialMetadata = metadata(kind = kind) }
            val row = observe(source)
            row.state shouldBe if (kind == ModelDiagnosticSourceKind.MISSING) {
                CurrentModelObservationState.MISSING
            } else {
                CurrentModelObservationState.UNSUPPORTED_FILE
            }
            row.sha256 shouldBe null
            source.opens shouldBe 0
        }
    }

    @Test
    fun `thirty two rows are bounded and thirty three rows cause no source calls`(): Unit = runBlocking {
        val accepted = List(32) { Source(payload(1)) }
        val result = CurrentModelDiagnostics.observe(
            candidates(*accepted.toTypedArray()),
            maximumFileBytes = 2L,
            maximumTotalBytes = 64L,
        )
        result.files.size shouldBe 32
        result.files.all { it.state == CurrentModelObservationState.OBSERVED } shouldBe true
        val rejected = List(33) { Source(payload(1)) }
        CurrentModelDiagnostics.observe(candidates(*rejected.toTypedArray())).let {
            it.selectionState shouldBe CurrentModelSelectionState.LIMIT_EXCEEDED
            it.files shouldBe emptyList()
        }
        rejected.sumOf { it.opens + it.metadataReads } shouldBe 0
    }

    @Test
    fun `serialized rows contain no descriptor names metadata tokens or exception messages`(): Unit = runBlocking {
        val source = Source(payload(11)).apply { initialMetadata = metadata(length = 11L, stamp = PRIVATE_CANARY) }
        val result = CurrentModelDiagnostics.observe(candidates(source))
        val encoded = Json { encodeDefaults = true }.encodeToString(result)
        encoded.contains(PRIVATE_CANARY) shouldBe false
        encoded.contains("CURRENT_DISK_CANDIDATES_ONLY") shouldBe true
        encoded.contains("ENCODED_BYTES_SHA256") shouldBe true
        result.digestEncoding shouldBe CurrentModelDigestEncoding.ENCODED_BYTES_SHA256
        result.candidateOrderNotGuaranteed shouldBe true
        val failing = Source(payload(11)).apply { readFailure = IOException(PRIVATE_CANARY) }
        Json.encodeToString(CurrentModelDiagnostics.observe(candidates(failing))).contains(PRIVATE_CANARY) shouldBe
            false
    }

    @Test
    fun `unsafe digest strings cannot be placed in an exported observation`() {
        shouldThrow<IllegalArgumentException> {
            CurrentModelFileObservation(
                CurrentModelRole.DETECTOR_BIN,
                CurrentModelLocation.APP_DOWNLOADED,
                CurrentModelObservationState.OBSERVED,
                false,
                CurrentModelStabilityCheck.LOCAL_FILE_ATTRIBUTES,
                observedBytes = 1L,
                sha256 = PRIVATE_CANARY,
            )
        }
    }

    @Test
    fun `exact local file is read without modifying bytes or metadata`(): Unit = runBlocking {
        val root = Files.createDirectory(temporary.resolve("models")).toFile()
        val file = File(root, "dbnet.param").apply { writeBytes(payload(19)) }
        Files.setLastModifiedTime(file.toPath(), FileTime.fromMillis(1_600_000_000_000L))
        val modified = Files.getLastModifiedTime(file.toPath())
        val row = observe(CurrentModelDiagnosticSources.exactLocalSource(root, file.name))
        row.state shouldBe CurrentModelObservationState.OBSERVED
        row.stabilityCheck shouldBe CurrentModelStabilityCheck.LOCAL_FILE_ATTRIBUTES
        row.sha256 shouldBe sha(file.readBytes())
        Files.getLastModifiedTime(file.toPath()) shouldBe modified
        root.list()!!.toSet() shouldBe setOf("dbnet.param")
    }

    @Test
    fun `exact local path cannot escape into a sibling or open a directory as model bytes`(): Unit = runBlocking {
        val root = Files.createDirectory(temporary.resolve("models")).toFile()
        val sentinel = temporary.resolve("sentinel.bin").toFile().apply { writeBytes(payload(7)) }
        val before = sentinel.readBytes()
        observe(CurrentModelDiagnosticSources.exactLocalSource(root, "../sentinel.bin")).state shouldBe
            CurrentModelObservationState.UNSUPPORTED_FILE
        sentinel.readBytes().contentEquals(before) shouldBe true
        Files.createDirectory(root.toPath().resolve("dbnet.param"))
        observe(CurrentModelDiagnosticSources.exactLocalSource(root, "dbnet.param")).state shouldBe
            CurrentModelObservationState.UNSUPPORTED_FILE
    }

    @Test
    fun `local post close metadata mutation invalidates a fully read candidate`(): Unit = runBlocking {
        val root = Files.createDirectory(temporary.resolve("models")).toFile()
        val file = File(root, "dbnet.param").apply { writeBytes(payload(19)) }
        Files.setLastModifiedTime(file.toPath(), FileTime.fromMillis(1_600_000_000_000L))
        val original = CurrentModelDiagnosticSources.exactLocalSource(root, file.name)
        val source = object : ModelDiagnosticSource {
            override fun metadata() = original.metadata()
            override fun open(): InputStream = object : FilterInputStream(original.open()) {
                override fun close() {
                    super.close()
                    Files.setLastModifiedTime(file.toPath(), FileTime.fromMillis(1_600_000_001_000L))
                }
            }
        }
        val row = observe(source)
        row.state shouldBe CurrentModelObservationState.CHANGED
        row.sha256 shouldBe null
    }

    @Test
    fun `downloaded param candidate wins even when its bin is missing`(): Unit = runBlocking {
        val param = Source(payload(2))
        var sourceQueries = 0
        val selected = select(
            downloaded = directory("manga_det_v03.ncnn.param" to param),
            source = {
                sourceQueries++
                directory(
                    "manga_det_v03.ncnn.param" to Source(payload(3)),
                    "manga_det_v03.ncnn.bin" to Source(payload(3)),
                )
            },
        )
        selected.files.filter { it.role == CurrentModelRole.DETECTOR_PARAM }.single().let {
            it.location shouldBe CurrentModelLocation.APP_DOWNLOADED
            assertSame(param, it.source)
        }
        selected.files.filter { it.role == CurrentModelRole.DETECTOR_BIN }.single().let {
            it.location shouldBe CurrentModelLocation.APP_DOWNLOADED
            it.source shouldBe null
        }
        CurrentModelDiagnostics.observe(selected).files.single {
            it.role == CurrentModelRole.DETECTOR_BIN
        }.state shouldBe
            CurrentModelObservationState.MISSING
        // Other roles may still need the configured source; it must not replace the detector.
        sourceQueries shouldBe 1
    }

    @Test
    fun `all downloaded roles avoid querying source or private cache`() {
        val selected = select(
            downloaded = directory(
                "koharu_rfdetr_648.ncnn.param" to Source(payload(2)),
                "koharu_rfdetr_648.ncnn.bin" to Source(payload(2)),
                "manga_det_v03.ncnn.param" to Source(payload(2)),
                "manga_det_v03.ncnn.bin" to Source(payload(2)),
                "manga_rec_v03.ncnn.param" to Source(payload(2)),
                "manga_rec_v03.ncnn.bin" to Source(payload(2)),
                "mask_unet_s6.ncnn.param" to Source(payload(2)),
                "mask_unet_s6.ncnn.bin" to Source(payload(2)),
                "aot_1024.ncnn.param" to Source(payload(2)),
                "aot_1024.ncnn.bin" to Source(payload(2)),
            ),
            source = { error("No source listing should occur") },
            cache = { error("No cache access should occur") },
        )
        selected.files.size shouldBe 13
        selected.files.filter { it.role != CurrentModelRole.ALPHABET_ASSET }.all {
            it.location == CurrentModelLocation.APP_DOWNLOADED
        } shouldBe true
        selected.files.single { it.role == CurrentModelRole.OCR_MIXED_PARAM }.source shouldBe null
        selected.files.single { it.role == CurrentModelRole.OCR_NGRAM_BIN }.source shouldBe null
    }

    @Test
    fun `source OCR base and mixed share exactly the base bin and cache names`() {
        val base = Source(payload(2))
        val mixed = Source(payload(3))
        val bin = Source(payload(4))
        val ngram = Source(payload(5))
        val cacheNames = mutableListOf<String>()
        val selected = select(
            source = {
                directory(
                    "manga_rec_v03.ncnn.param" to base,
                    "manga_rec_v03_mixed.ncnn.param" to mixed,
                    "manga_rec_v03.ncnn.bin" to bin,
                    "manga_ngram_v03.bin" to ngram,
                )
            },
            cache = {
                ModelDiagnosticDirectory(emptyList(), exactSource = {
                    cacheNames += it
                    null
                })
            },
        )
        val sourceRows = selected.files.filter { it.location == CurrentModelLocation.SAF_SOURCE }
        assertSame(base, sourceRows.single { it.role == CurrentModelRole.OCR_BASE_PARAM }.source)
        assertSame(mixed, sourceRows.single { it.role == CurrentModelRole.OCR_MIXED_PARAM }.source)
        assertSame(bin, sourceRows.single { it.role == CurrentModelRole.OCR_BIN }.source)
        assertSame(ngram, sourceRows.single { it.role == CurrentModelRole.OCR_NGRAM_BIN }.source)
        cacheNames shouldBe listOf(
            "manga_rec_v03.ncnn.param",
            "manga_rec_v03.ncnn.bin",
            "manga_rec_v03_mixed.ncnn.param",
            "manga_ngram_v03.bin",
        )
        selected.files.count { it.location == CurrentModelLocation.PRIVATE_SAF_CACHE } shouldBe 4
    }

    @Test
    fun `multiple matching params disclose selection ambiguity instead of a definite resolver order`() {
        val first = Source(payload(2))
        val selected = select(
            downloaded = directory("manga_det_one.param" to first, "manga_det_two.param" to Source(payload(2))),
        )
        selected.selectionState shouldBe CurrentModelSelectionState.AMBIGUOUS
        selected.candidateOrderNotGuaranteed shouldBe true
        val detectorRows = selected.files.filter {
            it.role in
                listOf(CurrentModelRole.DETECTOR_PARAM, CurrentModelRole.DETECTOR_BIN)
        }
        detectorRows.size shouldBe 2
        detectorRows.all { it.selectionAmbiguous } shouldBe true
        assertSame(first, detectorRows.single { it.role == CurrentModelRole.DETECTOR_PARAM }.source)
        selected.files.filter { it.role == CurrentModelRole.ALPHABET_ASSET }.single().selectionAmbiguous shouldBe false
    }

    @Test
    fun `downloaded name pair after orphan param is preferred while keeping ambiguity`(): Unit = runBlocking {
        val orphan = Source(payload(2))
        val pairedParam = Source(payload(3))
        val pairedBin = Source(payload(4))
        val selected = select(
            downloaded = directory(
                "manga_det_orphan.param" to orphan,
                "manga_det_paired.param" to pairedParam,
                "manga_det_paired.bin" to pairedBin,
            ),
        )
        selected.selectionState shouldBe CurrentModelSelectionState.AMBIGUOUS
        selected.candidateOrderNotGuaranteed shouldBe true
        val detectorParam = selected.files.single { it.role == CurrentModelRole.DETECTOR_PARAM }
        val detectorBin = selected.files.single { it.role == CurrentModelRole.DETECTOR_BIN }
        detectorParam.location shouldBe CurrentModelLocation.APP_DOWNLOADED
        detectorBin.location shouldBe CurrentModelLocation.APP_DOWNLOADED
        detectorParam.selectionAmbiguous shouldBe true
        detectorBin.selectionAmbiguous shouldBe true
        assertSame(pairedParam, detectorParam.source)
        assertSame(pairedBin, detectorBin.source)
        listOf(orphan, pairedParam, pairedBin).sumOf { it.metadataReads + it.opens } shouldBe 0
        selected.files.single { it.role == CurrentModelRole.ALPHABET_ASSET }.selectionAmbiguous shouldBe false

        val observed = CurrentModelDiagnostics.observe(selected)
        observed.selectionState shouldBe CurrentModelSelectionState.AMBIGUOUS
        val observedParam = observed.files.single { it.role == CurrentModelRole.DETECTOR_PARAM }
        val observedBin = observed.files.single { it.role == CurrentModelRole.DETECTOR_BIN }
        observedParam.sha256 shouldBe sha(pairedParam.bytes)
        observedBin.sha256 shouldBe sha(pairedBin.bytes)
        orphan.metadataReads + orphan.opens shouldBe 0
    }

    @Test
    fun `source complete name pair is preferred after an orphan param and limits cache lookup`() {
        val orphan = Source(payload(2))
        val base = Source(payload(3))
        val bin = Source(payload(4))
        val mixed = Source(payload(5))
        var sourceQueries = 0
        val cacheNames = mutableListOf<String>()
        val selected = select(
            source = {
                sourceQueries++
                directory(
                    "manga_rec_v03.ncnn_orphan.param" to orphan,
                    "manga_rec_v03.ncnn.param" to base,
                    "manga_rec_v03.ncnn.bin" to bin,
                    "manga_rec_v03_mixed.ncnn.param" to mixed,
                )
            },
            cache = {
                ModelDiagnosticDirectory(
                    emptyList(),
                    exactSource = {
                        cacheNames += it
                        null
                    },
                )
            },
        )
        sourceQueries shouldBe 1
        selected.selectionState shouldBe CurrentModelSelectionState.AMBIGUOUS
        selected.candidateOrderNotGuaranteed shouldBe true
        val ocrRoles = setOf(
            CurrentModelRole.OCR_BASE_PARAM,
            CurrentModelRole.OCR_BIN,
            CurrentModelRole.OCR_MIXED_PARAM,
            CurrentModelRole.OCR_NGRAM_BIN,
        )
        val sourceRows = selected.files.filter {
            it.location == CurrentModelLocation.SAF_SOURCE && it.role in ocrRoles
        }
        sourceRows.size shouldBe 4
        sourceRows.all { it.selectionAmbiguous } shouldBe true
        assertSame(base, sourceRows.single { it.role == CurrentModelRole.OCR_BASE_PARAM }.source)
        assertSame(bin, sourceRows.single { it.role == CurrentModelRole.OCR_BIN }.source)
        assertSame(mixed, sourceRows.single { it.role == CurrentModelRole.OCR_MIXED_PARAM }.source)
        val cacheRows = selected.files.filter { it.location == CurrentModelLocation.PRIVATE_SAF_CACHE }
        cacheRows.size shouldBe 4
        cacheRows.all { it.selectionAmbiguous } shouldBe true
        cacheNames shouldBe listOf(
            "manga_rec_v03.ncnn.param",
            "manga_rec_v03.ncnn.bin",
            "manga_rec_v03_mixed.ncnn.param",
            "manga_ngram_v03.bin",
        )
        listOf(orphan, base, bin, mixed).sumOf { it.metadataReads + it.opens } shouldBe 0
        selected.files.single { it.role == CurrentModelRole.ALPHABET_ASSET }.selectionAmbiguous shouldBe false
    }

    @Test
    fun `name pair selection does not probe files or report an unsupported bin as valid`(): Unit = runBlocking {
        val orphan = Source(payload(2))
        val pairedParam = Source(payload(3))
        val unsupportedBin = Source(payload(4)).apply {
            initialMetadata = metadata(kind = ModelDiagnosticSourceKind.UNSUPPORTED)
        }
        val selected = select(
            downloaded = directory(
                "manga_det_orphan.param" to orphan,
                "manga_det_paired.param" to pairedParam,
                "manga_det_paired.bin" to unsupportedBin,
            ),
        )
        listOf(orphan, pairedParam, unsupportedBin).sumOf { it.metadataReads + it.opens } shouldBe 0

        val observed = CurrentModelDiagnostics.observe(selected)
        observed.selectionState shouldBe CurrentModelSelectionState.AMBIGUOUS
        observed.files.single { it.role == CurrentModelRole.DETECTOR_PARAM }.let {
            it.state shouldBe CurrentModelObservationState.OBSERVED
            it.selectionAmbiguous shouldBe true
            it.sha256 shouldBe sha(pairedParam.bytes)
        }
        observed.files.single { it.role == CurrentModelRole.DETECTOR_BIN }.let {
            it.state shouldBe CurrentModelObservationState.UNSUPPORTED_FILE
            it.selectionAmbiguous shouldBe true
            it.sha256 shouldBe null
        }
        orphan.metadataReads + orphan.opens shouldBe 0
        unsupportedBin.opens shouldBe 0
    }

    @Test
    fun `all source roles expose source and exact cache candidates within thirty two rows`() {
        var sourceQueries = 0
        val selected = select(
            source = {
                sourceQueries++
                directory(
                    "koharu_rfdetr_648.ncnn.param" to Source(payload(2)),
                    "koharu_rfdetr_648.ncnn.bin" to Source(payload(2)),
                    "manga_det_v03.ncnn.param" to Source(payload(2)),
                    "manga_det_v03.ncnn.bin" to Source(payload(2)),
                    "manga_rec_v03.ncnn.param" to Source(payload(2)),
                    "manga_rec_v03.ncnn.bin" to Source(payload(2)),
                    "manga_rec_v03_mixed.ncnn.param" to Source(payload(2)),
                    "manga_ngram_v03.bin" to Source(payload(2)),
                    "mask_unet_s6.ncnn.param" to Source(payload(2)),
                    "mask_unet_s6.ncnn.bin" to Source(payload(2)),
                    "aot_1024.ncnn.param" to Source(payload(2)),
                    "aot_1024.ncnn.bin" to Source(payload(2)),
                )
            },
        )
        selected.files.size shouldBe 25
        selected.files.count { it.location == CurrentModelLocation.SAF_SOURCE } shouldBe 12
        selected.files.count { it.location == CurrentModelLocation.PRIVATE_SAF_CACHE } shouldBe 12
        selected.files.count { it.location == CurrentModelLocation.APK_ASSET } shouldBe 1
        sourceQueries shouldBe 1
        selected.selectionState shouldBe CurrentModelSelectionState.COMPLETE
    }

    @Test
    fun `missing dedicated SAF cache directory reports MISSING cache rows without UNREADABLE or creation`(): Unit =
        runBlocking {
            val missingCache = temporary.resolve("saf-models").toFile()
            missingCache.exists() shouldBe false
            val param = Source(payload(2))
            val bin = Source(payload(3))
            val selected = select(
                source = {
                    directory(
                        "manga_det_v03.ncnn.param" to param,
                        "manga_det_v03.ncnn.bin" to bin,
                    )
                },
                cache = { CurrentModelDiagnosticSources.localCache(missingCache) },
            )

            selected.selectionState shouldBe CurrentModelSelectionState.COMPLETE
            val observed = CurrentModelDiagnostics.observe(selected)
            observed.selectionState shouldBe CurrentModelSelectionState.COMPLETE
            val cacheRows = observed.files.filter { it.location == CurrentModelLocation.PRIVATE_SAF_CACHE }
            cacheRows.size shouldBe 2
            cacheRows.all { it.state == CurrentModelObservationState.MISSING } shouldBe true
            observed.files.single {
                it.location == CurrentModelLocation.SAF_SOURCE && it.role == CurrentModelRole.DETECTOR_PARAM
            }.state shouldBe CurrentModelObservationState.OBSERVED
            missingCache.exists() shouldBe false

            observe(
                CurrentModelDiagnosticSources.exactLocalSource(missingCache, "manga_det_v03.ncnn.param"),
            ).state shouldBe
                CurrentModelObservationState.MISSING
            missingCache.exists() shouldBe false
        }

    @Test
    fun `non directory or symlink SAF cache directory reports UNSUPPORTED_FILE without failing selection`(): Unit =
        runBlocking {
            val blockedCache = temporary.resolve("saf-models-file").toFile().apply { writeBytes(payload(5)) }
            val selected = select(
                source = {
                    directory(
                        "manga_det_v03.ncnn.param" to Source(payload(2)),
                        "manga_det_v03.ncnn.bin" to Source(payload(3)),
                    )
                },
                cache = { CurrentModelDiagnosticSources.localCache(blockedCache) },
            )

            selected.selectionState shouldBe CurrentModelSelectionState.COMPLETE
            val observed = CurrentModelDiagnostics.observe(selected)
            observed.selectionState shouldBe CurrentModelSelectionState.COMPLETE
            val cacheRows = observed.files.filter { it.location == CurrentModelLocation.PRIVATE_SAF_CACHE }
            cacheRows.size shouldBe 2
            cacheRows.all { it.state == CurrentModelObservationState.UNSUPPORTED_FILE } shouldBe true
            observed.files.single {
                it.location == CurrentModelLocation.SAF_SOURCE && it.role == CurrentModelRole.DETECTOR_PARAM
            }.state shouldBe CurrentModelObservationState.OBSERVED
        }

    @Test
    fun `BYOM custom manga_ngram filename resolves OCR_NGRAM_BIN in SAF source and private cache`() {
        val selected = select(
            source = {
                directory(
                    "manga_rec_v03.ncnn.param" to Source(payload(2)),
                    "manga_rec_v03.ncnn.bin" to Source(payload(2)),
                    "manga_ngram_v03_custom.bin" to Source(payload(2)),
                )
            },
        )
        val ngramRows = selected.files.filter { it.role == CurrentModelRole.OCR_NGRAM_BIN }
        ngramRows.size shouldBe 2
        ngramRows.all {
            it.location == CurrentModelLocation.SAF_SOURCE ||
                it.location == CurrentModelLocation.PRIVATE_SAF_CACHE
        } shouldBe
            true
    }

    private suspend fun observe(
        source: ModelDiagnosticSource,
        maximumFile: Long = 1_000_000L,
        maximumTotal: Long = 2_000_000L,
    ) =
        CurrentModelDiagnostics.observe(
            candidates(source),
            maximumFileBytes = maximumFile,
            maximumTotalBytes = maximumTotal,
        ).files.single()

    private fun candidates(vararg sources: ModelDiagnosticSource) = ModelDiagnosticCandidates(
        selectionState = CurrentModelSelectionState.COMPLETE,
        candidateOrderNotGuaranteed = true,
        files = sources.map {
            ModelDiagnosticCandidate(CurrentModelRole.DETECTOR_BIN, CurrentModelLocation.SAF_SOURCE, it)
        },
    )

    private fun directory(vararg entries: Pair<String, ModelDiagnosticSource>) =
        ModelDiagnosticDirectory(entries.map { ModelDiagnosticNamedSource(it.first, it.second) })

    private fun select(
        downloaded: ModelDiagnosticDirectory = directory(),
        source: () -> ModelDiagnosticDirectory? = { null },
        cache: () -> ModelDiagnosticDirectory = { directory() },
    ) = CurrentModelDiagnosticSources.selectCandidates(
        downloaded = downloaded,
        sourceDirectory = source,
        privateCache = cache,
        alphabetSource = Source(payload(2)),
        layoutKeyword = "rfdetr",
        detectorKeyword = "manga_det",
        ocrBaseKeyword = "manga_rec_v03.ncnn",
        ocrMixedSuffix = "_mixed.ncnn.param",
        ocrNgramName = "manga_ngram_v03.bin",
        maskKeyword = "mask_unet",
        aotKeyword = "aot_1024",
    )

    private class Source(val bytes: ByteArray, length: Long = bytes.size.toLong()) : ModelDiagnosticSource {
        var initialMetadata = metadata(length = length)
        var afterMetadata: ModelDiagnosticMetadata? = null
        var metadataReads = 0
        var opens = 0
        var closes = 0
        var bytesRead = 0L
        var largestRequestedRead = 0
        var readFailure: Throwable? = null
        var closeFailure: Throwable? = null
        var invalidRead: Int? = null

        override fun metadata(): ModelDiagnosticMetadata {
            metadataReads++
            return if (metadataReads == 1) initialMetadata else afterMetadata ?: initialMetadata
        }

        override fun open(): InputStream {
            opens++
            val input = ByteArrayInputStream(bytes)
            return object : InputStream() {
                override fun read(): Int = error("Expected bounded bulk reads")
                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    largestRequestedRead = maxOf(largestRequestedRead, length)
                    readFailure?.let { throw it }
                    invalidRead?.let { return it }
                    return input.read(buffer, offset, length).also { if (it > 0) bytesRead += it }
                }

                override fun close() {
                    closes++
                    input.close()
                    closeFailure?.let { throw it }
                }
            }
        }
    }

    companion object {
        private const val PRIVATE_CANARY = "private-source-path-and-auth-canary"
        private fun payload(length: Int) = ByteArray(length) { ((it * 29 + 17) and 255).toByte() }
        private fun sha(
            bytes: ByteArray,
        ) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 0xff) }
        private fun metadata(
            kind: ModelDiagnosticSourceKind = ModelDiagnosticSourceKind.REGULAR,
            length: Long? = null,
            stamp: Any? = "same",
        ) =
            ModelDiagnosticMetadata(kind, length, stamp, CurrentModelStabilityCheck.PROVIDER_METADATA_ONLY)
    }
}
