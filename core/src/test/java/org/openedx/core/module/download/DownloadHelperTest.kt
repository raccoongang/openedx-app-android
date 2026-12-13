package org.openedx.core.module.download

import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import net.lingala.zip4j.ZipFile
import net.lingala.zip4j.model.ZipParameters
import net.lingala.zip4j.model.ZipParameters.SymbolicLinkAction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.openedx.core.instance.StorageNamespace
import org.openedx.core.instance.StorageNamespaceProvider
import org.openedx.core.module.db.DownloadModel
import org.openedx.core.module.db.DownloadedState
import org.openedx.core.module.db.FileType
import org.openedx.foundation.utils.FileUtil
import java.io.File
import java.nio.file.Files
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class DownloadHelperTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var downloads: File
    private lateinit var helper: DownloadHelper

    @Before
    fun setUp() {
        downloads = tmp.newFolder("downloads")
        helper = DownloadHelper(
            mockk(),
            mockk<FileUtil> { every { getExternalAppDir() } returns downloads },
            mockk<StorageNamespaceProvider> { every { current } returns StorageNamespace(null) },
        )
    }

    @Test
    fun `unpacking replaces the previous version's files`() {
        val target = folder("block.zip-unzipped", "index.html" to "v1", "old.js" to "v1")
        val archive = zip("block.zip", "index.html" to "v2")

        val model = runBlocking { helper.updateDownloadStatus(block(archive)) }!!

        assertEquals(target.absolutePath, model.path)
        assertEquals(listOf("index.html"), target.list()!!.toList())
        assertEquals("v2", File(target, "index.html").readText())
        assertFalse(archive.exists())
    }

    @Test
    fun `a partial folder left by an interrupted unpack does not leak into the new version`() {
        folder("block.zip-unzipped.partial", "stale.js" to "v0")
        val archive = zip("block.zip", "index.html" to "v2")

        val model = runBlocking { helper.updateDownloadStatus(block(archive)) }!!

        assertEquals(listOf("index.html"), File(model.path).list()!!.toList())
    }

    @Test
    fun `a failed extraction keeps the previous version and leaves no partial folder`() {
        val target = folder("block.zip-unzipped", "index.html" to "v1")
        val archive = zip("block.zip", "index.html" to "v2", "page.js" to "broken")
        val bytes = String(archive.readBytes(), Charsets.ISO_8859_1).replace("broken", "BROKEN")
        archive.writeBytes(bytes.toByteArray(Charsets.ISO_8859_1)) // the second entry fails its CRC check

        val model = runBlocking { helper.updateDownloadStatus(block(archive)) }

        assertNull(model)
        assertEquals("v1", File(target, "index.html").readText())
        assertEquals(listOf("block.zip", "block.zip-unzipped"), downloads.list()!!.sorted())
    }

    @Test
    fun `an unpack interrupted after the previous version moved aside gets it back before the next unpack`() {
        folder("block.zip-unzipped.previous", "index.html" to "v1")
        val archive = zip("block.zip", "index.html" to "v2", "page.js" to "broken")
        val bytes = String(archive.readBytes(), Charsets.ISO_8859_1).replace("broken", "BROKEN")
        archive.writeBytes(bytes.toByteArray(Charsets.ISO_8859_1))

        val model = runBlocking { helper.updateDownloadStatus(block(archive)) }

        assertNull(model)
        assertEquals("v1", File(downloads, "block.zip-unzipped/index.html").readText())
        assertEquals(listOf("block.zip", "block.zip-unzipped"), downloads.list()!!.sorted())
    }

    @Test
    fun `a successful unpack leaves no previous version behind`() {
        folder("block.zip-unzipped", "index.html" to "v1")
        val archive = zip("block.zip", "index.html" to "v2")

        runBlocking { helper.updateDownloadStatus(block(archive)) }!!

        assertEquals(listOf("block.zip-unzipped"), downloads.list()!!.toList())
    }

    @Test
    fun `links in an archive are not extracted`() {
        val link = Files.createSymbolicLink(File(tmp.root, "link").toPath(), tmp.newFile("outside").toPath())
        val archive = zip("block.zip", "index.html" to "v1")
        val linkOnly = ZipParameters().apply { symbolicLinkAction = SymbolicLinkAction.INCLUDE_LINK_ONLY }
        ZipFile(archive).use { it.addFile(link.toFile(), linkOnly) }

        val model = runBlocking { helper.updateDownloadStatus(block(archive)) }!!

        assertEquals(listOf("index.html"), File(model.path).list()!!.toList())
    }

    @Test
    fun `deleting a block removes its unpacked folder and its archive`() {
        val target = folder("block.zip-unzipped", "index.html" to "v1", "assets/app.js" to "v1")
        zip("block.zip", "index.html" to "v2")

        helper.deleteFiles(block(target))

        assertEquals(emptyList<String>(), downloads.list()!!.toList())
    }

    @Test
    fun `deleting a block by its archive's path removes its unpacked folder too`() {
        folder("block.zip-unzipped", "index.html" to "v1")
        val archive = zip("block.zip", "index.html" to "v2")

        helper.deleteFiles(block(archive))

        assertEquals(emptyList<String>(), downloads.list()!!.toList())
    }

    @Test
    fun `deleting a block removes a partial folder left by an interrupted unpack`() {
        folder("block.zip-unzipped.partial", "index.html" to "v1")

        helper.deleteFiles(block(File(downloads, "block.zip")))

        assertEquals(emptyList<String>(), downloads.list()!!.toList())
    }

    @Test
    fun `deleting a block removes a previous version left by an interrupted unpack`() {
        folder("block.zip-unzipped.previous", "index.html" to "v1")

        helper.deleteFiles(block(File(downloads, "block.zip")))

        assertEquals(emptyList<String>(), downloads.list()!!.toList())
    }

    @Test
    fun `deleting a video removes its file`() {
        val video = File(downloads, "video.mp4").apply { writeText("video") }

        helper.deleteFiles(block(video).copy(type = FileType.VIDEO))

        assertFalse(video.exists())
    }

    @Test
    fun `a path that leads outside the download folder deletes nothing`() {
        val outside = tmp.newFolder("outside").apply { File(this, "index.html").writeText("keep") }
        val link = Files.createSymbolicLink(File(downloads, "block.zip-unzipped").toPath(), outside.toPath())

        helper.deleteFiles(block(link.toFile()))

        assertTrue(File(outside, "index.html").exists())
    }

    @Test
    fun `the download folder itself and a sibling whose name starts with its name delete nothing`() {
        val video = File(downloads, "video.mp4").apply { writeText("video") }
        val sibling = File(tmp.root, "downloadsX/block.zip-unzipped").apply { mkdirs() }

        helper.deleteFiles(block(downloads))
        helper.deleteFiles(block(sibling))

        assertTrue(video.exists())
        assertTrue(sibling.exists())
    }

    private fun folder(name: String, vararg files: Pair<String, String>) = File(downloads, name).apply {
        files.forEach { (path, text) -> File(this, path).apply { parentFile!!.mkdirs() }.writeText(text) }
    }

    /** A ZIP of [files], stored uncompressed so that a test can damage an entry's bytes. */
    private fun zip(name: String, vararg files: Pair<String, String>): File {
        val archive = File(downloads, name)
        ZipOutputStream(archive.outputStream()).use { out ->
            for ((path, text) in files) {
                val bytes = text.toByteArray()
                out.putNextEntry(ZipEntry(path).stored(bytes))
                out.write(bytes)
            }
        }
        return archive
    }

    private fun ZipEntry.stored(bytes: ByteArray) = apply {
        method = ZipEntry.STORED
        size = bytes.size.toLong()
        crc = CRC32().apply { update(bytes) }.value
    }

    private fun block(file: File) = DownloadModel(
        id = "block",
        title = "Block",
        courseId = "course-v1:Example+Course+Run",
        size = 0,
        path = file.path,
        url = "https://example.com/block.zip",
        type = FileType.X_BLOCK,
        downloadedState = DownloadedState.DOWNLOADING,
    )
}
