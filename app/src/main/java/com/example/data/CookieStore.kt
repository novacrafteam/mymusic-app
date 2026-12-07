package com.example.data

import android.content.Context
import android.net.Uri
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import java.security.MessageDigest
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

private val Context.cookieDataStore by preferencesDataStore(name = "pulsestream_prefs")

data class CookieEntry(
    val domain: String,
    val path: String,
    val secure: Boolean,
    val expiresEpochSec: Long,
    val name: String,
    val value: String,
)

data class CookieStatus(
    val isLoaded: Boolean = false,
    val entryCount: Int = 0,
    val label: String = "Guest mode (no cookies)",
)

class CookieStore(private val context: Context) {

    private val rawCookiesKey = stringPreferencesKey("raw_cookies_txt")
    private val cookiesLabelKey = stringPreferencesKey("cookies_file_label")

    @Volatile
    private var cachedEntries: List<CookieEntry> = emptyList()

    val statusFlow: Flow<CookieStatus> =
        context.cookieDataStore.data.map { prefs ->
            val raw = prefs[rawCookiesKey].orEmpty()
            val label = prefs[cookiesLabelKey].orEmpty()
            val entries = parseNetscapeCookies(raw)
            cachedEntries = entries
            if (entries.isEmpty()) {
                CookieStatus(isLoaded = false, entryCount = 0, label = "Guest mode")
            } else {
                CookieStatus(
                    isLoaded = true,
                    entryCount = entries.size,
                    label = label.ifBlank { "cookies.txt (${entries.size})" },
                )
            }
        }

    suspend fun ensureLoaded() {
        if (cachedEntries.isEmpty()) {
            val raw = context.cookieDataStore.data.first()[rawCookiesKey].orEmpty()
            if (raw.isNotBlank()) {
                cachedEntries = parseNetscapeCookies(raw)
            }
        }
    }

    suspend fun importFromUri(uri: Uri, displayName: String?): CookieStatus {
        val raw =
            context.contentResolver.openInputStream(uri)?.use { stream ->
                stream.bufferedReader().readText()
            } ?: throw IllegalArgumentException("Cannot read selected cookies.txt file.")
        return importFromRawText(raw, displayName ?: "cookies.txt")
    }

    suspend fun importFromRawText(rawText: String, label: String = "cookies.txt"): CookieStatus {
        val normalizedText =
            if (parseNetscapeCookies(rawText).isNotEmpty()) {
                rawText
            } else {
                val converted = rawCookieHeaderToNetscape(rawText)
                if (converted.isNotBlank()) converted else rawText
            }
        val parsed = parseNetscapeCookies(normalizedText)
        if (parsed.isEmpty()) {
            throw IllegalArgumentException(
                "No valid YouTube cookies found. Sign in via YouTube or export a Netscape cookies.txt file."
            )
        }
        cachedEntries = parsed
        context.cookieDataStore.edit { prefs ->
            prefs[rawCookiesKey] = normalizedText
            prefs[cookiesLabelKey] = "$label (${parsed.size})"
        }
        return CookieStatus(
            isLoaded = true,
            entryCount = parsed.size,
            label = "$label (${parsed.size})",
        )
    }

    suspend fun importFromCookieHeaders(
        cookieHeaderByDomain: Map<String, String>,
        label: String = "YouTube Sign-In",
    ): CookieStatus {
        val lines = mutableListOf("# Netscape HTTP Cookie File")
        cookieHeaderByDomain.forEach { (domain, header) ->
            lines += cookieHeaderToNetscapeLines(domain, header)
        }
        val netscapeText = lines.joinToString("\n")
        return importFromRawText(netscapeText, label)
    }

    suspend fun clearCookies() {
        cachedEntries = emptyList()
        context.cookieDataStore.edit { prefs ->
            prefs.remove(rawCookiesKey)
            prefs.remove(cookiesLabelKey)
        }
    }

    fun buildCookieHeader(host: String): String? {
        val nowSec = System.currentTimeMillis() / 1000L
        val matching =
            cachedEntries.filter { entry ->
                val domainMatch =
                    host.endsWith(entry.domain.trimStart('.'), ignoreCase = true) ||
                        entry.domain.trimStart('.').equals(host, ignoreCase = true)
                val notExpired = entry.expiresEpochSec == 0L || entry.expiresEpochSec > nowSec
                domainMatch && notExpired
            }
        if (matching.isEmpty()) return null
        return matching.joinToString("; ") { "${it.name}=${it.value}" }
    }

    fun buildSapisidHash(origin: String): String? {
        val sapisid =
            cachedEntries.firstOrNull {
                it.name == "SAPISID" || it.name == "__Secure-3PAPISID"
            }?.value ?: return null
        val timestamp = System.currentTimeMillis() / 1000L
        val payload = "$timestamp $sapisid $origin"
        val digest = MessageDigest.getInstance("SHA-1").digest(payload.toByteArray())
        val hex = digest.joinToString("") { "%02x".format(it) }
        return "SAPISIDHASH ${timestamp}_$hex"
    }

    companion object {
        fun cookieHeaderToNetscapeLines(domain: String, cookieHeader: String): List<String> {
            if (cookieHeader.isBlank()) return emptyList()
            val normalizedDomain = if (domain.startsWith(".")) domain else ".$domain"
            val cleaned = cookieHeader.removePrefix("Cookie:").removePrefix("cookie:").trim()
            return cleaned
                .split(';')
                .mapNotNull { pair ->
                    val trimmed = pair.trim()
                    val eqIdx = trimmed.indexOf('=')
                    if (eqIdx <= 0) return@mapNotNull null
                    val name = trimmed.substring(0, eqIdx).trim()
                    val value = trimmed.substring(eqIdx + 1).trim()
                    if (name.isEmpty()) return@mapNotNull null
                    "$normalizedDomain\tTRUE\t/\tTRUE\t0\t$name\t$value"
                }
        }

        fun rawCookieHeaderToNetscape(rawHeader: String): String {
            val trimmed = rawHeader.trim()
            if (trimmed.isBlank() || trimmed.contains('\t')) return ""
            val ytLines = cookieHeaderToNetscapeLines(".youtube.com", trimmed)
            if (ytLines.isEmpty()) return ""
            return (listOf("# Netscape HTTP Cookie File") + ytLines).joinToString("\n")
        }

        fun parseNetscapeCookies(raw: String): List<CookieEntry> {
            if (raw.isBlank()) return emptyList()
            val result = mutableListOf<CookieEntry>()
            raw.lineSequence().forEach { line ->
                val trimmed = line.trim()
                if (trimmed.isEmpty() || (trimmed.startsWith("#") && !trimmed.startsWith("#HttpOnly_"))) {
                    return@forEach
                }
                val normalized = trimmed.removePrefix("#HttpOnly_")
                val parts = normalized.split('\t')
                if (parts.size >= 7) {
                    val domain = parts[0].trim()
                    if (domain.contains("youtube", ignoreCase = true) ||
                        domain.contains("google", ignoreCase = true)
                    ) {
                        result +=
                            CookieEntry(
                                domain = domain,
                                path = parts[2].trim(),
                                secure = parts[3].equals("TRUE", ignoreCase = true),
                                expiresEpochSec = parts[4].trim().toLongOrNull() ?: 0L,
                                name = parts[5].trim(),
                                value = parts[6].trim(),
                            )
                    }
                }
            }
            return result
        }
    }
}
