package org.openedx.app.di

import androidx.work.WorkManager
import com.google.gson.JsonObject
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.openedx.app.data.networking.HeadersInterceptor
import org.openedx.app.data.networking.InstanceHostInterceptor
import org.openedx.app.data.networking.OauthRefreshTokenAuthenticator
import org.openedx.core.config.Config
import org.openedx.core.config.InstanceAwareConfig
import org.openedx.core.data.storage.CorePreferences
import org.openedx.core.instance.InstanceProvider
import org.openedx.core.instance.RequestInstance
import org.openedx.core.instance.StorageNamespace
import org.openedx.core.instance.StorageNamespaceProvider
import org.openedx.core.module.DownloadWorkerController
import org.openedx.core.module.db.DownloadDao
import org.openedx.core.module.db.DownloadModel
import org.openedx.core.module.db.DownloadModelEntity
import org.openedx.core.module.db.DownloadedState
import org.openedx.core.module.db.FileType
import org.openedx.core.module.download.AbstractDownloader.DownloadResult
import org.openedx.core.module.download.DownloadHelper
import org.openedx.core.module.download.FileDownloader
import org.openedx.core.presentation.global.AppData
import org.openedx.core.system.notifier.app.AppNotifier
import org.openedx.foundation.utils.FileUtil
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * A block's automatic update cancelled from the download screens ([DownloadWorkerController.cancelModels]) while
 * its archive is on its way, followed by what the download worker does with the download's result
 * ([DownloadHelper.startDownload], [FileDownloader.download], [DownloadHelper.finishDownload]). The LMS holds the
 * response until the test lets it go.
 */
class OfflineUpdateCancelTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val requested = CountDownLatch(1)
    private val respond = CountDownLatch(1)
    private var response: () -> MockResponse = { MockResponse().setBody(Buffer().write(zip("v2"))) }
    private val lms = MockWebServer().apply {
        dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requested.countDown()
                respond.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)
                return response()
            }
        }
        start(InetAddress.getByName("127.0.0.1"), 0)
    }
    private val lmsUrl = "http://localhost:${lms.port}"

    private lateinit var downloads: File
    private lateinit var downloader: FileDownloader
    private lateinit var helper: DownloadHelper
    private lateinit var controller: DownloadWorkerController
    private val table = mutableMapOf<String, DownloadModel>()
    private val downloadDao = mockk<DownloadDao>()

    @Before
    fun setUp() {
        downloads = tmp.newFolder("downloads")
        val preferences = mockk<CorePreferences>(relaxed = true) {
            every { accessToken(any()) } returns "token"
            every { accessTokenExpiresAt } returns Long.MAX_VALUE
        }
        val provider = mockk<InstanceProvider> { every { currentInstance } returns null }
        val config = InstanceAwareConfig(
            JsonObject().apply {
                addProperty("API_HOST_URL", "$lmsUrl/")
                addProperty("TOKEN_TYPE", "JWT")
                addProperty("OAUTH_CLIENT_ID", "client")
            },
            provider,
        )
        val appData = AppData(appName = "Test", applicationId = "org.example.app", versionName = "1.0")
        startKoin { modules(module { single<Config> { config } }) }
        downloader = FileDownloader(
            downloadClient(
                InstanceHostInterceptor("$lmsUrl/", provider) { null },
                HeadersInterceptor(appData, config, preferences, provider) { null },
                OauthRefreshTokenAuthenticator(config, preferences, AppNotifier(), provider),
            )
        )
        val namespaces = mockk<StorageNamespaceProvider> { every { current } returns StorageNamespace(null) }
        helper = DownloadHelper(
            preferences,
            mockk<FileUtil> { every { getExternalAppDir() } returns downloads },
            namespaces,
        )
        backDaoWithTable()
        mockkObject(WorkManager)
        every { WorkManager.getInstance(any()) } returns mockk(relaxed = true)
        controller = DownloadWorkerController(
            mockk(relaxed = true),
            downloadDao,
            downloader,
            namespaces,
            helper,
            instanceProvider = provider,
        )
    }

    @After
    fun tearDown() {
        respond.countDown()
        unmockkObject(WorkManager)
        stopKoin()
        lms.shutdown()
    }

    @Test
    fun `cancelling an update while its archive is on its way keeps the downloaded version`() {
        unpackedV1()
        val update = queuedUpdate()

        val (result, end) = runBlocking {
            assertTrue(helper.startDownload(update, downloadDao))
            val download = async(Dispatchers.IO) { downloader.download(update.url, update.path, SITE) }
            assertTrue(requested.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))

            controller.cancelModels(listOf(BLOCK))
            respond.countDown() // the LMS answers after the cancel, with the newer archive
            val result = download.await()
            result to helper.finishDownload(update, result, downloadDao)
        }

        assertEquals(DownloadResult.CANCELED, result)
        assertEquals(DownloadHelper.DownloadEnd.CANCELED, end)
        assertVersionOneKept()
    }

    @Test
    fun `a late archive that arrives in full after the cancel does not replace the downloaded version`() {
        unpackedV1()
        val update = queuedUpdate()

        val end = runBlocking {
            assertTrue(helper.startDownload(update, downloadDao))
            val download = async(Dispatchers.IO) { downloader.download(update.url, update.path, SITE) }
            assertTrue(requested.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))
            respond.countDown()
            // the archive is written in full before the learner's cancel reaches the worker
            val result = download.await()
            assertEquals(DownloadResult.SUCCESS, result)
            assertEquals(true, File(update.path).exists())

            controller.cancelModels(listOf(BLOCK))
            helper.finishDownload(update, result, downloadDao)
        }

        assertEquals(DownloadHelper.DownloadEnd.CANCELED, end)
        assertVersionOneKept()
    }

    @Test
    fun `cancelling an update in the middle of its archive stops the transfer and keeps the downloaded version`() {
        unpackedV1()
        val update = queuedUpdate()
        val big = zip("v2" + "x".repeat(BIG_PAGE), level = 0)
        response = { MockResponse().setBody(Buffer().write(big)).throttleBody(1024, 50, TimeUnit.MILLISECONDS) }

        val (result, end) = runBlocking {
            assertTrue(helper.startDownload(update, downloadDao))
            val download = async(Dispatchers.IO) { downloader.download(update.url, update.path, SITE) }
            assertTrue(requested.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))
            respond.countDown()
            while (!File(update.path).exists() || File(update.path).length() == 0L) Thread.sleep(10)

            controller.cancelModels(listOf(BLOCK))
            val result = download.await()
            result to helper.finishDownload(update, result, downloadDao)
        }

        assertEquals(DownloadResult.CANCELED, result)
        assertEquals(DownloadHelper.DownloadEnd.CANCELED, end)
        assertVersionOneKept()
    }

    private fun assertVersionOneKept() {
        val unpacked = File(downloads, "$BLOCK.zip-unzipped")
        assertEquals("v1", File(unpacked, "index.html").readText())
        val row = table.getValue(BLOCK)
        assertEquals(DownloadedState.DOWNLOADED, row.downloadedState)
        assertEquals(unpacked.path, row.path)
        assertFalse(File(downloads, "$BLOCK.zip").exists())
    }

    private fun unpackedV1() {
        File(downloads, "$BLOCK.zip-unzipped").apply { mkdirs() }.resolve("index.html").writeText("v1")
    }

    /** The row a course refresh queues for the block's newer archive, which unpacks where v1 is. */
    private fun queuedUpdate() = DownloadModel(
        id = BLOCK,
        title = "Block",
        courseId = COURSE,
        size = 0,
        path = File(downloads, "$BLOCK.zip").path,
        url = "$lmsUrl/api/offline_content/v1/archives/$BLOCK",
        type = FileType.X_BLOCK,
        downloadedState = DownloadedState.WAITING,
        lastModified = "2026-12-20",
    ).also { table[it.id] = it }

    private fun backDaoWithTable() {
        fun entities(ids: List<String>? = null) =
            table.values.filter { ids == null || it.id in ids }.map { DownloadModelEntity.createFrom(it) }
        every { downloadDao.getAllDataFlow() } answers { flowOf(entities()) }
        coEvery { downloadDao.readAllData() } answers { entities() }
        every { downloadDao.readAllDataByIds(any()) } answers { flowOf(entities(firstArg())) }
        coEvery { downloadDao.updateDownloadModel(any()) } answers {
            val model = firstArg<DownloadModelEntity>().mapToDomain()
            if (table.containsKey(model.id)) 1.also { table[model.id] = model } else 0
        }
        coEvery { downloadDao.insertDownloadModel(any()) } answers {
            firstArg<List<DownloadModelEntity>>().forEach { table[it.id] = it.mapToDomain() }
        }
        coEvery { downloadDao.removeDownloadModel(any()) } answers { table.remove(firstArg<String>()) }
        coEvery { downloadDao.removeAllDownloadModels(any()) } answers {
            firstArg<List<String>>().forEach { table.remove(it) }
        }
        coEvery { downloadDao.removeOfflineXBlockProgress(any()) } returns Unit
    }

    /** A ZIP of one page; [level] 0 stores it at about its own size, so that it takes a while to send. */
    private fun zip(page: String, level: Int = -1): ByteArray = ByteArrayOutputStream().also { bytes ->
        ZipOutputStream(bytes).use { out ->
            out.setLevel(level)
            out.putNextEntry(ZipEntry("index.html"))
            out.write(page.toByteArray())
        }
    }.toByteArray()

    private companion object {
        const val BLOCK = "block-v1"
        const val COURSE = "course-v1:Example+Course+Run"
        const val TIMEOUT_SECONDS = 10L
        const val BIG_PAGE = 200_000
        val SITE: RequestInstance? = null
    }
}
