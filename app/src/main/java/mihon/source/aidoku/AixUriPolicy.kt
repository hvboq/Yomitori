package mihon.source.aidoku

import android.content.Context
import android.content.pm.PackageManager
import android.content.pm.ProviderInfo
import android.net.Uri
import android.os.Build
import android.os.Process
import android.provider.OpenableColumns
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path
import java.nio.file.Paths

internal object AixUriPolicy {
    private const val AIX_EXTENSION = ".aix"
    private val RESTRICTED_FILE_PREFIXES = listOf(
        "/data/data/",
        "/data/user/",
        "/data/user_de/",
        "/proc/",
        "/dev/",
        "/sys/",
    )

    internal data class ProviderOwnership(
        val packageName: String?,
        val uid: Int?,
    )

    fun isSafeExternalAixUri(context: Context, uri: Uri?): Boolean {
        return isSafeExternalAixUri(
            context = context,
            uri = uri,
            myUidProvider = Process::myUid,
            providerOwnershipResolver = { authority ->
                resolveProviderInfo(context, authority)?.let { info ->
                    ProviderOwnership(
                        packageName = info.packageName,
                        uid = info.applicationInfo?.uid,
                    )
                }
            },
            displayNameResolver = { targetUri -> queryDisplayName(context, targetUri) },
            mimeTypeResolver = { targetUri -> runCatching { context.contentResolver.getType(targetUri) }.getOrNull() },
        )
    }

    internal fun isSafeExternalAixUri(
        context: Context,
        uri: Uri?,
        myUidProvider: () -> Int,
        providerOwnershipResolver: (String) -> ProviderOwnership?,
        displayNameResolver: (Uri) -> String? = { null },
        mimeTypeResolver: (Uri) -> String? = { null },
    ): Boolean {
        if (uri == null) return false
        return when (uri.scheme?.lowercase()) {
            "content" -> {
                if (!isSafeContentUri(context, uri, myUidProvider, providerOwnershipResolver)) {
                    return false
                }
                val pathOk = uri.path?.endsWith(AIX_EXTENSION, ignoreCase = true) == true
                val lastSegOk = uri.lastPathSegment?.endsWith(AIX_EXTENSION, ignoreCase = true) == true
                val nameOk = displayNameResolver(uri)?.endsWith(AIX_EXTENSION, ignoreCase = true) == true
                val mime = mimeTypeResolver(uri)?.lowercase().orEmpty()
                val mimeOk = mime == "application/x-aidoku-source" || mime == "application/vnd.aidoku.aix"
                pathOk || lastSegOk || nameOk || mimeOk
            }
            "file" -> {
                val path = uri.path
                !path.isNullOrBlank() &&
                    path.endsWith(AIX_EXTENSION, ignoreCase = true) &&
                    isSafeFileUri(context, path)
            }
            else -> false
        }
    }

    private fun isSafeContentUri(
        context: Context,
        uri: Uri,
        myUidProvider: () -> Int,
        providerOwnershipResolver: (String) -> ProviderOwnership?,
    ): Boolean {
        val rawAuthority = uri.authority?.trim().orEmpty()
        if (rawAuthority.isEmpty()) return false
        val authority = rawAuthority.substringAfterLast('@')
        if (authority.isEmpty()) return false
        if (authority.equals("${context.packageName}.provider", ignoreCase = true)) {
            return false
        }
        val lowerAuth = authority.lowercase()
        if (
            lowerAuth == "contacts" ||
            lowerAuth == "com.android.contacts" ||
            lowerAuth == "telephony" ||
            lowerAuth == "settings" ||
            lowerAuth == "call_log" ||
            lowerAuth == "sms" ||
            lowerAuth == "mms" ||
            lowerAuth == "com.android.calendar"
        ) {
            return false
        }
        val ownership = providerOwnershipResolver(authority)
        if (ownership != null) {
            if (ownership.packageName == context.packageName) return false
            if (ownership.uid == myUidProvider()) return false
        }
        return true
    }

    private fun queryDisplayName(context: Context, uri: Uri): String? {
        return runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) cursor.getString(idx) else null
                } else {
                    null
                }
            }
        }.getOrNull()
    }

    private fun resolveProviderInfo(context: Context, authority: String): ProviderInfo? {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.resolveContentProvider(
                    authority,
                    PackageManager.ComponentInfoFlags.of(0L),
                )
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.resolveContentProvider(authority, 0)
            }
        } catch (_: SecurityException) {
            null
        }
    }

    private fun isSafeFileUri(context: Context, rawPath: String): Boolean {
        if (rawPath.isBlank() || rawPath.contains('\u0000')) return false
        val normalized = try {
            Paths.get(rawPath).toAbsolutePath().normalize()
        } catch (_: InvalidPathException) {
            return false
        }
        if (!normalized.isAbsolute) return false
        if (Files.isSymbolicLink(normalized)) return false

        val canonical = try {
            if (Files.exists(normalized)) {
                normalized.toRealPath()
            } else {
                normalized.toFile().canonicalFile.toPath()
            }
        } catch (_: IOException) {
            return false
        } catch (_: SecurityException) {
            return false
        }

        if (hasRestrictedPrefix(normalized) || hasRestrictedPrefix(canonical)) {
            return false
        }

        val appPrivateDirs = collectAppPrivateDirs(context)
        for (dir in appPrivateDirs) {
            val dirNormalized = try {
                dir.toPath().toAbsolutePath().normalize()
            } catch (_: InvalidPathException) {
                continue
            }
            val dirCanonical = try {
                dir.canonicalFile.toPath()
            } catch (_: IOException) {
                dirNormalized
            }
            if (normalized.startsWith(dirNormalized) || canonical.startsWith(dirCanonical)) {
                return false
            }
        }
        return true
    }

    private fun hasRestrictedPrefix(path: Path): Boolean {
        val normalizedString = path.toString().replace('\\', '/')
        return RESTRICTED_FILE_PREFIXES.any { prefix ->
            val withoutSlash = prefix.removeSuffix("/")
            normalizedString == withoutSlash || normalizedString.startsWith(prefix)
        }
    }

    private fun collectAppPrivateDirs(context: Context): List<File> {
        val externalFiles = runCatching { context.getExternalFilesDirs(null).filterNotNull() }.getOrDefault(emptyList())
        val externalCache = runCatching { context.externalCacheDirs.filterNotNull() }.getOrDefault(emptyList())
        return listOfNotNull(
            context.dataDir,
            context.filesDir,
            context.cacheDir,
            context.noBackupFilesDir,
            context.codeCacheDir,
        ) + externalFiles + externalCache
    }
}
