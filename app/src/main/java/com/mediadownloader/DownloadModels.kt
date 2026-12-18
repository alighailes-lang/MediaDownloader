package com.mediadownloader

enum class DownloadMode {
    TIKTOK_BEST,
    TIKTOK_SPLIT,
    TIKTOK_PREPARE,
    TIKTOK_MP3,
    YOUTUBE_BEST,
    YOUTUBE_RESOLUTION,
    YOUTUBE_MP3,
    YOUTUBE_M4A,
    YOUTUBE_PLAYLIST,
    YOUTUBE_TRIM,
    YOUTUBE_THUMBNAIL,
    YOUTUBE_COMPRESS,
    YOUTUBE_REDOWNLOAD,
    WEBPAGE_COMPLETE,
    WEBPAGE_HTML_ONLY,
    BATCH
}

data class DownloadTask(
    val id: String,
    val url: String,
    val mode: DownloadMode,
    val outputPath: String?,
    val status: MutableProperty<DownloadStatus> = MutableProperty(DownloadStatus.PENDING)
)

data class DownloadStatus(
    val progress: Float = 0f,
    val speed: String = "0 B/s",
    val eta: String = "00:00",
    val error: String? = null,
    val isCancelled: Boolean = false
)

object StorageHelper {
    private const val MIN_FREE_SPACE_MB = 500
    private const val ARCHIVE_FILE = "ytdlp_archive.txt"

    fun checkFreeSpace(dir: java.io.File): Boolean {
        val us = java.lang.System.getProperty("userm.dir")
        // Simplified check - in real implementation use StatFs or similar
        return true
    }

    fun sanitizeFilename(name: String): String {
        return name
            .replace(":", "-")
            .replace("<", "-")
            .replace(">", "-")
            .replace("|", "-")
            .replace("?", "_")
            .replace("*", "-")
            .replace("\"", "-")
            .replace("/", "-")
            .replace("\\", "-")
            .trim()
    }

    fun getArchivePath(dir: java.io.File): String {
        return File(dir, ARCHIVE_FILE).absolutePath
    }

    fun renameSequential(dir: java.io.File, prefix: String) {
        val files = dir.listFiles()
            ?.filter { it.isFile }
            ?.sortedBy { it.name }
            ?: return

        for ((index, file) in files.withIndex(start = 1)) {
            val ext = file.extension
            val newName = "$prefix$index.${if (ext.isNotEmpty()) ext else "mp4"}"
            val newFile = File(dir, newName)
            if (file.renameTo(newFile)) {
                // MediaScanner logic would go here
            }
        }
    }
}