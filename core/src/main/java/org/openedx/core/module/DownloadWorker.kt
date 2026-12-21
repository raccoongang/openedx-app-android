package org.openedx.core.module

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import org.koin.java.KoinJavaComponent.inject
import org.openedx.core.R
import org.openedx.core.instance.InstanceDatabases
import org.openedx.core.instance.InstanceProvider
import org.openedx.core.instance.RequestInstance
import org.openedx.core.instance.StorageNamespaceProvider
import org.openedx.core.module.db.DownloadDao
import org.openedx.core.module.db.DownloadModel
import org.openedx.core.module.db.DownloadedState
import org.openedx.core.module.download.AbstractDownloader.DownloadResult
import org.openedx.core.module.download.CurrentProgress
import org.openedx.core.module.download.DownloadHelper
import org.openedx.core.module.download.FileDownloader
import org.openedx.core.presentation.DownloadsAnalytics
import org.openedx.core.presentation.DownloadsAnalyticsEvent
import org.openedx.core.presentation.DownloadsAnalyticsKey
import org.openedx.core.system.notifier.DownloadFailed
import org.openedx.core.system.notifier.DownloadNotifier
import org.openedx.core.system.notifier.DownloadProgressChanged
import org.openedx.foundation.utils.FileUtil
import java.io.File

class DownloadWorker(
    val context: Context,
    parameters: WorkerParameters,
) : CoroutineWorker(context, parameters), CoroutineScope {

    private val notificationManager =
        context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    private val notificationBuilder = NotificationCompat.Builder(context, CHANNEL_ID)

    private val notifier by inject<DownloadNotifier>(DownloadNotifier::class.java)
    private val databases: InstanceDatabases by inject(InstanceDatabases::class.java)
    private val namespaces: StorageNamespaceProvider by inject(StorageNamespaceProvider::class.java)
    private val instanceProvider: InstanceProvider by inject(InstanceProvider::class.java)
    private val downloadHelper: DownloadHelper by inject(DownloadHelper::class.java)
    private val analytics: DownloadsAnalytics by inject(DownloadsAnalytics::class.java)

    private var downloadEnqueue = listOf<DownloadModel>()
    private var downloadError = mutableListOf<DownloadModel>()

    private val fileUtil: FileUtil by inject(FileUtil::class.java)
    private val folder = fileUtil.getExternalAppDir()

    private var currentDownload: DownloadModel? = null

    /**
     * The site whose queue is being worked through, starting with the one that enqueued us: its key, which picks its
     * host, token and token type, and the storage its queue lives in, shared with the app-level storage when the site
     * inherited it.
     */
    private var siteKey: String? = inputData.getString(KEY_INSTANCE_KEY)
    private var namespace = namespaces.namespaceFor(siteKey)
    private val downloadDao: DownloadDao
        get() = databases.downloadDao(namespace)
    private val isForSelectedSite: Boolean
        get() = namespace == namespaces.current
    private var lastUpdateTime = 0L

    private val fileDownloader by inject<FileDownloader>(FileDownloader::class.java)

    override suspend fun doWork(): Result {
        updateProgress()

        setForeground(createForegroundInfo())
        newDownload()
        fileDownloader.progressListener = null
        return Result.success()
    }

    private fun createForegroundInfo(): ForegroundInfo {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            createChannel()
        }
        val serviceType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        } else {
            0
        }

        return ForegroundInfo(
            NOTIFICATION_ID,
            notificationBuilder
                .setSmallIcon(R.drawable.core_ic_check_in_box)
                .setProgress(100, 0, false)
                .setPriority(NotificationManager.IMPORTANCE_LOW)
                .setContentText(context.getString(R.string.core_downloading_in_progress))
                .setContentTitle("")
                .build(),
            serviceType
        )
    }

    private fun updateProgress() {
        fileDownloader.progressListener = object : CurrentProgress {
            override fun progress(value: Long, size: Long) {
                val progress = 100 * value / size
                // Update no more than 5 times per sec
                if (!fileDownloader.isCanceled &&
                    (System.currentTimeMillis() - lastUpdateTime > PROGRESS_UPDATE_INTERVAL)
                ) {
                    lastUpdateTime = System.currentTimeMillis()

                    currentDownload?.let {
                        // Another site can use the same block IDs; only its own screens may see this.
                        if (isForSelectedSite) {
                            launch {
                                notifier.send(DownloadProgressChanged(it.id, value, size))
                            }
                        }

                        notificationManager.notify(
                            NOTIFICATION_ID,
                            notificationBuilder
                                .setSmallIcon(R.drawable.core_ic_check_in_box)
                                .setProgress(100, progress.toInt(), false)
                                .setPriority(NotificationManager.IMPORTANCE_LOW)
                                .setContentText(context.getString(R.string.core_downloading_in_progress))
                                .setContentTitle(it.title)
                                .build()
                        )
                    }
                }
            }
        }
    }

    private suspend fun newDownload() {
        if (!folder.exists()) {
            folder.mkdir()
        }

        downloadEnqueue = downloadDao.getAllDataFlow().first()
            .map { it.mapToDomain() }
            .filter { it.downloadedState == DownloadedState.WAITING }

        val downloadTask = downloadEnqueue.getOrNull(0)

        if (downloadTask != null) {
            // cancelled or removed since the queue was read: the next one
            if (!downloadHelper.startDownload(downloadTask, downloadDao)) return newDownload()
            currentDownload = downloadTask
            logEvent(DownloadsAnalyticsEvent.DOWNLOAD_STARTED)
            File(downloadTask.path).parentFile?.mkdirs()
            val (downloadResult, sharedArchiveIds) = download(downloadTask)
            val task = downloadTask.copy(sharedArchiveIds = sharedArchiveIds)
            when (downloadHelper.finishDownload(task, downloadResult, downloadDao)) {
                DownloadHelper.DownloadEnd.COMPLETED -> logEvent(DownloadsAnalyticsEvent.DOWNLOAD_COMPLETED)
                DownloadHelper.DownloadEnd.CANCELED -> logEvent(DownloadsAnalyticsEvent.DOWNLOAD_CANCELLED)
                DownloadHelper.DownloadEnd.FAILED -> {
                    logEvent(DownloadsAnalyticsEvent.DOWNLOAD_ERROR)
                    downloadError.add(downloadTask)
                }
            }
            newDownload()
        } else {
            // The site's queue is done: no download of it is fetching or unpacking a shared archive.
            downloadHelper.deleteUnusedSharedArchives(downloadDao, databases.courseDao(namespace), namespace)
            if (downloadError.isNotEmpty() && isForSelectedSite) {
                notifier.send(DownloadFailed(downloadError))
            }
            downloadError.clear()
            // Files queued on the site the learner switched to while this queue was running
            // would otherwise wait for the next change to their queue.
            if (!isForSelectedSite) {
                siteKey = instanceProvider.currentInstance?.key
                namespace = namespaces.namespaceFor(siteKey)
                newDownload()
            }
        }
    }

    /**
     * Downloads [task] with the credentials of the site that queued it, after the shared archives its page loads.
     * Returns the result and the ids of those shared archives.
     */
    private suspend fun download(task: DownloadModel): Pair<DownloadResult, List<String>> {
        val site = RequestInstance(siteKey)
        val (sharedResult, sharedArchiveIds) =
            downloadHelper.fetchSharedArchives(task, fileDownloader, databases.courseDao(namespace), site)
        val result = if (sharedResult == DownloadResult.SUCCESS) {
            fileDownloader.download(task.url, task.path, site)
        } else {
            sharedResult
        }
        return result to sharedArchiveIds
    }

    @RequiresApi(Build.VERSION_CODES.O)
    private fun createChannel() {
        val notificationChannel =
            NotificationChannel(CHANNEL_ID, CHANNEL_NAME, NotificationManager.IMPORTANCE_LOW)
        notificationManager.createNotificationChannel(notificationChannel)
    }

    fun logEvent(event: DownloadsAnalyticsEvent) {
        analytics.logEvent(
            event = event.eventName,
            params = buildMap {
                put(DownloadsAnalyticsKey.NAME.key, event.biValue)
            }
        )
    }

    companion object {
        const val WORKER_TAG = "downloadWorker"
        private const val KEY_INSTANCE_KEY = "instance_key"

        /** Input of a worker for the queue of the site [instanceKey], `null` for no instance. */
        fun inputData(instanceKey: String?): Data = workDataOf(KEY_INSTANCE_KEY to instanceKey)

        private const val CHANNEL_ID = "download_channel_ID"
        private const val CHANNEL_NAME = "download_channel_name"
        private const val NOTIFICATION_ID = 10
        private const val PROGRESS_UPDATE_INTERVAL = 200L
    }
}
