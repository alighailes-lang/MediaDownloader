package com.mediadownloader

import android.content.Context
import android.os.Environment
import com.yausername.aria2c.Aria2c
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import java.io.File

object DownloadEngine {
    private var initialized = false

    fun init(context: Context) {
        if (initialized) return
        try {
            YoutubeDL.getInstance().init(context.applicationContext)
            FFmpeg.getInstance().init(context.applicationContext)
            Aria2c.getInstance().init(context.applicationContext)
            initialized = true
        } catch (e: Exception) {
            AppLogger.log("Init error: ${e.message}")
        }
    }

    fun getOutputDir(context: Context, mode: DownloadMode): File {
        val baseMovies = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES)
        val baseMusic = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC)
        val preferred = when (mode) {
            DownloadMode.TIKTOK_BEST, DownloadMode.TIKTOK_SPLIT -> File(baseMovies, "MediaDownloader_TikTok")
            DownloadMode.YOUTUBE_MP3, DownloadMode.YOUTUBE_M4A -> File(baseMusic, "MediaDownloader_Music")
            DownloadMode.FACEBOOK_BEST -> File(baseMovies, "MediaDownloader_Social")
            else -> File(baseMovies, "MediaDownloader_Videos")
        }
        return if (preferred.exists() || preferred.mkdirs()) {
            preferred
        } else {
            val fallback = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: context.filesDir
            fallback.apply { if (!exists()) mkdirs() }
        }
    }

    fun download(
        context: Context,
        url: String,
        mode: DownloadMode,
        processId: String,
        onProgress: (Float, String) -> Unit
    ) {
        init(context)
        val outDir = getOutputDir(context, mode)
        val isTikTok = url.contains("tiktok.com", ignoreCase = true)

        fun buildRequest(useAria2c: Boolean, fallbackM3u8: Boolean): YoutubeDLRequest {
            val req = YoutubeDLRequest(url)
            req.addOption("-P", outDir.absolutePath)
            req.addOption("-o", "%(title).80s.%(ext)s")
            req.addOption("--no-mtime")
            req.addOption("--restrict-filenames")
            if (mode == DownloadMode.YOUTUBE_MP3) {
                req.addOption("-x")
                req.addOption("--audio-format", "mp3")
            } else if (fallbackM3u8) {
                req.addOption("-f", "b[protocol^=m3u8]/best")
            }
            if (useAria2c && !isTikTok) {
                req.addOption("--downloader", "aria2c")
                req.addOption("--downloader-args", "aria2c:-x8 -s8 -k1M --async-dns=true --async-dns-server=1.1.1.1,8.8.8.8")
            }
            return req
        }

        try {
            YoutubeDL.getInstance().execute(buildRequest(useAria2c = !isTikTok, fallbackM3u8 = false), processId) { progress, _, line ->
                onProgress((progress / 100f).coerceIn(0f, 1f), line)
            }
        } catch (e: Exception) {
            val msg = e.message.orEmpty()
            AppLogger.log("Primary download failed: $msg")
            if (msg.contains("410") || msg.contains("Gone", ignoreCase = true)) {
                YoutubeDL.getInstance().execute(buildRequest(useAria2c = false, fallbackM3u8 = true), processId) { progress, _, line ->
                    onProgress((progress / 100f).coerceIn(0f, 1f), line)
                }
            } else if (!isTikTok) {
                YoutubeDL.getInstance().execute(buildRequest(useAria2c = false, fallbackM3u8 = false), processId) { progress, _, line ->
                    onProgress((progress / 100f).coerceIn(0f, 1f), line)
                }
            } else {
                throw e
            }
        }
    }

    fun cancel(processId: String) {
        try {
            YoutubeDL.getInstance().destroyProcessById(processId)
        } catch (_: Exception) {
        }
    }

    fun updateYoutubeDL(context: Context) {
        init(context)
        YoutubeDL.getInstance().updateYoutubeDL(context.applicationContext)
    }
}
