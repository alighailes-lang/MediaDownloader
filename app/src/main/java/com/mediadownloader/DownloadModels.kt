package com.mediadownloader

import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Environment
import android.os.StatFs
import java.io.File

enum class DuplicatePolicy {
    RENAME,
    SKIP,
    OVERWRITE
}

data class DownloadedOutput(
    val uri: Uri,
    val displayName: String,
    val sizeBytes: Long
)

data class DownloadResult(
    val title: String,
    val outputs: List<DownloadedOutput>,
    val skipped: Int,
    val warnings: List<String> = emptyList()
)

data class QueueItem(
    val id: String,
    val url: String,
    val status: String = STATUS_PENDING,
    val progress: Float = 0f,
    val error: String = ""
) {
    companion object {
        const val STATUS_PENDING = "PENDING"
        const val STATUS_RUNNING = "RUNNING"
        const val STATUS_COMPLETED = "COMPLETED"
        const val STATUS_FAILED = "FAILED"
        const val STATUS_CANCELLED = "CANCELLED"

        fun isTerminal(status: String): Boolean {
            return status == STATUS_COMPLETED ||
                status == STATUS_FAILED ||
                status == STATUS_CANCELLED
        }
    }
}

enum class DownloadMode {
    TIKTOK_BEST,
    TIKTOK_SPLIT,
    VIDEO_SPLIT,
    YOUTUBE_BEST,
    YOUTUBE_MP3,
    YOUTUBE_M4A,
    AUDIO_MP3,
    AUDIO_M4A,
    FACEBOOK_BEST,
    THUMBNAIL,
    WEBPAGE_COMPLETE,
    WEBPAGE_HTML,
    WEBPAGE_CRAWL
}

enum class DownloadStatus {
    PENDING,
    RUNNING,
    COMPLETED,
    FAILED,
    CANCELLED
}

data class DownloadTask(
    val url: String,
    val mode: DownloadMode = DownloadMode.YOUTUBE_BEST,
    var status: DownloadStatus = DownloadStatus.PENDING,
    var progress: Float = 0f,
    var message: String = ""
)

object StorageHelper {
    private const val MIN_FREE_BYTES = 500L * 1024L * 1024L
    private const val MIN_DOWNLOAD_BYTES = 150L * 1024L * 1024L

    fun hasEnoughSpace(dir: File = Environment.getExternalStorageDirectory()): Boolean {
        return availableBytes(dir) >= MIN_FREE_BYTES
    }

    fun availableDownloadBytes(): Long {
        return availableBytes(Environment.getExternalStorageDirectory())
    }

    fun hasDownloadSpace(): Boolean {
        return availableDownloadBytes() >= MIN_DOWNLOAD_BYTES
    }

    private fun availableBytes(dir: File): Long {
        return try {
            val stat = StatFs(dir.absolutePath)
            stat.availableBytes
        } catch (_: Exception) {
            0L
        }
    }

    fun sanitizeFilename(name: String): String {
        return name
            .replace(Regex("""[\\/:*?"<>|\s]+"""), "_")
            .trim('_')
            .take(80)
            .ifBlank { "video" }
    }

    fun scanFile(context: Context, file: File) {
        MediaScannerConnection.scanFile(
            context,
            arrayOf(file.absolutePath),
            null,
            null
        )
    }

    fun nextSequentialFile(dir: File, prefix: String = "video", ext: String = "mp4"): File {
        if (!dir.exists()) dir.mkdirs()
        var index = 1
        while (File(dir, "${prefix}_$index.$ext").exists()) {
            index++
        }
        return File(dir, "${prefix}_$index.$ext")
    }
}
