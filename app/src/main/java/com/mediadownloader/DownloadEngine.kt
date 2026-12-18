package com.mediadownloader

class DownloadEngine(
    private val storageDir: java.io.File,
    progressCallback: (DownloadTask) -> Unit = {},
    cancelCallback: (String) -> Unit = {}
) {
    private val ytDl = YoutubeDL.getInstance()
    private val ffmpeg = FFmpeg.getInstance()
    private val aria2c = Aria2c.getInstance("0.17.4")

    init {
        ytDl.initialize()
        ffmpeg.initialize()
        aria2c.initialize()
        java.io.File(System.getProperty("user.dir"), "Documents/MediaDownloader_WebPages").mkdirs()
    }

    fun startDownload(task: DownloadTask) {
        val mode = task.mode
        val url = task.url

        val outputDir = when (mode) {
            DownloadMode.TIKTOK_BEST -> File(storageDir, "Movies/MediaDownloader_TikTok")
            DownloadMode.TIKTOK_SPLIT -> File(storageDir, "Movies/MediaDownloader_Splits")
            DownloadMode.TIKTOK_PREPARE -> File(storageDir, "Movies/MediaDownloader_Videos")
            DownloadMode.TIKTOK_MP3 -> File(storageDir, "Music/MediaDownloader_Music")
            DownloadMode.YOUTUBE_BEST -> File(storageDir, "Movies/MediaDownloader_Videos")
            DownloadMode.YOUTUBE_RESOLUTION -> File(storageDir, "Movies/MediaDownloader_Videos")
            DownloadMode.YOUTUBE_MP3 -> File(storageDir, "Music/MediaDownloader_Music")
            DownloadMode.YOUTUBE_M4A -> File(storageDir, "Music/MediaDownloader_Music")
            DownloadMode.YOUTUBE_PLAYLIST -> File(storageDir, "Movies/MediaDownloader_Playlists")
            DownloadMode.YOUTUBE_TRIM -> File(storageDir, "Movies/MediaDownloader_Videos")
            DownloadMode.YOUTUBE_THUMBNAIL -> File(storageDir, "Pictures/MediaDownloader_Thumbs")
            DownloadMode.YOUTUBE_COMPRESS -> File(storageDir, "Movies/MediaDownloader_Videos")
            DownloadMode.YOUTUBE_REDOWNLOAD -> File(storageDir, "Movies/MediaDownloader_Videos")
            DownloadMode.WEBPAGE_COMPLETE -> File(storageDir, "Documents/MediaDownloader_WebPages")
            DownloadMode.WEBPAGE_HTML_ONLY -> File(storageDir, "Documents/MediaDownloader_WebPages")
            DownloadMode.BATCH -> storageDir
            else -> storageDir
        }

        outputDir.mkdirs()

        val effectiveUrl = when {
            url.contains("tiktok.com") -> {
                aria2c.skip = true
                ytDl.extractInfo(url)
            }
            else -> {
                aria2c.skip = false
                applyAria2cArgs(url, aria2c)
                url
            }
        }

        ytDl.download(
            effectiveUrl,
            outputDir.absolutePath,
            { task.progressCallback(it) },
            { task.cancelCallback(it.id) }
        )
    }

    private fun applyAria2cArgs(url: String, aria2c: Aria2c) {
        aria2c.addArgs(
            "-x8",
            "-s8",
            "-k1M",
            "--async-dns=true",
            "--async-dns-server=1.1.1.1,8.8.8.8"
        )
    }

    fun cancelById(taskId: String) {
        ytDl.cancel(taskId)
        aria2c.cancel(taskId)
    }

    fun updateYoutubeDL() {
        ytDl.updateYoutubeDL()
    }
}