package com.lostf1sh.pixelplayeross.utils

import java.io.File
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class AnimatedAlbumArtManagerTest {

    @Test
    fun `detectAnimatedArtMediaType identifies GIF and video MIME types and extensions`() {
        assertEquals(AnimatedArtMediaType.GIF, detectAnimatedArtMediaType("image/gif", null))
        assertEquals(AnimatedArtMediaType.GIF, detectAnimatedArtMediaType(null, "cover.GIF"))
        assertEquals(AnimatedArtMediaType.GIF, detectAnimatedArtMediaType(null, "https://example.com/art.gif?v=2"))

        assertEquals(AnimatedArtMediaType.VIDEO, detectAnimatedArtMediaType("video/mp4", null))
        assertEquals(AnimatedArtMediaType.VIDEO, detectAnimatedArtMediaType("video/webm", null))
        assertEquals(AnimatedArtMediaType.VIDEO, detectAnimatedArtMediaType(null, "loop.mp4"))
        assertEquals(AnimatedArtMediaType.VIDEO, detectAnimatedArtMediaType(null, "clip.webm"))
        assertEquals(AnimatedArtMediaType.VIDEO, detectAnimatedArtMediaType(null, "canvas.mov"))
        assertEquals(AnimatedArtMediaType.VIDEO, detectAnimatedArtMediaType(null, "cover.mkv"))
    }

    @Test
    fun `detectAnimatedArtMediaType returns null for static image formats`() {
        assertNull(detectAnimatedArtMediaType("image/jpeg", "cover.jpg"))
        assertNull(detectAnimatedArtMediaType("image/png", "cover.png"))
        assertNull(detectAnimatedArtMediaType("image/webp", "cover.webp"))
        assertNull(detectAnimatedArtMediaType(null, "cover.jpeg"))
        assertNull(detectAnimatedArtMediaType(null, null))
    }

    @Test
    fun `extensionForAnimatedArt resolves safe file extensions`() {
        assertEquals("gif", extensionForAnimatedArt(AnimatedArtMediaType.GIF, "image/gif", "a.gif"))
        assertEquals("mp4", extensionForAnimatedArt(AnimatedArtMediaType.VIDEO, "video/mp4", null))
        assertEquals("webm", extensionForAnimatedArt(AnimatedArtMediaType.VIDEO, "video/webm", null))
        assertEquals("mkv", extensionForAnimatedArt(AnimatedArtMediaType.VIDEO, "video/x-matroska", null))
        assertEquals("mov", extensionForAnimatedArt(AnimatedArtMediaType.VIDEO, null, "loop.MOV?raw=1"))
        assertEquals("mp4", extensionForAnimatedArt(AnimatedArtMediaType.VIDEO, "video/unknown", "noext"))
    }

    @Test
    fun `index serialization round-trips entries and drops missing files`(@TempDir tempDir: File) {
        val existingGif = File(tempDir, "song_1.gif").apply { writeText("gif") }
        val existingMp4 = File(tempDir, "song_2.mp4").apply { writeText("mp4") }
        val missingFile = File(tempDir, "missing.mp4")

        val input = mapOf(
            "1" to AnimatedAlbumArtEntry(
                songId = "1",
                albumId = 10L,
                filePath = existingGif.absolutePath,
                mediaType = AnimatedArtMediaType.GIF,
                isAnimated = true,
                updatedAt = 1000L,
            ),
            "2" to AnimatedAlbumArtEntry(
                songId = "2",
                albumId = 20L,
                filePath = existingMp4.absolutePath,
                mediaType = AnimatedArtMediaType.VIDEO,
                isAnimated = false,
                updatedAt = 2000L,
            ),
            "3" to AnimatedAlbumArtEntry(
                songId = "3",
                albumId = 30L,
                filePath = missingFile.absolutePath,
                mediaType = AnimatedArtMediaType.VIDEO,
                isAnimated = true,
                updatedAt = 3000L,
            ),
        )

        AnimatedAlbumArtManager.writeIndexToDir(tempDir, input)
        val restored = AnimatedAlbumArtManager.readIndexFromDir(tempDir)

        assertEquals(2, restored.size)
        assertEquals(input["1"], restored["1"])
        assertEquals(input["2"], restored["2"])
        assertNull(restored["3"])
    }

    @Test
    fun `deleteUnreferencedFilesLocked preserves shared files until last song reference is removed`(
        @TempDir tempDir: File,
    ) {
        val sharedVideo = File(tempDir, "shared.mp4").apply { writeText("video") }
        val orphanGif = File(tempDir, "orphan.gif").apply { writeText("gif") }

        val activeAfterPartialRemoval = mapOf(
            "song_2" to AnimatedAlbumArtEntry(
                songId = "song_2",
                albumId = 42L,
                filePath = sharedVideo.absolutePath,
                mediaType = AnimatedArtMediaType.VIDEO,
                isAnimated = true,
            ),
        )

        AnimatedAlbumArtManager.deleteUnreferencedFilesLocked(
            candidatePaths = listOf(sharedVideo.absolutePath, orphanGif.absolutePath),
            activeEntries = activeAfterPartialRemoval,
        )

        assertTrue(sharedVideo.exists(), "Shared video file must remain while song_2 still references it")
        assertFalse(orphanGif.exists(), "Unreferenced GIF file should be deleted")

        AnimatedAlbumArtManager.deleteUnreferencedFilesLocked(
            candidatePaths = listOf(sharedVideo.absolutePath),
            activeEntries = emptyMap(),
        )

        assertFalse(sharedVideo.exists(), "Shared video file should be deleted once no songs reference it")
    }
}
