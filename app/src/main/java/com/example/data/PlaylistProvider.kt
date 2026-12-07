package com.example.data

import com.example.model.PlaylistResult
import com.example.model.Track

interface PlaylistProvider {
    suspend fun search(query: String, limit: Int = 15): List<Track>
    suspend fun extractPlaylist(url: String): PlaylistResult
    suspend fun resolveStream(
        track: Track,
        forceRefresh: Boolean = false,
        preferProxy: Boolean = false,
    ): Track
}
