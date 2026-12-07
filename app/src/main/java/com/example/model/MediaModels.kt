package com.example.model

enum class PlayerStatus {
    STOPPED,
    LOADING,
    PLAYING,
    PAUSED,
    ERROR,
}

enum class SearchSource(val label: String) {
    SOUNDCLOUD("SoundCloud"),
    YOUTUBE("YouTube (Reserve)"),
}

enum class RepeatMode {
    OFF,
    ALL,
    ONE,
}

open class ExtractorException(message: String, cause: Throwable? = null) :
    Exception(message, cause)

class TrackUnavailableException(message: String, cause: Throwable? = null) :
    ExtractorException(message, cause)

class NetworkExtractorException(message: String, cause: Throwable? = null) :
    ExtractorException(message, cause)

data class Track(
    val videoId: String,
    val title: String,
    val artist: String,
    val durationSec: Long = 0L,
    val webpageUrl: String = "https://www.youtube.com/watch?v=$videoId",
    val thumbnailUrl: String = "https://i.ytimg.com/vi/$videoId/hqdefault.jpg",
    val streamUrl: String? = null,
    val streamExpiresAtMs: Long = 0L,
    val userAgent: String = DEFAULT_USER_AGENT,
    val audioCodecLabel: String = "",
    val isLocal: Boolean = false,
    val localUri: String? = null,
    val isHls: Boolean = false,
) {
    val isSoundCloud: Boolean
        get() = videoId.startsWith(SOUNDCLOUD_ID_PREFIX)

    fun hasValidStream(bufferMs: Long = 5 * 60 * 1000L): Boolean {
        if (isLocal && !localUri.isNullOrBlank()) return true
        if (streamUrl.isNullOrBlank()) return false
        if (streamExpiresAtMs <= 0L) return false
        return System.currentTimeMillis() < (streamExpiresAtMs - bufferMs)
    }

    val displayDuration: String
        get() = formatDuration(durationSec)

    companion object {
        const val SOUNDCLOUD_ID_PREFIX = "sc_"
        const val DEFAULT_USER_AGENT =
            "com.google.android.apps.youtube.vr.oculus/1.60.19 " +
                "(Linux; U; Android 12L; eureka-user Build/SQ3A.220605.009.A1) gzip"
    }
}

data class PlaylistResult(
    val title: String,
    val sourceUrl: String,
    val tracks: List<Track>,
)

data class LyricsResult(
    val text: String,
    val source: String,
)

sealed interface LyricsUiState {
    data object Idle : LyricsUiState
    data object Loading : LyricsUiState
    data class Loaded(val result: LyricsResult) : LyricsUiState
    data class NotFound(val reason: String) : LyricsUiState
}

fun formatDuration(seconds: Long): String {
    if (seconds <= 0L) return "00:00"
    val hours = seconds / 3600
    val minutes = (seconds % 3600) / 60
    val secs = seconds % 60
    return if (hours > 0) {
        String.format("%d:%02d:%02d", hours, minutes, secs)
    } else {
        String.format("%02d:%02d", minutes, secs)
    }
}

fun formatDurationMs(millis: Long): String = formatDuration((millis.coerceAtLeast(0L)) / 1000L)
