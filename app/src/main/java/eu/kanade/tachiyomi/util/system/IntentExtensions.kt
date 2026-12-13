package eu.kanade.tachiyomi.util.system

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.core.content.IntentCompat
import androidx.core.net.toUri
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.i18n.MR
import java.io.Serializable
import java.util.Locale

private val WEB_SHARE_SCHEMES = setOf("http", "https")
private val BLOCKED_INTERNAL_SHARE_DIRS = setOf(
    "translation",
    "exts",
    "models",
    "saf-models",
    "datastore",
    "databases",
    "shared_prefs",
    "no_backup",
)

internal fun isAllowedShareStreamUri(context: Context, uri: Uri): Boolean {
    if (!uri.scheme.equals("content", ignoreCase = true)) return false
    val authority = uri.authority?.trim()?.substringAfterLast('@').orEmpty()
    if (authority.isEmpty()) return false

    val rawPaths = listOfNotNull(uri.encodedPath, uri.path)
    if (rawPaths.isEmpty()) return false
    for (candidate in rawPaths) {
        if (
            candidate.contains('\u0000') ||
            candidate.contains('\\') ||
            candidate.contains("%00", ignoreCase = true) ||
            candidate.contains("%2e", ignoreCase = true) ||
            candidate.contains("%5c", ignoreCase = true)
        ) {
            return false
        }
        if (candidate.split('/').any { it == ".." }) {
            return false
        }
    }

    if (authority.equals("${context.packageName}.provider", ignoreCase = true)) {
        val decodedPath = uri.path ?: return false
        val segments = decodedPath.split('/').filter { it.isNotEmpty() }
        if (segments.isEmpty()) return false
        if (segments.first().equals("int_files", ignoreCase = true)) {
            if (segments.size < 2) return false
            val subDir = segments[1].lowercase(Locale.ROOT)
            if (subDir in BLOCKED_INTERNAL_SHARE_DIRS) return false
        }
    }

    return true
}

internal fun isSafeWebShareUri(scheme: String?, host: String?): Boolean {
    return scheme?.lowercase() in WEB_SHARE_SCHEMES && !host.isNullOrBlank()
}

internal fun isSafeWebShareUrl(rawUrl: String?): Boolean {
    val trimmed = rawUrl?.trim().orEmpty()
    if (trimmed.isEmpty() || trimmed.any { it.isISOControl() }) return false
    val parsed = trimmed.toHttpUrlOrNull() ?: return false
    return isSafeWebShareUri(parsed.scheme, parsed.host)
}

fun String.toWebLinkShareIntent(context: Context): Intent? {
    val trimmed = trim()
    if (!isSafeWebShareUrl(trimmed)) return null
    val uri = trimmed.toUri()
    if (!isSafeWebShareUri(uri.scheme, uri.host)) return null
    return uri.toShareIntent(context, type = "text/plain")
}

fun Uri.toShareIntent(context: Context, type: String = "image/*", message: String? = null): Intent {
    val uri = this
    val normalizedScheme = uri.scheme?.lowercase()

    val shareIntent = Intent(Intent.ACTION_SEND).apply {
        when (normalizedScheme) {
            "http", "https" -> {
                putExtra(Intent.EXTRA_TEXT, uri.toString())
                setType(if (type.startsWith("text/")) type else "text/plain")
            }
            "content" -> {
                if (isAllowedShareStreamUri(context, uri)) {
                    message?.let { putExtra(Intent.EXTRA_TEXT, it) }
                    putExtra(Intent.EXTRA_STREAM, uri)
                    clipData = ClipData.newRawUri(null, uri)
                    setType(type)
                    flags = Intent.FLAG_GRANT_READ_URI_PERMISSION
                } else {
                    setType("text/plain")
                }
            }
            else -> {
                setType("text/plain")
            }
        }
    }

    return Intent.createChooser(shareIntent, context.stringResource(MR.strings.action_share)).apply {
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
}

inline fun <reified T> Intent.getParcelableExtraCompat(name: String): T? {
    return IntentCompat.getParcelableExtra(this, name, T::class.java)
}

inline fun <reified T : Serializable> Intent.getSerializableExtraCompat(name: String): T? {
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        getSerializableExtra(name, T::class.java)
    } else {
        @Suppress("DEPRECATION")
        getSerializableExtra(name) as? T
    }
}
