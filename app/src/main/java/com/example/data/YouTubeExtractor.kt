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

    private val mirrorHttpClient: OkHttpClient =
        okHttpClient.newBuilder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(7, TimeUnit.SECONDS)
            .build()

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

    fun clearCachedStreams() {
        trackRegistry.keys.forEach { key ->
            invalidateStream(key)
        }
    }

    override suspend fun search(query: String, limit: Int): List<Track> =
        withContext(Dispatchers.IO) {
            val cleanQuery = query.trim()
            if (cleanQuery.isEmpty()) return@withContext emptyList()
            cookieStore.ensureLoaded()
            ensureVisitorData()

            val errors = mutableListOf<String>()

            // 1. YouTube Music WEB_REMIX search
            try {
                val ytMusicTracks = searchYtMusic(cleanQuery, limit)
                if (ytMusicTracks.isNotEmpty()) {
                    registerTracks(ytMusicTracks)
                    return@withContext ytMusicTracks.take(limit)
                }
            } catch (e: Exception) {
                Log.w(TAG, "YT Music search failed: ${e.message}")
                errors += "YTM: ${e.message}"
            }

            // 2. YouTube Mobile ANDROID InnerTube search (avoids web GDPR consent walls)
            try {
                val androidTracks = searchYtAndroid(cleanQuery, limit)
                if (androidTracks.isNotEmpty()) {
                    registerTracks(androidTracks)
                    return@withContext androidTracks.take(limit)
                }
            } catch (e: Exception) {
                Log.w(TAG, "YT Android search failed: ${e.message}")
                errors += "Android: ${e.message}"
            }

            // 3. YouTube WEB InnerTube search
            try {
                val ytWebTracks = searchYtWeb(cleanQuery, limit)
                if (ytWebTracks.isNotEmpty()) {
                    registerTracks(ytWebTracks)
                    return@withContext ytWebTracks.take(limit)
                }
            } catch (e: Exception) {
                Log.w(TAG, "YT Web search failed: ${e.message}")
                errors += "Web: ${e.message}"
            }

            // 4. Direct YouTube HTML ytInitialData fallback
            try {
                val htmlTracks = searchYtHtml(cleanQuery, limit)
                if (htmlTracks.isNotEmpty()) {
                    registerTracks(htmlTracks)
                    return@withContext htmlTracks.take(limit)
                }
            } catch (e: Exception) {
                Log.w(TAG, "YT HTML search failed: ${e.message}")
                errors += "HTML: ${e.message}"
            }

            // 5. Invidious public API fallback
            try {
                val invidiousTracks = searchInvidious(cleanQuery, limit)
                if (invidiousTracks.isNotEmpty()) {
                    registerTracks(invidiousTracks)
                    return@withContext invidiousTracks.take(limit)
                }
            } catch (e: Exception) {
                Log.w(TAG, "Invidious search failed: ${e.message}")
                errors += "Invidious: ${e.message}"
            }

            // 6. Piped public API fallback
            try {
                val pipedTracks = searchPiped(cleanQuery, limit)
                if (pipedTracks.isNotEmpty()) {
                    registerTracks(pipedTracks)
                    return@withContext pipedTracks.take(limit)
                }
            } catch (e: Exception) {
                Log.w(TAG, "Piped search failed: ${e.message}")
                errors += "Piped: ${e.message}"
            }

            val detail = errors.firstOrNull().orEmpty()
            throw NetworkExtractorException(
                if (detail.isNotBlank()) "Search failed ($detail)"
                else "No search results available."
            )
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

            val hasUserCookies = !cookieStore.buildCookieHeader("www.youtube.com").isNullOrBlank()
            if (!preferProxy) {
                val clients = buildList {
                    if (hasUserCookies) {
                        add(PlayerClientConfig.WEB)
                        add(PlayerClientConfig.WEB_EMBEDDED_PLAYER)
                        add(PlayerClientConfig.MWEB)
                    }
                    add(PlayerClientConfig.ANDROID_VR)
                    add(PlayerClientConfig.TVHTML5_EMBED)
                    if (!hasUserCookies) {
                        add(PlayerClientConfig.WEB_EMBEDDED_PLAYER)
                    }
                    add(PlayerClientConfig.ANDROID_MUSIC)
                    add(PlayerClientConfig.ANDROID_TESTSUITE)
                    add(PlayerClientConfig.IOS)
                    if (!hasUserCookies) {
                        add(PlayerClientConfig.MWEB)
                    }
                    add(PlayerClientConfig.ANDROID)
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

                // Fallback 0: Direct YouTube /embed/ HTML ytInitialPlayerResponse
                try {
                    val embedResolved = fetchEmbedHtmlPlayer(cached)
                    if (embedResolved != null && !embedResolved.streamUrl.isNullOrBlank()) {
                        trackRegistry[embedResolved.videoId] = embedResolved
                        return@withContext embedResolved
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Embed HTML failed for ${cached.videoId}: ${e.message}")
                    errors += "EmbedHTML: ${e.message}"
                }
            }

            // Fallback 1: Cobalt v10 public instances (returns clean audio tunnel/redirect)
            for (instance in getCobaltInstances().take(6)) {
                try {
                    val resolved = fetchCobaltStream(cached, instance)
                    if (resolved != null && !resolved.streamUrl.isNullOrBlank()) {
                        trackRegistry[resolved.videoId] = resolved
                        return@withContext resolved
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Cobalt $instance failed for ${cached.videoId}: ${e.message}")
                    errors += "Cobalt: ${e.message}"
                }
            }

            // Fallback 2: Invidious instances (live healthy directory + static)
            for (instance in getInvidiousInstances().take(10)) {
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

            // Fallback 3: Piped instances (live directory + static)
            for (instance in getPipedInstances().take(10)) {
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

            val primaryError = errors.firstOrNull().orEmpty()
            val mirrorHint =
                errors.lastOrNull {
                    it.startsWith("Cobalt:") || it.startsWith("Invidious:") || it.startsWith("Piped:")
                }
            val summary =
                if (mirrorHint != null && mirrorHint != primaryError) {
                    "$primaryError ($mirrorHint)"
                } else {
                    primaryError
                }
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
            clientNameHeader = "67",
            clientVersionHeader = "1.20241127.01.00",
            visitorDataHeader = cachedVisitorData,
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
                clientNameHeader = "67",
                clientVersionHeader = "1.20241127.01.00",
                visitorDataHeader = cachedVisitorData,
            )
            captureVisitorData(broadJson)
            collectMusicItems(broadJson, tracks, limit)
        }
        return tracks.distinctBy { it.videoId }
    }

    private fun searchYtAndroid(query: String, limit: Int): List<Track> {
        val androidContext =
            JSONObject().put(
                "client",
                JSONObject().apply {
                    put("clientName", "ANDROID")
                    put("clientVersion", "19.29.37")
                    put("osName", "Android")
                    put("osVersion", "13")
                    put("androidSdkVersion", 33)
                    put("hl", "en")
                    put("gl", "US")
                    cachedVisitorData?.let { put("visitorData", it) }
                },
            )
        val body =
            JSONObject().apply {
                put("context", androidContext)
                put("query", query)
            }
        val json = postJson(
            url = "https://www.youtube.com/youtubei/v1/search?prettyPrint=false",
            body = body,
            origin = "https://www.youtube.com",
            userAgent = PlayerClientConfig.ANDROID.userAgent,
            includeCookies = false,
            clientNameHeader = "3",
            clientVersionHeader = "19.29.37",
            visitorDataHeader = cachedVisitorData,
        )
        captureVisitorData(json)
        val tracks = mutableListOf<Track>()
        collectWebVideoItems(json, tracks, limit)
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
            clientNameHeader = "1",
            clientVersionHeader = "2.20241126.01.00",
            visitorDataHeader = cachedVisitorData,
        )
        captureVisitorData(json)
        val tracks = mutableListOf<Track>()
        collectWebVideoItems(json, tracks, limit)
        return tracks.distinctBy { it.videoId }
    }

    private fun searchYtHtml(query: String, limit: Int): List<Track> {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val url = "https://www.youtube.com/results?search_query=$encoded&sp=EgIQAQ%3D%3D"
        val req =
            Request.Builder()
                .url(url)
                .get()
                .header("User-Agent", WEB_USER_AGENT)
                .header("Accept-Language", "en-US,en;q=0.9")
                .header("Cookie", cookieStore.buildCookieHeader("www.youtube.com") ?: DEFAULT_CONSENT_COOKIE)
                .build()
        val html = executeRawRequest(req)
        val markerIdx =
            html.indexOf("var ytInitialData = ").takeIf { it >= 0 }
                ?: html.indexOf("window[\"ytInitialData\"] = ").takeIf { it >= 0 }
                ?: return emptyList()
        val jsonStart = html.indexOf('{', markerIdx)
        if (jsonStart < 0) return emptyList()
        val jsonEnd = html.indexOf(";</script>", jsonStart)
        if (jsonEnd <= jsonStart) return emptyList()
        val initialData = JSONObject(html.substring(jsonStart, jsonEnd))
        val tracks = mutableListOf<Track>()
        collectWebVideoItems(initialData, tracks, limit)
        return tracks.distinctBy { it.videoId }
    }

    private fun searchInvidious(query: String, limit: Int): List<Track> {
        val encoded = URLEncoder.encode(query, "UTF-8")
        for (base in getInvidiousInstances().take(6)) {
            val arr = runCatching { getJsonArray("$base/api/v1/search?q=$encoded&type=video", useMirrorClient = true) }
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
        for (base in getPipedInstances().take(6)) {
            try {
                val json = getJson("$base/search?q=$encoded&filter=music_songs", useMirrorClient = true)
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
        for (base in getInvidiousInstances().take(6)) {
            val json = runCatching { getJson("$base/api/v1/playlists/$listId", useMirrorClient = true) }.getOrNull() ?: continue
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
        for (base in getPipedInstances().take(6)) {
            val json = runCatching { getJson("$base/playlists/$listId", useMirrorClient = true) }.getOrNull() ?: continue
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
                client.platform?.let { put("platform", it) }
                client.clientScreen?.let { put("clientScreen", it) }
                if (client.embedUrl != null) {
                    put("originalUrl", "https://www.youtube.com/embed/${track.videoId}")
                }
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
            sendOriginHeaders = client.sendOriginHeaders,
            clientNameHeader = client.clientIdHeader,
            clientVersionHeader = client.clientVersion,
            visitorDataHeader = cachedVisitorData,
        )

        return parsePlayerJsonToTrack(track, json, client.userAgent)
    }

    private fun fetchEmbedHtmlPlayer(track: Track): Track? {
        val url = "https://www.youtube.com/embed/${track.videoId}?hl=en"
        val userCookies = cookieStore.buildCookieHeader("www.youtube.com")
        val req =
            Request.Builder()
                .url(url)
                .get()
                .header("User-Agent", WEB_USER_AGENT)
                .header("Accept-Language", "en-US,en;q=0.9")
                .header("Referer", "https://www.youtube.com/")
                .header("Cookie", userCookies ?: DEFAULT_CONSENT_COOKIE)
                .build()
        val html = executeRawRequest(req)
        val playerJson = extractJsonObjectAfter(html, "ytInitialPlayerResponse") ?: return null
        return parsePlayerJsonToTrack(track, playerJson, WEB_USER_AGENT)
    }

    private fun parsePlayerJsonToTrack(track: Track, json: JSONObject, userAgent: String): Track? {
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
            userAgent = userAgent,
            audioCodecLabel = chosen?.second ?: "HLS",
        )
    }

    private fun fetchInvidiousStream(
        track: Track,
        baseUrl: String,
        forceProxy: Boolean,
    ): Track? {
        val json = getJson("$baseUrl/api/v1/videos/${track.videoId}", useMirrorClient = true)
        val errMsg = json.optString("error")
        if (errMsg.isNotBlank()) {
            throw TrackUnavailableException(errMsg)
        }
        val adaptive = json.optJSONArray("adaptiveFormats")
        var bestItag = ""
        var bestDirectUrl: String? = null
        var bestScore = -1L
        var bestLabel = ""

        if (adaptive != null) {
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
        }

        if (bestDirectUrl == null && bestItag.isBlank()) {
            val formatStreams = json.optJSONArray("formatStreams")
            if (formatStreams != null && formatStreams.length() > 0) {
                val fmt = formatStreams.optJSONObject(0)
                val rawUrl = fmt?.optString("url").orEmpty()
                bestItag = fmt?.optString("itag").orEmpty()
                if (rawUrl.startsWith("http")) {
                    bestDirectUrl = rawUrl
                    bestLabel = "MP4"
                }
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

    @Volatile
    private var dynamicInvidiousCache: Pair<Long, List<String>>? = null

    @Volatile
    private var dynamicPipedCache: Pair<Long, List<String>>? = null

    @Volatile
    private var dynamicCobaltCache: Pair<Long, List<String>>? = null

    private fun getCobaltInstances(): List<String> {
        val now = System.currentTimeMillis()
        val cached = dynamicCobaltCache
        if (cached != null && now - cached.first < 30 * 60 * 1000L) {
            return (cached.second + COBALT_INSTANCES).distinct()
        }
        val discovered =
            runCatching {
                val html =
                    executeRawRequest(
                        Request.Builder()
                            .url("https://instances.cobalt.best/")
                            .get()
                            .header("User-Agent", WEB_USER_AGENT)
                            .build(),
                        useMirrorClient = true,
                    )
                Regex("https://[a-zA-Z0-9.-]+\\.[a-zA-Z]{2,}")
                    .findAll(html)
                    .map { it.value.trimEnd('/') }
                    .filter { url ->
                        !url.contains("cobalt.best") &&
                            !url.contains("github.com") &&
                            !url.contains("cloudflare") &&
                            !url.contains("google")
                    }
                    .distinct()
                    .take(8)
                    .toList()
            }.getOrElse { emptyList() }
        if (discovered.isNotEmpty()) {
            dynamicCobaltCache = now to discovered
        }
        return (discovered + COBALT_INSTANCES).distinct()
    }

    private fun fetchCobaltStream(track: Track, baseUrl: String): Track? {
        val payload =
            JSONObject().apply {
                put("url", "https://www.youtube.com/watch?v=${track.videoId}")
                put("downloadMode", "audio")
                put("audioFormat", "opus")
            }
        val req =
            Request.Builder()
                .url("${baseUrl.trimEnd('/')}/")
                .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
                .header("Accept", "application/json")
                .header("Content-Type", "application/json")
                .header("User-Agent", WEB_USER_AGENT)
                .build()
        val raw = executeRawRequest(req, useMirrorClient = true)
        val json = JSONObject(raw)
        val status = json.optString("status")
        if (status == "error") {
            val code = json.optJSONObject("error")?.optString("code").orEmpty()
            throw TrackUnavailableException(code.ifBlank { "Cobalt error" })
        }
        val url = json.optString("url")
        if ((status == "tunnel" || status == "redirect") && url.startsWith("http")) {
            return track.copy(
                streamUrl = url,
                streamExpiresAtMs = parseExpireMillis(url),
                userAgent = WEB_USER_AGENT,
                audioCodecLabel = "OPUS · Cobalt",
            )
        }
        return null
    }

    private fun getInvidiousInstances(): List<String> {
        val now = System.currentTimeMillis()
        val cached = dynamicInvidiousCache
        if (cached != null && now - cached.first < 30 * 60 * 1000L) {
            return (cached.second + INVIDIOUS_INSTANCES).distinct()
        }
        val discovered =
            runCatching {
                val arr = getJsonArray("https://api.invidious.io/instances.json?sort_by=health", useMirrorClient = true)
                val healthy = mutableListOf<String>()
                val fallback = mutableListOf<String>()
                for (i in 0 until arr.length()) {
                    val pair = arr.optJSONArray(i) ?: continue
                    val meta = pair.optJSONObject(1) ?: continue
                    if (meta.optString("type") == "https" && meta.optBoolean("api", false)) {
                        val uri = meta.optString("uri").trimEnd('/')
                        if (uri.startsWith("https://")) {
                            val monitor = meta.optJSONObject("monitor")
                            val isUp = monitor?.optBoolean("up", true) ?: true
                            if (isUp) healthy += uri else fallback += uri
                        }
                    }
                }
                (healthy + fallback).take(12)
            }.getOrElse { emptyList() }
        if (discovered.isNotEmpty()) {
            dynamicInvidiousCache = now to discovered
        }
        return (discovered + INVIDIOUS_INSTANCES).distinct()
    }

    private fun getPipedInstances(): List<String> {
        val now = System.currentTimeMillis()
        val cached = dynamicPipedCache
        if (cached != null && now - cached.first < 30 * 60 * 1000L) {
            return (cached.second + PIPED_INSTANCES).distinct()
        }
        val discovered =
            runCatching {
                val arr = getJsonArray("https://piped-instances.kavin.rocks/", useMirrorClient = true)
                val healthy = mutableListOf<String>()
                val fallback = mutableListOf<String>()
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val apiUrl = obj.optString("api_url").trimEnd('/')
                    if (apiUrl.startsWith("https://")) {
                        val upToDate = !obj.has("up_to_date") || obj.optBoolean("up_to_date", true)
                        if (upToDate) healthy += apiUrl else fallback += apiUrl
                    }
                }
                (healthy + fallback).take(12)
            }.getOrElse { emptyList() }
        if (discovered.isNotEmpty()) {
            dynamicPipedCache = now to discovered
        }
        return (discovered + PIPED_INSTANCES).distinct()
    }

    private fun fetchPipedStream(track: Track, baseUrl: String): Track? {
        val json = getJson("$baseUrl/streams/${track.videoId}", useMirrorClient = true)
        val errMsg = json.optString("error").ifBlank { json.optString("message") }
        if (errMsg.isNotBlank() && json.optJSONArray("audioStreams") == null) {
            throw TrackUnavailableException(errMsg)
        }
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
                val renderer =
                    node.optJSONObject("videoRenderer")
                        ?: node.optJSONObject("compactVideoRenderer")
                        ?: node.optJSONObject("videoWithContextRenderer")
                if (renderer != null) {
                    parseWebVideoRenderer(renderer)?.let { out += it }
                    if (out.size >= limit) return
                }
                val keys = node.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    if (key != "videoRenderer" &&
                        key != "compactVideoRenderer" &&
                        key != "videoWithContextRenderer"
                    ) {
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
        val title =
            extractTextObject(renderer.optJSONObject("title"))
                .ifBlank { extractTextObject(renderer.optJSONObject("headline")) }
        if (title.isBlank()) return null
        val artist =
            extractTextObject(renderer.optJSONObject("ownerText"))
                .ifBlank { extractTextObject(renderer.optJSONObject("shortBylineText")) }
                .ifBlank { extractTextObject(renderer.optJSONObject("longBylineText")) }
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
        sendOriginHeaders: Boolean = true,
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
                .header("X-Goog-Api-Format-Version", "2")

        if (sendOriginHeaders) {
            reqBuilder
                .header("Origin", origin)
                .header("Referer", "$origin/")
                .header("X-Origin", origin)
        }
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
            val userCookies = cookieStore.buildCookieHeader(host)
            if (userCookies != null) {
                reqBuilder.header("Cookie", userCookies)
                cookieStore.buildSapisidHash(origin)?.let { auth ->
                    reqBuilder.header("Authorization", auth)
                }
            } else {
                reqBuilder.header("Cookie", DEFAULT_CONSENT_COOKIE)
            }
        }

        return JSONObject(executeRawRequest(reqBuilder.build()))
    }

    private fun extractJsonObjectAfter(html: String, marker: String): JSONObject? {
        val idx = html.indexOf(marker)
        if (idx < 0) return null
        val start = html.indexOf('{', idx)
        if (start < 0) return null
        var depth = 0
        var inString = false
        var escaped = false
        for (i in start until html.length) {
            val ch = html[i]
            if (escaped) {
                escaped = false
                continue
            }
            if (ch == '\\' && inString) {
                escaped = true
                continue
            }
            if (ch == '"') {
                inString = !inString
                continue
            }
            if (!inString) {
                if (ch == '{') depth++
                else if (ch == '}') {
                    depth--
                    if (depth == 0) {
                        return runCatching { JSONObject(html.substring(start, i + 1)) }.getOrNull()
                    }
                }
            }
        }
        return null
    }

    private fun getJson(url: String, useMirrorClient: Boolean = false): JSONObject =
        JSONObject(
            executeRawRequest(
                Request.Builder().url(url).get().header("User-Agent", WEB_USER_AGENT).build(),
                useMirrorClient = useMirrorClient,
            )
        )

    private fun getJsonArray(url: String, useMirrorClient: Boolean = false): JSONArray =
        JSONArray(
            executeRawRequest(
                Request.Builder().url(url).get().header("User-Agent", WEB_USER_AGENT).build(),
                useMirrorClient = useMirrorClient,
            )
        )

    private fun executeRawRequest(request: Request, useMirrorClient: Boolean = false): String {
        val client = if (useMirrorClient) mirrorHttpClient else okHttpClient
        try {
            client.newCall(request).execute().use { response ->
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
        val platform: String? = null,
        val clientScreen: String? = null,
        val embedUrl: String? = null,
        val useCookies: Boolean = false,
        val sendOriginHeaders: Boolean = false,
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

            val ANDROID_MUSIC =
                PlayerClientConfig(
                    clientName = "ANDROID_MUSIC",
                    clientVersion = "7.29.52",
                    clientIdHeader = "21",
                    userAgent =
                        "com.google.android.apps.youtube.music/7.29.52 (Linux; U; Android 13) gzip",
                    osName = "Android",
                    osVersion = "13",
                    androidSdkVersion = 33,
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
                    platform = "TV",
                    clientScreen = "EMBED",
                    embedUrl = "https://www.youtube.com/",
                    useCookies = true,
                    sendOriginHeaders = true,
                )

            val WEB_EMBEDDED_PLAYER =
                PlayerClientConfig(
                    clientName = "WEB_EMBEDDED_PLAYER",
                    clientVersion = "1.20250115.01.00",
                    clientIdHeader = "56",
                    userAgent = WEB_USER_AGENT,
                    platform = "DESKTOP",
                    clientScreen = "EMBED",
                    embedUrl = "https://www.youtube.com/",
                    useCookies = true,
                    sendOriginHeaders = true,
                )

            val MWEB =
                PlayerClientConfig(
                    clientName = "MWEB",
                    clientVersion = "2.20250219.03.00",
                    clientIdHeader = "2",
                    userAgent =
                        "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 " +
                            "(KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36",
                    platform = "MOBILE",
                    useCookies = true,
                    sendOriginHeaders = true,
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
                    platform = "DESKTOP",
                    useCookies = true,
                    sendOriginHeaders = true,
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
        private const val DEFAULT_CONSENT_COOKIE =
            "SOCS=CAESEwgDEgk0ODE3Nzk3MjQaAmVuIAEaBgiA_LyaBg; CONSENT=YES+cb.20210328-17-p0.en+FX+678"
        private val COBALT_INSTANCES =
            listOf(
                "https://cobalt.canine.tools",
                "https://co.wuk.sh",
                "https://api.cobalt.tools",
            )
        private val INVIDIOUS_INSTANCES =
            listOf(
                "https://inv.nadeko.net",
                "https://yewtu.be",
                "https://invidious.nerdvpn.de",
                "https://invidious.tiekoetter.com",
                "https://invidious.privacydev.net",
                "https://invidious.private.coffee",
                "https://iv.melmac.space",
                "https://inv.tux.pizza",
                "https://invidious.perennialte.ch",
            )
        private val PIPED_INSTANCES =
            listOf(
                "https://pipedapi.kavin.rocks",
                "https://pipedapi.adminforge.de",
                "https://pipedapi.r4fo.com",
                "https://pipedapi.nosebs.ru",
                "https://pipedapi.tokhmi.xyz",
                "https://pipedapi.moomoo.me",
                "https://api.piped.yt",
            )
    }
}
