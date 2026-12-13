package eu.kanade.tachiyomi.data.translation

import kotlinx.serialization.Serializable
import li.joye.yakuyomi.engine.PageProgress
import li.joye.yakuyomi.engine.RegionState

/**
 * A read-only view of an already bound historical record. This is not completion or resume
 * authority and contains neither the stored progress payload nor recognized/translated text.
 */
@Serializable
internal data class PageDiagnosticSnapshot(
    val schemaVersion: Int = 1,
    val binding: PageProcessingBinding,
    val outcome: PageProcessingOutcome,
    val recordedAtEpochMs: Long,
    val geometryStatus: PageDiagnosticGeometryStatus,
    val journal: PageDiagnosticJournal?,
)

@Serializable
internal enum class PageDiagnosticGeometryStatus { ABSENT, STORED_PROGRESS_VALIDATED }

@Serializable
internal enum class PageDiagnosticMaskEncoding { PNG, }

/** The recorded PNG digest has not been checked against the mask body by this query. */
@Serializable
internal enum class PageDiagnosticMaskValidation { METADATA_ONLY, }

@Serializable
internal enum class PageDiagnosticOriginalProvenance { EXACT_BYTES, LEGACY_REENCODED, WEBP_COMPATIBLE_UNKNOWN }

@Serializable
internal enum class PageDiagnosticRegionState { TRANSLATED, INTENTIONALLY_KEPT, OCR_PENDING }

@Serializable
internal enum class PageDiagnosticDirection { HORIZONTAL, VERTICAL }

/** All strings are checked digest/revision values or enums; names and URIs do not escape. */
@Serializable
internal data class PageDiagnosticJournal(
    val revision: String,
    val baseRevision: String?,
    val generation: Long,
    val complete: Boolean,
    val originalProvenance: PageDiagnosticOriginalProvenance,
    val originalSha256: String,
    val originalLength: Long,
    val previousOutputSha256: String,
    val outputSha256: String,
    val outputLength: Int,
    val rawMaskRecordedSha256: String,
    val rawMaskRecordedLength: Int,
    val rawMaskExpectedEncoding: PageDiagnosticMaskEncoding = PageDiagnosticMaskEncoding.PNG,
    val rawMaskValidation: PageDiagnosticMaskValidation = PageDiagnosticMaskValidation.METADATA_ONLY,
    val width: Int,
    val height: Int,
    val progressSchemaVersion: Int,
    val noTextDetected: Boolean,
    val regions: List<PageDiagnosticRegion>,
)

@Serializable
internal data class PageDiagnosticRegion(
    val id: Int,
    val state: PageDiagnosticRegionState,
    val direction: PageDiagnosticDirection,
    val angleBits: Int,
    val centerXBits: Int,
    val centerYBits: Int,
    val boxWidthBits: Int,
    val boxHeightBits: Int,
    val onArt: Boolean,
    val lines: List<PageDiagnosticLine>,
)

@Serializable
internal data class PageDiagnosticLine(
    val lineIndex: Int,
    val quad: List<PageDiagnosticPoint>,
    val scoreBits: Int,
    val direction: PageDiagnosticDirection,
    val intentionallyKept: Boolean,
    val hasRecognizedText: Boolean,
)

/** IEEE-754 raw bits preserve signed zero and do not re-round stored geometry through JSON floats. */
@Serializable
internal data class PageDiagnosticPoint(val xBits: Int, val yBits: Int)

/**
 * Only the opt-in diagnostic path performs the stricter progress decode. Ordinary historical UI
 * queries keep their previous acceptance rules. Image and mask bodies are never loaded here.
 */
internal object PageDiagnosticProjection {
    private const val MAX_IMAGE_BYTES = 192 * 1024 * 1024
    private val sha256 = Regex("[a-f0-9]{64}")
    private val revision = Regex("[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}")

    fun fromValidatedRecord(
        record: PageProcessingRecord,
        journal: PartialPageStore.State?,
    ): PageDiagnosticSnapshot {
        // Reuse the summary's fixed-schema scalar validation, not its serialized representation.
        // This prevents a future direct caller from exporting arbitrary strings through a binding.
        PageProcessingSummaryCodec.encode(record)
        require(record.binding.journalRevision == journal?.revision) { "Diagnostic journal binding changed" }
        val projected = journal?.let { state ->
            validateMetadata(record.binding, state)
            val progress = OcrProgressCodec.decode(state.progressPayload, state.width, state.height)
            projectJournal(state, progress)
        }
        return PageDiagnosticSnapshot(
            binding = record.binding,
            outcome = record.outcome,
            recordedAtEpochMs = record.recordedAtEpochMs,
            geometryStatus = if (projected == null) {
                PageDiagnosticGeometryStatus.ABSENT
            } else {
                PageDiagnosticGeometryStatus.STORED_PROGRESS_VALIDATED
            },
            journal = projected,
        )
    }

    private fun validateMetadata(binding: PageProcessingBinding, state: PartialPageStore.State) {
        require(
            revision.matches(state.revision) && state.baseRevision?.let(revision::matches) != false &&
                state.generation >= 1 &&
                listOf(
                    state.original.sha256,
                    state.previousOutputSha256,
                    state.outputSha256,
                    state.rawMaskSha256,
                ).all(sha256::matches) &&
                state.original.length in 1..MAX_IMAGE_BYTES.toLong() &&
                state.outputLength in 1..MAX_IMAGE_BYTES && state.rawMaskLength in 33..MAX_IMAGE_BYTES,
        ) { "Invalid diagnostic journal metadata" }
        require(
            binding.pageNameSha256 == PartialPageStore.sha256(state.pageName.toByteArray(Charsets.UTF_8)) &&
                binding.sourceSha256 == state.original.sha256 && binding.displaySha256 == state.outputSha256,
        ) { "Diagnostic journal does not match the verified page" }
        // State.complete and summary counts remain historical observations. Do not infer either
        // from progress.hasPending or force line counts to match a later split/grouping stage.
    }

    private fun projectJournal(state: PartialPageStore.State, progress: PageProgress): PageDiagnosticJournal =
        PageDiagnosticJournal(
            revision = state.revision,
            baseRevision = state.baseRevision,
            generation = state.generation,
            complete = state.complete,
            originalProvenance = when (state.original.provenance) {
                PartialPageStore.OriginalProvenance.EXACT_BYTES -> PageDiagnosticOriginalProvenance.EXACT_BYTES
                PartialPageStore.OriginalProvenance.LEGACY_REENCODED ->
                    PageDiagnosticOriginalProvenance.LEGACY_REENCODED
                PartialPageStore.OriginalProvenance.WEBP_COMPATIBLE_UNKNOWN ->
                    PageDiagnosticOriginalProvenance.WEBP_COMPATIBLE_UNKNOWN
            },
            originalSha256 = state.original.sha256,
            originalLength = state.original.length,
            previousOutputSha256 = state.previousOutputSha256,
            outputSha256 = state.outputSha256,
            outputLength = state.outputLength,
            rawMaskRecordedSha256 = state.rawMaskSha256,
            rawMaskRecordedLength = state.rawMaskLength,
            width = progress.width,
            height = progress.height,
            progressSchemaVersion = progress.schemaVersion,
            noTextDetected = progress.noTextDetected,
            regions = progress.regions.map { region ->
                PageDiagnosticRegion(
                    id = region.id,
                    state = when (region.state) {
                        RegionState.TRANSLATED -> PageDiagnosticRegionState.TRANSLATED
                        RegionState.INTENTIONALLY_KEPT -> PageDiagnosticRegionState.INTENTIONALLY_KEPT
                        RegionState.OCR_PENDING -> PageDiagnosticRegionState.OCR_PENDING
                    },
                    direction = direction(region.direction),
                    angleBits = region.angle.toRawBits(),
                    centerXBits = region.cx.toRawBits(),
                    centerYBits = region.cy.toRawBits(),
                    boxWidthBits = region.boxW.toRawBits(),
                    boxHeightBits = region.boxH.toRawBits(),
                    onArt = region.onArt,
                    lines = region.lines.mapIndexed { index, line ->
                        PageDiagnosticLine(
                            lineIndex = index,
                            quad = line.quad.map { PageDiagnosticPoint(it.x.toRawBits(), it.y.toRawBits()) },
                            scoreBits = line.score.toRawBits(),
                            direction = direction(line.direction),
                            intentionallyKept = line.intentionallyKept,
                            hasRecognizedText = line.text.isNotBlank(),
                        )
                    },
                )
            },
        )

    private fun direction(value: String): PageDiagnosticDirection = when (value) {
        "h" -> PageDiagnosticDirection.HORIZONTAL
        "v" -> PageDiagnosticDirection.VERTICAL
        else -> error("Invalid diagnostic direction")
    }
}
