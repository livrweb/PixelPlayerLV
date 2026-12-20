package com.lostf1sh.pixelplayeross.data.ftp

import android.net.Uri
import android.util.Base64

/**
 * Canonical URI helpers for FTP music tracks and folder cover art.
 *
 * Audio URI format: `ftplib://<url-safe-base64-path>`
 * Cover art URI format: `ftplib_art://<url-safe-base64-path>`
 */
object FtpMusicUri {
    const val SCHEME = "ftplib"
    const val ART_SCHEME = "ftplib_art"

    fun encodePath(remotePath: String): String {
        val normalized = normalizeRemotePath(remotePath)
        return Base64.encodeToString(
            normalized.toByteArray(Charsets.UTF_8),
            Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING
        )
    }

    fun decodePath(encoded: String): String? {
        if (encoded.isBlank()) return null
        return runCatching {
            val bytes = Base64.decode(encoded, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
            normalizeRemotePath(String(bytes, Charsets.UTF_8))
        }.getOrNull()?.takeIf { it.startsWith("/") && !it.contains("..") }
    }

    fun buildAudioUri(remotePath: String): String = "$SCHEME://${encodePath(remotePath)}"

    fun buildArtUri(remotePath: String): String = "$ART_SCHEME://${encodePath(remotePath)}"

    fun parseAudioPath(uriString: String): String? {
        val uri = Uri.parse(uriString)
        if (uri.scheme != SCHEME) return null
        val encoded = uri.host?.takeIf { it.isNotBlank() }
            ?: uri.path?.removePrefix("/")?.takeIf { it.isNotBlank() }
            ?: return null
        return decodePath(encoded)
    }

    fun parseArtPath(uriString: String): String? {
        val uri = Uri.parse(uriString)
        if (uri.scheme != ART_SCHEME) return null
        val encoded = uri.host?.takeIf { it.isNotBlank() }
            ?: uri.path?.removePrefix("/")?.takeIf { it.isNotBlank() }
            ?: return null
        return decodePath(encoded)
    }

    fun normalizeRemotePath(path: String): String {
        val trimmed = path.trim().replace('\\', '/')
        val withLeadingSlash = if (trimmed.startsWith("/")) trimmed else "/$trimmed"
        return withLeadingSlash.replace(Regex("/+"), "/")
    }
}
