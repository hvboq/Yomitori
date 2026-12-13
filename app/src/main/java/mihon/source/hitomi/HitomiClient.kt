// Adapted from qwopqwop200/Aidoku native Hitomi adapter (821a612f).
// Copyright 2025 Aidoku community source contributors. SPDX-License-Identifier: MIT
package mihon.source.hitomi

import androidx.collection.MutableIntList
import androidx.collection.MutableIntSet
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.function.IntPredicate

internal class HitomiClient(private val client: OkHttpClient, private val headers: () -> Headers) {
    private val json = Json { ignoreUnknownKeys = true }
    private val versionLock = Mutex()
    private var savedVersion: Pair<Long, String>? = null
    private val suggestions = HitomiSearchSuggestions(client, headers)

    suspend fun searchSuggestions(query: String): List<HitomiSearchSuggestion> = suggestions.get(query)

    private suspend fun fetch(
        url: String,
        first: Long? = null,
        last: Long? = null,
        allowEnd: Boolean = false,
        noCache: Boolean = false,
        maxBytes: Long = HitomiProtocol.MAX_BYTES.toLong(),
    ): HitomiProtocol.Slice {
        val request = Request.Builder().url(url).headers(headers()).apply {
            if (first != null) header("Range", "bytes=$first-$last")
            if (noCache) header("Cache-Control", "no-cache")
        }.build()
        return execute(request) { response, call ->
            readBody(response, call, first, last, allowEnd, maxBytes)
        }
    }

    private suspend fun <T> execute(request: Request, read: (Response, Call) -> T): T {
        // Keep the call attached to cancellation until the body is consumed, including stalled reads.
        return suspendCancellableCoroutine { continuation ->
            val call = client.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    continuation.resumeWith(Result.failure(e))
                }

                override fun onResponse(call: Call, response: Response) {
                    continuation.resumeWith(runCatching { response.use { read(it, call) } })
                }
            })
        }
    }

    private fun readBody(
        response: Response,
        call: Call,
        first: Long?,
        last: Long?,
        allowEnd: Boolean,
        maxBytes: Long,
    ): HitomiProtocol.Slice {
        if (!response.isSuccessful && !(allowEnd && response.code == 416)) {
            throw HttpStatusException(response.code)
        }
        val body = response.body
        require(body.contentLength() <= maxBytes) { "Hitomi response too large" }
        val data = body.byteStream().use { input ->
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            while (true) {
                if (call.isCanceled()) throw IOException("Canceled")
                val count = input.read(buffer)
                if (count < 0) break
                require(output.size().toLong() + count <= maxBytes) { "Hitomi response too large" }
                output.write(buffer, 0, count)
            }
            output.toByteArray()
        }
        require(data.size.toLong() <= maxBytes) { "Hitomi response too large" }
        if (call.isCanceled()) throw IOException("Canceled")
        return if (first == null) {
            HitomiProtocol.Slice(data)
        } else {
            HitomiProtocol.range(data, response.code, response.header("Content-Range"), first, last!!, allowEnd)
        }
    }

    suspend fun gallery(id: Long): JsonObject {
        require(id > 0)
        return json.parseToJsonElement(
            HitomiProtocol.galleryJson(
                fetch("$INDEX/galleries/$id.js", maxBytes = MAX_METADATA_BYTES).bytes.decodeToString(),
            ),
        ).jsonObject
    }

    suspend fun routing(): HitomiProtocol.Routing {
        val script = fetch("$INDEX/gg.js", noCache = true, maxBytes = MAX_ROUTING_BYTES).bytes
        return HitomiProtocol.routing(script.decodeToString())
    }

    suspend fun page(path: String, page: Int): Pair<List<Long>, Boolean> {
        require(page > 0)
        val first = (page.toLong() - 1) * HitomiProtocol.PAGE_SIZE * 4
        val slice = fetch("$INDEX/$path", first, first + HitomiProtocol.PAGE_SIZE * 4 - 1, allowEnd = true)
        return HitomiProtocol.ids(slice.bytes) to slice.mayHaveMore
    }

    suspend fun search(query: String, language: String, page: Int): Pair<List<Long>, Boolean> {
        require(page > 0)
        val terms = HitomiSearchText.terms(query.lowercase()).map { it.replace('_', ' ') }
        val positives = terms.filterNot { it.startsWith('-') }.toMutableList()
        val negatives = terms.filter { it.startsWith('-') && it.length > 1 }.map { it.drop(1) }
        if (language != "all" &&
            positives.none { it.startsWith("language:") && it.substringAfter(':').isNotBlank() }
        ) {
            positives += "language:$language"
        }
        if (negatives.isEmpty()) {
            positives.singleOrNull()?.let(::tagUrl)?.let { return tagPage(it, page) }
        }
        val order = MutableIntList()
        var candidates = MutableIntSet()
        val collect = IntPredicate { id ->
            if (candidates.add(id)) order.add(id)
            true
        }
        if (positives.isEmpty()) {
            visitTagIds("$INDEX/index-$language.nozomi".toHttpUrl(), allowMissing = false, visit = collect)
        } else {
            visitTermIds(positives.first(), collect)
        }

        // Keep only IDs from the first index. Later indexes can be much larger and in a different order.
        for (term in positives.drop(1)) {
            if (candidates.isEmpty()) return emptyList<Long>() to false
            val matches = MutableIntSet()
            visitTermIds(term) { id ->
                if (id in candidates) matches.add(id)
                matches.size < candidates.size
            }
            candidates = matches
        }
        for (term in negatives) {
            if (candidates.isEmpty()) return emptyList<Long>() to false
            visitTermIds(term) { id ->
                candidates.remove(id)
                candidates.isNotEmpty()
            }
        }

        val start = (page.toLong() - 1) * HitomiProtocol.PAGE_SIZE
        if (start >= candidates.size) return emptyList<Long>() to false
        var skip = start.toInt()
        val result = ArrayList<Long>(HitomiProtocol.PAGE_SIZE)
        for (i in 0 until order.size) {
            val id = order[i]
            if (id !in candidates) continue
            if (skip > 0) {
                skip--
            } else {
                result += id.toLong() and 0xffff_ffffL
                if (result.size == HitomiProtocol.PAGE_SIZE) break
            }
        }
        return result to (start + result.size < candidates.size)
    }

    private fun tagUrl(term: String): HttpUrl? {
        if (':' !in term) return null
        val namespace = term.substringBefore(':')
        val value = term.substringAfter(':').trim()
        if (value.isEmpty()) return null
        val url = INDEX.toHttpUrl().newBuilder()
        when (namespace) {
            "language" -> url.addPathSegment("index-$value.nozomi")
            "female", "male" -> url.addPathSegment("tag").addPathSegment("$namespace:$value-all.nozomi")
            "artist", "group", "series", "character", "tag", "type" ->
                url.addPathSegment(namespace).addPathSegment("$value-all.nozomi")
            else -> return null
        }
        return url.build()
    }

    /** A lone tag already has result order. Read up to one distinct ID beyond the requested page. */
    private suspend fun tagPage(url: HttpUrl, page: Int): Pair<List<Long>, Boolean> {
        val skip = (page.toLong() - 1) * HitomiProtocol.PAGE_SIZE
        val seen = MutableIntSet()
        val result = ArrayList<Long>(HitomiProtocol.PAGE_SIZE)
        var hasNext = false
        visitTagIds(url, pageOffset = skip) { id ->
            if (seen.add(id) && seen.size > skip) {
                if (result.size == HitomiProtocol.PAGE_SIZE) {
                    hasNext = true
                } else {
                    result += id.toLong() and 0xffff_ffffL
                }
            }
            !hasNext
        }
        return result to hasNext
    }

    /** Stop at the first false result. A known row count can rule out a page before any reads. */
    private suspend fun visitTagIds(
        url: HttpUrl,
        pageOffset: Long = 0L,
        allowMissing: Boolean = true,
        visit: IntPredicate,
    ) {
        val request = Request.Builder().url(url).headers(headers()).build()
        execute(request) { response, call ->
            if (allowMissing && response.code == 404) return@execute
            if (!response.isSuccessful) throw HttpStatusException(response.code)
            val body = response.body
            val length = body.contentLength()
            require(length == -1L || (length in 0..HitomiProtocol.MAX_BYTES.toLong() && length % 4 == 0L)) {
                "Invalid gallery index length"
            }
            if (length >= 0 && pageOffset >= length / 4) return@execute
            val source = body.source()
            var consumed = 0
            while (source.request(4)) {
                if (call.isCanceled()) throw IOException("Canceled")
                require(consumed < HitomiProtocol.MAX_BYTES) { "Hitomi response too large" }
                val id = source.readInt()
                consumed += 4
                if (!visit.test(id)) return@execute
            }
            require(source.exhausted()) { "Invalid gallery index" }
        }
    }

    private suspend fun visitTermIds(term: String, visit: IntPredicate) {
        currentCoroutineContext().ensureActive()
        tagUrl(term)?.let { return visitTagIds(it, visit = visit) }
        val key = MessageDigest.getInstance("SHA-256").digest(term.toByteArray()).copyOf(4)
        var retried = false
        while (true) {
            val version = indexVersion()
            try {
                for (id in searchIndex(key, version)) {
                    if (!visit.test(id.toInt())) break
                }
                return
            } catch (error: HttpStatusException) {
                if (error.code != 404 || retried) throw error
                retried = true
                invalidateVersion(version)
            }
        }
    }

    private suspend fun indexVersion(): String = versionLock.withLock {
        val now = System.nanoTime()
        savedVersion?.takeIf { now - it.first in 0 until 60_000_000_000L }?.second ?: run {
            val value = fetch(
                "$INDEX/galleriesindex/version?_=0",
                noCache = true,
                maxBytes = MAX_VERSION_BYTES,
            ).bytes.decodeToString().trim()
            require(value.length in 1..128 && value.all(Char::isDigit)) { "Invalid search index version" }
            savedVersion = now to value
            value
        }
    }

    private suspend fun invalidateVersion(version: String) {
        versionLock.withLock {
            if (savedVersion?.second == version) savedVersion = null
        }
    }

    private suspend fun searchIndex(key: ByteArray, version: String): List<Long> {
        var address = 0L
        val visited = HashSet<Long>()
        repeat(64) {
            currentCoroutineContext().ensureActive()
            require(visited.add(address)) { "Cyclic search index" }
            val node = HitomiProtocol.node(
                fetch(
                    "$INDEX/galleriesindex/galleries.$version.index",
                    address,
                    Math.addExact(address, 463),
                    true,
                    maxBytes = MAX_METADATA_BYTES,
                ).bytes,
            )
            val position = node.keys.indexOfFirst { HitomiProtocol.compareKey(key, it) <= 0 }.let {
                if (it < 0) node.keys.size else it
            }
            if (position < node.keys.size && HitomiProtocol.compareKey(key, node.keys[position]) == 0) {
                val value = node.values[position]
                return HitomiProtocol.searchIds(
                    fetch(
                        "$INDEX/galleriesindex/galleries.$version.data",
                        value.offset,
                        Math.addExact(
                            value.offset,
                            value.length.toLong() - 1,
                        ),
                    ).bytes,
                )
            }
            address = node.children[position]
            if (address == 0L) return emptyList()
        }
        error("Search index exceeded traversal limit")
    }

    private class HttpStatusException(val code: Int) : IOException("Hitomi request failed (HTTP $code)")

    companion object {
        const val INDEX = "https://ltn.gold-usergeneratedcontent.net"
        internal const val MAX_VERSION_BYTES = 64L * 1024
        internal const val MAX_ROUTING_BYTES = 2L * 1024 * 1024
        internal const val MAX_METADATA_BYTES = 16L * 1024 * 1024
    }
}
