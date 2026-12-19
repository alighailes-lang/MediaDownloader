package com.mediadownloader

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import okhttp3.OkHttpClient
import okhttp3.Request
import org.jsoup.Jsoup
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

object WebPageArchiver {
    private val client = OkHttpClient.Builder()
        .followRedirects(true)
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()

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

    fun saveComplete(context: Context, url: String): Uri {
        val html = fetchHtml(url)
        val doc = Jsoup.parse(html, url)
        val staging = createStagingDir(context)
        val assetsDir = File(staging, "assets").apply { mkdirs() }

        doc.select("img[src]").forEachIndexed { idx, img ->
            val absUrl = img.absUrl("src")
            if (absUrl.startsWith("http")) {
                val fileName = buildAssetName(assetsDir, absUrl, "image", idx)
                downloadAsset(absUrl, assetsDir, fileName)?.let { file ->
                    img.attr("src", "assets/${file.name}")
                }
            }
        }

        doc.select("link[rel=stylesheet][href]").forEachIndexed { idx, link ->
            val absUrl = link.absUrl("href")
            if (absUrl.startsWith("http")) {
                val fileName = buildAssetName(assetsDir, absUrl, "style.css", idx)
                downloadAsset(absUrl, assetsDir, fileName)?.let { file ->
                    link.attr("href", "assets/${file.name}")
                }
            }
        }

        val relativeFolder = outputFolder(doc.title())
        File(staging, "page.html").writeText(doc.outerHtml(), Charsets.UTF_8)
        return try {
            publish(context, staging, relativeFolder)
        } finally {
            staging.deleteRecursively()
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

    private fun downloadAsset(url: String, dir: File, fileName: String): File? {
        return try {
            val req = Request.Builder().url(url).build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val bytes = resp.body?.bytes() ?: return null
                val outFile = File(dir, fileName)
                outFile.writeBytes(bytes)
                outFile
            }
        } catch (_: Exception) {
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
