package org.openedx.core.module.download

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.ResponseBody
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import org.openedx.core.config.Config
import org.openedx.core.instance.RequestInstance
import retrofit2.Retrofit
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream

abstract class AbstractDownloader : KoinComponent {

    private val config by inject<Config>()

    protected abstract val client: OkHttpClient

    private val downloadApi: DownloadApi by lazy {
        Retrofit.Builder()
            .baseUrl(config.getApiHostURL())
            .client(client)
            .build()
            .create(DownloadApi::class.java)
    }

    private var currentDownloadingFilePath: String? = null

    @Volatile
    var isCanceled = false

    @Volatile
    private var input: InputStream? = null

    @Volatile
    private var fos: FileOutputStream? = null

    /**
     * @param site the site the download belongs to, whose credentials it may carry; `null` leaves it to the
     * client (the selected site).
     */
    open suspend fun download(
        url: String,
        path: String,
        site: RequestInstance? = null,
    ): DownloadResult {
        isCanceled = false
        return try {
            val responseBody = downloadApi.downloadFile(url, site).body()
            when {
                responseBody == null -> DownloadResult.ERROR
                // cancelled while waiting for the response: nothing is written
                isCanceled -> DownloadResult.CANCELED.also { responseBody.close() }
                else -> {
                    save(responseBody, path)
                    if (isCanceled) DownloadResult.CANCELED else DownloadResult.SUCCESS
                }
            }
        } catch (e: Exception) {
            e.printStackTrace()
            if (isCanceled) DownloadResult.CANCELED else DownloadResult.ERROR
        } finally {
            closeResources()
        }
    }

    /** Writes [body] to [path], keeping its streams so that [cancelDownloading] closes them and stops the transfer. */
    private fun save(body: ResponseBody, path: String) {
        initializeFile(path)
        body.byteStream().also { input = it }.use { inputStream ->
            FileOutputStream(File(path)).also { fos = it }.use { outputStream ->
                writeToFile(inputStream, outputStream)
            }
        }
    }

    private fun initializeFile(path: String) {
        val file = File(path)
        if (file.exists()) file.delete()
        file.createNewFile()
        currentDownloadingFilePath = path
    }

    private fun writeToFile(inputStream: InputStream, outputStream: FileOutputStream) {
        val buffer = ByteArray(BUFFER_SIZE)
        var bytesRead: Int
        while (inputStream.read(buffer).also { bytesRead = it } != -1) {
            outputStream.write(buffer, 0, bytesRead)
        }
        outputStream.flush()
    }

    private fun closeResources() {
        fos?.close()
        input?.close()
        fos = null
        input = null
        currentDownloadingFilePath = null
    }

    suspend fun cancelDownloading() {
        isCanceled = true
        withContext(Dispatchers.IO) {
            try {
                fos?.close()
                input?.close()
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
        currentDownloadingFilePath?.let {
            val file = File(it)
            if (file.exists()) {
                file.delete()
            }
        }
    }

    enum class DownloadResult {
        SUCCESS, CANCELED, ERROR
    }

    companion object {
        private const val BUFFER_SIZE = 4 * 1024
    }
}
