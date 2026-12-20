package com.lostf1sh.pixelplayeross.data.ftp

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.call
import io.ktor.server.cio.CIO
import io.ktor.server.cio.CIOApplicationEngine
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytesWriter
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Local loopback HTTP proxy that streams FTP audio tracks (`ftplib://<encodedPath>`)
 * to ExoPlayer with full HTTP Range (`206 Partial Content`) seeking via FTP `REST`.
 */
@Singleton
class FtpStreamProxy @Inject constructor(
    private val repository: FtpMusicRepository
) {
    private var server: EmbeddedServer<CIOApplicationEngine, CIOApplicationEngine.Configuration>? = null
    private var actualPort: Int = 0
    private val proxyScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var startJob: Job? = null

    @Volatile
    private var sessionToken: String = ""

    private val fileSizeCache = ConcurrentHashMap<String, Long>()

    fun isReady(): Boolean = actualPort > 0

    fun startIfNeeded() {
        if (isReady() || startJob?.isActive == true) return
        start()
    }

    suspend fun awaitReady(timeoutMs: Long = 10_000L): Boolean {
        if (isReady()) return true
        val stepMs = 50L
        var elapsed = 0L
        while (elapsed < timeoutMs) {
            if (isReady()) return true
            delay(stepMs)
            elapsed += stepMs
        }
        return false
    }

    suspend fun ensureReady(timeoutMs: Long = 10_000L): Boolean {
        startIfNeeded()
        return awaitReady(timeoutMs)
    }

    fun resolveFtpUri(uriString: String): String? {
        if (actualPort == 0) return null
        val remotePath = FtpMusicUri.parseAudioPath(uriString) ?: return null
        val encoded = FtpMusicUri.encodePath(remotePath)
        return "http://127.0.0.1:$actualPort/ftplib/$encoded?t=$sessionToken"
    }

    fun start() {
        startJob?.cancel()
        startJob = proxyScope.launch {
            try {
                sessionToken = generateSessionToken()
                val createdServer = createServer()
                createdServer.start(wait = false)
                server = createdServer
                actualPort = createdServer.engine.resolvedConnectors().first().port
                Timber.tag(TAG).d("FtpStreamProxy started on port $actualPort")
            } catch (_: CancellationException) {
                Timber.tag(TAG).d("FtpStreamProxy start cancelled")
            } catch (e: Exception) {
                Timber.tag(TAG).e(e, "Failed to start FtpStreamProxy")
            }
        }
    }

    fun stop() {
        startJob?.cancel()
        startJob = null
        proxyScope.coroutineContext.cancelChildren()
        server?.stop(1000, 2000)
        server = null
        actualPort = 0
        sessionToken = ""
        fileSizeCache.clear()
        Timber.tag(TAG).d("FtpStreamProxy stopped")
    }

    private fun createServer(): EmbeddedServer<CIOApplicationEngine, CIOApplicationEngine.Configuration> {
        return embeddedServer(CIO, host = "127.0.0.1", port = 0) {
            routing {
                get("/ftplib/{encodedPath}") {
                    if (!isAuthorized(call.request.queryParameters["t"])) {
                        call.respond(HttpStatusCode.Forbidden, "Forbidden")
                        return@get
                    }
                    val encodedPath = call.parameters["encodedPath"]
                    val remotePath = encodedPath?.let(FtpMusicUri::decodePath)
                    if (remotePath == null) {
                        call.respond(HttpStatusCode.BadRequest, "Invalid track path")
                        return@get
                    }

                    val config = repository.config
                    val contentType = ContentType.parse(
                        FtpMusicRepository.mimeTypeForFileName(remotePath.substringAfterLast('/'))
                    )

                    val totalSize = fileSizeCache[remotePath]
                        ?: withContext(Dispatchers.IO) {
                            runCatching { FtpClient.getFileSize(config, remotePath) }.getOrNull()
                        }?.also { fileSizeCache[remotePath] = it }

                    val rangeHeader = call.request.headers[HttpHeaders.Range]
                    val parsedRange = parseByteRange(rangeHeader, totalSize)

                    if (rangeHeader != null && parsedRange == null && totalSize != null) {
                        call.response.header(HttpHeaders.ContentRange, "bytes */$totalSize")
                        call.respond(HttpStatusCode.RequestedRangeNotSatisfiable)
                        return@get
                    }

                    val startOffset = parsedRange?.first ?: 0L
                    val endInclusive = parsedRange?.second
                    val bytesToCopy = when {
                        endInclusive != null -> (endInclusive - startOffset + 1L).coerceAtLeast(0L)
                        totalSize != null -> (totalSize - startOffset).coerceAtLeast(0L)
                        else -> null
                    }

                    val status = if (parsedRange != null) {
                        HttpStatusCode.PartialContent
                    } else {
                        HttpStatusCode.OK
                    }

                    call.response.header(HttpHeaders.AcceptRanges, "bytes")
                    if (parsedRange != null && totalSize != null) {
                        val effectiveEnd = endInclusive ?: (totalSize - 1L)
                        call.response.header(
                            HttpHeaders.ContentRange,
                            "bytes $startOffset-$effectiveEnd/$totalSize"
                        )
                    }
                    if (bytesToCopy != null) {
                        call.response.header(HttpHeaders.ContentLength, bytesToCopy.toString())
                    }

                    val handle = try {
                        withContext(Dispatchers.IO) {
                            FtpClient.openStream(config, remotePath, offsetBytes = startOffset)
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Timber.tag(TAG).e(e, "Failed to open FTP stream for $remotePath")
                        call.respond(HttpStatusCode.BadGateway, "Unable to stream from FTP server")
                        return@get
                    }

                    try {
                        call.respondBytesWriter(contentType = contentType, status = status) {
                            handle.use { streamHandle ->
                                val buffer = ByteArray(16 * 1024)
                                var remaining = bytesToCopy ?: Long.MAX_VALUE
                                while (remaining > 0L) {
                                    val maxRead = minOf(buffer.size.toLong(), remaining).toInt()
                                    val read = withContext(Dispatchers.IO) {
                                        streamHandle.inputStream.read(buffer, 0, maxRead)
                                    }
                                    if (read == -1) break
                                    writeFully(buffer, 0, read)
                                    if (bytesToCopy != null) {
                                        remaining -= read
                                    }
                                }
                            }
                        }
                    } catch (e: CancellationException) {
                        handle.close()
                        throw e
                    } catch (e: Exception) {
                        handle.close()
                        Timber.tag(TAG).d(e, "FTP stream interrupted for $remotePath")
                    }
                }
            }
        }
    }

    private fun parseByteRange(header: String?, totalSize: Long?): Pair<Long, Long?>? {
        if (header.isNullOrBlank() || !header.startsWith("bytes=")) return null
        val spec = header.removePrefix("bytes=").substringBefore(',').trim()
        val dash = spec.indexOf('-')
        if (dash == -1) return null

        val startStr = spec.substring(0, dash).trim()
        val endStr = spec.substring(dash + 1).trim()

        if (startStr.isEmpty()) {
            // Suffix range: bytes=-500
            val suffixLen = endStr.toLongOrNull() ?: return null
            if (totalSize == null || suffixLen <= 0L) return null
            val start = (totalSize - suffixLen).coerceAtLeast(0L)
            return start to (totalSize - 1L)
        }

        val start = startStr.toLongOrNull() ?: return null
        if (start < 0L) return null
        if (totalSize != null && start >= totalSize) return null

        val end = if (endStr.isEmpty()) {
            totalSize?.let { it - 1L }
        } else {
            val parsedEnd = endStr.toLongOrNull() ?: return null
            if (parsedEnd < start) return null
            totalSize?.let { minOf(parsedEnd, it - 1L) } ?: parsedEnd
        }
        return start to end
    }

    private fun generateSessionToken(): String {
        val bytes = ByteArray(16)
        SecureRandom().nextBytes(bytes)
        val hex = "0123456789abcdef"
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            sb.append(hex[v ushr 4]).append(hex[v and 0x0F])
        }
        return sb.toString()
    }

    private fun isAuthorized(provided: String?): Boolean {
        val expected = sessionToken
        if (expected.isEmpty() || provided.isNullOrEmpty()) return false
        return MessageDigest.isEqual(
            provided.toByteArray(Charsets.UTF_8),
            expected.toByteArray(Charsets.UTF_8)
        )
    }

    private companion object {
        const val TAG = "FtpStreamProxy"
    }
}
