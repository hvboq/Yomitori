package eu.kanade.tachiyomi.data.translation

import java.security.MessageDigest

/** The existing Reader loader at capture time; this is not the result of a fresh download lookup. */
internal enum class ReaderLoaderKind { ONLINE_CACHE, DOWNLOADED, LOCAL_DIRECTORY, TRANSLATING_WRAPPER, OTHER }

internal enum class DownloadLookupRootState { PRESENT, ABSENT }

internal enum class DownloadLookupScanlatorState { NULL, BLANK, VALUE }

/**
 * Only safe observations cross this boundary. The source Boolean comes from the source object
 * already owned by ChapterLoader. A fresh lookup does not replace or recreate that loader.
 */
internal data class ReaderLocationDiagnostic(
    val actualLoaderKind: ReaderLoaderKind,
    val actualSourceIsBuiltinHitomi: Boolean?,
    val downloadLookup: DiagnosticObservation<DownloadLookupDiagnostic>,
)

/**
 * Fresh filesystem lookup using the Reader's captured source and metadata, not loader-creation
 * history. All digests are SHA-256 of exactly the named String's UTF-8 bytes, without Unicode,
 * case, separator, percent-escape, or URI normalization. rootUriSha256 hashes UniFile.uri.toString:
 * it identifies a provider URI representation, not a canonical physical filesystem path.
 * Folder and candidate digests hash the exact DownloadProvider-generated names. Chapter name,
 * URL and scanlator digests hash their input metadata, not image bytes or a Source data-class dump.
 * NULL scanlator has no digest; BLANK preserves the digest of the actual blank String.
 * Candidate order and duplicates are preserved. The ordinal is the first readable candidate after
 * the normal resolver's URI deduplication; found alone does not imply a readable page.
 * ABSENT means the read-only peek returned no existing downloads directory, without guessing why.
 */
internal data class DownloadLookupDiagnostic(
    val rootState: DownloadLookupRootState,
    val rootUriSha256: String?,
    val sourceFolderNameSha256: String,
    val mangaFolderNameSha256: String,
    val chapterNameSha256: String,
    val chapterUrlSha256: String,
    val scanlatorState: DownloadLookupScanlatorState,
    val scanlatorSha256: String?,
    val disallowNonAscii: Boolean,
    val orderedCandidateNameSha256: List<String>,
    val found: Boolean,
    val readable: Boolean,
    val firstReadableCandidateOrdinal: Int?,
)

internal fun diagnosticLookupStringSha256(value: String): String = MessageDigest.getInstance("SHA-256")
    .digest(value.toByteArray(Charsets.UTF_8))
    .joinToString("") { "%02x".format(it) }
