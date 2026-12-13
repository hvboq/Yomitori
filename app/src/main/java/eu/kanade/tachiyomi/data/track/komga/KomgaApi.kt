package eu.kanade.tachiyomi.data.track.komga

import eu.kanade.tachiyomi.BuildConfig
import eu.kanade.tachiyomi.data.database.models.Track
import eu.kanade.tachiyomi.data.track.model.TrackSearch
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.awaitSuccess
import eu.kanade.tachiyomi.network.parseAs
import kotlinx.serialization.json.Json
import logcat.LogPriority
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.core.common.util.system.logcat
import uy.kohesive.injekt.injectLazy
import java.io.IOException

private const val READLIST_API = "/api/v1/readlists"

class KomgaApi(
    private val trackId: Long,
    private val client: OkHttpClient,
) {

    private val headers: Headers by lazy {
        Headers.Builder()
            .add("User-Agent", "Yakuyomi v${BuildConfig.VERSION_NAME} (${BuildConfig.APPLICATION_ID})")
            .build()
    }

    private val json: Json by injectLazy()

    suspend fun getTrackSearch(url: String): TrackSearch =
        withIOContext {
            try {
                val validatedUrl = requireValidKomgaUrl(url).toString().trimEnd('/')
                val track = with(json) {
                    if (validatedUrl.contains(READLIST_API)) {
                        client.newCall(GET(validatedUrl, headers))
                            .awaitSuccess()
                            .parseAs<ReadListDto>()
                            .toTrack()
                    } else {
                        client.newCall(GET(validatedUrl, headers))
                            .awaitSuccess()
                            .parseAs<SeriesDto>()
                            .toTrack()
                    }
                }

                val progress = client
                    .newCall(
                        GET(
                            "${validatedUrl.replace("/api/v1/series/", "/api/v2/series/")}/read-progress/tachiyomi",
                            headers,
                        ),
                    )
                    .awaitSuccess().let {
                        with(json) {
                            if (validatedUrl.contains("/api/v1/series/")) {
                                it.parseAs<ReadProgressV2Dto>()
                            } else {
                                it.parseAs<ReadProgressDto>().toV2()
                            }
                        }
                    }

                track.apply {
                    cover_url = "$validatedUrl/thumbnail"
                    tracking_url = validatedUrl
                    total_chapters = progress.maxNumberSort.toLong()
                    status = when (progress.booksCount) {
                        progress.booksUnreadCount -> Komga.UNREAD
                        progress.booksReadCount -> Komga.COMPLETED
                        else -> Komga.READING
                    }
                    last_chapter_read = progress.lastReadContinuousNumberSort
                }
            } catch (e: Exception) {
                logcat(LogPriority.WARN, e) { "Could not get item: ${redactUrl(url)}" }
                throw e
            }
        }

    suspend fun updateProgress(track: Track): Track {
        val validatedUrl = requireValidKomgaUrl(track.tracking_url).toString().trimEnd('/')
        val payload = if (validatedUrl.contains("/api/v1/series/")) {
            json.encodeToString(ReadProgressUpdateV2Dto(track.last_chapter_read))
        } else {
            json.encodeToString(ReadProgressUpdateDto(track.last_chapter_read.toInt()))
        }
        client.newCall(
            Request.Builder()
                .url("${validatedUrl.replace("/api/v1/series/", "/api/v2/series/")}/read-progress/tachiyomi")
                .headers(headers)
                .put(payload.toRequestBody("application/json".toMediaType()))
                .build(),
        )
            .awaitSuccess()
        return getTrackSearch(validatedUrl)
    }

    private fun SeriesDto.toTrack(): TrackSearch = TrackSearch.create(trackId).also {
        it.title = metadata.title
        it.summary = metadata.summary
        it.publishing_status = metadata.status
    }

    private fun ReadListDto.toTrack(): TrackSearch = TrackSearch.create(trackId).also {
        it.title = name
    }

    companion object {
        internal fun requireValidKomgaUrl(rawUrl: String): HttpUrl {
            if (rawUrl.any(Char::isISOControl)) {
                throw IOException("Invalid Komga URL")
            }
            val trimmed = rawUrl.trim()
            if (trimmed.isEmpty()) {
                throw IOException("Invalid Komga URL")
            }
            val parsed = trimmed.toHttpUrlOrNull() ?: throw IOException("Invalid Komga URL")
            if (
                (parsed.scheme != "http" && parsed.scheme != "https") ||
                parsed.host.isBlank() ||
                parsed.username.isNotEmpty() ||
                parsed.password.isNotEmpty() ||
                parsed.fragment != null
            ) {
                throw IOException("Invalid Komga URL")
            }
            return parsed
        }

        internal fun redactUrl(rawUrl: String): String {
            val parsed = rawUrl.toHttpUrlOrNull() ?: return "<invalid-url>"
            return parsed.newBuilder()
                .username("")
                .password("")
                .query(null)
                .fragment(null)
                .build()
                .toString()
        }
    }
}
