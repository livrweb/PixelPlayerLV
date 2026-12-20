package com.lostf1sh.pixelplayeross.data.ftp

import timber.log.Timber
import java.io.BufferedInputStream
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.InetSocketAddress
import java.net.Socket
import java.util.Locale

data class FtpRemoteTrack(
    val remotePath: String,
    val fileName: String,
    val parentDir: String,
    val sizeBytes: Long,
    val coverArtPath: String?
)

class FtpStreamHandle(
    val inputStream: InputStream,
    private val dataSocket: Socket,
    private val controlSocket: Socket
) : Closeable {
    override fun close() {
        runCatching { inputStream.close() }
        runCatching { dataSocket.close() }
        runCatching { controlSocket.close() }
    }
}

/**
 * Lightweight RFC 959 FTP client implemented with standard JDK sockets.
 * Supports PASV/EPSV passive mode, UTF-8 filenames, MLSD/LIST recursive scanning,
 * SIZE queries, and REST-based byte-range streaming for ExoPlayer seeking.
 */
object FtpClient {
    private const val TAG = "FtpClient"
    private const val CONNECT_TIMEOUT_MS = 12_000
    private const val READ_TIMEOUT_MS = 20_000
    private const val STREAM_READ_TIMEOUT_MS = 60_000
    private const val MAX_SCAN_DEPTH = 8

    private val AUDIO_EXTENSIONS = setOf(
        "mp3", "flac", "m4a", "aac", "ogg", "opus", "wav", "wma", "alac", "aiff", "aif"
    )

    private val COVER_ART_NAMES = setOf(
        "cover.jpg", "cover.jpeg", "cover.png", "cover.webp",
        "folder.jpg", "folder.jpeg", "folder.png", "folder.webp",
        "front.jpg", "front.jpeg", "front.png",
        "album.jpg", "album.jpeg", "album.png",
        "art.jpg", "art.jpeg", "art.png"
    )

    private data class FtpReply(val code: Int, val lines: List<String>) {
        val lastLine: String get() = lines.lastOrNull().orEmpty()
    }

    private data class FtpEntry(
        val name: String,
        val isDirectory: Boolean,
        val sizeBytes: Long
    )

    private class FtpSession(
        val host: String,
        val socket: Socket,
        val reader: BufferedReader,
        val writer: BufferedWriter
    ) : Closeable {
        fun readReply(): FtpReply {
            val firstLine = reader.readLine()
                ?: throw IOException("Unexpected EOF reading FTP server reply")
            if (firstLine.length < 3) {
                throw IOException("Malformed FTP reply: $firstLine")
            }
            val code = firstLine.substring(0, 3).toIntOrNull()
                ?: throw IOException("Invalid FTP reply code: $firstLine")
            val lines = mutableListOf(firstLine)
            if (firstLine.length >= 4 && firstLine[3] == '-') {
                val endPrefix = "$code "
                while (true) {
                    val line = reader.readLine()
                        ?: throw IOException("Unexpected EOF reading multiline FTP reply")
                    lines.add(line)
                    if (line.startsWith(endPrefix)) break
                }
            }
            return FtpReply(code, lines)
        }

        fun sendCommand(command: String): FtpReply {
            writer.write(command)
            writer.write("\r\n")
            writer.flush()
            return readReply()
        }

        fun openPassiveDataSocket(readTimeoutMs: Int = READ_TIMEOUT_MS): Socket {
            val pasvReply = sendCommand("PASV")
            val (dataHost, dataPort) = if (pasvReply.code == 227) {
                parsePasvEndpoint(pasvReply.lastLine, host)
            } else {
                val epsvReply = sendCommand("EPSV")
                if (epsvReply.code != 229) {
                    throw IOException("Passive mode failed: PASV=${pasvReply.lastLine}, EPSV=${epsvReply.lastLine}")
                }
                host to parseEpsvPort(epsvReply.lastLine)
            }

            return Socket().apply {
                connect(InetSocketAddress(dataHost, dataPort), CONNECT_TIMEOUT_MS)
                soTimeout = readTimeoutMs
            }
        }

        override fun close() {
            runCatching {
                writer.write("QUIT\r\n")
                writer.flush()
            }
            runCatching { socket.close() }
        }
    }

    private fun openAuthenticatedSession(
        config: FtpMusicConfig,
        readTimeoutMs: Int = READ_TIMEOUT_MS
    ): FtpSession {
        val socket = Socket().apply {
            connect(InetSocketAddress(config.host, config.port), CONNECT_TIMEOUT_MS)
            soTimeout = readTimeoutMs
        }
        val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
        val writer = BufferedWriter(OutputStreamWriter(socket.getOutputStream(), Charsets.UTF_8))
        val session = FtpSession(config.host, socket, reader, writer)

        try {
            val greeting = session.readReply()
            if (greeting.code !in 200..299) {
                throw IOException("FTP greeting rejected: ${greeting.lastLine}")
            }
            val userReply = session.sendCommand("USER ${config.username}")
            if (userReply.code == 331) {
                val passReply = session.sendCommand("PASS ${config.password}")
                if (passReply.code !in 200..299) {
                    throw IOException("FTP authentication failed: ${passReply.lastLine}")
                }
            } else if (userReply.code !in 200..299) {
                throw IOException("FTP USER command failed: ${userReply.lastLine}")
            }

            // Best-effort UTF-8 and binary mode.
            runCatching { session.sendCommand("OPTS UTF8 ON") }
            val typeReply = session.sendCommand("TYPE I")
            if (typeReply.code !in 200..299) {
                Timber.tag(TAG).w("TYPE I returned ${typeReply.lastLine}")
            }
            return session
        } catch (e: Exception) {
            session.close()
            throw e
        }
    }

    fun listAudioFilesRecursive(config: FtpMusicConfig): List<FtpRemoteTrack> {
        val rootPath = FtpMusicUri.normalizeRemotePath(config.basePath)
        val results = mutableListOf<FtpRemoteTrack>()
        val visited = HashSet<String>()

        openAuthenticatedSession(config).use { session ->
            // Verify root path exists; fall back to current directory if server chroots user to /music.
            val cwdReply = session.sendCommand("CWD $rootPath")
            val effectiveRoot = if (cwdReply.code in 200..299) {
                rootPath
            } else {
                val pwdReply = session.sendCommand("PWD")
                parsePwdPath(pwdReply.lastLine) ?: "/"
            }
            scanDirectory(
                session = session,
                dirPath = effectiveRoot,
                depth = 0,
                visited = visited,
                outTracks = results
            )
        }
        return results
    }

    private fun scanDirectory(
        session: FtpSession,
        dirPath: String,
        depth: Int,
        visited: MutableSet<String>,
        outTracks: MutableList<FtpRemoteTrack>
    ) {
        if (depth > MAX_SCAN_DEPTH) return
        val normalizedDir = FtpMusicUri.normalizeRemotePath(dirPath)
        if (!visited.add(normalizedDir)) return

        val entries = listDirectoryEntries(session, normalizedDir)
        if (entries.isEmpty()) return

        val coverArtEntry = entries.firstOrNull { entry ->
            !entry.isDirectory && entry.name.lowercase(Locale.ROOT) in COVER_ART_NAMES
        }
        val coverArtPath = coverArtEntry?.let { joinPath(normalizedDir, it.name) }

        val subDirs = mutableListOf<String>()
        for (entry in entries) {
            if (entry.name == "." || entry.name == "..") continue
            val fullPath = joinPath(normalizedDir, entry.name)
            if (entry.isDirectory) {
                subDirs.add(fullPath)
            } else if (isAudioFile(entry.name)) {
                outTracks.add(
                    FtpRemoteTrack(
                        remotePath = fullPath,
                        fileName = entry.name,
                        parentDir = normalizedDir,
                        sizeBytes = entry.sizeBytes.coerceAtLeast(0L),
                        coverArtPath = coverArtPath
                    )
                )
            }
        }

        for (subDir in subDirs) {
            scanDirectory(session, subDir, depth + 1, visited, outTracks)
        }
    }

    private fun listDirectoryEntries(session: FtpSession, dirPath: String): List<FtpEntry> {
        val cwdReply = session.sendCommand("CWD $dirPath")
        if (cwdReply.code !in 200..299) {
            Timber.tag(TAG).w("Unable to CWD to $dirPath: ${cwdReply.lastLine}")
            return emptyList()
        }

        // Try MLSD first (machine-readable, unambiguous types and sizes).
        val mlsdLines = runCatching { executeDataListing(session, "MLSD") }.getOrNull()
        if (mlsdLines != null) {
            return mlsdLines.mapNotNull(::parseMlsdLine)
        }

        // Fall back to standard LIST.
        val listLines = runCatching { executeDataListing(session, "LIST") }.getOrNull().orEmpty()
        return listLines.mapNotNull(::parseListLine)
    }

    private fun executeDataListing(session: FtpSession, command: String): List<String>? {
        val dataSocket = session.openPassiveDataSocket()
        return try {
            val reply = session.sendCommand(command)
            if (reply.code !in 100..199) {
                return null
            }
            val lines = BufferedReader(InputStreamReader(dataSocket.getInputStream(), Charsets.UTF_8)).use { reader ->
                reader.readLines()
            }
            dataSocket.close()
            // Read the 226 Transfer complete reply.
            session.readReply()
            lines
        } finally {
            runCatching { dataSocket.close() }
        }
    }

    fun getFileSize(config: FtpMusicConfig, remotePath: String): Long? {
        return openAuthenticatedSession(config).use { session ->
            val reply = session.sendCommand("SIZE $remotePath")
            if (reply.code == 213) {
                reply.lastLine.substringAfter(' ', "").trim().toLongOrNull()
            } else {
                null
            }
        }
    }

    fun openStream(
        config: FtpMusicConfig,
        remotePath: String,
        offsetBytes: Long = 0L
    ): FtpStreamHandle {
        val session = openAuthenticatedSession(config, readTimeoutMs = STREAM_READ_TIMEOUT_MS)
        var dataSocket: Socket? = null
        try {
            dataSocket = session.openPassiveDataSocket(readTimeoutMs = STREAM_READ_TIMEOUT_MS)
            if (offsetBytes > 0L) {
                val restReply = session.sendCommand("REST $offsetBytes")
                if (restReply.code != 350) {
                    throw IOException("FTP REST $offsetBytes rejected: ${restReply.lastLine}")
                }
            }
            val retrReply = session.sendCommand("RETR $remotePath")
            if (retrReply.code !in 100..199) {
                throw IOException("FTP RETR failed for $remotePath: ${retrReply.lastLine}")
            }
            val buffered = BufferedInputStream(dataSocket.getInputStream(), 32 * 1024)
            return FtpStreamHandle(
                inputStream = buffered,
                dataSocket = dataSocket,
                controlSocket = session.socket
            )
        } catch (e: Exception) {
            runCatching { dataSocket?.close() }
            session.close()
            throw e
        }
    }

    fun downloadBytes(
        config: FtpMusicConfig,
        remotePath: String,
        maxBytes: Int = 4 * 1024 * 1024
    ): ByteArray? {
        return openStream(config, remotePath, offsetBytes = 0L).use { handle ->
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(16 * 1024)
            var total = 0
            while (true) {
                val read = handle.inputStream.read(buffer)
                if (read == -1) break
                total += read
                if (total > maxBytes) return null
                out.write(buffer, 0, read)
            }
            out.toByteArray()
        }
    }

    private fun parsePasvEndpoint(line: String, fallbackHost: String): Pair<String, Int> {
        val start = line.indexOf('(')
        val end = line.indexOf(')', start + 1)
        if (start == -1 || end == -1) {
            throw IOException("Unable to parse PASV response: $line")
        }
        val parts = line.substring(start + 1, end).split(',').mapNotNull { it.trim().toIntOrNull() }
        if (parts.size != 6) {
            throw IOException("Malformed PASV tuple: $line")
        }
        val advertisedHost = "${parts[0]}.${parts[1]}.${parts[2]}.${parts[3]}"
        val port = (parts[4] shl 8) or parts[5]
        // Servers behind NAT often advertise 0.0.0.0 or a private LAN IP; fall back to control host.
        val resolvedHost = if (isNonRoutableAdvertisedIp(advertisedHost) && !isNonRoutableAdvertisedIp(fallbackHost)) {
            fallbackHost
        } else {
            advertisedHost
        }
        return resolvedHost to port
    }

    private fun isNonRoutableAdvertisedIp(ip: String): Boolean {
        return ip == "0.0.0.0" ||
            ip.startsWith("127.") ||
            ip.startsWith("10.") ||
            ip.startsWith("192.168.") ||
            ip.matches(Regex("^172\\.(1[6-9]|2[0-9]|3[0-1])\\..*"))
    }

    private fun parseEpsvPort(line: String): Int {
        val match = Regex("\\(\\|\\|\\|(\\d+)\\|\\)").find(line)
            ?: throw IOException("Unable to parse EPSV response: $line")
        return match.groupValues[1].toInt()
    }

    private fun parsePwdPath(line: String): String? {
        val firstQuote = line.indexOf('"')
        val lastQuote = line.lastIndexOf('"')
        if (firstQuote in 0 until lastQuote) {
            return FtpMusicUri.normalizeRemotePath(line.substring(firstQuote + 1, lastQuote))
        }
        return null
    }

    private fun parseMlsdLine(line: String): FtpEntry? {
        val spaceIndex = line.indexOf(' ')
        if (spaceIndex <= 0) return null
        val factsPart = line.substring(0, spaceIndex)
        val name = line.substring(spaceIndex + 1).trim()
        if (name.isEmpty()) return null

        var type = ""
        var size = 0L
        factsPart.split(';').forEach { fact ->
            val eq = fact.indexOf('=')
            if (eq > 0) {
                val key = fact.substring(0, eq).lowercase(Locale.ROOT)
                val value = fact.substring(eq + 1)
                when (key) {
                    "type" -> type = value.lowercase(Locale.ROOT)
                    "size" -> size = value.toLongOrNull() ?: 0L
                }
            }
        }
        if (type == "cdir" || type == "pdir") return null
        val isDir = type == "dir"
        return FtpEntry(name = name, isDirectory = isDir, sizeBytes = size)
    }

    private fun parseListLine(line: String): FtpEntry? {
        val trimmed = line.trim()
        if (trimmed.isEmpty() || trimmed.startsWith("total ", ignoreCase = true)) return null

        // Unix style: drwxr-xr-x 2 user group 4096 Dec 19 12:00 Folder Name
        val unixRegex = Regex(
            "^([d\\-lcbps])[rwxstST\\-]{9}\\s+\\d+\\s+\\S+\\s+\\S+\\s+(\\d+)\\s+[A-Za-z]{3}\\s+\\d{1,2}\\s+(?:\\d{2}:\\d{2}|\\d{4})\\s+(.+)$"
        )
        unixRegex.matchEntire(trimmed)?.let { match ->
            val typeChar = match.groupValues[1][0]
            val size = match.groupValues[2].toLongOrNull() ?: 0L
            var name = match.groupValues[3]
            if (typeChar == 'l' && name.contains(" -> ")) {
                name = name.substringBefore(" -> ")
            }
            return FtpEntry(name = name, isDirectory = typeChar == 'd', sizeBytes = size)
        }

        // Windows / DOS IIS style: 12-19-26  10:20AM       <DIR>          Album Name
        val dosRegex = Regex(
            "^\\d{2}-\\d{2}-\\d{2,4}\\s+\\d{2}:\\d{2}(?:AM|PM)?\\s+(<DIR>|\\d+)\\s+(.+)$",
            RegexOption.IGNORE_CASE
        )
        dosRegex.matchEntire(trimmed)?.let { match ->
            val dirOrSize = match.groupValues[1]
            val name = match.groupValues[2]
            val isDir = dirOrSize.equals("<DIR>", ignoreCase = true)
            val size = if (isDir) 0L else dirOrSize.toLongOrNull() ?: 0L
            return FtpEntry(name = name, isDirectory = isDir, sizeBytes = size)
        }

        return null
    }

    private fun joinPath(parent: String, child: String): String {
        val cleanParent = if (parent == "/") "" else parent.trimEnd('/')
        return "$cleanParent/$child"
    }

    private fun isAudioFile(fileName: String): Boolean {
        val ext = fileName.substringAfterLast('.', "").lowercase(Locale.ROOT)
        return ext in AUDIO_EXTENSIONS
    }
}
