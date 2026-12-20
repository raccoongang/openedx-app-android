package org.openedx.core.module.download

import org.openedx.core.module.db.DownloadModel
import org.openedx.core.module.db.DownloadedState
import org.openedx.core.module.db.FileType
import java.io.File

/** A block's archive `<sha1>.zip` unpacks to `<sha1>.zip-unzipped`. */
internal const val UNPACKED_SUFFIX = "-unzipped"

/** The folder a block's archive unpacks to; [path] is the archive's or the folder's own. */
internal fun unpackedFolder(path: String) = File(path.removeSuffix(UNPACKED_SUFFIX) + UNPACKED_SUFFIX)

/**
 * The version of [this] download the learner can open offline: itself once it is downloaded. While a block's newer
 * archive is queued or downloading, its previous version stays unpacked where the new one will go and is the one to
 * open, as it is after a failed update (the worker then points the row back at it). Null when there is none.
 */
fun DownloadModel.openableVersion(): DownloadModel? = when {
    downloadedState.isDownloaded -> this
    type == FileType.X_BLOCK -> unpackedFolder(path).takeIf { File(it, INDEX_PAGE).isFile }?.let { copy(path = it.path) }
    else -> null
}

/** The page of a block's unpacked archive. */
const val INDEX_PAGE = "index.html"
