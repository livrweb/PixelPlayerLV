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
    fun `index serialization round-trips independent GIF and Video slots and drops missing files`(
        @TempDir tempDir: File,
    ) {
        val existingGif = File(tempDir, "song_1.gif").apply { writeText("gif") }
        val existingMp4 = File(tempDir, "song_2.mp4").apply { writeText("mp4") }
        val missingFile = File(tempDir, "missing.mp4")

        val input = mapOf(
            "1" to AnimatedAlbumArtEntry(
                songId = "1",
                albumId = 10L,
                filePath = existingGif.absolutePath,
                isAnimated = true,
                videoFilePath = existingMp4.absolutePath,
                isVideoMode = true,
                updatedAt = 1000L,
            ),
            "2" to AnimatedAlbumArtEntry(
                songId = "2",
                albumId = 20L,
                filePath = null,
                isAnimated = true,
                videoFilePath = existingMp4.absolutePath,
                isVideoMode = false,
                updatedAt = 2000L,
            ),
            "3" to AnimatedAlbumArtEntry(
                songId = "3",
                albumId = 30L,
                filePath = missingFile.absolutePath,
                isAnimated = true,
                videoFilePath = null,
                isVideoMode = false,
                updatedAt = 3000L,
            ),
        )

        AnimatedAlbumArtManager.writeIndexToDir(tempDir, input)
        val restored = AnimatedAlbumArtManager.readIndexFromDir(tempDir)

        assertEquals(2, restored.size)
        assertEquals(input["1"], restored["1"])
        assertTrue(restored["1"]!!.hasGif && restored["1"]!!.hasVideo)
        assertEquals(input["2"], restored["2"])
        assertFalse(restored["2"]!!.hasGif)
        assertTrue(restored["2"]!!.hasVideo)
        assertNull(restored["3"])
    }

    @Test
    fun `deserializeIndex migrates legacy single-slot video entry to videoFilePath`(@TempDir tempDir: File) {
        val legacyVideo = File(tempDir, "legacy.mp4").apply { writeText("mp4") }
        val legacyJson = """
            {"entries":[{"songId":"99","albumId":5,"filePath":"${legacyVideo.absolutePath}","mediaType":"video","isAnimated":true,"updatedAt":1234}]}
        """.trimIndent()

        val restored = AnimatedAlbumArtManager.deserializeIndex(legacyJson)
        val entry = restored["99"]!!
        assertNull(entry.filePath)
        assertEquals(legacyVideo.absolutePath, entry.videoFilePath)
        assertTrue(entry.isVideoMode)
    }

    @Test
    fun `deleteUnreferencedFilesLocked preserves shared files across GIF and Video slots`(
        @TempDir tempDir: File,
    ) {
        val sharedVideo = File(tempDir, "shared.mp4").apply { writeText("video") }
        val orphanGif = File(tempDir, "orphan.gif").apply { writeText("gif") }

        val activeAfterPartialRemoval = mapOf(
            "song_2" to AnimatedAlbumArtEntry(
                songId = "song_2",
                albumId = 42L,
                videoFilePath = sharedVideo.absolutePath,
                isVideoMode = true,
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

    @Test
    fun `VideoMetadata accounts for rotation and pixel aspect ratio`() {
        val landscape = VideoMetadata(width = 1920, height = 1080, rotationDegrees = 0)
        assertEquals(16f / 9f, landscape.aspectRatio, 0.01f)

        val rotatedPortrait = VideoMetadata(width = 1920, height = 1080, rotationDegrees = 90)
        assertEquals(9f / 16f, rotatedPortrait.aspectRatio, 0.01f)

        val anamorphic = VideoMetadata(width = 1440, height = 1080, rotationDegrees = 0, pixelWidthHeightRatio = 4f / 3f)
        assertEquals(16f / 9f, anamorphic.aspectRatio, 0.01f)
    }

    @Test
    fun `calculateOptimalVideoBox fills full width for wide MVs and full height for vertical MVs`() {
        // 16:9 MV inside a 400 x 400 video space -> fills 400 width x 225 height (zero black bars)
        val wideBox = calculateOptimalVideoBox(400f, 400f, 16f / 9f)
        assertEquals(400f, wideBox.width, 0.1f)
        assertEquals(225f, wideBox.height, 0.1f)

        // 4:3 MV inside 400 x 400 -> fills 400 width x 300 height
        val standardBox = calculateOptimalVideoBox(400f, 400f, 4f / 3f)
        assertEquals(400f, standardBox.width, 0.1f)
        assertEquals(300f, standardBox.height, 0.1f)

        // 9:16 vertical MV inside 400 x 400 -> fills 225 width x 400 height
        val verticalBox = calculateOptimalVideoBox(400f, 400f, 9f / 16f)
        assertEquals(225f, verticalBox.width, 0.1f)
        assertEquals(400f, verticalBox.height, 0.1f)
    }
}
