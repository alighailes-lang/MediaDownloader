package com.mediadownloader

import okhttp3.*
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class WebPageArchiver(private val okHttpClient: OkHttpClient) {

    private fun sanitizeSlug(slug: String): String {
        val safe = slug.replace("/\\|": "").replace(":", "-")
            .replace("<", "-").replace(">", "-")
            .replace("|", "-").replace("?", "-")
            .replace("*", "-").replace("\"", "-")
            .replace(" ", "_")
        return safe.replace("__", "_")
    }

    private fun getTimestamp: String {
        return SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault()).format(Date())
    }

    fun archivePage(url: String, complete: Boolean = false): File? {
        val sanitized = sanitizeSlug(url)
        val timestamp = getTimestamp
        val dirName = "${sanitized}_$timestamp"
        val baseDir = File(System.getProperty("user.dir"), "Documents/MediaDownloader_WebPages/$dirName")
        baseDir.mkdirs()

        try {
            val request = Request.Builder().url(url).build()
            val response = okHttpClient.newCall(request).execute()
            if (!response.isSuccessful) return null

            val html = response.body?.string() ?: return null
            val doc = Jsoup.parse(html)

            if (complete) {
                downloadResources(doc, baseDir)
            }

            val htmlFile = File(baseDir, "page.html")
            htmlFile.writeText(doc.html())

            return baseDir
        } catch (e: IOException) {
            return null
        }
    }

    private fun downloadResources(doc: Document, baseDir: File) {
        val baseUrl = doc.baseUri()

        val resources = doc.select("link[href], img[src]")
        resources.forEach { resource ->
            val absUrl = if (resource.absUrl("href").isNotEmpty()) resource.absUrl("href")
                         else if (resource.absUrl("src").isNotEmpty()) resource.absUrl("src")
                         else return

            if (!absUrl.startsWith("http")) return

            try {
                val resourceRequest = Request.Builder().url(absUrl).build()
                val resourceResponse = okHttpClient.newCall(resourceRequest).execute()
                if (!resourceResponse.isSuccessful) return

                val resourceBody = resourceResponse.body?.bytes() ?: return
                val parsed = java.net.URI(absUrl)
                val fileName = sanitizeFilename(parsed.path.split("/").lastOrElse { "resource" })
                val file = File(baseDir, fileName)
                file.writeBytes(resourceBody)

                if (resource.tagName() == "link") {
                    resource.attr("href", "file/$fileName")
                } else {
                    resource.attr("src", "file/$fileName")
                }
            } catch (e: IOException) {
            }
        }
    }

    private fun sanitizeFilename(filename: String): String {
        return filename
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
}