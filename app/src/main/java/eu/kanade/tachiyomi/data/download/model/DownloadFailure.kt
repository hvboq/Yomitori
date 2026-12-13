package eu.kanade.tachiyomi.data.download.model

import android.content.Context
import dev.icerock.moko.resources.StringResource
import eu.kanade.tachiyomi.data.download.InvalidDownloadResponse
import eu.kanade.tachiyomi.network.HttpException
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.i18n.MR
import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

/**
 * Privacy-safe, structured classification for download failures.
 * Never persists or exposes raw exception messages, URLs, or response bodies.
 */
enum class DownloadFailureCode(val codeTag: String) {
    HTTP_AUTH("DL_HTTP_AUTH"),
    HTTP_NOT_FOUND("DL_HTTP_NOT_FOUND"),
    HTTP_RATE_LIMIT("DL_HTTP_RATE_LIMIT"),
    HTTP_SERVER("DL_HTTP_SERVER"),
    HTTP_CLIENT("DL_HTTP_REQUEST"),
    DNS("DL_DNS"),
    TIMEOUT("DL_TIMEOUT"),
    TLS("DL_TLS"),
    NETWORK("DL_NETWORK"),
    INVALID_IMAGE("DL_INVALID_IMAGE"),
    NO_PAGES("DL_NO_PAGES"),
    DISK_FULL("DL_DISK_FULL"),
    STORAGE("DL_STORAGE"),
    MULTIPLE("DL_MULTIPLE"),
    UNKNOWN("DL_UNKNOWN"),
}

internal class EmptyDownloadPagesException(message: String) : Exception(message)

internal class DownloadStorageException(message: String, cause: Throwable? = null) : IOException(message, cause)

/** Structured error metadata attached to a failed [Download]. */
data class DownloadFailure(
    val code: DownloadFailureCode,
    val httpStatus: Int? = null,
    val failedPages: Int = 0,
    val totalPages: Int = 0,
) {
    val safeHttpStatus: Int?
        get() = httpStatus?.takeIf { it in 100..599 }

    fun badgeText(): String {
        val status = safeHttpStatus
        val base = if (status != null) {
            "[${code.codeTag} · HTTP $status]"
        } else {
            "[${code.codeTag}]"
        }
        return if (failedPages > 0 && totalPages > 1) {
            "$base ($failedPages/$totalPages)"
        } else {
            base
        }
    }

    companion object {
        private const val MAX_CAUSE_DEPTH = 6

        fun fromThrowable(error: Throwable, defaultIoIsStorage: Boolean = false): DownloadFailure {
            val chain = ArrayList<Throwable>(MAX_CAUSE_DEPTH + 1)
            var cursor: Throwable? = error
            while (cursor != null && chain.size <= MAX_CAUSE_DEPTH && chain.none { it === cursor }) {
                chain += cursor
                cursor = cursor.cause
            }

            chain.filterIsInstance<HttpException>().firstOrNull()?.let { http ->
                val code = when (http.code) {
                    401, 403 -> DownloadFailureCode.HTTP_AUTH
                    404, 410 -> DownloadFailureCode.HTTP_NOT_FOUND
                    429 -> DownloadFailureCode.HTTP_RATE_LIMIT
                    in 500..599 -> DownloadFailureCode.HTTP_SERVER
                    else -> DownloadFailureCode.HTTP_CLIENT
                }
                return DownloadFailure(code = code, httpStatus = http.code)
            }
            if (chain.any { it is InvalidDownloadResponse }) {
                return DownloadFailure(DownloadFailureCode.INVALID_IMAGE)
            }
            if (chain.any { it is EmptyDownloadPagesException }) {
                return DownloadFailure(DownloadFailureCode.NO_PAGES)
            }
            if (chain.any { it is DownloadStorageException }) {
                return DownloadFailure(DownloadFailureCode.STORAGE)
            }
            if (chain.any { it is UnknownHostException }) {
                return DownloadFailure(DownloadFailureCode.DNS)
            }
            if (chain.any { it is SSLException }) {
                return DownloadFailure(DownloadFailureCode.TLS)
            }
            if (chain.any { it is InterruptedIOException }) {
                return DownloadFailure(DownloadFailureCode.TIMEOUT)
            }
            if (chain.any { it is SocketException }) {
                return DownloadFailure(DownloadFailureCode.NETWORK)
            }
            if (chain.any { it is IOException }) {
                return DownloadFailure(
                    if (defaultIoIsStorage) DownloadFailureCode.STORAGE else DownloadFailureCode.NETWORK,
                )
            }
            return DownloadFailure(if (defaultIoIsStorage) DownloadFailureCode.STORAGE else DownloadFailureCode.UNKNOWN)
        }

        fun mergePageFailures(errors: List<Throwable>, totalPages: Int): DownloadFailure {
            if (errors.isEmpty()) {
                return DownloadFailure(
                    code = DownloadFailureCode.INVALID_IMAGE,
                    failedPages = 1,
                    totalPages = totalPages,
                )
            }
            val classified = errors.map { fromThrowable(it) }
            val codes = classified.map { it.code }.distinct()
            return if (codes.size == 1) {
                val statuses = classified.mapNotNull { it.safeHttpStatus }.distinct()
                DownloadFailure(
                    code = codes.single(),
                    httpStatus = statuses.singleOrNull(),
                    failedPages = errors.size,
                    totalPages = totalPages,
                )
            } else {
                DownloadFailure(
                    code = DownloadFailureCode.MULTIPLE,
                    failedPages = errors.size,
                    totalPages = totalPages,
                )
            }
        }
    }
}

internal fun downloadFailureMessage(code: DownloadFailureCode?): StringResource =
    when (code ?: DownloadFailureCode.UNKNOWN) {
        DownloadFailureCode.HTTP_AUTH -> MR.strings.download_failure_http_auth
        DownloadFailureCode.HTTP_NOT_FOUND -> MR.strings.download_failure_http_not_found
        DownloadFailureCode.HTTP_RATE_LIMIT -> MR.strings.download_failure_http_rate_limit
        DownloadFailureCode.HTTP_SERVER -> MR.strings.download_failure_http_server
        DownloadFailureCode.HTTP_CLIENT -> MR.strings.download_failure_http_request
        DownloadFailureCode.DNS -> MR.strings.download_failure_dns
        DownloadFailureCode.TIMEOUT -> MR.strings.download_failure_timeout
        DownloadFailureCode.TLS -> MR.strings.download_failure_tls
        DownloadFailureCode.NETWORK -> MR.strings.download_failure_network
        DownloadFailureCode.INVALID_IMAGE -> MR.strings.download_failure_invalid_image
        DownloadFailureCode.NO_PAGES -> MR.strings.download_failure_no_pages
        DownloadFailureCode.DISK_FULL -> MR.strings.download_failure_disk_full
        DownloadFailureCode.STORAGE -> MR.strings.download_failure_storage
        DownloadFailureCode.MULTIPLE -> MR.strings.download_failure_multiple
        DownloadFailureCode.UNKNOWN -> MR.strings.download_failure_unknown
    }

internal fun formatDownloadFailure(context: Context, failure: DownloadFailure?): String {
    val resolved = failure ?: DownloadFailure(DownloadFailureCode.UNKNOWN)
    return "${resolved.badgeText()} ${context.stringResource(downloadFailureMessage(resolved.code))}"
}
