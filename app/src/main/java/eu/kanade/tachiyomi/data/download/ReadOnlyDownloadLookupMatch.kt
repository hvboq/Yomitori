package eu.kanade.tachiyomi.data.download

/** No provider mutator is accepted by this narrow probe. Errors propagate instead of meaning absent. */
internal data class ReadOnlyDownloadLookupMatch(val found: Boolean, val firstReadableCandidateOrdinal: Int?)

/** Same candidate-name order and URI deduplication as DownloadProvider.findChapterCandidates. */
internal fun <T, K> probeReadOnlyDownloadCandidates(
    orderedNames: List<String>,
    find: (String) -> T?,
    identity: (T) -> K,
    readable: (T) -> Boolean,
): ReadOnlyDownloadLookupMatch {
    val seen = mutableSetOf<K>()
    // Resolve all aliases before body probes, exactly like mapNotNull().distinctBy().firstOrNull().
    // A later provider lookup failure must not disappear merely because an earlier alias is readable.
    val candidates = orderedNames.mapIndexedNotNull { ordinal, name ->
        find(name)?.let { ordinal to it }
    }.filter { (_, candidate) -> seen.add(identity(candidate)) }
    val firstReadable = candidates.firstOrNull { (_, candidate) -> readable(candidate) }
    return ReadOnlyDownloadLookupMatch(candidates.isNotEmpty(), firstReadable?.first)
}
