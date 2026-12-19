package com.mediadownloader

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.yausername.aria2c.Aria2c
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import java.io.File

object DownloadEngine {
    @Volatile
    private var initialized = false

    private val goneRegex = Regex("""\b410\b""")

    @Synchronized
    fun init(context: Context) {
        if (initialized) return
        YoutubeDL.getInstance().init(context.applicationContext)
        FFmpeg.getInstance().init(context.applicationContext)
        Aria2c.getInstance().init(context.applicationContext)
        initialized = true
    }

    private fun getTempDir(context: Context, processId: String): File {
        val dir = File(context.cacheDir, "dl_$processId")
        if (dir.exists()) dir.deleteRecursively()
        dir.mkdirs()
        return dir
    }

    private fun getRelativeFolder(mode: DownloadMode): String {
        return when (mode) {
            DownloadMode.TIKTOK_BEST, DownloadMode.TIKTOK_SPLIT -> "${Environment.DIRECTORY_MOVIES}/MediaDownloader_TikTok"
            DownloadMode.YOUTUBE_MP3, DownloadMode.YOUTUBE_M4A -> "${Environment.DIRECTORY_MUSIC}/MediaDownloader_Music"
            DownloadMode.FACEBOOK_BEST -> "${Environment.DIRECTORY_MOVIES}/MediaDownloader_Social"
            else -> "${Environment.DIRECTORY_MOVIES}/MediaDownloader_Videos"
        }
    }

    private fun saveToGallery(context: Context, file: File, mode: DownloadMode) {
        val isAudio = mode == DownloadMode.YOUTUBE_MP3 || mode == DownloadMode.YOUTUBE_M4A
        val relativePath = getRelativeFolder(mode)
        val mimeType = when (file.extension.lowercase()) {
            "mp3" -> "audio/mpeg"
            "m4a" -> "audio/mp4"
            "webm" -> if (isAudio) "audio/webm" else "video/webm"
            else -> "video/mp4"
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val collection = if (isAudio) {
                MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            } else {
                MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            }
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, file.name)
                put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
                put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = context.contentResolver.insert(collection, values)
                ?: throw IllegalStateException("Failed to create MediaStore entry")
            try {
                val out = context.contentResolver.openOutputStream(uri)
                    ?: throw IllegalStateException("Failed to open output stream")
                out.use { output ->
                    file.inputStream().use { input -> input.copyTo(output) }
                }
                values.clear()
                values.put(MediaStore.MediaColumns.IS_PENDING, 0)
                context.contentResolver.update(uri, values, null, null)
            } catch (e: Exception) {
                context.contentResolver.delete(uri, null, null)
                throw e
            }
        } else {
            val base = Environment.getExternalStoragePublicDirectory(
                if (isAudio) Environment.DIRECTORY_MUSIC else Environment.DIRECTORY_MOVIES
            )
            val targetDir = File(base, relativePath.substringAfter('/'))
            if (!targetDir.exists()) targetDir.mkdirs()
            val target = File(targetDir, file.name)
            file.copyTo(target, overwrite = true)
            StorageHelper.scanFile(context, target)
        }
    }

    private fun qualityFormat(mode: DownloadMode, quality: String): String? {
        val height = when (quality) {
            "1080p" -> 1080
            "720p" -> 720
            "480p" -> 480
            else -> return null
        }
        val isVideoMode = when (mode) {
            DownloadMode.TIKTOK_BEST,
            DownloadMode.TIKTOK_SPLIT,
            DownloadMode.YOUTUBE_BEST,
            DownloadMode.FACEBOOK_BEST -> true
            else -> false
        }
        if (!isVideoMode) return null
        return "bv*[height=$height]+ba/b[height=$height]/bv*+ba/b"
    }

    fun download(
        context: Context,
        url: String,
        mode: DownloadMode,
        processId: String,
        quality: String = "Best",
        allowPlaylist: Boolean = false,
        onProgress: (Float, String) -> Unit
    ) {
        init(context)
        val tempDir = getTempDir(context, processId)
        val isTikTok = url.contains("tiktok.com", ignoreCase = true)

        fun buildRequest(useAria2c: Boolean, fallbackM3u8: Boolean): YoutubeDLRequest {
            val req = YoutubeDLRequest(url)
            req.addOption("-P", tempDir.absolutePath)
            req.addOption("-o", "%(title).60s.%(ext)s")
            req.addOption("--no-mtime")
            req.addOption("--restrict-filenames")
            if (!allowPlaylist) {
                req.addOption("--no-playlist")
            }
            if (mode == DownloadMode.YOUTUBE_MP3) {
                req.addOption("-x")
                req.addOption("--audio-format", "mp3")
            } else if (mode == DownloadMode.YOUTUBE_M4A) {
                req.addOption("-x")
                req.addOption("--audio-format", "m4a")
            }
            if (fallbackM3u8) {
                req.addOption("-f", "b[protocol^=m3u8]/best")
            } else {
                qualityFormat(mode, quality)?.let { req.addOption("-f", it) }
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
        } catch (e: YoutubeDL.CanceledException) {
            throw e
        } catch (e: Exception) {
            val msg = e.message.orEmpty()
            AppLogger.log("Primary download failed: $msg")
            if (goneRegex.containsMatchIn(msg)) {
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

        val downloaded = tempDir.listFiles()?.filter { it.isFile && !it.name.endsWith(".part") && !it.name.endsWith(".tmp") }.orEmpty()
        if (downloaded.isEmpty()) {
            throw IllegalStateException("No output file was created")
        }
        if (mode == DownloadMode.TIKTOK_SPLIT) {
            val splitter = VideoSplitter()
            var totalParts = 0
            downloaded.forEach { file ->
                val parts = splitter.splitVideo(context, file) { message ->
                    onProgress(0.99f, message)
                }
                if (parts.isEmpty()) {
                    throw IllegalStateException("Video splitting produced no output")
                }
                totalParts += parts.size
            }
            onProgress(1f, "Split video into $totalParts part(s)")
        } else {
            downloaded.forEach { file ->
                saveToGallery(context, file, mode)
            }
        }
        tempDir.deleteRecursively()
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
