package com.example.data

import android.content.Context
import android.content.Intent
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Log
import com.example.model.Track
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

data class LocalScanResult(
    val folderName: String,
    val tracks: List<Track>,
)

class LocalMusicScanner(private val context: Context) {

    suspend fun scanFolder(treeUri: Uri): LocalScanResult =
        withContext(Dispatchers.IO) {
            runCatching {
                context.contentResolver.takePersistableUriPermission(
                    treeUri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION,
                )
            }

            val rootDocId = DocumentsContract.getTreeDocumentId(treeUri)
            val folderName = resolveFolderDisplayName(treeUri, rootDocId)
            val discovered = mutableListOf<Track>()

            scanDirectoryRecursive(
                treeUri = treeUri,
                parentDocId = rootDocId,
                depth = 0,
                maxDepth = 5,
                out = discovered,
            )

            LocalScanResult(
                folderName = folderName,
                tracks = discovered.sortedBy { it.title.lowercase() },
            )
        }

    private fun resolveFolderDisplayName(treeUri: Uri, rootDocId: String): String {
        val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, rootDocId)
        val queried =
            runCatching {
                context.contentResolver.query(
                    docUri,
                    arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME),
                    null,
                    null,
                    null,
                )?.use { cursor ->
                    if (cursor.moveToFirst()) cursor.getString(0) else null
                }
            }.getOrNull()
        return queried?.takeIf { it.isNotBlank() }
            ?: rootDocId.substringAfterLast(':').substringAfterLast('/').ifBlank { "Local Folder" }
    }

    private fun scanDirectoryRecursive(
        treeUri: Uri,
        parentDocId: String,
        depth: Int,
        maxDepth: Int,
        out: MutableList<Track>,
    ) {
        if (depth > maxDepth || out.size >= 500) return
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
        val projection =
            arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
            )

        runCatching {
            context.contentResolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
                val idIdx = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                val nameIdx =
                    cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                val mimeIdx = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_MIME_TYPE)

                while (cursor.moveToNext() && out.size < 500) {
                    val docId = cursor.getString(idIdx) ?: continue
                    val displayName = cursor.getString(nameIdx).orEmpty()
                    val mimeType = cursor.getString(mimeIdx).orEmpty()

                    if (mimeType == DocumentsContract.Document.MIME_TYPE_DIR) {
                        scanDirectoryRecursive(treeUri, docId, depth + 1, maxDepth, out)
                    } else if (isSupportedAudioFile(displayName, mimeType)) {
                        val fileUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
                        out += extractTrackMetadata(fileUri, displayName, mimeType)
                    }
                }
            }
        }.onFailure { err ->
            Log.w(TAG, "Failed to scan directory $parentDocId: ${err.message}")
        }
    }

    private fun extractTrackMetadata(
        fileUri: Uri,
        displayName: String,
        mimeType: String,
    ): Track {
        val idHash = sha1Hex(fileUri.toString()).take(16)
        val trackId = "local_$idHash"
        val fallbackTitle = displayName.substringBeforeLast('.').ifBlank { "Local Track" }
        val ext = displayName.substringAfterLast('.', "").uppercase()
        val formatLabel =
            when {
                ext == "FLAC" || mimeType.contains("flac", ignoreCase = true) -> "FLAC"
                else -> "MP3"
            }

        var title = fallbackTitle
        var artist = "Local Library"
        var durationSec = 0L
        var codecBadge = formatLabel
        var coverUriString = ""

        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(context, fileUri)
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE)
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?.let { title = it }

            val rawArtist =
                retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST)
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() }
                    ?: retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUMARTIST)
                        ?.trim()
                        ?.takeIf { it.isNotEmpty() }
            if (rawArtist != null) {
                artist = rawArtist
            }

            val durationMs =
                retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                    ?.toLongOrNull() ?: 0L
            durationSec = (durationMs / 1000L).coerceAtLeast(0L)

            val bitrate =
                retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITRATE)
                    ?.toLongOrNull() ?: 0L
            if (bitrate > 0L) {
                codecBadge = "$formatLabel ${bitrate / 1000} kbps"
            }

            val artBytes = retriever.embeddedPicture
            if (artBytes != null && artBytes.isNotEmpty()) {
                coverUriString = cacheEmbeddedArtwork(idHash, artBytes)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Metadata read failed for $displayName: ${e.message}")
        } finally {
            runCatching { retriever.release() }
        }

        return Track(
            videoId = trackId,
            title = title,
            artist = artist,
            durationSec = durationSec,
            webpageUrl = fileUri.toString(),
            thumbnailUrl = coverUriString,
            audioCodecLabel = codecBadge,
            isLocal = true,
            localUri = fileUri.toString(),
        )
    }

    private fun cacheEmbeddedArtwork(idHash: String, bytes: ByteArray): String {
        val dir = File(context.cacheDir, "local_covers").apply { mkdirs() }
        val file = File(dir, "$idHash.jpg")
        if (!file.exists()) {
            runCatching { file.writeBytes(bytes) }
        }
        return if (file.exists()) Uri.fromFile(file).toString() else ""
    }

    companion object {
        private const val TAG = "LocalMusicScanner"

        fun isSupportedAudioFile(displayName: String, mimeType: String): Boolean {
            val lowerName = displayName.lowercase()
            val lowerMime = mimeType.lowercase()
            return lowerName.endsWith(".mp3") ||
                lowerName.endsWith(".flac") ||
                lowerMime == "audio/mpeg" ||
                lowerMime == "audio/mp3" ||
                lowerMime == "audio/flac" ||
                lowerMime == "audio/x-flac"
        }

        private fun sha1Hex(input: String): String {
            val digest = MessageDigest.getInstance("SHA-1").digest(input.toByteArray())
            return digest.joinToString("") { "%02x".format(it) }
        }
    }
}
