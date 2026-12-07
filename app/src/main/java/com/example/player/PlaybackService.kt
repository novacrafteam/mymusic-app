package com.example.player

import android.app.PendingIntent
import android.content.Intent
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import com.example.MainActivity
import com.example.di.AppGraph
import com.example.model.Track
import java.io.IOException
import kotlinx.coroutines.runBlocking

@OptIn(UnstableApi::class)
class PlaybackService : MediaSessionService() {

    private var mediaSession: MediaSession? = null
    private var retriedMediaId: String? = null
    private val proxyOverrideIds = HashSet<String>()

    override fun onCreate() {
        super.onCreate()
        AppGraph.init(this)
        val extractor = AppGraph.extractor(this)

        val httpFactory =
            DefaultHttpDataSource.Factory()
                .setAllowCrossProtocolRedirects(true)
                .setConnectTimeoutMs(15_000)
                .setReadTimeoutMs(20_000)
                .setUserAgent(Track.DEFAULT_USER_AGENT)

        val upstreamFactory = DefaultDataSource.Factory(this, httpFactory)

        val resolvingFactory =
            ResolvingDataSource.Factory(upstreamFactory) { dataSpec: DataSpec ->
                val uri = dataSpec.uri
                if (uri.scheme == SCHEME_PULSESTREAM) {
                    val videoId = uri.host ?: uri.lastPathSegment.orEmpty()
                    if (videoId.isBlank()) {
                        throw IOException("Missing videoId in stream URI")
                    }
                    val track =
                        extractor.getRegisteredTrack(videoId)
                            ?: Track(videoId = videoId, title = videoId, artist = "YouTube")
                    val useProxy = synchronized(proxyOverrideIds) { proxyOverrideIds.remove(videoId) }
                    val resolved =
                        try {
                            runBlocking {
                                extractor.resolveStream(
                                    track = track,
                                    forceRefresh = useProxy,
                                    preferProxy = useProxy,
                                )
                            }
                        } catch (e: Exception) {
                            throw IOException(e.message ?: "Failed to resolve audio stream", e)
                        }
                    val streamUrl =
                        resolved.streamUrl
                            ?: throw IOException("Resolved stream URL is empty for $videoId")

                    val headers = HashMap(dataSpec.httpRequestHeaders)
                    headers["User-Agent"] = resolved.userAgent

                    dataSpec.buildUpon()
                        .setUri(streamUrl)
                        .setHttpRequestHeaders(headers)
                        .build()
                } else {
                    dataSpec
                }
            }

        val audioAttributes =
            AudioAttributes.Builder()
                .setUsage(C.USAGE_MEDIA)
                .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                .build()

        val exoPlayer =
            ExoPlayer.Builder(this)
                .setMediaSourceFactory(DefaultMediaSourceFactory(resolvingFactory))
                .setAudioAttributes(audioAttributes, true)
                .setHandleAudioBecomingNoisy(true)
                .build()

        exoPlayer.addListener(
            object : Player.Listener {
                override fun onMediaItemTransition(
                    mediaItem: androidx.media3.common.MediaItem?,
                    reason: Int,
                ) {
                    if (mediaItem?.mediaId != retriedMediaId) {
                        retriedMediaId = null
                    }
                }

                override fun onPlayerError(error: PlaybackException) {
                    val currentId = exoPlayer.currentMediaItem?.mediaId
                    Log.w(TAG, "Playback error for $currentId: ${error.errorCodeName}", error)
                    val isHttpFailure =
                        generateSequence<Throwable>(error.cause) { it.cause }
                            .any { it is HttpDataSource.InvalidResponseCodeException }

                    // Only retry automatically if the failure happened during HTTP streaming
                    // (e.g. expired URL or 403 on googlevideo -> switch to proxy fallback)
                    if (currentId != null && isHttpFailure && retriedMediaId != currentId) {
                        retriedMediaId = currentId
                        val resumePos = exoPlayer.currentPosition.coerceAtLeast(0L)
                        extractor.invalidateStream(currentId)
                        synchronized(proxyOverrideIds) { proxyOverrideIds.add(currentId) }
                        exoPlayer.seekTo(exoPlayer.currentMediaItemIndex, resumePos)
                        exoPlayer.prepare()
                        exoPlayer.play()
                    } else if (exoPlayer.hasNextMediaItem()) {
                        retriedMediaId = null
                        exoPlayer.seekToNextMediaItem()
                        exoPlayer.prepare()
                        exoPlayer.play()
                    }
                }
            }
        )

        val launchIntent =
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
        val pendingIntent =
            PendingIntent.getActivity(
                this,
                0,
                launchIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )

        mediaSession =
            MediaSession.Builder(this, exoPlayer)
                .setSessionActivity(pendingIntent)
                .build()
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? =
        mediaSession

    override fun onTaskRemoved(rootIntent: Intent?) {
        val player = mediaSession?.player
        if (player == null || !player.playWhenReady || player.mediaItemCount == 0) {
            stopSelf()
        }
    }

    override fun onDestroy() {
        mediaSession?.run {
            player.release()
            release()
            mediaSession = null
        }
        super.onDestroy()
    }

    companion object {
        const val SCHEME_PULSESTREAM = "pulsestream"
        private const val TAG = "PlaybackService"
    }
}
