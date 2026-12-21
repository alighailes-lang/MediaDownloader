package com.mediadownloader

import android.content.ContentValues
import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import kotlinx.coroutines.CancellationException
import java.io.File

class VideoSplitter {
    data class SplitResult(
        val outputs: List<Uri>,
        val totalSegments: Int,
        val failedSegments: List<Int>
    ) {
        val hasFailures: Boolean get() = failedSegments.isNotEmpty()

        fun summary(): String {
            return if (hasFailures) {
                val failedLabel = failedSegments.joinToString(", ") { "#$it" }
                "Split partial: saved ${outputs.size}/$totalSegments part(s); failed segment(s): $failedLabel"
            } else {
                "Split video into ${outputs.size} part(s)"
            }
        }
    }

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

    fun splitVideo(
        context: Context,
        inputFile: File,
        compress: Boolean = false,
        processId: String? = null,
        onProgress: (Float, String) -> Unit = { _, _ -> }
    ): SplitResult {
        DownloadEngine.init(context)
        val duration = probeDurationSeconds(inputFile)
        val workDir = File(context.cacheDir, "split_${System.currentTimeMillis()}").apply { mkdirs() }

        try {
            if (duration <= FIRST_PART_SECONDS) {
                onProgress(0f, "Video is ${duration}s - saving directly")
                val source = if (compress) {
                    onProgress(0.25f, "Compressing video...")
                    val compressed = File(workDir, "${inputFile.nameWithoutExtension}.mp4")
                    if (!runFfmpeg(context, inputFile, compressed, 0L, duration.takeIf { it > 0 }, true, processId)) {
                        if (ActiveProcesses.isCancelled(processId)) throw CancellationException("Cancelled")
                        throw IllegalStateException("FFmpeg compression failed")
                    }
                    compressed
                } else {
                    inputFile
                }
                val uri = savePart(context, source, source.name)
                inputFile.delete()
                onProgress(1f, if (compress) "Video compressed and saved" else "Video saved")
                return SplitResult(listOf(uri), 1, emptyList())
            }

            val segments = buildSegments(duration)
            val baseName = inputFile.nameWithoutExtension
            val outputs = mutableListOf<Uri>()
            val failedSegments = mutableListOf<Int>()
            val total = segments.size

            segments.forEachIndexed { index, (segStart, segEnd) ->
                if (ActiveProcesses.isCancelled(processId)) throw CancellationException("Cancelled")
                val partNumber = index + 1
                val partName = "${baseName}_part_${partNumber}.mp4"
                val partFile = File(workDir, partName)
                onProgress(
                    index.toFloat() / total,
                    "Splitting part $partNumber/$total (${segStart}s -> ${segEnd}s)..."
                )
                var failureReason: String? = null
                val partOk = try {
                    val rendered = runFfmpeg(
                        context,
                        inputFile,
                        partFile,
                        segStart,
                        segEnd - segStart,
                        compress,
                        processId
                    )
                    if (rendered && partFile.exists()) {
                        outputs.add(savePart(context, partFile, partName))
                        true
                    } else {
                        failureReason = "FFmpeg produced no output"
                        false
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    failureReason = e.message ?: "unknown error"
                    false
                }
                if (partOk) {
                    onProgress(partNumber.toFloat() / total, "Saved part $partNumber/$total")
                } else {
                    if (ActiveProcesses.isCancelled(processId)) throw CancellationException("Cancelled")
                    failedSegments.add(partNumber)
                    AppLogger.log("Split part $partNumber/$total failed: ${failureReason ?: "unknown error"}")
                    onProgress(partNumber.toFloat() / total, "Failed part $partNumber/$total")
                }
            }

            if (failedSegments.isEmpty() && outputs.size == total) {
                inputFile.delete()
            }
            return SplitResult(outputs, total, failedSegments)
        } finally {
            workDir.deleteRecursively()
        }
    }

    fun splitVideo(
        context: Context,
        inputFile: File,
        compress: Boolean,
        onProgress: (String) -> Unit
    ): SplitResult = splitVideo(context, inputFile, compress) { _, message ->
        onProgress(message)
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
        durationSeconds: Long?,
        compress: Boolean,
        processId: String?
    ): Boolean {
        if (ActiveProcesses.isCancelled(processId)) return false
        return try {
            val ffmpegBin = File(context.applicationInfo.nativeLibraryDir, "libffmpeg.so")
            val ffmpegLibDir = File(
                File(context.noBackupFilesDir, "youtubedl-android/packages/ffmpeg"),
                "usr/lib"
            )
            val command = mutableListOf(
                ffmpegBin.absolutePath,
                "-y",
                "-ss", startSeconds.toString(),
                "-i", inputFile.absolutePath
            )
            if (durationSeconds != null && durationSeconds > 0) {
                command.add("-t")
                command.add(durationSeconds.toString())
            }
            command.addAll(
                listOf(
                    "-c:v", "libx264",
                    "-preset", "veryfast",
                    "-crf", if (compress) "28" else "22",
                    "-pix_fmt", "yuv420p",
                    "-c:a", "aac",
                    "-b:a", if (compress) "96k" else "128k",
                    "-movflags", "+faststart",
                    outputFile.absolutePath
                )
            )
            val process = ProcessBuilder(command)
                .apply {
                    environment()["LD_LIBRARY_PATH"] = ffmpegLibDir.absolutePath
                }
                .redirectErrorStream(true)
                .start()
            ActiveProcesses.register(processId, process)
            try {
                process.inputStream.bufferedReader().use { it.readText() }
                val completed = process.waitFor() == 0
                completed && !ActiveProcesses.isCancelled(processId) &&
                    outputFile.exists() && outputFile.length() > 0
            } finally {
                ActiveProcesses.unregister(processId, process)
                try {
                    if (process.isAlive) process.destroy()
                } catch (_: Exception) {
                }
            }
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
            val output = if (target.exists()) {
                val dot = displayName.lastIndexOf('.')
                val base = if (dot > 0) displayName.substring(0, dot) else displayName
                val ext = if (dot > 0) displayName.substring(dot + 1) else "mp4"
                StorageHelper.nextSequentialFile(targetDir, base, ext.ifBlank { "mp4" })
            } else {
                target
            }
            source.copyTo(output, overwrite = true)
            StorageHelper.scanFile(context, output)
            return Uri.fromFile(output)
        }
    }
}
