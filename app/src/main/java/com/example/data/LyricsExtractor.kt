package com.example.data

import android.util.Log
import com.example.model.LyricsResult
import com.example.model.Track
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

class LyricsExtractor(
    private val cookieStore: CookieStore,
    private val okHttpClient: OkHttpClient =
        OkHttpClient.Builder()
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .followRedirects(true)
            .build(),
) {

    private val cache = ConcurrentHashMap<String, LyricsResult>()

    suspend fun getLyrics(track: Track, forceRefresh: Boolean = false): LyricsResult? =
        withContext(Dispatchers.IO) {
            if (!forceRefresh) {
                cache[track.videoId]?.let { return@withContext it }
            }

            if (!track.isLocal && !track.isSoundCloud) {
                // 1. Official YouTube Music Lyrics tab via InnerTube next + browse
                val ytMusicLyrics =
                    runCatching { fetchYtMusicLyrics(track.videoId) }
                        .onFailure { Log.d(TAG, "YT Music lyrics failed: ${it.message}") }
                        .getOrNull()
                if (ytMusicLyrics != null) {
                    cache[track.videoId] = ytMusicLyrics
                    return@withContext ytMusicLyrics
                }

                // 2. YouTube Captions / Subtitles (timedtext)
                val captionLyrics =
                    runCatching { fetchYouTubeCaptions(track.videoId) }
                        .onFailure { Log.d(TAG, "YT captions failed: ${it.message}") }
                        .getOrNull()
                if (captionLyrics != null) {
                    cache[track.videoId] = captionLyrics
                    return@withContext captionLyrics
                }
            }

            // 3. Open-source LRCLIB fallback (works for both YouTube and local MP3/FLAC metadata)
            val lrcLyrics =
                runCatching { fetchLrcLibLyrics(track) }
                    .onFailure { Log.d(TAG, "LRCLIB failed: ${it.message}") }
                    .getOrNull()
            if (lrcLyrics != null) {
                cache[track.videoId] = lrcLyrics
                return@withContext lrcLyrics
            }

            null
        }

    private fun fetchYtMusicLyrics(videoId: String): LyricsResult? {
        val nextBody =
            JSONObject().apply {
                put("context", webRemixContext())
                put("videoId", videoId)
            }
        val nextJson =
            postJson(
                url = "https://music.youtube.com/youtubei/v1/next?prettyPrint=false",
                body = nextBody,
                origin = "https://music.youtube.com",
            )
        val browseId = findLyricsBrowseId(nextJson) ?: return null

        val browseBody =
            JSONObject().apply {
                put("context", webRemixContext())
                put("browseId", browseId)
            }
        val browseJson =
            postJson(
                url = "https://music.youtube.com/youtubei/v1/browse?prettyPrint=false",
                body = browseBody,
                origin = "https://music.youtube.com",
            )

        val plainText = extractMusicLyricsText(browseJson)?.trim()
        if (!plainText.isNullOrBlank()) {
            return LyricsResult(text = plainText, source = "YouTube Music")
        }
        return null
    }

    private fun fetchYouTubeCaptions(videoId: String): LyricsResult? {
        val body =
            JSONObject().apply {
                put(
                    "context",
                    JSONObject().put(
                        "client",
                        JSONObject().apply {
                            put("clientName", "WEB")
                            put("clientVersion", "2.20241126.01.00")
                            put("hl", "en")
                            put("gl", "US")
                        },
                    ),
                )
                put("videoId", videoId)
            }

        val playerJson =
            postJson(
                url = "https://www.youtube.com/youtubei/v1/player?prettyPrint=false",
                body = body,
                origin = "https://www.youtube.com",
            )

        val captionTracks =
            playerJson
                .optJSONObject("captions")
                ?.optJSONObject("playerCaptionsTracklistRenderer")
                ?.optJSONArray("captionTracks") ?: return null

        if (captionTracks.length() == 0) return null

        var chosenUrl: String? = null
        var chosenLang = ""
        for (i in 0 until captionTracks.length()) {
            val ct = captionTracks.optJSONObject(i) ?: continue
            val baseUrl = ct.optString("baseUrl")
            if (baseUrl.isBlank()) continue
            val kind = ct.optString("kind")
            if (chosenUrl == null || kind != "asr") {
                chosenUrl = baseUrl
                chosenLang =
                    ct.optJSONObject("name")?.optString("simpleText").orEmpty()
                        .ifBlank { ct.optString("languageCode") }
                if (kind != "asr") break
            }
        }
        val rawUrl = chosenUrl ?: return null
        val json3Url = if (rawUrl.contains("fmt=")) rawUrl else "$rawUrl&fmt=json3"

        val capJson = JSONObject(getRaw(json3Url))
        val events = capJson.optJSONArray("events") ?: return null
        val lines = mutableListOf<String>()
        for (i in 0 until events.length()) {
            val segs = events.optJSONObject(i)?.optJSONArray("segs") ?: continue
            val lineBuilder = StringBuilder()
            for (j in 0 until segs.length()) {
                lineBuilder.append(segs.optJSONObject(j)?.optString("utf8").orEmpty())
            }
            val cleaned = lineBuilder.toString().replace("\n", " ").trim()
            if (cleaned.isNotEmpty() && lines.lastOrNull() != cleaned) {
                lines += cleaned
            }
        }
        val fullText = lines.joinToString("\n").trim()
        if (fullText.isBlank()) return null
        val label =
            if (chosenLang.isNotBlank()) "YouTube Captions ($chosenLang)" else "YouTube Captions"
        return LyricsResult(text = fullText, source = label)
    }

    private fun fetchLrcLibLyrics(track: Track): LyricsResult? {
        val cleanTitle = cleanSearchTitle(track.title)
        val cleanArtist =
            track.artist
                .replace(Regex(" - Topic$", RegexOption.IGNORE_CASE), "")
                .trim()
        if (cleanTitle.isBlank()) return null

        val encodedTrack = URLEncoder.encode(cleanTitle, "UTF-8")
        val encodedArtist = URLEncoder.encode(cleanArtist, "UTF-8")

        // 1. Exact lookup if artist is known
        if (cleanArtist.isNotBlank() &&
            cleanArtist != "Local Library" &&
            cleanArtist != "YouTube" &&
            cleanArtist != "SoundCloud"
        ) {
            val durParam = if (track.durationSec > 0) "&duration=${track.durationSec}" else ""
            val getUrl =
                "https://lrclib.net/api/get?track_name=$encodedTrack&artist_name=$encodedArtist$durParam"
            val exactJson = runCatching { JSONObject(getRaw(getUrl)) }.getOrNull()
            extractLrcLibText(exactJson)?.let {
                return LyricsResult(text = it, source = "LRCLIB")
            }
        }

        // 2. Search fallback
        val q = URLEncoder.encode("$cleanTitle $cleanArtist".trim(), "UTF-8")
        val arr = runCatching { JSONArray(getRaw("https://lrclib.net/api/search?q=$q")) }.getOrNull()
            ?: return null
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            extractLrcLibText(item)?.let {
                return LyricsResult(text = it, source = "LRCLIB")
            }
        }
        return null
    }

    private fun extractLrcLibText(json: JSONObject?): String? {
        if (json == null) return null
        val plain = json.optString("plainLyrics").trim()
        if (plain.isNotBlank() && plain != "null") return plain
        val synced = json.optString("syncedLyrics").trim()
        if (synced.isNotBlank() && synced != "null") {
            return synced
                .lineSequence()
                .map { it.replace(Regex("^\\[\\d{2}:\\d{2}(?:\\.\\d{1,3})?]\\s*"), "").trim() }
                .filter { it.isNotEmpty() }
                .joinToString("\n")
                .takeIf { it.isNotBlank() }
        }
        return null
    }

    private fun findLyricsBrowseId(node: Any?): String? {
        when (node) {
            is JSONObject -> {
                val tab = node.optJSONObject("tabRenderer")
                if (tab != null) {
                    val browseId =
                        tab.optJSONObject("endpoint")
                            ?.optJSONObject("browseEndpoint")
                            ?.optString("browseId")
                            .orEmpty()
                    if (browseId.startsWith("MPLYt")) return browseId
                }
                val keys = node.keys()
                while (keys.hasNext()) {
                    val found = findLyricsBrowseId(node.opt(keys.next()))
                    if (found != null) return found
                }
            }
            is JSONArray -> {
                for (i in 0 until node.length()) {
                    val found = findLyricsBrowseId(node.opt(i))
                    if (found != null) return found
                }
            }
        }
        return null
    }

    private fun extractMusicLyricsText(node: Any?): String? {
        when (node) {
            is JSONObject -> {
                val shelf = node.optJSONObject("musicDescriptionShelfRenderer")
                if (shelf != null) {
                    val desc = extractRunsText(shelf.optJSONObject("description"))
                    if (desc.isNotBlank()) return desc
                }
                val timed = node.optJSONObject("timedLyricsRenderer")
                if (timed != null) {
                    val lines = timed.optJSONArray("lyricsData")
                    if (lines != null) {
                        val collected =
                            (0 until lines.length())
                                .mapNotNull { lines.optJSONObject(it)?.optString("lyricLine") }
                                .filter { it.isNotBlank() }
                                .joinToString("\n")
                        if (collected.isNotBlank()) return collected
                    }
                }
                val keys = node.keys()
                while (keys.hasNext()) {
                    val found = extractMusicLyricsText(node.opt(keys.next()))
                    if (found != null) return found
                }
            }
            is JSONArray -> {
                for (i in 0 until node.length()) {
                    val found = extractMusicLyricsText(node.opt(i))
                    if (found != null) return found
                }
            }
        }
        return null
    }

    private fun extractRunsText(obj: JSONObject?): String {
        if (obj == null) return ""
        val simple = obj.optString("simpleText")
        if (simple.isNotBlank()) return simple
        val runs = obj.optJSONArray("runs") ?: return ""
        val sb = StringBuilder()
        for (i in 0 until runs.length()) {
            sb.append(runs.optJSONObject(i)?.optString("text").orEmpty())
        }
        return sb.toString()
    }

    private fun postJson(url: String, body: JSONObject, origin: String): JSONObject {
        val reqBuilder =
            Request.Builder()
                .url(url)
                .post(body.toString().toRequestBody(JSON_MEDIA_TYPE))
                .header("Content-Type", "application/json")
                .header("User-Agent", WEB_USER_AGENT)
                .header("Origin", origin)
                .header("Referer", "$origin/")

        val host = android.net.Uri.parse(url).host.orEmpty()
        cookieStore.buildCookieHeader(host)?.let { cookieHeader ->
            reqBuilder.header("Cookie", cookieHeader)
            cookieStore.buildSapisidHash(origin)?.let { auth ->
                reqBuilder.header("Authorization", auth)
            }
        }
        okHttpClient.newCall(reqBuilder.build()).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful || raw.isBlank()) {
                throw IllegalStateException("HTTP ${resp.code}")
            }
            return JSONObject(raw)
        }
    }

    private fun getRaw(url: String): String {
        val req =
            Request.Builder()
                .url(url)
                .get()
                .header("User-Agent", "PulseStream/1.0 (Android)")
                .build()
        okHttpClient.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful || raw.isBlank()) {
                throw IllegalStateException("HTTP ${resp.code}")
            }
            return raw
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

    companion object {
        private const val TAG = "LyricsExtractor"
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private const val WEB_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

        fun cleanSearchTitle(raw: String): String =
            raw.replace(Regex("\\s*[(\\[](official|lyric|lyrics|audio|video|hd|4k|visualizer|remastered)[^)\\]]*[)\\]]", RegexOption.IGNORE_CASE), "")
                .replace(Regex("\\s+ft\\..*$", RegexOption.IGNORE_CASE), "")
                .replace(Regex("\\s+feat\\..*$", RegexOption.IGNORE_CASE), "")
                .trim()
    }
}
