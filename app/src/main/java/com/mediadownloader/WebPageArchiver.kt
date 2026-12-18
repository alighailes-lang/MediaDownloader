package com.mediadownloader

import android.os.Environment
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

    private fun createOutputDir(slug: String): File {
        val docsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS)
        val outDir = File(docsDir, "MediaDownloader_WebPages/_")
        if (!outDir.exists()) outDir.mkdirs()
        return outDir
    }

    fun saveHtmlOnly(url: String): File {
        val request = Request.Builder().url(url).build()
        val html = client.newCall(request).execute().use { response ->
            response.body?.string() ?: throw IllegalStateException("Empty response body")
        }
        val doc = Jsoup.parse(html, url)
        val outDir = createOutputDir(doc.title().ifBlank { "page" })
        val outFile = File(outDir, "page.html")
        outFile.writeText(doc.outerHtml(), Charsets.UTF_8)
        return outFile
    }

    fun saveComplete(url: String): File {
        val request = Request.Builder().url(url).build()
        val html = client.newCall(request).execute().use { response ->
            response.body?.string() ?: throw IllegalStateException("Empty response body")
        }
        val doc = Jsoup.parse(html, url)
        val outDir = createOutputDir(doc.title().ifBlank { "page" })
        val assetsDir = File(outDir, "assets").apply { mkdirs() }

        doc.select("img[src]").forEachIndexed { idx, img ->
            val absUrl = img.absUrl("src")
            if (absUrl.startsWith("http")) {
                downloadAsset(absUrl, assetsDir, "img_")?.let { file ->
                    img.attr("src", "assets/")
                }
            }
        }

        doc.select("link[rel=stylesheet][href]").forEachIndexed { idx, link ->
            val absUrl = link.absUrl("href")
            if (absUrl.startsWith("http")) {
                downloadAsset(absUrl, assetsDir, "style_.css")?.let { file ->
                    link.attr("href", "assets/")
                }
            }
        }

        val outFile = File(outDir, "page.html")
        outFile.writeText(doc.outerHtml(), Charsets.UTF_8)
        return outFile
    }

    private fun downloadAsset(url: String, dir: File, fallbackName: String): File? {
        return try {
            val req = Request.Builder().url(url).build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val bytes = resp.body?.bytes() ?: return null
                val rawName = url.substringAfterLast('/').substringBefore('?').ifBlank { fallbackName }
                val safeName = sanitize(rawName)
                val outFile = File(dir, safeName)
                outFile.writeBytes(bytes)
                outFile
            }
        } catch (_: Exception) {
            null
        }
    }
}
