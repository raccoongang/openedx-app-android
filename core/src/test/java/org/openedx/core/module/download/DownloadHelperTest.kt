package org.openedx.core.module.download

import com.google.gson.Gson
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.flowOf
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
import org.openedx.core.data.model.CourseStructureModel
import org.openedx.core.data.model.SharedArchive
import org.openedx.core.data.model.room.CourseSharedArchives
import org.openedx.core.data.storage.CourseDao
import org.openedx.core.instance.RequestInstance
import org.openedx.core.instance.StorageNamespace
import org.openedx.core.instance.StorageNamespaceProvider
import org.openedx.core.module.db.DownloadDao
import org.openedx.core.module.db.DownloadModel
import org.openedx.core.module.db.DownloadModelEntity
import org.openedx.core.module.db.DownloadedState
import org.openedx.core.module.db.FileType
import org.openedx.core.module.download.AbstractDownloader.DownloadResult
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
    private val courseDao = mockk<CourseDao> { coEvery { getSharedArchives(any()) } returns null }
    private val downloadDao = mockk<DownloadDao>()

    /** Writes a shared archive of one file wherever it is asked to download one. */
    private val downloader = mockk<AbstractDownloader> {
        coEvery { download(any(), any(), any()) } coAnswers {
            zip(File(secondArg<String>()).toRelativeString(downloads), "index.js" to "js")
            DownloadResult.SUCCESS
        }
    }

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

    @Test
    fun `the blocks response's shared archives reach the cache`() {
        val archive = """{"id": "a87e", "file_url": "$URL", "file_size": 3}"""
        val response = parse("""{"root": "r", "blocks": {}, "shared_archives": [$archive]}""")

        assertEquals(listOf(SharedArchive("a87e", URL, 3)), response.mapToRoomEntity().sharedArchives)
    }

    @Test
    fun `a blocks response without shared archives gives none`() {
        val response = parse("""{"root": "r", "blocks": {}}""")

        assertEquals(emptyList<SharedArchive>(), response.mapToRoomEntity().sharedArchives)
    }

    @Test
    fun `entries without an id or without a URL are read without throwing and fail the block`() {
        val noId = parse("""{"root": "r", "blocks": {}, "shared_archives": [{"file_url": "$URL/a87e"}]}""")
        val noUrl = parse("""{"root": "r", "blocks": {}, "shared_archives": [{"id": "a87e"}]}""")
        cache(COURSE, noId)
        cache(OTHER_COURSE, noUrl)

        assertEquals(DownloadResult.ERROR, fetch().first)
        assertEquals(DownloadResult.ERROR, fetch(block().copy(courseId = OTHER_COURSE)).first)
        coVerify(exactly = 0) { downloader.download(any(), any(), any()) }
    }

    @Test
    fun `a missing shared archive is downloaded and unpacked into shared, its id`() {
        listShared(COURSE, "a87e")

        assertEquals(DownloadResult.SUCCESS to listOf("a87e"), fetch())
        assertEquals("js", File(downloads, "shared/a87e/index.js").readText())
        assertEquals(listOf("a87e"), File(downloads, "shared").list()!!.toList())
        coVerify { downloader.download("$URL/a87e", any(), RequestInstance("site")) }
    }

    @Test
    fun `a site's shared archive goes beside that site's block archives, not another site's`() {
        listShared(COURSE, "a87e")
        val siteFolder = File(downloads, "instances/site").apply { mkdirs() }

        fetch(block(File(siteFolder, "block.zip")))

        assertEquals("js", File(siteFolder, "shared/a87e/index.js").readText())
        assertFalse(File(downloads, "shared").exists())
    }

    @Test
    fun `the clean-up of one site leaves another site's shared archives alone`() {
        coEvery { downloadDao.readAllData() } returns emptyList()
        folder("shared/a87e", "index.js" to "js")
        val siteFolder = File(downloads, "instances/site/shared/b1c2").apply { mkdirs() }

        runBlocking { helper.deleteUnusedSharedArchives(downloadDao, courseDao, StorageNamespace(null)) }

        assertFalse(File(downloads, "shared/a87e").exists())
        assertTrue(siteFolder.exists())
    }

    @Test
    fun `a shared archive on the device is not fetched again, whichever course lists it`() {
        listShared(COURSE, "a87e")
        listShared(OTHER_COURSE, "a87e")

        fetch()
        fetch(block().copy(courseId = OTHER_COURSE))

        coVerify(exactly = 1) { downloader.download(any(), any(), any()) }
    }

    @Test
    fun `a block whose course has no cached structure fails`() {
        assertEquals(DownloadResult.ERROR, fetch().first)
        coVerify(exactly = 0) { downloader.download(any(), any(), any()) }
    }

    @Test
    fun `a course whose cached structure lists none needs no shared archive`() {
        listShared(COURSE)

        assertEquals(DownloadResult.SUCCESS to emptyList<String>(), fetch())
        coVerify(exactly = 0) { downloader.download(any(), any(), any()) }
    }

    @Test
    fun `a video needs no shared archive`() {
        listShared(COURSE, "a87e")

        assertEquals(DownloadResult.SUCCESS, fetch(block().copy(type = FileType.VIDEO)).first)
        coVerify(exactly = 0) { downloader.download(any(), any(), any()) }
    }

    @Test
    fun `a shared archive that cannot be unpacked fails the block`() {
        listShared(COURSE, "a87e")
        coEvery { downloader.download(any(), any(), any()) } coAnswers {
            File(secondArg<String>()).writeText("not a zip")
            DownloadResult.SUCCESS
        }

        assertEquals(DownloadResult.ERROR, fetch().first)
        assertEquals(emptyList<String>(), File(downloads, "shared").list()!!.toList())
    }

    @Test
    fun `when a shared archive fails, the block fails and the next one is not downloaded`() {
        listShared(COURSE, "a87e", "b1c2")
        coEvery { downloader.download("$URL/a87e", any(), any()) } returns DownloadResult.ERROR

        assertEquals(DownloadResult.ERROR, fetch().first)
        coVerify(exactly = 0) { downloader.download("$URL/b1c2", any(), any()) }
    }

    @Test
    fun `a cancelled shared download cancels the block and leaves no temporary file`() {
        listShared(COURSE, "a87e")
        coEvery { downloader.download(any(), any(), any()) } coAnswers {
            File(secondArg<String>()).writeText("half")
            DownloadResult.CANCELED
        }

        assertEquals(DownloadResult.CANCELED, fetch().first)
        assertEquals(emptyList<String>(), File(downloads, "shared").list()!!.toList())
    }

    @Test
    fun `a shared archive id that is not lowercase hexadecimal fails the block and forms no path`() {
        listShared(COURSE, "../a87e")

        assertEquals(DownloadResult.ERROR, fetch().first)
        assertFalse(File(downloads, "shared").exists())
        coVerify(exactly = 0) { downloader.download(any(), any(), any()) }
    }

    @Test
    fun `the clean-up keeps what downloaded blocks recorded and what courses in progress list`() {
        listShared(COURSE, "b1c2") // a release changed the course's id since its block was downloaded
        listShared(OTHER_COURSE, "c3d4")
        val downloaded = block().copy(downloadedState = DownloadedState.DOWNLOADED, sharedArchiveIds = listOf("a87e"))
        val video = block().copy(id = "video", type = FileType.VIDEO, downloadedState = DownloadedState.WAITING)
        val waiting = block().copy(id = "other", courseId = OTHER_COURSE, downloadedState = DownloadedState.WAITING)
        val rows = listOf(downloaded, video, waiting).map(DownloadModelEntity::createFrom)
        coEvery { downloadDao.readAllData() } returns rows
        listOf("a87e", "b1c2", "c3d4", "e5f6").forEach { folder("shared/$it", "index.js" to "js") }

        runBlocking { helper.deleteUnusedSharedArchives(downloadDao, courseDao, StorageNamespace(null)) }

        assertEquals(listOf("a87e", "c3d4"), File(downloads, "shared").list()!!.sorted())
    }

    @Test
    fun `the clean-up leaves alone what is not a shared archive folder`() {
        coEvery { downloadDao.readAllData() } returns emptyList()
        folder("shared/a87e.partial", "index.js" to "js")
        zip("shared/a87e.zip", "index.js" to "js")

        runBlocking { helper.deleteUnusedSharedArchives(downloadDao, courseDao, StorageNamespace(null)) }

        assertEquals(listOf("a87e.partial", "a87e.zip"), File(downloads, "shared").list()!!.sorted())
    }

    @Test
    fun `a failed update points the block back at its previous version, with the shared archives its page loads`() {
        val page = """<script src="../shared/a87e/js/app.js"></script><script src="../shared/a87e/x.js"></script>"""
        folder("block.zip-unzipped", "index.html" to page)
        val queued = block().copy(downloadedState = DownloadedState.WAITING, lastModified = "2026-12-20")

        val previous = helper.previousVersion(queued)!!

        assertEquals(DownloadedState.DOWNLOADED, previous.downloadedState)
        assertEquals(File(downloads, "block.zip-unzipped").path, previous.path)
        assertNull(previous.lastModified) // so that the next refresh queues the update again
        assertEquals(listOf("a87e"), previous.sharedArchiveIds)
    }

    @Test
    fun `a block with no previous version on the device has none to go back to`() {
        assertNull(helper.previousVersion(block().copy(downloadedState = DownloadedState.WAITING)))
        assertNull(helper.previousVersion(block().copy(type = FileType.VIDEO)))
    }

    @Test
    fun `while a block's update is queued, its previous version is the one to open`() {
        folder("block.zip-unzipped", "index.html" to "v1")
        val queued = block().copy(downloadedState = DownloadedState.WAITING)

        assertEquals(File(downloads, "block.zip-unzipped").path, queued.openableVersion()?.path)
        val notUnpacked = block(File(downloads, "other.zip")).copy(downloadedState = DownloadedState.WAITING)
        assertNull(notUnpacked.openableVersion())
        val downloaded =
            block(File(downloads, "block.zip-unzipped")).copy(downloadedState = DownloadedState.DOWNLOADED)
        assertEquals(downloaded, downloaded.openableVersion())
    }

    @Test
    fun `the clean-up keeps the shared archive a block being updated still opens`() {
        folder("block.zip-unzipped", "index.html" to """<script src="../shared/b1c2/app.js"></script>""")
        val updating = block().copy(downloadedState = DownloadedState.DOWNLOADING)
        coEvery { downloadDao.readAllData() } returns listOf(DownloadModelEntity.createFrom(updating))
        listShared(COURSE, "a87e")
        listOf("a87e", "b1c2", "c3d4").forEach { folder("shared/$it", "index.js" to "js") }

        runBlocking { helper.deleteUnusedSharedArchives(downloadDao, courseDao, StorageNamespace(null)) }

        assertEquals(listOf("a87e", "b1c2"), File(downloads, "shared").list()!!.sorted())
    }

    @Test
    fun `an update whose archive URL changed carries the previous version to where the new one unpacks`() {
        folder("old.zip-unzipped", "index.html" to """<script src="../shared/a87e/app.js"></script>""")
        val previous = block(File(downloads, "old.zip-unzipped")).copy(downloadedState = DownloadedState.DOWNLOADED)
        val next = block(File(downloads, "new.zip")).copy(downloadedState = DownloadedState.WAITING)

        assertTrue(helper.carryOverPreviousVersion(previous, next))

        assertFalse(File(downloads, "old.zip-unzipped").exists())
        assertEquals(File(downloads, "new.zip-unzipped").path, next.openableVersion()?.path)
        assertEquals(listOf("a87e"), helper.previousVersion(next)?.sharedArchiveIds)
    }

    @Test
    fun `an update whose previous version cannot be moved is not queued, and the block still opens that version`() {
        folder("old.zip-unzipped", "index.html" to "v1")
        val previous = block(File(downloads, "old.zip-unzipped")).copy(downloadedState = DownloadedState.DOWNLOADED)
        val next = block(File(downloads, "new.zip")).copy(downloadedState = DownloadedState.WAITING)

        downloads.setWritable(false) // nothing can be moved in the download folder
        val carried = try {
            helper.carryOverPreviousVersion(previous, next)
        } finally {
            downloads.setWritable(true)
        }

        assertFalse(carried)
        assertEquals("v1", File(previous.openableVersion()!!.path, "index.html").readText())
        assertFalse(File(downloads, "new.zip-unzipped").exists())
    }

    @Test
    fun `what an earlier attempt left where the update unpacks makes way for the previous version`() {
        folder("old.zip-unzipped", "index.html" to "v1")
        folder("new.zip-unzipped", "index.html" to "left over")
        val previous = block(File(downloads, "old.zip-unzipped")).copy(downloadedState = DownloadedState.DOWNLOADED)
        val next = block(File(downloads, "new.zip")).copy(downloadedState = DownloadedState.WAITING)

        val carried = helper.carryOverPreviousVersion(previous, next)

        assertTrue(carried)
        assertFalse(File(downloads, "old.zip-unzipped").exists())
        assertEquals("v1", File(next.openableVersion()!!.path, "index.html").readText())
        assertEquals("v1", File(helper.previousVersion(next)!!.path, "index.html").readText())
    }

    @Test
    fun `a corrupt newer archive leaves the carried previous version to go back to`() {
        folder("old.zip-unzipped", "index.html" to "v1")
        val previous = block(File(downloads, "old.zip-unzipped")).copy(downloadedState = DownloadedState.DOWNLOADED)
        val archive = zip("new.zip", "index.html" to "v2", "page.js" to "broken")
        val bytes = String(archive.readBytes(), Charsets.ISO_8859_1).replace("broken", "BROKEN")
        archive.writeBytes(bytes.toByteArray(Charsets.ISO_8859_1))
        val next = block(archive).copy(downloadedState = DownloadedState.DOWNLOADING)

        assertTrue(helper.carryOverPreviousVersion(previous, next))
        val unpacked = runBlocking { helper.updateDownloadStatus(next) }

        assertNull(unpacked)
        val restored = helper.previousVersion(next)!!
        assertEquals("v1", File(restored.path, "index.html").readText())
    }

    @Test
    fun `a download that ends after its update was cancelled leaves the version the block went back to`() {
        folder("block.zip-unzipped", "index.html" to "v1")
        val rows = rows(block())

        val cancelled = runBlocking { helper.cancelUpdates(listOf("block"), downloadDao) }
        val late = zip("block.zip", "index.html" to "v2") // the response that was already on its way
        val end = runBlocking { helper.finishDownload(block(late), DownloadResult.SUCCESS, downloadDao) }

        assertTrue(cancelled.wasDownloading)
        assertEquals(emptyList<String>(), cancelled.notRestored)
        assertEquals(DownloadHelper.DownloadEnd.CANCELED, end)
        assertEquals("v1", File(downloads, "block.zip-unzipped/index.html").readText())
        assertEquals(DownloadedState.DOWNLOADED, rows.getValue("block").downloadedState)
        assertEquals(File(downloads, "block.zip-unzipped").path, rows.getValue("block").path)
        assertEquals(listOf("block.zip-unzipped"), downloads.list()!!.toList())
    }

    @Test
    fun `a download that ends after it was removed puts nothing in place`() {
        val rows = rows(block())

        runBlocking { helper.removeDownloads(listOf("block"), downloadDao) }
        val late = zip("block.zip", "index.html" to "v2")
        val end = runBlocking { helper.finishDownload(block(late), DownloadResult.SUCCESS, downloadDao) }

        assertEquals(DownloadHelper.DownloadEnd.CANCELED, end)
        assertTrue(rows.isEmpty())
        assertEquals(emptyList<String>(), downloads.list()!!.toList())
    }

    @Test
    fun `a download still in progress when it ends becomes the block's new version`() {
        folder("block.zip-unzipped", "index.html" to "v1")
        val rows = rows(block())
        val archive = zip("block.zip", "index.html" to "v2")

        val end = runBlocking { helper.finishDownload(block(archive), DownloadResult.SUCCESS, downloadDao) }

        assertEquals(DownloadHelper.DownloadEnd.COMPLETED, end)
        assertEquals("v2", File(downloads, "block.zip-unzipped/index.html").readText())
        assertEquals(DownloadedState.DOWNLOADED, rows.getValue("block").downloadedState)
    }

    @Test
    fun `an update that fails, is corrupt or is cancelled without its row taken back keeps the previous version`() {
        for (result in listOf(DownloadResult.ERROR, DownloadResult.SUCCESS, DownloadResult.CANCELED)) {
            folder("block.zip-unzipped", "index.html" to "v1")
            val rows = rows(block())
            val archive = zip("block.zip", "index.html" to "v2", "page.js" to "broken")
            val bytes = String(archive.readBytes(), Charsets.ISO_8859_1).replace("broken", "BROKEN")
            archive.writeBytes(bytes.toByteArray(Charsets.ISO_8859_1))

            val end = runBlocking { helper.finishDownload(block(archive), result, downloadDao) }

            val expected = if (result == DownloadResult.CANCELED) {
                DownloadHelper.DownloadEnd.CANCELED
            } else {
                DownloadHelper.DownloadEnd.FAILED
            }
            assertEquals(expected, end)
            assertEquals("v1", File(downloads, "block.zip-unzipped/index.html").readText())
            assertEquals(File(downloads, "block.zip-unzipped").path, rows.getValue("block").path)
            assertEquals(DownloadedState.DOWNLOADED, rows.getValue("block").downloadedState)
        }
    }

    @Test
    fun `a failed download with no previous version is removed with its files`() {
        val rows = rows(block())
        val archive = zip("block.zip", "index.html" to "v2")

        val end = runBlocking { helper.finishDownload(block(archive), DownloadResult.ERROR, downloadDao) }

        assertEquals(DownloadHelper.DownloadEnd.FAILED, end)
        assertTrue(rows.isEmpty())
        assertEquals(emptyList<String>(), downloads.list()!!.toList())
    }

    @Test
    fun `a queued update cancelled before the worker reaches it is not started`() {
        folder("block.zip-unzipped", "index.html" to "v1")
        val queued = block().copy(downloadedState = DownloadedState.WAITING)
        val rows = rows(queued)

        val cancelled = runBlocking { helper.cancelUpdates(listOf("block"), downloadDao) }
        val started = runBlocking { helper.startDownload(queued, downloadDao) }

        assertFalse(cancelled.wasDownloading)
        assertFalse(started)
        assertEquals(DownloadedState.DOWNLOADED, rows.getValue("block").downloadedState)
        assertEquals("v1", File(downloads, "block.zip-unzipped/index.html").readText())
    }

    @Test
    fun `a queued download the worker reaches is started`() {
        val queued = block().copy(downloadedState = DownloadedState.WAITING)
        val rows = rows(queued)

        assertTrue(runBlocking { helper.startDownload(queued, downloadDao) })
        assertEquals(DownloadedState.DOWNLOADING, rows.getValue("block").downloadedState)
    }

    @Test
    fun `cancelling a first download leaves it to be removed, and a downloaded block alone`() {
        val first = block(File(downloads, "first.zip")).copy(id = "first")
        val done = block(File(downloads, "done.zip-unzipped"))
            .copy(id = "done", downloadedState = DownloadedState.DOWNLOADED)
        rows(first, done)

        val cancelled = runBlocking { helper.cancelUpdates(listOf("first", "done"), downloadDao) }

        assertEquals(listOf("first"), cancelled.notRestored)
        assertFalse(cancelled.wasDownloading)
    }

    /** Backs [downloadDao] with a table of [models], returned to check what the helper left in it. */
    private fun rows(vararg models: DownloadModel): MutableMap<String, DownloadModel> {
        val table = models.associateBy { it.id }.toMutableMap()
        every { downloadDao.readAllDataByIds(any()) } answers {
            val ids = firstArg<List<String>>()
            flowOf(table.values.filter { it.id in ids }.map { DownloadModelEntity.createFrom(it) })
        }
        coEvery { downloadDao.updateDownloadModel(any()) } answers {
            val model = firstArg<DownloadModelEntity>().mapToDomain()
            if (model.id in table) {
                table[model.id] = model
                1
            } else {
                0
            }
        }
        coEvery { downloadDao.insertDownloadModel(any()) } answers {
            firstArg<List<DownloadModelEntity>>().forEach { table[it.id] = it.mapToDomain() }
        }
        coEvery { downloadDao.removeDownloadModel(any()) } answers { table.remove(firstArg<String>()) }
        coEvery { downloadDao.removeAllDownloadModels(any()) } answers {
            firstArg<List<String>>().forEach { table.remove(it) }
        }
        coEvery { downloadDao.removeOfflineXBlockProgress(any()) } returns Unit
        return table
    }

    private fun listShared(courseId: String, vararg ids: String) {
        val archives = ids.map { SharedArchive(it, "$URL/$it", 1) }
        coEvery { courseDao.getSharedArchives(courseId) } returns CourseSharedArchives(archives)
    }

    private fun cache(courseId: String, response: CourseStructureModel) {
        val archives = response.mapToRoomEntity().sharedArchives
        coEvery { courseDao.getSharedArchives(courseId) } returns CourseSharedArchives(archives)
    }

    private fun parse(json: String) = Gson().fromJson(json, CourseStructureModel::class.java)

    private fun fetch(model: DownloadModel = block()) =
        runBlocking { helper.fetchSharedArchives(model, downloader, courseDao, RequestInstance("site")) }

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

    private fun block(file: File = File(downloads, "block.zip")) = DownloadModel(
        id = "block",
        title = "Block",
        courseId = COURSE,
        size = 0,
        path = file.path,
        url = "https://example.com/block.zip",
        type = FileType.X_BLOCK,
        downloadedState = DownloadedState.DOWNLOADING,
    )

    private companion object {
        const val COURSE = "course-v1:Example+Course+Run"
        const val OTHER_COURSE = "course-v1:Example+Other+Run"
        const val URL = "https://example.com/api/offline_content/v1/shared_archives"
    }
}
