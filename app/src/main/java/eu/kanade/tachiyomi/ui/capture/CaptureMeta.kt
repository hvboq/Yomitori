package eu.kanade.tachiyomi.ui.capture

import android.content.ContentResolver
import android.content.Context
import android.provider.OpenableColumns
import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.data.translation.LocalChapterStorage
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONException
import org.json.JSONObject
import tachiyomi.source.local.LocalSource
import tachiyomi.source.local.io.LocalSourcePath
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardOpenOption

/**
 * Yakuyomi 擷取：**整章一個** meta 檔（放章夾內、`.` 開頭隱藏、非圖副檔名 → LocalSource 掃描會略過），
 * 取代先前每頁一個零散 `NNN.url` sidecar。記每頁截圖當下的網址，供確認頁重截 / 插入時開回原頁。
 *
 * 格式（Android 內建 `org.json`，無新依賴）：
 * ```
 * { "pages": { "001": { "url": "..." }, "002": { "url": "..." } } }
 * ```
 * key＝頁碼 basename 字串（`001`）；value 是物件（現在只 `url`，**預留**未來欄位）。
 *
 * 目標：章夾裡只有 `NNN.png` + **一個** `.yakuyomi_meta.json`，不再有一堆 `.url`。
 * 相容：讀不到 meta 的頁 fallback 讀舊 `NNN.url` sidecar（既有那批不用重截）。
 */
const val CAPTURE_META_FILE = ".yakuyomi_meta.json"
internal const val MAX_CAPTURE_META_BYTES = 2 * 1024 * 1024

private const val PREVIOUS_CAPTURE_META = "$CAPTURE_META_FILE.previous"

/**
 * Allows only `http` / `https` URLs with a non-blank host and zero ASCII control characters.
 * Uses OkHttp's pure-JVM [toHttpUrlOrNull] parser so both Android runtime and JVM unit tests share identical checks.
 */
internal fun sanitizeCaptureWebUrl(raw: String?): String? {
    if (raw.isNullOrBlank()) return null
    if (raw.any { it.code in 0x00..0x1F || it.code == 0x7F }) return null
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return null
    val parsed = trimmed.toHttpUrlOrNull() ?: return null
    if (parsed.scheme != "http" && parsed.scheme != "https") return null
    if (parsed.host.isBlank()) return null
    return trimmed
}

/**
 * Normalizes address-bar input: accepts valid `http(s)` URLs directly, prepends `https://` for bare
 * hostnames/host:port inputs, and rejects explicit non-HTTP(S) schemes (`javascript:`, `file://`,
 * `content://`, `data:`, `intent://`, etc.).
 */
internal fun normalizeCaptureAddressInput(raw: String?): String? {
    if (raw.isNullOrBlank()) return null
    if (raw.any { it.code in 0x00..0x1F || it.code == 0x7F }) return null
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return null
    sanitizeCaptureWebUrl(trimmed)?.let { return it }
    if ("://" in trimmed) return null
    val colon = trimmed.indexOf(':')
    if (colon > 0) {
        val beforeColon = trimmed.substring(0, colon)
        val afterColon = trimmed.substring(colon + 1)
        val portCandidate = afterColon.substringBefore('/')
        val looksLikeHostPort = portCandidate.isNotEmpty() &&
            portCandidate.all(Char::isDigit) &&
            ('.' in beforeColon || beforeColon.equals("localhost", ignoreCase = true))
        if (!looksLikeHostPort && beforeColon.all { it.isLetterOrDigit() || it == '+' || it == '-' || it == '.' }) {
            return null
        }
    }
    return sanitizeCaptureWebUrl("https://$trimmed")
}

internal enum class CaptureWebNavigationDecision {
    ALLOW_DEFAULT,
    LOAD_MAIN_FRAME,
    BLOCK,
}

internal fun decideCaptureWebViewNavigation(
    url: String?,
    isForMainFrame: Boolean,
    method: String? = "GET",
    currentMainUrl: String? = null,
): CaptureWebNavigationDecision {
    val safeUrl = sanitizeCaptureWebUrl(url) ?: return CaptureWebNavigationDecision.BLOCK
    if (!isForMainFrame) return CaptureWebNavigationDecision.ALLOW_DEFAULT
    if (!method.isNullOrBlank() && !method.equals("GET", ignoreCase = true)) {
        return CaptureWebNavigationDecision.ALLOW_DEFAULT
    }
    return if (safeUrl != currentMainUrl) {
        CaptureWebNavigationDecision.LOAD_MAIN_FRAME
    } else {
        CaptureWebNavigationDecision.ALLOW_DEFAULT
    }
}

internal fun UniFile.metadataBytes(parent: UniFile, expectedName: String): ByteArray {
    LocalChapterStorage.requireContainedFile(
        parent,
        this,
        expectedName = expectedName,
        allowDotFile = true,
        message = "Invalid capture metadata file: $expectedName",
    )
    val expectedSize = length()
    if (expectedSize > MAX_CAPTURE_META_BYTES) {
        throw IOException("Capture metadata exceeds maximum size ($MAX_CAPTURE_META_BYTES bytes)")
    }
    val input = LocalChapterStorage.openInputStreamNoFollow(this)
        ?: throw IOException("Cannot open capture metadata: $expectedName")
    return input.use { LocalSource.readBoundedMetadataBytes(it, MAX_CAPTURE_META_BYTES) }.also {
        if (expectedSize > 0 && expectedSize != it.size.toLong()) throw IOException("Incomplete capture metadata")
    }
}

/** Two matching prefixes from an unknown-size stream do not establish that a malformed document ends there. */
private fun UniFile.confirmsRead(
    parent: UniFile,
    expectedName: String,
    context: Context?,
    bytes: ByteArray,
    parsed: Boolean = false,
): Boolean {
    if (!metadataBytes(parent, expectedName).contentEquals(bytes)) return false
    if (parsed) return true
    val size = length()
    if (size > 0 || uri.scheme == ContentResolver.SCHEME_FILE) return size == bytes.size.toLong()
    if (bytes.isNotEmpty() || context == null || uri.scheme != ContentResolver.SCHEME_CONTENT) return false
    // UniFile returns zero both for a declared empty file and for a null size.
    return context.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use {
        val index = it.getColumnIndex(OpenableColumns.SIZE)
        index >= 0 && it.moveToFirst() && !it.isNull(index) && it.getLong(index) == 0L
    } == true
}

private fun document(bytes: ByteArray): JSONObject =
    JSONObject(bytes.toString(Charsets.UTF_8)).also { it.getJSONObject("pages") }

private fun UniFile.exactFile(name: String, existing: UniFile?): UniFile {
    if (!LocalSourcePath.isSafeWriteTarget(this, name, allowDotFile = true)) {
        throw IOException("Unsafe capture metadata write target: $name")
    }
    val file = existing ?: requireNotNull(createFile(name)).also { check(it.length() == 0L) }
    LocalChapterStorage.requireContainedFile(this, file, expectedName = name, allowDotFile = true)
    return file
}

private fun UniFile.writeVerified(parent: UniFile, expectedName: String, context: Context?, bytes: ByteArray) {
    check(bytes.size <= MAX_CAPTURE_META_BYTES) {
        "Capture metadata exceeds maximum size ($MAX_CAPTURE_META_BYTES bytes)"
    }
    val output = when {
        context != null -> checkNotNull(
            LocalChapterStorage.openTruncatingOutputStream(context, parent, this, expectedName, allowDotFile = true),
        ) { "Cannot open output stream for $uri" }
        uri.scheme == ContentResolver.SCHEME_FILE -> {
            LocalChapterStorage.requireContainedFile(parent, this, expectedName, allowDotFile = true)
            Files.newOutputStream(
                File(filePath ?: requireNotNull(uri.path)).toPath(),
                StandardOpenOption.WRITE,
                StandardOpenOption.TRUNCATE_EXISTING,
                LinkOption.NOFOLLOW_LINKS,
            )
        }
        else -> {
            LocalChapterStorage.requireContainedFile(parent, this, expectedName, allowDotFile = true)
            openOutputStream()
        }
    }
    output.use { it.write(bytes) }
    check(metadataBytes(parent, expectedName).contentEquals(bytes)) { "Could not verify capture metadata" }
}

private fun UniFile.publishMetadata(
    parent: UniFile,
    expectedName: String,
    context: Context?,
    bytes: ByteArray,
    recovery: UniFile?,
    recoveryName: String,
    rollback: ByteArray?,
) {
    try {
        writeVerified(parent, expectedName, context, bytes)
    } catch (failure: Exception) {
        // A provider can truncate before throwing. Leave the recovery document if restoration also fails.
        if (rollback != null) {
            runCatching { writeVerified(parent, expectedName, context, rollback) }
                .onSuccess {
                    LocalChapterStorage.deleteContainedFile(parent, recovery, recoveryName, allowDotFile = true)
                }
        }
        throw failure
    }
    LocalChapterStorage.deleteContainedFile(parent, recovery, recoveryName, allowDotFile = true)
}

private fun parsePagesJsonMap(bytes: ByteArray): MutableMap<String, String>? {
    val root = try {
        Json.parseToJsonElement(bytes.toString(Charsets.UTF_8)) as? JsonObject ?: return null
    } catch (_: Exception) {
        return null
    }
    val pages = root["pages"] as? JsonObject ?: return null
    val result = mutableMapOf<String, String>()
    for ((key, value) in pages) {
        val pageObj = value as? JsonObject ?: continue
        val url = (pageObj["url"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        sanitizeCaptureWebUrl(url)?.let { result[key] = it }
    }
    return result
}

private fun parseBookUrlFromJsonBytes(bytes: ByteArray): String? {
    val root = try {
        Json.parseToJsonElement(bytes.toString(Charsets.UTF_8)) as? JsonObject ?: return null
    } catch (_: Exception) {
        return null
    }
    val url = (root["url"] as? JsonPrimitive)?.takeIf { it.isString }?.content
    return url.bookUrl()
}

private fun isValidBookJsonObject(bytes: ByteArray): Boolean = try {
    Json.parseToJsonElement(bytes.toString(Charsets.UTF_8)) is JsonObject
} catch (_: Exception) {
    false
}

/** Read-only review can use the previous document while a provider is replacing the primary. */
fun readMeta(dir: UniFile): MutableMap<String, String> {
    for (name in listOf(CAPTURE_META_FILE, PREVIOUS_CAPTURE_META)) {
        val bytes = try {
            dir.findFile(name)?.metadataBytes(dir, name)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        } ?: continue
        parsePagesJsonMap(bytes)?.let { return it }
    }
    return mutableMapOf()
}

/** Publish a byte-verified recovery copy before opening an existing URL map for truncation. */
private fun editMeta(context: Context, dir: UniFile, edit: (JSONObject) -> Boolean): Boolean = try {
    if (!LocalSourcePath.isSafeWriteTarget(dir, CAPTURE_META_FILE, allowDotFile = true) ||
        !LocalSourcePath.isSafeWriteTarget(dir, PREVIOUS_CAPTURE_META, allowDotFile = true)
    ) {
        return false
    }
    val files = requireNotNull(dir.listFiles()) { "Cannot inspect capture metadata" }
    val primary = files.firstOrNull { it.name == CAPTURE_META_FILE }
    val backup = files.firstOrNull { it.name == PREVIOUS_CAPTURE_META }
    var fromBackup = primary == null && backup != null
    var previous =
        (primary ?: backup)?.metadataBytes(dir, if (primary != null) CAPTURE_META_FILE else PREVIOUS_CAPTURE_META)
            ?: JSONObject().put("pages", JSONObject()).toString().toByteArray()
    val root = try {
        document(previous)
    } catch (invalid: JSONException) {
        if (primary == null || backup == null || !primary.confirmsRead(dir, CAPTURE_META_FILE, context, previous)) {
            throw invalid
        }
        previous = backup.metadataBytes(dir, PREVIOUS_CAPTURE_META)
        fromBackup = true
        document(previous)
    }
    val changed = edit(root)
    if (changed || fromBackup) {
        val recovery = dir.exactFile(PREVIOUS_CAPTURE_META, backup)
        if (!fromBackup) recovery.writeVerified(dir, PREVIOUS_CAPTURE_META, context, previous)
        dir.exactFile(CAPTURE_META_FILE, primary).publishMetadata(
            parent = dir,
            expectedName = CAPTURE_META_FILE,
            context = context,
            bytes = if (changed) root.toString().toByteArray() else previous,
            recovery = recovery,
            recoveryName = PREVIOUS_CAPTURE_META,
            rollback = previous,
        )
    }
    true
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (_: Exception) {
    false
}

internal fun updateMetaUrls(context: Context, dir: UniFile, urls: Map<String, String?>): Boolean =
    editMeta(context, dir) { root ->
        val pages = root.getJSONObject("pages")
        var changed = false
        for ((key, value) in urls) {
            val url = sanitizeCaptureWebUrl(value).orEmpty()
            if (url.isEmpty()) {
                if (pages.remove(key) != null) changed = true
            } else {
                val entry = pages.optJSONObject(key) ?: JSONObject()
                if (entry.optString("url") == url) continue
                pages.put(key, entry.put("url", url))
                changed = true
            }
        }
        changed
    }

fun writeMeta(context: Context, dir: UniFile, map: Map<String, String>) {
    editMeta(context, dir) { root ->
        val pages = JSONObject()
        for ((key, url) in map) {
            sanitizeCaptureWebUrl(url)?.let { pages.put(key, JSONObject().put("url", it)) }
        }
        root.put("pages", pages)
        true
    }
}

/** Book-level source URL used by Continue Capture. Neither filename is a chapter or a details document. */
const val MANGA_META_FILE = ".yakuyomi_manga"
const val MANGA_META_FILE_LEGACY = LocalSource.LEGACY_CAPTURE_URL_FILE

private fun String?.bookUrl(): String? = sanitizeCaptureWebUrl(this)

private fun ByteArray.bookDocument(): JSONObject? = try {
    JSONObject(toString(Charsets.UTF_8))
} catch (_: JSONException) {
    null
}

private fun JSONObject?.bookUrl(): String? = (this?.opt("url") as? String).bookUrl()

fun readMangaMeta(dir: UniFile): String? = bookMeta(null, dir, null, false)

internal fun readMangaMeta(context: Context, dir: UniFile): String? = bookMeta(context, dir, null, false)

fun writeMangaMeta(context: Context, dir: UniFile, url: String?) {
    url.bookUrl()?.let { bookMeta(context, dir, it, true) }
}

internal fun ensureMangaMeta(context: Context, dir: UniFile, url: String?) {
    url.bookUrl()?.let { bookMeta(context, dir, it, false) }
}

/** The legacy URL document also holds the last verified primary during an explicit replacement. */
private fun bookMeta(context: Context?, dir: UniFile, requested: String?, replace: Boolean): String? {
    try {
        val files = requireNotNull(dir.listFiles())
        val primary = files.firstOrNull { it.name == MANGA_META_FILE }
        val legacy = files.firstOrNull { it.name == MANGA_META_FILE_LEGACY }
        val previous = try {
            primary?.metadataBytes(dir, MANGA_META_FILE)
        } catch (_: IOException) {
            // Continue Capture may display a fallback, but an unreadable primary must never be overwritten.
            return legacy?.metadataBytes(dir, MANGA_META_FILE_LEGACY)?.let(::parseBookUrlFromJsonBytes)
        }
        val current = previous?.let(::parseBookUrlFromJsonBytes)
        val hasValidDoc = previous?.let(::isValidBookJsonObject) == true
        if (current != null && (!replace || current == requested)) return current
        if (primary != null && current == null &&
            !primary.confirmsRead(dir, MANGA_META_FILE, context, requireNotNull(previous), hasValidDoc)
        ) {
            return legacy?.metadataBytes(dir, MANGA_META_FILE_LEGACY)?.let(::parseBookUrlFromJsonBytes)
        }

        val legacyBytes = if (current == null) legacy?.metadataBytes(dir, MANGA_META_FILE_LEGACY) else null
        val legacyHasValidDoc = legacyBytes?.let(::isValidBookJsonObject) == true
        if (legacyBytes != null && !legacyHasValidDoc &&
            !requireNotNull(legacy).confirmsRead(dir, MANGA_META_FILE_LEGACY, context, legacyBytes)
        ) {
            return null
        }
        val legacyUrl = legacyBytes?.let(::parseBookUrlFromJsonBytes)
        val recover = legacyUrl != null
        val url = if (replace) requested else legacyUrl ?: requested
        if (url == null) return null

        // Without Context on SAF, UniFile.openOutputStream() uses non-truncating "w".
        // Preserve 1-arg legacy->primary migration when primary does not exist yet,
        // but never overwrite an existing SAF primary without a truncating "wt" stream.
        if (context == null && dir.uri.scheme != ContentResolver.SCHEME_FILE && primary != null) {
            return current ?: legacyUrl
        }
        if (!LocalSourcePath.isSafeWriteTarget(dir, MANGA_META_FILE, allowDotFile = true) ||
            !LocalSourcePath.isSafeWriteTarget(dir, MANGA_META_FILE_LEGACY, allowDotFile = true)
        ) {
            return current ?: legacyUrl
        }

        val newBytes = if (recover && url == legacyUrl) {
            requireNotNull(legacyBytes)
        } else {
            val baseDoc = (if (recover) legacyBytes.bookDocument() else previous?.bookDocument()) ?: JSONObject()
            baseDoc.put("url", url).toString().toByteArray()
        }

        try {
            val recovery = if (!recover && previous != null) {
                dir.exactFile(MANGA_META_FILE_LEGACY, legacy).also {
                    it.writeVerified(dir, MANGA_META_FILE_LEGACY, context, previous)
                }
            } else {
                legacy
            }
            dir.exactFile(MANGA_META_FILE, primary).publishMetadata(
                parent = dir,
                expectedName = MANGA_META_FILE,
                context = context,
                bytes = newBytes,
                recovery = recovery,
                recoveryName = MANGA_META_FILE_LEGACY,
                rollback = previous.takeUnless { recover },
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return current ?: legacyUrl
        }
        return url
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        return null
    }
}
