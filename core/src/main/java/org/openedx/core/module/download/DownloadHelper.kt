package org.openedx.core.module.download

import org.openedx.core.data.storage.CorePreferences
import org.openedx.core.data.storage.CourseDao
import org.openedx.core.domain.model.Block
import org.openedx.core.instance.RequestInstance
import org.openedx.core.instance.StorageNamespace
import org.openedx.core.instance.StorageNamespaceProvider
import org.openedx.core.module.db.DownloadDao
import org.openedx.core.module.db.DownloadModel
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
                    unzipFile(File(downloadModel.path), File(downloadModel.path + UNPACKED)) ?: return null
                downloadModel.copy(
                    downloadedState = DownloadedState.DOWNLOADED,
                    size = calculateDirectorySize(File(unzippedFolderPath)),
                    path = unzippedFolderPath
                )
            }
        }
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
            FileType.X_BLOCK -> downloadModel.path.removeSuffix(UNPACKED).let {
                listOf(it, it + UNPACKED, it + UNPACKED + PARTIAL_SUFFIX, it + UNPACKED + PREVIOUS_SUFFIX)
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
    ): Pair<DownloadResult, List<String>> {
        val archives = if (downloadModel.type == FileType.X_BLOCK) {
            courseDao.getSharedArchives(downloadModel.courseId)?.sharedArchives
        } else {
            emptyList()
        }
        val blockFolder = File(downloadModel.path).parentFile ?: return DownloadResult.ERROR to emptyList()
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
        return result to archives.orEmpty().mapNotNull { it.id }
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
     * or unpacked) is left alone. Run by the download worker once it has gone through that site's queue, so that no
     * download of the site is fetching or unpacking a shared archive meanwhile.
     */
    suspend fun deleteUnusedSharedArchives(downloadDao: DownloadDao, courseDao: CourseDao, namespace: StorageNamespace) {
        val blocks = downloadDao.readAllData().map { it.mapToDomain() }.filter { it.type == FileType.X_BLOCK }
        val inProgress = blocks.filter { it.downloadedState != DownloadedState.DOWNLOADED }.map { it.courseId }.toSet()
        val listed = inProgress.flatMap { courseDao.getSharedArchives(it)?.sharedArchives.orEmpty() }
        val kept = blocks.flatMap { it.sharedArchiveIds } + listed.mapNotNull { it.id }
        sharedFolder(File(instanceFolder(fileUtil.getExternalAppDir().path, namespace))).listFiles()
            ?.filter { it.isDirectory && SHARED_ARCHIVE_ID.matches(it.name) && it.name !in kept }
            ?.forEach { it.deleteRecursively() }
    }

    private fun sharedFolder(siteFolder: File) = File(siteFolder, SHARED_FOLDER)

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

        /** A block's archive `<sha1>.zip` unpacks to `<sha1>.zip-unzipped`. */
        const val UNPACKED = "-unzipped"

        /** A shared archive's id, its content hash, is a path segment only when it is lowercase hexadecimal. */
        val SHARED_ARCHIVE_ID = Regex("[0-9a-f]+")
    }
}
