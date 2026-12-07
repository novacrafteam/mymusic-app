package com.example.ui

import android.app.Application
import android.content.ComponentName
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.example.data.CookieStatus
import com.example.di.AppGraph
import com.example.model.ExtractorException
import com.example.model.LyricsUiState
import com.example.model.PlayerStatus
import com.example.model.RepeatMode
import com.example.model.SearchSource
import com.example.model.Track
import com.example.player.PlaybackService
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.MoreExecutors
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class MusicViewModel(application: Application) : AndroidViewModel(application) {

    private val appContext = application.applicationContext
    private val cookieStore = AppGraph.cookieStore(appContext)
    private val extractor = AppGraph.extractor(appContext)
    private val localScanner = AppGraph.localScanner(appContext)
    private val lyricsExtractor = AppGraph.lyricsExtractor(appContext)

    private var controllerFuture: ListenableFuture<MediaController>? = null
    private var mediaController: MediaController? = null

    private val _searchQuery = MutableStateFlow("")
    val searchQuery: StateFlow<String> = _searchQuery.asStateFlow()

    private val _searchSource = MutableStateFlow(SearchSource.SOUNDCLOUD)
    val searchSource: StateFlow<SearchSource> = _searchSource.asStateFlow()

    private val _searchResults = MutableStateFlow<List<Track>>(emptyList())
    val searchResults: StateFlow<List<Track>> = _searchResults.asStateFlow()

    private val _isSearching = MutableStateFlow(false)
    val isSearching: StateFlow<Boolean> = _isSearching.asStateFlow()

    private val _playlistUrlInput = MutableStateFlow("")
    val playlistUrlInput: StateFlow<String> = _playlistUrlInput.asStateFlow()

    private val _isImportingPlaylist = MutableStateFlow(false)
    val isImportingPlaylist: StateFlow<Boolean> = _isImportingPlaylist.asStateFlow()

    private val _replaceQueueOnImport = MutableStateFlow(true)
    val replaceQueueOnImport: StateFlow<Boolean> = _replaceQueueOnImport.asStateFlow()

    val cookieStatus: StateFlow<CookieStatus> =
        cookieStore.statusFlow.stateIn(
            scope = viewModelScope,
            started = SharingStarted.Eagerly,
            initialValue = CookieStatus(),
        )

    private val _queue = MutableStateFlow<List<Track>>(emptyList())
    val queue: StateFlow<List<Track>> = _queue.asStateFlow()

    private val _currentIndex = MutableStateFlow(-1)
    val currentIndex: StateFlow<Int> = _currentIndex.asStateFlow()

    private val _currentTrack = MutableStateFlow<Track?>(null)
    val currentTrack: StateFlow<Track?> = _currentTrack.asStateFlow()

    private val _playerStatus = MutableStateFlow(PlayerStatus.STOPPED)
    val playerStatus: StateFlow<PlayerStatus> = _playerStatus.asStateFlow()

    private val _positionMs = MutableStateFlow(0L)
    val positionMs: StateFlow<Long> = _positionMs.asStateFlow()

    private val _durationMs = MutableStateFlow(0L)
    val durationMs: StateFlow<Long> = _durationMs.asStateFlow()

    private val _volume = MutableStateFlow(0.85f)
    val volume: StateFlow<Float> = _volume.asStateFlow()

    private val _isMuted = MutableStateFlow(false)
    val isMuted: StateFlow<Boolean> = _isMuted.asStateFlow()

    private val _shuffleEnabled = MutableStateFlow(false)
    val shuffleEnabled: StateFlow<Boolean> = _shuffleEnabled.asStateFlow()

    private val _repeatMode = MutableStateFlow(RepeatMode.OFF)
    val repeatMode: StateFlow<RepeatMode> = _repeatMode.asStateFlow()

    private val _isScanningLocal = MutableStateFlow(false)
    val isScanningLocal: StateFlow<Boolean> = _isScanningLocal.asStateFlow()

    private val _lyricsState = MutableStateFlow<LyricsUiState>(LyricsUiState.Idle)
    val lyricsState: StateFlow<LyricsUiState> = _lyricsState.asStateFlow()

    private val _statusBanner = MutableStateFlow<String?>(null)
    val statusBanner: StateFlow<String?> = _statusBanner.asStateFlow()

    private val playerListener =
        object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                syncPlayerState()
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                syncPlayerState()
            }

            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                syncQueueFromController()
                syncPlayerState()
            }

            override fun onTimelineChanged(timeline: androidx.media3.common.Timeline, reason: Int) {
                syncQueueFromController()
            }

            override fun onShuffleModeEnabledChanged(shuffleModeEnabled: Boolean) {
                _shuffleEnabled.value = shuffleModeEnabled
            }

            override fun onRepeatModeChanged(repeatMode: Int) {
                _repeatMode.value =
                    when (repeatMode) {
                        Player.REPEAT_MODE_ONE -> RepeatMode.ONE
                        Player.REPEAT_MODE_ALL -> RepeatMode.ALL
                        else -> RepeatMode.OFF
                    }
            }

            override fun onPlayerError(error: PlaybackException) {
                _playerStatus.value = PlayerStatus.ERROR
                val rootMsg =
                    generateSequence<Throwable>(error) { it.cause }
                        .lastOrNull()
                        ?.message
                        ?.takeIf { it.isNotBlank() }
                        ?: error.localizedMessage
                        ?: error.errorCodeName
                val isYouTube = _currentTrack.value?.let { !it.isSoundCloud && !it.isLocal } ?: false
                val hint =
                    if (isYouTube &&
                        (rootMsg.contains("bot", ignoreCase = true) ||
                            rootMsg.contains("Sign in", ignoreCase = true))
                    ) {
                        " — Sign in to YouTube or switch to SoundCloud."
                    } else {
                        ""
                    }
                _statusBanner.value = "$rootMsg$hint"
            }
        }

    init {
        connectToService()
        startPositionTicker()
    }

    private fun connectToService() {
        val token = SessionToken(appContext, ComponentName(appContext, PlaybackService::class.java))
        val future = MediaController.Builder(appContext, token).buildAsync()
        controllerFuture = future
        future.addListener(
            {
                val controller = runCatching { future.get() }.getOrNull() ?: return@addListener
                mediaController = controller
                controller.volume = if (_isMuted.value) 0f else _volume.value
                controller.addListener(playerListener)
                syncQueueFromController()
                syncPlayerState()
            },
            MoreExecutors.directExecutor(),
        )
    }

    private fun startPositionTicker() {
        viewModelScope.launch {
            while (isActive) {
                val controller = mediaController
                if (controller != null && controller.mediaItemCount > 0) {
                    val pos = controller.currentPosition.coerceAtLeast(0L)
                    val playerDur = controller.duration.takeIf { it > 0L }
                    val fallbackDur = (_currentTrack.value?.durationSec ?: 0L) * 1000L
                    _positionMs.value = pos
                    _durationMs.value = playerDur ?: fallbackDur
                }
                delay(500L)
            }
        }
    }

    // --- Search & Playlist Import ---

    fun updateSearchQuery(query: String) {
        _searchQuery.value = query
    }

    fun setSearchSource(source: SearchSource) {
        if (_searchSource.value == source) return
        _searchSource.value = source
        if (_searchQuery.value.isNotBlank()) {
            search()
        }
    }

    fun search(queryOverride: String? = null) {
        val q = (queryOverride ?: _searchQuery.value).trim()
        if (q.isEmpty()) return
        if (queryOverride != null) {
            _searchQuery.value = q
        }
        viewModelScope.launch {
            _isSearching.value = true
            _statusBanner.value = null
            try {
                val activeSource = _searchSource.value
                val tracks =
                    try {
                        extractor.search(q, source = activeSource, limit = 18)
                    } catch (primaryErr: ExtractorException) {
                        if (activeSource == SearchSource.SOUNDCLOUD) {
                            val ytReserve =
                                runCatching {
                                    extractor.search(q, source = SearchSource.YOUTUBE, limit = 18)
                                }.getOrNull()
                            if (!ytReserve.isNullOrEmpty()) {
                                _statusBanner.value =
                                    "SoundCloud unavailable (${primaryErr.message}); showing YouTube Reserve."
                                ytReserve
                            } else {
                                throw primaryErr
                            }
                        } else {
                            throw primaryErr
                        }
                    }
                _searchResults.value = tracks
                if (tracks.isEmpty()) {
                    _statusBanner.value = "No tracks found for \"$q\" on ${activeSource.label}."
                }
            } catch (e: ExtractorException) {
                _statusBanner.value = e.message ?: "Search failed."
            } finally {
                _isSearching.value = false
            }
        }
    }

    fun updatePlaylistUrlInput(url: String) {
        _playlistUrlInput.value = url
    }

    fun setReplaceQueueOnImport(replace: Boolean) {
        _replaceQueueOnImport.value = replace
    }

    fun importPlaylist(urlOverride: String? = null) {
        val url = (urlOverride ?: _playlistUrlInput.value).trim()
        if (url.isEmpty()) return
        viewModelScope.launch {
            _isImportingPlaylist.value = true
            _statusBanner.value = "Importing playlist…"
            try {
                val result = extractor.extractPlaylist(url)
                addTracksToQueue(
                    tracks = result.tracks,
                    replace = _replaceQueueOnImport.value,
                    autoplay = _replaceQueueOnImport.value || _queue.value.isEmpty(),
                )
                _statusBanner.value =
                    "Imported \"${result.title}\" (${result.tracks.size} tracks)"
                _playlistUrlInput.value = ""
            } catch (e: ExtractorException) {
                _statusBanner.value = e.message ?: "Playlist import failed."
            } finally {
                _isImportingPlaylist.value = false
            }
        }
    }

    fun scanLocalFolder(treeUri: Uri) {
        viewModelScope.launch {
            _isScanningLocal.value = true
            _statusBanner.value = "Scanning folder for MP3 / FLAC files…"
            try {
                val result = localScanner.scanFolder(treeUri)
                if (result.tracks.isEmpty()) {
                    _statusBanner.value =
                        "No MP3 or FLAC files found in \"${result.folderName}\"."
                } else {
                    addTracksToQueue(
                        tracks = result.tracks,
                        replace = _replaceQueueOnImport.value,
                        autoplay = _replaceQueueOnImport.value || _queue.value.isEmpty(),
                    )
                    _statusBanner.value =
                        "Loaded ${result.tracks.size} tracks from \"${result.folderName}\""
                }
            } catch (e: Exception) {
                _statusBanner.value = e.message ?: "Failed to scan local folder."
            } finally {
                _isScanningLocal.value = false
            }
        }
    }

    fun loadLyrics(forceRefresh: Boolean = false) {
        val track = _currentTrack.value ?: return
        viewModelScope.launch {
            _lyricsState.value = LyricsUiState.Loading
            val result = lyricsExtractor.getLyrics(track, forceRefresh = forceRefresh)
            // Ensure track did not change mid-flight
            if (_currentTrack.value?.videoId != track.videoId) return@launch
            _lyricsState.value =
                if (result != null) {
                    LyricsUiState.Loaded(result)
                } else {
                    LyricsUiState.NotFound(
                        "Lyrics not found for \"${track.title}\"."
                    )
                }
        }
    }

    // --- Cookies ---

    fun importCookiesFromUri(uri: Uri, displayName: String?) {
        viewModelScope.launch {
            try {
                val status = cookieStore.importFromUri(uri, displayName)
                extractor.clearCachedStreams()
                _statusBanner.value = "Cookies loaded: ${status.label}"
                retryIfError()
            } catch (e: Exception) {
                _statusBanner.value = e.message ?: "Failed to load cookies.txt"
            }
        }
    }

    fun importCookiesFromText(rawText: String) {
        viewModelScope.launch {
            try {
                val status = cookieStore.importFromRawText(rawText, "pasted_cookies")
                extractor.clearCachedStreams()
                _statusBanner.value = "Cookies loaded: ${status.label}"
                retryIfError()
            } catch (e: Exception) {
                _statusBanner.value = e.message ?: "Invalid cookies format"
            }
        }
    }

    fun importCookiesFromWebView(
        youtubeCookies: String?,
        musicCookies: String?,
        googleCookies: String?,
    ) {
        viewModelScope.launch {
            try {
                val map = buildMap {
                    if (!youtubeCookies.isNullOrBlank()) put(".youtube.com", youtubeCookies)
                    if (!musicCookies.isNullOrBlank()) put(".music.youtube.com", musicCookies)
                    if (!googleCookies.isNullOrBlank()) put(".google.com", googleCookies)
                }
                val status = cookieStore.importFromCookieHeaders(map, "YouTube Sign-In")
                extractor.clearCachedStreams()
                _statusBanner.value = "Signed in: ${status.label}"
                retryIfError()
            } catch (e: Exception) {
                _statusBanner.value = e.message ?: "No YouTube session cookies captured yet."
            }
        }
    }

    fun clearCookies() {
        viewModelScope.launch {
            cookieStore.clearCookies()
            extractor.clearCachedStreams()
            _statusBanner.value = "Cookies cleared. Switched to guest mode."
        }
    }

    private fun retryIfError() {
        val controller = mediaController ?: return
        if (_playerStatus.value == PlayerStatus.ERROR && controller.mediaItemCount > 0) {
            val idx = controller.currentMediaItemIndex.coerceIn(0, controller.mediaItemCount - 1)
            controller.seekTo(idx, 0L)
            controller.prepare()
            controller.play()
        }
    }

    // --- Queue & Playback Controls ---

    fun playTrackNow(track: Track) {
        extractor.registerTracks(listOf(track))
        val controller = mediaController ?: return
        val existingIdx = _queue.value.indexOfFirst { it.videoId == track.videoId }
        if (existingIdx >= 0) {
            playQueueIndex(existingIdx)
            return
        }
        val mediaItem = track.toMediaItem()
        val insertIdx = if (controller.mediaItemCount == 0) 0 else controller.currentMediaItemIndex + 1
        controller.addMediaItem(insertIdx, mediaItem)
        controller.seekTo(insertIdx, 0L)
        controller.prepare()
        controller.play()
        syncQueueFromController()
    }

    fun addToQueue(track: Track) {
        extractor.registerTracks(listOf(track))
        val controller = mediaController ?: return
        val wasEmpty = controller.mediaItemCount == 0
        controller.addMediaItem(track.toMediaItem())
        if (wasEmpty) {
            controller.prepare()
            controller.play()
        }
        syncQueueFromController()
        _statusBanner.value = "Added \"${track.title}\" to queue"
    }

    fun addTracksToQueue(tracks: List<Track>, replace: Boolean, autoplay: Boolean) {
        if (tracks.isEmpty()) return
        extractor.registerTracks(tracks)
        val controller = mediaController ?: return
        val items = tracks.map { it.toMediaItem() }
        if (replace) {
            controller.setMediaItems(items, 0, 0L)
        } else {
            val wasEmpty = controller.mediaItemCount == 0
            controller.addMediaItems(items)
            if (wasEmpty && autoplay) {
                controller.seekTo(0, 0L)
            }
        }
        if (autoplay) {
            controller.prepare()
            controller.play()
        }
        syncQueueFromController()
    }

    fun playQueueIndex(index: Int) {
        val controller = mediaController ?: return
        if (index !in 0 until controller.mediaItemCount) return
        controller.seekTo(index, 0L)
        controller.prepare()
        controller.play()
        syncQueueFromController()
    }

    fun removeFromQueue(index: Int) {
        val controller = mediaController ?: return
        if (index !in 0 until controller.mediaItemCount) return
        controller.removeMediaItem(index)
        syncQueueFromController()
    }

    fun clearQueue() {
        val controller = mediaController ?: return
        controller.stop()
        controller.clearMediaItems()
        _positionMs.value = 0L
        _durationMs.value = 0L
        syncQueueFromController()
        syncPlayerState()
    }

    fun togglePlayPause() {
        val controller = mediaController ?: return
        if (controller.mediaItemCount == 0) return
        if (controller.isPlaying) {
            controller.pause()
        } else {
            if (controller.playbackState == Player.STATE_IDLE ||
                controller.playbackState == Player.STATE_ENDED
            ) {
                if (controller.playbackState == Player.STATE_ENDED) {
                    controller.seekTo(0, 0L)
                }
                controller.prepare()
            }
            controller.play()
        }
    }

    fun stopPlayback() {
        val controller = mediaController ?: return
        controller.stop()
        controller.seekTo(0L)
        _positionMs.value = 0L
        syncPlayerState()
    }

    fun nextTrack() {
        val controller = mediaController ?: return
        if (controller.hasNextMediaItem()) {
            controller.seekToNextMediaItem()
            controller.prepare()
            controller.play()
        }
    }

    fun previousTrack() {
        val controller = mediaController ?: return
        if (controller.currentPosition > 4_000L) {
            controller.seekTo(0L)
            return
        }
        if (controller.hasPreviousMediaItem()) {
            controller.seekToPreviousMediaItem()
            controller.prepare()
            controller.play()
        } else {
            controller.seekTo(0L)
        }
    }

    fun seekTo(targetMs: Long) {
        val controller = mediaController ?: return
        val clamped = targetMs.coerceAtLeast(0L)
        _positionMs.value = clamped
        controller.seekTo(clamped)
    }

    fun setVolume(newVolume: Float) {
        val clamped = newVolume.coerceIn(0f, 1f)
        _volume.value = clamped
        if (clamped > 0f && _isMuted.value) {
            _isMuted.value = false
        }
        mediaController?.volume = if (_isMuted.value) 0f else clamped
    }

    fun toggleMute() {
        val nextMuted = !_isMuted.value
        _isMuted.value = nextMuted
        mediaController?.volume = if (nextMuted) 0f else _volume.value
    }

    fun toggleShuffle() {
        val controller = mediaController ?: return
        controller.shuffleModeEnabled = !controller.shuffleModeEnabled
    }

    fun cycleRepeatMode() {
        val controller = mediaController ?: return
        controller.repeatMode =
            when (controller.repeatMode) {
                Player.REPEAT_MODE_OFF -> Player.REPEAT_MODE_ALL
                Player.REPEAT_MODE_ALL -> Player.REPEAT_MODE_ONE
                else -> Player.REPEAT_MODE_OFF
            }
    }

    fun dismissBanner() {
        _statusBanner.value = null
    }

    // --- State Sync ---

    private fun syncQueueFromController() {
        val controller = mediaController ?: return
        val count = controller.mediaItemCount
        val list =
            (0 until count).map { i ->
                val item = controller.getMediaItemAt(i)
                val id = item.mediaId
                extractor.getRegisteredTrack(id)
                    ?: Track(
                        videoId = id,
                        title = item.mediaMetadata.title?.toString().orEmpty().ifBlank { id },
                        artist = item.mediaMetadata.artist?.toString().orEmpty().ifBlank { "YouTube" },
                        thumbnailUrl = item.mediaMetadata.artworkUri?.toString().orEmpty(),
                    )
            }
        _queue.value = list
        val idx = controller.currentMediaItemIndex
        val previousId = _currentTrack.value?.videoId
        val nextTrack = if (idx in list.indices) list[idx] else null
        _currentIndex.value = if (idx in list.indices) idx else -1
        _currentTrack.value = nextTrack
        if (nextTrack?.videoId != previousId) {
            _lyricsState.value = LyricsUiState.Idle
        }
    }

    private fun syncPlayerState() {
        val controller = mediaController ?: return
        if (controller.mediaItemCount == 0) {
            _playerStatus.value = PlayerStatus.STOPPED
            return
        }
        _playerStatus.value =
            when {
                controller.playerError != null -> PlayerStatus.ERROR
                controller.playbackState == Player.STATE_BUFFERING -> PlayerStatus.LOADING
                controller.isPlaying -> PlayerStatus.PLAYING
                controller.playbackState == Player.STATE_IDLE -> PlayerStatus.STOPPED
                controller.playbackState == Player.STATE_ENDED -> PlayerStatus.STOPPED
                else -> PlayerStatus.PAUSED
            }
    }

    private fun Track.toMediaItem(): MediaItem {
        val metaBuilder =
            MediaMetadata.Builder()
                .setTitle(title)
                .setArtist(artist)
        if (thumbnailUrl.isNotBlank()) {
            metaBuilder.setArtworkUri(Uri.parse(thumbnailUrl))
        }
        val uriString =
            if (isLocal && !localUri.isNullOrBlank()) localUri
            else "${PlaybackService.SCHEME_PULSESTREAM}://$videoId"
        val builder =
            MediaItem.Builder()
                .setMediaId(videoId)
                .setUri(uriString)
                .setMediaMetadata(metaBuilder.build())
        if (isHls) {
            builder.setMimeType(MimeTypes.APPLICATION_M3U8)
        }
        return builder.build()
    }

    override fun onCleared() {
        mediaController?.removeListener(playerListener)
        controllerFuture?.let { MediaController.releaseFuture(it) }
        super.onCleared()
    }
}
