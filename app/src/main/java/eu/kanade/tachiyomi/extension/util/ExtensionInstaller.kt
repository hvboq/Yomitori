package eu.kanade.tachiyomi.extension.util

import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import eu.kanade.domain.base.BasePreferences
import eu.kanade.tachiyomi.extension.installer.Installer
import eu.kanade.tachiyomi.extension.model.Extension
import eu.kanade.tachiyomi.extension.model.InstallStep
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.util.storage.getUriCompat
import eu.kanade.tachiyomi.util.system.isPackageInstalled
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.launch
import logcat.LogPriority
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import tachiyomi.core.common.util.system.logcat
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/**
 * The installer which installs, updates and uninstalls the extensions.
 *
 * @param context The application context.
 */
internal class ExtensionInstaller(
    private val context: Context,
) {

    private val scope = CoroutineScope(Dispatchers.IO)
    private val activeJobs = ConcurrentHashMap<String, Job>()
    private val activeSteps = ConcurrentHashMap<Long, MutableStateFlow<InstallStep>>()
    private val extensionInstaller = Injekt.get<BasePreferences>().extensionInstaller

    private val httpClient: OkHttpClient = Injekt.get<NetworkHelper>().client
    private val downloadClient: OkHttpClient by lazy { buildDownloadClient(httpClient) }

    /**
     * Adds the given extension to the downloads queue and returns an observable containing its
     * step in the installation process.
     *
     * @param url The url of the apk.
     * @param extension The extension to install.
     * @param isUpdateForPrivatelyInstalled If this is an update for a privately installed extension
     */
    fun downloadAndInstall(
        url: String,
        extension: Extension,
        isUpdateForPrivatelyInstalled: Boolean = false,
    ): Flow<InstallStep> {
        val downloadId = downloadIdFor(extension.pkgName)
        cancelInstall(extension.pkgName)

        val step = MutableStateFlow(InstallStep.Pending)
        activeSteps[downloadId] = step

        val job = scope.launch {
            var tmpFile: File? = null
            var handedOff = false
            try {
                step.value = InstallStep.Downloading
                val validatedUrl = validateDownloadUrl(url)
                    ?: throw IOException("Invalid or insecure extension download URL")
                val downloadDir = File(context.cacheDir, EXTENSION_DOWNLOADS_DIR)
                if (!downloadDir.isDirectory && !downloadDir.mkdirs() && !downloadDir.isDirectory) {
                    throw IOException("Failed to create extension downloads directory")
                }
                val targetFile = File.createTempFile("extension_", ".apk", downloadDir)
                tmpFile = targetFile

                val request = Request.Builder().url(validatedUrl).build()
                downloadClient.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        throw IOException("Failed to download extension (HTTP ${response.code})")
                    }
                    val body = response.body
                    if (body.contentLength() > MAX_EXTENSION_APK_BYTES) {
                        throw IOException("Extension APK exceeds maximum allowed size")
                    }
                    body.byteStream().use { input ->
                        targetFile.outputStream().use { output ->
                            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                            var totalRead = 0L
                            while (true) {
                                currentCoroutineContext().ensureActive()
                                val count = input.read(buffer)
                                if (count < 0) break
                                totalRead += count
                                if (totalRead > MAX_EXTENSION_APK_BYTES) {
                                    throw IOException("Extension APK exceeds maximum allowed size")
                                }
                                output.write(buffer, 0, count)
                            }
                            if (totalRead <= 0L) {
                                throw IOException("Downloaded extension APK is empty")
                            }
                        }
                    }
                }

                val expectedSignatureHash = expectedSignatureHash(extension)
                if (!ExtensionLoader.validateDownloadedExtensionApk(
                        context = context,
                        apkFile = targetFile,
                        expectedPkgName = extension.pkgName,
                        expectedSignatureHash = expectedSignatureHash,
                    )
                ) {
                    throw IOException("Downloaded extension APK failed verification")
                }

                step.value = InstallStep.Installing
                handedOff = installApk(downloadId, targetFile, isUpdateForPrivatelyInstalled)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (e is InterruptedException) {
                    // Canceled
                } else {
                    logcat(LogPriority.ERROR, e)
                    step.value = InstallStep.Error
                }
            } finally {
                if (!handedOff) {
                    tmpFile?.delete()
                }
            }
        }

        activeJobs[extension.pkgName] = job

        return step.asStateFlow()
            .onCompletion {
                activeJobs.remove(extension.pkgName, job)
                activeSteps.remove(downloadId, step)
                job.cancel()
            }
    }

    /**
     * Starts an intent to install the extension at the given uri.
     *
     * @param tempFile The file of the extension to install. Delete after use.
     * @param isUpdateForPrivatelyInstalled If this install is an update for a privately installed extension
     * @return true if ownership of [tempFile] was transferred to an external activity/service.
     */
    private fun installApk(
        downloadId: Long,
        tempFile: File,
        isUpdateForPrivatelyInstalled: Boolean = false,
    ): Boolean {
        if (isUpdateForPrivatelyInstalled) {
            installApkPrivately(downloadId, tempFile)
            return false
        }

        return when (val installer = extensionInstaller.get()) {
            BasePreferences.ExtensionInstaller.LEGACY -> {
                val intent = Intent(context, ExtensionInstallActivity::class.java)
                    .setDataAndType(tempFile.getUriCompat(context), APK_MIME)
                    .putExtra(EXTRA_DOWNLOAD_ID, downloadId)
                    .setFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)

                context.startActivity(intent)
                true
            }

            BasePreferences.ExtensionInstaller.PRIVATE -> {
                installApkPrivately(downloadId, tempFile)
                false
            }

            else -> {
                val intent = ExtensionInstallService.getIntent(
                    context,
                    downloadId,
                    tempFile.getUriCompat(context),
                    installer,
                )
                try {
                    ContextCompat.startForegroundService(context, intent)
                    true
                } catch (e: IllegalStateException) {
                    logcat(LogPriority.WARN, e) { "Cannot start ExtensionInstallService foreground service" }
                    updateInstallStep(downloadId, InstallStep.Error)
                    false
                }
            }
        }
    }

    private fun installApkPrivately(downloadId: Long, tempFile: File) {
        try {
            if (ExtensionLoader.installPrivateExtensionFile(context, tempFile)) {
                updateInstallStep(downloadId, InstallStep.Installed)
            } else {
                updateInstallStep(downloadId, InstallStep.Error)
            }
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e) { "Failed to read downloaded extension file." }
            updateInstallStep(downloadId, InstallStep.Error)
        } finally {
            tempFile.delete()
        }
    }

    /**
     * Cancels extension install and remove from download manager and installer.
     */
    fun cancelInstall(pkgName: String) {
        activeJobs.remove(pkgName)?.cancel()
        Installer.cancelInstallQueue(context, downloadIdFor(pkgName))
    }

    /**
     * Starts an intent to uninstall the extension by the given package name.
     *
     * @param pkgName The package name of the extension to uninstall
     */
    fun uninstallApk(pkgName: String) {
        if (context.isPackageInstalled(pkgName)) {
            @Suppress("DEPRECATION")
            val intent = Intent(Intent.ACTION_UNINSTALL_PACKAGE, "package:$pkgName".toUri())
                .setFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
        } else {
            ExtensionLoader.uninstallPrivateExtension(context, pkgName)
            ExtensionInstallReceiver.notifyRemoved(context, pkgName)
        }
    }

    /**
     * Sets the step of the installation of an extension.
     *
     * @param downloadId The id of the download.
     * @param step New install step.
     */
    fun updateInstallStep(downloadId: Long, step: InstallStep) {
        activeSteps[downloadId]?.let { it.value = step }
    }

    companion object {
        const val APK_MIME = "application/vnd.android.package-archive"
        const val EXTRA_DOWNLOAD_ID = "ExtensionInstaller.extra.DOWNLOAD_ID"

        internal const val MAX_EXTENSION_APK_BYTES = 200L * 1024 * 1024
        private const val EXTENSION_DOWNLOADS_DIR = "extension_downloads"

        internal fun downloadIdFor(pkgName: String): Long = pkgName.hashCode().toLong() and 0x7FFF_FFFFL

        internal fun validateDownloadUrl(rawUrl: String): HttpUrl? {
            val parsed = rawUrl.toHttpUrlOrNull() ?: return null
            return parsed.takeIf(::isAllowedDownloadUrl)
        }

        internal fun isAllowedDownloadUrl(url: HttpUrl): Boolean {
            return url.isHttps &&
                url.host.isNotBlank() &&
                url.username.isEmpty() &&
                url.password.isEmpty() &&
                url.fragment == null
        }

        internal fun buildDownloadClient(baseClient: OkHttpClient): OkHttpClient {
            return baseClient.newBuilder()
                .followSslRedirects(false)
                .addNetworkInterceptor { chain ->
                    if (!isAllowedDownloadUrl(chain.request().url)) {
                        throw IOException("Disallowed extension download URL")
                    }
                    chain.proceed(chain.request())
                }
                .build()
        }

        internal fun expectedSignatureHash(extension: Extension): String? = when (extension) {
            is Extension.Available -> extension.store.signingKey.takeIf { extension.store.hasValidSigningKey }
            is Extension.Installed -> extension.store?.let { store ->
                store.signingKey.takeIf { store.hasValidSigningKey }
            }
            is Extension.Untrusted -> extension.signatureHash
        }
    }
}
