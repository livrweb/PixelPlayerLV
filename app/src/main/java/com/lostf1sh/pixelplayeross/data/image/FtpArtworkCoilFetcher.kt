package com.lostf1sh.pixelplayeross.data.image

import android.net.Uri
import coil.ImageLoader
import coil.decode.DataSource
import coil.decode.ImageSource
import coil.fetch.FetchResult
import coil.fetch.Fetcher
import coil.fetch.SourceResult
import coil.request.Options
import com.lostf1sh.pixelplayeross.data.ftp.FtpClient
import com.lostf1sh.pixelplayeross.data.ftp.FtpMusicRepository
import com.lostf1sh.pixelplayeross.data.ftp.FtpMusicUri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okio.Path.Companion.toOkioPath
import timber.log.Timber
import java.io.File
import java.security.MessageDigest
import javax.inject.Inject

/**
 * Coil fetcher for `ftplib_art://<encodedPath>` folder cover art from the FTP music library.
 * Downloads once over FTP and caches locally on disk.
 */
class FtpArtworkCoilFetcher(
    private val uri: Uri,
    private val repository: FtpMusicRepository,
    private val cacheDir: File
) : Fetcher {

    override suspend fun fetch(): FetchResult? {
        if (!repository.isConnected) return null
        val remotePath = FtpMusicUri.parseArtPath(uri.toString()) ?: return null

        val artCacheDir = File(cacheDir, "ftp_art").apply { mkdirs() }
        val cacheKey = sha256Hex(remotePath)
        val cachedFile = File(artCacheDir, "$cacheKey.img")

        if (cachedFile.exists() && cachedFile.length() > 0L) {
            return SourceResult(
                source = ImageSource(file = cachedFile.toOkioPath()),
                mimeType = null,
                dataSource = DataSource.DISK
            )
        }

        val bytes = try {
            withContext(Dispatchers.IO) {
                FtpClient.downloadBytes(repository.config, remotePath)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed to fetch FTP cover art: $remotePath")
            null
        } ?: return null

        if (bytes.isEmpty()) return null

        withContext(Dispatchers.IO) {
            val tmp = File(artCacheDir, "$cacheKey.tmp")
            tmp.writeBytes(bytes)
            tmp.renameTo(cachedFile)
        }

        return SourceResult(
            source = ImageSource(file = cachedFile.toOkioPath()),
            mimeType = null,
            dataSource = DataSource.NETWORK
        )
    }

    private fun sha256Hex(value: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    class Factory @Inject constructor(
        private val repository: FtpMusicRepository
    ) : Fetcher.Factory<Uri> {
        override fun create(data: Uri, options: Options, imageLoader: ImageLoader): Fetcher? {
            if (data.scheme != FtpMusicUri.ART_SCHEME) return null
            return FtpArtworkCoilFetcher(
                uri = data,
                repository = repository,
                cacheDir = options.context.cacheDir
            )
        }
    }

    private companion object {
        const val TAG = "FtpArtworkCoilFetcher"
    }
}
