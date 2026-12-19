package com.mediadownloader

import android.content.ContentValues
import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File

class VideoSplitter {
    companion object {
        private const val FIRST_PART_SECONDS = 90L
        private const val NEXT_PART_SECONDS = 70L
        private const val OVERLAP_SECONDS = 10L
        private const val MIN_REMAINDER_SECONDS = 30L
        private const val RELATIVE_FOLDER = "Movies/MediaDownloader_Splits"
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

    fun splitVideo(context: Context, inputFile: File, onProgress: (String) -> Unit = {}): List<Uri> {
        DownloadEngine.init(context)
        val duration = probeDurationSeconds(inputFile)
        val workDir = File(context.cacheDir, "split_${System.currentTimeMillis()}").apply { mkdirs() }

        try {
            if (duration <= FIRST_PART_SECONDS) {
                onProgress("Video is ${duration}s - saving directly")
                val uri = savePart(context, inputFile, inputFile.name)
                inputFile.delete()
                return listOf(uri)
            }

            val segments = buildSegments(duration)
            val baseName = inputFile.nameWithoutExtension
            val outputs = mutableListOf<Uri>()
            var allOk = true

            segments.forEachIndexed { index, (segStart, segEnd) ->
                val partName = "${baseName}_part_${index + 1}.mp4"
                val partFile = File(workDir, partName)
                onProgress("Splitting part ${index + 1}/${segments.size} (${segStart}s -> ${segEnd}s)...")
                val ok = runFfmpeg(context, inputFile, partFile, segStart, segEnd - segStart)
                if (ok && partFile.exists()) {
                    outputs.add(savePart(context, partFile, partName))
                } else {
                    allOk = false
                }
            }

            if (allOk && outputs.size == segments.size) {
                inputFile.delete()
            }
            return outputs
        } finally {
            workDir.deleteRecursively()
        }
    }

    private fun buildSegments(duration: Long): List<Pair<Long, Long>> {
        if (duration <= FIRST_PART_SECONDS) return listOf(0L to duration)
        val segments = mutableListOf<Pair<Long, Long>>()
        segments.add(0L to FIRST_PART_SECONDS)
        var lastEnd = FIRST_PART_SECONDS
        while (lastEnd < duration) {
            val segStart = (lastEnd - OVERLAP_SECONDS).coerceAtLeast(0L)
            val naturalEnd = segStart + NEXT_PART_SECONDS
            if (naturalEnd >= duration) {
                if (duration - lastEnd < MIN_REMAINDER_SECONDS) {
                    val previous = segments.removeAt(segments.lastIndex)
                    segments.add(previous.first to duration)
                } else {
                    segments.add(segStart to duration)
                }
                break
            }
            segments.add(segStart to naturalEnd)
            lastEnd = naturalEnd
        }
        return segments
    }

    private fun runFfmpeg(
        context: Context,
        inputFile: File,
        outputFile: File,
        startSeconds: Long,
        durationSeconds: Long
    ): Boolean {
        return try {
            val ffmpegBin = File(context.applicationInfo.nativeLibraryDir, "libffmpeg.so")
            val ffmpegLibDir = File(
                File(context.noBackupFilesDir, "youtubedl-android/packages/ffmpeg"),
                "usr/lib"
            )
            val command = listOf(
                ffmpegBin.absolutePath,
                "-y",
                "-ss", startSeconds.toString(),
                "-i", inputFile.absolutePath,
                "-t", durationSeconds.toString(),
                "-c:v", "libx264",
                "-preset", "veryfast",
                "-crf", "22",
                "-pix_fmt", "yuv420p",
                "-c:a", "aac",
                "-b:a", "128k",
                "-movflags", "+faststart",
                outputFile.absolutePath
            )
            val process = ProcessBuilder(command)
                .apply {
                    environment()["LD_LIBRARY_PATH"] = ffmpegLibDir.absolutePath
                }
                .redirectErrorStream(true)
                .start()
            process.inputStream.bufferedReader().use { it.readText() }
            process.waitFor() == 0 && outputFile.exists()
        } catch (_: Exception) {
            false
        }
    }

    private fun savePart(context: Context, source: File, displayName: String): Uri {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val collection = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
                put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
                put(MediaStore.MediaColumns.RELATIVE_PATH, RELATIVE_FOLDER)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = context.contentResolver.insert(collection, values)
                ?: throw IllegalStateException("Failed to create MediaStore entry")
            try {
                val out = context.contentResolver.openOutputStream(uri)
                    ?: throw IllegalStateException("Failed to open output stream")
                out.use { output ->
                    source.inputStream().use { input -> input.copyTo(output) }
                }
                values.clear()
                values.put(MediaStore.MediaColumns.IS_PENDING, 0)
                context.contentResolver.update(uri, values, null, null)
            } catch (e: Exception) {
                context.contentResolver.delete(uri, null, null)
                throw e
            }
            return uri
        } else {
            val moviesDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES)
            val targetDir = File(moviesDir, "MediaDownloader_Splits")
            if (!targetDir.exists()) targetDir.mkdirs()
            val target = File(targetDir, displayName)
            source.copyTo(target, overwrite = true)
            StorageHelper.scanFile(context, target)
            return Uri.fromFile(target)
        }
    }
}
