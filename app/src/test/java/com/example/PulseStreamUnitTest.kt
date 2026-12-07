package com.example

import com.example.data.CookieStore
import com.example.data.LocalMusicScanner
import com.example.data.LyricsExtractor
import com.example.model.Track
import com.example.model.formatDuration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PulseStreamUnitTest {

    @Test
    fun formatDuration_formatsMinutesAndHours() {
        assertEquals("00:00", formatDuration(0))
        assertEquals("03:45", formatDuration(225))
        assertEquals("1:02:05", formatDuration(3725))
    }

    @Test
    fun trackHasValidStream_respectsBufferAndExpiry() {
        val now = System.currentTimeMillis()
        val validTrack =
            Track(
                videoId = "abc",
                title = "Test",
                artist = "Artist",
                streamUrl = "https://example.com/audio",
                streamExpiresAtMs = now + 20 * 60 * 1000L,
            )
        val expiringSoonTrack =
            validTrack.copy(streamExpiresAtMs = now + 60 * 1000L)
        val noUrlTrack = validTrack.copy(streamUrl = null)
        val localTrack =
            Track(
                videoId = "local_1",
                title = "Song.flac",
                artist = "Local",
                isLocal = true,
                localUri = "content://media/external/audio/1",
            )

        assertTrue(validTrack.hasValidStream())
        assertFalse(expiringSoonTrack.hasValidStream())
        assertFalse(noUrlTrack.hasValidStream())
        assertTrue(localTrack.hasValidStream())
    }

    @Test
    fun parseNetscapeCookies_filtersYouTubeAndGoogleCookies() {
        val sample =
            """
            # Netscape HTTP Cookie File
            .youtube.com	TRUE	/	TRUE	1893456000	SAPISID	secret_sapisid
            #HttpOnly_.google.com	TRUE	/	TRUE	1893456000	SID	secret_sid
            .unrelated.org	TRUE	/	FALSE	1893456000	OTHER	ignored
            """.trimIndent()

        val entries = CookieStore.parseNetscapeCookies(sample)
        assertEquals(2, entries.size)
        assertEquals("SAPISID", entries[0].name)
        assertEquals("SID", entries[1].name)
    }

    @Test
    fun localAudioFilter_acceptsMp3AndFlacOnly() {
        assertTrue(LocalMusicScanner.isSupportedAudioFile("track.mp3", "audio/mpeg"))
        assertTrue(LocalMusicScanner.isSupportedAudioFile("album.FLAC", "audio/flac"))
        assertFalse(LocalMusicScanner.isSupportedAudioFile("video.mp4", "video/mp4"))
        assertFalse(LocalMusicScanner.isSupportedAudioFile("cover.jpg", "image/jpeg"))
    }

    @Test
    fun cleanSearchTitle_stripsVideoTags() {
        assertEquals(
            "Midnight City",
            LyricsExtractor.cleanSearchTitle("Midnight City (Official Video) [HD]"),
        )
    }
}
