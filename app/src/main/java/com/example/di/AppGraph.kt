package com.example.di

import android.content.Context
import com.example.data.CookieStore
import com.example.data.LocalMusicScanner
import com.example.data.LyricsExtractor
import com.example.data.SoundCloudExtractor
import com.example.data.UnifiedMediaProvider
import com.example.data.YouTubeExtractor

object AppGraph {
    @Volatile
    private var initialized = false
    private lateinit var cookieStoreInstance: CookieStore
    private lateinit var soundCloudExtractorInstance: SoundCloudExtractor
    private lateinit var youTubeExtractorInstance: YouTubeExtractor
    private lateinit var unifiedProviderInstance: UnifiedMediaProvider
    private lateinit var localScannerInstance: LocalMusicScanner
    private lateinit var lyricsExtractorInstance: LyricsExtractor

    fun init(context: Context) {
        if (initialized) return
        synchronized(this) {
            if (initialized) return
            val appContext = context.applicationContext
            cookieStoreInstance = CookieStore(appContext)
            soundCloudExtractorInstance = SoundCloudExtractor()
            youTubeExtractorInstance = YouTubeExtractor(cookieStoreInstance)
            unifiedProviderInstance =
                UnifiedMediaProvider(
                    soundCloudExtractor = soundCloudExtractorInstance,
                    youTubeExtractor = youTubeExtractorInstance,
                )
            localScannerInstance = LocalMusicScanner(appContext)
            lyricsExtractorInstance = LyricsExtractor(cookieStoreInstance)
            initialized = true
        }
    }

    fun cookieStore(context: Context): CookieStore {
        init(context)
        return cookieStoreInstance
    }

    fun extractor(context: Context): UnifiedMediaProvider {
        init(context)
        return unifiedProviderInstance
    }

    fun localScanner(context: Context): LocalMusicScanner {
        init(context)
        return localScannerInstance
    }

    fun lyricsExtractor(context: Context): LyricsExtractor {
        init(context)
        return lyricsExtractorInstance
    }
}
