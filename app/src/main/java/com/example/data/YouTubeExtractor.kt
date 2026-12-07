package com.example.data

import android.net.Uri
import android.util.Log
import com.example.model.ExtractorException
import com.example.model.NetworkExtractorException
import com.example.model.PlaylistResult
import com.example.model.Track
import com.example.model.TrackUnavailableException
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

class YouTubeExtractor(
    private val cookieStore: CookieStore,
    private val okHttpClient: OkHttpClient =
        OkHttpClient.Builder()
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .followRedirects(true)
            .build(),
) : PlaylistProvider {

    private val trackRegistry = ConcurrentHashMap<String, Track>()

    @Volatile
    private var cachedVisitorData: String? = null

    fun registerTracks(tracks: List<Track>) {
        tracks.forEach { trackRegistry[it.videoId] = it }
    }

    fun getRegisteredTrack(videoId: String): Track? = trackRegistry[videoId]

    fun invalidateStream(videoId: String) {
        trackRegistry[videoId]?.let { existing ->
            trackRegistry[videoId] = existing.copy(streamUrl = null, streamExpiresAtMs = 0L)
        }
    }

    override suspend fun search(query: String, limit: Int): List<Track> =
        withContext(Dispatchers.IO) {
            val cleanQuery = query.trim()
            if (cleanQuery.isEmpty()) return@withContext emptyList()
            cookieStore.ensureLoaded()

            val ytMusicTracks =
                runCatching { searchYtMusic(cleanQuery, limit) }.getOrElse { emptyList() }
            if (ytMusicTracks.isNotEmpty()) {
                registerTracks(ytMusicTracks)
                return@withContext ytMusicTracks.take(limit)
            }

            val ytWebTracks =
                runCatching { searchYtWeb(cleanQuery, limit) }.getOrElse { emptyList() }
            if (ytWebTracks.isNotEmpty()) {
                registerTracks(ytWebTracks)
                return@withContext ytWebTracks.take(limit)
            }

            val invidiousTracks =
                runCatching { searchInvidious(cleanQuery, limit) }.getOrElse { emptyList() }
            if (invidiousTracks.isNotEmpty()) {
                registerTracks(invidiousTracks)
                return@withContext invidiousTracks.take(limit)
            }

            val pipedTracks = searchPiped(cleanQuery, limit)
            registerTracks(pipedTracks)
            pipedTracks.take(limit)
        }

    override suspend fun extractPlaylist(url: String): PlaylistResult =
        withContext(Dispatchers.IO) {
            val cleanUrl = url.trim()
            if (!cleanUrl.startsWith("http://") && !cleanUrl.startsWith("https://")) {
                throw ExtractorException("Invalid URL. Provide an http:// or https:// link.")
            }
            cookieStore.ensureLoaded()

            val uri = Uri.parse(cleanUrl)
            val listId = uri.getQueryParameter("list")
            if (!listId.isNullOrBlank()) {
                val result =
                    runCatching { browsePlaylist(listId, cleanUrl) }
                        .recoverCatching { browseYtMusicPlaylist(listId, cleanUrl) }
                        .recoverCatching { fetchInvidiousPlaylist(listId, cleanUrl) }
                        .recoverCatching { fetchPipedPlaylist(listId, cleanUrl) }
                        .getOrElse { err ->
                            if (err is ExtractorException) throw err
                            throw ExtractorException(
                                err.message ?: "Failed to import playlist.",
                                err,
                            )
                        }
                if (result.tracks.isEmpty()) {
                    throw TrackUnavailableException(
                        "Playlist is empty or private. Import cookies.txt for private playlists."
                    )
                }
                registerTracks(result.tracks)
                return@withContext result
            }

            val videoId = extractVideoId(uri)
                ?: throw ExtractorException("Could not find playlist (list=) or video ID in URL.")
            val singleTrack = resolveStream(Track(videoId = videoId, title = "Loading…", artist = "YouTube"))
            registerTracks(listOf(singleTrack))
            PlaylistResult(
                title = singleTrack.title,
                sourceUrl = cleanUrl,
                tracks = listOf(singleTrack),
            )
        }

    override suspend fun resolveStream(
        track: Track,
        forceRefresh: Boolean,
        preferProxy: Boolean,
    ): Track =
        withContext(Dispatchers.IO) {
            val cached = trackRegistry[track.videoId] ?: track
            if (!forceRefresh && !preferProxy && cached.hasValidStream()) {
                return@withContext cached
            }
            cookieStore.ensureLoaded()
            ensureVisitorData()

            val errors = mutableListOf<String>()

            if (!preferProxy) {
                val clients = buildList {
                    add(PlayerClientConfig.ANDROID_VR)
                    add(PlayerClientConfig.ANDROID_TESTSUITE)
                    add(PlayerClientConfig.TVHTML5_EMBED)
                    add(PlayerClientConfig.IOS)
                    add(PlayerClientConfig.ANDROID)
                    if (!cookieStore.buildCookieHeader("www.youtube.com").isNullOrBlank()) {
                        add(PlayerClientConfig.WEB)
                    }
                }

                for (client in clients) {
                    try {
                        val resolved = fetchPlayerWithClient(cached, client)
                        if (resolved != null && !resolved.streamUrl.isNullOrBlank()) {
                            trackRegistry[resolved.videoId] = resolved
                            return@withContext resolved
                        }
                    } catch (e: Exception) {
                        Log.w(TAG, "Client ${client.clientName} failed for ${cached.videoId}: ${e.message}")
                        errors += "${client.clientName}: ${e.message}"
                    }
                }
            }

            // Fallback 1: Invidious public instances (supports local=true stream proxy!)
            for (instance in INVIDIOUS_INSTANCES) {
                try {
                    val resolved = fetchInvidiousStream(cached, instance, forceProxy = preferProxy)
                    if (resolved != null && !resolved.streamUrl.isNullOrBlank()) {
                        trackRegistry[resolved.videoId] = resolved
                        return@withContext resolved
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Invidious $instance failed for ${cached.videoId}: ${e.message}")
                    errors += "Invidious: ${e.message}"
                }
            }

            // Fallback 2: Piped public instances
            for (instance in PIPED_INSTANCES) {
                try {
                    val resolved = fetchPipedStream(cached, instance)
                    if (resolved != null && !resolved.streamUrl.isNullOrBlank()) {
                        trackRegistry[resolved.videoId] = resolved
                        return@withContext resolved
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Piped $instance failed for ${cached.videoId}: ${e.message}")
                    errors += "Piped: ${e.message}"
                }
            }

            val summary = errors.firstOrNull().orEmpty()
            throw TrackUnavailableException(
                "Stream unavailable for \"${cached.title}\". $summary"
            )
        }

    // --- Visitor Data ---

    private fun ensureVisitorData() {
        if (!cachedVisitorData.isNullOrBlank()) return
        runCatching {
            val body = JSONObject().put("context", webContext())
            val json =
                postJson(
                    url = "https://www.youtube.com/youtubei/v1/visitor_id?prettyPrint=false",
                    body = body,
                    origin = "https://www.youtube.com",
                    userAgent = WEB_USER_AGENT,
                    includeCookies = false,
                )
            captureVisitorData(json)
        }
    }

    private fun captureVisitorData(json: JSONObject) {
        val vd =
            json.optJSONObject("responseContext")?.optString("visitorData")?.takeIf { it.isNotBlank() }
        if (vd != null) {
            cachedVisitorData = vd
        }
    }

    // --- Search Implementations ---

    private fun searchYtMusic(query: String, limit: Int): List<Track> {
        val body =
            JSONObject().apply {
                put("context", webRemixContext())
                put("query", query)
                put("params", "EgWKAQIIAWoMEAMQBBAJEAoQBRAV")
            }
        val json = postJson(
            url = "https://music.youtube.com/youtubei/v1/search?prettyPrint=false",
            body = body,
            origin = "https://music.youtube.com",
            userAgent = WEB_USER_AGENT,
            includeCookies = true,
        )
        captureVisitorData(json)
        val tracks = mutableListOf<Track>()
        collectMusicItems(json, tracks, limit)
        if (tracks.isEmpty()) {
            body.remove("params")
            val broadJson = postJson(
                url = "https://music.youtube.com/youtubei/v1/search?prettyPrint=false",
                body = body,
                origin = "https://music.youtube.com",
                userAgent = WEB_USER_AGENT,
                includeCookies = true,
            )
            captureVisitorData(broadJson)
            collectMusicItems(broadJson, tracks, limit)
        }
        return tracks.distinctBy { it.videoId }
    }

    private fun searchYtWeb(query: String, limit: Int): List<Track> {
        val body =
            JSONObject().apply {
                put("context", webContext())
                put("query", query)
            }
        val json = postJson(
            url = "https://www.youtube.com/youtubei/v1/search?prettyPrint=false",
            body = body,
            origin = "https://www.youtube.com",
            userAgent = WEB_USER_AGENT,
            includeCookies = true,
        )
        captureVisitorData(json)
        val tracks = mutableListOf<Track>()
        collectWebVideoItems(json, tracks, limit)
        return tracks.distinctBy { it.videoId }
    }

    private fun searchInvidious(query: String, limit: Int): List<Track> {
        val encoded = URLEncoder.encode(query, "UTF-8")
        for (base in INVIDIOUS_INSTANCES) {
            val arr = runCatching { getJsonArray("$base/api/v1/search?q=$encoded&type=video") }
                .getOrNull() ?: continue
            val tracks = mutableListOf<Track>()
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                val videoId = item.optString("videoId")
                val title = item.optString("title")
                if (videoId.isBlank() || title.isBlank()) continue
                val artist = item.optString("author").ifBlank { "YouTube" }
                val duration = item.optLong("lengthSeconds", 0L).coerceAtLeast(0L)
                val thumb =
                    bestThumbnailUrl(item.optJSONArray("videoThumbnails"))
                        ?: "https://i.ytimg.com/vi/$videoId/hqdefault.jpg"
                tracks += Track(
                    videoId = videoId,
                    title = title,
                    artist = artist,
                    durationSec = duration,
                    thumbnailUrl = thumb,
                )
                if (tracks.size >= limit) break
            }
            if (tracks.isNotEmpty()) return tracks
        }
        return emptyList()
    }

    private fun searchPiped(query: String, limit: Int): List<Track> {
        val encoded = URLEncoder.encode(query, "UTF-8")
        var lastError: Throwable? = null
        for (base in PIPED_INSTANCES) {
            try {
                val json = getJson("$base/search?q=$encoded&filter=music_songs")
                val items = json.optJSONArray("items") ?: continue
                val tracks = mutableListOf<Track>()
                for (i in 0 until items.length()) {
                    val item = items.optJSONObject(i) ?: continue
                    val rawUrl = item.optString("url")
                    val videoId = rawUrl.substringAfter("v=", "").substringBefore("&")
                        .ifBlank { rawUrl.substringAfterLast("/") }
                    if (videoId.isBlank()) continue
                    val title = item.optString("title").ifBlank { continue }
                    val artist = item.optString("uploaderName").ifBlank { "YouTube" }
                    val duration = item.optLong("duration", 0L).coerceAtLeast(0L)
                    val thumb = item.optString("thumbnail")
                        .ifBlank { "https://i.ytimg.com/vi/$videoId/hqdefault.jpg" }
                    tracks += Track(
                        videoId = videoId,
                        title = title,
                        artist = artist,
                        durationSec = duration,
                        thumbnailUrl = thumb,
                    )
                    if (tracks.size >= limit) break
                }
                if (tracks.isNotEmpty()) return tracks
            } catch (e: Exception) {
                lastError = e
            }
        }
        if (lastError is NetworkExtractorException) throw lastError
        throw NetworkExtractorException(
            "Unable to search tracks. Check internet connection.",
            lastError,
        )
    }

    // --- Playlist Implementations ---

    private fun browsePlaylist(listId: String, sourceUrl: String): PlaylistResult {
        val browseId = if (listId.startsWith("VL")) listId else "VL$listId"
        val body =
            JSONObject().apply {
                put("context", webContext())
                put("browseId", browseId)
            }
        val firstPage = postJson(
            url = "https://www.youtube.com/youtubei/v1/browse?prettyPrint=false",
            body = body,
            origin = "https://www.youtube.com",
            userAgent = WEB_USER_AGENT,
            includeCookies = true,
        )
        captureVisitorData(firstPage)

        val tracks = mutableListOf<Track>()
        collectPlaylistVideoRenderers(firstPage, tracks, 300)
        collectMusicItems(firstPage, tracks, 300)

        var continuation = findContinuationToken(firstPage)
        var page = 0
        while (!continuation.isNullOrBlank() && page < 2 && tracks.size < 300) {
            page++
            val contBody =
                JSONObject().apply {
                    put("context", webContext())
                    put("continuation", continuation)
                }
            val nextPage =
                runCatching {
                    postJson(
                        url = "https://www.youtube.com/youtubei/v1/browse?prettyPrint=false",
                        body = contBody,
                        origin = "https://www.youtube.com",
                        userAgent = WEB_USER_AGENT,
                        includeCookies = true,
                    )
                }.getOrNull() ?: break
            collectPlaylistVideoRenderers(nextPage, tracks, 300)
            collectMusicItems(nextPage, tracks, 300)
            continuation = findContinuationToken(nextPage)
        }

        val title = extractPlaylistTitle(firstPage).ifBlank { "YouTube Playlist" }
        return PlaylistResult(
            title = title,
            sourceUrl = sourceUrl,
            tracks = tracks.distinctBy { it.videoId },
        )
    }

    private fun browseYtMusicPlaylist(listId: String, sourceUrl: String): PlaylistResult {
        val browseId = if (listId.startsWith("VL")) listId else "VL$listId"
        val body =
            JSONObject().apply {
                put("context", webRemixContext())
                put("browseId", browseId)
            }
        val json = postJson(
            url = "https://music.youtube.com/youtubei/v1/browse?prettyPrint=false",
            body = body,
            origin = "https://music.youtube.com",
            userAgent = WEB_USER_AGENT,
            includeCookies = true,
        )
        captureVisitorData(json)
        val tracks = mutableListOf<Track>()
        collectMusicItems(json, tracks, 300)
        val title = extractPlaylistTitle(json).ifBlank { "YT Music Playlist" }
        return PlaylistResult(
            title = title,
            sourceUrl = sourceUrl,
            tracks = tracks.distinctBy { it.videoId },
        )
    }

    private fun fetchInvidiousPlaylist(listId: String, sourceUrl: String): PlaylistResult {
        for (base in INVIDIOUS_INSTANCES) {
            val json = runCatching { getJson("$base/api/v1/playlists/$listId") }.getOrNull() ?: continue
            val videos = json.optJSONArray("videos") ?: continue
            val tracks = mutableListOf<Track>()
            for (i in 0 until videos.length()) {
                val item = videos.optJSONObject(i) ?: continue
                val videoId = item.optString("videoId")
                val title = item.optString("title")
                if (videoId.isBlank() || title.isBlank()) continue
                val artist = item.optString("author").ifBlank { "YouTube" }
                val duration = item.optLong("lengthSeconds", 0L).coerceAtLeast(0L)
                val thumb =
                    bestThumbnailUrl(item.optJSONArray("videoThumbnails"))
                        ?: "https://i.ytimg.com/vi/$videoId/hqdefault.jpg"
                tracks += Track(
                    videoId = videoId,
                    title = title,
                    artist = artist,
                    durationSec = duration,
                    thumbnailUrl = thumb,
                )
            }
            if (tracks.isNotEmpty()) {
                return PlaylistResult(
                    title = json.optString("title").ifBlank { "Imported Playlist" },
                    sourceUrl = sourceUrl,
                    tracks = tracks,
                )
            }
        }
        throw TrackUnavailableException("Playlist unavailable on Invidious.")
    }

    private fun fetchPipedPlaylist(listId: String, sourceUrl: String): PlaylistResult {
        for (base in PIPED_INSTANCES) {
            val json = runCatching { getJson("$base/playlists/$listId") }.getOrNull() ?: continue
            val items = json.optJSONArray("relatedStreams") ?: continue
            val tracks = mutableListOf<Track>()
            for (i in 0 until items.length()) {
                val item = items.optJSONObject(i) ?: continue
                val rawUrl = item.optString("url")
                val videoId = rawUrl.substringAfter("v=", "").substringBefore("&")
                if (videoId.isBlank()) continue
                val title = item.optString("title").ifBlank { continue }
                val artist = item.optString("uploaderName").ifBlank { "YouTube" }
                val duration = item.optLong("duration", 0L).coerceAtLeast(0L)
                val thumb = item.optString("thumbnail")
                    .ifBlank { "https://i.ytimg.com/vi/$videoId/hqdefault.jpg" }
                tracks += Track(
                    videoId = videoId,
                    title = title,
                    artist = artist,
                    durationSec = duration,
                    thumbnailUrl = thumb,
                )
            }
            if (tracks.isNotEmpty()) {
                return PlaylistResult(
                    title = json.optString("name").ifBlank { "Imported Playlist" },
                    sourceUrl = sourceUrl,
                    tracks = tracks,
                )
            }
        }
        throw TrackUnavailableException("Unable to load playlist from YouTube or fallback mirrors.")
    }

    // --- Stream Player Implementations ---

    private fun fetchPlayerWithClient(track: Track, client: PlayerClientConfig): Track? {
        val clientObj =
            JSONObject().apply {
                put("clientName", client.clientName)
                put("clientVersion", client.clientVersion)
                put("hl", "en")
                put("gl", "US")
                cachedVisitorData?.let { put("visitorData", it) }
                client.deviceMake?.let { put("deviceMake", it) }
                client.deviceModel?.let { put("deviceModel", it) }
                client.osName?.let { put("osName", it) }
                client.osVersion?.let { put("osVersion", it) }
                client.androidSdkVersion?.let { put("androidSdkVersion", it) }
            }

        val contextObj = JSONObject().put("client", clientObj)
        if (client.embedUrl != null) {
            contextObj.put("thirdParty", JSONObject().put("embedUrl", client.embedUrl))
        }

        val body =
            JSONObject().apply {
                put("videoId", track.videoId)
                put("contentCheckOk", true)
                put("racyCheckOk", true)
                put("context", contextObj)
            }

        val json = postJson(
            url = "https://www.youtube.com/youtubei/v1/player?prettyPrint=false",
            body = body,
            origin = "https://www.youtube.com",
            userAgent = client.userAgent,
            includeCookies = client.useCookies,
            clientNameHeader = client.clientIdHeader,
            clientVersionHeader = client.clientVersion,
            visitorDataHeader = cachedVisitorData,
        )

        val playability = json.optJSONObject("playabilityStatus")
        val status = playability?.optString("status").orEmpty()
        if (status.isNotEmpty() && status != "OK") {
            val reason = playability?.optString("reason").orEmpty()
            if (status in listOf("UNPLAYABLE", "ERROR", "LOGIN_REQUIRED")) {
                throw TrackUnavailableException(reason.ifBlank { status })
            }
        }

        val streamingData = json.optJSONObject("streamingData") ?: return null
        val chosen = pickBestAudioFormat(streamingData)
        val streamUrl = chosen?.first ?: streamingData.optString("hlsManifestUrl").takeIf { it.isNotBlank() }
            ?: return null

        val details = json.optJSONObject("videoDetails")
        val title = details?.optString("title").orEmpty().ifBlank { track.title }
        val artist = details?.optString("author").orEmpty().ifBlank { track.artist }
        val duration = details?.optString("lengthSeconds")?.toLongOrNull() ?: track.durationSec
        val thumbs = details?.optJSONObject("thumbnail")?.optJSONArray("thumbnails")
        val bestThumb = bestThumbnailUrl(thumbs) ?: track.thumbnailUrl
        val expiresAt = parseExpireMillis(streamUrl)

        return track.copy(
            title = title,
            artist = artist,
            durationSec = duration,
            thumbnailUrl = bestThumb,
            streamUrl = streamUrl,
            streamExpiresAtMs = expiresAt,
            userAgent = client.userAgent,
            audioCodecLabel = chosen?.second ?: "HLS",
        )
    }

    private fun fetchInvidiousStream(
        track: Track,
        baseUrl: String,
        forceProxy: Boolean,
    ): Track? {
        val json = getJson("$baseUrl/api/v1/videos/${track.videoId}")
        val adaptive = json.optJSONArray("adaptiveFormats") ?: return null
        var bestItag = ""
        var bestDirectUrl: String? = null
        var bestScore = -1L
        var bestLabel = ""

        for (i in 0 until adaptive.length()) {
            val fmt = adaptive.optJSONObject(i) ?: continue
            val type = fmt.optString("type").lowercase()
            if (!type.startsWith("audio/")) continue
            val itag = fmt.optString("itag")
            val rawUrl = fmt.optString("url")
            if (itag.isBlank() && rawUrl.isBlank()) continue
            val bitrate = fmt.optString("bitrate").toLongOrNull() ?: fmt.optLong("bitrate", 0L)
            val codecTier =
                when {
                    type.contains("opus") || type.contains("webm") -> 3_000_000L
                    type.contains("mp4a") || type.contains("mp4") -> 2_000_000L
                    else -> 1_000_000L
                }
            val score = codecTier + bitrate
            if (score > bestScore) {
                bestScore = score
                bestItag = itag
                bestDirectUrl =
                    when {
                        rawUrl.startsWith("http") -> rawUrl
                        rawUrl.startsWith("/") -> "$baseUrl$rawUrl"
                        else -> null
                    }
                val kbps = if (bitrate > 0) "${bitrate / 1000} kbps" else ""
                val codec = if (type.contains("opus")) "OPUS" else if (type.contains("mp4a")) "AAC" else "AUDIO"
                bestLabel = "$codec $kbps".trim()
            }
        }

        val proxyUrl =
            if (bestItag.isNotBlank()) {
                "$baseUrl/latest_version?id=${track.videoId}&itag=$bestItag&local=true"
            } else {
                null
            }
        val finalUrl =
            if (forceProxy) (proxyUrl ?: bestDirectUrl)
            else (bestDirectUrl ?: proxyUrl)
        if (finalUrl.isNullOrBlank()) return null

        val thumbs = json.optJSONArray("videoThumbnails")
        return track.copy(
            title = json.optString("title").ifBlank { track.title },
            artist = json.optString("author").ifBlank { track.artist },
            durationSec = json.optLong("lengthSeconds", track.durationSec).coerceAtLeast(0L),
            thumbnailUrl = bestThumbnailUrl(thumbs) ?: track.thumbnailUrl,
            streamUrl = finalUrl,
            streamExpiresAtMs = parseExpireMillis(finalUrl),
            userAgent = WEB_USER_AGENT,
            audioCodecLabel = if (forceProxy) "$bestLabel · Proxy" else bestLabel,
        )
    }

    private fun fetchPipedStream(track: Track, baseUrl: String): Track? {
        val json = getJson("$baseUrl/streams/${track.videoId}")
        val audioStreams = json.optJSONArray("audioStreams") ?: return null
        var bestUrl: String? = null
        var bestScore = -1L
        var bestLabel = ""

        for (i in 0 until audioStreams.length()) {
            val s = audioStreams.optJSONObject(i) ?: continue
            val url = s.optString("url")
            if (url.isBlank()) continue
            val mime = s.optString("mimeType").lowercase()
            val codec = s.optString("codec").lowercase()
            val bitrate = s.optLong("bitrate", 0L)
            val codecTier =
                when {
                    mime.contains("webm") || codec.contains("opus") -> 3_000_000L
                    mime.contains("mp4") || codec.contains("mp4a") -> 2_000_000L
                    else -> 1_000_000L
                }
            val score = codecTier + bitrate
            if (score > bestScore) {
                bestScore = score
                bestUrl = url
                bestLabel = if (codec.isNotBlank()) codec.uppercase() else mime
            }
        }
        val finalUrl = bestUrl ?: return null
        return track.copy(
            title = json.optString("title").ifBlank { track.title },
            artist = json.optString("uploader").ifBlank { track.artist },
            durationSec = json.optLong("duration", track.durationSec).coerceAtLeast(0L),
            thumbnailUrl = json.optString("thumbnailUrl").ifBlank { track.thumbnailUrl },
            streamUrl = finalUrl,
            streamExpiresAtMs = parseExpireMillis(finalUrl),
            userAgent = WEB_USER_AGENT,
            audioCodecLabel = bestLabel,
        )
    }

    private fun pickBestAudioFormat(streamingData: JSONObject): Pair<String, String>? {
        val adaptive = streamingData.optJSONArray("adaptiveFormats") ?: JSONArray()
        var bestUrl: String? = null
        var bestScore = -1L
        var bestLabel = ""

        for (i in 0 until adaptive.length()) {
            val fmt = adaptive.optJSONObject(i) ?: continue
            val mime = fmt.optString("mimeType").lowercase()
            if (!mime.startsWith("audio/")) continue
            val url = fmt.optString("url")
            if (url.isBlank()) continue
            val bitrate = fmt.optLong("bitrate", 0L)
            val codecTier =
                when {
                    mime.contains("opus") || mime.contains("webm") -> 3_000_000L
                    mime.contains("mp4a") || mime.contains("audio/mp4") -> 2_000_000L
                    else -> 1_000_000L
                }
            val score = codecTier + bitrate
            if (score > bestScore) {
                bestScore = score
                bestUrl = url
                val kbps = if (bitrate > 0) "${bitrate / 1000} kbps" else ""
                val codec = if (mime.contains("opus")) "OPUS" else if (mime.contains("mp4a")) "AAC" else "AUDIO"
                bestLabel = "$codec $kbps".trim()
            }
        }
        if (bestUrl != null) return bestUrl to bestLabel

        val formats = streamingData.optJSONArray("formats") ?: return null
        for (i in 0 until formats.length()) {
            val fmt = formats.optJSONObject(i) ?: continue
            val url = fmt.optString("url")
            if (url.isNotBlank()) return url to "MP4"
        }
        return null
    }

    // --- JSON Recursive Collectors ---

    private fun collectMusicItems(node: Any?, out: MutableList<Track>, limit: Int) {
        if (out.size >= limit || node == null) return
        when (node) {
            is JSONObject -> {
                val renderer = node.optJSONObject("musicResponsiveListItemRenderer")
                if (renderer != null) {
                    parseMusicResponsiveItem(renderer)?.let { out += it }
                    if (out.size >= limit) return
                }
                val keys = node.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    if (key != "musicResponsiveListItemRenderer") {
                        collectMusicItems(node.opt(key), out, limit)
                    }
                }
            }
            is JSONArray -> {
                for (i in 0 until node.length()) {
                    collectMusicItems(node.opt(i), out, limit)
                    if (out.size >= limit) return
                }
            }
        }
    }

    private fun parseMusicResponsiveItem(renderer: JSONObject): Track? {
        val videoId =
            renderer.optJSONObject("playlistItemData")?.optString("videoId").orEmpty()
                .ifBlank {
                    renderer.optJSONObject("overlay")
                        ?.optJSONObject("musicItemThumbnailOverlayRenderer")
                        ?.optJSONObject("content")
                        ?.optJSONObject("musicPlayButtonRenderer")
                        ?.optJSONObject("playNavigationEndpoint")
                        ?.optJSONObject("watchEndpoint")
                        ?.optString("videoId")
                        .orEmpty()
                }
                .ifBlank {
                    renderer.optJSONObject("navigationEndpoint")
                        ?.optJSONObject("watchEndpoint")
                        ?.optString("videoId")
                        .orEmpty()
                }

        if (videoId.isBlank()) return null

        val flexCols = renderer.optJSONArray("flexColumns") ?: return null
        val title = extractColumnText(flexCols.optJSONObject(0)).ifBlank { return null }
        val subtitleParts = extractColumnRuns(flexCols.optJSONObject(1))

        var durationSec = 0L
        val artistTokens = mutableListOf<String>()
        for (part in subtitleParts) {
            val cleaned = part.trim()
            if (cleaned.isEmpty() || cleaned == "•" || cleaned == "Song" || cleaned == "Video") {
                continue
            }
            val parsedDuration = parseDurationText(cleaned)
            if (parsedDuration != null) {
                durationSec = parsedDuration
            } else {
                artistTokens += cleaned
            }
        }
        val artist = artistTokens.firstOrNull()?.takeIf { it.isNotBlank() } ?: "YouTube Music"

        val thumbs =
            renderer.optJSONObject("thumbnail")
                ?.optJSONObject("musicThumbnailRenderer")
                ?.optJSONObject("thumbnail")
                ?.optJSONArray("thumbnails")
        val thumb = bestThumbnailUrl(thumbs) ?: "https://i.ytimg.com/vi/$videoId/hqdefault.jpg"

        return Track(
            videoId = videoId,
            title = title,
            artist = artist,
            durationSec = durationSec,
            thumbnailUrl = thumb,
        )
    }

    private fun collectWebVideoItems(node: Any?, out: MutableList<Track>, limit: Int) {
        if (out.size >= limit || node == null) return
        when (node) {
            is JSONObject -> {
                val renderer = node.optJSONObject("videoRenderer")
                if (renderer != null) {
                    parseWebVideoRenderer(renderer)?.let { out += it }
                    if (out.size >= limit) return
                }
                val keys = node.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    if (key != "videoRenderer") {
                        collectWebVideoItems(node.opt(key), out, limit)
                    }
                }
            }
            is JSONArray -> {
                for (i in 0 until node.length()) {
                    collectWebVideoItems(node.opt(i), out, limit)
                    if (out.size >= limit) return
                }
            }
        }
    }

    private fun parseWebVideoRenderer(renderer: JSONObject): Track? {
        val videoId = renderer.optString("videoId")
        if (videoId.isBlank()) return null
        val title = extractTextObject(renderer.optJSONObject("title")).ifBlank { return null }
        val artist =
            extractTextObject(renderer.optJSONObject("ownerText"))
                .ifBlank { extractTextObject(renderer.optJSONObject("shortBylineText")) }
                .ifBlank { "YouTube" }
        val durationText = extractTextObject(renderer.optJSONObject("lengthText"))
        val durationSec = parseDurationText(durationText) ?: 0L
        val thumbs = renderer.optJSONObject("thumbnail")?.optJSONArray("thumbnails")
        val thumb = bestThumbnailUrl(thumbs) ?: "https://i.ytimg.com/vi/$videoId/hqdefault.jpg"
        return Track(
            videoId = videoId,
            title = title,
            artist = artist,
            durationSec = durationSec,
            thumbnailUrl = thumb,
        )
    }

    private fun collectPlaylistVideoRenderers(node: Any?, out: MutableList<Track>, limit: Int) {
        if (out.size >= limit || node == null) return
        when (node) {
            is JSONObject -> {
                val renderer = node.optJSONObject("playlistVideoRenderer")
                if (renderer != null) {
                    parsePlaylistVideoRenderer(renderer)?.let { out += it }
                    if (out.size >= limit) return
                }
                val keys = node.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    if (key != "playlistVideoRenderer") {
                        collectPlaylistVideoRenderers(node.opt(key), out, limit)
                    }
                }
            }
            is JSONArray -> {
                for (i in 0 until node.length()) {
                    collectPlaylistVideoRenderers(node.opt(i), out, limit)
                    if (out.size >= limit) return
                }
            }
        }
    }

    private fun parsePlaylistVideoRenderer(renderer: JSONObject): Track? {
        val videoId = renderer.optString("videoId")
        if (videoId.isBlank()) return null
        val title = extractTextObject(renderer.optJSONObject("title"))
        if (title.isBlank() || title == "[Deleted video]" || title == "[Private video]") return null
        val artist =
            extractTextObject(renderer.optJSONObject("shortBylineText"))
                .ifBlank { "YouTube" }
        val durationSec =
            renderer.optString("lengthSeconds").toLongOrNull()
                ?: parseDurationText(extractTextObject(renderer.optJSONObject("lengthText")))
                ?: 0L
        val thumbs = renderer.optJSONObject("thumbnail")?.optJSONArray("thumbnails")
        val thumb = bestThumbnailUrl(thumbs) ?: "https://i.ytimg.com/vi/$videoId/hqdefault.jpg"
        return Track(
            videoId = videoId,
            title = title,
            artist = artist,
            durationSec = durationSec,
            thumbnailUrl = thumb,
        )
    }

    private fun extractPlaylistTitle(root: JSONObject): String {
        val header = root.optJSONObject("header")
        val fromPlaylistHeader =
            extractTextObject(
                header?.optJSONObject("playlistHeaderRenderer")?.optJSONObject("title")
            )
        if (fromPlaylistHeader.isNotBlank()) return fromPlaylistHeader

        val fromMusicHeader =
            extractTextObject(
                header?.optJSONObject("musicDetailHeaderRenderer")?.optJSONObject("title")
            )
        if (fromMusicHeader.isNotBlank()) return fromMusicHeader

        return root.optJSONObject("metadata")
            ?.optJSONObject("playlistMetadataRenderer")
            ?.optString("title")
            .orEmpty()
    }

    private fun findContinuationToken(node: Any?): String? {
        when (node) {
            is JSONObject -> {
                val token =
                    node.optJSONObject("continuationItemRenderer")
                        ?.optJSONObject("continuationEndpoint")
                        ?.optJSONObject("continuationCommand")
                        ?.optString("token")
                if (!token.isNullOrBlank()) return token
                val keys = node.keys()
                while (keys.hasNext()) {
                    val found = findContinuationToken(node.opt(keys.next()))
                    if (!found.isNullOrBlank()) return found
                }
            }
            is JSONArray -> {
                for (i in 0 until node.length()) {
                    val found = findContinuationToken(node.opt(i))
                    if (!found.isNullOrBlank()) return found
                }
            }
        }
        return null
    }

    // --- HTTP & Parsing Helpers ---

    private fun postJson(
        url: String,
        body: JSONObject,
        origin: String,
        userAgent: String,
        includeCookies: Boolean,
        clientNameHeader: String? = null,
        clientVersionHeader: String? = null,
        visitorDataHeader: String? = null,
    ): JSONObject {
        val reqBuilder =
            Request.Builder()
                .url(url)
                .post(body.toString().toRequestBody(JSON_MEDIA_TYPE))
                .header("Content-Type", "application/json")
                .header("User-Agent", userAgent)
                .header("Origin", origin)
                .header("Referer", "$origin/")
                .header("X-Origin", origin)

        if (clientNameHeader != null) {
            reqBuilder.header("X-YouTube-Client-Name", clientNameHeader)
        }
        if (clientVersionHeader != null) {
            reqBuilder.header("X-YouTube-Client-Version", clientVersionHeader)
        }
        if (!visitorDataHeader.isNullOrBlank()) {
            reqBuilder.header("X-Goog-Visitor-Id", visitorDataHeader)
        }
        if (includeCookies) {
            val host = Uri.parse(url).host.orEmpty()
            cookieStore.buildCookieHeader(host)?.let { cookieHeader ->
                reqBuilder.header("Cookie", cookieHeader)
                cookieStore.buildSapisidHash(origin)?.let { auth ->
                    reqBuilder.header("Authorization", auth)
                }
            }
        }

        return JSONObject(executeRawRequest(reqBuilder.build()))
    }

    private fun getJson(url: String): JSONObject =
        JSONObject(
            executeRawRequest(
                Request.Builder().url(url).get().header("User-Agent", WEB_USER_AGENT).build()
            )
        )

    private fun getJsonArray(url: String): JSONArray =
        JSONArray(
            executeRawRequest(
                Request.Builder().url(url).get().header("User-Agent", WEB_USER_AGENT).build()
            )
        )

    private fun executeRawRequest(request: Request): String {
        try {
            okHttpClient.newCall(request).execute().use { response ->
                val raw = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    throw ExtractorException("HTTP ${response.code}: ${response.message}")
                }
                if (raw.isBlank()) {
                    throw ExtractorException("Empty response from server.")
                }
                return raw
            }
        } catch (e: SocketTimeoutException) {
            throw NetworkExtractorException("Connection timed out.", e)
        } catch (e: IOException) {
            throw NetworkExtractorException("Network error: ${e.message}", e)
        }
    }

    private fun extractVideoId(uri: Uri): String? {
        uri.getQueryParameter("v")?.takeIf { it.isNotBlank() }?.let { return it }
        val host = uri.host.orEmpty()
        val segments = uri.pathSegments
        if (host.contains("youtu.be") && segments.isNotEmpty()) {
            return segments.firstOrNull()?.takeIf { it.isNotBlank() }
        }
        if (segments.size >= 2 && (segments[0] == "shorts" || segments[0] == "embed")) {
            return segments[1].takeIf { it.isNotBlank() }
        }
        return null
    }

    private fun extractColumnText(colObj: JSONObject?): String =
        extractColumnRuns(colObj).joinToString("")

    private fun extractColumnRuns(colObj: JSONObject?): List<String> {
        val textObj =
            colObj?.optJSONObject("musicResponsiveListItemFlexColumnRenderer")
                ?.optJSONObject("text")
        return extractRunsList(textObj)
    }

    private fun extractTextObject(obj: JSONObject?): String {
        if (obj == null) return ""
        val simple = obj.optString("simpleText")
        if (simple.isNotBlank()) return simple
        return extractRunsList(obj).joinToString("")
    }

    private fun extractRunsList(obj: JSONObject?): List<String> {
        val runs = obj?.optJSONArray("runs") ?: return emptyList()
        val list = mutableListOf<String>()
        for (i in 0 until runs.length()) {
            val text = runs.optJSONObject(i)?.optString("text").orEmpty()
            if (text.isNotEmpty()) list += text
        }
        return list
    }

    private fun bestThumbnailUrl(thumbs: JSONArray?): String? {
        if (thumbs == null || thumbs.length() == 0) return null
        var bestUrl: String? = null
        var bestArea = -1
        for (i in 0 until thumbs.length()) {
            val t = thumbs.optJSONObject(i) ?: continue
            val url = t.optString("url")
            if (!url.startsWith("http")) continue
            val area = t.optInt("width", 0) * t.optInt("height", 0)
            if (area >= bestArea) {
                bestArea = area
                bestUrl = url
            }
        }
        return bestUrl
    }

    private fun parseDurationText(raw: String): Long? {
        val trimmed = raw.trim()
        if (!trimmed.matches(Regex("^\\d{1,2}:\\d{2}(:\\d{2})?$"))) return null
        val parts = trimmed.split(":").mapNotNull { it.toLongOrNull() }
        return when (parts.size) {
            2 -> parts[0] * 60 + parts[1]
            3 -> parts[0] * 3600 + parts[1] * 60 + parts[2]
            else -> null
        }
    }

    private fun parseExpireMillis(streamUrl: String): Long {
        val expireSec = runCatching { Uri.parse(streamUrl).getQueryParameter("expire")?.toLongOrNull() }
            .getOrNull()
        return if (expireSec != null && expireSec > 0L) {
            expireSec * 1000L
        } else {
            System.currentTimeMillis() + DEFAULT_TTL_MS
        }
    }

    private fun webRemixContext(): JSONObject =
        JSONObject().put(
            "client",
            JSONObject().apply {
                put("clientName", "WEB_REMIX")
                put("clientVersion", "1.20241127.01.00")
                put("hl", "en")
                put("gl", "US")
            },
        )

    private fun webContext(): JSONObject =
        JSONObject().put(
            "client",
            JSONObject().apply {
                put("clientName", "WEB")
                put("clientVersion", "2.20241126.01.00")
                put("hl", "en")
                put("gl", "US")
            },
        )

    private data class PlayerClientConfig(
        val clientName: String,
        val clientVersion: String,
        val clientIdHeader: String,
        val userAgent: String,
        val deviceMake: String? = null,
        val deviceModel: String? = null,
        val osName: String? = null,
        val osVersion: String? = null,
        val androidSdkVersion: Int? = null,
        val embedUrl: String? = null,
        val useCookies: Boolean = false,
    ) {
        companion object {
            val ANDROID_VR =
                PlayerClientConfig(
                    clientName = "ANDROID_VR",
                    clientVersion = "1.61.48",
                    clientIdHeader = "28",
                    userAgent = Track.DEFAULT_USER_AGENT,
                    deviceMake = "Oculus",
                    deviceModel = "Quest 3",
                    osName = "Android",
                    osVersion = "12L",
                    androidSdkVersion = 32,
                )

            val ANDROID_TESTSUITE =
                PlayerClientConfig(
                    clientName = "ANDROID_TESTSUITE",
                    clientVersion = "1.9",
                    clientIdHeader = "30",
                    userAgent = "com.google.android.youtube/1.9 (Linux; U; Android 11) gzip",
                    osName = "Android",
                    osVersion = "11",
                    androidSdkVersion = 30,
                )

            val TVHTML5_EMBED =
                PlayerClientConfig(
                    clientName = "TVHTML5_SIMPLY_EMBEDDED_PLAYER",
                    clientVersion = "2.0",
                    clientIdHeader = "85",
                    userAgent =
                        "Mozilla/5.0 (PlayStation; PlayStation 5/6.02) AppleWebKit/605.1.15 " +
                            "(KHTML, like Gecko) Version/15.4 Safari/605.1.15",
                    embedUrl = "https://www.youtube.com/",
                )

            val IOS =
                PlayerClientConfig(
                    clientName = "IOS",
                    clientVersion = "20.10.4",
                    clientIdHeader = "5",
                    userAgent =
                        "com.google.ios.youtube/20.10.4 (iPhone16,2; U; CPU iOS 18_3_2 like Mac OS X;)",
                    deviceMake = "Apple",
                    deviceModel = "iPhone16,2",
                    osName = "iPhone",
                    osVersion = "18.3.2.22D82",
                )

            val ANDROID =
                PlayerClientConfig(
                    clientName = "ANDROID",
                    clientVersion = "19.29.37",
                    clientIdHeader = "3",
                    userAgent =
                        "com.google.android.youtube/19.29.37 (Linux; U; Android 13) gzip",
                    osName = "Android",
                    osVersion = "13",
                    androidSdkVersion = 33,
                )

            val WEB =
                PlayerClientConfig(
                    clientName = "WEB",
                    clientVersion = "2.20241126.01.00",
                    clientIdHeader = "1",
                    userAgent = WEB_USER_AGENT,
                    useCookies = true,
                )
        }
    }

    companion object {
        private const val TAG = "YouTubeExtractor"
        private const val DEFAULT_TTL_MS = 4 * 3600 * 1000L
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private const val WEB_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        private val INVIDIOUS_INSTANCES =
            listOf(
                "https://inv.nadeko.net",
                "https://invidious.nerdvpn.de",
                "https://yewtu.be",
                "https://invidious.perennialte.ch",
            )
        private val PIPED_INSTANCES =
            listOf(
                "https://pipedapi.kavin.rocks",
                "https://pipedapi.tokhmi.xyz",
                "https://pipedapi.moomoo.me",
                "https://pipedapi.adminforge.de",
            )
    }
}
