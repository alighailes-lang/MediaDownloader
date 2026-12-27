package com.mediadownloader

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.yausername.aria2c.Aria2c
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.CancellationException
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap

internal object ActiveProcesses {
    private val processes = ConcurrentHashMap<String, MutableSet<Process>>()
    private val cancelled = ConcurrentHashMap.newKeySet<String>()

    fun reset(processId: String) {
        cancelled.remove(processId)
    }

    fun isCancelled(processId: String?): Boolean {
        return processId != null && processId in cancelled
    }

    fun register(processId: String?, process: Process) {
        if (processId == null) return
        processes.computeIfAbsent(processId) { ConcurrentHashMap.newKeySet<Process>() }.add(process)
    }

    fun unregister(processId: String?, process: Process) {
        if (processId == null) return
        val active = processes[processId] ?: return
        active.remove(process)
        if (active.isEmpty()) processes.remove(processId, active)
    }

    fun cancel(processId: String) {
        cancelled.add(processId)
        processes.remove(processId)?.forEach { process ->
            try {
                process.destroy()
            } catch (_: Exception) {
            }
        }
    }
}

data class PreviewInfo(
    val title: String,
    val durationSeconds: Long?,
    val uploader: String,
    val site: String,
    val heights: List<Int>
)

object DownloadEngine {
    @Volatile
    private var initialized = false

    private val goneRegex = Regex("""(?i)\b(?:http\s+error\s+410|410\s+gone|status\s*410)\b""")
    private val imageExtensions = setOf("jpg", "jpeg", "png", "webp")
    private val subtitleExtensions = setOf("vtt", "srt", "ass", "ssa", "lrc")
    private val audioExtensions = setOf("mp3", "m4a", "m4v", "aac", "opus", "ogg", "wav", "flac", "webm")
    private const val DOWNLOAD_PROGRESS_CEILING = 0.9f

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
        return when {
            isAudioMode(mode) -> "${Environment.DIRECTORY_MUSIC}/MediaDownloader_Music"
            mode == DownloadMode.TIKTOK_BEST || mode == DownloadMode.TIKTOK_SPLIT ->
                "${Environment.DIRECTORY_MOVIES}/MediaDownloader_TikTok"
            mode == DownloadMode.FACEBOOK_BEST -> "${Environment.DIRECTORY_MOVIES}/MediaDownloader_Social"
            else -> "${Environment.DIRECTORY_MOVIES}/MediaDownloader_Videos"
        }
    }

    private fun resolvePreQTarget(
        dir: File,
        displayName: String,
        duplicatePolicy: DuplicatePolicy
    ): File? {
        val original = File(dir, displayName)
        if (!original.exists()) return original
        return when (duplicatePolicy) {
            DuplicatePolicy.SKIP -> null
            DuplicatePolicy.OVERWRITE -> original
            DuplicatePolicy.RENAME -> {
                val dot = displayName.lastIndexOf('.')
                val base = if (dot > 0) displayName.substring(0, dot) else displayName
                val ext = if (dot > 0) displayName.substring(dot + 1) else "mp4"
                StorageHelper.nextSequentialFile(dir, base, ext.ifBlank { "mp4" })
            }
        }
    }

    private fun findMediaUri(
        context: Context,
        collection: Uri,
        displayName: String,
        relativePath: String
    ): Uri? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        return try {
            val projection = arrayOf(MediaStore.MediaColumns._ID)
            val normalizedPath = relativePath.trimEnd('/') + "/"
            val selection = "${MediaStore.MediaColumns.DISPLAY_NAME} = ? AND " +
                "${MediaStore.MediaColumns.RELATIVE_PATH} = ?"
            val args = arrayOf(displayName, normalizedPath)
            context.contentResolver.query(collection, projection, selection, args, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    ContentUris.withAppendedId(collection, cursor.getLong(0))
                } else {
                    null
                }
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun resolveQDisplayName(
        context: Context,
        collection: Uri,
        relativePath: String,
        originalName: String,
        duplicatePolicy: DuplicatePolicy
    ): String? {
        val existing = findMediaUri(context, collection, originalName, relativePath)
        if (existing == null) return originalName
        return when (duplicatePolicy) {
            DuplicatePolicy.SKIP -> null
            DuplicatePolicy.OVERWRITE -> {
                try {
                    context.contentResolver.delete(existing, null, null)
                } catch (_: Exception) {
                }
                originalName
            }
            DuplicatePolicy.RENAME -> {
                val dot = originalName.lastIndexOf('.')
                val base = if (dot > 0) originalName.substring(0, dot) else originalName
                val ext = if (dot > 0) originalName.substring(dot) else ""
                var index = 1
                var candidate = "${base}_$index$ext"
                while (findMediaUri(context, collection, candidate, relativePath) != null) {
                    index++
                    candidate = "${base}_$index$ext"
                }
                candidate
            }
        }
    }

    private fun queryDisplayName(context: Context, uri: Uri, fallback: String): String {
        return try {
            context.contentResolver.query(
                uri,
                arrayOf(MediaStore.MediaColumns.DISPLAY_NAME),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    cursor.getString(0)?.takeIf { it.isNotBlank() } ?: fallback
                } else {
                    fallback
                }
            } ?: fallback
        } catch (_: Exception) {
            fallback
        }
    }

    private fun describeSavedUri(context: Context, uri: Uri): DownloadedOutput {
        var name = uri.lastPathSegment ?: "output"
        var size = 0L
        try {
            context.contentResolver.query(
                uri,
                arrayOf(MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.SIZE),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    cursor.getString(0)?.takeIf { it.isNotBlank() }?.let { name = it }
                    val sizeIndex = cursor.getColumnIndex(MediaStore.MediaColumns.SIZE)
                    if (sizeIndex >= 0 && !cursor.isNull(sizeIndex)) {
                        size = cursor.getLong(sizeIndex)
                    }
                }
            }
        } catch (_: Exception) {
        }
        if (size <= 0L) {
            try {
                if (uri.scheme == "file") {
                    val file = File(uri.path.orEmpty())
                    if (file.exists()) size = file.length()
                } else {
                    context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { descriptor ->
                        if (descriptor.length >= 0L) size = descriptor.length
                    }
                }
            } catch (_: Exception) {
            }
        }
        return DownloadedOutput(uri, name, size)
    }

    private fun saveToGallery(
        context: Context,
        file: File,
        mode: DownloadMode,
        duplicatePolicy: DuplicatePolicy,
        displayName: String = file.name
    ): DownloadedOutput? {
        val isAudio = isAudioMode(mode)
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
            val resolvedName = resolveQDisplayName(
                context,
                collection,
                relativePath,
                displayName,
                duplicatePolicy
            ) ?: return null
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, resolvedName)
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
            return DownloadedOutput(
                uri,
                queryDisplayName(context, uri, resolvedName),
                file.length()
            )
        } else {
            val base = Environment.getExternalStoragePublicDirectory(
                if (isAudio) Environment.DIRECTORY_MUSIC else Environment.DIRECTORY_MOVIES
            )
            val targetDir = File(base, relativePath.substringAfter('/'))
            if (!targetDir.exists()) targetDir.mkdirs()
            val target = resolvePreQTarget(targetDir, displayName, duplicatePolicy) ?: return null
            file.copyTo(target, overwrite = true)
            StorageHelper.scanFile(context, target)
            return DownloadedOutput(Uri.fromFile(target), target.name, target.length())
        }
    }

    private fun isVideoMode(mode: DownloadMode): Boolean {
        return when (mode) {
            DownloadMode.TIKTOK_BEST,
            DownloadMode.TIKTOK_SPLIT,
            DownloadMode.VIDEO_SPLIT,
            DownloadMode.YOUTUBE_BEST,
            DownloadMode.FACEBOOK_BEST -> true
            else -> false
        }
    }

    private fun isSplitMode(mode: DownloadMode): Boolean {
        return mode == DownloadMode.TIKTOK_SPLIT || mode == DownloadMode.VIDEO_SPLIT
    }

    private fun isAudioMode(mode: DownloadMode): Boolean {
        return mode == DownloadMode.YOUTUBE_MP3 || mode == DownloadMode.YOUTUBE_M4A ||
            mode == DownloadMode.AUDIO_MP3 || mode == DownloadMode.AUDIO_M4A
    }

    private fun isDesiredOutput(mode: DownloadMode, file: File): Boolean {
        val extension = file.extension.lowercase()
        if (extension in subtitleExtensions) return false
        return when {
            mode == DownloadMode.THUMBNAIL -> extension in imageExtensions
            isAudioMode(mode) -> extension in audioExtensions
            isVideoMode(mode) || isSplitMode(mode) -> extension !in imageExtensions
            else -> true
        }
    }

    private fun audioFormat(mode: DownloadMode): String? {
        return when (mode) {
            DownloadMode.YOUTUBE_MP3, DownloadMode.AUDIO_MP3 -> "mp3"
            DownloadMode.YOUTUBE_M4A, DownloadMode.AUDIO_M4A -> "m4a"
            else -> null
        }
    }

    private fun downloadProgress(percent: Float): Float {
        return (percent / 100f).coerceIn(0f, 1f) * DOWNLOAD_PROGRESS_CEILING
    }

    private fun qualityFormat(mode: DownloadMode, quality: String): String? {
        val height = when (quality) {
            "1080p" -> 1080
            "720p" -> 720
            "480p" -> 480
            else -> return null
        }
        if (!isVideoMode(mode)) return null
        return "bv*[height=$height]+ba/b[height=$height]/bv*+ba/b"
    }

    private fun parseTimeSeconds(value: String?): Long? {
        val text = value?.trim().orEmpty()
        if (text.isEmpty()) return null
        val parts = text.split(':')
        if (parts.size > 3) return null
        val numbers = parts.map { it.toLongOrNull() ?: return null }
        if (numbers.any { it < 0 }) return null
        return when (numbers.size) {
            1 -> numbers[0]
            2 -> numbers[0] * 60 + numbers[1]
            else -> numbers[0] * 3600 + numbers[1] * 60 + numbers[2]
        }
    }

    private fun runFfmpeg(
        context: Context,
        inputFile: File,
        outputFile: File,
        startSeconds: Long?,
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
                "-y"
            )
            if (startSeconds != null) {
                command.add("-ss")
                command.add(startSeconds.toString())
            }
            command.add("-i")
            command.add(inputFile.absolutePath)
            if (durationSeconds != null) {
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

    private fun processVideo(
        context: Context,
        inputFile: File,
        trimStartSeconds: Long?,
        trimEndSeconds: Long?,
        compress: Boolean,
        processId: String?
    ): File {
        val needsTrim = trimStartSeconds != null || trimEndSeconds != null
        if (!needsTrim && !compress) return inputFile
        val output = File(inputFile.parentFile, "${inputFile.nameWithoutExtension}_processed.mp4")
        val duration = trimEndSeconds?.let { (it - (trimStartSeconds ?: 0L)).coerceAtLeast(1L) }
        if (!runFfmpeg(context, inputFile, output, trimStartSeconds, duration, compress, processId)) {
            if (ActiveProcesses.isCancelled(processId)) throw CancellationException("Cancelled")
            throw IllegalStateException("FFmpeg processing failed")
        }
        return output
    }

    private fun saveThumbnailToGallery(
        context: Context,
        file: File,
        duplicatePolicy: DuplicatePolicy
    ): DownloadedOutput? {
        val mimeType = when (file.extension.lowercase()) {
            "png" -> "image/png"
            "webp" -> "image/webp"
            else -> "image/jpeg"
        }
        val relativePath = "Pictures/MediaDownloader_Thumbnails"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val collection = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            val resolvedName = resolveQDisplayName(
                context,
                collection,
                relativePath,
                file.name,
                duplicatePolicy
            ) ?: return null
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, resolvedName)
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
            return DownloadedOutput(
                uri,
                queryDisplayName(context, uri, resolvedName),
                file.length()
            )
        } else {
            val base = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES)
            val targetDir = File(base, "MediaDownloader_Thumbnails")
            if (!targetDir.exists()) targetDir.mkdirs()
            val target = resolvePreQTarget(targetDir, file.name, duplicatePolicy) ?: return null
            file.copyTo(target, overwrite = true)
            StorageHelper.scanFile(context, target)
            return DownloadedOutput(Uri.fromFile(target), target.name, target.length())
        }
    }

    fun download(
        context: Context,
        url: String,
        mode: DownloadMode,
        processId: String,
        quality: String = "Best",
        allowPlaylist: Boolean = false,
        trimStart: String? = null,
        trimEnd: String? = null,
        compress: Boolean = false,
        duplicatePolicy: DuplicatePolicy = DuplicatePolicy.RENAME,
        downloadSubtitles: Boolean = false,
        subtitleLangs: String = "ar,en",
        embedAudioMetadata: Boolean = false,
        onProgress: (Float, String) -> Unit
    ): DownloadResult {
        init(context)
        val videoMode = isVideoMode(mode)
        val trimStartSeconds = parseTimeSeconds(trimStart)
        val trimEndSeconds = parseTimeSeconds(trimEnd)
        if (videoMode) {
            if (!trimStart.isNullOrBlank() && trimStartSeconds == null) {
                throw IllegalArgumentException("Invalid start time. Use HH:MM:SS or seconds.")
            }
            if (!trimEnd.isNullOrBlank() && trimEndSeconds == null) {
                throw IllegalArgumentException("Invalid end time. Use HH:MM:SS or seconds.")
            }
            if (trimStartSeconds != null && trimEndSeconds != null && trimEndSeconds <= trimStartSeconds) {
                throw IllegalArgumentException("End time must be after start time")
            }
        }
        ActiveProcesses.reset(processId)
        val tempDir = getTempDir(context, processId)
        val isTikTok = url.contains("tiktok.com", ignoreCase = true)
        val safeLogUrl = LogSanitizer.sanitizeUrl(url)

        // Resolve HiTV / Loklok share URLs to direct stream URLs + required headers.
        var effectiveUrl = url
        val extraHeaders = mutableMapOf<String, String>()
        var hiTvTitle: String? = null
        var hiTvAvailableQualities: List<Int> = emptyList()
        var isHiTv = false
        if (HiTvExtractor.isHiTvUrl(url)) {
            isHiTv = true
            val hiTvData = HiTvExtractor.resolve(context, url)
            effectiveUrl = hiTvData.streamUrl
            extraHeaders.putAll(hiTvData.headers)
            hiTvTitle = hiTvData.title
            hiTvAvailableQualities = hiTvData.availableQualities
        }

        try {
            fun buildRequest(useAria2c: Boolean, fallbackM3u8: Boolean, requestedQuality: String = quality): YoutubeDLRequest {
                val req = YoutubeDLRequest(effectiveUrl)
                req.addOption("-P", tempDir.absolutePath)
                req.addOption("-o", "%(title).60s.%(ext)s")
                req.addOption("--no-mtime")
                req.addOption("--restrict-filenames")
                if (!allowPlaylist) {
                    req.addOption("--no-playlist")
                }
                if (mode == DownloadMode.THUMBNAIL) {
                    req.addOption("--write-thumbnail")
                    req.addOption("--convert-thumbnails", "jpg")
                    req.addOption("--skip-download")
                } else {
                    val format = audioFormat(mode)
                    if (format != null) {
                        req.addOption("-x")
                        req.addOption("--audio-format", format)
                    }
                    if (fallbackM3u8) {
                        req.addOption("-f", "b[protocol^=m3u8]/best")
                    } else {
                        qualityFormat(mode, requestedQuality)?.let { req.addOption("-f", it) }
                    }
                }
                if (downloadSubtitles && videoMode && mode != DownloadMode.THUMBNAIL) {
                    req.addOption("--write-subs")
                    req.addOption("--write-auto-subs")
                    req.addOption("--sub-langs", subtitleLangs.ifBlank { "ar,en" })
                    req.addOption("--embed-subs")
                }
                if (embedAudioMetadata && isAudioMode(mode)) {
                    req.addOption("--embed-thumbnail")
                    req.addOption("--add-metadata")
                }
                if (useAria2c && !isTikTok && mode != DownloadMode.THUMBNAIL) {
                    req.addOption("--downloader", "aria2c")
                    req.addOption("--downloader-args", "aria2c:-x8 -s8 -k1M --async-dns=true --async-dns-server=1.1.1.1,8.8.8.8")
                }
                CookiesManager.applyTo(context, req)
                for ((name, value) in extraHeaders) {
                    req.addOption("--add-header", "$name: $value")
                }
                return req
            }

            fun is403OrExpired(msg: String): Boolean {
                val lower = msg.lowercase()
                return lower.contains("403") || lower.contains("forbidden") || lower.contains("expired")
            }

            fun executeHiTvWithFallback(requestedQuality: String) {
                val requestedHeight = when (requestedQuality) {
                    "1080p" -> 1080
                    "720p" -> 720
                    "480p" -> 480
                    else -> null
                }
                var lastException: Exception? = null
                var triedQualities = mutableSetOf<String>()

                // Try the requested quality first (if not already tried)
                if (requestedQuality != "Best" && requestedHeight != null) {
                    triedQualities.add(requestedQuality)
                    try {
                        YoutubeDL.getInstance().execute(
                            buildRequest(useAria2c = false, fallbackM3u8 = false, requestedQuality = requestedQuality),
                            processId
                        ) { progress, _, line ->
                            onProgress(downloadProgress(progress), LogSanitizer.sanitize(line, includeUrls = true))
                        }
                        return
                    } catch (e: Exception) {
                        lastException = e
                        if (!is403OrExpired(e.message.orEmpty())) throw e
                    }
                }

                // Fall back to Auto (best available from HLS master playlist)
                triedQualities.add("Best")
                try {
                    YoutubeDL.getInstance().execute(
                        buildRequest(useAria2c = false, fallbackM3u8 = false, requestedQuality = "Best"),
                        processId
                    ) { progress, _, line ->
                        onProgress(downloadProgress(progress), LogSanitizer.sanitize(line, includeUrls = true))
                    }
                    return
                } catch (e: Exception) {
                    lastException = e
                    if (!is403OrExpired(e.message.orEmpty())) throw e
                }

                // Try lower available qualities
                val lowerQualities = hiTvAvailableQualities
                    .filter { h -> requestedHeight == null || h < requestedHeight }
                    .sortedDescending()
                for (h in lowerQualities) {
                    val q = "${h}p"
                    if (q in triedQualities) continue
                    triedQualities.add(q)
                    try {
                        YoutubeDL.getInstance().execute(
                            buildRequest(useAria2c = false, fallbackM3u8 = false, requestedQuality = q),
                            processId
                        ) { progress, _, line ->
                            onProgress(downloadProgress(progress), LogSanitizer.sanitize(line, includeUrls = true))
                        }
                        return
                    } catch (e: Exception) {
                        lastException = e
                        if (!is403OrExpired(e.message.orEmpty())) throw e
                    }
                }

                throw lastException ?: IllegalStateException("HiTV download failed for all attempted qualities")
            }

            try {
                if (isHiTv && quality != "Best") {
                    executeHiTvWithFallback(quality)
                } else {
                    YoutubeDL.getInstance().execute(buildRequest(useAria2c = !isTikTok, fallbackM3u8 = false), processId) { progress, _, line ->
                        onProgress(downloadProgress(progress), LogSanitizer.sanitize(line, includeUrls = true))
                    }
                }
            } catch (e: YoutubeDL.CanceledException) {
                throw e
            } catch (e: Exception) {
                val msg = e.message.orEmpty()
                AppLogger.log("Primary download failed: ${LogSanitizer.sanitize(msg, includeUrls = true)}")
                if (goneRegex.containsMatchIn(msg)) {
                    YoutubeDL.getInstance().execute(buildRequest(useAria2c = false, fallbackM3u8 = true), processId) { progress, _, line ->
                        onProgress(downloadProgress(progress), LogSanitizer.sanitize(line, includeUrls = true))
                    }
                } else if (!isTikTok) {
                    YoutubeDL.getInstance().execute(buildRequest(useAria2c = false, fallbackM3u8 = false), processId) { progress, _, line ->
                        onProgress(downloadProgress(progress), LogSanitizer.sanitize(line, includeUrls = true))
                    }
                } else {
                    throw e
                }
            }

            val downloaded = tempDir.listFiles()?.filter {
                it.isFile && !it.name.endsWith(".part") && !it.name.endsWith(".tmp") &&
                    isDesiredOutput(mode, it)
            }.orEmpty()
            if (downloaded.isEmpty()) {
                throw IllegalStateException("No output file was created")
            }
            val title = downloaded.firstOrNull()?.nameWithoutExtension?.ifBlank { hiTvTitle ?: url } ?: url
            val outputs = mutableListOf<DownloadedOutput>()
            val warnings = mutableListOf<String>()
            var skipped = 0
            when {
                mode == DownloadMode.THUMBNAIL -> {
                    val images = downloaded.filter { it.extension.lowercase() in imageExtensions }
                    val preferred = images.filter {
                        it.extension.equals("jpg", ignoreCase = true) || it.extension.equals("jpeg", ignoreCase = true)
                    }.ifEmpty { images }
                    if (preferred.isEmpty()) {
                        throw IllegalStateException("No thumbnail was created")
                    }
                    preferred.forEach { file ->
                        val saved = saveThumbnailToGallery(context, file, duplicatePolicy)
                        if (saved != null) outputs.add(saved) else skipped++
                    }
                    onProgress(
                        1f,
                        if (outputs.isEmpty() && skipped > 0) "Skipped duplicate thumbnail" else "Thumbnail saved"
                    )
                }
                isSplitMode(mode) -> {
                    val splitter = VideoSplitter()
                    var totalParts = 0
                    val fileCount = downloaded.size.coerceAtLeast(1)
                    val postStart = DOWNLOAD_PROGRESS_CEILING
                    val postSpan = 1f - postStart
                    downloaded.forEachIndexed { fileIndex, file ->
                        val fileBase = postStart + postSpan * fileIndex / fileCount
                        val fileSpan = postSpan / fileCount
                        val source = if (trimStartSeconds != null || trimEndSeconds != null) {
                            onProgress(fileBase, "Trimming video...")
                            processVideo(context, file, trimStartSeconds, trimEndSeconds, compress = false, processId)
                        } else {
                            file
                        }
                        val result = splitter.splitVideo(context, source, compress, processId) { fraction, message ->
                            onProgress(
                                (fileBase + fileSpan * fraction.coerceIn(0f, 1f)).coerceIn(0f, 1f),
                                message
                            )
                        }
                        if (result.outputs.isEmpty()) {
                            val reason = result.summary()
                            AppLogger.log("$safeLogUrl: ${LogSanitizer.sanitize(reason, includeUrls = true)}")
                            throw IllegalStateException(reason)
                        }
                        result.outputs.forEach { uri -> outputs.add(describeSavedUri(context, uri)) }
                        totalParts += result.outputs.size
                        if (result.hasFailures) {
                            val warning = if (fileCount > 1) {
                                "${file.name}: ${result.summary()}"
                            } else {
                                result.summary()
                            }
                            warnings.add(warning)
                            AppLogger.reportError(
                                message = "$safeLogUrl: ${LogSanitizer.sanitize(warning, includeUrls = true)}",
                                targetUrl = url
                            )
                        }
                    }
                    val doneMessage = if (warnings.isNotEmpty()) {
                        warnings.joinToString("; ")
                    } else {
                        "Split video into $totalParts part(s)"
                    }
                    onProgress(1f, doneMessage)
                }
                else -> {
                    downloaded.forEach { file ->
                        val source = if (videoMode && (trimStartSeconds != null || trimEndSeconds != null || compress)) {
                            onProgress(DOWNLOAD_PROGRESS_CEILING, if (trimStartSeconds != null || trimEndSeconds != null) "Trimming video..." else "Compressing video...")
                            processVideo(context, file, trimStartSeconds, trimEndSeconds, compress, processId)
                        } else {
                            file
                        }
                        val displayName = if (source != file) {
                            val base = file.nameWithoutExtension
                            val ext = source.extension.ifBlank { "mp4" }
                            "$base.$ext"
                        } else {
                            file.name
                        }
                        val saved = saveToGallery(context, source, mode, duplicatePolicy, displayName)
                        if (saved != null) outputs.add(saved) else skipped++
                    }
                    if (videoMode && (trimStartSeconds != null || trimEndSeconds != null || compress)) {
                        onProgress(1f, if (outputs.isEmpty() && skipped > 0) "Skipped duplicate" else "Video processed")
                    }
                }
            }
            return DownloadResult(title, outputs, skipped, warnings.toList())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    fun preview(context: Context, url: String, processId: String): PreviewInfo {
        init(context)
        ActiveProcesses.reset(processId)

        // HiTV / Loklok share URLs are not understood by yt-dlp's generic
        // extractor; resolve them first and return a preview from the resolved data.
        if (HiTvExtractor.isHiTvUrl(url)) {
            val hiTvData = HiTvExtractor.resolve(context, url)
            return PreviewInfo(
                title = hiTvData.title,
                durationSeconds = null,
                uploader = "HiTV",
                site = "hitv",
                heights = hiTvData.availableQualities
            )
        }

        val request = YoutubeDLRequest(url)
        request.addOption("--dump-json")
        request.addOption("--no-playlist")
        CookiesManager.applyTo(context, request)
        val response = YoutubeDL.getInstance().execute(request, processId) { _, _, _ -> }
        val jsonLine = response.out.lineSequence()
            .map { it.trim() }
            .firstOrNull { it.startsWith("{") }
            ?: throw IllegalStateException("No metadata returned")
        val obj = JSONObject(jsonLine)
        val title = obj.optString("title")
            .ifBlank { obj.optString("fulltitle") }
            .ifBlank { "Untitled" }
        val duration = if (obj.has("duration") && !obj.isNull("duration")) {
            val value = obj.optDouble("duration", 0.0)
            if (value > 0.0) value.toLong() else null
        } else {
            null
        }
        val uploader = firstNonBlank(
            obj.optString("uploader"),
            obj.optString("channel"),
            obj.optString("creator"),
            obj.optString("uploader_id")
        )
        val site = firstNonBlank(
            obj.optString("extractor_key"),
            obj.optString("extractor"),
            obj.optString("webpage_url_domain")
        )
        val heights = mutableSetOf<Int>()
        val formats = obj.optJSONArray("formats")
        if (formats != null) {
            for (i in 0 until formats.length()) {
                val format = formats.optJSONObject(i) ?: continue
                val height = format.optInt("height", 0)
                if (height > 0) heights.add(height)
            }
        }
        val topHeight = obj.optInt("height", 0)
        if (topHeight > 0) heights.add(topHeight)
        return PreviewInfo(
            title = title,
            durationSeconds = duration,
            uploader = uploader,
            site = site,
            heights = heights.sortedDescending()
        )
    }

    private fun firstNonBlank(vararg values: String): String {
        return values.firstOrNull { it.isNotBlank() } ?: ""
    }

    fun cancel(processId: String) {
        ActiveProcesses.cancel(processId)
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
