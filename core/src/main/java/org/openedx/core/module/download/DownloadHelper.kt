package org.openedx.core.module.download

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.openedx.core.data.storage.CorePreferences
import org.openedx.core.data.storage.CourseDao
import org.openedx.core.domain.model.Block
import org.openedx.core.instance.RequestInstance
import org.openedx.core.instance.StorageNamespace
import org.openedx.core.instance.StorageNamespaceProvider
import org.openedx.core.module.db.DownloadDao
import org.openedx.core.module.db.DownloadModel
import org.openedx.core.module.db.DownloadModelEntity
import org.openedx.core.module.db.DownloadedState
import org.openedx.core.module.db.FileType
import org.openedx.core.module.download.AbstractDownloader.DownloadResult
import org.openedx.core.utils.PARTIAL_SUFFIX
import org.openedx.core.utils.PREVIOUS_SUFFIX
import org.openedx.core.utils.Sha1Util
import org.openedx.core.utils.unzipFile
import org.openedx.foundation.utils.FileUtil
import java.io.File

class DownloadHelper(
    private val preferencesManager: CorePreferences,
    private val fileUtil: FileUtil,
    private val namespaces: StorageNamespaceProvider,
) {

    /**
     * Files are named after their URL, and two sites can serve the same URL (a shared CDN, the
     * same video). Each instance therefore downloads into a folder of its own; the legacy
     * namespace keeps using [baseFolder] itself, where existing downloads already are.
     */
    internal fun instanceFolder(baseFolder: String, namespace: StorageNamespace = namespaces.current): String {
        val segment = namespace.fileSegment ?: return baseFolder
        val folder = File(File(baseFolder, INSTANCES_FOLDER), segment)
        folder.mkdirs()
        return folder.path
    }

    fun generateDownloadModelFromBlock(
        baseFolder: String,
        block: Block,
        courseId: String
    ): DownloadModel? {
        val folder = instanceFolder(baseFolder)
        return when (val downloadableType = block.downloadableType) {
            FileType.VIDEO -> {
                val videoInfo =
                    block.studentViewData?.encodedVideos?.getPreferredVideoInfoForDownloading(
                        preferencesManager.videoSettings.videoDownloadQuality
                    )
                val size = videoInfo?.fileSize ?: 0
                val url = videoInfo?.url ?: ""
                val extension = url.split('.').lastOrNull() ?: "mp4"
                val path =
                    folder + File.separator + "${Sha1Util.SHA1(url)}.$extension"
                DownloadModel(
                    block.id,
                    block.displayName,
                    courseId,
                    size,
                    path,
                    url,
                    downloadableType,
                    DownloadedState.WAITING,
                    null
                )
            }

            FileType.X_BLOCK -> {
                val url = if (block.downloadableType == FileType.X_BLOCK) {
                    block.offlineDownload?.fileUrl ?: ""
                } else {
                    ""
                }
                val size = block.offlineDownload?.fileSize ?: 0
                val extension = "zip"
                val path =
                    folder + File.separator + "${Sha1Util.SHA1(url)}.$extension"
                val lastModified = block.offlineDownload?.lastModified
                DownloadModel(
                    block.id,
                    block.displayName,
                    courseId,
                    size,
                    path,
                    url,
                    downloadableType,
                    DownloadedState.WAITING,
                    lastModified
                )
            }

            null -> null
        }
    }

    suspend fun updateDownloadStatus(downloadModel: DownloadModel): DownloadModel? {
        return when (downloadModel.type) {
            FileType.VIDEO -> {
                downloadModel.copy(
                    downloadedState = DownloadedState.DOWNLOADED,
                    size = File(downloadModel.path).length()
                )
            }

            FileType.X_BLOCK -> {
                val unzippedFolderPath =
                    unzipFile(File(downloadModel.path), unpackedFolder(downloadModel.path)) ?: return null
                downloadModel.copy(
                    downloadedState = DownloadedState.DOWNLOADED,
                    size = calculateDirectorySize(File(unzippedFolderPath)),
                    path = unzippedFolderPath
                )
            }
        }
    }

    /**
     * Before [next], a block's newer archive, is queued in place of [previous], its downloaded version: moves the
     * previous version's unpacked folder to where the newer one will unpack, when the archive's URL, and so its
     * folder, changed. The previous version then stays the one to open until the newer one replaces it, and is the
     * one a failed update goes back to ([previousVersion]). Its page keeps loading the site's shared archives from
     * `../shared/`, the same folder. What an earlier attempt left where the newer one unpacks is no version the block
     * has, and makes way.
     *
     * Returns whether [next] may be queued: false when the previous version could not be moved, and is still where
     * [previous] points, so that its row stays until a later refresh tries again.
     */
    fun carryOverPreviousVersion(previous: DownloadModel, next: DownloadModel): Boolean {
        val from = unpackedFolder(previous.path)
        val to = unpackedFolder(next.path)
        val hasVersionToMove = previous.type == FileType.X_BLOCK && next.type == FileType.X_BLOCK &&
            from != to && File(from, INDEX_PAGE).isFile
        return !hasVersionToMove || (!to.exists() || to.deleteRecursively()) && from.renameTo(to)
    }

    /**
     * The row that points a block whose newer archive failed back at its previous version, still unpacked on the
     * device, with the shared archives that version's page loads. Its last_modified is left out, so that the next
     * refresh of the course finds the block outdated and queues the update again. Null when there is no previous
     * version.
     */
    fun previousVersion(downloadModel: DownloadModel): DownloadModel? {
        val folder = unpackedFolder(downloadModel.path)
        val page = File(folder, INDEX_PAGE).takeIf { downloadModel.type == FileType.X_BLOCK && it.isFile }
            ?: return null
        val sharedIds = SHARED_REFERENCE.findAll(page.readText()).map { it.groupValues[1] }.distinct().toList()
        return downloadModel.copy(
            downloadedState = DownloadedState.DOWNLOADED,
            path = folder.path,
            size = calculateDirectorySize(folder),
            lastModified = null,
            sharedArchiveIds = sharedIds,
        )
    }

    /**
     * Deletes the files of [downloadModel]: a video's file; a block's archive, its unpacked folder and what an
     * interrupted unpack left beside it, whichever exist. A path that is not inside the download folder once `..` and
     * links are resolved is left alone.
     */
    fun deleteFiles(downloadModel: DownloadModel) {
        val folder = fileUtil.getExternalAppDir().canonicalPath + File.separator
        val paths = when (downloadModel.type) {
            FileType.VIDEO -> listOf(downloadModel.path)
            FileType.X_BLOCK -> unpackedFolder(downloadModel.path).path.let {
                listOf(it.removeSuffix(UNPACKED_SUFFIX), it, it + PARTIAL_SUFFIX, it + PREVIOUS_SUFFIX)
            }
        }
        paths.map(::File).filter { it.canonicalPath.startsWith(folder) }.forEach { it.deleteRecursively() }
    }

    /**
     * Puts the shared archives that the cached structure of a block's course lists into `shared/<id>/` beside the
     * block's archive, those not there yet, with [downloader] and the credentials of [site]. The pages of the block
     * load them from `../shared/<id>/`. Returns the first failure, so that the block fails with it, and the ids the
     * block's page loads. A course without a cached structure in [courseDao] fails; videos need none.
     */
    suspend fun fetchSharedArchives(
        downloadModel: DownloadModel,
        downloader: AbstractDownloader,
        courseDao: CourseDao,
        site: RequestInstance,
    ): Pair<DownloadResult, List<String>> = sharedArchivesLock.withLock {
        val archives = if (downloadModel.type == FileType.X_BLOCK) {
            courseDao.getSharedArchives(downloadModel.courseId)?.sharedArchives
        } else {
            emptyList()
        }
        val blockFolder = File(downloadModel.path).parentFile ?: return@withLock DownloadResult.ERROR to emptyList()
        val sharedFolder = sharedFolder(blockFolder)
        var result = if (archives == null) DownloadResult.ERROR else DownloadResult.SUCCESS
        for (archive in archives.orEmpty()) {
            val id = archive.id?.takeIf { SHARED_ARCHIVE_ID.matches(it) }
            val url = archive.fileUrl
            result = when {
                id == null || url == null -> DownloadResult.ERROR
                File(sharedFolder, id).isDirectory -> DownloadResult.SUCCESS
                else -> downloadSharedArchive(sharedFolder, id, url, downloader, site)
            }
            if (result != DownloadResult.SUCCESS) break
        }
        result to archives.orEmpty().mapNotNull { it.id }
    }

    /** Downloads a shared archive to a temporary file in [sharedFolder] and unpacks it into `<sharedFolder>/<id>/`. */
    private suspend fun downloadSharedArchive(
        sharedFolder: File,
        id: String,
        url: String,
        downloader: AbstractDownloader,
        site: RequestInstance,
    ): DownloadResult {
        sharedFolder.mkdirs()
        val zip = File(sharedFolder, "$id.zip")
        val result = downloader.download(url, zip.path, site)
        val unpacked = result == DownloadResult.SUCCESS && unzipFile(zip, File(sharedFolder, id)) != null
        if (!unpacked) zip.delete()
        return if (result == DownloadResult.SUCCESS && !unpacked) DownloadResult.ERROR else result
    }

    /**
     * Deletes the `shared/<id>/` folders of [namespace]'s site that no block row in [downloadDao] records and that
     * no course with a block in progress lists in [courseDao]; anything else in `shared/` (an archive being fetched
     * or unpacked) is left alone. Run once the worker has gone through a site's queue and after the learner removes
     * downloads. It never runs while a shared archive is being fetched: a block that has fetched one stays in progress,
     * which keeps its course's archives, until its row records the ids it was downloaded with.
     */
    suspend fun deleteUnusedSharedArchives(
        downloadDao: DownloadDao,
        courseDao: CourseDao,
        namespace: StorageNamespace,
    ) = sharedArchivesLock.withLock {
        val blocks = downloadDao.readAllData().map { it.mapToDomain() }.filter { it.type == FileType.X_BLOCK }
        val inProgress = blocks.filter { it.downloadedState != DownloadedState.DOWNLOADED }.map { it.courseId }.toSet()
        val listed = inProgress.flatMap { courseDao.getSharedArchives(it)?.sharedArchives.orEmpty() }
        // a block being updated still opens its previous version, whose page may load an older shared archive
        val previous = blocks.filter { it.downloadedState != DownloadedState.DOWNLOADED }
            .flatMap { previousVersion(it)?.sharedArchiveIds.orEmpty() }
        val kept = blocks.flatMap { it.sharedArchiveIds } + listed.mapNotNull { it.id } + previous
        sharedFolder(File(instanceFolder(fileUtil.getExternalAppDir().path, namespace))).listFiles()
            ?.filter { it.isDirectory && SHARED_ARCHIVE_ID.matches(it.name) && it.name !in kept }
            ?.forEach { it.deleteRecursively() }
    }

    /**
     * Marks [task], the first queued download, as the one being downloaded. False when its row changed since it was
     * read: cancelled, removed or queued again, in which case it is not downloaded.
     */
    suspend fun startDownload(task: DownloadModel, downloadDao: DownloadDao): Boolean = versionsLock.withLock {
        val row = downloadDao.row(task.id)
        val started = row != null && row.path == task.path && row.downloadedState == DownloadedState.WAITING
        if (started) {
            val downloading = task.copy(downloadedState = DownloadedState.DOWNLOADING)
            downloadDao.updateDownloadModel(DownloadModelEntity.createFrom(downloading))
        }
        started
    }

    /**
     * Ends the download of [task] with its [result]. A task whose row no longer is the one being downloaded was
     * cancelled or removed meanwhile: its archive is deleted and nothing replaces what the row points at, whatever
     * the download returned. Otherwise a downloaded archive becomes the new version, and a block whose update
     * failed or was cancelled goes back to its previous version (see [previousVersion]); any other task is removed.
     */
    suspend fun finishDownload(task: DownloadModel, result: DownloadResult, downloadDao: DownloadDao): DownloadEnd =
        withContext(Dispatchers.IO) { versionsLock.withLock { finishDownloadLocked(task, result, downloadDao) } }

    private suspend fun finishDownloadLocked(
        task: DownloadModel,
        result: DownloadResult,
        downloadDao: DownloadDao,
    ): DownloadEnd {
        val row = downloadDao.row(task.id)
        val isStillDownloading =
            row != null && row.path == task.path && row.downloadedState == DownloadedState.DOWNLOADING
        val installed = if (isStillDownloading && result == DownloadResult.SUCCESS) updateDownloadStatus(task) else null
        return when {
            !isStillDownloading -> {
                File(task.path).delete()
                DownloadEnd.CANCELED
            }

            installed != null -> {
                downloadDao.updateDownloadModel(DownloadModelEntity.createFrom(installed))
                DownloadEnd.COMPLETED
            }

            else -> {
                goBackToPreviousVersion(task, downloadDao)
                if (result == DownloadResult.CANCELED) DownloadEnd.CANCELED else DownloadEnd.FAILED
            }
        }
    }

    /** Points the row of [task] back at the block's previous version, or removes it when there is none. */
    private suspend fun goBackToPreviousVersion(task: DownloadModel, downloadDao: DownloadDao) {
        val previous = previousVersion(task)
        if (previous != null) {
            downloadDao.updateDownloadModel(DownloadModelEntity.createFrom(previous))
        } else {
            downloadDao.removeDownloadModel(task.id)
            if (task.type == FileType.X_BLOCK) deleteFiles(task)
        }
    }

    /**
     * Cancels the unfinished downloads among [ids]. A block's update goes back to the version it had, still unpacked
     * on the device; its files stay. Returns the unfinished downloads it did not take back, for the caller to remove.
     */
    suspend fun cancelUpdates(ids: List<String>, downloadDao: DownloadDao): CancelledUpdates =
        withContext(Dispatchers.IO) { versionsLock.withLock { cancelUpdatesLocked(ids, downloadDao) } }

    private suspend fun cancelUpdatesLocked(ids: List<String>, downloadDao: DownloadDao): CancelledUpdates {
        val unfinished = downloadDao.readAllDataByIds(ids).first().map { it.mapToDomain() }
            .filter { it.downloadedState.isWaitingOrDownloading }
        val restored = unfinished.mapNotNull { previousVersion(it) }
        if (restored.isNotEmpty()) downloadDao.insertDownloadModel(restored.map { DownloadModelEntity.createFrom(it) })
        val restoredIds = restored.map { it.id }.toSet()
        return CancelledUpdates(
            wasDownloading = unfinished.any {
                it.id in restoredIds && it.downloadedState == DownloadedState.DOWNLOADING
            },
            notRestored = unfinished.map { it.id }.filterNot { it in restoredIds },
        )
    }

    /**
     * Deletes the downloads [ids], their rows and files, and returns them; never while a download is being put in
     * place or taken back.
     */
    suspend fun removeDownloads(ids: List<String>, downloadDao: DownloadDao): List<DownloadModel> =
        withContext(Dispatchers.IO) { versionsLock.withLock { removeDownloadsLocked(ids, downloadDao) } }

    private suspend fun removeDownloadsLocked(ids: List<String>, downloadDao: DownloadDao): List<DownloadModel> {
        val models = downloadDao.readAllDataByIds(ids).first().map { it.mapToDomain() }
        models.forEach {
            try {
                deleteFiles(it)
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
        val removedIds = models.map { it.id }
        downloadDao.removeAllDownloadModels(removedIds)
        downloadDao.removeOfflineXBlockProgress(removedIds)
        return models
    }

    private suspend fun DownloadDao.row(id: String): DownloadModel? =
        readAllDataByIds(listOf(id)).first().firstOrNull()?.mapToDomain()

    /** How [finishDownload] ended a download. */
    enum class DownloadEnd { COMPLETED, CANCELED, FAILED }

    /** What [cancelUpdates] did: whether a block it took back was being downloaded, and what it left to remove. */
    data class CancelledUpdates(val wasDownloading: Boolean, val notRestored: List<String>)

    private fun sharedFolder(siteFolder: File) = File(siteFolder, SHARED_FOLDER)

    /**
     * One change of what a row points at at a time: a download put in place or ended, an update taken back, a
     * download removed. A cancel can then never meet an unpack half-way, nor a late download a cancelled row.
     */
    private val versionsLock = Mutex()

    /** One fetch or clean-up of shared archives at a time, whichever download or screen starts it. */
    private val sharedArchivesLock = Mutex()

    private fun calculateDirectorySize(directory: File): Long {
        if (!directory.exists()) return 0

        return directory.listFiles()?.sumOf { file ->
            if (file.isDirectory) {
                calculateDirectorySize(file)
            } else {
                file.length()
            }
        } ?: 0
    }

    private companion object {
        const val INSTANCES_FOLDER = "instances"

        /** Beside a site's block archives: the shared archives their pages load from `../shared/<id>/`. */
        const val SHARED_FOLDER = "shared"

        /** A shared archive's id, its content hash, is a path segment only when it is lowercase hexadecimal. */
        val SHARED_ARCHIVE_ID = Regex("[0-9a-f]+")

        /** How a block's page loads a shared archive's file: `../shared/<id>/...`. */
        val SHARED_REFERENCE = Regex("""\.\./$SHARED_FOLDER/([0-9a-f]+)/""")
    }
}
