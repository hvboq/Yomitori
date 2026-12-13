package eu.kanade.tachiyomi.data.updater

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.content.pm.PackageInfoCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import eu.kanade.tachiyomi.data.notification.Notifications
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.network.ProgressListener
import eu.kanade.tachiyomi.network.awaitSuccess
import eu.kanade.tachiyomi.network.newCachelessCallWithProgress
import eu.kanade.tachiyomi.util.lang.Hash
import eu.kanade.tachiyomi.util.system.notificationBuilder
import eu.kanade.tachiyomi.util.system.setForegroundSafely
import eu.kanade.tachiyomi.util.system.workManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.i18n.MR
import uy.kohesive.injekt.injectLazy
import java.io.File
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

class AppUpdateDownloadJob(private val context: Context, workerParams: WorkerParameters) :
    CoroutineWorker(context, workerParams) {

    private val network: NetworkHelper by injectLazy()

    override suspend fun doWork(): Result {
        val url = inputData.getString(EXTRA_DOWNLOAD_URL)

        if (url.isNullOrEmpty() || validateUpdateUrl(url) == null) {
            return Result.failure()
        }

        setForegroundSafely()

        return try {
            withIOContext { downloadApk(url) }
            Result.success(workDataOf(PROGRESS to 100, EXTRA_DOWNLOAD_URL to url))
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            Result.failure()
        }
    }

    override suspend fun getForegroundInfo(): ForegroundInfo {
        val notification = context.notificationBuilder(Notifications.CHANNEL_APP_UPDATE)
            .setContentTitle(context.stringResource(MR.strings.update_check_notification_update_available))
            .setContentText(context.stringResource(MR.strings.update_check_notification_download_in_progress))
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setOngoing(true)
            .build()

        return ForegroundInfo(
            Notifications.ID_APP_UPDATER,
            notification,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            } else {
                0
            },
        )
    }

    /**
     * Called to start downloading apk of new update
     *
     * @param url url location of file
     */
    private suspend fun downloadApk(url: String) {
        val validatedUrl = validateUpdateUrl(url)
            ?: throw IOException("Disallowed update download URL")
        deleteLegacyExternalUpdateApk(context)

        val progressListener = object : ProgressListener {
            // Progress of the download
            var savedProgress = 0

            // Keep track of the last notification sent to avoid posting too many.
            var lastTick = 0L

            override fun update(bytesRead: Long, contentLength: Long, done: Boolean) {
                if (contentLength <= 0L) return
                val progress = (100 * (bytesRead.toFloat() / contentLength)).toInt().coerceIn(0, 100)
                val currentTime = System.currentTimeMillis()
                if (progress > savedProgress && currentTime - 200 > lastTick) {
                    savedProgress = progress
                    lastTick = currentTime
                    setProgressAsync(workDataOf(PROGRESS to progress, EXTRA_DOWNLOAD_URL to url))
                }
            }
        }

        val updateClient = buildUpdateClient(network.client)
        val apkFile = updateApk(context)
        val updatesDir = apkFile.parentFile
            ?: throw IOException("Missing update cache directory")
        if (!updatesDir.isDirectory && !updatesDir.mkdirs() && !updatesDir.isDirectory) {
            throw IOException("Failed to create update cache directory")
        }

        var tmpApk: File? = null
        try {
            updateClient.newCachelessCallWithProgress(GET(validatedUrl.toString()), progressListener)
                .awaitSuccess()
                .use { response ->
                    val body = response.body
                    if (body.contentLength() > MAX_UPDATE_APK_BYTES) {
                        throw IOException("Update APK exceeds maximum allowed size")
                    }
                    val staged = File.createTempFile("update_", ".apk.tmp", updatesDir)
                    tmpApk = staged
                    body.byteStream().use { input ->
                        staged.outputStream().use { output ->
                            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                            var totalRead = 0L
                            while (true) {
                                currentCoroutineContext().ensureActive()
                                val count = input.read(buffer)
                                if (count < 0) break
                                totalRead += count
                                if (totalRead > MAX_UPDATE_APK_BYTES) {
                                    throw IOException("Update APK exceeds maximum allowed size")
                                }
                                output.write(buffer, 0, count)
                            }
                            if (totalRead <= 0L) {
                                throw IOException("Downloaded update APK is empty")
                            }
                        }
                    }

                    if (!validateUpdateApk(context, staged)) {
                        throw IOException("Downloaded update APK failed verification")
                    }

                    try {
                        Files.move(
                            staged.toPath(),
                            apkFile.toPath(),
                            StandardCopyOption.ATOMIC_MOVE,
                            StandardCopyOption.REPLACE_EXISTING,
                        )
                    } catch (_: AtomicMoveNotSupportedException) {
                        Files.move(
                            staged.toPath(),
                            apkFile.toPath(),
                            StandardCopyOption.REPLACE_EXISTING,
                        )
                    }
                }
        } finally {
            tmpApk?.takeIf(File::exists)?.delete()
        }
    }

    companion object {
        const val TAG = "AppUpdateDownload"

        const val PROGRESS = "progress"

        const val EXTRA_DOWNLOAD_URL = "DOWNLOAD_URL"

        internal const val MAX_UPDATE_APK_BYTES = 300L * 1024 * 1024
        private const val UPDATES_DIR = "updates"
        private const val UPDATE_APK_NAME = "update.apk"

        private val ALLOWED_UPDATE_HOSTS = setOf(
            "github.com",
            "api.github.com",
            "objects.githubusercontent.com",
            "release-assets.githubusercontent.com",
            "codeload.github.com",
        )

        @Suppress("DEPRECATION")
        private val SIGNING_FLAGS: Int
            get() = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                PackageManager.GET_SIGNING_CERTIFICATES
            } else {
                PackageManager.GET_SIGNATURES
            }

        fun updateApk(context: Context): File {
            val dir = File(context.cacheDir, UPDATES_DIR)
            if (!dir.isDirectory) {
                dir.mkdirs()
            }
            return File(dir, UPDATE_APK_NAME)
        }

        private fun deleteLegacyExternalUpdateApk(context: Context) {
            runCatching {
                context.externalCacheDir?.let { File(it, UPDATE_APK_NAME).takeIf(File::exists)?.delete() }
            }
        }

        internal fun validateUpdateUrl(rawUrl: String): HttpUrl? {
            val parsed = rawUrl.toHttpUrlOrNull() ?: return null
            return parsed.takeIf(::isAllowedUpdateUrl)
        }

        internal fun isAllowedUpdateUrl(url: HttpUrl): Boolean {
            return url.isHttps &&
                url.host.lowercase() in ALLOWED_UPDATE_HOSTS &&
                url.username.isEmpty() &&
                url.password.isEmpty() &&
                url.fragment == null
        }

        internal fun buildUpdateClient(baseClient: OkHttpClient): OkHttpClient {
            return baseClient.newBuilder()
                .followSslRedirects(false)
                .addNetworkInterceptor { chain ->
                    if (!isAllowedUpdateUrl(chain.request().url)) {
                        throw IOException("Disallowed update download URL")
                    }
                    chain.proceed(chain.request())
                }
                .build()
        }

        fun validateUpdateApk(context: Context, apkFile: File): Boolean {
            if (!apkFile.isFile || apkFile.length() <= 0L || apkFile.length() > MAX_UPDATE_APK_BYTES) {
                return false
            }
            val pm = context.packageManager
            val archivePkg = getPackageArchiveInfoCompat(pm, apkFile.absolutePath)
            val installedPkg = runCatching {
                getPackageInfoCompat(pm, context.packageName)
            }.getOrNull()
            return validateUpdatePackageInfo(
                archivePkg = archivePkg,
                installedPkg = installedPkg,
                expectedPackageName = context.packageName,
            )
        }

        internal fun validateUpdatePackageInfo(
            archivePkg: PackageInfo?,
            installedPkg: PackageInfo?,
            expectedPackageName: String,
            signaturesProvider: (PackageInfo) -> Set<String> = ::getSignatureDigests,
            versionCodeProvider: (PackageInfo) -> Long = PackageInfoCompat::getLongVersionCode,
        ): Boolean {
            if (archivePkg == null || installedPkg == null) return false
            if (archivePkg.packageName != expectedPackageName) return false
            if (versionCodeProvider(archivePkg) < versionCodeProvider(installedPkg)) return false
            val archiveSignatures = signaturesProvider(archivePkg)
            val installedSignatures = signaturesProvider(installedPkg)
            if (archiveSignatures.isEmpty() || installedSignatures.isEmpty()) return false
            return archiveSignatures == installedSignatures
        }

        private fun getPackageArchiveInfoCompat(pm: PackageManager, archivePath: String): PackageInfo? {
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageArchiveInfo(archivePath, PackageManager.PackageInfoFlags.of(SIGNING_FLAGS.toLong()))
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageArchiveInfo(archivePath, SIGNING_FLAGS)
            }
        }

        private fun getPackageInfoCompat(pm: PackageManager, packageName: String): PackageInfo {
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(SIGNING_FLAGS.toLong()))
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(packageName, SIGNING_FLAGS)
            }
        }

        internal fun getSignatureDigests(pkgInfo: PackageInfo): Set<String> {
            val signatures = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val signingInfo = pkgInfo.signingInfo ?: return emptySet()
                if (signingInfo.hasMultipleSigners()) {
                    signingInfo.apkContentsSigners
                } else {
                    signingInfo.signingCertificateHistory ?: signingInfo.apkContentsSigners
                }
            } else {
                @Suppress("DEPRECATION")
                pkgInfo.signatures
            }
            return signatures.orEmpty().map { Hash.sha256(it.toByteArray()) }.toSet()
        }

        fun start(context: Context, url: String) {
            val constraints = Constraints(
                requiredNetworkType = NetworkType.CONNECTED,
            )

            val request = OneTimeWorkRequestBuilder<AppUpdateDownloadJob>()
                .setConstraints(constraints)
                .addTag(TAG)
                .setInputData(workDataOf(EXTRA_DOWNLOAD_URL to url))
                .build()

            context.workManager.enqueueUniqueWork(TAG, ExistingWorkPolicy.REPLACE, request)
        }

        fun stop(context: Context) {
            context.workManager.cancelUniqueWork(TAG)
        }
    }
}
