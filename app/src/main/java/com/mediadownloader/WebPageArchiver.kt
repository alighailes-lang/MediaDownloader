package com.mediadownloader

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import java.io.BufferedOutputStream
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

data class WebPageArchiveResult(
    val pageUri: Uri,
    val assetsDownloaded: Int,
    val failedAssets: List<String>,
    val title: String = "",
    val pageSizeBytes: Long = 0L,
    val pagesDownloaded: Int = 1,
    val failedPages: List<String> = emptyList()
) {
    fun summary(): String {
        val base = if (pagesDownloaded > 1) {
            "$pagesDownloaded page(s), $assetsDownloaded asset(s) saved"
        } else {
            "$assetsDownloaded asset(s) saved"
        }
        val parts = mutableListOf(base)
        if (failedAssets.isNotEmpty()) {
            val preview = failedAssets.take(3).joinToString("; ")
            val extra = if (failedAssets.size > 3) "; +${failedAssets.size - 3} more" else ""
            parts.add("${failedAssets.size} failed: $preview$extra")
        }
        if (failedPages.isNotEmpty()) {
            val preview = failedPages.take(3).joinToString("; ")
            val extra = if (failedPages.size > 3) "; +${failedPages.size - 3} more" else ""
            parts.add("${failedPages.size} page(s) failed: $preview$extra")
        }
        return parts.joinToString(", ")
    }
}

object WebPageArchiver {
    private const val USER_AGENT =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/128.0.0.0 Mobile Safari/537.36"
    private const val MAX_ASSET_BYTES = 15L * 1024 * 1024
    private val htmlAssetExtensions = setOf("html", "htm", "xhtml")

    private val client = OkHttpClient.Builder()
        .addInterceptor { chain ->
            chain.proceed(
                chain.request().newBuilder()
                    .header("User-Agent", USER_AGENT)
                    .build()
            )
        }
        .followRedirects(true)
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()

    private val cssUrlRegex = Regex("""url\(\s*(['"]?)([^'")]+?)\1\s*\)""", RegexOption.IGNORE_CASE)

    private val skippedPageExtensions = setOf(
        "jpg", "jpeg", "png", "gif", "webp", "svg", "ico", "bmp", "tif", "tiff", "avif", "heic",
        "mp3", "mp4", "m4a", "m4v", "wav", "ogg", "oga", "flac", "aac", "wma", "webm", "mov",
        "avi", "mkv", "flv", "wmv", "3gp",
        "zip", "rar", "7z", "tar", "gz", "bz2", "xz",
        "pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx",
        "exe", "msi", "apk", "dmg", "iso", "deb", "rpm",
        "css", "js", "mjs", "json", "xml", "rss", "atom",
        "woff", "woff2", "ttf", "otf", "eot"
    )

    private class AssetDownloadTracker {
        var downloaded = 0
        val failures = mutableListOf<String>()

        fun recordFailure(url: String, reason: String) {
            val entry = "$url ($reason)"
            if (failures.none { it == entry }) failures.add(entry)
        }
    }

    private class AssetStore(
        private val assetsDir: File,
        private val tracker: AssetDownloadTracker
    ) {
        private val resolved = mutableMapOf<String, String?>()
        private var index = 0

        suspend fun fetch(url: String, fallbackName: String): String? {
            val key = normalizeAssetUrl(url) ?: return null
            if (resolved.containsKey(key)) return resolved[key]
            val fileName = buildAssetName(assetsDir, key, fallbackName, index++)
            val file = downloadAsset(key, assetsDir, fileName, tracker)
            val local = file?.let { "assets/${it.name}" }
            resolved[key] = local
            return local
        }

        fun localFile(path: String): File = File(assetsDir, path.removePrefix("assets/"))
    }

    private data class CrawlTarget(val url: String, val depth: Int)

    private data class CrawledPage(
        val url: String,
        val fileName: String,
        val document: Document
    )

    private data class ArchiveExportFile(
        val entryName: String,
        val uri: Uri
    )

    private data class ArchiveExport(
        val folderName: String,
        val files: List<ArchiveExportFile>
    )

    private fun sanitize(name: String): String {
        return name
            .replace(Regex("""[\\/:*?"<>|\s]+"""), "_")
            .trim('_')
            .take(50)
            .ifBlank { "page" }
    }

    private fun getTimestamp(): String {
        return SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())
    }

    private fun outputFolder(title: String): String {
        return "MediaDownloader_WebPages/${sanitize(title.ifBlank { "page" })}_${getTimestamp()}"
    }

    private fun createStagingDir(context: Context): File {
        return File(context.cacheDir, "web_${System.currentTimeMillis()}").apply { mkdirs() }
    }

    private data class FetchedHtml(
        val html: String,
        val finalUrl: String
    )

    private suspend fun fetchHtml(url: String): FetchedHtml {
        val request = Request.Builder().url(url).build()
        return execute(request).use { response ->
            if (!response.isSuccessful) {
                throw IllegalStateException("HTTP ${response.code} while fetching $url")
            }
            val html = response.body?.string() ?: throw IllegalStateException("Empty response body")
            FetchedHtml(html, response.request.url.toString())
        }
    }

    private suspend fun execute(request: Request): Response {
        val call = client.newCall(request)
        return suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (continuation.isActive) {
                        continuation.resumeWith(Result.failure(e))
                    }
                }

                override fun onResponse(call: Call, response: Response) {
                    if (continuation.isActive) {
                        continuation.resumeWith(Result.success(response))
                    } else {
                        response.close()
                    }
                }
            })
        }
    }

    suspend fun saveHtmlOnly(context: Context, url: String): Uri {
        val (html, _) = fetchHtml(url)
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

    suspend fun saveComplete(context: Context, url: String): WebPageArchiveResult {
        val (html, _) = fetchHtml(url)
        val doc = Jsoup.parse(html, url)
        val staging = createStagingDir(context)
        val assetsDir = File(staging, "assets").apply { mkdirs() }
        val tracker = AssetDownloadTracker()
        val store = AssetStore(assetsDir, tracker)
        val processedCss = mutableSetOf<String>()

        try {
            rewritePageAssets(doc, url, store, processedCss)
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

    suspend fun saveCrawl(
        context: Context,
        url: String,
        depth: Int = 1,
        maxPages: Int = 30,
        excludePaths: List<String> = emptyList(),
        onProgress: (String) -> Unit = {}
    ): WebPageArchiveResult {
        val startUrl = normalizePageUrl(url)
            ?: throw IllegalArgumentException("Invalid webpage URL: $url")
        var startHost = startUrl.toHttpUrlOrNull()?.host
            ?: throw IllegalArgumentException("Invalid webpage URL: $url")
        val depthLimit = depth.coerceIn(1, 3)
        val pageLimit = maxPages.coerceIn(1, 50)
        val normalizedExcludes = excludePaths
            .map { it.trim().lowercase(Locale.US) }
            .filter { it.isNotEmpty() }
        val staging = createStagingDir(context)
        val assetsDir = File(staging, "assets").apply { mkdirs() }
        val tracker = AssetDownloadTracker()
        val store = AssetStore(assetsDir, tracker)
        val processedCss = mutableSetOf<String>()
        val queue = ArrayDeque<CrawlTarget>()
        val seen = mutableSetOf(startUrl)
        val pages = mutableListOf<CrawledPage>()
        val usedFileNames = mutableSetOf<String>()
        val failedPages = mutableListOf<String>()
        queue.addLast(CrawlTarget(startUrl, 0))
        var attempts = 0
        var title = "page"
        var primaryFile = "index.html"

        try {
            while (queue.isNotEmpty() && attempts < pageLimit) {
                currentCoroutineContext().ensureActive()
                val target = queue.removeFirst()
                attempts++
                onProgress("[${attempts}/$pageLimit] Fetching ${target.url}")
                val fetched = try {
                    fetchHtml(target.url)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    currentCoroutineContext().ensureActive()
                    if (pages.isEmpty() && target.depth == 0) throw e
                    val reason = e.message ?: e.javaClass.simpleName
                    failedPages.add("${target.url} ($reason)")
                    AppLogger.log("Crawl page failed: ${target.url}: $reason")
                    continue
                }

                if (pages.isEmpty() && target.depth == 0) {
                    fetched.finalUrl.toHttpUrlOrNull()?.host?.let { startHost = it }
                }
                val html = fetched.html
                val doc = Jsoup.parse(html, target.url)
                rewritePageAssets(doc, target.url, store, processedCss)
                val preferred = if (pages.isEmpty()) "index" else pageSlug(target.url)
                val fileName = nextPageFileName(preferred, usedFileNames)
                if (pages.isEmpty()) {
                    title = doc.title().ifBlank { "page" }
                    primaryFile = fileName
                }
                pages.add(CrawledPage(target.url, fileName, doc))

                if (target.depth < depthLimit) {
                    doc.select("a[href]").forEach { anchor ->
                        val absUrl = resolveHttpUrl(target.url, anchor.attr("href"))
                            ?: return@forEach
                        val pageUrl = normalizePageUrl(absUrl) ?: return@forEach
                        if (isAllowedCrawlPage(pageUrl, startHost, normalizedExcludes) && seen.add(pageUrl)) {
                            queue.addLast(CrawlTarget(pageUrl, target.depth + 1))
                        }
                    }
                }
            }

            if (pages.isEmpty()) {
                throw IllegalStateException("No pages could be fetched")
            }

            val fileNameByUrl = pages.associate { it.url to it.fileName }
            pages.forEach { page ->
                currentCoroutineContext().ensureActive()
                page.document.select("a[href]").forEach { anchor ->
                    val absUrl = resolveHttpUrl(page.url, anchor.attr("href")) ?: return@forEach
                    val pageUrl = normalizePageUrl(absUrl) ?: return@forEach
                    val localFile = fileNameByUrl[pageUrl] ?: return@forEach
                    val fragment = absUrl.toHttpUrlOrNull()?.fragment
                    anchor.attr(
                        "href",
                        if (fragment.isNullOrBlank()) localFile else "$localFile#$fragment"
                    )
                }
                File(staging, page.fileName).writeText(page.document.outerHtml(), Charsets.UTF_8)
            }

            val relativeFolder = outputFolder(title)
            val pageSize = pages.sumOf { File(staging, it.fileName).length() }
            val primaryUri = publishCrawl(context, staging, relativeFolder, primaryFile)
            val result = WebPageArchiveResult(
                pageUri = primaryUri,
                assetsDownloaded = tracker.downloaded,
                failedAssets = tracker.failures.toList(),
                title = title,
                pageSizeBytes = pageSize,
                pagesDownloaded = pages.size,
                failedPages = failedPages.toList()
            )
            if (result.failedAssets.isNotEmpty() || result.failedPages.isNotEmpty()) {
                AppLogger.log("Webpage crawl: ${result.summary()}")
            }
            return result
        } finally {
            staging.deleteRecursively()
        }
    }

    private suspend fun rewritePageAssets(
        doc: Document,
        pageUrl: String,
        store: AssetStore,
        processedCss: MutableSet<String>
    ) {
        doc.select("img[src]").forEach { img ->
            val absUrl = resolveHttpUrl(pageUrl, img.attr("src")) ?: return@forEach
            val local = store.fetch(absUrl, "image") ?: return@forEach
            img.attr("src", local)
        }

        doc.select("img[srcset], source[srcset]").forEach { element ->
            val srcset = element.attr("srcset")
            if (srcset.isNotBlank()) {
                val rewritten = rewriteSrcset(srcset, pageUrl, store)
                if (rewritten != srcset) {
                    element.attr("srcset", rewritten)
                }
            }
        }

        doc.select("script[src]").forEach { script ->
            val absUrl = resolveHttpUrl(pageUrl, script.attr("src")) ?: return@forEach
            val local = store.fetch(absUrl, "script.js") ?: return@forEach
            script.attr("src", local)
        }

        doc.select("link[rel=stylesheet][href]").forEach { link ->
            val absUrl = resolveHttpUrl(pageUrl, link.attr("href")) ?: return@forEach
            val local = store.fetch(absUrl, "style.css") ?: return@forEach
            link.attr("href", local)
            val key = normalizeAssetUrl(absUrl) ?: absUrl
            if (processedCss.add(key)) {
                rewriteCssUrls(store.localFile(local), absUrl, store)
            }
        }
    }

    private suspend fun rewriteSrcset(
        srcset: String,
        baseUrl: String,
        store: AssetStore
    ): String {
        val rewritten = srcset.split(Regex(""",\s*""")).mapNotNull { raw ->
            val candidate = raw.trim()
            if (candidate.isEmpty()) return@mapNotNull null
            val parts = candidate.split(Regex("""\s+"""), limit = 2)
            val urlToken = parts[0]
            val descriptor = parts.getOrNull(1)?.trim().orEmpty()
            val absUrl = resolveHttpUrl(baseUrl, urlToken) ?: return@mapNotNull candidate
            val local = store.fetch(absUrl, "image") ?: return@mapNotNull candidate
            if (descriptor.isNotEmpty()) "$local $descriptor" else local
        }
        return rewritten.joinToString(", ")
    }

    private suspend fun rewriteCssUrls(
        cssFile: File,
        cssUrl: String,
        store: AssetStore
    ) {
        val cssText = try {
            cssFile.readText(Charsets.UTF_8)
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            AppLogger.log("Crawl CSS unreadable: $cssUrl: ${e.message ?: e.javaClass.simpleName}")
            return
        }
        val matches = cssUrlRegex.findAll(cssText).toList()
        if (matches.isEmpty()) return

        val out = StringBuilder()
        var last = 0
        var changed = false
        for (match in matches) {
            currentCoroutineContext().ensureActive()
            out.append(cssText, last, match.range.first)
            val rawUrl = match.groupValues[2]
            val absUrl = resolveHttpUrl(cssUrl, rawUrl)
            if (absUrl == null) {
                out.append(match.value)
            } else {
                val local = store.fetch(absUrl, "asset")
                if (local != null) {
                    out.append("url(\"${local.removePrefix("assets/")}\")")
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
                currentCoroutineContext().ensureActive()
                AppLogger.log("Crawl CSS rewrite failed: $cssUrl: ${e.message ?: e.javaClass.simpleName}")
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
            lower.startsWith("mailto:") ||
            lower.startsWith("tel:") ||
            lower.startsWith("sms:") ||
            lower.startsWith("ftp:") ||
            lower.startsWith("file:") ||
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

    private fun normalizeAssetUrl(url: String): String? {
        return try {
            url.toHttpUrlOrNull()?.newBuilder()?.fragment(null)?.build()?.toString()
        } catch (_: Exception) {
            null
        }
    }

    private fun normalizePageUrl(url: String): String? {
        val parsed = url.trim().toHttpUrlOrNull() ?: return null
        if (parsed.scheme != "http" && parsed.scheme != "https") return null
        return parsed.newBuilder().fragment(null).build().toString()
    }

    private fun isAllowedCrawlPage(
        url: String,
        startHost: String,
        excludePaths: List<String>
    ): Boolean {
        val parsed = url.toHttpUrlOrNull() ?: return false
        if (!parsed.host.equals(startHost, ignoreCase = true)) return false
        val path = parsed.encodedPath.lowercase(Locale.US)
        if (excludePaths.any { path.contains(it) }) return false
        val lastSegment = parsed.pathSegments.lastOrNull().orEmpty()
        val dot = lastSegment.lastIndexOf('.')
        if (dot <= 0 || dot == lastSegment.lastIndex) return true
        val extension = lastSegment.substring(dot + 1).lowercase(Locale.US)
        return extension !in skippedPageExtensions
    }

    private fun pageSlug(url: String): String {
        val parsed = url.toHttpUrlOrNull() ?: return "page"
        val segment = parsed.pathSegments.lastOrNull().orEmpty()
        return segment.substringBeforeLast('.', segment).ifBlank { "page" }
    }

    private fun nextPageFileName(preferred: String, used: MutableSet<String>): String {
        val base = sanitize(preferred).take(45).trim('_').ifBlank { "page" }
        var candidate = "$base.html"
        var suffix = 2
        while (!used.add(candidate.lowercase(Locale.US))) {
            candidate = "${base}_$suffix.html"
            suffix++
        }
        return candidate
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

    private suspend fun downloadAsset(
        url: String,
        dir: File,
        fileName: String,
        tracker: AssetDownloadTracker
    ): File? {
        val outFile = File(dir, fileName)
        return try {
            val req = Request.Builder().url(url).build()
            execute(req).use { resp ->
                if (!resp.isSuccessful) {
                    tracker.recordFailure(url, "HTTP ${resp.code}")
                    return null
                }
                if (outFile.extension.lowercase(Locale.US) !in htmlAssetExtensions &&
                    isHtmlContentType(resp.header("Content-Type"))
                ) {
                    tracker.recordFailure(url, "unexpected HTML response")
                    return null
                }
                val body = resp.body
                if (body == null) {
                    tracker.recordFailure(url, "empty body")
                    return null
                }
                if (body.contentLength() > MAX_ASSET_BYTES) {
                    tracker.recordFailure(url, "asset exceeds 15 MB limit")
                    return null
                }
                var total = 0L
                var oversized = false
                body.byteStream().use { input ->
                    BufferedOutputStream(outFile.outputStream()).use { output ->
                        val buffer = ByteArray(16 * 1024)
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val read = input.read(buffer)
                            if (read == -1) break
                            total += read
                            if (total > MAX_ASSET_BYTES) {
                                oversized = true
                                break
                            }
                            output.write(buffer, 0, read)
                        }
                    }
                }
                if (oversized) {
                    outFile.delete()
                    tracker.recordFailure(url, "asset exceeds 15 MB limit")
                    return null
                }
                if (total == 0L) {
                    outFile.delete()
                    tracker.recordFailure(url, "empty body")
                    return null
                }
                tracker.downloaded++
                outFile
            }
        } catch (e: CancellationException) {
            outFile.delete()
            throw e
        } catch (e: Exception) {
            outFile.delete()
            currentCoroutineContext().ensureActive()
            tracker.recordFailure(url, e.message ?: e.javaClass.simpleName)
            null
        }
    }

    private fun isHtmlContentType(contentType: String?): Boolean {
        val mime = contentType?.substringBefore(';')?.trim()?.lowercase(Locale.US) ?: return false
        return mime == "text/html" || mime == "application/xhtml+xml"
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

    private suspend fun publishCrawl(
        context: Context,
        stagingDir: File,
        relativeFolder: String,
        primaryFileName: String
    ): Uri {
        currentCoroutineContext().ensureActive()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val htmlFiles = stagingDir.listFiles()
                ?.filter { it.isFile && it.extension.equals("html", ignoreCase = true) }
                ?.sortedBy { if (it.name == primaryFileName) 0 else 1 }
                .orEmpty()
            var primaryUri: Uri? = null
            htmlFiles.forEach { file ->
                currentCoroutineContext().ensureActive()
                val uri = publishToMediaStore(context, stagingDir, file, relativeFolder)
                if (file.name == primaryFileName) primaryUri = uri
            }
            File(stagingDir, "assets").listFiles()
                ?.filter { it.isFile }
                ?.sortedBy { it.name }
                ?.forEach { asset ->
                    currentCoroutineContext().ensureActive()
                    publishToMediaStore(context, stagingDir, asset, relativeFolder)
                }
            return primaryUri
                ?: throw IllegalStateException("Failed to publish crawled pages")
        } else {
            val docsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS)
            val targetDir = File(docsDir, relativeFolder)
            copyDir(stagingDir, targetDir)
            return Uri.fromFile(File(targetDir, primaryFileName))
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

    fun exportZip(context: Context, pageUri: Uri): Uri {
        val export = resolveArchiveExport(context, pageUri)
        val tempZip = File(context.cacheDir, "export_${System.currentTimeMillis()}.zip")
        try {
            ZipOutputStream(BufferedOutputStream(tempZip.outputStream())).use { zip ->
                export.files.forEach { item ->
                    zip.putNextEntry(ZipEntry(item.entryName))
                    val input = context.contentResolver.openInputStream(item.uri)
                        ?: throw IllegalStateException("Unable to read ${item.entryName}")
                    input.use { it.copyTo(zip) }
                    zip.closeEntry()
                }
            }
            return publishZip(context, tempZip, "${export.folderName}.zip")
        } finally {
            tempZip.delete()
        }
    }

    private fun resolveArchiveExport(context: Context, pageUri: Uri): ArchiveExport {
        return when (pageUri.scheme?.lowercase(Locale.US)) {
            "file" -> resolveFileArchiveExport(pageUri)
            "content" -> resolveContentArchiveExport(context, pageUri)
            else -> throw IllegalArgumentException("Unsupported archive URI")
        }
    }

    private fun resolveFileArchiveExport(pageUri: Uri): ArchiveExport {
        val pageFile = pageUri.path?.let { File(it) }
            ?: throw IllegalArgumentException("Invalid archive path")
        val folder = if (pageFile.isDirectory) pageFile else pageFile.parentFile
            ?: throw IllegalArgumentException("Invalid archive folder")
        val archiveRoot = folder.parentFile
            ?: throw SecurityException("Archive folder is outside MediaDownloader_WebPages")
        if (!archiveRoot.name.equals("MediaDownloader_WebPages", ignoreCase = true)) {
            throw SecurityException("Archive folder is outside MediaDownloader_WebPages")
        }
        val files = folder.walkTopDown()
            .filter { it.isFile }
            .map { file ->
                ArchiveExportFile(
                    entryName = file.relativeTo(archiveRoot).path.replace('\\', '/'),
                    uri = Uri.fromFile(file)
                )
            }
            .toList()
        if (files.isEmpty()) throw IllegalStateException("Archive folder is empty")
        return ArchiveExport(folder.name, files)
    }

    private fun resolveContentArchiveExport(context: Context, pageUri: Uri): ArchiveExport {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            throw IllegalStateException("Content archive URIs require Android 10+")
        }
        val resolver = context.contentResolver
        var relativePath: String? = null
        resolver.query(
            pageUri,
            arrayOf(MediaStore.MediaColumns.RELATIVE_PATH),
            null,
            null,
            null
        )?.use { cursor ->
            if (cursor.moveToFirst()) {
                relativePath = cursor.getString(0)
            }
        }
        val basePath = relativePath
            ?.replace('\\', '/')
            ?.trimEnd('/')
            ?: throw SecurityException("Archive location is unavailable")
        val rootPrefix = "Documents/MediaDownloader_WebPages/"
        if (!basePath.startsWith(rootPrefix) || basePath.length <= rootPrefix.length) {
            throw SecurityException("Archive folder is outside MediaDownloader_WebPages")
        }
        val folderName = basePath.substringAfterLast('/')
        val collection = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val selection = "${MediaStore.MediaColumns.RELATIVE_PATH} = ? OR " +
            "${MediaStore.MediaColumns.RELATIVE_PATH} = ? OR " +
            "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?"
        val args = arrayOf(basePath, "$basePath/", "$basePath/%")
        val files = mutableListOf<ArchiveExportFile>()
        resolver.query(
            collection,
            arrayOf(
                MediaStore.MediaColumns._ID,
                MediaStore.MediaColumns.DISPLAY_NAME,
                MediaStore.MediaColumns.RELATIVE_PATH
            ),
            selection,
            args,
            null
        )?.use { cursor ->
            while (cursor.moveToNext()) {
                val id = cursor.getLong(0)
                val displayName = cursor.getString(1).orEmpty()
                val path = cursor.getString(2).orEmpty().replace('\\', '/')
                if (displayName.isBlank()) continue
                val fullPath = "${path.trimEnd('/')}/$displayName"
                if (!fullPath.startsWith(rootPrefix)) continue
                val entryName = fullPath.removePrefix(rootPrefix)
                if (!entryName.startsWith("$folderName/")) continue
                files.add(
                    ArchiveExportFile(
                        entryName = entryName,
                        uri = ContentUris.withAppendedId(collection, id)
                    )
                )
            }
        }
        if (files.isEmpty()) throw IllegalStateException("Archive folder is empty")
        return ArchiveExport(folderName, files.sortedBy { it.entryName })
    }

    private fun publishZip(context: Context, zipFile: File, displayName: String): Uri {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
                put(MediaStore.MediaColumns.MIME_TYPE, "application/zip")
                put(MediaStore.MediaColumns.RELATIVE_PATH, "Documents/MediaDownloader_WebPages")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val collection = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            val uri = context.contentResolver.insert(collection, values)
                ?: throw IllegalStateException("Failed to create ZIP export entry")
            try {
                val out = context.contentResolver.openOutputStream(uri)
                    ?: throw IllegalStateException("Failed to open ZIP export output stream")
                out.use { output ->
                    zipFile.inputStream().use { input -> input.copyTo(output) }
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
            val docsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS)
            val targetDir = File(docsDir, "MediaDownloader_WebPages").apply { mkdirs() }
            var target = File(targetDir, displayName)
            if (target.exists()) {
                target = File(targetDir, "${displayName.removeSuffix(".zip")}_${getTimestamp()}.zip")
            }
            zipFile.copyTo(target, overwrite = true)
            StorageHelper.scanFile(context, target)
            return Uri.fromFile(target)
        }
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
