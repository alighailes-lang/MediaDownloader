package com.mediadownloader

import android.media.MediaMetadataRetriever
import android.os.Environment
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import java.io.File
import kotlin.math.min

class VideoSplitter {
    companion object {
        private const val FIRST_PART_SECONDS = 90L
        private const val NEXT_PART_SECONDS = 70L
        private const val OVERLAP_SECONDS = 10L
        private const val MIN_REMAINDER_SECONDS = 30L
    }

    fun getOutputDir(): File {
        val moviesDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES)
        return File(moviesDir, "MediaDownloader_Splits").apply { if (!exists()) mkdirs() }
    }

    fun probeDurationSeconds(file: File): Long {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(file.absolutePath)
            val ms = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            ms / 1000L
        } finally {
            try {
                retriever.release()
            } catch (_: Exception) {
            }
        }
    }

    fun splitVideo(inputFile: File, onProgress: (String) -> Unit = {}): List<File> {
        val outDir = getOutputDir()
        val duration = probeDurationSeconds(inputFile)
        if (duration <= FIRST_PART_SECONDS) {
            val target = File(outDir, inputFile.name)
            inputFile.copyTo(target, overwrite = true)
            inputFile.delete()
            return listOf(target)
        }

        val segments = mutableListOf<Pair<Long, Long>>()
        var start = 0L
        var end = FIRST_PART_SECONDS
        segments.add(start to min(end, duration))

        while (end < duration) {
            start = (end - OVERLAP_SECONDS).coerceAtLeast(0L)
            end = start + NEXT_PART_SECONDS
            val remaining = duration - end
            if (remaining in 1 until MIN_REMAINDER_SECONDS) {
                end = duration
            } else {
                end = min(end, duration)
            }
            segments.add(start to end)
            if (end >= duration) break
        }

        val baseName = inputFile.nameWithoutExtension
        val outputs = mutableListOf<File>()
        var allOk = true

        segments.forEachIndexed { index, (segStart, segEnd) ->
            val partFile = File(outDir, "_part_.mp4")
            val segDuration = segEnd - segStart
            onProgress("Splitting part / (s -> s)...")
            try {
                val request = YoutubeDLRequest(inputFile.absolutePath)
                request.addOption("--download-sections", "*-")
                request.addOption("-o", partFile.absolutePath)
                request.addOption("--force-overwrites")
                YoutubeDL.getInstance().execute(request)
                if (partFile.exists()) {
                    outputs.add(partFile)
                } else {
                    allOk = false
                }
            } catch (_: Exception) {
                allOk = false
            }
        }

        if (allOk && outputs.isNotEmpty()) {
            inputFile.delete()
        }
        return outputs
    }
}
