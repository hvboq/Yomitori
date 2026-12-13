package eu.kanade.tachiyomi.data.translation

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import li.joye.yakuyomi.engine.DetectorConfigurationSnapshot
import li.joye.yakuyomi.engine.DetectorRuntimeSnapshot
import li.joye.yakuyomi.engine.EngineConfigurationSnapshot
import li.joye.yakuyomi.engine.EngineRuntimeSnapshot
import li.joye.yakuyomi.engine.InpainterConfigurationSnapshot
import li.joye.yakuyomi.engine.InpainterRuntimeSnapshot
import li.joye.yakuyomi.engine.OcrAlphabetSnapshot
import li.joye.yakuyomi.engine.OcrConfigurationSnapshot
import li.joye.yakuyomi.engine.OcrRuntimeSnapshot
import li.joye.yakuyomi.engine.RenderConfigurationSnapshot
import li.joye.yakuyomi.engine.RuntimeNetOptions
import li.joye.yakuyomi.engine.RuntimeNetSnapshot

/**
 * Export is a static field allowlist, independent of DTO serializers and runtime reflection.
 * New DTO fields require an explicit decision here before they can enter a document.
 */
internal fun EngineConfigurationSnapshot.toDiagnosticJson(): JsonObject = buildJsonObject {
    put("detector", detector.toDiagnosticJson())
    put("ocr", ocr.toDiagnosticJson())
    put("inpainter", inpainter.toDiagnosticJson())
    put("render", render.toDiagnosticJson())
}

internal fun EngineRuntimeSnapshot.toDiagnosticJson(): JsonObject = buildJsonObject {
    put("detector", detector.toDiagnosticJson())
    put("ocr", ocr?.toDiagnosticJson() ?: JsonNull)
    put("inpainter", inpainter.toDiagnosticJson())
    put("render", render.toDiagnosticJson())
    put("translatorPresent", translatorPresent)
    put("modelFileIdentity", modelFileIdentity.name)
}

internal fun PageDiagnosticSnapshot.toDiagnosticJson(): JsonObject {
    require(schemaVersion == 1) { "Unsupported diagnostic page schema" }
    return buildJsonObject {
        put("schemaVersion", schemaVersion)
        put("binding", binding.toDiagnosticJson())
        put("outcome", outcome.toDiagnosticJson())
        put("recordedAtEpochMs", recordedAtEpochMs)
        put("geometryStatus", geometryStatus.name)
        put("journal", journal?.toDiagnosticJson() ?: JsonNull)
    }
}

internal fun ReaderLocationDiagnostic.toDiagnosticJson(): JsonObject = buildJsonObject {
    val lookup = downloadLookup
    require(lookup.startedAtEpochMs >= 0 && lookup.finishedAtEpochMs >= 0) { "Invalid lookup observation time" }
    require((lookup.state == DiagnosticObservationState.AVAILABLE) == (lookup.value != null)) {
        "Invalid lookup observation"
    }
    put("actualLoaderKind", actualLoaderKind.name)
    put("actualSourceIsBuiltinHitomi", actualSourceIsBuiltinHitomi?.let(::JsonPrimitive) ?: JsonNull)
    put(
        "downloadLookup",
        buildJsonObject {
            put("startedAtEpochMs", lookup.startedAtEpochMs)
            put("finishedAtEpochMs", lookup.finishedAtEpochMs)
            put("state", lookup.state.name)
            put("value", lookup.value?.toDiagnosticJson() ?: JsonNull)
        },
    )
}

private fun DownloadLookupDiagnostic.toDiagnosticJson(): JsonObject {
    require(orderedCandidateNameSha256.size == 10) { "Invalid lookup candidate count" }
    require((rootState == DownloadLookupRootState.PRESENT) == (rootUriSha256 != null)) {
        "Invalid lookup root identity"
    }
    require((scanlatorState == DownloadLookupScanlatorState.NULL) == (scanlatorSha256 == null)) {
        "Invalid lookup scanlator identity"
    }
    require(readable == (firstReadableCandidateOrdinal != null) && (!readable || found)) {
        "Invalid lookup readability"
    }
    require(
        firstReadableCandidateOrdinal == null || firstReadableCandidateOrdinal in orderedCandidateNameSha256.indices,
    ) {
        "Invalid lookup candidate ordinal"
    }
    require(rootState != DownloadLookupRootState.ABSENT || (!found && !readable)) {
        "Invalid absent lookup root"
    }
    return buildJsonObject {
        put("rootState", rootState.name)
        put("rootUriSha256", rootUriSha256.optionalDiagnosticSha256())
        put("sourceFolderNameSha256", sourceFolderNameSha256.diagnosticSha256())
        put("mangaFolderNameSha256", mangaFolderNameSha256.diagnosticSha256())
        put("chapterNameSha256", chapterNameSha256.diagnosticSha256())
        put("chapterUrlSha256", chapterUrlSha256.diagnosticSha256())
        put("scanlatorState", scanlatorState.name)
        put("scanlatorSha256", scanlatorSha256.optionalDiagnosticSha256())
        put("disallowNonAscii", disallowNonAscii)
        put("orderedCandidateNameSha256", JsonArray(orderedCandidateNameSha256.map { it.diagnosticSha256() }))
        put("found", found)
        put("readable", readable)
        put("firstReadableCandidateOrdinal", firstReadableCandidateOrdinal?.let(::JsonPrimitive) ?: JsonNull)
    }
}

internal fun CurrentModelObservations.toDiagnosticJson(): JsonObject {
    require(schemaVersion == 1) { "Unsupported diagnostic model schema" }
    require(files.size <= CurrentModelDiagnostics.MAX_FILES) { "Too many diagnostic model observations" }
    return buildJsonObject {
        put("schemaVersion", schemaVersion)
        put("scope", scope.name)
        put("digestEncoding", digestEncoding.name)
        put("consistency", consistency.name)
        put("selectionState", selectionState.name)
        put("candidateOrderNotGuaranteed", candidateOrderNotGuaranteed)
        put("files", JsonArray(files.map { it.toDiagnosticJson() }))
    }
}

private fun DetectorConfigurationSnapshot.toDiagnosticJson(): JsonObject = buildJsonObject {
    put("minSideBits", minSideBits)
    put("segThresholdBits", segThresholdBits)
    put("dbnetInputSize", dbnetInputSize)
    put("detectUnsharp", detectUnsharp)
    put("dbBinThresholdBits", dbBinThresholdBits)
    put("dbBoxThresholdBits", dbBoxThresholdBits)
    put("dbUnclipRatioBits", dbUnclipRatioBits)
}

private fun DetectorRuntimeSnapshot.toDiagnosticJson(): JsonObject = buildJsonObject {
    put("configuration", configuration.toDiagnosticJson())
    put("requestedThreads", requestedThreads)
    put("serializeInference", serializeInference)
    put("lowPriority", lowPriority)
    put("net", net.toDiagnosticJson())
}

private fun OcrConfigurationSnapshot.toDiagnosticJson(): JsonObject = buildJsonObject {
    put("textHeight", textHeight)
    put("minTextLength", minTextLength)
    put("ignoreBubble", ignoreBubble)
    put("minProbBits", minProbBits)
    put("stripPad", stripPad)
    put("concurrent", concurrent)
    put("concurrency", concurrency)
    put("useBicubic", useBicubic)
    put("ocrUnsharp", ocrUnsharp)
    put("ncnnFp16Storage", ncnnFp16Storage)
    put("ncnnFp16Arith", ncnnFp16Arith)
    put("ncnnMixed", ncnnMixed)
    put("horizontalContextPolicy", horizontalContextPolicy.name)
    put("horizontalCropPolicy", horizontalCropPolicy.name)
}

private fun OcrRuntimeSnapshot.toDiagnosticJson(): JsonObject = buildJsonObject {
    put("configuration", configuration.toDiagnosticJson())
    put("variant", variant.name)
    put("requestedThreads", requestedThreads)
    put("alphabet", alphabet.toDiagnosticJson())
    put("net", net.toDiagnosticJson())
}

private fun OcrAlphabetSnapshot.toDiagnosticJson(): JsonObject = buildJsonObject {
    put("state", state.name)
    put("entryCount", entryCount)
    put("utf8Bytes", utf8Bytes?.let(::JsonPrimitive) ?: JsonNull)
    put("sha256", sha256.optionalDiagnosticSha256())
}

private fun InpainterConfigurationSnapshot.toDiagnosticJson(): JsonObject = buildJsonObject {
    put("method", method.name)
    put("tileSize", tileSize)
    put("maskDilateBits", maskDilateBits)
    put("bboxPad", bboxPad)
}

private fun InpainterRuntimeSnapshot.toDiagnosticJson(): JsonObject = buildJsonObject {
    put("configuration", configuration.toDiagnosticJson())
    put("requestedThreads", requestedThreads)
    put("net", net.toDiagnosticJson())
}

private fun RenderConfigurationSnapshot.toDiagnosticJson(): JsonObject = buildJsonObject {
    put("orientation", orientation.name)
    put("fontBorder", fontBorder)
    put("artStrokeRatioBits", artStrokeRatioBits)
    put("fontSizeMax", fontSizeMax)
    put("fontSizeMin", fontSizeMin)
    put("expandWBits", expandWBits)
    put("expandHBits", expandHBits)
    put("colTrim", colTrim)
    put("rowTrim", rowTrim)
    put("fontScaleBits", fontScaleBits)
    put("colorMode", colorMode.name)
    put("bgDark", bgDark)
    put("tateChuYoko", tateChuYoko)
}

private fun RuntimeNetSnapshot.toDiagnosticJson(): JsonObject = buildJsonObject {
    put("state", state.name)
    put("options", options?.toDiagnosticJson() ?: JsonNull)
}

private fun RuntimeNetOptions.toDiagnosticJson(): JsonObject = buildJsonObject {
    put("numThreads", numThreads)
    put("openmpBlocktime", openmpBlocktime)
    put("lightmode", lightmode)
    put("useWinogradConvolution", useWinogradConvolution)
    put("useWinograd23Convolution", useWinograd23Convolution)
    put("useWinograd43Convolution", useWinograd43Convolution)
    put("useWinograd63Convolution", useWinograd63Convolution)
    put("useSgemmConvolution", useSgemmConvolution)
    put("usePackingLayout", usePackingLayout)
    put("useFp16Packed", useFp16Packed)
    put("useFp16Storage", useFp16Storage)
    put("useFp16Arithmetic", useFp16Arithmetic)
    put("useBf16Storage", useBf16Storage)
    put("useBf16Packed", useBf16Packed)
    put("useInt8Inference", useInt8Inference)
    put("useInt8Packed", useInt8Packed)
    put("useInt8Storage", useInt8Storage)
    put("useInt8Arithmetic", useInt8Arithmetic)
    put("useLocalPoolAllocator", useLocalPoolAllocator)
    put("useMappedModelLoading", useMappedModelLoading)
    put("useA53A55OptimizedKernel", useA53A55OptimizedKernel)
    put("useVulkanCompute", useVulkanCompute)
}

private fun PageProcessingBinding.toDiagnosticJson(): JsonObject = buildJsonObject {
    put("pageNameSha256", pageNameSha256.diagnosticSha256())
    put("sourceSha256", sourceSha256.optionalDiagnosticSha256())
    put("displaySha256", displaySha256.diagnosticSha256())
    put("sourceTokenSha256", sourceTokenSha256.diagnosticSha256())
    put("journalRevision", journalRevision.optionalDiagnosticRevision())
    put("contextSha256", contextSha256.optionalDiagnosticSha256())
}

private fun PageProcessingOutcome.toDiagnosticJson(): JsonObject = buildJsonObject {
    put("reason", reason.name)
    put("counts", counts?.toDiagnosticJson() ?: JsonNull)
    put("pendingOcr", pendingOcr?.toDiagnosticJson() ?: JsonNull)
}

private fun PageProcessingCounts.toDiagnosticJson(): JsonObject = buildJsonObject {
    put("detectedLines", detectedLines?.let(::JsonPrimitive) ?: JsonNull)
    put("regions", regions)
    put("ocrPolicyKeptLines", ocrPolicyKeptLines)
    put("ocrPolicyKeptRegions", ocrPolicyKeptRegions)
    put("responseFilteredRegions", responseFilteredRegions)
    put("translatedRegions", translatedRegions)
    put("pendingRegions", pendingRegions)
}

private fun PageProcessingPendingOcr.toDiagnosticJson(): JsonObject = buildJsonObject {
    put("unrecognizedLines", unrecognizedLines)
    put("heldRecognizedLines", heldRecognizedLines)
}

private fun PageDiagnosticJournal.toDiagnosticJson(): JsonObject {
    require(progressSchemaVersion == 1) { "Unsupported diagnostic progress schema" }
    require(regions.size <= MAX_SUMMARY_REGIONS) { "Too many diagnostic regions" }
    var totalLines = 0
    regions.forEach { region ->
        require(region.lines.size <= MAX_SUMMARY_LINES - totalLines) { "Too many diagnostic lines" }
        totalLines += region.lines.size
    }
    return buildJsonObject {
        put("revision", revision.diagnosticRevision())
        put("baseRevision", baseRevision.optionalDiagnosticRevision())
        put("generation", generation)
        put("complete", complete)
        put("originalProvenance", originalProvenance.name)
        put("originalSha256", originalSha256.diagnosticSha256())
        put("originalLength", originalLength)
        put("previousOutputSha256", previousOutputSha256.diagnosticSha256())
        put("outputSha256", outputSha256.diagnosticSha256())
        put("outputLength", outputLength)
        put("rawMaskRecordedSha256", rawMaskRecordedSha256.diagnosticSha256())
        put("rawMaskRecordedLength", rawMaskRecordedLength)
        put("rawMaskExpectedEncoding", rawMaskExpectedEncoding.name)
        put("rawMaskValidation", rawMaskValidation.name)
        put("width", width)
        put("height", height)
        put("progressSchemaVersion", progressSchemaVersion)
        put("noTextDetected", noTextDetected)
        put("regions", JsonArray(regions.map { it.toDiagnosticJson() }))
    }
}

private fun PageDiagnosticRegion.toDiagnosticJson(): JsonObject = buildJsonObject {
    put("id", id)
    put("state", state.name)
    put("direction", direction.name)
    put("angleBits", angleBits)
    put("centerXBits", centerXBits)
    put("centerYBits", centerYBits)
    put("boxWidthBits", boxWidthBits)
    put("boxHeightBits", boxHeightBits)
    put("onArt", onArt)
    put("lines", JsonArray(lines.map { it.toDiagnosticJson() }))
}

private fun PageDiagnosticLine.toDiagnosticJson(): JsonObject {
    require(quad.size == 4) { "Invalid diagnostic line point count" }
    return buildJsonObject {
        put("lineIndex", lineIndex)
        put("quad", JsonArray(quad.map { it.toDiagnosticJson() }))
        put("scoreBits", scoreBits)
        put("direction", direction.name)
        put("intentionallyKept", intentionallyKept)
        put("hasRecognizedText", hasRecognizedText)
    }
}

private fun PageDiagnosticPoint.toDiagnosticJson(): JsonObject = buildJsonObject {
    put("xBits", xBits)
    put("yBits", yBits)
}

private fun CurrentModelFileObservation.toDiagnosticJson(): JsonObject {
    // Keep exactly the DTO constructor's consistency contract, without guessing selection policy.
    require(observedBytes == null || observedBytes >= 0L) { "Invalid diagnostic model byte count" }
    require(
        if (state == CurrentModelObservationState.OBSERVED) {
            observedBytes != null && sha256 != null
        } else {
            sha256 == null
        },
    ) { "Invalid diagnostic model observation" }
    return buildJsonObject {
        put("role", role.name)
        put("location", location.name)
        put("state", state.name)
        put("selectionAmbiguous", selectionAmbiguous)
        put("stabilityCheck", stabilityCheck.name)
        put("observedBytes", observedBytes?.let(::JsonPrimitive) ?: JsonNull)
        put("reportedLengthKnown", reportedLengthKnown)
        put("sha256", sha256.optionalDiagnosticSha256())
    }
}

private val diagnosticSha256Pattern = Regex("[a-f0-9]{64}")
private val diagnosticRevisionPattern = Regex("[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}")

private fun String.diagnosticSha256(): JsonPrimitive {
    require(diagnosticSha256Pattern.matches(this)) { "Invalid diagnostic digest" }
    return JsonPrimitive(this)
}

private fun String?.optionalDiagnosticSha256(): JsonElement = this?.diagnosticSha256() ?: JsonNull

private fun String.diagnosticRevision(): JsonPrimitive {
    require(diagnosticRevisionPattern.matches(this)) { "Invalid diagnostic revision" }
    return JsonPrimitive(this)
}

private fun String?.optionalDiagnosticRevision(): JsonElement = this?.diagnosticRevision() ?: JsonNull
