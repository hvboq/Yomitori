package eu.kanade.tachiyomi.ui.capture

import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.util.lang.compareToCaseInsensitiveNaturalOrder
import java.util.Locale

internal fun isCapturedImage(name: String?): Boolean {
    if (name.isNullOrEmpty() || name.startsWith('.')) return false
    return name.substringAfterLast('.', "").lowercase(Locale.US) in captureImageExtensions
}

private val captureImageExtensions = setOf("png", "jpg", "jpeg", "webp")
private val rankedPage = Regex("""(.+[!~])([a-z]+)\.png""")

internal fun sortedCapturePages(files: Array<out UniFile>): List<UniFile> = files
    .filter { it.isFile && isCapturedImage(it.name) }
    .sortedWith { a, b -> a.name.orEmpty().compareToCaseInsensitiveNaturalOrder(b.name.orEmpty()) }

/** '!' sorts before a file extension, '~' after it. The reader keeps opening the original paths. */
internal fun insertedCaptureName(left: String?, right: String?, reserved: (String) -> Boolean): String {
    val previous = left?.let(rankedPage::matchEntire)?.groupValues
    val next = right?.let(rankedPage::matchEntire)?.groupValues
    val prefixes = listOfNotNull(
        previous?.get(1),
        next?.get(1),
        left?.let { it.substringBeforeLast('.') + "~" },
        right?.let { it.substringBeforeLast('.') + "!" },
        left?.let { "$it~" }, // Two legacy pages can share a stem and differ only in extension.
    ).distinct()
    for (prefix in prefixes) {
        var lower = previous?.takeIf { it[1] == prefix }?.get(2).orEmpty()
        val upper = next?.takeIf { it[1] == prefix }?.get(2)
        while (true) {
            lower = rankBetween(lower, upper) ?: break
            val name = "$prefix$lower.png"
            // Leave room in a provider's 255-byte component for the page's material filenames.
            if (name.toByteArray().size > 200 ||
                (left != null && left.compareToCaseInsensitiveNaturalOrder(name) >= 0) ||
                (right != null && name.compareToCaseInsensitiveNaturalOrder(right) >= 0)
            ) {
                break
            }
            if (!reserved(name)) return name
        }
    }
    throw java.io.IOException("No available capture filename at this position")
}

private fun rankBetween(lower: String, upper: String?): String? = buildString {
    var bounded = upper != null
    while (true) {
        val low = lower.getOrNull(length)?.minus('a') ?: 0
        val high = if (bounded) (upper?.getOrNull(length)?.minus('a') ?: 0) else 26
        if (low > high || (bounded && length >= requireNotNull(upper).length)) return null
        if (high - low > 1) {
            append('a' + (low + high) / 2)
            break
        }
        append('a' + low)
        if (low < high) bounded = false
    }
}
