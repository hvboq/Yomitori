package mihon.source.aidoku

import eu.kanade.tachiyomi.network.GET
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.buildClassSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import mihon.source.hitomi.HitomiSource
import okhttp3.Headers
import okhttp3.Request
import tachiyomi.source.local.LocalSource
import java.io.File
import java.security.MessageDigest
import java.util.Locale

@OptIn(ExperimentalSerializationApi::class)
internal val aixJson = Json {
    ignoreUnknownKeys = true
    explicitNulls = false
}

@Serializable
data class AixSourceJson(
    val info: AixSourceInfo,
    val listings: List<AixListingEntry>? = null,
    val config: AixSourceConfig? = null,
)

@Serializable
data class AixSourceInfo(
    val id: String,
    val name: String,
    val altNames: List<String>? = null,
    val version: Int = 1,
    val url: String? = null,
    val urls: List<String>? = null,
    val contentRating: Int? = null,
    val languages: List<String> = emptyList(),
    val minAppVersion: String? = null,
    val maxAppVersion: String? = null,
) {
    val allUrls: List<String>
        get() = buildList {
            url?.takeIf { it.isNotBlank() }?.let(::add)
            urls.orEmpty().mapNotNull { it.takeIf(String::isNotBlank) }.forEach { candidate ->
                if (candidate !in this) add(candidate)
            }
        }
}

@Serializable(with = AixListingEntrySerializer::class)
data class AixListingEntry(
    val id: String,
    val name: String = id,
    val kind: Int = 0,
)

internal object AixListingEntrySerializer : KSerializer<AixListingEntry> {
    override val descriptor: SerialDescriptor = buildClassSerialDescriptor("AixListingEntry")

    override fun deserialize(decoder: Decoder): AixListingEntry {
        val jsonDecoder = decoder as? JsonDecoder
            ?: error("AixListingEntry requires JSON decoding")
        return when (val element = jsonDecoder.decodeJsonElement()) {
            is JsonPrimitive -> {
                val id = element.content
                AixListingEntry(id = id, name = id, kind = 0)
            }
            is JsonObject -> {
                val id = element["id"]?.jsonPrimitive?.content ?: ""
                val name = element["name"]?.jsonPrimitive?.content ?: id
                val kind = element["kind"]?.jsonPrimitive?.intOrNull ?: 0
                AixListingEntry(id = id, name = name, kind = kind)
            }
            else -> throw IllegalArgumentException("Unexpected JSON for AixListingEntry: $element")
        }
    }

    override fun serialize(encoder: Encoder, value: AixListingEntry) {
        val surrogate = AixListingSurrogate(value.id, value.name, value.kind)
        encoder.encodeSerializableValue(AixListingSurrogate.serializer(), surrogate)
    }

    @Serializable
    private data class AixListingSurrogate(
        val id: String,
        val name: String,
        val kind: Int = 0,
    )
}

@Serializable
data class AixSourceConfig(
    val languageSelectType: String? = null,
    val supportsArtistSearch: Boolean? = null,
    val supportsAuthorSearch: Boolean? = null,
    val supportsTagSearch: Boolean? = null,
    val allowsBaseUrlSelect: Boolean? = null,
    val breakingChangeVersion: Int? = null,
    val hidesFiltersWhileSearching: Boolean? = null,
    val maximumParallelRequests: Int? = null,
    val searchSuggestions: AixSearchSuggestionsConfig? = null,
) {
    val isSingleLanguageSelect: Boolean
        get() = languageSelectType.equals("single", ignoreCase = true)
}

@Serializable
data class AixSearchSuggestionsConfig(
    val urlTemplate: String,
    val namespaceURLTemplate: String? = null,
    val format: String? = null,
    val queryMode: String? = null,
    val defaultNamespace: String? = null,
    val namespaces: List<String> = emptyList(),
    val minimumQueryLength: Int = 1,
    val lowercaseQuery: Boolean = true,
    val tokenSpaceReplacement: String? = null,
    val queryCharacterReplacements: Map<String, String> = emptyMap(),
    val headers: Map<String, String> = emptyMap(),
)

@Serializable
data class AixSortDefault(
    val index: Int = 0,
    val ascending: Boolean = false,
)

@Serializable
data class AixFilterDef(
    val type: String,
    val id: String? = null,
    val title: String? = null,
    val hideFromHeader: Boolean? = null,
    val placeholder: String? = null,
    val canAscend: Boolean? = null,
    val options: List<String>? = null,
    val default: JsonElement? = null,
    val name: String? = null,
    val canExclude: Boolean? = null,
    val isGenre: Boolean? = null,
    val usesTagStyle: Boolean? = null,
    val ids: List<String>? = null,
    val defaultIncluded: List<String>? = null,
    val defaultExcluded: List<String>? = null,
    val text: String? = null,
    val min: Float? = null,
    val max: Float? = null,
    val decimal: Boolean? = null,
) {
    val effectiveId: String
        get() = id ?: title ?: type
}

@Serializable
data class AixSettingDef(
    val type: String,
    val key: String = "",
    val title: String = "",
    val footer: String? = null,
    val subtitle: String? = null,
    val placeholder: String? = null,
    val notification: String? = null,
    val requires: String? = null,
    val requiresFalse: String? = null,
    val refreshes: List<String> = emptyList(),
    val items: List<AixSettingDef> = emptyList(),
    val values: List<String> = emptyList(),
    val titles: List<String>? = null,
    val options: List<String> = emptyList(),
    val authToOpen: Boolean? = null,
    val authToDisable: Boolean? = null,
    val default: JsonElement? = null,
    val minimumValue: Double? = null,
    val maximumValue: Double? = null,
    val stepValue: Double? = null,
    val autocapitalizationType: Int? = null,
    val autocorrectionDisabled: Boolean? = null,
    val keyboardType: Int? = null,
    val returnKeyType: Int? = null,
    val secure: Boolean? = null,
    val url: String? = null,
    val urlKey: String? = null,
    val external: Boolean? = null,
    val method: String? = null,
    val logoutTitle: String? = null,
    val pkce: Boolean? = null,
    val tokenUrl: String? = null,
    val callbackScheme: String? = null,
    val useEmail: Boolean? = null,
    val localStorageKeys: List<String>? = null,
    val clearCookiesOnLogOut: Boolean? = null,
    val lineLimit: Int? = null,
    val inline: Boolean? = null,
    val inlineTitle: Boolean? = null,
    val info: String? = null,
)

data class AixInstalledPackage(
    val aidokuId: String,
    val sourceId: Long,
    val directory: File,
    val manifest: AixSourceJson,
    val filters: List<AixFilterDef>,
    val settings: List<AixSettingDef>,
    val wasmFile: File,
    val iconFile: File?,
    val sha256: String,
    val installedAt: Long,
    val effectiveLang: String,
    val baseUrl: String,
) {
    val name: String get() = manifest.info.name
    val version: Int get() = manifest.info.version
    val contentRating: Int get() = manifest.info.contentRating ?: 0
    val isPrimarilyNsfw: Boolean get() = contentRating >= 2
    val hasConfigurableSettings: Boolean
        get() = settings.isNotEmpty() ||
            manifest.info.languages.size > 1 ||
            (manifest.config?.allowsBaseUrlSelect == true && manifest.info.allUrls.size > 1)
}

object AixSourceId {
    fun fromKey(aidokuKey: String): Long {
        val canonical = "aidoku/${aidokuKey.trim().lowercase(Locale.ROOT)}"
        val digest = MessageDigest.getInstance("MD5").digest(canonical.toByteArray(Charsets.UTF_8))
        var raw = 0L
        for (i in 0..7) {
            raw = raw or ((digest[i].toLong() and 0xffL) shl (8 * (7 - i)))
        }
        var candidate = raw and Long.MAX_VALUE
        while (candidate == 0L || candidate == LocalSource.ID || candidate == HitomiSource.ID) {
            candidate = (candidate + 1L) and Long.MAX_VALUE
        }
        return candidate
    }

    fun resolveMihonLang(languages: List<String>): String {
        val cleaned = languages.mapNotNull { lang ->
            val trimmed = lang.trim()
            if (trimmed.isEmpty()) null else trimmed
        }
        if (cleaned.isEmpty()) return "all"
        if (cleaned.size > 1 ||
            cleaned.any { it.equals("all", ignoreCase = true) || it.equals("multi", ignoreCase = true) }
        ) {
            return "all"
        }
        return cleaned.first()
    }
}

/**
 * Encodes Aidoku `(mangaKey, chapterKey)` inside Mihon's `SChapter.url` so `getPageList` always
 * receives the exact `(mangaKey, chapterKey)` pair without querying the database.
 */
object AidokuChapterKey {
    private const val PREFIX = "aidoku-ch://"

    fun encode(mangaKey: String, chapterKey: String): String {
        return "$PREFIX${pctEncode(mangaKey)}/${pctEncode(chapterKey)}"
    }

    fun decode(encoded: String): Pair<String, String>? {
        if (!encoded.startsWith(PREFIX)) return null
        val rest = encoded.removePrefix(PREFIX)
        val slash = rest.indexOf('/')
        if (slash < 0) return null
        val mangaPart = rest.substring(0, slash)
        val chapterPart = rest.substring(slash + 1)
        if ('/' in chapterPart) return null
        val mangaKey = pctDecode(mangaPart) ?: return null
        val chapterKey = pctDecode(chapterPart) ?: return null
        return mangaKey to chapterKey
    }

    private fun pctEncode(input: String): String {
        val bytes = input.toByteArray(Charsets.UTF_8)
        val sb = StringBuilder(bytes.size)
        for (b in bytes) {
            val code = b.toInt() and 0xff
            val isUnreserved = (code in 'A'.code..'Z'.code) ||
                (code in 'a'.code..'z'.code) ||
                (code in '0'.code..'9'.code) ||
                code == '-'.code ||
                code == '_'.code ||
                code == '.'.code ||
                code == '~'.code
            if (isUnreserved) {
                sb.append(code.toChar())
            } else {
                sb.append('%')
                sb.append(HEX_CHARS[code ushr 4])
                sb.append(HEX_CHARS[code and 0x0f])
            }
        }
        return sb.toString()
    }

    private fun pctDecode(input: String): String? {
        val out = ArrayList<Byte>(input.length)
        var i = 0
        while (i < input.length) {
            val ch = input[i]
            if (ch == '%') {
                if (i + 2 >= input.length) return null
                val hi = Character.digit(input[i + 1], 16)
                val lo = Character.digit(input[i + 2], 16)
                if (hi < 0 || lo < 0) return null
                out.add(((hi shl 4) or lo).toByte())
                i += 3
            } else {
                val cp = ch.code
                if (cp > 0x7f) return null
                out.add(cp.toByte())
                i++
            }
        }
        return ByteArray(out.size) { out[it] }.toString(Charsets.UTF_8)
    }

    private val HEX_CHARS = charArrayOf(
        '0', '1', '2', '3', '4', '5', '6', '7',
        '8', '9', 'A', 'B', 'C', 'D', 'E', 'F',
    )
}

/**
 * Encodes Aidoku `PageContent` URL + `PageContext` inside Mihon's `Page.url` so context survives
 * `ChapterCache` JSON serialization and `Downloader` page re-indexing.
 */
object AidokuPageDescriptor {
    private const val PREFIX = "aidoku-page://"
    const val INLINE_IMAGE_HOST = "aidoku-inline.invalid"

    fun encodeUrl(url: String, context: Map<String, String>?): String {
        if (context.isNullOrEmpty()) return url
        val payload = Payload(url = url, context = context)
        val encoded = aixJson.encodeToString(Payload.serializer(), payload)
        return "$PREFIX${java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(
            encoded.toByteArray(Charsets.UTF_8),
        )}"
    }

    fun decodeUrl(pageUrl: String): Pair<String, Map<String, String>?> {
        if (!pageUrl.startsWith(PREFIX)) return pageUrl to null
        val b64 = pageUrl.removePrefix(PREFIX)
        return try {
            val jsonStr = java.util.Base64.getUrlDecoder().decode(b64).toString(Charsets.UTF_8)
            val payload = aixJson.decodeFromString(Payload.serializer(), jsonStr)
            payload.url to payload.context
        } catch (_: IllegalArgumentException) {
            pageUrl to null
        }
    }

    fun inlineImageUrl(token: String): String = "https://$INLINE_IMAGE_HOST/$token.png"

    fun extractInlineToken(request: Request): String? {
        val url = request.url
        if (!url.host.equals(INLINE_IMAGE_HOST, ignoreCase = true)) return null
        return url.pathSegments.lastOrNull()?.removeSuffix(".png")?.takeIf { it.isNotBlank() }
    }

    /**
     * Appends a context-specific URL fragment so multi-slice pages sharing one strip URL receive
     * distinct keys in [ChapterCache] / [OnlinePageCache] while preserving the wire HTTP path.
     */
    fun cacheKeyImageUrl(rawUrl: String, context: Map<String, String>?): String {
        if (rawUrl.isBlank() || context.isNullOrEmpty()) return rawUrl
        val md = MessageDigest.getInstance("SHA-256")
        context.entries.sortedBy { it.key }.forEach { (k, v) ->
            md.update(k.toByteArray(Charsets.UTF_8))
            md.update(0)
            md.update(v.toByteArray(Charsets.UTF_8))
            md.update(0)
        }
        val hash = md.digest().take(8).joinToString("") { "%02x".format(it) }
        val separator = if ('#' in rawUrl) "&" else "#"
        return "$rawUrl${separator}aidoku-ctx=$hash"
    }

    @Serializable
    private data class Payload(
        val url: String,
        val context: Map<String, String>? = null,
    )
}

internal class AidokuPageImageTag(
    val rawUrl: String,
    val context: Map<String, String>?,
    val isCover: Boolean = false,
)
