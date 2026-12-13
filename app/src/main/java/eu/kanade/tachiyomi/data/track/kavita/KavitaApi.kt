package eu.kanade.tachiyomi.data.track.kavita

import eu.kanade.tachiyomi.data.database.models.Track
import eu.kanade.tachiyomi.data.track.model.TrackSearch
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.POST
import eu.kanade.tachiyomi.network.awaitSuccess
import eu.kanade.tachiyomi.network.parseAs
import kotlinx.serialization.json.Json
import logcat.LogPriority
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.core.common.util.system.logcat
import uy.kohesive.injekt.injectLazy
import java.io.IOException
import java.net.SocketTimeoutException

class KavitaApi(private val client: OkHttpClient, interceptor: KavitaInterceptor) {

    private val json: Json by injectLazy()

    private val authClient = client.newBuilder()
        .dns(Dns.SYSTEM)
        .addInterceptor(interceptor)
        .build()

    fun getApiFromUrl(url: String): String {
        return canonicalKavitaApiBase(url, requireApiSegment = false)
            ?: throw IOException("Invalid Kavita API URL")
    }

    /*
     * Uses url to compare against each source APIURL's to get the correct custom source preference.
     * Now having source preference we can do getString("APIKEY")
     * Authenticates to get the token
     * Saves the token in the var jwtToken
     */
    fun getNewToken(apiUrl: String, apiKey: String): String? {
        val authUrl = buildAuthenticateUrl(apiUrl, apiKey)
        val request = Request.Builder()
            .url(authUrl)
            .post("{}".toRequestBody("application/json; charset=utf-8".toMediaTypeOrNull()))
            .build()
        val safeApiUrl = redactUrl(apiUrl)
        try {
            with(json) {
                client.newCall(request).execute().use {
                    when (it.code) {
                        200 -> return it.parseAs<AuthenticationDto>().token
                        401 -> {
                            logcat(LogPriority.WARN) {
                                "Unauthorized / API key not valid: API URL: $safeApiUrl, " +
                                    "empty API key: ${apiKey.isEmpty()}"
                            }
                            throw IOException("Unauthorized / api key not valid")
                        }
                        500 -> {
                            logcat(
                                LogPriority.WARN,
                            ) { "Error fetching JWT token. API URL: $safeApiUrl, empty API key: ${apiKey.isEmpty()}" }
                            throw IOException("Error fetching JWT token")
                        }
                        else -> {}
                    }
                }
            }
            // Not sure which one to catch
        } catch (e: SocketTimeoutException) {
            logcat(LogPriority.WARN) {
                "Could not fetch JWT token. Probably due to connectivity issue or " +
                    "URL '$safeApiUrl' not available, skipping"
            }
            return null
        } catch (e: Exception) {
            logcat(LogPriority.ERROR) {
                "Unhandled exception fetching JWT token for URL: '$safeApiUrl'"
            }
            throw IOException(e)
        }

        return null
    }

    private fun getApiVolumesUrl(url: String): String {
        return "${getApiFromUrl(url)}/Series/volumes?seriesId=${getIdFromUrl(url)}"
    }

    /* Strips serie id from URL */
    private fun getIdFromUrl(url: String): Int {
        return requireValidKavitaUrl(url).pathSegments.lastOrNull { it.isNotEmpty() }?.toIntOrNull()
            ?: throw IOException("Invalid Kavita series ID")
    }

    /*
     * Returns total chapters in the series.
     * Ignores volumes.
     * Volumes consisting of 1 file treated as chapter
     */
    private fun getTotalChapters(url: String): Long {
        val requestUrl = getApiVolumesUrl(url)
        try {
            val listVolumeDto = with(json) {
                authClient.newCall(GET(requestUrl))
                    .execute()
                    .use { it.parseAs<List<VolumeDto>>() }
            }
            var volumeNumber = 0L
            var maxChapterNumber = 0L
            for (volume in listVolumeDto) {
                if (volume.chapters.maxOf { it.number!!.toFloat() } == 0f) {
                    volumeNumber++
                } else if (maxChapterNumber < volume.chapters.maxOf { it.number!!.toFloat() }) {
                    maxChapterNumber = volume.chapters.maxOf { it.number!!.toFloat().toLong() }
                }
            }

            return if (maxChapterNumber > volumeNumber) maxChapterNumber else volumeNumber
        } catch (e: Exception) {
            logcat(LogPriority.WARN, e) { "Exception fetching Total Chapters. Request:${redactUrl(requestUrl)}" }
            throw e
        }
    }

    private fun getLatestChapterRead(url: String): Double {
        val seriesId = getIdFromUrl(url)
        val requestUrl = "${getApiFromUrl(url)}/Tachiyomi/latest-chapter?seriesId=$seriesId"
        try {
            with(json) {
                authClient.newCall(GET(requestUrl)).execute().use {
                    if (it.code == 200) {
                        return it.parseAs<ChapterDto>().number!!.replace(",", ".").toDouble()
                    }
                    if (it.code == 204) {
                        return 0.0
                    }
                }
            }
        } catch (e: Exception) {
            logcat(
                LogPriority.WARN,
                e,
            ) { "Exception getting latest chapter read. Could not get itemRequest: ${redactUrl(requestUrl)}" }
            throw e
        }
        return 0.0
    }

    suspend fun getTrackSearch(url: String): TrackSearch = withIOContext {
        try {
            val validatedUrl = requireValidKavitaUrl(url).toString()
            val seriesDto: SeriesDto = with(json) {
                authClient.newCall(GET(validatedUrl))
                    .awaitSuccess()
                    .parseAs()
            }

            val track = seriesDto.toTrack()
            track.apply {
                cover_url = seriesDto.thumbnail_url.toString()
                tracking_url = validatedUrl
                total_chapters = getTotalChapters(validatedUrl)

                title = seriesDto.name
                status = when (seriesDto.pagesRead) {
                    seriesDto.pages -> Kavita.COMPLETED
                    0 -> Kavita.UNREAD
                    else -> Kavita.READING
                }
                last_chapter_read = getLatestChapterRead(validatedUrl)
            }
        } catch (e: Exception) {
            logcat(LogPriority.WARN, e) { "Could not get item: ${redactUrl(url)}" }
            throw e
        }
    }

    suspend fun updateProgress(track: Track): Track {
        val validatedUrl = requireValidKavitaUrl(track.tracking_url).toString()
        val requestUrl = "${getApiFromUrl(
            validatedUrl,
        )}/Tachiyomi/mark-chapter-until-as-read?seriesId=${getIdFromUrl(
            validatedUrl,
        )}&chapterNumber=${track.last_chapter_read}"
        authClient.newCall(
            POST(requestUrl, body = "{}".toRequestBody("application/json; charset=utf-8".toMediaTypeOrNull())),
        )
            .awaitSuccess()
        return getTrackSearch(validatedUrl)
    }

    companion object {
        internal fun requireValidKavitaUrl(rawUrl: String): HttpUrl {
            if (rawUrl.any(Char::isISOControl)) {
                throw IOException("Invalid Kavita URL")
            }
            val trimmed = rawUrl.trim()
            if (trimmed.isEmpty()) {
                throw IOException("Invalid Kavita URL")
            }
            val parsed = trimmed.toHttpUrlOrNull() ?: throw IOException("Invalid Kavita URL")
            if (
                (parsed.scheme != "http" && parsed.scheme != "https") ||
                parsed.host.isBlank() ||
                parsed.username.isNotEmpty() ||
                parsed.password.isNotEmpty() ||
                parsed.fragment != null
            ) {
                throw IOException("Invalid Kavita URL")
            }
            return parsed
        }

        internal fun canonicalKavitaApiBase(rawUrl: String, requireApiSegment: Boolean = false): String? {
            if (rawUrl.any(Char::isISOControl)) return null
            val trimmed = rawUrl.trim()
            if (trimmed.isEmpty()) return null
            val url = trimmed.toHttpUrlOrNull() ?: return null
            if (
                (url.scheme != "http" && url.scheme != "https") ||
                url.host.isBlank() ||
                url.username.isNotEmpty() ||
                url.password.isNotEmpty() ||
                url.fragment != null
            ) {
                return null
            }
            val segments = url.pathSegments.filter { it.isNotEmpty() }
            val apiIndex = segments.indexOf("api")
            val baseSegments = when {
                apiIndex >= 0 -> segments.subList(0, apiIndex + 1)
                requireApiSegment -> return null
                else -> segments + "api"
            }
            return HttpUrl.Builder()
                .scheme(url.scheme)
                .host(url.host)
                .port(url.port)
                .apply {
                    baseSegments.forEach { addPathSegment(it) }
                }
                .build()
                .toString()
        }

        internal fun buildAuthenticateUrl(apiUrl: String, apiKey: String): HttpUrl {
            val baseUrl = requireValidKavitaUrl(apiUrl.trimEnd('/'))
            return baseUrl.newBuilder()
                .addPathSegments("Plugin/authenticate")
                .addQueryParameter("apiKey", apiKey)
                .addQueryParameter("pluginName", "Tachiyomi-Kavita")
                .build()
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
