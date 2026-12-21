package org.openedx.app.di

import com.google.gson.JsonObject
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.QueueDispatcher
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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
import org.openedx.core.instance.Instance
import org.openedx.core.instance.InstanceProvider
import org.openedx.core.instance.RequestInstance
import org.openedx.core.module.download.AbstractDownloader.DownloadResult
import org.openedx.core.module.download.CurrentProgress
import org.openedx.core.module.download.FileDownloader
import org.openedx.core.presentation.global.AppData
import org.openedx.core.system.notifier.app.AppNotifier
import java.io.File
import java.net.InetAddress
import java.util.concurrent.TimeUnit

/**
 * The [FileDownloader] on the client [downloadClient] builds: the LMS on `localhost`, another host on `127.0.0.1`
 * and, for the tests with several sites, a second site on `127.0.0.1` with a port of its own.
 */
class FileDownloaderCredentialsTest {

    @get:Rule
    val folder = TemporaryFolder()

    private val lms = server()
    private val otherHost = server()
    private val lmsUrl = "http://localhost:${lms.port}"
    private val otherHostUrl = "http://127.0.0.1:${otherHost.port}"
    private val siteB = server()
    private val siteBUrl = "http://127.0.0.1:${siteB.port}"
    private val preferences = mockk<CorePreferences>(relaxed = true)
    private val instances = mutableMapOf<String, Instance>()
    private var selected: Instance? = null
    private lateinit var downloader: FileDownloader

    @Before
    fun setUp() {
        every { preferences.accessToken(any()) } answers { firstArg<String?>()?.let { "token-$it" } ?: "token" }
        every { preferences.refreshToken(any()) } returns "refresh"
        every { preferences.accessTokenExpiresAt } returns Long.MAX_VALUE
        val provider = mockk<InstanceProvider> { every { currentInstance } answers { selected } }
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
                InstanceHostInterceptor("$lmsUrl/", provider) { instances[it] },
                HeadersInterceptor(appData, config, preferences, provider) { instances[it] },
                OauthRefreshTokenAuthenticator(config, preferences, AppNotifier(), provider),
            )
        )
    }

    @After
    fun tearDown() {
        stopKoin()
        lms.shutdown()
        otherHost.shutdown()
        siteB.shutdown()
    }

    @Test
    fun `the API host's name on another port gets no token and starts no refresh, even with an expired token`() {
        every { preferences.accessTokenExpiresAt } returns 0L
        otherHost.enqueue(MockResponse().setBody("video"))

        val (result, _) = download("http://localhost:${otherHost.port}/video.mp4")

        assertEquals(DownloadResult.SUCCESS, result)
        assertNull(otherHost.next().getHeader("Authorization"))
        assertEquals(0, lms.requestCount)
    }

    @Test
    fun `an expired token is refreshed before an API host download`() {
        every { preferences.accessTokenExpiresAt } returns 0L
        lms.enqueue(MockResponse().setBody(NEW_TOKEN))
        lms.enqueue(MockResponse().setBody("archive"))

        val (result, _) = download("$lmsUrl/archive")

        assertEquals(DownloadResult.SUCCESS, result)
        assertEquals("/oauth2/access_token/", lms.next().path)
        assertEquals("JWT new", lms.next().getHeader("Authorization"))
    }

    @Test
    fun `a 401 from the API host refreshes the token and retries`() {
        lms.enqueue(MockResponse().setResponseCode(401).setBody(TOKEN_EXPIRED))
        lms.enqueue(MockResponse().setBody(NEW_TOKEN))
        lms.enqueue(MockResponse().setBody("archive"))

        val (result, _) = download("$lmsUrl/archive")

        assertEquals(DownloadResult.SUCCESS, result)
        assertEquals("JWT token", lms.next().getHeader("Authorization"))
        assertEquals("/oauth2/access_token/", lms.next().path)
        assertEquals("JWT new", lms.next().getHeader("Authorization"))
    }

    @Test
    fun `a 401 from another host starts no refresh and no retry`() {
        otherHost.enqueue(MockResponse().setResponseCode(401).setBody(TOKEN_EXPIRED))

        val (result, _) = download("$otherHostUrl/video.mp4")

        assertEquals(DownloadResult.ERROR, result)
        assertEquals(1, otherHost.requestCount)
        assertEquals(0, lms.requestCount)
    }

    @Test
    fun `a 401 after a redirect to another host starts no refresh`() {
        lms.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "$otherHostUrl/signed.zip?sig=x"))
        otherHost.enqueue(MockResponse().setResponseCode(401).setBody(TOKEN_EXPIRED))

        val (result, _) = download("$lmsUrl/archive")

        assertEquals(DownloadResult.ERROR, result)
        assertEquals(1, lms.requestCount)
        assertNull(otherHost.next().getHeader("Authorization"))
    }

    @Test
    fun `a redirect to another host is followed without the token`() {
        lms.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "$otherHostUrl/signed.zip?sig=x"))
        otherHost.enqueue(MockResponse().setBody("archive"))

        val (result, file) = download("$lmsUrl/archive")

        assertEquals(DownloadResult.SUCCESS, result)
        assertEquals("archive", file.readText())
        assertEquals("JWT token", lms.next().getHeader("Authorization"))
        assertNull(otherHost.next().getHeader("Authorization"))
    }

    @Test
    fun `a refusal fails the download and leaves no file`() {
        lms.enqueue(MockResponse().setResponseCode(404))

        val (result, file) = download("$lmsUrl/archive")

        assertEquals(DownloadResult.ERROR, result)
        assertFalse(file.exists())
    }

    @Test
    fun `progress is reported`() {
        lms.enqueue(MockResponse().setBody("archive"))
        var progress = 0L to 0L
        downloader.progressListener = object : CurrentProgress {
            override fun progress(value: Long, size: Long) {
                progress = value to size
            }
        }

        download("$lmsUrl/archive")

        assertEquals(7L to 7L, progress)
    }

    @Test
    fun `a download pinned to a site that is not selected carries that site's token to that site only`() {
        instances["b"] = site("b", siteBUrl)
        selected = site("a", lmsUrl)
        instances["a"] = selected!!
        siteB.enqueue(MockResponse().setBody("archive"))

        val (result, _) = download("$siteBUrl/archive", RequestInstance("b"))

        assertEquals(DownloadResult.SUCCESS, result)
        assertEquals("JWT token-b", siteB.next().getHeader("Authorization"))
        assertEquals(0, lms.requestCount)
    }

    @Test
    fun `a download pinned to one site gets no token on another site's host`() {
        instances["b"] = site("b", siteBUrl)
        selected = site("a", otherHostUrl) // a site of its own host, not the app's
        instances["a"] = selected!!
        otherHost.enqueue(MockResponse().setBody("archive"))

        val (result, _) = download("$otherHostUrl/archive", RequestInstance("b"))

        assertEquals(DownloadResult.SUCCESS, result)
        assertNull(otherHost.next().getHeader("Authorization"))
    }

    @Test
    fun `a download pinned to a site the catalog no longer has gets no token`() {
        siteB.enqueue(MockResponse().setBody("archive"))

        val (result, _) = download("$siteBUrl/archive", RequestInstance("gone"))

        assertEquals(DownloadResult.SUCCESS, result)
        assertNull(siteB.next().getHeader("Authorization"))
    }

    @Test
    fun `a 401 for a site that is not selected starts no refresh`() {
        instances["b"] = site("b", siteBUrl)
        selected = site("a", lmsUrl)
        instances["a"] = selected!!
        siteB.enqueue(MockResponse().setResponseCode(401).setBody(TOKEN_EXPIRED))

        val (result, _) = download("$siteBUrl/archive", RequestInstance("b"))

        assertEquals(DownloadResult.ERROR, result)
        assertEquals(1, siteB.requestCount)
        assertEquals(0, lms.requestCount)
    }

    @Test
    fun `a download of the app-level site queued before a switch keeps that site's host and token type`() {
        instances["a"] = site("a", lmsUrl) // the app-level site, whose session is the app-level storage
        instances["b"] = site("b", siteBUrl, tokenType = "Bearer")
        selected = instances["b"] // the learner switched after the download was queued
        lms.enqueue(MockResponse().setBody("archive"))

        val (result, _) = download("$lmsUrl/archive", RequestInstance("a"))

        assertEquals(DownloadResult.SUCCESS, result)
        assertEquals("JWT token-a", lms.next().getHeader("Authorization"))
        assertEquals(0, siteB.requestCount)
    }

    @Test
    fun `a download of no instance gets the app-level token on the app-level host only, whatever is selected`() {
        instances["b"] = site("b", siteBUrl, tokenType = "Bearer")
        selected = instances["b"]
        lms.enqueue(MockResponse().setBody("archive"))
        siteB.enqueue(MockResponse().setBody("archive"))

        val (toApp, _) = download("$lmsUrl/archive", RequestInstance(null))
        val (toSelected, _) = download("$siteBUrl/archive", RequestInstance(null))

        assertEquals(DownloadResult.SUCCESS, toApp)
        assertEquals(DownloadResult.SUCCESS, toSelected)
        assertEquals("JWT token", lms.next().getHeader("Authorization"))
        assertNull(siteB.next().getHeader("Authorization"))
    }

    @Test
    fun `the selected site's download carries its own token type`() {
        instances["b"] = site("b", siteBUrl, tokenType = "Bearer")
        selected = instances["b"]
        siteB.enqueue(MockResponse().setBody("archive"))

        val (result, _) = download("$siteBUrl/archive", RequestInstance("b"))

        assertEquals(DownloadResult.SUCCESS, result)
        assertEquals("Bearer token-b", siteB.next().getHeader("Authorization"))
    }

    private fun download(url: String, site: RequestInstance? = null): Pair<DownloadResult, File> {
        val file = File(folder.root, "download")
        return runBlocking { downloader.download(url, file.path, site) } to file
    }

    private companion object {
        const val TOKEN_EXPIRED = """{"detail": "Token has expired."}"""
        const val NEW_TOKEN = """{"access_token": "new", "refresh_token": "refresh2", "expires_in": 3600}"""

        /** A site of the catalog at [url], with a token type of its own when [tokenType] is set. */
        fun site(key: String, url: String, tokenType: String? = null) = mockk<Instance> {
            every { this@mockk.key } returns key
            every { apiHostUrl } returns "$url/"
            every { oAuthClientId } returns "client-$key"
            every { config } returns JsonObject().apply { tokenType?.let { addProperty("TOKEN_TYPE", it) } }
        }

        /** The next request the server received; fails at once instead of waiting when none arrived. */
        fun MockWebServer.next() = checkNotNull(takeRequest(1, TimeUnit.SECONDS)) { "no request arrived" }

        // All on 127.0.0.1; a request nobody enqueued an answer for gets a 404 at once instead of hanging.
        fun server() = MockWebServer().apply {
            dispatcher = QueueDispatcher().apply { setFailFast(true) }
            start(InetAddress.getByName("127.0.0.1"), 0)
        }
    }
}
