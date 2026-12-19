package com.mediadownloader

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.jsoup.Jsoup
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

data class WebPageArchiveResult(
    val pageUri: Uri,
    val assetsDownloaded: Int,
    val failedAssets: List<String>,
    val title: String = "",
    val pageSizeBytes: Long = 0L
) {
    fun summary(): String {
        val base = "$assetsDownloaded asset(s) saved"
        if (failedAssets.isEmpty()) return base
        val preview = failedAssets.take(3).joinToString("; ")
        val extra = if (failedAssets.size > 3) "; +${failedAssets.size - 3} more" else ""
        return "$base, ${failedAssets.size} failed: $preview$extra"
    }
}

object WebPageArchiver {
    private val client = OkHttpClient.Builder()
        .followRedirects(true)
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()

    private val cssUrlRegex = Regex("""url\(\s*(['"]?)([^'")]+?)\1\s*\)""", RegexOption.IGNORE_CASE)

    private class AssetDownloadTracker {
        var downloaded = 0
        val failures = mutableListOf<String>()

        fun recordFailure(url: String, reason: String) {
            val entry = "$url ($reason)"
            if (failures.none { it == entry }) failures.add(entry)
        }
    }

    private fun sanitize(name: String): String {
        return name
            .replace(Regex("""[\\/:*?"<>|\s]+"""), "_")
            .trim('_')
            .take(50)
            .ifBlank { "page" }
    }

    private fun getTimestamp(): String {
        return SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
    }

    private fun outputFolder(title: String): String {
        return "MediaDownloader_WebPages/${sanitize(title.ifBlank { "page" })}_${getTimestamp()}"
    }

    private fun createStagingDir(context: Context): File {
        return File(context.cacheDir, "web_${System.currentTimeMillis()}").apply { mkdirs() }
    }

    private fun fetchHtml(url: String): String {
        val request = Request.Builder().url(url).build()
        return client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw IllegalStateException("HTTP ${response.code} while fetching $url")
            }
            response.body?.string() ?: throw IllegalStateException("Empty response body")
        }
    }

    fun saveHtmlOnly(context: Context, url: String): Uri {
        val html = fetchHtml(url)
        val doc = Jsoup.parse(html, url)
        val staging = createStagingDir(context)
        val relativeFolder = outputFolder(doc.title())
        File(staging, "page.html").writeText(doc.outerHtml(), Charsets.UTF_8)
        return try {
            publish(context, staging, relativeFolder)
        } finally {
            staging.deleteRecursively()
        }
    }

    fun saveComplete(context: Context, url: String): WebPageArchiveResult {
        val html = fetchHtml(url)
        val doc = Jsoup.parse(html, url)
        val staging = createStagingDir(context)
        val assetsDir = File(staging, "assets").apply { mkdirs() }
        val tracker = AssetDownloadTracker()
        var assetIndex = 0

        try {
            doc.select("img[src]").forEach { img ->
                val absUrl = img.absUrl("src")
                if (absUrl.startsWith("http", ignoreCase = true)) {
                    val fileName = buildAssetName(assetsDir, absUrl, "image", assetIndex++)
                    downloadAsset(absUrl, assetsDir, fileName, tracker)?.let { file ->
                        img.attr("src", "assets/${file.name}")
                    }
                }
            }

            doc.select("img[srcset], source[srcset]").forEach { element ->
                val srcset = element.attr("srcset")
                if (srcset.isNotBlank()) {
                    val baseUri = element.baseUri().ifBlank { url }
                    val rewritten = rewriteSrcset(srcset, baseUri, assetsDir, tracker) { assetIndex++ }
                    if (rewritten != srcset) {
                        element.attr("srcset", rewritten)
                    }
                }
            }

            doc.select("script[src]").forEach { script ->
                val absUrl = script.absUrl("src")
                if (absUrl.startsWith("http", ignoreCase = true)) {
                    val fileName = buildAssetName(assetsDir, absUrl, "script.js", assetIndex++)
                    downloadAsset(absUrl, assetsDir, fileName, tracker)?.let { file ->
                        script.attr("src", "assets/${file.name}")
                    }
                }
            }

            doc.select("link[rel=stylesheet][href]").forEach { link ->
                val absUrl = link.absUrl("href")
                if (absUrl.startsWith("http", ignoreCase = true)) {
                    val fileName = buildAssetName(assetsDir, absUrl, "style.css", assetIndex++)
                    downloadAsset(absUrl, assetsDir, fileName, tracker)?.let { file ->
                        link.attr("href", "assets/${file.name}")
                        rewriteCssUrls(file, absUrl, assetsDir, tracker) { assetIndex++ }
                    }
                }
            }

            val relativeFolder = outputFolder(doc.title())
            val pageFile = File(staging, "page.html")
            pageFile.writeText(doc.outerHtml(), Charsets.UTF_8)
            val pageTitle = doc.title().ifBlank { "page" }
            val pageSize = pageFile.length()
            val pageUri = publish(context, staging, relativeFolder)
            val result = WebPageArchiveResult(
                pageUri,
                tracker.downloaded,
                tracker.failures.toList(),
                pageTitle,
                pageSize
            )
            if (result.failedAssets.isNotEmpty()) {
                AppLogger.log("Webpage archive: ${result.summary()}")
            }
            return result
        } finally {
            staging.deleteRecursively()
        }
    }

    private fun rewriteSrcset(
        srcset: String,
        baseUrl: String,
        assetsDir: File,
        tracker: AssetDownloadTracker,
        nextIndex: () -> Int
    ): String {
        val rewritten = srcset.split(Regex(""",\s*""")).mapNotNull { raw ->
            val candidate = raw.trim()
            if (candidate.isEmpty()) return@mapNotNull null
            val parts = candidate.split(Regex("""\s+"""), limit = 2)
            val urlToken = parts[0]
            val descriptor = parts.getOrNull(1)?.trim().orEmpty()
            val absUrl = resolveHttpUrl(baseUrl, urlToken) ?: return@mapNotNull candidate
            val fileName = buildAssetName(assetsDir, absUrl, "image", nextIndex())
            val file = downloadAsset(absUrl, assetsDir, fileName, tracker) ?: return@mapNotNull candidate
            val local = "assets/${file.name}"
            if (descriptor.isNotEmpty()) "$local $descriptor" else local
        }
        return rewritten.joinToString(", ")
    }

    private fun rewriteCssUrls(
        cssFile: File,
        cssUrl: String,
        assetsDir: File,
        tracker: AssetDownloadTracker,
        nextIndex: () -> Int
    ) {
        val cssText = try {
            cssFile.readText(Charsets.UTF_8)
        } catch (e: Exception) {
            tracker.recordFailure(cssUrl, "unreadable CSS: ${e.message ?: e.javaClass.simpleName}")
            return
        }
        val matches = cssUrlRegex.findAll(cssText).toList()
        if (matches.isEmpty()) return

        val out = StringBuilder()
        var last = 0
        var changed = false
        for (match in matches) {
            out.append(cssText, last, match.range.first)
            val rawUrl = match.groupValues[2]
            val absUrl = resolveHttpUrl(cssUrl, rawUrl)
            if (absUrl == null) {
                out.append(match.value)
            } else {
                val fileName = buildAssetName(assetsDir, absUrl, "asset", nextIndex())
                val file = downloadAsset(absUrl, assetsDir, fileName, tracker)
                if (file != null) {
                    out.append("url(\"${file.name}\")")
                    changed = true
                } else {
                    out.append(match.value)
                }
            }
            last = match.range.last + 1
        }
        out.append(cssText, last, cssText.length)
        if (changed) {
            try {
                cssFile.writeText(out.toString(), Charsets.UTF_8)
            } catch (e: Exception) {
                tracker.recordFailure(cssUrl, "failed to rewrite CSS: ${e.message ?: e.javaClass.simpleName}")
            }
        }
    }

    private fun resolveHttpUrl(baseUrl: String, raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        val lower = trimmed.lowercase(Locale.US)
        if (lower.startsWith("data:") ||
            lower.startsWith("blob:") ||
            lower.startsWith("javascript:") ||
            lower.startsWith("about:") ||
            lower.startsWith("#")
        ) {
            return null
        }
        return try {
            val resolved = baseUrl.toHttpUrlOrNull()?.resolve(trimmed) ?: return null
            if (resolved.scheme == "http" || resolved.scheme == "https") resolved.toString() else null
        } catch (_: Exception) {
            null
        }
    }

    private fun buildAssetName(assetsDir: File, url: String, fallbackName: String, index: Int): String {
        val rawName = url.substringAfterLast('/').substringBefore('?').substringBefore('#').ifBlank { fallbackName }
        val fallbackExt = fallbackName.substringAfterLast('.', "")
        val nameWithExt = if (!rawName.contains('.') && fallbackExt.isNotEmpty()) "$rawName.$fallbackExt" else rawName
        val safe = sanitize(nameWithExt)
        val dot = safe.lastIndexOf('.')
        val base = (if (dot > 0) safe.substring(0, dot) else safe).take(35).trim('_').ifBlank { "asset" }
        val ext = if (dot > 0) safe.substring(dot + 1).take(10) else ""
        val prefix = "${index + 1}_$base"
        var candidate = if (ext.isNotEmpty()) "$prefix.$ext" else prefix
        var suffix = 1
        while (File(assetsDir, candidate).exists()) {
            candidate = if (ext.isNotEmpty()) "${prefix}_$suffix.$ext" else "${prefix}_$suffix"
            suffix++
        }
        return candidate
    }

    private fun downloadAsset(
        url: String,
        dir: File,
        fileName: String,
        tracker: AssetDownloadTracker
    ): File? {
        return try {
            val req = Request.Builder().url(url).build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    tracker.recordFailure(url, "HTTP ${resp.code}")
                    return null
                }
                val bytes = resp.body?.bytes()
                if (bytes == null || bytes.isEmpty()) {
                    tracker.recordFailure(url, "empty body")
                    return null
                }
                val outFile = File(dir, fileName)
                outFile.writeBytes(bytes)
                tracker.downloaded++
                outFile
            }
        } catch (e: Exception) {
            tracker.recordFailure(url, e.message ?: e.javaClass.simpleName)
            null
        }
    }

    private fun publish(context: Context, stagingDir: File, relativeFolder: String): Uri {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val pageUri = publishToMediaStore(context, stagingDir, File(stagingDir, "page.html"), relativeFolder)
            File(stagingDir, "assets").listFiles()?.forEach { asset ->
                if (asset.isFile) {
                    publishToMediaStore(context, stagingDir, asset, relativeFolder)
                }
            }
            return pageUri
        } else {
            val docsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS)
            val targetDir = File(docsDir, relativeFolder)
            copyDir(stagingDir, targetDir)
            return Uri.fromFile(File(targetDir, "page.html"))
        }
    }

    private fun publishToMediaStore(
        context: Context,
        stagingDir: File,
        file: File,
        relativeFolder: String
    ): Uri {
        val relative = file.relativeTo(stagingDir).path.replace('\\', '/')
        val parent = relative.substringBeforeLast('/', "")
        val relativePath = if (parent.isEmpty()) relativeFolder else "$relativeFolder/$parent"
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, file.name)
            put(MediaStore.MediaColumns.MIME_TYPE, mimeType(file.name))
            put(MediaStore.MediaColumns.RELATIVE_PATH, "Documents/$relativePath")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val collection = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val uri = context.contentResolver.insert(collection, values)
            ?: throw IllegalStateException("Failed to create MediaStore entry for ${file.name}")
        try {
            val out = context.contentResolver.openOutputStream(uri)
                ?: throw IllegalStateException("Failed to open output stream for ${file.name}")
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
        return uri
    }

    private fun copyDir(source: File, target: File) {
        if (!target.exists()) target.mkdirs()
        source.listFiles()?.forEach { file ->
            val out = File(target, file.name)
            if (file.isDirectory) copyDir(file, out) else file.copyTo(out, overwrite = true)
        }
    }

    private fun mimeType(name: String): String {
        return when (name.substringAfterLast('.', "").lowercase(Locale.US)) {
            "html", "htm" -> "text/html"
            "css" -> "text/css"
            "js" -> "application/javascript"
            "png" -> "image/png"
            "jpg", "jpeg" -> "image/jpeg"
            "gif" -> "image/gif"
            "webp" -> "image/webp"
            "svg" -> "image/svg+xml"
            else -> "application/octet-stream"
        }
    }
}
