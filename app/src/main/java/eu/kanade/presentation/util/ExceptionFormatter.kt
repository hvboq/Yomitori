package eu.kanade.presentation.util

import android.content.Context
import eu.kanade.tachiyomi.data.download.InvalidDownloadResponse
import eu.kanade.tachiyomi.data.download.model.DownloadFailure
import eu.kanade.tachiyomi.network.HttpException
import eu.kanade.tachiyomi.util.system.isOnline
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.data.source.NoResultsException
import tachiyomi.domain.source.model.SourceNotInstalledException
import tachiyomi.i18n.MR
import java.io.InterruptedIOException
import java.net.SocketException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

context(context: Context)
val Throwable.formattedMessage: String
    get() {
        when (this) {
            is HttpException -> {
                val badge = DownloadFailure.fromThrowable(this).badgeText()
                return "$badge ${context.stringResource(MR.strings.exception_http, code)}"
            }
            is UnknownHostException -> {
                return if (!context.isOnline()) {
                    context.stringResource(MR.strings.exception_offline)
                } else {
                    val badge = DownloadFailure.fromThrowable(this).badgeText()
                    "$badge ${context.stringResource(MR.strings.exception_unknown_host, message ?: "")}"
                }
            }
            is InvalidDownloadResponse -> {
                val badge = DownloadFailure.fromThrowable(this).badgeText()
                return "$badge ${context.stringResource(MR.strings.download_failure_invalid_image)}"
            }
            is SSLException -> {
                val badge = DownloadFailure.fromThrowable(this).badgeText()
                return "$badge ${context.stringResource(MR.strings.download_failure_tls)}"
            }
            is InterruptedIOException -> {
                val badge = DownloadFailure.fromThrowable(this).badgeText()
                return "$badge ${context.stringResource(MR.strings.download_failure_timeout)}"
            }
            is SocketException -> {
                val badge = DownloadFailure.fromThrowable(this).badgeText()
                return "$badge ${context.stringResource(MR.strings.download_failure_network)}"
            }

            is NoResultsException -> return context.stringResource(MR.strings.no_results_found)
            is SourceNotInstalledException -> return context.stringResource(MR.strings.loader_not_implemented_error)
        }
        return when (val className = this::class.simpleName) {
            "Exception", "IOException" -> message ?: className
            else -> "$className: $message"
        }
    }
