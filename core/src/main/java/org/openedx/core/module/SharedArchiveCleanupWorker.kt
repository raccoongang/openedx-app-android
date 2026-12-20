package org.openedx.core.module

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import org.koin.java.KoinJavaComponent.inject
import org.openedx.core.instance.InstanceDatabases
import org.openedx.core.instance.StorageNamespace
import org.openedx.core.module.download.DownloadHelper

/**
 * Deletes one site's shared archives that no block uses any more, after the learner removed downloads. The download
 * worker does the same when it has gone through a site's queue; this one covers removals made while nothing is
 * downloading. Both go through [DownloadHelper.deleteUnusedSharedArchives], which never runs during a fetch.
 */
class SharedArchiveCleanupWorker(
    context: Context,
    parameters: WorkerParameters,
) : CoroutineWorker(context, parameters) {

    private val databases: InstanceDatabases by inject(InstanceDatabases::class.java)
    private val downloadHelper: DownloadHelper by inject(DownloadHelper::class.java)

    override suspend fun doWork(): Result {
        val namespace = StorageNamespace(inputData.getString(KEY_INSTANCE_KEY))
        downloadHelper.deleteUnusedSharedArchives(
            databases.downloadDao(namespace),
            databases.courseDao(namespace),
            namespace,
        )
        return Result.success()
    }

    companion object {
        private const val KEY_INSTANCE_KEY = "instance_key"

        /** Queues the clean-up of [namespace]'s site after any already queued for it. */
        fun enqueue(workManager: WorkManager, namespace: StorageNamespace) {
            val request = OneTimeWorkRequestBuilder<SharedArchiveCleanupWorker>()
                .setInputData(workDataOf(KEY_INSTANCE_KEY to namespace.instanceKey))
                .build()
            workManager.enqueueUniqueWork(
                "sharedArchiveCleanup:${namespace.instanceKey.orEmpty()}",
                ExistingWorkPolicy.APPEND_OR_REPLACE,
                request,
            )
        }
    }
}
