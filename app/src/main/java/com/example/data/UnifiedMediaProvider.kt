package com.example.data

import android.net.Uri
import android.util.Log
import com.example.model.PlaylistResult
import com.example.model.SearchSource
import com.example.model.Track

class UnifiedMediaProvider(
    private val soundCloudExtractor: SoundCloudExtractor,
    private val youTubeExtractor: YouTubeExtractor,
) : PlaylistProvider {

    fun registerTracks(tracks: List<Track>) {
        val (scTracks, ytTracks) = tracks.partition { it.isSoundCloud }
        if (scTracks.isNotEmpty()) soundCloudExtractor.registerTracks(scTracks)
        if (ytTracks.isNotEmpty()) youTubeExtractor.registerTracks(ytTracks)
    }

    fun getRegisteredTrack(videoId: String): Track? =
        if (videoId.startsWith(Track.SOUNDCLOUD_ID_PREFIX)) {
            soundCloudExtractor.getRegisteredTrack(videoId)
        } else {
            youTubeExtractor.getRegisteredTrack(videoId)
        }

    fun invalidateStream(videoId: String) {
        if (videoId.startsWith(Track.SOUNDCLOUD_ID_PREFIX)) {
            soundCloudExtractor.invalidateStream(videoId)
        } else {
            youTubeExtractor.invalidateStream(videoId)
        }
    }

    fun clearCachedStreams() {
        soundCloudExtractor.clearCachedStreams()
        youTubeExtractor.clearCachedStreams()
    }

    suspend fun search(
        query: String,
        source: SearchSource,
        limit: Int = 18,
    ): List<Track> =
        when (source) {
            SearchSource.SOUNDCLOUD -> soundCloudExtractor.search(query, limit)
            SearchSource.YOUTUBE -> youTubeExtractor.search(query, limit)
        }

    override suspend fun search(query: String, limit: Int): List<Track> {
        return try {
            val sc = soundCloudExtractor.search(query, limit)
            if (sc.isNotEmpty()) sc else youTubeExtractor.search(query, limit)
        } catch (e: Exception) {
            Log.w(TAG, "SoundCloud search failed, falling back to YouTube Reserve: ${e.message}")
            youTubeExtractor.search(query, limit)
        }
    }

    override suspend fun extractPlaylist(url: String): PlaylistResult {
        val host = runCatching { Uri.parse(url.trim()).host.orEmpty().lowercase() }.getOrDefault("")
        return if (host.contains("soundcloud.com") || host.contains("sndcdn.com")) {
            soundCloudExtractor.extractPlaylist(url)
        } else {
            youTubeExtractor.extractPlaylist(url)
        }
    }

    override suspend fun resolveStream(
        track: Track,
        forceRefresh: Boolean,
        preferProxy: Boolean,
    ): Track {
        return if (track.isSoundCloud) {
            soundCloudExtractor.resolveStream(track, forceRefresh, preferProxy)
        } else {
            youTubeExtractor.resolveStream(track, forceRefresh, preferProxy)
        }
    }

    companion object {
        private const val TAG = "UnifiedMediaProvider"
    }
}
