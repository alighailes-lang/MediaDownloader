package com.mediadownloader

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import java.io.File

data class AppSettings(
    val wifiOnly: Boolean = false,
    val autoPreview: Boolean = false,
    val concurrentDownloads: Int = 1,
    val downloadSubtitles: Boolean = false,
    val subtitleLangs: String = "ar,en",
    val embedAudioMetadata: Boolean = false,
    val crawlExcludePaths: String = "",
    val errorReportingEnabled: Boolean = true
) {
    fun forPlan(isPro: Boolean): AppSettings {
        if (isPro) return this
        return copy(
            concurrentDownloads = 1,
            downloadSubtitles = false
        )
    }

    companion object {
        private const val PREFS = "app_settings"
        private const val KEY_WIFI_ONLY = "wifi_only"
        private const val KEY_AUTO_PREVIEW = "auto_preview"
        private const val KEY_CONCURRENT_DOWNLOADS = "concurrent_downloads"
        private const val KEY_DOWNLOAD_SUBTITLES = "download_subtitles"
        private const val KEY_SUBTITLE_LANGS = "subtitle_langs"
        private const val KEY_EMBED_AUDIO_METADATA = "embed_audio_metadata"
        private const val KEY_CRAWL_EXCLUDE_PATHS = "crawl_exclude_paths"
        private const val KEY_ERROR_REPORTING_ENABLED = "error_reporting_enabled"

        fun isErrorReportingEnabled(context: Context): Boolean {
            return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getBoolean(KEY_ERROR_REPORTING_ENABLED, true)
        }

        fun load(context: Context): AppSettings {
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            return AppSettings(
                wifiOnly = prefs.getBoolean(KEY_WIFI_ONLY, false),
                autoPreview = prefs.getBoolean(KEY_AUTO_PREVIEW, false),
                concurrentDownloads = prefs.getInt(KEY_CONCURRENT_DOWNLOADS, 1).coerceIn(1, 3),
                downloadSubtitles = prefs.getBoolean(KEY_DOWNLOAD_SUBTITLES, false),
                subtitleLangs = prefs.getString(KEY_SUBTITLE_LANGS, "ar,en").orEmpty().ifBlank { "ar,en" },
                embedAudioMetadata = prefs.getBoolean(KEY_EMBED_AUDIO_METADATA, false),
                crawlExcludePaths = prefs.getString(KEY_CRAWL_EXCLUDE_PATHS, "").orEmpty(),
                errorReportingEnabled = prefs.getBoolean(KEY_ERROR_REPORTING_ENABLED, true)
            )
        }

        fun save(context: Context, settings: AppSettings) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putBoolean(KEY_WIFI_ONLY, settings.wifiOnly)
                .putBoolean(KEY_AUTO_PREVIEW, settings.autoPreview)
                .putInt(KEY_CONCURRENT_DOWNLOADS, settings.concurrentDownloads.coerceIn(1, 3))
                .putBoolean(KEY_DOWNLOAD_SUBTITLES, settings.downloadSubtitles)
                .putString(KEY_SUBTITLE_LANGS, settings.subtitleLangs.ifBlank { "ar,en" })
                .putBoolean(KEY_EMBED_AUDIO_METADATA, settings.embedAudioMetadata)
                .putString(KEY_CRAWL_EXCLUDE_PATHS, settings.crawlExcludePaths)
                .putBoolean(KEY_ERROR_REPORTING_ENABLED, settings.errorReportingEnabled)
                .apply()
        }
    }
}

object NetworkStatus {
    fun isWifiConnected(context: Context): Boolean {
        val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return false
        val network = manager.activeNetwork ?: return false
        val capabilities = manager.getNetworkCapabilities(network) ?: return false
        return capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
    }

    fun isOnline(context: Context): Boolean {
        val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return false
        val network = manager.activeNetwork ?: return false
        val capabilities = manager.getNetworkCapabilities(network) ?: return false
        return capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }
}

object CacheCleaner {
    fun clearTempCache(context: Context): Long {
        if (DownloadState.state.value.isRunning) return 0L
        val prefixes = listOf("dl_", "web_", "split_", "offline_view_")
        val targets = context.cacheDir.listFiles()
            ?.filter { it.isDirectory && prefixes.any { prefix -> it.name.startsWith(prefix) } }
            .orEmpty()
        val freed = targets.sumOf { sizeOf(it) }
        targets.forEach { it.deleteRecursively() }
        return freed
    }

    private fun sizeOf(file: File): Long {
        if (!file.exists()) return 0L
        if (file.isFile) return file.length()
        return file.listFiles()?.sumOf { sizeOf(it) } ?: 0L
    }
}
