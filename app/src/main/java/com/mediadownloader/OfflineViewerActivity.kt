package com.mediadownloader

import android.app.Activity
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.view.Gravity
import android.view.ViewGroup
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.TextView
import java.io.ByteArrayInputStream
import java.io.File

class OfflineViewerActivity : Activity() {
    private var webView: WebView? = null
    private var tempDir: File? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        CrashAndErrorReporter.init(applicationContext)
        BreadcrumbTracker.record("screen_open", "offline_viewer")
        val uriString = intent.getStringExtra(EXTRA_URI).orEmpty()
        if (uriString.isBlank()) {
            finish()
            return
        }

        val container = FrameLayout(this)
        val status = TextView(this).apply {
            text = "Loading offline archive..."
            textSize = 16f
            setPadding(32, 32, 32, 32)
        }
        val viewer = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.allowFileAccess = true
            settings.allowContentAccess = true
            settings.blockNetworkLoads = true
            @Suppress("DEPRECATION")
            settings.allowFileAccessFromFileURLs = false
            @Suppress("DEPRECATION")
            settings.allowUniversalAccessFromFileURLs = false
            webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    status.visibility = android.view.View.GONE
                }

                override fun shouldOverrideUrlLoading(
                    view: WebView?,
                    request: WebResourceRequest?
                ): Boolean {
                    val scheme = request?.url?.scheme?.lowercase()
                    return scheme != "file" && scheme != "content" &&
                        scheme != "about" && scheme != "data"
                }

                override fun shouldInterceptRequest(
                    view: WebView?,
                    request: WebResourceRequest?
                ): WebResourceResponse? {
                    val scheme = request?.url?.scheme?.lowercase()
                    if (scheme == "http" || scheme == "https") {
                        return WebResourceResponse(
                            "text/plain",
                            "utf-8",
                            ByteArrayInputStream(ByteArray(0))
                        )
                    }
                    return null
                }
            }
        }
        webView = viewer
        container.addView(
            viewer,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        container.addView(
            status,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            )
        )
        container.setBackgroundColor(Color.WHITE)
        setContentView(container)

        Thread {
            try {
                val primary = prepareArchive(Uri.parse(uriString))
                runOnUiThread {
                    status.text = "Loading offline archive..."
                    viewer.loadUrl(Uri.fromFile(primary).toString())
                }
            } catch (e: Exception) {
                runOnUiThread {
                    status.text = "Unable to open archive: ${e.message ?: "unknown error"}"
                }
            }
        }.start()
    }

    private fun prepareArchive(uri: Uri): File {
        val freshRoot = File(cacheDir, "offline_view_${System.currentTimeMillis()}").apply { mkdirs() }
        tempDir = freshRoot
        return when (uri.scheme?.lowercase()) {
            "file" -> prepareFileArchive(uri, freshRoot)
            "content" -> prepareContentArchive(uri, freshRoot)
            else -> throw SecurityException("Only local archived files can be viewed")
        }
    }

    private fun prepareFileArchive(uri: Uri, freshRoot: File): File {
        val pageFile = uri.path?.let { File(it) }
            ?: throw IllegalArgumentException("Invalid local file URI")
        if (!pageFile.exists()) throw IllegalStateException("Archived file not found")
        val folder = if (pageFile.isDirectory) pageFile else pageFile.parentFile
            ?: throw IllegalArgumentException("Invalid archive folder")
        if (!folder.parentFile?.name.equals("MediaDownloader_WebPages", ignoreCase = true)) {
            throw SecurityException("File is outside the offline archive folder")
        }
        val targetFolder = File(freshRoot, folder.name)
        copyFolder(folder, targetFolder)
        if (pageFile.isDirectory) {
            return findPrimaryHtml(targetFolder)
        }
        val primary = File(targetFolder, pageFile.name)
        if (!primary.exists()) throw IllegalStateException("Archived page not found")
        return primary
    }

    private fun prepareContentArchive(uri: Uri, freshRoot: File): File {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            throw IllegalStateException("Content archive URIs require Android 10+")
        }
        val resolver = contentResolver
        var displayName = "index.html"
        var relativePath: String? = null
        resolver.query(
            uri,
            arrayOf(
                MediaStore.MediaColumns.DISPLAY_NAME,
                MediaStore.MediaColumns.RELATIVE_PATH
            ),
            null,
            null,
            null
        )?.use { cursor ->
            if (cursor.moveToFirst()) {
                displayName = cursor.getString(0).orEmpty().ifBlank { "index.html" }
                relativePath = cursor.getString(1)
            }
        }
        val basePath = relativePath
            ?.replace('\\', '/')
            ?.trimEnd('/')
            ?: throw SecurityException("Archive location is unavailable")
        if (!basePath.startsWith("Documents/MediaDownloader_WebPages/")) {
            throw SecurityException("Archive is outside MediaDownloader_WebPages")
        }
        val folderName = basePath.substringAfterLast('/')
        val targetFolder = File(freshRoot, folderName).apply { mkdirs() }
        val collection = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val selection = "${MediaStore.MediaColumns.RELATIVE_PATH} = ? OR " +
            "${MediaStore.MediaColumns.RELATIVE_PATH} = ? OR " +
            "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?"
        val args = arrayOf(basePath, "$basePath/", "$basePath/%")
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
                val fileDisplayName = cursor.getString(1).orEmpty()
                val dir = cursor.getString(2).orEmpty().replace('\\', '/').trimEnd('/')
                if (fileDisplayName.isBlank()) continue
                if (dir != basePath && !dir.startsWith("$basePath/")) continue
                val relative = if (dir == basePath) {
                    fileDisplayName
                } else {
                    "${dir.removePrefix("$basePath/")}/$fileDisplayName"
                }
                val target = File(targetFolder, relative)
                val canonicalRoot = targetFolder.canonicalFile
                val canonicalTarget = target.canonicalFile
                if (canonicalTarget.path != canonicalRoot.path &&
                    !canonicalTarget.path.startsWith(canonicalRoot.path + File.separator)
                ) {
                    throw SecurityException("Unsafe archive entry: $relative")
                }
                target.parentFile?.mkdirs()
                val fileUri = ContentUris.withAppendedId(collection, id)
                val input = resolver.openInputStream(fileUri)
                    ?: throw IllegalStateException("Unable to read $fileDisplayName")
                input.use { source ->
                    target.outputStream().use { output -> source.copyTo(output) }
                }
            }
        }
        val primary = File(targetFolder, displayName)
        return if (primary.exists()) primary else findPrimaryHtml(targetFolder)
    }

    private fun copyFolder(source: File, target: File) {
        if (!target.exists()) target.mkdirs()
        source.listFiles()?.forEach { file ->
            val out = File(target, file.name)
            if (file.isDirectory) {
                copyFolder(file, out)
            } else if (file.isFile) {
                out.parentFile?.mkdirs()
                file.inputStream().use { input ->
                    out.outputStream().use { output -> input.copyTo(output) }
                }
            }
        }
    }

    private fun findPrimaryHtml(folder: File): File {
        val index = File(folder, "index.html")
        if (index.exists()) return index
        return folder.walkTopDown()
            .filter { it.isFile && it.extension.equals("html", ignoreCase = true) }
            .minByOrNull { it.relativeTo(folder).path.count { ch -> ch == File.separatorChar } }
            ?: throw IllegalStateException("No HTML page found in archive")
    }

    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        val viewer = webView
        if (viewer != null && viewer.canGoBack()) {
            viewer.goBack()
        } else {
            super.onBackPressed()
        }
    }

    override fun onDestroy() {
        webView?.stopLoading()
        webView?.destroy()
        webView = null
        tempDir?.deleteRecursively()
        tempDir = null
        super.onDestroy()
    }

    companion object {
        private const val EXTRA_URI = "extra_archive_uri"

        fun start(context: Context, uriString: String) {
            val intent = Intent(context, OfflineViewerActivity::class.java)
                .putExtra(EXTRA_URI, uriString)
            if (context !is Activity) {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        }
    }
}
