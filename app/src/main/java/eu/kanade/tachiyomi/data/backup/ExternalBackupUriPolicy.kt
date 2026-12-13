package eu.kanade.tachiyomi.data.backup

import android.content.Context
import android.content.pm.PackageManager
import android.content.pm.ProviderInfo
import android.net.Uri
import android.os.Build
import android.os.Process
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path
import java.nio.file.Paths

internal object ExternalBackupUriPolicy {
    private const val BACKUP_EXTENSION = ".tachibk"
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

    fun isSafeExternalBackupUri(context: Context, uri: Uri?): Boolean {
        return isSafeExternalBackupUri(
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
        )
    }

    internal fun isSafeExternalBackupUri(
        context: Context,
        uri: Uri?,
        myUidProvider: () -> Int,
        providerOwnershipResolver: (String) -> ProviderOwnership? = { authority ->
            resolveProviderInfo(context, authority)?.let { info ->
                ProviderOwnership(
                    packageName = info.packageName,
                    uid = info.applicationInfo?.uid,
                )
            }
        },
    ): Boolean {
        if (uri == null) return false
        val path = uri.path
        if (path.isNullOrBlank() || !path.endsWith(BACKUP_EXTENSION, ignoreCase = true)) {
            return false
        }

        return when (uri.scheme?.lowercase()) {
            "content" -> isSafeContentUri(context, uri, myUidProvider, providerOwnershipResolver)
            "file" -> isSafeFileUri(context, path)
            else -> false
        }
    }

    fun isAllowedRestoreSourceUri(context: Context, uri: Uri?): Boolean {
        return isAllowedRestoreSourceUri(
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
        )
    }

    internal fun isAllowedRestoreSourceUri(
        context: Context,
        uri: Uri?,
        myUidProvider: () -> Int,
        providerOwnershipResolver: (String) -> ProviderOwnership? = { authority ->
            resolveProviderInfo(context, authority)?.let { info ->
                ProviderOwnership(
                    packageName = info.packageName,
                    uid = info.applicationInfo?.uid,
                )
            }
        },
    ): Boolean {
        if (uri == null) return false
        return when (uri.scheme?.lowercase()) {
            "content" -> isSafeContentUri(context, uri, myUidProvider, providerOwnershipResolver)
            "file" -> {
                val path = uri.path
                !path.isNullOrBlank() &&
                    path.endsWith(BACKUP_EXTENSION, ignoreCase = true) &&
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
        val ownership = providerOwnershipResolver(authority)
        if (ownership != null) {
            if (ownership.packageName == context.packageName) return false
            if (ownership.uid == myUidProvider()) return false
        }
        return true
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
        return listOfNotNull(
            context.dataDir,
            context.filesDir,
            context.cacheDir,
            context.noBackupFilesDir,
            context.codeCacheDir,
        )
    }
}
