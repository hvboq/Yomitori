package eu.kanade.tachiyomi.network

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.util.Locale

private val HTTP_URL_REGEX = Regex("""https?://[^\s,)\]"'<>]+""", RegexOption.IGNORE_CASE)

/**
 * Formats an [HttpUrl] for diagnostic logs using an allowlist of scheme, host,
 * and non-default port. Userinfo, paths, query parameters, and fragments are
 * always omitted.
 */
fun sanitizeUrlForLog(url: HttpUrl): String {
    val scheme = url.scheme
    val host = if (':' in url.host) "[${url.host}]" else url.host
    val portSuffix = if (url.port != HttpUrl.defaultPort(scheme)) ":${url.port}" else ""
    return "$scheme://$host$portSuffix"
}

/**
 * Formats an arbitrary URL string for diagnostic logs without retaining
 * userinfo, query parameters, fragments, or opaque payload schemes.
 */
fun sanitizeUrlStringForLog(rawUrl: String): String {
    val trimmed = rawUrl.trim()
    if (trimmed.isEmpty()) return "<empty-url>"

    trimmed.toHttpUrlOrNull()?.let { return sanitizeUrlForLog(it) }

    val withoutFragment = trimmed.substringBefore('#')
    val withoutQuery = withoutFragment.substringBefore('?')
    if (withoutQuery.equals("about:blank", ignoreCase = true)) {
        return "about:blank"
    }

    val schemeSep = withoutQuery.indexOf("://")
    if (schemeSep <= 0) {
        return "<redacted-url>"
    }

    val scheme = withoutQuery.substring(0, schemeSep).lowercase(Locale.US)
    if (scheme != "http" && scheme != "https") {
        return "<redacted:$scheme>"
    }

    return "<redacted:$scheme>"
}

/**
 * Replaces every HTTP(S) URL inside [message] with its sanitized origin.
 */
fun redactUrlsInLogMessage(message: String): String {
    return HTTP_URL_REGEX.replace(message) { match ->
        sanitizeUrlStringForLog(match.value)
    }
}
