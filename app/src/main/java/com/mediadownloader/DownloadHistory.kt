package com.mediadownloader

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import androidx.core.content.FileProvider
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale

data class HistoryEntry(
    val id: String,
    val url: String,
    val title: String,
    val platform: String,
    val timestamp: Long,
    val sizeBytes: Long,
    val uri: String,
    val status: String,
    val mode: String = DownloadMode.YOUTUBE_BEST.name
)

object DownloadHistory {
    const val STATUS_COMPLETED = "COMPLETED"
    const val STATUS_FAILED = "FAILED"
    const val STATUS_SKIPPED = "SKIPPED"

    private const val FILE_NAME = "history.json"
    private const val MAX_ENTRIES = 100

    @Synchronized
    fun getAll(context: Context): List<HistoryEntry> = load(context)

    @Synchronized
    fun add(context: Context, entry: HistoryEntry): List<HistoryEntry> {
        return addAll(context, listOf(entry))
    }

    @Synchronized
    fun addAll(context: Context, entries: List<HistoryEntry>): List<HistoryEntry> {
        if (entries.isEmpty()) return load(context)
        val merged = (entries.asReversed() + load(context)).take(MAX_ENTRIES)
        persist(context, merged)
        return merged
    }

    @Synchronized
    fun delete(context: Context, id: String, deleteMedia: Boolean = false): List<HistoryEntry> {
        val current = load(context)
        val target = current.firstOrNull { it.id == id }
        val remaining = current.filterNot { it.id == id }
        persist(context, remaining)
        if (deleteMedia && target != null) {
            deleteOutput(context, target.uri)
        }
        return remaining
    }

    @Synchronized
    fun clear(context: Context) {
        persist(context, emptyList())
    }

    fun platformLabel(url: String): String {
        return when (UrlNormalizer.detectPlatform(url)) {
            Platform.TIKTOK -> "TikTok"
            Platform.YOUTUBE -> "YouTube"
            Platform.FACEBOOK -> "Facebook"
            else -> "Generic"
        }
    }

    fun openEntry(context: Context, entry: HistoryEntry): Boolean {
        return launchHistoryIntent(context, Intent.ACTION_VIEW, entry, "Open with")
    }

    fun shareEntry(context: Context, entry: HistoryEntry): Boolean {
        return launchHistoryIntent(context, Intent.ACTION_SEND, entry, "Share with")
    }

    private fun launchHistoryIntent(
        context: Context,
        action: String,
        entry: HistoryEntry,
        chooserTitle: String
    ): Boolean {
        if (entry.uri.isBlank()) return false
        return try {
            val rawUri = Uri.parse(entry.uri)
            val uri = if (rawUri.scheme == "file") {
                val file = rawUri.path?.let { File(it) } ?: return false
                FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
            } else {
                rawUri
            }
            val mime = mimeTypeFor(context, uri, entry.title)
            val grantFlags = Intent.FLAG_GRANT_READ_URI_PERMISSION
            try {
                context.grantUriPermission(context.packageName, uri, grantFlags)
            } catch (_: Exception) {
            }
            val intent = Intent(action).apply {
                if (action == Intent.ACTION_SEND) {
                    type = mime
                    putExtra(Intent.EXTRA_STREAM, uri)
                    clipData = ClipData.newUri(context.contentResolver, entry.title, uri)
                } else {
                    setDataAndType(uri, mime)
                }
                addFlags(grantFlags)
            }
            try {
                val handlers = context.packageManager.queryIntentActivities(
                    intent,
                    PackageManager.MATCH_DEFAULT_ONLY
                )
                handlers.forEach { info ->
                    try {
                        context.grantUriPermission(info.activityInfo.packageName, uri, grantFlags)
                    } catch (_: Exception) {
                    }
                }
            } catch (_: Exception) {
            }
            val chooser = Intent.createChooser(intent, chooserTitle).apply {
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(chooser)
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun mimeTypeFor(context: Context, uri: Uri, displayName: String): String {
        val fromResolver = try {
            context.contentResolver.getType(uri)
        } catch (_: Exception) {
            null
        }
        if (!fromResolver.isNullOrBlank()) return fromResolver
        return when (displayName.substringAfterLast('.', "").lowercase(Locale.US)) {
            "mp4" -> "video/mp4"
            "webm" -> "video/webm"
            "mkv" -> "video/x-matroska"
            "mp3" -> "audio/mpeg"
            "m4a" -> "audio/mp4"
            "jpg", "jpeg" -> "image/jpeg"
            "png" -> "image/png"
            "webp" -> "image/webp"
            "html", "htm" -> "text/html"
            "zip" -> "application/zip"
            else -> "*/*"
        }
    }

    private fun deleteOutput(context: Context, uriString: String) {
        if (uriString.isBlank()) return
        try {
            val uri = Uri.parse(uriString)
            when (uri.scheme) {
                "content" -> context.contentResolver.delete(uri, null, null)
                "file" -> uri.path?.let { path ->
                    val file = File(path)
                    if (file.exists()) file.delete()
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun historyFile(context: Context): File = File(context.filesDir, FILE_NAME)

    private fun load(context: Context): List<HistoryEntry> {
        return try {
            val file = historyFile(context)
            if (!file.exists()) return emptyList()
            val array = JSONArray(file.readText(Charsets.UTF_8))
            val entries = mutableListOf<HistoryEntry>()
            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i) ?: continue
                fromJson(obj)?.let { entries.add(it) }
            }
            entries
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun persist(context: Context, entries: List<HistoryEntry>) {
        try {
            val file = historyFile(context)
            val array = JSONArray()
            entries.forEach { array.put(toJson(it)) }
            val text = array.toString()
            val tmp = File(file.parentFile, "${file.name}.tmp")
            tmp.writeText(text, Charsets.UTF_8)
            if (!tmp.renameTo(file)) {
                file.writeText(text, Charsets.UTF_8)
                tmp.delete()
            }
        } catch (_: Exception) {
        }
    }

    private fun toJson(entry: HistoryEntry): JSONObject {
        return JSONObject().apply {
            put("id", entry.id)
            put("url", entry.url)
            put("title", entry.title)
            put("platform", entry.platform)
            put("timestamp", entry.timestamp)
            put("sizeBytes", entry.sizeBytes)
            put("uri", entry.uri)
            put("status", entry.status)
            put("mode", entry.mode)
        }
    }

    private fun fromJson(obj: JSONObject): HistoryEntry? {
        val id = obj.optString("id").takeIf { it.isNotBlank() } ?: return null
        return HistoryEntry(
            id = id,
            url = obj.optString("url"),
            title = obj.optString("title"),
            platform = obj.optString("platform").ifBlank { "Generic" },
            timestamp = obj.optLong("timestamp", 0L),
            sizeBytes = obj.optLong("sizeBytes", 0L),
            uri = obj.optString("uri"),
            status = obj.optString("status").ifBlank { STATUS_COMPLETED },
            mode = obj.optString("mode").ifBlank { DownloadMode.YOUTUBE_BEST.name }
        )
    }
}
