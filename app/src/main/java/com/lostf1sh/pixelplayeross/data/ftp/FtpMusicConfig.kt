package com.lostf1sh.pixelplayeross.data.ftp

/**
 * Configuration for an optional FTP music library preset.
 */
data class FtpMusicConfig(
    val title: String,
    val host: String,
    val port: Int = 21,
    val basePath: String = "/music",
    val username: String,
    val password: String
) {
    val displayLocation: String
        get() = "$host$basePath"

    companion object {
        val LIVERS_PROJECTS_PRESET = FtpMusicConfig(
            title = "LiversProjects Music Library",
            host = "65.98.125.186",
            port = 21,
            basePath = "/music",
            username = "mus",
            password = "mus"
        )
    }
}
