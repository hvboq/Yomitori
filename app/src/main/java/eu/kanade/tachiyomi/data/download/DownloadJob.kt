package eu.kanade.tachiyomi.data.download

import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.lifecycle.asFlow
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import eu.kanade.tachiyomi.R
import eu.kanade.tachiyomi.data.notification.Notifications
import eu.kanade.tachiyomi.util.system.NetworkState
import eu.kanade.tachiyomi.util.system.activeNetworkState
import eu.kanade.tachiyomi.util.system.networkStateFlow
import eu.kanade.tachiyomi.util.system.notificationBuilder
import eu.kanade.tachiyomi.util.system.setForegroundSafely
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import tachiyomi.domain.download.service.DownloadPreferences
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

/**
 * This worker is used to manage the downloader. The system can decide to stop the worker, in
 * which case the downloader is also stopped. It's also stopped while there's no network available.
 */
class DownloadJob(context: Context, workerParams: WorkerParameters) : CoroutineWorker(context, workerParams) {

    private val downloadManager: DownloadManager = Injekt.get()
    private val downloadPreferences: DownloadPreferences = Injekt.get()

    override suspend fun getForegroundInfo(): ForegroundInfo {
        val notification = applicationContext.notificationBuilder(Notifications.CHANNEL_DOWNLOADER_PROGRESS) {
            setContentTitle(applicationContext.getString(R.string.download_notifier_downloader_title))
            setSmallIcon(android.R.drawable.stat_sys_download)
        }.build()
        return ForegroundInfo(
            Notifications.ID_DOWNLOAD_CHAPTER_PROGRESS,
            notification,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            } else {
                0
            },
        )
    }

    override suspend fun doWork(): Result {
        val parentJob = requireNotNull(currentCoroutineContext()[Job])
        val session = downloadManager.claimWorker(id, runAttemptCount, parentJob) ?: return Result.failure()
        var failure: Throwable? = null
        return try {
            downloadManager.awaitInitialization()
            val started = downloadManager.startWorker(session, inputData.getBoolean(RETRY_ERRORS, true)) {
                networkStopReason(
                    applicationContext.activeNetworkState(),
                    downloadPreferences.downloadOnlyOverWifi.get(),
                )
            }
            if (!started) return Result.failure()
            setForegroundSafely()
            coroutineScope {
                val monitor = launch {
                    combine(
                        applicationContext.networkStateFlow(),
                        downloadPreferences.downloadOnlyOverWifi.changes(),
                    ) { state, requireWifi -> networkStopReason(state, requireWifi) }
                        .distinctUntilChanged()
                        .collect { reason ->
                            if (reason != null) downloadManager.stopWorker(session, reason)
                        }
                }
                try {
                    downloadManager.awaitWorker(session)
                    Result.success()
                } finally {
                    withContext(NonCancellable) { monitor.cancelAndJoin() }
                }
            }
        } catch (error: Throwable) {
            failure = error
            throw error
        } finally {
            try {
                downloadManager.finishWorker(session)
            } catch (drainFailure: Throwable) {
                val combined = DownloadWorkerFailure.combine(failure, drainFailure)
                if (combined !== failure) throw combined
            }
        }
    }

    /** Policy decisions have no effect until the current session applies them. */
    private fun networkStopReason(state: NetworkState, requireWifi: Boolean): String? = when {
        !state.isOnline -> applicationContext.getString(R.string.download_notifier_no_network)
        requireWifi && !state.isWifi -> applicationContext.getString(R.string.download_notifier_text_only_wifi)
        else -> null
    }

    companion object {
        private const val TAG = "Downloader"
        private const val RETRY_ERRORS = "retry_errors"

        fun start(context: Context, retryErrors: Boolean = true) {
            val request = OneTimeWorkRequestBuilder<DownloadJob>()
                .addTag(TAG)
                .setInputData(workDataOf(RETRY_ERRORS to retryErrors))
                .build()
            val workManager = WorkManager.getInstance(context)
            Injekt.get<DownloadManager>().reserveWorker(request.id) {
                workManager.enqueueUniqueWork(TAG, ExistingWorkPolicy.REPLACE, request)
            }
        }

        fun stop(context: Context) {
            WorkManager.getInstance(context)
                .cancelUniqueWork(TAG)
        }

        fun isRunning(context: Context): Boolean {
            return WorkManager.getInstance(context)
                .getWorkInfosForUniqueWork(TAG)
                .get()
                .let { list -> list.count { it.state == WorkInfo.State.RUNNING } == 1 }
        }

        fun isRunningFlow(context: Context): Flow<Boolean> {
            return WorkManager.getInstance(context)
                .getWorkInfosForUniqueWorkLiveData(TAG)
                .asFlow()
                .map { list -> list.count { it.state == WorkInfo.State.RUNNING } == 1 }
        }
    }
}
