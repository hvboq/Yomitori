package mihon.source.aidoku

import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import mihon.source.hitomi.HitomiSearchSuggestion
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okio.Buffer
import java.io.IOException
import java.net.URLEncoder
import java.util.Locale

internal class AidokuSearchSuggestions(
    private val config: AixSearchSuggestionsConfig,
    private val client: OkHttpClient,
    private val baseHeaders: () -> Headers,
) {
    suspend fun get(rawQuery: String): List<HitomiSearchSuggestion> {
        val url = buildUrl(rawQuery) ?: return emptyList()
        val headerBuilder = baseHeaders().newBuilder()
        for ((k, v) in config.headers) {
            if (!AidokuHostStore.isValidHeaderName(k)) continue
            val sanitized = AidokuHostStore.sanitizeHeaderValue(k, v) ?: continue
            headerBuilder.set(k, sanitized)
        }
        val request = Request.Builder().url(url).headers(headerBuilder.build()).build()
        return suspendCancellableCoroutine { continuation ->
            val call = client.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    continuation.resumeWith(Result.failure(e))
                }

                override fun onResponse(call: Call, response: Response) {
                    continuation.resumeWith(runCatching { response.use(::parseResponse) })
                }
            })
        }
    }

    internal fun buildUrl(rawQuery: String): String? {
        if (rawQuery.any(Char::isISOControl)) return null
        val trimmed = rawQuery.trim()
        if (trimmed.isEmpty()) return null

        val namespaces = config.namespaces.toSet()
        val defaultNamespace = config.defaultNamespace ?: "global"
        var namespace = defaultNamespace
        var term = trimmed
        if (':' in trimmed) {
            val candidateNs = trimmed.substringBefore(':').lowercase(Locale.ROOT)
            if (candidateNs in namespaces) {
                namespace = candidateNs
                term = trimmed.substringAfter(':')
            }
        }
        if (config.lowercaseQuery) {
            term = term.lowercase(Locale.ROOT)
        }
        if (term.isEmpty()) {
            val nsTemplate = config.namespaceURLTemplate ?: return null
            val urlStr = nsTemplate.replace("{namespace}", encodeSegment(namespace))
            return urlStr.takeIf { it.toHttpUrlOrNull() != null }
        }
        if (term.length < config.minimumQueryLength) return null

        val queryPath = term.map { ch ->
            val mapped = config.queryCharacterReplacements[ch.toString()] ?: ch.toString()
            encodeSegment(mapped)
        }.joinToString("/")

        val encodedQuery = URLEncoder.encode(term, "UTF-8").replace("+", "%20")
        val urlStr = config.urlTemplate
            .replace("{namespace}", encodeSegment(namespace))
            .replace("{queryPath}", queryPath)
            .replace("{query}", encodedQuery)
        return urlStr.takeIf { it.toHttpUrlOrNull() != null }
    }

    private fun encodeSegment(segment: String): String {
        return URLEncoder.encode(segment, "UTF-8")
            .replace("+", "%20")
            .replace("%5F", "_")
    }

    private fun parseResponse(response: Response): List<HitomiSearchSuggestion> {
        if (response.code == 404) return emptyList()
        if (!response.isSuccessful) return emptyList()
        val body = response.body
        if (body.contentLength() > MAX_BYTES) return emptyList()
        val source = body.source()
        val buffer = Buffer()
        while (true) {
            val read = source.read(buffer, minOf(8192L, MAX_BYTES + 1 - buffer.size))
            if (read == -1L) break
            if (buffer.size > MAX_BYTES) return emptyList()
        }
        val text = buffer.readUtf8()
        val rows = runCatching { aixJson.parseToJsonElement(text) as? JsonArray }.getOrNull() ?: return emptyList()
        val spaceReplacement = config.tokenSpaceReplacement ?: "_"
        val results = LinkedHashMap<String, HitomiSearchSuggestion>()
        for (item in rows) {
            val row = item as? JsonArray ?: continue
            if (row.size < 3) continue
            val name = (row[0] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim() ?: continue
            val count = (row[1] as? JsonPrimitive)?.intOrNull
            val ns =
                (row[2] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()?.lowercase(Locale.ROOT) ?: continue
            if (name.isEmpty() || name.any(Char::isISOControl)) continue
            val tokenValue = "$ns:${name.replace(" ", spaceReplacement)}"
            if (tokenValue !in results) {
                results[tokenValue] = HitomiSearchSuggestion(
                    value = tokenValue,
                    label = name,
                    count = count,
                )
            }
            if (results.size >= MAX_RESULTS) break
        }
        return results.values.toList()
    }

    companion object {
        private const val MAX_BYTES = 256L * 1024L
        private const val MAX_RESULTS = 20
    }
}
