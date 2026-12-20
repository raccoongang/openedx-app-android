package org.openedx.core.utils

import net.lingala.zip4j.ZipFile
import net.lingala.zip4j.model.UnzipParameters
import java.io.File
import java.io.IOException

/** The folder `<target>.partial` an archive is extracted into before it replaces its target. */
internal const val PARTIAL_SUFFIX = ".partial"

/** The name `<target>.previous` a previous version moves to while the new one takes its place. */
internal const val PREVIOUS_SUFFIX = ".previous"

/**
 * Unpacks [archive] into [target] through a folder beside it, which replaces [target] only once the whole archive
 * is extracted, so that no file of a previous version stays. Links in the archive are not extracted. Deletes the
 * archive; on a failure, keeps the previous [target] and returns null.
 *
 * The previous version moves aside before the new one takes its place and is restored if that fails. An unpack
 * interrupted between the two moves leaves `<target>.previous`, which the next unpack of [target] restores first.
 */
fun unzipFile(archive: File, target: File): String? {
    val partial = File(target.path + PARTIAL_SUFFIX)
    val previous = File(target.path + PREVIOUS_SUFFIX)
    return try {
        if (previous.exists() && !target.exists()) previous.renameTo(target)
        previous.deleteRecursively()
        partial.deleteRecursively()
        ZipFile(archive).use { it.extractAll(partial.path, UnzipParameters().apply { isExtractSymbolicLinks = false }) }
        replace(target, partial, previous)
    } catch (e: IOException) {
        e.printStackTrace()
        null
    } finally {
        partial.deleteRecursively()
    }?.also { archive.delete() }
}

/** Moves [partial] to [target], [target]'s previous version aside to [previous] and back if the move fails. */
private fun replace(target: File, partial: File, previous: File): String? {
    val movedAside = !target.exists() || target.renameTo(previous)
    val replaced = movedAside && partial.renameTo(target)
    if (movedAside && !replaced && previous.exists()) previous.renameTo(target)
    if (replaced) previous.deleteRecursively()
    return target.absolutePath.takeIf { replaced }
}

enum class Directories {
    VIDEOS, SUBTITLES
}
