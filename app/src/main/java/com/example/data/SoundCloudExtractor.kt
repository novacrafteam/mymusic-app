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
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject

class SoundCloudExtractor(
    private val okHttpClient: OkHttpClient =
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .followRedirects(true)
            .build(),
) : PlaylistProvider {

    private val trackRegistry = ConcurrentHashMap<String, Track>()

    @Volatile
    private var cachedClientId: String? = null

    @Volatile
    private var clientIdFetchedAtMs: Long = 0L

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
        trackRegistry.keys.forEach { invalidateStream(it) }
    }

    override suspend fun search(query: String, limit: Int): List<Track> =
        withContext(Dispatchers.IO) {
            val cleanQuery = query.trim()
            if (cleanQuery.isEmpty()) return@withContext emptyList()
            val encoded = URLEncoder.encode(cleanQuery, "UTF-8")
            val fetchLimit = (limit * 2).coerceIn(10, 40)

            val json =
                getJsonWithClientId { clientId ->
                    "https://api-v2.soundcloud.com/search/tracks?q=$encoded&client_id=$clientId&limit=$fetchLimit&linked_partitioning=1"
                }

            val collection = json.optJSONArray("collection") ?: return@withContext emptyList()
            val fullTracks = mutableListOf<Track>()
            val snippedTracks = mutableListOf<Track>()

            for (i in 0 until collection.length()) {
                val obj = collection.optJSONObject(i) ?: continue
                val parsed = parseTrackObject(obj) ?: continue
                val isSnipped = obj.optBoolean("snipped", false) ||
                    obj.optString("policy").equals("SNIP", ignoreCase = true)
                if (isSnipped) {
                    snippedTracks += parsed.copy(title = "${parsed.title} (Preview)")
                } else {
                    fullTracks += parsed
                }
            }

            val combined = (fullTracks + snippedTracks).distinctBy { it.videoId }.take(limit)
            registerTracks(combined)
            combined
        }

    override suspend fun extractPlaylist(url: String): PlaylistResult =
        withContext(Dispatchers.IO) {
            val cleanUrl = url.trim()
            if (!cleanUrl.startsWith("http://") && !cleanUrl.startsWith("https://")) {
                throw ExtractorException("Invalid URL. Provide an http:// or https:// link.")
            }

            val canonicalUrl = resolveRedirectsIfShortLink(cleanUrl)
            val encoded = URLEncoder.encode(canonicalUrl, "UTF-8")
            val resolved =
                getJsonWithClientId { clientId ->
                    "https://api-v2.soundcloud.com/resolve?url=$encoded&client_id=$clientId"
                }

            val kind = resolved.optString("kind")
            when (kind) {
                "track" -> {
                    val track =
                        parseTrackObject(resolved)
                            ?: throw TrackUnavailableException("SoundCloud track has no playable audio stream.")
                    registerTracks(listOf(track))
                    PlaylistResult(
                        title = track.title,
                        sourceUrl = canonicalUrl,
                        tracks = listOf(track),
                    )
                }
                "playlist" -> {
                    val title = resolved.optString("title").ifBlank { "SoundCloud Playlist" }
                    val rawTracks = resolved.optJSONArray("tracks") ?: JSONArray()
                    val parsedList = mutableListOf<Track>()
                    val missingIds = mutableListOf<Long>()

                    for (i in 0 until rawTracks.length()) {
                        val item = rawTracks.optJSONObject(i) ?: continue
                        val parsed = parseTrackObject(item)
                        if (parsed != null) {
                            parsedList += parsed
                        } else {
                            val id = item.optLong("id", 0L)
                            if (id > 0L) missingIds += id
                        }
                    }

                    if (missingIds.isNotEmpty()) {
                        parsedList += fetchTracksByIds(missingIds)
                    }

                    val distinctTracks = parsedList.distinctBy { it.videoId }
                    if (distinctTracks.isEmpty()) {
                        throw TrackUnavailableException("SoundCloud playlist is empty or private.")
                    }
                    registerTracks(distinctTracks)
                    PlaylistResult(
                        title = title,
                        sourceUrl = canonicalUrl,
                        tracks = distinctTracks,
                    )
                }
                else ->
                    throw TrackUnavailableException(
                        "Unsupported SoundCloud link ($kind). Paste a track or playlist URL."
                    )
            }
        }

    override suspend fun resolveStream(
        track: Track,
        forceRefresh: Boolean,
        preferProxy: Boolean,
    ): Track =
        withContext(Dispatchers.IO) {
            val cached = trackRegistry[track.videoId] ?: track
            if (!forceRefresh && cached.hasValidStream()) {
                return@withContext cached
            }

            val scId = cached.videoId.removePrefix(Track.SOUNDCLOUD_ID_PREFIX)
            if (scId.isBlank()) {
                throw TrackUnavailableException("Invalid SoundCloud track ID.")
            }

            val trackJson =
                getJsonWithClientId { clientId ->
                    "https://api-v2.soundcloud.com/tracks/$scId?client_id=$clientId"
                }
            val transcodings =
                trackJson.optJSONObject("media")?.optJSONArray("transcodings")
                    ?: throw TrackUnavailableException("No audio transcodings for \"${cached.title}\".")

            val trackAuth = trackJson.optString("track_authorization").takeIf { it.isNotBlank() }
            val candidates = orderTranscodings(transcodings, preferHls = cached.isHls)
            if (candidates.isEmpty()) {
                throw TrackUnavailableException("Track \"${cached.title}\" has no streamable audio formats.")
            }

            var lastError: Exception? = null
            for (candidate in candidates) {
                try {
                    val streamJson =
                        getJsonWithClientId { clientId ->
                            val sep = if (candidate.apiUrl.contains('?')) '&' else '?'
                            val base = "${candidate.apiUrl}${sep}client_id=$clientId"
                            if (trackAuth != null) "$base&track_authorization=${URLEncoder.encode(trackAuth, "UTF-8")}"
                            else base
                        }
                    val cdnUrl = streamJson.optString("url")
                    if (cdnUrl.startsWith("http")) {
                        val updated =
                            (parseTrackObject(trackJson) ?: cached).copy(
                                streamUrl = cdnUrl,
                                streamExpiresAtMs = parseSoundCloudExpiry(cdnUrl),
                                userAgent = BROWSER_USER_AGENT,
                                audioCodecLabel = candidate.label,
                                isHls = candidate.isHls,
                            )
                        trackRegistry[updated.videoId] = updated
                        return@withContext updated
                    }
                } catch (e: Exception) {
                    lastError = e
                    Log.w(TAG, "SoundCloud transcoding ${candidate.label} failed: ${e.message}")
                }
            }

            throw TrackUnavailableException(
                "SoundCloud stream unavailable for \"${cached.title}\": ${lastError?.message ?: "unknown error"}",
                lastError,
            )
        }

    private fun fetchTracksByIds(ids: List<Long>): List<Track> {
        val out = mutableListOf<Track>()
        for (chunk in ids.chunked(50)) {
            val joined = chunk.joinToString(",")
            val arr =
                runCatching {
                    getJsonArrayWithClientId { clientId ->
                        "https://api-v2.soundcloud.com/tracks?ids=$joined&client_id=$clientId"
                    }
                }.getOrNull() ?: continue
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                parseTrackObject(obj)?.let { out += it }
            }
        }
        return out
    }

    private fun parseTrackObject(obj: JSONObject): Track? {
        val id = obj.optLong("id", 0L)
        val title = obj.optString("title").trim()
        if (id <= 0L || title.isBlank()) return null

        val transcodings = obj.optJSONObject("media")?.optJSONArray("transcodings")
        if (transcodings == null || transcodings.length() == 0) return null

        var hasProgressive = false
        var hasHls = false
        for (i in 0 until transcodings.length()) {
            val proto = transcodings.optJSONObject(i)?.optJSONObject("format")?.optString("protocol")
            if (proto == "progressive") hasProgressive = true
            if (proto == "hls") hasHls = true
        }
        if (!hasProgressive && !hasHls) return null

        val userObj = obj.optJSONObject("user")
        val artist =
            userObj?.optString("username").orEmpty()
                .ifBlank {
                    obj.optJSONObject("publisher_metadata")?.optString("artist").orEmpty()
                }
                .ifBlank { "SoundCloud" }

        val durationMs =
            obj.optLong("duration", 0L).takeIf { it > 0L }
                ?: obj.optLong("full_duration", 0L)
        val durationSec = (durationMs / 1000L).coerceAtLeast(0L)

        val rawArt =
            obj.optString("artwork_url")
                .takeIf { it.isNotBlank() && it != "null" }
                ?: userObj?.optString("avatar_url")?.takeIf { it.isNotBlank() && it != "null" }
                ?: ""
        val hiResArt = upgradeArtworkUrl(rawArt)

        val permalink =
            obj.optString("permalink_url").takeIf { it.startsWith("http") }
                ?: "https://soundcloud.com"

        val onlyHls = !hasProgressive && hasHls
        return Track(
            videoId = "${Track.SOUNDCLOUD_ID_PREFIX}$id",
            title = title,
            artist = artist,
            durationSec = durationSec,
            webpageUrl = permalink,
            thumbnailUrl = hiResArt,
            userAgent = BROWSER_USER_AGENT,
            audioCodecLabel = if (onlyHls) "SC · HLS" else "SC · MP3",
            isHls = onlyHls,
        )
    }

    private data class TranscodingCandidate(
        val apiUrl: String,
        val isHls: Boolean,
        val label: String,
        val priority: Int,
    )

    private fun orderTranscodings(
        transcodings: JSONArray,
        preferHls: Boolean,
    ): List<TranscodingCandidate> {
        val list = mutableListOf<TranscodingCandidate>()
        for (i in 0 until transcodings.length()) {
            val t = transcodings.optJSONObject(i) ?: continue
            val apiUrl = t.optString("url")
            if (!apiUrl.startsWith("http")) continue
            val fmt = t.optJSONObject("format") ?: continue
            val proto = fmt.optString("protocol").lowercase()
            val mime = fmt.optString("mime_type").lowercase()
            val isHls = proto == "hls"
            if (proto != "progressive" && proto != "hls") continue

            val label =
                when {
                    proto == "progressive" && mime.contains("mpeg") -> "MP3 · SC"
                    proto == "progressive" && mime.contains("opus") -> "OPUS · SC"
                    proto == "progressive" -> "AUDIO · SC"
                    mime.contains("opus") -> "OPUS · SC HLS"
                    mime.contains("mpeg") -> "MP3 · SC HLS"
                    else -> "HLS · SC"
                }

            val priority =
                if (!preferHls) {
                    when {
                        proto == "progressive" && mime.contains("mpeg") -> 100
                        proto == "progressive" -> 90
                        proto == "hls" && mime.contains("opus") -> 60
                        else -> 50
                    }
                } else {
                    when {
                        proto == "hls" && mime.contains("opus") -> 100
                        proto == "hls" && mime.contains("mpeg") -> 90
                        proto == "hls" -> 80
                        else -> 60
                    }
                }

            list += TranscodingCandidate(apiUrl, isHls, label, priority)
        }
        return list.sortedByDescending { it.priority }
    }

    private fun upgradeArtworkUrl(raw: String): String {
        if (raw.isBlank()) return ""
        return raw.replace("-large.", "-t500x500.")
    }

    private fun parseSoundCloudExpiry(url: String): Long {
        val exp =
            runCatching {
                val uri = Uri.parse(url)
                uri.getQueryParameter("Expires")?.toLongOrNull()
                    ?: uri.getQueryParameter("exp")?.toLongOrNull()
            }.getOrNull()
        return if (exp != null && exp > 1_000_000_000L) {
            exp * 1000L
        } else {
            System.currentTimeMillis() + DEFAULT_STREAM_TTL_MS
        }
    }

    private fun resolveRedirectsIfShortLink(url: String): String {
        val host = Uri.parse(url).host.orEmpty().lowercase()
        if (!host.contains("on.soundcloud.com") && !host.contains("goo.gl")) {
            return url
        }
        return runCatching {
            val req =
                Request.Builder()
                    .url(url)
                    .get()
                    .header("User-Agent", BROWSER_USER_AGENT)
                    .build()
            okHttpClient.newCall(req).execute().use { resp ->
                resp.request.url.toString()
            }
        }.getOrDefault(url)
    }

    // --- Dynamic Client ID Scraping & Caching ---

    private fun ensureClientId(forceRefresh: Boolean = false): String {
        val now = System.currentTimeMillis()
        val existing = cachedClientId
        if (!forceRefresh && !existing.isNullOrBlank() && (now - clientIdFetchedAtMs) < CLIENT_ID_TTL_MS) {
            return existing
        }
        synchronized(this) {
            val doubleCheck = cachedClientId
            if (!forceRefresh && !doubleCheck.isNullOrBlank() && (now - clientIdFetchedAtMs) < CLIENT_ID_TTL_MS) {
                return doubleCheck
            }
            val scraped = scrapeClientId()
            cachedClientId = scraped
            clientIdFetchedAtMs = System.currentTimeMillis()
            return scraped
        }
    }

    private fun scrapeClientId(): String {
        val homeReq =
            Request.Builder()
                .url("https://soundcloud.com")
                .get()
                .header("User-Agent", BROWSER_USER_AGENT)
                .header("Accept-Language", "en-US,en;q=0.9")
                .build()
        val html = executeRawRequest(homeReq)

        val scriptUrls =
            SCRIPT_ASSET_REGEX
                .findAll(html)
                .map { it.value }
                .distinct()
                .toList()

        if (scriptUrls.isEmpty()) {
            throw NetworkExtractorException("SoundCloud configuration scripts not found.")
        }

        for (scriptUrl in scriptUrls.asReversed()) {
            val js =
                runCatching {
                    executeRawRequest(
                        Request.Builder()
                            .url(scriptUrl)
                            .get()
                            .header("User-Agent", BROWSER_USER_AGENT)
                            .build()
                    )
                }.getOrNull() ?: continue

            val match = CLIENT_ID_REGEX.find(js)
            val id = match?.groupValues?.getOrNull(1)
            if (!id.isNullOrBlank()) {
                return id
            }
        }

        throw NetworkExtractorException("Unable to extract SoundCloud client_id.")
    }

    private fun getJsonWithClientId(urlBuilder: (String) -> String): JSONObject =
        JSONObject(executeWithClientId(urlBuilder))

    private fun getJsonArrayWithClientId(urlBuilder: (String) -> String): JSONArray =
        JSONArray(executeWithClientId(urlBuilder))

    private fun executeWithClientId(urlBuilder: (String) -> String): String {
        var clientId = ensureClientId(forceRefresh = false)
        return try {
            executeRawRequest(
                Request.Builder()
                    .url(urlBuilder(clientId))
                    .get()
                    .header("User-Agent", BROWSER_USER_AGENT)
                    .header("Accept", "application/json")
                    .header("Origin", "https://soundcloud.com")
                    .header("Referer", "https://soundcloud.com/")
                    .build()
            )
        } catch (e: HttpStatusException) {
            if (e.code == 401 || e.code == 403) {
                clientId = ensureClientId(forceRefresh = true)
                executeRawRequest(
                    Request.Builder()
                        .url(urlBuilder(clientId))
                        .get()
                        .header("User-Agent", BROWSER_USER_AGENT)
                        .header("Accept", "application/json")
                        .header("Origin", "https://soundcloud.com")
                        .header("Referer", "https://soundcloud.com/")
                        .build()
                )
            } else {
                throw e
            }
        }
    }

    private class HttpStatusException(val code: Int, message: String) : ExtractorException(message)

    private fun executeRawRequest(request: Request): String {
        try {
            okHttpClient.newCall(request).execute().use { response ->
                val raw = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    throw HttpStatusException(
                        response.code,
                        "SoundCloud HTTP ${response.code}: ${response.message}",
                    )
                }
                if (raw.isBlank()) {
                    throw ExtractorException("Empty response from SoundCloud.")
                }
                return raw
            }
        } catch (e: SocketTimeoutException) {
            throw NetworkExtractorException("SoundCloud connection timed out.", e)
        } catch (e: IOException) {
            throw NetworkExtractorException("SoundCloud network error: ${e.message}", e)
        }
    }

    companion object {
        private const val TAG = "SoundCloudExtractor"
        private const val CLIENT_ID_TTL_MS = 6 * 3600 * 1000L
        private const val DEFAULT_STREAM_TTL_MS = 30 * 60 * 1000L
        private const val BROWSER_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        private val SCRIPT_ASSET_REGEX =
            Regex("https://a-v2\\.sndcdn\\.com/assets/[^\"'\\s]+\\.js")
        private val CLIENT_ID_REGEX =
            Regex("""client_id\s*[:=]\s*["']([0-9a-zA-Z]{32})["']""")

        fun extractClientIdFromJs(js: String): String? =
            CLIENT_ID_REGEX.find(js)?.groupValues?.getOrNull(1)
    }
}
